package com.pab.ficc.ibp.modelgate.server.controller;

import com.pab.ficc.ibp.modelgate.server.constant.UrlConstant;
import com.pab.ficc.ibp.modelgate.server.domain.Result;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView.EndDeployment;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView.ReleaseDeployment;
import com.pab.ficc.ibp.modelgate.server.domain.vo.ModelMonitorAdminView.SaveSettings;
import com.pab.ficc.ibp.modelgate.server.service.monitor.ModelMonitorConfigurationService;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.http.CacheControl;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.Callable;

/** 模型监控的结构化配置入口，沿用网关配置菜单下的管理面权限。 */
@RestController
@RequestMapping(UrlConstant.MG_CONFIG)
public class ModelMonitorConfigController {
    private final ModelMonitorConfigurationService settings;

    public ModelMonitorConfigController(ModelMonitorConfigurationService settings) {
        this.settings = settings;
    }

    @Operation(summary = "查看模型监控配置与采集进程状态")
    @GetMapping(UrlConstant.MODEL_MONITOR_CONFIG)
    public Mono<Result<ModelMonitorAdminView>> modelMonitor(
            @RequestParam(name = "statusOnly", defaultValue = "false") boolean statusOnly, ServerHttpResponse response) {
        response.getHeaders().setCacheControl(CacheControl.noStore());
        return admin(() -> settings.overview(statusOnly));
    }

    @Operation(summary = "保存模型监控全局设置")
    @PutMapping(UrlConstant.MODEL_MONITOR_SAVE_SETTINGS)
    public Mono<Result<PublishedVersion>> saveSettings(@RequestBody SaveSettings request, ServerHttpRequest http) {
        return admin(() -> new PublishedVersion(settings.saveSettings(request, operator(http))));
    }

    @Operation(summary = "发布模型监控部署")
    @PutMapping(UrlConstant.MODEL_MONITOR_RELEASE_DEPLOYMENT)
    public Mono<Result<PublishedVersion>> releaseDeployment(@RequestBody ReleaseDeployment request, ServerHttpRequest http) {
        return admin(() -> new PublishedVersion(settings.releaseDeployment(request, operator(http))));
    }

    @Operation(summary = "结束或撤销模型监控部署")
    @PutMapping(UrlConstant.MODEL_MONITOR_END_DEPLOYMENT)
    public Mono<Result<PublishedVersion>> endDeployment(@RequestBody EndDeployment request, ServerHttpRequest http) {
        return admin(() -> new PublishedVersion(settings.endDeployment(request, operator(http))));
    }

    private static String operator(ServerHttpRequest request) {
        return request.getHeaders().getFirst("X-Admin-User");
    }

    private static <T> Mono<Result<T>> admin(Callable<T> request) {
        return Mono.fromCallable(request).subscribeOn(Schedulers.boundedElastic()).map(Result::success);
    }

    public record PublishedVersion(long revision) {}
}
