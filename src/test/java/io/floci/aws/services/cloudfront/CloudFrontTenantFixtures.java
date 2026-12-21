package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.DistributionConfig;

import java.util.List;

/** Builds the {@code TenantConfig} of a multi-tenant distribution for tests. */
final class CloudFrontTenantFixtures {

    private CloudFrontTenantFixtures() {
    }

    /** A {@code TenantConfig} defining {@code parameters}. */
    static DistributionConfig.TenantConfig tenantConfig(DistributionConfig.ParameterDefinition... parameters) {
        DistributionConfig.TenantConfig tenantConfig = new DistributionConfig.TenantConfig();
        tenantConfig.setParameterDefinitions(List.of(parameters));
        return tenantConfig;
    }

    /** A string parameter named {@code name}, with {@code defaultValue} or none when it is null. */
    static DistributionConfig.ParameterDefinition parameter(String name, boolean required, String defaultValue) {
        DistributionConfig.StringSchema schema = new DistributionConfig.StringSchema();
        schema.setRequired(required);
        schema.setDefaultValue(defaultValue);
        DistributionConfig.ParameterDefinitionDetails details = new DistributionConfig.ParameterDefinitionDetails();
        details.setStringSchema(schema);
        DistributionConfig.ParameterDefinition definition = new DistributionConfig.ParameterDefinition();
        definition.setName(name);
        definition.setDefinition(details);
        return definition;
    }
}
