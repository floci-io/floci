package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.DescribeLogGroupsResponse;
import software.amazon.awssdk.services.cloudwatchlogs.model.InvalidParameterException;
import software.amazon.awssdk.services.cloudwatchlogs.model.LogGroup;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** DescribeLogGroups with {@code logGroupIdentifiers}: only the named groups, given by name or by ARN. */
@QuarkusTest
class CloudWatchLogsGroupIdentifiersIntegrationTest {

    private CloudWatchLogsClient client;
    private String alpha;
    private String beta;
    private String gamma;
    private final List<String> groups = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = AwsTestClients.create(CloudWatchLogsClient.builder(), "test", Region.US_EAST_1);
        String id = UUID.randomUUID().toString().replace("-", "");
        alpha = "/ids/" + id + "/alpha";
        beta = "/ids/" + id + "/beta";
        gamma = "/ids/" + id + "/gamma";
        for (String name : List.of(alpha, beta, gamma)) {
            client.createLogGroup(request -> request.logGroupName(name));
            groups.add(name);
        }
    }

    @AfterEach
    void tearDown() {
        try (CloudWatchLogsClient ignored = client) {
            for (String group : groups) {
                client.deleteLogGroup(request -> request.logGroupName(group));
            }
        }
    }

    @Test
    void namesKeepOnlyTheNamedGroups() {
        List<String> names = client.describeLogGroups(request -> request.logGroupIdentifiers(gamma, alpha)).logGroups()
                .stream().map(LogGroup::logGroupName).toList();

        assertEquals(List.of(alpha, gamma), names);
    }

    @Test
    void arnsKeepOnlyTheNamedGroups() {
        String arn = client.describeLogGroups(request -> request.logGroupNamePrefix(beta)).logGroups().getFirst()
                .logGroupArn();

        List<String> names = client.describeLogGroups(request -> request.logGroupIdentifiers(arn)).logGroups()
                .stream().map(LogGroup::logGroupName).toList();

        assertEquals(List.of(beta), names);
    }

    @Test
    void anArnOfAnotherAccountOrRegionMatchesNoLocalGroup() {
        assertEquals(List.of(), client.describeLogGroups(request -> request.logGroupIdentifiers(
                "arn:aws:logs:us-east-1:111111111111:log-group:" + alpha,
                "arn:aws:logs:eu-west-1:000000000000:log-group:" + beta)).logGroups());
    }

    @Test
    void anIdentifierNamingNoGroupMatchesNothing() {
        assertEquals(List.of(), client.describeLogGroups(request -> request.logGroupIdentifiers(alpha + "/missing"))
                .logGroups());
    }

    @Test
    void identifiersPageWithLimitAndNextToken() {
        DescribeLogGroupsResponse first = client.describeLogGroups(request -> request
                .logGroupIdentifiers(alpha, beta, gamma).limit(2));
        DescribeLogGroupsResponse second = client.describeLogGroups(request -> request
                .logGroupIdentifiers(alpha, beta, gamma).limit(2).nextToken(first.nextToken()));

        assertEquals(List.of(alpha, beta), first.logGroups().stream().map(LogGroup::logGroupName).toList());
        assertEquals(List.of(gamma), second.logGroups().stream().map(LogGroup::logGroupName).toList());
        assertNull(second.nextToken());
        assertThrows(InvalidParameterException.class, () -> client.describeLogGroups(request -> request
                .logGroupIdentifiers(alpha, beta).limit(2).nextToken(first.nextToken())));
    }
}
