package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;

/**
 * Reads the resource out of an AgentCore ARN, and refuses one of another caller's identity, for the
 * service classes under this package that look a runtime, endpoint, gateway, memory, harness or tool
 * up by ARN.
 */
final class BedrockAgentCoreArns {

    private BedrockAgentCoreArns() {
    }

    /**
     * The resource of an AgentCore ARN without a colon qualifier, including nested runtime endpoint
     * paths. Null when the value is not an ARN.
     */
    static String resource(String arn) {
        if (!AwsArnUtils.isArn(arn)) {
            return null;
        }
        String resource = AwsArnUtils.parse(arn).resource();
        int qualifier = resource.indexOf(':');
        return qualifier < 0 ? resource : resource.substring(0, qualifier);
    }

    /**
     * Refuses an ARN of another partition, Region or account than the caller's in {@code region}. The
     * runtime, gateway, memory, harness and tool services resolve a resource from the ARN's id suffix
     * alone, so without this a caller could reach a local resource through an ARN naming another
     * account, Region or partition and read or change its tags. Reported as not found rather than a
     * validation error, so the response does not confirm what exists behind the foreign identity.
     */
    static void requireLocal(RegionResolver regionResolver, String region, String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!regionResolver.partitionForRegion(region).equals(parsed.partition())
                || !region.equals(parsed.region()) || !regionResolver.getAccountId().equals(parsed.accountId())) {
            throw new AwsException("ResourceNotFoundException", "AgentCore resource not found: " + arn, 404);
        }
    }
}
