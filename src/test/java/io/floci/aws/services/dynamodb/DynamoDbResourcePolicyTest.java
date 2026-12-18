package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbResourcePolicyTest {

    private static final String REGION = "us-east-1";
    private static final String UNKNOWN_REGION = "xx-local-1";
    private static final String ACCOUNT = "000000000000";
    private static final String TABLE_ARN = "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/Users";
    private static final String INVALID = "One or more parameter values were invalid: ";
    private static final String NOT_FOUND_PREFIX = "Resource-based policy not found for the provided ResourceArn: ";
    private static final String OWNER =
            "This action is only supported by accounts that match the resource owner’s account.";
    private static final String INVALID_JSON = INVALID + "Invalid policy document: This policy contains invalid Json";
    private static final String DOC = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final String ROOT = "arn:aws:iam::000000000000:root";
    private static final String INPUT_VECTOR = "{\"Version\": \"2012-10-17\", \"Statement\": [{\"Sid\": \"one\", \"Effect\": \"Allow\","
            + " \"Principal\": {\"AWS\": [\"arn:aws:iam::000000000000:role/r\","
            + " \"arn:aws:iam::000000000000:root\", \"000000000000\"]}, \"Action\": [\"dynamodb:Query\","
            + " \"dynamodb:GetItem\", \"dynamodb:Query\", \"dynamodb:BatchGetItem\"],"
            + " \"Resource\": [\"arn:aws:dynamodb:us-east-1:000000000000:table/Users/index/*\","
            + " \"arn:aws:dynamodb:us-east-1:000000000000:table/Users\","
            + " \"arn:aws:dynamodb:us-east-1:000000000000:table/Users/index/*\"],"
            + " \"Condition\": {\"StringNotEquals\": {\"aws:PrincipalTag/x\": \"no\"},"
            + " \"NumericGreaterThan\": {\"aws:MultiFactorAuthAge\": \"0\"},"
            + " \"StringLike\": {\"aws:PrincipalTag/m\": \"v*\", \"aws:PrincipalTag/b\": \"v*\","
            + " \"aws:PrincipalTag/zz\": \"v*\", \"aws:PrincipalTag/a1\": \"v*\", \"aws:PrincipalTag/Q\": \"v*\","
            + " \"aws:PrincipalTag/c\": \"v*\"},"
            + " \"DateGreaterThan\": {\"aws:CurrentTime\": \"2020-01-01T00:00:00Z\"},"
            + " \"Bool\": {\"aws:SecureTransport\": \"true\"}, \"IpAddress\": {\"aws:SourceIp\": [\"10.0.0.0/8\","
            + " \"192.168.0.0/16\", \"10.0.0.0/8\", \"172.16.0.0/12\"]},"
            + " \"ArnLike\": {\"aws:PrincipalArn\": \"arn:aws:iam::000000000000:*\"},"
            + " \"Null\": {\"aws:PrincipalTag/n\": \"false\"},"
            + " \"StringEquals\": {\"aws:PrincipalAccount\": [\"000000000000\", \"000000000000\"],"
            + " \"aws:PrincipalTag/s\": [\"b\", \"a\", \"b\", \"c\"]}}}]}";
    private static final String EXPECTED_VECTOR = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"one\",\"Effect\":\"Allow\","
            + "\"Principal\":{\"AWS\":[\"arn:aws:iam::000000000000:role/r\",\"arn:aws:iam::000000000000:root\"]},"
            + "\"Action\":[\"dynamodb:Query\",\"dynamodb:GetItem\",\"dynamodb:Query\",\"dynamodb:BatchGetItem\"],"
            + "\"Resource\":[\"arn:aws:dynamodb:us-east-1:000000000000:table/Users/index/*\","
            + "\"arn:aws:dynamodb:us-east-1:000000000000:table/Users\","
            + "\"arn:aws:dynamodb:us-east-1:000000000000:table/Users/index/*\"],"
            + "\"Condition\":{\"StringEquals\":{\"aws:PrincipalAccount\":[\"000000000000\",\"000000000000\"],"
            + "\"aws:PrincipalTag/s\":[\"b\",\"a\",\"b\",\"c\"]},\"StringLike\":{\"aws:PrincipalTag/m\":\"v*\","
            + "\"aws:PrincipalTag/b\":\"v*\",\"aws:PrincipalTag/zz\":\"v*\",\"aws:PrincipalTag/a1\":\"v*\","
            + "\"aws:PrincipalTag/Q\":\"v*\",\"aws:PrincipalTag/c\":\"v*\"},"
            + "\"Null\":{\"aws:PrincipalTag/n\":\"false\"},\"Bool\":{\"aws:SecureTransport\":\"true\"},"
            + "\"StringNotEquals\":{\"aws:PrincipalTag/x\":\"no\"},"
            + "\"DateGreaterThan\":{\"aws:CurrentTime\":\"2020-01-01T00:00:00Z\"},"
            + "\"NumericGreaterThan\":{\"aws:MultiFactorAuthAge\":\"0\"},"
            + "\"IpAddress\":{\"aws:SourceIp\":[\"10.0.0.0/8\",\"192.168.0.0/16\",\"10.0.0.0/8\",\"172.16.0.0/12\"]},"
            + "\"ArnLike\":{\"aws:PrincipalArn\":\"arn:aws:iam::000000000000:*\"}}}]}";

    private ObjectMapper mapper;
    private DynamoDbService service;
    private InMemoryStorage<String, TableDefinition> tableStore;
    private NativeDynamoDbJsonHandler handler;

    @BeforeEach
    void setUp() {
        tableStore = new InMemoryStorage<>();
        mapper = JacksonConfig.jsonMapper();
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, tableStore,
                DynamoDbStreamService.Settings.DEFAULTS, new MutableClock());
        service = new DynamoDbService(tableStore, null, new RegionResolver(REGION, ACCOUNT), streams, null);
        handler = new NativeDynamoDbJsonHandler(service, streams, null, mapper);
        service.createTable("Users", List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")), 5L, 5L, REGION);
    }

    private static String policy(String action) {
        return policyRaw("\"" + action + "\"");
    }

    private static String policyRaw(String actionJson) {
        return conditionPolicy("\"" + ROOT + "\"", actionJson, null);
    }

    private static String policyWithCondition(String value) {
        return conditionPolicy("\"" + ROOT + "\"", "\"dynamodb:GetItem\"",
                "{\"StringEquals\":{\"aws:PrincipalTag/a\":" + value + "}}");
    }

    private static String pretty(ObjectMapper mapper, String json) throws Exception {
        return mapper.writerWithDefaultPrettyPrinter().writeValueAsString(mapper.readTree(json));
    }

    private static String conditionPolicy(String principal, String action, String condition) {
        return policyOn(TABLE_ARN, principal, action, condition);
    }

    private static String streamPolicy(String streamArn, String action) {
        return policyOn(streamArn, "\"" + ROOT + "\"", "\"" + action + "\"", null);
    }

    private static String policyOn(String resource, String principal, String action, String condition) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":" + principal
                + "},\"Action\":" + action + ",\"Resource\":\"" + resource + "\""
                + (condition == null ? "" : ",\"Condition\":" + condition) + "}]}";
    }

    private String stored() throws Exception {
        return call("GetResourcePolicy", request(TABLE_ARN, null, null)).get("Policy").asString();
    }

    private ObjectNode request(String arn, String policy, String expected) {
        ObjectNode request = mapper.createObjectNode();
        if (arn != null) {
            request.put("ResourceArn", arn);
        }
        if (policy != null) {
            request.put("Policy", policy);
        }
        if (expected != null) {
            request.put("ExpectedRevisionId", expected);
        }
        return request;
    }

    private JsonNode call(String operation, ObjectNode request) throws Exception {
        Response response = handler.handle(operation, request, REGION);
        assertEquals(200, response.getStatus());
        return mapper.convertValue(response.getEntity(), JsonNode.class);
    }

    private String put(String policy, String expected) throws Exception {
        return put(TABLE_ARN, policy, expected);
    }

    private String put(String arn, String policy, String expected) throws Exception {
        return call("PutResourcePolicy", request(arn, policy, expected)).get("RevisionId").asString();
    }

    private String revisionOf(String arn) throws Exception {
        return call("GetResourcePolicy", request(arn, null, null)).get("RevisionId").asString();
    }

    private AwsException fail(String operation, ObjectNode request) throws Exception {
        return assertThrows(AwsException.class, () -> handler.handle(operation, request, REGION));
    }

    private void assertFails(String operation, ObjectNode request, String code, String message) throws Exception {
        AwsException e = fail(operation, request);
        assertEquals(code, e.getErrorCode());
        assertEquals(message, e.getMessage());
    }

    private void assertValidation(String operation, ObjectNode request, String message) throws Exception {
        assertFails(operation, request, "ValidationException", message);
    }

    private void assertPutArn(String arn, String message) throws Exception {
        assertValidation("PutResourcePolicy", request(arn, "{}", null), message);
    }

    private void assertPutPolicy(String policy, String message) throws Exception {
        assertValidation("PutResourcePolicy", request(TABLE_ARN, policy, null), message);
    }

    private void assertNoPolicyAttached() throws Exception {
        assertFails("GetResourcePolicy", request(TABLE_ARN, null, null), "PolicyNotFoundException",
                NOT_FOUND_PREFIX + TABLE_ARN);
    }

    private String enableUsersStream() {
        return service.enableStream("Users", "KEYS_ONLY", REGION).getStreamArn();
    }

    private static String label(String streamArn) {
        return streamArn.substring(streamArn.indexOf("/stream/") + "/stream/".length());
    }

    private void assertStreamNotFound(String operation, ObjectNode request, String label, String table)
            throws Exception {
        assertFails(operation, request, "ResourceNotFoundException",
                "Requested resource not found: Stream: " + label + " not found for Table: " + table);
    }

    private record UnknownRegionTable(NativeDynamoDbJsonHandler handler, String arn) {
        Response handle(String operation, ObjectNode request) throws Exception {
            return handler.handle(operation, request, UNKNOWN_REGION);
        }
    }

    private UnknownRegionTable chinaTableInUnknownRegion() {
        DynamoDbService china = new DynamoDbService(new InMemoryStorage<>(),
                new RegionResolver("cn-north-1", ACCOUNT));
        String arn = china.createTable("Users", List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")), 5L, 5L, UNKNOWN_REGION).getTableArn();
        return new UnknownRegionTable(new NativeDynamoDbJsonHandler(china, null, null, mapper), arn);
    }

    @Test
    void constraintWalkNamesEveryViolationInOrder() throws Exception {
        assertValidation("DeleteResourcePolicy", request("", null, ""),
                "2 validation errors detected: Value '' at 'expectedRevisionId' failed to satisfy constraint: "
                        + "Member must have length greater than or equal to 1; Value '' at 'resourceArn' failed to "
                        + "satisfy constraint: Member must have length greater than or equal to 1");
        assertValidation("PutResourcePolicy", mapper.createObjectNode(),
                "2 validation errors detected: Value null at 'resourceArn' failed to satisfy constraint: "
                        + "Member must not be null; Value null at 'policy' failed to satisfy constraint: "
                        + "Member must not be null");
        assertValidation("GetResourcePolicy", mapper.createObjectNode(),
                "1 validation error detected: Value null at 'resourceArn' failed to satisfy constraint: "
                        + "Member must not be null");
    }

    @Test
    void constraintWalkBoundsExpectedRevisionIdAndResourceArn() throws Exception {
        String longRevision = "r".repeat(256);
        assertValidation("PutResourcePolicy", request(TABLE_ARN, "{}", longRevision),
                "1 validation error detected: Value '" + longRevision + "' at 'expectedRevisionId' failed to "
                        + "satisfy constraint: Member must have length less than or equal to 255");
        String okArn = "x".repeat(1283);
        assertPutArn(okArn, INVALID + "ARNs must start with 'arn:': " + okArn);
        String longArn = "x".repeat(1284);
        assertValidation("GetResourcePolicy", request(longArn, null, null),
                "1 validation error detected: Value '" + longArn + "' at 'resourceArn' failed to satisfy "
                        + "constraint: Member must have length less than or equal to 1283");
    }

    @Test
    void emptyPolicyIsNotAConstraintFault() throws Exception {
        assertPutPolicy("", INVALID_JSON);
    }

    @Test
    void arnShapeMessages() throws Exception {
        assertPutArn(" arn:aws:dynamodb:us-east-1:000000000000:table/Users",
                INVALID + "ARNs must start with 'arn:': " + " arn:aws:dynamodb:us-east-1:000000000000:table/Users");
        assertPutArn("Arn:aws", INVALID + "ARNs must start with 'arn:': Arn:aws");
        assertPutArn("arn:aws", INVALID + "Second colon partition not found: arn:aws");
        assertPutArn("arn::", INVALID + "Partition must be non-empty: arn::");
        assertPutArn("arn:::::", INVALID + "Partition must be non-empty: arn:::::");
        assertPutArn("arn:aws:", INVALID + "Third colon vendor not found: arn:aws:");
        assertPutArn("arn:aws:dynamodb", INVALID + "Third colon vendor not found: arn:aws:dynamodb");
        assertPutArn("arn:aws::us-east-1:1:table/x",
                INVALID + "Vendor must be non-empty: arn:aws::us-east-1:1:table/x");
        assertPutArn("arn:aws:dynamodb:",
                INVALID + "Fourth colon (region/namespace delimiter) not found: arn:aws:dynamodb:");
        assertPutArn("arn:aws:dynamodb:us-east-1",
                INVALID + "Fourth colon (region/namespace delimiter) not found: arn:aws:dynamodb:us-east-1");
        assertPutArn("arn:aws:dynamodb:us-east-1:",
                INVALID + "Fifth colon (namespace/relative-id delimiter) not found: arn:aws:dynamodb:us-east-1:");
        assertPutArn("arn:aws:dynamodb:us-east-1:" + ACCOUNT,
                INVALID + "Fifth colon (namespace/relative-id delimiter) not found: arn:aws:dynamodb:us-east-1:"
                        + ACCOUNT);
        assertPutArn("arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":",
                INVALID + "The Relative Id must be non-empty: arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:iam::000000000000:role/x",
            "arn:aws:s3:::bucket",
            "arn:aws:DynamoDB:us-east-1:000000000000:table/Users",
            "arn:aws:dynamodb:us-west-2:000000000000:table/Users",
            "arn:aws:dynamodb:US-EAST-1:000000000000:table/Users",
            "arn:aws:dynamodb::000000000000:table/Users",
            "arn:aws-cn:dynamodb:us-east-1:000000000000:table/Users",
            "arn:aws:dynamodb:us-east-1::table/Users",
            "arn:aws:dynamodb:us-west-2:111111111111:table/Users",
            "arn:aws-cn:dynamodb:us-east-1:111111111111:table/Users"})
    void invalidResourceArnBeatsTheAccountCheck(String arn) throws Exception {
        assertPutArn(arn, INVALID + "Invalid resource Arn: " + arn);
    }

    @Test
    void unknownRegionAcceptsTheArnCreateTableReturns() throws Exception {
        UnknownRegionTable table = chinaTableInUnknownRegion();
        assertEquals(200, table.handle("PutResourcePolicy", request(table.arn(), DOC, null)).getStatus());
        assertEquals(200, table.handle("GetResourcePolicy", request(table.arn(), null, null)).getStatus());
        assertEquals(200, table.handle("DeleteResourcePolicy", request(table.arn(), null, null)).getStatus());
    }

    @Test
    void unknownRegionWritesAnAccountIdAsTheRootOfTheDeploymentPartition() throws Exception {
        UnknownRegionTable table = chinaTableInUnknownRegion();
        String policy = policyOn(table.arn(), "\"" + ACCOUNT + "\"", "\"dynamodb:GetItem\"", null);
        assertEquals(200, table.handle("PutResourcePolicy", request(table.arn(), policy, null)).getStatus());
        JsonNode got = mapper.convertValue(
                table.handle("GetResourcePolicy", request(table.arn(), null, null)).getEntity(), JsonNode.class);
        assertEquals(policyOn(table.arn(), "\"arn:aws-cn:iam::" + ACCOUNT + ":root\"", "\"dynamodb:GetItem\"", null),
                got.get("Policy").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "11111111111", "111111111111"})
    void otherAccountBeatsEveryResourceCheck(String account) throws Exception {
        for (String resource : new String[] {"table/Users", "table", "table/ab", "index/x", "table/ab/index/x",
                "table/a!b/index/x"}) {
            assertPutArn("arn:aws:dynamodb:us-east-1:" + account + ":" + resource, OWNER);
        }
    }

    @Test
    void resourceTypeMessages() throws Exception {
        String base = "arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":";
        for (String resource : new String[] {"table", "TABLE/x", "global-table/x", "stream/x", "table/",
                "table/A/", "table//x", "table/A//", "table/A/index/", "table/A/stream/", "table/A/foo/bar",
                "table/A/backup/x", "table/A/export/x"}) {
            assertPutArn(base + resource, INVALID + "Provided Arn is not a DynamoDB resource arn: " + base + resource);
        }
        for (String resource : new String[] {"table/ab/index/x", "table/a!b/index/x", "table/Users/index/x"}) {
            assertPutArn(base + resource, INVALID + "Invalid resource arn provided, only table or stream is accepted. "
                    + "Provided resource arn: " + base + resource);
        }
    }

    @Test
    void tableNameMessages() throws Exception {
        String base = "arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":";
        assertPutArn(base + "table/ab", "Invalid TableArn: Invalid TableName provided: ab");
        assertPutArn(base + "table/a!b", "Invalid TableArn: Invalid TableName provided: a!b");
        assertPutArn(base + "table/a:b", "Invalid TableArn: Invalid TableName provided: a:b");
        String longName = "n".repeat(256);
        assertPutArn(base + "table/" + longName, "Invalid TableArn: Invalid TableName provided: " + longName);
        assertPutArn(base + "table/ab/stream/2024", "Invalid TableArn: Invalid TableName provided: ab");
    }

    @Test
    void streamAndTableKeepTheirOwnPolicies() throws Exception {
        String streamArn = enableUsersStream();
        String streamRevision = put(streamArn, streamPolicy(streamArn, "dynamodb:GetRecords"), null);

        JsonNode got = call("GetResourcePolicy", request(streamArn, null, null));
        assertEquals(streamPolicy(streamArn, "dynamodb:GetRecords"), got.get("Policy").asString());
        assertEquals(streamRevision, got.get("RevisionId").asString());
        assertNoPolicyAttached();

        String tableRevision = put(policy("dynamodb:GetItem"), null);
        assertEquals(tableRevision, call("DeleteResourcePolicy", request(TABLE_ARN, null, null))
                .get("RevisionId").asString());
        assertEquals(streamRevision, revisionOf(streamArn));

        call("DeleteResourcePolicy", request(streamArn, null, null));
        assertFails("GetResourcePolicy", request(streamArn, null, null), "PolicyNotFoundException",
                NOT_FOUND_PREFIX + streamArn);
    }

    @Test
    void streamRevisionIdsFollowTheTableRules() throws Exception {
        String streamArn = enableUsersStream();
        String first = put(streamArn, streamPolicy(streamArn, "dynamodb:GetRecords"), null);
        assertEquals(first, put(streamArn, pretty(mapper, streamPolicy(streamArn, "dynamodb:GetRecords")), null));

        String second = put(streamArn, streamPolicy(streamArn, "dynamodb:DescribeStream"), null);
        assertTrue(Long.parseLong(first) < Long.parseLong(second));
        assertEquals(second, call("DeleteResourcePolicy", request(streamArn, null, null)).get("RevisionId").asString());
        assertFalse(call("DeleteResourcePolicy", request(streamArn, null, null)).has("RevisionId"));

        String third = put(streamArn, streamPolicy(streamArn, "dynamodb:GetRecords"), null);
        assertTrue(Long.parseLong(second) < Long.parseLong(third));
    }

    @Test
    void streamExpectedRevisionMessagesNameTheStreamLabel() throws Exception {
        String streamArn = enableUsersStream();
        String label = label(streamArn);
        String policy = streamPolicy(streamArn, "dynamodb:GetRecords");
        String noPolicy = NOT_FOUND_PREFIX + "Requested update for policy with revision id 123, but stream " + label
                + " has no associated policy.";
        assertFails("PutResourcePolicy", request(streamArn, policy, "123"), "PolicyNotFoundException", noPolicy);
        assertFails("DeleteResourcePolicy", request(streamArn, null, "123"), "PolicyNotFoundException", noPolicy);

        String revision = put(streamArn, policy, null);
        assertFails("PutResourcePolicy", request(streamArn, policy, "NO_POLICY"), "PolicyNotFoundException",
                NOT_FOUND_PREFIX + "Requested policy update expecting none to be present for stream " + label
                        + ", but a policy exists with revision id " + revision + ".");
        assertFails("PutResourcePolicy", request(streamArn, policy, "123"), "PolicyNotFoundException",
                NOT_FOUND_PREFIX + "Requested update for policy with revision id 123, but the policy associated"
                        + " to target stream " + label + " has revision id " + revision + ".");
        assertNotEquals(revision, put(streamArn, streamPolicy(streamArn, "dynamodb:DescribeStream"), revision));
    }

    @Test
    void streamTheTableDoesNotHaveIsNotFound() throws Exception {
        String label = label(enableUsersStream());
        String otherCase = label.replace('T', 't');
        String nobody = "arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":table/Nobody/stream/" + label;
        for (String operation : new String[] {"PutResourcePolicy", "GetResourcePolicy", "DeleteResourcePolicy"}) {
            String never = TABLE_ARN + "/stream/2000-01-01T00:00:00.000";
            assertStreamNotFound(operation, request(never, streamPolicy(never, "dynamodb:GetRecords"), null),
                    "2000-01-01T00:00:00.000", "Users");
            String upper = TABLE_ARN + "/stream/" + otherCase;
            assertStreamNotFound(operation, request(upper, streamPolicy(never, "dynamodb:GetRecords"), null),
                    otherCase, "Users");
            assertStreamNotFound(operation, request(nobody, streamPolicy(nobody, "dynamodb:GetRecords"), null),
                    label, "Nobody");
        }
        String x = TABLE_ARN + "/stream/x";
        assertStreamNotFound("PutResourcePolicy", request(x, streamPolicy(TABLE_ARN + "/stream/*",
                "dynamodb:GetRecords"), "123"), "x", "Users");
    }

    @Test
    void tableWithoutAStreamHasNoStreamToAttachTo() throws Exception {
        String streamArn = TABLE_ARN + "/stream/2024-01-01T00:00:00.000";
        assertStreamNotFound("PutResourcePolicy", request(streamArn, streamPolicy(streamArn, "dynamodb:GetRecords"),
                null), "2024-01-01T00:00:00.000", "Users");
        assertStreamNotFound("GetResourcePolicy", request(streamArn, null, null), "2024-01-01T00:00:00.000", "Users");
    }

    @Test
    void disabledStreamKeepsItsPolicy() throws Exception {
        String streamArn = enableUsersStream();
        String revision = put(streamArn, streamPolicy(streamArn, "dynamodb:GetRecords"), null);
        service.disableStream("Users", REGION);

        assertEquals(revision, revisionOf(streamArn));
        String next = put(streamArn, streamPolicy(streamArn, "dynamodb:DescribeStream"), null);
        assertNotEquals(revision, next);
        assertEquals(next, call("DeleteResourcePolicy", request(streamArn, null, null)).get("RevisionId").asString());
    }

    @Test
    void newStreamStartsWithoutAPolicy() throws Exception {
        String oldArn = enableUsersStream();
        put(oldArn, streamPolicy(oldArn, "dynamodb:GetRecords"), null);
        service.disableStream("Users", REGION);
        String newArn = enableUsersStream();

        assertNotEquals(oldArn, newArn);
        assertFails("GetResourcePolicy", request(newArn, null, null), "PolicyNotFoundException",
                NOT_FOUND_PREFIX + newArn);
        assertTrue(service.storedResourcePolicy(newArn).isEmpty());
    }

    @Test
    void anEarlierStreamKeepsItsPolicyAfterANewStreamStarts() throws Exception {
        String oldArn = enableUsersStream();
        String revision = put(oldArn, streamPolicy(oldArn, "dynamodb:GetRecords"), null);
        service.disableStream("Users", REGION);
        enableUsersStream();

        assertEquals(revision, revisionOf(oldArn));
        assertEquals(Optional.of(streamPolicy(oldArn, "dynamodb:GetRecords")), service.storedResourcePolicy(oldArn));
        String next = put(oldArn, streamPolicy(oldArn, "dynamodb:DescribeStream"), null);
        assertEquals(next, call("DeleteResourcePolicy", request(oldArn, null, null)).get("RevisionId").asString());
        assertFails("GetResourcePolicy", request(oldArn, null, null), "PolicyNotFoundException",
                NOT_FOUND_PREFIX + oldArn);
    }

    @Test
    void aDeletedTablesStreamKeepsItsPolicyWhichCanBeDeletedButNotReplaced() throws Exception {
        String streamArn = enableUsersStream();
        String revision = put(streamArn, streamPolicy(streamArn, "dynamodb:GetRecords"), null);
        service.deleteTable("Users", REGION);

        assertEquals(revision, revisionOf(streamArn));
        assertEquals(Optional.of(streamPolicy(streamArn, "dynamodb:GetRecords")),
                service.storedResourcePolicy(streamArn));
        for (String expected : new String[] {null, "NO_POLICY"}) {
            assertFails("PutResourcePolicy",
                    request(streamArn, streamPolicy(streamArn, "dynamodb:DescribeStream"), expected),
                    "ResourceNotFoundException", "Requested resource not found: Table: Users not found");
        }
        assertEquals(revision, call("DeleteResourcePolicy", request(streamArn, null, null)).get("RevisionId").asString());
        assertFails("GetResourcePolicy", request(streamArn, null, null), "PolicyNotFoundException",
                NOT_FOUND_PREFIX + streamArn);
        assertTrue(call("DeleteResourcePolicy", request(streamArn, null, null)).isEmpty());
        assertStreamNotFound("GetResourcePolicy", request(TABLE_ARN + "/stream/2000-01-01T00:00:00.000", null, null),
                "2000-01-01T00:00:00.000", "Users");
    }

    @Test
    void anEarlierTableOfTheSameNameLeavesItsStreamsPolicyToThatStream() throws Exception {
        String oldArn = enableUsersStream();
        String revision = put(oldArn, streamPolicy(oldArn, "dynamodb:GetRecords"), null);
        service.deleteTable("Users", REGION);
        service.createTable("Users", List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")), 5L, 5L, REGION);
        String newArn = enableUsersStream();

        assertEquals(revision, revisionOf(oldArn));
        assertFails("GetResourcePolicy", request(newArn, null, null), "PolicyNotFoundException",
                NOT_FOUND_PREFIX + newArn);
        assertEquals(revision, put(oldArn, streamPolicy(oldArn, "dynamodb:GetRecords"), null));
        assertEquals(revision, call("DeleteResourcePolicy", request(oldArn, null, null)).get("RevisionId").asString());
    }

    @Test
    void theLatestStreamsPolicyComesBackAfterARestartAlsoWhenTheStreamIsDisabled() throws Exception {
        String streamArn = enableUsersStream();
        String revision = put(streamArn, streamPolicy(streamArn, "dynamodb:GetRecords"), null);
        service.disableStream("Users", REGION);

        restart(DynamoDbStreamService.Settings.DEFAULTS, Clock.systemUTC());

        assertEquals(revision, revisionOf(streamArn));
        assertEquals(Optional.of(streamPolicy(streamArn, "dynamodb:GetRecords")),
                service.storedResourcePolicy(streamArn));
    }

    @Test
    void aRestartKeepsTheTimeTheLatestStreamWasDisabled() throws Exception {
        DynamoDbStreamService.Settings retention = new DynamoDbStreamService.Settings(1, null, false, true);
        MutableClock clock = new MutableClock();
        restart(retention, clock);
        String streamArn = enableUsersStream();
        put(streamArn, streamPolicy(streamArn, "dynamodb:GetRecords"), null);
        service.disableStream("Users", REGION);

        clock.advance(Duration.ofHours(23));
        restart(retention, clock);
        assertEquals(Optional.of(streamPolicy(streamArn, "dynamodb:GetRecords")),
                service.storedResourcePolicy(streamArn));
        clock.advance(Duration.ofHours(2));

        assertStreamNotFound("GetResourcePolicy", request(streamArn, null, null), label(streamArn), "Users");
    }

    private void restart(DynamoDbStreamService.Settings settings, Clock clock) {
        service = new DynamoDbService(tableStore, null, new RegionResolver(REGION, ACCOUNT),
                new DynamoDbStreamService(mapper, tableStore, settings, clock), null);
        handler = new NativeDynamoDbJsonHandler(service, null, null, mapper);
    }

    @Test
    void storedPolicyOfAStreamIsSuppliedForTheStreamOnly() throws Exception {
        String streamArn = enableUsersStream();
        put(streamArn, streamPolicy(streamArn, "dynamodb:GetRecords"), null);

        assertEquals(Optional.of(streamPolicy(streamArn, "dynamodb:GetRecords")),
                service.storedResourcePolicy(streamArn));
        assertTrue(service.storedResourcePolicy(TABLE_ARN).isEmpty());

        put(policy("dynamodb:GetItem"), null);
        call("DeleteResourcePolicy", request(streamArn, null, null));
        assertTrue(service.storedResourcePolicy(streamArn).isEmpty());
        assertEquals(Optional.of(policy("dynamodb:GetItem")), service.storedResourcePolicy(TABLE_ARN));
    }

    @Test
    void policySizeLimitCountsBytesAndWhitespace() throws Exception {
        String padding = " ".repeat(20480 - 2);
        assertEquals(20480, ("{}" + padding).length());
        assertFalse(put("{}" + padding, null).isEmpty());

        assertPutPolicy("{}" + " ".repeat(20479), INVALID + "Maximum policy size of 20480 bytes exceeded");
        String twoByte = "{\"a\":\"" + "é".repeat(10) + "x".repeat(20480 - 10 - 8) + "\"}";
        assertEquals(20480, twoByte.length());
        assertEquals(20490, twoByte.getBytes(StandardCharsets.UTF_8).length);
        assertPutPolicy(twoByte, INVALID + "Maximum policy size of 20480 bytes exceeded");
        assertPutPolicy("{}" + " ".repeat(25000 - 2), INVALID + "Maximum policy size of 20480 bytes exceeded");
    }

    @Test
    void sizeBeatsInvalidJsonAndArnFaultBeatsSize() throws Exception {
        assertPutPolicy("{".repeat(25000), INVALID + "Maximum policy size of 20480 bytes exceeded");
        assertPutArn("nope", INVALID + "ARNs must start with 'arn:': nope");
        assertValidation("PutResourcePolicy", request("nope", "{".repeat(25000), null),
                INVALID + "ARNs must start with 'arn:': nope");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "\t", "{", "[]", "[{}]", "5", "\"x\"", "true", "nul", "{\"a\":",
            "{\"a\"}", "{\"Version\":\"2012-10-17\",\"Statement\":[", "{'Version':'2012-10-17'}", "/* c */{}",
            "\uFEFF{}", "{\"Version\":NaN}", "{\"Version\":01}", "{\"Version\":\"a\u0001b\"}"})
    void invalidJsonIsRefused(String policy) throws Exception {
        assertPutPolicy(policy, INVALID_JSON);
    }

    @Test
    void nullTextIsNotAPolicy() throws Exception {
        assertPutPolicy("null", INVALID + "Invalid policy document: This text appears not to be a policy");
    }

    @Test
    void emptyObjectAndTrailingTextAreAccepted() throws Exception {
        assertFalse(put("{}", null).isEmpty());
        assertFalse(put(policy("dynamodb:GetItem") + " trailing", null).isEmpty());
    }

    @Test
    void missingTableAnswersResourceNotFound() throws Exception {
        String arn = "arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":table/Missing";
        String message = "Requested resource not found: Table: Missing not found";
        assertFails("GetResourcePolicy", request(arn, null, null), "ResourceNotFoundException", message);
        assertFails("PutResourcePolicy", request(arn, "{}", null), "ResourceNotFoundException", message);
        assertFails("DeleteResourcePolicy", request(arn, null, null), "ResourceNotFoundException", message);
        assertValidation("PutResourcePolicy", request(arn, "{", null), INVALID_JSON);
    }

    @Test
    void getWithNothingAttachedNamesTheArn() throws Exception {
        assertNoPolicyAttached();
    }

    @Test
    void deleteWithNothingAttachedAnswersAnEmptyBody() throws Exception {
        assertEquals(0, call("DeleteResourcePolicy", request(TABLE_ARN, null, null)).size());
        assertEquals(0, call("DeleteResourcePolicy", request(TABLE_ARN, null, "NO_POLICY")).size());
    }

    @Test
    void expectedRevisionOnNothingAttachedIsRefused() throws Exception {
        String message = NOT_FOUND_PREFIX + "Requested update for policy with revision id 1700000000000, "
                + "but table Users has no associated policy.";
        assertFails("PutResourcePolicy", request(TABLE_ARN, "{}", "1700000000000"), "PolicyNotFoundException",
                message);
        assertNoPolicyAttached();
        assertFails("DeleteResourcePolicy", request(TABLE_ARN, null, "1700000000000"), "PolicyNotFoundException",
                message);
        assertFails("PutResourcePolicy", request(TABLE_ARN, "{}", "no_policy"), "PolicyNotFoundException",
                NOT_FOUND_PREFIX + "Requested update for policy with revision id no_policy, "
                        + "but table Users has no associated policy.");
    }

    @Test
    void noPolicyAttachesOnceAndThenRefusesPutAndDelete() throws Exception {
        String revision = put(DOC, "NO_POLICY");
        String message = NOT_FOUND_PREFIX + "Requested policy update expecting none to be present for table Users, "
                + "but a policy exists with revision id " + revision + ".";
        assertFails("PutResourcePolicy", request(TABLE_ARN, "{}", "NO_POLICY"), "PolicyNotFoundException", message);
        assertFails("DeleteResourcePolicy", request(TABLE_ARN, null, "NO_POLICY"), "PolicyNotFoundException",
                message);
        JsonNode stored = call("GetResourcePolicy", request(TABLE_ARN, null, null));
        assertEquals(DOC, stored.get("Policy").asString());
        assertEquals(revision, stored.get("RevisionId").asString());
    }

    @Test
    void staleExpectedRevisionIsRefusedAndTheCurrentOneReplaces() throws Exception {
        String revision = put(DOC, null);
        String message = NOT_FOUND_PREFIX + "Requested update for policy with revision id 5, but the policy "
                + "associated to target table Users has revision id " + revision + ".";
        assertFails("PutResourcePolicy", request(TABLE_ARN, "{}", "5"), "PolicyNotFoundException", message);
        assertFails("DeleteResourcePolicy", request(TABLE_ARN, null, "5"), "PolicyNotFoundException", message);
        assertEquals(DOC, call("GetResourcePolicy", request(TABLE_ARN, null, null)).get("Policy").asString());

        String replaced = put(policy("dynamodb:GetItem"), revision);
        assertTrue(Long.parseLong(replaced) > Long.parseLong(revision));
        assertEquals(policy("dynamodb:GetItem"), stored());
    }

    @Test
    void revisionIdsAreDecimalAndSameDocumentKeepsItsRevision() throws Exception {
        long before = System.currentTimeMillis();
        String first = put(DOC, null);
        assertTrue(first.matches("[0-9]+"));
        assertTrue(Math.abs(Long.parseLong(first) - before) < 60_000);

        String second = put(policy("dynamodb:GetItem"), null);
        assertTrue(Long.parseLong(second) > Long.parseLong(first));

        assertEquals(second, put(pretty(mapper, policy("dynamodb:GetItem")), null));
        assertEquals(policy("dynamodb:GetItem"), stored());

        String third = put(policy("dynamodb:Query"), null);
        assertNotEquals(second, third);
        assertEquals(third, put(policy("dynamodb:Query"), null));
        assertEquals(policy("dynamodb:Query"), stored());
    }

    @Test
    void decimalsThatRoundToTheSameDoubleAreDifferentDocuments() throws Exception {
        String first = put(policyWithCondition("0.1"), null);
        String second = put(policyWithCondition("0.10000000000000001"), null);
        assertNotEquals(first, second);
        assertEquals(second, put(policyWithCondition("0.10000000000000001"), null));
    }

    @Test
    void prettyInputWithReversedKeysIsKeptInPolicyOrder() throws Exception {
        String input = "{\"Statement\":[{\"Resource\":\"" + TABLE_ARN + "\",\"Action\":[\"dynamodb:Query\"],"
                + "\"Principal\":{\"AWS\":\"" + ROOT + "\"},\"Effect\":\"Allow\",\"Sid\":\"conformance\"}],"
                + "\"Version\":\"2012-10-17\"}";
        put(pretty(mapper, input), null);
        assertEquals("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"conformance\",\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"" + ROOT + "\"},\"Action\":\"dynamodb:Query\",\"Resource\":\""
                + TABLE_ARN + "\"}]}", stored());
    }

    @Test
    void notElementsConditionsAndSecondStatementAreKept() throws Exception {
        String input = "{\"Statement\":[{\"Condition\":{\"StringLike\":{\"aws:PrincipalTag/z\":\"z*\","
                + "\"aws:PrincipalTag/a\":[\"a*\"]},\"Bool\":{\"aws:SecureTransport\":[\"true\",\"false\"]}},"
                + "\"NotResource\":\"" + TABLE_ARN + "/index/*\",\"NotAction\":[\"dynamodb:*\"],"
                + "\"Principal\":{\"AWS\":\"" + ROOT + "\"},\"Effect\":\"Deny\",\"Sid\":\"deny\"},"
                + "{\"Sid\":\"second\",\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + ROOT + "\"},"
                + "\"Action\":\"dynamodb:GetItem\",\"Resource\":\"" + TABLE_ARN + "\"}],\"Id\":\"x\","
                + "\"Version\":\"2012-10-17\"}";
        put(input, null);
        assertEquals("{\"Version\":\"2012-10-17\",\"Id\":\"x\",\"Statement\":[{\"Sid\":\"deny\","
                + "\"Effect\":\"Deny\",\"Principal\":{\"AWS\":\"" + ROOT + "\"},\"NotAction\":\"dynamodb:*\","
                + "\"NotResource\":\"" + TABLE_ARN + "/index/*\",\"Condition\":{\"StringLike\":"
                + "{\"aws:PrincipalTag/z\":\"z*\",\"aws:PrincipalTag/a\":\"a*\"},\"Bool\":"
                + "{\"aws:SecureTransport\":[\"true\",\"false\"]}}},{\"Sid\":\"second\",\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"" + ROOT + "\"},\"Action\":\"dynamodb:GetItem\",\"Resource\":\""
                + TABLE_ARN + "\"}]}", stored());
    }

    @Test
    void operatorOrderRepeatsAndPrincipalsFollowTheMeasuredForm() throws Exception {
        put(INPUT_VECTOR, null);
        assertEquals(EXPECTED_VECTOR, stored());
    }

    @Test
    void missingVersionObjectStatementAndLiteralNumbersAreKept() throws Exception {
        String input = "{\"Statement\":{\"Sid\":\"n\",\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"000000000000\"},"
                + "\"Action\":\"dynamodb:GetItem\",\"Resource\":\"" + TABLE_ARN + "\",\"Condition\":"
                + "{\"NumericLessThan\":{\"aws:MultiFactorAuthAge\":[10.50,1e1,100.0,12345678901234567890]},"
                + "\"Bool\":{\"aws:SecureTransport\":true}}}}";
        put(input, null);
        assertEquals("{\"Version\":\"2008-10-17\",\"Statement\":[{\"Sid\":\"n\",\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"" + ROOT + "\"},\"Action\":\"dynamodb:GetItem\",\"Resource\":\""
                + TABLE_ARN + "\",\"Condition\":{\"Bool\":{\"aws:SecureTransport\":\"true\"},"
                + "\"NumericLessThan\":{\"aws:MultiFactorAuthAge\":[\"10.50\",\"1e1\",\"100.0\","
                + "\"12345678901234567890\"]}}}]}", stored());
    }

    @Test
    void escapingIsWrittenTheWayJacksonWritesIt() throws Exception {
        put(policyWithCondition("[\"a\\\"b\",\"c\\\\d\",\"e/f\",\"<g>\",\"\\u00e9\",\"tab\\there\"]"), null);
        assertTrue(stored().contains("[\"a\\\"b\",\"c\\\\d\",\"e/f\",\"<g>\",\"é\",\"tab\\there\"]"), stored());
    }

    @Test
    void sameKeptFormKeepsTheRevisionId() throws Exception {
        String condition = "{\"StringEquals\":{\"k\":\"v\"}}";
        String base = put(conditionPolicy("\"" + ROOT + "\"", "\"dynamodb:GetItem\"", condition), null);
        assertEquals(base, put(pretty(mapper, conditionPolicy("\"" + ROOT + "\"", "\"dynamodb:GetItem\"", condition)),
                null));
        assertEquals(base, put(conditionPolicy("\"" + ROOT + "\"", "[\"dynamodb:GetItem\"]", condition), null));
        assertEquals(base, put(conditionPolicy("\"000000000000\"", "\"dynamodb:GetItem\"", condition), null));
        assertEquals(base, put(conditionPolicy("[\"" + ROOT + "\",\"000000000000\"]", "\"dynamodb:GetItem\"", condition),
                null));

        String twoKeys = put(conditionPolicy("\"" + ROOT + "\"", "\"dynamodb:GetItem\"",
                "{\"StringEquals\":{\"a\":\"x\",\"b\":\"y\"}}"), null);
        assertEquals(twoKeys, put(conditionPolicy("\"" + ROOT + "\"", "\"dynamodb:GetItem\"",
                "{\"StringEquals\":{\"b\":\"y\",\"a\":\"x\"}}"), null));

        String number = put(policyWithCondition("10.5"), null);
        assertEquals(number, put(policyWithCondition("\"10.5\""), null));
        String bool = put(policyWithCondition("true"), null);
        assertEquals(bool, put(policyWithCondition("\"true\""), null));
    }

    @Test
    void differentKeptFormGetsANewRevisionId() throws Exception {
        String first = put(policyRaw("[\"dynamodb:GetItem\",\"dynamodb:Query\"]"), null);
        String swapped = put(policyRaw("[\"dynamodb:Query\",\"dynamodb:GetItem\"]"), null);
        assertNotEquals(first, swapped);

        String single = put(policy("dynamodb:GetItem"), null);
        String repeated = put(policyRaw("[\"dynamodb:GetItem\",\"dynamodb:GetItem\"]"), null);
        assertNotEquals(single, repeated);

        String statementA = "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + ROOT
                + "\"},\"Action\":\"dynamodb:GetItem\",\"Resource\":\"" + TABLE_ARN + "\"}";
        String statementB = statementA.replace("GetItem", "Query");
        String ab = put("{\"Version\":\"2012-10-17\",\"Statement\":[" + statementA + "," + statementB + "]}", null);
        String ba = put("{\"Version\":\"2012-10-17\",\"Statement\":[" + statementB + "," + statementA + "]}", null);
        assertNotEquals(ab, ba);

        String ten = put(policyWithCondition("10.5"), null);
        String tenZero = put(policyWithCondition("10.50"), null);
        assertNotEquals(ten, tenZero);
    }

    @Test
    void aPolicyStoredAsSentReadsBackInTheKeptFormAndKeepsItsRevision() throws Exception {
        String condition = "{\"StringEquals\":{\"k\":\"v\"}}";
        String sent = pretty(mapper, conditionPolicy("\"000000000000\"", "[\"dynamodb:GetItem\"]", condition));
        TableDefinition table = service.describeTable("Users", REGION);
        table.setResourcePolicy(sent);
        table.setResourcePolicyRevisionId("1700000000000");

        JsonNode got = call("GetResourcePolicy", request(TABLE_ARN, null, null));
        assertEquals(conditionPolicy("\"" + ROOT + "\"", "\"dynamodb:GetItem\"", condition),
                got.get("Policy").asString());
        assertEquals("1700000000000", got.get("RevisionId").asString());
        assertEquals("1700000000000", put(sent, null));
    }

    @Test
    void aPolicyPutAgainAfterADeleteInTheSameMillisecondGetsANewRevision() throws Exception {
        service = new DynamoDbService(new InMemoryStorage<>(), new InMemoryStorage<>(), null, null,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(REGION, ACCOUNT), null, null,
                null, null, 0, 0, 0, Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
        handler = new NativeDynamoDbJsonHandler(service, null, null, mapper);
        service.createTable("Users", List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")), 5L, 5L, REGION);

        String deleted = put(DOC, null);
        call("DeleteResourcePolicy", request(TABLE_ARN, null, null));
        String attached = put(DOC, null);

        assertEquals(Long.parseLong(deleted) + 1, Long.parseLong(attached));
        assertFails("DeleteResourcePolicy", request(TABLE_ARN, null, deleted), "PolicyNotFoundException",
                NOT_FOUND_PREFIX + "Requested update for policy with revision id " + deleted
                        + ", but the policy associated to target table Users has revision id " + attached + ".");
    }

    @Test
    void deleteWithTheCurrentRevisionReturnsItAndRemovesThePolicy() throws Exception {
        String revision = put(DOC, null);
        JsonNode deleted = call("DeleteResourcePolicy", request(TABLE_ARN, null, revision));
        assertEquals(revision, deleted.get("RevisionId").asString());
        assertNoPolicyAttached();
    }

    private static final String DOCUMENT = INVALID + "Invalid policy document: ";

    private static String statement(String resource, String action) {
        return statement("Allow", "Action", action, "Resource", resource);
    }

    private static String statement(String effect, String actionField, String action, String resourceField,
                                    String resource) {
        return "{\"Effect\":\"" + effect + "\",\"Principal\":{\"AWS\":\"" + ROOT + "\"},\"" + actionField + "\":"
                + action + ",\"" + resourceField + "\":" + resource + "}";
    }

    private static String statements(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private static String quoted(String text) {
        return "\"" + text + "\"";
    }

    private void assertPutPolicy(String arn, String policy, String message) throws Exception {
        assertValidation("PutResourcePolicy", request(arn, policy, null), message);
    }

    private static String invalidActions(String names) {
        return DOCUMENT + "The following action names are invalid: " + names;
    }

    private static String invalidRelativeId(String relativeId, String arn) {
        return DOCUMENT + "The relative-id \"" + relativeId + "\" is invalid for ARN \"" + arn + "\"";
    }

    @ParameterizedTest
    @ValueSource(strings = {"dynamodb:GetItem", "dynamodb:getitem", "DYNAMODB:GETITEM", "dynamodb:*", "*",
            "dynamodb:Get*", "dynamodb:Get?tem", "dynamodb:*e*", "dynamodb:Partiql*",
            "dynamodb:TagResource", "dynamodb:PutResourcePolicy"})
    void tablePolicyTakesTheActionsOfATable(String action) throws Exception {
        assertFalse(put(policy(action), null).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"dynamodb:GetRecords", "dynamodb:DescribeStream", "dynamodb:GetShardIterator",
            "dynamodb:ListStreams", "dynamodb:ListTables", "dynamodb:DescribeBackup", "dynamodb:Foo",
            "dynamodb:*Records", "dynamodb:G*s", "dynamodb:", "dynamodb:GetItem ", "dynamodb:Get-Item", "dynamodb:?"})
    void tablePolicyRefusesActionsATableDoesNotTake(String action) throws Exception {
        assertPutPolicy(policy(action), invalidActions(quoted(action)));
    }

    @Test
    void streamPolicyTakesOnlyTheActionsOfAStream() throws Exception {
        String streamArn = enableUsersStream();
        for (String action : new String[] {"dynamodb:GetRecords", "DynamoDB:getrecords", "dynamodb:*Records",
                "dynamodb:Describe*", "dynamodb:GetShardIterator", "dynamodb:TagResource", "dynamodb:*", "*"}) {
            assertFalse(put(streamArn, streamPolicy(streamArn, action), null).isEmpty(), action);
        }
        for (String action : new String[] {"dynamodb:GetItem", "dynamodb:ListStreams", "dynamodb:DescribeTable",
                "dynamodb:GetI*", "dynamodb:Batch*", "dynamodb:Foo"}) {
            assertPutPolicy(streamArn, streamPolicy(streamArn, action), invalidActions(quoted(action)));
        }
    }

    @Test
    void refusedNamesOfTheFirstStatementWithAnyAreListedOnceEach() throws Exception {
        assertPutPolicy(policyRaw("[\"dynamodb:GetItem\",\"dynamodb:GetRecords\",\"DynamoDB:GetRecords\","
                        + "\"dynamodb:GetRecords\",\"dynamodb:Foo\"]"),
                invalidActions("\"dynamodb:GetRecords\", \"DynamoDB:GetRecords\", \"dynamodb:Foo\""));
        String table = quoted(TABLE_ARN);
        assertPutPolicy(statements(statement(table, "\"dynamodb:GetItem\""),
                        statement(table, "\"dynamodb:DescribeStream\""), statement(table, "\"dynamodb:GetRecords\"")),
                invalidActions("\"dynamodb:DescribeStream\""));
    }

    @Test
    void notActionAndDenyAreCheckedToo() throws Exception {
        assertPutPolicy(statements(statement("Deny", "NotAction", quoted("dynamodb:GetRecords"), "Resource",
                quoted(TABLE_ARN))), invalidActions("\"dynamodb:GetRecords\""));
    }

    @Test
    void actionVendorRefusals() throws Exception {
        String parse = DOCUMENT + "Could not parse vendor in action";
        for (String action : new String[] {"GetItem", "dynamodb:Get:Item", "dynamodb::", "*:GetItem", "dynamo*:GetItem",
                "dynamo?:GetItem"}) {
            assertPutPolicy(policy(action), parse);
        }
        assertPutPolicy(policy(" dynamodb:GetItem"), DOCUMENT + "Vendor  dynamodb is not valid");
        assertPutPolicy(policy("dyn_amodb:GetItem"), DOCUMENT + "Vendor dyn_amodb is not valid");
        assertPutPolicy(policy(":"), DOCUMENT + "Vendor  is not valid");
        String inconsistent = DOCUMENT + "Action field includes AWS services that are inconsistent with specified vendor";
        for (String action : new String[] {"s3:GetObject", "dynamodbx:GetItem", "dynamo-db:GetItem", "s3:"}) {
            assertPutPolicy(policy(action), inconsistent);
        }
        assertFalse(put(policy("Dynamodb:GetItem"), null).isEmpty());

        assertPutPolicy(policyRaw("[\"s3:GetObject\",\"GetItem\"]"), parse);
        assertPutPolicy(policyRaw("[\"s3:GetObject\",\"dynamodb:GetRecords\"]"), inconsistent);
        String table = quoted(TABLE_ARN);
        assertPutPolicy(statements(statement(table, "\"s3:GetObject\""), statement(table, "\"GetItem\"")),
                inconsistent);
        assertPutPolicy(statements(statement(table, "\"dynamodb:GetRecords\""), statement(table, "\"s3:GetObject\"")),
                inconsistent);
    }

    @Test
    void emptyActionsAndResourcesAreMissing() throws Exception {
        assertPutPolicy(policy(""), DOCUMENT + "Missing required field Action cannot be empty!");
        assertPutPolicy(policyRaw("[]"), DOCUMENT + "Missing required field Action cannot be empty!");
        assertPutPolicy(statements(statement("{}", "\"dynamodb:GetItem\"")),
                DOCUMENT + "Missing required field Resource cannot be empty!");
        assertPutPolicy(statements(statement("Allow", "NotAction", "[]", "NotResource", quoted(TABLE_ARN))),
                DOCUMENT + "Missing required field NotAction cannot be empty!");
        assertPutPolicy(policyRaw("[\"dynamodb:GetItem\",\"\"]"), DOCUMENT + "Could not parse vendor in action");
    }

    @Test
    void tablePolicyTakesTablesAndIndexesOfItsAccountAndRegion() throws Exception {
        String base = "arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":";
        for (String resource : new String[] {TABLE_ARN, TABLE_ARN + "/index/i", TABLE_ARN + "/index/*",
                base + "table/ab", base + "table/*", base + "table/Us*", base + "table/Users?", base + "table/**",
                TABLE_ARN + "/*", base + "table/*/index/i1", "*", "arn:*:dynamodb:*:*:*", "ARN" + TABLE_ARN.substring(3),
                "arn:aws:dynamodb:*:" + ACCOUNT + ":table/Users", "arn:aws:dynamodb:us-east-1:*:table/Users"}) {
            assertFalse(put(conditionPolicy("\"" + ROOT + "\"", "\"dynamodb:GetItem\"", null)
                    .replace(quoted(TABLE_ARN), quoted(resource)), null).isEmpty(), resource);
        }
        for (String relativeId : new String[] {"table/Users/stream/2024-01-01T00:00:00.000", "table/Users/stream/*",
                "table/Users/index", "table/Users/index/i1/*", "table/Users/ind*", "table/Users/*/i1",
                "table/Users/*/*", "table/a b", "table/a+b", "TABLE/Users", "table/", "table", "*/Users", "tab*",
                "table/" + "n".repeat(256), "table/Users/backup/x", "global-table/Users", ""}) {
            String resource = base + relativeId;
            assertPutPolicy(statements(statement(quoted(resource), "\"dynamodb:GetItem\"")),
                    invalidRelativeId(relativeId, resource));
        }
    }

    @Test
    void streamPolicyTakesStreamsOfItsAccountAndRegion() throws Exception {
        String streamArn = enableUsersStream();
        String base = "arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":";
        for (String resource : new String[] {streamArn, TABLE_ARN + "/stream/2020-01-01T00:00:00.000",
                TABLE_ARN + "/stream/2020-01-01T00:00:00", TABLE_ARN + "/stream/2020-13-45T99:99:99.99?",
                base + "table/Other/stream/2020-01-01T00:00:00.000", TABLE_ARN + "/stream/*", base + "table/*",
                TABLE_ARN + "/*", base + "table/*/stream/2020-01-01T00:00:00.000", "*", "arn:*:dynamodb:*:*:*"}) {
            assertFalse(put(streamArn, streamPolicy(resource, "dynamodb:GetRecords"), null).isEmpty(), resource);
        }
        for (String relativeId : new String[] {"table/Users", "table/Users/index/i", "table/Users*",
                "table/Users/stream/foo", "table/Users/stream/2020-01-01t00:00:00.000",
                "table/Users/stream/2020-01-01T00:00:00.0000", "table/Users/stream/2020-01-01T00:00:00.000*",
                "table/Users/stream/*/x", "table/Users/str*", "table/**", "table/Users/stream/"}) {
            String resource = base + relativeId;
            assertPutPolicy(streamArn, streamPolicy(resource, "dynamodb:GetRecords"),
                    invalidRelativeId(relativeId, resource));
        }
    }

    @Test
    void resourcePartitionRegionAndAccountMessages() throws Exception {
        for (String[] resource : new String[][] {
                {"arn:aws-cn:dynamodb:us-east-1:" + ACCOUNT + ":table/Users", "partition", "aws-cn"},
                {"arn:AWS:dynamodb:us-east-1:" + ACCOUNT + ":table/Users", "partition", "AWS"},
                {"arn:x:dynamodb:us-west-2:" + ACCOUNT + ":stream/x", "partition", "x"},
                {"arn:aws:dynamodb:us-west-2:111122223333:table/Users", "region", "us-west-2"},
                {"arn:aws:dynamodb:us-east-*:" + ACCOUNT + ":table/Users", "region", "us-east-*"},
                {"arn:aws:dynamodb::" + ACCOUNT + ":global-table/Users", "region", ""},
                {"arn:aws:dynamodb:us-east-1:111122223333:stream/x", "namespace", "111122223333"},
                {"arn:aws:dynamodb:us-east-1:0000*:table/Users", "namespace", "0000*"}}) {
            assertPutPolicy(statements(statement(quoted(resource[0]), "\"dynamodb:GetItem\"")),
                    DOCUMENT + "The " + resource[1] + " \"" + resource[2] + "\" is invalid for ARN \"" + resource[0]
                            + "\"");
        }
    }

    @Test
    void resourcesThatAreNotArnsOrNotOfDynamoDb() throws Exception {
        assertPutPolicy(statements(statement("[\"zz\",\"" + TABLE_ARN + "\",\"aa\",\"zz\",\"arn\",\"\"]",
                "\"dynamodb:GetItem\"")), DOCUMENT + "The following resources are invalid : zz, aa, arn, ");
        assertPutPolicy(statements(statement("\"a\"", "\"dynamodb:GetItem\""),
                statement("\"b\"", "\"dynamodb:GetItem\"")), DOCUMENT + "The following resources are invalid : a");
        String inconsistent = DOCUMENT + "Resource field includes AWS services that are inconsistent with specified vendor";
        for (String resource : new String[] {"arn:aws:s3:::bucket", "arn:aws:DynamoDB:us-east-1:" + ACCOUNT + ":table/Users",
                "arn:aws:dynamodbx:us-east-1:" + ACCOUNT + ":table/Users"}) {
            assertPutPolicy(statements(statement(quoted(resource), "\"dynamodb:GetItem\"")), inconsistent);
        }
        for (String vendor : new String[] {"*", "dynamo*", ""}) {
            assertPutPolicy(statements(statement(quoted("arn:aws:" + vendor + ":us-east-1:" + ACCOUNT + ":table/Users"),
                    "\"dynamodb:GetItem\"")), DOCUMENT + "Invalid vendor in condition field");
        }
    }

    @Test
    void checksFollowTheOrderDynamoDbUses() throws Exception {
        String table = quoted(TABLE_ARN);
        String stream = quoted(TABLE_ARN + "/stream/2024-01-01T00:00:00.000");
        String s3 = quoted("arn:aws:s3:::bucket");
        assertPutPolicy(statements(statement(table, "\"s3:GetObject\""), statement("\"nope\"", "\"dynamodb:GetItem\"")),
                DOCUMENT + "The following resources are invalid : nope");
        assertPutPolicy(statements(statement(s3, "\"dynamodb:GetItem\""), statement(table, "\"GetItem\"")),
                DOCUMENT + "Resource field includes AWS services that are inconsistent with specified vendor");
        assertPutPolicy(statements(statement(table, "\"s3:GetObject\""), statement(s3, "\"dynamodb:GetItem\"")),
                DOCUMENT + "Action field includes AWS services that are inconsistent with specified vendor");
        assertPutPolicy(statements(statement(stream, "\"dynamodb:GetItem\""), statement(table, "\"dynamodb:GetRecords\"")),
                invalidActions("\"dynamodb:GetRecords\""));
        assertPutPolicy(statements(statement("[" + table + "," + stream + "]", "\"dynamodb:GetItem\""),
                        statement(quoted("arn:aws:dynamodb:us-west-2:" + ACCOUNT + ":table/Users"), "\"dynamodb:GetItem\"")),
                invalidRelativeId("table/Users/stream/2024-01-01T00:00:00.000",
                        TABLE_ARN + "/stream/2024-01-01T00:00:00.000"));

        String missing = "arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":table/Missing";
        assertValidation("PutResourcePolicy", request(missing, policy("dynamodb:GetRecords"), null),
                invalidActions("\"dynamodb:GetRecords\""));
        assertValidation("PutResourcePolicy", request(TABLE_ARN, policy("dynamodb:GetRecords"), "1"),
                invalidActions("\"dynamodb:GetRecords\""));
        assertPutPolicy(conditionPolicy("\"*\"", "\"dynamodb:GetRecords\"", null),
                invalidActions("\"dynamodb:GetRecords\""));
    }

    @Test
    void aPolicyAttachedOutsideTheApiIsCheckedTheSameWay() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.putResourcePolicy("Users", policy("dynamodb:GetRecords"), REGION));
        assertEquals(invalidActions("\"dynamodb:GetRecords\""), e.getMessage());
    }

    private static final String MADE = "Made";
    private static final String MADE_ARN = "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/" + MADE;

    private ObjectNode createRequest(String name, String policy) {
        ObjectNode request = mapper.createObjectNode().put("TableName", name).put("BillingMode", "PAY_PER_REQUEST");
        request.putArray("AttributeDefinitions").addObject().put("AttributeName", "pk").put("AttributeType", "S");
        request.putArray("KeySchema").addObject().put("AttributeName", "pk").put("KeyType", "HASH");
        if (policy != null) {
            request.put("ResourcePolicy", policy);
        }
        return request;
    }

    private void assertCreateRefused(ObjectNode request, String message) throws Exception {
        assertValidation("CreateTable", request, message);
        assertTrue(tableStore.get(REGION + "::" + request.get("TableName").asString()).isEmpty());
    }

    @Test
    void createTableAttachesItsPolicyWithTheCreationTimeAsItsRevision() throws Exception {
        String sent = pretty(mapper, policyOn(MADE_ARN, "\"" + ACCOUNT + "\"", "[\"dynamodb:GetItem\"]", null));
        ObjectNode request = createRequest(MADE, sent);
        request.putObject("StreamSpecification").put("StreamEnabled", true).put("StreamViewType", "KEYS_ONLY");
        JsonNode table = call("CreateTable", request).get("TableDescription");

        JsonNode attached = call("GetResourcePolicy", request(MADE_ARN, null, null));
        assertEquals(policyOn(MADE_ARN, "\"" + ROOT + "\"", "\"dynamodb:GetItem\"", null), attached.get("Policy").asString());
        String revision = table.get("CreationDateTime").decimalValue().movePointRight(3).toBigInteger().toString();
        assertEquals(revision, attached.get("RevisionId").asString());
        assertEquals(revision, put(MADE_ARN, sent, null));
        assertEquals(attached.get("Policy").asString(),
                tableStore.get(REGION + "::" + MADE).orElseThrow().getResourcePolicy());
        String streamArn = table.get("LatestStreamArn").asString();
        assertFails("GetResourcePolicy", request(streamArn, null, null), "PolicyNotFoundException",
                NOT_FOUND_PREFIX + streamArn);
    }

    @Test
    void createTableRefusesAPolicyAsPutResourcePolicyDoesAndMakesNoTable() throws Exception {
        assertCreateRefused(createRequest(MADE, ""), INVALID_JSON);
        assertCreateRefused(createRequest(MADE, "{"), INVALID_JSON);
        assertCreateRefused(createRequest(MADE, "null"), DOCUMENT + "This text appears not to be a policy");
        assertCreateRefused(createRequest(MADE, "{" + " ".repeat(20480)),
                INVALID + "Maximum policy size of 20480 bytes exceeded");
        assertCreateRefused(createRequest(MADE, policyOn(MADE_ARN, "\"" + ROOT + "\"", "\"dynamodb:GetRecords\"", null)),
                invalidActions("\"dynamodb:GetRecords\""));
        assertCreateRefused(createRequest(MADE, policyOn(MADE_ARN + "/stream/*", "\"" + ROOT + "\"",
                "\"dynamodb:GetItem\"", null)), invalidRelativeId("table/" + MADE + "/stream/*", MADE_ARN + "/stream/*"));
        assertCreateRefused(createRequest(MADE, policyOn("x", "\"" + ROOT + "\"", "\"dynamodb:GetItem\"", null)),
                DOCUMENT + "The following resources are invalid : x");
    }

    @Test
    void createTableChecksItsPolicyAfterItsNameAndBeforeItsOtherMembers() throws Exception {
        ObjectNode shortName = createRequest("a", "{");
        AwsException e = fail("CreateTable", shortName);
        assertTrue(e.getMessage().startsWith("1 validation error detected: Value 'a' at 'tableName'"), e.getMessage());

        assertValidation("CreateTable", createRequest("Users", "{"), INVALID_JSON);
        assertCreateRefused(createRequest(MADE, "{").put("BillingMode", "X"), INVALID_JSON);
        ObjectNode undefinedKey = createRequest(MADE, "{");
        ((ObjectNode) undefinedKey.get("KeySchema").get(0)).put("AttributeName", "zz");
        assertCreateRefused(undefinedKey, INVALID_JSON);
        ObjectNode emptyTagKey = createRequest(MADE, "{");
        emptyTagKey.putArray("Tags").addObject().put("Key", "").put("Value", "v");
        assertCreateRefused(emptyTagKey, INVALID_JSON);
    }
}
