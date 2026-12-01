package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * {@code iam:AccountPropertyNamespaces} on {@code iam:PutAccountProperties} is the namespace of each property the
 * request sets, the part before the {@code /} of each {@code Properties} key, as the API reference gives the keys:
 * "Each key uses the format Namespace/PropertyName". The IAM user guide's policy keeping member accounts from enabling
 * role manager denies the call with {@code ForAnyValue:StringEquals} on {@code RoleManager}, and an Allow requiring
 * the namespace lets the call through.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamAccountPropertyNamespacesConditionEnforcementIntegrationTest {

    private static final String ADMIN = "test";
    private static final String ALLOW_PUT = """
            {"Effect":"Allow","Action":"iam:PutAccountProperties","Resource":"*"}""";
    // The IAM user guide's "DenyRoleManagerEnablement" statement, as it stands.
    private static final String DENY_ROLE_MANAGER = """
            {"Sid":"DenyRoleManagerEnablement","Effect":"Deny","Action":"iam:PutAccountProperties","Resource":"*",
             "Condition":{"ForAnyValue:StringEquals":{"iam:AccountPropertyNamespaces":"RoleManager"}}}""";
    private static final String ALLOW_ONLY_ROLE_MANAGER = """
            {"Effect":"Allow","Action":"iam:PutAccountProperties","Resource":"*",
             "Condition":{"ForAllValues:StringEquals":{"iam:AccountPropertyNamespaces":"RoleManager"},
                          "Null":{"iam:AccountPropertyNamespaces":"false"}}}""";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void theGuidesDenyKeepsACallerFromSettingRoleManagerProperties() {
        UserCredentials user = user(ALLOW_PUT + "," + DENY_ROLE_MANAGER);

        put(user, "RoleManager/Enabled" + suffix()).statusCode(403)
                .body(containsString("<Code>AccessDenied</Code>"))
                .body(containsString("iam:PutAccountProperties"));
    }

    @Test
    void anAllowRequiringTheNamespaceLetsTheCallThrough() {
        UserCredentials user = user(ALLOW_ONLY_ROLE_MANAGER);

        put(user, "RoleManager/Enabled" + suffix()).statusCode(200);
    }

    private UserCredentials user(String statements) {
        String userName = "account-properties-" + UUID.randomUUID().toString().substring(0, 8);
        UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"),
                userName);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), userName, "account-properties",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
        return user;
    }

    /** A property name unique to the call, the half of the key nothing checks. */
    private static String suffix() {
        return Long.toString(System.nanoTime(), 36).replace("-", "");
    }

    private static ValidatableResponse put(UserCredentials user, String key) {
        return iam(user.accessKeyId(), "PutAccountProperties")
                .formParam("Properties.entry.1.key", key)
                .formParam("Properties.entry.1.value", "true")
                .post("/").then();
    }

    private static RequestSpecification iam(String accessKeyId, String action) {
        return given().contentType("application/x-www-form-urlencoded")
                .header("Authorization", auth(accessKeyId, "iam"))
                .formParam("Action", action);
    }
}
