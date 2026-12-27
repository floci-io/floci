package io.floci.aws.services.eks;

import io.floci.aws.services.eks.model.Addon;
import io.floci.aws.services.eks.model.AddonHealth;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.CreateAddonRequest;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The status of an add-on whose work in the node (the vpc-cni add-on's ENIConfig kind) is still going on. */
class EksControllerAddonStatusTest {

    private EksService eksService;
    private EksAddonService addons;
    private EksClusterManager clusterManager;
    private EksController controller;
    private final Cluster cluster = new Cluster();

    @BeforeEach
    void setUp() {
        eksService = mock(EksService.class);
        addons = mock(EksAddonService.class);
        clusterManager = mock(EksClusterManager.class);
        controller = new EksController(eksService, null, null, addons, new ObjectMapper(), clusterManager, null);
        cluster.setName("test-cluster");
        when(eksService.requireClusterInRequestRegion("test-cluster")).thenReturn(cluster);
    }

    private static Addon addon(String name, String status) {
        return new Addon("arn:aws:eks:us-west-2:000000000000:addon/test-cluster/" + name + "/id", name, "v1",
                "test-cluster", status, new AddonHealth(List.of()), 1.0, 1.0, null, null, Map.of(), List.of(), "aws",
                "eks");
    }

    private static String statusOf(Response response) {
        @SuppressWarnings("unchecked")
        Map<String, Addon> body = (Map<String, Addon>) response.getEntity();
        return body.get("addon").status();
    }

    @Test
    void createAddonAnswersCreatingForVpcCniOnceTheKindIsBeingInstalled() {
        CreateAddonRequest request = new CreateAddonRequest("vpc-cni", null, null, null, null, null, null, null);
        when(addons.create(cluster, request)).thenReturn(addon("vpc-cni", "ACTIVE"));
        when(clusterManager.vpcCniChanged(cluster)).thenReturn(true);
        when(addons.transition(cluster, "vpc-cni", "ACTIVE", "CREATING"))
                .thenReturn(Optional.of(addon("vpc-cni", "CREATING")));

        assertEquals("CREATING", statusOf(controller.createAddon("test-cluster", request)));
    }

    @Test
    void createAddonAnswersActiveWhenTheNodeInstalledNothing() {
        CreateAddonRequest request = new CreateAddonRequest("vpc-cni", null, null, null, null, null, null, null);
        when(addons.create(cluster, request)).thenReturn(addon("vpc-cni", "ACTIVE"));
        when(clusterManager.vpcCniChanged(cluster)).thenReturn(false);

        assertEquals("ACTIVE", statusOf(controller.createAddon("test-cluster", request)));

        verify(addons, never()).transition(any(), anyString(), anyString(), anyString());
    }

    @Test
    void describeAddonMovesACreatingVpcCniToActiveOnceTheNodeServesTheKind() {
        when(addons.describe(cluster, "vpc-cni")).thenReturn(addon("vpc-cni", "CREATING"));
        when(clusterManager.vpcCniKindServed(cluster)).thenReturn(true);
        when(addons.transition(cluster, "vpc-cni", "CREATING", "ACTIVE"))
                .thenReturn(Optional.of(addon("vpc-cni", "ACTIVE")));

        assertEquals("ACTIVE", statusOf(controller.describeAddon("test-cluster", "vpc-cni")));
    }

    @Test
    void describeAddonLeavesItCreatingWhileTheNodeDoesNotServeTheKind() {
        when(addons.describe(cluster, "vpc-cni")).thenReturn(addon("vpc-cni", "CREATING"));
        when(clusterManager.vpcCniKindServed(cluster)).thenReturn(false);

        assertEquals("CREATING", statusOf(controller.describeAddon("test-cluster", "vpc-cni")));

        verify(addons, never()).transition(any(), anyString(), anyString(), anyString());
    }

    @Test
    void describeAddonDoesNotAskTheNodeAboutAnActiveAddonOrAnotherAddon() {
        when(addons.describe(cluster, "vpc-cni")).thenReturn(addon("vpc-cni", "ACTIVE"));
        when(addons.describe(cluster, "kube-proxy")).thenReturn(addon("kube-proxy", "CREATING"));

        assertEquals("ACTIVE", statusOf(controller.describeAddon("test-cluster", "vpc-cni")));
        assertEquals("CREATING", statusOf(controller.describeAddon("test-cluster", "kube-proxy")));

        verify(clusterManager, never()).vpcCniKindServed(any());
    }
}
