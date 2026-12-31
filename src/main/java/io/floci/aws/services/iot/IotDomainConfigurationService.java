package io.floci.aws.services.iot;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iot.model.IotDomainConfiguration;
import io.floci.aws.services.iot.model.IotDomainConfiguration.AuthorizerConfig;
import io.floci.aws.services.iot.model.IotDomainConfiguration.ClientCertificateConfig;
import io.floci.aws.services.iot.model.IotDomainConfiguration.ServerCertificateConfig;
import io.floci.aws.services.iot.model.IotDomainConfiguration.ServerCertificateSummary;
import io.floci.aws.services.iot.model.IotDomainConfiguration.TlsConfig;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * AWS IoT Core domain configurations: the control-plane records behind a custom domain. A new
 * configuration is ENABLED and CUSTOMER_MANAGED, exactly as AWS creates it; nothing here changes
 * where the emulator's broker listens. The four configurations AWS gives every account for its
 * default endpoints exist here as well, seeded on first use in a region.
 */
@ApplicationScoped
public class IotDomainConfigurationService {

    static final String DEFAULT_SECURITY_POLICY = "IoTSecurityPolicy_TLS13_1_2_2022_10";

    private static final Pattern NAME_PATTERN = Pattern.compile("[\\w.-]{1,128}");
    private static final Set<String> SERVICE_TYPES = Set.of("DATA", "CREDENTIAL_PROVIDER", "JOBS");
    private static final Set<String> STATUSES = Set.of("ENABLED", "DISABLED");
    private static final Set<String> AUTHENTICATION_TYPES =
            Set.of("CUSTOM_AUTH_X509", "CUSTOM_AUTH", "AWS_X509", "AWS_SIGV4", "DEFAULT");
    private static final Set<String> APPLICATION_PROTOCOLS = Set.of("SECURE_MQTT", "MQTT_WSS", "HTTPS", "DEFAULT");
    /** The AWS-managed configurations every account has, with their service types. */
    private static final Map<String, String> AWS_MANAGED = Map.of(
            "iot:Data-ATS", "DATA",
            "iot:Data", "DATA",
            "iot:CredentialProvider", "CREDENTIAL_PROVIDER",
            "iot:Jobs", "JOBS");

    private final StorageBackend<String, IotDomainConfiguration> store;
    private final RegionResolver regionResolver;
    private final EmulatorConfig config;
    private final TlsCertificateManager certificateManager;
    private final Clock clock;
    /**
     * Guards every read-modify-write on the store: the duplicate check and store of a create, the
     * seeding of the AWS-managed configurations, and the update, delete and tag paths, which all
     * read a record, change it and write it back. Without it two overlapping writers lose updates.
     */
    private final Object lock = new Object();

    @Inject
    public IotDomainConfigurationService(StorageFactory storageFactory, RegionResolver regionResolver,
                                         EmulatorConfig config, TlsCertificateManager certificateManager) {
        this(storageFactory.create("iot", "iot-domain-configurations.json",
                new TypeReference<Map<String, IotDomainConfiguration>>() {}), regionResolver, config, certificateManager);
    }

    IotDomainConfigurationService(StorageBackend<String, IotDomainConfiguration> store, RegionResolver regionResolver,
                                  EmulatorConfig config, TlsCertificateManager certificateManager) {
        this(store, regionResolver, config, certificateManager, Clock.systemUTC());
    }

    IotDomainConfigurationService(StorageBackend<String, IotDomainConfiguration> store, RegionResolver regionResolver,
                                  EmulatorConfig config, TlsCertificateManager certificateManager, Clock clock) {
        this.store = store;
        this.regionResolver = regionResolver;
        this.config = config;
        this.certificateManager = certificateManager;
        this.clock = clock;
    }

