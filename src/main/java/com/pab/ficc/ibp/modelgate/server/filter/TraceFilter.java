package com.pab.ficc.ibp.modelgate.server.filter;

import com.pab.ficc.ibp.modelgate.server.common.TrafficType;
import com.pab.ficc.ibp.modelgate.server.service.AuditService;
import com.pab.ficc.ibp.modelgate.server.service.CodeBuddyUsageIdentity;
import com.pab.ficc.ibp.modelgate.server.service.ModelAuthService;
import com.pab.ficc.ibp.modelgate.server.service.PayloadService;
import com.pab.ficc.ibp.modelgate.server.service.UpstreamResponseParser;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.config.HttpClientProperties;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.Optional;

/**
 * 调用审计过滤器（order=-200，业务流量链路最先执行）。
 *
 * <p><b>order 由 -150 前移至 -200（本轮变更，原 05 §6「禁止改 order」经决策解除）</b>：
 * 审计写在 {@code doFinally} 里，而 GlobalFilter 是链式的——排在 -150 时，
 * 任何在它之前拒绝的请求（CredentialAuth -190 的 401、AccessControl -180 的 403、
 * ModelAuth -170 的 403、Quota -160 的 429）都会直接返回、根本不会执行到本过滤器，
 * 结果是**所有失败尝试一条审计都没有**——而安全审计恰恰最需要记录失败。
 * 前移到 -200 后，本过滤器成为链路第一环，其 {@code doFinally} 覆盖全部结局。
 *
 * <p><b>随之而来的约束</b>：本过滤器执行时，下游还没写入 appId / modelId，
 * 因此这些字段一律在 {@code doFinally} 里从 exchange attribute 读取（届时已被下游填好）。
 * <b>不要改回在方法开头读请求头</b>——那样读到的永远是 null。
 *
 * <p>traceId 由 {@code TraceWebFilter}（WebFilter 层，更靠前）统一生成，本类只消费。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TraceFilter implements GlobalFilter, Ordered {

    /** 必须是业务流量链路的第一个过滤器，否则被拒绝的请求不会进审计 */
    private static final int ORDER = -200;

    private final AuditService auditService;
    private final PayloadService payloadService;
    private final ModelAuthService modelAuthService;
    private final UpstreamResponseParser responseParser;
    private final CodeBuddyUsageIdentity codeBuddyUsageIdentity;
    /** 转发组件关闭时不会注册此配置，诊断功能不应阻止应用启动。 */
    private final Optional<HttpClientProperties> gatewayHttpClient;

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        // 【全链路只算一次】本过滤器是 order 最小的 GlobalFilter(-200)，在这里把流量类型
        // 算出来存进 exchange attribute，后续 8 个过滤器一律读 attribute，不再各自做
        // path.startsWith(...)。改造前各过滤器要做 1~3 次前缀比较（ModelRouteFilter 最多，3 次），
        // 一个请求合计 15 次；更重要的是判定规则从此只有一个出处（TrafficType），
        // 新增一类流量不必逐个文件改、也不会漏改。
        TrafficType trafficType = TrafficType.resolve(exchange);

        String traceId = exchange.getAttribute(TraceWebFilter.ATTR_TRACE_ID);
        String clientIp = exchange.getRequest().getRemoteAddress() != null
                ? exchange.getRequest().getRemoteAddress().getAddress().getHostAddress() : null;
        String requestPath = exchange.getRequest().getURI().getPath();
        long startMs = System.currentTimeMillis();
        ModelForwardTiming timing = trafficType == TrafficType.MODEL
                ? new ModelForwardTiming(gatewayHttpClient.map(HttpClientProperties::getResponseTimeout).orElse(null))
                : null;
        if (timing != null) exchange.getAttributes().put(ModelForwardTiming.ATTRIBUTE, timing);

        // 可观测响应头必须在 beforeCommit 里写：
        // 响应一旦提交，getHeaders() 就变成 ReadOnlyHttpHeaders，set() 直接抛
        // UnsupportedOperationException。放在 doFinally 里写过一版，结果成功请求的响应早已提交，
        // 异常把同一个 try 块里的审计一起带走 —— 表现为"只有被拒请求进审计、成功请求全丢"。
        exchange.getResponse().beforeCommit(() -> {
            String appId   = exchange.getAttribute(CredentialAuthFilter.ATTR_APP_ID);
            String modelId = exchange.getAttribute("mg.modelId");
            if (appId != null && !CredentialAuthFilter.isPersonal(exchange)) {
                exchange.getResponse().getHeaders().set("X-Mg-App", appId);
            }
            if (modelId != null) exchange.getResponse().getHeaders().set("X-Mg-Model", modelId);
            if (timing != null) timing.committing();
            return Mono.empty();
        });

        return chain.filter(exchange)
                .doOnError(error -> {
                    if (timing != null) timing.failed(error);
                })
                .doFinally(signal -> {
                    long finishedNanos = timing == null ? 0 : System.nanoTime();
                    try {
                        // 下游填充的上下文，此刻才可用；请求被中途拒绝时对应字段为 null，属正常
                        String appId    = exchange.getAttribute(CredentialAuthFilter.ATTR_APP_ID);
                        String credType = exchange.getAttribute(CredentialAuthFilter.ATTR_CRED_TYPE);
                        String modelId  = exchange.getAttribute("mg.modelId");
                        String errorMsg = exchange.getAttribute("mg.errorMsg");

                        long latencyMs = System.currentTimeMillis() - startMs;
                        // Spring 6：getStatusCode() 返回 HttpStatusCode 接口（可承载非标准码），
                        // 不再是 HttpStatus 枚举；这里只取数值写审计，无需转成枚举
                        HttpStatusCode status = exchange.getResponse().getStatusCode();
                        int httpStatus = status != null ? status.value() : 0;

                        byte[] requestBytes = exchange.getAttribute("mg.bodyBytes");
                        ResponseCapture capture = exchange.getAttribute(PayloadCaptureFilter.ATTR_RESPONSE_BYTES);
                        // TAIL 模式下这只是尾部若干 KB，不是完整响应；总字节数单独取，
                        // 供解析器在找不到 usage 时做估算兜底（用尾巴长度会严重少算）
                        byte[] responseBytes = capture == null || capture.isEmpty() ? null : capture.toByteArray();
                        long totalResponseBytes = capture == null ? 0L : capture.totalBytes();
                        boolean stream = PayloadCaptureFilter.isStreamResponse(exchange);

                        // Token 解析**不受报文开关控制**，始终执行：
                        // 月度配额（RateLimitService.checkAllQuotas 的月 Token 层）与全部用量统计都依赖它。
                        // 此前这两个参数是硬编码的 0，导致审计表 token 恒为 0、月度配额从未生效过。
                        // 只取 usage 不拼正文，成本可忽略——2026-08-18 前 parseUsageOnly 名不副实，
                        // 实际会全量拼正文，压测证实是并发升高时拖慢事件循环线程的主因之一，已修复为
                        // 尾部有限帧数反向扫描（见 UpstreamResponseParser）。本 doFinally 之所以能继续
                        // 同步跑在调用线程（不 subscribeOn 到 boundedElastic），前提就是这里每一步都是
                        // 有界的：parseUsageOnly 现在最多解析尾部 20 帧，audit/payload 均只是队列 offer。
                        // 谁再往这个 doFinally 里加无界或阻塞操作，必须同步挪线程，不能想当然继续同步跑。
                        // 服务流量**跳过 usage 解析**：那是 OpenAI 帧格式专用的，
                        // 通用服务的响应里根本没有 usage 字段，解析纯属白跑一遍尾部扫描。
                        // 这也是服务链路比模型链路轻的一环。
                        var telemetry = (com.pab.ficc.ibp.modelgate.server.adapter.ResponseTelemetry)
                            exchange.getAttribute(com.pab.ficc.ibp.modelgate.server.adapter.ResponseTelemetry.EXCHANGE_ATTRIBUTE);
                        UpstreamResponseParser.ParsedResponse parsed = telemetry != null && telemetry.hasUsage()
                                ? new UpstreamResponseParser.ParsedResponse(telemetry.inputTokens(), telemetry.outputTokens(),
                                    UpstreamResponseParser.SOURCE_USAGE, null, telemetry.finishReason())
                                : (responseBytes == null || trafficType == TrafficType.SERVICE)
                                ? UpstreamResponseParser.ParsedResponse.empty()
                                : responseParser.parseUsageOnly(responseBytes, stream, requestBytes,
                                        totalResponseBytes);
                        if (telemetry != null && telemetry.errorCode() != null) errorMsg = "Provider error: " + telemetry.errorCode();

                        // Netty 开始上游路由后设置该标记，连接失败也属于模型调用。
                        boolean modelCall = trafficType == TrafficType.MODEL
                                && org.springframework.cloud.gateway.support.ServerWebExchangeUtils.isAlreadyRouted(exchange);
                        Boolean callSuccess = modelCall ? signal == reactor.core.publisher.SignalType.ON_COMPLETE
                                && httpStatus >= 200 && httpStatus < 300 && errorMsg == null : null;
                        String serviceId = exchange.getAttribute(ServiceAuthFilter.ATTR_SERVICE_ID);
                        String trafficTypeCode = trafficType == TrafficType.SERVICE ? "service" : "model";

                        // 全量审计：appId 为空表示鉴权阶段即被拒（mg_audit_log.app_id 本就可空）。
                        // 这类记录是排查"谁在拿无效凭证反复试"的唯一依据，不能因为没有 appId 就丢掉。
                        // 本块内不得再放任何可能抛异常的操作，审计必须是 doFinally 里的第一等公民
                        auditService.log(appId, modelId, credType, clientIp,
                                requestPath, httpStatus, latencyMs,
                                parsed.inputTokens(), parsed.outputTokens(), parsed.tokenSource(),
                                errorMsg, traceId, trafficTypeCode, serviceId,
                                trafficType == TrafficType.SERVICE ? null : codeBuddyUsageIdentity.readUserId(
                                        appId, exchange.getRequest().getHeaders()),
                                modelCall ? startMs : null, callSuccess);

                        // 报文留档：仅当该 (appId, modelId) 授权行开了开关。
                        // submit 只入队不解析，O(1)，不阻塞
                        // capture.isFullMode() 是必要条件：TAIL 模式手里只有尾巴，
                        // 落库会写进去一段残缺原文，比不记还糟。PayloadCaptureFilter 已按
                        // 同一套开关决定模式，这里再判一次是防止两边判断漂移。
                        if (trafficType == TrafficType.SERVICE) {
                            // 服务流量：开关在 mg_service 上，PayloadCaptureFilter(-145) 已按它
                            // 决定采不采（isFullMode 就是那个判断的结果）。这里不再重复查一次库——
                            // 与模型侧"再判一次防漂移"的取舍不同：模型侧两处判断读的是同一张授权表、
                            // 成本是一次缓存命中；服务侧只需读 capture 模式即可，没有第二个来源会漂移。
                            if (appId != null && serviceId != null && responseBytes != null
                                    && capture.isFullMode()) {
                                payloadService.submit(traceId, appId, null, "service", serviceId,
                                        exchange.getRequest().getMethod().name(), fullPath(exchange),
                                        exchange.getRequest().getHeaders(), requestBytes, responseBytes,
                                        stream, Boolean.TRUE.equals(exchange.getAttribute(
                                                PayloadCaptureFilter.ATTR_RESPONSE_TRUNCATED)),
                                        httpStatus);
                            }
                        } else if (appId != null && modelId != null && responseBytes != null
                                && capture.isFullMode()
                                && modelAuthService.isPayloadLogEnabled(appId, modelId)) {
                            var request = exchange.getRequest();
                            boolean personal = CredentialAuthFilter.isPersonal(exchange);
                            // 个人报文只保存协议所需的请求头与路径，避免把个人 Key 或 URL 参数写入留档。
                            HttpHeaders headers = request.getHeaders();
                            if (personal) {
                                headers = new HttpHeaders();
                                for (String name : java.util.List.of(HttpHeaders.CONTENT_TYPE, HttpHeaders.ACCEPT)) {
                                    var values = request.getHeaders().get(name);
                                    if (values != null) headers.addAll(name, values);
                                }
                            }
                            payloadService.submit(traceId, appId, modelId,
                                    request.getMethod().name(), personal ? request.getURI().getRawPath() : fullPath(exchange),
                                    headers, requestBytes, responseBytes,
                                    stream, Boolean.TRUE.equals(exchange.getAttribute(
                                            PayloadCaptureFilter.ATTR_RESPONSE_TRUNCATED)),
                                    httpStatus);
                        }

                        // isDebugEnabled 守卫不是多余的：8 个参数的 log.debug 即使级别没开，
                        // varargs 的 Object[8] 装箱数组**仍会分配**，每请求一次。
                        if (log.isDebugEnabled()) {
                            log.debug("[Trace] 完成: appId={}, modelId={}, status={}, latency={}ms, tokens={}/{}({}), signal={}",
                                    appId, modelId, httpStatus, latencyMs,
                                    parsed.inputTokens(), parsed.outputTokens(), parsed.tokenSource(), signal);
                        }
                    } catch (Exception e) {
                        // doFinally 抛出的异常会打断响应收尾，而审计失败绝不该影响已经完成的业务请求。
                        // 必须就地吞掉并记 WARN——静默吞则审计断流时无人知晓
                        log.warn("[Trace] 审计记录写入失败（不影响本次请求）: traceId={}", traceId, e);
                    }
                    if (timing != null) timing.logCompletion(exchange, traceId, signal, finishedNanos);
                });
    }

    /**
     * 入站路径 + 原始 query，供报文回放还原原始请求。
     *
     * <p>取 {@code getRawPath()} 而不是 {@code getPath()}：留档要的是"当时发过来的那一串"，
     * 解码后再回放会把 {@code %2F} 之类的编码字符变成真正的分隔符，路径语义就变了。
     */
    private static String fullPath(ServerWebExchange exchange) {
        java.net.URI uri = exchange.getRequest().getURI();
        String path = uri.getRawPath();
        return uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
    }

}
