package com.pab.ficc.ibp.modelgate.server.service;

import com.pab.ficc.ibp.modelgate.server.common.AppSubject;
import com.pab.ficc.ibp.modelgate.server.common.BusinessException;
import com.pab.ficc.ibp.modelgate.server.common.ErrorCode;
import com.pab.ficc.ibp.modelgate.server.common.PageSupport;
import com.pab.ficc.ibp.modelgate.server.domain.bo.UsageQueryBO;
import com.pab.ficc.ibp.modelgate.server.domain.vo.UsageReportViews.Amount;
import com.pab.ficc.ibp.modelgate.server.domain.vo.UsageReportViews.Application;
import com.pab.ficc.ibp.modelgate.server.domain.vo.UsageReportViews.Breakdown;
import com.pab.ficc.ibp.modelgate.server.domain.vo.UsageReportViews.Comparison;
import com.pab.ficc.ibp.modelgate.server.domain.vo.UsageReportViews.Dashboard;
import com.pab.ficc.ibp.modelgate.server.domain.vo.UsageReportViews.Model;
import com.pab.ficc.ibp.modelgate.server.domain.vo.UsageReportViews.Report;
import com.pab.ficc.ibp.modelgate.server.domain.vo.UsageReportViews.UnassignedReason;
import com.pab.ficc.ibp.modelgate.server.domain.vo.UsageReportViews.User;
import com.pab.ficc.ibp.modelgate.server.mapper.UsageStatsMapper;
import com.pab.ficc.ibp.modelgate.server.mapper.UsageStatsMapper.UserTotals;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ToLongFunction;

@Service
@RequiredArgsConstructor
public class UsageStatsService {
    private static final Amount ZERO = new Amount(0, 0, 0, 0, 0, 0);
    private static final String PERSONAL_KEY = "personal-key";
    private static final String CODEBUDDY = "codebuddy";
    private static final Map<String, ToLongFunction<Amount>> USAGE_SORT_FIELDS = Map.of(
            "requests", Amount::requests,
            "inputTokens", Amount::inputTokens,
            "outputTokens", Amount::outputTokens,
            "totalTokens", Amount::getTotalTokens,
            "upstreamTokens", Amount::upstreamTokens,
            "estimatedTokens", Amount::estimatedTokens,
            "missingTokenRequests", Amount::missingTokenRequests
    );
    private final UsageStatsMapper mapper;
    private final CodeBuddyUsageIdentity identities;

