package io.floci.aws.services.connect;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Amazon Connect of the resources a request names: the tags it keeps on an instance, which the
 * request-resources table's resource-tag keys for the type take as their values ({@code aws:ResourceTag/<key>}).
 * The table asks for a traffic distribution group or a data table to be found, which Floci does not serve, so there
 * is nothing to find.
 */
@ApplicationScoped
public class ConnectStoredResourceArns implements StoredResourceArns {

    private final ConnectService connect;

    @Inject
    public ConnectStoredResourceArns(ConnectService connect) {
        this.connect = connect;
    }

    @Override
    public String namespace() {
        return "connect";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(connect.storedTags(arn));
    }
}
