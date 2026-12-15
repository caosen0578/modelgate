package com.pab.ficc.ibp.modelgate.server.registry;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/** 管理面 Feign 每次调用选择健康实例，实例列表短缓存 5 秒。 */
@Component
public class UserDirectoryEndpoint implements Supplier<URI> {
    private static final long CACHE_NANOS = Duration.ofSeconds(5).toNanos();
    private final ServiceRegistryProperties config;
    private final ObjectProvider<ConsulAgent> agent;
    private List<URI> healthy;
    private long refreshedAt;
    private String discoveryError;

    UserDirectoryEndpoint(ServiceRegistryProperties config, ObjectProvider<ConsulAgent> agent) {
        this.config = config;
        this.agent = agent;
    }

    @Override
    public URI get() {
        return config.isEnabled() ? healthyEndpoint() : fixedEndpoint();
    }

    /** 联调地址只接受 HTTP(S)，避免配置错误时把身份头发往非预期地址。 */
    private URI fixedEndpoint() {
        try {
            URI uri = URI.create(config.getUserDirectoryUrl().strip());
            if (("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) && uri.getHost() != null
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null) return uri;
        } catch (IllegalArgumentException | NullPointerException ignored) {
            // 转成可安全打印的配置错误。
        }
        throw new ConsulRegistryException("user 服务联调地址无效");
    }

    private synchronized URI healthyEndpoint() {
        if (healthy == null || System.nanoTime() - refreshedAt >= CACHE_NANOS) {
            try {
                healthy = agent.getObject().passingInstances(config.getUserServiceName());
                discoveryError = healthy.isEmpty() ? "Consul 中没有健康的 user 服务实例" : null;
            } catch (ConsulRegistryException ex) {
                // 失败也短暂缓存，并发管理请求只等待同一轮发现。
                healthy = List.of();
                discoveryError = ex.getMessage();
            }
            refreshedAt = System.nanoTime();
        }
        if (discoveryError != null) throw new ConsulRegistryException(discoveryError);
        return healthy.get(ThreadLocalRandom.current().nextInt(healthy.size()));
    }
}
