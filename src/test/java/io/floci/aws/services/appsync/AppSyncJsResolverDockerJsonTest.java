package io.floci.aws.services.appsync;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AppSyncJsResolverDockerJsonTest {

    @Test
    void carriageReturnResolverCodeRemainsValidJson() throws Exception {
        String code = AppSyncJsResolverDockerNightlyIntegrationTest.COMMENT_CR_RESOLVER;
        String request = "{\"code\":\"" + AppSyncJsResolverDockerNightlyIntegrationTest.escape(code) + "\"}";

        assertEquals(code, JacksonConfig.jsonMapper().readTree(request).get("code").asString());
    }
}
