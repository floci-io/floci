package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;

/** Operator and operand validation of the legacy ScanFilter and QueryFilter conditions. */
@QuarkusTest
class DynamoDbLegacyFilterValidationIntegrationTest {

    private static final String OPERATORS =
            "[IN, NULL, BETWEEN, LT, NOT_CONTAINS, EQ, GT, NOT_NULL, NE, LE, BEGINS_WITH, GE, CONTAINS]";
    private static final String KEY_CONDITIONS = "\"KeyConditions\":{\"pk\":{\"ComparisonOperator\":\"EQ\","
            + "\"AttributeValueList\":[{\"S\":\"p\"}]}},";

    private String table;

    @BeforeAll
    static void configureJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTable() {
        table = "legacy-filters-" + UUID.randomUUID();
        ddb("CreateTable", """
                {"TableName":"%s","BillingMode":"PAY_PER_REQUEST",
                 "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                 "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}]}
                """.formatted(table)).statusCode(200);
    }

    @AfterEach
    void deleteTable() {
        ddb("DeleteTable", "{\"TableName\":\"" + table + "\"}").statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"STARTS_WITH", "eq"})
    void filtersRefuseAnOperatorOutsideTheEnum(String operator) {
        String filter = "{\"a\":{\"ComparisonOperator\":\"" + operator + "\",\"AttributeValueList\":[{\"S\":\"5\"}]}}";
        String message = "Value '" + operator + "' at '%s.a.member.comparisonOperator' failed to satisfy constraint: "
                + "Member must satisfy enum value set: " + OPERATORS;

        assertRefused("Scan", "\"ScanFilter\":" + filter, message.formatted("scanFilter"));
        assertRefused("Query", KEY_CONDITIONS + "\"QueryFilter\":" + filter, message.formatted("queryFilter"));
    }

    @Test
    void anOperatorOutsideTheEnumIsReportedBeforeAWrongOperandCount() {
        String filter = "\"ScanFilter\":{\"a\":{\"ComparisonOperator\":\"EQ\",\"AttributeValueList\":[]},"
                + "\"b\":{\"ComparisonOperator\":\"LIKE\",\"AttributeValueList\":[{\"S\":\"5\"}]}}";

        assertRefused("Scan", filter, "Value 'LIKE' at 'scanFilter.b.member.comparisonOperator' "
                + "failed to satisfy constraint: Member must satisfy enum value set: " + OPERATORS);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "BETWEEN  | {\"N\":\"4\"}",
            "EQ       | ''",
            "IN       | ''",
            "GT       | {\"N\":\"4\"},{\"N\":\"6\"}",
            "NOT_NULL | {\"S\":\"5\"}"
    })
    void filtersRefuseAWrongOperandCount(String operator, String operands) {
        String filter = "{\"a\":{\"ComparisonOperator\":\"" + operator + "\",\"AttributeValueList\":["
                + operands + "]}}";
        String message = "One or more parameter values were invalid: "
                + "Invalid number of argument(s) for the " + operator + " ComparisonOperator";

        assertRefused("Scan", "\"ScanFilter\":" + filter, message);
        assertRefused("Query", KEY_CONDITIONS + "\"QueryFilter\":" + filter, message);
    }

    @Test
    void filtersIgnoreTheValueMemberOfExpected() {
        String filter = "\"ScanFilter\":{\"a\":{\"ComparisonOperator\":\"%s\",%s\"Value\":{\"S\":\"5\"}}}";

        ddb("Scan", "{\"TableName\":\"" + table + "\"," + filter.formatted("NOT_NULL", "") + "}")
                .statusCode(200);
        assertRefused("Scan", filter.formatted("EQ", "\"AttributeValueList\":[],"),
                "One or more parameter values were invalid: "
                        + "Invalid number of argument(s) for the EQ ComparisonOperator");
    }

    private void assertRefused(String action, String members, String message) {
        ddb(action, "{\"TableName\":\"" + table + "\"," + members + "}")
                .statusCode(400)
                .body("__type", endsWith("ValidationException"))
                .body("message", equalTo(message));
    }
}
