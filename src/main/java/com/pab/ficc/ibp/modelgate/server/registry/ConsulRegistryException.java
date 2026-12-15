package com.pab.ficc.ibp.modelgate.server.registry;

/** 行内 Agent 或健康实例不可用，消息仅包含诊断状态。 */
public class ConsulRegistryException extends RuntimeException {
    public ConsulRegistryException(String message) {
        super(message);
    }
}
