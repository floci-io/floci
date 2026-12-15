package io.floci.aws.services.ecs;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.CapacityProvider;
import software.amazon.awssdk.services.ecs.model.CapacityProviderStatus;
import software.amazon.awssdk.services.ecs.model.ClientException;
import software.amazon.awssdk.services.ecs.model.ManagedScalingStatus;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Capacity providers and account settings are regional: a provider name is taken once per region,
 * and "account settings are set on a per-Region basis" (botocore ecs PutAccountSetting).
 */
@QuarkusTest
class EcsCapacityProviderRegionIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String TARGET_PREFIX = "AmazonEC2ContainerServiceV20141113.";
    private static final String HOME = "eu-west-1";
    private static final String OTHER = "us-west-2";
    private static final String ABSENT = "ap-southeast-1";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static RequestSpecification ecs(String region, String action) {
        return given()
                .contentType(CONTENT_TYPE)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=AKID/20260215/" + region
                        + "/ecs/aws4_request, SignedHeaders=host, Signature=abc")
                .header("X-Amz-Target", TARGET_PREFIX + action);
    }

    private static String createProvider(String region, String name) {
        return ecs(region, "CreateCapacityProvider")
            .body("""
                {"name": "%s", "autoScalingGroupProvider": {"autoScalingGroupArn":
                 "arn:aws:autoscaling:%s:000000000000:autoScalingGroup:x:autoScalingGroupName/asg-%s"}}
                """.formatted(name, region, name))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("capacityProvider.capacityProviderArn", containsString(":" + region + ":"))
            .extract().path("capacityProvider.capacityProviderArn");
    }

    @Test
    void capacityProvidersStayInTheirRegion() {
        String name = "region-cp-" + UUID.randomUUID().toString().substring(0, 8);
        String homeArn = createProvider(HOME, name);
        String otherArn = createProvider(OTHER, name);

        ecs(HOME, "DescribeCapacityProviders")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("capacityProviders.capacityProviderArn", hasItems(homeArn))
            .body("capacityProviders.capacityProviderArn", not(hasItems(otherArn)))
            .body("capacityProviders.name", hasItems("FARGATE", "FARGATE_SPOT"));
        ecs(OTHER, "DescribeCapacityProviders")
            .body("{\"capacityProviders\": [\"" + name + "\"]}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("capacityProviders.capacityProviderArn", contains(otherArn));
        ecs(ABSENT, "DescribeCapacityProviders")
            .body("{\"capacityProviders\": [\"" + name + "\", \"FARGATE\"]}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("capacityProviders.name", contains("FARGATE"))
            .body("failures[0].reason", equalTo("MISSING"));
        ecs(ABSENT, "DeleteCapacityProvider")
            .body("{\"capacityProvider\": \"" + name + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400);

        ecs(HOME, "DeleteCapacityProvider")
            .body("{\"capacityProvider\": \"" + name + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("capacityProvider.capacityProviderArn", equalTo(homeArn))
            .body("capacityProvider.updateStatus", equalTo("DELETE_IN_PROGRESS"));
        ecs(HOME, "DescribeCapacityProviders")
            .body("{\"capacityProviders\": [\"" + homeArn + "\"]}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("failures", empty())
            .body("capacityProviders.capacityProviderArn", contains(homeArn))
            .body("capacityProviders.status", contains("INACTIVE"))
            .body("capacityProviders.updateStatus", contains("DELETE_COMPLETE"));
        ecs(OTHER, "DescribeCapacityProviders")
            .body("{\"capacityProviders\": [\"" + name + "\"]}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("capacityProviders.capacityProviderArn", contains(otherArn))
            .body("capacityProviders.status", contains("ACTIVE"));
        ecs(OTHER, "DeleteCapacityProvider")
            .body("{\"capacityProvider\": \"" + otherArn + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void updatingADeletedProviderReportsClientExceptionAndKeepsItsScalingSettings() {
        String name = "deleted-cp-" + UUID.randomUUID();
        try (EcsClient client = AwsTestClients.create(EcsClient.builder(), "test", Region.EU_WEST_1)) {
            String arn = client.createCapacityProvider(request -> request.name(name)
                    .autoScalingGroupProvider(asg -> asg.autoScalingGroupArn(
                            "arn:aws:autoscaling:eu-west-1:000000000000:autoScalingGroup:x:autoScalingGroupName/asg")))
                    .capacityProvider().capacityProviderArn();
            client.updateCapacityProvider(request -> request.name(name)
                    .autoScalingGroupProvider(asg -> asg.managedScaling(
                            scaling -> scaling.status(ManagedScalingStatus.ENABLED))));
            client.deleteCapacityProvider(request -> request.capacityProvider(arn));

            ClientException error = assertThrows(ClientException.class, () -> client.updateCapacityProvider(
                    request -> request.name(name).autoScalingGroupProvider(asg -> asg.managedScaling(
                            scaling -> scaling.status(ManagedScalingStatus.DISABLED)))));
            assertEquals(400, error.statusCode());
            assertEquals("The capacity provider could not be updated because it has been deleted.",
                    error.awsErrorDetails().errorMessage());
            CapacityProvider retained = client.describeCapacityProviders(request -> request.capacityProviders(arn))
                    .capacityProviders().getFirst();
            assertEquals(CapacityProviderStatus.INACTIVE, retained.status());
            assertEquals(ManagedScalingStatus.ENABLED, retained.autoScalingGroupProvider().managedScaling().status());
        }
    }

    @Test
    void deletingANeverCreatedProviderReportsClientException() {
        String name = "missing-cp-" + UUID.randomUUID();
        try (EcsClient client = AwsTestClients.create(EcsClient.builder(), "test", Region.EU_WEST_1)) {
            ClientException error = assertThrows(ClientException.class,
                    () -> client.deleteCapacityProvider(request -> request.capacityProvider(name)));
            assertEquals(400, error.statusCode());
            assertEquals("Failed to get info for provided CapacityProvider", error.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void updatingANeverCreatedProviderReportsClientException() {
        String name = "missing-cp-" + UUID.randomUUID();
        try (EcsClient client = AwsTestClients.create(EcsClient.builder(), "test", Region.EU_WEST_1)) {
            ClientException error = assertThrows(ClientException.class, () -> client.updateCapacityProvider(
                    request -> request.name(name).autoScalingGroupProvider(asg -> asg.managedScaling(
                            scaling -> scaling.status(ManagedScalingStatus.ENABLED)))));
            assertEquals(400, error.statusCode());
            assertEquals("The specified capacity provider does not exist. Specify a valid name or ARN and try again.",
                    error.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void deletingAnAlreadyDeletedProviderReportsClientException() {
        String name = "deleted-cp-" + UUID.randomUUID();
        String arn = createProvider(HOME, name);
        try (EcsClient client = AwsTestClients.create(EcsClient.builder(), "test", Region.EU_WEST_1)) {
            client.deleteCapacityProvider(request -> request.capacityProvider(arn));
            ClientException error = assertThrows(ClientException.class,
                    () -> client.deleteCapacityProvider(request -> request.capacityProvider(arn)));
            assertEquals(400, error.statusCode());
            assertEquals("The specified capacity provider does not exist. Specify a valid name or ARN and try again.",
                    error.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void accountSettingsStayInTheirRegion() {
        String principal = "arn:aws:iam::000000000000:role/region-setting-"
                + UUID.randomUUID().toString().substring(0, 8);
        ecs(HOME, "PutAccountSetting")
            .body("{\"name\": \"awsvpcTrunking\", \"value\": \"enabled\", \"principalArn\": \"" + principal + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200);

        ecs(HOME, "ListAccountSettings")
            .body("{\"name\": \"awsvpcTrunking\", \"principalArn\": \"" + principal + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("settings.value", contains("enabled"));
        ecs(OTHER, "ListAccountSettings")
            .body("{\"name\": \"awsvpcTrunking\", \"principalArn\": \"" + principal + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("settings", empty());
        ecs(OTHER, "ListAccountSettings")
            .body("{\"name\": \"awsvpcTrunking\", \"principalArn\": \"" + principal
                    + "\", \"effectiveSettings\": true}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("settings.value", contains("disabled"));

        ecs(HOME, "DeleteAccountSetting")
            .body("{\"name\": \"awsvpcTrunking\", \"principalArn\": \"" + principal + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("setting.value", equalTo("enabled"));
    }
}
