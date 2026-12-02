package com.pab.ficc.ibp.modelgate.server.service.monitor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.common.BusinessException;
import com.pab.ficc.ibp.modelgate.server.common.ErrorCode;
import com.pab.ficc.ibp.modelgate.server.crypto.CryptoService;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView.DeploymentView;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView.EndpointInput;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView.EndpointView;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView.EndDeployment;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView.ReleaseDeployment;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView.SaveSettings;
import com.pab.ficc.ibp.modelgate.server.mapper.ModelMonitorConfigMapper;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorSettings.Deployment;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorSettings.Endpoint;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

/** 每个进程只持有一份已验证的配置。发布用数据库版本核对，查询和采集直接读取内存。 */
@Service
@Slf4j
public class ModelMonitorConfigurationService {
    private final ModelMonitorConfigMapper mapper;
    private final CryptoService crypto;
    private final ObjectMapper json;
    private final Snapshot legacy;
    private final AtomicReference<Snapshot> active = new AtomicReference<>();
    private boolean refreshFailed;
    private long retryAtNanos;

    public ModelMonitorConfigurationService(ModelMonitorConfigMapper mapper, CryptoService crypto,
                                            ObjectMapper json, Environment environment) {
        this.mapper = mapper;
        this.crypto = crypto;
        this.json = json;
        legacy = loadLegacy(environment);
    }

    public Snapshot current() {
        return active.get();
    }

    @Scheduled(initialDelay = 0, fixedDelay = 2000, scheduler = "modelMonitorRefreshScheduler")
    public void refresh() {
        if (refreshFailed && System.nanoTime() < retryAtNanos) return;
        try {
            latest();
            if (refreshFailed) log.info("[ModelMonitor] 配置同步恢复");
            refreshFailed = false;
        } catch (RuntimeException error) {
            if (!refreshFailed) {
                var installed = current();
                log.warn("[ModelMonitor] 配置同步失败，已加载版本={}，异常类型={}，SQLState={}",
                        installed == null ? "无" : installed.revision(), error.getClass().getSimpleName(), sqlState(error));
            }
            refreshFailed = true;
            retryAtNanos = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        }
    }

    public ModelMonitorAdminView overview(boolean statusOnly) {
        try {
            var snapshot = latest();
            List<DeploymentView> deployments = List.of();
            if (!statusOnly) {
                var configured = snapshot.configuration().deployments();
                deployments = snapshot.settings().deployments().stream()
                        .sorted(Comparator.comparing(Deployment::modelId)
                                .thenComparing(Comparator.comparingLong(Deployment::fromMs).reversed()))
                        .map(deployment -> view(deployment, requireDeployment(configured, deployment.id()))).toList();
            }
            return new ModelMonitorAdminView(snapshot.revision(), snapshot.updatedAt(), snapshot.updatedBy(),
                    snapshot.legacyInvalid(), snapshot.configuration().global(), deployments,
                    statusOnly ? List.of() : mapper.models(), mapper.collectorState());
        } catch (RuntimeException error) {
            throw storageUnavailable(error);
        }
    }

    public long saveSettings(SaveSettings request, String operator) {
        if (request.settings() == null) throw invalid("请填写模型监控全局设置");
        return publish(request.revision(), operator, (configuration, now) ->
                configuration.withGlobal(request.settings(), now));
    }

