package io.floci.aws.services.batch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.batch.model.BatchAttempt;
import io.floci.aws.services.batch.model.BatchAttemptContainer;
import io.floci.aws.services.batch.model.BatchComputeEnvironment;
import io.floci.aws.services.batch.model.BatchComputeEnvironmentOrder;
import io.floci.aws.services.batch.model.BatchContainerOverrides;
import io.floci.aws.services.batch.model.BatchContainerProperties;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.batch.model.BatchJobDefinition;
import io.floci.aws.services.batch.model.BatchJobQueue;
import io.floci.aws.services.batch.model.BatchKeyValue;
import io.floci.aws.services.batch.model.BatchNodeExecution;
import io.floci.aws.services.batch.model.BatchNodeOverrides;
import io.floci.aws.services.batch.model.BatchNodeProperties;
import io.floci.aws.services.batch.model.BatchNodePropertyOverride;
import io.floci.aws.services.batch.model.BatchNodeRangeProperty;
import io.floci.aws.services.batch.model.BatchResourceRequirement;
import io.floci.aws.services.batch.model.BatchRetryStrategy;
import io.floci.aws.services.batch.model.BatchRunResult;
import io.floci.aws.services.batch.model.BatchSchedulingPolicy;
import io.floci.aws.services.batch.model.BatchShareAttributes;
import io.floci.aws.services.batch.model.BatchStatus;
import io.floci.aws.services.batch.model.BatchTimeout;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@ApplicationScoped
public class BatchService {

    private static final Logger LOG = Logger.getLogger(BatchService.class);
    private static final int DESCRIBE_JOBS_LIMIT = 100;
    private static final int DEFAULT_MAX_RESULTS = 1000;
    private static final int FILTERED_MAX_RESULTS = 100;
    private static final int MAX_TAGS = 50;
    private static final int MAX_JOB_CONTROL_REASON_LENGTH = 1024;
    private static final Pattern JOB_NAME_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    private static final Set<String> SUPPORTED_JOB_DEFINITION_TYPES = Set.of("container", "multinode");
    private static final int MIN_ARRAY_SIZE = 2;
    private static final int MAX_ARRAY_SIZE = 10000;
    private static final Pattern SCHEDULING_POLICY_NAME_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern SHARE_IDENTIFIER_PATTERN = Pattern.compile("[A-Za-z0-9]{1,255}\\*?");
    private static final int MAX_SHARE_DECAY_SECONDS = 604800;
    private static final int MAX_COMPUTE_RESERVATION = 99;
    private static final int MAX_SHARES = 500;
    private static final double MIN_WEIGHT_FACTOR = 0.0001;
    private static final double MAX_WEIGHT_FACTOR = 999.9999;
    private static final Set<String> SUPPORTED_COMPUTE_ENVIRONMENT_TYPES = Set.of("MANAGED", "UNMANAGED");
    private static final Set<String> SUPPORTED_COMPUTE_ENVIRONMENT_STATES = Set.of("ENABLED", "DISABLED");
    private static final Set<String> SUPPORTED_LIST_FILTERS = Set.of(
            "JOB_NAME", "JOB_DEFINITION", "BEFORE_CREATED_AT", "AFTER_CREATED_AT", "SHARE_IDENTIFIER");
    private static final Set<String> TERMINAL_JOB_STATUSES = Set.of(
            BatchStatus.SUCCEEDED.name(), BatchStatus.FAILED.name());

    private final StorageBackend<String, BatchJobDefinition> jobDefinitionStore;
    private final StorageBackend<String, BatchJobQueue> jobQueueStore;
    private final StorageBackend<String, BatchComputeEnvironment> computeEnvironmentStore;
    private final StorageBackend<String, BatchJob> jobStore;
    private final StorageBackend<String, BatchSchedulingPolicy> schedulingPolicyStore;
    private final RegionResolver regionResolver;
    private final EmulatorConfig config;
    private final ObjectMapper objectMapper;
    private final BatchDockerRunner dockerRunner;

    @Inject
    public BatchService(StorageFactory storageFactory,
                        RegionResolver regionResolver,
                        EmulatorConfig config,
                        ObjectMapper objectMapper,
                        BatchDockerRunner dockerRunner) {
        this(
                storageFactory.create("batch", "batch-job-definitions.json",
                        new TypeReference<Map<String, BatchJobDefinition>>() {}),
                storageFactory.create("batch", "batch-job-queues.json",
                        new TypeReference<Map<String, BatchJobQueue>>() {}),
                storageFactory.create("batch", "batch-compute-environments.json",
                        new TypeReference<Map<String, BatchComputeEnvironment>>() {}),
                storageFactory.create("batch", "batch-jobs.json",
                        new TypeReference<Map<String, BatchJob>>() {}),
                storageFactory.create("batch", "batch-scheduling-policies.json",
                        new TypeReference<Map<String, BatchSchedulingPolicy>>() {}),
                regionResolver,
                config,
                objectMapper,
                dockerRunner
        );
    }

    BatchService(StorageBackend<String, BatchJobDefinition> jobDefinitionStore,
                 StorageBackend<String, BatchJobQueue> jobQueueStore,
                 StorageBackend<String, BatchComputeEnvironment> computeEnvironmentStore,
                 StorageBackend<String, BatchJob> jobStore,
                 StorageBackend<String, BatchSchedulingPolicy> schedulingPolicyStore,
                 RegionResolver regionResolver,
                 EmulatorConfig config,
                 ObjectMapper objectMapper,
                 BatchDockerRunner dockerRunner) {
        this.jobDefinitionStore = jobDefinitionStore;
        this.jobQueueStore = jobQueueStore;
        this.computeEnvironmentStore = computeEnvironmentStore;
        this.jobStore = jobStore;
        this.schedulingPolicyStore = schedulingPolicyStore;
        this.regionResolver = regionResolver;
        this.config = config;
        this.objectMapper = objectMapper;
        this.dockerRunner = dockerRunner;
    }

    public synchronized ObjectNode createComputeEnvironment(JsonNode request, String region) {
        String name = requiredText(request, "computeEnvironmentName");
        String type = requiredText(request, "type");
        validateComputeEnvironmentType(type);
        String state = text(request, "state", "ENABLED");
        validateComputeEnvironmentState(state);
        if (resolveComputeEnvironmentOptional(name).isPresent()) {
            throw client("Compute environment already exists: " + name);
        }
        BatchComputeEnvironment env = new BatchComputeEnvironment();
        env.setComputeEnvironmentName(name);
        env.setComputeEnvironmentArn(arn(region, "compute-environment/" + name));
        env.setType(type);
        env.setState(state);
        env.setStatus("VALID");
        env.setStatusReason("Compute environment is available");
        env.setComputeResources(map(request.path("computeResources")));
        env.setServiceRole(textOrNull(request, "serviceRole"));
        env.setTags(stringMap(request.path("tags")));
        validateTags(env.getTags());
        env.setCreatedAt(now());
        env.setRegion(region);
        env.setAccountId(regionResolver.getAccountId());
        computeEnvironmentStore.put(env.getComputeEnvironmentArn(), env);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("computeEnvironmentName", env.getComputeEnvironmentName());
        out.put("computeEnvironmentArn", env.getComputeEnvironmentArn());
        return out;
    }

    public ObjectNode describeComputeEnvironments(JsonNode request) {
        List<String> refs = stringList(request.path("computeEnvironments"));
        if (refs.size() > DESCRIBE_JOBS_LIMIT) {
            throw client("DescribeComputeEnvironments accepts at most 100 compute environments");
        }
        int maxResults = describeMaxResults(request);
        int offset = parseNextToken(textOrNull(request, "nextToken"));
        List<BatchComputeEnvironment> envs;
        if (refs.isEmpty()) {
            envs = computeEnvironmentsInRegion().stream()
                    .sorted(Comparator.comparing(BatchComputeEnvironment::getComputeEnvironmentName))
                    .toList();
        } else {
            envs = refs.stream()
                    .map(this::resolveComputeEnvironmentOptional)
                    .flatMap(Optional::stream)
                    .toList();
        }
        ArrayNode list = objectMapper.createArrayNode();
        int end = Math.min(envs.size(), offset + maxResults);
        for (int i = offset; i < end; i++) {
            list.add(computeEnvironmentDetail(envs.get(i)));
        }
        ObjectNode out = objectMapper.createObjectNode();
        out.set("computeEnvironments", list);
        if (end < envs.size()) {
            out.put("nextToken", String.valueOf(end));
        }
        return out;
    }

    public synchronized ObjectNode updateComputeEnvironment(JsonNode request) {
        BatchComputeEnvironment env = resolveComputeEnvironment(requiredText(request, "computeEnvironment"));
        if (request.hasNonNull("state")) {
            String state = JsonNodes.asText(request.path("state"));
            validateComputeEnvironmentState(state);
            env.setState(state);
        }
        if (request.hasNonNull("serviceRole")) {
            env.setServiceRole(JsonNodes.asText(request.path("serviceRole")));
        }
        if (request.hasNonNull("computeResources")) {
            // Partial update: AWS only overwrites the compute-resource fields the caller sends
            // (e.g. minvCpus/maxvCpus/desiredvCpus), not the whole sub-object.
            env.getComputeResources().putAll(map(request.path("computeResources")));
        }
        computeEnvironmentStore.put(env.getComputeEnvironmentArn(), env);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("computeEnvironmentName", env.getComputeEnvironmentName());
        out.put("computeEnvironmentArn", env.getComputeEnvironmentArn());
        return out;
    }

    public synchronized ObjectNode deleteComputeEnvironment(JsonNode request) {
        String ref = requiredText(request, "computeEnvironment");
        Optional<BatchComputeEnvironment> env = resolveComputeEnvironmentOptional(ref);
        if (env.isEmpty()) {
            return objectMapper.createObjectNode();
        }
        BatchComputeEnvironment target = env.get();
        if (!"DISABLED".equals(target.getState())) {
            throw client("Cannot delete compute environment in " + target.getState() + " state: "
                    + target.getComputeEnvironmentName());
        }
        boolean stillAttached = jobQueuesInRegion().stream()
                .flatMap(q -> q.getComputeEnvironmentOrder().stream())
                .anyMatch(order -> resolveComputeEnvironmentOptional(order.getComputeEnvironment())
                        .map(BatchComputeEnvironment::getComputeEnvironmentArn)
                        .map(arn -> arn.equals(target.getComputeEnvironmentArn()))
                        .orElse(false));
        if (stillAttached) {
            throw client("Cannot delete compute environment still associated with a job queue: "
                    + target.getComputeEnvironmentName());
        }
        computeEnvironmentStore.delete(target.getComputeEnvironmentArn());
        return objectMapper.createObjectNode();
    }

    public synchronized ObjectNode createJobQueue(JsonNode request, String region) {
        String name = requiredText(request, "jobQueueName");
        if (resolveJobQueueOptional(name).isPresent()) {
            throw client("Job queue already exists: " + name);
        }
        if (!request.hasNonNull("priority")) {
            throw client("priority is required");
        }
        List<BatchComputeEnvironmentOrder> orders = computeEnvironmentOrder(request.path("computeEnvironmentOrder"));
        for (BatchComputeEnvironmentOrder order : orders) {
            BatchComputeEnvironment env = resolveComputeEnvironment(order.getComputeEnvironment());
            if (!"VALID".equals(env.getStatus())) {
                throw client("Compute environment is not VALID: " + order.getComputeEnvironment());
            }
        }

        String schedulingPolicyArn = textOrNull(request, "schedulingPolicyArn");
        if (schedulingPolicyArn != null
                && jobQueueSchedulingPolicy(schedulingPolicyArn, "Only scheduling policy Arn can be allowed.")
                .isQuotaShare()) {
            throw client("Quota Management feature is only supported for SageMaker Training job queues.");
        }

        BatchJobQueue queue = new BatchJobQueue();
        queue.setJobQueueName(name);
        queue.setJobQueueArn(arn(region, "job-queue/" + name));
        queue.setState(text(request, "state", "ENABLED"));
        queue.setStatus("VALID");
        queue.setStatusReason("Job queue is available");
        queue.setPriority(JsonNodes.asInt(request.path("priority"), 0));
        queue.setJobQueueType(text(request, "jobQueueType", "ECS"));
        queue.setComputeEnvironmentOrder(orders);
        queue.setSchedulingPolicyArn(schedulingPolicyArn);
        queue.setTags(stringMap(request.path("tags")));
        validateTags(queue.getTags());
        queue.setCreatedAt(now());
        queue.setRegion(region);
        queue.setAccountId(regionResolver.getAccountId());
        jobQueueStore.put(queue.getJobQueueArn(), queue);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("jobQueueName", queue.getJobQueueName());
        out.put("jobQueueArn", queue.getJobQueueArn());
        return out;
    }

