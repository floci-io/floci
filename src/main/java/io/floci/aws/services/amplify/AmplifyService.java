package io.floci.aws.services.amplify;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.core.common.StarWildcard;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplify.RoleCredentials.Role;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.amplify.model.AutoBranchCreationConfig;
import io.floci.aws.services.amplify.model.BackendEnvironment;
import io.floci.aws.services.amplify.model.Branch;
import io.floci.aws.services.amplify.model.DomainAssociation;
import io.floci.aws.services.amplify.model.DomainAssociation.SubDomain;
import io.floci.aws.services.amplify.model.Job;
import io.floci.aws.services.amplify.model.Webhook;
import io.floci.aws.services.wafv2.WafV2Service;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Amplify Hosting's apps, branches, webhooks and backend environments, kept per account and Region. */
@ApplicationScoped
public class AmplifyService implements AccountPurgeable, Resettable, TagHandler {

    static final String SERVICE = "amplify";

    /** The default domain every app is served under, whatever its Region. */
    private static final String DEFAULT_DOMAIN = "amplifyapp.com";
    /** Where a site has a local name, which {@link #SITE_HOST} takes as well. */
    private static final List<String> LOCAL_SITE_DOMAINS = List.of("amplifyapp.localhost.floci.io",
            "amplifyapp.localhost");
    private static final Pattern SITE_HOST = Pattern.compile(
            "([a-z0-9-]+)\\.(d[a-z0-9]+)\\.amplifyapp\\.(?:com|localhost(?:\\.floci\\.io)?)(?::\\d+)?");
    private static final String PRODUCTION = "PRODUCTION";

    // Amplify Hosting User Guide, "Amplify Hosting service quotas".
    private static final int MAX_APPS = 25;
    private static final int MAX_BRANCHES_PER_APP = 50;
    private static final int MAX_WEBHOOKS_PER_APP = 50;

    // The most the model lets one page hold, which is the page size of a request that names none.
    private static final int MAX_APPS_PER_PAGE = 100;
    private static final int MAX_PER_PAGE = 50;
    private static final int MAX_TAGS = 50;

    private static final String ID_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final int ID_LENGTH = 13;
    private static final int WEBHOOK_TOKEN_BYTES = 32;
    private static final Pattern WEBHOOK_TOKEN = Pattern.compile("[?&]token=([0-9a-f]+)");
    private static final Pattern TAGGABLE = Pattern.compile("apps/([^/]+)(?:/branches/(.+))?");
    /** A webhook by the ARN Amplify gives it, or by the one IAM's service reference names it with. */
    private static final Pattern WEBHOOK = Pattern.compile("(?:apps/([^/]+)/)?webhooks/([^/]+)");

    /** Members an update leaves as they are when it sends them empty: AWS does not clear them. */
    private static final List<String> NOT_CLEARED = List.of("description", "iamServiceRoleArn", "basicAuthCredentials");

    /** The characters of a branch's name, which the model leaves open. */
    private static final Pattern BRANCH_NAME = Pattern.compile("[A-Za-z0-9/_.-]+");
    /** The form of a backend environment's name, which the model leaves open. */
    private static final Pattern ENVIRONMENT_NAME = Pattern.compile("[a-z]{2,10}");

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final ObjectMapper YAML = JacksonConfig.yamlMapper();

    private final AccountAwareStorageBackend<App> apps;
    private final AccountAwareStorageBackend<Branch> branches;
    private final AccountAwareStorageBackend<Webhook> webhooks;
    private final AccountAwareStorageBackend<BackendEnvironment> environments;
    private final AmplifyJobStore jobs;
    private final AmplifyVisits visits;
    private final AmplifyDomainStore domains;
    private final RegionResolver regionResolver;
    private final TlsCertificateManager certificates;
    private final WafV2Service waf;
    private final RoleCredentials credentials;
    // Taken before a Region's lock, never inside it.
    private final Object pinLock = new Object();
    private final StripedLocks locks = new StripedLocks(64);
    private final SecureRandom random = new SecureRandom();

    @Inject
    public AmplifyService(StorageFactory storageFactory, AmplifyJobStore jobs, AmplifyVisits visits,
                          AmplifyDomainStore domains, RegionResolver regionResolver,
                          TlsCertificateManager certificates, WafV2Service waf, RoleCredentials credentials) {
        this(storageFactory.create(SERVICE, "amplify-apps.json", new TypeReference<Map<String, App>>() {}),
                storageFactory.create(SERVICE, "amplify-branches.json", new TypeReference<Map<String, Branch>>() {}),
                storageFactory.create(SERVICE, "amplify-webhooks.json", new TypeReference<Map<String, Webhook>>() {}),
                storageFactory.create(SERVICE, "amplify-backend-environments.json",
                        new TypeReference<Map<String, BackendEnvironment>>() {}),
                jobs, visits, domains, regionResolver, certificates, waf, credentials);
    }

    AmplifyService(AccountAwareStorageBackend<App> apps, AccountAwareStorageBackend<Branch> branches,
                   AccountAwareStorageBackend<Webhook> webhooks,
                   AccountAwareStorageBackend<BackendEnvironment> environments, AmplifyJobStore jobs,
                   AmplifyVisits visits, AmplifyDomainStore domains, RegionResolver regionResolver,
                   TlsCertificateManager certificates, WafV2Service waf, RoleCredentials credentials) {
        this.apps = apps;
        this.branches = branches;
        this.webhooks = webhooks;
        this.environments = environments;
        this.jobs = jobs;
        this.visits = visits;
        this.domains = domains;
        this.regionResolver = regionResolver;
        this.certificates = certificates;
        this.waf = waf;
        this.credentials = credentials;
    }

    // ------------------------------------------------------------------ apps

