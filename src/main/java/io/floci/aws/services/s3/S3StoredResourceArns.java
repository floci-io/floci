package io.floci.aws.services.s3;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks S3 of the resources a request names: the tags it keeps on a general purpose bucket with ABAC enabled,
 * which the request-resources table's resource-tag keys for the bucket type take as their values
 * ({@code aws:ResourceTag/<key>}), and which an object has as its bucket's, the table giving it its bucket as its tag
 * parent ({@code tagParents}).
 */
@ApplicationScoped
public class S3StoredResourceArns implements StoredResourceArns {

    private final S3Service s3;

    @Inject
    public S3StoredResourceArns(S3Service s3) {
        this.s3 = s3;
    }

    @Override
    public String namespace() {
        return "s3";
    }

    /** A request names a bucket or an object by the name its ARN ends in: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(s3.storedTags(arn));
    }
}
