package io.floci.aws.services.configservice;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks AWS Config of the resources a request names: the ARN the caller's config rule, configuration recorder
 * or conformance pack of the name a request gives is stored under, whose last part is the id Config minted for it,
 * which the name alone does not carry.
 */
@ApplicationScoped
public class ConfigStoredResourceArns implements StoredResourceArns {

    private final AwsConfigService config;

    @Inject
    public ConfigStoredResourceArns(AwsConfigService config) {
        this.config = config;
    }

    @Override
    public String namespace() {
        return "config";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        if (names.size() != 1 || names.getFirst() == null) {
            return Optional.empty();
        }
        return config.storedArn(type, region, names.getFirst()).filter(arn -> !arn.isBlank());
    }

    /**
     * {@inheritDoc}
     *
     * <p>The tags of the rule, aggregator, conformance pack or other resource the ARN names, as {@code
     * ListTagsForResource} reads them: under the lock the resource's tag changes hold, so a concurrent change is seen
     * whole or not at all, and none for a resource Config does not hold in the ARN's Region.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "config")) {
            return Map.of();
        }
        Map<String, String> found = new LinkedHashMap<>();
        try {
            for (Map<String, String> tag : config.listTagsForResource(AwsArnUtils.parse(arn).region(), arn)) {
                found.put(tag.get("Key"), tag.get("Value"));
            }
        } catch (AwsException expected) {
            // A resource the service does not hold has no stored tags for IAM to read.
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(found);
    }
}
