package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.model.HealthCheck;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * A container definition's {@code healthCheck} as the Docker health check of the container it launches.
 * ECS runs only the check in the definition, never one embedded in the image, so a definition without
 * one turns the image's off.
 */
final class EcsHealthCheck {

    /** The values the HealthCheck reference gives for the members a definition leaves out. */
    private static final int DEFAULT_INTERVAL_SECONDS = 30;
    private static final int DEFAULT_TIMEOUT_SECONDS = 5;
    private static final int DEFAULT_RETRIES = 3;

    private EcsHealthCheck() {
    }

    /**
     * Docker takes a member left at zero from the image's HEALTHCHECK, so the ECS defaults are written out.
     * {@code startPeriod} is off by default, which Docker can only express as zero, so an image that
     * declares a start period keeps it unless the definition sets its own.
     */
    // Qualified: the ECS model's HealthCheck clashes with the Docker type imported here.
    static HealthCheck toDocker(io.floci.aws.services.ecs.model.HealthCheck healthCheck) {
        HealthCheck docker = new HealthCheck();
        if (healthCheck == null || healthCheck.command() == null || healthCheck.command().isEmpty()) {
            return docker.withTest(List.of("NONE"));
        }
        docker.withTest(healthCheck.command())
                .withInterval(nanos(orDefault(healthCheck.interval(), DEFAULT_INTERVAL_SECONDS)))
                .withTimeout(nanos(orDefault(healthCheck.timeout(), DEFAULT_TIMEOUT_SECONDS)))
                .withRetries(orDefault(healthCheck.retries(), DEFAULT_RETRIES));
        if (healthCheck.startPeriod() != null && healthCheck.startPeriod() > 0) {
            docker.withStartPeriod(nanos(healthCheck.startPeriod()));
        }
        return docker;
    }

    private static int orDefault(Integer value, int defaultValue) {
        return value != null && value > 0 ? value : defaultValue;
    }

    private static long nanos(int seconds) {
        return TimeUnit.SECONDS.toNanos(seconds);
    }
}
