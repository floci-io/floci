package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplication;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplicationVersion;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkEnvironment;
import io.floci.aws.services.elasticbeanstalk.model.ConfigurationOptionSetting;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackedMap;
import io.floci.core.storage.StorageBatch;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.readInAccount;

@ApplicationScoped
public class ElasticBeanstalkService implements Resettable {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String LOWER_ALNUM = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final String DEFAULT_SOLUTION_STACK =
            "64bit Amazon Linux 2023 v4.3.0 running Docker";

    private final RegionResolver regionResolver;
    private final StorageFactory storageFactory;
    /** How the request resources table renders a variable no member of the request fills. */
    private static final String OPEN = "*";

    private Map<String, BeanstalkApplication> applications = new ConcurrentHashMap<>();
    private Map<String, BeanstalkApplicationVersion> versions = new ConcurrentHashMap<>();
    private Map<String, BeanstalkEnvironment> environments = new ConcurrentHashMap<>();
    // The stores behind the maps, which IAM reads in place in the account an ARN names; null without storage.
    private AccountAwareStorageBackend<BeanstalkApplication> applicationsStore;
    private AccountAwareStorageBackend<BeanstalkApplicationVersion> versionsStore;
    private AccountAwareStorageBackend<BeanstalkEnvironment> environmentsStore;

    @Inject
    ElasticBeanstalkService(RegionResolver regionResolver, StorageFactory storageFactory) {
        this.regionResolver = regionResolver;
        this.storageFactory = storageFactory;
    }

    @PostConstruct
    void initializeStorage() {
        if (storageFactory == null) {
            return; // keeps non-CDI unit tests working
        }
        this.applicationsStore = storageFactory.create("elasticbeanstalk", "elasticbeanstalk-applications.json",
                new TypeReference<Map<String, BeanstalkApplication>>() {});
        this.versionsStore = storageFactory.create("elasticbeanstalk", "elasticbeanstalk-versions.json",
                new TypeReference<Map<String, BeanstalkApplicationVersion>>() {});
        this.environmentsStore = storageFactory.create("elasticbeanstalk", "elasticbeanstalk-environments.json",
                new TypeReference<Map<String, BeanstalkEnvironment>>() {});
        moveVersionsToTheirKeys();
        this.applications = new StorageBackedMap<>(applicationsStore);
        this.versions = new StorageBackedMap<>(versionsStore);
        this.environments = new StorageBackedMap<>(environmentsStore);
    }

    @Override
    public void clear() {
        applications.clear();
        versions.clear();
        environments.clear();
    }

    // Mutators are synchronized: StorageBackedMap has no atomic check-then-put, and
    // persistent backends return fresh copies on get, so every in-place mutation must be
    // re-put and the get-mutate-put sequences must not interleave.
    public synchronized BeanstalkApplication createApplication(String region, String name, String description,
                                                  Map<String, String> tags) {
        requireName(name, "ApplicationName");
        String key = appKey(region, name);
        if (applications.containsKey(key)) {
            throw new AwsException("InvalidParameterValue",
                    "Application " + name + " already exists.", 400);
        }
        Instant now = Instant.now();
        BeanstalkApplication app = new BeanstalkApplication();
        app.setApplicationName(name);
        app.setApplicationArn(regionResolver.buildArn("elasticbeanstalk", region, "application/" + name));
        app.setDescription(description);
        app.setDateCreated(now);
        app.setDateUpdated(now);
        app.getConfigurationTemplates().add("default");
        app.getTags().putAll(tags);
        applications.put(key, app);
        return app;
    }

    public Collection<BeanstalkApplication> describeApplications(String region, List<String> names) {
        if (names != null && !names.isEmpty()) {
            List<BeanstalkApplication> result = new ArrayList<>();
            for (String name : names) {
                BeanstalkApplication app = applications.get(appKey(region, name));
                if (app != null) {
                    result.add(app);
                }
            }
            return result;
        }
        return applications.entrySet().stream()
                .filter(e -> e.getKey().startsWith(region + "::"))
                .map(Map.Entry::getValue)
                .sorted(Comparator.comparing(BeanstalkApplication::getApplicationName))
                .toList();
    }

