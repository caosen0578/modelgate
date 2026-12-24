package com.pab.ficc.ibp.modelgate.server.common;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.pab.ficc.ibp.modelgate.server.config.AuditFieldMetaObjectHandler;
import com.pab.ficc.ibp.modelgate.server.config.JacksonConfig;
import com.pab.ficc.ibp.modelgate.server.domain.entity.AppInfoEntity;
import com.pab.ficc.ibp.modelgate.server.filter.TraceWebFilter;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AdminErrorTimeContractTest {
    @Test
    void responseAndLogCanUseTheSameTraceForBusinessAndUnexpectedFailures() throws Exception {
        var mapper = new JacksonConfig().objectMapper();
        var handler = new GlobalExceptionHandler(mapper);
        var known = exchange();
        handler.handle(known, new BusinessException(ErrorCode.INVALID_PARAMETER, "有效期必须晚于当前时间")).block();
        var knownBody = mapper.readTree(known.getResponse().getBodyAsString().block());
        assertThat(known.getResponse().getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(knownBody.path("resultMessage").asText()).contains("有效期必须晚于当前时间");
        assertThat(knownBody.path("requestId").asText()).isEqualTo("trace-test");

        var broken = exchange();
        handler.handle(broken, new IllegalStateException("internal-test-marker")).block();
        String body = broken.getResponse().getBodyAsString().block();
        assertThat(broken.getResponse().getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(broken.getResponse().getHeaders().getFirst("X-Trace-Id")).isEqualTo("trace-test");
        assertThat(mapper.readTree(body).path("requestId").asText()).isEqualTo("trace-test");
        assertThat(body).contains("模型网关处理失败").doesNotContain("internal-test-marker");

        var dbUnavailable = exchange();
        handler.handle(dbUnavailable, new DataAccessResourceFailureException("internal-jdbc-url")).block();
        assertThat(dbUnavailable.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(dbUnavailable.getResponse().getBodyAsString().block()).contains("数据库暂不可用").doesNotContain("internal-jdbc-url");
    }

    @Test
    void acceptsBothDateTimeInputsAndPreservesExistingOutput() throws Exception {
        var mapper = new JacksonConfig().objectMapper();
        var expected = LocalDateTime.of(2026, 12, 24, 10, 35, 0);
        assertThat(mapper.readValue("\"2026-12-24 10:35:00\"", LocalDateTime.class)).isEqualTo(expected);
        assertThat(mapper.readValue("\"2026-12-24T10:35\"", LocalDateTime.class)).isEqualTo(expected);
        assertThat(mapper.writeValueAsString(expected)).isEqualTo("\"2026-12-24 10:35:00\"");
    }

    @Test
    void updatingALoadedEntityRefreshesTheUpdateTimeWithoutChangingCreationTime() {
        var configuration = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "test"), AppInfoEntity.class);
        var old = LocalDateTime.of(2025, 1, 1, 0, 0);
        var app = new AppInfoEntity();
        app.setCreateTime(old);
        app.setUpdateTime(old);
        new AuditFieldMetaObjectHandler(mock(OperatorProvider.class)).updateFill(SystemMetaObject.forObject(app));
        assertThat(app.getCreateTime()).isEqualTo(old);
        assertThat(app.getUpdateTime()).isAfter(old);
    }

    private static MockServerWebExchange exchange() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/modelgate/models/detail").build());
        exchange.getAttributes().put(TraceWebFilter.ATTR_TRACE_ID, "trace-test");
        return exchange;
    }
}
