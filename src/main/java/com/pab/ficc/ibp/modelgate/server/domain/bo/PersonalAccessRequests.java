package com.pab.ficc.ibp.modelgate.server.domain.bo;

import com.pab.ficc.ibp.modelgate.server.common.AppSubject;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;
import java.util.List;

/** 个人管理入参只以 UM 定位，不接受调用方指定内部 appId 或改变主体类型。 */
public final class PersonalAccessRequests {
    private PersonalAccessRequests() {}

    public record Profile(
            @NotBlank @Size(max = AppSubject.UM_MAX_LENGTH) String um,
            @NotBlank @Size(max = 64) String name,
            @Size(max = 512) String remark) {}

    public record Credential(
            @NotBlank @Size(max = AppSubject.UM_MAX_LENGTH) String um,
            @NotBlank @Size(max = 128) String credName,
            LocalDateTime expiresAt) {}

    public record ModelGrant(
            @NotBlank @Size(max = AppSubject.UM_MAX_LENGTH) String um,
            @NotBlank @Size(max = 64) String modelId,
            @PositiveOrZero Integer qpsLimit,
            @PositiveOrZero Integer dailyLimit,
            @PositiveOrZero @Max(9_007_199_254_740_991L) Long monthlyTokens,
            Boolean payloadLogEnabled,
            LocalDateTime expiresAt) {}

    /** 批量导入按用户逐条写入并返回各行处理结果。 */
    public record ImportUsers(@NotEmpty List<@NotNull @Valid Profile> users) {}

    public record SourceRule(
            @NotBlank @Size(max = AppSubject.UM_MAX_LENGTH) String um,
            @NotBlank @Size(max = 15) String ruleType,
            @NotBlank @Size(max = 256) String ruleValue,
            @Size(max = 256) String remark) {}

    public record BatchGrant(
            @NotEmpty @Size(max = 100) List<@NotBlank @Size(max = AppSubject.UM_MAX_LENGTH) String> ums,
            @NotEmpty @Size(max = 30) List<@NotBlank @Size(max = 64) String> modelIds,
            @PositiveOrZero Integer qpsLimit,
            @PositiveOrZero Integer dailyLimit,
            @PositiveOrZero @Max(9_007_199_254_740_991L) Long monthlyTokens,
            LocalDateTime expiresAt) {}
}
