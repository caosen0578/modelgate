package com.pab.ficc.ibp.modelgate.server.controller;
import com.pab.ficc.ibp.modelgate.server.constant.UrlConstant;
import com.pab.ficc.ibp.modelgate.server.admin.GatewayReportScope;

import com.pab.ficc.ibp.modelgate.server.domain.Result;
import com.pab.ficc.ibp.modelgate.server.domain.bo.AuditQueryBO;
import com.pab.ficc.ibp.modelgate.server.domain.bo.UsageQueryBO;
import com.pab.ficc.ibp.modelgate.server.domain.vo.HomeOverviewVO;
import com.pab.ficc.ibp.modelgate.server.domain.vo.UsageReportViews;
import com.pab.ficc.ibp.modelgate.server.common.AdminScheduler;
import com.pab.ficc.ibp.modelgate.server.domain.entity.AuditLogEntity;
import com.pab.ficc.ibp.modelgate.server.mapper.AuditLogMapper;
import com.pab.ficc.ibp.modelgate.server.service.AuditQueryService;
import com.pab.ficc.ibp.modelgate.server.service.HomeOverviewService;
import com.pab.ficc.ibp.modelgate.server.service.UsageStatsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.Map;

@Tag(name = "用量统计", description = "查询 API 调用量、Token 消耗、平均延迟、成功率汇总数据")
@RestController
@RequestMapping(UrlConstant.MG_STATS)
@RequiredArgsConstructor
public class UsageStatsController {

    private final AuditLogMapper auditLogMapper;
    private final AuditQueryService auditQueryService;
    private final UsageStatsService usageStatsService;
    private final HomeOverviewService homeOverviewService;

