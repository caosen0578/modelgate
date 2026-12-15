package com.pab.ficc.ibp.modelgate.server.controller;

import com.pab.ficc.ibp.modelgate.server.constant.UrlConstant;
import com.pab.ficc.ibp.modelgate.server.admin.GatewayReportScope;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorView;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorQueryService;
import com.pab.ficc.ibp.modelgate.server.common.BusinessException;
import com.pab.ficc.ibp.modelgate.server.common.ErrorCode;
import com.pab.ficc.ibp.modelgate.server.domain.Result;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.annotation.PreDestroy;
import org.springframework.http.CacheControl;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;

/** 独立的管理查询，不影响报文详情和转发链的响应。 */
@RestController
@RequestMapping(UrlConstant.MG_PAYLOAD)
public class PayloadModelStatusController {
    private final ModelMonitorQueryService monitor;
    private final GatewayReportScope reportScope;
    private final Scheduler scheduler = Schedulers.newBoundedElastic(2, 12, "mg-model-monitor-read");

    public PayloadModelStatusController(ModelMonitorQueryService monitor, GatewayReportScope reportScope) {
        this.monitor = monitor;
        this.reportScope = reportScope;
    }

    @Operation(summary = "查看应用报文的模型状态")
    @GetMapping(UrlConstant.PAYLOAD_MODEL_STATUS)
    public Mono<Result<ModelMonitorView>> application(@RequestParam("id") long id,
            @RequestParam(name = "current", defaultValue = "false") boolean current, ServerHttpResponse response) {
        return read(id, null, current, response);
    }

    @Operation(summary = "查看个人报文的模型状态")
    @GetMapping(UrlConstant.PAYLOAD_PERSONAL_MODEL_STATUS)
    public Mono<Result<ModelMonitorView>> personal(@RequestParam("id") long id, @RequestParam("um") String um,
            @RequestParam(name = "current", defaultValue = "false") boolean current, ServerHttpResponse response) {
        if (um.isBlank()) return Mono.error(new BusinessException(ErrorCode.INVALID_PARAMETER, "UM 不能为空"));
        return read(id, um, current, response);
    }

    private Mono<Result<ModelMonitorView>> read(long id, String um, boolean current, ServerHttpResponse response) {
        response.getHeaders().setCacheControl(CacheControl.noStore());
        if (id <= 0) return Mono.error(new BusinessException(ErrorCode.INVALID_PARAMETER, "报文 ID 无效"));
        return GatewayReportScope.read(visible -> {
                    if (um != null && !visible.includes(um)) throw GatewayReportScope.denied();
                    reportScope.requirePayload(visible, id);
                    return monitor.lookup(id, um, current);
                })
                .subscribeOn(scheduler)
                .timeout(Duration.ofSeconds(6))
                .map(Result::success);
    }

    @PreDestroy
    void close() {
        scheduler.dispose();
    }
}
