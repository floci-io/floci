package io.floci.aws.services.appsync;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AppSyncJsResolverDockerJsonTest {

    @Test
    void carriageReturnResolverCodeRemainsValidJson() throws Exception {
        String code = AppSyncJsResolverDockerNightlyIntegrationTest.COMMENT_CR_RESOLVER;
        String request = "{\"code\":\"" + AppSyncJsResolverDockerNightlyIntegrationTest.escape(code) + "\"}";

        assertEquals(code, new JsonMapper().readTree(request).get("code").asString());
    }
}
