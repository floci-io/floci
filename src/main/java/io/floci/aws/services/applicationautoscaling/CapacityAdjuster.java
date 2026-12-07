package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.AwsException;

import java.util.List;

/**
 * Reads and writes the actual capacity behind one {@code ScalableDimension}.
 *
 * <p>{@link ScalingPolicyAlarmActionHandler} discovers every CDI bean implementing this
 * interface and delegates to the one whose {@link #supports(String)} matches a scalable
 * target's dimension. A dimension with no adjuster stays exactly as inert as it is today —
 * this is the seam a future DynamoDB/Lambda/etc. adjuster plugs into without touching the
 * alarm-evaluation or scaling-math code.</p>
 */
public interface CapacityAdjuster {

    boolean supports(String scalableDimension);

    int getCurrentCapacity(String resourceId, String region);

    void setCapacity(String resourceId, int capacity, String region);

    /**
     * The two ids of a {@code resourceId} of the {@code <type>/<id>/<id>} shape Application Auto Scaling gives ECS
     * services ({@code service/<cluster>/<service>}) and EMR instance groups ({@code instancegroup/<cluster>/<group>}),
     * {@code service} naming whose it is in the ValidationException for one of another shape.
     */
    static List<String> twoIds(String resourceId, String type, String service) {
        String[] parts = resourceId == null ? new String[0] : resourceId.split("/");
        if (parts.length != 3 || !type.equals(parts[0])) {
            throw new AwsException("ValidationException", "Invalid " + service + " resource ID: " + resourceId, 400);
        }
        return List.of(parts[1], parts[2]);
    }
}
