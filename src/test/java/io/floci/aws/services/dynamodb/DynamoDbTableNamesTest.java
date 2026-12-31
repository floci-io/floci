package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbTableNamesTest {

    private static final String CALLER = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String OWN_TABLE = "arn:aws:dynamodb:us-east-1:000000000000:table/Orders";
    static final String ARN_FORMAT_CONSTRAINT = "Valid ARN format is "
            + "'arn:<awsPartition>:<vendor>:<region>:<subscriber>:resourceType/resourceName', "
            + "where Resource name must have length less than or equal to 255, "
            + "Resource name must have length greater than or equal to 3, "
            + "Resource name must satisfy regular expression pattern: [a-zA-Z0-9_.-]+";
    private static final Map<String, String> ITEM_CALL_CONSTRAINTS = Map.of(
            "format", ARN_FORMAT_CONSTRAINT,
            "partition", "Invalid AWS partition",
            "vendor", "Invalid vendor code",
            "region", "Invalid AWS region",
            "type", "Invalid resource type",
            "short", "Table name of ARN must have length greater than or equal to 3",
            "pattern", "Table name of ARN must satisfy regular expression pattern: [a-zA-Z0-9_.-]+",
            "subscriber", "Invalid subscriber ID");

    // "Table names and index names [...] can contain only the following characters: a-z, A-Z, 0-9, _, -, ."
    // https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/HowItWorks.NamingRulesDataTypes.html
    @Test
    void aNameHoldsOnlyTheCharactersOfTheNamingRules() {
        StringBuilder accepted = new StringBuilder();
        for (int c = Character.MIN_VALUE; c <= Character.MAX_VALUE; c++) {
            if (DynamoDbTableNames.hasOnlyNameChars((char) c + "a" + (char) c)) {
                accepted.append((char) c);
            }
        }
        assertEquals("-.0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ_abcdefghijklmnopqrstuvwxyz", accepted.toString());
        assertFalse(DynamoDbTableNames.hasOnlyNameChars(""));
    }

    @ParameterizedTest
    @CsvSource({
            "Orders, Orders, ",
            "orders_v2, orders_v2, ",
            "arn:aws:dynamodb:us-east-1:000000000000:table/Orders, Orders, us-east-1",
            "arn:aws:dynamodb:eu-west-1:123456789012:table/orders_v2, orders_v2, eu-west-1"
    })
    void resolveAcceptsShortNamesAndArns(String input, String expectedName, String expectedRegion) {
        DynamoDbTableNames.ResolvedTableRef ref = DynamoDbTableNames.resolveWithRegion(
                input,
                expectedRegion == null || expectedRegion.isEmpty() ? "us-east-1" : expectedRegion
        );

        assertEquals(expectedName, ref.name());
        assertEquals(emptyToNull(expectedRegion), ref.region());
    }

    @Test
    void resolveReturnsCanonicalShortName() {
        assertEquals("Orders",
                DynamoDbTableNames.resolve("arn:aws:dynamodb:us-east-1:000000000000:table/Orders"));
    }

    @Test
    void resolveWithRegionRejectsRegionMismatch() {
        AwsException ex = assertThrows(AwsException.class, () ->
                DynamoDbTableNames.resolveWithRegion(
                        "arn:aws:dynamodb:eu-west-1:000000000000:table/Orders",
                        "us-east-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            " ",
            "ab",
            "name with spaces",
            "arn:aws:dynamodb:us-east-1:000000000000:table/",
            "arn:aws:dynamodb::000000000000:table/Orders",
            "arn:aws:dynamodb:us-east-1:abc:table/Orders",
            "arn:aws:dynamodb:us-east-1:000000000000:index/Orders",
            "arn:aws:dynamodb:us-east-1:000000000000:table/Orders/index/by-status",
            "arn:aws:dynamodb:us-east-1:000000000000:table/Orders/stream/2026-04-24T00:00:00.000",
            "arn:aws:s3:us-east-1:000000000000:table/Orders",
            "arn:aws:dynamodb:us-east-1:000000000000:table/Orders/extra"
    })
    void resolveRejectsMalformedInputs(String input) {
        AwsException ex = assertThrows(AwsException.class, () -> DynamoDbTableNames.resolve(input));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @ParameterizedTest
    @CsvSource({
            "arn:aws:dynamodb:eu-west-2:123456789012:table/abc, true",
            "arn:aws:dynamodb:us-east-1:123456789012:table/abc, false",
            "arn:aws-cn:dynamodb:eu-west-2:123456789012:table/abc, false",
            "arn:aws:dynamodb:eu-west-2:12:table/abc, false",
            "arn:aws:dynamodb:eu-west-2:123456789012:table/ab, false",
            "arn:aws:dynamodb:eu-west-2:123456789012:table/abc/stream/x, false",
            "arn:aws:dynamodb::123456789012:global-table/abc, false",
            "arn:x, false"
    })
    void isTableArnNeedsATableInTheRequestRegion(String value, boolean expected) {
        assertEquals(expected, DynamoDbTableNames.isTableArn(value, "eu-west-2", "aws"));
    }

    @Test
    void resolveAcceptsShortNameWithoutRegion() {
        DynamoDbTableNames.ResolvedTableRef ref = DynamoDbTableNames.resolveWithRegion("Orders", "us-east-1");
        assertEquals("Orders", ref.name());
        assertNull(ref.region());
    }

    @Test
    void requireShortNameAcceptsValidShortName() {
        assertEquals("Orders", DynamoDbTableNames.requireShortName("Orders"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:dynamodb:us-east-1:000000000000:table/Orders",
            "arn:aws:dynamodb:us-east-1:000000000000:table/Orders/stream/2026-04-24T00:00:00.000"
    })
    void requireShortNameRejectsArnInput(String arn) {
        AwsException ex = assertThrows(AwsException.class, () -> DynamoDbTableNames.requireShortName(arn));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void requireCallerAccountRefusesAnyOtherAccountOfATableArn() {
        DynamoDbTableNames.requireCallerAccount("arn:aws:dynamodb:us-east-1:000000000000:table/Orders", "000000000000");
        DynamoDbTableNames.requireCallerAccount("Orders", "000000000000");
        DynamoDbTableNames.requireCallerAccount("arn:aws:dynamodb:us-east-1:000000000000", "000000000000");
        DynamoDbTableNames.requireCallerAccount(null, "000000000000");
        for (String account : List.of("111111111111", "12345", "")) {
            AwsException ex = assertThrows(AwsException.class, () -> DynamoDbTableNames.requireCallerAccount(
                    "arn:aws:dynamodb:us-east-1:" + account + ":table/Orders", "000000000000"));
            assertEquals("AccessDeniedException", ex.getErrorCode());
            assertEquals("Access is denied", ex.getMessage());
        }
    }

    @Test
    void requireOneAccountAcceptsNamesTheCallersArnAndOneOtherAccount() {
        String own = "arn:aws:dynamodb:us-east-1:000000000000:table/Orders";
        String other = "arn:aws:dynamodb:us-east-1:111111111111:table/Orders";
        DynamoDbTableNames.requireOneAccount(List.of("Orders", own), "000000000000");
        DynamoDbTableNames.requireOneAccount(List.of(other, other.replace("Orders", "Items")), "000000000000");
        DynamoDbTableNames.requireOneAccount(List.of("Orders", own), "us-east-1", "000000000000");
        DynamoDbTableNames.requireOneAccount(List.of(other), "us-east-1", "000000000000");
    }

    @Test
    void requireOneAccountRefusesTwoAccounts() {
        String single = "Invalid request! All tables in the request must be from a single account.";
        String other = "arn:aws:dynamodb:us-east-1:111111111111:table/Orders";
        String second = "arn:aws:dynamodb:us-east-1:222222222222:table/Orders";
        for (List<String> inputs : List.of(List.of("Orders", other), List.of(other, second),
                List.of("arn:aws:dynamodb:us-east-1:000000000000:table/Orders", other))) {
            AwsException raw = assertThrows(AwsException.class,
                    () -> DynamoDbTableNames.requireOneAccount(inputs, "000000000000"));
            assertEquals("ValidationException", raw.getErrorCode());
            assertEquals(single, raw.getMessage());
            AwsException regional = assertThrows(AwsException.class,
                    () -> DynamoDbTableNames.requireOneAccount(inputs, "us-east-1", "000000000000"));
            assertEquals(single, regional.getMessage());
        }
    }

    @Test
    void requireOneAccountCountsAMalformedAccountAsAnotherAccount() {
        for (String account : List.of("12345", "")) {
            String malformed = "arn:aws:dynamodb:us-east-1:" + account + ":table/Orders";
            AwsException ex = assertThrows(AwsException.class,
                    () -> DynamoDbTableNames.requireOneAccount(List.of("Orders", malformed), "000000000000"));
            assertEquals("Invalid request! All tables in the request must be from a single account.",
                    ex.getMessage());
        }
    }

    @Test
    void requireOneAccountWithARegionReportsAMalformedArnFirst() {
        AwsException malformed = assertThrows(AwsException.class, () -> DynamoDbTableNames.requireOneAccount(
                List.of("Orders", "arn:aws:dynamodb:us-east-1:12345:table/Orders"), "us-east-1", "000000000000"));
        assertEquals("ValidationException", malformed.getErrorCode());
        assertTrue(malformed.getMessage().startsWith("Table ARN has invalid account id"), malformed.getMessage());

        AwsException region = assertThrows(AwsException.class, () -> DynamoDbTableNames.requireOneAccount(
                List.of("Orders", "arn:aws:dynamodb:eu-west-1:111111111111:table/Orders"), "us-east-1",
                "000000000000"));
        assertEquals("Region 'eu-west-1' in ARN does not match request region 'us-east-1'", region.getMessage());

        for (String partition : List.of("", "notaws")) {
            String unknown = "arn:" + partition + ":dynamodb:us-east-1:111111111111:table/Orders";
            AwsException partitionError = assertThrows(AwsException.class, () -> DynamoDbTableNames.requireOneAccount(
                    List.of("Orders", unknown), "us-east-1", "000000000000"));
            assertEquals("Invalid table ARN: " + unknown, partitionError.getMessage());
        }
    }

    @Test
    void resolveForCreateTakesTheNameOfATableArn() {
        assertEquals("Orders", DynamoDbTableNames.resolveForCreate(
                "arn:aws:dynamodb:us-east-1:000000000000:table/Orders", "us-east-1"));
        assertEquals("Orders", DynamoDbTableNames.resolveForCreate("Orders", "us-east-1"));
        assertThrows(AwsException.class, () -> DynamoDbTableNames.resolveForCreate(
                "arn:aws:dynamodb:eu-west-1:000000000000:table/Orders", "us-east-1"));
        assertThrows(AwsException.class, () -> DynamoDbTableNames.resolveForCreate(
                "arn:aws:dynamodb:us-east-1:000000000000:table/Orders/index/gsi", "us-east-1"));
        assertEquals("Orders", DynamoDbTableNames.resolveForCreate(
                "arn:aws-cn:dynamodb:cn-north-1:000000000000:table/Orders", "cn-north-1"));
    }

    @Test
    void requireTableCallArnRefusesAMalformedArnFirst() {
        for (String input : List.of(
                "arn:",
                "arn:aws:dynamodb:us-east-1:000000000000",
                "arn::dynamodb:us-east-1:111111111111:table/Orders",
                "arn:aws::us-east-1:111111111111:table/Orders",
                "arn:aws:dynamodb:us-east-1:111111111111:")) {
            assertRefused(input, "ValidationException", formatMessage(input));
        }
    }

    @Test
    void requireTableCallArnDeniesAnotherAccount() {
        for (String account : List.of("111111111111", "12345", "", "abc")) {
            assertRefused("arn:aws:dynamodb:us-east-1:" + account + ":table/Orders",
                    "AccessDeniedException", "Access is denied");
        }
    }

    @Test
    void requireTableCallArnRefusesAResourceWithoutExactlyOneSlash() {
        for (String resource : List.of("table", "tableOrders", "table/Orders/x", "table/Orders/index/gsi1",
                "table/Orders/stream/2026-01-01T00:00:00.000", "table/Orders/")) {
            String input = "arn:aws:dynamodb:us-east-1:000000000000:" + resource;
            assertRefused(input, "ValidationException", formatMessage(input));
        }
    }

    @Test
    void requireTableCallArnRefusesAnotherPartition() {
        for (String partition : List.of("aws-nowhere", "aws-cn", "AWS", "aws-us-gov")) {
            String input = "arn:" + partition + ":dynamodb:us-east-1:000000000000:table/Orders";
            assertRefused(input, "ValidationException", invalidMessage("AWS partition", input));
        }
    }

    @Test
    void requireTableCallArnRefusesAnotherVendor() {
        for (String vendor : List.of("s3", "DynamoDB")) {
            String input = "arn:aws:" + vendor + ":us-east-1:000000000000:table/Orders";
            assertRefused(input, "ValidationException", invalidMessage("vendor code", input));
        }
    }

    @Test
    void requireTableCallArnRefusesAnotherRegion() {
        for (String region : List.of("us-west-2", "xx-nowhere-9", "", "US-EAST-1")) {
            String input = "arn:aws:dynamodb:" + region + ":000000000000:table/Orders";
            assertRefused(input, "ValidationException", invalidMessage("AWS region", input));
        }
    }

    @Test
    void requireTableCallArnRefusesAnotherResourceType() {
        for (String type : List.of("dummy", "stream", "index", "Table", "")) {
            String input = "arn:aws:dynamodb:us-east-1:000000000000:" + type + "/Orders";
            assertRefused(input, "ValidationException", invalidMessage("resource type", input));
        }
    }

    @Test
    void requireTableCallArnReportsTheFirstProblemOfTheTableName() {
        String prefix = "arn:aws:dynamodb:us-east-1:000000000000:table/";
        String shortBound = "greater than or equal to 3";
        String longBound = "less than or equal to 255";
        String shortName = "Table name of ARN must have length " + shortBound;
        assertRefused(prefix, "ValidationException", constraintMessage(prefix, shortName));
        assertRefused(prefix + "ab", "ValidationException", constraintMessage(prefix + "ab", shortName));
        String tooLong = prefix + "a".repeat(256);
        assertRefused(tooLong, "ValidationException",
                constraintMessage(tooLong, "Table name of ARN must have length " + longBound));
        String pattern = "Table name of ARN must satisfy regular expression pattern: [a-zA-Z0-9_.-]+";
        assertRefused(prefix + "a*b", "ValidationException", constraintMessage(prefix + "a*b", pattern));
        assertRefused(prefix + "Orders:x", "ValidationException", constraintMessage(prefix + "Orders:x", pattern));
    }

    @Test
    void requireTableCallArnAnswersTheFirstFaultOfMeasuredPairs() {
        String own = "arn:aws:dynamodb:us-east-1:000000000000:";
        String other = "arn:aws:dynamodb:us-east-1:111111111111:";
        List<List<String>> pairs = List.of(
                List.of("arn::dynamodb:us-east-1:111111111111:table/Orders", "format"),
                List.of("arn:aws::us-east-1:111111111111:table/Orders", "format"),
                List.of(other, "format"),
                List.of(other + "table", "denied"),
                List.of(other + "table/Orders/x", "denied"),
                List.of("arn:aws-nowhere:dynamodb:us-east-1:111111111111:table/Orders", "denied"),
                List.of("arn:aws:dynamodb::111111111111:table/Orders", "denied"),
                List.of("arn:aws-nowhere:dynamodb:us-east-1:000000000000:table", "format"),
                List.of("arn:aws-nowhere:dynamodb:us-east-1:000000000000:table/Orders/x", "format"),
                List.of("arn:aws-nowhere:dynamodb::000000000000:table/Orders", "AWS partition"),
                List.of("arn:aws::us-west-2:000000000000:table/Orders", "format"),
                List.of("arn:aws:s3:us-west-2:000000000000:table/Orders", "vendor code"),
                List.of("arn:aws:s3:us-east-1:000000000000:dummy/Orders", "vendor code"),
                List.of("arn:aws:dynamodb::000000000000:dummy/Orders", "AWS region"),
                List.of("arn:aws:dynamodb::000000000000:table", "format"),
                List.of("arn:aws:dynamodb:us-west-2:000000000000:table", "format"),
                List.of("arn:aws-nowhere:s3:us-east-1:000000000000:table/Orders", "AWS partition"),
                List.of("arn:aws:dynamodb:us-west-2:000000000000:dummy/Orders", "AWS region"),
                List.of("arn:aws:dynamodb:us-west-2:000000000000:table/ab", "AWS region"),
                List.of(own + "dummy/ab", "resource type"),
                List.of(own + "dummy/Orders/x", "format"),
                List.of(own + "table/ab/x", "format"));
        for (List<String> pair : pairs) {
            String input = pair.get(0);
            String kind = pair.get(1);
            if ("denied".equals(kind)) {
                assertRefused(input, "AccessDeniedException", "Access is denied");
            } else if ("format".equals(kind)) {
                assertRefused(input, "ValidationException", formatMessage(input));
            } else {
                assertRefused(input, "ValidationException", invalidMessage(kind, input));
            }
        }
    }

    @Test
    void requireTableCallArnLetsNamesAndTheCallersOwnArnPass() {
        for (String input : List.of("Orders", "ab", "", "ARN:aws:dynamodb:us-west-2:111111111111:table",
                "arn", OWN_TABLE)) {
            requireTableCallArn(input);
        }
        requireTableCallArn(null);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            arn:                                                         | format
            arn:aws:dynamodb:us-east-1:000000000000                      | format
            arn::dynamodb:us-east-1:000000000000:table/Orders            | format
            arn:aws::us-east-1:000000000000:table/Orders                 | format
            arn:aws:dynamodb::000000000000:table/Orders                  | format
            arn:aws:dynamodb:us-east-1:000000000000:                     | format
            arn:aws:dynamodb:us-east-1:000000000000:table                | format
            arn:aws:dynamodb:us-east-1:000000000000:table/x/y            | format
            arn:aws:dynamodb:us-east-1:000000000000:table/Orders/index/gsi1 | format
            arn:aws-nowhere:dynamodb:us-east-1:000000000000:table/Orders | partition
            arn:aws-cn:dynamodb:us-east-1:000000000000:table/Orders      | partition
            arn:AWS:dynamodb:us-east-1:000000000000:table/Orders         | partition
            arn:aws:s3:us-east-1:000000000000:table/Orders               | vendor
            arn:aws:DynamoDB:us-east-1:000000000000:table/Orders         | vendor
            arn:aws:dynamodb:us-west-2:000000000000:table/Orders         | region
            arn:aws:dynamodb:US-EAST-1:000000000000:table/Orders         | region
            arn:aws:dynamodb:us-east-1:000000000000:dummy/Orders         | type
            arn:aws:dynamodb:us-east-1:000000000000:index/Orders         | type
            arn:aws:dynamodb:us-east-1:000000000000:Table/Orders         | type
            arn:aws:dynamodb:us-east-1:000000000000:/Orders              | type
            arn:aws:dynamodb:us-east-1:000000000000:table/ab             | short
            arn:aws:dynamodb:us-east-1:000000000000:table/               | short
            arn:aws:dynamodb:us-east-1:000000000000:table/a*b            | pattern
            arn:aws:dynamodb:us-east-1:000000000000:table/Orders:x       | pattern
            arn:aws:dynamodb:us-east-1:12345:table/Orders                | subscriber
            arn:aws:dynamodb:us-east-1::table/Orders                     | subscriber
            arn:aws:dynamodb:us-east-1:abcdefghijkl:table/Orders         | subscriber
            arn:aws:dynamodb:us-east-1:0000000000000:table/Orders        | subscriber
            """)
    void itemCallArnViolationNamesTheFault(String input, String fault) {
        assertEquals(constraintMessage(input, ITEM_CALL_CONSTRAINTS.get(fault)), itemCallViolation(input));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            arn:aws-nowhere:dynamodb:us-east-1:000000000000:table        | format
            arn:aws::us-west-2:000000000000:table/Orders                 | format
            arn:aws:s3:us-west-2:000000000000:table/Orders               | vendor
            arn:aws:dynamodb::000000000000:dummy/Orders                  | format
            arn:aws:dynamodb:us-east-1:12345:dummy/Orders                | type
            arn:aws:dynamodb:us-east-1:12345:table/ab                    | short
            arn:aws:s3:us-east-1:12345:table/Orders                      | vendor
            arn:aws-nowhere:dynamodb:us-east-1:12345:table/Orders        | partition
            arn:aws:dynamodb:us-west-2:000000000000:table/ab             | region
            arn:aws:dynamodb:us-west-2:12345:table/Orders                | region
            arn:aws:dynamodb:us-east-1:000000000000:dummy/ab             | type
            arn:aws:dynamodb:us-east-1:000000000000:dummy/Orders/x       | format
            arn:aws:dynamodb:us-east-1:111111111111:dummy/Orders         | type
            arn::dynamodb:us-east-1:111111111111:table/Orders            | format
            """)
    void itemCallArnViolationAnswersTheFirstFaultOfMeasuredPairs(String input, String fault) {
        assertEquals(constraintMessage(input, ITEM_CALL_CONSTRAINTS.get(fault)), itemCallViolation(input));
    }

    @Test
    void itemCallArnViolationReportsNothingForANameTheCallersArnOrAnotherAccount() {
        assertNull(itemCallViolation("Orders"));
        assertNull(itemCallViolation(null));
        assertNull(itemCallViolation(OWN_TABLE));
        assertNull(itemCallViolation("arn:aws:dynamodb:us-east-1:111111111111:table/Orders"));
    }

    @Test
    void itemCallArnViolationNamesTheMemberItIsGiven() {
        String member = "transactItems.2.member.conditionCheck.tableName";
        String input = "arn:aws:dynamodb:us-west-2:000000000000:table/Orders";
        assertEquals("Value '" + input + "' at '" + member + "' failed to satisfy constraint: Invalid AWS region",
                DynamoDbTableNames.itemCallArnViolation(input, REGION, "aws", member));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            arn:aws:dynamodb:us-east-1:000000000000                 | few segments
            arn::dynamodb:us-east-1:000000000000:table/Orders       | empty partition
            arn:aws::us-east-1:000000000000:table/Orders            | empty vendor
            arn:aws:dynamodb:us-east-1:000000000000:                | empty resource
            arn:aws:dynamodb:us-east-1:000000000000:table           | no slash
            arn:aws:dynamodb:us-east-1:000000000000:table/Orders/x  | after the name
            """)
    void tableCallArnViolationWordsAFormatFaultAtTheMember(String input, String fault) {
        assertEquals("Value '" + input + "' at 'key.member' failed to satisfy constraint: " + ARN_FORMAT_CONSTRAINT,
                DynamoDbTableNames.tableCallArnViolation(input, REGION, "aws", "key.member"), fault);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            arn:aws-cn:dynamodb:us-east-1:000000000000:table/Orders | AWS partition
            arn:aws:s3:us-east-1:000000000000:table/Orders          | vendor code
            arn:aws:dynamodb:us-west-2:000000000000:table/Orders    | AWS region
            arn:aws:dynamodb::000000000000:table/Orders             | AWS region
            arn:aws:dynamodb:us-east-1:000000000000:dummy/Orders    | resource type
            """)
    void tableCallArnViolationDoesNotNameTheMemberOfAWrongSegment(String input, String segment) {
        assertEquals("Invalid " + segment + " in '" + input + "'",
                DynamoDbTableNames.tableCallArnViolation(input, REGION, "aws", "tableName"));
    }

    @Test
    void tableCallArnViolationNamesTheNameRuleAtTheMember() {
        String input = "arn:aws:dynamodb:us-east-1:000000000000:table/ab";
        assertEquals("Value '" + input + "' at 'tableName' failed to satisfy constraint: "
                + "Table name of ARN must have length greater than or equal to 3",
                DynamoDbTableNames.tableCallArnViolation(input, REGION, "aws", "tableName"));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {OWN_TABLE, "arn:aws:dynamodb:us-east-1:12345:table/Orders",
            "arn:aws:dynamodb:us-east-1:111111111111:table/Orders", "ab", "Orders"})
    void tableCallArnViolationIgnoresTheAccountAndShortNames(String input) {
        assertNull(DynamoDbTableNames.tableCallArnViolation(input, REGION, "aws", "tableName"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:dynamodb:us-east-1:12345:table/Orders",
            "arn:aws:dynamodb:us-east-1:111111111111:table/Orders",
            "arn:aws:dynamodb:us-west-2:12345:table/Orders",
            "arn:aws:dynamodb:us-east-1:12345:table"})
    void requireTableCallAccountRefusesAnotherAccount(String input) {
        AwsException ex = assertThrows(AwsException.class,
                () -> DynamoDbTableNames.requireTableCallAccount(input, CALLER));
        assertEquals("AccessDeniedException", ex.getErrorCode());
        assertEquals("Access is denied", ex.getMessage());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {OWN_TABLE, "arn::dynamodb:us-east-1:12345:table/Orders", "ab"})
    void requireTableCallAccountLetsOtherInputThrough(String input) {
        DynamoDbTableNames.requireTableCallAccount(input, CALLER);
    }

    private static String itemCallViolation(String input) {
        String violation = DynamoDbTableNames.itemCallArnViolation(input, REGION, "aws", "tableName");
        return violation == null ? null : "1 validation error detected: " + violation;
    }

    private static void requireTableCallArn(String input) {
        DynamoDbTableNames.requireTableCallAccount(input, CALLER);
        DynamoDbTableNames.requireTableCallArn(input, REGION, "aws");
    }

    private static void assertRefused(String input, String code, String message) {
        AwsException ex = assertThrows(AwsException.class,
                () -> requireTableCallArn(input));
        assertEquals(code, ex.getErrorCode());
        assertEquals(message, ex.getMessage());
    }

    private static String formatMessage(String input) {
        return constraintMessage(input, ARN_FORMAT_CONSTRAINT);
    }

    private static String constraintMessage(String input, String constraint) {
        return "1 validation error detected: Value '" + input + "' at 'tableName' failed to satisfy constraint: "
                + constraint;
    }

    private static String invalidMessage(String segment, String input) {
        return "1 validation error detected: Invalid " + segment + " in '" + input + "'";
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "ab", "name with spaces"})
    void requireShortNameRejectsMalformedInput(String input) {
        AwsException ex = assertThrows(AwsException.class, () -> DynamoDbTableNames.requireShortName(input));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 256})
    void shortNameLengthErrorsMatchAcrossOperations(int length) {
        String input = "a".repeat(length);
        String bound = length < 3 ? "greater than or equal to 3" : "less than or equal to 255";
        String expected = "1 validation error detected: Value '" + input
                + "' at 'tableName' failed to satisfy constraint: Member must have length " + bound;
        assertEquals(expected, assertThrows(AwsException.class,
                () -> DynamoDbTableNames.requireShortName(input)).getMessage());
        assertEquals(expected, assertThrows(AwsException.class,
                () -> DynamoDbTableNames.resolve(input)).getMessage());
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 255})
    void shortNameLengthBoundariesRemainValid(int length) {
        String input = "a".repeat(length);
        assertEquals(input, DynamoDbTableNames.requireShortName(input));
        assertEquals(input, DynamoDbTableNames.resolve(input));
    }

    @Test
    void emptyNameKeepsOperationSpecificMinimum() {
        String prefix = "1 validation error detected: Value '' at 'tableName' failed to satisfy constraint: "
                + "Member must have length greater than or equal to ";
        assertEquals(prefix + "3", assertThrows(AwsException.class,
                () -> DynamoDbTableNames.requireShortName("")).getMessage());
        assertEquals(prefix + "1", assertThrows(AwsException.class,
                () -> DynamoDbTableNames.resolve("")).getMessage());
    }

    @Test
    void whitespaceIsNotTrimmedBeforeLengthAndPatternValidation() {
        String input = " a ";
        String expected = "1 validation error detected: Value ' a ' at 'tableName' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+";
        assertEquals(expected, assertThrows(AwsException.class,
                () -> DynamoDbTableNames.requireShortName(input)).getMessage());
        assertEquals(expected, assertThrows(AwsException.class,
                () -> DynamoDbTableNames.resolve(input)).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            😀😀 | pattern        | short
            😀a  | pattern        | short
            a!   | short, pattern | short
            éé   | short, pattern | short
            ab   | short          | short
            """)
    void tableCallsCountUtf16UnitsAndListEveryProblem(String name, String tableCall, String itemCall) {
        assertEquals(nameErrors(name, tableCall), assertThrows(AwsException.class,
                () -> DynamoDbTableNames.resolve(name)).getMessage());
        assertEquals(nameErrors(name, tableCall), assertThrows(AwsException.class,
                () -> DynamoDbTableNames.requireShortName(name)).getMessage());
        assertEquals(nameErrors(name, itemCall), SmithyValidationErrors.validationException(
                DynamoDbTableNames.nameViolation(name)).getMessage());
    }

    @Test
    void anEmojiCountsTwiceTowardTheLongestTableName() {
        String name = "😀".repeat(128);
        assertEquals(nameErrors(name, "long, pattern"), assertThrows(AwsException.class,
                () -> DynamoDbTableNames.resolve(name)).getMessage());
        assertEquals(nameErrors(name, "pattern"), SmithyValidationErrors.validationException(
                DynamoDbTableNames.nameViolation(name)).getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            a!   | have length greater than or equal to 3
            😀😀 | satisfy regular expression pattern: [a-zA-Z0-9_.-]+
            """)
    void everyCallReportsTheFirstProblemOfTheNameInAnArn(String name, String rule) {
        String arn = "arn:aws:dynamodb:eu-west-2:123456789012:table/" + name;
        String expected = "1 validation error detected: Value '" + arn
                + "' at 'tableName' failed to satisfy constraint: Table name of ARN must " + rule;
        assertEquals(expected, assertThrows(AwsException.class, () -> DynamoDbTableNames.resolve(arn)).getMessage());
        assertEquals(expected, assertThrows(AwsException.class,
                () -> DynamoDbTableNames.requireItemCallArn(arn, "eu-west-2", "aws")).getMessage());
    }

    @Test
    void anEmojiCountsTwiceInTheNameOfAnArn() {
        String arn = "arn:aws:dynamodb:eu-west-2:123456789012:table/" + "😀".repeat(128);
        assertEquals("1 validation error detected: Value '" + arn + "' at 'tableName' failed to satisfy constraint: "
                + "Table name of ARN must have length less than or equal to 255", assertThrows(AwsException.class,
                () -> DynamoDbTableNames.requireItemCallArn(arn, "eu-west-2", "aws")).getMessage());
    }

    static String nameErrors(String name, String problems) {
        List<String> errors = new ArrayList<>();
        for (String problem : problems.split(", ")) {
            String rule = switch (problem) {
                case "short" -> "Member must have length greater than or equal to 3";
                case "long" -> "Member must have length less than or equal to 255";
                default -> "Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+";
            };
            errors.add("Value '" + name + "' at 'tableName' failed to satisfy constraint: " + rule);
        }
        return errors.size() + (errors.size() == 1 ? " validation error detected: " : " validation errors detected: ")
                + String.join("; ", errors);
    }

    @Test
    void theNameRuleTableIndexAndBackupNamesShareGivesThePatternThenTheLength() {
        assertEquals(List.of(), DynamoDbTableNames.nameViolations("by.V-1_x", "indexName"));
        assertEquals(List.of("Value 'a!' at 'indexName' failed to satisfy constraint: "
                        + "Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+",
                "Value 'a!' at 'indexName' failed to satisfy constraint: "
                        + "Member must have length greater than or equal to 3"),
                DynamoDbTableNames.nameViolations("a!", "indexName"));
        String longName = "a".repeat(256);
        assertEquals(List.of("Value '" + longName + "' at 'backupName' failed to satisfy constraint: "
                        + "Member must have length less than or equal to 255"),
                DynamoDbTableNames.nameViolations(longName, "backupName"));
    }

    private static String emptyToNull(String s) {
        return (s == null || s.isEmpty()) ? null : s;
    }
}
