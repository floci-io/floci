package io.floci.aws.services.dynamodb.model;

import io.floci.core.storage.StorageJson;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Regression for floci-io/floci#2415: any {@code List<String>}-returning derived getter with no
 * backing setter (here {@code getSortKeyNames()}) is a Jackson trap. On deserialization Jackson
 * finds no setter, falls back to "getter as setter", calls the getter, and appends into the list
 * it returned. {@code getSortKeyNames()} builds that list with {@code Stream.toList()}, which is
 * immutable, so the append throws {@code UnsupportedOperationException} for every RANGE-keyed
 * schema and is swallowed as {@code []} only when there is no sort key to append.
 *
 * <p>#2114 added {@code getSortKeyNames()} to {@link GlobalSecondaryIndex}, {@link LocalSecondaryIndex}
 * and {@link TableDefinition}. Only the local index still has it, because only that one is used. The
 * other two stay covered here, so that a new getter of this kind cannot bring the bug back.
 */
class SortKeyNamesJacksonRoundTripTest {

    /** Same configuration {@code PersistentStorage}, {@code HybridStorage} and {@code WalStorage} use. */
    private final ObjectMapper mapper =
            StorageJson.mapper().rebuild().enable(SerializationFeature.INDENT_OUTPUT).build();

    private List<KeySchemaElement> hashAndRangeSchema(String hashName, String rangeName) {
        return List.of(
                new KeySchemaElement(hashName, "HASH"),
                new KeySchemaElement(rangeName, "RANGE"));
    }

    @Test
    void globalSecondaryIndexWithSortKeySurvivesARoundTrip() {
        GlobalSecondaryIndex gsi = new GlobalSecondaryIndex(
                "GSI1", hashAndRangeSchema("GSI1PK", "GSI1SK"), null, "ALL", null);

        String json = assertDoesNotThrow(() -> mapper.writeValueAsString(gsi));
        GlobalSecondaryIndex reloaded =
                assertDoesNotThrow(() -> mapper.readValue(json, GlobalSecondaryIndex.class));

        assertEquals("GSI1SK", reloaded.getKeySchema().getLast().getAttributeName());
    }

    @Test
    void localSecondaryIndexWithSortKeySurvivesARoundTrip() {
        LocalSecondaryIndex lsi = new LocalSecondaryIndex(
                "LSI1", hashAndRangeSchema("PK", "LSI1SK"), null, "ALL");

        String json = assertDoesNotThrow(() -> mapper.writeValueAsString(lsi));
        LocalSecondaryIndex reloaded =
                assertDoesNotThrow(() -> mapper.readValue(json, LocalSecondaryIndex.class));

        assertEquals(List.of("LSI1SK"), reloaded.getSortKeyNames());
    }

    @Test
    void tableWithACompositePrimaryKeySurvivesARoundTrip() {
        TableDefinition table = new TableDefinition();
        table.setTableName("orders");
        table.setKeySchema(hashAndRangeSchema("PK", "SK"));

        String json = assertDoesNotThrow(() -> mapper.writeValueAsString(table));
        TableDefinition reloaded =
                assertDoesNotThrow(() -> mapper.readValue(json, TableDefinition.class));

        assertEquals("SK", reloaded.getSortKeyName());
    }
}
