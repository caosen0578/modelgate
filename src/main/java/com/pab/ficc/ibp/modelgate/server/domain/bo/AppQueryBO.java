package com.pab.ficc.ibp.modelgate.server.domain.bo;

import com.pab.ficc.ibp.domain.base.bo.BaseBo;
import lombok.Data;
import lombok.EqualsAndHashCode;
import org.springframework.format.annotation.DateTimeFormat;

import java.time.LocalDate;

/**
 * 接入系统列表查询入参：行内分页字段（pageIndex / pageSize）+ 过滤条件。
 *
 * <p>关键字放服务端做，理由同 {@link ModelQueryBO}。
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class AppQueryBO extends BaseBo {

    /** 模糊匹配 appId / systemName / appName / sysCode，为空表示不过滤。 */
    private String keyword;

    /** 按启用状态过滤，null 表示不过滤。 */
    private Boolean enabled;

    /** 首页活跃应用明细的开始日期，须与结束日期一同传入。 */
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
    private LocalDate activeStartDate;

    /** 首页活跃应用明细的结束日期，当天的模型调用也计入。 */
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
    private LocalDate activeEndDate;
}
