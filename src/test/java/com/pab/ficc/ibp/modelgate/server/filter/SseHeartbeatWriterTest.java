package com.pab.ficc.ibp.modelgate.server.filter;

import com.pab.ficc.ibp.modelgate.server.adapter.ResponseTelemetry;
import io.netty.buffer.PooledByteBufAllocator;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class SseHeartbeatWriterTest {
    private static final String PULSE = ": keep-alive\n\n";
    private static final String DATA = "data: {\"delta\":\"回答\"}\n\n";
    private static final String DONE = "data: [DONE]\n\n";
    private final VirtualTimeScheduler scheduler = VirtualTimeScheduler.create();
    private final NettyDataBufferFactory buffers = new NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT);
    private final ResponseTelemetry telemetry = new ResponseTelemetry();

    @Test
    void crossesTheIdleLimitBeforeAndBetweenRealEventsWithOneUpstreamSubscription() {
        var subscriptions = new AtomicInteger();
        var upstream = Flux.concat(after(151, DATA), after(135, DONE))
                .doOnSubscribe(ignored -> subscriptions.incrementAndGet());
        StepVerifier.withVirtualTime(() -> output(0, upstream), () -> scheduler, Long.MAX_VALUE)
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(150)).expectNext(PULSE, PULSE, PULSE, PULSE, PULSE)
                .thenAwait(Duration.ofSeconds(1)).expectNext(DATA)
                .expectNoEvent(Duration.ofSeconds(29))
                .thenAwait(Duration.ofSeconds(91)).expectNext(PULSE, PULSE, PULSE, PULSE)
                .thenAwait(Duration.ofSeconds(15)).expectNext(DONE)
                .verifyComplete();
        assertEquals(1, subscriptions.get());
    }

    @Test
    void preservesSplitFramesAndCarriageReturns() {
        var upstream = Flux.concat(Mono.fromSupplier(() -> bytes("data: {\"x\":")),
                after(65, "1}\r\n\r"), after(65, "\n"), after(35, DONE));
        StepVerifier.withVirtualTime(() -> output(0, upstream), () -> scheduler, Long.MAX_VALUE)
                .expectSubscription()
                .expectNext("data: {\"x\":")
                .expectNoEvent(Duration.ofSeconds(64))
                .thenAwait(Duration.ofSeconds(1)).expectNext("1}\r\n\r")
                .expectNoEvent(Duration.ofSeconds(64))
                .thenAwait(Duration.ofSeconds(1)).expectNext("\n")
                .thenAwait(Duration.ofSeconds(30)).expectNext(PULSE)
                .thenAwait(Duration.ofSeconds(5)).expectNext(DONE)
                .verifyComplete();
    }

    @Test
    void countsHeaderWaitTowardsTheCapWithoutCuttingTheUpstreamBody() {
        long dispatched = -Duration.ofSeconds(540).toNanos();
        var upstream = Flux.concat(after(55, DATA), after(15, DONE));
        StepVerifier.withVirtualTime(() -> output(dispatched, upstream), () -> scheduler, Long.MAX_VALUE)
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(30)).expectNext(PULSE, PULSE)
                .thenAwait(Duration.ofSeconds(25)).expectNext(DATA)
                .thenAwait(Duration.ofSeconds(15)).expectNext(DONE)
                .verifyComplete();
    }

    @Test
    void dropsPendingHeartbeatWhenSlowClientRequestsAfterDeadline() {
        StepVerifier.withVirtualTime(() -> output(0, after(610, DONE).flux()), () -> scheduler, 0)
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(605))
                .thenRequest(1)
                .thenAwait(Duration.ofSeconds(5)).expectNext(DONE)
                .verifyComplete();
    }

    @Test
    void preservesFirstEventWhenBomArrivesAfterHeartbeatInSeparateChunks() {
        var upstream = Flux.concat(Mono.delay(Duration.ofSeconds(31), scheduler)
                        .map(ignored -> buffers.wrap(new byte[]{(byte) 0xef})),
                Mono.delay(Duration.ofSeconds(1), scheduler)
                        .map(ignored -> buffers.allocateBuffer().write((byte) 0xbb).write((byte) 0xbf)
                                .write(DATA.getBytes(StandardCharsets.UTF_8))));
        StepVerifier.withVirtualTime(() -> output(0, upstream), () -> scheduler, Long.MAX_VALUE)
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(32)).expectNext(PULSE, DATA)
                .verifyComplete();
    }

    @Test
    void stopsAfterProtocolEndAndStillReportsTransportErrors() {
        var failure = new IllegalStateException("simulated upstream disconnect");
        var upstream = Flux.concat(after(1, DONE).doOnNext(ignored -> telemetry.markStreamTerminal()),
                Mono.delay(Duration.ofSeconds(100), scheduler).then(Mono.<DataBuffer>error(failure)));
        StepVerifier.withVirtualTime(() -> output(0, upstream), () -> scheduler, Long.MAX_VALUE)
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(1)).expectNext(DONE)
                .expectNoEvent(Duration.ofSeconds(99))
                .thenAwait(Duration.ofSeconds(1)).expectErrorMatches(error -> error == failure)
                .verify(Duration.ofSeconds(4));
    }

    @Test
    void cancellationReleasesTheUpstreamAndQueuedPooledBuffer() {
        var cancelled = new AtomicInteger();
        var pooled = buffers.allocateBuffer().write(DATA.getBytes(StandardCharsets.UTF_8));
        var upstream = Flux.concat(Flux.just((DataBuffer) pooled), Flux.<DataBuffer>never())
                .doOnCancel(cancelled::incrementAndGet);
        StepVerifier.withVirtualTime(() -> output(0, upstream), () -> scheduler, 0)
                .expectSubscription()
                .thenAwait(Duration.ofSeconds(40))
                .thenCancel()
                .verify(Duration.ofSeconds(4));
        assertEquals(1, cancelled.get());
        assertFalse(pooled.isAllocated());
    }

    private Flux<String> output(long dispatched, Flux<? extends DataBuffer> upstream) {
        return new SseHeartbeatWriter(dispatched, 30, buffers, telemetry, "test",
                () -> scheduler.now(TimeUnit.NANOSECONDS), scheduler).write(upstream).map(buffer -> {
                    try {
                        return buffer.toString(StandardCharsets.UTF_8);
                    } finally {
                        DataBufferUtils.release(buffer);
                    }
                });
    }

    private Mono<DataBuffer> after(long seconds, String text) {
        return Mono.delay(Duration.ofSeconds(seconds), scheduler).map(ignored -> bytes(text));
    }

    private DataBuffer bytes(String text) {
        return buffers.wrap(text.getBytes(StandardCharsets.UTF_8));
    }
}
