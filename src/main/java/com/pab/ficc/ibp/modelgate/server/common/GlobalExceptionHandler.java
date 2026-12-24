package com.pab.ficc.ibp.modelgate.server.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.crypto.CryptoService;
import com.pab.ficc.ibp.modelgate.server.domain.Result;
import com.pab.ficc.ibp.modelgate.server.filter.TraceWebFilter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.web.reactive.error.ErrorWebExceptionHandler;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.support.WebExchangeBindException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.stream.Collectors;

/** 对应用异常保留可操作的业务原因。完整异常与响应使用同一 TraceID。 */
@Slf4j
@Order(-2)
@Component
@RequiredArgsConstructor
public class GlobalExceptionHandler implements ErrorWebExceptionHandler {
    private final ObjectMapper objectMapper;

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable error) {
        var response = exchange.getResponse();
        if (response.isCommitted()) return Mono.error(error);

        String traceId = Objects.toString(exchange.getAttribute(TraceWebFilter.ATTR_TRACE_ID), "");
        if (traceId.isEmpty()) traceId = TraceContext.generate();
        Failure failure = describe(error);
        String method = exchange.getRequest().getMethod().name();
        String path = exchange.getRequest().getURI().getPath();
        if (failure.status().is5xxServerError()) {
            log.error("[ModelGate] 请求失败 traceId={} method={} path={} status={} code={}",
                    traceId, method, path, failure.status().value(), failure.code(), error);
        } else {
            log.warn("[ModelGate] 请求被拒绝 traceId={} method={} path={} status={} code={} reason={}",
                    traceId, method, path, failure.status().value(), failure.code(), failure.message());
        }

        Result<?> result = Result.fail(failure.code(), failure.message());
        result.setRequestId(traceId);
        result.setLogTraceId(traceId);
        response.setStatusCode(failure.status());
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        response.getHeaders().set(TraceContext.HEADER_TRACE_ID, traceId);
        byte[] bytes;
        try {
            bytes = objectMapper.writeValueAsBytes(result);
        } catch (JsonProcessingException exception) {
            log.error("[ModelGate] 生成错误响应失败 traceId={}", traceId, exception);
            response.setStatusCode(HttpStatus.INTERNAL_SERVER_ERROR);
            bytes = "{\"resultCode\":\"500\",\"resultMessage\":\"模型网关无法生成响应，请提供排查编号联系管理员\"}"
                    .getBytes(StandardCharsets.UTF_8);
        }
        return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
    }

    private static Failure describe(Throwable error) {
        if (error instanceof WebExchangeBindException binding) {
            String fields = binding.getFieldErrors().stream().limit(3).map(field ->
                    field.isBindingFailure() ? "参数 " + field.getField() + " 格式不正确"
                            : "参数 " + field.getField() + " " + Objects.toString(field.getDefaultMessage(), "未通过校验"))
                    .collect(Collectors.joining("，"));
            return failure(HttpStatus.BAD_REQUEST, StringUtils.hasText(fields) ? fields : "请求参数校验失败");
        }
        if (error instanceof ServerWebInputException input) {
            String field = requestField(input);
            return failure(HttpStatus.BAD_REQUEST, field == null ? "请求参数或请求体格式不正确" : "参数 " + field + " 格式不正确");
        }
        if (error instanceof ResponseStatusException status) {
            String message = StringUtils.hasText(status.getReason()) ? status.getReason() : "模型网关无法处理本次请求";
            return new Failure(status.getStatusCode(), String.valueOf(status.getStatusCode().value()), message);
        }
        if (error instanceof BusinessException business) {
            int code = business.getErrorCode().getCode();
            var http = HttpStatus.resolve(code);
            return new Failure(http == null ? HttpStatus.BAD_REQUEST : http, String.valueOf(code), business.getMessage());
        }
        if (error instanceof CryptoService.CryptoException) {
            return new Failure(HttpStatus.BAD_REQUEST, String.valueOf(ErrorCode.INVALID_PARAMETER.getCode()),
                    "凭证无法解密，请核对服务密钥配置或重新保存凭证");
        }
        if (error instanceof DuplicateKeyException) {
            return failure(HttpStatus.CONFLICT, "相同记录已存在，请刷新列表后重试");
        }
        if (error instanceof QueryTimeoutException) {
            return failure(HttpStatus.SERVICE_UNAVAILABLE, "模型网关数据查询超时，请缩小查询范围后重试");
        }
        if (error instanceof DataAccessResourceFailureException) {
            return failure(HttpStatus.SERVICE_UNAVAILABLE, "模型网关数据库暂不可用，请稍后重试");
        }
        return failure(HttpStatus.INTERNAL_SERVER_ERROR, "模型网关处理失败，请提供排查编号联系管理员");
    }

    /** 提取字段名称供交互使用，避免将请求原值或底层解析异常送进页面。 */
    private static String requestField(ServerWebInputException input) {
        for (Throwable cause = input.getCause(); cause != null && cause != cause.getCause(); cause = cause.getCause()) {
            if (cause instanceof JsonMappingException mapping && !mapping.getPath().isEmpty()) {
                String field = mapping.getPath().get(mapping.getPath().size() - 1).getFieldName();
                return field != null && field.matches("[A-Za-z0-9_]{1,80}") ? field : null;
            }
        }
        var parameter = input.getMethodParameter();
        return parameter == null ? null : parameter.getParameterName();
    }

    private static Failure failure(HttpStatus status, String message) {
        return new Failure(status, String.valueOf(status.value()), message);
    }

    private record Failure(HttpStatusCode status, String code, String message) {}
}
