package io.floci.aws.services.iam;

import io.floci.aws.testing.DynamoDbAuthorizationFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;

import static io.floci.aws.testing.DynamoDbAuthorizationFixtures.itemBody;
import static io.floci.aws.testing.DynamoDbAuthorizationFixtures.keyBody;
import static io.floci.aws.testing.DynamoDbAuthorizationFixtures.policy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbReturnValuesAuthorizationIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    private DynamoDbAuthorizationFixtures fixtures;

    @BeforeEach
    void configureFixtures() {
        fixtures = new DynamoDbAuthorizationFixtures(cleanup, endpoint.getPort(), "return-values-", "return-values");
    }

    @BeforeAll
    static void configureContentType() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Put", "Update", "Delete"})
    void disallowedReturnValuesAreRejectedBeforeChangingTheItem(String operation) {
        String table = fixtures.table();
        String caller = fixtures.user(policy("dynamodb:" + operation + "Item",
                ",\"Condition\":{\"StringEqualsIfExists\":{\"dynamodb:ReturnValues\":\"NONE\"}}"));
        fixtures.request(caller, operation + "Item", withReturnValues(operation, table, "\"ALL_OLD\""))
                .statusCode(400).body(containsString("AccessDeniedException"));
        assertOriginal(table);
        fixtures.request(caller, operation + "Item", withReturnValues(operation, table, "\"NONE\""))
                .statusCode(200);
        assertChanged(operation, table);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Put", "Update", "Delete"})
    void omittedAndNullReturnValuesUseTheSameNoneDefaultAsExecution(String operation) {
        String caller = fixtures.user(policy("dynamodb:" + operation + "Item",
                ",\"Condition\":{\"StringEquals\":{\"dynamodb:ReturnValues\":\"NONE\"}}"));
        for (String value : new String[]{null, "null", "\"NONE\""}) {
            String table = fixtures.table();
            String body = value == null ? itemBody(operation, table) : withReturnValues(operation, table, value);
            fixtures.request(caller, operation + "Item", body).statusCode(200);
            assertChanged(operation, table);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Put", "Update", "Delete"})
    void explicitOldImageIsAvailableOnlyWhenItsConditionMatches(String operation) {
        String table = fixtures.table();
        String caller = fixtures.user(policy("dynamodb:" + operation + "Item",
                ",\"Condition\":{\"StringEquals\":{\"dynamodb:ReturnValues\":\"ALL_OLD\"},"
                        + "\"Null\":{\"dynamodb:ReturnValues\":\"false\"}}"));
        fixtures.request(caller, operation + "Item", itemBody(operation, table))
                .statusCode(400).body(containsString("AccessDeniedException"));
        assertOriginal(table);
        fixtures.request(caller, operation + "Item", withReturnValues(operation, table, "\"ALL_OLD\""))
                .statusCode(200).body("Attributes.value.S", equalTo("original"));
        assertChanged(operation, table);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ALL_NEW", "UPDATED_NEW", "UPDATED_OLD"})
    void updateSpecificReturnModesReachTheHandlerUnchanged(String mode) {
        String table = fixtures.table();
        String caller = fixtures.user(policy("dynamodb:UpdateItem",
                ",\"Condition\":{\"StringEquals\":{\"dynamodb:ReturnValues\":\"" + mode + "\"}}"));
        fixtures.request(caller, "UpdateItem", withReturnValues("Update", table, "\"ALL_OLD\""))
                .statusCode(400).body(containsString("AccessDeniedException"));
        assertOriginal(table);
        fixtures.request(caller, "UpdateItem", withReturnValues("Update", table, "\"" + mode + "\""))
                .statusCode(200).body("Attributes.value.S", equalTo("UPDATED_OLD".equals(mode) ? "original" : "changed"));
        assertChanged("Update", table);
    }

    /**
     * A write's {@code ReturnValuesOnConditionCheckFailure} gives {@code dynamodb:ReturnValues} no value: the key holds
     * what its {@code ReturnValues} names, as AWS's emulator of DynamoDB reads the request.
     */
    @ParameterizedTest
    @ValueSource(strings = {"Put", "Update", "Delete"})
    void aNonePolicyIsDecidedOnReturnValuesAloneNotOnTheFailureMode(String operation) {
        String table = fixtures.table();
        String caller = fixtures.user(policy("dynamodb:" + operation + "Item",
                ",\"Condition\":{\"StringEquals\":{\"dynamodb:ReturnValues\":\"NONE\"}}"));
        String body = withReturnValues(operation, table, "\"NONE\"");
        body = body.substring(0, body.length() - 1)
                + ",\"ReturnValuesOnConditionCheckFailure\":\"ALL_OLD\","
                + "\"ConditionExpression\":\"attribute_not_exists(PK)\"}";
        fixtures.request(caller, operation + "Item", body).statusCode(400)
                .body(containsString("ConditionalCheckFailedException"))
                .body("Item.value.S", equalTo("original"));
        assertOriginal(table);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Put", "Update", "Delete"})
    void broadPolicyControlCanReceiveAConditionalFailureImage(String operation) {
        String table = fixtures.table();
        String caller = fixtures.user(policy("dynamodb:" + operation + "Item", ""));
        String body = withReturnValues(operation, table, "\"NONE\"");
        body = body.substring(0, body.length() - 1)
                + ",\"ReturnValuesOnConditionCheckFailure\":\"ALL_OLD\","
                + "\"ConditionExpression\":\"attribute_not_exists(PK)\"}";
        fixtures.request(caller, operation + "Item", body).statusCode(400)
                .body(containsString("ConditionalCheckFailedException"))
                .body("Item.value.S", equalTo("original"));
        assertOriginal(table);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aGrantOfTheReturnValuesModeAllowsTheWriteWhateverItsFailureMode(boolean succeeds) {
        String table = fixtures.table();
        String caller = fixtures.user(policy("dynamodb:UpdateItem",
                ",\"Condition\":{\"StringEquals\":{\"dynamodb:ReturnValues\":\"UPDATED_NEW\"}}"));
        ValidatableResponse response = fixtures.request(caller, "UpdateItem",
                conditionalBody("Update", table, "UPDATED_NEW", succeeds));
        if (succeeds) {
            response.statusCode(200).body("Attributes.value.S", equalTo("changed"));
            assertChanged("Update", table);
        } else {
            response.statusCode(400).body(containsString("ConditionalCheckFailedException"))
                    .body("Item.value.S", equalTo("original"));
            assertOriginal(table);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"Put", "Update", "Delete"})
    void aGrantOfTheFailureModeAloneDoesNotAllowTheWrite(String operation) {
        String caller = fixtures.user(policy("dynamodb:" + operation + "Item",
                ",\"Condition\":{\"StringEquals\":{\"dynamodb:ReturnValues\":\"ALL_OLD\"}}"));
        for (boolean succeeds : new boolean[]{true, false}) {
            String table = fixtures.table();
            fixtures.request(caller, operation + "Item", conditionalBody(operation, table, "NONE", succeeds))
                    .statusCode(400).body(containsString("AccessDeniedException"));
            assertOriginal(table);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDenyOfTheReturnValuesModeOverridesTheBroadGrant(boolean succeeds) {
        String table = fixtures.table();
        String caller = fixtures.user("{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":\"dynamodb:UpdateItem\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"dynamodb:UpdateItem\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"dynamodb:ReturnValues\":\"UPDATED_NEW\"}}}]}");
        fixtures.request(caller, "UpdateItem", conditionalBody("Update", table, "UPDATED_NEW", succeeds))
                .statusCode(400).body(containsString("AccessDeniedException"));
        assertOriginal(table);
    }

    /** A Deny on the capacity reports a write may ask for refuses the write asking one, and no other. */
    @ParameterizedTest
    @ValueSource(strings = {"Put", "Update", "Delete"})
    void aDenyOnReturnConsumedCapacityRefusesOnlyTheWriteAskingIt(String operation) {
        String caller = fixtures.user("{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":\"dynamodb:" + operation + "Item\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"dynamodb:" + operation + "Item\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"dynamodb:ReturnConsumedCapacity\":[\"TOTAL\",\"INDEXES\"]}}}]}");
        String table = fixtures.table();
        fixtures.request(caller, operation + "Item", withCapacity(itemBody(operation, table), "TOTAL"))
                .statusCode(400).body(containsString("AccessDeniedException"));
        assertOriginal(table);
        fixtures.request(caller, operation + "Item", withCapacity(itemBody(operation, table), "NONE"))
                .statusCode(200);
        assertChanged(operation, table);
        String other = fixtures.table();
        fixtures.request(caller, operation + "Item", itemBody(operation, other)).statusCode(200);
        assertChanged(operation, other);
    }

    /** A grant on one capacity report serves the read asking that report, as given, and no other or none. */
    @Test
    void aGrantOnReturnConsumedCapacityServesTheReadAskingThatReport() {
        String table = fixtures.table();
        String caller = fixtures.user(policy("dynamodb:GetItem",
                ",\"Condition\":{\"StringEquals\":{\"dynamodb:ReturnConsumedCapacity\":\"INDEXES\"}}"));
        fixtures.request(caller, "GetItem", withCapacity(keyBody(table), "INDEXES"))
                .statusCode(200).body("Item.value.S", equalTo("original"));
        fixtures.request(caller, "GetItem", withCapacity(keyBody(table), "TOTAL"))
                .statusCode(400).body(containsString("AccessDeniedException"));
        fixtures.request(caller, "GetItem", keyBody(table))
                .statusCode(400).body(containsString("AccessDeniedException"));
    }

    private static String conditionalBody(String operation, String table, String successfulMode, boolean succeeds) {
        String body = withReturnValues(operation, table, "\"" + successfulMode + "\"");
        return body.substring(0, body.length() - 1)
                + ",\"ReturnValuesOnConditionCheckFailure\":\"ALL_OLD\",\"ConditionExpression\":\""
                + (succeeds ? "attribute_exists(PK)" : "attribute_not_exists(PK)") + "\"}";
    }

    private void assertOriginal(String table) {
        fixtures.request("test", "GetItem", keyBody(table)).statusCode(200).body("Item.value.S", equalTo("original"));
    }

    private void assertChanged(String operation, String table) {
        ValidatableResponse response = fixtures.request("test", "GetItem", keyBody(table)).statusCode(200);
        if ("Delete".equals(operation)) {
            response.body(equalTo("{}"));
        } else {
            response.body("Item.value.S", equalTo("changed"));
        }
    }

    private static String withCapacity(String body, String report) {
        return body.substring(0, body.length() - 1) + ",\"ReturnConsumedCapacity\":\"" + report + "\"}";
    }

    private static String withReturnValues(String operation, String table, String value) {
        String body = itemBody(operation, table);
        return body.substring(0, body.length() - 1) + ",\"ReturnValues\":" + value + "}";
    }

}
