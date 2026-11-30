package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.TagHandler;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@link TagHandler} implementation for AppConfig.
 *
 * <p>Supported ARN formats:
 * <ul>
 *   <li>{@code arn:aws:appconfig:<region>:<account>:application/<appId>}
 *   <li>{@code arn:aws:appconfig:<region>:<account>:application/<appId>/environment/<envId>}
 *   <li>{@code arn:aws:appconfig:<region>:<account>:application/<appId>/configurationprofile/<profileId>}
 *   <li>{@code arn:aws:appconfig:<region>:<account>:deploymentstrategy/<strategyId>}
 *   <li>{@code arn:aws:appconfig:<region>:<account>:extension/<extensionId>}
 *   <li>{@code arn:aws:appconfig:<region>:<account>:extensionassociation/<associationId>}
 * </ul>
 * Application and environment tags are stored; every other recognized ARN shape above is
 * accepted (not rejected with a 400) but the tag call itself is a no-op - this satisfies callers
 * (e.g. Terraform's AWS provider) that read tags back after a write without erroring on a resource
 * type Floci doesn't yet persist tags for.
 */
@ApplicationScoped
public class AppConfigTagHandler implements TagHandler {

    private final AppConfigService service;

    @Inject
    public AppConfigTagHandler(AppConfigService service) {
        this.service = service;
    }

    @Override
    public String serviceKey() {
        return "appconfig";
    }

    @Override
    public String tagsBodyKey() {
        return "Tags";
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        ResourceRef ref = parseArn(arn);
        return switch (ref.type()) {
            case "application" -> service.getApplicationTags(ref.id());
            case "environment" -> service.getEnvironmentTags(ref.applicationId(), ref.id());
            case "configurationprofile" -> service.getConfigurationProfileTags(ref.applicationId(), ref.id());
            case "deploymentstrategy" -> service.getDeploymentStrategyTags(ref.id());
            default -> Map.of();
        };
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        ResourceRef ref = parseArn(arn);
        switch (ref.type()) {
            case "application" -> service.tagApplication(ref.id(), tags);
            case "environment" -> service.tagEnvironment(ref.applicationId(), ref.id(), tags);
            case "configurationprofile" -> service.tagConfigurationProfile(ref.applicationId(), ref.id(), tags);
            case "deploymentstrategy" -> service.tagDeploymentStrategy(ref.id(), tags);
            default -> { }
        }
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        ResourceRef ref = parseArn(arn);
        switch (ref.type()) {
            case "application" -> service.untagApplication(ref.id(), tagKeys);
            case "environment" -> service.untagEnvironment(ref.applicationId(), ref.id(), tagKeys);
            case "configurationprofile" -> service.untagConfigurationProfile(ref.applicationId(), ref.id(), tagKeys);
            case "deploymentstrategy" -> service.untagDeploymentStrategy(ref.id(), tagKeys);
            default -> { }
        }
    }

    private record ResourceRef(String type, String applicationId, String id) {}

    // The AppConfig resource types AWS documents as taggable that are NOT nested under
    // application/... (see e.g. the Tags property on AWS::AppConfig::DeploymentStrategy,
    // AWS::AppConfig::Extension, and AWS::AppConfig::ExtensionAssociation) - every other
    // taggable type (application, environment, configurationprofile) already nests under
    // application/ and is handled by the branch below.
    private static final Set<String> TOP_LEVEL_TYPES = Set.of("deploymentstrategy", "extension", "extensionassociation");

    private static ResourceRef parseArn(String arn) {
        // arn:aws:appconfig:<region>:<account>:<resource>
        String resource;
        try {
            resource = AwsArnUtils.parse(arn).resource();
        } catch (IllegalArgumentException e) {
            throw new AwsException("BadRequestException", "Invalid resource ARN: " + arn, 400);
        }
        String[] parts = resource.split("/");
        if (parts.length == 2 && TOP_LEVEL_TYPES.contains(parts[0])) {
            return new ResourceRef(parts[0], null, parts[1]);
        }
        if (parts.length >= 2 && "application".equals(parts[0])) {
            // application/<appId>
            if (parts.length == 2) return new ResourceRef("application", parts[1], parts[1]);
            // application/<appId>/environment/<envId>
            // application/<appId>/configurationprofile/<profileId>
            if (parts.length == 4) return new ResourceRef(parts[2], parts[1], parts[3]);
            // application/<appId>/environment/<envId>/deployment/<num>
            if (parts.length == 6) return new ResourceRef(parts[4], parts[1], parts[5]);
        }
        throw new AwsException("BadRequestException", "Invalid resource ARN: " + arn, 400);
    }
}
