package com.pab.ficc.ibp.modelgate.server.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.pab.ficc.ibp.domain.base.vo.PageVo;
import com.pab.ficc.ibp.modelgate.server.common.AdminScheduler;
import com.pab.ficc.ibp.modelgate.server.common.BusinessException;
import com.pab.ficc.ibp.modelgate.server.common.ErrorCode;
import com.pab.ficc.ibp.modelgate.server.common.PageSupport;
import com.pab.ficc.ibp.modelgate.server.common.PayloadHeaderMask;
import com.pab.ficc.ibp.modelgate.server.common.RecordCsv;
import com.pab.ficc.ibp.modelgate.server.constant.UrlConstant;
import com.pab.ficc.ibp.modelgate.server.admin.GatewayReportScope;
import com.pab.ficc.ibp.modelgate.server.domain.Result;
import com.pab.ficc.ibp.modelgate.server.domain.bo.PayloadQueryBO;
import com.pab.ficc.ibp.modelgate.server.domain.bo.ReplayPayloadRequestBO;
import com.pab.ficc.ibp.modelgate.server.domain.entity.RequestPayloadEntity;
import com.pab.ficc.ibp.modelgate.server.domain.entity.AppInfoEntity;
import com.pab.ficc.ibp.modelgate.server.domain.entity.ModelCredentialEntity;
import com.pab.ficc.ibp.modelgate.server.domain.entity.ModelInstanceEntity;
import com.pab.ficc.ibp.modelgate.server.domain.entity.ServiceCredentialEntity;
import com.pab.ficc.ibp.modelgate.server.domain.entity.ServiceEntity;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ConnectivityTestVO;
import com.pab.ficc.ibp.modelgate.server.domain.vo.PayloadDetailVO;
import com.pab.ficc.ibp.modelgate.server.domain.vo.PayloadListVO;
import com.pab.ficc.ibp.modelgate.server.domain.vo.PersonalAccessViews;
import com.pab.ficc.ibp.modelgate.server.mapper.RequestPayloadMapper;
import com.pab.ficc.ibp.modelgate.server.service.AppScopeResolver;
import com.pab.ficc.ibp.modelgate.server.service.ModelConnectivityService;
import com.pab.ficc.ibp.modelgate.server.service.ModelService;
import com.pab.ficc.ibp.modelgate.server.service.ServiceConnectivityService;
import com.pab.ficc.ibp.modelgate.server.service.ServiceRegistryService;
import com.pab.ficc.ibp.modelgate.server.service.RequestHeaderSnapshotter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.util.CollectionUtils;
import org.springframework.http.server.reactive.ServerHttpResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 请求/响应报文查询接口。
 *
 * <p>与审计日志的分工：{@code mg_audit_log} 回答"这次调用成不成功、花了多久、烧了多少 token"，
 * 本接口回答"这次调用到底发了什么、上游回了什么"。两者通过 {@code traceId} 关联，
 * 页面上可从审计行一键跳到对应报文。
 *
 * <p><b>列表与详情严格分离</b>：列表不返回请求头快照及三个 LONGTEXT 正文（见
 * {@code RequestPayloadMapper.selectListPage} 注释），正文只在详情接口按 id 单条返回。
 *
 * <ul>
 *   <li>GET /payload        — 分页列表，多条件检索</li>
 *   <li>GET /payload/detail — 单条全文</li>
 *   <li>GET /payload/meta   — 保留期等配置回显，页面据此提示"只能查最近 N 天"</li>
 * </ul>
 */
@Tag(name = "报文记录", description = "查询模型调用的请求/响应报文，支持按 appId、应用编码、模型、traceId、时间、正文关键字检索")
@Slf4j
@RestController
@RequestMapping(UrlConstant.MG_PAYLOAD)
@RequiredArgsConstructor
public class PayloadController {

    private final RequestPayloadMapper payloadMapper;
    private final ModelService modelService;
    private final ModelConnectivityService modelConnectivityService;
    private final ServiceRegistryService serviceRegistryService;
    private final ServiceConnectivityService serviceConnectivityService;
    private final RequestHeaderSnapshotter requestHeaderSnapshotter;
    private final AppScopeResolver appScopeResolver;
    private final GatewayReportScope reportScope;
    private final com.pab.ficc.ibp.modelgate.server.common.ApplicationPaths applicationPaths;

    @Value("${modelgate.payload-log.enabled:true}")
    private boolean payloadLogEnabled;

