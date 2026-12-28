package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.putUserPolicy;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;

/** A policy decides a request for a client certificate by the tags the certificate has. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ApiGatewayClientCertificateEnforcementIntegrationTest {

    private static final String ADMIN = "test";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aCertificateIsReachedByItsTags() {
        String user = uniqueName("client-certificate");
        String caller = auth(EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ADMIN, "iam"), user)
                .accessKeyId(), "apigateway");
        putUserPolicy(endpoint.getPort(), auth(ADMIN, "iam"), user, "by-tag", policyOf("""
                {"Effect": "Allow", "Action": "apigateway:GET",
                 "Resource": "arn:aws:apigateway:us-east-1::/clientcertificates/*",
                 "Condition": {"StringEquals": {"aws:ResourceTag/team": "data"}}}"""));
        given().header("Authorization", caller).get(certificate("data")).then().statusCode(200);
        given().header("Authorization", caller).get(certificate("web")).then().statusCode(403);
        given().header("Authorization", caller).get("/clientcertificates").then().statusCode(403);
    }

    private String certificate(String team) {
        String admin = auth(ADMIN, "apigateway");
        String path = "/clientcertificates/" + given().header("Authorization", admin).contentType("application/json")
                .body("{\"tags\":{\"team\":\"" + team + "\"}}").post("/clientcertificates").then().statusCode(201)
                .extract().path("clientCertificateId");
        cleanup.register(() -> given().header("Authorization", admin).delete(path).then().statusCode(202));
        return path;
    }
}
