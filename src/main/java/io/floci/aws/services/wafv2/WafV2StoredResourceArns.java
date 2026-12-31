package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks WAF v2 of the resources a request names: the web ACL, IP set, regex pattern set or rule group an
 * update names by its {@code LockToken}, the one whose current token it is, which the request-resources table reads
 * through that member; and the tags it keeps on the resource an ARN names, which the table's resource-tag keys for the
 * type take as their values ({@code aws:ResourceTag/<key>}). There is nothing to find by name: a request naming a
 * resource by its {@code Name}, {@code Scope} and {@code Id} fills only the scope of its ARN, as the table reads it.
 */
@ApplicationScoped
public class WafV2StoredResourceArns implements StoredResourceArns {

    private static final String LOCK_TOKEN = "LockToken";

    private final WafV2Service wafV2;

    @Inject
    public WafV2StoredResourceArns(WafV2Service wafV2) {
        this.wafV2 = wafV2;
    }

    @Override
    public String namespace() {
        return "wafv2";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public List<String> through(String member, String value, String region) {
        return LOCK_TOKEN.equals(member) && value != null
                ? wafV2.lockHolder(value, region).map(List::of).orElse(List.of()) : List.of();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(wafV2.storedTags(arn));
    }
}
