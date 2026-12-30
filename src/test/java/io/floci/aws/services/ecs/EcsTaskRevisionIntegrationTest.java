package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static io.floci.aws.services.ecs.EcsServiceFixtures.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class EcsTaskRevisionIntegrationTest {

    private final EcsService ecs = EcsServiceFixtures.mockModeService();

    @Inject
    RequestContext context;

    @ActivateRequestContext
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void launchesTheRevisionCheckedBeforeAnotherRegistration(boolean start) {
        ecs.createCluster("main", REGION);
        String instance = ecs.registerContainerInstance("main", null, List.of(), REGION).getContainerInstanceArn();
        String first = register("first");
        String reference = start ? first.substring(0, first.lastIndexOf(':')) : "app";
        context.setApiRequest(true);
        assertEquals(first, ecs.findByMembers("task-definition", List.of(reference), REGION).orElseThrow());

        String second = RequestScopes.callAs(null, () -> register("second"));
        List<String> roles = ecs.taskDefinitionRoles("task-definition", reference, REGION);
        RunTaskRequest request = new RunTaskRequest();
        request.setCluster("main");
        request.setContainerInstances(List.of(instance));
        request.setTaskDefinition(reference);
        List<EcsTask> tasks = start ? ecs.startTask(request, REGION) : ecs.runTask(request, REGION);
        assertEquals(List.of(first), tasks.stream().map(EcsTask::getTaskDefinitionArn).toList());
        assertEquals(List.of("first"), roles);
        assertEquals(second, RequestScopes.callAs(null, () -> ecs.taskDefinitionArn(reference, REGION).orElseThrow()));
    }

    @Test
    @ActivateRequestContext
    void aRoleLookupWithoutATaskResourceCheckDoesNotPinTheFamily() {
        register("first");
        context.setApiRequest(true);
        assertEquals(List.of("first"), ecs.taskDefinitionRoles("task-definition", "app", REGION));
        RequestScopes.runAs(null, () -> register("second"));
        assertEquals(List.of("second"), ecs.taskDefinitionRoles("task-definition", "app", REGION));
    }

    @Test
    @ActivateRequestContext
    void deregistrationDoesNotRedirectTheLaunchToAnOlderRevision() {
        register("first");
        String second = register("second");
        context.setApiRequest(true);
        assertEquals(second, ecs.findByMembers("task-definition", List.of("app"), REGION).orElseThrow());
        RequestScopes.runAs(null, () -> ecs.deregisterTaskDefinition(second, REGION));
        assertEquals(List.of("second"), ecs.taskDefinitionRoles("task-definition", "app", REGION));
        assertLaunchMiss("app");
    }

    @ParameterizedTest
    @ValueSource(strings = {"app", "app:1"})
    @ActivateRequestContext
    void aMissingDefinitionCannotAppearBetweenAuthorizationAndLaunch(String reference) {
        context.setApiRequest(true);
        assertTrue(ecs.findByMembers("task-definition", List.of(reference), REGION).isEmpty());
        RequestScopes.runAs(null, () -> register("first"));
        assertLaunchMiss(reference);
    }

    private void assertLaunchMiss(String reference) {
        RunTaskRequest request = new RunTaskRequest();
        request.setTaskDefinition(reference);
        AwsException error = assertThrows(AwsException.class, () -> ecs.runTask(request, REGION));
        assertEquals("ClientException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("TaskDefinition not found.", error.getMessage());
    }

    private String register(String role) {
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("app:1");
        return ecs.registerTaskDefinition("app", List.of(container), null, null, null, role, null, List.of(), REGION)
                .getTaskDefinitionArn();
    }
}
