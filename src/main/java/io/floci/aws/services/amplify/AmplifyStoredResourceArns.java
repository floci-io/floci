package io.floci.aws.services.amplify;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Resolves the stored tags of Amplify apps, branches and webhooks for IAM {@code aws:ResourceTag} conditions. */
@ApplicationScoped
public class AmplifyStoredResourceArns implements StoredResourceArns {

    private final AmplifyService amplify;
    private final RegionResolver regionResolver;

    @Inject
    public AmplifyStoredResourceArns(AmplifyService amplify, RegionResolver regionResolver) {
        this.amplify = amplify;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return AmplifyService.SERVICE;
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, AmplifyService.SERVICE)
                || !AwsArnUtils.parse(arn).accountId().equals(regionResolver.getAccountId())) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(amplify.storedTags(arn));
    }
}
