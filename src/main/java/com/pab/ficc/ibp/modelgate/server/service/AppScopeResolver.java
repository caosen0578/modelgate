package com.pab.ficc.ibp.modelgate.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.pab.ficc.ibp.modelgate.server.admin.GatewayReportScope;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.pab.ficc.ibp.modelgate.server.common.BusinessException;
import com.pab.ficc.ibp.modelgate.server.common.AppSubject;
import com.pab.ficc.ibp.modelgate.server.common.ErrorCode;
import com.pab.ficc.ibp.modelgate.server.domain.entity.AppInfoEntity;
import com.pab.ficc.ibp.modelgate.server.domain.vo.PersonalAccessViews;
import com.pab.ficc.ibp.modelgate.server.mapper.AppMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 把管理面查询里的「appId + 应用编码」两个条件，翻译成审计/报文表上可执行的过滤条件。
 *
 * <p><b>为什么需要这一层</b>：{@code mg_audit_log} 与 {@code mg_request_payload} 里
 * <b>只有 {@code app_id}，没有 {@code app_code}</b>。要支持按应用编码筛选，只有两条路：
 * <ol>
 *   <li>把 {@code app_code} 冗余进这两张表 —— 需要改 DDL，并且采集侧（{@code TraceFilter} /
 *       {@code AuditService} / {@code PayloadService}）每请求都要多拿一次应用编码。
 *       <b>违反「不为管理功能增加每请求解析或数据库操作」，直接否掉。</b></li>
 *   <li><b>本类的做法</b>：管理面查询时先在 {@code mg_app}（管理表，行数是接入系统数量，
 *       内网量级在个位数到百级）把 {@code app_code} 解析成一组 {@code app_id}，
 *       再以 {@code app_id IN (...)} 去查大表。<b>转发热路径零改动</b>，
 *       多出来的一次小表查询只发生在管理员点「查询」的时候。</li>
 * </ol>
 *
 * <p><b>应用编码是精确匹配，不是模糊匹配</b>：它是编码而非名称，用户手里拿到的就是完整值；
 * 做成 {@code LIKE} 只会让 {@code app_code=CRM} 顺带命中 {@code CRM_TEST}，
 * 排查时把两个系统的流量混在一起看，比查不到更糟。
 *
 * <p><b>⚠️ 应用编码在库里不是全局唯一</b>（{@code mg_app} 的唯一键是 {@code app_id}，
 * {@code app_code} 的注释是"系统内唯一"），因此同一个编码可能落在不同 {@code sys_code} 下的
 * 多个应用上。所以解析结果是<b>一组</b> appId 而不是一个，这一点不能想当然。
 */
@Service
@RequiredArgsConstructor
public class AppScopeResolver {

    private final AppMapper appMapper;

