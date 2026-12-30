package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.backend.NativeDynamoDbBackend;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.iam.CreatedServiceLinkedRoles;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** Answers of DynamoDB in us-east-1. */
class DynamoDbTableCallMembersTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String STREAM_ARN = "arn:aws:kinesis:us-east-1:000000000000:stream/Missing";
    private static final String TABLE_ARN = "arn:aws:dynamodb:us-east-1:000000000000:table/";
    private static final String CONSTRAINT = "' at 'tableName' failed to satisfy constraint: ";
    private static final String TOO_SHORT = "Member must have length greater than or equal to 3";
    private static final String TOO_LONG = "Member must have length less than or equal to ";
    private static final String PATTERN = "Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+";
    /** Every table call that takes other members finds a bad one here. */
    private static final String BAD_MEMBERS = """
            "BillingMode": "X", "Limit": 0, "MaxResults": 1000, "IndexName": "a!", "ContributorInsightsAction": "X",
            "StreamArn": "x", "ReplicaUpdates": []""";

    private final InMemoryStorage<String, TableDefinition> tables = new InMemoryStorage<>();
    private final RegionResolver regions = new RegionResolver("us-east-1", "000000000000");
    private final DynamoDbStreamService streams = new DynamoDbStreamService(MAPPER, tables);
    private final DynamoDbService service = new DynamoDbService(tables, regions);
    private final DynamoDbJsonHandler handler = new DynamoDbJsonHandler(new NativeDynamoDbBackend(
            new NativeDynamoDbJsonHandler(service, streams, null, MAPPER), null, null, service, streams, null, MAPPER),
            regions, mock(CreatedServiceLinkedRoles.class), mock(DynamoDbCallerAccess.class));

    @ParameterizedTest
    @ValueSource(strings = {"CreateTable", "DescribeTable", "DeleteTable", "UpdateTable", "DescribeTimeToLive",
            "UpdateTimeToLive", "DescribeContinuousBackups", "UpdateContinuousBackups", "CreateBackup", "ListBackups",
            "DescribeContributorInsights", "UpdateContributorInsights", "ListContributorInsights",
            "DescribeKinesisStreamingDestination", "EnableKinesisStreamingDestination",
            "DisableKinesisStreamingDestination", "UpdateKinesisStreamingDestination",
            "DescribeTableReplicaAutoScaling", "UpdateTableReplicaAutoScaling"})
    void aTableCallRefusesABadTableNameFirst(String operation) {
        Map<String, String> refusals = new LinkedHashMap<>();
        for (String name : new String[] {"", "a!"}) {
            refusals.put(name, "2 validation errors detected: Value '" + name + CONSTRAINT + TOO_SHORT
                    + "; Value '" + name + CONSTRAINT + PATTERN);
        }
        refusals.put("ab", one("ab", TOO_SHORT));
        refusals.put("a!bc", one("a!bc", PATTERN));
        refusals.put("a".repeat(256), one("a".repeat(256), TOO_LONG + 255));
        // An emoji counts twice.
        String emoji = "😀".repeat(512);
        refusals.put(emoji, "2 validation errors detected: Value '" + emoji + CONSTRAINT + TOO_LONG + 255
                + "; Value '" + emoji + CONSTRAINT + PATTERN);
        for (String input : new String[] {"!".repeat(1025), "😀".repeat(513), TABLE_ARN + "a".repeat(1000)}) {
            refusals.put(input, one(input, TOO_LONG + 1024));
        }
        refusals.put(TABLE_ARN + "a!",
                one(TABLE_ARN + "a!", "Table name of ARN must have length greater than or equal to 3"));

        refusals.forEach((name, message) ->
                assertRefused(operation, "{\"TableName\":\"" + name + "\"," + BAD_MEMBERS + "}", message));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            DescribeTable                       | 1 validation error detected: Value null at 'tableName' failed to satisfy constraint: Member must not be null
            DeleteTable                         | 1 validation error detected: Value null at 'tableName' failed to satisfy constraint: Member must not be null
            UpdateTable                         | 1 validation error detected: Value null at 'tableName' failed to satisfy constraint: Member must not be null
            UpdateTimeToLive                    | The parameter 'TableName' is required but was not present in the request
            UpdateContinuousBackups             | The parameter 'TableName' is required but was not present in the request
            CreateBackup                        | The parameter 'TableName' is required but was not present in the request
            DescribeContributorInsights         | The parameter 'TableName' is required but was not present in the request
            UpdateContributorInsights           | The parameter 'TableName' is required but was not present in the request
            DescribeTableReplicaAutoScaling     | The parameter 'TableName' is required but was not present in the request
            UpdateTableReplicaAutoScaling       | The parameter 'TableName' is required but was not present in the request
            DescribeKinesisStreamingDestination | The parameter 'TableName' is required but was not present in the request
            EnableKinesisStreamingDestination   | The parameter 'TableName' is required but was not present in the request
            DisableKinesisStreamingDestination  | The parameter 'TableName' is required but was not present in the request
            UpdateKinesisStreamingDestination   | The parameter 'TableName' is required but was not present in the request
            """)
    void aTableCallNeedsATableName(String operation, String message) {
        assertRefused(operation, "{" + BAD_MEMBERS + "}", message);
        assertRefused(operation, "{\"TableName\":null," + BAD_MEMBERS + "}", message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {}                                     | 1 validation error detected: Value null at 'streamArn' failed to satisfy constraint: Member must not be null
            {"StreamArn":null}                     | 1 validation error detected: Value null at 'streamArn' failed to satisfy constraint: Member must not be null
            {"StreamArn":""}                       | 1 validation error detected: Value '' at 'streamArn' failed to satisfy constraint: Member must have length greater than or equal to 37
            {"StreamArn":"ARN","CONFIG":{"P":"X"}} | 1 validation error detected: Value 'X' at 'config.approximateCreationDateTimePrecision' failed to satisfy constraint: Member must satisfy enum value set: [MILLISECOND, MICROSECOND]
            {"CONFIG":{"P":"X"}}                   | 2 validation errors detected: Value null at 'streamArn' failed to satisfy constraint: Member must not be null; Value 'X' at 'config.approximateCreationDateTimePrecision' failed to satisfy constraint: Member must satisfy enum value set: [MILLISECOND, MICROSECOND]
            {"StreamArn":"ARN"}                    | Requested resource not found: Table: Missing not found
            """)
    void aKinesisDestinationCallChecksItsMembersBeforeTheTable(String members, String message) {
        for (String operation : new String[] {"Enable", "Disable", "Update"}) {
            String configuration = ("Update".equals(operation) ? "Update" : "Enable") + "KinesisStreamingConfiguration";
            ObjectNode request = (ObjectNode) MAPPER.readTree(members.replace("\"ARN\"", "\"" + STREAM_ARN + "\"")
                    .replace("CONFIG", configuration).replace("\"P\"", "\"ApproximateCreationDateTimePrecision\""));
            request.put("TableName", "Missing");
            assertRefused(operation + "KinesisStreamingDestination", request.toString(),
                    message.replace("'config.", "'" + configuration.replaceFirst("^U", "u").replaceFirst("^E", "e") + "."));
        }
    }

    private static String one(String name, String constraint) {
        return "1 validation error detected: Value '" + name + CONSTRAINT + constraint;
    }

    private void assertRefused(String operation, String body, String message) {
        AwsException refused = assertThrows(AwsException.class,
                () -> handler.handle(operation, MAPPER.readTree(body), "us-east-1"), operation + " " + body);
        assertEquals(message, refused.getMessage(), operation);
    }
}
