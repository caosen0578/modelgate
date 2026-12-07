package com.pab.ficc.ibp.modelgate.server.filter;

import com.pab.ficc.ibp.modelgate.server.adapter.ResponseTelemetry;
import com.pab.ficc.ibp.modelgate.server.common.SseHeartbeatSettings;
import com.pab.ficc.ibp.modelgate.server.domain.entity.ModelInstanceEntity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClientResponse;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** 单次模型响应的下行保活，仅用于采集及协议转换之后的 SSE 出流。 */
@Slf4j
final class SseHeartbeatWriter {
    private static final String REQUEST_SETTINGS_ATTRIBUTE = "mg.sseHeartbeatSettings";
    private static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(SseHeartbeatSettings.MAX_DURATION_SECONDS);
    private static final byte[] COMMENT = ": keep-alive\n\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] UTF8_BOM = {(byte) 0xef, (byte) 0xbb, (byte) 0xbf};
    /** 排队的是信号，每次真正写出时才生成 DataBuffer。 */
    private static final Output TICK = new Output(null);

    private final long startedNanos;
    private final long intervalNanos;
    private final DataBufferFactory buffers;
    private final ResponseTelemetry telemetry;
    private final String traceId;
    private final LongSupplier clock;
    private final Scheduler timer;
    private final Sinks.Empty<Void> inputEnded = Sinks.empty();
    private final SseEventBoundary boundary = new SseEventBoundary();

    private volatile long lastOutputNanos;
    private long lastAttemptNanos;
    private volatile boolean ended;
    // 下列状态只由合流后的写出顺序更新。
    private boolean preambleResolved;
    private int bomPrefixLength;
    private int heartbeatCount;

    private record RequestSettings(long startedNanos, int intervalSeconds) { }
    private record Output(DataBuffer modelChunk) { }

    static void startIfEnabled(ServerWebExchange exchange, ModelInstanceEntity model) {
        if (!Boolean.TRUE.equals(model.getSseHeartbeatEnabled())) {
            return;
        }
        Integer interval = model.getSseHeartbeatIntervalSeconds();
        int seconds = interval == null ? SseHeartbeatSettings.DEFAULT_INTERVAL_SECONDS : interval;
        if (SseHeartbeatSettings.isValidInterval(seconds)) {
            exchange.getAttributes().put(REQUEST_SETTINGS_ATTRIBUTE, new RequestSettings(System.nanoTime(), seconds));
        }
    }

    static SseHeartbeatWriter forResponse(ServerWebExchange exchange, HttpHeaders downstreamHeaders) {
        RequestSettings settings = exchange.getAttribute(REQUEST_SETTINGS_ATTRIBUTE);
        if (settings == null || HttpMethod.HEAD.equals(exchange.getRequest().getMethod())) {
            return null;
        }
        HttpClientResponse upstream = exchange.getAttribute(ServerWebExchangeUtils.CLIENT_RESPONSE_ATTR);
        if (!isSuccessfulSse(upstream, downstreamHeaders)) {
            return null;
        }
        String traceId = exchange.getAttribute(TraceWebFilter.ATTR_TRACE_ID);
        long headerNanos = System.nanoTime() - settings.startedNanos();
        log.debug("[SseHeartbeat] 收到上游 SSE 响应头: traceId={}, elapsedMs={}",
                traceId, TimeUnit.NANOSECONDS.toMillis(headerNanos));
        if (headerNanos >= WINDOW_NANOS) {
            return null;
        }
        // 心跳会增加下行字节数，原有定长和实体校验头不再适用。
        downstreamHeaders.remove(HttpHeaders.CONTENT_LENGTH);
        downstreamHeaders.remove(HttpHeaders.ETAG);
        downstreamHeaders.remove("Content-MD5");
        downstreamHeaders.remove("Digest");
        downstreamHeaders.remove("Content-Digest");
        downstreamHeaders.set("X-Accel-Buffering", "no");
        return new SseHeartbeatWriter(settings.startedNanos(), settings.intervalSeconds(),
                exchange.getResponse().bufferFactory(), exchange.getAttribute(ResponseTelemetry.EXCHANGE_ATTRIBUTE),
                traceId, System::nanoTime, Schedulers.parallel());
    }

