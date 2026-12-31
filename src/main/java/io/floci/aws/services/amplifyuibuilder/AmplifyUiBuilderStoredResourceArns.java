package io.floci.aws.services.amplifyuibuilder;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Resolves the stored tags of components, forms and themes for IAM {@code aws:ResourceTag} conditions. */
@ApplicationScoped
public class AmplifyUiBuilderStoredResourceArns implements StoredResourceArns {

    private final AmplifyUiBuilderService service;

    @Inject
    public AmplifyUiBuilderStoredResourceArns(AmplifyUiBuilderService service) {
        this.service = service;
    }

    @Override
    public String namespace() {
        return AmplifyUiBuilderService.SERVICE;
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return AwsArnUtils.isArnFor(arn, AmplifyUiBuilderService.SERVICE)
                ? StoredResourceArns.withEmptyValues(service.storedTags(arn)) : Map.of();
    }
}
