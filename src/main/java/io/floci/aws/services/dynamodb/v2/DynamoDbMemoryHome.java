package io.floci.aws.services.dynamodb.v2;

import tools.jackson.databind.JsonNode;

import java.util.List;

/** The items are in the records themselves, so everything that happens to a record happens to its item. */
final class DynamoDbMemoryHome implements DynamoDbItemHome {

    @Override
    public int slots() {
        return 0;
    }

    @Override
    public Arrival arrival(JsonNode item, List<String> keyNames) {
        DynamoDbItemFormat.Encoded record = record(item, keyNames);
        return () -> record;
    }

    @Override
    public DynamoDbItemFormat.Encoded record(JsonNode item, List<String> keyNames) {
        return DynamoDbItemFormat.encode(item, keyNames);
    }

    @Override
    public Reader reader() {
        return DynamoDbItemBlocks::item;
    }

    @Override
    public void leave(DynamoDbItemBlocks.Block[] blocks, long position) {
    }

    @Override
    public void vacuum(Living living, List<String> keyNames) {
    }

    @Override
    public void load(List<String> keyNames, Found found) {
    }

    @Override
    public void drop() {
    }
}
