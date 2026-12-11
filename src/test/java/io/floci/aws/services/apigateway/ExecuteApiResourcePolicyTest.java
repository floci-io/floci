package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamEnforcementFilter.CallerRefusal;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What a REST API's resource policy answers a call to one of its methods with: nothing while it allows the call or
 * there is nothing to check, and otherwise the message API Gateway refuses with, which names the caller and the
 * method's ARN with all but the last four digits of its account masked.
 */
class ExecuteApiResourcePolicyTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111122223333";
    private static final String API = "abc123";
    private static final String INVOKE = "execute-api:Invoke";
    private static final String METHOD_ARN = "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + API + "/v1/GET/x";
    private static final String MASKED_ARN = "arn:aws:execute-api:" + REGION + ":********3333:" + API + "/v1/GET/x";
    private static final String ROLE_SESSION = "arn:aws:sts::" + ACCOUNT + ":assumed-role/role-b/session";
    private static final String AUTHORIZATION = "AWS4-HMAC-SHA256 Credential=ASIAROLEB/20261002/" + REGION
            + "/execute-api/aws4_request, SignedHeaders=host;x-amz-date, Signature=abc";
    private static final Map<String, List<String>> CONDITIONS = Map.of("aws:SourceIp", List.of("203.0.113.9"));

    private IamEnforcementFilter enforcement;
    private ApiGatewayService apiGatewayService;
    private HttpHeaders headers;
    private UriInfo uriInfo;
    private ExecuteApiResourcePolicy resourcePolicy;

    @BeforeEach
    void setUp() {
        enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        apiGatewayService = mock(ApiGatewayService.class);
        when(apiGatewayService.findRestApiPolicy(ACCOUNT, REGION, API)).thenReturn(Optional.of("{}"));
        headers = mock(HttpHeaders.class);
        when(headers.getHeaderString(HttpHeaders.AUTHORIZATION)).thenReturn(AUTHORIZATION);
        uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        resourcePolicy = new ExecuteApiResourcePolicy(enforcement, apiGatewayService);
    }

    @Test
    void aSignedCallerThePoliciesRefuseIsNamedWithTheAccountOfTheMethodArnMasked() {
        String reason = "with an explicit deny in a resource-based policy";
        when(enforcement.signedCallerRefusal(AUTHORIZATION, INVOKE, METHOD_ARN, CONDITIONS))
                .thenReturn(Optional.of(new CallerRefusal(ROLE_SESSION, reason, "unused")));

        assertEquals("User: " + ROLE_SESSION + " is not authorized to perform: execute-api:Invoke on resource: "
                + MASKED_ARN + " " + reason, refusal(true));
    }

    @Test
    void aSignedCallerThePoliciesAllowIsNotRefused() {
        when(enforcement.signedCallerRefusal(AUTHORIZATION, INVOKE, METHOD_ARN, CONDITIONS))
                .thenReturn(Optional.empty());

        assertNull(refusal(true));
        verify(enforcement, never()).anonymousCallerDecision(any(), any(), any());
    }

    @Test
    void aPresignedCallerIsTheOneItsQueryCredentialNames() {
        when(headers.getHeaderString(HttpHeaders.AUTHORIZATION)).thenReturn(null);
        MultivaluedHashMap<String, String> query = new MultivaluedHashMap<>();
        query.add("X-Amz-Credential", "ASIAROLEB/20261002/" + REGION + "/execute-api/aws4_request");
        when(uriInfo.getQueryParameters()).thenReturn(query);
        String presigned = "AWS4-HMAC-SHA256 Credential=ASIAROLEB/20261002/" + REGION + "/execute-api/aws4_request";
        when(enforcement.signedCallerRefusal(presigned, INVOKE, METHOD_ARN, CONDITIONS))
                .thenReturn(Optional.of(new CallerRefusal(ROLE_SESSION, null, "unused")));

        assertEquals("User: " + ROLE_SESSION + " is not authorized to perform: execute-api:Invoke on resource: "
                + MASKED_ARN, refusal(true));
    }

    @Test
    void aSignedCallerWhoseCredentialCannotBeCheckedIsRefusedWithWhatIamSays() {
        when(enforcement.signedCallerRefusal(any(), any(), any(), any()))
                .thenThrow(new AwsException("UnrecognizedClientException", "invalid token", 403));

        assertEquals("invalid token", refusal(true));
    }

    @Test
    void aFailureInsideFlociIsNotARefusal() {
        AwsException failure = new AwsException("InternalFailure", "storage is gone", 500);
        when(enforcement.signedCallerRefusal(any(), any(), any(), any())).thenThrow(failure);

        assertSame(failure, assertThrows(AwsException.class, () -> refusal(true)));
    }

    @Test
    void anAnonymousCallerThePolicyAllowsIsNotRefused() {
        when(enforcement.anonymousCallerDecision(INVOKE, METHOD_ARN, CONDITIONS))
                .thenReturn(ResourcePolicyDecision.ALLOW);

        assertNull(refusal(false));
        verify(enforcement, never()).signedCallerRefusal(any(), any(), any(), any());
    }

    @Test
    void anAnonymousCallerThePolicyDeniesIsToldOfTheExplicitDeny() {
        when(enforcement.anonymousCallerDecision(INVOKE, METHOD_ARN, CONDITIONS))
                .thenReturn(ResourcePolicyDecision.EXPLICIT_DENY);

        assertEquals("User: anonymous is not authorized to perform: execute-api:Invoke on resource: " + MASKED_ARN
                + " with an explicit deny in a resource-based policy", refusal(false));
    }

    @Test
    void anAnonymousCallerThePolicyDoesNotAllowIsToldNoPolicyAllowsIt() {
        when(enforcement.anonymousCallerDecision(INVOKE, METHOD_ARN, CONDITIONS))
                .thenReturn(ResourcePolicyDecision.NEUTRAL);

        assertEquals("User: anonymous is not authorized to perform: execute-api:Invoke on resource: " + MASKED_ARN
                + " because no resource-based policy allows the execute-api:Invoke action", refusal(false));
    }

    @Test
    void anApiWithoutAPolicyRefusesNobody() {
        when(apiGatewayService.findRestApiPolicy(ACCOUNT, REGION, API)).thenReturn(Optional.empty());

        assertNull(refusal(true));
        assertNull(refusal(false));
        verify(enforcement, never()).signedCallerRefusal(any(), any(), any(), any());
        verify(enforcement, never()).anonymousCallerDecision(any(), any(), any());
    }

    @Test
    void nothingIsCheckedWithEnforcementOff() {
        when(enforcement.enforces()).thenReturn(false);

        assertNull(refusal(true));
        assertNull(refusal(false));
        verify(apiGatewayService, never()).findRestApiPolicy(any(), any(), any());
        verify(enforcement, never()).signedCallerRefusal(any(), any(), any(), any());
        verify(enforcement, never()).anonymousCallerDecision(any(), any(), any());
    }

    @Test
    void theMaskedArnKeepsThePartitionOfTheMethodArn() {
        String methodArn = "arn:aws-cn:execute-api:cn-north-1:" + ACCOUNT + ":" + API + "/v1/GET/open";
        when(apiGatewayService.findRestApiPolicy(ACCOUNT, "cn-north-1", API)).thenReturn(Optional.of("{}"));
        when(enforcement.anonymousCallerDecision(INVOKE, methodArn, CONDITIONS))
                .thenReturn(ResourcePolicyDecision.EXPLICIT_DENY);

        assertEquals("User: anonymous is not authorized to perform: execute-api:Invoke on resource: "
                        + "arn:aws-cn:execute-api:cn-north-1:********3333:" + API + "/v1/GET/open"
                        + " with an explicit deny in a resource-based policy",
                resourcePolicy.refusal("cn-north-1", API, methodArn, false, headers, uriInfo, "203.0.113.9"));
    }

    private String refusal(boolean signed) {
        return resourcePolicy.refusal(REGION, API, METHOD_ARN, signed, headers, uriInfo, "203.0.113.9");
    }
}
