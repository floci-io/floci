package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks SageMaker of the resources a request names: the tags it keeps on a model, an endpoint
 * configuration, an endpoint, a training job, a processing job or a transform job, which the request-resources table's
 * resource-tag keys for those types take as their values ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class SageMakerStoredResourceArns implements StoredResourceArns {

    private final SageMakerService sageMaker;
    private final SageMakerDomainService domains;
    private final SageMakerProcessingService processingJobs;
    private final SageMakerTransformService transformJobs;

    @Inject
    public SageMakerStoredResourceArns(SageMakerService sageMaker, SageMakerDomainService domains,
                                       SageMakerProcessingService processingJobs,
                                       SageMakerTransformService transformJobs) {
        this.sageMaker = sageMaker;
        this.domains = domains;
        this.processingJobs = processingJobs;
        this.transformJobs = transformJobs;
    }

    @Override
    public String namespace() {
        return "sagemaker";
    }

    /** A request names a SageMaker resource by the name its ARN ends in: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Optional<String> resolveStoredArn(String arn) {
        return domains.resolveStoredArn(arn);
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "sagemaker")) {
            return Map.of();
        }
        if (processingJobs.supportsArn(arn)) {
            return StoredResourceArns.withEmptyValues(processingJobs.storedTags(arn));
        }
        if (transformJobs.supportsArn(arn)) {
            return StoredResourceArns.withEmptyValues(transformJobs.storedTags(arn));
        }
        return StoredResourceArns.withEmptyValues(domains.supportsArn(arn)
                ? domains.storedTags(arn) : sageMaker.storedTags(arn));
    }
}
