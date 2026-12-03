package io.floci.aws.services.iot;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The software package catalog under IAM enforcement. IoT has no resource table yet, so each call is
 * checked as its action on {@code *}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IotPackageIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "111100000210";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @CsvSource({
            "PUT, /packages/guarded",
            "GET, /packages/guarded",
            "GET, /packages",
            "PATCH, /packages/guarded",
            "DELETE, /packages/guarded",
            "PUT, /packages/guarded/versions/1",
            "GET, /packages/guarded/versions/1",
            "GET, /packages/guarded/versions",
            "PATCH, /packages/guarded/versions/1",
            "DELETE, /packages/guarded/versions/1",
            "GET, /package-configuration",
            "PATCH, /package-configuration"
    })
    void everyCatalogCallIsRefusedWithoutAnIotGrant(String method, String path) {
        String key = userAllowing("s3:*");

        assertEquals(403, send(key, method, path).statusCode(), method + " " + path);
    }

    @Test
    void aGrantOfTheActionAllowsItAndNoOther() {
        String key = userAllowing("iot:ListPackages");

        assertEquals(200, send(key, "GET", "/packages").statusCode());
        assertEquals(403, send(key, "PUT", "/packages/ungranted").statusCode());
        assertEquals(403, send(key, "GET", "/package-configuration").statusCode());
    }

    private String userAllowing(String action) {
        String admin = auth(ACCOUNT, "iam");
        String user = "packages-" + UUID.randomUUID();
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), admin, user).accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), admin, user, "grant",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statement("Allow", action, "*") + "]}");
        return key;
    }

    private static Response send(String accessKey, String method, String path) {
        RequestSpecification request = given().header("Authorization", auth(accessKey, "iot"));
        if ("PUT".equals(method) || "PATCH".equals(method)) {
            request.contentType("application/json").body("{}");
        }
        return request.request(method, path);
    }
}