    public IotDomainConfiguration createDomainConfiguration(String name, JsonNode request, String region) {
        if (name == null || !NAME_PATTERN.matcher(name).matches()) {
            throw invalid("Invalid domain configuration name: " + name);
        }
        String key = key(region, name);
        JsonNode body = request == null ? JsonNodeFactory.instance.objectNode() : request;
        String domainName = text(body, "domainName");
        List<String> certificateArns = textList(body, "serverCertificateArns");
        if (certificateArns.size() > 1) {
            throw invalid("serverCertificateArns can hold at most one certificate");
        }
        if (domainName != null && certificateArns.isEmpty()) {
            throw invalid("A server certificate is required for a customer-managed domain");
        }

        IotDomainConfiguration configuration = new IotDomainConfiguration();
        configuration.setDomainConfigurationName(name);
        configuration.setDomainConfigurationArn(arn(name, region));
        configuration.setDomainName(domainName);
        configuration.setServiceType(enumValue(body, "serviceType", SERVICE_TYPES, "DATA"));
        configuration.setDomainConfigurationStatus("ENABLED");
        // A configuration without a domain name describes the account's default endpoint on AWS.
        configuration.setDomainType(domainName == null ? "ENDPOINT" : "CUSTOMER_MANAGED");
        configuration.setServerCertificates(certificateArns.stream()
                .map(arn -> new ServerCertificateSummary(arn, "VALID", null))
                .toList());
        configuration.setValidationCertificateArn(text(body, "validationCertificateArn"));
        configuration.setAuthorizerConfig(parseAuthorizerConfig(body.path("authorizerConfig")));
        configuration.setTlsConfig(parseTlsConfig(body.path("tlsConfig")));
        configuration.setServerCertificateConfig(parseServerCertificateConfig(body.path("serverCertificateConfig")));
        configuration.setAuthenticationType(enumValue(body, "authenticationType", AUTHENTICATION_TYPES, null));
        configuration.setApplicationProtocol(enumValue(body, "applicationProtocol", APPLICATION_PROTOCOLS, null));
        configuration.setClientCertificateConfig(parseClientCertificateConfig(body.path("clientCertificateConfig")));
        configuration.setTags(parseTags(body.path("tags")));
        configuration.setLastStatusChangeDate(clock.instant());
        synchronized (lock) {
            if (store.get(key).isPresent()) {
                throw new AwsException("ResourceAlreadyExistsException",
                        "Domain configuration already exists: " + name, 409);
            }
            store.put(key, configuration);
        }
        // Outside the lock: the reissue blocks until the HTTPS listener has switched certificates.
        if (domainName != null) {
            certificateManager.ensureHost(domainName);
        }
        return configuration;
    }

    public IotDomainConfiguration describeDomainConfiguration(String name, String region) {
        seedAwsManaged(region);
        return store.get(key(region, name)).orElseThrow(() -> new AwsException("ResourceNotFoundException",
                "Domain configuration not found: " + name, 404));
    }

    public IotDomainConfiguration updateDomainConfiguration(String name, JsonNode request, String region) {
        JsonNode body = request == null ? JsonNodeFactory.instance.objectNode() : request;
        // Parse and validate everything before touching the stored record, so a bad value changes nothing.
        String status = enumValue(body, "domainConfigurationStatus", STATUSES, null);
        String authenticationType = enumValue(body, "authenticationType", AUTHENTICATION_TYPES, null);
        String applicationProtocol = enumValue(body, "applicationProtocol", APPLICATION_PROTOCOLS, null);
        AuthorizerConfig authorizerConfig = parseAuthorizerConfig(body.path("authorizerConfig"));
        boolean removeAuthorizerConfig = JsonNodes.asBoolean(body.path("removeAuthorizerConfig"), false);
        TlsConfig tlsConfig = present(body.path("tlsConfig")) ? parseTlsConfig(body.path("tlsConfig")) : null;
        ServerCertificateConfig serverCertificateConfig = present(body.path("serverCertificateConfig"))
                ? parseServerCertificateConfig(body.path("serverCertificateConfig")) : null;
        ClientCertificateConfig clientCertificateConfig = parseClientCertificateConfig(body.path("clientCertificateConfig"));

        synchronized (lock) {
            IotDomainConfiguration configuration = describeDomainConfiguration(name, region);
            if (authorizerConfig != null) {
                configuration.setAuthorizerConfig(authorizerConfig);
            }
            if (removeAuthorizerConfig) {
                configuration.setAuthorizerConfig(null);
            }
            if (status != null && !status.equals(configuration.getDomainConfigurationStatus())) {
                configuration.setDomainConfigurationStatus(status);
                configuration.setLastStatusChangeDate(clock.instant());
            }
            if (tlsConfig != null) {
                configuration.setTlsConfig(tlsConfig);
            }
            if (serverCertificateConfig != null) {
                configuration.setServerCertificateConfig(serverCertificateConfig);
            }
            if (authenticationType != null) {
                configuration.setAuthenticationType(authenticationType);
            }
            if (applicationProtocol != null) {
                configuration.setApplicationProtocol(applicationProtocol);
            }
            if (clientCertificateConfig != null) {
                configuration.setClientCertificateConfig(clientCertificateConfig);
            }
            store.put(key(region, name), configuration);
            return configuration;
        }
    }

