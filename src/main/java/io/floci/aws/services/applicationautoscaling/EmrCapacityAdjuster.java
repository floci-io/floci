package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.emr.EmrService;
import io.floci.aws.services.emr.model.EmrInstanceGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * {@link CapacityAdjuster} for {@code elasticmapreduce:instancegroup:InstanceCount}: an EMR instance group's requested
 * count, which an automatic scaling rule changes through ModifyInstanceGroups, as the permissions AWS gives
 * Application Auto Scaling for EMR instance groups ({@code elasticmapreduce:ModifyInstanceGroups}) do.
 */
@ApplicationScoped
public class EmrCapacityAdjuster implements CapacityAdjuster {

    private final EmrService emrService;

    @Inject
    public EmrCapacityAdjuster(EmrService emrService) {
        this.emrService = emrService;
    }

    @Override
    public boolean supports(String scalableDimension) {
        return "elasticmapreduce:instancegroup:InstanceCount".equals(scalableDimension);
    }

    @Override
    public int getCurrentCapacity(String resourceId, String region) {
        List<String> ids = parse(resourceId);
        return emrService.describeCluster(ids.get(0)).getInstanceGroups().stream()
                .filter(group -> ids.get(1).equals(group.getId()))
                .findFirst()
                .map(EmrInstanceGroup::getRequestedInstanceCount)
                .orElseThrow(() -> new AwsException("ObjectNotFoundException",
                        "No EMR instance group found for resource ID: " + resourceId, 400));
    }

    @Override
    public void setCapacity(String resourceId, int capacity, String region) {
        List<String> ids = parse(resourceId);
        emrService.modifyInstanceGroups(ids.get(0), region,
                List.of(new EmrService.InstanceGroupModification(ids.get(1), capacity, null, null)));
    }

    /** Application Auto Scaling's EMR {@code resourceId} is {@code instancegroup/<cluster>/<group>}. */
    private static List<String> parse(String resourceId) {
        return CapacityAdjuster.twoIds(resourceId, "instancegroup", "EMR");
    }
}
