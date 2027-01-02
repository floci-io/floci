package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplify.BuildContainers;
import io.floci.aws.services.amplifygen3.model.Gen3Alias;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3ForkCommit;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The deployments and the alias of every environment, and the sites in the bucket Floci keeps for Amplify's files. */
@ApplicationScoped
public class Gen3DeploymentStore {

    private static final Logger LOG = Logger.getLogger(Gen3DeploymentStore.class);

    private final AccountAwareStorageBackend<Gen3Deployment> deployments;
    private final AccountAwareStorageBackend<Gen3Alias> aliases;
    private final AccountAwareStorageBackend<Gen3ForkCommit> forks;
    private final Gen3BranchStore branches;
    private final S3Service s3Service;
    private final BuildContainers builds;
    private final Gen3Servers servers;

    @Inject
    public Gen3DeploymentStore(StorageFactory storageFactory, Gen3BranchStore branches, S3Service s3Service,
                               BuildContainers builds, Gen3Servers servers) {
        this(storageFactory.create(AmplifyGen3Service.SERVICE, "amplifygen3-deployments.json",
                new TypeReference<Map<String, Gen3Deployment>>() {}),
                storageFactory.create(AmplifyGen3Service.SERVICE, "amplifygen3-aliases.json",
                        new TypeReference<Map<String, Gen3Alias>>() {}),
                storageFactory.create(AmplifyGen3Service.SERVICE, "amplifygen3-fork-commits.json",
                        new TypeReference<Map<String, Gen3ForkCommit>>() {}), branches, s3Service, builds, servers);
    }

    Gen3DeploymentStore(AccountAwareStorageBackend<Gen3Deployment> deployments,
                        AccountAwareStorageBackend<Gen3Alias> aliases,
                        AccountAwareStorageBackend<Gen3ForkCommit> forks, Gen3BranchStore branches,
                        S3Service s3Service, BuildContainers builds, Gen3Servers servers) {
        this.deployments = deployments;
        this.aliases = aliases;
        this.forks = forks;
        this.branches = branches;
        this.s3Service = s3Service;
        this.builds = builds;
        this.servers = servers;
    }

    /** Those of an app, the newest first. */
    List<Gen3Deployment> ofApp(String region, String appName) {
        return under(region + "/" + appName + "/");
    }

    /** Those of an environment, the newest first. */
    List<Gen3Deployment> ofEnvironment(String region, String appName, String environmentName) {
        return under(region + "/" + appName + "/" + environmentName + "/");
    }

    private List<Gen3Deployment> under(String prefix) {
        return deployments.scan(key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparingDouble(Gen3Deployment::createdAt).reversed()
                        .thenComparing(Gen3Deployment::id)).toList();
    }

    Optional<Gen3Deployment> find(String region, String appName, String environmentName, String id) {
        return deployments.get(key(region, appName, environmentName, id));
    }

    /** The deployment of a host name, which has the name of its app in any case. */
    Optional<Gen3Deployment> inAnyAccount(String appName, String id) {
        return deployments.scanAllAccountEntries(key -> key.endsWith("/" + id)).stream()
                .map(AccountAwareStorageBackend.AccountEntry::value)
                .filter(deployment -> deployment.appName().equalsIgnoreCase(appName)).findFirst();
    }

    void put(Gen3Deployment deployment) {
        deployments.put(key(deployment), deployment);
    }

    /** Deletes the deployment with its files. */
    void delete(Gen3Deployment deployment) {
        deployments.delete(key(deployment));
        builds.stop(deployment.arn());
        deleteSite(deployment);
        deleteZip(deployment);
    }

    /** Deletes the files of the deployment's site, and stops what runs of them. */
    void deleteSite(Gen3Deployment deployment) {
        servers.stop(deployment);
        deleteFiles(deployment, siteFolder(deployment));
    }

    void deleteZip(Gen3Deployment deployment) {
        deleteFiles(deployment, zipKey(deployment));
    }

    /** Files that cannot be deleted are left behind, so they stop neither the deployments that wait nor a deletion. */
    private void deleteFiles(Gen3Deployment deployment, String prefix) {
        String bucket = AmplifyJobStore.bucket(deployment.accountId(), deployment.region());
        try {
            if (s3Service.ownsBucket(bucket)) {
                s3Service.deleteObjectsWithPrefix(bucket, prefix, key -> { });
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not delete the files of the Amplify Gen 3 deployment {0} at {1}", deployment.arn(),
                    prefix);
        }
    }

    /** Copies the zip of an upload for the deployment, which then does not need the upload any more. */
    void copyZip(String uploadKey, Gen3Deployment deployment) {
        String bucket = AmplifyJobStore.bucket(deployment.accountId(), deployment.region());
        try {
            s3Service.copyObject(bucket, uploadKey, bucket, zipKey(deployment));
        } catch (AwsException e) {
            if (e.getHttpStatus() != 404) {
                throw e;
            }
            // Nothing was uploaded, which the deployment fails with.
        }
    }

    /** Where the deployment has its zip until it has ended. */
    static String zipKey(Gen3Deployment deployment) {
        return "gen3/deployments/" + deployment.appName() + "/" + deployment.environmentName() + "/" + deployment.id()
                + ".zip";
    }

    /** Where the files of the deployment's site are. */
    static String siteFolder(Gen3Deployment deployment) {
        return "gen3/sites/" + deployment.appName() + "/" + deployment.environmentName() + "/" + deployment.id() + "/";
    }

