package io.floci.aws.services.amplify;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.FileTrees;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.concurrent.WorkerResetFence;
import io.floci.aws.services.amplify.AmplifySiteFiles.S3Location;
import io.floci.aws.services.amplify.model.Branch;
import io.floci.aws.services.amplify.model.Job;
import io.floci.aws.services.amplify.model.Job.Step;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * The deployments of manually deployed apps, and the jobs that run them. A deployment's files are really uploaded,
 * unpacked and stored; the wording and order of the refusals are those AWS's emulator evaluation suite recorded.
 */
@ApplicationScoped
public class AmplifyDeploymentService implements Resettable {

    static final String ZIP = "ZIP";
    static final String BUCKET_PREFIX = "BUCKET_PREFIX";

    private static final Logger LOG = Logger.getLogger(AmplifyDeploymentService.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    static final String DEPLOY = "DEPLOY";
    private static final String VERIFY = "VERIFY";
    private static final String LOG_FILE = "log.txt";
    private static final String INDEX = "index.html";
    private static final int MAX_JOBS_PER_PAGE = 50;

    // CreateDeployment, API reference: "The maximum duration between the CreateDeployment call and the
    // StartDeployment call cannot exceed 8 hours."
    private static final Duration UPLOAD_WINDOW = Duration.ofHours(8);
    // No source gives how long the URLs of a finished step last; Floci's open for an hour, as its other links do.
    private static final Duration FILE_URL_EXPIRY = Duration.ofHours(1);

    private final AmplifyService amplify;
    private final AmplifyJobStore jobs;
    private final AmplifySiteFiles siteFiles;
    private final PreSignedUrlGenerator urls;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final Executor workers;
    private final String baseUrl;
    // Taken before the Region's lock, never inside it: a start waits here for a reset, which waits for the workers.
    private final Object startLock = new Object();
    private final WorkerResetFence resetFence = new WorkerResetFence(startLock, "Amplify deployment",
            () -> new AwsException("LimitExceededException",
                    "Deployments are not accepted while the emulator is resetting.", 429));

    @Inject
    public AmplifyDeploymentService(AmplifyService amplify, AmplifyJobStore jobs, AmplifySiteFiles siteFiles,
                                    PreSignedUrlGenerator urls, RegionResolver regionResolver, Clock clock,
                                    EmulatorConfig config) {
        this(amplify, jobs, siteFiles, urls, regionResolver, clock, task -> Thread.ofVirtual().start(task),
                config.effectiveBaseUrl());
    }

    AmplifyDeploymentService(AmplifyService amplify, AmplifyJobStore jobs, AmplifySiteFiles siteFiles,
                             PreSignedUrlGenerator urls, RegionResolver regionResolver, Clock clock,
                             Executor workers, String baseUrl) {
        this.amplify = amplify;
        this.jobs = jobs;
        this.siteFiles = siteFiles;
        this.urls = urls;
        this.regionResolver = regionResolver;
        this.clock = clock;
        this.workers = workers;
        this.baseUrl = baseUrl;
        jobs.failInterrupted(now());
    }

    /** A reserved deployment and where to upload its files: one URL for each file, or one for a zip of them all. */
    public record Reserved(Job job, Map<String, String> fileUploadUrls, String zipUploadUrl) {
    }

    public Reserved createDeployment(String appId, String branchName, JsonNode body, String region) {
        AmplifyRequestShapes.check("CreateDeployment", AmplifyService.identified(body).put("appId", appId)
                .put("branchName", branchName));
        JsonNode fileMap = body.path("fileMap");
        List<String> files = fileMap.isObject() ? List.copyOf(fileMap.propertyNames()) : null;
        amplify.requireBranch(appId, branchName, region);
        Job job;
        String bucket;
        synchronized (startLock) {
            // Waits for a reset to end, which would wipe the job or its bucket between the two.
            resetFence.admit();
            bucket = jobs.ensureBucket(regionResolver.getAccountId(), region);
            synchronized (amplify.lock(region)) {
                job = reserve(appId, branchName, region, files, null, null);
            }
        }
        if (files == null) {
            return new Reserved(job, null, uploadUrl(job, bucket, AmplifySiteFiles.ARTIFACT));
        }
        Map<String, String> uploads = new LinkedHashMap<>();
        files.forEach(file -> uploads.put(file, uploadUrl(job, bucket, file)));
        return new Reserved(job, uploads, null);
    }

    public Job startDeployment(String appId, String branchName, JsonNode body, String region) {
        AmplifyRequestShapes.check("StartDeployment", AmplifyService.identified(body).put("appId", appId)
                .put("branchName", branchName));
        amplify.requireBranch(appId, branchName, region);
        String jobId = body.path("jobId").stringValue("");
        String sourceUrl = body.path("sourceUrl").stringValue("");
        if (jobId.isEmpty() && sourceUrl.isEmpty()) {
            throw badRequest("Must specify jobId or sourceUrl for StartDeploymentRequest.");
        }
        if (!jobId.isEmpty()) {
            requireUploaded(requireJob(appId, branchName, jobId, region));
            return start(region, () -> startable(requireJob(appId, branchName, jobId, region)));
        }
        String type = body.path("sourceUrlType").stringValue(ZIP);
        requireSource(sourceUrl, type);
        return start(region, () -> reserve(appId, branchName, region, null, sourceUrl, type));
    }

    public Job getJob(String appId, String branchName, String jobId, String region) {
        AmplifyRequestShapes.check("GetJob", jobRequest(appId, branchName, jobId));
        return requireJob(appId, branchName, jobId, region);
    }

    public PaginatedResult<Job> listJobs(String appId, String branchName, Integer maxResults, String nextToken,
                                         String region) {
        AmplifyRequestShapes.check("ListJobs",
                AmplifyService.page(AmplifyService.branchRequest(appId, branchName), maxResults, nextToken));
        amplify.requireBranch(appId, branchName, region);
        return AmplifyService.paginate(jobs.ofBranch(region, appId, branchName),
                job -> Job.padded(Integer.MAX_VALUE - job.number()), maxResults, MAX_JOBS_PER_PAGE, nextToken,
                "jobs/" + region + "/" + appId + "/" + branchName);
    }

    public Job stopJob(String appId, String branchName, String jobId, String region) {
        AmplifyRequestShapes.check("StopJob", jobRequest(appId, branchName, jobId));
        synchronized (amplify.lock(region)) {
            Job job = requireJob(appId, branchName, jobId, region);
            if (job.isTerminal()) {
                throw badRequest("Unable to cancel job. The given job is already in a terminal state.");
            }
            Double end = job.startTime() == null ? null : now();
            Job stopped = job.with(Job.CANCELLED, job.startTime(), end, job.steps().stream()
                    .map(step -> new Step(step.stepName(), Job.CANCELLED, step.startTime(), end, null, false))
                    .toList());
            jobs.put(stopped);
            return stopped;
        }
    }

    public Job deleteJob(String appId, String branchName, String jobId, String region) {
        AmplifyRequestShapes.check("DeleteJob", jobRequest(appId, branchName, jobId));
        synchronized (amplify.lock(region)) {
            Job job = requireJob(appId, branchName, jobId, region);
            jobs.delete(job);
            Branch branch = amplify.requireBranch(appId, branchName, region);
            if (job.paddedNumber().equals(branch.getActiveJobId())) {
                amplify.changeBranch(region, appId, branch, changed -> changed.setActiveJobId(null));
            }
            return job;
        }
    }

    /**
     * The end-to-end test artifacts of a job, which a deployment has none of: its own artifact is in {@code GetJob}
     * (ListArtifacts, API reference).
     */
    public void requireArtifactsJob(String appId, String branchName, String jobId, Integer maxResults,
                                    String nextToken, String region) {
        AmplifyRequestShapes.check("ListArtifacts",
                AmplifyService.page(jobRequest(appId, branchName, jobId), maxResults, nextToken));
        requireJob(appId, branchName, jobId, region);
    }

    /** Refuses every artifact id, since no job has a test artifact that would have given one. */
    public AwsException artifactNotFound(String artifactId) {
        AmplifyRequestShapes.check("GetArtifactUrl", MAPPER.createObjectNode().put("artifactId", artifactId));
        return new AwsException("NotFoundException", "Artifact " + artifactId + " not found.", 404);
    }

    /** The URL of the artifact a step stored. */
    public String artifactUrl(Job job) {
        return fileUrl(job, AmplifySiteFiles.ARTIFACT);
    }

    /** The URL of the log a step stored. */
    public String logUrl(Job job) {
        return fileUrl(job, LOG_FILE);
    }

    @Override
    public void beforeReset() {
        resetFence.beforeReset();
    }

    @Override
    public void afterReset() {
        resetFence.afterReset();
    }

    @Override
    public void clear() {
        jobs.clear();
    }

    // --------------------------------------------------------------- starting

    /**
     * Makes the branch's next job. The number is spent and the job kept even when the branch's last job is unfinished,
     * for which the call is refused with the new job's number. Called holding the Region's lock.
     */
    private Job reserve(String appId, String branchName, String region, List<String> files, String sourceUrl,
                        String sourceUrlType) {
        Branch branch = amplify.requireBranch(appId, branchName, region);
        List<Job> before = jobs.ofBranch(region, appId, branchName);
        int number = branch.getLastJobNumber() + 1;
        Job job = new Job(regionResolver.getAccountId(), region, appId, branchName, number,
                branch.getBranchArn() + "/jobs/" + Job.padded(number), Job.PENDING, now(), false, null, null,
                sourceUrl, sourceUrlType, files, UUID.randomUUID().toString(), List.of());
        amplify.changeBranch(region, appId, branch, changed -> changed.setLastJobNumber(number));
        jobs.put(job);
        if (!before.isEmpty() && !before.getFirst().isTerminal()) {
            throw badRequest("The last job(deployment) " + number + " was not finished, please wait until it finish or "
                    + "use StopJob operation to cancel it before creating a new deployment.");
        }
        return job;
    }

    private Job startable(Job job) {
        if (job.started() || job.isTerminal()) {
            throw badRequest("The deployment of job " + job.number() + " was already started or stopped.");
        }
        if (now() - job.reservedAt() > UPLOAD_WINDOW.toSeconds()) {
            jobs.put(job.with(Job.FAILED, null, now(), job.steps()));
            throw badRequest("The deployment of job " + job.number() + " was not started within 8 hours.");
        }
        return job;
    }

    /** Persists the job {@code reserved} gives as started and hands it to a worker, so a reset sees both or neither. */
    private Job start(String region, Supplier<Job> reserved) {
        synchronized (startLock) {
            int generation = resetFence.admit();
            synchronized (amplify.lock(region)) {
                Job job = reserved.get().asStarted();
                jobs.put(job);
                try {
                    workers.execute(() -> RequestScopes.runAs(job.accountId(), region,
                            () -> resetFence.run(() -> deploy(job, generation))));
                } catch (RuntimeException e) {
                    jobs.put(job.with(Job.FAILED, null, now(), job.steps()));
                    throw e;
                }
                return job;
            }
        }
    }

    private void requireUploaded(Job job) {
        String bucket = AmplifyJobStore.bucket(job);
        List<String> files = job.files() == null ? List.of(AmplifySiteFiles.ARTIFACT) : job.files();
        if (!job.started() && !job.isTerminal() && !files.stream()
                .allMatch(file -> siteFiles.exists(bucket, AmplifyJobStore.deployKey(job, file)))) {
            throw badRequest("Deployment file has not been uploaded, please make sure you uploaded the deployment file "
                    + "prior to invoke this api.");
        }
    }

    private void requireSource(String sourceUrl, String type) {
        if (!AmplifySiteFiles.isS3(sourceUrl)) {
            if (BUCKET_PREFIX.equals(type)) {
                throw invalidS3Source();
            }
            return;
        }
        S3Location source = S3Location.of(sourceUrl);
        if (ZIP.equals(type)) {
            if (!siteFiles.sourceExists(source.bucket(), source.key())) {
                throw invalidS3Source();
            }
            return;
        }
        if (!sourceUrl.endsWith("/")) {
            throw badRequest("The s3 sourceUrl must end with '/'");
        }
        if (!siteFiles.sourceExists(source.bucket(), source.key() + INDEX)) {
            throw badRequest("The bucket must have an index.html file at the path provided in the sourceUrl");
        }
    }

    // --------------------------------------------------------------- running

    private void deploy(Job job, int generation) {
        double start = now();
        List<String> log = new ArrayList<>();
        if (!update(job, generation, current -> current.with(Job.RUNNING, start, null,
                List.of(new Step(DEPLOY, Job.RUNNING, start, null, null, false))))) {
            return;
        }
        Path work = null;
        boolean kept = false;
        try {
            work = Files.createTempDirectory("floci-amplify-");
            Path site = work.resolve("site");
            Path zip = work.resolve(AmplifySiteFiles.ARTIFACT);
            String bucket = jobs.ensureBucket(job.accountId(), job.region());
            log(log, "Starting deployment of job " + job.number() + " to branch " + job.branchName());
            siteFiles.gather(job, bucket, site, zip);
            if (!resetFence.isCurrent(generation)) {
                LOG.infov("Amplify job {0} abandoned by an emulator reset", job.jobArn());
                return;
            }
            int files = siteFiles.store(site, bucket, AmplifyJobStore.siteFolder(job));
            log(log, "Deployed " + files + " files");
            siteFiles.storeFile(zip, bucket, AmplifyJobStore.deployKey(job, AmplifySiteFiles.ARTIFACT),
                    "application/zip");
            storeLog(job, bucket, work, log);
            double deployed = now();
            kept = finish(job, generation, Job.SUCCEED, start, List.of(
                    new Step(DEPLOY, Job.SUCCEED, start, deployed, null, true),
                    new Step(VERIFY, Job.SUCCEED, deployed, now(), null, false)));
        } catch (IOException | RuntimeException e) {
            LOG.warnv(e, "Amplify job {0} failed", job.jobArn());
            kept = finish(job, generation, Job.FAILED, start,
                    List.of(new Step(DEPLOY, Job.FAILED, start, now(), e.getMessage(), false)));
        } finally {
            deleteWork(work);
            if (!kept) {
                // Stopped, deleted or reset while its files were being stored, which nothing will point at.
                jobs.deleteFiles(job);
            }
        }
    }

    private void storeLog(Job job, String bucket, Path work, List<String> log) throws IOException {
        Path file = Files.write(work.resolve(LOG_FILE), log);
        siteFiles.storeFile(file, bucket, AmplifyJobStore.deployKey(job, LOG_FILE), "text/plain");
    }

    private void log(List<String> log, String line) {
        log.add(Instant.now(clock) + " [INFO]: " + line);
    }

    /** Ends the job, and makes it the branch's active one when it succeeded. False when {@link #update} is. */
    private boolean finish(Job job, int generation, String status, double start, List<Step> steps) {
        synchronized (amplify.lock(job.region())) {
            if (!update(job, generation, current -> current.with(status, start, now(), steps))) {
                return false;
            }
            if (Job.SUCCEED.equals(status)) {
                amplify.changeBranch(job.region(), job.appId(),
                        amplify.requireBranch(job.appId(), job.branchName(), job.region()),
                        branch -> branch.setActiveJobId(job.paddedNumber()));
            }
            return true;
        }
    }

    /** False when the job was stopped, deleted or wiped by a reset since, and so must not be written again. */
    private boolean update(Job job, int generation, UnaryOperator<Job> change) {
        synchronized (amplify.lock(job.region())) {
            Optional<Job> current = jobs.find(job.region(), job.appId(), job.branchName(), job.number());
            if (current.isEmpty() || current.get().isTerminal() || !resetFence.isCurrent(generation)
                    || !job.filesId().equals(current.get().filesId())) {
                return false;
            }
            jobs.put(change.apply(current.get()));
            return true;
        }
    }

    private static void deleteWork(Path work) {
        if (work == null) {
            return;
        }
        try {
            FileTrees.delete(work);
        } catch (IOException e) {
            LOG.warnv("Could not delete the working files {0} of an Amplify deployment: {1}", work, e.getMessage());
        }
    }

    // --------------------------------------------------------------- helpers

    private String uploadUrl(Job job, String bucket, String file) {
        return urls.generatePresignedUrl(baseUrl, bucket, AmplifyJobStore.deployKey(job, file), "PUT",
                (int) UPLOAD_WINDOW.toSeconds(), job.region());
    }

    private String fileUrl(Job job, String file) {
        return urls.generatePresignedUrl(baseUrl, AmplifyJobStore.bucket(job), AmplifyJobStore.deployKey(job, file),
                "GET", (int) FILE_URL_EXPIRY.toSeconds(), job.region());
    }

    private Job requireJob(String appId, String branchName, String jobId, String region) {
        amplify.requireBranch(appId, branchName, region);
        return number(jobId).flatMap(number -> jobs.find(region, appId, branchName, number))
                .orElseThrow(() -> new AwsException("NotFoundException", "Job " + jobId + " not found.", 404));
    }

    private static Optional<Integer> number(String jobId) {
        try {
            return Optional.of(Integer.parseInt(jobId));
        } catch (NumberFormatException tooLong) {
            // The model takes up to 255 digits; a number this long is of no job.
            return Optional.empty();
        }
    }

    private static ObjectNode jobRequest(String appId, String branchName, String jobId) {
        return AmplifyService.branchRequest(appId, branchName).put("jobId", jobId);
    }

    private double now() {
        return EpochSeconds.fromInstant(Instant.now(clock));
    }

    private static AwsException invalidS3Source() {
        return badRequest("The provided S3 source URL is not valid, please make sure the specified bucket and object "
                + "exists.");
    }

    private static AwsException badRequest(String message) {
        return new AwsException(AmplifyRequestShapes.BAD_REQUEST, message, 400);
    }
}
