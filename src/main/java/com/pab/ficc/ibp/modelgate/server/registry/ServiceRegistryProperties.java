package com.pab.ficc.ibp.modelgate.server.registry;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 独立 Consul Agent 配置，凭证由部署环境或 Apollo 注入。 */
@Getter
@Setter
@ConfigurationProperties("modelgate.service-registry")
public class ServiceRegistryProperties {
    private boolean enabled;
    private String host = "127.0.0.1";
    private int port = 8500;
    private String aclToken;
    private String serviceName = "modelgate";
    private String userServiceName = "user";
    private String instanceIp;
    private String appId;
    private String serverProperties;
    private String userDirectoryUrl = "http://127.0.0.1:18089";
    private String userDirectoryPath;
}