    @Transactional(transactionManager = "tdsqlTransactionManager", readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report<Model> modelUsage(UsageQueryBO query) {
        PageSupport.validate(query, "用量统计");
        var rows = modelRows(query);
        var totals = rows.stream().map(Model::usage).reduce(ZERO, Amount::plus);
        return report(query, rows, totals, List.of(), query.isDashboard() ? modelDashboard(query) : null);
    }

    public Report<User> userUsage(UsageQueryBO query) {
        PageSupport.validate(query, "用量统计");
        var usage = userRows(query);
        var totals = usage.users().stream().map(User::usage).reduce(ZERO, Amount::plus);
        return report(query, usage.users(), totals, usage.unassigned(), null);
    }

    private Dashboard modelDashboard(UsageQueryBO query) {
        var start = query.getStartTime();
        var end = query.getEndTime();
        long days = ChronoUnit.DAYS.between(start.toLocalDate(), end.toLocalDate()) + 1;
        var previousQuery = new UsageQueryBO();
        previousQuery.setStartTime(start.minusDays(days));
        previousQuery.setEndTime(end.minusDays(days));
        previousQuery.setAppId(query.getAppId());
        previousQuery.setModelId(query.getModelId());
        previousQuery.setModelIds(query.getModelIds());
        previousQuery.restrictTo(query.getVisible());
        var previousTotals = mapper.previousTotals(previousQuery);
        var previous = new Comparison(previousQuery.getStartTime(), previousQuery.getEndTime(), previousTotals.requests(),
                previousTotals.tokens(), previousTotals.activeCount(), previousTotals.activeApplications(),
                mapper.dailyUsage(previousQuery, days));
        var applications = mapper.applicationUsage(query);
        return new Dashboard(start, end, mapper.dailyUsage(query, days),
                applications.isEmpty() ? 0 : applications.get(0).activeApplications(),
                applications.stream().map(app -> new Application(app.appId(), app.tokens())).toList(), previous);
    }

    public byte[] exportModelUsage(UsageQueryBO query) {
        return UsageReportCsv.models(modelRows(query));
    }

    public byte[] exportUserUsage(UsageQueryBO query, boolean detail) {
        return UsageReportCsv.users(userRows(query).users(), detail);
    }

    private List<Model> modelRows(UsageQueryBO query) {
        validateDates(query);
        var order = usageOrder(query, "modelId", Model::modelId, Model::usage);
        return mapper.modelUsage(query).stream()
                .map(row -> new Model(row.modelId(), row.amount()))
                .sorted(order)
                .toList();
    }

    private UserRows userRows(UsageQueryBO query) {
        validateDates(query);
        var order = usageOrder(query, "um", User::um, User::usage);
        String selectedUm = query.getUm() == null || query.getUm().isBlank() ? null : AppSubject.normalizeUm(query.getUm());
        if (query.getSource() != null && !query.getSource().isBlank()
                && !Set.of(PERSONAL_KEY, CODEBUDDY).contains(query.getSource())) {
            throw new BusinessException(ErrorCode.INVALID_PARAMETER, "人员用量来源不正确");
        }

        var groups = mapper.userUsage(query, identities.appIds());
        var codeBuddyUsers = identities.resolve(groups.stream().filter(row -> row.personUm() == null)
                .map(UserTotals::codebuddyUserId).filter(Objects::nonNull).distinct().toList());
        Map<String, Map<BreakdownKey, Amount>> users = new HashMap<>();
        Map<String, Amount> unassigned = new HashMap<>();
        for (var group : groups) {
            boolean personalKey = group.personUm() != null;
            String um = personalKey ? group.personUm().toUpperCase(Locale.ROOT)
                    : (group.codebuddyUserId() == null ? null : codeBuddyUsers.get(group.codebuddyUserId()));
            if (selectedUm != null && !selectedUm.equals(um)) continue;
            if (query.getVisible() != null && !query.getVisible().includes(um)) continue;
            if (um == null || um.isBlank()) {
                String reason;
                if (personalKey) reason = "MISSING_PERSON_UM";
                else if (group.codebuddyUserId() == null) reason = "MISSING_UUID";
                else reason = identities.mappingConfigured() ? "MISSING_MAPPING" : "MAPPING_NOT_CONFIGURED";
                unassigned.merge(reason, group.amount(), Amount::plus);
                continue;
            }
            var key = new BreakdownKey(group.modelId(), personalKey ? PERSONAL_KEY : CODEBUDDY);
            users.computeIfAbsent(um, ignored -> new HashMap<>()).merge(key, group.amount(), Amount::plus);
        }

        var rows = users.entrySet().stream().map(entry -> user(entry.getKey(), entry.getValue()))
                .sorted(order)
                .toList();
        var reasons = unassigned.entrySet().stream()
                .map(entry -> new UnassignedReason(entry.getKey(), entry.getValue().requests(),
                        entry.getValue().getTotalTokens()))
                .sorted(Comparator.comparingLong(UnassignedReason::requests).reversed().thenComparing(UnassignedReason::reason))
                .toList();
        return new UserRows(rows, reasons);
    }

    private static <T> Comparator<T> usageOrder(UsageQueryBO query, String idField, Function<T, String> id,
                                                 Function<T, Amount> usage) {
        String field = query.getSortBy();
        String direction = query.getSortOrder();
        if (field == null && direction == null) {
            field = "totalTokens";
            direction = "descending";
        }
        boolean descending = "descending".equals(direction);
        if (!descending && !"ascending".equals(direction)) {
            throw new BusinessException(ErrorCode.INVALID_PARAMETER, "用量排序方向不正确");
        }
        Comparator<T> byId = Comparator.comparing(id);
        if (idField.equals(field)) return descending ? byId.reversed() : byId;

        var metric = field == null ? null : USAGE_SORT_FIELDS.get(field);
        if (metric == null) throw new BusinessException(ErrorCode.INVALID_PARAMETER, "用量排序字段不正确");
        Comparator<T> byMetric = Comparator.comparingLong(row -> metric.applyAsLong(usage.apply(row)));
        return (descending ? byMetric.reversed() : byMetric).thenComparing(byId);
    }

    private static User user(String um, Map<BreakdownKey, Amount> groups) {
        var models = groups.entrySet().stream()
                .map(entry -> new Breakdown(entry.getKey().modelId(), entry.getKey().source(), entry.getValue()))
                .sorted(Comparator.comparing(Breakdown::modelId).thenComparing(Breakdown::source))
                .toList();
        return new User(um, models.stream().map(Breakdown::usage).reduce(ZERO, Amount::plus), models);
    }

    private <T> Report<T> report(UsageQueryBO query, List<T> rows, Amount totals, List<UnassignedReason> unassigned,
                                 Dashboard dashboard) {
        long page = query.getPageIndex() - 1;
        long size = query.getPageSize();
        int first = page > rows.size() / size ? rows.size() : (int) (page * size);
        int last = (int) Math.min(rows.size(), first + size);
        return new Report<>(rows.subList(first, last), rows.size(), totals, identities.mappingConfigured(),
                unassigned.stream().mapToLong(UnassignedReason::requests).sum(),
                unassigned.stream().mapToLong(UnassignedReason::tokens).sum(), unassigned, dashboard);
    }

    private static void validateDates(UsageQueryBO query) {
        LocalDateTime now = LocalDateTime.now();
        if (query.getStartTime() == null) query.setStartTime(now.toLocalDate().minusDays(30).atStartOfDay());
        if (query.getEndTime() == null) query.setEndTime(now);
        if (query.getStartTime().isAfter(query.getEndTime())) {
            throw new BusinessException(ErrorCode.INVALID_PARAMETER, "统计开始时间必须早于或等于结束时间");
        }
    }

    private record BreakdownKey(String modelId, String source) {}
    private record UserRows(List<User> users, List<UnassignedReason> unassigned) {}
}