    public synchronized BeanstalkApplication updateApplication(String region, String name, String description) {
        BeanstalkApplication app = requireApplication(region, name);
        if (description != null) {
            app.setDescription(description);
        }
        app.setDateUpdated(Instant.now());
        applications.put(appKey(region, name), app);
        return app;
    }

    public synchronized void deleteApplication(String region, String name, boolean terminateEnvByForce) {
        requireApplication(region, name);
        List<BeanstalkEnvironment> activeEnvironments = environments.entrySet().stream()
                .filter(e -> e.getKey().startsWith(region + "::"))
                .map(Map.Entry::getValue)
                .filter(env -> name.equals(env.getApplicationName()))
                .filter(env -> !"Terminated".equals(env.getStatus()))
                .toList();
        if (!activeEnvironments.isEmpty() && !terminateEnvByForce) {
            throw new AwsException("InvalidParameterValue",
                    "Application " + name + " has active environments.", 400);
        }
        for (BeanstalkEnvironment env : activeEnvironments) {
            terminateEnvironment(region, env.getEnvironmentName(), env.getEnvironmentId());
        }
        applications.remove(appKey(region, name));
        versions.entrySet().removeIf(e -> e.getKey().startsWith(versionPrefix(region, name)));
    }

    public synchronized BeanstalkApplicationVersion createApplicationVersion(String region, String applicationName,
                                                               String versionLabel, String description,
                                                               boolean autoCreateApplication,
                                                               String sourceBundleBucket,
                                                               String sourceBundleKey,
                                                               Map<String, String> tags) {
        requireName(applicationName, "ApplicationName");
        requireName(versionLabel, "VersionLabel");
        BeanstalkApplication app = applications.get(appKey(region, applicationName));
        if (app == null && autoCreateApplication) {
            app = createApplication(region, applicationName, null, Map.of());
        }
        if (app == null) {
            throw new AwsException("InvalidParameterValue",
                    "No Application named " + applicationName + " found.", 400);
        }
        String key = versionKey(region, applicationName, versionLabel);
        if (versions.containsKey(key)) {
            throw new AwsException("InvalidParameterValue",
                    "Application Version " + versionLabel + " already exists.", 400);
        }
        Instant now = Instant.now();
        BeanstalkApplicationVersion version = new BeanstalkApplicationVersion();
        version.setApplicationName(applicationName);
        version.setVersionLabel(versionLabel);
        version.setDescription(description);
        version.setSourceBundleBucket(sourceBundleBucket);
        version.setSourceBundleKey(sourceBundleKey);
        version.setDateCreated(now);
        version.setDateUpdated(now);
        version.setStatus("Processed");
        version.getTags().putAll(tags);
        versions.put(key, version);
        app.getVersions().add(versionLabel);
        app.setDateUpdated(now);
        applications.put(appKey(region, applicationName), app);
        return version;
    }

    public Collection<BeanstalkApplicationVersion> describeApplicationVersions(String region,
                                                                              String applicationName,
                                                                              List<String> labels) {
        return versions.entrySet().stream()
                .filter(e -> e.getKey().startsWith(region + "::"))
                .map(Map.Entry::getValue)
                .filter(version -> applicationName == null || applicationName.equals(version.getApplicationName()))
                .filter(version -> labels == null || labels.isEmpty() || labels.contains(version.getVersionLabel()))
                .sorted(Comparator.comparing(BeanstalkApplicationVersion::getApplicationName)
                        .thenComparing(BeanstalkApplicationVersion::getVersionLabel))
                .toList();
    }

    public synchronized void deleteApplicationVersion(String region, String applicationName, String versionLabel) {
        requireName(applicationName, "ApplicationName");
        requireName(versionLabel, "VersionLabel");
        BeanstalkApplicationVersion removed = versions.remove(versionKey(region, applicationName, versionLabel));
        if (removed == null) {
            throw new AwsException("InvalidParameterValue",
                    "No Application Version named " + versionLabel + " found.", 400);
        }
        BeanstalkApplication app = applications.get(appKey(region, applicationName));
        if (app != null) {
            app.getVersions().remove(versionLabel);
            app.setDateUpdated(Instant.now());
            applications.put(appKey(region, applicationName), app);
        }
    }

