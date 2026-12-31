package io.floci.aws.services.appintegrations;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Amazon AppIntegrations of the resources a request names: the data integration or application of the
 * name a create gives, which the request-resources table asks to be found, its ARN carrying the id AppIntegrations
 * mints; and the tags it keeps on an application, event or data integration, or data integration association, which the table's resource-tag keys for
 * the type take as their values ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class AppIntegrationsStoredResourceArns implements StoredResourceArns {

    private static final String DATA_INTEGRATION = "data-integration";
    private static final String APPLICATION = "application";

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
     * AppIntegrations stores no resource under a name a request fills an ARN with: the ARN of a data integration
     * or an application carries the id its requests name it by, as its handlers read it, so a name is never taken for one.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The data integration or application of the name a create gives, for the request the table finds it for
     * ({@code find}). Reads only.
     */
    @Override
    public Optional<String> findByMembers(String type, List<String> names, String region) {
        if (names.size() != 1 || names.getFirst() == null) {
            return Optional.empty();
        }
        return switch (type) {
            case DATA_INTEGRATION -> appIntegrations.findDataIntegration(names.getFirst(), region);
            case APPLICATION -> appIntegrations.findApplication(names.getFirst(), region);
            default -> Optional.empty();
        };
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(appIntegrations.storedTags(arn));
    }
}
