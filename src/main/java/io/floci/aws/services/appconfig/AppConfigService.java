package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.RegionScopedStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.StorageOperations;
import io.floci.aws.services.appconfig.model.AccountSettings;
import io.floci.aws.services.appconfig.model.Application;
import io.floci.aws.services.appconfig.model.ConfigurationProfile;
import io.floci.aws.services.appconfig.model.Deployment;
import io.floci.aws.services.appconfig.model.DeploymentStrategy;
import io.floci.aws.services.appconfig.model.DeploymentSummary;
import io.floci.aws.services.appconfig.model.Environment;
import io.floci.aws.services.appconfig.model.HostedConfigurationVersion;
import io.floci.aws.services.appconfig.model.HostedConfigurationVersionSummary;
import io.floci.aws.services.appconfig.model.Monitor;
import io.floci.aws.services.appconfig.model.Validator;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageJson;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@ApplicationScoped
public class AppConfigService {
    private static final Logger LOG = Logger.getLogger(AppConfigService.class);
    private static final String READY_FOR_DEPLOYMENT = "ReadyForDeployment";

    private final RegionScopedStorage<Application> applicationStore;
    private final RegionScopedStorage<Environment> environmentStore;
    private final RegionScopedStorage<ConfigurationProfile> profileStore;
    private final RegionScopedStorage<DeploymentStrategy> strategyStore;
    private final StorageBackend<String, HostedConfigurationVersion> versionStore;
    private final StorageBackend<String, Deployment> deploymentStore;
    private final StorageBackend<String, String> activeConfigStore; // envId::profileId -> versionNumber
    private final HostedVersionIndex hostedVersionIndex;
    private final DeletionProtection deletionProtection;
    private final Clock clock;
    private final RegionResolver regions;
    private final Map<String, DeploymentPageToken> deploymentPageTokens = new ConcurrentHashMap<>();
    private static final int MAX_DEPLOYMENT_PAGE_TOKENS = 1000;
    static final String HOSTED = "hosted";
    private static final int MAX_MONITORS = 5;
    private static final int MAX_VERSION_LABEL_LENGTH = 64;
    private static final int MAX_ARN_LENGTH = 2048;
    private static final String APPLICATION_RESOURCE = "application/";
    private static final String STRATEGY_RESOURCE = "deploymentstrategy/";
    private static final String PREDEFINED_STRATEGY_PREFIX = "AppConfig.";
    private static final Pattern ROLE_ARN = Pattern.compile("arn:" + AwsArnUtils.PARTITION_REGEX + ":iam::\\d{12}:role/.*");

    @Inject
    public AppConfigService(StorageFactory storageFactory, RegionResolver regions) {
        this(storageFactory, regions, Clock.systemUTC());
    }

    AppConfigService(StorageFactory storageFactory, RegionResolver regions, Clock clock) {
        this.clock = clock;
        this.regions = regions;
        this.applicationStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-applications.json", new TypeReference<>() {});
        this.environmentStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-environments.json", new TypeReference<>() {});
        this.profileStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-profiles.json", new TypeReference<>() {});
        this.strategyStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-strategies.json", new TypeReference<>() {});
        this.versionStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-versions.json", new TypeReference<>() {});
        this.deploymentStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-deployments.json", new TypeReference<>() {});
        this.hostedVersionIndex = new HostedVersionIndex(regions, versionStore, deploymentStore,
                new RegionScopedStorage<>(storageFactory, regions, "appconfig",
                        "appconfig-last-version-numbers.json", new TypeReference<>() {}));
        this.activeConfigStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfig", "appconfig-active-configs.json", new TypeReference<>() {});
        this.deletionProtection = new DeletionProtection(
                new RegionScopedStorage<>(storageFactory, regions,
                        "appconfig", "appconfig-account-settings.json", new TypeReference<>() {}),
                new RegionScopedStorage<>(storageFactory, regions,
                        "appconfig", "appconfig-activity.json", new TypeReference<>() {}), clock);
    }

    // ──────────────────────────── Application ────────────────────────────

    public Application createApplication(Map<String, Object> request) {
        Map<String, String> tags = requestTags(request);
        Application app = new Application();
        app.setId(shortId(7));
        app.setName((String) request.get("Name"));
        app.setDescription((String) request.get("Description"));
        app.getTags().putAll(tags);
        applicationStore.put(app.getId(), app);
        return app;
    }

    public Application getApplication(String idOrName) {
        return resolveApplication(idOrName);
    }

    /** The application whose ID or name is {@code idOrName}. */
    public Application resolveApplication(String idOrName) {
        return application(idOrName)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Application not found", 404));
    }

    private Optional<Application> application(String idOrName) {
        return applicationStore.get(idOrName)
                .or(() -> uniqueNamed(listApplications().stream()
                        .filter(a -> idOrName.equals(a.getName())).toList(), "Application"));
    }

    public List<Application> listApplications() {
        return applicationStore.scan(k -> true);
    }

    public PaginatedResult<Application> listApplicationsPage(Integer maxResults, String nextToken) {
        String scope = "appconfig-applications:" + regions.getAccountId() + ":" + regions.getRegion();
        return pageAppConfigList(listApplications(), Application::getId, maxResults, nextToken, scope);
    }

    /** The application whose ID is exactly {@code applicationId}; GetApplication also takes a name. */
    public Optional<Application> findApplication(String applicationId) {
        return applicationStore.get(applicationId);
    }

    private Application requireApplicationById(String applicationId) {
        return applicationStore.get(applicationId)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Application not found", 404));
    }

    public synchronized void deleteApplication(String idOrName) {
        applicationStore.get(idOrName)
                .or(() -> listApplications().stream().filter(a -> idOrName.equals(a.getName())).findFirst())
                .ifPresent(application -> applicationStore.delete(application.getId()));
    }

    /**
     * Deletes the application whose ID is exactly {@code applicationId}; nothing happens when there
     * is no such application. Unlike {@link #deleteApplication}, it never falls back to a name, so a
     * CloudFormation delete of an application already deleted through the API leaves another
     * application named like its ID alone.
     */
    public synchronized void deleteApplicationById(String applicationId) {
        applicationStore.get(applicationId).ifPresent(application -> applicationStore.delete(applicationId));
    }

    /** Updates only the application fields present in an UpdateApplication request. */
    public synchronized Application updateApplication(String applicationIdentifier, Map<String, Object> request) {
        if (request.containsKey("Name") && !(request.get("Name") instanceof String)) {
            throw new AwsException("BadRequestException", "Name must be a string", 400);
        }
        if (request.containsKey("Description") && !(request.get("Description") instanceof String)) {
            throw new AwsException("BadRequestException", "Description must be a string", 400);
        }
        Application app = resolveApplication(applicationIdentifier);
        String name = request.containsKey("Name") ? (String) request.get("Name") : app.getName();
        String description = request.containsKey("Description")
                ? (String) request.get("Description") : app.getDescription();
        return updateApplication(app.getId(), name, description);
    }

    /**
     * Sets the name and description of the application whose ID is {@code applicationId}, as a
     * CloudFormation update of {@code AWS::AppConfig::Application} does: both are written, so a null
     * description clears it.
     */
    public synchronized Application updateApplication(String applicationId, String name, String description) {
        Application app = copy(requireApplicationById(applicationId));
        app.setName(name);
        app.setDescription(description);
        applicationStore.put(app.getId(), app);
        return app;
    }

    // ──────────────────────────── Environment ────────────────────────────

    public Environment createEnvironment(String applicationIdentifier, Map<String, Object> request) {
        List<Monitor> monitors = monitors(request.get("Monitors"));
        Map<String, String> tags = requestTags(request);
        String appId = resolveApplication(applicationIdentifier).getId();
        Environment env = new Environment();
        env.setId(shortId(7));
        env.setApplicationId(appId);
        env.setName((String) request.get("Name"));
        env.setDescription((String) request.get("Description"));
        env.setState(READY_FOR_DEPLOYMENT);
        env.setMonitors(monitors);
        env.getTags().putAll(tags);
        environmentStore.put(env.getId(), env);
        deletionProtection.created(env.getId());
        return env;
    }

    public synchronized Environment getEnvironment(String applicationIdentifier, String environmentIdentifier) {
        return withState(storedEnvironment(applicationIdentifier, environmentIdentifier));
    }

