package com.pab.ficc.ibp.modelgate.server.mapper;

import com.pab.ficc.ibp.modelgate.server.domain.bo.UsageQueryBO;
import com.pab.ficc.ibp.modelgate.server.domain.vo.UsageReportViews.Amount;
import com.pab.ficc.ibp.modelgate.server.domain.vo.UsageReportViews.Day;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

@Mapper
public interface UsageStatsMapper {
    String AMOUNTS = """
            COUNT(*) AS requests, SUM(a.input_tokens) AS inputTokens, SUM(a.output_tokens) AS outputTokens,
            SUM(CASE WHEN a.token_source = 'usage' THEN a.input_tokens + a.output_tokens ELSE 0 END) AS upstreamTokens,
            SUM(CASE WHEN a.token_source = 'estimated' THEN a.input_tokens + a.output_tokens ELSE 0 END) AS estimatedTokens,
            SUM(CASE WHEN a.token_source IN ('usage', 'estimated') THEN 0 ELSE 1 END) AS missingTokenRequests
            """;
    String FILTERS = """
            WHERE a.traffic_type = 'model' AND a.model_id IS NOT NULL AND a.model_id != ''
              AND a.create_time &gt;= #{q.startTime} AND a.create_time &lt;= #{q.endTime}
            <if test="q.modelId != null and q.modelId != ''">AND a.model_id = #{q.modelId}</if>
            <if test="q.modelIds != null and !q.modelIds.isEmpty()">
              AND a.model_id IN
              <foreach collection="q.modelIds" item="id" open="(" separator="," close=")">#{id}</foreach>
            </if>
            """;
    String MODEL_FILTERS = FILTERS + """
            <if test="q.appId != null and q.appId != ''">AND a.app_id = #{q.appId}</if>
            <if test="q.visible != null and !q.visible.all">
                AND a.app_id IN (SELECT ps.app_id FROM mg_app ps WHERE ps.subject_type = 'PERSONAL'
                    <choose>
                        <when test="q.visible.umsJson != null">
                            AND ps.person_um IN (
                                SELECT u.um FROM JSON_TABLE(#{q.visible.umsJson}, '$[*]' COLUMNS(um VARCHAR(100) PATH '$')) u
                            )
                        </when>
                        <when test="!q.visible.ums.isEmpty()">
                            AND ps.person_um IN
                            <foreach collection="q.visible.ums" item="um" open="(" separator="," close=")">#{um}</foreach>
                        </when>
                        <otherwise>AND 1 = 0</otherwise>
                    </choose>
                )
            </if>
            """;
    String SYSTEM_APPS = "(SELECT DISTINCT app_id FROM mg_app WHERE subject_type = 'SYSTEM') s ON s.app_id = a.app_id ";
    String TOTAL_TOKENS = "SUM(COALESCE(a.input_tokens, 0) + COALESCE(a.output_tokens, 0))";
    String HOME_SCOPE = """
            WHERE a.traffic_type = 'model' AND a.model_id IS NOT NULL AND a.model_id != ''
            """;
    String CODEBUDDY_APP = """
            <choose>
              <when test="!codeBuddyApps.isEmpty()">
                a.app_id IN <foreach collection="codeBuddyApps" item="id" open="(" separator="," close=")">#{id}</foreach>
              </when>
              <otherwise>1 = 0</otherwise>
            </choose>
            """;

    @Select("<script>SELECT a.model_id, " + AMOUNTS + " FROM mg_audit_log a " + MODEL_FILTERS + """
            GROUP BY a.model_id
            </script>
            """)
    List<ModelTotals> modelUsage(@Param("q") UsageQueryBO query);

    @Select("""
            <script>
            SELECT DATE(a.create_time) AS usage_date, COUNT(*) AS requests,
            """ + TOTAL_TOKENS + """
            AS tokens
            FROM mg_audit_log a
            """ + MODEL_FILTERS + """
            GROUP BY DATE(a.create_time)
            ORDER BY usage_date LIMIT #{days}
            </script>
            """)
    List<Day> dailyUsage(@Param("q") UsageQueryBO query, @Param("days") long days);

    @Select("""
            <script>
            SELECT s.app_id,
            """ + TOTAL_TOKENS + """
            AS tokens, COUNT(*) OVER () AS active_applications
            FROM mg_audit_log a INNER JOIN
            """ + SYSTEM_APPS + MODEL_FILTERS + """
            GROUP BY s.app_id
            ORDER BY tokens DESC, s.app_id
            LIMIT 5
            </script>
            """)
    List<ApplicationTotals> applicationUsage(@Param("q") UsageQueryBO query);

    @Select("""
            <script>
            SELECT COUNT(*) AS requests, COALESCE(
            """ + TOTAL_TOKENS + """
            , 0) AS tokens,
                   COUNT(DISTINCT a.model_id) AS active_count, COUNT(DISTINCT s.app_id) AS active_applications
            FROM mg_audit_log a LEFT JOIN
            """ + SYSTEM_APPS + MODEL_FILTERS + "</script>")
    PreviousTotals previousTotals(@Param("q") UsageQueryBO query);

