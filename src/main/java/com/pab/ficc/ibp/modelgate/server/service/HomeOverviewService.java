package com.pab.ficc.ibp.modelgate.server.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.pab.ficc.ibp.modelgate.server.domain.vo.HomeOverviewVO;
import com.pab.ficc.ibp.modelgate.server.mapper.UsageStatsMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** 首页运行总览的固定窗口查询与短时缓存，不参与模型转发主链。 */
@Service
public class HomeOverviewService {
    private static final int DAYS = 30;
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final UsageStatsMapper mapper;
    private final TransactionTemplate readTransaction;

    /**
     * 首页每次进入都会读取。日期 key 让上海午夜自然换窗，最大两项覆盖午夜前后且严格有界。
     * 缓存放在事务外层：命中时不获取数据库连接，同一 key 的并发冷加载由 Caffeine 合并。
     */
    private final Cache<LocalDate, HomeOverviewVO> cache = Caffeine.newBuilder()
            .maximumSize(2)
            .expireAfterWrite(Duration.ofMinutes(5))
            .build();

    public HomeOverviewService(UsageStatsMapper mapper,
                               @Qualifier("tdsqlTransactionManager") PlatformTransactionManager transactionManager) {
        this.mapper = mapper;
        this.readTransaction = new TransactionTemplate(transactionManager);
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    public HomeOverviewVO homeOverview() {
        return homeOverview(LocalDate.now(SHANGHAI));
    }

    /** 接收“今天”便于用固定日期验证自然日边界；生产入口始终传上海当前日期。 */
    HomeOverviewVO homeOverview(LocalDate today) {
        LocalDate endDate = today.minusDays(1);
        return cache.get(endDate, this::loadInTransaction);
    }

    private HomeOverviewVO loadInTransaction(LocalDate endDate) {
        return Objects.requireNonNull(readTransaction.execute(status -> load(endDate)),
                "首页总览只读事务未返回结果");
    }

    private HomeOverviewVO load(LocalDate endDate) {
        LocalDate startDate = endDate.minusDays(DAYS - 1L);
        LocalDate previousStartDate = startDate.minusDays(DAYS);
        LocalDateTime currentStart = startDate.atStartOfDay();
        LocalDateTime endExclusive = endDate.plusDays(1).atStartOfDay();

        var row = mapper.homeOverviewTotals(previousStartDate.atStartOfDay(), currentStart, endExclusive);
        var totals = new HomeOverviewVO.Totals(row.currentTokens(), row.currentRequests(),
                row.currentActiveApplications(), row.currentSuccessfulRequests());
        var previous = new HomeOverviewVO.Totals(row.previousTokens(), row.previousRequests(),
                row.previousActiveApplications(), row.previousSuccessfulRequests());

        Map<LocalDate, Long> tokensByDate = mapper.homeDailyTokens(currentStart, endExclusive).stream()
                .collect(Collectors.toMap(UsageStatsMapper.HomeDailyTokens::usageDate,
                        UsageStatsMapper.HomeDailyTokens::totalTokens));
        List<HomeOverviewVO.Daily> daily = IntStream.range(0, DAYS)
                .mapToObj(offset -> {
                    LocalDate date = startDate.plusDays(offset);
                    return new HomeOverviewVO.Daily(date, tokensByDate.getOrDefault(date, 0L));
                })
                .toList();
        List<HomeOverviewVO.ModelUsage> models = mapper.homeTopModels(currentStart, endExclusive).stream()
                .limit(3)
                .map(model -> new HomeOverviewVO.ModelUsage(model.modelId(), model.modelName(), model.totalTokens()))
                .toList();
        return new HomeOverviewVO(startDate, endDate, totals, previous, daily, models);
    }
}
