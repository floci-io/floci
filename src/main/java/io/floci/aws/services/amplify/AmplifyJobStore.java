package io.floci.aws.services.amplify;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplify.model.Job;
import io.floci.aws.services.amplify.model.Job.Step;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The jobs of every branch, and the files of each in a bucket Floci keeps for the account and Region: what was
 * uploaded for it, its log and artifact, and the site it deployed. The access logs of an app are there too, and the
 * files of UI Builder's code generation jobs.
 */
@ApplicationScoped
public class AmplifyJobStore {

    private static final Logger LOG = Logger.getLogger(AmplifyJobStore.class);

    private final AccountAwareStorageBackend<Job> jobs;
    private final S3Service s3Service;
    private final RegionResolver regionResolver;
    private final AmplifyBuilder builder;
    private final AmplifyCompute compute;

    @Inject
    public AmplifyJobStore(StorageFactory storageFactory, S3Service s3Service, RegionResolver regionResolver,
                           AmplifyBuilder builder, AmplifyCompute compute) {
        this(storageFactory.create(AmplifyService.SERVICE, "amplify-jobs.json",
                new TypeReference<Map<String, Job>>() {}), s3Service, regionResolver, builder, compute);
    }

    AmplifyJobStore(AccountAwareStorageBackend<Job> jobs, S3Service s3Service, RegionResolver regionResolver,
                    AmplifyBuilder builder, AmplifyCompute compute) {
        this.jobs = jobs;
        this.s3Service = s3Service;
        this.regionResolver = regionResolver;
        this.builder = builder;
        this.compute = compute;
    }

    /** The branch's jobs, newest first. */
    List<Job> ofBranch(String region, String appId, String branchName) {
        return ofApp(region, appId, job -> job.branchName().equals(branchName));
    }

    Optional<Job> find(String region, String appId, String branchName, int number) {
        return jobs.get(key(region, appId, branchName, number));
    }

    void put(Job job) {
        jobs.put(key(job), job);
    }

    /** Deletes the job and its files. */
    void delete(Job job) {
        jobs.delete(key(job));
        builder.stop(job.filesId());
        compute.stop(job.filesId());
        deleteFiles(job);
    }

    /** Stops the server of the job that {@code job} has replaced as its branch's active one. */
    void stopReplacedServer(Job job) {
        compute.stopReplacedBy(job);
    }

    /** Stops the servers of the app's branches that are {@code wanted}, whose compute role has changed. */
    void stopServers(String region, String appId, Predicate<String> wanted) {
        compute.stopOf(regionResolver.getAccountId(), region, appId, wanted);
    }

    void deleteFiles(Job job) {
        String bucket = bucket(job);
        if (s3Service.ownsBucket(bucket)) {
            s3Service.deleteObjectsWithPrefix(bucket, folder(job), key -> { });
        }
    }

    void deleteOfBranch(String region, String appId, String branchName) {
        ofBranch(region, appId, branchName).forEach(this::delete);
    }

    /** What the job's build keeps for the branch's next one. It is the job's own, so a late build replaces no other. */
    static String cacheKey(Job job) {
        return folder(job) + AmplifyBuilder.CACHE;
    }

    void deleteCache(Job job) {
        String bucket = bucket(job);
        if (s3Service.ownsBucket(bucket)) {
            s3Service.deleteObject(bucket, cacheKey(job));
        }
    }

    /** The jobs of the branch before {@code job}, the latest first. */
    List<Job> before(Job job) {
        return ofBranch(job.region(), job.appId(), job.branchName()).stream()
                .filter(other -> other.number() < job.number())
                .sorted(Comparator.comparingInt(Job::number).reversed()).toList();
    }

    /** Has builds of the app read {@code repository} with {@code token}, or without one when it is empty. */
    void useToken(String region, String appId, String repository, String token) {
        builder.useToken(regionResolver.getAccountId(), region, appId, repository, token);
    }

    /** The job whose files are {@code filesId}. */
    Optional<Job> ofFiles(String region, String filesId) {
        return jobs.keys().stream().filter(key -> key.startsWith(region + "/")).map(jobs::get)
                .flatMap(Optional::stream).filter(job -> job.filesId().equals(filesId)).findFirst();
    }

    /** A file in the account's bucket. */
    record StoredFile(String bucket, String key) {
    }

