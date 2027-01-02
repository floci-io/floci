package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.floci.aws.testing.RandomText;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.floci.aws.testing.DynamoDbRequests.decimalAt;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IndependentServiceSettingsProfile.class)
class DynamoDbPointInTimeHistorySizeIntegrationTest {

    @AfterEach
    void deleteTheTable() {
        call("DeleteTable", """
                {"TableName": "PitrSize"}""");
    }

    @Test
    void aTableKeepsTheConfiguredSizeOfHistory() throws Exception {
        call("CreateTable", """
                {"TableName": "PitrSize", "BillingMode": "PAY_PER_REQUEST",
                 "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                 "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}]}""");
        call("UpdateContinuousBackups", """
                {"TableName": "PitrSize", "PointInTimeRecoverySpecification": {"PointInTimeRecoveryEnabled": true}}""");
        BigDecimal enabled = earliest();

        for (int i = 0; i < 2; i++) {
            put(i);
        }
        assertEquals(enabled, earliest());

        for (int i = 2; i < 10; i++) {
            put(i);
        }
        BigDecimal trimmed = earliest();
        assertTrue(enabled.compareTo(trimmed) < 0, () -> "earliest: " + enabled + ", then " + trimmed);
    }

    /** 300 KB that do not pack below 200 KB. */
    private static void put(int seed) {
        String text = RandomText.of(seed, 300_000);
        call("PutItem", """
                {"TableName": "PitrSize", "Item": {"pk": {"S": "k"}, "text": {"S": "%s"}}}""".formatted(text));
    }

    private static BigDecimal earliest() throws Exception {
        return decimalAt(call("DescribeContinuousBackups", """
                {"TableName": "PitrSize"}"""), "/ContinuousBackupsDescription"
                + "/PointInTimeRecoveryDescription/EarliestRestorableDateTime");
    }

    private static ValidatableResponse call(String action, String body) {
        return ddb(action, body).statusCode(200);
    }
}