    public long releaseDeployment(ReleaseDeployment request, String operator) {
        return publish(request.revision(), operator, (configuration, now) -> {
            String modelId = request.modelId();
            if (modelId == null || modelId.isBlank() || mapper.model(modelId) == null) {
                throw invalid("请选择模型管理中已登记的模型");
            }
            List<Deployment> deployments = new ArrayList<>(configuration.deployments());
            Deployment source = request.sourceId() == null ? null : requireDeployment(deployments, request.sourceId());
            if (source != null && !source.modelId().equals(modelId)) throw invalid("源部署与所选模型不一致");
            if (request.replaceScheduled()) {
                if (source == null || !source.effectiveFrom().isAfter(now)) {
                    throw invalid("该部署已生效，请发布新版本");
                }
                deployments.remove(source);
            }
            Instant from = request.effectiveFrom() == null ? now : millisecond(request.effectiveFrom());
            Instant until = request.effectiveUntil() == null ? null : millisecond(request.effectiveUntil());
            if (from.isBefore(now)) throw invalid("指定生效时间需晚于当前时间");
            var inputs = request.endpoints();
            if (inputs == null || inputs.isEmpty() || inputs.size() > 16) {
                throw invalid("每个部署请配置 1 到 16 个监控端点");
            }
            var endpoints = new ArrayList<Endpoint>(inputs.size());
            for (var input : inputs) endpoints.add(toEndpoint(input, source));
            deployments.add(new Deployment(UUID.randomUUID().toString(), modelId, request.name(), from, until,
                    request.metrics(), endpoints));
            return configuration.withDeployments(deployments);
        });
    }

    /** 待生效版本可撤销，已生效版本只记录截止时间。 */
    public long endDeployment(EndDeployment request, String operator) {
        return publish(request.revision(), operator, (configuration, now) -> {
            var target = requireDeployment(configuration.deployments(), request.id());
            var effective = requireDeployment(configuration.effectiveSettings().deployments(), target.id());
            var updated = new ArrayList<>(configuration.deployments());
            if (target.effectiveFrom().isAfter(now)) {
                updated.remove(target);
            } else {
                if (!effective.activeAt(now.toEpochMilli())) throw invalid("该部署已结束");
                // 同一毫秒内立即停止时保持合法时间区间。
                Instant end = now.isAfter(target.effectiveFrom()) ? now : now.plusMillis(1);
                updated.set(updated.indexOf(target), target.endingAt(end));
            }
            return configuration.withDeployments(updated);
        });
    }

    private Snapshot latest() {
        var cached = active.get();
        Long revision = mapper.revision();
        if (revision == null) return install(legacy);
        if (cached != null && cached.revision() >= revision) return cached;
        var row = mapper.published();
        if (row == null) return install(legacy);
        try {
            var configuration = json.readValue(row.settingsJson(), ModelMonitorConfiguration.class).mapTokens(crypto::decrypt);
            return install(snapshot(row.revision(), row.updatedAt(), row.updatedBy(), false, configuration));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("监控配置读取失败");
        }
    }

    private long publish(Long revision, String operator, BiFunction<ModelMonitorConfiguration, Instant, ModelMonitorConfiguration> change) {
        try {
            var base = latest();
            if (revision == null || base.revision() != revision) throw conflict();
            Instant now = Instant.ofEpochMilli(System.currentTimeMillis());
            String by = operator == null || operator.isBlank() ? "unknown" : operator.strip();
            if (by.length() > 64) by = by.substring(0, 64);
            var updated = change.apply(base.configuration(), now);
            var next = snapshot(base.revision() + 1, now.toEpochMilli(), by, false, updated);
            String encoded = json.writeValueAsString(updated.mapTokens(crypto::encrypt));
            int saved = base.revision() == 0 ? mapper.insert(encoded, now.toEpochMilli(), by)
                    : mapper.replace(base.revision(), encoded, now.toEpochMilli(), by);
            if (saved != 1) throw conflict();
            // 单行条件更新提交后即可切换当前节点。其他节点发现版本号变化时读取同一文档。
            install(next);
            return next.revision();
        } catch (DuplicateKeyException error) {
            throw conflict();
        } catch (BusinessException error) {
            throw error;
        } catch (IllegalArgumentException | java.time.DateTimeException error) {
            throw invalid(error.getMessage());
        } catch (Exception error) {
            throw storageUnavailable(error);
        }
    }

    private Snapshot install(Snapshot candidate) {
        return active.updateAndGet(previous ->
                previous == null || candidate.revision() > previous.revision() ? candidate : previous);
    }