    public App createApp(JsonNode body, String region) {
        AmplifyRequestShapes.check("CreateApp", body);
        App app = read(members("CreateApp", body), new App());
        settle(app);
        String pinnedId = ReservedTags.extractOverrideApiId(app.getTags());
        if (pinnedId != null) {
            AmplifyRequestShapes.check("GetApp", MAPPER.createObjectNode().put("appId", pinnedId));
        }
        app.setTags(ReservedTags.stripReservedTags(app.getTags()));
        if (pinnedId == null) {
            return createApp(app, null, body, region);
        }
        synchronized (pinLock) {
            // The id is in the host of the app's sites, which no other account or Region can have too.
            if (inAnyAccount(pinnedId).isPresent()) {
                throw badRequest("App " + pinnedId + " already exists.");
            }
            return createApp(app, pinnedId, body, region);
        }
    }

    /**
     * Has builds sign in to the app's repository with the token of the request, which is in no answer. Under the lock
     * of the Region, so that a deletion does not leave the token behind.
     */
    private App keepingToken(JsonNode body, App app, String region) {
        String token = body.path("accessToken").stringValue(body.path("oauthToken").stringValue(null));
        if (token != null) {
            jobs.useToken(region, app.getAppId(), app.getRepository(), token);
        }
        return app;
    }

    private App createApp(App app, String pinnedId, JsonNode body, String region) {
        synchronized (lock(region)) {
            if (inRegion(apps, region + "/").size() >= MAX_APPS) {
                throw limitExceeded("You have reached the maximum number of apps in this account: " + MAX_APPS + ".");
            }
            String appId = pinnedId == null ? newAppId() : pinnedId;
            app.setAppId(appId);
            app.setAppArn(regionResolver.buildArn(SERVICE, region, "apps/" + appId));
            app.setDefaultDomain(appId + "." + DEFAULT_DOMAIN);
            app.setCreateTime(EpochSeconds.fromInstant(Instant.now()));
            app.setUpdateTime(app.getCreateTime());
            checkRole(app.getIamServiceRoleArn(), branchArns(app, region));
            checkRole(app.getComputeRoleArn(), branchArns(app, region));
            apps.put(appKey(region, appId), app);
            return keepingToken(body, app, region);
        }
    }

    public App getApp(String appId, String region) {
        AmplifyRequestShapes.check("GetApp", MAPPER.createObjectNode().put("appId", appId));
        return requireApp(appId, region);
    }

    public PaginatedResult<App> listApps(Integer maxResults, String nextToken, String region) {
        AmplifyRequestShapes.check("ListApps", page(MAPPER.createObjectNode(), maxResults, nextToken));
        return paginate(inRegion(apps, region + "/"), App::getAppId, maxResults, MAX_APPS_PER_PAGE, nextToken,
                "apps/" + region);
    }

    public App updateApp(String appId, JsonNode body, String region) {
        AmplifyRequestShapes.check("UpdateApp", identified(body).put("appId", appId));
        synchronized (lock(region)) {
            App before = requireApp(appId, region);
            App app = read(changes("UpdateApp", body), copy(before, App.class));
            settle(app);
            if (body.hasNonNull("iamServiceRoleArn")) {
                checkRole(app.getIamServiceRoleArn(), branchArns(app, region));
            }
            if (body.hasNonNull("computeRoleArn")) {
                checkRole(app.getComputeRoleArn(), branchArns(app, region));
            }
            app.setUpdateTime(EpochSeconds.fromInstant(Instant.now()));
            apps.put(appKey(region, appId), app);
            if (!Objects.equals(before.getComputeRoleArn(), app.getComputeRoleArn())) {
                jobs.stopServers(region, appId, branch -> true);
            }
            return keepingToken(body, app, region);
        }
    }

    /**
     * Refuses a role that Amplify cannot assume: "If the trust relationship isn't defined correctly, you will get an
     * error when you try to add the role" (Amplify Hosting User Guide, "Adding an SSR Compute role"). The guide does
     * not give the error.
     *
     * @param branchArns the branches it is for, one of which is enough
     */
    private void checkRole(String roleArn, Stream<String> branchArns) {
        if (roleArn == null || roleArn.isEmpty()) {
            return;
        }
        List<Optional<String>> refusals = branchArns
                .map(branchArn -> credentials.refusal(role(roleArn, branchArn, "check"))).toList();
        if (refusals.stream().allMatch(Optional::isPresent)) {
            throw badRequest("Amplify cannot assume the role: " + refusals.getLast().orElseThrow());
        }
    }

    /**
     * The branches of the app, and any it may get. "The value of {@code aws:SourceArn} must be the branch ARN of the
     * Amplify app" (Amplify Hosting User Guide, "Cross-service confused deputy prevention").
     */
    private Stream<String> branchArns(App app, String region) {
        return Stream.concat(inRegion(branches, appPrefix(region, app.getAppId())).stream().map(Branch::getBranchArn),
                Stream.of(app.getAppArn() + "/branches/*"));
    }

    private static Role role(String arn, String sourceArn, String sessionName) {
        return arn == null || arn.isEmpty() ? null : new Role(SERVICE, arn, sourceArn,
                AwsArnUtils.parse(sourceArn).accountId(), sessionName, null);
    }

    /** What builds of the branch call AWS as, or null for an app without a service role. */
    static Role serviceRole(App app, Branch branch) {
        return role(app.getIamServiceRoleArn(), branch.getBranchArn(), "AmplifyBuild-" + app.getAppId());
    }

    /** What the server of the branch calls AWS as: its own compute role, or else the app's, or null for neither. */
    static Role computeRole(HostedBranch hosted) {
        String own = hosted.branch().getComputeRoleArn();
        return role(own == null || own.isEmpty() ? hosted.app().getComputeRoleArn() : own,
                hosted.branch().getBranchArn(), "AmplifyCompute-" + hosted.app().getAppId());
    }

    /** Puts {@code prior} back in place of what an update made of it. */
    public void restore(App prior, String region) {
        synchronized (lock(region)) {
            requireApp(prior.getAppId(), region);
            apps.put(appKey(region, prior.getAppId()), prior);
        }
    }

    /** Puts {@code prior} back in place of what an update made of it, but for the jobs it has had since. */
    public void restore(String appId, Branch prior, String region) {
        synchronized (lock(region)) {
            Branch current = requireBranch(appId, prior.getBranchName(), region);
            prior.setActiveJobId(current.getActiveJobId());
            prior.setLastJobNumber(current.getLastJobNumber());
            prior.setTotalNumberOfJobs(current.getTotalNumberOfJobs());
            branches.put(inAppKey(region, appId, prior.getBranchName()), prior);
        }
    }

