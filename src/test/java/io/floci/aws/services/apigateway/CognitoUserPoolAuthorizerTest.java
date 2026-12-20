package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.model.Authorizer;
import io.floci.aws.services.apigateway.model.MethodConfig;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognito.model.UserPool;
import jakarta.ws.rs.core.HttpHeaders;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CognitoUserPoolAuthorizerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String API_ID = "api-1";
    private static final String AUTHORIZER_ID = "auth-1";
    private static final String HEADER = "X-Id-Token";
    private static final String POOL_ARN =
            "arn:aws:cognito-idp:us-east-1:000000000000:userpool/pool-1";

    private ApiGatewayService apiGatewayService;
    private CognitoService cognitoService;
    private HttpHeaders headers;
    private CognitoUserPoolAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        apiGatewayService = mock(ApiGatewayService.class);
        cognitoService = mock(CognitoService.class);
        headers = mock(HttpHeaders.class);
        authorizer = new CognitoUserPoolAuthorizer(apiGatewayService, cognitoService);

        Authorizer config = new Authorizer();
        config.setIdentitySource("method.request.header." + HEADER);
        config.setProviderARNs(List.of(POOL_ARN));
        when(apiGatewayService.getAuthorizer(REGION, API_ID, AUTHORIZER_ID)).thenReturn(config);

        UserPool pool = mock(UserPool.class);
        when(pool.getArn()).thenReturn(POOL_ARN);
        when(cognitoService.describeUserPool("pool-1")).thenReturn(pool);
        when(headers.getHeaderString(HEADER)).thenReturn("Bearer token");
    }

    @Test
    void rejectsAnAccessTokenOnAMethodThatDeclaresNoScopes() {
        when(cognitoService.verifyApiGatewayToken("token")).thenReturn(new CognitoService.VerifiedApiGatewayToken(
                "pool-1", "access", Map.of("sub", "user-1", "scope", "aws.cognito.signin.user.admin")));

        CognitoUserPoolAuthorizer.Result result =
                authorizer.authorize(REGION, API_ID, methodWithoutScopes(), headers);

        assertEquals(CognitoUserPoolAuthorizer.Failure.UNAUTHORIZED, result.failure());
    }

    @Test
    void acceptsAnIdTokenOnAMethodThatDeclaresNoScopes() {
        when(cognitoService.verifyApiGatewayToken("token")).thenReturn(new CognitoService.VerifiedApiGatewayToken(
                "pool-1", "id", Map.of("sub", "user-1")));

        CognitoUserPoolAuthorizer.Result result =
                authorizer.authorize(REGION, API_ID, methodWithoutScopes(), headers);

        assertNull(result.failure());
        assertEquals("user-1", result.principalId());
    }

    @Test
    void rejectsAnIdTokenOnAMethodThatDeclaresScopes() {
        when(cognitoService.verifyApiGatewayToken("token")).thenReturn(new CognitoService.VerifiedApiGatewayToken(
                "pool-1", "id", Map.of("sub", "user-1")));

        CognitoUserPoolAuthorizer.Result result =
                authorizer.authorize(REGION, API_ID, methodWithScopes("orders/read"), headers);

        assertEquals(CognitoUserPoolAuthorizer.Failure.UNAUTHORIZED, result.failure());
    }

    @Test
    void acceptsAnAccessTokenThatCarriesARequiredScope() {
        when(cognitoService.verifyApiGatewayToken("token")).thenReturn(new CognitoService.VerifiedApiGatewayToken(
                "pool-1", "access", Map.of("sub", "user-1", "scope", "profile email")));

        CognitoUserPoolAuthorizer.Result result =
                authorizer.authorize(REGION, API_ID, methodWithScopes("email"), headers);

        assertNull(result.failure());
        assertEquals("user-1", result.principalId());
    }

    @Test
    void passesAnObjectInAListClaimAsJsonText() throws Exception {
        JsonNode identity = MAPPER.readTree("""
                {"dateCreated":"1797322846103","userId":"subject-1","issuer":null,"primary":"true"}
                """);
        when(cognitoService.verifyApiGatewayToken("token")).thenReturn(new CognitoService.VerifiedApiGatewayToken(
                "pool-1", "id", Map.of("sub", "user-1", "cognito:groups", List.of("admins", "auditors"),
                        "identities", List.of(MAPPER.convertValue(identity, Map.class)))));

        CognitoUserPoolAuthorizer.Result result =
                authorizer.authorize(REGION, API_ID, methodWithoutScopes(), headers);

        Map<?, ?> claims = (Map<?, ?>) result.context().get("claims");
        assertEquals(identity, MAPPER.readTree((String) claims.get("identities")));
        assertEquals("admins,auditors", claims.get("cognito:groups"));
    }

    private MethodConfig methodWithoutScopes() {
        MethodConfig method = new MethodConfig();
        method.setAuthorizerId(AUTHORIZER_ID);
        return method;
    }

    private MethodConfig methodWithScopes(String scope) {
        MethodConfig method = new MethodConfig();
        method.setAuthorizerId(AUTHORIZER_ID);
        method.setAuthorizationScopes(List.of(scope));
        return method;
    }
}
