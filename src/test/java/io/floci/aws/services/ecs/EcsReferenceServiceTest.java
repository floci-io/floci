package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A service is named by its name or its whole ARN; anything that only ends in its name is another service. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsReferenceServiceTest {

    private static final String REGION = EcsServiceFixtures.REGION;
    private static final String CLUSTER = "main";
    private static final String NAME = "prod";
    private static final String ARN = "arn:aws:ecs:us-east-1:000000000000:service/main/prod";

    private EcsService ecs;

    @BeforeEach
    void createTheService() {
        ecs = EcsServiceFixtures.mockModeService();
        ecs.createCluster(CLUSTER, REGION);
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("app:1");
        ecs.registerTaskDefinition("app", List.of(container), null, null, null, null, null, List.of(), REGION);
        assertEquals(ARN, ecs.createService(CLUSTER, NAME, "app", 1, LaunchType.FARGATE, List.of(), null, REGION)
                .getServiceArn());
        ecs.reconcileServices();
    }

    @ParameterizedTest
    @ValueSource(strings = {NAME, ARN})
    void itsNameAndItsArnNameIt(String reference) {
        ecs.updateService(CLUSTER, reference, null, 0, null, REGION);
        assertEquals(0, stored().getDesiredCount());
        ecs.replaceServiceDeploymentConfiguration(CLUSTER, reference, Map.of("maximumPercent", 150), REGION);
        assertEquals(Map.of("maximumPercent", 150), stored().getDeploymentConfiguration());
        ecs.deleteService(CLUSTER, reference, false, REGION);
        assertEquals("INACTIVE", stored().getStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "other/prod",
            "main/prod",
            "/prod",
            "service/main/prod",
            "arn:aws:ecs:us-east-1:000000000000:service/other/prod",
            "arn:aws:ecs:us-east-1:111111111111:service/main/prod",
            "arn:aws:ecs:eu-west-1:000000000000:service/main/prod",
            "arn:aws-cn:ecs:us-east-1:000000000000:service/main/prod",
            "arn:aws:ecs:us-east-1:000000000000:task/main/prod",
            "arn:aws:s3:::main/prod"})
    void whatOnlyEndsInItsNameNamesNoService(String reference) {
        assertNotFound("Service not found.", () -> ecs.updateService(CLUSTER, reference, null, 0, null, REGION));
        assertNotFound("", () -> ecs.deleteService(CLUSTER, reference, true, REGION));
        assertNotFound("Service not found.",
                () -> ecs.replaceServiceDeploymentConfiguration(CLUSTER, reference, Map.of(), REGION));

        assertEquals("ACTIVE", stored().getStatus());
        assertEquals(1, stored().getDesiredCount());
    }

    @Test
    void anArnOfAnotherClusterThanTheRequestsNamesNoService() {
        ecs.createCluster("other", REGION);
        ecs.createService("other", NAME, "app", 1, LaunchType.FARGATE, List.of(), null, REGION);

        assertNotFound("Service not found.", () -> ecs.updateService("other", ARN, null, 0, null, REGION));
        assertNotFound("", () -> ecs.deleteService("other", ARN, true, REGION));

        assertEquals("ACTIVE", ecs.describeServices("other", List.of(NAME), REGION).getFirst().getStatus());
    }

    private EcsServiceModel stored() {
        return ecs.describeServices(CLUSTER, List.of(NAME), REGION).getFirst();
    }

    private static void assertNotFound(String message, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals("ServiceNotFoundException", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }
}
