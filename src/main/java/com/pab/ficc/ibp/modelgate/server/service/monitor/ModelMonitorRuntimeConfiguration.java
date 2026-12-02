package com.pab.ficc.ibp.modelgate.server.service.monitor;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** 配置同步使用独立线程，网关写审计任务和指标采集有各自的调度。 */
@Configuration(proxyBeanMethods = false)
public class ModelMonitorRuntimeConfiguration {
    @Bean
    ThreadPoolTaskScheduler modelMonitorRefreshScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("mg-monitor-config-");
        return scheduler;
    }
}
