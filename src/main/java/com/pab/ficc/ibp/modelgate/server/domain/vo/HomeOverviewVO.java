package com.pab.ficc.ibp.modelgate.server.domain.vo;

import java.time.LocalDate;
import java.util.List;

/** 首页运行总览。起止日期为上海自然日，previous 为紧邻的等长前期。 */
public record HomeOverviewVO(LocalDate startDate, LocalDate endDate, Totals totals, Totals previous,
                             List<Daily> daily, List<ModelUsage> models) {

    public record Totals(long totalTokens, long requests, long activeApplications, long successfulRequests) {}

    public record Daily(LocalDate date, long totalTokens) {}

    public record ModelUsage(String modelId, String modelName, long totalTokens) {}
}