    @Value("${modelgate.payload-log.retention-days:7}")
    private int retentionDays;

    @Value("${modelgate.payload-log.cleanup-cron:0 30 2 * * ?}")
    private String cleanupCron;

    @Value("${modelgate.payload-log.max-capture-bytes:67108864}")
    private long maxCaptureBytes;

    @GetMapping(value = UrlConstant.QUERY, params = "format=csv")
    public Mono<ResponseEntity<Flux<byte[]>>> export(PayloadQueryBO query) {
        return export(query, null, false);
    }

    @GetMapping(value = "/personal/query", params = "format=csv")
    public Mono<ResponseEntity<Flux<byte[]>>> exportPersonal(PayloadQueryBO query,
            @RequestParam(value = "um", required = false) String um) {
        return export(query, um, true);
    }

    private Mono<ResponseEntity<Flux<byte[]>>> export(PayloadQueryBO query, String um, boolean personal) {
        query.setPageIndex(1);
        query.setPageSize(RecordCsv.BATCH_SIZE);
        validate(query);
        return GatewayReportScope.read(visible -> {
            requireHeaderSearch(visible, query.getHeaderKeyword());
            var scope = personal ? appScopeResolver.resolvePersonal(um)
                    : appScopeResolver.resolve(query.getAppId(), query.getAppCode());
            return RecordCsv.response(personal ? "personal-payload.csv" : "payload.csv", RecordCsv.PAYLOAD_HEADER, before -> {
                var page = doQuery(query, personal, scope, visible, before, true);
                var ids = page.getRecords().stream().map(PayloadListVO::getAppId).toList();
                var users = personal ? appScopeResolver.personalUsersByAppId(ids) : Map.<String, AppInfoEntity>of();
                var codes = personal ? Map.<String, String>of() : appScopeResolver.appCodeByAppId(ids);
                for (var row : page.getRecords()) {
                    if (personal) {
                        var user = users.get(row.getAppId());
                        row.setAppId(null);
                        if (user != null) {
                            row.setUm(user.getPersonUm());
                            row.setPersonName(user.getAppName());
                        }
                    } else row.setAppCode(codes.get(row.getAppId()));
                }
                return page.getRecords();
            }, PayloadListVO::getId, RecordCsv::payload);
        }).subscribeOn(AdminScheduler.get()).timeout(AdminScheduler.REQUEST_TIMEOUT);
    }

    @Operation(summary = "分页查询报文记录（不含正文全文；pageIndex 从 1 开始，按时间倒序）")
    @GetMapping(UrlConstant.QUERY)
    public Mono<Result<PageVo<PayloadListVO>>> query(PayloadQueryBO query, ServerHttpResponse response) {
        PayloadQueryBO q = query != null ? query : new PayloadQueryBO();
        // 校验放在 Mono 外：参数错误应当立刻返回，不必占用 boundedElastic 线程
        validate(q);
        response.getHeaders().setCacheControl(CacheControl.noStore());
        return GatewayReportScope.read(visible -> {
                    var scope = appScopeResolver.resolve(q.getAppId(), q.getAppCode());
                    return toPageVo(doQuery(q, false, scope, visible, null, false));
                })
                .subscribeOn(AdminScheduler.get())
                .timeout(AdminScheduler.REQUEST_TIMEOUT)
                .map(Result::success);
    }

    @GetMapping("/personal/users")
    public Mono<Result<List<PersonalAccessViews.UserOption>>> personalUsers(@RequestParam("keyword") String keyword) {
        return GatewayReportScope.read(visible -> appScopeResolver.findPersonalUsers(keyword, visible))
                .subscribeOn(AdminScheduler.get()).timeout(AdminScheduler.REQUEST_TIMEOUT).map(Result::success);
    }

    @GetMapping("/personal/query")
    public Mono<Result<PageVo<PayloadListVO>>> personalQuery(@RequestParam(value = "um", required = false) String um,
                                                             PayloadQueryBO query, ServerHttpResponse response) {
        validate(query);
        response.getHeaders().setCacheControl(CacheControl.noStore());
        return GatewayReportScope.read(visible -> {
                    var page = doQuery(query, true, appScopeResolver.resolvePersonal(um), visible, null, false);
                    var users = appScopeResolver.personalUsersByAppId(
                            page.getRecords().stream().map(PayloadListVO::getAppId).toList());
                    return PageVo.of(page, item -> {
                        var user = users.get(item.getAppId());
                        item.setAppId(null);
                        if (user != null) {
                            item.setUm(user.getPersonUm());
                            item.setPersonName(user.getAppName());
                        }
                        return item;
                    });
                }).subscribeOn(AdminScheduler.get()).timeout(AdminScheduler.REQUEST_TIMEOUT).map(Result::success);
    }

