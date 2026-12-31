package io.floci.aws.services.iot;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks AWS IoT of the resources a request names: the domain configuration a request names by its name alone,
 * and the tags it keeps on a policy, a topic rule, an authorizer, a domain configuration, a package or a package
 * version, types the Service Reference gives {@code aws:ResourceTag/<key>}, which the request-resources table's
 * resource-tag keys for the type take as their values.
 */
@ApplicationScoped
public class IotStoredResourceArns implements StoredResourceArns {

    private final IotService iot;
    private final IotAuthorizerService authorizers;
    private final IotDomainConfigurationService domainConfigurations;
    private final IotPackageService packages;

    @Inject
    public IotStoredResourceArns(IotService iot, IotAuthorizerService authorizers,
                                 IotDomainConfigurationService domainConfigurations, IotPackageService packages) {
        this.iot = iot;
        this.authorizers = authorizers;
        this.domainConfigurations = domainConfigurations;
        this.packages = packages;
    }

    @Override
    public String namespace() {
        return "iot";
    }

    /**
     * The domain configuration a request names by its name alone, whose ARN carries an id IoT minted; every other type
     * is named by the name or id its ARN carries.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return "domainconfiguration".equals(type) && names.size() == 1
                ? domainConfigurations.findArn(names.getFirst(), region) : Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        Map<String, String> tags = iot.storedTags(arn);
        if (tags.isEmpty()) {
            tags = authorizers.storedTags(arn);
        }
        if (tags.isEmpty()) {
            tags = domainConfigurations.storedTags(arn);
        }
        if (tags.isEmpty()) {
            tags = packages.storedTags(arn);
        }
        return StoredResourceArns.withEmptyValues(tags);
    }
}
