package com.pab.ficc.ibp.modelgate.server.domain.vo;

import java.time.LocalDate;
import java.util.List;

/** 首页运行总览。起止日期为上海自然日，previous 为紧邻的等长前期。 */
public record HomeOverviewVO(LocalDate startDate, LocalDate endDate, Totals totals, Totals previous,
                             List<Daily> daily, List<ModelUsage> models) {

    /** 同一统计期的 Token、请求和活跃应用合计。活跃应用按调用记录中的应用标识去重。 */
    public record Totals(long totalTokens, long requests, long activeApplications, long successfulRequests) {}

    /** 按上海自然日汇总的 Token，用于首页趋势图。 */
    public record Daily(LocalDate date, long totalTokens) {}

    /** 单个模型在所选统计期的 Token 用量。 */
    public record ModelUsage(String modelId, String modelName, long totalTokens) {}
}