    @GetMapping("/personal/detail")
    public Mono<Result<PayloadDetailVO>> personalDetail(@RequestParam("um") String um, @RequestParam("id") Long id,
                                                         ServerHttpResponse response) {
        response.getHeaders().setCacheControl(CacheControl.noStore());
        return GatewayReportScope.read(visible -> {
                    if (!visible.includes(um)) throw GatewayReportScope.denied();
                    reportScope.requirePayload(visible, id);
                    var user = appScopeResolver.requirePersonalByUm(um);
                    var item = payloadMapper.selectScopedDetail(id, user.getAppId());
                    if (item == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "该用户的报文不存在或已清理");
                    item.setAppId(null);
                    item.setUm(user.getPersonUm());
                    item.setPersonName(user.getAppName());
                    item.setRequestHeaders(visible.all() ? PayloadHeaderMask.detail(item.getRequestHeaders()) : null);
                    return item;
                }).subscribeOn(AdminScheduler.get()).timeout(AdminScheduler.REQUEST_TIMEOUT).map(Result::success);
    }

    @Operation(summary = "查询单条报文全文（含脱敏请求头、请求报文、响应原文、响应正文）")
    @GetMapping(UrlConstant.DETAIL)
    public Mono<Result<PayloadDetailVO>> detail(
            @Parameter(description = "报文记录主键 id") @RequestParam(name = "id") Long id,
            ServerHttpResponse response) {
        response.getHeaders().setCacheControl(CacheControl.noStore());
        return GatewayReportScope.read(visible -> {
                    reportScope.requirePayload(visible, id);
                    PayloadDetailVO vo = payloadMapper.selectDetailById(id);
                    if (vo == null) {
                        // 报文保留期只有几天，查不到多半是已被清理而非 id 写错，提示要说清楚
                        throw new BusinessException(ErrorCode.INVALID_PARAMETER,
                                "报文不存在或已过保留期被清理: id=" + id);
                    }
                    vo.setRequestHeaders(visible.all() ? PayloadHeaderMask.detail(vo.getRequestHeaders()) : null);
                    return vo;
                })
                .subscribeOn(AdminScheduler.get())
                .timeout(AdminScheduler.REQUEST_TIMEOUT)
                .map(Result::success);
    }

    /**
     * 报文回放：把留档的那一发请求<b>重新打给上游</b>，用于复现问题。
     *
     * <p><b>回放走的是"直连上游"，不是走网关。</b> 与「模型管理 → 对话测试」
     * 和「服务测试工具」同一条路：服务端解密库中的上游凭证注入请求头，
     * 走真实的参数合并与适配器逻辑。
     *
     * <p>因此本通道<b>跳过</b>凭证鉴权、访问控制、模型/服务授权、配额限流。
     * 它能复现的是"上游对这个请求体的反应"；复现不了 403/429 这类被网关拦下的问题——
     * 那类要用「接入示例 → 测试连通」按接入方身份打真实的 {@code /v1|/svc} 路径。
     *
     * <p>好处也在这里：不消耗调用方配额、不产生新的审计与报文记录、密钥不出服务端。
     *
     * <p>⚠️ <b>回放会对上游产生真实副作用</b>：原请求是写操作时会再写一次；
     * 模型请求会真实消耗 token。管理页发送前有显著警告。
     */
    @Operation(summary = "报文回放：把留档的这一发请求重新打给上游（直连上游，跳过网关鉴权链）")
    @PostMapping(UrlConstant.REPLAY)
    public Mono<Result<ConnectivityTestVO>> replay(
            @Parameter(description = "报文记录主键 id") @RequestParam(name = "id") Long id,
            @RequestBody(required = false) ReplayPayloadRequestBO req) {

        ReplayPayloadRequestBO body = req == null ? new ReplayPayloadRequestBO() : req;

        return GatewayReportScope.read(visible -> {
                    reportScope.requirePayload(visible, id);
                    PayloadDetailVO p = payloadMapper.selectDetailById(id);
                    if (p == null) {
                        throw new BusinessException(ErrorCode.INVALID_PARAMETER,
                                "报文不存在或已过保留期被清理: id=" + id);
                    }
                    return p;
                })
                .subscribeOn(AdminScheduler.get())
                .timeout(AdminScheduler.REQUEST_TIMEOUT)
                .flatMap(p -> {
                    String payload = firstNonBlank(body.getRequestBody(), p.getRequestBody());
                    if (payload == null) {
                        throw new BusinessException(ErrorCode.INVALID_PARAMETER,
                                "该报文没有留存请求体，无法回放");
                    }
                    return "service".equals(p.getTrafficType())
                            ? replayService(p, body, payload)
                            : replayModel(p, payload);
                })
                .map(Result::success);
    }

