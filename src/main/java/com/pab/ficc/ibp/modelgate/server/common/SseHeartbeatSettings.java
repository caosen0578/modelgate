package com.pab.ficc.ibp.modelgate.server.common;

import java.math.BigDecimal;

/** 模型业务 SSE 的保活配置。保活窗口独立于模型管理测试和转发的超时。 */
public final class SseHeartbeatSettings {

    public static final int DEFAULT_INTERVAL_SECONDS = 30;
    /** 对 120 秒的入口空闲时限至少预留 30 秒。 */
    public static final int MAX_INTERVAL_SECONDS = 90;
    /** 从网关发出上游请求开始计时，沿用当前目标模型域名的 600 秒时限。 */
    public static final int MAX_DURATION_SECONDS = 600;

    private SseHeartbeatSettings() {
    }

    /** 使用精确转换，避免管理接口把 1.5 秒隐式截断成 1 秒。缺省值交给保存逻辑处理。 */
    public static Integer parseIntervalSeconds(BigDecimal seconds) {
        if (seconds == null) {
            return null;
        }
        try {
            int interval = seconds.intValueExact();
            validateIntervalSeconds(interval);
            return interval;
        } catch (ArithmeticException ex) {
            throw invalidInterval();
        }
    }

    public static boolean isValidInterval(int seconds) {
        return seconds >= 1 && seconds <= MAX_INTERVAL_SECONDS;
    }

    public static void validateIntervalSeconds(Integer seconds) {
        if (seconds != null && !isValidInterval(seconds)) {
            throw invalidInterval();
        }
    }

    private static BusinessException invalidInterval() {
        return new BusinessException(ErrorCode.INVALID_PARAMETER,
                "SSE 心跳间隔须为 1～" + MAX_INTERVAL_SECONDS + " 秒整数");
    }
}
