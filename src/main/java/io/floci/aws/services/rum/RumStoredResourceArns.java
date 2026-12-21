package io.floci.aws.services.rum;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks CloudWatch RUM of the resources a request names: the tags it keeps on an app monitor, which the
 * request-resources table's resource-tag keys for the type take as their values ({@code aws:ResourceTag/<key>}).
 * Only {@code PutRumEvents} names a monitor by its id, which the table asks to be found, and Floci does not serve it,
 * so there is nothing to find.
 */
@ApplicationScoped
public class RumStoredResourceArns implements StoredResourceArns {

    private final RumService rum;

    @Inject
    public RumStoredResourceArns(RumService rum) {
        this.rum = rum;
    }

    @Override
    public String namespace() {
        return "rum";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(rum.storedTags(arn));
    }
}
