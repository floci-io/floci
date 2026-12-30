package io.floci.aws.services.dynamodb.v2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.DynamoDbHeldItem;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamoDbStoredItemTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();

    @Test
    void aJournalGetsEveryKindOfValue() {
        JsonNode item = JSON.readTree("""
                {"pk": {"S": "a"}, "n": {"N": "1.50"}, "b": {"B": "AQID"}, "yes": {"BOOL": true}, "none": {"NULL": true},
                 "list": {"L": [{"S": "\\u00e9 \\ud83d\\ude00 \\""}, {"M": {"in": {"NS": ["1", "2"]}}}, {"L": []}]},
                 "empty": {"M": {}}}""");
        DynamoDbBlockItems items = new DynamoDbBlockItems();
        items.put("a", item);

        assertEquals(item, CBOR.readTree(CBOR.writeValueAsBytes(items.get("a"))));
        assertEquals(item, CBOR.readTree(CBOR.writeValueAsBytes(DynamoDbHeldItem.toKeep(items.get("a")))));
        assertEquals(item, CBOR.readTree(CBOR.writeValueAsBytes(items.snapshot())).get("a"));
    }
}
