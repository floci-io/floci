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

/** A policy decides a request for an Amazon MQ configuration by the tags the configuration has. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AmazonMqConfigurationEnforcementIntegrationTest {

    private static final String ADMIN = "test";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aConfigurationIsReachedByItsTags() {
        String user = uniqueName("mq-configuration");
        String caller = auth(EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ADMIN, "iam"), user)
                .accessKeyId(), "mq");
        putUserPolicy(endpoint.getPort(), auth(ADMIN, "iam"), user, "by-tag", policyOf("""
                {"Effect": "Allow", "Action": ["mq:DescribeConfiguration", "mq:ListTags"],
                 "Resource": "arn:aws:mq:*:*:configuration:*",
                 "Condition": {"StringEquals": {"aws:ResourceTag/team": "data"}}}"""));
        String data = configuration("data");
        String web = configuration("web");
        given().header("Authorization", caller).get("/v1/configurations/" + id(data)).then().statusCode(200);
        given().header("Authorization", caller).get("/v1/tags/{arn}", data).then().statusCode(200);
        given().header("Authorization", caller).get("/v1/configurations/" + id(web)).then().statusCode(403);
        given().header("Authorization", caller).get("/v1/tags/{arn}", web).then().statusCode(403);
        given().header("Authorization", caller).delete("/v1/configurations/" + id(data)).then().statusCode(403);
    }

    private String configuration(String team) {
        String admin = auth(ADMIN, "mq");
        String arn = given().header("Authorization", admin).contentType("application/json")
                .body("{\"engineType\":\"RABBITMQ\",\"name\":\"" + team + "\",\"tags\":{\"team\":\"" + team + "\"}}")
                .post("/v1/configurations").then().statusCode(200).extract().path("arn");
        cleanup.register(() -> given().header("Authorization", admin).delete("/v1/configurations/" + id(arn))
                .then().statusCode(200));
        return arn;
    }

    private static String id(String arn) {
        return arn.substring(arn.lastIndexOf(':') + 1);
    }
}
