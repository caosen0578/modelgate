package com.pab.ficc.ibp.modelgate.server.domain.vo;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorConfigMapper.CollectorState;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorConfigMapper.ModelOption;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorConfiguration.Global;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorSettings.MetricNames;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 管理接口使用脱敏视图，端点只返回是否配置鉴权。 */
public record ModelMonitorAdminView(long revision, Long updatedAt, String updatedBy, boolean legacyInvalid, Global settings,
                                    List<DeploymentView> deployments, List<ModelOption> models, CollectorState collector) {
    public record DeploymentView(String id, String modelId, String name, long effectiveFrom, Long effectiveUntil,
                                 Long configuredUntil, MetricNames metrics, List<EndpointView> endpoints) {}

    public record EndpointView(String id, String name, String coverage, String url, Map<String, String> labels,
                               boolean hasBearerToken) {}

    public record SaveSettings(Long revision, Global settings) {}

    public record ReleaseDeployment(Long revision, String modelId, String name, String sourceId, boolean replaceScheduled,
                                   Instant effectiveFrom, Instant effectiveUntil, MetricNames metrics,
                                   List<EndpointInput> endpoints) {}

    public record EndpointInput(String id, String name, String coverage, String url, Map<String, String> labels,
                                boolean keepBearerToken,
                                @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String bearerToken) {}

    public record EndDeployment(Long revision, String id) {}
}
