package com.pab.ficc.ibp.modelgate.server.admin;

import com.pab.ficc.ibp.modelgate.server.common.AdminScheduler;
import com.pab.ficc.ibp.modelgate.server.common.ApplicationPaths;
import com.pab.ficc.ibp.modelgate.server.constant.UrlConstant;
import com.pab.ficc.idp.cb.user.api.vo.platform.TeamUsageDirectoryVo;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.http.HttpMethod;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** 管理报表入口先计算数据范围。将同一份范围传递给查询、导出和详情。 */
@Component
@RequiredArgsConstructor
public class GatewayReportScopeFilter implements WebFilter {
    private final GatewayReportScope access;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (exchange.getRequest().getMethod() == HttpMethod.OPTIONS) return chain.filter(exchange);
        String path = ApplicationPaths.path(exchange.getRequest());
        String menu = menu(path);
        if (menu == null) return chain.filter(exchange);
        return Mono.fromCallable(() -> access.resolve(exchange.getRequest().getHeaders(), menu))
                .subscribeOn(AdminScheduler.get()).timeout(AdminScheduler.REQUEST_TIMEOUT)
                .flatMap(view -> chain.filter(exchange).contextWrite(context -> context.put(GatewayReportScope.View.class, view)));
    }

    private static String menu(String path) {
        if (path.startsWith(UrlConstant.MG_AUDIT + "/") || path.equals(UrlConstant.MG_STATS + UrlConstant.USAGE)
                || path.equals(UrlConstant.MG_STATS + "/personal/usage")) return TeamUsageDirectoryVo.AUDIT_MENU;
        // 最近服务路径属于接入示例，按已有访问权限提供。
        if (path.startsWith(UrlConstant.MG_PAYLOAD + "/") && !path.equals(UrlConstant.MG_PAYLOAD + UrlConstant.RECENT_PATHS)
                && !path.equals(UrlConstant.MG_PAYLOAD + UrlConstant.META)) {
            return TeamUsageDirectoryVo.PAYLOAD_MENU;
        }
        if (path.equals(UrlConstant.MG_STATS + "/model-usage") || path.equals(UrlConstant.MG_STATS + "/user-usage")) {
            return TeamUsageDirectoryVo.USAGE_MENU;
        }
        return null;
    }
}
