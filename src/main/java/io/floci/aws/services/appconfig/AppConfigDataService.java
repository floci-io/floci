package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.RegionScopedStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.appconfig.model.Application;
import io.floci.aws.services.appconfig.model.ConfigurationProfile;
import io.floci.aws.services.appconfig.model.ConfigurationSession;
import io.floci.aws.services.appconfig.model.Environment;
import io.floci.aws.services.appconfig.model.HostedConfigurationVersion;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@ApplicationScoped
public class AppConfigDataService {
    private static final Logger LOG = Logger.getLogger(AppConfigDataService.class);

    private final StorageBackend<String, ConfigurationSession> sessionStore;
    private final AppConfigService appConfigService;
    private final ObjectMapper objectMapper;
    private final RegionResolver regions;

    @Inject
    public AppConfigDataService(StorageFactory storageFactory, AppConfigService appConfigService,
                                ObjectMapper objectMapper, RegionResolver regions) {
        this.sessionStore = new RegionScopedStorage<>(storageFactory, regions,
                "appconfigdata", "appconfigdata-sessions.json", new TypeReference<>() {});
        this.appConfigService = appConfigService;
        this.objectMapper = objectMapper;
        this.regions = regions;
    }

    /**
     * The ARN of the configuration the caller's session of that token is on, in the Region, which IAM checks the
     * session's {@code GetLatestConfiguration} on; empty for a token that names no session.
     */
    public Optional<String> configurationArn(String token, String region) {
        return token == null ? Optional.empty() : sessionStore.get(token).map(session -> regions.buildArn("appconfig",
                region, "application/" + session.getApplicationId() + "/environment/" + session.getEnvironmentId()
                        + "/configuration/" + session.getConfigurationProfileId()));
    }

    public String startConfigurationSession(Map<String, Object> request) {
        String appId = (String) request.get("ApplicationIdentifier");
        String envId = (String) request.get("EnvironmentIdentifier");
        String profileId = (String) request.get("ConfigurationProfileIdentifier");

        requireIdentifier(appId, "ApplicationIdentifier");
        requireIdentifier(envId, "EnvironmentIdentifier");
        requireIdentifier(profileId, "ConfigurationProfileIdentifier");

        // Like AWS, each identifier is either the resource's ID or its name.
        Application application = appConfigService.resolveApplication(appId);
        Environment environment = appConfigService.resolveEnvironment(application.getId(), envId);
        ConfigurationProfile profile = appConfigService.resolveConfigurationProfile(application.getId(), profileId);
        appId = application.getId();
        envId = environment.getId();
        profileId = profile.getId();

        ConfigurationSession session = new ConfigurationSession();
        session.setId(UUID.randomUUID().toString());
        session.setApplicationId(appId);
        session.setEnvironmentId(envId);
        session.setConfigurationProfileId(profileId);
        int pollInterval = parsePollInterval(request.getOrDefault("RequiredMinimumPollIntervalInSeconds", 15));
        session.setRequiredMinimumPollIntervalInSeconds(pollInterval);
        session.setCurrentToken(UUID.randomUUID().toString());

        sessionStore.put(session.getCurrentToken(), session);
        LOG.infov("Started AppConfigData session {0} for app {1}, env {2}, profile {3}", session.getId(), appId, envId, profileId);
        return session.getCurrentToken();
    }

    private static int parsePollInterval(Object value) {
        if (!(value instanceof Number)) {
            throw invalidPollInterval();
        }
        try {
            long interval = new BigDecimal(value.toString()).longValueExact();
            if (interval < 15 || interval > 86400) {
                throw invalidPollInterval();
            }
            return (int) interval;
        } catch (NumberFormatException | ArithmeticException e) {
            throw invalidPollInterval();
        }
    }

