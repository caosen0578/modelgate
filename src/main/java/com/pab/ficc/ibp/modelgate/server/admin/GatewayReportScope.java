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
import com.pab.ficc.idp.cb.user.api.vo.platform.TeamUsageDirectoryVo;
import feign.FeignException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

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
        String identity = requiredIdentity(headers);
        try {
            var result = directory.gatewayDirectory(identity, menu);
            if (result == null || result.grants() == null || result.people() == null
                    || result.people().size() > 100000 || result.mode() == null || result.actorUm() == null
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
        var identity = headers.get(TeamUsageDirectoryFeignApi.IDENTITY_HEADER);
        if (ums.isEmpty() || identity == null || identity.size() != 1 || identity.get(0).isBlank()) return Map.of();
        try {
            var result = directory.personalNames(identity.get(0), List.copyOf(ums), null);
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
        var identity = headers.get(TeamUsageDirectoryFeignApi.IDENTITY_HEADER);
        if (identity == null || identity.size() != 1 || identity.get(0).isBlank()) return List.of();
        try {
            return directory.personalNames(identity.get(0), List.of(), keyword).keySet().stream()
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

    /** 在发起 Feign 前检查入口网关注入的身份头。报错只包含头名，避免记录身份内容。 */
    private static String requiredIdentity(HttpHeaders headers) {
        String header = TeamUsageDirectoryFeignApi.IDENTITY_HEADER;
        var values = headers.get(header);
        if (values == null || values.isEmpty()) {
            throw new BusinessException(ErrorCode.ADMIN_AUTH_REQUIRED, "缺少有效的网关登录身份（未收到 " + header + "）");
        }
        if (values.size() != 1 || values.get(0).isBlank()) {
            throw new BusinessException(ErrorCode.ADMIN_AUTH_REQUIRED, "缺少有效的网关登录身份（" + header + " 为空或重复）");
        }
        return values.get(0);
    }

    public static BusinessException denied() {
        return new BusinessException(ErrorCode.DATA_SCOPE_DENIED);
    }

    private static BusinessException unavailable() {
        return new BusinessException(ErrorCode.DATA_SCOPE_UNAVAILABLE);
    }
}
