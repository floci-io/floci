package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.emr.EmrService;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrInstanceGroup;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EmrCapacityAdjusterTest {

    private static final String REGION = "us-east-1";
    private static final String RESOURCE_ID = "instancegroup/j-1ABCDEFGHIJKL/ig-2ABCDEFGHIJKL";

    private final EmrService emrService = mock(EmrService.class);
    private final EmrCapacityAdjuster adjuster = new EmrCapacityAdjuster(emrService);

    @Test
    void supportsOnlyTheInstanceGroupCountDimension() {
        assertTrue(adjuster.supports("elasticmapreduce:instancegroup:InstanceCount"));
        assertFalse(adjuster.supports("ecs:service:DesiredCount"));
    }

    /** The capacity is the count the group asks for, which a resize under way already is. */
    @Test
    void readsTheCountTheGroupAsksFor() {
        EmrInstanceGroup other = new EmrInstanceGroup();
        other.setId("ig-OTHER");
        other.setRequestedInstanceCount(9);
        EmrInstanceGroup group = new EmrInstanceGroup();
        group.setId("ig-2ABCDEFGHIJKL");
        group.setRequestedInstanceCount(3);
        group.setRunningInstanceCount(2);
        EmrCluster cluster = new EmrCluster();
        cluster.getInstanceGroups().addAll(List.of(other, group));
        when(emrService.describeCluster("j-1ABCDEFGHIJKL")).thenReturn(cluster);

        assertEquals(3, adjuster.getCurrentCapacity(RESOURCE_ID, REGION));
    }

    @Test
    void resizesTheGroupThroughModifyInstanceGroups() {
        adjuster.setCapacity(RESOURCE_ID, 5, REGION);

        verify(emrService).modifyInstanceGroups("j-1ABCDEFGHIJKL", REGION,
                List.of(new EmrService.InstanceGroupModification("ig-2ABCDEFGHIJKL", 5, null, null)));
    }

    /** A rule's resize goes to EMR with its policy's cooldown, the rule's CoolDown, and says whether EMR held it. */
    @Test
    void aRulesResizeCarriesItsCoolDownToEmrAndSaysWhetherItWasHeldBack() {
        when(emrService.resizeForRule("j-1ABCDEFGHIJKL", "ig-2ABCDEFGHIJKL", 5, 60, REGION)).thenReturn(true, false);

        assertTrue(adjuster.setCapacityForPolicy(RESOURCE_ID, 5, 60, REGION));
        assertFalse(adjuster.setCapacityForPolicy(RESOURCE_ID, 5, 60, REGION));
    }

    @Test
    void refusesAResourceIdNotShapedLikeAnInstanceGroupsAndAGroupTheClusterHasNot() {
        AwsException shape = assertThrows(AwsException.class,
                () -> adjuster.setCapacity("service/j-1/ig-2", 1, REGION));
        when(emrService.describeCluster("j-1ABCDEFGHIJKL")).thenReturn(new EmrCluster());
        AwsException missing = assertThrows(AwsException.class,
                () -> adjuster.getCurrentCapacity(RESOURCE_ID, REGION));

        assertEquals("ValidationException", shape.getErrorCode());
        assertEquals("ObjectNotFoundException", missing.getErrorCode());
    }
}
