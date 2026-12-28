package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The deployments of every environment, with the site of each in the bucket Floci keeps for Amplify's files. */
@ApplicationScoped
public class Gen3DeploymentStore {

    private static final Logger LOG = Logger.getLogger(Gen3DeploymentStore.class);

    private final AccountAwareStorageBackend<Gen3Deployment> deployments;
    private final S3Service s3Service;

    @Inject
    public Gen3DeploymentStore(StorageFactory storageFactory, S3Service s3Service) {
        this(storageFactory.create(AmplifyGen3Service.SERVICE, "amplifygen3-deployments.json",
                new TypeReference<Map<String, Gen3Deployment>>() {}), s3Service);
    }

    Gen3DeploymentStore(AccountAwareStorageBackend<Gen3Deployment> deployments, S3Service s3Service) {
        this.deployments = deployments;
        this.s3Service = s3Service;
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

    void put(Gen3Deployment deployment) {
        deployments.put(key(deployment), deployment);
    }

    /** Deletes the deployment with its files. */
    void delete(Gen3Deployment deployment) {
        deployments.delete(key(deployment));
        deleteSite(deployment);
        deleteZip(deployment);
    }

    void deleteSite(Gen3Deployment deployment) {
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

    void clear() {
        deployments.clear();
    }

    private static String key(Gen3Deployment deployment) {
        return key(deployment.region(), deployment.appName(), deployment.environmentName(), deployment.id());
    }

    private static String key(String region, String appName, String environmentName, String id) {
        return region + "/" + appName + "/" + environmentName + "/" + id;
    }
}
