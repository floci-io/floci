package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class DynamoDbUpdateTableStreamIntegrationTest {

    private static final String BAD_VIEW = "Value 'BAD' at 'streamSpecification.streamViewType' failed to satisfy "
            + "constraint: Member must satisfy enum value set: [OLD_IMAGE, KEYS_ONLY, NEW_AND_OLD_IMAGES, NEW_IMAGE]";
    private static final String NULL_ENABLED =
            "Value null at 'streamSpecification.streamEnabled' failed to satisfy constraint: Member must not be null";
    private static final String BAD_BILLING = "Value 'INVALID' at 'billingMode' failed to satisfy constraint: "
            + "Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]";
    private static final String VIEW_REQUIRED = "One or more parameter values were invalid: "
            + "If stream is being enabled then UpdateViewType is required";
    private static final String VIEW_FORBIDDEN = "One or more parameter values were invalid: "
            + "If stream is being disabled, then UpdateViewType must not be specified";

    @BeforeAll
    static void configureJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static String createTable(boolean withStream) {
        String name = "update-stream-" + UUID.randomUUID();
        String stream = withStream
                ? ", \"StreamSpecification\": {\"StreamEnabled\": true, \"StreamViewType\": \"KEYS_ONLY\"}" : "";
        ddb("CreateTable", """
                {"TableName": "%s", "BillingMode": "PAY_PER_REQUEST",
                 "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                 "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}]%s}
                """.formatted(name, stream)).statusCode(200);
        return name;
    }

    private static void updateStream(String table, String spec, String message) {
        ddb("UpdateTable", "{\"TableName\": \"%s\", \"StreamSpecification\": %s}".formatted(table, spec))
                .statusCode(400)
                .body("__type", endsWith("ValidationException"))
                .body("message", equalTo(message));
    }

    private static String latestStreamArn(String table) {
        return ddb("DescribeTable", "{\"TableName\": \"" + table + "\"}").statusCode(200)
                .extract().path("Table.LatestStreamArn");
    }

    @Test
    void enablingAnEnabledStreamIsRefusedWithTheSameViewType() {
        String table = createTable(true);
        String arn = latestStreamArn(table);
        updateStream(table, "{\"StreamEnabled\": true, \"StreamViewType\": \"KEYS_ONLY\"}",
                "Table already has an enabled stream: TableName: " + table);
        ddb("DescribeTable", "{\"TableName\": \"" + table + "\"}")
                .body("Table.StreamSpecification.StreamViewType", equalTo("KEYS_ONLY"))
                .body("Table.LatestStreamArn", equalTo(arn));
    }

    @Test
    void enablingAnEnabledStreamIsRefusedWithAnotherViewType() {
        String table = createTable(true);
        String arn = latestStreamArn(table);
        updateStream(table, "{\"StreamEnabled\": true, \"StreamViewType\": \"NEW_IMAGE\"}",
                "Table already has an enabled stream: TableName: " + table);
        ddb("DescribeTable", "{\"TableName\": \"" + table + "\"}")
                .body("Table.StreamSpecification.StreamViewType", equalTo("KEYS_ONLY"))
                .body("Table.LatestStreamArn", equalTo(arn));
    }

    @Test
    void disablingATableThatNeverHadAStreamIsRefused() {
        String table = createTable(false);
        updateStream(table, "{\"StreamEnabled\": false}", "Table has no stream to disable: TableName: " + table);
    }

    @Test
    void disablingTwiceIsRefusedTheSecondTime() {
        String table = createTable(true);
        ddb("UpdateTable", "{\"TableName\": \"%s\", \"StreamSpecification\": {\"StreamEnabled\": false}}"
                .formatted(table)).statusCode(200);
        updateStream(table, "{\"StreamEnabled\": false}", "Table has no stream to disable: TableName: " + table);
    }

    @Test
    void enablingWithoutAViewTypeIsRefused() {
        String table = createTable(false);
        updateStream(table, "{\"StreamEnabled\": true}", VIEW_REQUIRED);
        updateStream(table, "{\"StreamEnabled\": true, \"StreamViewType\": null}", VIEW_REQUIRED);
    }

    @Test
    void disablingWithAViewTypeIsRefused() {
        String table = createTable(true);
        updateStream(table, "{\"StreamEnabled\": false, \"StreamViewType\": \"KEYS_ONLY\"}", VIEW_FORBIDDEN);
    }

    @Test
    void badViewTypeWithoutEnabledListsTwoErrors() {
        updateStream(createTable(false), "{\"StreamViewType\": \"BAD\"}",
                "2 validation errors detected: " + BAD_VIEW + "; " + NULL_ENABLED);
    }

    @Test
    void invalidBillingModeAndBadViewTypeListBothErrors() {
        String table = createTable(false);
        ddb("UpdateTable", """
                {"TableName": "%s", "BillingMode": "INVALID",
                 "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "BAD"}}
                """.formatted(table))
                .statusCode(400)
                .body("message", equalTo("2 validation errors detected: " + BAD_BILLING + "; " + BAD_VIEW));
    }

    @Test
    void invalidBillingModeAndEmptyStreamSpecificationListBothErrors() {
        String table = createTable(false);
        ddb("UpdateTable", """
                {"TableName": "%s", "BillingMode": "INVALID", "StreamSpecification": {}}
                """.formatted(table))
                .statusCode(400)
                .body("message", equalTo("2 validation errors detected: " + BAD_BILLING + "; " + NULL_ENABLED));
    }

    @Test
    void missingTableGetsTheViewTypeRuleWhenTheSpecIsBroken() {
        updateStream("update-stream-missing-" + UUID.randomUUID(), "{\"StreamEnabled\": true}", VIEW_REQUIRED);
    }

    @Test
    void missingTableGetsResourceNotFoundWhenTheSpecIsValid() {
        ddb("UpdateTable", """
                {"TableName": "update-stream-missing-%s",
                 "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "KEYS_ONLY"}}
                """.formatted(UUID.randomUUID()))
                .statusCode(400)
                .body("__type", endsWith("ResourceNotFoundException"));
    }

    @Test
    void disableThenEnableGivesANewStreamArn() {
        String table = createTable(true);
        String first = latestStreamArn(table);
        ddb("UpdateTable", "{\"TableName\": \"%s\", \"StreamSpecification\": {\"StreamEnabled\": false}}"
                .formatted(table)).statusCode(200);
        ddb("UpdateTable", """
                {"TableName": "%s",
                 "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "NEW_IMAGE"}}
                """.formatted(table)).statusCode(200);
        ddb("DescribeTable", "{\"TableName\": \"" + table + "\"}")
                .body("Table.StreamSpecification.StreamViewType", equalTo("NEW_IMAGE"))
                .body("Table.LatestStreamArn", not(equalTo(first)));
    }

    @Test
    void disablingLeavesStreamSpecificationOutAndKeepsTheLatestStream() {
        String table = createTable(true);
        String first = latestStreamArn(table);
        ddb("UpdateTable", "{\"TableName\": \"%s\", \"StreamSpecification\": {\"StreamEnabled\": false}}"
                .formatted(table)).statusCode(200)
                .body("TableDescription.StreamSpecification", nullValue())
                .body("TableDescription.LatestStreamArn", equalTo(first));
    }

    @Test
    void nullStreamSpecificationIsTreatedAsAbsent() {
        String table = createTable(false);
        ddb("UpdateTable", """
                {"TableName": "%s", "DeletionProtectionEnabled": true, "StreamSpecification": null}
                """.formatted(table))
                .statusCode(200)
                .body("TableDescription.DeletionProtectionEnabled", equalTo(true));
    }
}
