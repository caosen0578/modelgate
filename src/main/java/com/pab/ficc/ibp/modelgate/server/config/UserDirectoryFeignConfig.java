package com.pab.ficc.ibp.modelgate.server.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.registry.ConsulRegistryException;
import com.pab.ficc.ibp.modelgate.server.registry.ServiceRegistryProperties;
import com.pab.ficc.ibp.modelgate.server.registry.UserDirectoryEndpoint;
import com.pab.ficc.idp.cb.user.api.constant.UserApiConstant;
import com.pab.ficc.idp.cb.user.api.feign.TeamUsageDirectoryFeignApi;
import feign.Feign;
import feign.Request;
import feign.Retryer;
import feign.Target;
import org.springframework.boot.autoconfigure.http.HttpMessageConverters;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.openfeign.support.SpringDecoder;
import org.springframework.cloud.openfeign.support.SpringEncoder;
import org.springframework.cloud.openfeign.support.SpringMvcContract;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 自建 OpenFeign 客户端，复用用户服务的 Spring MVC 接口合同。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ServiceRegistryProperties.class)
public class UserDirectoryFeignConfig {
    /** 同步客户端只供管理查询，沿用原连接与读取超时。每次调用前选择实例。 */
    @Bean
    public TeamUsageDirectoryFeignApi teamUsageDirectoryFeignApi(ObjectMapper mapper, UserDirectoryEndpoint endpoint,
                                                                  ServiceRegistryProperties config) {
        var converters = new HttpMessageConverters(false, List.of(new MappingJackson2HttpMessageConverter(mapper)));
        var contract = new SpringMvcContract();
        var defaultPath = defaultDirectoryPath(contract, TeamUsageDirectoryFeignApi.class);
        return Feign.builder()
                .contract(contract)
                .encoder(new SpringEncoder(() -> converters))
                .decoder(new SpringDecoder(() -> converters))
                .retryer(Retryer.NEVER_RETRY)
                .options(new Request.Options(1500, TimeUnit.MILLISECONDS, 4000, TimeUnit.MILLISECONDS, false))
                .requestInterceptor(template -> template.target(
                        directoryUrl(endpoint.get(), config.getUserDirectoryPath(), defaultPath)))
                .target(Target.EmptyTarget.create(TeamUsageDirectoryFeignApi.class));
    }

    /**
     * 行内 user-api 在方法映射中声明内部前缀，目标地址只拼 user 文根。
     * 本地 user-api 的方法只有末段，手工构建 Feign 时补上客户端注解声明的公共内部前缀。
     */
    static String defaultDirectoryPath(SpringMvcContract contract, Class<?> apiType) {
        boolean methodHasInternalPath = contract.parseAndValidateMetadata(apiType).stream()
                .anyMatch(method -> method.template().path().startsWith(TeamUsageDirectoryFeignApi.INTERNAL_PATH + "/"));
        return methodHasInternalPath ? UserApiConstant.USER_API : UserApiConstant.USER_API + TeamUsageDirectoryFeignApi.INTERNAL_PATH;
    }

    /** 实例地址与合同基路径只拼一次。环境可覆盖服务在容器内的挂载路径。 */
    private static String directoryUrl(URI endpoint, String configuredPath, String defaultPath) {
        String base = endpoint.toString().replaceAll("/+$", "");
        if (!StringUtils.hasText(configuredPath)) return base + defaultPath;
        try {
            var path = URI.create(configuredPath.strip());
            if (path.getRawAuthority() != null || path.isAbsolute() || path.getRawQuery() != null
                    || path.getRawFragment() != null || !path.toString().startsWith("/") || path.toString().startsWith("//")) {
                throw new IllegalArgumentException("接口基路径无效");
            }
            return base + path.toString().replaceAll("/+$", "");
        } catch (IllegalArgumentException ex) {
            throw new ConsulRegistryException("user 服务接口基路径无效");
        }
    }
}
