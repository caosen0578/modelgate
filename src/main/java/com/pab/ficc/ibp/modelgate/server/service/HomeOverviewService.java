package com.pab.ficc.ibp.modelgate.server.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.pab.ficc.ibp.modelgate.server.domain.bo.HomeOverviewPeriod;
import com.pab.ficc.ibp.modelgate.server.domain.vo.HomeOverviewVO;
import com.pab.ficc.ibp.modelgate.server.mapper.UsageStatsMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** 首页运行总览的自然日区间聚合和短时缓存，供管理面读取。 */
@Service
public class HomeOverviewService {
    private final UsageStatsMapper mapper;
    private final TransactionTemplate readTransaction;

    /**
     * 起止日期共同作为缓存键，默认周期在上海午夜自动换窗。
     * 缓存有大小和时效上限，同一周期的并发冷加载由 Caffeine 合并。
     */
    private final Cache<HomeOverviewPeriod, HomeOverviewVO> cache = Caffeine.newBuilder()
            .maximumSize(32)
            .expireAfterWrite(Duration.ofMinutes(5))
            .build();

    public HomeOverviewService(UsageStatsMapper mapper,
                               @Qualifier("tdsqlTransactionManager") PlatformTransactionManager transactionManager) {
        this.mapper = mapper;
        this.readTransaction = new TransactionTemplate(transactionManager);
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public HomeOverviewVO homeOverview(LocalDate startDate, LocalDate endDate) {
        return homeOverview(startDate, endDate, HomeOverviewPeriod.today());
    }

    /** 接收“今天”便于用固定日期验证自然日边界；生产入口始终传上海当前日期。 */
    HomeOverviewVO homeOverview(LocalDate startDate, LocalDate endDate, LocalDate today) {
        var period = HomeOverviewPeriod.resolve(startDate, endDate, today);
        return cache.get(period, this::loadInTransaction);
    }

    private HomeOverviewVO loadInTransaction(HomeOverviewPeriod period) {
        return Objects.requireNonNull(readTransaction.execute(status -> load(period)),
                "首页总览只读事务未返回结果");
    }

    private HomeOverviewVO load(HomeOverviewPeriod period) {
        LocalDate startDate = period.startDate();
        int days = period.days();
        var currentStart = period.startTime();
        var previousStart = currentStart.minusDays(days);
        var endExclusive = period.endExclusive();

        var row = mapper.homeOverviewTotals(previousStart, currentStart, endExclusive);
        var totals = new HomeOverviewVO.Totals(row.currentTokens(), row.currentRequests(),
                row.currentActiveApplications(), row.currentSuccessfulRequests());
        var previous = new HomeOverviewVO.Totals(row.previousTokens(), row.previousRequests(),
                row.previousActiveApplications(), row.previousSuccessfulRequests());

        Map<LocalDate, Long> tokensByDate = mapper.homeDailyTokens(currentStart, endExclusive, days).stream()
                .collect(Collectors.toMap(UsageStatsMapper.HomeDailyTokens::usageDate,
                        UsageStatsMapper.HomeDailyTokens::totalTokens));
        List<HomeOverviewVO.Daily> daily = IntStream.range(0, days)
                .mapToObj(offset -> {
                    LocalDate date = startDate.plusDays(offset);
                    return new HomeOverviewVO.Daily(date, tokensByDate.getOrDefault(date, 0L));
                })
                .toList();
        List<HomeOverviewVO.ModelUsage> models = mapper.homeTopModels(currentStart, endExclusive).stream()
                .limit(3)
                .map(model -> new HomeOverviewVO.ModelUsage(model.modelId(), model.modelName(), model.totalTokens()))
                .toList();
        return new HomeOverviewVO(startDate, period.endDate(), totals, previous, daily, models);
    }
}
