package io.floci.aws.services.appsync.graphql;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.appsync.graphql.auth.AppSyncAuth;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AppSyncVtlContextTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void nullIdentityStaysNullNotEmptyMap() {
        AppSyncVtlContext ctx = AppSyncVtlContext.builder(mapper)
                .identity(null)
                .authType(AppSyncAuth.AUTH_TYPE_API_KEY)
                .build();
        assertNull(ctx.getContextMap().get("identity"));
        assertEquals(AppSyncAuth.AUTH_TYPE_API_KEY, ctx.getUtil().authType());
    }

    @Test
    void populatedIdentityIsPreserved() {
        Map<String, Object> identity = Map.of("user", "AKIATEST");
        AppSyncVtlContext ctx = AppSyncVtlContext.builder(mapper)
                .identity(identity)
                .authType(AppSyncAuth.AUTH_TYPE_IAM)
                .build();
        assertEquals(identity, ctx.getContextMap().get("identity"));
    }
}