    /** Fails as {@link #getEnvironment} does when the environment does not exist, without deriving its state. */
    public void requireEnvironment(String applicationIdentifier, String environmentIdentifier) {
        storedEnvironment(applicationIdentifier, environmentIdentifier);
    }

    private Environment storedEnvironment(String applicationIdentifier, String environmentIdentifier) {
        String appId = resolveApplication(applicationIdentifier).getId();
        return resolveEnvironment(appId, environmentIdentifier);
    }

    /** {@link #withState(Environment, List)} over the environment's own deployments. */
    private Environment withState(Environment env) {
        String prefix = env.getApplicationId() + "::" + env.getId() + "::";
        return withState(env, deploymentStore.scan(key -> key.startsWith(prefix)));
    }

    /**
     * A copy of the environment whose State is the one AppConfig reports for it, which follows its
     * deployments: {@code Deploying} while one is deploying or baking, otherwise the outcome of the
     * latest one. AppConfig writes this State in CamelCase ({@code ReadyForDeployment},
     * {@code RolledBack}...) even though its API model lists the values in upper case, as the
     * deployment states are.
     */
    private Environment withState(Environment env, List<Deployment> deployments) {
        List<Deployment> current = deployments.stream().map(this::refreshDeployment).toList();
        String state = READY_FOR_DEPLOYMENT;
        if (current.stream().anyMatch(d -> "DEPLOYING".equals(d.getState()) || "BAKING".equals(d.getState()))) {
            state = "Deploying";
        } else {
            Optional<Deployment> latest = current.stream()
                    .max(Comparator.comparingInt(Deployment::getDeploymentNumber));
            if (latest.isPresent()) {
                state = switch (String.valueOf(latest.get().getState())) {
                    case "ROLLING_BACK" -> "RollingBack";
                    case "ROLLED_BACK" -> "RolledBack";
                    case "REVERTED" -> "Reverted";
                    default -> READY_FOR_DEPLOYMENT;
                };
            }
        }
        Environment answer = copy(env);
        answer.setState(state);
        return answer;
    }

    /**
     * Deletes the environment unless deletion protection, as {@code protectionCheck} asks for it, keeps it. A null
     * check leaves it to the account's setting.
     */
    public synchronized void deleteEnvironment(String applicationIdentifier, String environmentIdentifier,
                                               String protectionCheck) {
        Application application = resolveApplication(applicationIdentifier);
        Environment environment = resolveEnvironment(application.getId(), environmentIdentifier);
        deletionProtection.requireInactive(environment.getId(), "Environment " + environment.getName(), protectionCheck);
        removeEnvironment(application.getId(), environment.getId());
    }

    /**
     * Deletes the environment whose ID is exactly {@code environmentId}, with its deployments,
     * without resolving its application, which may already be deleted; nothing happens when there
     * is no such environment. The CloudFormation provisioner deletes environments this way: an
     * update that moves an environment to another application and removes the old one deletes that
     * application before the environment it displaced.
     */
    public synchronized void deleteEnvironmentById(String environmentId) {
        environmentStore.get(environmentId).ifPresent(env -> removeEnvironment(env.getApplicationId(), env.getId()));
    }

    private void removeEnvironment(String appId, String envId) {
        StorageOperations.deleteByPrefix(deploymentStore, appId + "::" + envId + "::");
        StorageOperations.deleteByPrefix(activeConfigStore, envId + "::");

        String deploymentScope = deploymentScope(appId, envId);
        deploymentPageTokens.entrySet().removeIf(entry -> entry.getValue().scope().equals(deploymentScope));
        environmentStore.delete(envId);
        deletionProtection.deleted(envId);
    }

    /** The environment of {@code appId} whose ID or name is {@code idOrName}. */
    public Environment resolveEnvironment(String appId, String idOrName) {
        // An exact ID always wins over another environment's name, and a direct lookup skips the scan.
        return environmentStore.get(idOrName)
                .filter(e -> appId.equals(e.getApplicationId()))
                .or(() -> uniqueNamed(listEnvironments(appId).stream()
                        .filter(e -> idOrName.equals(e.getName())).toList(), "Environment"))
                .orElseThrow(() -> environmentNotFound(appId, idOrName));
    }

    public List<Environment> listEnvironments(String applicationIdentifier) {
        String appId = resolveApplication(applicationIdentifier).getId();
        return environmentStore.scan(k -> true).stream()
                .filter(e -> e.getApplicationId().equals(appId))
                .toList();
    }

    public synchronized PaginatedResult<Environment> listEnvironmentsPage(String applicationIdentifier,
                                                                           Integer maxResults, String nextToken) {
        String appId = resolveApplication(applicationIdentifier).getId();
        String scope = "appconfig-environments:" + regions.getAccountId() + ":" + regions.getRegion() + ":" + appId;
        PaginatedResult<Environment> page = pageAppConfigList(listEnvironments(appId), Environment::getId,
                maxResults, nextToken, scope);
        // One scan of the application's deployments serves the whole page.
        Map<String, List<Deployment>> deployments = deploymentStore.scan(key -> key.startsWith(appId + "::")).stream()
                .filter(deployment -> deployment.getEnvironmentId() != null)
                .collect(Collectors.groupingBy(Deployment::getEnvironmentId));
        return new PaginatedResult<>(page.items().stream()
                .map(env -> withState(env, deployments.getOrDefault(env.getId(), List.of())))
                .toList(), page.nextToken());
    }

    /** The environment whose ID is exactly {@code environmentId}, in whichever application holds it. */
    public Optional<Environment> findEnvironment(String environmentId) {
        return environmentStore.get(environmentId);
    }