    /** 模型报文：上游路径由 mg_model 自己算得出，只需请求体。 */
    private Mono<ConnectivityTestVO> replayModel(PayloadDetailVO p, String payload) {
        if (p.getModelId() == null || p.getModelId().isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAMETER,
                    "该报文没有 modelId，无法定位要回放到哪个模型");
        }
        return Mono.fromCallable(() -> {
                    ModelInstanceEntity model = modelService.findByModelId(p.getModelId());
                    ModelCredentialEntity cred = modelService.getCredentialDecrypted(p.getModelId());
                    return new Object[]{model, cred};
                })
                .subscribeOn(AdminScheduler.get())
                .timeout(AdminScheduler.REQUEST_TIMEOUT)
                .flatMap(mc -> {
                    log.warn("[Payload][replay] 回放模型报文，将真实调用上游并消耗 token: "
                            + "id={}, traceId={}, modelId={}", p.getId(), p.getTraceId(), p.getModelId());
                    return modelConnectivityService.chat((ModelInstanceEntity) mc[0],
                            (ModelCredentialEntity) mc[1], payload.getBytes(StandardCharsets.UTF_8));
                });
    }

    /**
     * 服务报文：必须知道上游路径，而它只存在于当时那个请求的 URL 里。
     *
     * <p>取值顺序：入参 path → 留档 {@code request_path} 剥掉 {@code /svc/{编码}} → 空（服务根）。
     * {@code upgrade_20260829} 之前的历史报文没有 {@code request_path}，只能由使用者手工填。
     */
    private Mono<ConnectivityTestVO> replayService(PayloadDetailVO p, ReplayPayloadRequestBO body,
                                                   String payload) {
        String serviceId = p.getServiceId();
        if (serviceId == null || serviceId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAMETER,
                    "该报文没有 serviceId，无法定位要回放到哪个服务");
        }
        String method = firstNonBlank(body.getMethod(), p.getRequestMethod());
        String path = firstNonBlank(body.getPath(), stripSvcPrefix(applicationPaths.applicationPath(p.getRequestPath()), serviceId));

        return Mono.fromCallable(() -> {
                    ServiceEntity svc = serviceRegistryService.findByServiceId(serviceId);
                    if (svc == null) {
                        throw new BusinessException(ErrorCode.INVALID_PARAMETER,
                                "服务不存在（可能已删除）: serviceId=" + serviceId);
                    }
                    ServiceCredentialEntity cred = serviceRegistryService.getCredentialDecrypted(serviceId);
                    return new Object[]{svc, cred};
                })
                .subscribeOn(AdminScheduler.get())
                .timeout(AdminScheduler.REQUEST_TIMEOUT)
                .flatMap(sc -> {
                    log.warn("[Payload][replay] 回放服务报文，将真实调用上游、可能产生副作用: "
                                    + "id={}, traceId={}, serviceId={}, method={}, path={}",
                            p.getId(), p.getTraceId(), serviceId, method, path);
                    return serviceConnectivityService.replay((ServiceEntity) sc[0],
                            (ServiceCredentialEntity) sc[1], method, path, payload);
                });
    }

    /**
     * 从留档的入站路径里剥掉 {@code /svc/{编码}}，得到要拼到上游地址之后的那一段。
     *
     * <p>与 {@code ServiceRouteFilter.resolveRemainder} 同一规则；<b>但这里不处理
     * {@code stripPrefix=false} 的情况</b>——那种服务转发的就是完整路径，
     * 交给 {@code ServiceEntity.joinUpstream} 时会重复拼一次 {@code /svc/...}。
     * 因此该配置下回放需使用者显式填 path，管理页会带出原始入站路径供直接粘贴。
     */
    static String stripSvcPrefix(String requestPath, String serviceId) {
        if (requestPath == null || requestPath.isBlank()) {
            return null;
        }
        String prefix = "/svc/" + serviceId;
        if (!requestPath.equals(prefix) && !requestPath.startsWith(prefix + "/") && !requestPath.startsWith(prefix + "?")) {
            return requestPath;
        }
        String remainder = requestPath.substring(prefix.length());
        return remainder.isEmpty() || "/".equals(remainder) ? null : remainder;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a;
        return (b != null && !b.isBlank()) ? b : null;
    }

    /** 「接入示例」带出接口路径时最多列几条历史；再多下拉就没法一眼扫完了。 */
    private static final int RECENT_PATH_LIMIT = 10;

    /**
     * 某服务最近被实际调用过的入站路径。
     *
     * <p>存在的理由：「接入示例」原先让使用者<b>凭空填</b>服务的接口路径，
     * 而这个服务真实在被怎么调，答案就在报文留档里。
     *
     * <p>返回的是<b>剥掉 {@code /svc/{编码}} 之后</b>的那一段，即调用方要填进
     * 「接口路径」输入框的值，前端拿到即可直接用，不必再各剥一次
     * （剥前缀这条规则已经有三份实现了，不再增加第四份）。
     *
     * <p>可能返回空数组：报文留档是逐服务开关，没开就没有历史。这不代表服务没被调过，
     * 管理页对空结果有单独的文案。
     */
    @Operation(summary = "某服务最近被实际调用过的接口路径（供接入示例带出，去重按时间倒序）")
    @GetMapping(UrlConstant.RECENT_PATHS)
    public Mono<Result<List<String>>> recentPaths(
            @Parameter(description = "服务编码") @RequestParam("serviceId") String serviceId) {
        if (serviceId == null || serviceId.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_PARAMETER, "serviceId 不能为空");
        }
        return Mono.fromCallable(() -> payloadMapper
                        .selectRecentRequestPaths(serviceId, RECENT_PATH_LIMIT).stream()
                        .map(p -> stripSvcPrefix(applicationPaths.applicationPath(p), serviceId))
                        .filter(p -> p != null && !p.isBlank())
                        .distinct()
                        .toList())
                .subscribeOn(AdminScheduler.get())
                .timeout(AdminScheduler.REQUEST_TIMEOUT)
                .map(Result::success);
    }

    @Operation(summary = "报文记录功能的配置回显（总开关 / 保留天数 / 清理时间 / 采集上限）")
    @GetMapping(UrlConstant.META)
    public Mono<Result<Map<String, Object>>> meta() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", payloadLogEnabled);
        m.put("retentionDays", retentionDays);
        m.put("cleanupCron", cleanupCron);
        m.put("maxCaptureBytes", maxCaptureBytes);
        m.put("requestHeaderMaxValueChars", requestHeaderSnapshotter.maxValueChars());
        m.put("requestHeadersMaxTotalChars", requestHeaderSnapshotter.maxTotalChars());
        return Mono.just(Result.success(m));
    }

    // 线程池与兜底超时统一收口到 AdminScheduler：管理面各接口共用一个小池子，
    // 与网关热路径的全局 boundedElastic 隔离开。理由见该类注释。

    /**
     * {@code truncated} 的合法取值。
     *
     * <p>只有这两个：{@code PayloadService.toEntity} 写的是
     * {@code truncated ? "response" : "none"}，请求侧根本没有截断机制
     * （{@code BodyParseFilter} 用 {@code DataBufferUtils.join} 一次性读全请求体，无字节上限）。
     * DDL 注释与 04 文档写的四态 {@code none|request|response|both} 是<b>从未兑现的契约</b>。
     * 传 {@code request}/{@code both} 会得到 200 + 空列表，让人误以为"这段时间没有请求被截断"，
     * 所以这里显式拒绝，让不合法的取值<b>响亮地失败</b>而不是安静地骗人。
     */
    private static final Set<String> VALID_TRUNCATED = Set.of("none", "response");

    /**
     * 入参校验。
     *
     * <p>五件事，每件都对应一条能把数据库拖垮或把人误导的真实路径：
     * <ol>
     *   <li><b>关键字必须搭配收窄条件</b>——请求头/正文检索是大文本列上的 {@code LIKE '%x%'}，
     *       无法走索引。单独使用就是一轮全表扫描并污染 buffer pool，
     *       连带把网关热数据（凭证/授权等小表）挤出缓冲池，这是"管理面拖垮转发"最隐蔽的路径。</li>
     *   <li><b>三种模糊关键字不能同时传</b>——requestKeyword 只搜请求正文、headerKeyword
     *       只搜请求头快照、旧 keyword 为兼容调用方仍搜请求与响应；同时传入会重复扫描大列，
     *       且 AND 语义容易制造误判，直接拒绝更明确。</li>
     *   <li><b>Header 关键字限制长度</b>——1 个字符即使在 24 小时窗口内也可能命中绝大多数行，
     *       异常长参数又没有排障价值，因此限定 3..256 字符。</li>
     *   <li><b>pageSize 必须封顶</b>——{@code BaseBo.setPageSize} 是个裸 setter，不做任何收敛。
     *       实测 {@code pageSize=5000} 会被原样接受。一个 GET 就能让 MySQL 吐出几千行带正文预览
     *       的结果并长时间占住一条 Druid 连接（池上限 100），是最廉价的自伤方式。</li>
     *   <li><b>truncated 取值白名单</b>——理由见 {@link #VALID_TRUNCATED}。
     *       {@code finishReason} <b>不做</b>白名单：它的取值由上游模型决定，
     *       新模型随时可能返回新值，写死白名单会把合法查询拒掉。</li>
     * </ol>
     */
    private void validate(PayloadQueryBO q) {
        String keyword = q.getKeyword();
        String requestKeyword = q.getRequestKeyword();
        String headerKeyword = q.getHeaderKeyword();
        boolean hasKeyword = notBlank(keyword);
        boolean hasRequestKeyword = notBlank(requestKeyword);
        boolean hasHeaderKeyword = notBlank(headerKeyword);
        int keywordModes = (hasKeyword ? 1 : 0) + (hasRequestKeyword ? 1 : 0)
                + (hasHeaderKeyword ? 1 : 0);
        if (keywordModes > 1) {
            throw new BusinessException(ErrorCode.INVALID_PARAMETER,
                    "keyword、requestKeyword、headerKeyword 只能指定一个；请明确要检索响应/请求正文还是请求头");
        }
        if (hasHeaderKeyword) {
            int length = headerKeyword.trim().length();
            if (length < PayloadQueryBO.headerKeywordMinLength()
                    || length > PayloadQueryBO.headerKeywordMaxLength()) {
                throw new BusinessException(ErrorCode.INVALID_PARAMETER, String.format(
                        "请求头关键字长度必须为 %d..%d 个字符（当前 %d）",
                        PayloadQueryBO.headerKeywordMinLength(),
                        PayloadQueryBO.headerKeywordMaxLength(), length));
            }
        }
        if (keywordModes > 0 && !q.hasNarrowingFilter()) {
            throw new BusinessException(ErrorCode.INVALID_PARAMETER, String.format(
                    "报文模糊检索必须同时指定：TraceID（至少 %d 位前缀），"
                            + "或两端齐全且跨度不超过 %d 小时的时间范围。"
                            + "（接入系统/模型不足以收窄——单个系统常占全表大半，"
                            + "关键字是大文本列上的模糊匹配走不了索引，候选集不设上界会拖垮数据库）",
                    PayloadQueryBO.tracePrefixMin(), PayloadQueryBO.timeSpanMaxHours()));
        }

        // 分页与深翻页护栏与其它管理面列表统一走 PageSupport（原先这里有一份重复实现）。
        // 报文表的 OFFSET 代价尤其高：被跳过的每一行都要物化完整 LONGTEXT，
        // 详见 RequestPayloadMapper.selectListPage 的说明。
        PageSupport.validate(q, "报文记录");


        String truncated = q.getTruncated();
        if (truncated != null && !truncated.isBlank() && !VALID_TRUNCATED.contains(truncated)) {
            throw new BusinessException(ErrorCode.INVALID_PARAMETER,
                    "truncated 取值非法: " + truncated + "；当前系统只会写入 " + VALID_TRUNCATED
                            + "（请求侧无截断机制，request/both 永远不会出现）");
        }
    }

    /**
     * 按条件分页查报文列表。
     *
     * <p>排序用 {@code create_time DESC, id DESC}：报文与审计一样是高频追加表，
     * 同一毫秒可写入多条，只按 create_time 排会在翻页时出现重复行/漏行，
     * 必须补一个唯一列做次级排序。
     */
    /** 原始请求头可能保留凭证，全文和检索仅供全量运维查看。 */
    private static void requireHeaderSearch(GatewayReportScope.View visible, String keyword) {
        if (!visible.all() && notBlank(keyword)) throw GatewayReportScope.denied();
    }

    private IPage<PayloadListVO> doQuery(PayloadQueryBO q, boolean personal, AppScopeResolver.AppScope scope,
                                        GatewayReportScope.View visible, Long before, boolean exporting) {
        String modelId      = q.getModelId();
        String traceId      = q.getTraceId();
        String finishReason = q.getFinishReason();
        String truncated    = q.getTruncated();
        String keyword      = q.getKeyword();
        String requestKeyword = q.getRequestKeyword();
        String headerKeyword = q.getHeaderKeyword();
        requireHeaderSearch(visible, headerKeyword);

        if (scope.matchNothing() || (!personal && !visible.all())) {
            // 未匹配的应用或 UM 必须返回空页，避免退化成全量查询。
            return new Page<>(q.getPageIndex(), q.getPageSize());
        }

        LambdaQueryWrapper<RequestPayloadEntity> w = new LambdaQueryWrapper<RequestPayloadEntity>()
                .lt(before != null, RequestPayloadEntity::getId, before)
                .apply(!personal, RequestPayloadMapper.APPLICATION_PAYLOAD_SCOPE)
                .apply(personal && scope.eqAppId() == null, RequestPayloadMapper.PERSONAL_PAYLOAD_SCOPE)
                .eq(scope.eqAppId() != null,  RequestPayloadEntity::getAppId,          scope.eqAppId())
                .in(scope.inAppIds() != null, RequestPayloadEntity::getAppId,          scope.inAppIds())
                .eq(notBlank(modelId),      RequestPayloadEntity::getModelId,        modelId)
                .in(!CollectionUtils.isEmpty(q.getModelIds()), RequestPayloadEntity::getModelId, q.getModelIds())
                .eq(notBlank(finishReason), RequestPayloadEntity::getFinishReason,   finishReason)
                .eq(notBlank(truncated),    RequestPayloadEntity::getTruncated,      truncated)
                // 流量类型与服务编码：等值匹配，为空不过滤（两类流量都返回）
                .eq(personal || notBlank(q.getTrafficType()), RequestPayloadEntity::getTrafficType, personal ? "model" : q.getTrafficType())
                .eq(!personal && notBlank(q.getServiceId()), RequestPayloadEntity::getServiceId, q.getServiceId())
                .eq(q.getIsStream() != null,       RequestPayloadEntity::getIsStream,       q.getIsStream())
                .eq(q.getUpstreamStatus() != null, RequestPayloadEntity::getUpstreamStatus, q.getUpstreamStatus())
                .ge(q.getStartTime() != null,      RequestPayloadEntity::getCreateTime,     q.getStartTime())
                .le(q.getEndTime() != null,        RequestPayloadEntity::getCreateTime,     q.getEndTime());

        if (personal) visible.restrictPersonalApps(w);

        // traceId 按前缀匹配：列表展示的是截断值（前 12 字符），全等的话用户复制界面上看到的
        // 内容来筛选永远查不到。前缀匹配在 idx_trace_id 上是范围扫描，索引仍然生效。
        if (notBlank(traceId)) {
            w.apply("trace_id LIKE {0} ESCAPE '" + LIKE_ESCAPE + "'",
                    escapeLike(traceId.trim()) + "%");
        }

        if (notBlank(keyword)) {
            // 请求与响应都匹配：排查既可能从"用户问了什么"入手，也可能从"模型答了什么"入手。
            // 只搜 response_text 不搜 response_raw —— raw 是 SSE 分帧原文，同一句话被切碎在多帧里，
            // LIKE 匹配不到完整词，搜它只会给出误导性的空结果。
            String kw = "%" + escapeLike(keyword.trim()) + "%";
            w.and(x -> x.apply("request_body LIKE {0} ESCAPE '"  + LIKE_ESCAPE + "'", kw)
                        .or()
                        .apply("response_text LIKE {0} ESCAPE '" + LIKE_ESCAPE + "'", kw));
        }

        if (notBlank(requestKeyword)) {
            // 用户 ID 定位只需要请求报文。与旧 keyword 的 request+response OR 相比少扫一个 LONGTEXT，
            // 在候选窗口相同的前提下显著减少大字段读取；前置的 TraceID/24h 护栏仍不可绕过。
            String kw = "%" + escapeLike(requestKeyword.trim()) + "%";
            w.apply("request_body LIKE {0} ESCAPE '" + LIKE_ESCAPE + "'", kw);
        }

        if (notBlank(headerKeyword)) {
            // request_headers 有总字符保险丝、远小于正文，但前导 % 仍不能走 B-Tree；
            // 因此复用同一套 TraceID/24h 候选集上界、LIKE 转义与 JDBC 超时。
            // 先遮蔽历史凭证再比较关键字，避免查询结果反映 Authorization 的原始值。
            String kw = "%" + escapeLike(headerKeyword.trim()) + "%";
            w.apply("REGEXP_REPLACE(request_headers, {0}, {1}) LIKE {2} ESCAPE '" + LIKE_ESCAPE + "'",
                    PayloadHeaderMask.SEARCH_PATTERN, PayloadHeaderMask.SEARCH_REPLACEMENT, kw);
        }

        w.orderByDesc(!exporting, RequestPayloadEntity::getCreateTime)
         .orderByDesc(RequestPayloadEntity::getId);

        var page = payloadMapper.selectListPage(new Page<>(q.getPageIndex(), q.getPageSize(), !exporting), w);
        // 应用、个人、列表及 CSV 导出共用此处，兼容历史明文与 SQL 截断的请求头预览。
        for (var row : page.getRecords()) {
            row.setRequestHeadersPreview(PayloadHeaderMask.preview(row.getRequestHeadersPreview(), row.getRequestHeadersLen()));
        }
        return page;
    }

    /** 列表 VO 已是最终形态，无需再映射，这里只做 PageVo 包装。 */
    /**
     * 列表行加工：回填「应用编码」列。
     *
     * <p>应用编码不在报文表里，按当前页 appId 一次性批量反查（不是 N+1，也没在列表 SQL 里 JOIN，
     * 理由见 {@code AppScopeResolver.appCodeByAppId}）。查不到时留 null，页面显示 "-"。
     */
    private PageVo<PayloadListVO> toPageVo(IPage<PayloadListVO> page) {
        Map<String, String> codes = appScopeResolver.appCodeByAppId(
                page.getRecords().stream().map(PayloadListVO::getAppId).toList());
        page.getRecords().forEach(v -> v.setAppCode(codes.get(v.getAppId())));
        return PageVo.of(page, v -> v);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    /**
     * LIKE 的转义字符。
     *
     * <p><b>刻意不用反斜杠。</b>反斜杠在 MySQL 里是"默认"转义符，但这个默认<b>可以被关掉</b>：
     * {@code sql_mode} 含 {@code NO_BACKSLASH_ESCAPES} 时（对齐 ANSI 兼容时很常见）
     * 根本不存在默认转义符，此前写的 {@code \%} 会退化成"字面反斜杠 + 通配符"，
     * 两个方向的失效都很难察觉：正常关键字（如 {@code 100%}、{@code user_id}）匹配不到任何行
     * 而返回空列表（看起来像"没有这条报文"），单个 {@code %} 又变回大范围匹配。
     * 而本项目的 JDBC URL 没有用 {@code sessionVariables} 固定 {@code sql_mode}，
     * 服务端配什么就是什么，代码这边没有任何保障。
     *
     * <p>改用 {@code !} 并<b>显式写 {@code ESCAPE '!'}</b> 子句，语义与 {@code sql_mode} 完全无关。
     */
    private static final String LIKE_ESCAPE = "!";

    /**
     * 转义 LIKE 的通配符。
     *
     * <p>为什么必须转义：MyBatis-Plus 的 {@code like()} 只负责把值包成 {@code %值%}，
     * <b>不转义</b>值里的 {@code %} 和 {@code _}。不处理的话，关键字填一个 {@code %}
     * 就变成 {@code LIKE '%%%'}——匹配全部行，把"必须先收窄"的防护整个绕过去，
     * 等于一次点击换一轮全表扫 LONGTEXT（实测曾返回全表 2735 条）。
     * 这不是 SQL 注入（值始终是绑定参数），是通配符被当成语法解释。
     *
     * <p>转义符本身要先转义，否则关键字里的 {@code !} 会把后一个字符吃掉。
     */
    private static String escapeLike(String s) {
        return s.replace(LIKE_ESCAPE, LIKE_ESCAPE + LIKE_ESCAPE)
                .replace("%", LIKE_ESCAPE + "%")
                .replace("_", LIKE_ESCAPE + "_");
    }
}
