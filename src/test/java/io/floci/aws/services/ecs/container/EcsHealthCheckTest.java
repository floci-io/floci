package io.floci.aws.services.ecs.container;

import io.floci.aws.services.ecs.model.HealthCheck;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

// Docker's HealthCheck is qualified throughout: it clashes with the ECS model's, imported here.
class EcsHealthCheckTest {

    private static final long SECOND = 1_000_000_000L;

    @Test
    void everyMemberReachesDockerWithSecondsAsNanoseconds() {
        com.github.dockerjava.api.model.HealthCheck docker = EcsHealthCheck.toDocker(
                new HealthCheck(List.of("CMD-SHELL", "curl -f http://localhost/"), 10, 4, 2, 60));

        assertEquals(List.of("CMD-SHELL", "curl -f http://localhost/"), docker.getTest());
        assertEquals(10 * SECOND, docker.getInterval());
        assertEquals(4 * SECOND, docker.getTimeout());
        assertEquals(2, docker.getRetries());
        assertEquals(60 * SECOND, docker.getStartPeriod());
    }

    /** Docker would otherwise take the members left out from the image's HEALTHCHECK. */
    @Test
    void membersLeftOutGetTheEcsDefaults() {
        com.github.dockerjava.api.model.HealthCheck docker = EcsHealthCheck.toDocker(
                new HealthCheck(List.of("CMD", "true"), null, null, null, null));

        assertEquals(30 * SECOND, docker.getInterval());
        assertEquals(5 * SECOND, docker.getTimeout());
        assertEquals(3, docker.getRetries());
        assertNull(docker.getStartPeriod());
    }

    @Test
    void aDefinitionWithoutOneTurnsTheImagesCheckOff() {
        assertEquals(List.of("NONE"), EcsHealthCheck.toDocker(null).getTest());
    }
}
