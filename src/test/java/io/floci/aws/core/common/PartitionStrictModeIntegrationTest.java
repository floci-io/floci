package io.floci.aws.core.common;

import io.floci.aws.testing.PartitionMatrix;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.ScopedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;

import java.util.TreeSet;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code floci.partitions.strict=true}: a request signed for a service AWS does not publish in
 * the request's partition is refused the way the SDKs experience it on AWS, where the host
 * never resolves. Everything the partition does publish keeps working.
 */
@QuarkusTest
@TestProfile(ScopedServiceSettingsProfile.class)
class PartitionStrictModeIntegrationTest {

    @Inject
    ResolvedServiceCatalog catalog;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @NullAndEmptySource
    void cloudFrontIsRefusedInGovCloud(String contentType) {
        RequestSpecification request = given();
        if (contentType != null) {
            request.config(RestAssured.config().encoderConfig(
                    EncoderConfig.encoderConfig().appendDefaultContentCharsetToContentTypeIfUndefined(false)));
            request.header("Content-Type", contentType);
        }
        request
            .header("Authorization", PartitionMatrix.sigV4Auth("us-gov-west-1", "cloudfront"))
        .when().get("/2020-05-31/distribution").then().statusCode(404)
            .header("X-Amzn-Errortype", "UnknownOperationException")
            .body("__type", equalTo("UnknownOperationException"))
            .body("message", containsString("cloudfront has no endpoint in partition aws-us-gov"));
    }

    /** Elastic Beanstalk speaks the Query protocol, so the refusal is the Query XML error a Query client parses. */
    @Test
    void elasticBeanstalkIsRefusedInEuscWithAQueryError() {
        given()
            .header("Authorization", PartitionMatrix.sigV4Auth("eusc-de-east-1", "elasticbeanstalk"))
            .formParam("Action", "DescribeApplications")
            .formParam("Version", "2010-12-01")
        .when().post("/").then().statusCode(404)
            .contentType(containsString("xml"))
            .body("ErrorResponse.Error.Code", equalTo("UnknownOperationException"))
            .body("ErrorResponse.Error.Message",
                    containsString("elasticbeanstalk has no endpoint in partition aws-eusc"));
    }

    /**
     * {@code endpoints.json} leaves IAM out of {@code aws-eusc} and {@code aws-iso-e}, but IAM's
     * endpoint ruleset publishes {@code iam.eusc-de-east-1.amazonaws.eu} and
     * {@code iam.eu-isoe-west-1.cloud.adc-e.uk}, so a client there reaches IAM.
     */
    @Test
    void iamIsServedInTheEuscAndIsoEPartitionsItsRulesetNames() {
        for (String region : new String[] {"eusc-de-east-1", "eu-isoe-west-1"}) {
            given()
                .header("Authorization", PartitionMatrix.sigV4Auth(region, "iam"))
                .formParam("Action", "ListRoles")
                .formParam("Version", "2010-05-08")
            .when().post("/").then().statusCode(200);
        }
    }

    /**
     * An IAM-authorized API Gateway invoke signs {@code execute-api}, a name Connect Participant
     * shares. China offers API Gateway but not Connect Participant, so the invoke must reach API
     * Gateway, which answers for the missing API itself.
     */
    @Test
    void executeApiInvokesAreNotRefusedWhereConnectParticipantIsAbsent() {
        given()
            .header("Authorization", PartitionMatrix.sigV4Auth("cn-north-1", "execute-api"))
        .when().get("/execute-api/nosuchapi/prod/items").then()
            .statusCode(404)
            .header("X-Amzn-Errortype", not(equalTo("UnknownOperationException")))
            .body("message", equalTo("Invalid API identifier specified 000000000000:nosuchapi"))
            .body(not(containsString("has no endpoint in partition")));
    }

    @Test
    void publishedServicesStillAnswer() {
        given()
            .header("Authorization", PartitionMatrix.sigV4Auth("cn-north-1", "s3"))
        .when().get("/").then().statusCode(200);
        given()
            .header("Authorization", PartitionMatrix.sigV4Auth("cn-north-1", "iam"))
            .formParam("Action", "ListRoles")
            .formParam("Version", "2010-05-08")
        .when().post("/").then().statusCode(200);
        given()
            .header("Authorization", PartitionMatrix.sigV4Auth("us-east-1", "cloudfront"))
        .when().get("/2020-05-31/distribution").then().statusCode(200);
    }

    /** A service the published data lists nowhere (FIS ships only an endpoint ruleset) is served everywhere. */
    @Test
    void servicesThePublishedDataDoesNotListAreServedEverywhere() {
        given()
            .header("Authorization", PartitionMatrix.sigV4Auth("us-gov-west-1", "fis"))
        .when().get("/experimentTemplates").then().statusCode(200);
    }

    /**
     * Strict mode can only refuse what AWS refuses: every signing name Floci answers to that
     * the published data knows at all must be one the commercial partition publishes, directly
     * or through the endpoint prefixes the signing name covers, or strict mode would 404 a
     * route that works.
     */
    @Test
    void everyCatalogCredentialScopeThePublishedDataKnowsIsInTheCommercialPartition() {
        TreeSet<String> unpublished = new TreeSet<>();
        for (ServiceDescriptor descriptor : catalog.all()) {
            for (String scope : descriptor.credentialScopes()) {
                if (AwsPartitions.publishesSomewhere(scope) && !AwsPartitions.commercial().offersSigningName(scope)) {
                    unpublished.add(descriptor.externalKey() + ":" + scope);
                }
            }
        }
        assertTrue(unpublished.isEmpty(),
                "credential scopes the commercial partition does not publish: " + unpublished);
    }
}
