package io.floci.aws.services.ssm;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.DescribeInstanceInformationResponse;
import software.amazon.awssdk.services.ssm.model.InstanceInformation;
import software.amazon.awssdk.services.ssm.model.InstanceInformationFilter;
import software.amazon.awssdk.services.ssm.model.InstanceInformationFilterKey;
import software.amazon.awssdk.services.ssm.model.InstanceInformationStringFilter;
import software.amazon.awssdk.services.ssm.model.SsmException;

import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

    @Test
    void filtersSelectNodesAndTheLegacyFilterListMeansTheSame() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        String linux = "i-lin" + tag;
        String windows = "i-win" + tag;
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
    void anUnsupportedFilterKeyIsRefusedInsteadOfMatchingEveryNode() {
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            SsmException refused = assertThrows(SsmException.class, () -> ssm.describeInstanceInformation(
                    r -> r.filters(filter("IamRole", "role"))));
            assertEquals("InvalidFilterKey", refused.awsErrorDetails().errorCode());
        }
    }

    @Test
    void anEmptyFilterKeyIsRefusedAsInvalidInBothSpellings() {
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            SsmException current = assertThrows(SsmException.class, () -> ssm.describeInstanceInformation(
                    r -> r.filters(InstanceInformationStringFilter.builder().key("").values("x").build())));
            assertEquals("InvalidFilterKey", current.awsErrorDetails().errorCode());
            SsmException legacy = assertThrows(SsmException.class, () -> ssm.describeInstanceInformation(
                    r -> r.instanceInformationFilterList(InstanceInformationFilter.builder()
                            .key(InstanceInformationFilterKey.fromValue("")).valueSet("x").build())));
            assertEquals("InvalidFilterKey", legacy.awsErrorDetails().errorCode());
        }
    }

    @Test
    void resultsPageWithMaxResultsAndANextTokenBoundToTheSelection() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        List<String> nodes = List.of("i-a" + tag, "i-b" + tag, "i-c" + tag);
        nodes.forEach(id -> register(id, "Linux"));
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            InstanceInformationStringFilter selection = filter("InstanceIds", nodes.toArray(new String[0]));
            DescribeInstanceInformationResponse first = ssm.describeInstanceInformation(
                    r -> r.filters(selection).maxResults(2));
            assertEquals(nodes.subList(0, 2), ids(first));
            assertNotNull(first.nextToken());

            DescribeInstanceInformationResponse second = ssm.describeInstanceInformation(
                    r -> r.filters(selection).maxResults(2).nextToken(first.nextToken()));
            assertEquals(nodes.subList(2, 3), ids(second));
            assertNull(second.nextToken());

            SsmException foreign = assertThrows(SsmException.class, () -> ssm.describeInstanceInformation(
                    r -> r.filters(filter("InstanceIds", nodes.get(0))).maxResults(2).nextToken(first.nextToken())));
            assertEquals("InvalidNextToken", foreign.awsErrorDetails().errorCode());
        }
    }
}
