package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EventRuleQueue;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sagemaker.SageMakerClient;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@QuarkusTest
class SageMakerEventBridgeIntegrationTest {
    private static final String ACCOUNT = "111122223333";
    private static final Region REGION = Region.US_WEST_2;
    private static final String FAILURE = "container could not be created";

    @InjectMock
    ContainerBuilder containerBuilder;

    @InjectMock
    ContainerLifecycleManager containers;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void failContainerCreation() {
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        ContainerSpec spec = new ContainerSpec("busybox:stable");
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(spec);
        when(containers.create(spec)).thenThrow(new IllegalStateException(FAILURE));
    }

    @Test
    void trainingEventsReachOnlyTheJobsAccountAndRegion() throws Exception {
        String name = uniqueName("sm-training-event");
        String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/training-role";
        String pattern = """
                {"source":["aws.sagemaker"],"detail-type":["SageMaker Training Job State Change"],
                 "detail":{"TrainingJobName":["%s"]}}
                """.formatted(name);
        try (SageMakerClient client = AwsTestClients.create(SageMakerClient.builder(), ACCOUNT, REGION);
             EventRuleQueue own = EventRuleQueue.route(ACCOUNT, REGION.id(), name, pattern);
             EventRuleQueue otherAccount = EventRuleQueue.route("444455556666", REGION.id(), name, pattern);
             EventRuleQueue otherRegion = EventRuleQueue.route(ACCOUNT, Region.US_EAST_1.id(), name, pattern)) {
            String arn = client.createTrainingJob(request -> request.trainingJobName(name)
                    .roleArn(roleArn)
                    .algorithmSpecification(a -> a.trainingImage("busybox:stable").trainingInputMode("File"))
                    .outputDataConfig(o -> o.s3OutputPath("s3://training-output/jobs"))
                    .resourceConfig(r -> r.instanceType("ml.m5.large").instanceCount(1).volumeSizeInGB(1))
                    .stoppingCondition(s -> s.maxRuntimeInSeconds(60))).trainingJobArn();

            List<JsonNode> events = receive(own, "TrainingJobStatus", "InProgress", "Failed");
            events.forEach(event -> assertEnvelope(event, arn, "SageMaker Training Job State Change"));
            JsonNode failed = detailWithStatus(events, "TrainingJobStatus", "Failed");
            assertEquals(arn, failed.path("TrainingJobArn").asString());
            assertEquals("Failed", failed.path("SecondaryStatus").asString());
            assertEquals(FAILURE, failed.path("FailureReason").asString());
            assertTrue(Long.parseLong(failed.path("TrainingEndTime").asString()) > 0);
            assertEquals(failed.path("TrainingEndTime"), failed.path("LastModifiedTime"));
            assertEquals(roleArn, failed.path("RoleArn").asString());
            JsonNode failedTransitions = failed.path("SecondaryStatusTransitions");
            assertEquals(2, failedTransitions.size());
            assertEquals("Starting", failedTransitions.get(0).path("Status").asString());
            assertEquals("Failed", failedTransitions.get(1).path("Status").asString());
            assertEquals(failed.path("LastModifiedTime"), failedTransitions.get(0).path("EndTime"));
            assertEquals(failed.path("LastModifiedTime"), failedTransitions.get(1).path("StartTime"));
            assertEquals(FAILURE, failedTransitions.get(1).path("StatusMessage").asString());

            JsonNode starting = detailWithStatus(events, "TrainingJobStatus", "InProgress");
            assertEquals("Starting", starting.path("SecondaryStatus").asString());
            assertEquals(roleArn, starting.path("RoleArn").asString());
            JsonNode startingTransitions = starting.path("SecondaryStatusTransitions");
            assertEquals(1, startingTransitions.size());
            assertEquals(starting.path("CreationTime"), startingTransitions.get(0).path("StartTime"));
            assertTrue(startingTransitions.get(0).path("EndTime").isMissingNode());

            client.stopTrainingJob(request -> request.trainingJobName(name));
            assertTrue(own.drain().isEmpty());
            assertTrue(otherAccount.drain().isEmpty());
            assertTrue(otherRegion.drain().isEmpty());
        }
    }