    /**
     * 首页所选自然日及紧邻的等长区间汇总。
     *
     * <p>一次扫描覆盖两段数据。活跃应用仅统计当前登记的系统应用，与接入应用的下钻列表一致。
     * 请求量、Token 和成功率使用全部带模型 ID 的模型审计记录。
     */
    @Select("""
            SELECT
              COALESCE(SUM(CASE WHEN a.create_time >= #{currentStart} THEN 1 ELSE 0 END), 0)
                AS current_requests,
              COALESCE(SUM(CASE WHEN a.create_time >= #{currentStart}
                THEN COALESCE(a.input_tokens, 0) + COALESCE(a.output_tokens, 0) ELSE 0 END), 0)
                AS current_tokens,
              COUNT(DISTINCT CASE WHEN a.create_time >= #{currentStart} THEN s.app_id ELSE NULL END)
                AS current_active_applications,
              COALESCE(SUM(CASE WHEN a.create_time >= #{currentStart} AND a.http_status < 400
                THEN 1 ELSE 0 END), 0) AS current_successful_requests,
              COALESCE(SUM(CASE WHEN a.create_time < #{currentStart} THEN 1 ELSE 0 END), 0)
                AS previous_requests,
              COALESCE(SUM(CASE WHEN a.create_time < #{currentStart}
                THEN COALESCE(a.input_tokens, 0) + COALESCE(a.output_tokens, 0) ELSE 0 END), 0)
                AS previous_tokens,
              COUNT(DISTINCT CASE WHEN a.create_time < #{currentStart} THEN s.app_id ELSE NULL END)
                AS previous_active_applications,
              COALESCE(SUM(CASE WHEN a.create_time < #{currentStart} AND a.http_status < 400
                THEN 1 ELSE 0 END), 0) AS previous_successful_requests
            FROM mg_audit_log a
            LEFT JOIN (SELECT DISTINCT app_id FROM mg_app WHERE subject_type = 'SYSTEM' AND is_del = '0') s
              ON s.app_id = a.app_id
            """ + HOME_SCOPE + """
              AND a.create_time >= #{previousStart} AND a.create_time < #{endExclusive}
            LIMIT 1
            """)
    HomeOverviewTotals homeOverviewTotals(@Param("previousStart") LocalDateTime previousStart,
                                          @Param("currentStart") LocalDateTime currentStart,
                                          @Param("endExclusive") LocalDateTime endExclusive);

    /** 首页趋势只返回有审计的日期，缺失日期由 Service 补零。 */
    @Select("""
            SELECT DATE(a.create_time) AS usage_date,
              COALESCE(SUM(COALESCE(a.input_tokens, 0) + COALESCE(a.output_tokens, 0)), 0) AS total_tokens
            FROM mg_audit_log a
            """ + HOME_SCOPE + """
              AND a.create_time >= #{start} AND a.create_time < #{endExclusive}
            GROUP BY DATE(a.create_time)
            ORDER BY usage_date
            LIMIT #{days}
            """)
    List<HomeDailyTokens> homeDailyTokens(@Param("start") LocalDateTime start,
                                         @Param("endExclusive") LocalDateTime endExclusive,
                                         @Param("days") int days);

    /**
     * 首页仅取 Token 前三的模型。模型已删除或历史 ID 已不存在时仍保留该组，展示名回退 modelId。
     */
    @Select("""
            SELECT a.model_id,
              COALESCE(NULLIF(TRIM(MAX(m.model_name)), ''), a.model_id) AS model_name,
              COALESCE(SUM(COALESCE(a.input_tokens, 0) + COALESCE(a.output_tokens, 0)), 0) AS total_tokens
            FROM mg_audit_log a
            LEFT JOIN mg_model m ON m.model_id = a.model_id AND m.is_del = '0'
            """ + HOME_SCOPE + """
              AND a.create_time >= #{start} AND a.create_time < #{endExclusive}
            GROUP BY a.model_id
            ORDER BY total_tokens DESC, a.model_id
            LIMIT 3
            """)
    List<HomeModelTokens> homeTopModels(@Param("start") LocalDateTime start,
                                        @Param("endExclusive") LocalDateTime endExclusive);

    @Select("<script>SELECT a.model_id, p.person_um, a.codebuddy_user_id, " + AMOUNTS + """
             FROM mg_audit_log a
             LEFT JOIN mg_app p ON p.id = (
                SELECT MAX(pa.id) FROM mg_app pa
                WHERE pa.app_id = a.app_id AND pa.subject_type = 'PERSONAL'
             )
            """ + FILTERS + """
            <choose>
              <when test="q.source == 'personal-key'">AND p.person_um IS NOT NULL</when>
              <when test="q.source == 'codebuddy'">AND p.id IS NULL AND (""" + CODEBUDDY_APP + """
              )</when>
              <otherwise>AND (p.person_um IS NOT NULL OR (""" + CODEBUDDY_APP + """
              ))</otherwise>
            </choose>
            GROUP BY a.model_id, p.person_um, a.codebuddy_user_id
            </script>
            """)
    List<UserTotals> userUsage(@Param("q") UsageQueryBO query, @Param("codeBuddyApps") Set<String> codeBuddyApps);

    record ApplicationTotals(String appId, long tokens, long activeApplications) {}
    record PreviousTotals(long requests, long tokens, long activeCount, long activeApplications) {}

    record HomeOverviewTotals(long currentRequests, long currentTokens, long currentActiveApplications,
                              long currentSuccessfulRequests, long previousRequests, long previousTokens,
                              long previousActiveApplications, long previousSuccessfulRequests) {}

    record HomeDailyTokens(LocalDate usageDate, long totalTokens) {}

    record HomeModelTokens(String modelId, String modelName, long totalTokens) {}

    record ModelTotals(String modelId, long requests, long inputTokens, long outputTokens,
                       long upstreamTokens, long estimatedTokens, long missingTokenRequests) {
        public Amount amount() {
            return new Amount(requests, inputTokens, outputTokens, upstreamTokens, estimatedTokens, missingTokenRequests);
        }
    }

    record UserTotals(String modelId, String personUm, String codebuddyUserId, long requests, long inputTokens,
                      long outputTokens, long upstreamTokens, long estimatedTokens, long missingTokenRequests) {
        public Amount amount() {
            return new Amount(requests, inputTokens, outputTokens, upstreamTokens, estimatedTokens, missingTokenRequests);
        }
    }
}