    private Snapshot loadLegacy(Environment environment) {
        try {
            return snapshot(0, null, null, false, ModelMonitorConfiguration.fromSettings(ModelMonitorSettings.load(environment)));
        } catch (RuntimeException error) {
            log.warn("[ModelMonitor] 启动配置无效，可从管理页重新发布，异常类型={}", error.getClass().getSimpleName());
            var fallback = new ModelMonitorSettings(false, null, null, null, null, null);
            return snapshot(0, null, null, true, ModelMonitorConfiguration.fromSettings(fallback));
        }
    }

    private static Snapshot snapshot(long revision, Long updatedAt, String by, boolean legacyInvalid,
                                     ModelMonitorConfiguration configuration) {
        return new Snapshot(revision, updatedAt, by, legacyInvalid, configuration, configuration.effectiveSettings());
    }

    private static Endpoint toEndpoint(EndpointInput input, Deployment source) {
        if (input == null || input.url() == null || input.url().isBlank() || input.url().length() > 2048) {
            throw invalid("请填写有效的监控地址，长度须在 2048 字符以内");
        }
        URI url;
        try {
            url = URI.create(input.url().strip());
        } catch (IllegalArgumentException error) {
            throw invalid("监控地址格式不正确");
        }
        String token = input.bearerToken();
        if (input.keepBearerToken()) {
            if (token != null && !token.isBlank()) throw invalid("沿用与替换凭证请二选一");
            var previous = source == null ? null : source.endpoints().stream()
                    .filter(endpoint -> endpoint.id().equals(input.id())).findFirst().orElse(null);
            if (previous == null || previous.bearerToken() == null || !previous.url().equals(url)) {
                throw invalid("沿用凭证需要保持原监控地址。地址变更后，请重新填写凭证");
            }
            token = previous.bearerToken();
        } else if (token != null) {
            token = token.strip();
            if (token.length() > 2048 || token.chars().anyMatch(character -> character <= 32 || character >= 127)) {
                throw invalid("Bearer Token 格式不正确");
            }
        }
        return new Endpoint(input.id(), input.name(), input.coverage(), url, input.labels(), token);
    }

    private static Deployment requireDeployment(List<Deployment> deployments, String id) {
        return deployments.stream().filter(deployment -> Objects.equals(deployment.id(), id)).findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "监控部署不存在，请刷新配置"));
    }

    private static DeploymentView view(Deployment deployment, Deployment configured) {
        var endpoints = deployment.endpoints().stream().map(endpoint -> new EndpointView(endpoint.id(), endpoint.name(),
                endpoint.coverage(), endpoint.url().toString(), endpoint.labels(), endpoint.bearerToken() != null)).toList();
        return new DeploymentView(deployment.id(), deployment.modelId(), deployment.name(), deployment.fromMs(),
                epoch(deployment.effectiveUntil()), epoch(configured.effectiveUntil()), deployment.metrics(), endpoints);
    }

    private static Long epoch(Instant time) {
        return time == null ? null : time.toEpochMilli();
    }

    private static Instant millisecond(Instant time) {
        return Instant.ofEpochMilli(time.toEpochMilli());
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(ErrorCode.INVALID_PARAMETER, message);
    }

    private static BusinessException conflict() {
        return invalid("监控配置已被其他操作更新，请刷新页面后重试");
    }

    private static BusinessException storageUnavailable(Exception error) {
        // 避免把绑定参数、配置 JSON 或端点鉴权写到日志和响应。
        log.warn("[ModelMonitor] 管理配置操作失败，异常类型={}，SQLState={}", error.getClass().getSimpleName(), sqlState(error));
        return new BusinessException(ErrorCode.INTERNAL_ERROR, "模型监控配置暂不可用，请检查 ModelGate 库升级脚本与采集配置");
    }

    private static String sqlState(Throwable error) {
        for (var cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) return sql.getSQLState();
        }
        return "-";
    }

    public record Snapshot(long revision, Long updatedAt, String updatedBy, boolean legacyInvalid,
                           ModelMonitorConfiguration configuration, ModelMonitorSettings settings) {}
}
