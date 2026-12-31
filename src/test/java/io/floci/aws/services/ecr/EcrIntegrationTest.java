package io.floci.aws.services.ecr;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.net.URI;
import java.util.Base64;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * In-tree control-plane integration test for ECR. Does not require Docker —
 * the registry container is started lazily and these tests never trigger
 * ensureStarted().
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EcrIntegrationTest {

    private static final String CT = "application/x-amz-json-1.1";
    private static final String PREFIX = "AmazonEC2ContainerRegistry_V20150921.";
    private static final String REPO = "floci-it/integration";
    private static final String CACHE_PREFIX = "docker-hub";
    private static final String SECOND_CACHE_PREFIX = "kubernetes";
    private static final String WEST_REGION = "us-west-2";
    private static final String WEST_CREDENTIAL =
            "AWS4-HMAC-SHA256 Credential=000000000000/20260923/" + WEST_REGION + "/ecr/aws4_request";
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String OTHER_ACCOUNT_CREDENTIAL =
            "AWS4-HMAC-SHA256 Credential=" + OTHER_ACCOUNT + "/20260923/us-east-1/ecr/aws4_request";

    @Inject
    EcrService ecrService;

    @Inject
    EcrRegistryManager registryManager;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createRepository() {
        given()
            .header("X-Amz-Target", PREFIX + "CreateRepository")
            .contentType(CT)
            .body("""
                { "repositoryName": "%s" }
                """.formatted(REPO))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("repository.repositoryName", equalTo(REPO))
            .body("repository.repositoryArn", startsWith("arn:aws:ecr:"))
            .body("repository.repositoryArn", endsWith(":repository/" + REPO))
            .body("repository.repositoryUri", containsString("/" + REPO))
            .body("repository.repositoryUri", containsString("localhost:"))
            .body("repository.imageTagMutability", equalTo("MUTABLE"))
            .body("repository.imageScanningConfiguration.scanOnPush", equalTo(false));
    }

    @Test
    @Order(2)
    void createRepositoryDuplicateFails() {
        given()
            .header("X-Amz-Target", PREFIX + "CreateRepository")
            .contentType(CT)
            .body("""
                { "repositoryName": "%s" }
                """.formatted(REPO))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("RepositoryAlreadyExistsException"));
    }

    @Test
    @Order(3)
    void describeRepositoriesByName() {
        given()
            .header("X-Amz-Target", PREFIX + "DescribeRepositories")
            .contentType(CT)
            .body("""
                { "repositoryNames": ["%s"] }
                """.formatted(REPO))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("repositories[0].repositoryName", equalTo(REPO));
    }

    @Test
    @Order(4)
    void describeRepositoriesAll() {
        given()
            .header("X-Amz-Target", PREFIX + "DescribeRepositories")
            .contentType(CT)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("repositories", not(empty()));
    }

    @Test
    @Order(5)
    void describeMissingFails() {
        given()
            .header("X-Amz-Target", PREFIX + "DescribeRepositories")
            .contentType(CT)
            .body("""
                { "repositoryNames": ["does-not-exist-int"] }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("RepositoryNotFoundException"));
    }

    @Test
    @Order(6)
    void invalidRepoNameFails() {
        given()
            .header("X-Amz-Target", PREFIX + "CreateRepository")
            .contentType(CT)
            .body("""
                { "repositoryName": "Invalid_Caps" }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    @Order(7)
    void getAuthorizationToken() {
        String token = given()
            .header("X-Amz-Target", PREFIX + "GetAuthorizationToken")
            .contentType(CT)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("authorizationData[0].authorizationToken", not(emptyString()))
            .body("authorizationData[0].proxyEndpoint", startsWith("http"))
            .body("authorizationData[0].expiresAt", notNullValue())
            .extract().jsonPath().getString("authorizationData[0].authorizationToken");

        String decoded = new String(Base64.getDecoder().decode(token));
        Assertions.assertTrue(decoded.startsWith("AWS:"),
                "Decoded auth token must start with 'AWS:' but was: " + decoded);
    }

    @Test
    @Order(8)
    void putImageScanningConfiguration() {
        given()
            .header("X-Amz-Target", PREFIX + "PutImageScanningConfiguration")
            .contentType(CT)
            .body("""
                {
                  "repositoryName": "%s",
                  "imageScanningConfiguration": { "scanOnPush": true }
                }
                """.formatted(REPO))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("registryId", not(emptyString()))
            .body("repositoryName", equalTo(REPO))
            .body("imageScanningConfiguration.scanOnPush", equalTo(true));

        given()
            .header("X-Amz-Target", PREFIX + "PutImageScanningConfiguration")
            .contentType(CT)
            .body("""
                {
                  "repositoryName": "%s",
                  "imageScanningConfiguration": { "scanOnPush": "yes" }
                }
                """.formatted(REPO))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));

        given()
            .header("X-Amz-Target", PREFIX + "PutImageScanningConfiguration")
            .contentType(CT)
            .body("""
                {
                  "repositoryName": "%s",
                  "imageScanningConfiguration": { "scanOnPush": null }
                }
                """.formatted(REPO))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("imageScanningConfiguration.scanOnPush", equalTo(false));
    }

    @Test
    @Order(9)
    void batchGetRepositoryScanningConfiguration() {
        given()
            .header("X-Amz-Target", PREFIX + "BatchGetRepositoryScanningConfiguration")
            .contentType(CT)
            .body("""
                { "repositoryNames": ["%s"] }
                """.formatted(REPO))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("scanningConfigurations[0].repositoryName", equalTo(REPO))
            .body("scanningConfigurations[0].repositoryArn", startsWith("arn:aws:ecr:"))
            .body("scanningConfigurations[0].scanOnPush", equalTo(false))
            .body("scanningConfigurations[0].scanFrequency", equalTo("MANUAL"))
            .body("scanningConfigurations[0].appliedScanFilters", empty())
            .body("failures", empty());
    }

    @Test
    @Order(10)
    void deleteRepositoryForce() {
        given()
            .header("X-Amz-Target", PREFIX + "DeleteRepository")
            .contentType(CT)
            .body("""
                { "repositoryName": "%s", "force": true }
                """.formatted(REPO))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("repository.repositoryName", equalTo(REPO));

        given()
            .header("X-Amz-Target", PREFIX + "DescribeRepositories")
            .contentType(CT)
            .body("""
                { "repositoryNames": ["%s"] }
                """.formatted(REPO))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("RepositoryNotFoundException"));
    }

    /**
     * An ECR registry is regional: the proxyEndpoint a client is told to docker login to must
     * name the same host the repositoryUri pushes to, so both have to carry the region of the
     * call rather than the emulator's configured default.
     */
    @Test
    @Order(11)
    void getAuthorizationToken_nonDefaultRegionRequest_returnsProxyEndpointForThatRegion() {
        String repository = "floci-it/region-scoped";
        String repositoryUri = given()
            .header("X-Amz-Target", PREFIX + "CreateRepository")
            .header("Authorization", WEST_CREDENTIAL)
            .contentType(CT)
            .body("""
                { "repositoryName": "%s" }
                """.formatted(repository))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("repository.repositoryUri", containsString(".dkr.ecr." + WEST_REGION + "."))
            .extract().jsonPath().getString("repository.repositoryUri");

        String proxyEndpoint = given()
            .header("X-Amz-Target", PREFIX + "GetAuthorizationToken")
            .header("Authorization", WEST_CREDENTIAL)
            .contentType(CT)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("authorizationData[0].proxyEndpoint", containsString(".dkr.ecr." + WEST_REGION + "."))
            .extract().jsonPath().getString("authorizationData[0].proxyEndpoint");

        assertEquals(
                repositoryUri.substring(0, repositoryUri.indexOf('/')),
                URI.create(proxyEndpoint).getAuthority(),
                "docker login target must be the registry host the repository URI pushes to");

        given()
            .header("X-Amz-Target", PREFIX + "DeleteRepository")
            .header("Authorization", WEST_CREDENTIAL)
            .contentType(CT)
            .body("""
                { "repositoryName": "%s", "force": true }
                """.formatted(repository))
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(12)
    void createPullThroughCacheRule() {
        given()
            .header("X-Amz-Target", PREFIX + "CreatePullThroughCacheRule")
            .contentType(CT)
            .body("""
                {
                  "ecrRepositoryPrefix": "%s/",
                  "upstreamRegistryUrl": "registry-1.docker.io",
                  "credentialArn": "arn:aws:secretsmanager:us-east-1:000000000000:secret:ecr-pullthroughcache/docker-hub",
                  "upstreamRepositoryPrefix": "library"
                }
                """.formatted(CACHE_PREFIX))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ecrRepositoryPrefix", equalTo(CACHE_PREFIX))
            .body("upstreamRegistryUrl", equalTo("registry-1.docker.io"))
            .body("upstreamRegistry", equalTo("docker-hub"))
            .body("upstreamRepositoryPrefix", equalTo("library"))
            .body("registryId", equalTo("000000000000"))
            .body("createdAt", notNullValue());

        given()
            .header("X-Amz-Target", PREFIX + "CreatePullThroughCacheRule")
            .contentType(CT)
            .body("""
                {
                  "ecrRepositoryPrefix": "%s",
                  "upstreamRegistryUrl": "registry.k8s.io"
                }
                """.formatted(SECOND_CACHE_PREFIX))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("upstreamRegistry", equalTo("k8s"))
            .body("$", not(hasKey("upstreamRepositoryPrefix")));
    }

    @Test
    @Order(13)
    void updateAndValidatePullThroughCacheRule() {
        String updatedCredential =
                "arn:aws:secretsmanager:us-east-1:000000000000:secret:ecr-pullthroughcache/updated";
        String customRole = "arn:aws:iam::000000000000:role/EcrPullThroughCache";

        given()
            .header("X-Amz-Target", PREFIX + "UpdatePullThroughCacheRule")
            .contentType(CT)
            .body("""
                {
                  "ecrRepositoryPrefix": "%s/",
                  "credentialArn": "%s",
                  "customRoleArn": "%s"
                }
                """.formatted(CACHE_PREFIX, updatedCredential, customRole))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ecrRepositoryPrefix", equalTo(CACHE_PREFIX))
            .body("credentialArn", equalTo(updatedCredential))
            .body("customRoleArn", equalTo(customRole))
            .body("upstreamRepositoryPrefix", equalTo("library"))
            .body("updatedAt", notNullValue())
            .body("upstreamRegistryUrl", nullValue());

        given()
            .header("X-Amz-Target", PREFIX + "ValidatePullThroughCacheRule")
            .contentType(CT)
            .body("""
                { "ecrRepositoryPrefix": "%s" }
                """.formatted(CACHE_PREFIX))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ecrRepositoryPrefix", equalTo(CACHE_PREFIX))
            .body("upstreamRegistryUrl", equalTo("registry-1.docker.io"))
            .body("credentialArn", equalTo(updatedCredential))
            .body("customRoleArn", equalTo(customRole))
            .body("upstreamRepositoryPrefix", equalTo("library"))
            .body("isValid", equalTo(true))
            .body("failure", nullValue());
    }

    @Test
    @Order(14)
    void describePullThroughCacheRulesFiltersAndPaginates() {
        String nextToken = given()
            .header("X-Amz-Target", PREFIX + "DescribePullThroughCacheRules")
            .contentType(CT)
            .body("{ \"maxResults\": 1 }")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("pullThroughCacheRules", hasSize(1))
            .body("pullThroughCacheRules[0].createdAt", notNullValue())
            .body("pullThroughCacheRules[0].updatedAt", notNullValue())
            .body("nextToken", not(emptyString()))
            .extract().jsonPath().getString("nextToken");

        given()
            .header("X-Amz-Target", PREFIX + "DescribePullThroughCacheRules")
            .contentType(CT)
            .body("""
                { "maxResults": 1, "nextToken": "%s" }
                """.formatted(nextToken))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("pullThroughCacheRules", hasSize(1));

        given()
            .header("X-Amz-Target", PREFIX + "DescribePullThroughCacheRules")
            .contentType(CT)
            .body("""
                { "ecrRepositoryPrefixes": ["%s/"] }
                """.formatted(CACHE_PREFIX))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("pullThroughCacheRules", hasSize(1))
            .body("pullThroughCacheRules[0].ecrRepositoryPrefix", equalTo(CACHE_PREFIX));

        given()
            .header("X-Amz-Target", PREFIX + "DescribePullThroughCacheRules")
            .contentType(CT)
            .body("""
                { "ecrRepositoryPrefixes": ["%s"] }
                """.formatted(SECOND_CACHE_PREFIX))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("pullThroughCacheRules", hasSize(1))
            .body("pullThroughCacheRules[0]", not(hasKey("upstreamRepositoryPrefix")));
    }

    @Test
    @Order(15)
    void createPullThroughCacheRuleDuplicateFails() {
        given()
            .header("X-Amz-Target", PREFIX + "CreatePullThroughCacheRule")
            .contentType(CT)
            .body("""
                {
                  "ecrRepositoryPrefix": "%s",
                  "upstreamRegistryUrl": "registry-1.docker.io"
                }
                """.formatted(CACHE_PREFIX))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("PullThroughCacheRuleAlreadyExistsException"));

        given()
            .header("X-Amz-Target", PREFIX + "DescribePullThroughCacheRules")
            .contentType(CT)
            .body("{ \"ecrRepositoryPrefixes\": [] }")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    @Order(16)
    void deletePullThroughCacheRules() {
        for (String prefix : new String[] {CACHE_PREFIX, SECOND_CACHE_PREFIX}) {
            given()
                .header("X-Amz-Target", PREFIX + "DeletePullThroughCacheRule")
                .contentType(CT)
                .body("""
                    { "ecrRepositoryPrefix": "%s" }
                    """.formatted(prefix))
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("ecrRepositoryPrefix", equalTo(prefix))
                .body("createdAt", notNullValue());
        }

        given()
            .header("X-Amz-Target", PREFIX + "DeletePullThroughCacheRule")
            .contentType(CT)
            .body("""
                { "ecrRepositoryPrefix": "%s" }
                """.formatted(CACHE_PREFIX))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("PullThroughCacheRuleNotFoundException"));

        given()
            .header("X-Amz-Target", PREFIX + "ValidatePullThroughCacheRule")
            .contentType(CT)
            .body("""
                { "ecrRepositoryPrefix": "%s" }
                """.formatted(CACHE_PREFIX))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("PullThroughCacheRuleNotFoundException"));
    }

    @Test
    @Order(17)
    void theCatalogReconcileGivesAPreProxyNamespaceToTheDefaultAccountWhicheverRequestStartedTheRegistry() {
        String legacy = "legacy-reconcile/service";

        // The reconcile runs inside the request that started the registry, here one of account 111111111111.
        // The earlier tests' last delete stopped the registry, and a catalog is only ever read from a running one.
        RequestScopes.runAs(OTHER_ACCOUNT, () -> {
            registryManager.tryEnsureStarted();
            ecrService.reconcileFromCatalog(List.of(legacy));
        });

        describeRepository(legacy, null)
            .statusCode(200)
            .body("repositories[0].registryId", equalTo("000000000000"));
        describeRepository(legacy, OTHER_ACCOUNT_CREDENTIAL)
            .statusCode(400)
            .body("__type", equalTo("RepositoryNotFoundException"));

        given()
            .header("X-Amz-Target", PREFIX + "DeleteRepository")
            .contentType(CT)
            .body("""
                { "repositoryName": "%s", "force": true }
                """.formatted(legacy))
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    /** DescribeRepositories for one name, as the account {@code authorization} names, or the default one when null. */
    private static ValidatableResponse describeRepository(String name, String authorization) {
        RequestSpecification request = given()
            .header("X-Amz-Target", PREFIX + "DescribeRepositories")
            .contentType(CT)
            .body("""
                { "repositoryNames": ["%s"] }
                """.formatted(name));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return request.when().post("/").then();
    }
}