    StoredFile storeAccessLogs(String region, String appId, byte[] csv) {
        String bucket = ensureBucket(regionResolver.getAccountId(), region);
        String key = accessLogs(appId) + UUID.randomUUID() + ".csv";
        s3Service.putObject(bucket, key, csv, "text/csv", Map.of());
        return new StoredFile(bucket, key);
    }

    private static String accessLogs(String appId) {
        return "accesslogs/" + appId + "/";
    }

    void deleteOfApp(String region, String appId) {
        ofApp(region, appId, job -> true).forEach(this::delete);
        String bucket = bucket(regionResolver.getAccountId(), region);
        if (s3Service.ownsBucket(bucket)) {
            s3Service.deleteObjectsWithPrefix(bucket, accessLogs(appId), key -> { });
        }
        useToken(region, appId, null, "");
    }

    void clear() {
        builder.stopAll();
        builder.forgetTokens();
        compute.stopAll();
        jobs.clear();
    }

    /** Fails the jobs a restart interrupted. It runs in no request, so it reads every account's. */
    void failInterrupted(double now) {
        for (AccountAwareStorageBackend.AccountEntry<Job> entry : jobs.scanAllAccountEntries(key -> true)) {
            Job job = entry.value();
            if (job.started() && !job.isTerminal()) {
                double start = job.startTime() == null ? now : job.startTime();
                List<Step> steps = new ArrayList<>(job.steps());
                Step last = steps.isEmpty() ? null : steps.removeLast();
                steps.add(new Step(last == null ? AmplifyDeploymentService.firstStep(job) : last.stepName(), Job.FAILED,
                        last == null ? start : last.startTime(), now, "The deployment was interrupted by a restart.",
                        false, false));
                jobs.putForAccount(entry.accountId(), entry.key(), job.with(Job.FAILED, start, now, steps));
                LOG.warnv("Amplify job {0} was interrupted by a restart and is now FAILED", job.jobArn());
            }
        }
    }

    /**
     * The bucket the files of the account's jobs are in, made when there is none yet. Refused when another account made
     * a bucket with its name first, which would get the files.
     */
    public String ensureBucket(String accountId, String region) {
        String bucket = bucket(accountId, region);
        if (s3Service.ownsBucket(bucket)) {
            return bucket;
        }
        if (s3Service.bucketExists(bucket)) {
            throw new AwsException(AmplifyRequestShapes.BAD_REQUEST, "The bucket " + bucket
                    + " for the files of deployments belongs to another account.", 400);
        }
        try {
            s3Service.createBucket(bucket, region);
        } catch (AwsException e) {
            if (!"BucketAlreadyOwnedByYou".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Bucket {0} was created by a concurrent deployment", bucket);
        }
        return bucket;
    }

    /** The account is part of the name because buckets of two accounts can share one namespace. */
    static String bucket(Job job) {
        return bucket(job.accountId(), job.region());
    }

    public static String bucket(String accountId, String region) {
        return "floci-" + accountId + "-" + region + "-amplify";
    }

    /** The key of a file of the job's {@code DEPLOY} step, laid out as in the URLs AWS answers. */
    static String deployKey(Job job, String file) {
        return folder(job) + "DEPLOY/" + file;
    }

    /** The key of a file of the job's {@code TEST} step. */
    static String testKey(Job job, String file) {
        return folder(job) + "TEST/" + file;
    }

    /** Where the artifacts of the job's tests are. */
    static String testFolder(Job job) {
        return testKey(job, "files/");
    }

    /** Where the files of the site the job deployed are. */
    static String siteFolder(Job job) {
        return folder(job) + "SITE/";
    }

    private static String folder(Job job) {
        return job.filesId() + "/" + job.appId() + "/" + job.branchName() + "/" + job.paddedNumber() + "/";
    }

    private List<Job> ofApp(String region, String appId, Predicate<Job> kept) {
        List<Job> found = new ArrayList<>();
        String prefix = region + "/" + appId + "/";
        for (String key : jobs.keys()) {
            if (key.startsWith(prefix)) {
                jobs.get(key).filter(kept).ifPresent(found::add);
            }
        }
        found.sort(Comparator.comparingInt(Job::number).reversed());
        return found;
    }

    private static String key(Job job) {
        return key(job.region(), job.appId(), job.branchName(), job.number());
    }

    private static String key(String region, String appId, String branchName, int number) {
        return region + "/" + appId + "/" + branchName + "/" + Job.padded(number);
    }
}
