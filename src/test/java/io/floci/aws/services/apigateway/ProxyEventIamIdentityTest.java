package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The verified SigV4 caller behind an AWS_IAM route has to reach the integration, not just gate it:
 * REST renders it under {@code requestContext.identity}, HTTP APIs under
 * {@code requestContext.authorizer.iam}. Both were unreachable before AWS_IAM was enforced at
 * all: REST's identity fields were hardcoded to null with a comment saying so.
 *
 * <p>The caller's signature itself must not: AWS drops the {@code Authorization} header before a
 * REST Lambda proxy integration when the method is AWS_IAM or the header carries a SigV4 signature
 * ("Amazon API Gateway important notes for REST APIs", header table footnote).
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ProxyEventIamIdentityTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final ExecuteApiSigV4Authorizer.CallerIdentity CALLER =
            new ExecuteApiSigV4Authorizer.CallerIdentity(
                    "AKIAIOSFODNN7EXAMPLE", "000000000000",
                    "arn:aws:iam::000000000000:user/alice", "AIDAEXAMPLEUSERID");
    private static final String SIGV4 = "AWS4-HMAC-SHA256 "
            + "Credential=AKIAIOSFODNN7EXAMPLE/20260928/us-east-1/execute-api/aws4_request, "
            + "SignedHeaders=host;x-amz-date, Signature=abc123";

    private ApiGatewayExecuteController controller;
    private MultivaluedMap<String, String> requestHeaders;
    private HttpHeaders headers;
    private UriInfo uriInfo;

    @BeforeEach
    void setUp() throws Exception {
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("000000000000");
        when(regionResolver.getDefaultRegion()).thenReturn("us-east-1");

        requestHeaders = new MultivaluedHashMap<>();
        headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(requestHeaders);

        uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uriInfo.getRequestUri()).thenReturn(new URI("http://localhost:4566/execute-api/api1/test/iam"));

        controller = new ApiGatewayExecuteController(
                null, null, null, null,
                regionResolver, MAPPER, null,
                null, null, null, null, new ApiGatewayExecuteRouteContext(), null, null, null, null, null, null, new HttpProxyInvoker());
    }

    @Test
    void restIdentityCarriesTheVerifiedIamCaller() throws Exception {
        JsonNode identity = MAPPER.readTree(controller.buildProxyEvent(
                        "us-east-1", "api1", "GET", "/iam", "/iam", "res1", "test", null,
                        headers, uriInfo, null, "req-1", null, null, null, CALLER))
                .path("requestContext").path("identity");

        assertEquals("AKIAIOSFODNN7EXAMPLE", identity.get("accessKey").asString());
        assertEquals("000000000000", identity.get("accountId").asString());
        assertEquals("AIDAEXAMPLEUSERID", identity.get("caller").asString());
        assertEquals("AIDAEXAMPLEUSERID", identity.get("user").asString());
        assertEquals("arn:aws:iam::000000000000:user/alice", identity.get("userArn").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"bad_host", "[bad", "", "bad host"})
    void invalidHostFallsBackToExecuteApiDomainInRestProxyEvent(String host) throws Exception {
        when(headers.getHeaderString("Host")).thenReturn(host);
        JsonNode context = MAPPER.readTree(controller.buildProxyEvent(
                        "us-east-1", "api1", "GET", "/iam", "/iam", "res1", "test", null,
                        headers, uriInfo, null, "req-1", null, null, null, CALLER))
                .path("requestContext");
        assertEquals("api1.execute-api.us-east-1.amazonaws.com", context.path("domainName").asString());
        assertEquals("api1", context.path("domainPrefix").asString());
    }

    @Test
    void restIdentityStaysExplicitlyNullWithoutIamAuthorization() throws Exception {
        JsonNode identity = MAPPER.readTree(controller.buildProxyEvent(
                        "us-east-1", "api1", "GET", "/open", "/open", "res2", "test", null,
                        headers, uriInfo, null, "req-2", null, null, null, null))
                .path("requestContext").path("identity");

        // AWS sends these as explicit JSON null rather than omitting them.
        for (String field : new String[]{"accessKey", "accountId", "caller", "user", "userArn"}) {
            assertTrue(identity.has(field) && identity.get(field).isNull(),
                    field + " must be present and null on a non-IAM method");
        }
    }

    @Test
    void httpApiRendersTheVerifiedCallerUnderAuthorizerIam() throws Exception {
        JsonNode iam = MAPPER.readTree(controller.buildV2ProxyEvent(
                        "GET", "/iam", "GET /iam", "api1", "us-east-1", "test",
                        headers, uriInfo, null, "req-3", null, null, null, CALLER))
                .path("requestContext").path("authorizer").path("iam");

        assertEquals("AKIAIOSFODNN7EXAMPLE", iam.get("accessKey").asString());
        assertEquals("000000000000", iam.get("accountId").asString());
        assertEquals("AIDAEXAMPLEUSERID", iam.get("callerId").asString());
        assertEquals("AIDAEXAMPLEUSERID", iam.get("userId").asString());
        assertEquals("arn:aws:iam::000000000000:user/alice", iam.get("userArn").asString());
        assertTrue(iam.get("cognitoIdentity").isNull());
        assertTrue(iam.get("principalOrgId").isNull());
    }

    @Test
    void httpApiOmitsTheAuthorizerNodeWithoutIamAuthorization() throws Exception {
        JsonNode requestContext = MAPPER.readTree(controller.buildV2ProxyEvent(
                        "GET", "/open", "GET /open", "api1", "us-east-1", "test",
                        headers, uriInfo, null, "req-4", null, null, null, null))
                .path("requestContext");

        assertTrue(requestContext.path("authorizer").isMissingNode(),
                "a route with no authorizer must not grow an authorizer node");
    }

    @Test
    void httpApiPayloadOneKeepsTheSignatureHeader() throws Exception {
        requestHeaders.add("Authorization", SIGV4);

        JsonNode event = MAPPER.readTree(controller.buildV1ProxyEvent(
                "GET", "/iam", "GET /iam", "api1", "us-east-1", "test", Map.of(),
                headers, uriInfo, null, "req-v1", null, null, null, CALLER));

        assertEquals(SIGV4, event.path("headers").path("authorization").asString());
        assertEquals(SIGV4,
                event.path("multiValueHeaders").path("authorization").path(0).asString());
    }

    @Test
    void awsIamMethodDropsTheSignatureButKeepsTheOtherSigningHeaders() throws Exception {
        requestHeaders.add("Authorization", SIGV4);
        requestHeaders.add("X-Amz-Date", "20260928T120000Z");
        requestHeaders.add("X-Amz-Security-Token", "session-token");

        JsonNode event = restEvent(CALLER);

        assertAuthorizationAbsent(event);
        assertEquals("20260928T120000Z", event.path("headers").path("X-Amz-Date").asString());
        assertEquals("session-token", event.path("headers").path("X-Amz-Security-Token").asString());
        assertEquals("session-token",
                event.path("multiValueHeaders").path("X-Amz-Security-Token").path(0).asString());
    }

    @Test
    void awsIamMethodDropsAnAuthorizationHeaderThatIsNotSigV4() throws Exception {
        // A presigned-URL caller is authenticated by the query string, so its Authorization header
        // can be anything. AWS still drops it: the method is AWS_IAM.
        requestHeaders.add("Authorization", "Bearer user-token");

        assertAuthorizationAbsent(restEvent(CALLER));
    }

    @Test
    void noneMethodDropsASigV4AuthorizationHeader() throws Exception {
        requestHeaders.add("Authorization", SIGV4);

        assertAuthorizationAbsent(restEvent(null));
    }

    @Test
    void noneMethodPassesABearerAuthorizationHeaderThrough() throws Exception {
        requestHeaders.add("Authorization", "Bearer user-token");

        JsonNode event = restEvent(null);

        assertEquals("Bearer user-token", event.path("headers").path("Authorization").asString());
        assertEquals("Bearer user-token",
                event.path("multiValueHeaders").path("Authorization").path(0).asString());
    }

    @Test
    void authorizationHeaderNameIsMatchedCaseInsensitively() throws Exception {
        requestHeaders.add("authorization", SIGV4);

        JsonNode event = restEvent(null);

        assertTrue(event.path("headers").path("authorization").isMissingNode());
        assertTrue(event.path("multiValueHeaders").path("authorization").isMissingNode());
    }

    private JsonNode restEvent(ExecuteApiSigV4Authorizer.CallerIdentity iamIdentity) throws Exception {
        return MAPPER.readTree(controller.buildProxyEvent(
                "us-east-1", "api1", "GET", "/iam", "/iam", "res1", "test", null,
                headers, uriInfo, null, "req-1", null, null, null, iamIdentity));
    }

    private static void assertAuthorizationAbsent(JsonNode event) {
        assertTrue(event.path("headers").path("Authorization").isMissingNode(),
                "headers must not carry Authorization");
        assertTrue(event.path("multiValueHeaders").path("Authorization").isMissingNode(),
                "multiValueHeaders must not carry Authorization");
    }
}
