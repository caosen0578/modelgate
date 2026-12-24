package com.pab.ficc.ibp.modelgate.server.config;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.datatype.jsr310.deser.LocalDateTimeDeserializer;
import com.fasterxml.jackson.datatype.jsr310.ser.LocalDateTimeSerializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.time.format.DateTimeFormatter;

@Configuration
public class JacksonConfig {

    private static final String DATE_TIME_PATTERN = "yyyy-MM-dd HH:mm:ss";

    @Bean
    @Primary
    public ObjectMapper objectMapper() {
        JavaTimeModule module = new JavaTimeModule();
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern(DATE_TIME_PATTERN);
        module.addSerializer(LocalDateTime.class, new LocalDateTimeSerializer(formatter));
        // 请求体同时接受行内空格格式和 ISO 格式，保留原有响应格式及数组兼容性。
        module.addDeserializer(LocalDateTime.class, new LocalDateTimeDeserializer(DateTimeFormatter.ISO_LOCAL_DATE_TIME) {
            @Override
            public LocalDateTime deserialize(JsonParser parser, DeserializationContext context) throws IOException {
                if (parser.hasToken(JsonToken.VALUE_STRING)) {
                    String value = parser.getText().trim();
                    if (value.length() > 10 && value.charAt(10) == ' ') {
                        try {
                            return LocalDateTime.parse(value.substring(0, 10) + 'T' + value.substring(11));
                        } catch (DateTimeParseException ex) {
                            return (LocalDateTime) context.handleWeirdStringValue(
                                    LocalDateTime.class, value, "时间格式应为 yyyy-MM-dd HH:mm:ss 或 ISO 日期时间");
                        }
                    }
                }
                return super.deserialize(parser, context);
            }
        });

        return new ObjectMapper()
                .registerModule(module)
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                // 该 Bean 被 @Primary 标记后，WebFlux 的 Jackson2JsonDecoder 会用它解码所有请求体。
                // 裸 new ObjectMapper() 默认开启 FAIL_ON_UNKNOWN_PROPERTIES（Spring Boot 自动装配的
                // ObjectMapper 默认是关闭的），前端多传一个 BO 未定义的字段就会解码失败并返回 400。
                // 此处显式关闭，与 Spring Boot 默认行为对齐，保证接口对请求体字段向前兼容。
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }
}
