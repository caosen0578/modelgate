package com.pab.ficc.ibp.modelgate.server.filter;

import org.springframework.core.io.buffer.DataBuffer;

import java.nio.ByteBuffer;

/** 增量检查出流字节的 SSE 边界，不复制或解析模型的 JSON。 */
final class SseEventBoundary {
    private static final byte[] DATA_FIELD = {'d', 'a', 't', 'a'};

    private boolean atBoundary = true;
    private boolean lineHasBytes;
    private boolean previousCr;
    private boolean eventHasData;
    private boolean sawDataEvent;
    private int dataPrefixLength;

    boolean canInsertComment() {
        // 分块结尾的 CR 可能是下一块 CRLF 的一部分，等确认后才允许插入。
        return atBoundary && !previousCr;
    }

    boolean sawDataEvent() {
        return sawDataEvent;
    }

    void accept(DataBuffer buffer, int ignoredLeadingBytes) {
        try (var buffers = buffer.readableByteBuffers()) {
            while (buffers.hasNext()) {
                ByteBuffer bytes = buffers.next();
                int skip = Math.min(ignoredLeadingBytes, bytes.remaining());
                bytes.position(bytes.position() + skip);
                ignoredLeadingBytes -= skip;
                while (bytes.hasRemaining()) {
                    accept(bytes.get());
                }
            }
        }
    }

    private void accept(byte value) {
        if (previousCr && value == '\n') {
            previousCr = false;
            return;
        }
        previousCr = value == '\r';
        if (previousCr || value == '\n') {
            if (lineHasBytes) {
                eventHasData |= dataPrefixLength >= DATA_FIELD.length;
            } else {
                atBoundary = true;
                sawDataEvent |= eventHasData;
                eventHasData = false;
            }
            lineHasBytes = false;
            dataPrefixLength = 0;
            return;
        }
        lineHasBytes = true;
        atBoundary = false;
        if (!sawDataEvent && !eventHasData && dataPrefixLength >= 0 && dataPrefixLength <= DATA_FIELD.length) {
            int expected = dataPrefixLength == DATA_FIELD.length ? ':' : DATA_FIELD[dataPrefixLength];
            dataPrefixLength = value == expected ? dataPrefixLength + 1 : -1;
        }
    }
}
