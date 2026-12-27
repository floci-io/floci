package io.floci.aws.services.resourcegroupstagging.model;

import java.util.List;

/**
 * How a resource's tags compare with the effective tag policy.
 *
 * @param noncompliantKeys the resource's tag keys with another capitalization than the policy's
 * @param keysWithNoncompliantValues the policy's keys the resource has with another capitalization or value
 * @param missingTagKeys the keys the policy requires on the type of resource that it does not have
 */
public record TagCompliance(List<String> noncompliantKeys, List<String> keysWithNoncompliantValues,
                            List<String> missingTagKeys) {

    public boolean compliant() {
        return noncompliantKeys.isEmpty() && keysWithNoncompliantValues.isEmpty() && missingTagKeys.isEmpty();
    }
}
