package io.floci.aws.services.ec2;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CreateFlowLogsRequest;
import software.amazon.awssdk.services.ec2.model.DescribeFlowLogsResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.FlowLog;
import software.amazon.awssdk.services.ec2.model.FlowLogsResourceType;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.TrafficType;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * DescribeFlowLogs dropped its filters and MaxResults, so a lookup by resource returned every flow log of the
 * region and the caller read another resource's.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Ec2FlowLogFiltersIntegrationTest {

    /** A region of its own: no other test's flow logs are counted. */
    private static final Region REGION = Region.EU_NORTH_1;
    private static final String ROLE = "arn:aws:iam::000000000000:role/flow-logs";

    @TestHTTPResource
    URI endpoint;

    private Ec2Client client;
    private String vpcId;
    private String subnetId;
    private String vpcFlowLog;
    private String subnetFlowLog;
    private String s3FlowLog;

    @BeforeAll
    void createFlowLogs() {
        client = Ec2Client.builder()
                .endpointOverride(endpoint)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).build();
        vpcId = client.createVpc(r -> r.cidrBlock("10.23.0.0/16")).vpc().vpcId();
        subnetId = client.createSubnet(r -> r.vpcId(vpcId).cidrBlock("10.23.1.0/24")).subnet().subnetId();
        vpcFlowLog = create(CreateFlowLogsRequest.builder()
                .resourceIds(vpcId).resourceType(FlowLogsResourceType.VPC).trafficType(TrafficType.ALL)
                .logGroupName("filters-vpc").deliverLogsPermissionArn(ROLE), "network");
        subnetFlowLog = create(CreateFlowLogsRequest.builder()
                .resourceIds(subnetId).resourceType(FlowLogsResourceType.SUBNET).trafficType(TrafficType.REJECT)
                .logGroupName("filters-subnet").deliverLogsPermissionArn(ROLE), "app");
        s3FlowLog = client.createFlowLogs(r -> r
                .resourceIds(vpcId).resourceType(FlowLogsResourceType.VPC).trafficType(TrafficType.ACCEPT)
                .logDestinationType("s3").logDestination("arn:aws:s3:::flow-logs-filters")).flowLogIds().getFirst();
    }

    @AfterAll
    void deleteFlowLogs() {
        try (Ec2Client ec2 = client) {
            ec2.deleteFlowLogs(r -> r.flowLogIds(vpcFlowLog, subnetFlowLog, s3FlowLog));
            ec2.deleteSubnet(r -> r.subnetId(subnetId));
            ec2.deleteVpc(r -> r.vpcId(vpcId));
        }
    }

    @Test
    void eachFilterSelectsOnlyWhatItNames() {
        assertEquals(Set.of(subnetFlowLog), describe(filter("resource-id", subnetId)));
        assertEquals(Set.of(vpcFlowLog, s3FlowLog), describe(filter("resource-id", vpcId)));
        assertEquals(Set.of(subnetFlowLog), describe(filter("traffic-type", "REJECT")));
        assertEquals(Set.of(s3FlowLog), describe(filter("log-destination-type", "s3")));
        assertEquals(Set.of(vpcFlowLog), describe(filter("log-group-name", "filters-vpc")));
        assertEquals(Set.of(vpcFlowLog), describe(filter("flow-log-id", vpcFlowLog)));
        assertEquals(Set.of(vpcFlowLog, subnetFlowLog, s3FlowLog), describe(filter("deliver-log-status", "SUCCESS")));
        assertEquals(Set.of(), describe(filter("deliver-log-status", "FAILED")));
        assertEquals(Set.of(subnetFlowLog), describe(filter("tag:team", "app")));
        assertEquals(Set.of(vpcFlowLog, subnetFlowLog), describe(filter("tag-key", "team")));
    }

    @Test
    void theValuesOfAFilterAreAlternativesAndFiltersNarrowEachOther() {
        assertEquals(Set.of(vpcFlowLog, subnetFlowLog), describe(filter("traffic-type", "ALL", "REJECT")));
        assertEquals(Set.of(s3FlowLog), describe(filter("resource-id", vpcId), filter("traffic-type", "ACCEPT")));
        assertEquals(Set.of(), describe(filter("resource-id", subnetId), filter("traffic-type", "ACCEPT")));
        assertEquals(Set.of(vpcFlowLog, subnetFlowLog), describe(filter("log-group-name", "filters-*")));
    }

    @Test
    void aFilterNarrowsTheIdsOfTheRequest() {
        List<FlowLog> found = client.describeFlowLogs(r -> r.flowLogIds(vpcFlowLog, subnetFlowLog)
                .filter(filter("resource-id", vpcId))).flowLogs();
        assertEquals(List.of(vpcFlowLog), found.stream().map(FlowLog::flowLogId).toList());
    }

    @Test
    void anUnknownFilterIsRefused() {
        Ec2Exception refused = assertThrows(Ec2Exception.class, () -> describe(filter("vpc-id", vpcId)));
        assertEquals("InvalidParameterValue", refused.awsErrorDetails().errorCode());
    }

    @Test
    void maxResultsPagesThroughTheFlowLogsThatMatch() {
        List<String> seen = new ArrayList<>();
        DescribeFlowLogsResponse first = client.describeFlowLogs(r -> r.maxResults(1)
                .filter(filter("resource-id", vpcId)));
        assertEquals(1, first.flowLogs().size());
        assertNotNull(first.nextToken());
        seen.add(first.flowLogs().getFirst().flowLogId());
        DescribeFlowLogsResponse last = client.describeFlowLogs(r -> r.maxResults(1).nextToken(first.nextToken())
                .filter(filter("resource-id", vpcId)));
        assertEquals(1, last.flowLogs().size());
        assertNull(last.nextToken());
        seen.add(last.flowLogs().getFirst().flowLogId());
        assertEquals(Set.of(vpcFlowLog, s3FlowLog), Set.copyOf(seen));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1001})
    void aPageSizeOutOfRangeIsRefused(int maxResults) {
        Ec2Exception refused = assertThrows(Ec2Exception.class,
                () -> client.describeFlowLogs(r -> r.maxResults(maxResults)));
        assertEquals("InvalidParameterValue", refused.awsErrorDetails().errorCode());
    }

    @Test
    void aTokenOfAnotherListingIsRefused() {
        String token = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("ec2-volume-status:vol-0123456789abcdef0".getBytes(StandardCharsets.UTF_8));
        Ec2Exception refused = assertThrows(Ec2Exception.class,
                () -> client.describeFlowLogs(r -> r.maxResults(1).nextToken(token)));
        assertEquals("InvalidParameterValue", refused.awsErrorDetails().errorCode());
    }

    private String create(CreateFlowLogsRequest.Builder request, String team) {
        return client.createFlowLogs(request.tagSpecifications(t -> t.resourceType(ResourceType.VPC_FLOW_LOG)
                .tags(tag -> tag.key("team").value(team))).build()).flowLogIds().getFirst();
    }

    private Set<String> describe(Filter... filters) {
        return client.describeFlowLogs(r -> r.filter(Arrays.asList(filters))).flowLogs().stream()
                .map(FlowLog::flowLogId).collect(Collectors.toSet());
    }

    private static Filter filter(String name, String... values) {
        return Filter.builder().name(name).values(values).build();
    }
}
