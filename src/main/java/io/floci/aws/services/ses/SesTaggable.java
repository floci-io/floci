package io.floci.aws.services.ses;

import io.floci.aws.services.ses.model.Tag;

import java.util.List;

/**
 * A domain whose resources the V2 tag endpoints address by ARN. Each method resolves the resource
 * in {@code region} and fails with that domain's {@code NotFoundException} when it is missing.
 */
interface SesTaggable {

    List<Tag> listTags(String name, String region);

    /**
     * The tags of the resource named {@code name} in {@code region} of {@code accountId}, read in place; empty when
     * there is none. Unlike {@link #listTags}, whose lookup moves a pre-multi-account entry into the caller's account,
     * it leaves the store as it is, as a read IAM makes before a request is allowed must.
     */
    List<Tag> storedTags(String name, String region, String accountId);

    void tag(String name, String region, List<Tag> newTags);

    void untag(String name, String region, List<String> tagKeys);
}
