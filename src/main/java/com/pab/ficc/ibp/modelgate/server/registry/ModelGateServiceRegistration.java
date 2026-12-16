package com.pab.ficc.ibp.modelgate.server.registry;

import com.pab.ficc.ibp.modelgate.server.common.ApplicationPaths;
import com.pab.ficc.ibp.modelgate.server.common.ServiceState;
import com.pab.ficc.ibp.modelgate.server.constant.UrlConstant;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.web.context.WebServerApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 应用启动就绪后独立注册，Agent 重启丢失实例时自动恢复。 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "modelgate.service-registry", name = "enabled", havingValue = "true")
class ModelGateServiceRegistration {
    private static final long RECHECK_SECONDS = 30;
    /** 平台按此标签识别实例，版本随行内 framework-bom 的 halo.version 调整。 */
    private static final String HALO_VERSION = "4.0.0";
    private static final DateTimeFormatter REGISTERED_AT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final ConsulAgent agent;
    private final ServiceRegistryProperties config;
    private final ServiceState state;
    private final ApplicationPaths paths;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "modelgate-consul-registration");
        thread.setDaemon(true);
        return thread;
    });
    private final Object lifecycle = new Object();
    private volatile boolean closed;
    private String instanceId;
    private boolean registered;

    ModelGateServiceRegistration(ConsulAgent agent, ServiceRegistryProperties config, ServiceState state, ApplicationPaths paths) {
        this.agent = agent;
        this.config = config;
        this.state = state;
        this.paths = paths;
    }

    /** 从 WebServer 取实际监听端口，兼容 PORT_NO 及随机端口。 */
    @EventListener(ApplicationReadyEvent.class)
    public void ready(ApplicationReadyEvent event) {
        if (event.getApplicationContext() instanceof WebServerApplicationContext web) {
            schedule(web.getWebServer().getPort(), 0, 0);
        }
    }

    private void schedule(int port, int failures, long delay) {
        if (closed) return;
        try {
            worker.schedule(() -> reconcile(port, failures), delay, TimeUnit.SECONDS);
        } catch (RejectedExecutionException ex) {
            if (!closed) throw ex;
        }
    }

    private void reconcile(int port, int failures) {
        synchronized (lifecycle) {
            if (closed || state.isDraining()) return;
            if (!state.isAvailable()) {
                schedule(port, failures, 1);
                return;
            }
            try {
                if (!registered || !agent.exists(instanceId)) {
                    var definition = definition(port);
                    instanceId = (String) definition.get("ID");
                    agent.register(definition);
                    registered = true;
                    log.info("Consul 服务注册成功。服务名={} 实例={} 端口={}", config.getServiceName(), instanceId, port);
                }
                schedule(port, 0, RECHECK_SECONDS);
            } catch (ConsulRegistryException | IllegalArgumentException ex) {
                if (closed) return;
                int attempt = failures + 1;
                long retry = attempt >= 3 ? RECHECK_SECONDS : 1L << (attempt - 1);
                log.warn("Consul 注册检查失败。服务名={} 原因={} {} 秒后重试", config.getServiceName(),
                        ex instanceof ConsulRegistryException ? ex.getMessage() : "实例注册配置无效", retry);
                schedule(port, attempt >= 3 ? 0 : attempt, retry);
            }
        }
    }

    Map<String, Object> definition(int port) {
        var meta = agent.metadata();
        String address = meta.address();
        if (!StringUtils.hasText(config.getServiceName())) throw new ConsulRegistryException("ModelGate 注册服务名为空");
        String service = config.getServiceName().strip();
        String id = service + "-" + address.replace('.', 'x').replace(':', 'x') + "-" + port;
        String health = UriComponentsBuilder.fromUri(ConsulAgent.origin(address, port))
                .path(paths.publicPath(UrlConstant.CONSUL_STATUS)).queryParam("service", service).build().encode().toUriString();
        return Map.of("ID", id, "Name", service, "Address", address, "Port", port, "Tags", tags(meta, port),
                "Meta", Map.of("group", "default", "version", "1.0.0"), "Check",
                Map.of("HTTP", health, "Method", "GET", "Interval", "10s", "Timeout", "5s", "DeregisterCriticalServiceAfter", "30m"));
    }

    /** 平台按无空格的键值对识别框架版本和实例路由，管理路径带实际 WebFlux 文根。 */
    private List<String> tags(ConsulAgent.Metadata meta, int port) {
        var tags = new ArrayList<>(List.of("com.pab.halo.version=" + HALO_VERSION, "nodsu", "cluster=default",
                "com.pab.halo.register.time=" + REGISTERED_AT.format(LocalDateTime.now()),
                "management.base-path=" + paths.publicPath("/actuator"), "management.port=" + port,
                "servlet.server=nettyReactiveWebServerFactory", "service.type=server"));
        add(tags, "appId", meta.appId());
        add(tags, "pab.instance.env", meta.env());
        add(tags, "pab.instance.idc", meta.idc());
        add(tags, "pab.instance.subenv", meta.subenv());
        add(tags, "pab.instance.zone", meta.zone());
        add(tags, "env", meta.env());
        add(tags, "idc", meta.idc());
        add(tags, "subenv", meta.subenv());
        add(tags, "zone", meta.zone());
        if (StringUtils.hasText(meta.env())) tags.add(meta.env().strip());
        return tags;
    }

    private static void add(List<String> tags, String key, String value) {
        if (StringUtils.hasText(value)) tags.add(key + "=" + value.strip());
    }

    /** 摘流量后停止重试并注销，和正在执行的注册操作串行。 */
    @PreDestroy
    void close() {
        closed = true;
        state.markDraining();
        worker.shutdownNow();
        synchronized (lifecycle) {
            if (instanceId == null) return;
            try {
                agent.deregister(instanceId);
                log.info("Consul 服务注销成功。实例={}", instanceId);
            } catch (ConsulRegistryException ex) {
                log.warn("Consul 服务注销失败。实例={} 原因={}", instanceId, ex.getMessage());
            }
        }
    }
}
