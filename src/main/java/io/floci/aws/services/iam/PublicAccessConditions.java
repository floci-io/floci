package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import org.jboss.logging.Logger;

import java.util.regex.Pattern;

/**
 * What a resource policy's condition has to say for an {@code Allow} to everyone not to count as
 * public access, as the services that refuse or report public policies read it: S3's Block Public
 * Access, Lambda's web function resource policies, and Aurora DSQL's cluster policies. Each
 * service keeps the operators it was measured to accept, and takes the keys it trusts from
 * {@link PublicAccessTrustedKeys}; how they read a value the same way lives here.
 */
public final class PublicAccessConditions {

    private static final Logger LOG = Logger.getLogger(PublicAccessConditions.class);
    private static final Pattern ACCOUNT_ID = Pattern.compile("[0-9]{12}");

    private PublicAccessConditions() {
    }

    /** A value that names one thing: not empty, and with no wildcard or policy variable in it. */
    public static boolean isFixedValue(String value) {
        return !value.isEmpty() && !hasWildcard(value) && !value.contains("${");
    }

    public static boolean hasWildcard(String value) {
        return value.indexOf('*') >= 0 || value.indexOf('?') >= 0;
    }

    /** An ARN of six fields with no wildcard, or with a 12-digit account when it has one. */
    public static boolean pinsAccount(String arn) {
        return AwsArnUtils.isArn(arn)
                && (!hasWildcard(arn) || ACCOUNT_ID.matcher(AwsArnUtils.parse(arn).accountId()).matches());
    }

    /** An ARN that pins its account and has no policy variable in it. */
    public static boolean isFixedAccountArn(String arn) {
        return pinsAccount(arn) && !arn.contains("${");
    }

    /**
     * An {@code aws:SourceIp} value narrow enough to keep a statement private: one address, or a
     * range of /8 or narrower for IPv4 and /32 or narrower for IPv6. AWS still calls a broader
     * range public.
     */
    public static boolean isNarrowSourceIp(String cidr) {
        int slash = cidr.indexOf('/');
        if (slash < 0) {
            return isFixedValue(cidr);
        }
        String address = cidr.substring(0, slash);
        if (!isFixedValue(address)) {
            return false;
        }
        try {
            int prefixLength = Integer.parseInt(cidr.substring(slash + 1).trim());
            return prefixLength >= (address.indexOf(':') >= 0 ? 32 : 8);
        } catch (NumberFormatException e) {
            LOG.debugv("Treating aws:SourceIp value with an unparseable prefix as public: {0}", cidr);
            return false;
        }
    }
}
