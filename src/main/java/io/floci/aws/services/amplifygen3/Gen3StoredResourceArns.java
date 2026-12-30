package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Resolves the stored tags of the resources of Amplify Gen 3 for IAM {@code aws:ResourceTag} conditions. */
@ApplicationScoped
public class Gen3StoredResourceArns implements StoredResourceArns {

    private final AmplifyGen3Service service;

    @Inject
    public Gen3StoredResourceArns(AmplifyGen3Service service) {
        this.service = service;
    }

    @Override
    public String namespace() {
        return AmplifyGen3Service.SERVICE;
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return AwsArnUtils.isArnFor(arn, AmplifyGen3Service.SERVICE)
                ? StoredResourceArns.withEmptyValues(service.storedTags(arn)) : Map.of();
    }
}
