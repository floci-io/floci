package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Amazon MWAA of the resources a request names: the tags it keeps on an environment, which the
 * request-resources table's resource-tag keys for the type take as their values ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class MwaaStoredResourceArns implements StoredResourceArns {

    private final MwaaService mwaa;

    @Inject
    public MwaaStoredResourceArns(MwaaService mwaa) {
        this.mwaa = mwaa;
    }

    @Override
    public String namespace() {
        return "airflow";
    }

    /** A request names an environment by the name its ARN ends in: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(mwaa.storedTags(arn));
    }
}
