package io.floci.aws.services.ssooidc;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ApplicationPolicyAuthorizerTest {

    private static final String ACCOUNT = "111122223333";
    private static final String APPLICATION =
            "arn:aws:sso::" + ACCOUNT + ":application/ssoins-1234567890123456/apl-1234567890123456";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/ExampleAppClientRole";
    private static final CallerArns ROOT = CallerArns.accountRoot("arn:aws:iam::" + ACCOUNT + ":root", ACCOUNT);

    private final SsoAdminService applications = mock(SsoAdminService.class);
    private final RequestCallerResolver callers = mock(RequestCallerResolver.class);
    private final RequestContext request = new RequestContext();
    private final CurrentVertxRequest current = mock(CurrentVertxRequest.class);
    private final ApplicationPolicyAuthorizer authorizer = new ApplicationPolicyAuthorizer(applications,
            new IamPolicyEvaluator(JacksonConfig.jsonMapper()), callers, request, current);

    /** The user guide's example: "Allow an IAM role to create access and refresh tokens". */
    @Test
    void aPolicyNamingARoleAllowsItsSessionsAndNoOtherCaller() {
        String policy = statement("Allow", "{\"AWS\":\"" + ROLE + "\"}", "sso-oauth:CreateTokenWithIAM");
        assertTrue(allows(session("ExampleAppClientRole"), policy));
        assertFalse(allows(session("OtherRole"), policy));
        assertFalse(allows(ROOT, policy));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"*\"", "{\"AWS\":\"*\"}", "{\"AWS\":\"" + ACCOUNT + "\"}",
            "{\"AWS\":[\"arn:aws:iam::" + ACCOUNT + ":root\"]}"})
    void aPolicyNamingEveryoneOrTheAccountAllowsItsRootAndItsRoles(String principal) {
        String policy = statement("Allow", principal, "sso-oauth:CreateTokenWithIAM");
        assertTrue(allows(ROOT, policy));
        assertTrue(allows(session("ExampleAppClientRole"), policy));
    }

    @Test
    void anotherActionAnotherAccountAndAnExplicitDenyAreRefused() {
        assertTrue(allows(ROOT, statement("Allow", "\"*\"", "sso-oauth:*")));
        assertTrue(allows(ROOT, statement("Allow", "\"*\"", "sso-oauth:createtoken*")));
        assertFalse(allows(ROOT, statement("Allow", "\"*\"", "sso-oauth:IntrospectTokenWithIAM")));
        assertFalse(allows(ROOT, statement("Allow", "{\"AWS\":\"999999999999\"}", "*")));
        assertFalse(allows(ROOT, statement("Allow", "\"*\"", "*") + ","
                + statement("Deny", "{\"AWS\":\"" + ACCOUNT + "\"}", "sso-oauth:CreateTokenWithIAM")));
        when(applications.iamActorPolicy(APPLICATION)).thenReturn(Optional.empty());
        assertFalse(authorizer.allows(APPLICATION, "CreateTokenWithIAM"));
    }

    @Test
    void aConditionOnTheCallerIsRead() {
        String statement = statement("Allow", "\"*\"", "sso-oauth:CreateTokenWithIAM");
        String conditioned = statement.substring(0, statement.length() - 1)
                + ",\"Condition\":{\"ArnEquals\":{\"aws:PrincipalArn\":\"" + ROLE + "\"}}}";
        assertTrue(allows(session("ExampleAppClientRole"), conditioned));
        assertFalse(allows(session("OtherRole"), conditioned));
    }

    @Test
    void aDenyOnTheSourceAddressRefusesOnlyTheRequestsMadeFromIt() {
        String deny = statement("Deny", "\"*\"", "sso-oauth:CreateTokenWithIAM");
        String policy = statement("Allow", "\"*\"", "sso-oauth:CreateTokenWithIAM") + ","
                + deny.substring(0, deny.length() - 1)
                + ",\"Condition\":{\"IpAddress\":{\"aws:SourceIp\":\"203.0.113.0/24\"}}}";
        requestFrom("203.0.113.7");
        assertFalse(allows(ROOT, policy));
        requestFrom("198.51.100.7");
        assertTrue(allows(ROOT, policy));
    }

    private void requestFrom(String address) {
        RoutingContext routing = mock(RoutingContext.class);
        HttpServerRequest http = mock(HttpServerRequest.class);
        HttpConnection connection = mock(HttpConnection.class);
        SocketAddress remote = mock(SocketAddress.class);
        when(remote.host()).thenReturn(address);
        when(connection.remoteAddress()).thenReturn(remote);
        when(http.connection()).thenReturn(connection);
        when(http.remoteAddress()).thenReturn(remote);
        when(routing.request()).thenReturn(http);
        when(current.getCurrent()).thenReturn(routing);
    }

    private boolean allows(CallerArns caller, String statements) {
        request.setAccountId(ACCOUNT);
        request.setRegion("us-east-1");
        when(callers.caller()).thenReturn(caller);
        when(applications.iamActorPolicy(APPLICATION)).thenReturn(
                Optional.of("{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}"));
        return authorizer.allows(APPLICATION, "CreateTokenWithIAM");
    }

    private static CallerArns session(String role) {
        return new CallerArns("arn:aws:sts::" + ACCOUNT + ":assumed-role/" + role + "/app",
                "arn:aws:iam::" + ACCOUNT + ":role/" + role, CallerArns.TYPE_ASSUMED_ROLE, "AROAEXAMPLE:app", null, false,
                Map.of());
    }

    private static String statement(String effect, String principal, String action) {
        return "{\"Effect\":\"" + effect + "\",\"Principal\":" + principal + ",\"Action\":\"" + action
                + "\",\"Resource\":\"*\"}";
    }
}