    /** Puts {@code prior} back in place of what an update made of it. */
    public void restore(Webhook prior, String region) {
        synchronized (lock(region)) {
            requireWebhook(prior.getWebhookId(), region);
            webhooks.put(webhookKey(region, prior.getWebhookId()), prior);
        }
    }

    /** A deleted app, with the production branch it had. */
    public record DeletedApp(App app, Optional<ProductionBranch> productionBranch, Optional<String> webAclArn) {
    }

    public DeletedApp deleteApp(String appId, String region) {
        AmplifyRequestShapes.check("DeleteApp", MAPPER.createObjectNode().put("appId", appId));
        synchronized (lock(region)) {
            App app = requireApp(appId, region);
            Optional<ProductionBranch> productionBranch = productionBranch(app);
            Optional<String> webAclArn = webAclArn(app);
            domains.deleteOfApp(region, appId);
            jobs.deleteOfApp(region, appId);
            for (Branch branch : inRegion(branches, appPrefix(region, appId))) {
                branches.delete(inAppKey(region, appId, branch.getBranchName()));
            }
            for (Webhook webhook : webhooksOf(appId, region)) {
                webhooks.delete(webhookKey(region, webhook.getWebhookId()));
            }
            for (BackendEnvironment environment : inRegion(environments, appPrefix(region, appId))) {
                environments.delete(inAppKey(region, appId, environment.getEnvironmentName()));
            }
            apps.delete(appKey(region, appId));
            visits.deleteOfApp(app);
            waf.releaseResource(app.getAppArn());
            return new DeletedApp(app, productionBranch, webAclArn);
        }
    }

    /** The web ACL WAF v2 has associated with the app. */
    public Optional<String> webAclArn(App app) {
        return waf.associatedWebAclArn(app.getAppArn());
    }

    /** The branch an app reports as its own, with the job that last deployed it, if one did. */
    public record ProductionBranch(String name, Optional<Job> deployed) {
    }

    /** The app's branch whose stage is {@code PRODUCTION}. */
    public Optional<ProductionBranch> productionBranch(App app) {
        String region = AwsArnUtils.parse(app.getAppArn()).region();
        return inRegion(branches, appPrefix(region, app.getAppId())).stream()
                .filter(branch -> PRODUCTION.equals(branch.getStage()))
                .min(Comparator.comparing(Branch::getBranchName))
                .map(branch -> new ProductionBranch(branch.getBranchName(), activeJob(app.getAppId(), branch, region)));
    }

    private Optional<Job> activeJob(String appId, Branch branch, String region) {
        return branch.getActiveJobId() == null ? Optional.empty()
                : jobs.find(region, appId, branch.getBranchName(), Integer.parseInt(branch.getActiveJobId()));
    }

    /** A branch with a site of its own, and the job it was last deployed by, if one did. */
    public record HostedBranch(String accountId, String region, App app, Branch branch, Optional<Job> deployed) {
    }

    /**
     * An app a site's host names, and the host's label for the branch.
     *
     * @param branchName the branch a custom domain leads the host to, else null: the label then names it
     */
    public record HostedApp(String accountId, String region, App app, String label, String branchName) {
    }

    /**
     * The app of {@code host}, {@code <branch>.<app>.amplifyapp.com} or a local name of it. A visitor signs nothing, so
     * it is looked up in every account and Region.
     */
    public Optional<HostedApp> hostedApp(String host) {
        String name = host.toLowerCase(Locale.ROOT);
        if (name.contains(".amplifyapp.")) {
            Matcher site = SITE_HOST.matcher(name);
            if (site.matches()) {
                return inAnyAccount(site.group(2)).map(entry -> new HostedApp(entry.accountId(),
                        AwsArnUtils.parse(entry.value().getAppArn()).region(), entry.value(), site.group(1), null));
            }
        }
        return appOfCustomDomain(RequestHost.withoutPort(host));
    }

    /** The app of a custom domain's host. A name of its own wins over wildcards, and of those the longest. */
    private Optional<HostedApp> appOfCustomDomain(String host) {
        Optional<HostedApp> wildcard = Optional.empty();
        int longest = 0;
        for (DomainAssociation domain : domains.inEveryAccount()) {
            for (SubDomain subDomain : domain.subDomains()) {
                String name = domain.hostOf(subDomain);
                boolean exact = name.equalsIgnoreCase(host);
                if ((exact || name.startsWith("*.") && StarWildcard.matches(
                        name.toLowerCase(Locale.ROOT), host.toLowerCase(Locale.ROOT)))
                        && domains.isVerified(domain, subDomain)) {
                    Optional<HostedApp> found = inAnyAccount(domain.appId()).flatMap(entry -> branches
                            .getForAccount(entry.accountId(),
                                    inAppKey(domain.region(), domain.appId(), subDomain.branchName()))
                            .map(branch -> new HostedApp(entry.accountId(), domain.region(), entry.value(),
                                    branch.getDisplayName(), branch.getBranchName())));
                    if (exact) {
                        return found;
                    }
                    if (name.length() > longest) {
                        wildcard = found;
                        longest = name.length();
                    }
                }
            }
        }
        return wildcard;
    }

    /** The branch the host names. Of two with the same label, the older one has the host. */
    public Optional<HostedBranch> hostedBranch(HostedApp hosted) {
        String region = hosted.region();
        App app = hosted.app();
        return RequestScopes.callAs(hosted.accountId(), region, () ->
                inRegion(branches, appPrefix(region, app.getAppId())).stream()
                        .filter(branch -> hosted.branchName() == null
                                ? hosted.label().equalsIgnoreCase(branch.getDisplayName())
                                : hosted.branchName().equals(branch.getBranchName()))
                        .min(Comparator.comparing(Branch::getCreateTime).thenComparing(Branch::getBranchName))
                        .map(branch -> new HostedBranch(hosted.accountId(), region, app, branch,
                                activeJob(app.getAppId(), branch, region))));
    }

