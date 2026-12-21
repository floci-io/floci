package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationDescription;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationInputFormat;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationPerformanceTier;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationStatus;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationSummary;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

/** Bulk put items through the AWS SDK for Java, which parses every response member strictly. */
@QuarkusTest
class DynamoDbBulkOperationSdkIntegrationTest {

    private static final String BUCKET = "bulk-sdk-bucket";
    private static final String TABLE = "BulkSdkTable";

    @Test
    void sdkStartsDescribesListsAndCancelsABulkOperation() {
        given().when().put("/" + BUCKET).then().statusCode(anyOf(equalTo(200), equalTo(409)));
        given().header("Content-Type", "application/octet-stream")
            .body("{\"Item\":{\"pk\":{\"S\":\"sdk\"}}}\n".getBytes(StandardCharsets.UTF_8))
            .when().put("/" + BUCKET + "/sdk/data.json")
            .then().statusCode(200);

        try (DynamoDbClient client = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1)) {
            client.createTable(r -> r.tableName(TABLE)
                    .keySchema(KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build())
                    .attributeDefinitions(AttributeDefinition.builder()
                            .attributeName("pk").attributeType(ScalarAttributeType.S).build())
                    .billingMode(BillingMode.PAY_PER_REQUEST));

            BulkOperationDescription started = client.startBulkPutItems(r -> r.tableName(TABLE)
                    .clientToken("sdk-token")
                    .inputS3Configuration(in -> in.s3Bucket(BUCKET).s3KeyPrefix("sdk/")
                            .inputFormat(BulkOperationInputFormat.DYNAMODB_JSON))
                    .outputS3Configuration(out -> out.s3Bucket(BUCKET).s3KeyPrefix("sdk-out")
                            .outputTypeWithStrings("ERROR", "CONDITION_CHECK_FAILURE"))
                    .maxWriteRequestUnits(2048L))
                    .bulkOperationDescription();
            assertEquals(BulkOperationStatus.IN_PROGRESS, started.bulkOperationStatus());
            assertEquals(BulkOperationPerformanceTier.STANDARD, started.performanceTier());
            assertEquals(2048L, started.maxWriteRequestUnits());
            assertEquals(TABLE, started.tableDetails().get(0).tableName());
            assertNotNull(started.startTime());

            String arn = started.bulkOperationArn();
            BulkOperationDescription done = started;
            long deadline = System.currentTimeMillis() + 10_000;
            while (done.bulkOperationStatus() == BulkOperationStatus.IN_PROGRESS && System.currentTimeMillis() < deadline) {
                done = client.describeBulkOperation(r -> r.bulkOperationArn(arn)).bulkOperationDescription();
            }
            assertEquals(BulkOperationStatus.COMPLETED, done.bulkOperationStatus());
            assertEquals(1L, done.processedItemCount());
            assertEquals(0L, done.failedItemCount());
            assertEquals(done.totalInputBytes(), done.processedInputBytes());
            assertFalse(done.endTime().isBefore(done.startTime()));
            assertEquals("sdk", client.getItem(r -> r.tableName(TABLE)
                    .key(Map.of("pk", AttributeValue.fromS("sdk"))))
                    .item().get("pk").s());

            List<BulkOperationSummary> listed = client.listBulkOperationsPaginator(r -> r.maxResults(1))
                    .bulkOperationsSummaryList().stream().toList();
            assertTrue(listed.stream().anyMatch(summary -> summary.bulkOperationArn().equals(arn)
                    && summary.bulkOperationStatus() == BulkOperationStatus.COMPLETED
                    && summary.endTime() != null));

            assertEquals(BulkOperationStatus.COMPLETED,
                    client.cancelBulkOperation(r -> r.bulkOperationArn(arn)).bulkOperationStatus());
            assertThrows(ResourceNotFoundException.class, () -> client.describeBulkOperation(
                    r -> r.bulkOperationArn(arn.substring(0, arn.lastIndexOf('/') + 1) + "01759414677739-041d6d92")));
        }
    }
}
