package io.floci.aws.services.mwaa;

import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.IdentityCenterConfiguration;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.DeviceCode;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.User;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssooidc.SsoOidcService;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;

/** What Airflow asks for each request of an IAM Identity Center user, answered by their role's policies. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class MwaaAuthorizationChecksIntegrationTest {

    private static final String ACCOUNT = "333333333334";

    @Inject
    MwaaIdentityCenter identityCenter;

    @Inject
    SsoAdminService ssoAdmin;

    @Inject
    IdentityStoreService identityStore;

    @Inject
    SsoOidcService oidc;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);

    /** The session of a new user, in the group {@code ops}, whose Permission Set allows what the condition does. */
    private String signedIn(String condition) {
        IdentityCenterUsers users = new IdentityCenterUsers(ssoAdmin, identityStore);
        String userId = users.user("ana-" + suffix);
        users.groupOf(userId, "ops-" + suffix);
        String permissionSet = users.assign("Airflow" + suffix, "PT1H", ACCOUNT, userId, "USER");
        ssoAdmin.putInlinePolicy(ssoAdmin.getInstanceArn(), permissionSet, """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                 "Action": "airflow:AccessAirflowResource", "Resource": "*",
                 "Condition": %s}]}""".formatted(condition));
        ssoAdmin.provisionPermissionSet(JsonNodeFactory.instance.objectNode()
                .put("InstanceArn", ssoAdmin.getInstanceArn()).put("PermissionSetArn", permissionSet)
                .put("TargetId", ACCOUNT).put("TargetType", "AWS_ACCOUNT"));
        String region = ssoAdmin.instanceOfIdentityStore(ssoAdmin.getIdentityStoreId()).orElseThrow().primaryRegion();
        Environment environment = new Environment();
        environment.setName("env");
        environment.setAccountId(ACCOUNT);
        environment.setArn("arn:aws:airflow:" + region + ":" + ACCOUNT + ":environment/env");
        environment.setIdentityCenterConfiguration(new IdentityCenterConfiguration(
                "https://example.awsapps.com/start", ssoAdmin.getIdentityStoreId()));
        environment.setAirflowConfigurationOptions(new HashMap<>());
        IdentityCenterSignIn signIn = identityCenter.signInTo(environment, region);
        DeviceCode code = signIn.start();
        oidc.authorizeDevice(code.userCode(), userId);
        User user = signIn.user(code).orElseThrow();
        return signIn.session(user, user.roles().getFirst()).orElseThrow();
    }

    private static ValidatableResponse check(String session, Map<String, String> request) {
        Map<String, String> body = new HashMap<>(request);
        body.put("Session", session);
        return given().contentType(ContentType.JSON).body(body)
                .post("/_floci/mwaa/check-authorization").then();
    }

    @Test
    void aRequestIsAllowedByItsResourceAndActionAlone() {
        String session = signedIn("""
                {"StringEquals": {"airflow:ResourceType": "DAG", "airflow:ResourceAction": ["GET", "LIST"]}}""");

        check(session, Map.of("ResourceType", "dag", "ResourceAction", "LIST")).statusCode(200)
                .body("Decision", equalTo("ALLOW"));
        check(session, Map.of("ResourceType", "dag", "ResourceAction", "GET", "ResourceId", "etl",
                "DagAccessEntity", "RUN")).statusCode(200);
        check(session, Map.of("ResourceType", "dag", "ResourceAction", "PUT", "ResourceId", "etl")).statusCode(403)
                .body(matchesPattern("(?s).*User: arn:aws:sts::" + ACCOUNT + ":assumed-role/AWSReservedSSO_Airflow"
                        + suffix + "_[0-9a-f]+/ana-" + suffix + " is not authorized to perform: "
                        + "airflow:AccessAirflowResource on resource: \\S*arn:aws:airflow:[a-z0-9-]+:" + ACCOUNT
                        + ":environment/env\\S* because no identity-based policy allows the "
                        + "airflow:AccessAirflowResource action.*"));
        check(session, Map.of("ResourceType", "connection", "ResourceAction", "GET")).statusCode(403);
    }

    @Test
    void aPolicyCanAskForAGroupOfTheUser() {
        String session = signedIn("""
                {"ForAnyValue:StringEquals": {"airflow:TeamNames": "ops-%s"},
                 "StringEquals": {"airflow:ResourceId": "etl"}}""".formatted(suffix));

        check(session, Map.of("ResourceType", "dag", "ResourceAction", "GET", "ResourceId", "etl")).statusCode(200);
        check(session, Map.of("ResourceType", "dag", "ResourceAction", "GET", "ResourceId", "other")).statusCode(403);
        // The DAG list names no DAG, so a policy for one DAG shows none.
        check(session, Map.of("ResourceType", "dag", "ResourceAction", "LIST")).statusCode(403);
    }

    @Test
    void aSessionNobodyOpenedAllowsNothing() {
        check("unknown", Map.of("ResourceType", "dag", "ResourceAction", "LIST")).statusCode(403);
        given().contentType(ContentType.JSON)
                .body("{\"ResourceType\": \"dag\", \"ResourceAction\": \"GET\"}")
                .post("/_floci/mwaa/check-authorization").then().statusCode(403);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"ResourceType\": \"dag\"}",
            "{\"ResourceType\": \"dag\", \"ResourceAction\": \"GET\", \"ResourceId\": null}"})
    void aRequestSaysWhatItIsFor(String request) {
        given().contentType(ContentType.JSON).body(request).post("/_floci/mwaa/check-authorization").then()
                .statusCode(400).body(containsString("must not be null"));
    }
}