    /** Fails the deployments a restart interrupted. It runs in no request, so it reads every account's. */
    void failInterrupted(double now) {
        for (AccountAwareStorageBackend.AccountEntry<Gen3Deployment> entry
                : deployments.scanAllAccountEntries(key -> true)) {
            if (entry.value().unfinished()) {
                deployments.putForAccount(entry.accountId(), entry.key(), entry.value().ended(Gen3Deployment.FAILED,
                        "The deployment was interrupted by a restart.", "INTERNAL_SERVICE_ERROR", now));
                LOG.warnv("Amplify Gen 3 deployment {0} was interrupted by a restart and is now FAILED",
                        entry.value().arn());
            }
        }
    }

    /** Deletes what the environments of an app have. */
    void deleteOfApp(String region, String appName) {
        ofApp(region, appName).forEach(this::delete);
        String prefix = region + "/" + appName + "/";
        aliases.scan(key -> key.startsWith(prefix)).forEach(this::deleteAlias);
        forks.scan(key -> key.startsWith(prefix)).forEach(this::deleteFork);
        deleteBranches(region, appName);
    }

    void deleteOfEnvironment(String region, String appName, String environmentName) {
        ofEnvironment(region, appName, environmentName).forEach(this::delete);
        aliasesOf(region, appName, environmentName).forEach(this::deleteAlias);
        forksOf(region, appName, environmentName).forEach(this::deleteFork);
        branches.deleteOfEnvironment(region, appName, environmentName);
    }

    /** Deletes the branches of all environments of an app, with their databases. */
    void deleteBranches(String region, String appName) {
        branches.deleteOfApp(region, appName);
    }

    /** The commits of pull requests from forks that an environment was told of. */
    List<Gen3ForkCommit> forksOf(String region, String appName, String environmentName) {
        String prefix = region + "/" + appName + "/" + environmentName + "/";
        return forks.scan(key -> key.startsWith(prefix));
    }

    void putFork(Gen3ForkCommit commit) {
        forks.put(forkKey(commit), commit);
    }

    void deleteFork(Gen3ForkCommit commit) {
        forks.delete(forkKey(commit));
    }

    private static String forkKey(Gen3ForkCommit commit) {
        return key(commit.region(), commit.appName(), commit.environmentName(),
                commit.git().pullRequest() + "/" + commit.git().commitId());
    }

    /** The alias of an environment as it was last written. {@link Gen3Aliases#current} brings it up to date. */
    Optional<Gen3Alias> alias(String region, String appName, String environmentName) {
        return aliases.get(region + "/" + appName + "/" + environmentName);
    }

    /** The alias of an environment and those of its branches and pull requests. */
    List<Gen3Alias> aliasesOf(String region, String appName, String environmentName) {
        String own = region + "/" + appName + "/" + environmentName;
        return aliases.scan(key -> key.equals(own) || key.startsWith(own + "/"));
    }

    /** Whether an alias routes to the deployment. */
    boolean isServed(Gen3Deployment deployment) {
        return aliasesOf(deployment.region(), deployment.appName(), deployment.environmentName()).stream()
                .anyMatch(alias -> alias.serves(deployment.id()));
    }

    /** The alias of a host name, which is one in all accounts and Regions. */
    Optional<Gen3Alias> aliasOfHost(String host) {
        return aliases.scanAllAccountEntries(key -> true).stream().map(AccountAwareStorageBackend.AccountEntry::value)
                .filter(alias -> alias.host().equals(host)).findFirst();
    }

    /** Whether a deployment to another environment is being built with this host as that of its site. */
    boolean isPromised(String host, Gen3Deployment asking) {
        String url = "https://" + host;
        return deployments.scanAllAccountEntries(key -> true).stream()
                .map(AccountAwareStorageBackend.AccountEntry::value).filter(Gen3Deployment::unfinished)
                .filter(deployment -> !Gen3Branches.arn(deployment, "").equals(Gen3Branches.arn(asking, "")))
                .map(deployment -> deployment.variables().get(Gen3ApiKeys.APP_VARIABLE))
                .anyMatch(variable -> variable != null && url.equals(variable.value()));
    }

    Optional<Gen3Alias> aliasOfArn(String arn) {
        return aliases.scanAllAccountEntries(key -> true).stream().map(AccountAwareStorageBackend.AccountEntry::value)
                .filter(alias -> alias.arn().equals(arn)).findFirst();
    }

    void putAlias(Gen3Alias alias) {
        aliases.put(aliasKey(alias), alias);
        stopUnrouted(alias.region(), alias.appName(), alias.environmentName());
    }

    void deleteAlias(Gen3Alias alias) {
        aliases.delete(aliasKey(alias));
        stopUnrouted(alias.region(), alias.appName(), alias.environmentName());
    }

    /** Stops the servers of the deployments that no alias routes to. A visitor of one starts its server again. */
    void stopUnrouted(String region, String appName, String environmentName) {
        List<Gen3Alias> routing = aliasesOf(region, appName, environmentName);
        ofEnvironment(region, appName, environmentName).stream()
                .filter(deployment -> routing.stream().noneMatch(alias -> alias.serves(deployment.id())))
                .forEach(servers::stop);
    }

    private static String aliasKey(Gen3Alias alias) {
        return alias.region() + "/" + alias.appName() + "/" + alias.environmentName()
                + (alias.preview() == null ? "" : "/" + alias.name());
    }

    /** Removes the databases of all branches, which a reset would leave without a record of them. */
    void removeDatabases() {
        branches.removeAll();
    }

    void afterReset() {
        branches.afterReset();
    }

    void clear() {
        aliases.clear();
        forks.clear();
        deployments.clear();
        branches.clear();
    }

    private static String key(Gen3Deployment deployment) {
        return key(deployment.region(), deployment.appName(), deployment.environmentName(), deployment.id());
    }

    private static String key(String region, String appName, String environmentName, String id) {
        return region + "/" + appName + "/" + environmentName + "/" + id;
    }
}
