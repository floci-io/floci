package io.floci.aws.services.batch;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.BatchException;
import software.amazon.awssdk.services.batch.model.ClientException;
import software.amazon.awssdk.services.batch.model.CreateSchedulingPolicyRequest;
import software.amazon.awssdk.services.batch.model.FairsharePolicy;
import software.amazon.awssdk.services.batch.model.ListSchedulingPoliciesResponse;
import software.amazon.awssdk.services.batch.model.SchedulingPolicyDetail;
import software.amazon.awssdk.services.batch.model.ShareAttributes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class BatchSchedulingPolicyIntegrationTest {

    private static BatchClient batch;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeEach
    void openClient() {
        if (batch == null) {
            batch = AwsTestClients.create(BatchClient.builder(), "test", Region.US_EAST_1);
        }
    }

    @AfterAll
    static void closeClient() {
        batch.close();
    }

    private String policy(String name, Consumer<CreateSchedulingPolicyRequest.Builder> settings) {
        String arn = batch.createSchedulingPolicy(r -> settings.accept(r.name(name))).arn();
        cleanup.register(() -> batch.deleteSchedulingPolicy(r -> r.arn(arn)));
        return arn;
    }

    @Test
    void createDescribeUpdateListAndDelete() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String plainName = "sp-plain-" + suffix;
        String fairName = "sp-fair-" + suffix;
        String quotaName = "sp-quota-" + suffix;
        String plainArn = policy(plainName, r -> { });
        String fairArn = policy(fairName, r -> r
                .tags(Map.of("team", "a"))
                .fairsharePolicy(FairsharePolicy.builder()
                        .shareDecaySeconds(60).computeReservation(5)
                        .shareDistribution(
                                ShareAttributes.builder().shareIdentifier("A").weightFactor(0.5f).build(),
                                ShareAttributes.builder().shareIdentifier("B*").build())
                        .build()));
        String quotaArn = policy(quotaName, r -> r
                .quotaSharePolicy(q -> q.idleResourceAssignmentStrategy("FIFO")));
        assertTrue(plainArn.endsWith(":scheduling-policy/" + plainName), plainArn);
        List<SchedulingPolicyDetail> details =
                batch.describeSchedulingPolicies(r -> r.arns(plainArn, fairArn, quotaArn)).schedulingPolicies();
        assertEquals(List.of(plainName, fairName, quotaName),
                details.stream().map(SchedulingPolicyDetail::name).toList());
        assertEquals(0, details.get(0).fairsharePolicy().shareDecaySeconds());
        assertEquals(0, details.get(0).fairsharePolicy().shareDistribution().size());
        FairsharePolicy fair = details.get(1).fairsharePolicy();
        assertEquals(60, fair.shareDecaySeconds());
        assertEquals(5, fair.computeReservation());
        assertEquals(0.5f, fair.shareDistribution().get(0).weightFactor());
        assertNull(fair.shareDistribution().get(1).weightFactor());
        assertEquals("a", details.get(1).tags().get("team"));
        assertEquals("FIFO", details.get(2).quotaSharePolicy().idleResourceAssignmentStrategyAsString());
        assertNull(details.get(2).fairsharePolicy());

        List<String> listed = new ArrayList<>();
        String token = null;
        do {
            String pageToken = token;
            ListSchedulingPoliciesResponse page =
                    batch.listSchedulingPolicies(r -> r.maxResults(1).nextToken(pageToken));
            assertEquals(1, page.schedulingPolicies().size());
            listed.add(page.schedulingPolicies().getFirst().arn());
            token = page.nextToken();
        } while (token != null);
        assertTrue(listed.containsAll(List.of(plainArn, fairArn, quotaArn)), listed.toString());
        assertEquals(listed.stream().sorted().toList(), listed);

        batch.updateSchedulingPolicy(r -> r.arn(fairArn)
                .fairsharePolicy(f -> f.shareDecaySeconds(7)));
        FairsharePolicy updated = batch.describeSchedulingPolicies(r -> r.arns(fairArn))
                .schedulingPolicies().getFirst().fairsharePolicy();
        assertEquals(7, updated.shareDecaySeconds());
        assertEquals(0, updated.computeReservation());
        assertEquals(0, updated.shareDistribution().size());
        assertThrows(ClientException.class, () -> batch.updateSchedulingPolicy(r -> r.arn(fairArn)
                .quotaSharePolicy(q -> q.idleResourceAssignmentStrategy("FIFO"))));

        batch.tagResource(r -> r.resourceArn(plainArn).tags(Map.of("k", "v")));
        assertEquals(Map.of("k", "v"), batch.listTagsForResource(r -> r.resourceArn(plainArn)).tags());
        batch.untagResource(r -> r.resourceArn(plainArn).tagKeys("k"));
        assertTrue(batch.listTagsForResource(r -> r.resourceArn(plainArn)).tags().isEmpty());

        assertThrows(ClientException.class, () -> batch.createSchedulingPolicy(r -> r.name(plainName)),
                "an existing name is refused");
        batch.deleteSchedulingPolicy(r -> r.arn(quotaArn));
        assertEquals(0, batch.describeSchedulingPolicies(r -> r.arns(quotaArn)).schedulingPolicies().size());
    }

    @Test
    void aJobQueueKeepsItsSchedulingPolicyInUse() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String ceName = "sp-ce-" + suffix;
        String queueName = "sp-queue-" + suffix;
        String policyArn = policy("sp-used-" + suffix, r -> { });
        String ceArn = batch.createComputeEnvironment(r -> r.computeEnvironmentName(ceName)
                .type("UNMANAGED")).computeEnvironmentArn();
        cleanup.register(() -> {
            batch.updateComputeEnvironment(r -> r.computeEnvironment(ceName).state("DISABLED"));
            batch.deleteComputeEnvironment(r -> r.computeEnvironment(ceName));
        });
        BatchException missing = assertThrows(ClientException.class, () -> batch.createJobQueue(r -> r
                .jobQueueName(queueName).priority(1).schedulingPolicyArn(policyArn + "-missing")
                .computeEnvironmentOrder(o -> o.order(1).computeEnvironment(ceArn))));
        assertTrue(missing.getMessage().contains("not found"), missing.getMessage());

        String queueArn = batch.createJobQueue(r -> r.jobQueueName(queueName).priority(1)
                .schedulingPolicyArn(policyArn)
                .computeEnvironmentOrder(o -> o.order(1).computeEnvironment(ceArn))).jobQueueArn();
        cleanup.register(() -> {
            batch.updateJobQueue(r -> r.jobQueue(queueName).state("DISABLED"));
            batch.deleteJobQueue(r -> r.jobQueue(queueName));
        });
        assertNotNull(queueArn);
        assertEquals(policyArn, batch.describeJobQueues(r -> r.jobQueues(queueName))
                .jobQueues().getFirst().schedulingPolicyArn());
        ClientException inUse = assertThrows(ClientException.class,
                () -> batch.deleteSchedulingPolicy(r -> r.arn(policyArn)));
        assertTrue(inUse.getMessage().contains("Cannot delete, found existing JobQueue relationship"),
                inUse.getMessage());
    }
}