    public synchronized BeanstalkEnvironment createEnvironment(String region, String applicationName, String environmentName,
                                                  String description, String cnamePrefix, String solutionStackName,
                                                  String platformArn, String templateName, String versionLabel,
                                                  List<ConfigurationOptionSetting> optionSettings,
                                                  Map<String, String> tags) {
        requireApplication(region, applicationName);
        if (environmentName == null || environmentName.isBlank()) {
            environmentName = generatedEnvironmentName(applicationName);
        }
        validateEnvironmentName(environmentName);
        if (environments.containsKey(envKey(region, environmentName))) {
            throw new AwsException("InvalidParameterValue",
                    "Environment " + environmentName + " already exists.", 400);
        }
        if (versionLabel != null && !versions.containsKey(versionKey(region, applicationName, versionLabel))) {
            throw new AwsException("InvalidParameterValue",
                    "No Application Version named " + versionLabel + " found.", 400);
        }

        Instant now = Instant.now();
        String envId = "e-" + randomLower(10);
        BeanstalkEnvironment env = new BeanstalkEnvironment();
        env.setApplicationName(applicationName);
        env.setEnvironmentId(envId);
        env.setEnvironmentName(environmentName);
        env.setEnvironmentArn(regionResolver.buildArn("elasticbeanstalk", region,
                "environment/" + applicationName + "/" + environmentName));
        env.setDescription(description);
        env.setCname(cname(cnamePrefix, environmentName));
        env.setEndpointUrl("awseb-" + envId + "." + region + ".elasticbeanstalk.local");
        env.setSolutionStackName(firstNonBlank(solutionStackName, DEFAULT_SOLUTION_STACK));
        env.setPlatformArn(platformArn);
        env.setTemplateName(templateName);
        env.setVersionLabel(versionLabel);
        env.setStatus("Ready");
        env.setHealth("Green");
        env.setHealthStatus("Ok");
        env.setDateCreated(now);
        env.setDateUpdated(now);
        env.getOptionSettings().addAll(optionSettings);
        env.getTags().putAll(tags);
        environments.put(envKey(region, environmentName), env);
        return env;
    }

    public Collection<BeanstalkEnvironment> describeEnvironments(String region, String applicationName,
                                                                 List<String> environmentNames,
                                                                 List<String> environmentIds,
                                                                 String versionLabel,
                                                                 boolean includeDeleted) {
        Set<String> names = environmentNames == null ? Set.of() : Set.copyOf(environmentNames);
        Set<String> ids = environmentIds == null ? Set.of() : Set.copyOf(environmentIds);
        return environments.entrySet().stream()
                .filter(e -> e.getKey().startsWith(region + "::"))
                .map(Map.Entry::getValue)
                .filter(env -> applicationName == null || applicationName.equals(env.getApplicationName()))
                .filter(env -> names.isEmpty() || names.contains(env.getEnvironmentName()))
                .filter(env -> ids.isEmpty() || ids.contains(env.getEnvironmentId()))
                .filter(env -> versionLabel == null || versionLabel.equals(env.getVersionLabel()))
                .filter(env -> includeDeleted || !"Terminated".equals(env.getStatus()))
                .sorted(Comparator.comparing(BeanstalkEnvironment::getEnvironmentName))
                .toList();
    }

