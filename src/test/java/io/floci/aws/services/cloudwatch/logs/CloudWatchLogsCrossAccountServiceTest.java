package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.logs.model.AccountPolicy;
import io.floci.aws.services.cloudwatch.logs.model.LogDestination;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CloudWatchLogsCrossAccountServiceTest {
    private static final String REGION = "us-east-1";
    private static final String DOCUMENT = "{}";

    private final CloudWatchLogsCrossAccountService service = new CloudWatchLogsCrossAccountService(
            new InMemoryStorage<>(), new InMemoryStorage<>(),
            new RegionResolver(REGION, "000000000000"), JacksonConfig.jsonMapper());

    @Test
    void destinationTagsSurvivePersistentStorageReload(@TempDir Path tempDir) {
        Path file = tempDir.resolve("destinations.json");
        TypeReference<Map<String, LogDestination>> type = new TypeReference<>() {};
        RegionResolver regionResolver = new RegionResolver(REGION, "000000000000");
        PersistentStorage<String, LogDestination> firstStore = new PersistentStorage<>(file, type);
        CloudWatchLogsCrossAccountService first = new CloudWatchLogsCrossAccountService(
                firstStore, new InMemoryStorage<>(), regionResolver, JacksonConfig.jsonMapper());
        LogDestination destination = first.putDestination("persisted-tags",
                "arn:aws:kinesis:us-east-1:000000000000:stream/logs",
                "arn:aws:iam::000000000000:role/logs", Map.of("team", "red"), REGION);
        first.tagDestination(destination.getArn(), Map.of("env", "dev"), REGION);

        PersistentStorage<String, LogDestination> secondStore = new PersistentStorage<>(file, type);
        secondStore.load();
        CloudWatchLogsCrossAccountService second = new CloudWatchLogsCrossAccountService(
                secondStore, new InMemoryStorage<>(), regionResolver, JacksonConfig.jsonMapper());
        assertEquals(Map.of("team", "red", "env", "dev"), second.listDestinationTags(destination.getArn(), REGION));
        second.untagDestination(destination.getArn(), List.of("team"), REGION);

        PersistentStorage<String, LogDestination> thirdStore = new PersistentStorage<>(file, type);
        thirdStore.load();
        CloudWatchLogsCrossAccountService third = new CloudWatchLogsCrossAccountService(
                thirdStore, new InMemoryStorage<>(), regionResolver, JacksonConfig.jsonMapper());
        assertEquals(Map.of("env", "dev"), third.listDestinationTags(destination.getArn(), REGION));
    }

    @Test
    void describeDestinationsKeepsToItsRegionAndPrefix() {
        putDestination("east-b", REGION);
        putDestination("east-a", REGION);
        putDestination("other", REGION);
        putDestination("east-c", "us-west-2");

        assertEquals(List.of("east-a", "east-b"), service.describeDestinations("east-", 50, null, REGION).items()
                .stream().map(LogDestination::getDestinationName).toList());
        assertEquals(List.of("east-a", "east-b", "other"), service.describeDestinations(null, 50, null, REGION).items()
                .stream().map(LogDestination::getDestinationName).toList());
    }

    @Test
    void describeDestinationsRejectsAnInvalidPrefixOrToken() {
        assertEquals("InvalidParameterException", assertThrows(AwsException.class,
                () -> service.describeDestinations("bad:name", 50, null, REGION)).getErrorCode());
        assertEquals("InvalidParameterException", assertThrows(AwsException.class,
                () -> service.describeDestinations(null, 50, "", REGION)).getErrorCode());
        assertEquals("InvalidParameterException", assertThrows(AwsException.class,
                () -> service.describeDestinations(null, 50, "not-a-token", REGION)).getErrorCode());
    }

    @Test
    void deleteDestinationRemovesOnlyThatRegionsDestination() {
        putDestination("shared", REGION);
        putDestination("shared", "us-west-2");

        service.deleteDestination("shared", REGION);

        assertEquals(List.of(), service.describeDestinations(null, 50, null, REGION).items());
        assertEquals(1, service.describeDestinations(null, 50, null, "us-west-2").items().size());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.deleteDestination("shared", REGION)).getErrorCode());
    }

    private void putDestination(String name, String region) {
        service.putDestination(name, "arn:aws:kinesis:" + region + ":000000000000:stream/logs",
                "arn:aws:iam::000000000000:role/logs", Map.of(), region);
    }

    @Test
    void deleteAccountPolicyRemovesOnlyTheNamedPolicyOfItsType() {
        service.putAccountPolicy("doomed", "[{\"parseJSON\":{}}]", "TRANSFORMER_POLICY",
                "LogGroupNamePrefix = 'aws/'", "ALL", REGION);
        service.putAccountPolicy("kept", "[{\"parseJSON\":{}}]", "TRANSFORMER_POLICY",
                "LogGroupNamePrefix = 'app/'", "ALL", REGION);
        service.putAccountPolicy("doomed", DOCUMENT, "DATA_PROTECTION_POLICY", null, "ALL", REGION);

        service.deleteAccountPolicy("doomed", "TRANSFORMER_POLICY", false, REGION);

        assertEquals(List.of("kept"), service.describeAccountPolicies("TRANSFORMER_POLICY", null, REGION).stream()
                .map(AccountPolicy::getPolicyName).toList());
        assertEquals(1, service.describeAccountPolicies("DATA_PROTECTION_POLICY", null, REGION).size());
    }

    @Test
    void deleteAccountPolicyFreesTheTypeQuota() {
        service.putAccountPolicy("first", DOCUMENT, "SUBSCRIPTION_FILTER_POLICY", null, "ALL", REGION);
        service.deleteAccountPolicy("first", "SUBSCRIPTION_FILTER_POLICY", false, REGION);

        service.putAccountPolicy("second", DOCUMENT, "SUBSCRIPTION_FILTER_POLICY", null, "ALL", REGION);

        assertEquals(1, service.describeAccountPolicies("SUBSCRIPTION_FILTER_POLICY", null, REGION).size());
    }

    @Test
    void deleteAccountPolicyOfAMissingPolicyIsNotFound() {
        service.putAccountPolicy("elsewhere", DOCUMENT, "DATA_PROTECTION_POLICY", null, "ALL", "us-west-2");

        AwsException error = assertThrows(AwsException.class,
                () -> service.deleteAccountPolicy("elsewhere", "DATA_PROTECTION_POLICY", false, REGION));

        assertEquals("ResourceNotFoundException", error.getErrorCode());
        assertEquals("Specified resource does not exists!", error.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DATA_PROTECTION_POLICY | Specified resource does not exists!",
            "FIELD_INDEX_POLICY | Specified resource does not exist!",
            "SUBSCRIPTION_FILTER_POLICY | The specified account policy does not exist.",
            "TRANSFORMER_POLICY | The specified account policy does not exist.",
            "METRIC_EXTRACTION_POLICY | The specified account policy does not exist."})
    void deleteAccountPolicyNotFoundMessageFollowsThePolicyType(String policyType, String message) {
        AwsException error = assertThrows(AwsException.class,
                () -> service.deleteAccountPolicy("missing", policyType, false, REGION));

        assertEquals("ResourceNotFoundException", error.getErrorCode());
        assertEquals(message, error.getMessage());
    }

    @Test
    void deleteAccountPolicyRefusesADryRunAndKeepsThePolicy() {
        service.putAccountPolicy("previewed", DOCUMENT, "DATA_PROTECTION_POLICY", null, "ALL", REGION);

        AwsException error = assertThrows(AwsException.class,
                () -> service.deleteAccountPolicy("previewed", "DATA_PROTECTION_POLICY", true, REGION));

        assertEquals("InvalidParameterException", error.getErrorCode());
        assertEquals(1, service.describeAccountPolicies("DATA_PROTECTION_POLICY", null, REGION).size());
    }

    @Test
    void deleteAccountPolicyRejectsAMissingNameOrAnUnknownType() {
        assertEquals("InvalidParameterException", assertThrows(AwsException.class,
                () -> service.deleteAccountPolicy(null, "DATA_PROTECTION_POLICY", false, REGION)).getErrorCode());
        assertEquals("InvalidParameterException", assertThrows(AwsException.class,
                () -> service.deleteAccountPolicy("name", null, false, REGION)).getErrorCode());
        assertEquals("InvalidParameterException", assertThrows(AwsException.class,
                () -> service.deleteAccountPolicy("name", "UNKNOWN_POLICY", false, REGION)).getErrorCode());
    }

    @Test
    void transformerGlobalAndScopedPoliciesCannotCoexist() {
        service.putAccountPolicy("global", "[{\"parseJSON\":{}}]", "TRANSFORMER_POLICY", null, "ALL", REGION);

        AwsException error = assertThrows(AwsException.class,
                () -> service.putAccountPolicy("scoped", "[{\"parseJSON\":{}}]", "TRANSFORMER_POLICY",
                        "LogGroupNamePrefix = 'aws/'", "ALL", REGION));

        assertEquals("LimitExceededException", error.getErrorCode());
    }

    @Test
    void updatingScopedTransformerToGlobalRevalidatesQuota() {
        service.putAccountPolicy("first", "[{\"parseJSON\":{}}]", "TRANSFORMER_POLICY",
                "LogGroupNamePrefix = 'aws/'", "ALL", REGION);
        service.putAccountPolicy("second", "[{\"parseJSON\":{}}]", "TRANSFORMER_POLICY",
                "LogGroupNamePrefix = 'app/'", "ALL", REGION);

        AwsException error = assertThrows(AwsException.class,
                () -> service.putAccountPolicy("first", "[{\"parseJSON\":{}}]", "TRANSFORMER_POLICY",
                        null, "ALL", REGION));

        assertEquals("LimitExceededException", error.getErrorCode());
    }

    @Test
    void metricExtractionRejectsMalformedSelectionCriteria() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.putAccountPolicy("metrics", DOCUMENT, "METRIC_EXTRACTION_POLICY",
                        "not a criterion", "ALL", REGION));

        assertEquals("InvalidParameterException", error.getErrorCode());
    }

    @Test
    void metricExtractionAcceptsDocumentedSelectionCriteria() {
        service.putAccountPolicy("metrics", DOCUMENT, "METRIC_EXTRACTION_POLICY",
                "LogGroupNamePrefix IN [\"/aws/lambda/\",\"/app/\"]", "ALL", REGION);

        assertEquals(1, service.describeAccountPolicies("METRIC_EXTRACTION_POLICY", null, REGION).size());
    }

    @Test
    void fieldIndexRejectsMixedScopeForms() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.putAccountPolicy("mixed-index", DOCUMENT, "FIELD_INDEX_POLICY",
                        "LogGroupNamePrefix = 'aws/' AND DataSourceName = 'amazon_vpc' AND DataSourceType = 'flow'",
                        "ALL", REGION));

        assertEquals("InvalidParameterException", error.getErrorCode());
    }

    @Test
    void fieldIndexRequiresCompleteDataSourcePair() {
        AwsException error = assertThrows(AwsException.class,
                () -> service.putAccountPolicy("partial-index", DOCUMENT, "FIELD_INDEX_POLICY",
                        "DataSourceName = 'amazon_vpc'", "ALL", REGION));

        assertEquals("InvalidParameterException", error.getErrorCode());
    }

    @Test
    void fieldIndexIgnoresReservedFieldNamesInsidePrefixValue() {
        service.putAccountPolicy("prefix-index", DOCUMENT, "FIELD_INDEX_POLICY",
                "LogGroupNamePrefix = \"/DataSourceName/DataSourceType/\"", "ALL", REGION);

        assertEquals(1, service.describeAccountPolicies("FIELD_INDEX_POLICY", null, REGION).size());
    }

    @Test
    void fieldIndexIgnoresReservedFieldNamesInsideDataSourceValues() {
        service.putAccountPolicy("data-source-index", DOCUMENT, "FIELD_INDEX_POLICY",
                "DataSourceName = \"LogGroupNamePrefix\" AND DataSourceType = \"flow\"", "ALL", REGION);

        assertEquals(1, service.describeAccountPolicies("FIELD_INDEX_POLICY", null, REGION).size());
    }

    @Test
    void quotedPrefixStillConflictsWithGlobalFieldIndexPolicy() {
        service.putAccountPolicy("global-index", DOCUMENT, "FIELD_INDEX_POLICY", null, "ALL", REGION);

        AwsException error = assertThrows(AwsException.class,
                () -> service.putAccountPolicy("prefix-index", DOCUMENT, "FIELD_INDEX_POLICY",
                        "LogGroupNamePrefix = \"/DataSourceName/DataSourceType/\"", "ALL", REGION));

        assertEquals("LimitExceededException", error.getErrorCode());
    }

    @Test
    void metricExtractionRejectsMoreThanFiftySelectionValues() {
        StringBuilder criteria = new StringBuilder("LogGroupName IN [");
        for (int i = 0; i < 51; i++) {
            if (i > 0) {
                criteria.append(',');
            }
            criteria.append('"').append("group-").append(i).append('"');
        }
        criteria.append(']');

        AwsException error = assertThrows(AwsException.class,
                () -> service.putAccountPolicy("metrics", DOCUMENT, "METRIC_EXTRACTION_POLICY",
                        criteria.toString(), "ALL", REGION));

        assertEquals("InvalidParameterException", error.getErrorCode());
    }
}
