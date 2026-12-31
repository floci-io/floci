package io.floci.aws.services.redshift;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * What the Redshift-managed VPC endpoints of provisioned clusters and of Redshift Serverless workgroups have
 * in common: the rule an endpoint's name follows, and the ids of the VPC endpoint and network interfaces an
 * endpoint reports, which Floci generates because it creates neither.
 */
public final class ManagedVpcEndpoints {

    private static final Pattern NAME = Pattern.compile("^[A-Za-z][A-Za-z0-9-]{0,29}$");
    private static final int ID_HEX_DIGITS = 17;

    private ManagedVpcEndpoints() {
    }

    /**
     * Whether {@code endpointName} is 1 to 30 letters, digits or hyphens, starts with a letter, and has no
     * consecutive or trailing hyphen. Each service refuses another name with its own error.
     */
    public static boolean isValidName(String endpointName) {
        return endpointName != null && NAME.matcher(endpointName).matches()
                && !endpointName.contains("--") && !endpointName.endsWith("-");
    }

    /** A new id of {@code prefix} and 17 hex digits, such as {@code vpce-} or {@code eni-} with its digits. */
    public static String generatedId(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, ID_HEX_DIGITS);
    }
}
