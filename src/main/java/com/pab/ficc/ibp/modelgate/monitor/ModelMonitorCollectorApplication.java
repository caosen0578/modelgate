package com.pab.ficc.ibp.modelgate.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.common.DefaultOperatorProvider;
import com.pab.ficc.ibp.modelgate.server.config.AuditFieldMetaObjectHandler;
import com.pab.ficc.ibp.modelgate.server.config.ServiceConfiguration;
import com.pab.ficc.ibp.modelgate.server.config.TdsqlMybatisPlusConfig;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorMapper;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorSettings;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.Map;

/** 采集以独立 JVM 运行，显式装配持久层，避免加载转发链及网关定时任务。 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Import({ServiceConfiguration.class, TdsqlMybatisPlusConfig.class, AuditFieldMetaObjectHandler.class, DefaultOperatorProvider.class})
public class ModelMonitorCollectorApplication {

    public static void run(String[] args) {
        SpringApplication application = new SpringApplication(ModelMonitorCollectorApplication.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.addInitializers(context -> context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("model-monitor-collector-pool", Map.of(
                        "datasource.local.pool.init-size", "0",
                        "datasource.local.pool.min-idle", "0",
                        "datasource.local.pool.max-active", "3"))));
        application.run(args);
    }

    @Bean
    ModelMonitorCollector modelMonitorCollector(Environment environment, ModelMonitorMapper mapper) {
        ModelMonitorSettings settings = ModelMonitorSettings.load(environment);
        if (!settings.enabled()) throw new IllegalStateException("采集进程需要开启 modelgate.model-monitor.enabled");
        return new ModelMonitorCollector(settings, mapper, new ObjectMapper());
    }
}