    /** Whether {@code job} is still the branch's active one. Called as the branch's account. */
    boolean isDeployed(HostedBranch hosted, Job job) {
        return branches.get(inAppKey(hosted.region(), job.appId(), job.branchName()))
                .flatMap(branch -> activeJob(job.appId(), branch, hosted.region()))
                .filter(current -> current.filesId().equals(job.filesId())).isPresent();
    }

    private Optional<AccountAwareStorageBackend.AccountEntry<App>> inAnyAccount(String appId) {
        return apps.scanAllAccountEntries(key -> key.endsWith("/" + appId)).stream().findFirst();
    }

    // -------------------------------------------------------------- branches

    public Branch createBranch(String appId, JsonNode body, String region) {
        AmplifyRequestShapes.check("CreateBranch", identified(body).put("appId", appId));
        Branch branch = read(members("CreateBranch", body), new Branch());
        String name = branch.getBranchName();
        if (!BRANCH_NAME.matcher(name).matches()) {
            throw badRequest("The requested branch name is not supported. Failed to create branch. The branch name "
                    + name + " is invalid. The name can only contain letters, numbers, and the symbols /_.-");
        }
        if (branch.getDisplayName() == null || branch.getDisplayName().isEmpty()) {
            branch.setDisplayName(domainPrefix(name));
        }
        settle(branch);
        branch.setTags(ReservedTags.stripReservedTags(branch.getTags()));
        List<String> hosts = new ArrayList<>();
        LOCAL_SITE_DOMAINS.forEach(domain -> hosts.add("*." + appId + "." + domain));
        synchronized (lock(region)) {
            App app = requireApp(appId, region);
            if (branches.get(inAppKey(region, appId, name)).isPresent()) {
                throw badRequest("Failed to create branch. The branch " + name + " already exists for the app "
                        + appId);
            }
            if (inRegion(branches, appPrefix(region, appId)).size() >= MAX_BRANCHES_PER_APP) {
                throw limitExceeded("You have reached the maximum number of branches in this app: "
                        + MAX_BRANCHES_PER_APP + ".");
            }
            branch.setBranchArn(app.getAppArn() + "/branches/" + name);
            checkRole(branch.getComputeRoleArn(), Stream.of(branch.getBranchArn()));
            branch.setCreateTime(EpochSeconds.fromInstant(Instant.now()));
            branch.setUpdateTime(branch.getCreateTime());
            branches.put(inAppKey(region, appId, name), branch);
            hosts.addAll(addSubDomain(region, appId, name));
        }
        certify(hosts);
        return branch;
    }

    /**
     * Has Floci's server certificate name {@code hosts}, those of them that are under a local suffix. It waits for the
     * HTTPS listener to switch certificates, so call it with no lock held.
     */
    void certify(List<String> hosts) {
        certificates.ensureHosts(hosts);
    }

    public Branch getBranch(String appId, String branchName, String region) {
        AmplifyRequestShapes.check("GetBranch", branchRequest(appId, branchName));
        return requireBranch(appId, branchName, region);
    }

    public PaginatedResult<Branch> listBranches(String appId, Integer maxResults, String nextToken, String region) {
        AmplifyRequestShapes.check("ListBranches",
                page(MAPPER.createObjectNode().put("appId", appId), maxResults, nextToken));
        requireApp(appId, region);
        return paginate(inRegion(branches, appPrefix(region, appId)), Branch::getBranchName, maxResults,
                MAX_PER_PAGE, nextToken, "branches/" + region + "/" + appId);
    }

    public Branch updateBranch(String appId, String branchName, JsonNode body, String region) {
        AmplifyRequestShapes.check("UpdateBranch",
                identified(body).put("appId", appId).put("branchName", branchName));
        synchronized (lock(region)) {
            ObjectNode changes = changes("UpdateBranch", body);
            changes.remove("branchName");
            Branch before = requireBranch(appId, branchName, region);
            Branch branch = read(changes, copy(before, Branch.class));
            settle(branch);
            if (body.hasNonNull("computeRoleArn")) {
                checkRole(branch.getComputeRoleArn(), Stream.of(branch.getBranchArn()));
            }
            branch.setUpdateTime(EpochSeconds.fromInstant(Instant.now()));
            branches.put(inAppKey(region, appId, branchName), branch);
            if (!Objects.equals(before.getComputeRoleArn(), branch.getComputeRoleArn())) {
                jobs.stopServers(region, appId, branchName::equals);
            }
            return branch;
        }
    }

    public Branch deleteBranch(String appId, String branchName, String region) {
        AmplifyRequestShapes.check("DeleteBranch", branchRequest(appId, branchName));
        synchronized (lock(region)) {
            Branch branch = requireBranch(appId, branchName, region);
            branches.delete(inAppKey(region, appId, branchName));
            jobs.deleteOfBranch(region, appId, branchName);
            // "When you delete a branch, any associated subdomains are automatically deleted" (User Guide).
            for (DomainAssociation domain : domains.ofApp(region, appId)) {
                List<SubDomain> left = domain.subDomains().stream()
                        .filter(subDomain -> !subDomain.branchName().equals(branchName)).toList();
                if (left.size() < domain.subDomains().size()) {
                    domains.put(domain.withSubDomains(left));
                }
            }
            return branch;
        }
    }

    /**
     * Gives a new branch its subdomain in each domain with automatic ones (User Guide, "Setting up automatic
     * subdomains"), and returns their hosts. Without a pattern every branch gets one.
     */
    private List<String> addSubDomain(String region, String appId, String branchName) {
        List<String> hosts = new ArrayList<>();
        String prefix = domainPrefix(branchName);
        synchronized (DomainDns.HOST_NAMES) {
            for (DomainAssociation domain : domains.ofApp(region, appId)) {
                List<String> patterns = domain.autoSubDomainCreationPatterns();
                boolean wanted = domain.enableAutoSubDomain() && (patterns == null || patterns.isEmpty()
                        || patterns.stream().anyMatch(pattern -> StarWildcard.matches(pattern, branchName)));
                SubDomain added = new SubDomain(prefix, branchName);
                if (wanted && domain.subDomains().size() < AmplifyDomainStore.MAX_SUBDOMAINS
                        && domain.subDomains().stream().noneMatch(used -> used.prefix().equalsIgnoreCase(prefix))
                        && !domains.isTaken(domain, domain.hostOf(added))) {
                    List<SubDomain> subDomains = new ArrayList<>(domain.subDomains());
                    subDomains.add(added);
                    domains.put(domain.withSubDomains(List.copyOf(subDomains)));
                    hosts.add(domain.hostOf(added));
                }
            }
        }
        return hosts;
    }

