package com.pab.ficc.ibp.modelgate.server.service;

import com.pab.ficc.ibp.modelgate.server.common.BusinessException;
import com.pab.ficc.ibp.modelgate.server.mapper.UsageStatsMapper;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HomeOverviewServiceTest {

    @Test
    void usesTwoCompleteThirtyDayWindowsFillsMissingDaysAndReusesCache() {
        UsageStatsMapper mapper = mock(UsageStatsMapper.class);
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());

        LocalDate today = LocalDate.of(2026, 12, 6);
        LocalDateTime previousStart = LocalDate.of(2026, 10, 7).atStartOfDay();
        LocalDateTime currentStart = LocalDate.of(2026, 11, 6).atStartOfDay();
        LocalDateTime endExclusive = today.atStartOfDay();

        when(mapper.homeOverviewTotals(previousStart, currentStart, endExclusive))
                .thenReturn(new UsageStatsMapper.HomeOverviewTotals(
                        10, 100, 3, 8,
                        6, 60, 2, 5));
        when(mapper.homeDailyTokens(currentStart, endExclusive, 30)).thenReturn(List.of(
                new UsageStatsMapper.HomeDailyTokens(LocalDate.of(2026, 11, 6), 11),
                new UsageStatsMapper.HomeDailyTokens(LocalDate.of(2026, 11, 20), 22),
                new UsageStatsMapper.HomeDailyTokens(LocalDate.of(2026, 12, 5), 33)
        ));
        when(mapper.homeTopModels(currentStart, endExclusive)).thenReturn(List.of(
                new UsageStatsMapper.HomeModelTokens("model-a", "模型甲", 40),
                new UsageStatsMapper.HomeModelTokens("model-b", "模型乙", 30),
                new UsageStatsMapper.HomeModelTokens("legacy-model", "legacy-model", 20),
                // Mapper SQL 已有 LIMIT 3；Service 再限一次，防止未来 Mapper 改动扩大首页响应。
                new UsageStatsMapper.HomeModelTokens("unexpected-fourth", "不应返回", 10)
        ));

        HomeOverviewService service = new HomeOverviewService(mapper, transactionManager);
        var first = service.homeOverview(null, null, today);

        assertEquals(LocalDate.of(2026, 11, 6), first.startDate());
        assertEquals(LocalDate.of(2026, 12, 5), first.endDate());
        assertEquals(100, first.totals().totalTokens());
        assertEquals(10, first.totals().requests());
        assertEquals(3, first.totals().activeApplications());
        assertEquals(8, first.totals().successfulRequests());
        assertEquals(60, first.previous().totalTokens());
        assertEquals(6, first.previous().requests());
        assertEquals(2, first.previous().activeApplications());
        assertEquals(5, first.previous().successfulRequests());

        assertEquals(30, first.daily().size());
        assertEquals(LocalDate.of(2026, 11, 6), first.daily().get(0).date());
        assertEquals(11, first.daily().get(0).totalTokens());
        assertEquals(LocalDate.of(2026, 11, 7), first.daily().get(1).date());
        assertEquals(0, first.daily().get(1).totalTokens());
        assertEquals(LocalDate.of(2026, 11, 20), first.daily().get(14).date());
        assertEquals(22, first.daily().get(14).totalTokens());
        assertEquals(LocalDate.of(2026, 12, 5), first.daily().get(29).date());
        assertEquals(33, first.daily().get(29).totalTokens());

        assertEquals(3, first.models().size());
        assertEquals("model-a", first.models().get(0).modelId());
        assertEquals("模型甲", first.models().get(0).modelName());
        assertEquals(40, first.models().get(0).totalTokens());
        assertEquals("legacy-model", first.models().get(2).modelName());

        // 同一个上海自然日再次打开首页：复用同一结果，不开启事务、不占连接、不重复扫审计表。
        var second = service.homeOverview(null, null, today);
        assertSame(first, second);
        verify(transactionManager, times(1)).getTransaction(any(TransactionDefinition.class));
        verify(transactionManager, times(1)).commit(any());
        verify(mapper, times(1)).homeOverviewTotals(previousStart, currentStart, endExclusive);
        verify(mapper, times(1)).homeDailyTokens(currentStart, endExclusive, 30);
        verify(mapper, times(1)).homeTopModels(currentStart, endExclusive);
    }

    @Test
    void comparesAnEqualLengthPreviousPeriodAndCachesByBothDates() {
        var mapper = mock(UsageStatsMapper.class);
        var transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(call -> new SimpleTransactionStatus());
        when(mapper.homeOverviewTotals(any(), any(), any()))
                .thenReturn(new UsageStatsMapper.HomeOverviewTotals(0, 0, 0, 0, 0, 0, 0, 0));
        var today = LocalDate.of(2026, 12, 6);
        var start = today.minusDays(34);
        var endExclusive = today.plusDays(1).atStartOfDay();
        when(mapper.homeDailyTokens(start.atStartOfDay(), endExclusive, 35))
                .thenReturn(List.of(new UsageStatsMapper.HomeDailyTokens(today, 515)));

        var service = new HomeOverviewService(mapper, transactionManager);
        var custom = service.homeOverview(start, today, today);
        assertEquals(35, custom.daily().size());
        assertEquals(515, custom.daily().get(34).totalTokens());
        assertSame(custom, service.homeOverview(start, today, today));
        verify(mapper).homeOverviewTotals(start.minusDays(35).atStartOfDay(), start.atStartOfDay(), endExclusive);
        assertEquals(1, service.homeOverview(today, today, today).daily().size());
        verify(mapper).homeOverviewTotals(today.minusDays(1).atStartOfDay(), today.atStartOfDay(), endExclusive);

        assertThrows(BusinessException.class, () -> service.homeOverview(start, null, today));
        assertThrows(BusinessException.class, () -> service.homeOverview(today, start, today));
        assertThrows(BusinessException.class, () -> service.homeOverview(start, today.plusDays(1), today));
        assertThrows(BusinessException.class, () -> service.homeOverview(today.minusDays(92), today, today));
        verify(transactionManager, times(2)).getTransaction(any(TransactionDefinition.class));
    }
}
