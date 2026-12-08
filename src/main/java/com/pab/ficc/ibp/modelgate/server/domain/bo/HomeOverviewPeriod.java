package com.pab.ficc.ibp.modelgate.server.domain.bo;

import com.pab.ficc.ibp.modelgate.server.common.BusinessException;
import com.pab.ficc.ibp.modelgate.server.common.ErrorCode;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

/** 首页与活跃应用明细共用的上海自然日口径。起止日均包含在内。 */
public record HomeOverviewPeriod(LocalDate startDate, LocalDate endDate) {
    private static final int DEFAULT_DAYS = 30;
    private static final int MAX_DAYS = 92;
    private static final LocalDate FIRST_DATABASE_DATE = LocalDate.of(1000, 1, 1);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    public static HomeOverviewPeriod resolve(LocalDate startDate, LocalDate endDate, LocalDate today) {
        if (startDate == null && endDate == null) {
            return new HomeOverviewPeriod(today.minusDays(DEFAULT_DAYS), today.minusDays(1));
        }
        if (startDate == null || endDate == null) {
            throw new BusinessException(ErrorCode.INVALID_PARAMETER, "请同时选择开始日期和结束日期");
        }
        long days = ChronoUnit.DAYS.between(startDate, endDate) + 1;
        // 汇总还会读取紧邻前期。限制两段扫描的长度，并保证前期起点可用 DATETIME 表示。
        if (days < 1 || days > MAX_DAYS || endDate.isAfter(today)
                || startDate.isBefore(FIRST_DATABASE_DATE.plusDays(days))) {
            throw new BusinessException(ErrorCode.INVALID_PARAMETER, "请选择截至今天且不超过 92 天的日期区间");
        }
        return new HomeOverviewPeriod(startDate, endDate);
    }

    public static LocalDate today() {
        return LocalDate.now(SHANGHAI);
    }

    public int days() {
        return (int) ChronoUnit.DAYS.between(startDate, endDate) + 1;
    }

    public LocalDateTime startTime() {
        return startDate.atStartOfDay();
    }

    public LocalDateTime endExclusive() {
        return endDate.plusDays(1).atStartOfDay();
    }
}
