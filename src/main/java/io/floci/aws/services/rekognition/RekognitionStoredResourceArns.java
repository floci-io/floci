package io.floci.aws.services.rekognition;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Rekognition of the resources a request names: a stream processor by the name it was created with,
 * which its ARN ends in, and the tags it keeps on a collection, which the request-resources table's resource-tag keys
 * for the collection type take as their values ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class RekognitionStoredResourceArns implements StoredResourceArns {

    private final RegionResolver regionResolver;
    private final RekognitionCollectionService collections;

    @Inject
    public RekognitionStoredResourceArns(RegionResolver regionResolver, RekognitionCollectionService collections) {
        this.regionResolver = regionResolver;
        this.collections = collections;
    }

    @Override
    public String namespace() {
        return "rekognition";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return "streamprocessor".equals(type) && names.size() == 1
                ? Optional.of(regionResolver.buildArn("rekognition", region, "streamprocessor/" + names.getFirst()))
                : Optional.empty();
    }

    /**
     * {@inheritDoc}
     *
     * <p>The tags of the caller's collection the ARN names, the ones it was created with; Rekognition keeps none on
     * its other kinds.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(collections.storedTags(arn));
    }
}
