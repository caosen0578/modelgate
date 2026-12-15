package com.pab.ficc.ibp.modelgate.server.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.web.util.UriUtils.encodePathSegment;

/** 使用节点 Consul Agent 的 HTTP API，按行内约定传递 ACL 和应用标识。 */
@Component
@ConditionalOnProperty(prefix = "modelgate.service-registry", name = "enabled", havingValue = "true")
class ConsulAgent {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private final ServiceRegistryProperties config;
    private final ObjectMapper mapper;
    private final String applicationId;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private Metadata metadata;

    ConsulAgent(ServiceRegistryProperties config, ObjectMapper mapper, @Value("${app.id:}") String applicationId) {
        this.config = config;
        this.mapper = mapper;
        this.applicationId = applicationId;
    }

    /** 服务注册与发现共用的部署信息，启动后按需读取一次。 */
    record Metadata(String appId, String ip, String env, String idc, String subenv, String zone) {
        String address() {
            if (StringUtils.hasText(ip)) return ip;
            try {
                InetAddress local = InetAddress.getLocalHost();
                if (!local.isLoopbackAddress()) return local.getHostAddress();
            } catch (IOException ignored) {
                // 走统一的配置错误，避免打印宿主机异常详情。
            }
            throw new ConsulRegistryException("无法确定实例地址，请设置 MODELGATE_INSTANCE_IP");
        }
    }

    synchronized Metadata metadata() {
        if (metadata != null) return metadata;
        Properties props = new Properties();
        Path path = serverPropertiesPath();
        if (path != null) {
            try (var reader = Files.newBufferedReader(path)) {
                props.load(reader);
            } catch (IOException | IllegalArgumentException ex) {
                throw new ConsulRegistryException("读取 server.properties 失败");
            }
        }
        metadata = new Metadata(first(config.getAppId(), first(props.getProperty("appid"), applicationId)),
                first(config.getInstanceIp(), props.getProperty("ip")), props.getProperty("env"), props.getProperty("idc"),
                props.getProperty("subenv"), props.getProperty("zone"));
        return metadata;
    }

    private Path serverPropertiesPath() {
        if (StringUtils.hasText(config.getServerProperties())) {
            Path path = Path.of(config.getServerProperties().strip());
            if (!Files.isRegularFile(path)) throw new ConsulRegistryException("指定的 server.properties 不存在");
            return path;
        }
        return List.of(Path.of("/etc/server.properties"), Path.of("/opt/settings/server.properties"),
                        Path.of("/bankapp/deploy/work/.settings/server.properties"), Path.of("C:/bankapp/env/server.properties"),
                        Path.of("C:/opt/settings/server.properties"), Path.of("C:/bankapp/deploy/work/.settings/server.properties"),
                        Path.of(System.getProperty("user.home"), ".settings", "server.properties"))
                .stream().filter(Files::isRegularFile).findFirst().orElse(null);
    }

    void register(Map<String, Object> definition) {
        requireSuccess("注册服务", send("/v1/agent/service/register?replace-existing-checks=true", definition, true));
    }

    boolean exists(String id) {
        var response = send("/v1/agent/service/" + encodePathSegment(id, UTF_8), null, false);
        if (response.statusCode() == 404) return false;
        requireSuccess("检查注册实例", response);
        return true;
    }

    void deregister(String id) {
        requireSuccess("注销服务", send("/v1/agent/service/deregister/" + encodePathSegment(id, UTF_8), null, true));
    }

    /** 优先使用健康实例的 Service.Address，缺省时取 Node.Address。 */
    List<URI> passingInstances(String service) {
        if (!StringUtils.hasText(service)) throw new ConsulRegistryException("未配置 user 服务注册名");
        var response = send("/v1/health/service/" + encodePathSegment(service.strip(), UTF_8) + "?passing=true", null, false);
        requireSuccess("发现健康服务", response);
        try {
            var records = mapper.readTree(response.body());
            if (records == null || !records.isArray()) throw new ConsulRegistryException("Consul 健康实例响应无效");
            var result = new ArrayList<URI>();
            for (JsonNode row : records) {
                var entry = row.path("Service");
                String address = first(entry.path("Address").asText(""), row.path("Node").path("Address").asText(""));
                try {
                    result.add(origin(address, entry.path("Port").asInt(0)));
                } catch (IllegalArgumentException ignored) {
                    // 跳过缺少有效地址或端口的登记项，继续使用其他健康实例。
                }
            }
            return result.stream().distinct().toList();
        } catch (IOException ex) {
            throw new ConsulRegistryException("无法解析 Consul 健康实例响应");
        }
    }

    private HttpResponse<byte[]> send(String path, Map<String, Object> body, boolean put) {
        String appId = metadata().appId();
        if (!StringUtils.hasText(appId)) throw new ConsulRegistryException("缺少行内应用 appid");
        if (!StringUtils.hasText(config.getAclToken())) throw new ConsulRegistryException("缺少 Consul ACL 配置");
        try {
            var request = HttpRequest.newBuilder(origin(config.getHost(), config.getPort()).resolve(path)).timeout(TIMEOUT)
                    .header("Accept", "application/json").header("X-Consul-Token", config.getAclToken().strip())
                    .header("x-o-appid", appId);
            if (body != null) {
                request.header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body)));
            } else if (put) {
                request.PUT(HttpRequest.BodyPublishers.noBody());
            }
            return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ConsulRegistryException("Consul Agent 请求已中断");
        } catch (IOException | IllegalArgumentException ex) {
            throw new ConsulRegistryException("Consul Agent 请求失败，异常类型=" + ex.getClass().getSimpleName());
        }
    }

    static URI origin(String address, int port) {
        if (!StringUtils.hasText(address) || port < 1 || port > 65535) throw new IllegalArgumentException("地址或端口无效");
        try {
            URI uri = new URI("http", null, address.strip(), port, null, null, null);
            if (uri.getHost() == null) throw new IllegalArgumentException("主机地址无效");
            return uri;
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("主机地址无效", ex);
        }
    }

    private static String first(String preferred, String alternate) {
        if (StringUtils.hasText(preferred)) return preferred.strip();
        return StringUtils.hasText(alternate) ? alternate.strip() : null;
    }

    private static void requireSuccess(String operation, HttpResponse<byte[]> response) {
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new ConsulRegistryException(operation + "失败，Consul HTTP 状态=" + response.statusCode());
        }
    }
}
