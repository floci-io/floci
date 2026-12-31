package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.appconfig.model.ConfigurationProfile;
import io.floci.aws.services.appconfig.model.Deployment;
import io.floci.aws.services.appconfig.model.HostedConfigurationVersion;
import io.floci.aws.services.appconfig.model.Validator;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Runs the validators of a configuration profile over a hosted configuration version, for ValidateConfiguration and
 * before StartDeployment. They run outside {@link AppConfigService}'s lock, since a Lambda validator can take seconds
 * and can call AppConfig itself.
 */
@ApplicationScoped
public class ConfigurationValidators {

    private static final Logger LOG = Logger.getLogger(ConfigurationValidators.class);

    private final AppConfigService service;
    private final LambdaService lambdaService;
    private final ObjectMapper objectMapper;

    @Inject
    public ConfigurationValidators(AppConfigService service, LambdaService lambdaService, ObjectMapper objectMapper) {
        this.service = service;
        this.lambdaService = lambdaService;
        this.objectMapper = objectMapper;
    }

    /** Refuses the version of the profile that a validator of the profile refuses. */
    public void validateConfiguration(String applicationIdentifier, String profileIdentifier, String version) {
        ConfigurationProfile profile = service.profileIn(applicationIdentifier, profileIdentifier);
        // Floci does not read a configuration kept outside AppConfig.
        if (AppConfigService.HOSTED.equals(profile.getLocationUri())) {
            validate(profile, version);
        }
    }

    /** Starts the deployment once every validator of its profile accepts the version it deploys. */
    public Deployment startDeployment(String applicationIdentifier, String environmentIdentifier,
                                      Map<String, Object> request) {
        // What the request names is checked first, so a wrong one is refused before a function runs.
        String applicationId = service.resolveApplication(applicationIdentifier).getId();
        service.resolveEnvironment(applicationId, environmentIdentifier);
        ConfigurationProfile profile = service.resolveConfigurationProfile(
                applicationId, (String) request.get("ConfigurationProfileId"));
        service.getDeploymentStrategy((String) request.get("DeploymentStrategyId"));
        String version = (String) request.get("ConfigurationVersion");
        if (version != null && !version.isEmpty() && AppConfigService.HOSTED.equals(profile.getLocationUri())) {
            return service.startValidatedDeployment(applicationIdentifier, environmentIdentifier, request,
                    validate(profile, version));
        }
        return service.startDeployment(applicationIdentifier, environmentIdentifier, request);
    }

    private AppConfigService.ValidatedVersion validate(ConfigurationProfile profile, String selector) {
        HostedConfigurationVersion version = service.hostedVersion(profile, selector);
        List<Validator> validators = profile.getValidators();
        for (Validator validator : validators == null ? List.<Validator>of() : validators) {
            switch (validator.type()) {
                case Validator.JSON_SCHEMA -> JsonSchemaValidation.check(validator.content(), version.getContent());
                case Validator.LAMBDA -> invoke(validator.content(), version);
                default -> throw new IllegalStateException("Unknown validator type " + validator.type());
            }
        }
        return new AppConfigService.ValidatedVersion(profile.getId(), validators, version);
    }

    private void invoke(String functionArn, HostedConfigurationVersion version) {
        ObjectNode event = objectMapper.createObjectNode();
        event.put("applicationId", version.getApplicationId());
        event.put("configurationProfileId", version.getConfigurationProfileId());
        event.put("configurationVersion", Integer.toString(version.getVersionNumber()));
        event.put("content", Base64.getEncoder().encodeToString(version.getContent()));
        event.put("uri", AppConfigService.HOSTED);
        InvokeResult result;
        try {
            result = lambdaService.invokeArn(functionArn, event.toString().getBytes(StandardCharsets.UTF_8),
                    InvocationType.RequestResponse);
        } catch (AwsException | IllegalArgumentException e) {
            LOG.warnv("AppConfig validator {0} could not be invoked: {1}", functionArn, e.getMessage());
            throw refused(functionArn, e.getMessage());
        }
        if (result.getFunctionError() != null) {
            throw refused(functionArn, result.getPayload() == null
                    ? result.getFunctionError() : new String(result.getPayload(), StandardCharsets.UTF_8));
        }
    }

    private static AwsException refused(String functionArn, String cause) {
        return new AwsException("BadRequestException",
                "The configuration did not pass the Lambda validator " + functionArn + ": " + cause, 400);
    }
}