    public synchronized ObjectNode updateJobQueue(JsonNode request) {
        BatchJobQueue queue = resolveJobQueue(requiredText(request, "jobQueue"));
        String schedulingPolicyArn = textOrNull(request, "schedulingPolicyArn");
        if (schedulingPolicyArn != null) {
            if (queue.getSchedulingPolicyArn() == null) {
                throw client("FIFO job queues cannot have a scheduling policy.");
            }
            if (jobQueueSchedulingPolicy(schedulingPolicyArn, "Only scheduling policy Arn is allowed.").isQuotaShare()) {
                throw client("Cannot change from fairshare to quota management scheduling policy.");
            }
        }
        if (request.hasNonNull("state")) {
            queue.setState(JsonNodes.asText(request.path("state")));
        }
        if (request.hasNonNull("priority")) {
            queue.setPriority(JsonNodes.asInt(request.path("priority"), 0));
        }
        if (request.hasNonNull("computeEnvironmentOrder")) {
            List<BatchComputeEnvironmentOrder> orders =
                    computeEnvironmentOrder(request.path("computeEnvironmentOrder"));
            for (BatchComputeEnvironmentOrder order : orders) {
                BatchComputeEnvironment env = resolveComputeEnvironment(order.getComputeEnvironment());
                if (!"VALID".equals(env.getStatus())) {
                    throw client("Compute environment is not VALID: " + order.getComputeEnvironment());
                }
            }
            queue.setComputeEnvironmentOrder(orders);
        }
        if (schedulingPolicyArn != null) {
            queue.setSchedulingPolicyArn(schedulingPolicyArn);
        }
        jobQueueStore.put(queue.getJobQueueArn(), queue);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("jobQueueName", queue.getJobQueueName());
        out.put("jobQueueArn", queue.getJobQueueArn());
        return out;
    }

    public synchronized ObjectNode deleteJobQueue(JsonNode request) {
        String ref = requiredText(request, "jobQueue");
        Optional<BatchJobQueue> queue = resolveJobQueueOptional(ref);
        if (queue.isEmpty()) {
            return objectMapper.createObjectNode();
        }
        if ("ENABLED".equals(queue.get().getState())) {
            throw client("Cannot delete job queue in ENABLED state: " + queue.get().getJobQueueName());
        }
        jobQueueStore.delete(queue.get().getJobQueueArn());
        return objectMapper.createObjectNode();
    }

    /**
     * A stack delete needs look-up, disable and delete as one step. The three public calls each
     * take the lock on their own, so between them a resource removed out of band would fail the
     * disable instead of counting as already gone, and a queue attached after the disable would
     * be seen only by the delete. Held once here, the sequence sees one state throughout; the
     * refusals the delete raises (still attached to a queue) still propagate.
     *
     * @return whether the environment existed; a repeated stack delete gets {@code false}
     */
    public synchronized boolean teardownComputeEnvironment(String ref) {
        Optional<BatchComputeEnvironment> env = resolveComputeEnvironmentOptional(ref);
        if (env.isEmpty()) {
            return false;
        }
        String arn = env.get().getComputeEnvironmentArn();
        ObjectNode disable = objectMapper.createObjectNode();
        disable.put("computeEnvironment", arn);
        disable.put("state", "DISABLED");
        updateComputeEnvironment(disable);
        ObjectNode delete = objectMapper.createObjectNode();
        delete.put("computeEnvironment", arn);
        deleteComputeEnvironment(delete);
        return true;
    }

    /** The job queue twin of {@link #teardownComputeEnvironment}. */
    public synchronized boolean teardownJobQueue(String ref) {
        Optional<BatchJobQueue> queue = resolveJobQueueOptional(ref);
        if (queue.isEmpty()) {
            return false;
        }
        String arn = queue.get().getJobQueueArn();
        ObjectNode disable = objectMapper.createObjectNode();
        disable.put("jobQueue", arn);
        disable.put("state", "DISABLED");
        updateJobQueue(disable);
        ObjectNode delete = objectMapper.createObjectNode();
        delete.put("jobQueue", arn);
        deleteJobQueue(delete);
        return true;
    }

    /**
     * Look-up and deregister under one hold: deregister throws on a missing definition, so the
     * look-up is what keeps a repeated stack delete idempotent, and it has to see the same state.
     * A revision already INACTIVE counts as gone.
     */
    public synchronized boolean teardownJobDefinition(String ref) {
        Optional<BatchJobDefinition> def = resolveJobDefinitionOptional(ref, false);
        if (def.isEmpty()) {
            return false;
        }
        ObjectNode deregister = objectMapper.createObjectNode();
        deregister.put("jobDefinition", def.get().getJobDefinitionArn());
        deregisterJobDefinition(deregister);
        return true;
    }

    // ── tags ─────────────────────────────────────────────────────────────────

    public synchronized Map<String, String> listTagsForResource(String resourceArn) {
        return new LinkedHashMap<>(taggable(resourceArn).tags());
    }

