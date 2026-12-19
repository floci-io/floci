package io.floci.aws.lifecycle;

import io.floci.aws.testing.ContainerServicesOffResource;
import io.floci.aws.testing.DockerApiRecorder;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;

/**
 * With one container-backed service on and the others off, that service still clears what a
 * previous run left on the daemon at startup: switching the others off does not switch its
 * reconciliation off.
 */
@QuarkusTest
@QuarkusTestResource(value = ContainerServiceOnStartupIntegrationTest.EcsOnlyResource.class,
        restrictToAnnotatedClass = true)
class ContainerServiceOnStartupIntegrationTest {

    /** ECS on, every other container-backed service off. */
    public static class EcsOnlyResource extends ContainerServicesOffResource {
        @Override
        protected List<String> enabledServices() {
            return List.of("ecs");
        }
    }

    DockerApiRecorder recorder;

    @Test
    void enabledServiceListsLeftoverContainersAtStartup() {
        await().atMost(Duration.ofSeconds(15))
                .untilAsserted(() -> assertThat(recorder.requests(), hasItem(containsString("/containers/json"))));
    }
}
