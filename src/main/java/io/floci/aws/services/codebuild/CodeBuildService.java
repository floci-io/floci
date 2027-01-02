package io.floci.aws.services.codebuild;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codebuild.model.BuildPhase;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.codebuild.model.ProjectArtifacts;
import io.floci.aws.services.codebuild.model.ProjectEnvironment;
import io.floci.aws.services.codebuild.model.ProjectSource;
import io.floci.aws.services.codebuild.model.ReportGroup;
import io.floci.aws.services.codebuild.model.SourceCredential;
import io.floci.aws.services.codebuild.model.Webhook;
import io.floci.aws.services.iam.IamService;
import io.floci.core.storage.StorageBackedMap;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

@ApplicationScoped
public class CodeBuildService {

    private static final int LIST_PROJECTS_PAGE_SIZE = 100;
    private static final int LIST_BUILDS_PAGE_SIZE = 100;
    private static final String GITHUB = "GITHUB";
    private static final String BITBUCKET = "BITBUCKET";
    private static final String NO_SOURCE = "NO_SOURCE";
    private static final Set<String> WEBHOOK_SOURCES =
            Set.of(GITHUB, "GITHUB_ENTERPRISE", BITBUCKET, "GITLAB", "GITLAB_SELF_MANAGED");

    // key: region -> name -> project
    private Map<String, Map<String, Project>> projects = new ConcurrentHashMap<>();
    // key: region -> arn -> report group
    private Map<String, Map<String, ReportGroup>> reportGroups = new ConcurrentHashMap<>();
    /** The backends of {@link #projects} and {@link #reportGroups}, read in another account than the caller's. */
    private StorageBackend<String, Map<String, Project>> projectStorage;
    private StorageBackend<String, Map<String, ReportGroup>> reportGroupStorage;
    // key: region -> arn -> source credential (token is stored but never returned)
    private Map<String, Map<String, SourceCredential>> sourceCredentials = new ConcurrentHashMap<>();
    // key: region -> project name -> the secret of its webhook, which no answer but CreateWebhook's holds
    private Map<String, Map<String, String>> webhookSecrets = new ConcurrentHashMap<>();
    private StorageBackend<String, Map<String, String>> webhookSecretStorage;
    // key: region -> arn of a project or report group -> resource policy
    private Map<String, Map<String, String>> resourcePolicies = new ConcurrentHashMap<>();
    private StorageBackend<String, Map<String, String>> resourcePolicyStorage;
    // key: region -> arn of a project or report group -> the unique id its policy keeps each role or user it names by,
    // by the ARN it names it with, as IAM reads them when the policy is saved
    private Map<String, Map<String, Map<String, String>>> resourcePolicyPrincipals = new ConcurrentHashMap<>();
    private StorageBackend<String, Map<String, Map<String, String>>> resourcePolicyPrincipalStorage;
    /** Held while a webhook or a policy is changed, and while the project or report group it belongs to is deleted. */
    private final Object ownedLock = new Object();
    // key: account:region -> buildId -> build (transient: builds are runtime state)
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Build>> builds = new ConcurrentHashMap<>();
    // key: account:region -> buildId -> request buildspec override (transient: builds are runtime state)
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, String>> buildspecOverrides = new ConcurrentHashMap<>();
    // key: account:region:projectName -> last allocated build number (durable across restarts)
    private Map<String, Long> persistedBuildCounters = new ConcurrentHashMap<>();
    // key: account:region:projectName -> build counter (runtime synchronization wrapper)
    private final ConcurrentHashMap<String, AtomicLong> buildCounters = new ConcurrentHashMap<>();

    private final CodeBuildRunner runner;
    private final EmulatorConfig config;
    private final StorageFactory storageFactory;
    /** Keeps the principals a resource policy names by unique id; none outside a running emulator. */
    private final IamService iamService;

    public CodeBuildService(CodeBuildRunner runner, EmulatorConfig config, StorageFactory storageFactory) {
        this(runner, config, storageFactory, null);
    }

    @Inject
    public CodeBuildService(CodeBuildRunner runner, EmulatorConfig config, StorageFactory storageFactory,
                            IamService iamService) {
        this.runner = runner;
        this.config = config;
        this.storageFactory = storageFactory;
        this.iamService = iamService;
    }

    @PostConstruct
    void initializeStorage() {
        if (storageFactory == null) {
            return; // keeps non-CDI unit tests working
        }
        this.projectStorage = storageFactory.create("codebuild", "codebuild-projects.json",
                new TypeReference<Map<String, Map<String, Project>>>() {});
        this.projects = new StorageBackedMap<>(projectStorage);
        this.reportGroupStorage = storageFactory.create("codebuild", "codebuild-report-groups.json",
                new TypeReference<Map<String, Map<String, ReportGroup>>>() {});
        this.reportGroups = new StorageBackedMap<>(reportGroupStorage);
        this.sourceCredentials = storageBacked("codebuild-source-credentials.json",
                new TypeReference<Map<String, Map<String, SourceCredential>>>() {});
        this.persistedBuildCounters = storageBacked("codebuild-build-counters.json",
                new TypeReference<Map<String, Long>>() {});
        this.webhookSecretStorage = storageFactory.create("codebuild", "codebuild-webhook-secrets.json",
                new TypeReference<Map<String, Map<String, String>>>() {});
        this.webhookSecrets = new StorageBackedMap<>(webhookSecretStorage);
        this.resourcePolicyStorage = storageFactory.create("codebuild", "codebuild-resource-policies.json",
                new TypeReference<Map<String, Map<String, String>>>() {});
        this.resourcePolicies = new StorageBackedMap<>(resourcePolicyStorage);
        this.resourcePolicyPrincipalStorage = storageFactory.create("codebuild",
                "codebuild-resource-policy-principals.json",
                new TypeReference<Map<String, Map<String, Map<String, String>>>>() {});
        this.resourcePolicyPrincipals = new StorageBackedMap<>(resourcePolicyPrincipalStorage);
        normalizeRegionMaps(projects);
        normalizeRegionMaps(reportGroups);
        normalizeRegionMaps(sourceCredentials);
        normalizeRegionMaps(webhookSecrets);
        normalizeRegionMaps(resourcePolicies);
        normalizeRegionMaps(resourcePolicyPrincipals);
    }

    private <V> Map<String, V> storageBacked(String fileName, TypeReference<Map<String, V>> typeReference) {
        return new StorageBackedMap<>(storageFactory.create("codebuild", fileName, typeReference));
    }

