package com.pab.ficc.ibp.modelgate.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.pab.ficc.ibp.modelgate.server.common.DefaultOperatorProvider;
import com.pab.ficc.ibp.modelgate.server.config.AuditFieldMetaObjectHandler;
import com.pab.ficc.ibp.modelgate.server.config.ServiceConfiguration;
import com.pab.ficc.ibp.modelgate.server.config.TdsqlMybatisPlusConfig;
import com.pab.ficc.ibp.modelgate.server.crypto.CryptoService;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorConfigMapper;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorMapper;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorConfigurationService;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorRuntimeConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.util.Map;

/** 采集以独立 JVM 运行，显式装配持久层，避免加载转发链及网关定时任务。 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Import({ServiceConfiguration.class, TdsqlMybatisPlusConfig.class, AuditFieldMetaObjectHandler.class,
        DefaultOperatorProvider.class, CryptoService.class, ModelMonitorConfigurationService.class, ModelMonitorRuntimeConfiguration.class})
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
    ObjectMapper modelMonitorJson() {
        return JsonMapper.builder().addModule(new JavaTimeModule()).build();
    }

    @Bean
    ThreadPoolTaskScheduler modelMonitorCollectorScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("mg-monitor-collector-");
        return scheduler;
    }

    @Bean
    ModelMonitorCollector modelMonitorCollector(ModelMonitorConfigurationService configuration, ModelMonitorMapper mapper,
                                                ModelMonitorConfigMapper configMapper, ObjectMapper json) {
        return new ModelMonitorCollector(configuration, mapper, configMapper, json);
    }
}
