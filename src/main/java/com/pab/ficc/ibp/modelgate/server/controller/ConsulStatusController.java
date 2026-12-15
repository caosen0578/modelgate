package com.pab.ficc.ibp.modelgate.server.controller;

import com.pab.ficc.ibp.modelgate.server.common.ServiceState;
import com.pab.ficc.ibp.modelgate.server.constant.UrlConstant;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Consul Agent 的独立就绪探针，启动未完成和摘流量期间返回 503。 */
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "modelgate.service-registry", name = "enabled", havingValue = "true")
public class ConsulStatusController {
    private final ServiceState state;

    @GetMapping(UrlConstant.CONSUL_STATUS)
    public ResponseEntity<Void> status() {
        return ResponseEntity.status(state.isAvailable() ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).build();
    }
}
