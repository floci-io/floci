package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.SSEType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TableClass;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class DynamoDbTableSettingsIntegrationTest {

    @Test
    void refusedTableSettingsChangeNothing() {
        try (DynamoDbClient client = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1)) {
            String table = "settings-" + UUID.randomUUID();

            DynamoDbException refusedCreate = assertThrows(DynamoDbException.class, () -> client.createTable(r -> r
                    .tableName(table)
                    .billingMode(BillingMode.PAY_PER_REQUEST)
                    .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH))
                    .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                    .sseSpecification(s -> s.enabled(true).sseType(SSEType.AES256))));
            assertEquals("ValidationException", refusedCreate.awsErrorDetails().errorCode());
            assertThrows(ResourceNotFoundException.class, () -> client.describeTable(r -> r.tableName(table)));

            client.createTable(r -> r
                    .tableName(table)
                    .billingMode(BillingMode.PAY_PER_REQUEST)
                    .tableClass(TableClass.STANDARD_INFREQUENT_ACCESS)
                    .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH))
                    .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S)));
            try {
                DynamoDbException refusedUpdate = assertThrows(DynamoDbException.class,
                        () -> client.updateTable(r -> r.tableName(table).tableClass("BOGUS")));
                assertEquals("ValidationException", refusedUpdate.awsErrorDetails().errorCode());
                assertEquals(TableClass.STANDARD_INFREQUENT_ACCESS,
                        client.describeTable(r -> r.tableName(table)).table().tableClassSummary().tableClass());
            } finally {
                client.deleteTable(r -> r.tableName(table));
            }
        }
    }
}