    private static boolean isSuccessfulSse(HttpClientResponse upstream, HttpHeaders downstream) {
        if (upstream == null) {
            return false; // 只使用 Netty 已收到的上游状态，不提前提交一个默认成功响应。
        }
        int status = upstream.status().code();
        if (status < 200 || status >= 300 || status == 204 || status == 205 || status == 206) {
            return false;
        }
        var sourceHeaders = upstream.responseHeaders();
        if (!sourceHeaders.getAll(HttpHeaders.CONTENT_ENCODING).stream().allMatch("identity"::equalsIgnoreCase)
                || !downstream.getOrEmpty(HttpHeaders.CONTENT_ENCODING).stream().allMatch("identity"::equalsIgnoreCase)) {
            return false;
        }
        try {
            String type = sourceHeaders.get(HttpHeaders.CONTENT_TYPE);
            return type != null && isUtf8Sse(MediaType.parseMediaType(type)) && isUtf8Sse(downstream.getContentType());
        } catch (InvalidMediaTypeException ex) {
            return false;
        }
    }

    private static boolean isUtf8Sse(MediaType type) {
        return type != null && MediaType.TEXT_EVENT_STREAM.equalsTypeAndSubtype(type)
                && (type.getCharset() == null || StandardCharsets.UTF_8.equals(type.getCharset()));
    }

    SseHeartbeatWriter(long startedNanos, int intervalSeconds, DataBufferFactory buffers, ResponseTelemetry telemetry,
                       String traceId, LongSupplier clock, Scheduler timer) {
        this.startedNanos = startedNanos;
        this.intervalNanos = TimeUnit.SECONDS.toNanos(intervalSeconds);
        this.buffers = buffers;
        this.telemetry = telemetry;
        this.traceId = traceId;
        this.clock = clock;
        this.timer = timer;
        this.lastOutputNanos = startedNanos;
        this.lastAttemptNanos = startedNanos;
    }

    Flux<DataBuffer> write(Flux<? extends DataBuffer> original) {
        // 一个上游订阅，一条有序出流。预取为 1，慢客户端最多暂存一个脉冲信号，过期信号在出流时丢弃。
        Flux<Output> model = original.map(Output::new).doOnTerminate(this::stop);
        return Flux.mergeDelayError(1, model, ticks())
                .<DataBuffer>handle((item, output) -> {
                    DataBuffer buffer = item == TICK ? heartbeat() : modelBytes(item.modelChunk());
                    if (buffer != null) {
                        output.next(buffer);
                    }
                })
                .concatWith(Mono.defer(this::pendingPreamble))
                .onErrorResume(error -> Mono.defer(this::pendingPreamble).concatWith(Mono.error(error)))
                .doOnDiscard(Output.class, item -> {
                    if (item != TICK) {
                        DataBufferUtils.release(item.modelChunk());
                    }
                })
                .doFinally(signal -> {
                    stop();
                    log.debug("[SseHeartbeat] SSE 结束: traceId={}, signal={}, elapsedMs={}, heartbeats={}, providerError={}",
                            traceId, signal, elapsedMillis(), heartbeatCount, telemetry == null ? null : telemetry.errorCode());
                });
    }

