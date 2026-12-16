package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;

import java.util.Optional;

/**
 * Reads the resource out of an AgentCore ARN, and refuses one of another caller's identity, for the
 * service classes under this package that look a runtime, endpoint, gateway, memory, harness or tool
 * up by ARN.
 */
final class BedrockAgentCoreArns {

    /** The service an AgentCore ARN names. */
    static final String SERVICE = "bedrock-agentcore";

    private BedrockAgentCoreArns() {
    }

    /** The account, Region and id an AgentCore ARN names a resource by. */
    record NamedResource(String accountId, String region, String id) {
    }

    /**
     * The resource of {@code kind}, such as {@code runtime} or {@code harness}, that an AgentCore ARN names, read from
     * the ARN alone. Empty when the value is no ARN, or names another service or another kind of resource.
     */
    static Optional<NamedResource> named(String arn, String kind) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException notAnArn) {
            return Optional.empty();
        }
        String prefix = kind + "/";
        if (!SERVICE.equals(parsed.service()) || !parsed.resource().startsWith(prefix)) {
            return Optional.empty();
        }
        return Optional.of(new NamedResource(parsed.accountId(), parsed.region(),
                parsed.resource().substring(prefix.length())));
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
