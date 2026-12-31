package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamEnforcementFilter.CallerRefusal;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What a call to a REST API method, an HTTP API route or a WebSocket API's route under IAM authorization is answered
 * with: nothing while the REST API's resource policy and the signing caller's own policies allow it, or there is
 * nothing to check, and otherwise the message API Gateway refuses with, which names the caller and the method's ARN
 * with all but the last four digits of its account masked.
 */
class ExecuteApiResourcePolicyTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111122223333";
    private static final String API = "abc123";
    private static final String INVOKE = "execute-api:Invoke";
    private static final String METHOD_ARN = "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + API + "/v1/GET/x";
    private static final String MASKED_ARN = "arn:aws:execute-api:" + REGION + ":********3333:" + API + "/v1/GET/x";
    private static final String ROLE_SESSION = "arn:aws:sts::" + ACCOUNT + ":assumed-role/role-b/session";
    private static final String VERIFIED_CALLER = "AWS4-HMAC-SHA256 Credential=ASIAROLEB/20261002/" + REGION
            + "/execute-api/aws4_request";
    /** The developer guide's {@code arn:aws:execute-api:region:account-id:api-id/stage-name/route-key}. */
    private static final String CONNECT_ARN = "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + API
            + "/v1/$connect";
    private static final RequestConnection UPGRADE = new RequestConnection("203.0.113.7", true, Map.of());
    private static final String MANAGE = "execute-api:ManageConnections";
    /** A POST to a connection, on its ARN in the format of REST APIs: the API, the stage, the verb and the path. */
    private static final String CONNECTION_ARN = "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + API
            + "/v1/POST/@connections/R0oXAdfD0kwCH6w=";

    private IamEnforcementFilter enforcement;
    private ApiGatewayService apiGatewayService;
    private ExecuteApiResourcePolicy resourcePolicy;

    @BeforeEach
    void setUp() {
        enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        apiGatewayService = mock(ApiGatewayService.class);
        when(apiGatewayService.findRestApiPolicy(ACCOUNT, REGION, API)).thenReturn(Optional.of("{}"));
        resourcePolicy = new ExecuteApiResourcePolicy(enforcement, apiGatewayService);
    }

    @Test
    void aSignedCallerThePoliciesRefuseIsNamedWithTheAccountOfTheMethodArnMasked() {
        String reason = "with an explicit deny in a resource-based policy";
        when(enforcement.signedCallerRefusal(VERIFIED_CALLER, INVOKE, METHOD_ARN, Map.of()))
                .thenReturn(Optional.of(new CallerRefusal(ROLE_SESSION, reason, "unused")));

        assertEquals("User: " + ROLE_SESSION + " is not authorized to perform: execute-api:Invoke on resource: "
                + MASKED_ARN + " " + reason, refusal(VERIFIED_CALLER));
    }

    @Test
    void aSignedCallerThePoliciesAllowIsNotRefused() {
        when(enforcement.signedCallerRefusal(VERIFIED_CALLER, INVOKE, METHOD_ARN, Map.of()))
                .thenReturn(Optional.empty());

        assertNull(refusal(VERIFIED_CALLER));
        verify(enforcement, never()).anonymousCallerDecision(any(), any(), any());
    }

    @Test
    void theCallerCheckedIsTheVerifiedOneAlone() {
        when(enforcement.signedCallerRefusal(any(), any(), any(), any())).thenReturn(Optional.empty());
        when(enforcement.signedCallerRefusal(VERIFIED_CALLER, INVOKE, METHOD_ARN, Map.of()))
                .thenReturn(Optional.of(new CallerRefusal(ROLE_SESSION, null, "unused")));

        assertEquals("User: " + ROLE_SESSION + " is not authorized to perform: execute-api:Invoke on resource: "
                + MASKED_ARN, refusal(VERIFIED_CALLER));
        verify(enforcement, times(1)).signedCallerRefusal(any(), any(), any(), any());
    }

    @Test
    void aSignedCallerWhoseCredentialCannotBeCheckedIsRefusedWithWhatIamSays() {
        when(enforcement.signedCallerRefusal(any(), any(), any(), any()))
                .thenThrow(new AwsException("UnrecognizedClientException", "invalid token", 403));

        assertEquals("invalid token", refusal(VERIFIED_CALLER));
    }

    @Test
    void aFailureInsideFlociIsNotARefusal() {
        AwsException failure = new AwsException("InternalFailure", "storage is gone", 500);
        when(enforcement.signedCallerRefusal(any(), any(), any(), any())).thenThrow(failure);

        assertSame(failure, assertThrows(AwsException.class, () -> refusal(VERIFIED_CALLER)));
    }

    @Test
    void anAnonymousCallerThePolicyAllowsIsNotRefused() {
        when(enforcement.anonymousCallerDecision(INVOKE, METHOD_ARN, Map.of()))
                .thenReturn(ResourcePolicyDecision.ALLOW);

        assertNull(refusal(null));
        verify(enforcement, never()).signedCallerRefusal(any(), any(), any(), any());
    }

    @Test
    void anAnonymousCallerThePolicyDeniesIsToldOfTheExplicitDeny() {
        when(enforcement.anonymousCallerDecision(INVOKE, METHOD_ARN, Map.of()))
                .thenReturn(ResourcePolicyDecision.EXPLICIT_DENY);

        assertEquals("User: anonymous is not authorized to perform: execute-api:Invoke on resource: " + MASKED_ARN
                + " with an explicit deny in a resource-based policy", refusal(null));
    }

    @Test
    void anAnonymousCallerThePolicyDoesNotAllowIsToldNoPolicyAllowsIt() {
        when(enforcement.anonymousCallerDecision(INVOKE, METHOD_ARN, Map.of()))
                .thenReturn(ResourcePolicyDecision.NEUTRAL);

        assertEquals("User: anonymous is not authorized to perform: execute-api:Invoke on resource: " + MASKED_ARN
                + " because no resource-based policy allows the execute-api:Invoke action", refusal(null));
    }

    @Test
    void anApiWithoutAPolicyLetsTheAnonymousCallerThrough() {
        when(apiGatewayService.findRestApiPolicy(ACCOUNT, REGION, API)).thenReturn(Optional.empty());

        assertNull(refusal(null));
        verify(enforcement, never()).anonymousCallerDecision(any(), any(), any());
    }

    /** A REST API without a policy still asks the signed caller's own policies. */
    @Test
    void anApiWithoutAPolicyAsksTheSignedCallersOwnPolicies() {
        when(apiGatewayService.findRestApiPolicy(ACCOUNT, REGION, API)).thenReturn(Optional.empty());
        String reason = "because no identity-based policy allows the execute-api:Invoke action";
        when(enforcement.signedCallerRefusal(VERIFIED_CALLER, INVOKE, METHOD_ARN, Map.of()))
                .thenReturn(Optional.of(new CallerRefusal(ROLE_SESSION, reason, "unused")));

        assertEquals("User: " + ROLE_SESSION + " is not authorized to perform: execute-api:Invoke on resource: "
                + MASKED_ARN + " " + reason, refusal(VERIFIED_CALLER));
    }

    /**
     * An HTTP API route asks the signed caller's own policies alone ("API Gateway invokes your API route only if the
     * client has execute-api permission for the route"; "Resource policies aren't currently supported for HTTP APIs"):
     * no REST API's policy is read for it, even one a REST API with the same id holds.
     */
    @Test
    void anHttpApiRouteAsksTheCallersOwnPoliciesAloneAndReadsNoRestApisPolicy() {
        String reason = "because no identity-based policy allows the execute-api:Invoke action";
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(VERIFIED_CALLER, INVOKE, METHOD_ARN, Map.of()))
                .thenReturn(Optional.of(new CallerRefusal(ROLE_SESSION, reason, "unused")));

        assertEquals("User: " + ROLE_SESSION + " is not authorized to perform: execute-api:Invoke on resource: "
                + MASKED_ARN + " " + reason, resourcePolicy.routeRefusal(METHOD_ARN, VERIFIED_CALLER));
        verify(enforcement, never()).signedCallerRefusal(any(), any(), any(), any());
        verify(apiGatewayService, never()).findRestApiPolicy(any(), any(), any());
    }

    @Test
    void anHttpApiRouteTheCallersPoliciesAllowIsNotRefused() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(VERIFIED_CALLER, INVOKE, METHOD_ARN, Map.of()))
                .thenReturn(Optional.empty());

        assertNull(resourcePolicy.routeRefusal(METHOD_ARN, VERIFIED_CALLER));
    }

    @Test
    void anHttpApiRouteWhoseCallerCannotBeCheckedIsRefusedWithWhatIamSays() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(any(), any(), any(), any()))
                .thenThrow(new AwsException("UnrecognizedClientException", "invalid token", 403));

        assertEquals("invalid token", resourcePolicy.routeRefusal(METHOD_ARN, VERIFIED_CALLER));
    }

    @Test
    void aFailureInsideFlociOnAnHttpApiRouteIsNotARefusal() {
        AwsException failure = new AwsException("InternalFailure", "storage is gone", 500);
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(any(), any(), any(), any())).thenThrow(failure);

        assertSame(failure, assertThrows(AwsException.class,
                () -> resourcePolicy.routeRefusal(METHOD_ARN, VERIFIED_CALLER)));
    }

    /**
     * A WebSocket API's route is checked on its ARN as the guide writes one, with the connection the client asks to
     * upgrade, by the caller's own policies alone: a WebSocket API holds no resource policy, so no REST API's policy
     * is read for it, even one a REST API with the same id holds.
     */
    @Test
    void aWebSocketRouteIsCheckedOnItsArnWithTheUpgradeByTheCallersOwnPoliciesAlone() {
        String reason = "because no identity-based policy allows the execute-api:Invoke action";
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(VERIFIED_CALLER, INVOKE, CONNECT_ARN, Map.of(),
                UPGRADE)).thenReturn(Optional.of(new CallerRefusal(ROLE_SESSION, reason, "unused")));

        assertEquals("User: " + ROLE_SESSION + " is not authorized to perform: execute-api:Invoke on resource: "
                + "arn:aws:execute-api:" + REGION + ":********3333:" + API + "/v1/$connect " + reason,
                connectRefusal("aws", REGION));
        verify(enforcement, never()).signedCallerRefusal(any(), any(), any(), any());
        verify(enforcement, never()).signedCallerRefusalWithoutResourcePolicy(any(), any(), any(), any());
        verify(apiGatewayService, never()).findRestApiPolicy(any(), any(), any());
    }

    @Test
    void aWebSocketRouteTheCallersPoliciesAllowIsNotRefused() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(VERIFIED_CALLER, INVOKE, CONNECT_ARN, Map.of(),
                UPGRADE)).thenReturn(Optional.empty());

        assertNull(connectRefusal("aws", REGION));
    }

    @Test
    void aWebSocketRouteIsNamedInThePartitionAndRegionOfItsApi() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(any(), any(), any(), any(), any()))
                .thenReturn(Optional.empty());

        assertNull(connectRefusal("aws-cn", "cn-north-1"));
        verify(enforcement).signedCallerRefusalWithoutResourcePolicy(VERIFIED_CALLER, INVOKE,
                "arn:aws-cn:execute-api:cn-north-1:" + ACCOUNT + ":" + API + "/v1/$connect", Map.of(), UPGRADE);
    }

    @Test
    void aWebSocketRouteWhoseCallerCannotBeCheckedIsRefusedWithWhatIamSays() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(any(), any(), any(), any(), any()))
                .thenThrow(new AwsException("UnrecognizedClientException", "invalid token", 403));

        assertEquals("invalid token", connectRefusal("aws", REGION));
    }

    @Test
    void aFailureInsideFlociOnAWebSocketRouteIsNotARefusal() {
        AwsException failure = new AwsException("InternalFailure", "storage is gone", 500);
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(any(), any(), any(), any(), any()))
                .thenThrow(failure);

        assertSame(failure, assertThrows(AwsException.class, () -> connectRefusal("aws", REGION)));
    }

    /**
     * A call to the {@code @connections} API is checked for {@code execute-api:ManageConnections} on its ARN in the
     * format of REST APIs, by the caller's own policies alone: a WebSocket API holds no resource policy.
     */
    @Test
    void aConnectionsCallIsCheckedForManageConnectionsOnItsArnByTheCallersOwnPoliciesAlone() {
        String reason = "because no identity-based policy allows the execute-api:ManageConnections action";
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(VERIFIED_CALLER, MANAGE, CONNECTION_ARN, Map.of()))
                .thenReturn(Optional.of(new CallerRefusal(ROLE_SESSION, reason, "unused")));

        assertEquals("User: " + ROLE_SESSION + " is not authorized to perform: execute-api:ManageConnections on "
                + "resource: arn:aws:execute-api:" + REGION + ":********3333:" + API
                + "/v1/POST/@connections/R0oXAdfD0kwCH6w= " + reason, connectionsRefusal("aws", REGION));
        verify(enforcement, never()).signedCallerRefusal(any(), any(), any(), any());
        verify(apiGatewayService, never()).findRestApiPolicy(any(), any(), any());
    }

    @Test
    void aConnectionsCallTheCallersPoliciesAllowIsNotRefused() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(VERIFIED_CALLER, MANAGE, CONNECTION_ARN, Map.of()))
                .thenReturn(Optional.empty());

        assertNull(connectionsRefusal("aws", REGION));
    }

    @Test
    void aConnectionsCallIsNamedInThePartitionAndRegionOfItsApi() {
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(any(), any(), any(), any()))
                .thenReturn(Optional.empty());

        assertNull(connectionsRefusal("aws-cn", "cn-north-1"));
        verify(enforcement).signedCallerRefusalWithoutResourcePolicy(VERIFIED_CALLER, MANAGE,
                "arn:aws-cn:execute-api:cn-north-1:" + ACCOUNT + ":" + API + "/v1/POST/@connections/R0oXAdfD0kwCH6w=",
                Map.of());
    }

    @Test
    void aFailureInsideFlociOnAConnectionsCallIsNotARefusal() {
        AwsException failure = new AwsException("InternalFailure", "storage is gone", 500);
        when(enforcement.signedCallerRefusalWithoutResourcePolicy(any(), any(), any(), any())).thenThrow(failure);

        assertSame(failure, assertThrows(AwsException.class, () -> connectionsRefusal("aws", REGION)));
    }

    /** The shipped table's format of REST APIs, filled with the call's verb and its path after the stage. */
    @Test
    void aConnectionsCallsArnIsTheTablesFormatFilled() {
        assertEquals(Optional.of(CONNECTION_ARN), ExecuteApiResourcePolicy.connectionsArn("aws", REGION, ACCOUNT,
                API, "v1", "POST", "@connections/R0oXAdfD0kwCH6w="));
    }

    /** The shipped table's format, filled: the route's key kept as it is, {@code $connect} with its dollar sign. */
    @Test
    void aWebSocketRoutesArnIsTheTablesFormatFilled() {
        assertEquals(Optional.of(CONNECT_ARN),
                ExecuteApiResourcePolicy.webSocketRouteArn("aws", REGION, ACCOUNT, API, "v1", "$connect"));
    }

    @Test
    void nothingIsCheckedWithEnforcementOff() {
        when(enforcement.enforces()).thenReturn(false);

        assertNull(refusal(VERIFIED_CALLER));
        assertNull(refusal(null));
        assertNull(resourcePolicy.routeRefusal(METHOD_ARN, VERIFIED_CALLER));
        assertNull(connectRefusal("aws", REGION));
        assertNull(connectionsRefusal("aws", REGION));
        assertFalse(resourcePolicy.enforces());
        verify(enforcement, never()).signedCallerRefusalWithoutResourcePolicy(any(), any(), any(), any(), any());
        verify(apiGatewayService, never()).findRestApiPolicy(any(), any(), any());
        verify(enforcement, never()).signedCallerRefusal(any(), any(), any(), any());
        verify(enforcement, never()).signedCallerRefusalWithoutResourcePolicy(any(), any(), any(), any());
        verify(enforcement, never()).anonymousCallerDecision(any(), any(), any());
    }

    @Test
    void theMaskedArnKeepsThePartitionOfTheMethodArn() {
        String methodArn = "arn:aws-cn:execute-api:cn-north-1:" + ACCOUNT + ":" + API + "/v1/GET/open";
        when(apiGatewayService.findRestApiPolicy(ACCOUNT, "cn-north-1", API)).thenReturn(Optional.of("{}"));
        when(enforcement.anonymousCallerDecision(INVOKE, methodArn, Map.of()))
                .thenReturn(ResourcePolicyDecision.EXPLICIT_DENY);

        assertEquals("User: anonymous is not authorized to perform: execute-api:Invoke on resource: "
                        + "arn:aws-cn:execute-api:cn-north-1:********3333:" + API + "/v1/GET/open"
                        + " with an explicit deny in a resource-based policy",
                resourcePolicy.refusal(methodArn, null));
    }

    /**
     * The check names no condition key of its own: the filter gives it the keys of the request's connection from the
     * generated global condition keys table, as it does every check.
     */
    @Test
    void theCheckNamesNoConditionKeyOfItsOwn() {
        when(enforcement.signedCallerRefusal(VERIFIED_CALLER, INVOKE, METHOD_ARN, Map.of()))
                .thenReturn(Optional.empty());
        when(enforcement.anonymousCallerDecision(INVOKE, METHOD_ARN, Map.of()))
                .thenReturn(ResourcePolicyDecision.ALLOW);

        assertNull(resourcePolicy.refusal(METHOD_ARN, VERIFIED_CALLER));
        assertNull(resourcePolicy.refusal(METHOD_ARN, null));
        verify(enforcement).signedCallerRefusal(VERIFIED_CALLER, INVOKE, METHOD_ARN, Map.of());
        verify(enforcement).anonymousCallerDecision(INVOKE, METHOD_ARN, Map.of());
    }

    private String refusal(String verifiedCaller) {
        return resourcePolicy.refusal(METHOD_ARN, verifiedCaller);
    }

    private String connectionsRefusal(String partition, String region) {
        return resourcePolicy.connectionsRefusal(partition, region, ACCOUNT, API, "v1", "POST",
                "@connections/R0oXAdfD0kwCH6w=", VERIFIED_CALLER);
    }

    private String connectRefusal(String partition, String region) {
        return resourcePolicy.webSocketRouteRefusal(partition, region, ACCOUNT, API, "v1", "$connect",
                VERIFIED_CALLER, UPGRADE);
    }
}
