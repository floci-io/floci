package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code v2} engine in {@code persistent} mode through the application: the settings, the files, and a full disk. */
@QuarkusTest
@TestProfile(DynamoDbItemsOnDiskIntegrationTest.OnDiskProfile.class)
class DynamoDbItemsOnDiskIntegrationTest {

    private static final String DIRECTORY = "target/dynamodb-on-disk-it";

    /** The small history is for {@link DynamoDbItemsOnDiskPointInTimeHistorySizeIntegrationTest}, which shares this. */
    public static class OnDiskProfile implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.dynamodb.native-engine", "v2",
                    "floci.storage.services.dynamodb.mode", "persistent",
                    "floci.storage.persistent-path", DIRECTORY,
                    "floci.services.dynamodb.point-in-time-history-mb", "1");
        }
    }

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theItemsAreInFilesOfTheirTable() throws IOException {
        String table = name();
        Path items = createTable(table);

        ddb("PutItem", "{\"TableName\": \"%s\", \"Item\": %s}".formatted(table, item("first"))).statusCode(200);

        expectItem(table, "first");
        assertTrue(Files.exists(items.resolve("0.items")));
        // The store of the other engines. The directory outlives a run, so it can be there without items.
        Path store = Path.of(DIRECTORY, "dynamodb-items.json");
        assertFalse(Files.exists(store) && Files.readString(store).contains(table));
        deleteTable(table);
        assertFalse(Files.exists(items));
    }

    @Test
    void aWriteThatCannotBeSavedAnswers500AndChangesNothing() throws IOException {
        String table = name();
        Path items = createTable(table);
        String put = "{\"TableName\": \"%s\", \"Item\": %s}".formatted(table, item("first"));

        letWritesFail(items);
        ddb("PutItem", put).statusCode(500).body("__type", equalTo("InternalFailure"));
        expectNoItem(table);

        Files.delete(items);
        ddb("PutItem", put).statusCode(200);
        expectItem(table, "first");
        deleteTable(table);
    }

    @Test
    void aTransactionThatCannotBeSavedAnswers500AndItsTokenCanBeUsedAgain() throws IOException {
        String first = name();
        String second = name();
        createTable(first);
        Path items = createTable(second);
        String transaction = """
                {"ClientRequestToken": "%s", "TransactItems": [
                  {"Put": {"TableName": "%s", "Item": %s}}, {"Put": {"TableName": "%s", "Item": %s}}]}
                """.formatted(UUID.randomUUID(), first, item("first"), second, item("second"));

        letWritesFail(items);
        ddb("TransactWriteItems", transaction).statusCode(500).body("__type", equalTo("InternalFailure"));
        expectNoItem(second);

        Files.delete(items);
        ddb("TransactWriteItems", transaction).statusCode(200);
        expectItem(first, "first");
        expectItem(second, "second");
        deleteTable(first);
        deleteTable(second);
    }

    /** A reset deletes files of the data directory. Without the mark of the first start, the next one would begin again. */
    @Test
    void itemsWrittenAfterAResetSurviveARestart() throws IOException {
        String before = name();
        Path left = createTable(before);
        ddb("PutItem", "{\"TableName\": \"%s\", \"Item\": %s}".formatted(before, item("first"))).statusCode(200);

        given().when().post("/_floci/state/reset").then().statusCode(200);

        assertFalse(Files.exists(left));
        String after = name();
        Path items = createTable(after);
        ddb("PutItem", "{\"TableName\": \"%s\", \"Item\": %s}".formatted(after, item("second"))).statusCode(200);
        assertTrue(Files.exists(items.resolve("0.items")));
        assertFalse(new DynamoDbItemsOnDisk(items.getParent()).loadsFromStore());
        assertTrue(Files.exists(items.resolve("0.items")));
        deleteTable(after);
    }

    /** Like a full disk, a file in the place of the directory lets no file be made for the first item. */
    private static void letWritesFail(Path items) throws IOException {
        Files.createDirectories(items.getParent());
        Files.writeString(items, "");
    }

    private static String name() {
        return "on-disk-" + UUID.randomUUID();
    }

    /** @return where the items of the table will be */
    private static Path createTable(String table) {
        String id = ddb("CreateTable", """
                {"TableName": "%s", "BillingMode": "PAY_PER_REQUEST",
                 "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                 "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}]}
                """.formatted(table)).statusCode(200).extract().path("TableDescription.TableId");
        return Path.of(DIRECTORY, "dynamodb-items-v2", id);
    }

    private static void deleteTable(String table) {
        ddb("DeleteTable", "{\"TableName\": \"%s\"}".formatted(table)).statusCode(200);
    }

    private static String item(String value) {
        return "{\"pk\": {\"S\": \"item\"}, \"v\": {\"S\": \"%s\"}}".formatted(value);
    }

    private static void expectItem(String table, String value) {
        getItem(table).body("Item.v.S", equalTo(value));
    }

    private static void expectNoItem(String table) {
        getItem(table).body("Item", nullValue());
    }

    private static ValidatableResponse getItem(String table) {
        return ddb("GetItem", "{\"TableName\": \"%s\", \"Key\": {\"pk\": {\"S\": \"item\"}}}".formatted(table))
                .statusCode(200);
    }
}
