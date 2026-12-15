package io.floci.aws.services.msk;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Amazon MSK of the resources a request names: the tags it keeps on a cluster, which the
 * request-resources table's resource-tag keys for the type take as their values ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class MskStoredResourceArns implements StoredResourceArns {

    private final MskService msk;

    @Inject
    public MskStoredResourceArns(MskService msk) {
        this.msk = msk;
    }

    @Override
    public String namespace() {
        return "kafka";
    }

    /** A request names a cluster or a configuration by its ARN: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(msk.storedTags(arn));
    }
}