    /** AWS refuses to delete an ENABLED configuration, and never deletes an AWS-managed one. */
    public void deleteDomainConfiguration(String name, String region) {
        synchronized (lock) {
            IotDomainConfiguration configuration = describeDomainConfiguration(name, region);
            if ("AWS_MANAGED".equals(configuration.getDomainType())) {
                throw invalid("Domain configuration " + name + " is managed by AWS and cannot be deleted");
            }
            if ("ENABLED".equals(configuration.getDomainConfigurationStatus())) {
                throw invalid("Domain configuration " + name + " must be DISABLED before it can be deleted");
            }
            store.delete(key(region, name));
        }
    }

    public IotService.Page<IotDomainConfiguration> listDomainConfigurations(String region, String serviceType,
                                                                             String marker, Integer pageSize) {
        if (serviceType != null && !SERVICE_TYPES.contains(serviceType)) {
            throw invalid("Unsupported serviceType: " + serviceType);
        }
        if (pageSize != null && (pageSize < 1 || pageSize > 250)) {
            throw invalid("pageSize must be between 1 and 250");
        }
        seedAwsManaged(region);
        String prefix = key(region, "");
        List<IotDomainConfiguration> items = store.scan(storeKey -> storeKey.startsWith(prefix)).stream()
                .filter(configuration -> serviceType == null || serviceType.equals(configuration.getServiceType()))
                .sorted(Comparator.comparing(IotDomainConfiguration::getDomainConfigurationName))
                .toList();
        int start = parseMarker(marker, items.size());
        int end = pageSize == null ? items.size() : Math.min(items.size(), start + pageSize);
        return new IotService.Page<>(items.subList(start, end), end < items.size() ? Integer.toString(end) : null);
    }

    public Map<String, String> listTagsForResource(String resourceArn) {
        return new TreeMap<>(storedByArn(resourceArn).configuration().getTags());
    }

    public void tagResource(String resourceArn, Map<String, String> tags) {
        synchronized (lock) {
            Stored stored = storedByArn(resourceArn);
            Map<String, String> updated = new TreeMap<>(stored.configuration().getTags());
            updated.putAll(tags);
            stored.configuration().setTags(updated);
            store.put(stored.key(), stored.configuration());
        }
    }

    public void untagResource(String resourceArn, List<String> tagKeys) {
        synchronized (lock) {
            Stored stored = storedByArn(resourceArn);
            Map<String, String> updated = new TreeMap<>(stored.configuration().getTags());
            tagKeys.forEach(updated::remove);
            stored.configuration().setTags(updated);
            store.put(stored.key(), stored.configuration());
        }
    }

    /** The configuration an ARN names; the random suffix has to match too, as it does on AWS. */
    private Stored storedByArn(String resourceArn) {
        AwsArnUtils.Arn arn = parseDomainConfigurationArn(resourceArn);
        String rest = arn.resource().substring("domainconfiguration/".length());
        int slash = rest.indexOf('/');
        String storeKey = key(arn.region(), slash < 0 ? rest : rest.substring(0, slash));
        return store.get(storeKey)
                .filter(configuration -> resourceArn.equals(configuration.getDomainConfigurationArn()))
                .map(configuration -> new Stored(storeKey, configuration))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Resource not found: " + resourceArn, 404));
    }

