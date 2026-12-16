package com.pab.ficc.ibp.modelgate.server.admin;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pab.ficc.ibp.modelgate.server.common.BusinessException;
import com.pab.ficc.ibp.modelgate.server.common.ErrorCode;
import com.pab.ficc.ibp.modelgate.server.domain.entity.RequestPayloadEntity;
import com.pab.ficc.ibp.modelgate.server.mapper.RequestPayloadMapper;
import com.pab.ficc.ibp.modelgate.server.registry.ConsulRegistryException;
import com.pab.ficc.idp.cb.user.api.feign.TeamUsageDirectoryFeignApi;
import com.pab.ficc.idp.cb.user.api.security.ModelGateAdminTicket;
import com.pab.ficc.idp.cb.user.api.vo.platform.TeamUsageDirectoryVo;
import feign.FeignException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** 模型网关管理查询使用用户服务实时计算的权限，网关转发链不调用本组件。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class GatewayReportScope {
    private final TeamUsageDirectoryFeignApi directory;
    private final ObjectMapper json;
    private final RequestPayloadMapper payloads;

    /** 仅用于直连管理接口验签，和用户服务的签发密钥一致。 */
    @Value("${modelgate.admin-auth.ticket-key:}")
    private String adminTicketKey;

    /** ums 为全量时留空，其他情况下只包含当前登录人和可见下属。 */
    public record View(boolean all, Set<String> ums, String umsJson) {
        public boolean includes(String um) {
            return all || um != null && ums.contains(um.strip().toUpperCase(Locale.ROOT));
        }

        /** 对原网关库的个人接入主体执行绑定查询，大范围使用单个 JSON 参数。 */
        public void restrictPersonalApps(LambdaQueryWrapper<?> query) {
            if (all) return;
            if (ums.isEmpty()) {
                query.apply("1 = 0");
                return;
            }
            var sql = "app_id IN (SELECT ps.app_id FROM mg_app ps WHERE ps.subject_type = 'PERSONAL' AND ps.person_um IN (";
            if (umsJson != null) {
                query.apply(sql + "SELECT u.um FROM JSON_TABLE({0}, '$[*]' COLUMNS(um VARCHAR(100) PATH '$')) u))", umsJson);
            } else {
                String params = IntStream.range(0, ums.size()).mapToObj(i -> "{" + i + "}").collect(Collectors.joining(","));
                query.apply(sql + params + "))", ums.toArray());
            }
        }
    }

    /** 从请求上下文取本次范围，缺失时拒绝查询，防止管理接口无意退化成全量。 */
    public static <T> Mono<T> read(Function<View, T> query) {
        return Mono.deferContextual(context -> {
            if (!context.hasKey(View.class)) return Mono.error(unavailable());
            return Mono.fromCallable(() -> query.apply(context.get(View.class)));
        });
    }

    public View resolve(HttpHeaders headers, String menu) {
        String um = requiredUm(headers);
        try {
            var result = directory.gatewayDirectory(gatewayIdentity(um), menu);
            if (result == null || result.grants() == null || result.people() == null
                    || result.people().size() > 100000 || result.mode() == null || !um.equalsIgnoreCase(result.actorUm())
                    || !Set.of("ALL", "SELF", "SUBTREE").contains(result.mode())) throw unavailable();
            if (!result.grants().contains(menu)) throw denied();
            boolean all = "ALL".equals(result.mode());
            if (all != result.grants().contains(TeamUsageDirectoryVo.ALL_DATA)) throw unavailable();
            var ums = result.people().stream().map(person -> person.um().strip().toUpperCase(Locale.ROOT))
                    .collect(Collectors.toUnmodifiableSet());
            if (!all && (!ums.contains(result.actorUm().strip().toUpperCase(Locale.ROOT))
                    || ("SELF".equals(result.mode()) && ums.size() != 1))) throw unavailable();
            return new View(all, ums, ums.size() > 2000 ? json.writeValueAsString(ums) : null);
        } catch (FeignException ex) {
            if (ex.status() == 401) throw new BusinessException(ErrorCode.ADMIN_AUTH_REQUIRED, "用户服务未确认登录身份");
            if (ex.status() == 403) throw denied();
            log.warn("模型网关查询人员范围失败，用户服务状态={}", ex.status());
            throw unavailable();
        } catch (ConsulRegistryException ex) {
            log.warn("模型网关查询人员范围失败，原因={}", ex.getMessage());
            throw unavailable();
        } catch (JsonProcessingException | IllegalArgumentException | NullPointerException ex) {
            log.warn("模型网关收到无效的人员范围", ex);
            throw unavailable();
        }
    }

    /** 正文、回放和模型状态按报文实际归属校验，前端 UM 仅作为筛选条件。 */
    public void requirePayload(View view, long id) {
        if (view.all()) return;
        var query = new LambdaQueryWrapper<RequestPayloadEntity>().select(RequestPayloadEntity::getId)
                .eq(RequestPayloadEntity::getId, id).last("LIMIT 1");
        view.restrictPersonalApps(query);
        if (payloads.selectOne(query) == null) throw denied();
    }

    /** 接入用户使用主档最新名称；目录暂不可用时保留接入档案的存量名称。 */
    public Map<String, String> personalNames(HttpHeaders headers, Collection<String> ums) {
        if (ums.isEmpty()) return Map.of();
        String identity = optionalGatewayIdentity(headers);
        if (identity == null) return Map.of();
        try {
            var result = directory.personalNames(identity, List.copyOf(ums), null);
            return result == null ? Map.of() : result;
        } catch (FeignException ex) {
            log.warn("刷新接入用户姓名失败，用户服务状态={}", ex.status());
            return Map.of();
        } catch (ConsulRegistryException ex) {
            log.warn("刷新接入用户姓名失败，原因={}", ex.getMessage());
            return Map.of();
        }
    }

    /** 姓名搜索匹配全量主档，再在本地限定为已接入的 UM。 */
    public List<String> personalUmsByName(HttpHeaders headers, String keyword) {
        String identity = optionalGatewayIdentity(headers);
        if (identity == null) return List.of();
        try {
            return directory.personalNames(identity, List.of(), keyword).keySet().stream()
                    .map(um -> um.toUpperCase(Locale.ROOT)).toList();
        } catch (FeignException ex) {
            if (ex.status() == 400) throw new BusinessException(ErrorCode.INVALID_PARAMETER, "匹配人员过多，请缩小姓名范围");
            log.warn("接入用户姓名搜索暂不可用，用户服务状态={}", ex.status());
            return List.of();
        } catch (ConsulRegistryException ex) {
            log.warn("接入用户姓名搜索暂不可用，原因={}", ex.getMessage());
            return List.of();
        }
    }

    /** 直连管理请求必须先通过票据校验。权限查询只使用票据中的 UM。 */
    private String requiredUm(HttpHeaders headers) {
        var values = headers.get(ModelGateAdminTicket.HEADER);
        if (values == null || values.isEmpty()) {
            throw new BusinessException(ErrorCode.ADMIN_AUTH_REQUIRED, "未收到模型网关管理票据");
        }
        if (values.size() != 1 || values.get(0).isBlank()) {
            throw new BusinessException(ErrorCode.ADMIN_AUTH_REQUIRED, "模型网关管理票据为空或重复");
        }
        ModelGateAdminTicket verifier;
        try {
            verifier = new ModelGateAdminTicket(adminTicketKey);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.DATA_SCOPE_UNAVAILABLE, "模型网关管理票据验签密钥缺失或格式错误");
        }
        return verifier.verify(values.get(0), Instant.now()).orElseThrow(() ->
                new BusinessException(ErrorCode.ADMIN_AUTH_REQUIRED, "模型网关管理票据无效或已过期"));
    }

    /** 根据验签后的 UM 为 Feign 生成用户服务现有的 Base64(JSON) 身份头。 */
    private String gatewayIdentity(String verifiedUm) {
        try {
            return Base64.getEncoder().encodeToString(json.writeValueAsBytes(Map.of("um", verifiedUm)));
        } catch (JsonProcessingException ex) {
            throw unavailable();
        }
    }

    /** 姓名补全可使用已认证身份，票据不可用时继续显示接入档案姓名。 */
    private String optionalGatewayIdentity(HttpHeaders headers) {
        if (!headers.containsKey(ModelGateAdminTicket.HEADER)) return null;
        try {
            return gatewayIdentity(requiredUm(headers));
        } catch (BusinessException ex) {
            log.warn("接入用户姓名补全跳过，原因={}", ex.getMessage());
            return null;
        }
    }

    public static BusinessException denied() {
        return new BusinessException(ErrorCode.DATA_SCOPE_DENIED);
    }

    private static BusinessException unavailable() {
        return new BusinessException(ErrorCode.DATA_SCOPE_UNAVAILABLE);
    }
}
