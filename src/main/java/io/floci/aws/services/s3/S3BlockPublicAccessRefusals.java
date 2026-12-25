package io.floci.aws.services.s3;

import io.floci.aws.services.iam.PublicAccessTrustedKeys;
import io.floci.aws.services.iam.PublicAccessTrustedKeys.BlockPublicAccessSetting;

import java.util.Optional;
import java.util.Set;

/**
 * Whether a Block Public Access setting refuses a call carrying a public ACL or a public policy, as the generated
 * {@code aws/public-access-trusted-keys.json} gives the calls each setting refuses and the ways each is refused:
 * botocore's documentation of the settings, the S3 user guide's settings table and AWS's emulator. A call is refused on
 * the bucket or access point it is made on, also by the access point it is made through where the table says the
 * access point's setting acts as its bucket's, or in the scope a sentence of the table names, in its words. The caller
 * decides whether the ACL or policy the call carries is public.
 */
final class S3BlockPublicAccessRefusals {

    /** A call refused when made through an access point with the setting, as the settings table words it. */
    static final String MADE_THROUGH_THE_ACCESS_POINT = "that are made through the access point";
    /** A call on an access point refused when its own account's bucket has the setting, as the table words it. */
    static final String SAME_ACCOUNT_ACCESS_POINTS = "for all of the bucket's same-account access points";
    /** Every way of refusing a call read below; a table naming another is a build defect its test catches. */
    static final Set<String> SCOPES = Set.of(PublicAccessTrustedKeys.ON_THE_RESOURCE, MADE_THROUGH_THE_ACCESS_POINT,
            SAME_ACCOUNT_ACCESS_POINTS);
    private static final String SERVICE = "s3";

    private S3BlockPublicAccessRefusals() {
    }

    /**
     * Whether a setting in force refuses {@code operation}, carrying a public ACL or policy: {@code resource} is in
     * force on the bucket or access point the call is made on, {@code accessPoint} on the access point it is made
     * through, and {@code sameAccountBucket} on the bucket of the access point it is made on when one account owns
     * both, each {@link S3BlockPublicAccessSettings#NONE} where there is none. A null operation is refused nothing.
     */
    static boolean refuses(String operation, S3BlockPublicAccessSettings resource,
                           S3BlockPublicAccessSettings accessPoint, S3BlockPublicAccessSettings sameAccountBucket) {
        return refusing(operation, resource, accessPoint, sameAccountBucket).isPresent();
    }

    /**
     * The setting in force refusing {@code operation}, as {@link #refuses} decides it; none where none refuses it.
     */
    static Optional<BlockPublicAccessSetting> refusing(String operation, S3BlockPublicAccessSettings resource,
                                                       S3BlockPublicAccessSettings accessPoint,
                                                       S3BlockPublicAccessSettings sameAccountBucket) {
        if (operation == null) {
            return Optional.empty();
        }
        for (BlockPublicAccessSetting setting : PublicAccessTrustedKeys.blockPublicAccessOf(SERVICE)) {
            String name = setting.name();
            boolean onTheResource = resource.isOn(name) || setting.passthrough() && accessPoint.isOn(name);
            if (setting.refusesIn(operation, PublicAccessTrustedKeys.ON_THE_RESOURCE) && onTheResource
                    || setting.refusesIn(operation, MADE_THROUGH_THE_ACCESS_POINT) && accessPoint.isOn(name)
                    || setting.refusesIn(operation, SAME_ACCOUNT_ACCESS_POINTS) && sameAccountBucket.isOn(name)) {
                return Optional.of(setting);
            }
        }
        return Optional.empty();
    }

    /**
     * Whether {@code operation} returns the effective permissions, a setting in force ({@code inForce}) being one the
     * table says it returns them under: the ACL S3 enforces rather than the one stored.
     */
    static boolean returnsEffectivePermissions(String operation, S3BlockPublicAccessSettings inForce) {
        return PublicAccessTrustedKeys.effectivePermissionsOf(SERVICE).entrySet().stream()
                .anyMatch(setting -> setting.getValue().contains(operation) && inForce.isOn(setting.getKey()));
    }
}