    /** After load, re-wrap the persisted inner maps as {@link ConcurrentHashMap} so per-region
     *  mutation stays thread-safe (Jackson deserializes them as plain LinkedHashMaps). */
    private <V> void normalizeRegionMaps(Map<String, Map<String, V>> resources) {
        for (Map.Entry<String, Map<String, V>> entry : new ArrayList<>(resources.entrySet())) {
            if (!(entry.getValue() instanceof ConcurrentHashMap)) {
                resources.put(entry.getKey(), new ConcurrentHashMap<>(entry.getValue()));
            }
        }
    }

    /** {@link StorageBackedMap} only flushes on a top-level put, so an in-place mutation of a
     *  region's inner map must be written back by re-putting the region entry. */
    private <V> void persistRegion(Map<String, Map<String, V>> resources, String region) {
        Map<String, V> regionResources = resources.get(region);
        if (regionResources != null) {
            resources.put(region, regionResources);
        }
    }

    /**
     * The tags of the project or the report group stored under {@code arn} in the account and Region it names, read in
     * place and matched on the whole ARN; empty for an ARN naming nothing stored.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "codebuild")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String resource = parsed.resource();
        List<Map<String, String>> tags = null;
        if (resource.startsWith("project/")) {
            tags = inRegion(projectStorage, projects, parsed.accountId(), parsed.region())
                    .map(byName -> byName.get(resource.substring("project/".length())))
                    .filter(project -> arn.equals(project.getArn()))
                    .map(Project::getTags)
                    .orElse(null);
        } else if (resource.startsWith("report-group/")) {
            tags = inRegion(reportGroupStorage, reportGroups, parsed.accountId(), parsed.region())
                    .map(byArn -> byArn.get(arn))
                    .map(ReportGroup::getTags)
                    .orElse(null);
        }
        Map<String, String> byKey = new LinkedHashMap<>();
        if (tags != null) {
            for (Map<String, ?> tag : tags) {
                if (tag.get("key") instanceof String key && tag.get("value") instanceof String value) {
                    byKey.put(key, value);
                }
            }
        }
        return byKey;
    }

    /** The resources stored for the Region in the account, read in place; from {@code local} without storage. */
    private static <V> Optional<Map<String, V>> inRegion(StorageBackend<String, Map<String, V>> storage,
                                                         Map<String, Map<String, V>> local, String account,
                                                         String region) {
        return storage == null ? Optional.ofNullable(local.get(region))
                : AccountAwareStorageBackend.readInAccount(storage, account, region);
    }

    private Map<String, Project> projectsFor(String region) {
        return projects.computeIfAbsent(region, r -> new ConcurrentHashMap<>());
    }

    private Map<String, ReportGroup> reportGroupsFor(String region) {
        return reportGroups.computeIfAbsent(region, r -> new ConcurrentHashMap<>());
    }

    private Map<String, SourceCredential> sourceCredentialsFor(String region) {
        return sourceCredentials.computeIfAbsent(region, r -> new ConcurrentHashMap<>());
    }

    private Map<String, Build> buildsFor(String account, String region) {
        return builds.computeIfAbsent(account + ":" + region, ignored -> new ConcurrentHashMap<>());
    }

    private Map<String, String> buildspecOverridesFor(String account, String region) {
        return buildspecOverrides.computeIfAbsent(account + ":" + region, ignored -> new ConcurrentHashMap<>());
    }

    // ---- Projects ----

    public Project createProject(String region, String account,
                                 String name, String description,
                                 ProjectSource source, List<ProjectSource> secondarySources,
                                 String sourceVersion,
                                 ProjectArtifacts artifacts, List<ProjectArtifacts> secondaryArtifacts,
                                 ProjectEnvironment environment,
                                 String serviceRole,
                                 Integer timeoutInMinutes, Integer queuedTimeoutInMinutes,
                                 String encryptionKey,
                                 List<Map<String, String>> tags,
                                 Map<String, Object> logsConfig,
                                 Map<String, Object> vpcConfig,
                                 Integer concurrentBuildLimit) {
        Map<String, Project> store = projectsFor(region);
        if (store.containsKey(name)) {
            throw new AwsException("ResourceAlreadyExistsException",
                    "Project already exists: " + name, 400);
        }
        validateProjectName(name);
        if (source == null || source.getType() == null) {
            throw new AwsException("InvalidInputException", "source.type is required", 400);
        }
        if (environment == null) {
            throw new AwsException("InvalidInputException", "environment is required", 400);
        }
        if (serviceRole == null || serviceRole.isBlank()) {
            throw new AwsException("InvalidInputException", "serviceRole is required", 400);
        }
        if (artifacts == null || artifacts.getType() == null) {
            throw new AwsException("InvalidInputException", "artifacts.type is required", 400);
        }

        double now = EpochSeconds.fromInstant(Instant.now());
        Project project = new Project();
        project.setName(name);
        project.setArn(AwsArnUtils.Arn.of("codebuild", region, account, "project/" + name).toString());
        project.setDescription(description);
        project.setSource(source);
        project.setSecondarySources(secondarySources);
        project.setSourceVersion(sourceVersion);
        project.setArtifacts(artifacts);
        project.setSecondaryArtifacts(secondaryArtifacts);
        project.setEnvironment(environment);
        project.setServiceRole(serviceRole);
        project.setTimeoutInMinutes(timeoutInMinutes != null ? timeoutInMinutes : 60);
        project.setQueuedTimeoutInMinutes(queuedTimeoutInMinutes != null ? queuedTimeoutInMinutes : 480);
        project.setEncryptionKey(encryptionKey);
        project.setTags(tags);
        project.setCreated(now);
        project.setLastModified(now);
        project.setLogsConfig(logsConfig);
        project.setVpcConfig(vpcConfig);
        project.setConcurrentBuildLimit(concurrentBuildLimit);
        project.setProjectVisibility("PRIVATE");

        store.put(name, project);
        persistRegion(projects, region);
        return project;
    }

