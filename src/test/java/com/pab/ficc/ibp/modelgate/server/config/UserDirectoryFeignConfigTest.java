package com.pab.ficc.ibp.modelgate.server.config;

import com.pab.ficc.idp.cb.user.api.feign.TeamUsageDirectoryFeignApi;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.openfeign.support.SpringMvcContract;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

import static org.assertj.core.api.Assertions.assertThat;

class UserDirectoryFeignConfigTest {
    @Test
    void usesOnlyUserRootForBankContractWithInternalPathInMethod() {
        var contract = new SpringMvcContract();
        String prefix = UserDirectoryFeignConfig.defaultDirectoryPath(contract, BankDirectoryApi.class);

        assertThat(prefix).isEqualTo("/api/user");
        assertThat(contract.parseAndValidateMetadata(BankDirectoryApi.class))
                .extracting(method -> prefix + method.template().path())
                .containsExactlyInAnyOrder("/api/user/internal/modelgate/team-usage/directory",
                        "/api/user/gateway-directory", "/api/user/personal-names");
    }

    /** 复现行内 user-api 的方法映射，目录方法额外包含内部路径。 */
    interface BankDirectoryApi {
        @GetMapping(TeamUsageDirectoryFeignApi.INTERNAL_PATH + TeamUsageDirectoryFeignApi.DIRECTORY)
        String directory();

        @GetMapping(TeamUsageDirectoryFeignApi.GATEWAY_DIRECTORY)
        String gatewayDirectory();

        @PostMapping(TeamUsageDirectoryFeignApi.PERSONAL_NAMES)
        String personalNames();
    }
}
