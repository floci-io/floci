package io.floci.aws.core.common;

import java.util.Map;

/**
 * The tags the Resource Groups Tagging API's own store keeps for a resource: those a TagResources request wrote for an
 * ARN no service lists, so no service holds a record of it to keep them in, and those Glue and EventBridge write there
 * for their own resources. Looked up lazily by {@code IamConditionContextResolver} through
 * {@code Instance<TaggingStoreTags>}, so IAM never depends on that service directly.
 */
public interface TaggingStoreTags {

    /**
     * A copy of the tags applied to the resource {@code arn} names, stored in {@code accountId} and {@code region};
     * empty when none were applied.
     */
    Map<String, String> storedTags(String accountId, String region, String arn);
}