    @Operation(summary = "首页运行总览（自选上海自然日及等长前期对比，默认最近 30 个完整自然日）")
    @GetMapping(UrlConstant.HOME_OVERVIEW)
    public Mono<Result<HomeOverviewVO>> homeOverview(
            @RequestParam(name = "startDate", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam(name = "endDate", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            ServerHttpResponse response) {
        // 浏览器和代理不缓存响应。服务内部缓存聚合结果，行内网关仍逐请求验权。
        response.getHeaders().setCacheControl(CacheControl.noStore());
        return Mono.fromCallable(() -> homeOverviewService.homeOverview(startDate, endDate))
                // 历史审计聚合只能占用管理面专用小池，不能与业务转发共享 boundedElastic。
                .subscribeOn(AdminScheduler.get())
                .timeout(AdminScheduler.REQUEST_TIMEOUT)
                .map(Result::success);
    }

    @GetMapping("/model-usage")
    public Mono<Result<UsageReportViews.Report<UsageReportViews.Model>>> modelUsage(UsageQueryBO query) {
        return GatewayReportScope.read(visible -> {
            query.restrictTo(visible);
            return usageStatsService.modelUsage(query);
        }).subscribeOn(AdminScheduler.get())
                .timeout(AdminScheduler.REQUEST_TIMEOUT).map(Result::success);
    }

    @GetMapping("/user-usage")
    public Mono<Result<UsageReportViews.Report<UsageReportViews.User>>> userUsage(UsageQueryBO query, ServerHttpResponse response) {
        response.getHeaders().setCacheControl(CacheControl.noStore());
        return GatewayReportScope.read(visible -> {
            query.restrictTo(visible);
            return usageStatsService.userUsage(query);
        }).subscribeOn(AdminScheduler.get())
                .timeout(AdminScheduler.REQUEST_TIMEOUT).map(Result::success);
    }

    @GetMapping(value = "/model-usage", params = "format=csv")
    public Mono<ResponseEntity<byte[]>> exportModelUsage(UsageQueryBO query) {
        return GatewayReportScope.read(visible -> {
            query.restrictTo(visible);
            return csv("model-usage.csv", usageStatsService.exportModelUsage(query));
        })
                .subscribeOn(AdminScheduler.get()).timeout(AdminScheduler.REQUEST_TIMEOUT);
    }

    @GetMapping(value = "/user-usage", params = "format=csv")
    public Mono<ResponseEntity<byte[]>> exportUserUsage(UsageQueryBO query,
            @RequestParam(value = "detail", defaultValue = "false") boolean detail) {
        String filename = detail ? "user-usage-detail.csv" : "user-usage.csv";
        return GatewayReportScope.read(visible -> {
            query.restrictTo(visible);
            return csv(filename, usageStatsService.exportUserUsage(query, detail));
        })
                .subscribeOn(AdminScheduler.get()).timeout(AdminScheduler.REQUEST_TIMEOUT);
    }

    private static ResponseEntity<byte[]> csv(String filename, byte[] content) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .headers(headers -> headers.setContentDisposition(ContentDisposition.attachment().filename(filename).build()))
                .body(content);
    }

    @Operation(summary = "用量统计汇总（总请求数 / Token 消耗 / 平均延迟 / 成功率）")
    @GetMapping(UrlConstant.USAGE)
    public Mono<Result<Map<String, Object>>> usage(
            AuditQueryBO query,
            @Parameter(description = "开始日期（yyyy-MM-dd），默认近 30 天") @RequestParam(name = "start", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate start,
            @Parameter(description = "结束日期（yyyy-MM-dd），默认今天") @RequestParam(name = "end", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate end) {

        setDefaultDates(query, start, end);
        return GatewayReportScope.read(visible -> auditQueryService.applicationFilters(query, visible)
                        .map(filters -> {
                            if (query.getTrafficType() == null || query.getTrafficType().isBlank()) {
                                filters.eq(AuditLogEntity::getTrafficType, "model");
                            }
                            return buildStats(auditLogMapper.selectFilteredUsageStats(filters));
                        }).orElseGet(this::zeroStats))
                .subscribeOn(Schedulers.boundedElastic())
                .map(Result::success);
    }

    @GetMapping("/personal/usage")
    public Mono<Result<Map<String, Object>>> personalUsage(@RequestParam(value = "um", required = false) String um,
                                                           AuditQueryBO query) {
        setDefaultDates(query, null, null);
        return GatewayReportScope.read(visible -> auditQueryService.personalFilters(query, um, visible)
                        .map(filters -> buildStats(auditLogMapper.selectFilteredUsageStats(filters)))
                        .orElseGet(this::zeroStats))
                .subscribeOn(Schedulers.boundedElastic())
                .map(Result::success);
    }

    private static void setDefaultDates(AuditQueryBO query, LocalDate start, LocalDate end) {
        LocalDate today = LocalDate.now();
        if (query.getStartTime() == null) query.setStartTime((start != null ? start : today.minusDays(30)).atStartOfDay());
        if (query.getEndTime() == null) query.setEndTime((end != null ? end : today).atTime(LocalTime.MAX));
    }

    private Map<String, Object> buildStats(Map<String, Object> row) {
        long totalRequests = toLong(row.get("totalRequests"));
        long successCount = toLong(row.get("successCount"));

        Map<String, Object> result = new HashMap<>();
        result.put("totalRequests", totalRequests);
        result.put("totalInputTokens", toLong(row.get("totalInputTokens")));
        result.put("totalOutputTokens", toLong(row.get("totalOutputTokens")));
        result.put("avgLatencyMs", toDouble(row.get("avgLatencyMs")));
        result.put("successRate", totalRequests > 0 ? (double) successCount / totalRequests : 1.0);
        return result;
    }

    /** 成功率给 1.0 而非 0：0 次请求时"成功率 0%"会被误读成全部失败。与上面分母为 0 的处理一致。 */
    private Map<String, Object> zeroStats() {
        Map<String, Object> result = new HashMap<>();
        result.put("totalRequests", 0L);
        result.put("totalInputTokens", 0L);
        result.put("totalOutputTokens", 0L);
        result.put("avgLatencyMs", 0.0);
        result.put("successRate", 1.0);
        return result;
    }

    private long toLong(Object val) {
        if (val == null) return 0L;
        return ((Number) val).longValue();
    }

    private double toDouble(Object val) {
        if (val == null) return 0.0;
        return ((Number) val).doubleValue();
    }
}
