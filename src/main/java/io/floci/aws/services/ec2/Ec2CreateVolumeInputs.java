package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import jakarta.ws.rs.core.MultivaluedMap;

/**
 * The parameters of a CreateVolume request, read by its handler and by its authorization alike, so that IAM checks the
 * volume the request makes ({@link Ec2Service#createdVolume}).
 *
 * @param sizeParameter {@code Size} as sent, null where the request leaves it out
 * @param size          the size the request asks, 0 where it leaves it out, as for an explicit 0: a volume from a
 *                      snapshot then takes the snapshot's size
 * @param encrypted     null where the request leaves it out: only an explicit false is refused for an encrypted
 *                      snapshot
 * @param iops          null where the request leaves it out: an explicit 0 is refused, as AWS refuses it
 * @param throughput    null where the request leaves it out
 */
record Ec2CreateVolumeInputs(String availabilityZone, String volumeType, String sizeParameter, int size,
                             Boolean encrypted, Integer iops, Integer throughput, String snapshotId,
                             String kmsKeyId) {

    /**
     * The parameters {@code p} sends. A {@code Size} or {@code Iops} that is not a number throws
     * {@link NumberFormatException}, and a {@code Throughput} that is not one a {@code ValidationException}, in that
     * order, as the handler answers them.
     */
    static Ec2CreateVolumeInputs from(MultivaluedMap<String, String> p) {
        String sizeParameter = p.getFirst("Size");
        int size = sizeParameter != null ? Integer.parseInt(sizeParameter) : 0;
        String encrypted = p.getFirst("Encrypted");
        String iops = p.getFirst("Iops");
        Integer iopsValue = iops != null ? Integer.valueOf(iops) : null;
        return new Ec2CreateVolumeInputs(p.getFirst("AvailabilityZone"), p.getFirst("VolumeType"), sizeParameter,
                size, encrypted == null || encrypted.isBlank() ? null : "true".equalsIgnoreCase(encrypted), iopsValue,
                throughput(p.getFirst("Throughput")), p.getFirst("SnapshotId"), p.getFirst("KmsKeyId"));
    }

    private static Integer throughput(String throughput) {
        if (throughput == null) {
            return null;
        }
        try {
            return Integer.parseInt(throughput);
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationException", "Invalid Throughput value: " + throughput, 400);
        }
    }
}
