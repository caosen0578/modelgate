package com.pab.ficc.ibp.modelgate.server.controller;

import com.pab.ficc.ibp.modelgate.server.constant.UrlConstant;
import com.pab.ficc.ibp.modelgate.server.domain.Result;
import com.pab.ficc.ibp.modelgate.server.service.GatewayConnectionTestService;
import com.pab.ficc.ibp.modelgate.server.service.GatewayConnectionTestService.TestResult;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/** 管理页通过同一管理入口发起模型业务连通测试。 */
@RestController
@RequiredArgsConstructor
public class GatewayConnectionTestController {
    private final GatewayConnectionTestService service;

    /** 仅接收模型标识及流式开关，业务 URL 和测试正文由服务端生成。 */
    public record TestInput(@NotBlank @Size(max = 64) String modelId, boolean stream) {}

    @Operation(summary = "通过真实模型业务入口测试接入应用凭证")
    @PostMapping(UrlConstant.APP_MODEL_CONNECTION_TEST)
    public Mono<Result<TestResult>> testApp(@RequestHeader(UrlConstant.MODEL_TEST_AUTH_HEADER) String authorization,
            @RequestBody @Valid TestInput input, ServerHttpRequest request, ServerHttpResponse response) {
        return test(input, authorization, request, response, false);
    }

    @Operation(summary = "通过真实模型业务入口测试个人凭证")
    @PostMapping(UrlConstant.PERSONAL_MODEL_CONNECTION_TEST)
    public Mono<Result<TestResult>> testPersonal(@RequestHeader(UrlConstant.MODEL_TEST_AUTH_HEADER) String authorization,
            @RequestBody @Valid TestInput input, ServerHttpRequest request, ServerHttpResponse response) {
        return test(input, authorization, request, response, true);
    }

    private Mono<Result<TestResult>> test(TestInput input, String authorization,
            ServerHttpRequest request, ServerHttpResponse response, boolean personal) {
        response.getHeaders().setCacheControl(CacheControl.noStore());
        return service.test(input.modelId(), input.stream(), authorization, request.getLocalAddress(), personal)
                .map(Result::success);
    }
}