    private Flux<Output> ticks() {
        return Mono.<Output>defer(() -> {
            long now = clock.getAsLong();
            if (!canSendAt(now)) {
                return Mono.empty();
            }
            // 真实输出可能不断续期。定时器醒来后重算，避免为每个模型分块创建定时任务。
            long wait = Math.max(intervalNanos - (now - lastOutputNanos), intervalNanos - (now - lastAttemptNanos));
            long remaining = WINDOW_NANOS - (now - startedNanos);
            Duration delay = Duration.ofNanos(Math.max(0, Math.min(remaining, wait)));
            return Mono.delay(delay, timer).handle((ignored, output) -> {
                long tick = clock.getAsLong();
                if (canSendAt(tick) && tick - lastOutputNanos >= intervalNanos) {
                    lastAttemptNanos = tick;
                    output.next(TICK);
                }
            });
        }).repeat(() -> canSendAt(clock.getAsLong()))
                .takeUntilOther(inputEnded.asMono())
                .onBackpressureDrop()
                .onErrorResume(error -> {
                    // 保活动作失败只关闭本次保活，真实响应仍由原有链路处理。
                    log.debug("[SseHeartbeat] 保活定时器结束: traceId={}, reason={}", traceId, error.toString());
                    return Flux.empty();
                });
    }

    private boolean canSendAt(long now) {
        return !ended && now - startedNanos < WINDOW_NANOS
                && (telemetry == null || !telemetry.isStreamTerminal() && telemetry.errorCode() == null);
    }

    private DataBuffer heartbeat() {
        long now = clock.getAsLong();
        if (!canSendAt(now) || now - lastOutputNanos < intervalNanos
                || !boundary.canInsertComment() || !preambleResolved && bomPrefixLength > 0) {
            return null;
        }
        lastOutputNanos = now;
        if (++heartbeatCount == 1) {
            log.debug("[SseHeartbeat] 写出首个心跳: traceId={}, elapsedMs={}", traceId, elapsedMillis());
        }
        return buffers.wrap(COMMENT);
    }

    private DataBuffer modelBytes(DataBuffer buffer) {
        if (buffer.readableByteCount() == 0) {
            return buffer;
        }
        int ignoredLeadingBytes = 0;
        if (!preambleResolved) {
            int previousPrefix = bomPrefixLength;
            int index = buffer.readPosition();
            while (index < buffer.writePosition() && bomPrefixLength < UTF8_BOM.length
                    && buffer.getByte(index) == UTF8_BOM[bomPrefixLength]) {
                bomPrefixLength++;
                index++;
            }
            boolean hasBom = bomPrefixLength == UTF8_BOM.length;
            if (!hasBom && index == buffer.writePosition()) {
                DataBufferUtils.release(buffer);
                return null; // UTF-8 BOM 可被网络拆分，最多暂存两个开头字节。
            }
            preambleResolved = true;
            if (hasBom && heartbeatCount > 0) {
                // 若已在帧前发心跳，BOM 已不在流开头。移除这三个前导字节，避免首个 data 字段失效。
                buffer.readPosition(index);
                if (buffer.readableByteCount() == 0) {
                    DataBufferUtils.release(buffer);
                    return null;
                }
            } else {
                ignoredLeadingBytes = hasBom ? UTF8_BOM.length : 0;
                if (previousPrefix > 0) {
                    buffer = restorePrefix(buffer, previousPrefix);
                }
            }
        }
        lastOutputNanos = clock.getAsLong();
        boolean seen = boundary.sawDataEvent();
        boundary.accept(buffer, ignoredLeadingBytes);
        if (!seen && boundary.sawDataEvent()) {
            log.debug("[SseHeartbeat] 写出首个模型事件: traceId={}, elapsedMs={}", traceId, elapsedMillis());
        }
        return buffer;
    }

    private DataBuffer restorePrefix(DataBuffer buffer, int length) {
        try {
            return buffers.allocateBuffer(length + buffer.readableByteCount())
                    .write(UTF8_BOM, 0, length).write(buffer);
        } finally {
            DataBufferUtils.release(buffer);
        }
    }

    private Mono<DataBuffer> pendingPreamble() {
        if (preambleResolved || bomPrefixLength == 0) {
            return Mono.empty();
        }
        preambleResolved = true;
        return Mono.just(buffers.allocateBuffer(bomPrefixLength).write(UTF8_BOM, 0, bomPrefixLength));
    }

    private void stop() {
        ended = true;
        inputEnded.tryEmitEmpty();
    }

    private long elapsedMillis() {
        return TimeUnit.NANOSECONDS.toMillis(clock.getAsLong() - startedNanos);
    }
}
