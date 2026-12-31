package io.floci.aws.services.eks;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;

/**
 * Access entries applied in the cluster under IAM enforcement: the entry EKS makes for a cluster's creator, the
 * identity the token webhook gives a caller by its entry, and the authorization webhook's answers on its policies.
 * The webhooks are called as the k3s API server calls them, unsigned, with a TokenReview and a SubjectAccessReview.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class EksAccessEntriesIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ALLOW_EKS = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":[\"eks:*\",\"iam:PassRole\"],\"Resource\":\"*\"}]}";

    private final AwsRequestSigner root = AwsRequestSigner.signedAs("test", "test", "eks");

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    EksService eks;

    // Catches: no entry for the user that created a cluster with access entries, or one with another policy; the
    // creator authenticated as system:masters, or not by its entry; its entry's policies not allowing its requests;
    // a request with no signed entry, as an impersonating one carries, allowed; or a user with no entry let in.
    @Test
    void aClustersCreatorIsTheIdentityItsEntryNamesAndItsPoliciesAuthorizeIt() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String name = "entries-" + suffix;
        String role = "eks-cluster-" + suffix;
        SignedIamUsers.iam(endpoint, "CreateRole", Map.of("RoleName", role,
                "AssumeRolePolicyDocument", EMPTY_POLICY_DOCUMENT)).then().statusCode(200);
        try (SignedIamUsers.User creator = SignedIamUsers.createUser(endpoint, "eks-creator-", "eks", ALLOW_EKS);
             SignedIamUsers.User other = SignedIamUsers.createUser(endpoint, "eks-other-", "eks", ALLOW_EKS)) {
            String creatorArn = "arn:aws:iam::" + ACCOUNT + ":user/" + creator.name();
            send(creator.signer("eks"), "POST", "/clusters", "{\"name\":\"" + name + "\",\"roleArn\":"
                    + "\"arn:aws:iam::" + ACCOUNT + ":role/" + role + "\",\"resourcesVpcConfig\":{},"
                    + "\"accessConfig\":{\"authenticationMode\":\"API\"}}").then().statusCode(200);
            try {
                send(root, "GET", "/clusters/" + name + "/access-entries", null).then().statusCode(200)
                        .body("accessEntries", contains(creatorArn));
                send(root, "GET", "/clusters/" + name + "/access-entries/" + encoded(creatorArn)
                        + "/access-policies", null).then().statusCode(200)
                        .body("associatedAccessPolicies.policyArn",
                                contains("arn:aws:eks::aws:cluster-access-policy/AmazonEKSClusterAdminPolicy"))
                        .body("associatedAccessPolicies.accessScope.type", contains("cluster"));

                String scope = "/scope/" + ACCOUNT + "/" + REGION + "/"
                        + eks.findAuthenticationCluster(ACCOUNT, REGION, name).orElseThrow().getCreatedAt();
                Response review = tokenReview(name, scope, creator);
                review.then().statusCode(200).body("status.authenticated", equalTo(true))
                        .body("status.user.username", equalTo(creatorArn))
                        .body("status.user.groups", empty())
                        .body("status.user.extra.canonicalArn", contains(creatorArn));
                Map<String, Object> extra = review.jsonPath().getMap("status.user.extra");

                Map<String, Object> secrets = Map.of("verb", "delete", "namespace", "kube-system", "group", "",
                        "resource", "secrets");
                accessReview(name, scope, Map.of("user", creatorArn, "extra", extra, "resourceAttributes", secrets))
                        .then().statusCode(200).body("status.allowed", equalTo(true));
                accessReview(name, scope, Map.of("user", creatorArn, "resourceAttributes", secrets))
                        .then().statusCode(200).body("status.allowed", equalTo(false));
                accessReview(name, scope, Map.of("user", "someone-else", "extra", extra,
                        "resourceAttributes", secrets)).then().statusCode(200).body("status.allowed", equalTo(false));

                tokenReview(name, scope, other).then().statusCode(200).body("status.authenticated", equalTo(false));
                send(root, "POST", "/clusters/" + name + "/access-entries", "{\"principalArn\":\"arn:aws:iam::"
                        + ACCOUNT + ":user/" + other.name() + "\",\"kubernetesGroups\":[\"viewers\"]}")
                        .then().statusCode(200);
                tokenReview(name, scope, other).then().statusCode(200).body("status.authenticated", equalTo(true))
                        .body("status.user.groups", hasItem("viewers"));
            } finally {
                send(root, "DELETE", "/clusters/" + name, null);
            }
        } finally {
            SignedIamUsers.iam(endpoint, "DeleteRole", Map.of("RoleName", role));
        }
    }

    private Response tokenReview(String name, String scope, SignedIamUsers.User user) throws Exception {
        String token = SigV4TokenTestHelper.createEksToken(name, user.accessKeyId(), user.secretAccessKey(),
                Instant.now(), 60, null);
        return given().contentType("application/json")
                .body(Map.of("apiVersion", "authentication.k8s.io/v1", "kind", "TokenReview",
                        "spec", Map.of("token", token)))
                .post("/_floci/eks/clusters/" + name + "/token-webhook" + scope + "/access-entries");
    }

    private Response accessReview(String name, String scope, Map<String, Object> spec) {
        return given().contentType("application/json")
                .body(Map.of("apiVersion", "authorization.k8s.io/v1", "kind", "SubjectAccessReview", "spec", spec))
                .post("/_floci/eks/clusters/" + name + "/authorization-webhook" + scope);
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body) throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, "application/json");
    }

    private static String encoded(String arn) {
        return URLEncoder.encode(arn, StandardCharsets.UTF_8);
    }
}
