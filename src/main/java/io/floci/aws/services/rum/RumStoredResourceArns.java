package io.floci.aws.services.rum;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks CloudWatch RUM of the resources a request names: the app monitor {@code PutRumEvents} names by its
 * id, which the request-resources table asks to be found, its ARN carrying the name; and the tags RUM keeps on an app
 * monitor, which the table's resource-tag keys for the type take as their values ({@code aws:ResourceTag/<key>}).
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

    /** The app monitor of the id {@code PutRumEvents} gives. Reads only. */
    @Override
    public Optional<String> findByMembers(String type, List<String> names, String region) {
        if (names.size() != 1 || names.getFirst() == null) {
            return Optional.empty();
        }
        return rum.findAppMonitorArn(region, names.getFirst());
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(rum.storedTags(arn));
    }
}
