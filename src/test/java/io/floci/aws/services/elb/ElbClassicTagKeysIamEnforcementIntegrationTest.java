package io.floci.aws.services.elb;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * Elastic Load Balancing's 2012-06-01 RemoveTags lists the keys it removes as {@code Tags.member.N.Key}, which the API
 * reference describes as "The list of tag keys to remove.", so {@code elasticloadbalancing:RemoveTags} over a Classic
 * Load Balancer is checked with them as {@code aws:TagKeys}, as the 2015-12-01 API's {@code TagKeys} are.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ElbClassicTagKeysIamEnforcementIntegrationTest {

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private static final String ACCOUNT_ID = "000000000000";
    private static final String VERSION = "2012-06-01";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void removeTagsOverAClassicLoadBalancerIsCheckedWithTheKeysItRemoves() {
        String name = "classic-tag-keys-" + UUID.randomUUID().toString().substring(0, 8);
        elb(ACCOUNT_ID, Map.of("Action", "CreateLoadBalancer", "LoadBalancerName", name,
                "Listeners.member.1.Protocol", "HTTP", "Listeners.member.1.LoadBalancerPort", "80",
                "Listeners.member.1.InstancePort", "8080", "Tags.member.1.Key", "owner",
                "Tags.member.1.Value", "team-a", "Tags.member.2.Key", "env", "Tags.member.2.Value", "dev"))
                .statusCode(200);
        cleanup.register(() -> elb(ACCOUNT_ID, Map.of("Action", "DeleteLoadBalancer", "LoadBalancerName", name))
                .statusCode(200));
        String caller = createUserWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"elasticloadbalancing:RemoveTags","Resource":"*"},
                  {"Effect":"Deny","Action":"elasticloadbalancing:RemoveTags","Resource":"*",
                   "Condition":{"ForAnyValue:StringEquals":{"aws:TagKeys":"owner"}}}
                ]}""");

        elb(caller, Map.of("Action", "RemoveTags", "LoadBalancerNames.member.1", name, "Tags.member.1.Key", "owner"))
                .statusCode(403)
                .body("ErrorResponse.Error.Code", equalTo("AccessDenied"));
        // A key past a missing number is one the handler removes, so it is checked too.
        elb(caller, Map.of("Action", "RemoveTags", "LoadBalancerNames.member.1", name, "Tags.member.1.Key", "env",
                "Tags.member.3.Key", "owner"))
                .statusCode(403)
                .body("ErrorResponse.Error.Code", equalTo("AccessDenied"));
        elb(caller, Map.of("Action", "RemoveTags", "LoadBalancerNames.member.1", name, "Tags.member.1.Key", "env"))
                .statusCode(200);
    }

    private String createUserWithPolicy(String policyDocument) {
        String userName = "classic-tag-keys-" + UUID.randomUUID().toString().substring(0, 8);
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(),
                auth(ACCOUNT_ID, "iam"), userName).accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), userName, "inline",
                policyDocument);
        return accessKeyId;
    }

    private static ValidatableResponse elb(String accessKeyId, Map<String, String> params) {
        RequestSpecification request = given()
                .header("Authorization", auth(accessKeyId, "elasticloadbalancing"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Version", VERSION);
        params.forEach(request::formParam);
        return request.when().post("/").then();
    }
}
