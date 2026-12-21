package io.floci.aws.services.ssm;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.DescribeInstanceInformationRequest;
import software.amazon.awssdk.services.ssm.model.DescribeInstanceInformationResponse;
import software.amazon.awssdk.services.ssm.model.InstanceInformation;
import software.amazon.awssdk.services.ssm.model.InstanceInformationFilter;
import software.amazon.awssdk.services.ssm.model.InstanceInformationFilterKey;
import software.amazon.awssdk.services.ssm.model.InstanceInformationStringFilter;
import software.amazon.awssdk.services.ssm.model.SsmException;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class SsmDescribeInstanceInformationIntegrationTest {

    private static final String SSM_CT = "application/x-amz-json-1.1";
    private static final String ACCOUNT = "000000000000";

    @BeforeAll
    static void setup() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static void register(String instanceId, String platformType) {
        given()
            .header("X-Amz-Target", "AmazonSSM.UpdateInstanceInformation")
            .contentType(SSM_CT)
            .body("""
                {"InstanceId": "%s", "AgentName": "amazon-ssm-agent", "AgentVersion": "3.2.2172.0",
                 "PlatformType": "%s", "PlatformName": "test", "PlatformVersion": "1", "IPAddress": "10.0.0.1",
                 "Hostname": "host", "AgentStatus": "Active"}
                """.formatted(instanceId, platformType))
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static InstanceInformationStringFilter filter(String key, String... values) {
        return InstanceInformationStringFilter.builder().key(key).values(values).build();
    }

    private static List<String> ids(DescribeInstanceInformationResponse response) {
        return response.instanceInformationList().stream().map(InstanceInformation::instanceId).toList();
    }

    private static String instanceId(char prefix, String tag) {
        return "i-" + prefix + tag;
    }

    private static void assertRefused(SsmClient ssm, String code, String messagePart,
                                      Consumer<DescribeInstanceInformationRequest.Builder> request) {
        SsmException refused = assertThrows(SsmException.class, () -> ssm.describeInstanceInformation(request));
        assertEquals(code, refused.awsErrorDetails().errorCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(messagePart),
                refused.awsErrorDetails().errorMessage());
    }

    @Test
    void filtersSelectNodesAndTheLegacyFilterListMeansTheSame() {
        String tag = UUID.randomUUID().toString().substring(0, 7);
        String linux = instanceId('l', tag);
        String windows = instanceId('w', tag);
        register(linux, "Linux");
        register(windows, "Windows");
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            assertEquals(List.of(linux, windows), ids(ssm.describeInstanceInformation(r -> r
                    .filters(filter("InstanceIds", windows, linux)))));
            assertEquals(List.of(windows), ids(ssm.describeInstanceInformation(r -> r
                    .filters(filter("InstanceIds", linux, windows), filter("PlatformTypes", "Windows")))));
            assertEquals(List.of(linux), ids(ssm.describeInstanceInformation(r -> r
                    .instanceInformationFilterList(
                            InstanceInformationFilter.builder().key(InstanceInformationFilterKey.INSTANCE_IDS)
                                    .valueSet(linux, windows).build(),
                            InstanceInformationFilter.builder().key(InstanceInformationFilterKey.PLATFORM_TYPES)
                                    .valueSet("Linux").build()))));
            assertEquals(List.of(), ids(ssm.describeInstanceInformation(r -> r
                    .filters(filter("InstanceIds", linux), filter("PingStatus", "ConnectionLost")))));
        }
    }

    @Test
    void aKeyFlociKeepsNoValueForSelectsNothingAndAnUnknownKeyIsAValidationError() {
        String node = instanceId('k', UUID.randomUUID().toString().substring(0, 7));
        register(node, "Linux");
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            for (String key : List.of("IamRole", "ActivationIds", "AssociationStatus", "SourceIds", "SourceTypes",
                    "tag-key", "tag:Team")) {
                String value = switch (key) {
                    case "ActivationIds" -> "123e4567-e89b-12d3-a456-426614174000";
                    case "AssociationStatus" -> "Success";
                    default -> "x";
                };
                assertEquals(List.of(), ids(ssm.describeInstanceInformation(r -> r.filters(filter(key, value)))), key);
            }
            assertRefused(ssm, "ValidationException", "NotARealKey filter Key is invalid.",
                    r -> r.filters(filter("NotARealKey", "x")));
            assertRefused(ssm, "ValidationException", " filter Key is invalid.",
                    r -> r.filters(filter("", "x")));
            assertRefused(ssm, "ValidationException", " filter Key is invalid.",
                    r -> r.instanceInformationFilterList(InstanceInformationFilter.builder()
                            .key(InstanceInformationFilterKey.fromValue("")).valueSet("x").build()));
        }
    }

    @Test
    void filterShapesAreNotMixedAndATagFilterStandsAlone() {
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            assertRefused(ssm, "ValidationException", "Cannot use both legacy and new filter simultaneously.",
                    r -> r.filters(filter("PingStatus", "Online")).instanceInformationFilterList(
                            InstanceInformationFilter.builder().key(InstanceInformationFilterKey.PING_STATUS)
                                    .valueSet("Online").build()));
            assertRefused(ssm, "ValidationException", "Cannot mix tag or inventory filter with any other filter.",
                    r -> r.filters(filter("tag:Team", "x"), filter("PingStatus", "Online")));
        }
    }

    @Test
    void aPlatformOutsideTheEnumAndAMalformedInstanceIdAreRefused() {
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            assertRefused(ssm, "InvalidInstanceInformationFilterValue",
                    "PlatformTypes filter is invalid, valid values are Windows, Linux, MacOS",
                    r -> r.filters(filter("PlatformTypes", "Plan9")));
            assertRefused(ssm, "InvalidInstanceId", "Value at 'instanceId' failed to satisfy constraint",
                    r -> r.filters(filter("InstanceIds", "i-short")));
        }
    }

    @Test
    void aMissingKeyOrValuesAndADuplicateKeyAreValidationErrors() {
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            assertRefused(ssm, "ValidationException",
                    "Value at 'filters.1.member.key' failed to satisfy constraint: Member must not be null",
                    r -> r.filters(InstanceInformationStringFilter.builder().values("x").build()));
            assertRefused(ssm, "ValidationException",
                    "Value at 'filters.1.member.values' failed to satisfy constraint: Member must not be null",
                    r -> r.filters(InstanceInformationStringFilter.builder().key("PingStatus").build()));
            assertRefused(ssm, "ValidationException", "Cannot specify duplicate filter PingStatus",
                    r -> r.filters(filter("PingStatus", "Online"), filter("PingStatus", "ConnectionLost")));
        }
    }

    @Test
    void valuesAreCountedAndClosedSetsAndSingleValuedKeysAreEnforced() {
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            assertRefused(ssm, "ValidationException",
                    "Value at 'filters.1.member.values' failed to satisfy constraint: "
                            + "Member must have length greater than or equal to 1",
                    r -> r.filters(InstanceInformationStringFilter.builder().key("PingStatus")
                            .values(List.of()).build()));
            assertRefused(ssm, "ValidationException",
                    "Value at 'filters.1.member.values' failed to satisfy constraint: "
                            + "Member must have length less than or equal to 100",
                    r -> r.filters(InstanceInformationStringFilter.builder().key("AgentVersion")
                            .values(IntStream.range(0, 101).mapToObj(i -> "v" + i).toList()).build()));
            assertRefused(ssm, "InvalidInstanceInformationFilterValue",
                    "PingStatus filter is invalid, valid values are Online, ConnectionLost, Inactive",
                    r -> r.filters(filter("PingStatus", "online")));
            assertRefused(ssm, "InvalidInstanceInformationFilterValue",
                    "ResourceType filter is invalid, valid values are EC2Instance, ManagedInstance",
                    r -> r.filters(filter("ResourceType", "Lambda")));
            assertRefused(ssm, "InvalidInstanceInformationFilterValue",
                    "AssociationStatus filter is invalid, valid values are Pending, Success, Failed",
                    r -> r.filters(filter("AssociationStatus", "Done")));
            assertRefused(ssm, "InvalidInstanceInformationFilterValue",
                    "AgentVersion filter may contain only one value.",
                    r -> r.filters(filter("AgentVersion", "3.2.2172.0", "3.2.2173.0")));
        }
    }

    @Test
    void anActivationIdThatIsNotAUuidIsRefused() {
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            assertRefused(ssm, "InvalidActivationId", "Invalid Activation Ids not-an-activation",
                    r -> r.filters(filter("ActivationIds", "not-an-activation")));
            assertEquals(List.of(), ids(ssm.describeInstanceInformation(r -> r.filters(
                    filter("ActivationIds", "123e4567-e89b-12d3-a456-426614174000")))));
        }
    }

    @Test
    void maxResultsRunsFromFiveToFifty() {
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            assertRefused(ssm, "ValidationException",
                    "Value at 'maxResults' failed to satisfy constraint: Member must have value greater than or equal to 5",
                    r -> r.maxResults(4));
            assertRefused(ssm, "ValidationException",
                    "Value at 'maxResults' failed to satisfy constraint: Member must have value less than or equal to 50",
                    r -> r.maxResults(51));
        }
    }

    @Test
    void resultsPageWithMaxResultsAndANextTokenBoundToTheSelection() {
        String tag = UUID.randomUUID().toString().substring(0, 7);
        List<String> nodes = List.of(instanceId('a', tag), instanceId('b', tag), instanceId('c', tag),
                instanceId('d', tag), instanceId('e', tag), instanceId('f', tag));
        nodes.forEach(id -> register(id, "Linux"));
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            InstanceInformationStringFilter selection = filter("InstanceIds", nodes.toArray(new String[0]));
            DescribeInstanceInformationResponse first = ssm.describeInstanceInformation(
                    r -> r.filters(selection).maxResults(5));
            assertEquals(nodes.subList(0, 5), ids(first));
            assertNotNull(first.nextToken());

            DescribeInstanceInformationResponse second = ssm.describeInstanceInformation(
                    r -> r.filters(selection).maxResults(5).nextToken(first.nextToken()));
            assertEquals(nodes.subList(5, 6), ids(second));
            assertNull(second.nextToken());

            SsmException foreign = assertThrows(SsmException.class, () -> ssm.describeInstanceInformation(
                    r -> r.filters(filter("InstanceIds", nodes.get(0))).maxResults(5)
                            .nextToken(first.nextToken())));
            assertEquals("InvalidNextToken", foreign.awsErrorDetails().errorCode());
        }
    }
}
