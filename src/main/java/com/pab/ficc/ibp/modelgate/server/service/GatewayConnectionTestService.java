package com.pab.ficc.ibp.modelgate.server.service;

import com.pab.ficc.ibp.modelgate.server.common.ApplicationPaths;
import com.pab.ficc.ibp.modelgate.server.common.BusinessException;
import com.pab.ficc.ibp.modelgate.server.common.ErrorCode;
import io.netty.channel.ChannelOption;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

/** 管理端以已有业务凭证测试固定的模型入口，不参与模型转发主链路。 */
@Service
public class GatewayConnectionTestService {
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(120);
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final Pattern BEARER = Pattern.compile("Bearer [A-Za-z0-9._~-]{1,256}");
    private static final Pattern AKSK = Pattern.compile("AKSK [A-Za-z0-9._~-]{1,128}:[0-9]{1,19}:[0-9a-fA-F]{64}");

    private final GatewayConfigService config;
    private final ModelService models;
    private final ApplicationPaths paths;
    // 拒绝跨地址重定向，避免将业务凭证带到未配置的地址。禁用连接重试，避免重复调用。
    private final WebClient client = WebClient.builder().clientConnector(new ReactorClientHttpConnector(HttpClient.create()
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5000).followRedirect(false).disableRetry(true))).build();

    public GatewayConnectionTestService(GatewayConfigService config, ModelService models, ApplicationPaths paths) {
        this.config = config;
        this.models = models;
        this.paths = paths;
    }

    /** status 为业务入口 HTTP 状态，连接失败为 0。elapsedMs 单位毫秒。 */
    public record TestResult(int status, String body, String traceId, String url, long elapsedMs, String message) {}

    /** 目的地址只取已保存的网关配置，默认使用本服务回环地址。 */
    public Mono<TestResult> test(String modelId, boolean stream, String authorization, InetSocketAddress local, boolean personal) {
        if (!BEARER.matcher(authorization).matches() && (personal || !AKSK.matcher(authorization).matches())) {
            return Mono.error(new BusinessException(ErrorCode.INVALID_PARAMETER, "测试凭证格式不正确"));
        }
        return Mono.fromCallable(() -> prepare(modelId, stream, local))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(probe -> send(probe, authorization));
    }

    private record Probe(URI uri, Map<String, ?> body) {}

    private Probe prepare(String modelId, boolean stream, InetSocketAddress local) {
        var model = models.getModelCached(modelId)
                .orElseThrow(() -> new BusinessException(ErrorCode.MODEL_NOT_FOUND));
        String base = config.findModelPublicBaseUrl().orElseGet(() -> {
            // 只从实际监听地址取端口，不用管理请求的 Host 或转发头。
            if (local == null || local.getPort() <= 0) {
                throw new BusinessException(ErrorCode.INVALID_PARAMETER, "请先在网关配置中填写模型对外接入地址");
            }
            return "http://127.0.0.1:" + local.getPort() + paths.publicPath("");
        });
        String type = model.getModelType() == null ? "chat" : model.getModelType();
        return switch (type) {
            case "embedding" -> new Probe(URI.create(base + "/v1/embeddings"),
                    Map.of("model", modelId, "input", "需要向量化的文本"));
            case "image" -> new Probe(URI.create(base + "/v1/images/generations"),
                    Map.of("model", modelId, "prompt", "一幅山水画"));
            case "audio" -> new Probe(URI.create(base + "/v1/audio/speech"),
                    Map.of("model", modelId, "input", "你好", "voice", "alloy"));
            default -> new Probe(URI.create(base + "/v1/chat/completions"),
                    Map.of("model", modelId, "messages", List.of(Map.of("role", "user", "content", "你好")), "stream", stream));
        };
    }

    private Mono<TestResult> send(Probe probe, String authorization) {
        long started = System.nanoTime();
        return client.post().uri(probe.uri()).contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, authorization).bodyValue(probe.body())
                .exchangeToMono(response -> read(response, probe.uri(), started))
                .timeout(TEST_TIMEOUT)
                .onErrorResume(TimeoutException.class, error ->
                        Mono.just(result(0, "", "", probe.uri(), started, "模型网关测试等待超时（120 秒）")))
                .onErrorResume(WebClientRequestException.class, error ->
                        Mono.just(result(0, "", "", probe.uri(), started, "管理后端无法连接模型网关，请核对业务域名及网络")));
    }

    private Mono<TestResult> read(ClientResponse response, URI uri, long started) {
        int status = response.statusCode().value();
        String traceId = response.headers().asHttpHeaders().getFirst("X-Trace-Id");
        var contentType = response.headers().contentType().orElse(MediaType.APPLICATION_OCTET_STREAM);
        return DataBufferUtils.join(response.bodyToFlux(DataBuffer.class), MAX_RESPONSE_BYTES)
                .map(buffer -> {
                    try {
                        if (List.of("audio", "image", "video").contains(contentType.getType()) && buffer.readableByteCount() > 0) {
                            return "已收到 " + contentType + " 二进制响应（" + buffer.readableByteCount() + " 字节）";
                        }
                        return buffer.toString(UTF_8);
                    } finally {
                        DataBufferUtils.release(buffer);
                    }
                })
                .defaultIfEmpty("")
                .map(body -> result(status, body, traceId, uri, started,
                        response.statusCode().is3xxRedirection() ? "网关返回重定向，请配置可直接调用的业务入口" : ""))
                .onErrorResume(DataBufferLimitException.class, error ->
                        Mono.just(result(status, "", traceId, uri, started, "模型网关响应超过测试回显上限（1 MiB）")));
    }

    private static TestResult result(int status, String body, String trace, URI uri, long started, String message) {
        return new TestResult(status, body, trace == null ? "" : trace, uri.toString(),
                Duration.ofNanos(System.nanoTime() - started).toMillis(), message);
    }
}