    @Test
    void endpointEventsIncludeTheConfigurationAndPersistedOutcome() throws Exception {
        String name = uniqueName("sm-endpoint-event");
        String updatedConfig = name + "-updated";
        String pattern = """
                {"source":["aws.sagemaker"],"detail-type":["SageMaker Endpoint State Change"],
                 "detail":{"EndpointName":["%s"]}}
                """.formatted(name);
        try (SageMakerClient client = AwsTestClients.create(SageMakerClient.builder(), ACCOUNT, REGION);
             EventRuleQueue queue = EventRuleQueue.route(ACCOUNT, REGION.id(), name, pattern);
             AutoCloseable model = createModel(client, name);
             AutoCloseable initial = createConfig(client, name, name, 1)) {
            String arn = client.createEndpoint(request -> request.endpointName(name).endpointConfigName(name))
                    .endpointArn();
            try {
                List<JsonNode> events = receive(queue, "EndpointStatus", "CREATING", "FAILED");
                events.forEach(event -> assertEnvelope(event, arn, "SageMaker Endpoint State Change"));
                JsonNode failed = detailWithStatus(events, "EndpointStatus", "FAILED");
                assertEquals(arn, failed.path("EndpointArn").asString());
                assertEquals(name, failed.path("EndpointConfigName").asString());
                assertEquals(1, failed.path("ProductionVariants").get(0).path("DesiredInstanceCount").asInt());
                assertEquals(FAILURE, failed.path("FailureReason").asString());
                assertEquals("Failed", client.describeEndpoint(request -> request.endpointName(name))
                        .endpointStatusAsString());
                try (AutoCloseable update = createConfig(client, updatedConfig, name, 2)) {
                    client.updateEndpoint(request -> request.endpointName(name).endpointConfigName(updatedConfig));
                    List<JsonNode> updateEvents = receive(queue, "EndpointStatus", "UPDATING", "FAILED");
                    JsonNode updating = detailWithStatus(updateEvents, "EndpointStatus", "UPDATING");
                    assertEquals(updatedConfig, updating.path("EndpointConfigName").asString());
                    assertEquals(2, updating.path("ProductionVariants").get(0).path("DesiredInstanceCount").asInt());
                }
            } finally {
                client.deleteEndpoint(request -> request.endpointName(name));
            }
            JsonNode deleting = receive(queue, "EndpointStatus", "DELETING").getFirst();
            assertEnvelope(deleting, arn, "SageMaker Endpoint State Change");
            JsonNode detail = deleting.path("detail");
            assertEquals(updatedConfig, detail.path("EndpointConfigName").asString());
            assertEquals(2, detail.path("ProductionVariants").get(0).path("DesiredInstanceCount").asInt());
        }
    }

    private static AutoCloseable createModel(SageMakerClient client, String name) {
        client.createModel(request -> request.modelName(name).primaryContainer(c -> c.image("busybox:stable")));
        return () -> client.deleteModel(request -> request.modelName(name));
    }

    private static AutoCloseable createConfig(SageMakerClient client, String name, String model, int instanceCount) {
        client.createEndpointConfig(request -> request.endpointConfigName(name)
                .productionVariants(v -> v.variantName("primary").modelName(model).instanceType("ml.m5.large")
                        .initialInstanceCount(instanceCount).initialVariantWeight(1.0f)));
        return () -> client.deleteEndpointConfig(request -> request.endpointConfigName(name));
    }

    private static List<JsonNode> receive(EventRuleQueue queue, String statusField, String... statuses) {
        List<JsonNode> events = new ArrayList<>();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            events.addAll(queue.drain());
            assertThat(events.stream().map(event -> event.path("detail").path(statusField).asString()).toList(),
                    containsInAnyOrder(statuses));
        });
        return events;
    }

    private static JsonNode detailWithStatus(List<JsonNode> events, String field, String status) {
        return events.stream().map(event -> event.path("detail"))
                .filter(detail -> status.equals(detail.path(field).asString())).findFirst().orElseThrow();
    }

    private static void assertEnvelope(JsonNode event, String arn, String detailType) {
        assertEquals("aws.sagemaker", event.path("source").asString());
        assertEquals(detailType, event.path("detail-type").asString());
        assertEquals(ACCOUNT, event.path("account").asString());
        assertEquals(REGION.id(), event.path("region").asString());
        assertEquals(1, event.path("resources").size());
        assertEquals(arn, event.path("resources").get(0).asString());
    }
}