    public Project updateProject(String region, String name,
                                 String description,
                                 ProjectSource source, List<ProjectSource> secondarySources,
                                 String sourceVersion,
                                 ProjectArtifacts artifacts, List<ProjectArtifacts> secondaryArtifacts,
                                 ProjectEnvironment environment,
                                 String serviceRole,
                                 Integer timeoutInMinutes, Integer queuedTimeoutInMinutes,
                                 String encryptionKey,
                                 List<Map<String, String>> tags,
                                 Map<String, Object> logsConfig,
                                 Map<String, Object> vpcConfig,
                                 Integer concurrentBuildLimit) {
        Map<String, Project> store = projectsFor(region);
        Project project = store.get(name);
        if (project == null) {
            throw new AwsException("ResourceNotFoundException", "Project not found: " + name, 400);
        }

        if (description != null) { project.setDescription(description); }
        if (source != null) { project.setSource(source); }
        if (secondarySources != null) { project.setSecondarySources(secondarySources); }
        if (sourceVersion != null) { project.setSourceVersion(sourceVersion); }
        if (artifacts != null) { project.setArtifacts(artifacts); }
        if (secondaryArtifacts != null) { project.setSecondaryArtifacts(secondaryArtifacts); }
        if (environment != null) { project.setEnvironment(environment); }
        if (serviceRole != null) { project.setServiceRole(serviceRole); }
        if (timeoutInMinutes != null) { project.setTimeoutInMinutes(timeoutInMinutes); }
        if (queuedTimeoutInMinutes != null) { project.setQueuedTimeoutInMinutes(queuedTimeoutInMinutes); }
        if (encryptionKey != null) { project.setEncryptionKey(encryptionKey); }
        if (tags != null) { project.setTags(tags); }
        if (logsConfig != null) { project.setLogsConfig(logsConfig); }
        if (vpcConfig != null) { project.setVpcConfig(vpcConfig); }
        if (concurrentBuildLimit != null) { project.setConcurrentBuildLimit(concurrentBuildLimit); }
        project.setLastModified(EpochSeconds.fromInstant(Instant.now()));

        persistRegion(projects, region);
        return project;
    }

    public void deleteProject(String region, String name) {
        synchronized (ownedLock) {
            Project project = projectsFor(region).remove(name);
            if (project == null) {
                throw new AwsException("ResourceNotFoundException", "Project not found: " + name, 400);
            }
            persistRegion(projects, region);
            forget(webhookSecrets, region, name);
            forget(resourcePolicies, region, project.getArn());
            forget(resourcePolicyPrincipals, region, project.getArn());
        }
    }

    public List<Project> batchGetProjects(String region, List<String> names) {
        Map<String, Project> store = projectsFor(region);
        return names.stream()
                .map(identifier -> {
                    Project project = store.get(identifier);
                    if (project != null) {
                        return project;
                    }
                    return store.values().stream()
                            .filter(candidate -> identifier.equals(candidate.getArn()))
                            .findFirst()
                            .orElse(null);
                })
                .filter(p -> p != null)
                .collect(Collectors.toList());
    }

    public List<String> listProjects(String region) {
        return new ArrayList<>(projectsFor(region).keySet());
    }

    public List<String> listProjects(String region, String sortBy, String sortOrder) {
        if (sortBy == null && sortOrder == null) {
            return listProjects(region);
        }
        return projectSortKeys(region).stream()
                .sorted(listComparator(sortBy, sortOrder))
                .map(ListSortKey::name)
                .toList();
    }

    public ProjectPage listProjectsPage(String region, String sortBy, String sortOrder, String nextToken) {
        if (sortBy == null && sortOrder == null && nextToken == null) {
            List<String> names = listProjects(region);
            if (names.size() <= LIST_PROJECTS_PAGE_SIZE) {
                return new ProjectPage(names, null);
            }
        }

        CodeBuildPagination.Page<ListSortKey> page = paginateList(projectSortKeys(region), region, sortBy, sortOrder,
                LIST_PROJECTS_PAGE_SIZE, nextToken, "ListProjects", null);
        return new ProjectPage(page.items().stream().map(ListSortKey::name).toList(), page.nextToken());
    }

    public record ProjectPage(List<String> projects, String nextToken) {
    }

    private List<ListSortKey> projectSortKeys(String region) {
        return projectsFor(region).values().stream()
                .map(project -> new ListSortKey(project.getCreated(), project.getLastModified(),
                        project.getName(), project.getName()))
                .toList();
    }

    // ---- Webhooks ----

    /** A webhook as created or changed; {@code secret} is null unless the call made one. */
    public record WebhookChange(Webhook webhook, String secret) {
    }

    /** The project a payload URL delivers to, with its webhook's secret. */
    public record WebhookProject(String account, String region, Project project, String secret) {
    }

    public WebhookChange createWebhook(String region, String account, String projectName, Webhook requested) {
        synchronized (ownedLock) {
            Project project = projectWithWebhooks(region, projectName);
            if (project.getWebhook() != null) {
                throw new AwsException("ResourceAlreadyExistsException", "Webhook already exists for this project",
                        400);
            }
            String sourceType = project.getSource().getType();
            requireWebhookSource(sourceType, requested.buildType());
            if (!Boolean.TRUE.equals(requested.manualCreation()) && lacksGitHubToken(region, project)) {
                throw new AwsException("ResourceNotFoundException",
                        "Could not find access token for server type github", 400);
            }
            WebhookFilters.requireValid(requested);
            String secret = BITBUCKET.equals(sourceType) ? null : WebhookToken.randomHex();
            String payloadUrl = config.effectiveBaseUrl() + CodeBuildWebhookController.PATH + "?t="
                    + WebhookToken.create(account, region, projectName).encode() + "&v=1";
            Webhook created = requested.created(payloadUrl, secret == null ? null : now());
            if (secret != null) {
                remember(webhookSecrets, region, projectName, secret);
            }
            project.setWebhook(created);
            persistRegion(projects, region);
            return new WebhookChange(created, secret);
        }
    }

    public WebhookChange updateWebhook(String region, String projectName, Webhook changes, boolean rotateSecret) {
        synchronized (ownedLock) {
            Project project = projectWithWebhooks(region, projectName);
            Webhook webhook = project.getWebhook();
            if (webhook == null) {
                throw new AwsException("ResourceNotFoundException", "Webhook does not exist for this project", 400);
            }
            if (lacksGitHubToken(region, project)) {
                throw new AwsException("ResourceNotFoundException",
                        "Access token not found in CodeBuild project for server type github", 400);
            }
            String sourceType = project.getSource().getType();
            if (changes.buildType() != null) {
                requireWebhookSource(sourceType, changes.buildType());
            }
            WebhookFilters.requireValid(changes);
            String secret = rotateSecret && !BITBUCKET.equals(sourceType) ? WebhookToken.randomHex() : null;
            Double lastModifiedSecret = webhook.lastModifiedSecret();
            if (secret != null) {
                lastModifiedSecret = now();
                remember(webhookSecrets, region, projectName, secret);
            }
            Webhook updated = webhook.updated(changes, lastModifiedSecret);
            project.setWebhook(updated);
            persistRegion(projects, region);
            return new WebhookChange(updated, secret);
        }
    }

    public void deleteWebhook(String region, String projectName) {
        synchronized (ownedLock) {
            Project project = projectWithWebhooks(region, projectName);
            if (project.getWebhook() != null) {
                project.setWebhook(null);
                persistRegion(projects, region);
                forget(webhookSecrets, region, projectName);
            }
        }
    }

