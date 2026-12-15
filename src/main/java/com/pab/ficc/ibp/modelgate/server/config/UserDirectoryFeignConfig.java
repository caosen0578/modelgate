package com.pab.ficc.ibp.modelgate.server.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.idp.cb.user.api.feign.TeamUsageDirectoryFeignApi;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.http.HttpMessageConverters;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;

/** WebFlux 应用为同步管理面 Feign 调用提供 JSON 编解码，复用用户服务接口合同。 */
@Configuration
@EnableFeignClients(clients = TeamUsageDirectoryFeignApi.class)
public class UserDirectoryFeignConfig {
    @Bean
    @ConditionalOnMissingBean(HttpMessageConverters.class)
    HttpMessageConverters directoryFeignConverters(ObjectMapper mapper) {
        return new HttpMessageConverters(new MappingJackson2HttpMessageConverter(mapper));
    }
}