    public synchronized BeanstalkEnvironment updateEnvironment(String region, String environmentName, String environmentId,
                                                  String description, String versionLabel,
                                                  String solutionStackName, String platformArn,
                                                  List<ConfigurationOptionSetting> optionSettings) {
        BeanstalkEnvironment env = requireEnvironment(region, environmentName, environmentId);
        if ("Terminated".equals(env.getStatus())) {
            throw new AwsException("InvalidParameterValue",
                    "Environment " + env.getEnvironmentName() + " is terminated.", 400);
        }
        if (versionLabel != null && !versions.containsKey(versionKey(region, env.getApplicationName(), versionLabel))) {
            throw new AwsException("InvalidParameterValue",
                    "No Application Version named " + versionLabel + " found.", 400);
        }
        if (description != null) {
            env.setDescription(description);
        }
        if (versionLabel != null) {
            env.setVersionLabel(versionLabel);
        }
        if (solutionStackName != null) {
            env.setSolutionStackName(solutionStackName);
        }
        if (platformArn != null) {
            env.setPlatformArn(platformArn);
        }
        if (!optionSettings.isEmpty()) {
            mergeOptionSettings(env.getOptionSettings(), optionSettings);
        }
        env.setStatus("Ready");
        env.setHealth("Green");
        env.setHealthStatus("Ok");
        env.setDateUpdated(Instant.now());
        environments.put(envKey(region, env.getEnvironmentName()), env);
        return env;
    }

    public synchronized BeanstalkEnvironment terminateEnvironment(String region, String environmentName, String environmentId) {
        BeanstalkEnvironment env = requireEnvironment(region, environmentName, environmentId);
        env.setStatus("Terminated");
        env.setHealth("Grey");
        env.setHealthStatus("NoData");
        env.setDateUpdated(Instant.now());
        environments.put(envKey(region, env.getEnvironmentName()), env);
        return env;
    }

    public List<ConfigurationOptionSetting> describeConfigurationSettings(String region, String applicationName,
                                                                          String environmentName,
                                                                          String templateName) {
        requireApplication(region, applicationName);
        if ((environmentName == null || environmentName.isBlank()) && (templateName == null || templateName.isBlank())) {
            throw new AwsException("MissingParameter",
                    "Either EnvironmentName or TemplateName must be specified.", 400);
        }
        if (environmentName != null && templateName != null) {
            throw new AwsException("InvalidParameterCombination",
                    "EnvironmentName and TemplateName cannot both be specified.", 400);
        }
        if (environmentName != null) {
            BeanstalkEnvironment env = requireEnvironment(region, environmentName, null);
            if (!applicationName.equals(env.getApplicationName())) {
                throw new AwsException("InvalidParameterValue",
                        "No Environment named " + environmentName + " found.", 400);
            }
            return List.copyOf(env.getOptionSettings());
        }
        return List.of();
    }

    public boolean isCnameAvailable(String cnamePrefix, String region) {
        requireName(cnamePrefix, "CNAMEPrefix");
        String candidate = cname(cnamePrefix, cnamePrefix);
        return environments.entrySet().stream()
                .filter(e -> e.getKey().startsWith(region + "::"))
                .map(Map.Entry::getValue)
                .noneMatch(env -> candidate.equals(env.getCname()));
    }

    public List<String> listAvailableSolutionStacks() {
        return List.of(
                DEFAULT_SOLUTION_STACK,
                "64bit Amazon Linux 2023 v4.4.0 running Corretto 21",
                "64bit Amazon Linux 2023 v4.4.0 running Python 3.13",
                "64bit Amazon Linux 2023 v6.5.0 running Node.js 22"
        );
    }

    private BeanstalkApplication requireApplication(String region, String name) {
        requireName(name, "ApplicationName");
        BeanstalkApplication app = applications.get(appKey(region, name));
        if (app == null) {
            throw new AwsException("InvalidParameterValue",
                    "No Application named " + name + " found.", 400);
        }
        return app;
    }