    private static void requireIdentifier(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new AwsException("BadRequestException", name + " is required", 400);
        }
    }

    private static AwsException invalidPollInterval() {
        return new AwsException("BadRequestException",
                "RequiredMinimumPollIntervalInSeconds must be an integer between 15 and 86400", 400);
    }

    public ConfigurationData getLatestConfiguration(String token) {
        return getLatestConfiguration(token, null);
    }

    /** {@code accept} is the caller's Accept header: the AppConfig Agent asks for Ion to evaluate variant flags itself. */
    public ConfigurationData getLatestConfiguration(String token, String accept) {
        ConfigurationSession session = sessionStore.get(token)
                .orElseThrow(() -> new AwsException("BadRequestException", "Invalid configuration token", 400));
        synchronized (session) {
            if (!token.equals(session.getCurrentToken())) {
                throw new AwsException("BadRequestException", "Invalid configuration token", 400);
            }
            return pollConfiguration(session, token, accept);
        }
    }

    private ConfigurationData pollConfiguration(ConfigurationSession session, String token, String accept) {
        appConfigService.requireEnvironment(session.getApplicationId(), session.getEnvironmentId());

        int pollInterval = normalizePollInterval(session.getRequiredMinimumPollIntervalInSeconds());
        session.setRequiredMinimumPollIntervalInSeconds(pollInterval);

        String activeVersion = appConfigService.getActiveVersion(session.getEnvironmentId(), session.getConfigurationProfileId());
        
        HostedConfigurationVersion version = null;
        if (activeVersion != null && !activeVersion.equals(session.getLastConfigurationVersion())) {
            try {
                version = appConfigService.getHostedConfigurationVersion(session.getApplicationId(), session.getConfigurationProfileId(), Integer.parseInt(activeVersion));
                session.setLastConfigurationVersion(activeVersion);
            } catch (Exception e) {
                LOG.warnv("Active version {0} not found for session {1}", activeVersion, session.getId());
            }
        }

        // Generate next token
        String nextToken = UUID.randomUUID().toString();
        session.setCurrentToken(nextToken);
        sessionStore.delete(token); // Old token is invalid
        sessionStore.put(nextToken, session);

        byte[] content = new byte[0];
        String contentType = "application/octet-stream";
        if (version != null) {
            ConfigurationProfile profile = appConfigService.getConfigurationProfile(
                    session.getApplicationId(), session.getConfigurationProfileId());
            ResolvedContent resolved = resolveContent(profile, version, accept);
            content = resolved.bytes();
            contentType = resolved.contentType();
        }
        String versionLabel = (version != null) ? String.valueOf(version.getVersionNumber()) : "";

        return new ConfigurationData(content, contentType, versionLabel, nextToken,
                pollInterval);
    }

    public LegacyConfiguration getConfiguration(String application, String environment, String configuration,
                                                 String clientId, String clientVersion, String accept) {
        for (String identifier : new String[]{application, environment, configuration, clientId}) {
            requireIdentifier(identifier, "Configuration identifier or client_id");
            if (identifier.length() > 64) {
                throw new AwsException("BadRequestException", "Identifiers must not exceed 64 characters", 400);
            }
        }
        if (clientVersion != null && (clientVersion.isEmpty() || clientVersion.length() > 1024)) {
            throw new AwsException("BadRequestException", "Invalid client_configuration_version", 400);
        }
        Application app = appConfigService.resolveApplication(application);
        Environment env;
        try {
            env = appConfigService.resolveEnvironment(app.getId(), environment);
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            // AWS answers a missing environment as it does an undeployed one; an unknown application or
            // profile stays ResourceNotFoundException.
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
        ConfigurationProfile profile = appConfigService.resolveConfigurationProfile(app.getId(), configuration);
        String active = appConfigService.getActiveVersion(env.getId(), profile.getId());
        if (active == null) {
            throw new AwsException("BadRequestException", "No configuration is deployed", 400);
        }
        HostedConfigurationVersion version = appConfigService.getHostedConfigurationVersion(
                app.getId(), profile.getId(), hostedVersionNumber(active));
        if (active.equals(clientVersion)) {
            return new LegacyConfiguration(new byte[0], version.getContentType(), active);
        }
        ResolvedContent content = resolveContent(profile, version, accept);
        return new LegacyConfiguration(content.bytes(), content.contentType(), active);
    }

    /** A deployed version that is not a version number names no hosted configuration version. */
    private static int hostedVersionNumber(String deployedVersion) {
        try {
            return Integer.parseInt(deployedVersion);
        } catch (NumberFormatException e) {
            throw new AwsException("ResourceNotFoundException", "Hosted configuration version not found", 404);
        }
    }

    private ResolvedContent resolveContent(ConfigurationProfile profile, HostedConfigurationVersion version,
                                           String accept) {
        if (!"AWS.AppConfig.FeatureFlags".equals(profile.getType())) {
            return new ResolvedContent(version.getContent(), version.getContentType());
        }
        // As AWS does: a caller that accepts Ion gets variant flags whole, to evaluate against its own context.
        if (acceptsFeatureFlagIon(accept) && FeatureFlagIonEncoder.hasVariants(version.getContent(), objectMapper)) {
            byte[] ion = FeatureFlagIonEncoder.encode(version.getContent(), objectMapper);
            if (ion != null) {
                return new ResolvedContent(ion, FeatureFlagIonEncoder.CONTENT_TYPE);
            }
            LOG.warnv("Feature flag profile {0} has variants Floci cannot encode as Ion; returning the stored JSON",
                    profile.getId());
        }
        return new ResolvedContent(transformFeatureFlags(version.getContent(), objectMapper),
                version.getContentType());
    }

    static boolean acceptsFeatureFlagIon(String accept) {
        if (accept == null) {
            return false;
        }
        for (String range : accept.split(",")) {
            String[] parts = range.split(";");
            if (!"application/ion".equalsIgnoreCase(parts[0].trim())) {
                continue;
            }
            boolean featureFlags = false;
            boolean acceptable = true;
            for (int i = 1; i < parts.length; i++) {
                String[] parameter = parts[i].trim().split("=", 2);
                if (parameter.length != 2) {
                    continue;
                }
                String name = parameter[0].trim();
                String value = parameter[1].trim();
                if (name.equalsIgnoreCase("type")) {
                    featureFlags = "AWS.AppConfig.FeatureFlags".equalsIgnoreCase(parameterValue(value));
                } else if (name.equalsIgnoreCase("q")) {
                    acceptable = !value.matches("0(\\.0+)?");
                }
            }
            if (featureFlags && acceptable) {
                return true;
            }
        }
        return false;
    }

    /**
     * A media-type parameter value as RFC 9110 section 5.6.6 defines it: a token as is, or a quoted-string without its
     * DQUOTEs and with each quoted-pair read as the character after its backslash (section 5.6.4). {@code null} for a
     * quoted-string with no closing DQUOTE or with anything after it.
     */
    private static String parameterValue(String value) {
        if (!value.startsWith("\"")) {
            return value;
        }
        StringBuilder unquoted = new StringBuilder();
        boolean escaped = false;
        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if (escaped) {
                unquoted.append(c);
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                return i == value.length() - 1 ? unquoted.toString() : null;
            } else {
                unquoted.append(c);
            }
        }
        return null;
    }

    static byte[] transformFeatureFlags(byte[] content, ObjectMapper objectMapper) {
        if (content == null || content.length == 0) {
            return content;
        }
        try {
            JsonNode document = objectMapper.readTree(content);
            if (document == null || !document.isObject()) {
                return content;
            }
            JsonNode values = document.get("values");
            if (values == null || !values.isObject()) {
                return content;
            }

            ObjectNode retrieval = objectMapper.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = values.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                // Multi-variant feature flags require context evaluation and Amazon Ion output, which only a
                // caller that accepts Ion gets; preserve the stored bytes for any other.
                ObjectNode flag = retrievalFlag(entry.getValue());
                if (flag == null) {
                    return content;
                }
                retrieval.set(entry.getKey(), flag);
            }
            return objectMapper.writeValueAsBytes(retrieval);
        } catch (JacksonException e) {
            LOG.debugv(e, "Could not convert AppConfig feature flags to retrieval format");
            return content;
        }
    }

    /**
     * A basic flag's value in the retrieval-time format: only {@code enabled} if it is off, else its attributes too.
     * {@code null} for a flag with variants or one that is not a valid basic flag.
     */
    static ObjectNode retrievalFlag(JsonNode definition) {
        if (!definition.isObject() || definition.has("_variants")) {
            return null;
        }
        JsonNode enabled = definition.get("enabled");
        if (enabled == null || !enabled.isBoolean()) {
            return null;
        }
        if (!enabled.booleanValue(false)) {
            return JsonNodeFactory.instance.objectNode().put("enabled", false);
        }
        ObjectNode flag = (ObjectNode) definition.deepCopy();
        flag.remove("_createdAt");
        flag.remove("_updatedAt");
        return flag;
    }

    static int normalizePollInterval(int interval) {
        return interval >= 15 && interval <= 86400 ? interval : 15;
    }

    private record ResolvedContent(byte[] bytes, String contentType) {}

    public record LegacyConfiguration(byte[] content, String contentType, String configurationVersion) {}

    public record ConfigurationData(byte[] content, String contentType, String configurationVersion,
                                    String nextPollConfigurationToken, int nextPollIntervalInSeconds) {}
}
