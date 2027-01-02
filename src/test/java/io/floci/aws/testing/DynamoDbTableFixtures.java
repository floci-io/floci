package io.floci.aws.testing;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.Record;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.Shard;
import software.amazon.awssdk.services.dynamodb.model.ShardIteratorType;
import software.amazon.awssdk.services.dynamodb.model.StreamViewType;
import software.amazon.awssdk.services.dynamodb.streams.DynamoDbStreamsClient;

import java.util.ArrayList;
import java.util.List;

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

    /**
     * Creates an on-demand table with a stream, returning the stream's ARN. The first key is the partition key, the
     * second, if any, the sort key.
     */
    public static String createTableWithStream(DynamoDbClient client, String name, StreamViewType viewType,
                                               ScalarAttributeType keyType, String... keys) {
        List<KeySchemaElement> schema = new ArrayList<>();
        List<AttributeDefinition> definitions = new ArrayList<>();
        for (String key : keys) {
            schema.add(KeySchemaElement.builder().attributeName(key)
                    .keyType(schema.isEmpty() ? KeyType.HASH : KeyType.RANGE).build());
            definitions.add(AttributeDefinition.builder().attributeName(key).attributeType(keyType).build());
        }
        return client.createTable(b -> b.tableName(name).billingMode(BillingMode.PAY_PER_REQUEST)
                .keySchema(schema).attributeDefinitions(definitions)
                .streamSpecification(s -> s.streamEnabled(true).streamViewType(viewType)))
                .tableDescription().latestStreamArn();
    }

    /** Reads the records of every shard of a stream from {@code TRIM_HORIZON}. */
    public static List<Record> readStream(DynamoDbStreamsClient client, String streamArn) {
        List<Record> records = new ArrayList<>();
        for (Shard shard : client.describeStream(b -> b.streamArn(streamArn)).streamDescription().shards()) {
            String iterator = client.getShardIterator(b -> b.streamArn(streamArn).shardId(shard.shardId())
                    .shardIteratorType(ShardIteratorType.TRIM_HORIZON)).shardIterator();
            records.addAll(client.getRecords(b -> b.shardIterator(iterator)).records());
        }
        return records;
    }
}
