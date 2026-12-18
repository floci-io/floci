package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationAuthorizer.ServiceCallRefusal;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import tools.jackson.databind.JsonNode;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ApiGatewayIntegrationAuthorizerTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/integration";
    private static final String PASSTHROUGH = "arn:aws:iam::*:user/*";
    private static final String SOURCE = "arn:aws:execute-api:us-east-1:000000000000:api/test/POST/send";
    private static final JsonNode PUBLISH = JacksonConfig.jsonMapper().createObjectNode()
            .put("TopicArn", "arn:aws:sns:us-east-1:000000000000:orders").put("Message", "hi");

    private ServiceRoleAuthorizer serviceRoles;
    private RoleResourceAccessAuthorizer roleAccess;
    private ServiceCallAuthorizer serviceCalls;
    private ApiGatewayIntegrationAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        serviceCalls = mock(ServiceCallAuthorizer.class);
        serviceRoles = mock(ServiceRoleAuthorizer.class);
        roleAccess = mock(RoleResourceAccessAuthorizer.class);
        ResolvedServiceCatalog catalog = mock(ResolvedServiceCatalog.class);
        when(catalog.canonicalCredentialScope("sns")).thenReturn("sns");
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.partitionForRegion("us-east-1")).thenReturn("aws");
        authorizer = new ApiGatewayIntegrationAuthorizer(config, serviceCalls, serviceRoles, roleAccess, catalog,
                regionResolver);
    }

    @Test
    void aRoleApiGatewayCannotAssumeRefusesBeforeTheCallIsMade() {
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.of("not trusted"));

        assertEquals(Optional.of(new ServiceCallRefusal(true, "not trusted")), refusal(ROLE, true));
        verify(roleAccess, never()).requestRefusal(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aRoleThatMayNotMakeTheCallIsRefusedTheCall() {
        when(serviceRoles.refusal(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.empty());
        when(roleAccess.requestRefusal(ROLE, "sns:Publish", SentRequest.json(PUBLISH), "aws", "us-east-1",
                "000000000000"))
                .thenReturn(Optional.of("no identity-based policy allows the sns:Publish action"));

        assertEquals(Optional.of(new ServiceCallRefusal(false,
                "no identity-based policy allows the sns:Publish action")), refusal(ROLE, false));
    }

    @Test
    void callerPassthroughOnAnAuthenticatedRequestIsNotChecked() {
        assertEquals(Optional.empty(), refusal(PASSTHROUGH, true));
        verifyNoInteractions(serviceRoles, roleAccess, serviceCalls);
    }

    @Test
    void callerPassthroughWithoutACallerIsDecidedByTheResourcePolicy() {
        when(roleAccess.requestRefusalAs(any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.of("no resource policy allows sns:Publish"));

        assertEquals(Optional.of(new ServiceCallRefusal(false, "no resource policy allows sns:Publish")),
                refusal(PASSTHROUGH, false));
        verifyNoInteractions(serviceRoles);
    }

    private Optional<ServiceCallRefusal> refusal(String credentials, boolean callerIdentified) {
        return authorizer.serviceCallRefusal(credentials, "sns", "Publish", SentRequest.json(PUBLISH), "us-east-1",
                SOURCE, "000000000000", callerIdentified);
    }
}