    private BeanstalkEnvironment requireEnvironment(String region, String environmentName, String environmentId) {
        if ((environmentName == null || environmentName.isEmpty())
                && (environmentId == null || environmentId.isBlank())) {
            throw new AwsException("MissingParameter",
                    "Either EnvironmentName or EnvironmentId must be specified.", 400);
        }
        // A name given names the environment, and an id given beside it must be that environment's: IAM checks the
        // environment the name names, so the id never selects another. A name of spaces is a name, which no
        // environment has, as IAM finds the environment by its id only where the name is absent or empty.
        if (environmentName != null && !environmentName.isEmpty()) {
            BeanstalkEnvironment env = environments.get(envKey(region, environmentName));
            if (env == null) {
                throw new AwsException("InvalidParameterValue",
                        "No Environment named " + environmentName + " found.", 400);
            }
            if (environmentId != null && !environmentId.isBlank() && !environmentId.equals(env.getEnvironmentId())) {
                throw new AwsException("InvalidParameterValue",
                        "No Environment found for id " + environmentId + ".", 400);
            }
            return env;
        }
        if (environmentId != null && !environmentId.isBlank()) {
            return environmentById(region, environmentId)
                    .orElseThrow(() -> new AwsException("InvalidParameterValue",
                            "No Environment found for id " + environmentId + ".", 400));
        }
        throw new AwsException("MissingParameter", "Either EnvironmentName or EnvironmentId must be specified.", 400);
    }

    private Optional<BeanstalkEnvironment> environmentById(String region, String environmentId) {
        return environments.entrySet().stream()
                .filter(e -> e.getKey().startsWith(region + "::"))
                .map(Map.Entry::getValue)
                .filter(env -> environmentId.equals(env.getEnvironmentId()))
                .findFirst();
    }

    /**
     * The ARN Elastic Beanstalk stores for the caller's environment of the id in the Region, as
     * {@link #requireEnvironment} finds one a request names by its id alone; empty when no environment has it.
     */
    public Optional<String> storedEnvironmentArnById(String region, String environmentId) {
        return environmentById(region, environmentId)
                .map(BeanstalkEnvironment::getEnvironmentArn)
                .filter(stored -> !stored.isBlank());
    }