    /** The project whose payload URL holds {@code token}, in the account and Region the URL was made in. */
    Optional<WebhookProject> webhookProject(String token) {
        return WebhookToken.decode(token).flatMap(named ->
                inRegion(projectStorage, projects, named.account(), named.region())
                        .map(byName -> byName.get(named.projectName()))
                        .filter(project -> project.getWebhook() != null
                                && project.getWebhook().payloadUrl().contains("?t=" + token + "&"))
                        .flatMap(project -> inRegion(webhookSecretStorage, webhookSecrets, named.account(),
                                named.region())
                                .map(byName -> byName.get(named.projectName()))
                                .map(secret -> new WebhookProject(named.account(), named.region(), project,
                                        secret))));
    }

    private Project projectWithWebhooks(String region, String name) {
        Project project = projectsFor(region).get(name);
        if (project == null) {
            throw new AwsException("ResourceNotFoundException", "Project does not exist", 400);
        }
        return project;
    }

    private static void requireWebhookSource(String sourceType, String buildType) {
        boolean buildkite = "RUNNER_BUILDKITE_BUILD".equals(buildType);
        if (NO_SOURCE.equals(sourceType) != buildkite) {
            throw new AwsException("InvalidInputException",
                    "Invalid build type provided for " + sourceType + " type webhook", 400);
        }
        if (!buildkite && !WEBHOOK_SOURCES.contains(sourceType)) {
            throw new AwsException("InvalidInputException",
                    "Webhooks are not supported for source type " + sourceType, 400);
        }
    }

    /** Whether CodeBuild has no credential to reach the project's GitHub repository with. */
    private boolean lacksGitHubToken(String region, Project project) {
        return GITHUB.equals(project.getSource().getType()) && project.getSource().getAuth() == null
                && sourceCredentialsFor(region).values().stream()
                        .noneMatch(credential -> GITHUB.equals(credential.getServerType()));
    }

    // ---- Resource Policies ----

    public void putResourcePolicy(String region, String arn, String policy) {
        String type = CodeBuildSharingPolicies.requireShareable(arn).resourceType();
        CodeBuildSharingPolicies.requireValid(policy, type);
        synchronized (ownedLock) {
            requireStored(region, arn);
            remember(resourcePolicies, region, arn, policy);
            Map<String, String> kept = iamService == null ? Map.of() : iamService.keptPolicyPrincipals(policy);
            if (kept.isEmpty()) {
                forget(resourcePolicyPrincipals, region, arn);
            } else {
                remember(resourcePolicyPrincipals, region, arn, kept);
            }
        }
    }

    public String getResourcePolicy(String region, String arn) {
        requireStored(region, arn);
        String policy = resourcePolicies.getOrDefault(region, Map.of()).get(arn);
        if (policy == null) {
            throw new AwsException("ResourceNotFoundException", "Resource ARN resource policy does not exist", 400);
        }
        return policyAsKept(policy, resourcePolicyPrincipals.getOrDefault(region, Map.of()).get(arn));
    }

    /**
     * {@code policy} as it is shown and decided, by the ids it keeps: a role or user deleted since by its unique id, as
     * the IAM User Guide says "the principal ID appears in resource-based policies".
     */
    private String policyAsKept(String policy, Map<String, String> kept) {
        return iamService == null || policy == null ? policy : iamService.resourcePolicyAsKept(policy, kept);
    }

    public void deleteResourcePolicy(String region, String arn) {
        synchronized (ownedLock) {
            requireStored(region, arn);
            forget(resourcePolicies, region, arn);
            forget(resourcePolicyPrincipals, region, arn);
        }
    }

    /** The policy stored on {@code arn} in the account and Region it names, read in place. */
    Optional<String> storedResourcePolicy(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        Map<String, String> kept = inRegion(resourcePolicyPrincipalStorage, resourcePolicyPrincipals,
                parsed.accountId(), parsed.region()).map(byArn -> byArn.get(arn)).orElse(null);
        return inRegion(resourcePolicyStorage, resourcePolicies, parsed.accountId(), parsed.region())
                .map(byArn -> byArn.get(arn)).map(policy -> policyAsKept(policy, kept));
    }

    private void requireStored(String region, String arn) {
        AwsArnUtils.Arn parsed = CodeBuildSharingPolicies.requireShareable(arn);
        boolean stored;
        if (CodeBuildSharingPolicies.PROJECT.equals(parsed.resourceType())) {
            Project project = projectsFor(region).get(parsed.resourceAfterType());
            stored = project != null && arn.equals(project.getArn());
        } else {
            stored = reportGroupsFor(region).containsKey(arn);
        }
        if (!stored) {
            throw new AwsException("ResourceNotFoundException", "Resource ARN does not exist", 400);
        }
    }

    private <V> void remember(Map<String, Map<String, V>> resources, String region, String key, V value) {
        resources.computeIfAbsent(region, r -> new ConcurrentHashMap<>()).put(key, value);
        persistRegion(resources, region);
    }

    private <V> void forget(Map<String, Map<String, V>> resources, String region, String key) {
        Map<String, V> byKey = resources.get(region);
        if (byKey != null && byKey.remove(key) != null) {
            persistRegion(resources, region);
        }
    }

    // ---- Visibility and cache ----

    public Project updateProjectVisibility(String region, String arn, String visibility, String resourceAccessRole) {
        synchronized (ownedLock) {
            Project project = projectsFor(region).values().stream()
                    .filter(candidate -> arn.equals(candidate.getArn()))
                    .findFirst()
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Project does not exist", 400));
            project.setProjectVisibility(visibility);
            if (resourceAccessRole != null) {
                project.setResourceAccessRole(resourceAccessRole);
            }
            if ("PUBLIC_READ".equals(visibility) && project.getPublicProjectAlias() == null) {
                project.setPublicProjectAlias(WebhookToken.randomHex());
            }
            persistRegion(projects, region);
            return project;
        }
    }

    /** Takes away the role of the public builds, for which CodeBuild's API has no request. */
    public void removeResourceAccessRole(String region, String arn) {
        synchronized (ownedLock) {
            projectsFor(region).values().stream()
                    .filter(project -> arn.equals(project.getArn()))
                    .forEach(project -> project.setResourceAccessRole(null));
            persistRegion(projects, region);
        }
    }

    /** Builds keep no cache between runs, so there is none to reset. */
    public void invalidateProjectCache(String region, String name) {
        if (!projectsFor(region).containsKey(name)) {
            throw new AwsException("ResourceNotFoundException", "Project does not exist: " + name + ".", 400);
        }
    }

    private static double now() {
        return EpochSeconds.fromInstant(Instant.now());
    }

    // ---- Report Groups ----

