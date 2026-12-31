package io.floci.aws.core.common;

import io.floci.aws.services.apigateway.ApiGatewayController;
import io.floci.aws.services.iot.IotController;
import io.floci.aws.services.s3.S3Controller;
import io.floci.aws.services.securityadmin.SecurityAdminController;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.stream.Collectors;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class ServiceCatalogRoutingIntegrationTest {

    @Inject
    ResolvedServiceCatalog catalog;

    @Test
    void executeApiScopeDefaultsToApiGatewayWhileIotRetainsItsRouteOwnership() {
        assertEquals("apigateway", catalog.byCredentialScope("execute-api").orElseThrow().externalKey());
        ServiceDescriptor iot = catalog.byResourceClass(IotController.class).orElseThrow();
        assertEquals("iot", iot.externalKey());
        assertTrue(iot.credentialScopes().contains("execute-api"));
    }

    @Test
    void targetResolutionExtractsMatchingPrefixAndAction() {
        ServiceCatalog.TargetMatch match = catalog.matchTarget("AWSEvents.PutEvents").orElseThrow();

        assertEquals("events", match.descriptor().externalKey());
        assertEquals("AWSEvents.", match.prefix());
        assertEquals("PutEvents", match.action());
    }

    @Test
    void dynamodbStreamsTargetUsesStreamsPrefix() {
        ServiceCatalog.TargetMatch match = catalog.matchTarget("DynamoDBStreams_20120810.DescribeStream").orElseThrow();

        assertEquals("dynamodb", match.descriptor().externalKey());
        assertEquals("DynamoDBStreams_20120810.", match.prefix());
        assertEquals("DescribeStream", match.action());
    }

    @Test
    void cborSdkServiceIdsResolveThroughCatalog() {
        assertEquals("states", catalog.byCborSdkServiceId("SFN").orElseThrow().externalKey());
        assertEquals("monitoring", catalog.byCborSdkServiceId("GraniteServiceVersion20100801").orElseThrow().externalKey());
    }

    @Test
    void consoleCloudWatchTargetIsJsonOnly() {
        ServiceCatalog.TargetMatch match = catalog.matchTarget("CloudWatchVersion20130116.ListMetrics")
                .orElseThrow();

        assertEquals("monitoring", match.descriptor().externalKey());
        assertEquals("ListMetrics", match.action());
        assertTrue(match.jsonOnly());
        assertTrue(catalog.byCborSdkServiceId("CloudWatchVersion20130116").isEmpty());
    }

    @Test
    void rpcV2ServiceNamesDeriveFromTargetPrefixes() {
        // The smithy-rpc-v2 path segment is the service shape name == target prefix
        // without the trailing dot (what the AWS SDKs actually send on the wire).
        assertEquals("dynamodb", catalog.byCborSdkServiceId("DynamoDB_20120810").orElseThrow().externalKey());
        assertEquals("dynamodb", catalog.byCborSdkServiceId("DynamoDBStreams_20120810").orElseThrow().externalKey());
        assertEquals("kinesis", catalog.byCborSdkServiceId("Kinesis_20131202").orElseThrow().externalKey());
        assertEquals("sqs", catalog.byCborSdkServiceId("AmazonSQS").orElseThrow().externalKey());
        assertEquals("sns", catalog.byCborSdkServiceId("SNS_20100331").orElseThrow().externalKey());
        assertEquals("states", catalog.byCborSdkServiceId("AWSStepFunctions").orElseThrow().externalKey());
        assertTrue(catalog.byCborSdkServiceId("DynamoDB_20111205").isEmpty());
        assertEquals("DescribeTable", catalog.matchTarget("DynamoDB_20111205.DescribeTable").orElseThrow().action());
    }

    @Test
    void queryProtocolAliasesAreDeclaredOnDescriptors() {
        assertTrue(catalog.byCredentialScope("ses").orElseThrow().supportsProtocol(ServiceProtocol.QUERY));
        assertTrue(catalog.byCredentialScope("cognito-idp").orElseThrow().supportsProtocol(ServiceProtocol.QUERY));
    }

    @Test
    void autoScalingUsesModeledQueryNamespace() {
        ServiceDescriptor descriptor = catalog.byCredentialScope("autoscaling").orElseThrow();

        assertEquals(ServiceProtocol.QUERY, descriptor.defaultProtocol());
        assertEquals("http://autoscaling.amazonaws.com/doc/2011-01-01/", descriptor.xmlNamespace());
    }

    @Test
    void rdsDataResolvesAsRestJsonByCredentialScope() {
        ServiceDescriptor descriptor = catalog.byCredentialScope("rds-data").orElseThrow();

        assertEquals("rds-data", descriptor.externalKey());
        assertEquals(ServiceProtocol.REST_JSON, descriptor.defaultProtocol());
        assertTrue(descriptor.supportsProtocol(ServiceProtocol.REST_JSON));
    }

    @Test
    void fisResolvesAsRestJsonByCredentialScope() {
        ServiceDescriptor descriptor = catalog.byCredentialScope("fis").orElseThrow();

        assertEquals("fis", descriptor.externalKey());
        assertEquals("fis", descriptor.storageKey());
        assertEquals(ServiceProtocol.REST_JSON, descriptor.defaultProtocol());
        assertTrue(descriptor.supportsProtocol(ServiceProtocol.REST_JSON));
    }

    @Test
    void sharedSecurityAdminRouteResolvesOnlyBySigningScope() {
        assertTrue(catalog.byResourceClass(SecurityAdminController.class).isEmpty());
        assertEquals(Set.of("guardduty", "macie2", "securityhub"),
                catalog.servicesOf(SecurityAdminController.class).stream().map(ServiceDescriptor::externalKey)
                        .collect(Collectors.toSet()));
        assertEquals("macie2", catalog.byCredentialScope("macie2").orElseThrow().externalKey());
        assertEquals("guardduty", catalog.byCredentialScope("guardduty").orElseThrow().externalKey());
    }

    @Test
    void iamEnforcementCanResolveRestServicesFromMatchedRoutes() {
        assertEquals("s3", catalog.byResourceClass(S3Controller.class).orElseThrow().externalKey());
        assertEquals("apigateway",
                catalog.byResourceClass(ApiGatewayController.class).orElseThrow().externalKey());
    }

    @Test
    void unknownTargetsRemainUnresolved() {
        assertTrue(catalog.matchTarget("UnknownService.DoThing").isEmpty());
    }

    @Test
    void theSignedServiceIsNotComparedWithTheReceiverWhileValidationIsOff() {
        given()
            .filter(AwsRequestSigner.signedAs("test", "test", "sqs"))
            .contentType("application/x-amz-json-1.0")
            .header("X-Amz-Target", "DynamoDB_20120810.ListTables")
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }
}
