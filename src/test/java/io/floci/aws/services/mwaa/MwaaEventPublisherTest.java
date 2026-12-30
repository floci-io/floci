package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.EnvironmentStatus;
import io.floci.aws.services.mwaa.model.NetworkConfiguration;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;

class MwaaEventPublisherTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final EventBridgeService eventBridge = Mockito.mock(EventBridgeService.class);
    private final MwaaEventPublisher publisher = new MwaaEventPublisher(eventBridge, MAPPER);

    /** The members the user guide's Lambda function reads. */
    @Test
    void theDetailIsTheEnvironmentInLowerCamelCase() {
        ObjectNode detail = publisher.detail(environment(), EnvironmentStatus.CREATING);

        assertEquals("CREATING", detail.path("status").asString());
        assertEquals("etl", detail.path("name").asString());
        assertEquals("subnet-1", detail.path("networkConfiguration").path("subnetIds").path(0).asString());
        assertEquals("sg-1", detail.path("networkConfiguration").path("securityGroupIds").path(0).asString());
        assertEquals("PRIVATE_ONLY", detail.path("webserverAccessMode").asString());
        assertEquals("data", detail.path("tags").path("Team").asString(), "a tag keeps its key");
        assertFalse(detail.has("kmsKey"));
    }

    @Test
    void theDetailHoldsNoSecret() {
        String detail = publisher.detail(environment(), EnvironmentStatus.AVAILABLE).toString();

        assertFalse(detail.toLowerCase().contains("airflowconfigurationoptions"), detail);
        assertFalse(detail.contains("hidden"), detail);
    }

    @Test
    void aChangeWhileFlociStopsIsNotAnError() {
        publisher.shutdown();

        assertDoesNotThrow(() -> publisher.statusChanged(environment(), EnvironmentStatus.UNAVAILABLE,
                "000000000000", "us-east-1"));
    }

    @Test
    void readingAStoredEnvironmentIsNoStatusChange() {
        Environment stored = MAPPER.readValue(MAPPER.writeValueAsBytes(environment()), Environment.class);

        assertEquals(List.of(), stored.takeStatusChanges());
        stored.setStatus(EnvironmentStatus.AVAILABLE);
        assertEquals(List.of(), stored.takeStatusChanges());
        stored.setStatus(EnvironmentStatus.MAINTENANCE);
        stored.setStatus(EnvironmentStatus.AVAILABLE);
        assertEquals(List.of(EnvironmentStatus.MAINTENANCE, EnvironmentStatus.AVAILABLE), stored.takeStatusChanges());
        assertEquals(List.of(), stored.takeStatusChanges());
    }

    /** One environment's events keep their order, and another's do not wait for its target. */
    @Test
    void aSlowTargetHoldsUpOnlyItsOwnEnvironment() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        List<String> sent = new CopyOnWriteArrayList<>();
        Mockito.doAnswer(call -> {
            String detail = call.getArgument(2);
            if (detail.contains("\"name\":\"slow\"") && detail.contains("CREATING")) {
                assertTrue(release.await(10, TimeUnit.SECONDS));
            }
            JsonNode event = MAPPER.readTree(detail);
            sent.add(event.path("name").asString() + " " + event.path("status").asString());
            return null;
        }).when(eventBridge).publishServiceEvent(any(), any(), any(), any(), any());
        Environment slow = environment("slow");
        publisher.statusChanged(slow, EnvironmentStatus.CREATING, "000000000000", "us-east-1");
        publisher.statusChanged(slow, EnvironmentStatus.AVAILABLE, "000000000000", "us-east-1");
        publisher.statusChanged(environment("quick"), EnvironmentStatus.CREATING, "000000000000", "us-east-1");

        await().atMost(10, TimeUnit.SECONDS).until(() -> sent.equals(List.of("quick CREATING")));
        release.countDown();
        publisher.shutdown();

        assertEquals(List.of("quick CREATING", "slow CREATING", "slow AVAILABLE"), sent,
                "stopping waits for the events that are queued");
    }

    private static Environment environment() {
        return environment("etl");
    }

    private static Environment environment(String name) {
        Environment environment = new Environment();
        environment.setName(name);
        environment.setArn("arn:aws:airflow:us-east-1:000000000000:environment/" + name);
        environment.setStatus(EnvironmentStatus.AVAILABLE);
        environment.setWebserverAccessMode("PRIVATE_ONLY");
        NetworkConfiguration network = new NetworkConfiguration();
        network.setSubnetIds(List.of("subnet-1", "subnet-2"));
        network.setSecurityGroupIds(List.of("sg-1"));
        environment.setNetworkConfiguration(network);
        environment.setTags(Map.of("Team", "data"));
        environment.setAirflowConfigurationOptions(Map.of("smtp.smtp_password", "hidden-option"));
        environment.setDbPassword("hidden-password");
        environment.setFernetKey("hidden-key");
        return environment;
    }
}
