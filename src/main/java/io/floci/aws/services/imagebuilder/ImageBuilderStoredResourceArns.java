package io.floci.aws.services.imagebuilder;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Resolves stored tags of EC2 Image Builder resources for IAM {@code aws:ResourceTag} conditions. */
@ApplicationScoped
public class ImageBuilderStoredResourceArns implements StoredResourceArns {

    private final ImageBuilderService service;
    private final ImageBuilderComponentService components;

    @Inject
    public ImageBuilderStoredResourceArns(ImageBuilderService service, ImageBuilderComponentService components) {
        this.service = service;
        this.components = components;
    }

    @Override
    public String namespace() {
        return ImageBuilderService.SERVICE;
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (ImageBuilderComponentService.isComponentArn(arn)) {
            return StoredResourceArns.withEmptyValues(components.storedTags(arn));
        }
        return AwsArnUtils.isArnFor(arn, ImageBuilderService.SERVICE)
                ? StoredResourceArns.withEmptyValues(service.storedTags(arn)) : Map.of();
    }
}