    /**
     * The ARN Elastic Beanstalk stores for the environment an ARN names by its name alone, with {@code *} for its
     * application's name as the request resources table renders a variable no member fills: the environment of that
     * name in the ARN's account and Region, whose ARN carries its application's name, as {@link #requireEnvironment}
     * finds one a request names by its name alone. Read in place; empty for an ARN that gives its application, leaves
     * its name open or names no environment.
     */
    public Optional<String> storedEnvironmentArn(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "elasticbeanstalk")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String[] parts = parsed.resource().split("/", -1);
        if (parts.length != 3 || !"environment".equals(parts[0]) || !OPEN.equals(parts[1]) || OPEN.equals(parts[2])) {
            return Optional.empty();
        }
        return readInAccount(environmentsStore, environments, parsed.accountId(), envKey(parsed.region(), parts[2]))
                .map(BeanstalkEnvironment::getEnvironmentArn)
                .filter(stored -> !stored.isBlank() && AwsArnUtils.isArn(stored)
                        && AwsArnUtils.parse(stored).partition().equals(parsed.partition()));
    }

    /**
     * Whether Elastic Beanstalk holds the application, application version or environment of the names
     * {@code values} gives an ARN of that type's variables, in the account and Region they name and the Region's
     * partition: the one an ARN naming an application or a version whose names hold a {@code /} names, which the ARN
     * alone does not tell. An environment is held under its application's name; Elastic Beanstalk holds no
     * configuration template.
     */
    public boolean holds(String type, Map<String, String> values) {
        String region = values.get("Region");
        String account = values.get("Account");
        String application = values.get("ApplicationName");
        if (region == null || account == null || application == null
                || !regionResolver.partitionForRegion(region).equals(values.get("Partition"))) {
            return false;
        }
        String version = values.get("VersionLabel");
        String environment = values.get("EnvironmentName");
        return switch (type) {
            case "application" -> readInAccount(applicationsStore, applications, account, appKey(region, application))
                    .isPresent();
            case "applicationversion" -> version != null && readInAccount(versionsStore, versions, account,
                    versionKey(region, application, version)).isPresent();
            case "environment" -> environment != null && readInAccount(environmentsStore, environments, account,
                    envKey(region, environment)).filter(env -> application.equals(env.getApplicationName()))
                    .isPresent();
            default -> false;
        };
    }

    /**
     * The tags Elastic Beanstalk keeps on the application, application version or environment an ARN names, read in
     * place in the ARN's account and Region; none for an ARN of another type or partition, or one no stored resource
     * has.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "elasticbeanstalk")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        String region = parsed.region();
        String resource = parsed.resource();
        int slash = resource.indexOf('/');
        if (slash < 0) {
            return Map.of();
        }
        // An application's name may hold a `/`, so an application is all after its word, and an environment, whose
        // name holds only letters, digits and hyphens, the last part after its application's name.
        String named = resource.substring(slash + 1);
        int first = named.indexOf('/');
        int last = named.lastIndexOf('/');
        Optional<Map<String, String>> tags = switch (resource.substring(0, slash)) {
            case "application" -> readInAccount(applicationsStore, applications, account, appKey(region, named))
                    .filter(app -> arn.equals(app.getApplicationArn()))
                    .map(BeanstalkApplication::getTags);
            // A version keeps no ARN, so its own is the one its Region's partition, application and label give; a
            // label may hold a `/` too, and the ARN does not say which `/` ends the application's name, so it is read
            // at the first.
            case "applicationversion" -> first < 0
                    || !parsed.partition().equals(regionResolver.partitionForRegion(region)) ? Optional.empty()
                    : readInAccount(versionsStore, versions, account,
                            versionKey(region, named.substring(0, first), named.substring(first + 1)))
                            .map(BeanstalkApplicationVersion::getTags);
            case "environment" -> last < 0 ? Optional.empty()
                    : readInAccount(environmentsStore, environments, account, envKey(region, named.substring(last + 1)))
                            .filter(env -> arn.equals(env.getEnvironmentArn()))
                            .map(BeanstalkEnvironment::getTags);
            default -> Optional.empty();
        };
        return new LinkedHashMap<>(tags.orElse(Map.of()));
    }

    private void mergeOptionSettings(List<ConfigurationOptionSetting> existing,
                                     List<ConfigurationOptionSetting> incoming) {
        for (ConfigurationOptionSetting next : incoming) {
            existing.removeIf(setting -> Objects.equals(setting.getNamespace(), next.getNamespace())
                    && Objects.equals(setting.getOptionName(), next.getOptionName())
                    && Objects.equals(setting.getResourceName(), next.getResourceName()));
            existing.add(next);
        }
    }

    private static void requireName(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new AwsException("MissingParameter", field + " is required.", 400);
        }
    }

    private static void validateEnvironmentName(String name) {
        if (name.length() < 4 || name.length() > 40 || name.startsWith("-") || name.endsWith("-")
                || !name.matches("[A-Za-z0-9-]+")) {
            throw new AwsException("InvalidParameterValue",
                    "EnvironmentName must be 4 to 40 characters and contain only letters, numbers, and hyphens.", 400);
        }
    }

    private static String generatedEnvironmentName(String applicationName) {
        String base = applicationName.replaceAll("[^A-Za-z0-9-]", "-");
        if (base.length() > 27) {
            base = base.substring(0, 27);
        }
        return base + "-" + randomLower(8);
    }

    private static String cname(String cnamePrefix, String environmentName) {
        String prefix = firstNonBlank(cnamePrefix, environmentName);
        return prefix + ".elasticbeanstalk.local";
    }

    private static String firstNonBlank(String first, String fallback) {
        return first == null || first.isBlank() ? fallback : first;
    }

    private static String randomLower(int length) {
        StringBuilder result = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            result.append(LOWER_ALNUM.charAt(RANDOM.nextInt(LOWER_ALNUM.length())));
        }
        return result.toString();
    }

    private static String appKey(String region, String name) {
        return region + "::" + name;
    }

    private static String versionPrefix(String region, String applicationName) {
        return region + "::" + escapeKeyPart(applicationName) + "::";
    }

    /**
     * The key a version is stored under: its Region, its application's name and its label. The model gives both names
     * no pattern, so either may hold the {@code ::} between them; each has {@code %} and {@code :} escaped, so no two
     * versions share a key and no application's prefix takes in another's versions. A name holding neither keeps the
     * key it had before.
     */
    private static String versionKey(String region, String applicationName, String versionLabel) {
        return versionPrefix(region, applicationName) + escapeKeyPart(versionLabel);
    }

    private static String escapeKeyPart(String name) {
        return name.replace("%", "%25").replace(":", "%3A");
    }

    /**
     * Moves each stored version to the key {@link #versionKey} gives its names, for one stored before they were
     * escaped there, read by the key it is stored under so that one kept from before accounts moves into the default
     * account and leaves no copy behind. The old key of one version may be the new key of another ({@code a:b}'s
     * escaped name is {@code a%3Ab}), so an account's moves are one batch: every version is written to its key, and
     * an old key is deleted unless it is another version's new one, together or not at all. A version whose key
     * already holds a version keeps that one, and one stored both in its account and from before accounts moves its
     * account's copy, as a read finds that one first.
     */
    private void moveVersionsToTheirKeys() {
        Map<String, BeanstalkApplicationVersion> stored = versionsStore.scanAllAccountsWithRawKeys();
        Map<String, List<VersionMove>> movesByAccount = new LinkedHashMap<>();
        for (Map.Entry<String, BeanstalkApplicationVersion> entry : stored.entrySet()) {
            versionMove(entry.getKey(), entry.getValue()).ifPresent(move ->
                    movesByAccount.computeIfAbsent(move.account(), account -> new ArrayList<>()).add(move));
        }
        movesByAccount.forEach((account, moves) -> {
            Set<String> sources = moves.stream().map(VersionMove::source).collect(Collectors.toSet());
            Map<String, VersionMove> movesByKey = new LinkedHashMap<>();
            for (VersionMove move : moves) {
                movesByKey.merge(move.key(), move, (kept, other) -> kept.sourceKey() == null ? other : kept);
            }
            Set<String> targets = new HashSet<>();
            Map<String, BeanstalkApplicationVersion> puts = new LinkedHashMap<>();
            for (VersionMove move : movesByKey.values()) {
                String target = AccountAwareStorageBackend.rawKey(account, move.key());
                targets.add(target);
                if (!stored.containsKey(target) || sources.contains(target)) {
                    puts.put(move.key(), move.version());
                }
            }
            Set<String> deletes = new LinkedHashSet<>();
            Set<String> legacyDeletes = new LinkedHashSet<>();
            for (VersionMove move : moves) {
                if (!targets.contains(move.source())) {
                    if (move.sourceKey() != null) {
                        deletes.add(move.sourceKey());
                    } else {
                        legacyDeletes.add(move.source());
                    }
                }
            }
            versionsStore.applyRemovingLegacy(account, StorageBatch.of(puts, deletes), legacyDeletes);
        });
    }

    /**
     * The move of the version stored under {@code rawKey} to its key, none where it is there already. Its Region is
     * the key's start, up to the first {@code ::}, which no Region holds.
     */
    private Optional<VersionMove> versionMove(String rawKey, BeanstalkApplicationVersion version) {
        boolean scoped = AccountAwareStorageBackend.hasAccountPrefix(rawKey);
        String account = scoped ? rawKey.substring(0, rawKey.indexOf('/')) : versionsStore.defaultAccountId();
        String key = scoped ? rawKey.substring(rawKey.indexOf('/') + 1) : rawKey;
        int regionEnd = key.indexOf("::");
        if (regionEnd < 0 || version.getApplicationName() == null || version.getVersionLabel() == null) {
            return Optional.empty();
        }
        String moved = versionKey(key.substring(0, regionEnd), version.getApplicationName(),
                version.getVersionLabel());
        return moved.equals(key) ? Optional.empty()
                : Optional.of(new VersionMove(account, moved, rawKey, scoped ? key : null, version));
    }

    /**
     * A version's move in {@code account} to {@code key} from the key it is stored under, {@code source} as stored and
     * {@code sourceKey} within the account, null for a key from before accounts.
     */
    private record VersionMove(String account, String key, String source, String sourceKey,
                               BeanstalkApplicationVersion version) {}

    private static String envKey(String region, String environmentName) {
        return region + "::" + environmentName;
    }

}
