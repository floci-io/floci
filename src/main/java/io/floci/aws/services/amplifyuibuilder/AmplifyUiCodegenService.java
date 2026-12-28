package io.floci.aws.services.amplifyuibuilder;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.concurrent.WorkerResetFence;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplifyuibuilder.AmplifyUiBuilderService.Kind;
import io.floci.aws.services.amplifyuibuilder.model.CodegenJob;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
import io.floci.aws.services.s3.S3Service;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;

/**
 * UI Builder's code generation jobs. A job renders the components, forms and themes its environment has at its start.
 * Its asset is a manifest, a JSON document that lists a URL for every rendered file, as Amplify's command line reads
 * it (github.com/aws-amplify/amplify-cli, {@code syncAmplifyUiBuilderComponents.ts}).
 */
@ApplicationScoped
public class AmplifyUiCodegenService implements Resettable {

    private static final Logger LOG = Logger.getLogger(AmplifyUiCodegenService.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The longest a presigned URL can last. */
    private static final Duration URL_EXPIRY = Duration.ofDays(7);

    private final AmplifyUiBuilderService uiBuilder;
    private final AccountAwareStorageBackend<CodegenJob> jobs;
    private final AmplifyUiCodeGenerator generator;
    private final AmplifyJobStore files;
    private final S3Service s3Service;
    private final PreSignedUrlGenerator urls;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final Executor workers;
    private final String baseUrl;
    private final Object startLock = new Object();
    private final WorkerResetFence resetFence = new WorkerResetFence(startLock, "Amplify code generation",
            () -> AmplifyUiBuilderService.untyped(429,
                    "Code generation jobs are not accepted while the emulator is resetting."));

    @Inject
    public AmplifyUiCodegenService(AmplifyUiBuilderService uiBuilder, StorageFactory storageFactory,
                                   AmplifyUiCodeGenerator generator, AmplifyJobStore files, S3Service s3Service,
                                   PreSignedUrlGenerator urls, RegionResolver regionResolver, Clock clock,
                                   EmulatorConfig config) {
        this(uiBuilder, storageFactory.create(AmplifyUiBuilderService.SERVICE, "amplifyuibuilder-codegen-jobs.json",
                        new TypeReference<Map<String, CodegenJob>>() {}), generator, files, s3Service, urls,
                regionResolver, clock, task -> Thread.ofVirtual().start(task), config.effectiveBaseUrl());
    }

    AmplifyUiCodegenService(AmplifyUiBuilderService uiBuilder, AccountAwareStorageBackend<CodegenJob> jobs,
                            AmplifyUiCodeGenerator generator, AmplifyJobStore files, S3Service s3Service,
                            PreSignedUrlGenerator urls, RegionResolver regionResolver, Clock clock, Executor workers,
                            String baseUrl) {
        this.uiBuilder = uiBuilder;
        this.jobs = jobs;
        this.generator = generator;
        this.files = files;
        this.s3Service = s3Service;
        this.urls = urls;
        this.regionResolver = regionResolver;
        this.clock = clock;
        this.workers = workers;
        this.baseUrl = baseUrl;
        failInterrupted();
    }

    public ObjectNode start(String appId, String environment, JsonNode body, String region) {
        AmplifyUiBuilderService.checkTagKeys(body.path("tags").propertyNames());
        ObjectNode content = AmplifyUiBuilderService.checked("StartCodegenJob", "codegenJobToCreate",
                AmplifyUiBuilderService.scope(appId, environment), body);
        Map<String, String> tags = AmplifyUiBuilderService.takeTags(content);
        ObjectNode input = content.deepCopy();
        for (Kind kind : Kind.values()) {
            input.set(kind.segment(), uiBuilder.all(kind, appId, environment, region));
        }
        synchronized (startLock) {
            int generation = resetFence.admit();
            List<CodegenJob> others = of(appId, environment, region);
            long order = others.isEmpty() ? 1 : others.getLast().order() + 1;
            String now = AmplifyUiBuilderService.timestamp(clock);
            CodegenJob job = new CodegenJob(regionResolver.getAccountId(), region, appId, environment,
                    UUID.randomUUID().toString(), order, content, tags, CodegenJob.IN_PROGRESS, null, null, null, now,
                    now);
            jobs.put(key(job), job);
            // Described first: a worker that is done already must not show in what the start answers.
            ObjectNode started = describe(job);
            try {
                workers.execute(() -> RequestScopes.runAs(job.accountId(), region,
                        () -> resetFence.run(() -> work(job, input, generation))));
            } catch (RuntimeException e) {
                jobs.delete(key(job));
                throw e;
            }
            return started;
        }
    }

    public ObjectNode get(String appId, String environment, String id, String region) {
        AmplifyUiBuilderRequestShapes.check("GetCodegenJob",
                AmplifyUiBuilderService.scope(appId, environment).put("id", id));
        CodegenJob job = jobs.get(key(region, id)).orElseThrow(
                () -> AmplifyUiBuilderService.untyped(404, AmplifyUiBuilderService.ITEM_NOT_FOUND));
        AmplifyUiBuilderService.checkScope(job.appId(), job.environmentName(), appId, environment);
        return describe(job);
    }

    /** A page of summaries, in the order the jobs were started. */
    public ObjectNode list(String appId, String environment, Integer maxResults, String nextToken, String region) {
        ObjectNode request = AmplifyUiBuilderService.scope(appId, environment);
        if (maxResults != null) {
            request.put("maxResults", maxResults);
        }
        AmplifyUiBuilderRequestShapes.check("ListCodegenJobs", request);
        PaginatedResult<CodegenJob> page = AmplifyUiBuilderService.paginate(of(appId, environment, region),
                CodegenJob::order, maxResults, nextToken,
                String.join("/", "codegen-jobs", region, appId, environment));
        return AmplifyUiBuilderService.answer(page, AmplifyUiCodegenService::summarize);
    }

    /** The jobs of the environment, in the order they were started. */
    private List<CodegenJob> of(String appId, String environment, String region) {
        List<CodegenJob> found = new ArrayList<>();
        for (String key : jobs.keys()) {
            if (key.startsWith(key(region, ""))) {
                jobs.get(key).filter(job -> job.appId().equals(appId) && job.environmentName().equals(environment))
                        .ifPresent(found::add);
            }
        }
        found.sort(Comparator.comparingLong(CodegenJob::order));
        return found;
    }

    @Override
    public void beforeReset() {
        // The wait for the workers is far shorter than a rendering, and one started between the two would go on.
        synchronized (startLock) {
            generator.stopAll();
            resetFence.beforeReset();
        }
    }

    @Override
    public void afterReset() {
        resetFence.afterReset();
    }

    @Override
    public void clear() {
        jobs.clear();
    }

    // --------------------------------------------------------------- running

    private void work(CodegenJob job, JsonNode input, int generation) {
        CodegenJob done;
        List<StoredFile> stored = new ArrayList<>();
        try {
            JsonNode result = generator.render(job, input);
            if (!isWanted(job, generation)) {
                return;
            }
            done = job.succeeded(errors(result.path("output")), store(job, result.path("output"), stored),
                    result.path("dependencies"), AmplifyUiBuilderService.timestamp(clock));
        } catch (IOException | RuntimeException e) {
            LOG.warnv("Amplify code generation job {0} failed: {1}", job.id(), e.getMessage());
            done = job.failed(String.valueOf(e.getMessage()), AmplifyUiBuilderService.timestamp(clock));
        }
        boolean kept;
        synchronized (startLock) {
            kept = isWanted(job, generation);
            if (kept) {
                jobs.put(key(job), done);
            }
        }
        if (!kept || CodegenJob.FAILED.equals(done.status())) {
            discard(job, stored);
        }
    }

    private record StoredFile(String bucket, String key) {
    }

    /** Removes the files of a job that failed while they were stored, or was deleted by a reset or a purge then. */
    private void discard(CodegenJob job, List<StoredFile> stored) {
        try {
            stored.forEach(file -> s3Service.deleteObject(file.bucket(), file.key()));
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the files of the Amplify code generation job {0}", job.id());
        }
    }

    /** Whether the job is still there: a reset or a purge of the account deletes that of a running worker. */
    private boolean isWanted(CodegenJob job, int generation) {
        return resetFence.isCurrent(generation) && jobs.get(key(job)).isPresent();
    }

    /**
     * Stores the rendered files with the manifest that lists them, adds them to {@code stored}, and returns the
     * manifest's URL.
     */
    private String store(CodegenJob job, JsonNode output, List<StoredFile> stored) {
        String bucket = files.ensureBucket(job.accountId(), job.region());
        String folder = "codegen/" + job.id() + "/";
        ObjectNode manifest = MAPPER.createObjectNode();
        ArrayNode entries = manifest.putArray("Output");
        int number = 0;
        for (JsonNode file : output) {
            ObjectNode entry = entries.addObject().put("schemaName", file.path("schemaName").stringValue())
                    .put("fileName", file.path("fileName").stringValue());
            if (file.has("error")) {
                entry.put("error", file.path("error").stringValue());
                continue;
            }
            // Numbered, as a schema's name is free text and two kinds can share one.
            String key = folder + number++;
            stored.add(new StoredFile(bucket, key));
            s3Service.putObject(bucket, key, file.path("content").stringValue().getBytes(StandardCharsets.UTF_8),
                    "text/plain; charset=utf-8", Map.of());
            entry.put("downloadUrl", url(bucket, key, job.region()));
        }
        String key = folder + "manifest.json";
        stored.add(new StoredFile(bucket, key));
        s3Service.putObject(bucket, key, MAPPER.writeValueAsBytes(manifest), "application/json", Map.of());
        return url(bucket, key, job.region());
    }

    /** The schemas that could not be rendered, as Amplify's command line reads them, or null when all were. */
    private static String errors(JsonNode output) {
        ObjectNode message = MAPPER.createObjectNode();
        ArrayNode errors = message.putArray("codegenErrors");
        for (JsonNode file : output) {
            if (file.has("error")) {
                errors.addObject().put("schemaName", file.path("schemaName").stringValue())
                        .put("error", file.path("error").stringValue());
            }
        }
        return errors.isEmpty() ? null : message.toString();
    }

    /** Fails the jobs a restart interrupted. It runs in no request, so it reads every account's. */
    private void failInterrupted() {
        for (AccountAwareStorageBackend.AccountEntry<CodegenJob> entry : jobs.scanAllAccountEntries(key -> true)) {
            if (CodegenJob.IN_PROGRESS.equals(entry.value().status())) {
                jobs.putForAccount(entry.accountId(), entry.key(), entry.value().failed(
                        "The code generation was interrupted by a restart.",
                        AmplifyUiBuilderService.timestamp(clock)));
            }
        }
    }

    // --------------------------------------------------------------- answers

    private ObjectNode describe(CodegenJob job) {
        ObjectNode node = summarize(job);
        job.content().properties().forEach(member -> node.set(member.getKey(), member.getValue()));
        node.put("status", job.status());
        if (job.statusMessage() != null) {
            node.put("statusMessage", job.statusMessage());
        }
        if (job.manifestUrl() != null) {
            node.putObject("asset").put("downloadUrl", job.manifestUrl());
        }
        if (job.dependencies() != null) {
            node.set("dependencies", job.dependencies());
        }
        node.set("tags", MAPPER.valueToTree(job.tags()));
        return node;
    }

    private static ObjectNode summarize(CodegenJob job) {
        return MAPPER.createObjectNode().put("appId", job.appId()).put("environmentName", job.environmentName())
                .put("id", job.id()).put("createdAt", job.createdAt()).put("modifiedAt", job.modifiedAt());
    }

    private String url(String bucket, String key, String region) {
        return urls.generatePresignedUrl(baseUrl, bucket, key, "GET", (int) URL_EXPIRY.toSeconds(), region);
    }

    private static String key(CodegenJob job) {
        return key(job.region(), job.id());
    }

    private static String key(String region, String id) {
        return region + "/" + id;
    }
}