    public ReportGroup createReportGroup(String region, String account,
                                         String name, String type,
                                         Map<String, Object> exportConfig,
                                         List<Map<String, String>> tags) {
        Map<String, ReportGroup> store = reportGroupsFor(region);
        String arn = AwsArnUtils.Arn.of("codebuild", region, account, "report-group/" + name).toString();
        if (store.containsKey(arn)) {
            throw new AwsException("ResourceAlreadyExistsException",
                    "Report group already exists: " + name, 400);
        }
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidInputException", "name is required", 400);
        }
        if (type == null) {
            throw new AwsException("InvalidInputException", "type is required", 400);
        }

        double now = EpochSeconds.fromInstant(Instant.now());
        ReportGroup rg = new ReportGroup();
        rg.setArn(arn);
        rg.setName(name);
        rg.setType(type);
        rg.setExportConfig(exportConfig);
        rg.setCreated(now);
        rg.setLastModified(now);
        rg.setTags(tags);
        rg.setStatus("ACTIVE");

        store.put(arn, rg);
        persistRegion(reportGroups, region);
        return rg;
    }

    public ReportGroup updateReportGroup(String region, String arn,
                                          Map<String, Object> exportConfig,
                                          List<Map<String, String>> tags) {
        Map<String, ReportGroup> store = reportGroupsFor(region);
        ReportGroup rg = store.get(arn);
        if (rg == null) {
            throw new AwsException("ResourceNotFoundException", "Report group not found: " + arn, 400);
        }
        if (exportConfig != null) { rg.setExportConfig(exportConfig); }
        if (tags != null) { rg.setTags(tags); }
        rg.setLastModified(EpochSeconds.fromInstant(Instant.now()));
        persistRegion(reportGroups, region);
        return rg;
    }

    public void deleteReportGroup(String region, String arn) {
        synchronized (ownedLock) {
            if (reportGroupsFor(region).remove(arn) == null) {
                throw new AwsException("ResourceNotFoundException", "Report group not found: " + arn, 400);
            }
            persistRegion(reportGroups, region);
            forget(resourcePolicies, region, arn);
            forget(resourcePolicyPrincipals, region, arn);
        }
    }

    public List<ReportGroup> batchGetReportGroups(String region, List<String> arns) {
        Map<String, ReportGroup> store = reportGroupsFor(region);
        return arns.stream()
                .map(store::get)
                .filter(rg -> rg != null)
                .collect(Collectors.toList());
    }

    public List<String> listReportGroups(String region) {
        return new ArrayList<>(reportGroupsFor(region).keySet());
    }

    public ReportGroupPage listReportGroupsPage(String region, String sortBy, String sortOrder,
                                                int maxResults, String nextToken) {
        int pageSize = Pagination.validatePageSize(maxResults, 100, 100, "InvalidInputException");
        String criterion = sortBy == null ? "NAME" : sortBy;
        String order = sortOrder == null ? "ASCENDING" : sortOrder;
        List<ListSortKey> keys = reportGroupsFor(region).values().stream()
                .map(group -> new ListSortKey(group.getCreated(), group.getLastModified(),
                        group.getName(), group.getArn()))
                .toList();
        CodeBuildPagination.Page<ListSortKey> page = paginateList(keys, region, criterion, order, pageSize, nextToken,
                "ListReportGroups", "lastArn");
        return new ReportGroupPage(page.items().stream().map(ListSortKey::id).toList(), page.nextToken());
    }

    private CodeBuildPagination.Page<ListSortKey> paginateList(List<ListSortKey> keys, String region, String sortBy,
                                                                String sortOrder, int pageSize, String nextToken,
                                                                String action, String idField) {
        Comparator<ListSortKey> comparator = listComparator(sortBy, sortOrder);
        List<ListSortKey> sorted = keys.stream().sorted(comparator).toList();
        return CodeBuildPagination.page(sorted, comparator, pageSize, nextToken,
                token -> decodeListToken(token, region, sortBy, sortOrder, action, idField),
                last -> encodeListToken(last, region, sortBy, sortOrder, action, idField));
    }

    private Comparator<ListSortKey> listComparator(String sortBy, String sortOrder) {
        Comparator<ListSortKey> comparator = switch (sortBy == null ? "NAME" : sortBy) {
            case "NAME" -> Comparator.comparing(ListSortKey::name);
            case "CREATED_TIME" -> Comparator.comparing(ListSortKey::created,
                    Comparator.nullsFirst(Comparator.naturalOrder()));
            case "LAST_MODIFIED_TIME" -> Comparator.comparing(ListSortKey::lastModified,
                    Comparator.nullsFirst(Comparator.naturalOrder()));
            default -> throw new AwsException("InvalidInputException", "Invalid sortBy: " + sortBy, 400);
        };
        if (isDescendingSortOrder(sortOrder, false)) {
            comparator = comparator.reversed();
        }
        return comparator.thenComparing(ListSortKey::name).thenComparing(ListSortKey::id);
    }

    private ListSortKey decodeListToken(String token, String region, String sortBy,
                                        String sortOrder, String action, String idField) {
        JsonNode cursor = CodeBuildPagination.readToken(token);
        JsonNode lastName = cursor == null ? null : cursor.path("lastName");
        JsonNode sortValue = cursor == null ? null : cursor.path("sortValue");
        JsonNode lastId = cursor == null || idField == null ? null : cursor.path(idField);
        if (cursor == null || !action.equals(JsonNodes.asText(cursor.path("action"), null))
                || !region.equals(JsonNodes.asText(cursor.path("region"), null))
                || !cursor.has("sortBy") || !Objects.equals(sortBy, JsonNodes.asText(cursor.path("sortBy"), null))
                || !cursor.has("sortOrder") || !Objects.equals(sortOrder, JsonNodes.asText(cursor.path("sortOrder"), null))
                || !lastName.isString() || JsonNodes.asText(lastName).isEmpty()
                || idField != null && (!lastId.isString() || JsonNodes.asText(lastId).isEmpty())
                || (sortBy == null || "NAME".equals(sortBy)) && !sortValue.isNull()
                || !sortValue.isNull() && !sortValue.isNumber()) {
            throw new AwsException("InvalidInputException", "Invalid nextToken", 400);
        }
        Double value = sortValue.isNull() ? null : JsonNodes.asDouble(sortValue, 0.0);
        if (value != null && !Double.isFinite(value)) {
            throw new AwsException("InvalidInputException", "Invalid nextToken", 400);
        }
        String name = JsonNodes.asText(lastName);
        return new ListSortKey(value, value, name, idField == null ? name : JsonNodes.asText(lastId));
    }

    private String encodeListToken(ListSortKey last, String region, String sortBy,
                                    String sortOrder, String action, String idField) {
        Double value = switch (sortBy == null ? "NAME" : sortBy) {
            case "CREATED_TIME" -> last.created();
            case "LAST_MODIFIED_TIME" -> last.lastModified();
            default -> null;
        };
        ObjectNode cursor = CodeBuildPagination.newToken();
        cursor.put("action", action);
        cursor.put("region", region);
        cursor.put("sortBy", sortBy);
        cursor.put("sortOrder", sortOrder);
        if (idField != null) {
            cursor.put(idField, last.id());
        }
        cursor.put("lastName", last.name());
        cursor.put("sortValue", value);
        return CodeBuildPagination.writeToken(cursor);
    }

    public record ReportGroupPage(List<String> reportGroups, String nextToken) {
    }

    private record ListSortKey(Double created, Double lastModified, String name, String id) {
    }

    // ---- Source Credentials ----

    public SourceCredential importSourceCredentials(String region, String account,
                                                     String token, String serverType, String authType,
                                                     Boolean shouldOverwrite) {
        Map<String, SourceCredential> store = sourceCredentialsFor(region);
        // One credential per serverType+authType combo — overwrite existing by default
        String key = serverType + "/" + authType;
        SourceCredential existing = store.values().stream()
                .filter(c -> c.getServerType().equals(serverType) && c.getAuthType().equals(authType))
                .findFirst().orElse(null);
        if (existing != null && Boolean.FALSE.equals(shouldOverwrite)) {
            throw new AwsException("ResourceAlreadyExistsException",
                    "Source credentials already exist for " + serverType + "/" + authType, 400);
        }

        String arn = AwsArnUtils.Arn.of("codebuild", region, account, "token/" + serverType.toLowerCase() + "-" + UUID.randomUUID()).toString();
        if (existing != null) {
            arn = existing.getArn();
            store.remove(existing.getArn());
        }

        SourceCredential cred = new SourceCredential();
        cred.setArn(arn);
        cred.setServerType(serverType);
        cred.setAuthType(authType);
        // Token is accepted but not stored in plaintext in a returned field
        store.put(arn, cred);
        persistRegion(sourceCredentials, region);
        return cred;
    }

    public List<SourceCredential> listSourceCredentials(String region) {
        return new ArrayList<>(sourceCredentialsFor(region).values());
    }

    public void deleteSourceCredentials(String region, String arn) {
        Map<String, SourceCredential> store = sourceCredentialsFor(region);
        if (store.remove(arn) == null) {
            throw new AwsException("ResourceNotFoundException",
                    "Source credentials not found: " + arn, 400);
        }
        persistRegion(sourceCredentials, region);
    }

    // ---- Curated Environment Images ----

    public List<Map<String, Object>> listCuratedEnvironmentImages() {
        // Return the standard CodeBuild curated platform/language/image list
        return List.of(
                Map.of("platform", "AMAZON_LINUX_2",
                        "languages", List.of(
                                Map.of("language", "JAVA",
                                        "images", List.of(
                                                Map.of("name", "aws/codebuild/amazonlinux2-x86_64-standard:5.0",
                                                        "description", "AWS CodeBuild - amazonlinux2 - 5.0",
                                                        "versions", List.of("aws/codebuild/amazonlinux2-x86_64-standard:5.0")))),
                                Map.of("language", "PYTHON",
                                        "images", List.of(
                                                Map.of("name", "aws/codebuild/amazonlinux2-x86_64-standard:5.0",
                                                        "description", "AWS CodeBuild - amazonlinux2 - 5.0",
                                                        "versions", List.of("aws/codebuild/amazonlinux2-x86_64-standard:5.0")))),
                                Map.of("language", "NODE_JS",
                                        "images", List.of(
                                                Map.of("name", "aws/codebuild/amazonlinux2-x86_64-standard:5.0",
                                                        "description", "AWS CodeBuild - amazonlinux2 - 5.0",
                                                        "versions", List.of("aws/codebuild/amazonlinux2-x86_64-standard:5.0")))))),
                Map.of("platform", "UBUNTU",
                        "languages", List.of(
                                Map.of("language", "JAVA",
                                        "images", List.of(
                                                Map.of("name", "aws/codebuild/standard:7.0",
                                                        "description", "AWS CodeBuild - Ubuntu - 7.0",
                                                        "versions", List.of("aws/codebuild/standard:7.0")))),
                                Map.of("language", "PYTHON",
                                        "images", List.of(
                                                Map.of("name", "aws/codebuild/standard:7.0",
                                                        "description", "AWS CodeBuild - Ubuntu - 7.0",
                                                        "versions", List.of("aws/codebuild/standard:7.0")))),
                                Map.of("language", "NODE_JS",
                                        "images", List.of(
                                                Map.of("name", "aws/codebuild/standard:7.0",
                                                        "description", "AWS CodeBuild - Ubuntu - 7.0",
                                                        "versions", List.of("aws/codebuild/standard:7.0")))))));
    }

    private void validateProjectName(String name) {
        if (name == null || name.length() < 2 || name.length() > 150) {
            throw new AwsException("InvalidInputException",
                    "Project name must be between 2 and 150 characters", 400);
        }
    }

    // ---- Builds ----

    public Build startBuild(String region, String account, String projectName,
                            String buildspecOverride,
                            ProjectEnvironment environmentOverride,
                            ProjectArtifacts artifactsOverride,
                            String sourceVersion,
                            Integer timeoutOverride,
                            String imageOverride,
                            String computeTypeOverride) {
        return startBuild(region, account, projectName, buildspecOverride, environmentOverride, artifactsOverride,
                sourceVersion, timeoutOverride, imageOverride, computeTypeOverride, BuildTrigger.USER);
    }

    /** Starts the build of a webhook event, of the version of the source the event names. */
    Build startWebhookBuild(String region, String account, String projectName, String sourceVersion,
                            BuildTrigger trigger) {
        return startBuild(region, account, projectName, null, null, null, sourceVersion, null, null, null, trigger);
    }

    private Build startBuild(String region, String account, String projectName, String buildspecOverride,
                             ProjectEnvironment environmentOverride, ProjectArtifacts artifactsOverride,
                             String sourceVersion, Integer timeoutOverride, String imageOverride,
                             String computeTypeOverride, BuildTrigger trigger) {
        Project project = projectsFor(region).get(projectName);
        if (project == null) {
            throw new AwsException("ResourceNotFoundException", "Project not found: " + projectName, 400);
        }
        ProjectEnvironment env = buildEnvironment(project.getEnvironment(), environmentOverride, imageOverride,
                computeTypeOverride);
        refusePrivilegedUnlessAllowed(env);

        String counterKey = account + ":" + region + ":" + projectName;
        AtomicLong counter = buildCounters.computeIfAbsent(counterKey,
                key -> new AtomicLong(persistedBuildCounters.getOrDefault(key, 0L)));
        long buildNumber;
        synchronized (counter) {
            buildNumber = counter.incrementAndGet();
            persistedBuildCounters.put(counterKey, buildNumber);
        }

        String buildId = projectName + ":" + buildNumber;
        String arn = AwsArnUtils.Arn.of("codebuild", region, account, "build/" + buildId).toString();

        Build build = new Build();
        build.setId(buildId);
        build.setArn(arn);
        build.setBuildNumber(buildNumber);
        build.setBuildStatus("IN_PROGRESS");
        build.setBuildComplete(false);
        build.setCurrentPhase("SUBMITTED");
        build.setProjectName(projectName);
        build.setInitiator(trigger.initiator());
        build.setSourceVersion(sourceVersion != null ? sourceVersion : project.getSourceVersion());
        build.setResolvedSourceVersion(trigger.resolvedSourceVersion());
        build.setWebhookVariables(trigger.variables());
        build.setStartTime(EpochSeconds.fromInstant(Instant.now()));
        build.setSource(project.getSource());
        build.setArtifacts(artifactsOverride != null ? artifactsOverride : project.getArtifacts());
        build.setTimeoutInMinutes(timeoutOverride != null ? timeoutOverride : project.getTimeoutInMinutes());
        build.setQueuedTimeoutInMinutes(project.getQueuedTimeoutInMinutes());
        build.setEncryptionKey(project.getEncryptionKey());
        build.setVpcConfig(project.getVpcConfig());

        build.setEnvironment(env);

        build.setPhases(new CopyOnWriteArrayList<>());

        buildsFor(account, region).put(buildId, build);
        if (buildspecOverride != null && !buildspecOverride.isBlank()) {
            buildspecOverridesFor(account, region).put(buildId, buildspecOverride);
        }
        Build responseBuild = copyBuild(build);

        runner.startBuild(region, build, project, buildspecOverride);

        return responseBuild;
    }

    /**
     * The build's own environment: the project's with StartBuild's overrides applied, each override
     * replacing the project's value, as {@code privilegedModeOverride} does on AWS. It is a copy, so
     * an UpdateProject after StartBuild changes neither what the build reports nor how the runner
     * starts its container.
     */
    static ProjectEnvironment buildEnvironment(ProjectEnvironment projectEnvironment, ProjectEnvironment override,
                                               String imageOverride, String computeTypeOverride) {
        if (projectEnvironment == null && override == null && imageOverride == null && computeTypeOverride == null) {
            return null;
        }
        ProjectEnvironment env = new ProjectEnvironment();
        for (ProjectEnvironment source : new ProjectEnvironment[]{projectEnvironment, override}) {
            if (source == null) {
                continue;
            }
            if (source.getType() != null) {
                env.setType(source.getType());
            }
            if (source.getImage() != null) {
                env.setImage(source.getImage());
            }
            if (source.getComputeType() != null) {
                env.setComputeType(source.getComputeType());
            }
            if (source.getEnvironmentVariables() != null) {
                env.setEnvironmentVariables(new ArrayList<>(source.getEnvironmentVariables()));
            }
            if (source.getPrivilegedMode() != null) {
                env.setPrivilegedMode(source.getPrivilegedMode());
            }
            if (source.getCertificate() != null) {
                env.setCertificate(source.getCertificate());
            }
            if (source.getImagePullCredentialsType() != null) {
                env.setImagePullCredentialsType(source.getImagePullCredentialsType());
            }
        }
        if (imageOverride != null) {
            env.setImage(imageOverride);
        }
        if (computeTypeOverride != null) {
            env.setComputeType(computeTypeOverride);
        }
        return env;
    }

    /**
     * The runner starts the container privileged when the build's environment asks for it, so such a
     * build is refused here, before it is recorded, unless the operator has set
     * {@code floci.services.codebuild.allow-privileged-containers}.
     */
    private void refusePrivilegedUnlessAllowed(ProjectEnvironment buildEnvironment) {
        if (config.services().codebuild().allowPrivilegedContainers()) {
            return;
        }
        if (buildEnvironment != null && Boolean.TRUE.equals(buildEnvironment.getPrivilegedMode())) {
            throw new AwsException("InvalidInputException",
                    "Privileged mode requires floci.services.codebuild.allow-privileged-containers"
                            + " (FLOCI_SERVICES_CODEBUILD_ALLOW_PRIVILEGED_CONTAINERS) to be enabled.", 400);
        }
    }

    public Build getBuild(String region, String account, String buildId) {
        Build build = buildsFor(account, region).get(buildId);
        if (build == null) {
            throw new AwsException("ResourceNotFoundException", "Build not found: " + buildId, 400);
        }
        return build;
    }

    public List<Build> batchGetBuilds(String region, String account, List<String> buildIds) {
        Map<String, Build> store = buildsFor(account, region);
        return buildIds.stream()
                .map(store::get)
                .filter(b -> b != null)
                .collect(Collectors.toList());
    }

    public List<String> listBuilds(String region, String account, String sortOrder) {
        Comparator<String> comparator = Comparator.naturalOrder();
        if (isDescendingSortOrder(sortOrder, true)) {
            comparator = comparator.reversed();
        }
        return buildsFor(account, region).keySet().stream()
                .sorted(comparator)
                .toList();
    }

    public List<String> listBuildsForProject(String region, String account, String projectName,
                                             String sortOrder) {
        Comparator<Build> comparator = Comparator.comparing(Build::getBuildNumber)
                .thenComparing(Build::getId);
        if (isDescendingSortOrder(sortOrder, true)) {
            comparator = comparator.reversed();
        }
        return buildsFor(account, region).values().stream()
                .filter(b -> projectName.equals(b.getProjectName()))
                .sorted(comparator)
                .map(Build::getId)
                .toList();
    }

    public BuildPage listBuildsPage(String region, String account, String sortOrder, String nextToken) {
        return paginateBuilds(region, account, null, sortOrder, nextToken, false);
    }

    public BuildPage listBuildsForProjectPage(String region, String account, String projectName,
                                              String sortOrder, String nextToken) {
        if (projectName == null || projectName.isEmpty()) {
            throw new AwsException("InvalidInputException", "projectName is required", 400);
        }
        return paginateBuilds(region, account, projectName, sortOrder, nextToken, true);
    }

    private BuildPage paginateBuilds(String region, String account, String projectName,
                                     String sortOrder, String nextToken, boolean forProject) {
        Comparator<Build> comparator = forProject
                ? Comparator.comparing(Build::getBuildNumber).thenComparing(Build::getId)
                : Comparator.comparing(Build::getId);
        if (isDescendingSortOrder(sortOrder, true)) {
            comparator = comparator.reversed();
        }
        List<Build> sorted = buildsFor(account, region).values().stream()
                .filter(build -> !forProject || projectName.equals(build.getProjectName()))
                .sorted(comparator)
                .toList();
        if (forProject && sortOrder != null && sorted.size() > LIST_BUILDS_PAGE_SIZE) {
            throw new AwsException("InvalidInputException",
                    "sortOrder cannot be set when a project has more than 100 builds", 400);
        }

        String action = forProject ? "ListBuildsForProject" : "ListBuilds";
        CodeBuildPagination.Page<Build> page = CodeBuildPagination.page(sorted, comparator, LIST_BUILDS_PAGE_SIZE,
                nextToken,
                token -> decodeBuildToken(token, action, region, account, projectName, sortOrder, forProject),
                last -> encodeBuildToken(last, action, region, account, projectName, sortOrder, forProject));
        return new BuildPage(page.items().stream().map(Build::getId).toList(), page.nextToken());
    }

    private Build decodeBuildToken(String token, String action, String region, String account,
                                   String projectName, String sortOrder, boolean forProject) {
        JsonNode cursor = CodeBuildPagination.readToken(token);
        if (cursor == null || !cursor.isObject()
                || !action.equals(JsonNodes.asText(cursor.path("action"), null))
                || !region.equals(JsonNodes.asText(cursor.path("region"), null))
                || !account.equals(JsonNodes.asText(cursor.path("account"), null))
                || !cursor.has("projectName")
                || !Objects.equals(projectName, JsonNodes.asText(cursor.path("projectName"), null))
                || !cursor.has("sortOrder")
                || !Objects.equals(sortOrder, JsonNodes.asText(cursor.path("sortOrder"), null))
                || !cursor.path("lastId").isString() || JsonNodes.asText(cursor.path("lastId")).isEmpty()
                || forProject && (!cursor.path("buildNumber").isIntegralNumber()
                        || !JsonNodes.canConvertToLong(cursor.path("buildNumber")))) {
            throw new AwsException("InvalidInputException", "Invalid nextToken", 400);
        }
        Build anchor = new Build();
        anchor.setId(JsonNodes.asText(cursor.path("lastId")));
        if (forProject) {
            anchor.setBuildNumber(JsonNodes.longValue(cursor.path("buildNumber")));
        }
        return anchor;
    }

    private String encodeBuildToken(Build last, String action, String region, String account,
                                    String projectName, String sortOrder, boolean forProject) {
        ObjectNode cursor = CodeBuildPagination.newToken();
        cursor.put("action", action);
        cursor.put("region", region);
        cursor.put("account", account);
        cursor.put("projectName", projectName);
        cursor.put("sortOrder", sortOrder);
        cursor.put("lastId", last.getId());
        if (forProject) {
            cursor.put("buildNumber", last.getBuildNumber());
        }
        return CodeBuildPagination.writeToken(cursor);
    }

    public record BuildPage(List<String> ids, String nextToken) {
    }

    private boolean isDescendingSortOrder(String sortOrder, boolean defaultDescending) {
        if (sortOrder != null && !"ASCENDING".equals(sortOrder) && !"DESCENDING".equals(sortOrder)) {
            throw new AwsException("InvalidInputException", "Invalid sortOrder: " + sortOrder, 400);
        }
        return sortOrder == null ? defaultDescending : "DESCENDING".equals(sortOrder);
    }

    /** The ARNs of the builds deleted, which AWS gives for an id no build has too, and of those still running. */
    public record DeletedBuilds(List<String> deleted, List<String> running) {
    }

    public DeletedBuilds batchDeleteBuilds(String region, String account, List<String> ids) {
        Map<String, Build> store = buildsFor(account, region);
        List<String> deleted = new ArrayList<>();
        List<String> running = new ArrayList<>();
        String prefix = AwsArnUtils.Arn.of("codebuild", region, account, "build/").toString();
        for (String given : ids) {
            if (AwsArnUtils.isArnFor(given, "codebuild", "build") && !given.startsWith(prefix)) {
                throw new AwsException("InvalidInputException",
                        "The build is of another account or Region: " + given, 400);
            }
        }
        for (String given : ids) {
            String id = given.startsWith(prefix) ? given.substring(prefix.length()) : given;
            Build build = store.get(id);
            String arn = prefix + id;
            if (build != null && !Boolean.TRUE.equals(build.getBuildComplete())) {
                running.add(arn);
                continue;
            }
            store.remove(id);
            buildspecOverridesFor(account, region).remove(id);
            deleted.add(arn);
        }
        return new DeletedBuilds(deleted, running);
    }

    public void stopBuild(String region, String account, String buildId) {
        Build build = buildsFor(account, region).get(buildId);
        if (build == null) {
            throw new AwsException("ResourceNotFoundException", "Build not found: " + buildId, 400);
        }
        runner.stopBuild(build.getArn());
    }

    public Build retryBuild(String region, String account, String buildId) {
        Build original = getBuild(region, account, buildId);
        String buildspecOverride = buildspecOverridesFor(account, region).get(original.getId());
        return startBuild(region, account, original.getProjectName(),
                buildspecOverride, original.getEnvironment(), original.getArtifacts(),
                original.getSourceVersion(), original.getTimeoutInMinutes(), null, null,
                new BuildTrigger(BuildTrigger.USER.initiator(), original.getResolvedSourceVersion(),
                        original.getWebhookVariables()));
    }

    private Build copyBuild(Build source) {
        Build copy = new Build();
        copy.setId(source.getId());
        copy.setArn(source.getArn());
        copy.setBuildNumber(source.getBuildNumber());
        copy.setBuildStatus(source.getBuildStatus());
        copy.setBuildComplete(source.getBuildComplete());
        copy.setCurrentPhase(source.getCurrentPhase());
        copy.setProjectName(source.getProjectName());
        copy.setInitiator(source.getInitiator());
        copy.setStartTime(source.getStartTime());
        copy.setEndTime(source.getEndTime());
        copy.setSource(source.getSource());
        copy.setArtifacts(source.getArtifacts());
        copy.setEnvironment(source.getEnvironment());
        copy.setLogs(source.getLogs());
        copy.setPhases(source.getPhases() != null ? new ArrayList<>(source.getPhases()) : null);
        copy.setTimeoutInMinutes(source.getTimeoutInMinutes());
        copy.setQueuedTimeoutInMinutes(source.getQueuedTimeoutInMinutes());
        copy.setEncryptionKey(source.getEncryptionKey());
        copy.setVpcConfig(source.getVpcConfig());
        copy.setSourceVersion(source.getSourceVersion());
        copy.setResolvedSourceVersion(source.getResolvedSourceVersion());
        copy.setWebhookVariables(source.getWebhookVariables());
        return copy;
    }
}
