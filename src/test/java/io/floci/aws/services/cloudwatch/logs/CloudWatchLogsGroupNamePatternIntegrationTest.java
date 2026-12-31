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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * DescribeLogGroups with {@code logGroupNamePattern}: a case-sensitive substring match on the name, answered with
 * only each group's {@code arn}, {@code creationTime} and {@code logGroupName}, and never combined with a prefix.
 */
@QuarkusTest
class CloudWatchLogsGroupNamePatternIntegrationTest {

    private CloudWatchLogsClient client;
    private String pattern;
    private final List<String> groups = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = AwsTestClients.create(CloudWatchLogsClient.builder(), "test", Region.US_EAST_1);
        String id = UUID.randomUUID().toString().replace("-", "");
        pattern = "Orders" + id;
        for (String name : List.of(pattern, "/app/" + pattern, "Group" + pattern + "Archive",
                "orders" + id, "/app/Payments" + id)) {
            client.createLogGroup(request -> request.logGroupName(name));
            groups.add(name);
        }
        client.putRetentionPolicy(request -> request.logGroupName("/app/" + pattern).retentionInDays(7));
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
    void patternMatchesACaseSensitiveSubstringOfTheName() {
        List<String> names = client.describeLogGroups(request -> request.logGroupNamePattern(pattern)).logGroups()
                .stream().map(LogGroup::logGroupName).toList();

        assertEquals(List.of("/app/" + pattern, "Group" + pattern + "Archive", pattern), names);
    }

    @Test
    void patternAnswersOnlyTheArnCreationTimeAndName() {
        LogGroup group = client.describeLogGroups(request -> request.logGroupNamePattern("Group" + pattern))
                .logGroups().getFirst();
        LogGroup retained = client.describeLogGroups(request -> request.logGroupNamePattern("/app/" + pattern))
                .logGroups().getFirst();

        assertEquals("Group" + pattern + "Archive", group.logGroupName());
        assertNotNull(group.arn());
        assertNotNull(group.creationTime());
        assertNull(group.logGroupClass());
        assertNull(group.logGroupArn());
        assertNull(group.storedBytes());
        assertNull(group.metricFilterCount());
        assertNull(group.deletionProtectionEnabled());
        assertNull(retained.retentionInDays());
        assertEquals(7, client.describeLogGroups(request -> request.logGroupNamePrefix("/app/" + pattern))
                .logGroups().getFirst().retentionInDays());
    }

    @Test
    void patternPagesWithLimitAndNextToken() {
        DescribeLogGroupsResponse first = client.describeLogGroups(request -> request.logGroupNamePattern(pattern)
                .limit(2));
        DescribeLogGroupsResponse second = client.describeLogGroups(request -> request.logGroupNamePattern(pattern)
                .limit(2).nextToken(first.nextToken()));

        assertEquals(List.of("/app/" + pattern, "Group" + pattern + "Archive"),
                first.logGroups().stream().map(LogGroup::logGroupName).toList());
        assertEquals(List.of(pattern), second.logGroups().stream().map(LogGroup::logGroupName).toList());
        assertNull(second.nextToken());
        assertThrows(InvalidParameterException.class, () -> client.describeLogGroups(request -> request
                .logGroupNamePattern("Group" + pattern).limit(2).nextToken(first.nextToken())));
    }

    @Test
    void patternOutsideTheModelConstraintsIsRefused() {
        assertThrows(InvalidParameterException.class,
                () -> client.describeLogGroups(request -> request.logGroupNamePattern("Orders*")));
        assertThrows(InvalidParameterException.class,
                () -> client.describeLogGroups(request -> request.logGroupNamePattern("a".repeat(513))));
    }

    @Test
    void patternAndPrefixAreMutuallyExclusive() {
        assertThrows(InvalidParameterException.class, () -> client.describeLogGroups(request -> request
                .logGroupNamePrefix("/app/").logGroupNamePattern(pattern)));
    }
}