    public AppInfoEntity requirePersonalByUm(String um) {
        String normalized = AppSubject.normalizeUm(um);
        AppInfoEntity user = lookupPersonal(normalized);
        if (user == null) throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "未开通个人接入: " + normalized);
        return user;
    }

    public AppInfoEntity findPersonalByUm(String um) {
        return lookupPersonal(AppSubject.normalizeUm(um));
    }

    private AppInfoEntity lookupPersonal(String um) {
        return appMapper.selectOne(new LambdaQueryWrapper<AppInfoEntity>()
                .eq(AppInfoEntity::getSubjectType, AppSubject.PERSONAL)
                .eq(AppInfoEntity::getPersonUm, um));
    }

    public Map<String, AppInfoEntity> personalUsersByAppId(List<String> appIds) {
        if (appIds.isEmpty()) return Map.of();
        return appMapper.selectList(new LambdaQueryWrapper<AppInfoEntity>()
                        .select(AppInfoEntity::getAppId, AppInfoEntity::getPersonUm, AppInfoEntity::getAppName)
                        .eq(AppInfoEntity::getSubjectType, AppSubject.PERSONAL)
                        .in(AppInfoEntity::getAppId, appIds.stream().distinct().toList()))
                .stream().collect(Collectors.toMap(AppInfoEntity::getAppId, Function.identity()));
    }

    /** 当前页已通过报表范围过滤，按接入标识批量补齐用于展示的姓名。 */
    public Map<String, PersonalAccessViews.UserOption> personalUserOptionsByAppId(
            List<String> appIds, GatewayReportScope.View visible) {
        var users = personalUsersByAppId(appIds).values();
        var names = visible.personalNames(users.stream().map(AppInfoEntity::getPersonUm).toList());
        return users.stream().collect(Collectors.toMap(AppInfoEntity::getAppId, user -> userOption(user, names)));
    }

    /** 报文详情在完成归属校验后，通过相同口径展示用户姓名。 */
    public PersonalAccessViews.UserOption personalUserOption(AppInfoEntity user, GatewayReportScope.View visible) {
        return userOption(user, visible.personalNames(List.of(user.getPersonUm())));
    }

    public List<PersonalAccessViews.UserOption> findPersonalUsers(String keyword, GatewayReportScope.View visible) {
        String fragment = keyword.strip().toUpperCase(Locale.ROOT);
        if (!fragment.matches("[A-Z0-9._-]{1,64}")) return List.of();
        var query = new LambdaQueryWrapper<AppInfoEntity>()
                .select(AppInfoEntity::getPersonUm, AppInfoEntity::getAppName)
                .eq(AppInfoEntity::getSubjectType, AppSubject.PERSONAL)
                .apply("person_um LIKE {0} ESCAPE '!'", "%" + fragment.replace("_", "!_") + "%")
                .orderByAsc(AppInfoEntity::getPersonUm);
        visible.restrictPersonalApps(query);
        var users = appMapper.selectPage(new Page<>(1, 20, false), query).getRecords();
        var names = visible.personalNames(users.stream().map(AppInfoEntity::getPersonUm).toList());
        return users.stream().map(user -> userOption(user, names)).toList();
    }

    /** UM 保留接入档案的格式，姓名优先使用同一 UM 对应的全量用户主档。 */
    private static PersonalAccessViews.UserOption userOption(AppInfoEntity user, Map<String, String> names) {
        String um = user.getPersonUm();
        String name = um == null ? null : names.get(um.strip().toUpperCase(Locale.ROOT));
        return new PersonalAccessViews.UserOption(um, name != null ? name : user.getAppName());
    }

    /**
     * 单个应用编码最多允许解析出多少个 appId。
     *
     * <p>超过就报错而不是照单全收：{@code IN (...)} 列表过长会让 MySQL 放弃走
     * {@code idx_app_id} 改走全表扫描，而审计表是全库增长最快的表。
     * 内网接入系统数量远达不到这个量级，真触发了说明查询条件本身有问题（比如编码填错成了通配值），
     * 此时提示用户补 appId 比默默扫全表正确。
     */
    public static final int MAX_MATCHES = 200;

    /**
     * 解析结果。三种互斥形态，调用方必须把三种都处理掉：
     *
     * <ul>
     *   <li>{@code matchNothing=true} —— 条件本身就注定查不到任何行（应用编码没有对应的应用，
     *       或 appId 与应用编码互相矛盾）。调用方<b>必须直接返回空页，不要去查大表</b>。
     *       这一形态最容易被漏掉：忘了处理就会退化成"没有 app 过滤条件"，
     *       结果是<b>把全部系统的数据当成该应用编码的数据返回</b>——比报错严重得多。</li>
     *   <li>{@code eqAppId != null} —— 按单个 appId 等值过滤。</li>
     *   <li>{@code inAppIds != null} —— 按一组 appId IN 过滤（非空）。</li>
     * </ul>
     * 三者都为空/false 表示不加任何应用维度的过滤。
     */
    public record AppScope(boolean matchNothing, String eqAppId, List<String> inAppIds) {

        static AppScope none() {
            return new AppScope(false, null, null);
        }

        static AppScope nothing() {
            return new AppScope(true, null, null);
        }

        static AppScope eq(String appId) {
            return new AppScope(false, appId, null);
        }

        static AppScope in(List<String> appIds) {
            return new AppScope(false, null, appIds);
        }
    }

    /**
     * 把 (appId, appCode) 翻译成 {@link AppScope}。
     *
     * <p>两者<b>同时给出时取交集</b>（AND 语义）：appId 不属于该应用编码时返回
     * {@link AppScope#matchNothing()}，而不是二选一忽略掉其中一个。
     * 忽略其一会让页面显示的筛选条件与实际执行的查询对不上——用户以为自己在看
     * "编码 X 下的 appId Y"，实际看到的是 "全部 appId Y" 或 "编码 X 的全部应用"。
     *
     * @param appId   接入系统 appId，可空
     * @param appCode 应用编码，可空
     */
    public AppScope resolve(String appId, String appCode) {
        boolean hasAppId = notBlank(appId);
        boolean hasAppCode = notBlank(appCode);

        if (!hasAppCode) {
            return hasAppId ? AppScope.eq(appId.trim()) : AppScope.none();
        }

        List<String> appIds = findAppIdsByAppCode(appCode.trim());
        if (appIds.isEmpty()) {
            // 编码本身查不到应用：可能是填错，也可能该应用已被删除。
            // 无论哪种，都不能退化成"不过滤"，否则会把全量数据当成它的数据展示。
            return AppScope.nothing();
        }
        if (appIds.size() > MAX_MATCHES) {
            throw new BusinessException(ErrorCode.INVALID_PARAMETER, String.format(
                    "应用编码 %s 匹配到 %d 个应用，超过上限 %d；请同时指定 appId 缩小范围",
                    appCode.trim(), appIds.size(), MAX_MATCHES));
        }
        if (hasAppId) {
            return appIds.contains(appId.trim()) ? AppScope.eq(appId.trim()) : AppScope.nothing();
        }
        return appIds.size() == 1 ? AppScope.eq(appIds.get(0)) : AppScope.in(appIds);
    }

    public AppScope resolvePersonal(String um) {
        if (!notBlank(um)) return AppScope.none();
        AppInfoEntity user = findPersonalByUm(um);
        return user == null ? AppScope.nothing() : AppScope.eq(user.getAppId());
    }

    /**
     * 批量反查 appId → 应用编码，供审计/报文列表展示「应用编码」列。
     *
     * <p><b>一次查询，不是 N+1</b>：把当前页的 appId 去重后一次 {@code IN} 查回来，
     * 内存组 Map。列表页每页最多 200 行，去重后通常只有个位数个 appId。
     *
     * <p><b>为什么不在列表 SQL 里 JOIN {@code mg_app}</b>：审计与报文都是全库增长最快的表，
     * 分页 SQL 已经带了标量子查询与 {@code CHAR_LENGTH}/{@code LEFT}，再挂一个 JOIN 会让
     * 分页插件派生的 COUNT 语句也一起变复杂；而这里要的只是一次小表字典查询，
     * 分开做既便宜又不影响主查询的执行计划。
     *
     * <p>查不到的 appId 不会出现在返回的 Map 里（应用已被删除、或审计行是鉴权失败时
     * 写入的空 appId），调用方按"未知"处理即可，不要当成错误。
     */
    public Map<String, String> appCodeByAppId(Collection<String> appIds) {
        if (appIds == null || appIds.isEmpty()) {
            return Map.of();
        }
        List<String> distinct = appIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (distinct.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new HashMap<>();
        for (AppInfoEntity e : appMapper.selectList(new LambdaQueryWrapper<AppInfoEntity>()
                .select(AppInfoEntity::getAppId, AppInfoEntity::getAppCode)
                .in(AppInfoEntity::getAppId, distinct))) {
            if (e.getAppId() != null && e.getAppCode() != null) {
                result.put(e.getAppId(), e.getAppCode());
            }
        }
        return result;
    }

    /**
     * 按应用编码精确查 appId 列表。
     *
     * <p>只 {@code select app_id} 一列：{@code mg_app} 有 {@code remark VARCHAR(512)} 等宽列，
     * 这里只要主键映射，没必要把整行拉回来。
     *
     * <p>{@code app_code} 上<b>没有索引</b>，这里是一次小表全扫。可接受：
     * {@code mg_app} 的行数等于接入系统数量（内网个位数到百级），且只在管理员点查询时执行一次。
     * 若将来接入系统涨到千级以上，再考虑给 {@code app_code} 加索引。
     */
    private List<String> findAppIdsByAppCode(String appCode) {
        return appMapper.selectList(new LambdaQueryWrapper<AppInfoEntity>()
                        .select(AppInfoEntity::getAppId)
                        .eq(AppInfoEntity::getAppCode, appCode)
                        .eq(AppInfoEntity::getSubjectType,
                                com.pab.ficc.ibp.modelgate.server.common.AppSubject.SYSTEM))
                .stream()
                .map(AppInfoEntity::getAppId)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
