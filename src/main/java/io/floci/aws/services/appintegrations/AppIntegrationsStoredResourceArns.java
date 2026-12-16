package io.floci.aws.services.appintegrations;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Amazon AppIntegrations of the resources a request names: the data integration of the name
 * {@code CreateDataIntegration} gives, which the request-resources table asks to be found, its ARN carrying the id
 * AppIntegrations mints; and the tags it keeps on an event or data integration, which the table's resource-tag keys
 * for the type take as their values ({@code aws:ResourceTag/<key>}). Floci serves no applications, so there is no
 * application to find.
 */
@ApplicationScoped
public class AppIntegrationsStoredResourceArns implements StoredResourceArns {

    private static final String DATA_INTEGRATION = "data-integration";

    private final AppIntegrationsService appIntegrations;

    @Inject
    public AppIntegrationsStoredResourceArns(AppIntegrationsService appIntegrations) {
        this.appIntegrations = appIntegrations;
    }

    @Override
    public String namespace() {
        return AppIntegrationsService.SERVICE;
    }

    /**
     * AppIntegrations stores no resource under a name a request fills an ARN with: a data integration's ARN carries the
     * id its requests name it by, as its handlers read it, so a name is never taken for one.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The data integration of the name {@code CreateDataIntegration} gives, for the request the table finds it for
     * ({@code find}). Reads only.
     */
    @Override
    public Optional<String> findByMembers(String type, List<String> names, String region) {
        if (!DATA_INTEGRATION.equals(type) || names.size() != 1 || names.getFirst() == null) {
            return Optional.empty();
        }
        return appIntegrations.findDataIntegration(names.getFirst(), region);
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(appIntegrations.storedTags(arn));
    }
}
