package io.floci.aws.testing;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;

/** SDK table fixtures shared by DynamoDB integration tests. */
public final class DynamoDbTableFixtures {

    private DynamoDbTableFixtures() {
    }

    /** Creates an on-demand table with a string partition key named {@code pk}, returning its ARN. */
    public static String createKeyedTable(DynamoDbClient client, String name) {
        return createKeyedTable(client, name, BillingMode.PAY_PER_REQUEST);
    }

    /** The same with the given billing mode, and 5 read and write units when that is {@code PROVISIONED}. */
    public static String createKeyedTable(DynamoDbClient client, String name, BillingMode mode) {
        return client.createTable(b -> {
            b.tableName(name).billingMode(mode)
                    .keySchema(KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build())
                    .attributeDefinitions(AttributeDefinition.builder()
                            .attributeName("pk").attributeType(ScalarAttributeType.S).build());
            if (mode == BillingMode.PROVISIONED) {
                b.provisionedThroughput(t -> t.readCapacityUnits(5L).writeCapacityUnits(5L));
            }
        }).tableDescription().tableArn();
    }
}