    private static AwsArnUtils.Arn parseDomainConfigurationArn(String resourceArn) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceArn);
        } catch (IllegalArgumentException e) {
            throw invalid("Invalid resource ARN: " + resourceArn);
        }
        if (!"iot".equals(arn.service()) || arn.region().isBlank()
                || !arn.resource().startsWith("domainconfiguration/")) {
            throw invalid("Invalid resource ARN: " + resourceArn);
        }
        return arn;
    }

    private static int parseMarker(String marker, int size) {
        if (marker == null || marker.isBlank()) {
            return 0;
        }
        try {
            return Math.min(size, Math.max(0, Integer.parseInt(marker)));
        } catch (NumberFormatException e) {
            throw invalid("Invalid marker: " + marker);
        }
    }

    /**
     * The default-endpoint configurations AWS creates for every account: AWS_MANAGED, ENABLED, no
     * server certificate, and the address DescribeEndpoint returns as their domain name. They can
     * be updated and tagged like any other, but not deleted. A stored one whose domain name no
     * longer matches that address (the emulator restarted with another base URL or
     * {@code floci.services.iot.endpoint-address}) takes the current one and keeps everything else.
     */
    private void seedAwsManaged(String region) {
        String domainName = config.iotEndpointAddress();
        synchronized (lock) {
            AWS_MANAGED.forEach((name, serviceType) -> {
                String key = key(region, name);
                IotDomainConfiguration existing = store.get(key).orElse(null);
                if (existing == null) {
                    store.put(key, awsManaged(name, serviceType, domainName, region));
                } else if (!domainName.equals(existing.getDomainName())) {
                    existing.setDomainName(domainName);
                    store.put(key, existing);
                }
            });
        }
    }

    private IotDomainConfiguration awsManaged(String name, String serviceType, String domainName, String region) {
        IotDomainConfiguration configuration = new IotDomainConfiguration();
        configuration.setDomainConfigurationName(name);
        configuration.setDomainConfigurationArn(arn(name, region));
        configuration.setDomainName(domainName);
        configuration.setServiceType(serviceType);
        configuration.setDomainConfigurationStatus("ENABLED");
        configuration.setDomainType("AWS_MANAGED");
        configuration.setTlsConfig(new TlsConfig(DEFAULT_SECURITY_POLICY));
        configuration.setServerCertificateConfig(new ServerCertificateConfig(false, null, null));
        configuration.setLastStatusChangeDate(clock.instant());
        return configuration;
    }

    /** AWS appends a short random id to every domain configuration ARN. */
    private String arn(String name, String region) {
        return regionResolver.buildArn("iot", region,
                "domainconfiguration/" + name + "/" + UUID.randomUUID().toString().replace("-", "").substring(0, 5));
    }

    private static AuthorizerConfig parseAuthorizerConfig(JsonNode node) {
        if (!present(node)) {
            return null;
        }
        requireObject(node, "authorizerConfig");
        return new AuthorizerConfig(text(node, "defaultAuthorizerName"), bool(node, "allowAuthorizerOverride"));
    }

    private static TlsConfig parseTlsConfig(JsonNode node) {
        String securityPolicy = null;
        if (present(node)) {
            requireObject(node, "tlsConfig");
            securityPolicy = text(node, "securityPolicy");
        }
        return new TlsConfig(securityPolicy == null ? DEFAULT_SECURITY_POLICY : securityPolicy);
    }

    private static ServerCertificateConfig parseServerCertificateConfig(JsonNode node) {
        if (!present(node)) {
            return new ServerCertificateConfig(false, null, null);
        }
        requireObject(node, "serverCertificateConfig");
        Boolean enableOcspCheck = bool(node, "enableOCSPCheck");
        return new ServerCertificateConfig(enableOcspCheck != null && enableOcspCheck,
                text(node, "ocspLambdaArn"), text(node, "ocspAuthorizedResponderArn"));
    }

    private static ClientCertificateConfig parseClientCertificateConfig(JsonNode node) {
        if (!present(node)) {
            return null;
        }
        requireObject(node, "clientCertificateConfig");
        return new ClientCertificateConfig(text(node, "clientCertificateCallbackArn"));
    }

    static Map<String, String> parseTags(JsonNode node) {
        Map<String, String> tags = new TreeMap<>();
        if (!present(node)) {
            return tags;
        }
        if (!node.isArray()) {
            throw invalid("tags must be a list");
        }
        for (JsonNode tag : node) {
            if (!tag.isObject()) {
                throw invalid("tags must be a list of Key and Value pairs");
            }
            String tagKey = text(tag, "Key");
            if (tagKey == null || tagKey.isBlank()) {
                throw invalid("Tag keys must not be blank");
            }
            String value = text(tag, "Value");
            tags.put(tagKey, value == null ? "" : value);
        }
        return tags;
    }

    private static String enumValue(JsonNode node, String field, Set<String> allowed, String fallback) {
        String value = text(node, field);
        if (value == null) {
            return fallback;
        }
        if (!allowed.contains(value)) {
            throw invalid("Unsupported " + field + ": " + value);
        }
        return value;
    }

    private static boolean present(JsonNode node) {
        return node != null && !node.isMissingNode() && !node.isNull();
    }

    private static void requireObject(JsonNode node, String field) {
        if (!node.isObject()) {
            throw invalid(field + " must be an object");
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value.isContainer()) {
            throw invalid(field + " must be a string");
        }
        return JsonNodes.asText(value);
    }

    /** A boolean, or the strings "true" and "false" a CloudFormation template may carry instead. */
    private static Boolean bool(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value.isBoolean()) {
            return value.booleanValue();
        }
        if (value.isString() && ("true".equalsIgnoreCase(JsonNodes.asText(value)) || "false".equalsIgnoreCase(JsonNodes.asText(value)))) {
            return Boolean.parseBoolean(JsonNodes.asText(value));
        }
        throw invalid(field + " must be a boolean");
    }

    private static List<String> textList(JsonNode node, String field) {
        List<String> values = new ArrayList<>();
        JsonNode list = node.path(field);
        if (!present(list)) {
            return values;
        }
        if (!list.isArray()) {
            throw invalid(field + " must be a list");
        }
        for (JsonNode item : list) {
            if (item.isContainer()) {
                throw invalid(field + " must be a list of strings");
            }
            if (!item.isNull() && !JsonNodes.asText(item).isBlank()) {
                values.add(JsonNodes.asText(item));
            }
        }
        return values;
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidRequestException", message, 400);
    }

    /**
     * The ARN of the caller's domain configuration of the name in the Region, its minted suffix included, read in place;
     * empty when there is none. IAM checks a request naming a configuration by its name alone on it.
     */
    Optional<String> findArn(String name, String region) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(store, regionResolver.getAccountId(), key(region, name))
                .map(IotDomainConfiguration::getDomainConfigurationArn);
    }

    /**
     * The tags IoT keeps on the domain configuration an ARN names, its minted suffix included, read in place in the
     * ARN's account and Region, which IAM's {@code aws:ResourceTag} keys take; empty for any other ARN or one IoT does
     * not hold.
     */
    Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "iot")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.resource().startsWith("domainconfiguration/")) {
            return Map.of();
        }
        String rest = parsed.resource().substring("domainconfiguration/".length());
        int slash = rest.indexOf('/');
        String name = slash < 0 ? rest : rest.substring(0, slash);
        return AccountAwareStorageBackend.readInAccount(store, parsed.accountId(), key(parsed.region(), name))
                .filter(configuration -> arn.equals(configuration.getDomainConfigurationArn()))
                .<Map<String, String>>map(configuration -> new LinkedHashMap<>(configuration.getTags()))
                .orElse(Map.of());
    }

    private static String key(String region, String name) {
        return "domain-configuration:" + region + ":" + name;
    }

    private record Stored(String key, IotDomainConfiguration configuration) {
    }
}