    /**
     * TagResource merges: tags already on the resource that the request omits are kept, as on
     * AWS. The request map obeys the same rules as create-time tags (reserved {@code aws:} keys,
     * key and value lengths, at most 50 entries), and so does the merged result: a request that
     * fits on its own can still push a resource past 50, and nothing is stored when it does.
     */
    public synchronized void tagResource(String resourceArn, Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) {
            throw client("tags must contain between 1 and 50 entries");
        }
        validateTags(tags);
        Taggable target = taggable(resourceArn);
        Map<String, String> merged = new LinkedHashMap<>(target.tags());
        merged.putAll(tags);
        validateTags(merged);
        target.store().accept(merged);
    }

    public synchronized void untagResource(String resourceArn, List<String> tagKeys) {
        if (tagKeys == null || tagKeys.isEmpty() || tagKeys.size() > MAX_TAGS) {
            throw client("tagKeys must contain between 1 and 50 entries");
        }
        Taggable target = taggable(resourceArn);
        Map<String, String> remaining = new LinkedHashMap<>(target.tags());
        tagKeys.forEach(remaining::remove);
        target.store().accept(remaining);
    }

    /** A resource's current tags and how to write them back, so the three tag actions share one look-up. */
    private record Taggable(Map<String, String> tags, Consumer<Map<String, String>> store) {
    }

    private Taggable taggable(String resourceArn) {
        String resource;
        try {
            resource = AwsArnUtils.parse(resourceArn).resource();
        } catch (IllegalArgumentException e) {
            throw client("Invalid resource ARN: " + resourceArn);
        }
        if (resource.startsWith("compute-environment/")) {
            BatchComputeEnvironment env = resolveComputeEnvironment(resourceArn);
            return new Taggable(tagsOf(env.getTags()), tags -> {
                env.setTags(tags);
                computeEnvironmentStore.put(env.getComputeEnvironmentArn(), env);
            });
        }
        if (resource.startsWith("job-queue/")) {
            BatchJobQueue queue = resolveJobQueueOptional(resourceArn)
                    .orElseThrow(() -> client("Job queue not found: " + resourceArn));
            return new Taggable(tagsOf(queue.getTags()), tags -> {
                queue.setTags(tags);
                jobQueueStore.put(queue.getJobQueueArn(), queue);
            });
        }
        if (resource.startsWith("scheduling-policy/")) {
            BatchSchedulingPolicy policy = findSchedulingPolicy(resourceArn)
                    .orElseThrow(() -> new AwsException("NotFoundException", "Resource was not found", 404));
            return new Taggable(tagsOf(policy.getTags()), tags -> {
                policy.setTags(tags);
                schedulingPolicyStore.put(policy.getArn(), policy);
            });
        }
        if (resource.startsWith("job-definition/")) {
            BatchJobDefinition def = resolveJobDefinition(resourceArn, true);
            return new Taggable(tagsOf(def.getTags()), tags -> {
                def.setTags(tags);
                putJobDefinition(def);
            });
        }
        if (resource.startsWith("job/")) {
            String jobId = resource.substring("job/".length());
            BatchJob job = getJob(jobId).orElseThrow(() -> client("Job not found: " + resourceArn));
            return new Taggable(tagsOf(job.getTags()), tags -> {
                job.setTags(tags);
                jobStore.put(job.getJobId(), job);
            });
        }
        throw client("Resource not found: " + resourceArn);
    }

    private static Map<String, String> tagsOf(Map<String, String> tags) {
        return tags == null ? Map.of() : tags;
    }

    /**
     * The tags Batch holds on the compute environment, job queue, job definition revision or job the ARN names; none
     * for a resource it holds none of. Reads only.
     */
    synchronized Map<String, String> storedTags(String resourceArn) {
        try {
            return Map.copyOf(taggable(resourceArn).tags());
        } catch (AwsException expected) {
            // taggable refuses a resource Batch does not hold, which has no stored tags.
            return Map.of();
        }
    }

    /**
     * The ARN of the job definition revision a reference names: the one a name and revision or an ARN names, whatever
     * its status, and for a name alone its latest active revision, which SubmitJob runs, or else its latest; empty for
     * one Batch holds none of. Reads only.
     */
    synchronized Optional<String> jobDefinitionArn(String ref) {
        return resolveJobDefinitionOptional(ref, false).or(() -> resolveJobDefinitionOptional(ref, true))
                .map(BatchJobDefinition::getJobDefinitionArn);
    }

    public ObjectNode describeJobQueues(JsonNode request) {
        List<String> refs = stringList(request.path("jobQueues"));
        if (refs.size() > DESCRIBE_JOBS_LIMIT) {
            throw client("DescribeJobQueues accepts at most 100 job queues");
        }
        int maxResults = describeMaxResults(request);
        int offset = parseNextToken(textOrNull(request, "nextToken"));
        List<BatchJobQueue> queues;
        if (refs.isEmpty()) {
            queues = jobQueuesInRegion().stream()
                    .sorted(Comparator.comparing(BatchJobQueue::getJobQueueName))
                    .toList();
        } else {
            queues = refs.stream()
                    .map(this::resolveJobQueueOptional)
                    .flatMap(Optional::stream)
                    .toList();
        }
        ArrayNode list = objectMapper.createArrayNode();
        int end = Math.min(queues.size(), offset + maxResults);
        for (int i = offset; i < end; i++) {
            list.add(jobQueueDetail(queues.get(i)));
        }
        ObjectNode out = objectMapper.createObjectNode();
        out.set("jobQueues", list);
        if (end < queues.size()) {
            out.put("nextToken", String.valueOf(end));
        }
        return out;
    }

    // ── scheduling policies ──────────────────────────────────────────────────

    public synchronized ObjectNode createSchedulingPolicy(JsonNode request, String region) {
        requireSchedulingPolicyShape(request);
        String name = textOrNull(request, "name");
        if (name == null || !SCHEDULING_POLICY_NAME_PATTERN.matcher(name).matches()) {
            throw clientEnvelope("Scheduling policy name should match a valid pattern.");
        }
        BatchSchedulingPolicy policy = new BatchSchedulingPolicy();
        validateSchedulingPolicyMembers(request, policy);
        String arn = arn(region, "scheduling-policy/" + name);
        if (schedulingPolicyStore.get(arn).isPresent()) {
            throw new AwsException("ClientException", "Object already exists", 409);
        }
        Map<String, String> tags = stringMap(request.path("tags"));
        validateTags(tags);
        policy.setName(name);
        policy.setArn(arn);
        policy.setTags(tags);
        policy.setRegion(region);
        policy.setAccountId(regionResolver.getAccountId());
        schedulingPolicyStore.put(arn, policy);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("name", name);
        out.put("arn", arn);
        return out;
    }

    public ObjectNode describeSchedulingPolicies(JsonNode request) {
        requireSchedulingPolicyShape(request);
        List<String> arns = stringList(request.path("arns"));
        if (arns.isEmpty()) {
            throw clientEnvelope("Arns should not be empty");
        }
        if (arns.size() > DESCRIBE_JOBS_LIMIT) {
            throw clientEnvelope("Number of scheduling policies should be between 1 and 100.");
        }
        for (String arn : arns) {
            requireSchedulingPolicyArn(arn, "Only scheduling policy Arn is allowed.");
        }
        if (new HashSet<>(arns).size() != arns.size()) {
            throw clientEnvelope("Scheduling policies contains duplicates.");
        }
        ArrayNode list = objectMapper.createArrayNode();
        for (String arn : arns) {
            findSchedulingPolicy(arn).ifPresent(policy -> list.add(schedulingPolicyDetail(policy)));
        }
        ObjectNode out = objectMapper.createObjectNode();
        out.set("schedulingPolicies", list);
        return out;
    }

    public ObjectNode listSchedulingPolicies(JsonNode request) {
        requireSchedulingPolicyShape(request);
        Integer requested = request.hasNonNull("maxResults") ? JsonNodes.asInt(request.path("maxResults"), 0) : null;
        int maxResults = maxResults(requested,
                () -> clientEnvelope("Max Results should be greater than 1 and less than 100."));
        int offset = parseNextToken(textOrNull(request, "nextToken"));
        List<BatchSchedulingPolicy> policies = schedulingPoliciesInRegion().stream()
                .sorted(Comparator.comparing(BatchSchedulingPolicy::getArn))
                .toList();
        ArrayNode list = objectMapper.createArrayNode();
        int end = Math.min(policies.size(), offset + maxResults);
        for (int i = offset; i < end; i++) {
            list.addObject().put("arn", policies.get(i).getArn());
        }
        ObjectNode out = objectMapper.createObjectNode();
        out.set("schedulingPolicies", list);
        if (end < policies.size()) {
            out.put("nextToken", String.valueOf(end));
        }
        return out;
    }

    public synchronized ObjectNode updateSchedulingPolicy(JsonNode request) {
        requireSchedulingPolicyShape(request);
        String arn = textOrNull(request, "arn");
        requireSchedulingPolicyArn(arn, "Only scheduling policy Arn is allowed");
        BatchSchedulingPolicy update = new BatchSchedulingPolicy();
        validateSchedulingPolicyMembers(request, update);
        BatchSchedulingPolicy policy = findSchedulingPolicy(arn)
                .orElseThrow(() -> client(arn + " does not exist."));
        boolean hasFairshare = request.hasNonNull("fairsharePolicy");
        boolean hasQuotaShare = request.hasNonNull("quotaSharePolicy");
        if (hasQuotaShare && !policy.isQuotaShare()) {
            throw client("Cannot change scheduling policy type from fairsharePolicy to quotaSharePolicy. "
                    + "Create a new scheduling policy instead.");
        }
        if (hasFairshare && policy.isQuotaShare()) {
            throw client("Cannot change scheduling policy type from quotaSharePolicy to fairsharePolicy. "
                    + "Create a new scheduling policy instead.");
        }
        if (hasFairshare) {
            policy.setShareDecaySeconds(update.getShareDecaySeconds());
            policy.setComputeReservation(update.getComputeReservation());
            policy.setShareDistribution(update.getShareDistribution());
        }
        if (hasQuotaShare) {
            policy.setIdleResourceAssignmentStrategy(update.getIdleResourceAssignmentStrategy());
        }
        schedulingPolicyStore.put(policy.getArn(), policy);
        return objectMapper.createObjectNode();
    }

    public synchronized ObjectNode deleteSchedulingPolicy(JsonNode request) {
        requireSchedulingPolicyShape(request);
        String arn = textOrNull(request, "arn");
        requireSchedulingPolicyArn(arn, "Only scheduling policy Arn is allowed");
        Optional<BatchSchedulingPolicy> policy = findSchedulingPolicy(arn);
        if (policy.isEmpty()) {
            return objectMapper.createObjectNode();
        }
        boolean inUse = jobQueueStore.scan(k -> true).stream()
                .anyMatch(queue -> arn.equals(queue.getSchedulingPolicyArn()));
        if (inUse) {
            throw client("Cannot delete, found existing JobQueue relationship");
        }
        schedulingPolicyStore.delete(policy.get().getArn());
        return objectMapper.createObjectNode();
    }

    private void validateSchedulingPolicyMembers(JsonNode request, BatchSchedulingPolicy target) {
        boolean hasFairshare = request.hasNonNull("fairsharePolicy");
        boolean hasQuotaShare = request.hasNonNull("quotaSharePolicy");
        if (hasFairshare && hasQuotaShare) {
            throw clientEnvelope("A scheduling policy can have either fairsharePolicy or quotaSharePolicy, "
                    + "but not both.");
        }
        if (hasQuotaShare) {
            String strategy = textOrNull(request.path("quotaSharePolicy"), "idleResourceAssignmentStrategy");
            if (!"FIFO".equals(strategy)) {
                throw clientEnvelope("Idle resource assignment strategy must be one of [FIFO].");
            }
            target.setQuotaShare(true);
            target.setIdleResourceAssignmentStrategy(strategy);
            return;
        }
        JsonNode fairshare = request.path("fairsharePolicy");
        long decay = JsonNodes.asInt(fairshare.path("shareDecaySeconds"), 0);
        if (decay < 0 || decay > MAX_SHARE_DECAY_SECONDS) {
            throw clientEnvelope("Share decay seconds must be within valid range [0, 604800].");
        }
        long reservation = JsonNodes.asInt(fairshare.path("computeReservation"), 0);
        if (reservation < 0 || reservation > MAX_COMPUTE_RESERVATION) {
            throw clientEnvelope("Scheduling policy compute reservation must be within valid range [0, 99].");
        }
        JsonNode distribution = fairshare.path("shareDistribution");
        if (distribution.isArray() && distribution.size() > MAX_SHARES) {
            throw clientEnvelope("ShareDistribution size cannot be greater than 500.");
        }
        List<BatchShareAttributes> shares = new ArrayList<>();
        if (distribution.isArray()) {
            for (JsonNode item : distribution) {
                String identifier = textOrNull(item, "shareIdentifier");
                if (identifier == null || !SHARE_IDENTIFIER_PATTERN.matcher(identifier).matches()) {
                    throw clientEnvelope("ShareIdentifier name should match a valid pattern.");
                }
                Double weight = null;
                if (item.hasNonNull("weightFactor")) {
                    weight = JsonNodes.asDouble(item.path("weightFactor"), 0.0);
                    if (weight < MIN_WEIGHT_FACTOR || weight > MAX_WEIGHT_FACTOR) {
                        throw clientEnvelope("Weight factor should be between 0.0001 and 999.9999.");
                    }
                }
                shares.add(new BatchShareAttributes(identifier, weight));
            }
        }
        for (int i = 1; i < shares.size(); i++) {
            String later = shares.get(i).getShareIdentifier();
            for (int j = 0; j < i; j++) {
                String earlier = shares.get(j).getShareIdentifier();
                if (later.equals(earlier)) {
                    throw clientEnvelope("Cannot have two or more identical shareIdentifiers.");
                }
                if (coversShare(earlier, later) || coversShare(later, earlier)) {
                    throw clientEnvelope("Share identifier " + later + " matches another share identifier "
                            + earlier + ".");
                }
            }
        }
        target.setShareDecaySeconds((int) decay);
        target.setComputeReservation((int) reservation);
        target.setShareDistribution(shares);
    }

    private static boolean coversShare(String wildcard, String other) {
        return wildcard.endsWith("*") && other.startsWith(wildcard.substring(0, wildcard.length() - 1));
    }

    /**
     * AWS reads a scheduling policy request into its model before it checks any value, so a member of the wrong JSON
     * type fails first. It reads a number given for a string as its text and a numeric string given for a number as
     * that number.
     */
    private void requireSchedulingPolicyShape(JsonNode request) {
        requireScalar(request.get("name"));
        requireScalar(request.get("arn"));
        requireScalar(request.get("nextToken"));
        requireInteger(request.get("maxResults"));
        JsonNode arns = request.get("arns");
        if (present(arns)) {
            requireArray(arns);
            arns.forEach(this::requireScalar);
        }
        JsonNode fairshare = request.get("fairsharePolicy");
        if (present(fairshare)) {
            requireObject(fairshare);
            requireInteger(fairshare.get("shareDecaySeconds"));
            requireInteger(fairshare.get("computeReservation"));
            JsonNode distribution = fairshare.get("shareDistribution");
            if (present(distribution)) {
                requireArray(distribution);
                for (JsonNode share : distribution) {
                    requireObject(share);
                    requireScalar(share.get("shareIdentifier"));
                    requireNumber(share.get("weightFactor"));
                }
            }
        }
        JsonNode quotaShare = request.get("quotaSharePolicy");
        if (present(quotaShare)) {
            requireObject(quotaShare);
            requireScalar(quotaShare.get("idleResourceAssignmentStrategy"));
        }
    }

    private static boolean present(JsonNode node) {
        return node != null && !node.isNull();
    }

    private void requireScalar(JsonNode node) {
        if (present(node) && node.isContainer()) {
            throw jsonParsingError();
        }
    }

    private void requireObject(JsonNode node) {
        if (present(node) && !node.isObject()) {
            throw jsonParsingError();
        }
    }

    private void requireArray(JsonNode node) {
        if (present(node) && !node.isArray()) {
            throw jsonParsingError();
        }
    }

    private void requireInteger(JsonNode node) {
        if (!present(node) || node.isIntegralNumber() && node.canConvertToInt()) {
            return;
        }
        if (node.isString()) {
            try {
                Integer.parseInt(node.asString().trim());
                return;
            } catch (NumberFormatException e) {
                throw jsonParsingError();
            }
        }
        throw jsonParsingError();
    }

    private void requireNumber(JsonNode node) {
        if (!present(node) || node.isNumber()) {
            return;
        }
        if (node.isString()) {
            try {
                Double.parseDouble(node.asString().trim());
                return;
            } catch (NumberFormatException e) {
                throw jsonParsingError();
            }
        }
        throw jsonParsingError();
    }

    private AwsException jsonParsingError() {
        return client("An error occurred during JSON parsing");
    }

    // AWS ends this refusal with a period on describe and without one on update and delete.
    private void requireSchedulingPolicyArn(String arn, String refusal) {
        if (arn == null || !AwsArnUtils.isArnFor(arn, "batch", "scheduling-policy")) {
            throw clientEnvelope(refusal);
        }
    }

    private BatchSchedulingPolicy jobQueueSchedulingPolicy(String arn, String notAnArn) {
        if (!AwsArnUtils.isArnFor(arn, "batch", "scheduling-policy")) {
            throw client(notAnArn);
        }
        return findSchedulingPolicy(arn).orElseThrow(() -> client("SchedulingPolicy " + arn + " not found."));
    }

    private Optional<BatchSchedulingPolicy> findSchedulingPolicy(String arn) {
        return schedulingPolicyStore.get(arn).filter(policy -> inRequestRegion(policy.getRegion()));
    }

    private List<BatchSchedulingPolicy> schedulingPoliciesInRegion() {
        return schedulingPolicyStore.scan(k -> true).stream()
                .filter(policy -> inRequestRegion(policy.getRegion()))
                .toList();
    }

    private ObjectNode schedulingPolicyDetail(BatchSchedulingPolicy policy) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("name", policy.getName());
        detail.put("arn", policy.getArn());
        if (policy.isQuotaShare()) {
            detail.putObject("quotaSharePolicy")
                    .put("idleResourceAssignmentStrategy", policy.getIdleResourceAssignmentStrategy());
        } else {
            ObjectNode fairshare = detail.putObject("fairsharePolicy");
            fairshare.put("shareDecaySeconds", policy.getShareDecaySeconds());
            fairshare.put("computeReservation", policy.getComputeReservation());
            fairshare.set("shareDistribution", objectMapper.valueToTree(policy.getShareDistribution()));
        }
        detail.set("tags", objectMapper.valueToTree(tagsOf(policy.getTags())));
        return detail;
    }

    public synchronized ObjectNode registerJobDefinition(JsonNode request, String region) {
        String name = requiredText(request, "jobDefinitionName");
        String type = requiredText(request, "type");
        validateJobDefinitionType(type);

        int revision = nextRevision(name);
        BatchJobDefinition def = new BatchJobDefinition();
        def.setJobDefinitionName(name);
        def.setRevision(revision);
        def.setJobDefinitionArn(arn(region, "job-definition/" + name + ":" + revision));
        def.setStatus("ACTIVE");
        def.setType(type);
        if ("multinode".equals(type)) {
            if (request.hasNonNull("containerProperties")) {
                throw client("containerProperties is not supported for multinode job definitions; use nodeProperties");
            }
            BatchNodeProperties nodeProperties = tree(request.path("nodeProperties"), BatchNodeProperties.class);
            validateNodeProperties(nodeProperties);
            def.setNodeProperties(nodeProperties);
        } else {
            BatchContainerProperties container = tree(request.path("containerProperties"), BatchContainerProperties.class);
            if (container == null) {
                throw client("containerProperties is required for container job definitions");
            }
            validateEnvironment(container.getEnvironment());
            def.setContainerProperties(container);
        }
        def.setParameters(stringMap(request.path("parameters")));
        def.setRetryStrategy(tree(request.path("retryStrategy"), BatchRetryStrategy.class));
        validateRetryStrategy(def.getRetryStrategy());
        def.setTimeout(tree(request.path("timeout"), BatchTimeout.class));
        validateTimeout(def.getTimeout());
        def.setPlatformCapabilities(stringList(request.path("platformCapabilities")));
        def.setTags(stringMap(request.path("tags")));
        validateTags(def.getTags());
        def.setCreatedAt(now());
        def.setRegion(region);
        def.setAccountId(regionResolver.getAccountId());
        jobDefinitionStore.put(def.getJobDefinitionArn(), def);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("jobDefinitionName", def.getJobDefinitionName());
        out.put("jobDefinitionArn", def.getJobDefinitionArn());
        out.put("revision", def.getRevision());
        return out;
    }

    public synchronized ObjectNode deregisterJobDefinition(JsonNode request) {
        String ref = requiredText(request, "jobDefinition");
        validateDeregisterJobDefinitionRef(ref);
        BatchJobDefinition def = resolveJobDefinition(ref, true);
        def.setStatus("INACTIVE");
        putJobDefinition(def);
        return objectMapper.createObjectNode();
    }

    public ObjectNode describeJobDefinitions(JsonNode request) {
        String status = textOrNull(request, "status");
        String name = textOrNull(request, "jobDefinitionName");
        List<String> refs = stringList(request.path("jobDefinitions"));
        if (!refs.isEmpty() && (status != null || name != null)) {
            throw client("jobDefinitions can't be used with other parameters");
        }
        if (refs.size() > DESCRIBE_JOBS_LIMIT) {
            throw client("DescribeJobDefinitions accepts at most 100 job definitions");
        }
        int maxResults = describeMaxResults(request);
        int offset = parseNextToken(textOrNull(request, "nextToken"));
        List<BatchJobDefinition> definitions = jobDefinitionsInRegion().stream()
                .filter(def -> status == null || status.equals(def.getStatus()))
                .filter(def -> name == null || name.equals(def.getJobDefinitionName()))
                .filter(def -> refs.isEmpty() || refs.stream().anyMatch(ref -> matchesJobDefinition(def, ref)))
                .sorted(Comparator.comparing(BatchJobDefinition::getJobDefinitionName)
                        .thenComparing(BatchJobDefinition::getRevision))
                .toList();
        ArrayNode list = objectMapper.createArrayNode();
        int end = Math.min(definitions.size(), offset + maxResults);
        for (int i = offset; i < end; i++) {
            list.add(jobDefinitionDetail(definitions.get(i)));
        }
        ObjectNode out = objectMapper.createObjectNode();
        out.set("jobDefinitions", list);
        if (end < definitions.size()) {
            out.put("nextToken", String.valueOf(end));
        }
        return out;
    }

    public ObjectNode submitJob(JsonNode request, String region) {
        rejectUnsupportedSubmitFields(request);
        String jobName = requiredText(request, "jobName");
        validateJobName(jobName);
        BatchJobQueue queue = resolveJobQueue(requiredText(request, "jobQueue"));
        if (!"ENABLED".equals(queue.getState()) || !"VALID".equals(queue.getStatus())) {
            throw client("Job queue is not enabled and valid: " + queue.getJobQueueName());
        }
        BatchJobDefinition def = resolveJobDefinition(requiredText(request, "jobDefinition"), false);
        if (!"ACTIVE".equals(def.getStatus())) {
            throw client("Job definition is not ACTIVE: " + def.getJobDefinitionArn());
        }

        Integer arraySize = parseArraySize(request);
        boolean multiNode = "multinode".equals(def.getType());
        if (arraySize != null && multiNode) {
            throw client("Array jobs are not supported for multi-node parallel job definitions");
        }

        Map<String, String> parameters = new LinkedHashMap<>(def.getParameters());
        parameters.putAll(stringMap(request.path("parameters")));

        if (multiNode) {
            return submitMultiNodeJob(request, region, jobName, queue, def, parameters);
        }
        if (arraySize != null) {
            return submitArrayJob(request, region, jobName, queue, def, parameters, arraySize);
        }

        BatchJob job = buildJob(request, region, jobName, queue, def, parameters, UUID.randomUUID().toString());
        putJob(job);
        dispatchRun(job);
        return submitJobResponse(job);
    }

    public ObjectNode cancelJob(JsonNode request) {
        return controlJob(request, false);
    }

    public ObjectNode terminateJob(JsonNode request) {
        return controlJob(request, true);
    }

    private ObjectNode controlJob(JsonNode request, boolean terminate) {
        String jobId = requiredText(request, "jobId");
        String reason = requiredText(request, "reason");
        if (reason.length() > MAX_JOB_CONTROL_REASON_LENGTH) {
            throw client("reason must be at most " + MAX_JOB_CONTROL_REASON_LENGTH + " characters");
        }
        List<String> jobsToStop = new ArrayList<>();

        synchronized (this) {
            BatchJob job = getJob(jobId).orElseThrow(() -> client("Job not found: " + jobId));
            if (job.getArraySize() != null) {
                boolean changed = false;
                List<BatchJob> children = jobsInRegion().stream()
                        .filter(child -> jobId.equals(child.getArrayJobId()))
                        .toList();
                for (BatchJob child : children) {
                    boolean wasRunning = BatchStatus.RUNNING.name().equals(child.getStatus());
                    if (controlSingleJob(child, reason, terminate)) {
                        changed = true;
                        if (terminate && wasRunning) {
                            dockerRunner.requestStop(child.getJobId());
                            jobsToStop.add(child.getJobId());
                        }
                    }
                }
                if (changed) {
                    job.setStatusReason(reason);
                    putJob(job);
                }
            } else {
                boolean wasRunning = BatchStatus.RUNNING.name().equals(job.getStatus());
                if (controlSingleJob(job, reason, terminate) && terminate && wasRunning) {
                    dockerRunner.requestStop(job.getJobId());
                    jobsToStop.add(job.getJobId());
                }
            }
        }

        jobsToStop.forEach(dockerRunner::stopJob);
        return objectMapper.createObjectNode();
    }

    private boolean controlSingleJob(BatchJob job, String reason, boolean terminate) {
        if (isTerminalStatus(job.getStatus())) {
            return false;
        }
        if (!terminate && (BatchStatus.STARTING.name().equals(job.getStatus())
                || BatchStatus.RUNNING.name().equals(job.getStatus()))) {
            return false;
        }
        job.setStatus(BatchStatus.FAILED.name());
        job.setStatusReason(reason);
        job.setStoppedAt(now());
        putJob(job);
        return true;
    }

    private ObjectNode submitArrayJob(JsonNode request, String region, String jobName, BatchJobQueue queue,
                                      BatchJobDefinition def, Map<String, String> parameters, int size) {
        BatchJob parent = new BatchJob();
        parent.setJobId(UUID.randomUUID().toString());
        parent.setJobArn(arn(region, "job/" + parent.getJobId()));
        parent.setJobName(jobName);
        parent.setJobQueue(queue.getJobQueueArn());
        parent.setJobQueueName(queue.getJobQueueName());
        parent.setJobDefinition(def.getJobDefinitionArn());
        parent.setJobDefinitionName(def.getJobDefinitionName());
        parent.setJobDefinitionRevision(def.getRevision());
        parent.setStatus(BatchStatus.SUBMITTED.name());
        parent.setCreatedAt(now());
        parent.setParameters(parameters);
        parent.setArraySize(size);
        parent.setRetryStrategy(treeOrDefault(request.path("retryStrategy"), def.getRetryStrategy(), BatchRetryStrategy.class));
        validateRetryStrategy(parent.getRetryStrategy());
        parent.setTimeout(treeOrDefault(request.path("timeout"), def.getTimeout(), BatchTimeout.class));
        validateTimeout(parent.getTimeout());
        parent.setTags(stringMap(request.path("tags")));
        validateTags(parent.getTags());
        parent.setRegion(region);
        parent.setAccountId(regionResolver.getAccountId());

        // Build children outside the lock; write them under one lock so no reader sees a partial array.
        List<BatchJob> children = new ArrayList<>(size);
        for (int index = 0; index < size; index++) {
            BatchJob child = buildJob(request, region, jobName, queue, def, parameters, parent.getJobId() + ":" + index);
            child.setArrayJobId(parent.getJobId());
            child.setArrayIndex(index);
            children.add(child);
        }
        synchronized (this) {
            putJob(parent);
            for (BatchJob child : children) {
                putJob(child);
            }
        }
        for (BatchJob child : children) {
            dispatchRun(child);
        }
        return submitJobResponse(parent);
    }

    private ObjectNode submitMultiNodeJob(JsonNode request, String region, String jobName, BatchJobQueue queue,
                                          BatchJobDefinition def, Map<String, String> parameters) {
        if (request.hasNonNull("containerOverrides")) {
            throw client("containerOverrides is not supported for multi-node parallel jobs; use nodeOverrides");
        }
        BatchNodeProperties defNodeProperties = def.getNodeProperties();
        if (defNodeProperties == null) {
            throw client("Job definition is missing nodeProperties: " + def.getJobDefinitionArn());
        }
        BatchNodeOverrides overrides = tree(request.path("nodeOverrides"), BatchNodeOverrides.class);
        int numNodes = resolveEffectiveNumNodes(defNodeProperties, overrides);
        int mainNode = defNodeProperties.getMainNode();

        BatchNodeProperties effective = new BatchNodeProperties();
        effective.setNumNodes(numNodes);
        effective.setMainNode(mainNode);
        effective.setNodeRangeProperties(defNodeProperties.getNodeRangeProperties());

        BatchJob job = new BatchJob();
        job.setJobId(UUID.randomUUID().toString());
        job.setJobArn(arn(region, "job/" + job.getJobId()));
        job.setJobName(jobName);
        job.setJobQueue(queue.getJobQueueArn());
        job.setJobQueueName(queue.getJobQueueName());
        job.setJobDefinition(def.getJobDefinitionArn());
        job.setJobDefinitionName(def.getJobDefinitionName());
        job.setJobDefinitionRevision(def.getRevision());
        job.setStatus(BatchStatus.SUBMITTED.name());
        job.setCreatedAt(now());
        job.setParameters(parameters);
        job.setNodeProperties(effective);
        job.setRetryStrategy(treeOrDefault(request.path("retryStrategy"), def.getRetryStrategy(), BatchRetryStrategy.class));
        validateRetryStrategy(job.getRetryStrategy());
        job.setTimeout(treeOrDefault(request.path("timeout"), def.getTimeout(), BatchTimeout.class));
        validateTimeout(job.getTimeout());
        job.setTags(stringMap(request.path("tags")));
        validateTags(job.getTags());
        job.setRegion(region);
        job.setAccountId(regionResolver.getAccountId());
        job.setNodeExecutions(resolveNodeExecutions(effective, overrides, parameters, mainNode, numNodes));

        putJob(job);
        if (shouldRunDocker()) {
            Thread.startVirtualThread(() -> runMultiNodeJob(job.getAccountId(), job.getJobId()));
        } else {
            runMultiNodeJob(job.getAccountId(), job.getJobId());
        }
        return submitJobResponse(job);
    }

    private List<BatchNodeExecution> resolveNodeExecutions(BatchNodeProperties nodeProperties,
                                                            BatchNodeOverrides overrides,
                                                            Map<String, String> parameters,
                                                            int mainNode, int numNodes) {
        List<BatchNodeExecution> executions = new ArrayList<>(numNodes);
        for (int nodeIndex = 0; nodeIndex < numNodes; nodeIndex++) {
            BatchContainerProperties nodeContainer = resolveNodeRangeContainer(nodeProperties, nodeIndex, numNodes);
            if (nodeContainer == null) {
                throw client("No nodeRangeProperties cover node index " + nodeIndex);
            }
            BatchContainerOverrides nodeOverride = resolveNodeOverrideForIndex(overrides, nodeIndex, numNodes);
            validateEnvironment(nodeOverride != null ? nodeOverride.getEnvironment() : null);
            List<String> command = nodeOverride != null
                    && nodeOverride.getCommand() != null && !nodeOverride.getCommand().isEmpty()
                    ? nodeOverride.getCommand()
                    : nodeContainer.getCommand();
            List<BatchResourceRequirement> resourceRequirements = nodeOverride != null
                    && nodeOverride.getResourceRequirements() != null && !nodeOverride.getResourceRequirements().isEmpty()
                    ? nodeOverride.getResourceRequirements()
                    : nodeContainer.getResourceRequirements();

            BatchNodeExecution execution = new BatchNodeExecution();
            execution.setNodeIndex(nodeIndex);
            execution.setMainNode(nodeIndex == mainNode);
            execution.setContainerImage(nodeContainer.getImage());
            execution.setResolvedCommand(resolveCommand(command, parameters));
            execution.setResolvedEnvironment(resolveEnvironment(nodeContainer.getEnvironment(),
                    nodeOverride != null ? nodeOverride.getEnvironment() : null));
            execution.setResourceRequirements(resourceRequirements);
            executions.add(execution);
        }
        return executions;
    }

    private BatchJob buildJob(JsonNode request, String region, String jobName, BatchJobQueue queue,
                              BatchJobDefinition def, Map<String, String> parameters, String jobId) {
        BatchContainerOverrides overrides = tree(request.path("containerOverrides"), BatchContainerOverrides.class);
        if (overrides == null) {
            overrides = new BatchContainerOverrides();
        }
        validateEnvironment(overrides.getEnvironment());

        BatchContainerProperties container = def.getContainerProperties() != null
                ? def.getContainerProperties() : new BatchContainerProperties();
        List<String> command = overrides.getCommand() != null && !overrides.getCommand().isEmpty()
                ? overrides.getCommand()
                : container.getCommand();

        BatchJob job = new BatchJob();
        job.setJobId(jobId);
        job.setJobArn(arn(region, "job/" + jobId));
        job.setJobName(jobName);
        job.setJobQueue(queue.getJobQueueArn());
        job.setJobQueueName(queue.getJobQueueName());
        job.setJobDefinition(def.getJobDefinitionArn());
        job.setJobDefinitionName(def.getJobDefinitionName());
        job.setJobDefinitionRevision(def.getRevision());
        job.setStatus(BatchStatus.SUBMITTED.name());
        job.setCreatedAt(now());
        job.setParameters(parameters);
        job.setContainerOverrides(overrides);
        job.setResolvedCommand(resolveCommand(command, parameters));
        job.setResolvedEnvironment(resolveEnvironment(container.getEnvironment(), overrides.getEnvironment()));
        job.setResourceRequirements(resolveResourceRequirements(container, overrides));
        job.setRetryStrategy(treeOrDefault(request.path("retryStrategy"), def.getRetryStrategy(), BatchRetryStrategy.class));
        validateRetryStrategy(job.getRetryStrategy());
        job.setTimeout(treeOrDefault(request.path("timeout"), def.getTimeout(), BatchTimeout.class));
        validateTimeout(job.getTimeout());
        job.setTags(stringMap(request.path("tags")));
        validateTags(job.getTags());
        job.setRegion(region);
        job.setAccountId(regionResolver.getAccountId());
        job.setContainerImage(container.getImage());
        return job;
    }

    private void dispatchRun(BatchJob job) {
        if (shouldRunDocker()) {
            Thread.startVirtualThread(() -> runJob(job.getAccountId(), job.getJobId()));
        } else {
            runJob(job.getAccountId(), job.getJobId());
        }
    }

    private ObjectNode submitJobResponse(BatchJob job) {
        ObjectNode out = objectMapper.createObjectNode();
        out.put("jobArn", job.getJobArn());
        out.put("jobId", job.getJobId());
        out.put("jobName", job.getJobName());
        return out;
    }

    private Integer parseArraySize(JsonNode request) {
        JsonNode arrayProperties = request.path("arrayProperties");
        if (!arrayProperties.isObject() || !arrayProperties.hasNonNull("size")) {
            return null;
        }
        int size = JsonNodes.asInt(arrayProperties.path("size"), 0);
        if (size < MIN_ARRAY_SIZE || size > MAX_ARRAY_SIZE) {
            throw client("arrayProperties.size must be between " + MIN_ARRAY_SIZE + " and " + MAX_ARRAY_SIZE);
        }
        return size;
    }

    public synchronized ObjectNode describeJobs(JsonNode request) {
        List<String> ids = stringList(request.path("jobs"));
        if (ids.isEmpty()) {
            throw client("jobs is required");
        }
        if (ids.size() > DESCRIBE_JOBS_LIMIT) {
            throw client("Maximum number of jobs supported is  100 .");
        }
        ArrayNode list = objectMapper.createArrayNode();
        for (String id : ids) {
            getJob(id).ifPresent(job -> list.add(jobDetail(job)));
        }
        ObjectNode out = objectMapper.createObjectNode();
        out.set("jobs", list);
        return out;
    }

    public synchronized ObjectNode listJobs(JsonNode request) {
        String jobQueueRef = textOrNull(request, "jobQueue");
        String arrayJobId = textOrNull(request, "arrayJobId");
        String multiNodeJobId = textOrNull(request, "multiNodeJobId");
        int selectorCount = (jobQueueRef != null ? 1 : 0) + (arrayJobId != null ? 1 : 0)
                + (multiNodeJobId != null ? 1 : 0);
        if (selectorCount == 0) {
            throw client("Job queue name is required.");
        }
        if (arrayJobId != null && multiNodeJobId != null && jobQueueRef == null) {
            throw client("Array job id and multinode job id cannot both be set.");
        }
        if (selectorCount != 1) {
            throw client("Exactly one of jobQueue, arrayJobId, or multiNodeJobId is required");
        }
        if (arrayJobId != null) {
            return listArrayChildren(arrayJobId, request);
        }
        if (multiNodeJobId != null) {
            return listMultiNodeJobNodes(multiNodeJobId, request);
        }

        BatchJobQueue queue = resolveJobQueue(jobQueueRef);
        String status = textOrNull(request, "jobStatus");
        ListFilter filter = listFilter(request);
        String effectiveStatusFilter = filter == null && status == null ? BatchStatus.RUNNING.name() : status;
        int maxResults = listJobsMaxResults(request,
                filter == null ? DEFAULT_MAX_RESULTS : FILTERED_MAX_RESULTS);
        int offset = parseNextToken(textOrNull(request, "nextToken"));

        // A queue-level listing shows one entry per array job (the parent), matching AWS.
        List<BatchJob> jobs = jobsInRegion().stream()
                .filter(job -> queue.getJobQueueArn().equals(job.getJobQueue()))
                .filter(job -> job.getArrayIndex() == null)
                .filter(job -> (filter != null && !"SHARE_IDENTIFIER".equals(filter.name()))
                        || effectiveStatusFilter == null
                        || effectiveStatusFilter.equals(effectiveStatus(job)))
                .filter(job -> matchesListFilter(job, filter))
                .sorted(Comparator.comparingLong(BatchJob::getCreatedAt)
                        .reversed()
                        .thenComparing(BatchJob::getJobId))
                .toList();

        ArrayNode summaries = objectMapper.createArrayNode();
        int end = Math.min(jobs.size(), offset + maxResults);
        for (int i = offset; i < end; i++) {
            summaries.add(jobSummary(jobs.get(i)));
        }
        ObjectNode out = objectMapper.createObjectNode();
        out.set("jobSummaryList", summaries);
        if (end < jobs.size()) {
            out.put("nextToken", String.valueOf(end));
        }
        return out;
    }

    // Only jobStatus is honored here; AWS's filters parameter doesn't apply to array children.
    private ObjectNode listArrayChildren(String arrayJobId, JsonNode request) {
        String status = textOrNull(request, "jobStatus");
        int maxResults = listJobsMaxResults(request, FILTERED_MAX_RESULTS);
        int offset = parseNextToken(textOrNull(request, "nextToken"));

        List<BatchJob> children = jobsInRegion().stream()
                .filter(job -> arrayJobId.equals(job.getArrayJobId()))
                .filter(job -> status == null || status.equals(job.getStatus()))
                .sorted(Comparator.comparingInt(BatchJob::getArrayIndex))
                .toList();

        ArrayNode summaries = objectMapper.createArrayNode();
        int end = Math.min(children.size(), offset + maxResults);
        for (int i = offset; i < end; i++) {
            summaries.add(jobSummary(children.get(i)));
        }
        ObjectNode out = objectMapper.createObjectNode();
        out.set("jobSummaryList", summaries);
        if (end < children.size()) {
            out.put("nextToken", String.valueOf(end));
        }
        return out;
    }

    private ObjectNode listMultiNodeJobNodes(String jobId, JsonNode request) {
        int maxResults = listJobsMaxResults(request, DEFAULT_MAX_RESULTS);
        int offset = parseNextToken(textOrNull(request, "nextToken"));
        ArrayNode summaries = objectMapper.createArrayNode();
        ObjectNode out = objectMapper.createObjectNode();
        out.set("jobSummaryList", summaries);
        getJob(jobId).ifPresent(job -> {
            if (job.getNodeProperties() != null) {
                List<BatchNodeExecution> executions = job.getNodeExecutions();
                int end = (int) Math.min(executions.size(), (long) offset + maxResults);
                for (int index = offset; index < end; index++) {
                    summaries.add(nodeJobSummary(job, executions.get(index)));
                }
                if (end < executions.size()) {
                    out.put("nextToken", String.valueOf(end));
                }
            }
        });
        return out;
    }

    // Does not forward BatchParameters.ArrayProperties/NodeOverrides: always a plain single job.
    public void submitFromEventBridge(String jobQueueArn, String jobDefinition, String jobName,
                                      Map<String, String> parameters, JsonNode retryStrategy, String region) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("jobQueue", jobQueueArn);
        request.put("jobDefinition", jobDefinition);
        request.put("jobName", jobName);
        ObjectNode params = request.putObject("parameters");
        parameters.forEach(params::put);
        ObjectNode retry = eventBridgeRetryStrategy(retryStrategy);
        if (!retry.isEmpty()) {
            request.set("retryStrategy", retry);
        }
        RequestScopes.runAs(regionResolver.getAccountId(), region, () -> submitJob(request, region));
    }

    private ObjectNode eventBridgeRetryStrategy(JsonNode retryStrategy) {
        ObjectNode retry = objectMapper.createObjectNode();
        if (retryStrategy == null || !retryStrategy.isObject()) {
            return retry;
        }
        if (retryStrategy.has("Attempts")) {
            retry.set("attempts", retryStrategy.get("Attempts"));
        }
        return retry;
    }

    private void runJob(String accountId, String jobId) {
        try {
            BatchJob job = getJobForAccount(accountId, jobId).orElse(null);
            if (job == null) {
                return;
            }
            int maxAttempts = maxAttempts(job);
            for (int attemptNumber = 1; attemptNumber <= maxAttempts; attemptNumber++) {
                if (!transition(accountId, jobId, BatchStatus.PENDING, null, false)) {
                    return;
                }
                sleepQuietly();
                if (!transition(accountId, jobId, BatchStatus.RUNNABLE, null, false)) {
                    return;
                }
                sleepQuietly();
                if (!transition(accountId, jobId, BatchStatus.STARTING, null, false)) {
                    return;
                }
                sleepQuietly();
                if (!transition(accountId, jobId, BatchStatus.RUNNING, null, true)) {
                    return;
                }
                BatchJob attemptJob = getJobForAccount(accountId, jobId).orElse(null);
                if (attemptJob == null) {
                    return;
                }
                BatchRunResult result = shouldRunDocker()
                        ? dockerRunner.run(attemptJob, attemptNumber, subnetFor(attemptJob))
                        : immediateSuccess(attemptJob);
                if (finishAttempt(accountId, jobId, result, attemptNumber >= maxAttempts)) {
                    return;
                }
            }
        } catch (Exception e) {
            LOG.warnv("Batch job {0} failed while running: {1}", jobId, e.getMessage());
            failJob(accountId, jobId, e.getMessage());
        } finally {
            dockerRunner.clearStopRequest(jobId);
        }
    }

    /**
     * The subnet a job runs in: AWS Batch places it in a subnet of a compute environment of its queue, here the first
     * subnet of the first, in the queue's order, that names any. Null for a queue of unmanaged compute environments.
     * Read as the job's account, since jobs run outside the SubmitJob request.
     */
    private String subnetFor(BatchJob job) {
        return RequestScopes.callAs(job.getAccountId(), job.getRegion(), () -> {
            BatchJobQueue queue = resolveJobQueueOptional(job.getJobQueue()).orElse(null);
            if (queue == null || queue.getComputeEnvironmentOrder() == null) {
                return null;
            }
            return queue.getComputeEnvironmentOrder().stream()
                    .sorted(Comparator.comparingInt(BatchComputeEnvironmentOrder::getOrder))
                    .map(order -> resolveComputeEnvironmentOptional(order.getComputeEnvironment()))
                    .flatMap(Optional::stream)
                    .map(environment -> environment.getComputeResources().get("subnets"))
                    .filter(subnets -> subnets instanceof List<?> list && !list.isEmpty()
                            && list.getFirst() instanceof String)
                    .map(subnets -> (String) ((List<?>) subnets).getFirst())
                    .findFirst()
                    .orElse(null);
        });
    }

    private boolean shouldRunDocker() {
        return "docker".equalsIgnoreCase(config.services().batch().runnerMode());
    }

    private BatchRunResult immediateSuccess(BatchJob job) {
        long started = job.getStartedAt() != null ? job.getStartedAt() : now();
        sleepQuietly();
        return new BatchRunResult(0, null, job.getJobDefinitionName() + "/default/" + job.getJobId(),
                started, now(), false);
    }

    private synchronized boolean finishAttempt(String accountId, String jobId, BatchRunResult result, boolean finalAttempt) {
        BatchJob job = getJobForAccount(accountId, jobId).orElse(null);
        if (job == null) {
            return true;
        }
        boolean controlledTerminal = isTerminalStatus(job.getStatus());
        BatchAttemptContainer container = new BatchAttemptContainer();
        container.setExitCode(result.exitCode());
        container.setReason(result.reason());
        container.setLogStreamName(result.logStreamName());

        BatchAttempt attempt = new BatchAttempt();
        attempt.setStartedAt(result.startedAt());
        attempt.setStoppedAt(result.stoppedAt());
        attempt.setStatusReason(result.reason());
        attempt.setContainer(container);

        job.getAttempts().add(attempt);
        job.setContainer(container);
        if (controlledTerminal) {
            putJobForAccount(accountId, job);
            return true;
        }
        if (result.exitCode() == 0) {
            job.setStoppedAt(result.stoppedAt());
            job.setStatus(BatchStatus.SUCCEEDED.name());
            job.setStatusReason("Job completed successfully");
            putJobForAccount(accountId, job);
            return true;
        }
        if (result.timedOut() || finalAttempt) {
            job.setStoppedAt(result.stoppedAt());
            job.setStatus(BatchStatus.FAILED.name());
            job.setStatusReason(result.reason());
            putJobForAccount(accountId, job);
            return true;
        }
        job.setStatus(BatchStatus.RUNNABLE.name());
        job.setStatusReason("Attempt failed; retrying");
        putJobForAccount(accountId, job);
        return false;
    }

    private void runMultiNodeJob(String accountId, String jobId) {
        try {
            BatchJob job = getJobForAccount(accountId, jobId).orElse(null);
            if (job == null) {
                return;
            }
            int maxAttempts = maxAttempts(job);
            for (int attemptNumber = 1; attemptNumber <= maxAttempts; attemptNumber++) {
                if (!transition(accountId, jobId, BatchStatus.PENDING, null, false)) {
                    return;
                }
                sleepQuietly();
                if (!transition(accountId, jobId, BatchStatus.RUNNABLE, null, false)) {
                    return;
                }
                sleepQuietly();
                if (!transition(accountId, jobId, BatchStatus.STARTING, null, false)) {
                    return;
                }
                sleepQuietly();
                if (!transition(accountId, jobId, BatchStatus.RUNNING, null, true)) {
                    return;
                }
                BatchJob attemptJob = getJobForAccount(accountId, jobId).orElse(null);
                if (attemptJob == null) {
                    return;
                }
                List<BatchRunResult> nodeResults = runNodes(attemptJob, attemptNumber);
                if (finishMultiNodeAttempt(accountId, jobId, nodeResults, attemptNumber >= maxAttempts)) {
                    return;
                }
            }
        } catch (Exception e) {
            LOG.warnv("Batch multi-node job {0} failed while running: {1}", jobId, e.getMessage());
            failJob(accountId, jobId, e.getMessage());
        } finally {
            dockerRunner.clearStopRequest(jobId);
        }
    }

    // Nodes run concurrently to completion; not preempted on failure (no cancellation hook).
    private List<BatchRunResult> runNodes(BatchJob job, int attemptNumber) {
        List<BatchNodeExecution> executions = job.getNodeExecutions();
        if (!shouldRunDocker()) {
            long started = job.getStartedAt() != null ? job.getStartedAt() : now();
            List<BatchRunResult> results = new ArrayList<>(executions.size());
            for (int i = 0; i < executions.size(); i++) {
                sleepQuietly();
                results.add(new BatchRunResult(0, null,
                        job.getJobDefinitionName() + "/default/" + job.getJobId() + "/" + i, started, now(), false));
            }
            return results;
        }
        List<BatchRunResult> results = new ArrayList<>(executions.size());
        for (int i = 0; i < executions.size(); i++) {
            results.add(null);
        }
        List<Thread> threads = new ArrayList<>(executions.size());
        String subnetId = subnetFor(job);
        for (int i = 0; i < executions.size(); i++) {
            int nodeIndex = i;
            threads.add(Thread.startVirtualThread(() -> {
                BatchRunResult result = dockerRunner.run(job, attemptNumber, executions.get(nodeIndex), subnetId);
                synchronized (results) {
                    results.set(nodeIndex, result);
                }
            }));
        }
        for (Thread thread : threads) {
            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return results;
    }

    // The main node alone determines the attempt's outcome; a failing child never fails or retries the job.
    private synchronized boolean finishMultiNodeAttempt(String accountId, String jobId,
                                                         List<BatchRunResult> nodeResults, boolean finalAttempt) {
        BatchJob job = getJobForAccount(accountId, jobId).orElse(null);
        if (job == null) {
            return true;
        }
        boolean controlledTerminal = isTerminalStatus(job.getStatus());
        List<BatchNodeExecution> executions = job.getNodeExecutions();
        BatchRunResult mainResult = null;
        for (int i = 0; i < executions.size(); i++) {
            BatchRunResult result = nodeResults.get(i);
            BatchAttemptContainer container = new BatchAttemptContainer();
            container.setExitCode(result.exitCode());
            container.setReason(result.reason());
            container.setLogStreamName(result.logStreamName());
            executions.get(i).setContainer(container);
            if (executions.get(i).isMainNode()) {
                mainResult = result;
            }
        }
        if (mainResult == null) {
            throw new IllegalStateException("No main node among node executions for job " + jobId);
        }

        BatchAttempt attempt = new BatchAttempt();
        attempt.setStartedAt(mainResult.startedAt());
        attempt.setStoppedAt(mainResult.stoppedAt());
        attempt.setStatusReason(mainResult.reason());
        job.getAttempts().add(attempt);

        if (controlledTerminal) {
            putJobForAccount(accountId, job);
            return true;
        }

        if (mainResult.exitCode() == 0) {
            job.setStoppedAt(mainResult.stoppedAt());
            job.setStatus(BatchStatus.SUCCEEDED.name());
            job.setStatusReason("Job completed successfully");
            putJobForAccount(accountId, job);
            return true;
        }
        if (mainResult.timedOut() || finalAttempt) {
            job.setStoppedAt(mainResult.stoppedAt());
            job.setStatus(BatchStatus.FAILED.name());
            job.setStatusReason(mainResult.reason());
            putJobForAccount(accountId, job);
            return true;
        }
        job.setStatus(BatchStatus.RUNNABLE.name());
        job.setStatusReason("Attempt failed; retrying");
        putJobForAccount(accountId, job);
        return false;
    }

    private int maxAttempts(BatchJob job) {
        if (job.getRetryStrategy() == null || job.getRetryStrategy().getAttempts() == null) {
            return 1;
        }
        return job.getRetryStrategy().getAttempts();
    }

    private synchronized void failJob(String accountId, String jobId, String reason) {
        BatchJob job = getJobForAccount(accountId, jobId).orElse(null);
        if (job == null || isTerminalStatus(job.getStatus())) {
            return;
        }
        job.setStatus(BatchStatus.FAILED.name());
        job.setStatusReason(reason);
        job.setStoppedAt(now());
        putJobForAccount(accountId, job);
    }

    private synchronized boolean transition(String accountId, String jobId, BatchStatus status,
                                            String reason, boolean started) {
        BatchJob job = getJobForAccount(accountId, jobId).orElse(null);
        if (job == null || isTerminalStatus(job.getStatus())) {
            return false;
        }
        job.setStatus(status.name());
        if (reason != null) {
            job.setStatusReason(reason);
        }
        if (started && job.getStartedAt() == null) {
            job.setStartedAt(now());
        }
        putJobForAccount(accountId, job);
        return true;
    }

    private boolean isTerminalStatus(String status) {
        return TERMINAL_JOB_STATUSES.contains(status);
    }

    private void sleepQuietly() {
        try {
            Thread.sleep(10);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private BatchJobQueue resolveJobQueue(String ref) {
        return resolveJobQueueOptional(ref).orElseThrow(() -> client("Job queue not found: " + ref));
    }

    private Optional<BatchJobQueue> resolveJobQueueOptional(String ref) {
        if (ref == null || ref.isBlank()) {
            return Optional.empty();
        }
        Optional<BatchJobQueue> byArn = jobQueueStore.get(ref).filter(q -> inRequestRegion(q.getRegion()));
        if (byArn.isPresent()) {
            return byArn;
        }
        return jobQueuesInRegion().stream()
                .filter(q -> ref.equals(q.getJobQueueName()) || ref.equals(q.getJobQueueArn()))
                .findFirst();
    }

    private BatchComputeEnvironment resolveComputeEnvironment(String ref) {
        return resolveComputeEnvironmentOptional(ref)
                .orElseThrow(() -> client("Compute environment not found: " + ref));
    }

    private Optional<BatchComputeEnvironment> resolveComputeEnvironmentOptional(String ref) {
        if (ref == null || ref.isBlank()) {
            return Optional.empty();
        }
        Optional<BatchComputeEnvironment> byArn = computeEnvironmentStore.get(ref)
                .filter(env -> inRequestRegion(env.getRegion()));
        if (byArn.isPresent()) {
            return byArn;
        }
        return computeEnvironmentsInRegion().stream()
                .filter(env -> ref.equals(env.getComputeEnvironmentName()) || ref.equals(env.getComputeEnvironmentArn()))
                .findFirst();
    }

    private BatchJobDefinition resolveJobDefinition(String ref, boolean includeInactive) {
        return resolveJobDefinitionOptional(ref, includeInactive)
                .orElseThrow(() -> client("Job definition not found: " + ref));
    }

    private Optional<BatchJobDefinition> resolveJobDefinitionOptional(String ref, boolean includeInactive) {
        if (ref == null || ref.isBlank()) {
            return Optional.empty();
        }
        Optional<BatchJobDefinition> byArn = jobDefinitionStore.get(ref).filter(def -> inRequestRegion(def.getRegion()));
        if (byArn.isPresent() && (includeInactive || "ACTIVE".equals(byArn.get().getStatus()))) {
            return byArn;
        }
        String logical = ref;
        if (AwsArnUtils.looksLikeArn(ref)) {
            try {
                String resource = AwsArnUtils.parse(ref).resource();
                if (!regionResolver.inRequestRegion(ref)) {
                    return Optional.empty();
                }
                if (resource.startsWith("job-definition/")) {
                    logical = resource.substring("job-definition/".length());
                }
            } catch (IllegalArgumentException ignored) {
                return Optional.empty();
            }
        }
        String name = logical;
        Integer revision = null;
        int colon = logical.lastIndexOf(':');
        if (colon > 0) {
            name = logical.substring(0, colon);
            try {
                revision = Integer.parseInt(logical.substring(colon + 1));
            } catch (NumberFormatException e) {
                return Optional.empty();
            }
        }
        String finalName = name;
        Integer finalRevision = revision;
        return jobDefinitionsInRegion().stream()
                .filter(def -> finalName.equals(def.getJobDefinitionName()))
                .filter(def -> finalRevision == null || finalRevision == def.getRevision())
                .filter(def -> includeInactive || "ACTIVE".equals(def.getStatus()))
                .max(Comparator.comparingInt(BatchJobDefinition::getRevision));
    }

    private boolean matchesJobDefinition(BatchJobDefinition def, String ref) {
        if (ref == null || ref.isBlank()) {
            return false;
        }
        if (ref.equals(def.getJobDefinitionArn())) {
            return true;
        }
        String logical = ref;
        if (AwsArnUtils.looksLikeArn(ref)) {
            try {
                String resource = AwsArnUtils.parse(ref).resource();
                if (!regionResolver.inRequestRegion(ref) || !resource.startsWith("job-definition/")) {
                    return false;
                }
                logical = resource.substring("job-definition/".length());
            } catch (IllegalArgumentException ignored) {
                return false;
            }
        }
        int colon = logical.lastIndexOf(':');
        if (colon > 0) {
            String name = logical.substring(0, colon);
            try {
                int revision = Integer.parseInt(logical.substring(colon + 1));
                return name.equals(def.getJobDefinitionName()) && revision == def.getRevision();
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return logical.equals(def.getJobDefinitionName());
    }

    private int nextRevision(String name) {
        return jobDefinitionsInRegion().stream()
                .filter(def -> name.equals(def.getJobDefinitionName()))
                .mapToInt(BatchJobDefinition::getRevision)
                .max()
                .orElse(0) + 1;
    }

    private List<String> resolveCommand(List<String> command, Map<String, String> parameters) {
        if (command == null) {
            return List.of();
        }
        List<String> resolved = new ArrayList<>();
        for (String token : command) {
            if (token != null && token.startsWith("Ref::")) {
                resolved.add(parameters.getOrDefault(token.substring("Ref::".length()), token));
            } else {
                resolved.add(token);
            }
        }
        return resolved;
    }

    private List<BatchKeyValue> resolveEnvironment(List<BatchKeyValue> defaults, List<BatchKeyValue> overrides) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (defaults != null) {
            defaults.forEach(kv -> merged.put(kv.getName(), kv.getValue()));
        }
        if (overrides != null) {
            overrides.forEach(kv -> merged.put(kv.getName(), kv.getValue()));
        }
        return merged.entrySet().stream().map(e -> new BatchKeyValue(e.getKey(), e.getValue())).toList();
    }

    private List<BatchResourceRequirement> resolveResourceRequirements(BatchContainerProperties container,
                                                                       BatchContainerOverrides overrides) {
        if (overrides.getResourceRequirements() != null && !overrides.getResourceRequirements().isEmpty()) {
            return overrides.getResourceRequirements();
        }
        return container.getResourceRequirements();
    }

    private void validateJobDefinitionType(String type) {
        if (!SUPPORTED_JOB_DEFINITION_TYPES.contains(type)) {
            throw client("Only container and multinode job definitions are supported");
        }
    }

    private void validateComputeEnvironmentType(String type) {
        if (!SUPPORTED_COMPUTE_ENVIRONMENT_TYPES.contains(type)) {
            throw client("type must be MANAGED or UNMANAGED");
        }
    }

    private void validateComputeEnvironmentState(String state) {
        if (!SUPPORTED_COMPUTE_ENVIRONMENT_STATES.contains(state)) {
            throw client("state must be ENABLED or DISABLED");
        }
    }

    private void validateDeregisterJobDefinitionRef(String ref) {
        String logical = ref;
        if (AwsArnUtils.looksLikeArn(ref)) {
            try {
                String resource = AwsArnUtils.parse(ref).resource();
                if (!resource.startsWith("job-definition/")) {
                    throw client("jobDefinition must be a job definition ARN or name:revision");
                }
                logical = resource.substring("job-definition/".length());
            } catch (IllegalArgumentException e) {
                throw client("jobDefinition must be a job definition ARN or name:revision");
            }
        }
        int colon = logical.lastIndexOf(':');
        if (colon <= 0 || colon == logical.length() - 1) {
            throw client("jobDefinition must include a revision");
        }
        try {
            Integer.parseInt(logical.substring(colon + 1));
        } catch (NumberFormatException e) {
            throw client("jobDefinition must include a numeric revision");
        }
    }

    private void validateJobName(String jobName) {
        if (!JOB_NAME_PATTERN.matcher(jobName).matches()) {
            throw client("jobName must be 1-128 characters and contain only letters, numbers, hyphens, and underscores");
        }
    }

    private void validateTags(Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) {
            return;
        }
        if (tags.size() > MAX_TAGS) {
            throw client("tags can contain at most 50 entries");
        }
        tags.forEach((key, value) -> {
            if (key == null || key.isBlank() || key.length() > 128) {
                throw client("tag keys must be 1-128 characters");
            }
            if (key.toLowerCase().startsWith("aws:")) {
                throw client("tag keys must not start with aws:");
            }
            if (value != null && value.length() > 256) {
                throw client("tag values must be at most 256 characters");
            }
        });
    }

    private void validateEnvironment(List<BatchKeyValue> env) {
        if (env == null) {
            return;
        }
        for (BatchKeyValue kv : env) {
            if (kv.getName() != null && kv.getName().startsWith("AWS_BATCH")) {
                throw client("Environment variables must not start with AWS_BATCH");
            }
        }
    }

    private void validateTimeout(BatchTimeout timeout) {
        if (timeout != null && timeout.getAttemptDurationSeconds() != null
                && timeout.getAttemptDurationSeconds() < 60) {
            throw client("timeout.attemptDurationSeconds must be at least 60");
        }
    }

    private void validateRetryStrategy(BatchRetryStrategy retryStrategy) {
        if (retryStrategy != null && retryStrategy.getAttempts() != null
                && (retryStrategy.getAttempts() < 1 || retryStrategy.getAttempts() > 10)) {
            throw client("retryStrategy.attempts must be between 1 and 10");
        }
    }

    private void validateNodeProperties(BatchNodeProperties nodeProperties) {
        if (nodeProperties == null) {
            throw client("nodeProperties is required for multinode job definitions");
        }
        Integer numNodes = nodeProperties.getNumNodes();
        Integer mainNode = nodeProperties.getMainNode();
        if (numNodes == null || numNodes < 1) {
            throw client("nodeProperties.numNodes must be at least 1");
        }
        if (mainNode == null || mainNode < 0 || mainNode >= numNodes) {
            throw client("nodeProperties.mainNode must be between 0 and numNodes - 1");
        }
        List<BatchNodeRangeProperty> ranges = nodeProperties.getNodeRangeProperties();
        if (ranges == null || ranges.isEmpty()) {
            throw client("nodeProperties.nodeRangeProperties is required");
        }
        boolean[] covered = new boolean[numNodes];
        for (BatchNodeRangeProperty range : ranges) {
            int[] bounds = parseTargetNodes(range.getTargetNodes(), numNodes);
            for (int i = bounds[0]; i <= bounds[1]; i++) {
                covered[i] = true;
            }
            if (range.getContainer() == null || range.getContainer().getImage() == null
                    || range.getContainer().getImage().isBlank()) {
                throw client("nodeRangeProperties targeting " + range.getTargetNodes()
                        + " must specify a container image");
            }
            validateEnvironment(range.getContainer().getEnvironment());
        }
        for (int i = 0; i < numNodes; i++) {
            if (!covered[i]) {
                throw client("nodeRangeProperties must cover every node index from 0 to numNodes - 1; "
                        + "node " + i + " is not covered");
            }
        }
    }

    // Parses a node range like "0:3", ":3" (start=0), "4:" (end=numNodes-1), or a bare index.
    private int[] parseTargetNodes(String targetNodes, int numNodes) {
        if (targetNodes == null || targetNodes.isBlank()) {
            throw client("targetNodes is required for each node range");
        }
        int colon = targetNodes.indexOf(':');
        int start;
        int end;
        try {
            if (colon < 0) {
                start = Integer.parseInt(targetNodes.trim());
                end = start;
            } else {
                String startText = targetNodes.substring(0, colon).trim();
                String endText = targetNodes.substring(colon + 1).trim();
                start = startText.isEmpty() ? 0 : Integer.parseInt(startText);
                end = endText.isEmpty() ? numNodes - 1 : Integer.parseInt(endText);
            }
        } catch (NumberFormatException e) {
            throw client("Invalid targetNodes range: " + targetNodes);
        }
        if (start < 0 || end < start || end > numNodes - 1) {
            throw client("targetNodes range out of bounds: " + targetNodes);
        }
        return new int[]{start, end};
    }

    // The last range in submission order that covers the index wins (AWS's "nested ranges override").
    private BatchContainerProperties resolveNodeRangeContainer(BatchNodeProperties nodeProperties,
                                                                int nodeIndex, int numNodes) {
        BatchContainerProperties resolved = null;
        for (BatchNodeRangeProperty range : nodeProperties.getNodeRangeProperties()) {
            int[] bounds = parseTargetNodes(range.getTargetNodes(), numNodes);
            if (nodeIndex >= bounds[0] && nodeIndex <= bounds[1]) {
                resolved = range.getContainer();
            }
        }
        return resolved;
    }

    private BatchContainerOverrides resolveNodeOverrideForIndex(BatchNodeOverrides overrides,
                                                                 int nodeIndex, int numNodes) {
        if (overrides == null || overrides.getNodePropertyOverrides() == null) {
            return null;
        }
        BatchContainerOverrides resolved = null;
        for (BatchNodePropertyOverride override : overrides.getNodePropertyOverrides()) {
            int[] bounds = parseTargetNodes(override.getTargetNodes(), numNodes);
            if (nodeIndex >= bounds[0] && nodeIndex <= bounds[1]) {
                resolved = override.getContainerOverrides();
            }
        }
        return resolved;
    }

    private int resolveEffectiveNumNodes(BatchNodeProperties defNodeProperties, BatchNodeOverrides overrides) {
        if (overrides == null || overrides.getNumNodes() == null) {
            return defNodeProperties.getNumNodes();
        }
        int overrideNumNodes = overrides.getNumNodes();
        if (overrideNumNodes < 1) {
            throw client("nodeOverrides.numNodes must be at least 1");
        }
        if (defNodeProperties.getMainNode() >= overrideNumNodes) {
            throw client("nodeOverrides.numNodes must be greater than the job definition's mainNode index");
        }
        boolean hasOpenRange = defNodeProperties.getNodeRangeProperties().stream()
                .anyMatch(range -> isOpenRangeStartingBefore(range.getTargetNodes(), overrideNumNodes));
        if (!hasOpenRange) {
            throw client("nodeOverrides.numNodes requires an open-ended node range "
                    + "(e.g. \"n:\") in the job definition");
        }
        return overrideNumNodes;
    }

    private boolean isOpenRangeStartingBefore(String targetNodes, int limit) {
        int colon = targetNodes == null ? -1 : targetNodes.indexOf(':');
        if (colon < 0 || !targetNodes.substring(colon + 1).trim().isEmpty()) {
            return false;
        }
        String startText = targetNodes.substring(0, colon).trim();
        try {
            int start = startText.isEmpty() ? 0 : Integer.parseInt(startText);
            return start < limit;
        } catch (NumberFormatException ignored) {
            return false; // malformed range: already registration-time validated, just not a match here
        }
    }

    private void rejectUnsupportedSubmitFields(JsonNode request) {
        if (request.hasNonNull("dependsOn")) {
            throw client("Job dependencies (dependsOn) are not supported");
        }
    }

    private ObjectNode jobSummary(BatchJob job) {
        ObjectNode summary = objectMapper.createObjectNode();
        summary.put("jobArn", job.getJobArn());
        summary.put("jobId", job.getJobId());
        summary.put("jobName", job.getJobName());
        summary.put("jobDefinition", job.getJobDefinition());
        summary.put("createdAt", job.getCreatedAt());
        if (job.getArraySize() != null) {
            ArrayRollup rollup = arrayRollup(job.getJobId());
            summary.put("status", rollup.status());
            if (job.getStatusReason() != null) {
                summary.put("statusReason", job.getStatusReason());
            }
            if (rollup.startedAt() != null) {
                summary.put("startedAt", rollup.startedAt());
            }
            if (rollup.stoppedAt() != null) {
                summary.put("stoppedAt", rollup.stoppedAt());
            }
            ObjectNode arrayProperties = summary.putObject("arrayProperties");
            arrayProperties.put("size", job.getArraySize());
            ObjectNode summaryNode = arrayProperties.putObject("statusSummary");
            rollup.statusSummary().forEach(summaryNode::put);
        } else {
            summary.put("status", job.getStatus());
            if (job.getStartedAt() != null) {
                summary.put("startedAt", job.getStartedAt());
            }
            if (job.getStoppedAt() != null) {
                summary.put("stoppedAt", job.getStoppedAt());
            }
            if (job.getStatusReason() != null) {
                summary.put("statusReason", job.getStatusReason());
            }
            if (job.getArrayJobId() != null) {
                summary.putObject("arrayProperties").put("index", job.getArrayIndex());
            }
        }
        if (job.getContainer() != null) {
            ObjectNode container = objectMapper.createObjectNode();
            if (job.getContainer().getExitCode() != null) {
                container.put("exitCode", job.getContainer().getExitCode());
            }
            if (job.getContainer().getReason() != null) {
                container.put("reason", job.getContainer().getReason());
            }
            if (!container.isEmpty()) {
                summary.set("container", container);
            }
        }
        return summary;
    }

    private ObjectNode nodeJobSummary(BatchJob job, BatchNodeExecution execution) {
        ObjectNode summary = objectMapper.createObjectNode();
        summary.put("jobArn", job.getJobArn());
        summary.put("jobId", job.getJobId());
        summary.put("jobName", job.getJobName());
        summary.put("jobDefinition", job.getJobDefinition());
        summary.put("status", job.getStatus());
        summary.put("createdAt", job.getCreatedAt());
        if (job.getStartedAt() != null) {
            summary.put("startedAt", job.getStartedAt());
        }
        if (job.getStoppedAt() != null) {
            summary.put("stoppedAt", job.getStoppedAt());
        }
        if (job.getStatusReason() != null) {
            summary.put("statusReason", job.getStatusReason());
        }
        ObjectNode nodeProperties = summary.putObject("nodeProperties");
        nodeProperties.put("nodeIndex", execution.getNodeIndex());
        nodeProperties.put("isMainNode", execution.isMainNode());
        nodeProperties.put("numNodes", job.getNodeProperties().getNumNodes());
        if (execution.getContainer() != null) {
            ObjectNode container = objectMapper.createObjectNode();
            if (execution.getContainer().getExitCode() != null) {
                container.put("exitCode", execution.getContainer().getExitCode());
            }
            if (execution.getContainer().getReason() != null) {
                container.put("reason", execution.getContainer().getReason());
            }
            if (!container.isEmpty()) {
                summary.set("container", container);
            }
        }
        return summary;
    }

    /** {@code status} is the current status; {@code statusSummary} always reflects live children. */
    private record ArrayRollup(String status, Long startedAt, Long stoppedAt, Map<String, Integer> statusSummary) {
    }

    private String effectiveStatus(BatchJob job) {
        return job.getArraySize() != null ? arrayRollup(job.getJobId()).status() : job.getStatus();
    }

    // Computed live from children on every read, rather than an incrementally updated counter, to avoid races.
    private ArrayRollup arrayRollup(String parentJobId) {
        List<BatchJob> children = jobsInRegion().stream()
                .filter(job -> parentJobId.equals(job.getArrayJobId()))
                .toList();
        Map<String, Integer> statusSummary = new LinkedHashMap<>();
        for (BatchJob child : children) {
            statusSummary.merge(child.getStatus(), 1, Integer::sum);
        }
        boolean allTerminal = !children.isEmpty()
                && children.stream().allMatch(child -> isTerminalStatus(child.getStatus()));
        boolean anyFailed = children.stream().anyMatch(c -> BatchStatus.FAILED.name().equals(c.getStatus()));
        boolean allSucceeded = !children.isEmpty()
                && children.stream().allMatch(c -> BatchStatus.SUCCEEDED.name().equals(c.getStatus()));
        String status;
        if (allTerminal && anyFailed) {
            status = BatchStatus.FAILED.name();
        } else if (allSucceeded) {
            status = BatchStatus.SUCCEEDED.name();
        } else if (children.stream().anyMatch(c -> !BatchStatus.SUBMITTED.name().equals(c.getStatus()))) {
            status = BatchStatus.PENDING.name();
        } else {
            status = BatchStatus.SUBMITTED.name();
        }
        Long startedAt = children.stream().map(BatchJob::getStartedAt).filter(Objects::nonNull)
                .min(Long::compare).orElse(null);
        Long stoppedAt = null;
        if (BatchStatus.SUCCEEDED.name().equals(status) || BatchStatus.FAILED.name().equals(status)) {
            stoppedAt = children.stream().map(BatchJob::getStoppedAt).filter(Objects::nonNull)
                    .max(Long::compare).orElse(null);
        }
        return new ArrayRollup(status, startedAt, stoppedAt, statusSummary);
    }

    private ObjectNode computeEnvironmentDetail(BatchComputeEnvironment env) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("computeEnvironmentName", env.getComputeEnvironmentName());
        detail.put("computeEnvironmentArn", env.getComputeEnvironmentArn());
        detail.put("type", env.getType());
        detail.put("state", env.getState());
        detail.put("status", env.getStatus());
        detail.put("statusReason", env.getStatusReason());
        if (env.getComputeResources() != null && !env.getComputeResources().isEmpty()) {
            detail.set("computeResources", objectMapper.valueToTree(env.getComputeResources()));
        }
        if (env.getServiceRole() != null) {
            detail.put("serviceRole", env.getServiceRole());
        }
        if (env.getTags() != null && !env.getTags().isEmpty()) {
            detail.set("tags", objectMapper.valueToTree(env.getTags()));
        }
        return detail;
    }

    private ObjectNode jobQueueDetail(BatchJobQueue queue) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("jobQueueName", queue.getJobQueueName());
        detail.put("jobQueueArn", queue.getJobQueueArn());
        detail.put("state", queue.getState());
        detail.put("status", queue.getStatus());
        detail.put("statusReason", queue.getStatusReason());
        detail.put("priority", queue.getPriority());
        if (queue.getJobQueueType() != null) {
            detail.put("jobQueueType", queue.getJobQueueType());
        }
        detail.set("computeEnvironmentOrder", objectMapper.valueToTree(queue.getComputeEnvironmentOrder()));
        if (queue.getSchedulingPolicyArn() != null) {
            detail.put("schedulingPolicyArn", queue.getSchedulingPolicyArn());
        }
        if (queue.getTags() != null && !queue.getTags().isEmpty()) {
            detail.set("tags", objectMapper.valueToTree(queue.getTags()));
        }
        return detail;
    }

    private ObjectNode jobDefinitionDetail(BatchJobDefinition def) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("jobDefinitionName", def.getJobDefinitionName());
        detail.put("jobDefinitionArn", def.getJobDefinitionArn());
        detail.put("revision", def.getRevision());
        detail.put("status", def.getStatus());
        detail.put("type", def.getType());
        if (def.getContainerProperties() != null) {
            detail.set("containerProperties", objectMapper.valueToTree(def.getContainerProperties()));
        }
        if (def.getNodeProperties() != null) {
            detail.set("nodeProperties", objectMapper.valueToTree(def.getNodeProperties()));
        }
        if (def.getParameters() != null && !def.getParameters().isEmpty()) {
            detail.set("parameters", objectMapper.valueToTree(def.getParameters()));
        }
        if (def.getPlatformCapabilities() != null && !def.getPlatformCapabilities().isEmpty()) {
            detail.set("platformCapabilities", objectMapper.valueToTree(def.getPlatformCapabilities()));
        }
        if (def.getRetryStrategy() != null) {
            detail.set("retryStrategy", objectMapper.valueToTree(def.getRetryStrategy()));
        }
        if (def.getTimeout() != null) {
            detail.set("timeout", objectMapper.valueToTree(def.getTimeout()));
        }
        if (def.getTags() != null && !def.getTags().isEmpty()) {
            detail.set("tags", objectMapper.valueToTree(def.getTags()));
        }
        return detail;
    }

    private ObjectNode jobDetail(BatchJob job) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("jobArn", job.getJobArn());
        detail.put("jobId", job.getJobId());
        detail.put("jobName", job.getJobName());
        detail.put("jobQueue", job.getJobQueue());
        detail.put("jobDefinition", job.getJobDefinition());
        detail.put("createdAt", job.getCreatedAt());

        if (job.getArraySize() != null) {
            ArrayRollup rollup = arrayRollup(job.getJobId());
            detail.put("status", rollup.status());
            if (job.getStatusReason() != null) {
                detail.put("statusReason", job.getStatusReason());
            }
            if (rollup.startedAt() != null) {
                detail.put("startedAt", rollup.startedAt());
            }
            if (rollup.stoppedAt() != null) {
                detail.put("stoppedAt", rollup.stoppedAt());
            }
            ObjectNode arrayProperties = detail.putObject("arrayProperties");
            arrayProperties.put("size", job.getArraySize());
            ObjectNode summaryNode = arrayProperties.putObject("statusSummary");
            rollup.statusSummary().forEach(summaryNode::put);
            arrayProperties.put("statusSummaryLastUpdatedAt", now());
        } else {
            detail.put("status", job.getStatus());
            if (job.getStatusReason() != null) {
                detail.put("statusReason", job.getStatusReason());
            }
            if (job.getStartedAt() != null) {
                detail.put("startedAt", job.getStartedAt());
            }
            if (job.getStoppedAt() != null) {
                detail.put("stoppedAt", job.getStoppedAt());
            }
            if (job.getArrayJobId() != null) {
                detail.putObject("arrayProperties").put("index", job.getArrayIndex());
            }
        }
        if (job.getNodeProperties() != null) {
            detail.set("nodeProperties", objectMapper.valueToTree(job.getNodeProperties()));
        }

        detail.set("parameters", objectMapper.valueToTree(job.getParameters()));
        detail.set("attempts", objectMapper.valueToTree(job.getAttempts()));
        if (job.getRetryStrategy() != null) {
            detail.set("retryStrategy", objectMapper.valueToTree(job.getRetryStrategy()));
        }
        if (job.getTimeout() != null) {
            detail.set("timeout", objectMapper.valueToTree(job.getTimeout()));
        }
        if (job.getTags() != null && !job.getTags().isEmpty()) {
            detail.set("tags", objectMapper.valueToTree(job.getTags()));
        }

        // MNP and array-parent jobs have no single container of their own.
        if (job.getNodeProperties() == null && job.getArraySize() == null) {
            ObjectNode container = detail.putObject("container");
            if (job.getContainerImage() != null) {
                container.put("image", job.getContainerImage());
            }
            container.set("command", objectMapper.valueToTree(job.getResolvedCommand()));
            container.set("environment", objectMapper.valueToTree(job.getResolvedEnvironment()));
            if (job.getContainer() != null) {
                if (job.getContainer().getExitCode() != null) {
                    container.put("exitCode", job.getContainer().getExitCode());
                }
                if (job.getContainer().getReason() != null) {
                    container.put("reason", job.getContainer().getReason());
                }
                if (job.getContainer().getLogStreamName() != null) {
                    container.put("logStreamName", job.getContainer().getLogStreamName());
                }
            }
        }
        return detail;
    }

    private List<BatchComputeEnvironmentOrder> computeEnvironmentOrder(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<BatchComputeEnvironmentOrder> orders = new ArrayList<>();
        for (JsonNode item : node) {
            BatchComputeEnvironmentOrder order = new BatchComputeEnvironmentOrder();
            order.setOrder(JsonNodes.asInt(item.path("order"), 0));
            order.setComputeEnvironment(JsonNodes.asText(item.path("computeEnvironment"), null));
            orders.add(order);
        }
        return orders;
    }

    private int parseNextToken(String token) {
        if (token == null || token.isBlank()) {
            return 0;
        }
        try {
            int value = Integer.parseInt(token);
            if (value < 0) {
                throw client("Invalid nextToken");
            }
            return value;
        } catch (NumberFormatException e) {
            throw client("Invalid nextToken");
        }
    }

    private ListFilter listFilter(JsonNode request) {
        JsonNode filters = request.path("filters");
        if (!filters.isArray() || filters.isEmpty()) {
            return null;
        }
        if (filters.size() > 1) {
            throw client("Only one filter can be used at a time");
        }
        JsonNode filter = filters.get(0);
        String name = textOrNull(filter, "name");
        if (name == null || !SUPPORTED_LIST_FILTERS.contains(name)) {
            throw client("Unsupported ListJobs filter: " + name);
        }
        return new ListFilter(name, stringList(filter.path("values")));
    }

    private boolean matchesListFilter(BatchJob job, ListFilter filter) {
        if (filter == null || filter.values().isEmpty()) {
            return true;
        }
        return switch (filter.name()) {
            case "JOB_NAME" -> filter.values().stream().anyMatch(value -> matchesJobNameFilter(job, value));
            case "JOB_DEFINITION" -> filter.values().stream().anyMatch(value -> matchesJobDefinitionFilter(job, value));
            case "BEFORE_CREATED_AT" -> filter.values().stream()
                    .anyMatch(value -> job.getCreatedAt() < parseLong(value, "Invalid BEFORE_CREATED_AT filter value"));
            case "AFTER_CREATED_AT" -> filter.values().stream()
                    .anyMatch(value -> job.getCreatedAt() > parseLong(value, "Invalid AFTER_CREATED_AT filter value"));
            case "SHARE_IDENTIFIER" -> false;
            default -> true;
        };
    }

    private boolean matchesJobNameFilter(BatchJob job, String value) {
        if (job.getJobName() == null || value == null) {
            return false;
        }
        String expected = value.endsWith("*") ? value.substring(0, value.length() - 1) : value;
        if (value.endsWith("*")) {
            return job.getJobName().regionMatches(true, 0, expected, 0, expected.length());
        }
        return job.getJobName().equalsIgnoreCase(expected);
    }

    private boolean matchesJobDefinitionFilter(BatchJob job, String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        if (AwsArnUtils.looksLikeArn(value)) {
            return value.equals(job.getJobDefinition());
        }
        if (value.endsWith("*")) {
            return job.getJobDefinitionName() != null
                    && job.getJobDefinitionName().startsWith(value.substring(0, value.length() - 1));
        }
        int colon = value.lastIndexOf(':');
        if (colon > 0) {
            String name = value.substring(0, colon);
            try {
                int revision = Integer.parseInt(value.substring(colon + 1));
                return name.equals(job.getJobDefinitionName()) && revision == job.getJobDefinitionRevision();
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return value.equals(job.getJobDefinitionName());
    }

    private long parseLong(String value, String message) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw client(message);
        }
    }

    private int listJobsMaxResults(JsonNode request, int cap) {
        if (!request.hasNonNull("maxResults")) {
            return cap;
        }
        JsonNode value = request.path("maxResults");
        if (value.isNumber() && !JsonNodes.canConvertToInt(value)) {
            throw client("maxResults is out of range");
        }
        int maxResults = JsonNodes.asInt(value, 0);
        if (maxResults < 1) {
            throw client("maxResults must be at least 1");
        }
        return Math.min(cap, maxResults);
    }

    private int describeMaxResults(JsonNode request) {
        JsonNode value = request.path("maxResults");
        if (request.hasNonNull("maxResults") && (!value.isIntegralNumber() || !value.canConvertToInt())) {
            throw client("maxResults must be an integer between 1 and 100");
        }
        return Pagination.validatePageSize(request.hasNonNull("maxResults") ? value.intValue() : null,
                DESCRIBE_JOBS_LIMIT, DESCRIBE_JOBS_LIMIT, "ClientException",
                "maxResults must be between 1 and 100");
    }

    private static int maxResults(Integer requested, Supplier<AwsException> outOfRange) {
        if (requested == null) {
            return DESCRIBE_JOBS_LIMIT;
        }
        if (requested < 1 || requested > DESCRIBE_JOBS_LIMIT) {
            throw outOfRange.get();
        }
        return requested;
    }

    /** The request's Region's job {@code jobId}: job ids are unique, but a job is visible only in its own Region. */
    private Optional<BatchJob> getJob(String jobId) {
        return jobStore.get(jobId).filter(job -> inRequestRegion(job.getRegion()));
    }

    /*
     * The four stores are shared by every Region, keyed by ARN or job id, and each record carries the Region it was
     * created in, records stored before this filter included, so a request sees only its own Region's records.
     */
    private List<BatchComputeEnvironment> computeEnvironmentsInRegion() {
        return computeEnvironmentStore.scan(k -> true).stream()
                .filter(env -> inRequestRegion(env.getRegion()))
                .toList();
    }

    private List<BatchJobQueue> jobQueuesInRegion() {
        return jobQueueStore.scan(k -> true).stream()
                .filter(queue -> inRequestRegion(queue.getRegion()))
                .toList();
    }

    private List<BatchJobDefinition> jobDefinitionsInRegion() {
        return jobDefinitionStore.scan(k -> true).stream()
                .filter(def -> inRequestRegion(def.getRegion()))
                .toList();
    }

    private List<BatchJob> jobsInRegion() {
        return jobStore.scan(k -> true).stream()
                .filter(job -> inRequestRegion(job.getRegion()))
                .toList();
    }

    private boolean inRequestRegion(String region) {
        return regionResolver.getRegion().equals(region != null ? region : regionResolver.getDefaultRegion());
    }

    @SuppressWarnings("unchecked")
    private Optional<BatchJob> getJobForAccount(String accountId, String jobId) {
        if (jobStore instanceof AccountAwareStorageBackend<?> aware) {
            return ((AccountAwareStorageBackend<BatchJob>) aware).getForAccount(accountId, jobId);
        }
        return jobStore.get(jobId);
    }

    private void putJob(BatchJob job) {
        jobStore.put(job.getJobId(), job);
    }

    @SuppressWarnings("unchecked")
    private void putJobForAccount(String accountId, BatchJob job) {
        if (jobStore instanceof AccountAwareStorageBackend<?> aware) {
            ((AccountAwareStorageBackend<BatchJob>) aware).putForAccount(accountId, job.getJobId(), job);
        } else {
            jobStore.put(job.getJobId(), job);
        }
    }

    private void putJobDefinition(BatchJobDefinition def) {
        jobDefinitionStore.put(def.getJobDefinitionArn(), def);
    }

    private String requiredText(JsonNode node, String field) {
        String value = textOrNull(node, field);
        if (value == null || value.isBlank()) {
            throw client(field + " is required");
        }
        return value;
    }

    private String text(JsonNode node, String field, String defaultValue) {
        String value = textOrNull(node, field);
        return value != null ? value : defaultValue;
    }

    private String textOrNull(JsonNode node, String field) {
        return node != null && node.hasNonNull(field) ? JsonNodes.asText(node.path(field)) : null;
    }

    private List<String> stringList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        node.forEach(v -> out.add(JsonNodes.asText(v)));
        return out;
    }

    private Map<String, String> stringMap(JsonNode node) {
        Map<String, String> out = new LinkedHashMap<>();
        if (node != null && node.isObject()) {
            node.properties().iterator().forEachRemaining(e -> out.put(e.getKey(), JsonNodes.asText(e.getValue())));
        }
        return out;
    }

    private Map<String, Object> map(JsonNode node) {
        if (node == null || !node.isObject()) {
            return new HashMap<>();
        }
        return objectMapper.convertValue(node, new TypeReference<Map<String, Object>>() {});
    }

    private <T> T tree(JsonNode node, Class<T> type) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        return objectMapper.convertValue(node, type);
    }

    private <T> T treeOrDefault(JsonNode node, T defaultValue, Class<T> type) {
        T value = tree(node, type);
        return value != null ? value : defaultValue;
    }

    private String arn(String region, String resource) {
        return AwsArnUtils.Arn.of("batch", region, regionResolver.getAccountId(), resource).toString();
    }

    private long now() {
        return System.currentTimeMillis();
    }

    private AwsException client(String message) {
        return new AwsException("ClientException", message, 400);
    }

    private AwsException clientEnvelope(String reason) {
        return client("Error executing request, Exception : " + reason + ", RequestId: " + UUID.randomUUID());
    }

    private record ListFilter(String name, List<String> values) {
    }
}
