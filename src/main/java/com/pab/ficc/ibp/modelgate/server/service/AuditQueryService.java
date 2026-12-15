package com.pab.ficc.ibp.modelgate.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pab.ficc.ibp.modelgate.server.admin.GatewayReportScope;
import com.pab.ficc.ibp.modelgate.server.common.BusinessException;
import com.pab.ficc.ibp.modelgate.server.common.ErrorCode;
import com.pab.ficc.ibp.modelgate.server.domain.bo.AuditQueryBO;
import com.pab.ficc.ibp.modelgate.server.domain.entity.AuditLogEntity;
import com.pab.ficc.ibp.modelgate.server.mapper.AuditLogMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class AuditQueryService {
    private final AppScopeResolver appScopeResolver;

    public Optional<LambdaQueryWrapper<AuditLogEntity>> applicationFilters(AuditQueryBO query, GatewayReportScope.View visible) {
        // 系统接入日志在网关库只有应用身份，无法用 UM 授权时仅供全量运维查看。
        if (!visible.all()) return Optional.empty();
        var scope = appScopeResolver.resolve(query.getAppId(), query.getAppCode());
        if (scope.matchNothing()) return Optional.empty();
        return Optional.of(commonFilters(query)
                .apply(AuditLogMapper.SYSTEM_AUDIT_SCOPE)
                .eq(scope.eqAppId() != null, AuditLogEntity::getAppId, scope.eqAppId())
                .in(scope.inAppIds() != null, AuditLogEntity::getAppId, scope.inAppIds())
                .eq(query.isModelCallsOnly() || hasText(query.getTrafficType()), AuditLogEntity::getTrafficType,
                        query.isModelCallsOnly() ? "model" : query.getTrafficType())
                .eq(hasText(query.getServiceId()), AuditLogEntity::getServiceId, query.getServiceId()));
    }

    public Optional<LambdaQueryWrapper<AuditLogEntity>> personalFilters(AuditQueryBO query, String um, GatewayReportScope.View visible) {
        if (!hasText(um)) {
            LocalDate today = LocalDate.now();
            if (query.getStartTime() == null) query.setStartTime(today.minusDays(30).atStartOfDay());
            if (query.getEndTime() == null) query.setEndTime(today.atTime(LocalTime.MAX));
        }
        if (hasText(um) && !visible.includes(um)) return Optional.empty();
        var filters = commonFilters(query).eq(AuditLogEntity::getTrafficType, "model");
        visible.restrictPersonalApps(filters);
        if (!hasText(um)) return Optional.of(filters.apply(AuditLogMapper.PERSONAL_AUDIT_SCOPE));
        var user = appScopeResolver.findPersonalByUm(um);
        return user == null ? Optional.empty() : Optional.of(filters.eq(AuditLogEntity::getAppId, user.getAppId()));
    }

    private LambdaQueryWrapper<AuditLogEntity> commonFilters(AuditQueryBO q) {
        if (q.getStartTime() != null && q.getEndTime() != null && q.getStartTime().isAfter(q.getEndTime())) {
            throw new BusinessException(ErrorCode.INVALID_PARAMETER, "开始时间必须早于或等于结束时间");
        }
        return new LambdaQueryWrapper<AuditLogEntity>()
                .ne(q.isModelCallsOnly(), AuditLogEntity::getModelId, "")
                .eq(hasText(q.getModelId()), AuditLogEntity::getModelId, q.getModelId())
                .in(!CollectionUtils.isEmpty(q.getModelIds()), AuditLogEntity::getModelId, q.getModelIds())
                .eq(q.getStatus() != null, AuditLogEntity::getHttpStatus, q.getStatus())
                .and(q.isFailedOnly(), status -> status.ge(AuditLogEntity::getHttpStatus, 400)
                        .or().isNull(AuditLogEntity::getHttpStatus))
                .eq(hasText(q.getTraceId()), AuditLogEntity::getTraceId, q.getTraceId())
                .ge(q.getStartTime() != null, AuditLogEntity::getCreateTime, q.getStartTime())
                .le(q.getEndTime() != null, AuditLogEntity::getCreateTime, q.getEndTime());
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
