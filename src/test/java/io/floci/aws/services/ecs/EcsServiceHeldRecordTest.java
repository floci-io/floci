package io.floci.aws.services.ecs;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsCluster;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.ServiceDeployment;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.services.ecs.EcsServiceFixtures.ACCOUNT;
import static io.floci.aws.services.ecs.EcsServiceFixtures.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * A service's deployment and revision are the records ECS holds under their ARNs, whose {@code clusterArn} and
 * {@code serviceArn} the request-resources table reads {@code ecs:cluster} and {@code ecs:service} from.
 */
class EcsServiceHeldRecordTest {

    private static final List<String> MEMBERS = List.of("clusterArn", "serviceArn");

    @Test
    void aDeploymentOrRevisionArnIsTheRecordHoldingItsClusterAndService() {
        EcsService service = EcsServiceFixtures.mockModeService();
        EcsCluster cluster = service.createCluster("held", REGION);
        EcsServiceModel web = web(service);
        ServiceDeployment deployment = service.listServiceDeploymentsDetailed("web", "held", null, REGION).getFirst();

        Map<String, List<String>> expected = Map.of("clusterArn", List.of(cluster.getClusterArn()),
                "serviceArn", List.of(web.getServiceArn()));
        assertEquals(expected, service.recordedValues(deployment.getServiceDeploymentArn(), MEMBERS));
        assertEquals(expected, service.recordedValues(deployment.getTargetServiceRevisionArn(), MEMBERS));
        assertEquals(Optional.empty(), service.heldRecord(web.getServiceArn()));
        assertEquals(Optional.empty(), service.heldRecord(deployment.getServiceDeploymentArn() + "x"));
        assertEquals(Optional.empty(), service.heldRecord(null));
        assertEquals(Optional.empty(), service.heldRecord("held"));
    }

    /** ECS refuses an ARN of another account or Region, so IAM reads no record for one. */
    @Test
    void aRecordIsHeldOnlyForTheCallersAccountAndTheRequestsRegion() {
        RegionResolver request = spy(new RegionResolver(REGION, ACCOUNT));
        EcsService service = EcsServiceFixtures.builder().regionResolver(request).build();
        service.createCluster("held", REGION);
        web(service);
        ServiceDeployment deployment = service.listServiceDeploymentsDetailed("web", "held", null, REGION).getFirst();
        String arn = deployment.getServiceDeploymentArn();
        assertTrue(service.heldRecord(arn).isPresent());

        doReturn("111111111111").when(request).getAccountId();
        assertEquals(Optional.empty(), service.heldRecord(arn));
        assertEquals(Optional.empty(), service.heldRecord(deployment.getTargetServiceRevisionArn()));
        doReturn(ACCOUNT).when(request).getAccountId();
        doReturn("us-west-2").when(request).getRegion();
        assertEquals(Optional.empty(), service.heldRecord(arn));
    }

    private static EcsServiceModel web(EcsService service) {
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage("app:1");
        service.registerTaskDefinition("held-fam", List.of(app), null, null, null, null, null, List.of(), REGION);
        return service.createService("held", "web", "held-fam", 0, LaunchType.FARGATE, List.of(), null, REGION);
    }
}