    /** The hosts of the app's custom domains that lead to {@code branch}, or null when none does. */
    List<String> customDomains(Branch branch) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(branch.getBranchArn());
        List<String> hosts = tagged(arn).stream()
                .flatMap(named -> domains.ofApp(named.region(), named.appId()).stream())
                .flatMap(domain -> domain.subDomains().stream()
                        .filter(subDomain -> subDomain.branchName().equals(branch.getBranchName()))
                        .map(domain::hostOf))
                .toList();
        return hosts.isEmpty() ? null : hosts;
    }

    // -------------------------------------------------------------- webhooks

    /** A webhook is of its app: the branch it names need not exist, and deleting the branch leaves the webhook. */
    public Webhook createWebhook(String appId, JsonNode body, String region) {
        AmplifyRequestShapes.check("CreateWebhook", identified(body).put("appId", appId));
        Webhook webhook = read(members("CreateWebhook", body), new Webhook());
        webhook.setDescription(valued(webhook.getDescription()));
        synchronized (lock(region)) {
            requireApp(appId, region);
            if (webhooksOf(appId, region).size() >= MAX_WEBHOOKS_PER_APP) {
                throw limitExceeded("You have reached the maximum number of webhooks in this app: "
                        + MAX_WEBHOOKS_PER_APP + ".");
            }
            String id = UUID.randomUUID().toString();
            webhook.setAppId(appId);
            webhook.setWebhookId(id);
            webhook.setWebhookArn(regionResolver.buildArn(SERVICE, region, "apps/" + appId + "/webhooks/" + id));
            webhook.setWebhookUrl(webhookUrl(region, id));
            webhook.setCreateTime(EpochSeconds.fromInstant(Instant.now()));
            webhook.setUpdateTime(webhook.getCreateTime());
            webhooks.put(webhookKey(region, id), webhook);
            return webhook;
        }
    }

    /** A webhook and where it is, since the caller of its URL names neither the account nor the Region. */
    public record OwnedWebhook(String accountId, String region, Webhook webhook) {
    }

    /** The webhook {@code webhookId} of any account, if {@code token} is the one of its URL. */
    Optional<OwnedWebhook> webhookOf(String webhookId, String token) {
        return webhooks.scanAllAccountEntries(key -> key.endsWith("/" + webhookId)).stream()
                .filter(entry -> webhookId.equals(entry.value().getWebhookId()))
                .filter(entry -> MessageDigest.isEqual(tokenOf(entry.value()).getBytes(StandardCharsets.UTF_8),
                        token.getBytes(StandardCharsets.UTF_8)))
                .map(entry -> new OwnedWebhook(entry.accountId(),
                        AwsArnUtils.parse(entry.value().getWebhookArn()).region(), entry.value()))
                .findFirst();
    }

    private static String tokenOf(Webhook webhook) {
        Matcher token = WEBHOOK_TOKEN.matcher(webhook.getWebhookUrl());
        if (!token.find()) {
            throw new IllegalStateException("The URL of webhook " + webhook.getWebhookId() + " has no token.");
        }
        return token.group(1);
    }

    public Webhook getWebhook(String webhookId, String region) {
        AmplifyRequestShapes.check("GetWebhook", MAPPER.createObjectNode().put("webhookId", webhookId));
        return requireWebhook(webhookId, region);
    }

    public PaginatedResult<Webhook> listWebhooks(String appId, Integer maxResults, String nextToken, String region) {
        AmplifyRequestShapes.check("ListWebhooks",
                page(MAPPER.createObjectNode().put("appId", appId), maxResults, nextToken));
        requireApp(appId, region);
        return paginate(webhooksOf(appId, region), Webhook::getWebhookId, maxResults, MAX_PER_PAGE, nextToken,
                "webhooks/" + region + "/" + appId);
    }

    public Webhook updateWebhook(String webhookId, JsonNode body, String region) {
        AmplifyRequestShapes.check("UpdateWebhook", identified(body).put("webhookId", webhookId));
        synchronized (lock(region)) {
            ObjectNode changes = changes("UpdateWebhook", body);
            changes.remove("webhookId");
            Webhook webhook = read(changes, copy(requireWebhook(webhookId, region), Webhook.class));
            webhook.setUpdateTime(EpochSeconds.fromInstant(Instant.now()));
            webhooks.put(webhookKey(region, webhookId), webhook);
            return webhook;
        }
    }

    public Webhook deleteWebhook(String webhookId, String region) {
        AmplifyRequestShapes.check("DeleteWebhook", MAPPER.createObjectNode().put("webhookId", webhookId));
        synchronized (lock(region)) {
            Webhook webhook = requireWebhook(webhookId, region);
            webhooks.delete(webhookKey(region, webhookId));
            return webhook;
        }
    }

    // -------------------------------------------------- backend environments

    public BackendEnvironment createBackendEnvironment(String appId, JsonNode body, String region) {
        AmplifyRequestShapes.check("CreateBackendEnvironment", identified(body).put("appId", appId));
        BackendEnvironment environment =
                read(members("CreateBackendEnvironment", body), new BackendEnvironment());
        String name = environment.getEnvironmentName();
        if (!ENVIRONMENT_NAME.matcher(name).matches()) {
            // AWS leaves out the space between the two sentences.
            throw badRequest("Failed to create backend environment.The environment name " + name + " is invalid. "
                    + "Environment name should be between 2 and 10 characters (only lowercase alphabets).");
        }
        if (environment.getStackName() == null) {
            environment.setStackName("amplify-" + appId + "-" + name);
        }
        if (environment.getDeploymentArtifacts() == null) {
            environment.setDeploymentArtifacts(environment.getStackName() + "-deployment");
        }
        synchronized (lock(region)) {
            App app = requireApp(appId, region);
            if (environments.get(inAppKey(region, appId, name)).isPresent()) {
                throw badRequest("Failed to create backend environment. The backend environment " + name
                        + " already exists for the app " + appId);
            }
            environment.setBackendEnvironmentArn(app.getAppArn() + "/backendenvironments/" + name);
            environment.setCreateTime(EpochSeconds.fromInstant(Instant.now()));
            environment.setUpdateTime(environment.getCreateTime());
            environments.put(inAppKey(region, appId, name), environment);
            return environment;
        }
    }

    public BackendEnvironment getBackendEnvironment(String appId, String name, String region) {
        AmplifyRequestShapes.check("GetBackendEnvironment", environmentRequest(appId, name));
        return requireEnvironment(appId, name, region);
    }

    /** The app's backend environments, or the one called {@code name} when it is not null. */
    public PaginatedResult<BackendEnvironment> listBackendEnvironments(String appId, String name, Integer maxResults,
                                                                       String nextToken, String region) {
        ObjectNode request = page(MAPPER.createObjectNode().put("appId", appId), maxResults, nextToken);
        if (name != null) {
            request.put("environmentName", name);
        }
        AmplifyRequestShapes.check("ListBackendEnvironments", request);
        requireApp(appId, region);
        List<BackendEnvironment> found = inRegion(environments, appPrefix(region, appId)).stream()
                .filter(environment -> name == null || name.equals(environment.getEnvironmentName()))
                .toList();
        return paginate(found, BackendEnvironment::getEnvironmentName, maxResults, MAX_PER_PAGE, nextToken,
                "backendenvironments/" + region + "/" + appId);
    }

    /** The names of the app's backend environments, in order. */
    public List<String> backendEnvironmentNames(String appId, String region) {
        return inRegion(environments, appPrefix(region, appId)).stream()
                .map(BackendEnvironment::getEnvironmentName)
                .sorted()
                .toList();
    }

    public BackendEnvironment deleteBackendEnvironment(String appId, String name, String region) {
        AmplifyRequestShapes.check("DeleteBackendEnvironment", environmentRequest(appId, name));
        synchronized (lock(region)) {
            BackendEnvironment environment = requireEnvironment(appId, name, region);
            environments.delete(inAppKey(region, appId, name));
            return environment;
        }
    }

    // ------------------------------------------------------------------ tags

    @Override
    public String serviceKey() {
        return SERVICE;
    }

    @Override
    public int tagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public int untagResourceSuccessStatus() {
        return 204;
    }

    @Override
    public boolean emptyObjectOnSuccess() {
        return true;
    }

    @Override
    public void checkTagRequest(String arn, JsonNode request) {
        AmplifyRequestShapes.check("TagResource", identified(request).put("resourceArn", arn));
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        return tagsOf(served(region, arn)).orElseThrow(() -> resourceNotFound(arn));
    }

    /** The tags of the app, branch or webhook {@code arn} names, of any account, empty when there is none. */
    Map<String, String> storedTags(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!regionResolver.partitionForRegion(parsed.region()).equals(parsed.partition())) {
            return Map.of();
        }
        return tagged(parsed).flatMap(this::tagsOf).orElse(Map.of());
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        ReservedTags.rejectReservedTagsOnUpdate(tags);
        retag(region, arn, current -> {
            Map<String, String> merged = new HashMap<>(current);
            merged.putAll(tags);
            if (merged.size() > MAX_TAGS) {
                throw badRequest("A resource can have at most " + MAX_TAGS + " tags.");
            }
            return merged;
        });
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        ObjectNode request = MAPPER.createObjectNode().put("resourceArn", arn);
        ArrayNode keys = request.putArray("tagKeys");
        tagKeys.forEach(keys::add);
        AmplifyRequestShapes.check("UntagResource", request);
        retag(region, arn, current -> {
            Map<String, String> left = new HashMap<>(current);
            tagKeys.forEach(left::remove);
            return left;
        });
    }

    @Override
    public void clear() {
        apps.clear();
        branches.clear();
        webhooks.clear();
        environments.clear();
        visits.clear();
        domains.clear();
    }

    @Override
    public void purgeAccount(String accountId) {
        visits.deleteOfAccount(accountId);
    }

    /**
     * What an ARN names: a webhook when {@code webhookId} is set, else a branch when {@code branchName} is, else an
     * app. A webhook's {@code appId} is null in the form of its ARN that names no app.
     */
    private record Tagged(String accountId, String region, String appId, String branchName, String webhookId) {
    }

    private static Optional<Tagged> tagged(AwsArnUtils.Arn arn) {
        Matcher webhook = WEBHOOK.matcher(arn.resource());
        if (webhook.matches()) {
            return Optional.of(new Tagged(arn.accountId(), arn.region(), webhook.group(1), null, webhook.group(2)));
        }
        Matcher resource = TAGGABLE.matcher(arn.resource());
        return resource.matches()
                ? Optional.of(new Tagged(arn.accountId(), arn.region(), resource.group(1), resource.group(2),
                        null))
                : Optional.empty();
    }

    /** What the ARN of a tag request names, which is of the account, Region and partition the request reaches. */
    private Tagged served(String region, String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!region.equals(parsed.region()) || !regionResolver.getAccountId().equals(parsed.accountId())
                || !regionResolver.partitionForRegion(region).equals(parsed.partition())) {
            throw resourceNotFound(arn);
        }
        return tagged(parsed).orElseThrow(() -> resourceNotFound(arn));
    }

    private Optional<Map<String, String>> tagsOf(Tagged tagged) {
        if (tagged.webhookId() != null) {
            return webhooks.getForAccount(tagged.accountId(), webhookKey(tagged.region(), tagged.webhookId()))
                    .filter(webhook -> tagged.appId() == null || tagged.appId().equals(webhook.getAppId()))
                    .map(Webhook::getTags);
        }
        return tagged.branchName() == null
                ? apps.getForAccount(tagged.accountId(), appKey(tagged.region(), tagged.appId())).map(App::getTags)
                : branches.getForAccount(tagged.accountId(), inAppKey(tagged.region(), tagged.appId(),
                        tagged.branchName())).map(Branch::getTags);
    }

    private void retag(String region, String arn, Function<Map<String, String>, Map<String, String>> change) {
        Tagged tagged = served(region, arn);
        synchronized (lock(region)) {
            Map<String, String> tags = change.apply(tagsOf(tagged).orElseThrow(() -> resourceNotFound(arn)));
            if (tagged.webhookId() != null) {
                Webhook webhook = copy(requireWebhook(tagged.webhookId(), region), Webhook.class);
                webhook.setTags(tags);
                webhooks.put(webhookKey(region, tagged.webhookId()), webhook);
            } else if (tagged.branchName() == null) {
                App app = copy(requireApp(tagged.appId(), region), App.class);
                app.setTags(tags);
                apps.put(appKey(region, tagged.appId()), app);
            } else {
                Branch branch = copy(requireBranch(tagged.appId(), tagged.branchName(), region), Branch.class);
                branch.setTags(tags);
                branches.put(inAppKey(region, tagged.appId(), tagged.branchName()), branch);
            }
        }
    }

    // --------------------------------------------------------------- helpers

    /** Fills in what AWS derives from the members an app was sent with. */
    private static void settle(App app) {
        app.setEnvironmentVariables(named(app.getEnvironmentVariables()));
        app.setDescription(valued(app.getDescription()));
        app.setRepository(valued(app.getRepository()));
        List<String> patterns = app.getAutoBranchCreationPatterns();
        app.setAutoBranchCreationPatterns(patterns == null || patterns.isEmpty() ? null : patterns);
        app.setRepositoryCloneMethod(cloneMethod(app.getRepository()));
        if (app.isEnableAutoBranchCreation() && app.getAutoBranchCreationConfig() == null) {
            app.setAutoBranchCreationConfig(new AutoBranchCreationConfig());
        }
        AutoBranchCreationConfig created = app.getAutoBranchCreationConfig();
        if (created != null) {
            created.setEnvironmentVariables(named(created.getEnvironmentVariables()));
        }
    }

    private static void settle(Branch branch) {
        branch.setDescription(valued(branch.getDescription()));
        branch.setFramework(valued(branch.getFramework()));
        branch.setEnvironmentVariables(named(branch.getEnvironmentVariables()));
    }

    /** A text AWS answers as null when it is empty. */
    private static String valued(String text) {
        return text == null || text.isEmpty() ? null : text;
    }

    /**
     * The variables without one whose name is blank, or null when none is left: a variable named with a single space
     * is how a client removes them all, since AWS takes an empty map as no change.
     */
    private static Map<String, String> named(Map<String, String> variables) {
        if (variables == null) {
            return null;
        }
        Map<String, String> named = new HashMap<>(variables);
        named.keySet().removeIf(String::isBlank);
        return named.isEmpty() ? null : named;
    }

    /** The protocol the model documents for each repository provider. */
    private static String cloneMethod(String repository) {
        if (repository == null) {
            return null;
        }
        String host;
        try {
            host = URI.create(repository).getHost();
        } catch (IllegalArgumentException notAUrl) {
            // A repository is free text to the model, so one that is no URL only has no provider to recognise.
            host = null;
        }
        if (host == null) {
            return "SSH";
        }
        if (host.equals("github.com")) {
            return "TOKEN";
        }
        return host.startsWith("git-codecommit.") ? "SIGV4" : "SSH";
    }

    /** A branch's name as the first label of its host. */
    private static String domainPrefix(String branchName) {
        return branchName.replaceAll("[^A-Za-z0-9-]", "-");
    }

    private String newAppId() {
        String id;
        do {
            StringBuilder made = new StringBuilder("d");
            for (int i = 0; i < ID_LENGTH; i++) {
                made.append(ID_ALPHABET.charAt(random.nextInt(ID_ALPHABET.length())));
            }
            id = made.toString();
        } while (inAnyAccount(id).isPresent());
        return id;
    }

    /** The members a request sends, with the two AWS does not answer as they were sent in the form it keeps. */
    private static ObjectNode members(String operation, JsonNode body) {
        ObjectNode members = (ObjectNode) AmplifyRequestShapes.modeled(operation, body);
        keepCredentialsUnreadable(members);
        if (members.get("autoBranchCreationConfig") instanceof ObjectNode config) {
            keepCredentialsUnreadable(config);
        }
        if (members.path("customHeaders").isString()) {
            members.put("customHeaders", headerRules(members.get("customHeaders").stringValue()));
        }
        return members;
    }

    /**
     * Replaces {@code basicAuthCredentials} with a digest of the {@code user:password} they encode: AWS answers a value
     * that is neither the one sent nor one the password can be read from.
     */
    private static void keepCredentialsUnreadable(ObjectNode members) {
        String sent = members.path("basicAuthCredentials").stringValue("");
        if (sent.isEmpty()) {
            return;
        }
        byte[] pair;
        try {
            pair = Base64.getDecoder().decode(sent.strip());
        } catch (IllegalArgumentException notBase64) {
            // The model takes any text, so one that is not base64 is digested as it is.
            pair = sent.getBytes(StandardCharsets.UTF_8);
        }
        members.put("basicAuthCredentials", Base64.getEncoder().encodeToString(Digests.sha256(pair)));
    }

    /** The rules of a custom headers document, YAML or JSON, as the JSON list AWS answers. Any other text is kept. */
    static String headerRules(String document) {
        JsonNode parsed;
        try {
            parsed = YAML.readTree(document);
        } catch (JacksonException notYaml) {
            // The model takes any text, so a document that cannot be read has no rules to answer.
            return document;
        }
        JsonNode rules = parsed.isObject() ? parsed.path("customHeaders") : parsed;
        return rules.isArray() ? MAPPER.writeValueAsString(rules) : document;
    }

    /** The members an update changes: those it sends with a value AWS acts on. */
    private static ObjectNode changes(String operation, JsonNode body) {
        ObjectNode changes = MAPPER.createObjectNode();
        for (Map.Entry<String, JsonNode> member : members(operation, body).properties()) {
            JsonNode value = member.getValue();
            boolean notCleared = NOT_CLEARED.contains(member.getKey()) && value.stringValue("").isEmpty()
                    || "environmentVariables".equals(member.getKey()) && value.isEmpty();
            if (!value.isNull() && !notCleared) {
                changes.set(member.getKey(), value);
            }
        }
        changes.remove("appId");
        return changes;
    }

    private static <T> T read(JsonNode members, T into) {
        ObjectNode sent = MAPPER.createObjectNode();
        for (Map.Entry<String, JsonNode> member : members.properties()) {
            if (!member.getValue().isNull()) {
                sent.set(member.getKey(), member.getValue());
            }
        }
        return MAPPER.readerForUpdating(into).readValue(sent);
    }

    /** A copy to change, so a reader of the stored one never sees half an update. */
    private static <T> T copy(T stored, Class<T> type) {
        return MAPPER.treeToValue(MAPPER.valueToTree(stored), type);
    }

    /** A copy of a request's body for the members its path carries. */
    static ObjectNode identified(JsonNode body) {
        if (!(body instanceof ObjectNode object)) {
            throw badRequest("The request body must be a JSON object.");
        }
        return object.deepCopy();
    }

    static ObjectNode branchRequest(String appId, String branchName) {
        return MAPPER.createObjectNode().put("appId", appId).put("branchName", branchName);
    }

    private static ObjectNode environmentRequest(String appId, String name) {
        return MAPPER.createObjectNode().put("appId", appId).put("environmentName", name);
    }

    static ObjectNode page(ObjectNode request, Integer maxResults, String nextToken) {
        if (maxResults != null) {
            request.put("maxResults", maxResults);
        }
        if (nextToken != null) {
            request.put("nextToken", nextToken);
        }
        return request;
    }

    /** One page of {@code all}. A page size of 0 gets an empty page and no token. */
    static <T> PaginatedResult<T> paginate(List<T> all, Function<T, String> cursorOf, Integer maxResults,
                                           int pageSize, String nextToken, String namespace) {
        if (maxResults != null && maxResults == 0) {
            return new PaginatedResult<>(List.of(), null);
        }
        int limit = maxResults == null ? pageSize : maxResults;
        String token = nextToken == null || nextToken.isEmpty() ? null : nextToken;
        return Pagination.paginate(all, cursorOf, limit, token, namespace,
                invalid -> badRequest("Invalid nextToken"));
    }

    private static <T> List<T> inRegion(AccountAwareStorageBackend<T> store, String prefix) {
        List<T> found = new ArrayList<>();
        for (String key : store.keys()) {
            if (key.startsWith(prefix)) {
                store.get(key).ifPresent(found::add);
            }
        }
        return found;
    }

    App requireApp(String appId, String region) {
        return apps.get(appKey(region, appId))
                .orElseThrow(() -> new AwsException("NotFoundException", "App " + appId + " not found.", 404));
    }

    /** Stores a changed copy of {@code branch}. Called holding the Region's lock. */
    void changeBranch(String region, String appId, Branch branch, Consumer<Branch> change) {
        Branch changed = copy(branch, Branch.class);
        change.accept(changed);
        branches.put(inAppKey(region, appId, branch.getBranchName()), changed);
    }

    Branch requireBranch(String appId, String branchName, String region) {
        requireApp(appId, region);
        return branches.get(inAppKey(region, appId, branchName))
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "Branch " + branchName + " not found.", 404));
    }

    private Webhook requireWebhook(String webhookId, String region) {
        return webhooks.get(webhookKey(region, webhookId))
                .orElseThrow(() -> new AwsException("NotFoundException", "Webhook " + webhookId + " not found.", 404));
    }

    private BackendEnvironment requireEnvironment(String appId, String name, String region) {
        requireApp(appId, region);
        return environments.get(inAppKey(region, appId, name))
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "BackendEnvironment " + name + " does not exist.", 404));
    }

    private List<Webhook> webhooksOf(String appId, String region) {
        return inRegion(webhooks, region + "/").stream()
                .filter(webhook -> appId.equals(webhook.getAppId()))
                .toList();
    }

    /** The URL that starts a build of the webhook's branch. Its token is the only thing that authorizes a caller. */
    private String webhookUrl(String region, String webhookId) {
        byte[] token = new byte[WEBHOOK_TOKEN_BYTES];
        random.nextBytes(token);
        return "https://webhooks.amplify." + region + "." + dnsSuffix(region)
                + "/prod/webhooks?id=" + webhookId + "&token=" + HexFormat.of().formatHex(token)
                + "&operation=startbuild";
    }

    private String dnsSuffix(String region) {
        return AwsPartitions.find(regionResolver.partitionForRegion(region))
                .map(AwsPartition::dnsSuffix)
                .orElseGet(() -> AwsRegions.dnsSuffixFor(region));
    }

    /** What a change to anything of the caller's account in {@code region} is made holding, in Amplify Backend too. */
    public Object lock(String region) {
        return locks.lockFor(regionResolver.getAccountId() + "/" + region);
    }

    private static String appKey(String region, String appId) {
        return region + "/" + appId;
    }

    private static String webhookKey(String region, String webhookId) {
        return region + "/" + webhookId;
    }

    private static String appPrefix(String region, String appId) {
        return region + "/" + appId + "/";
    }

    private static String inAppKey(String region, String appId, String name) {
        return appPrefix(region, appId) + name;
    }

    private static AwsException badRequest(String message) {
        return new AwsException(AmplifyRequestShapes.BAD_REQUEST, message, 400);
    }

    private static AwsException limitExceeded(String message) {
        return new AwsException("LimitExceededException", message, 429);
    }

    private static AwsException resourceNotFound(String arn) {
        return new AwsException("ResourceNotFoundException", "Resource " + arn + " not found.", 404);
    }
}