    /**
     * Sets the name, description and monitors of an environment, as a CloudFormation update of
     * {@code AWS::AppConfig::Environment} does: all three are written, so a null description or
     * monitor list clears it. The monitors are checked as CreateEnvironment checks them, before
     * anything is written. The answer carries the State that {@link #getEnvironment} reports.
     */
    public synchronized Environment updateEnvironment(String applicationId, String environmentId, String name,
                                                      String description, Object monitors) {
        List<Monitor> checked = monitors(monitors);
        Environment env = copy(environmentStore.get(environmentId)
                .filter(e -> applicationId.equals(e.getApplicationId()))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Environment not found", 404)));
        env.setName(name);
        env.setDescription(description);
        env.setMonitors(checked);
        environmentStore.put(env.getId(), env);
        return withState(env);
    }

    /** Updates only the environment fields present in an UpdateEnvironment request. */
    public synchronized Environment updateEnvironment(String applicationIdentifier, String environmentIdentifier,
                                                      JsonNode request) {
        Environment env = copy(environmentIn(applicationIdentifier, environmentIdentifier));
        updated(request, "Name", env::setName);
        updated(request, "Description", env::setDescription);
        if (request.hasNonNull("Monitors")) {
            for (JsonNode monitor : request.path("Monitors")) {
                if (!monitor.hasNonNull("AlarmRoleArn")) {
                    // UpdateEnvironment requires the role its model leaves optional.
                    throw SmithyValidationErrors.badRequest(SmithyValidationErrors.notNull("alarmRoleArn") + ".");
                }
            }
            env.setMonitors(monitors(entries(request.path("Monitors"))));
        }
        environmentStore.put(env.getId(), env);
        return withState(env);
    }

    /** The environment of an update; an unknown application is answered as the environment AWS did not find. */
    private Environment environmentIn(String applicationIdentifier, String environmentIdentifier) {
        String appId = application(applicationIdentifier).map(Application::getId)
                .orElseThrow(() -> environmentNotFound(applicationIdentifier, environmentIdentifier));
        return resolveEnvironment(appId, environmentIdentifier);
    }

    /** A list of structures of strings as {@link #monitors} and {@link #validators} read it. */
    private static List<Map<String, String>> entries(JsonNode list) {
        List<Map<String, String>> entries = new ArrayList<>();
        for (JsonNode item : list) {
            Map<String, String> entry = new HashMap<>();
            item.properties().forEach(member -> entry.put(member.getKey(), JsonNodes.asText(member.getValue(), null)));
            entries.add(entry);
        }
        return entries;
    }

    private static void updated(JsonNode request, String member, Consumer<String> setter) {
        if (request.hasNonNull(member)) {
            setter.accept(JsonNodes.asText(request.path(member)));
        }
    }

    private AwsException environmentNotFound(String applicationId, String environmentId) {
        return new AwsException("ResourceNotFoundException", "Environment with Application Id " + applicationId
                + " and Environment Id " + environmentId + " could not be found for account "
                + regions.getAccountId() + ".", 404);
    }

    private AwsException profileNotFound(String applicationId, String profileId) {
        return new AwsException("ResourceNotFoundException", "Configuration Profile with Application Id "
                + applicationId + " and Configuration Profile Id " + profileId + " could not be found for account "
                + regions.getAccountId() + ".", 404);
    }

    private static AwsException strategyNotFound(String id) {
        return new AwsException("ResourceNotFoundException",
                "DeploymentStrategy with Id " + id + " could not be found.", 404);
    }

    /** The request's Monitors, checked against the limits AWS documents for CreateEnvironment. */
    private static List<Monitor> monitors(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> entries) || entries.size() > MAX_MONITORS) {
            throw new AwsException("BadRequestException", "Monitors must be a list of at most " + MAX_MONITORS + " monitors", 400);
        }
        List<Monitor> result = new ArrayList<>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> monitor)
                    || !(monitor.get("AlarmArn") instanceof String alarmArn)
                    || alarmArn.isEmpty() || alarmArn.length() > MAX_ARN_LENGTH) {
                throw new AwsException("BadRequestException",
                        "Each monitor requires a string AlarmArn of 1 to " + MAX_ARN_LENGTH + " characters", 400);
            }
            Object role = monitor.get("AlarmRoleArn");
            if (role != null && (!(role instanceof String roleArn)
                    || roleArn.length() > MAX_ARN_LENGTH || !ROLE_ARN.matcher(roleArn).matches())) {
                throw new AwsException("BadRequestException", "AlarmRoleArn must be the ARN of an IAM role", 400);
            }
            result.add(new Monitor(alarmArn, (String) role));
        }
        return result;
    }

    // ──────────────────────────── Configuration Profile ────────────────────────────

    public ConfigurationProfile createConfigurationProfile(String applicationIdentifier, Map<String, Object> request) {
        String appId = resolveApplication(applicationIdentifier).getId();
        Map<String, String> tags = requestTags(request);
        List<Validator> validators = validators(request.get("Validators"));
        ConfigurationProfile profile = new ConfigurationProfile();
        profile.setId(shortId(7));
        profile.setApplicationId(appId);
        profile.setName((String) request.get("Name"));
        profile.setDescription((String) request.get("Description"));
        profile.setLocationUri((String) request.get("LocationUri"));
        String type = (String) request.get("Type");
        profile.setType(type == null && HOSTED.equals(profile.getLocationUri()) ? "AWS.Freeform" : type);
        profile.setRetrievalRoleArn((String) request.get("RetrievalRoleArn"));
        profile.setValidators(validators);
        setKmsKey(profile, (String) request.get("KmsKeyIdentifier"));
        profile.getTags().putAll(tags);
        profileStore.put(profile.getId(), profile);
        deletionProtection.created(profile.getId());
        return profile;
    }

    public ConfigurationProfile getConfigurationProfile(String applicationIdentifier, String profileIdentifier) {
        String appId = resolveApplication(applicationIdentifier).getId();
        return resolveConfigurationProfile(appId, profileIdentifier);
    }

    /** The configuration profile of {@code appId} whose ID or name is {@code idOrName}. */
    public ConfigurationProfile resolveConfigurationProfile(String appId, String idOrName) {
        return profileStore.get(idOrName)
                .filter(p -> appId.equals(p.getApplicationId()))
                .or(() -> uniqueNamed(listConfigurationProfiles(appId).stream()
                        .filter(p -> idOrName.equals(p.getName())).toList(), "Configuration profile"))
                .orElseThrow(() -> profileNotFound(appId, idOrName));
    }

    private static <T> Optional<T> uniqueNamed(List<T> matches, String resourceType) {
        if (matches.size() > 1) {
            throw new AwsException("BadRequestException",
                    resourceType + " name is ambiguous; use its ID.", 400);
        }
        return matches.stream().findFirst();
    }

    public List<ConfigurationProfile> listConfigurationProfiles(String applicationIdentifier) {
        String appId = resolveApplication(applicationIdentifier).getId();
        return profileStore.scan(k -> true).stream()
                .filter(p -> p.getApplicationId().equals(appId))
                .toList();
    }

    public PaginatedResult<ConfigurationProfile> listConfigurationProfilesPage(String applicationIdentifier,
                                                                                Integer maxResults, String nextToken) {
        String appId = resolveApplication(applicationIdentifier).getId();
        String scope = "appconfig-profiles:" + regions.getAccountId() + ":" + regions.getRegion() + ":" + appId;
        return pageAppConfigList(listConfigurationProfiles(appId), ConfigurationProfile::getId,
                maxResults, nextToken, scope);
    }

    /** The configuration profile whose ID is exactly {@code profileId}, in whichever application holds it. */
    public Optional<ConfigurationProfile> findConfigurationProfile(String profileId) {
        return profileStore.get(profileId);
    }

    /**
     * Sets every mutable property of a configuration profile, as a CloudFormation update of
     * {@code AWS::AppConfig::ConfigurationProfile} does: all are written, so one {@code properties} leaves out is
     * cleared.
     */
    public synchronized ConfigurationProfile replaceConfigurationProfile(String applicationId, String profileId,
                                                                         Map<String, Object> properties) {
        List<Validator> validators = validators(properties.get("Validators"));
        ConfigurationProfile profile = copy(profileStore.get(profileId)
                .filter(p -> applicationId.equals(p.getApplicationId()))
                .orElseThrow(() -> profileNotFound(applicationId, profileId)));
        profile.setName((String) properties.get("Name"));
        profile.setDescription((String) properties.get("Description"));
        profile.setRetrievalRoleArn((String) properties.get("RetrievalRoleArn"));
        profile.setValidators(validators);
        setKmsKey(profile, (String) properties.get("KmsKeyIdentifier"));
        profileStore.put(profile.getId(), profile);
        return profile;
    }

    /** Updates only the profile fields present in an UpdateConfigurationProfile request. */
    public synchronized ConfigurationProfile updateConfigurationProfile(String applicationIdentifier,
                                                                        String profileIdentifier, JsonNode request) {
        if (request.has("Type")) {
            throw new AwsException("BadRequestException",
                    "The Type of a configuration profile cannot be changed.", 400);
        }
        ConfigurationProfile profile = copy(profileIn(applicationIdentifier, profileIdentifier));
        updated(request, "Name", profile::setName);
        updated(request, "Description", profile::setDescription);
        updated(request, "RetrievalRoleArn", profile::setRetrievalRoleArn);
        updated(request, "KmsKeyIdentifier", identifier -> setKmsKey(profile, identifier));
        if (request.hasNonNull("Validators")) {
            profile.setValidators(validators(entries(request.path("Validators"))));
        }
        profileStore.put(profile.getId(), profile);
        return profile;
    }

    /** The profile of a request; an unknown application is answered as the profile AWS did not find. */
    ConfigurationProfile profileIn(String applicationIdentifier, String profileIdentifier) {
        String appId = application(applicationIdentifier).map(Application::getId)
                .orElseThrow(() -> profileNotFound(applicationIdentifier, profileIdentifier));
        return resolveConfigurationProfile(appId, profileIdentifier);
    }

    /** An empty identifier takes the customer managed key off the profile. */
    private void setKmsKey(ConfigurationProfile profile, String identifier) {
        if (identifier == null || identifier.isEmpty()) {
            profile.setKmsKeyIdentifier(null);
            profile.setKmsKeyArn(null);
            return;
        }
        profile.setKmsKeyIdentifier(identifier);
        String resource = identifier.startsWith("alias/") ? identifier : "key/" + identifier;
        profile.setKmsKeyArn(AwsArnUtils.looksLikeArn(identifier)
                ? identifier : regions.buildArn("kms", regions.getRegion(), resource));
    }

    /** The Validators of CreateConfigurationProfile or of a template; null when it gives none. */
    private static List<Validator> validators(Object value) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> entries)) {
            throw new AwsException("BadRequestException", "Validators must be a list", 400);
        }
        List<Validator> result = new ArrayList<>();
        for (Object entry : entries) {
            String path = "validators." + (result.size() + 1) + ".member.";
            if (!(entry instanceof Map<?, ?> validator) || !(validator.get("Type") instanceof String type)) {
                throw SmithyValidationErrors.badRequest(SmithyValidationErrors.notNull(path + "type"));
            }
            if (!(validator.get("Content") instanceof String content)) {
                throw SmithyValidationErrors.badRequest(SmithyValidationErrors.notNull(path + "content"));
            }
            result.add(new Validator(type, content));
        }
        return result.isEmpty() ? null : result;
    }

    /**
     * Deletes the profile unless it still has hosted configuration versions or deletion protection, as
     * {@code protectionCheck} asks for it, keeps it. A null check leaves it to the account's setting.
     */
    public synchronized void deleteConfigurationProfile(String applicationIdentifier, String profileIdentifier,
                                                        String protectionCheck) {
        String appId = resolveApplication(applicationIdentifier).getId();
        // Unlike deleteApplication (a single, unscoped ID), a profile is nested under an
        // application - a mismatched appId must not be able to delete another application's
        // profile just because its bare profileId is guessed/known. A profileId that doesn't
        // exist at all is still an idempotent no-op, matching deleteApplication's convention;
        // only an existing-but-wrongly-scoped one is rejected.
        ConfigurationProfile exactProfile = profileStore.get(profileIdentifier).orElse(null);
        ConfigurationProfile profile = exactProfile != null && appId.equals(exactProfile.getApplicationId())
                ? exactProfile
                : listConfigurationProfiles(appId).stream()
                    .filter(candidate -> profileIdentifier.equals(candidate.getName()))
                    .findFirst()
                    .orElse(null);
        if (profile == null && exactProfile != null) {
            throw new AwsException("ResourceNotFoundException",
                    "Configuration profile not found in this application", 404);
        }
        if (profile == null) {
            return;
        }
        String versions = appId + "::" + profile.getId() + "::";
        if (versionStore.keys().stream().anyMatch(key -> key.startsWith(versions))) {
            throw new AwsException("BadRequestException", "Cannot delete configuration profile " + profile.getId()
                    + " because there are still hosted configuration versions existing under it.", 400);
        }
        deletionProtection.requireInactive(profile.getId(), "Configuration profile " + profile.getName(),
                protectionCheck);
        removeConfigurationProfile(appId, profile.getId());
    }

    // ──────────────────────────── Account settings ────────────────────────────

    public synchronized AccountSettings getAccountSettings() {
        return deletionProtection.settings();
    }

    public synchronized AccountSettings updateAccountSettings(JsonNode request) {
        return deletionProtection.update(request);
    }

    /** Notes that a configuration was read through the environment and the profile, for deletion protection. */
    synchronized void configurationRead(String environmentId, String profileId) {
        if (environmentStore.get(environmentId).isPresent()) {
            deletionProtection.read(environmentId);
        }
        if (profileStore.get(profileId).isPresent()) {
            deletionProtection.read(profileId);
        }
    }

    /**
     * Deletes the configuration profile whose ID is exactly {@code profileId}, with its hosted
     * configuration versions, without resolving its application, which may already be deleted;
     * nothing happens when there is no such profile. The CloudFormation provisioner deletes profiles
     * this way: an update that moves a profile to another application and removes the old one
     * deletes that application before the profile it displaced.
     */
    public synchronized void deleteConfigurationProfileById(String profileId) {
        profileStore.get(profileId)
                .ifPresent(profile -> removeConfigurationProfile(profile.getApplicationId(), profile.getId()));
    }

    private void removeConfigurationProfile(String appId, String profileId) {
        // A hosted configuration version isn't independently addressable outside its profile's
        // lifecycle - cascade the delete so a caller can't still fetch versions for a profile
        // that's supposedly gone.
        StorageOperations.deleteByPrefix(versionStore, appId + "::" + profileId + "::");
        hostedVersionIndex.deleteProfile(appId, profileId);
        profileStore.delete(profileId);
        deletionProtection.deleted(profileId);
    }

    // ──────────────────────────── Hosted Configuration Version ────────────────────────────

    public HostedConfigurationVersion createHostedConfigurationVersion(
            String applicationIdentifier, String profileIdentifier, byte[] content, String contentType, String description) {
        return createHostedConfigurationVersion(applicationIdentifier, profileIdentifier, content, contentType,
                description, null);
    }

    public HostedConfigurationVersion createHostedConfigurationVersion(
            String applicationIdentifier, String profileIdentifier, byte[] content, String contentType,
            String description, Integer latestVersionNumber) {
        return createHostedConfigurationVersion(applicationIdentifier, profileIdentifier, content, contentType,
                description, latestVersionNumber, null);
    }

    public synchronized HostedConfigurationVersion createHostedConfigurationVersion(
            String applicationIdentifier, String profileIdentifier, byte[] content, String contentType,
            String description, Integer latestVersionNumber, String versionLabel) {
        String appId = resolveApplication(applicationIdentifier).getId();
        String profileId = resolveConfigurationProfile(appId, profileIdentifier).getId();
        String prefix = appId + "::" + profileId + "::";
        if (versionLabel != null) {
            validateNewVersionLabel(versionLabel);
        }
        int nextVersion = hostedVersionIndex.reserve(appId, profileId, latestVersionNumber, versionLabel);

        HostedConfigurationVersion version = new HostedConfigurationVersion();
        version.setApplicationId(appId);
        version.setConfigurationProfileId(profileId);
        version.setVersionNumber(nextVersion);
        version.setContent(content);
        version.setContentType(contentType);
        version.setDescription(description);
        version.setVersionLabel(versionLabel);

        versionStore.put(prefix + nextVersion, version);
        return version;
    }

    public HostedConfigurationVersion getHostedConfigurationVersion(String applicationIdentifier,
                                                                      String profileIdentifier,
                                                                      int versionNumber) {
        String appId = resolveApplication(applicationIdentifier).getId();
        String profileId = resolveConfigurationProfile(appId, profileIdentifier).getId();
        return versionStore.get(appId + "::" + profileId + "::" + versionNumber)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Hosted configuration version not found", 404));
    }

    public List<HostedConfigurationVersionSummary> listHostedConfigurationVersions(String applicationIdentifier,
                                                                                     String profileIdentifier) {
        String appId = resolveApplication(applicationIdentifier).getId();
        String profileId = resolveConfigurationProfile(appId, profileIdentifier).getId();
        String prefix = appId + "::" + profileId + "::";
        return versionStore.scan(k -> k.startsWith(prefix))
                .stream()
                .sorted(Comparator.comparingInt(HostedConfigurationVersion::getVersionNumber))
                .map(v -> {
                    HostedConfigurationVersionSummary s = new HostedConfigurationVersionSummary();
                    s.setApplicationId(v.getApplicationId());
                    s.setConfigurationProfileId(v.getConfigurationProfileId());
                    s.setVersionNumber(v.getVersionNumber());
                    s.setDescription(v.getDescription());
                    s.setContentType(v.getContentType());
                    s.setVersionLabel(v.getVersionLabel());
                    return s;
                })
                .toList();
    }

    public PaginatedResult<HostedConfigurationVersionSummary> listHostedConfigurationVersionsPage(
            String applicationIdentifier, String profileIdentifier, Integer maxResults, String nextToken) {
        return listHostedConfigurationVersionsPage(applicationIdentifier, profileIdentifier, maxResults, nextToken, null);
    }

    public PaginatedResult<HostedConfigurationVersionSummary> listHostedConfigurationVersionsPage(
            String applicationIdentifier, String profileIdentifier, Integer maxResults, String nextToken,
            String versionLabel) {
        String appId = resolveApplication(applicationIdentifier).getId();
        String profileId = resolveConfigurationProfile(appId, profileIdentifier).getId();
        String scope = "appconfig-hosted-versions:" + regions.getAccountId() + ":" + regions.getRegion()
                + ":" + appId + ":" + profileId;
        if (versionLabel != null) {
            validateVersionLabelLength(versionLabel);
        }
        List<HostedConfigurationVersionSummary> versions = listHostedConfigurationVersions(appId, profileId);
        if (versionLabel != null) {
            versions = versions.stream()
                    .filter(version -> matchesVersionLabel(version.getVersionLabel(), versionLabel))
                    .toList();
            String encodedLabel = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(versionLabel.getBytes(StandardCharsets.UTF_8));
            scope += "/label/" + encodedLabel;
        }
        return pageAppConfigList(versions,
                version -> String.format(Locale.ROOT, "%010d", version.getVersionNumber()),
                maxResults, nextToken, scope);
    }

    private static boolean isVersionNumber(String selector) {
        return !selector.isEmpty() && selector.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    /** The hosted version whose number or label is {@code selector}. */
    synchronized HostedConfigurationVersion hostedVersion(ConfigurationProfile profile, String selector) {
        return selectHostedVersion(profile, selector);
    }

    private HostedConfigurationVersion selectHostedVersion(ConfigurationProfile profile, String selector) {
        if (!isVersionNumber(selector)) {
            Optional<HostedConfigurationVersion> labeled = hostedVersionIndex.findLabel(
                    profile.getApplicationId(), profile.getId(), selector);
            if (labeled.isPresent()) {
                return labeled.get();
            }
        }
        return requireDeployedVersion(profile, selector);
    }

    HostedConfigurationVersion requireDeployedVersion(ConfigurationProfile profile, String storedVersion) {
        return findDeployedVersion(profile, storedVersion).orElseThrow(() ->
                new AwsException("ResourceNotFoundException", "Hosted configuration version not found", 404));
    }

    // Older deployments saved numeric selectors verbatim, including leading zeroes and a plus sign.
    private Optional<HostedConfigurationVersion> findDeployedVersion(ConfigurationProfile profile, String storedVersion) {
        try {
            int number = Integer.parseInt(storedVersion);
            return versionStore.get(profile.getApplicationId() + "::" + profile.getId() + "::" + number);
        } catch (NumberFormatException ignored) {
            // A legacy label alone cannot identify which version was deployed.
            return Optional.empty();
        }
    }

    private static void validateNewVersionLabel(String versionLabel) {
        validateVersionLabelLength(versionLabel);
        if (isVersionNumber(versionLabel) || versionLabel.contains("*")) {
            throw new AwsException("BadRequestException",
                    "VersionLabel must contain a non-numeric character and cannot contain an asterisk.", 400);
        }
    }

    private static void validateVersionLabelLength(String label) {
        if (label.isEmpty() || label.codePointCount(0, label.length()) > MAX_VERSION_LABEL_LENGTH) {
            throw new AwsException("BadRequestException", "VersionLabel must contain 1 to 64 characters.", 400);
        }
    }

    private static boolean matchesVersionLabel(String label, String filter) {
        if (label == null) {
            return false;
        }
        if (filter.endsWith("*")) {
            return label.startsWith(filter.substring(0, filter.length() - 1));
        }
        return label.equals(filter);
    }

    public synchronized void deleteHostedConfigurationVersion(String applicationIdentifier,
                                                  String profileIdentifier,
                                                  int versionNumber) {
        String appId = resolveApplication(applicationIdentifier).getId();
        String profileId = resolveConfigurationProfile(appId, profileIdentifier).getId();
        hostedVersionIndex.deleteVersion(appId, profileId, versionNumber);
    }

    // ──────────────────────────── Deployment Strategy ────────────────────────────

    public DeploymentStrategy createDeploymentStrategy(Map<String, Object> request) {
        Map<String, String> tags = requestTags(request);
        DeploymentStrategy strategy = new DeploymentStrategy();
        strategy.setId(shortId(7));
        strategy.setName((String) request.get("Name"));
        strategy.setDescription((String) request.get("Description"));
        strategy.setDeploymentDurationInMinutes((Integer) request.getOrDefault("DeploymentDurationInMinutes", 0));
        strategy.setGrowthFactor(((Number) request.getOrDefault("GrowthFactor", 100.0f)).floatValue());
        strategy.setFinalBakeTimeInMinutes((Integer) request.getOrDefault("FinalBakeTimeInMinutes", 0));
        strategy.setGrowthType((String) request.getOrDefault("GrowthType", "LINEAR"));
        strategy.setReplicateTo((String) request.getOrDefault("ReplicateTo", "NONE"));
        strategy.getTags().putAll(tags);
        strategyStore.put(strategy.getId(), strategy);
        return strategy;
    }

    public DeploymentStrategy getDeploymentStrategy(String id) {
        return findDeploymentStrategy(id)
                .orElseThrow(() -> strategyNotFound(id));
    }

    /** The predefined or stored deployment strategy whose ID is {@code id}. */
    private Optional<DeploymentStrategy> findDeploymentStrategy(String id) {
        DeploymentStrategy builtin = builtinStrategy(id);
        return builtin != null ? Optional.of(builtin) : strategyStore.get(id);
    }

    public List<DeploymentStrategy> listDeploymentStrategies() {
        // Real AWS's ListDeploymentStrategies includes the predefined strategies alongside
        // custom ones (confirmed via the API reference's own sample response) - the predefined
        // ones aren't in strategyStore at all (see getDeploymentStrategy's builtinStrategy check
        // above), so they need to be added explicitly here too.
        List<DeploymentStrategy> result = new ArrayList<>(List.of(
                builtinStrategy("AppConfig.AllAtOnce"),
                builtinStrategy("AppConfig.Linear50PercentEvery30Seconds"),
                builtinStrategy("AppConfig.Canary10Percent20Minutes")));
        result.addAll(strategyStore.scan(k -> true));
        return result;
    }

    public PaginatedResult<DeploymentStrategy> listDeploymentStrategiesPage(Integer maxResults, String nextToken) {
        String scope = "appconfig-strategies:" + regions.getAccountId() + ":" + regions.getRegion();
        return pageAppConfigList(listDeploymentStrategies(), DeploymentStrategy::getId,
                maxResults, nextToken, scope);
    }

    private static <T> PaginatedResult<T> pageAppConfigList(List<T> items, Function<T, String> cursorOf,
                                                              Integer maxResults, String nextToken,
                                                              String scope) {
        return Pagination.paginate(items, cursorOf, maxResults, nextToken,
                50, 50, 2048, "BadRequestException", scope, true);
    }

    /** Updates only the strategy fields present in an UpdateDeploymentStrategy request. */
    public synchronized DeploymentStrategy updateDeploymentStrategy(String id, JsonNode request) {
        if (id.startsWith(PREDEFINED_STRATEGY_PREFIX)) {
            throw new AwsException("BadRequestException",
                    "Cannot update predefined Deployment Strategy " + id, 400);
        }
        DeploymentStrategy strategy = strategyStore.get(id).orElseThrow(() -> strategyNotFound(id));
        return updateDeploymentStrategy(id,
                JsonNodes.asText(request.path("Description"), strategy.getDescription()),
                JsonNodes.asInt(request.path("DeploymentDurationInMinutes"), strategy.getDeploymentDurationInMinutes()),
                JsonNodes.asInt(request.path("FinalBakeTimeInMinutes"), strategy.getFinalBakeTimeInMinutes()),
                request.path("GrowthFactor").isNumber()
                        ? request.path("GrowthFactor").floatValue() : strategy.getGrowthFactor(),
                JsonNodes.asText(request.path("GrowthType"), strategy.getGrowthType()));
    }

    /**
     * Sets every mutable setting of a stored deployment strategy, as a CloudFormation update of
     * {@code AWS::AppConfig::DeploymentStrategy} does; its name and {@code ReplicateTo} are
     * create-only. The predefined strategies are not stored, so they are not found here.
     */
    public synchronized DeploymentStrategy updateDeploymentStrategy(String id, String description,
                                                                    int deploymentDurationInMinutes,
                                                                    int finalBakeTimeInMinutes, float growthFactor,
                                                                    String growthType) {
        DeploymentStrategy strategy = copy(strategyStore.get(id)
                .orElseThrow(() -> strategyNotFound(id)));
        strategy.setDescription(description);
        strategy.setDeploymentDurationInMinutes(deploymentDurationInMinutes);
        strategy.setFinalBakeTimeInMinutes(finalBakeTimeInMinutes);
        strategy.setGrowthFactor(growthFactor);
        strategy.setGrowthType(growthType);
        strategyStore.put(strategy.getId(), strategy);
        return strategy;
    }

    public synchronized void deleteDeploymentStrategy(String id) {
        // Predefined strategies aren't real stored resources (see builtinStrategy above) -
        // silently no-op'ing here would report success for a delete that did nothing, and the
        // "deleted" strategy would still show up in every subsequent Get/List call.
        if (builtinStrategy(id) != null) {
            throw new AwsException("BadRequestException",
                    "Predefined deployment strategy " + id + " cannot be deleted.", 400);
        }
        strategyStore.delete(id);
    }

    private static DeploymentStrategy builtinStrategy(String id) {
        return switch (id) {
            case "AppConfig.AllAtOnce" -> {
                DeploymentStrategy s = new DeploymentStrategy();
                s.setId(id); s.setName(id);
                s.setDescription("Quick");
                s.setDeploymentDurationInMinutes(0); s.setGrowthFactor(100f);
                s.setFinalBakeTimeInMinutes(10); s.setGrowthType("LINEAR");
                s.setReplicateTo("NONE");
                yield s;
            }
            case "AppConfig.Linear50PercentEvery30Seconds" -> {
                DeploymentStrategy s = new DeploymentStrategy();
                s.setId(id); s.setName(id);
                s.setDescription("Test/Demo");
                s.setDeploymentDurationInMinutes(1); s.setGrowthFactor(50f);
                s.setFinalBakeTimeInMinutes(1); s.setGrowthType("LINEAR");
                s.setReplicateTo("NONE");
                yield s;
            }
            case "AppConfig.Canary10Percent20Minutes" -> {
                DeploymentStrategy s = new DeploymentStrategy();
                s.setId(id); s.setName(id);
                s.setDescription("AWS Recommended");
                s.setDeploymentDurationInMinutes(20); s.setGrowthFactor(10f);
                s.setFinalBakeTimeInMinutes(10); s.setGrowthType("EXPONENTIAL");
                s.setReplicateTo("NONE");
                yield s;
            }
            default -> null;
        };
    }

    // ──────────────────────────── Deployment ────────────────────────────

    /**
     * Starts the deployment of what the validators accepted. They run outside this lock, so the profile's validators
     * and the version are compared with {@code validated} first, and a change since is a conflict.
     */
    synchronized Deployment startValidatedDeployment(String applicationIdentifier, String environmentIdentifier,
                                                     Map<String, Object> request, ValidatedVersion validated) {
        ConfigurationProfile profile = resolveConfigurationProfile(resolveApplication(applicationIdentifier).getId(),
                (String) request.get("ConfigurationProfileId"));
        if (!validated.isStill(profile, selectHostedVersion(profile, (String) request.get("ConfigurationVersion")))) {
            throw new AwsException("ConflictException",
                    "The configuration or its validators changed while they were being validated.", 409);
        }
        return startDeployment(applicationIdentifier, environmentIdentifier, request);
    }

    /** The version of a profile that the profile's validators accepted. A version number is never given twice. */
    record ValidatedVersion(String profileId, List<Validator> validators, HostedConfigurationVersion version) {

        boolean isStill(ConfigurationProfile profile, HostedConfigurationVersion current) {
            return profileId.equals(profile.getId())
                    && Objects.equals(validators, profile.getValidators())
                    && version.getVersionNumber() == current.getVersionNumber();
        }
    }

    public synchronized Deployment startDeployment(String applicationIdentifier,
                                                    String environmentIdentifier,
                                                    Map<String, Object> request) {
        String appId = resolveApplication(applicationIdentifier).getId();
        String envId = resolveEnvironment(appId, environmentIdentifier).getId();
        ConfigurationProfile profile = resolveConfigurationProfile(
                appId, (String) request.get("ConfigurationProfileId"));
        String profileId = profile.getId();
        String version = (String) request.get("ConfigurationVersion");
        String strategyId = (String) request.get("DeploymentStrategyId");

        DeploymentStrategy strategy = getDeploymentStrategy(strategyId);

        Deployment deployment = new Deployment();
        deployment.setApplicationId(appId);
        deployment.setEnvironmentId(envId);
        deployment.setConfigurationProfileId(profileId);
        deployment.setConfigurationName(profile.getName());
        deployment.setConfigurationLocationUri(profile.getLocationUri());
        if (HOSTED.equals(profile.getLocationUri())) {
            if (version == null || version.isEmpty()) {
                throw new AwsException("BadRequestException", "ConfigurationVersion is required.", 400);
            }
            HostedConfigurationVersion selected = selectHostedVersion(profile, version);
            if (version.equals(selected.getVersionLabel())) {
                version = Integer.toString(selected.getVersionNumber());
            }
            deployment.setVersionLabel(selected.getVersionLabel());
        }
        deployment.setConfigurationVersion(version);
        deployment.setDeploymentStrategyId(strategyId);
        deployment.setDeploymentDurationInMinutes(strategy.getDeploymentDurationInMinutes());
        deployment.setFinalBakeTimeInMinutes(strategy.getFinalBakeTimeInMinutes());
        deployment.setGrowthFactor(strategy.getGrowthFactor());
        deployment.setGrowthType(strategy.getGrowthType());
        int nextDeploymentNumber = deploymentStore.scan(key -> true).stream()
                .mapToInt(Deployment::getDeploymentNumber)
                .max()
                .orElse(0) + 1;
        deployment.setDeploymentNumber(nextDeploymentNumber);
        Instant started = clock.instant();
        deployment.setStartedAt(started.toString());
        deployment.setPercentageComplete(100.0f);
        deployment.setState(strategy.getFinalBakeTimeInMinutes() > 0 ? "BAKING" : "COMPLETE");
        if ("COMPLETE".equals(deployment.getState())) {
            deployment.setCompletedAt(started.toString());
        }
        deployment.setDescription((String) request.get("Description"));

        deploymentStore.put(appId + "::" + envId + "::" + deployment.getDeploymentNumber(), deployment);

        // Update active configuration
        activeConfigStore.put(envId + "::" + profileId, version);

        LOG.infov("Started deployment for app {0}, env {1}, profile {2}, version {3}. State: {4}",
                appId, envId, profileId, version, deployment.getState());
        return deployment;
    }

    public synchronized Deployment getDeployment(String applicationIdentifier,
                                    String environmentIdentifier,
                                    int deploymentNumber) {
        String appId = resolveApplication(applicationIdentifier).getId();
        String envId = resolveEnvironment(appId, environmentIdentifier).getId();
        Deployment deployment = deploymentStore.get(appId + "::" + envId + "::" + deploymentNumber)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Deployment not found", 404));
        return refreshDeployment(deployment);
    }

    public synchronized Deployment stopDeployment(String applicationIdentifier, String environmentIdentifier,
                                                   int deploymentNumber, boolean allowRevert) {
        Deployment deployment = copy(getDeployment(applicationIdentifier, environmentIdentifier, deploymentNumber));
        String state = deployment.getState();
        boolean completed = "COMPLETE".equals(state);
        if (!"DEPLOYING".equals(state) && !(allowRevert && ("BAKING".equals(state) || completed))) {
            throw new AwsException("BadRequestException", "The deployment cannot be stopped in its current state.", 400);
        }
        if (completed && (deployment.getCompletedAt() == null
                || clock.instant().isAfter(Instant.parse(deployment.getCompletedAt()).plus(Duration.ofHours(72))))) {
            throw new AwsException("BadRequestException",
                    "A completed deployment can only be reverted within 72 hours of its recorded completion.", 400);
        }
        List<Deployment> available = deploymentStore.scan(k -> true).stream()
                .filter(row -> deployment.getApplicationId().equals(row.getApplicationId()))
                .filter(row -> deployment.getEnvironmentId().equals(row.getEnvironmentId()))
                .filter(row -> deployment.getConfigurationProfileId().equals(row.getConfigurationProfileId()))
                .filter(row -> List.of("BAKING", "COMPLETE", "DEPLOYING").contains(row.getState()))
                .sorted(Comparator.comparingInt(Deployment::getDeploymentNumber).reversed())
                .toList();
        if (available.isEmpty() || available.getFirst().getDeploymentNumber() != deploymentNumber) {
            throw new AwsException("BadRequestException", "A newer deployment is active for this configuration.", 400);
        }
        Deployment previous = available.stream()
                .filter(row -> row.getDeploymentNumber() < deploymentNumber)
                .filter(row -> !"DEPLOYING".equals(row.getState()))
                .findFirst().orElse(null);
        if (previous != null) {
            ConfigurationProfile profile = resolveConfigurationProfile(
                    deployment.getApplicationId(), deployment.getConfigurationProfileId());
            String location = previous.getConfigurationLocationUri() != null
                    ? previous.getConfigurationLocationUri() : profile.getLocationUri();
            if (HOSTED.equals(location) && findDeployedVersion(profile, previous.getConfigurationVersion()).isEmpty()) {
                throw new AwsException("BadRequestException",
                        "The previous hosted configuration version is no longer available.", 400);
            }
        }
        String activeKey = deployment.getEnvironmentId() + "::" + deployment.getConfigurationProfileId();
        if (previous == null) {
            activeConfigStore.delete(activeKey);
        } else {
            activeConfigStore.put(activeKey, previous.getConfigurationVersion());
        }
        deployment.setState(completed ? "REVERTED" : "ROLLED_BACK");
        deployment.setPercentageComplete(0.0f);
        deploymentStore.put(deployment.getApplicationId() + "::" + deployment.getEnvironmentId()
                + "::" + deploymentNumber, deployment);
        return deployment;
    }

    private Deployment refreshDeployment(Deployment deployment) {
        if ("BAKING".equals(deployment.getState()) && deployment.getStartedAt() != null
                && deployment.getFinalBakeTimeInMinutes() != null) {
            Instant completed = Instant.parse(deployment.getStartedAt())
                    .plus(Duration.ofMinutes(deployment.getFinalBakeTimeInMinutes()));
            if (!clock.instant().isBefore(completed)) {
                deployment = copy(deployment);
                deployment.setState("COMPLETE");
                deployment.setCompletedAt(completed.toString());
                deploymentStore.put(deployment.getApplicationId() + "::" + deployment.getEnvironmentId()
                        + "::" + deployment.getDeploymentNumber(), deployment);
            }
        }
        return deployment;
    }

    public synchronized DeploymentPage listDeployments(String applicationIdentifier,
                                          String environmentIdentifier,
                                          Integer maxResults,
                                          String nextToken) {
        String appId = resolveApplication(applicationIdentifier).getId();
        String envId = resolveEnvironment(appId, environmentIdentifier).getId();
        int pageSize = maxResults == null ? 50 : maxResults;
        if (pageSize < 1 || pageSize > 50) {
            throw new AwsException("BadRequestException", "max_results must be between 1 and 50", 400);
        }

        String scope = deploymentScope(appId, envId);
        Integer afterDeploymentNumber = null;
        if (nextToken != null) {
            DeploymentPageToken token = deploymentPageTokens.get(nextToken);
            if (token == null || !token.scope().equals(scope)) {
                throw new AwsException("BadRequestException", "Invalid next_token", 400);
            }
            afterDeploymentNumber = token.lastDeploymentNumber();
        }

        List<Deployment> deployments = deploymentStore.scan(k -> true).stream()
                .filter(deployment -> appId.equals(deployment.getApplicationId()))
                .filter(deployment -> envId.equals(deployment.getEnvironmentId()))
                .sorted(Comparator.comparingInt(Deployment::getDeploymentNumber).reversed())
                .toList();

        int start = 0;
        if (afterDeploymentNumber != null) {
            while (start < deployments.size()
                    && deployments.get(start).getDeploymentNumber() >= afterDeploymentNumber) {
                start++;
            }
        }

        int end = Math.min(start + pageSize, deployments.size());
        List<DeploymentSummary> items = deployments.subList(start, end).stream()
                .map(this::toDeploymentSummary)
                .toList();
        String resultToken = null;
        if (end < deployments.size()) {
            resultToken = createDeploymentPageToken(scope,
                    items.get(items.size() - 1).getDeploymentNumber());
        } else if (nextToken != null) {
            deploymentPageTokens.remove(nextToken);
        }
        return new DeploymentPage(items, resultToken);
    }

    /**
     * The deployment with the profile name and strategy settings it recorded when it started, so changing
     * the profile or the strategy, or deleting the strategy, leaves them as they were. A deployment stored
     * before Floci recorded them reads them from the profile and the strategy while those exist. The type
     * is read from the profile.
     */
    private DeploymentSummary toDeploymentSummary(Deployment deployment) {
        deployment = refreshDeployment(deployment);
        DeploymentSummary summary = new DeploymentSummary();
        summary.setConfigurationProfileId(deployment.getConfigurationProfileId());
        summary.setConfigurationVersion(deployment.getConfigurationVersion());
        summary.setVersionLabel(deployment.getVersionLabel());
        summary.setDeploymentNumber(deployment.getDeploymentNumber());
        summary.setState(deployment.getState());
        summary.setConfigurationName(deployment.getConfigurationName());
        ConfigurationProfile profile = profileStore.get(deployment.getConfigurationProfileId()).orElse(null);
        if (profile != null) {
            if (deployment.getConfigurationName() == null) {
                summary.setConfigurationName(profile.getName());
            }
            summary.setType(profile.getType());
        }
        if (deployment.getDeploymentDurationInMinutes() != null) {
            summary.setDeploymentDurationInMinutes(deployment.getDeploymentDurationInMinutes());
            summary.setFinalBakeTimeInMinutes(deployment.getFinalBakeTimeInMinutes());
            summary.setGrowthFactor(deployment.getGrowthFactor());
            summary.setGrowthType(deployment.getGrowthType());
        } else {
            findDeploymentStrategy(deployment.getDeploymentStrategyId()).ifPresent(strategy -> {
                summary.setDeploymentDurationInMinutes(strategy.getDeploymentDurationInMinutes());
                summary.setFinalBakeTimeInMinutes(strategy.getFinalBakeTimeInMinutes());
                summary.setGrowthFactor(strategy.getGrowthFactor());
                summary.setGrowthType(strategy.getGrowthType());
            });
        }
        summary.setPercentageComplete(deployment.getPercentageComplete() != null
                ? deployment.getPercentageComplete() : "COMPLETE".equals(deployment.getState()) ? 100.0f : 0.0f);
        summary.setStartedAt(deployment.getStartedAt());
        summary.setCompletedAt(deployment.getCompletedAt());

        return summary;
    }

    private String createDeploymentPageToken(String scope, int lastDeploymentNumber) {
        while (deploymentPageTokens.size() >= MAX_DEPLOYMENT_PAGE_TOKENS) {
            deploymentPageTokens.keySet().stream().findFirst().ifPresent(deploymentPageTokens::remove);
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        deploymentPageTokens.put(token, new DeploymentPageToken(scope, lastDeploymentNumber));
        return token;
    }

    private String deploymentScope(String appId, String envId) {
        return regions.getAccountId() + "/" + regions.getRegion() + "/" + appId + "::" + envId;
    }

    private record DeploymentPageToken(String scope, int lastDeploymentNumber) {
    }

    public record DeploymentPage(List<DeploymentSummary> items, String nextToken) {
    }

    public synchronized String getActiveVersion(String envId, String profileId) {
        return activeConfigStore.get(envId + "::" + profileId).orElse(null);
    }

    // ──────────────────────────── Tags ────────────────────────────

    public Map<String, String> getApplicationTags(String appId) {
        return getApplication(appId).getTags();
    }

    /**
     * The ARN of the caller's application whose id or name is {@code idOrName} in the Region, as AppConfig Data finds
     * the application a session names; empty for none, or for a name two applications share, which AppConfig refuses.
     */
    public Optional<String> applicationArn(String idOrName, String region) {
        try {
            return Optional.of(regions.buildArn("appconfig", region,
                    APPLICATION_RESOURCE + resolveApplication(idOrName).getId()));
        } catch (AwsException e) {
            return Optional.empty();
        }
    }

    /**
     * The ARN of the caller's application, environment, configuration profile or configuration an ARN names in the
     * request's Region, each of its segments that names one by its name or its id written as that resource's id, as
     * AppConfig's handlers resolve a name; empty for another ARN, or one naming no resource the caller holds there.
     */
    public Optional<String> storedArn(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "appconfig")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String[] parts = parsed.resource().split("/", -1);
        if (!parsed.region().equals(regions.getRegion()) || !parsed.accountId().equals(regions.getAccountId())
                || parts.length < 2 || !"application".equals(parts[0])) {
            return Optional.empty();
        }
        try {
            String application = APPLICATION_RESOURCE + resolveApplication(parts[1]).getId();
            String appId = application.substring(APPLICATION_RESOURCE.length());
            String resource;
            if (parts.length == 2) {
                resource = application;
            } else if (parts.length == 4 && "environment".equals(parts[2])) {
                resource = application + "/environment/" + resolveEnvironment(appId, parts[3]).getId();
            } else if (parts.length == 4 && "configurationprofile".equals(parts[2])) {
                resource = application + "/configurationprofile/" + resolveConfigurationProfile(appId, parts[3]).getId();
            } else if (parts.length == 6 && "environment".equals(parts[2]) && "configuration".equals(parts[4])) {
                resource = application + "/environment/" + resolveEnvironment(appId, parts[3]).getId()
                        + "/configuration/" + resolveConfigurationProfile(appId, parts[5]).getId();
            } else {
                return Optional.empty();
            }
            return Optional.of(regions.buildArn("appconfig", parsed.region(), resource));
        } catch (AwsException notHeld) {
            return Optional.empty();
        }
    }

    /**
     * The tags of the application, environment, configuration profile or deployment strategy {@code arn} names by its
     * ids, read in the ARN's account and Region, which IAM gives a condition on a resource's tags; empty for any other
     * resource, or for one it does not hold.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "appconfig")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String id = parsed.resource().startsWith(APPLICATION_RESOURCE)
                ? parsed.resource().substring(APPLICATION_RESOURCE.length()) : "";
        if (parsed.resource().startsWith(STRATEGY_RESOURCE)) {
            String strategyId = parsed.resource().substring(STRATEGY_RESOURCE.length());
            return strategyStore.readInAccount(parsed.accountId(), parsed.region(), strategyId)
                    .filter(strategy -> strategyId.equals(strategy.getId()))
                    .map(DeploymentStrategy::getTags)
                    .orElse(Map.of());
        }
        String[] environmentPath = id.split("/", -1);
        if (environmentPath.length == 3 && "environment".equals(environmentPath[1])) {
            return storedEnvironmentTags(parsed, environmentPath[0], environmentPath[2]);
        }
        if (environmentPath.length == 3 && "configurationprofile".equals(environmentPath[1])) {
            String appId = environmentPath[0];
            String profileId = environmentPath[2];
            return profileStore.readInAccount(parsed.accountId(), parsed.region(), profileId)
                    .filter(profile -> profileId.equals(profile.getId()) && appId.equals(profile.getApplicationId()))
                    .map(ConfigurationProfile::getTags)
                    .orElse(Map.of());
        }
        if (id.isEmpty() || id.contains("/")) {
            return Map.of();
        }
        return applicationStore.readInAccount(parsed.accountId(), parsed.region(), id)
                .filter(app -> id.equals(app.getId()))
                .map(Application::getTags)
                .orElse(Map.of());
    }

    private Map<String, String> storedEnvironmentTags(AwsArnUtils.Arn arn, String appId, String envId) {
        return environmentStore.readInAccount(arn.accountId(), arn.region(), envId)
                .filter(env -> envId.equals(env.getId()) && appId.equals(env.getApplicationId()))
                .map(Environment::getTags)
                .orElse(Map.of());
    }

    public synchronized void tagApplication(String appId, Map<String, String> tags) {
        Application app = copy(getApplication(appId));
        app.getTags().putAll(tags);
        applicationStore.put(app.getId(), app);
    }

    public synchronized void untagApplication(String appId, List<String> tagKeys) {
        Application app = copy(getApplication(appId));
        tagKeys.forEach(app.getTags()::remove);
        applicationStore.put(app.getId(), app);
    }

    public Map<String, String> getEnvironmentTags(String appId, String envId) {
        return storedEnvironment(appId, envId).getTags();
    }

    public synchronized void tagEnvironment(String appId, String envId, Map<String, String> tags) {
        Environment env = copy(storedEnvironment(appId, envId));
        env.getTags().putAll(tags);
        environmentStore.put(env.getId(), env);
    }

    public synchronized void untagEnvironment(String appId, String envId, List<String> tagKeys) {
        Environment env = copy(storedEnvironment(appId, envId));
        tagKeys.forEach(env.getTags()::remove);
        environmentStore.put(env.getId(), env);
    }

    public Map<String, String> getConfigurationProfileTags(String appId, String profileId) {
        return getConfigurationProfile(appId, profileId).getTags();
    }

    public synchronized void tagConfigurationProfile(String appId, String profileId, Map<String, String> tags) {
        ConfigurationProfile profile = copy(getConfigurationProfile(appId, profileId));
        profile.getTags().putAll(tags);
        profileStore.put(profile.getId(), profile);
    }

    public synchronized void untagConfigurationProfile(String appId, String profileId, List<String> tagKeys) {
        ConfigurationProfile profile = copy(getConfigurationProfile(appId, profileId));
        tagKeys.forEach(profile.getTags()::remove);
        profileStore.put(profile.getId(), profile);
    }

    /** A stored deployment strategy's tags; a predefined strategy holds none. */
    public Map<String, String> getDeploymentStrategyTags(String id) {
        return strategyStore.get(id).map(DeploymentStrategy::getTags).orElseGet(() -> {
            getDeploymentStrategy(id);
            return Map.of();
        });
    }

    /** Tags a stored deployment strategy. A predefined one is AWS's own, so Floci keeps no tags for it. */
    public synchronized void tagDeploymentStrategy(String id, Map<String, String> tags) {
        DeploymentStrategy strategy = storedDeploymentStrategy(id);
        if (strategy != null) {
            strategy.getTags().putAll(tags);
            strategyStore.put(strategy.getId(), strategy);
        }
    }

    public synchronized void untagDeploymentStrategy(String id, List<String> tagKeys) {
        DeploymentStrategy strategy = storedDeploymentStrategy(id);
        if (strategy != null) {
            tagKeys.forEach(strategy.getTags()::remove);
            strategyStore.put(strategy.getId(), strategy);
        }
    }

    /** A copy of the stored strategy {@code id} to change, null for a predefined one; unknown ids are not found. */
    private DeploymentStrategy storedDeploymentStrategy(String id) {
        Optional<DeploymentStrategy> stored = strategyStore.get(id);
        if (stored.isEmpty()) {
            getDeploymentStrategy(id);
            return null;
        }
        return copy(stored.get());
    }

    /**
     * Sets the tags of the application whose ID is exactly {@code applicationId} to {@code tags},
     * removing any other key, as a CloudFormation create or update of {@code Tags} does; {@code tags}
     * is not null. Unlike {@link #tagApplication} (TagResource) it never falls back to a name, so tags
     * for an application already deleted through the API fail with ResourceNotFoundException rather
     * than land on another named like its ID.
     */
    public synchronized void setApplicationTags(String applicationId, Map<String, String> tags) {
        Application app = copy(requireApplicationById(applicationId));
        app.setTags(new HashMap<>(tags));
        applicationStore.put(app.getId(), app);
    }

    /**
     * A copy of a stored entity for a write to change and put back. The in-memory stores hand out the
     * stored instance itself, so changing it in place would change an entity a caller read earlier,
     * such as one a GetApplication is still serializing, under that caller. The models are plain
     * Jackson beans, as storage persists them, so a round trip copies every field.
     */
    private static <T> T copy(T entity) {
        return StorageJson.copy(entity);
    }

    private static Map<String, String> requestTags(Map<String, Object> request) {
        Object tags = request.get("Tags");
        if (tags == null) {
            return Map.of();
        }
        if (!(tags instanceof Map<?, ?> tagMap)) {
            throw new AwsException("BadRequestException", "Tags must be a map of strings", 400);
        }
        Map<String, String> result = new HashMap<>();
        for (Map.Entry<?, ?> tag : tagMap.entrySet()) {
            if (!(tag.getValue() instanceof String value)) {
                throw new AwsException("BadRequestException", "Tags must be a map of strings", 400);
            }
            result.put(String.valueOf(tag.getKey()), value);
        }
        return result;
    }

    private static String shortId(int length) {
        return UUID.randomUUID().toString().replace("-", "").substring(0, length);
    }
}
