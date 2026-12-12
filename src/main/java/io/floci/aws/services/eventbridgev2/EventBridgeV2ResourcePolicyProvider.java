package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class EventBridgeV2ResourcePolicyProvider implements ResourcePolicyProvider {

    private final EventBridgeV2Service service;
    private final ObjectMapper objectMapper;

    @Inject
    public EventBridgeV2ResourcePolicyProvider(EventBridgeV2Service service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        Optional<AwsArnUtils.Arn> parsed = ResourcePolicyProvider.regionalArn(resourceArn, "events");
        if (parsed.isEmpty() || EventBridgeV2Service.busName(resourceArn) == null) {
            return List.of();
        }
        return ResourcePolicyProvider.attached(objectMapper, resourceArn,
                service.resourcePolicy(resourceArn).orElse(null));
    }
}
