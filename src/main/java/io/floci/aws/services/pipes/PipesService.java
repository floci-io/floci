package io.floci.aws.services.pipes;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.pipes.model.DesiredState;
import io.floci.aws.services.pipes.model.Pipe;
import io.floci.aws.services.pipes.model.PipeState;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageJson;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@ApplicationScoped
public class PipesService implements TagHandler, ResourceProvider {

    private static final Logger LOG = Logger.getLogger(PipesService.class);

    private static final int MIN_PARALLELIZATION_FACTOR = 1;
    private static final int MAX_PARALLELIZATION_FACTOR = 10;
    private static final int MAX_RETRY_ATTEMPTS = 10_000;
    private static final int MIN_RECORD_AGE_SECONDS = 60;
    private static final int MAX_RECORD_AGE_SECONDS = 604_800;
    private static final int MIN_REDSHIFT_SQLS = 1;
    private static final int MAX_REDSHIFT_SQLS = 40;
    private static final int MAX_REDSHIFT_SQL_LENGTH = 100_000;
    // ListPipes models Limit as 1-100 and NextToken as 1-2048 characters.
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_TOKEN_LENGTH = 2048;
    // AWS's answer for a token reused with other filters (the AWS emulator evaluation suite's
    // check_list_pipes_next_token_with_changed_arguments_rejected); a signed marker cannot tell that
    // token from one it never issued, so every token it does not recognise gets the same answer.
    private static final String INVALID_TOKEN = "Parameter NextToken is not valid. Reason: Token invalid.";

    // CreatePipe refuses a target parameter that starts with $. and does not match this.
    private static final Pattern TARGET_PARAMETER_PATH = Pattern.compile("\\$(?:\\.[\\w/-]+|\\[(?:\\d+|\\*)])+");

    private final StorageBackend<String, Pipe> storage;
    private final RegionResolver regionResolver;
    private final SignedMarkers listMarkers = new SignedMarkers(MAX_TOKEN_LENGTH);
    private final PipesPoller poller;

    @Inject
    public PipesService(StorageFactory storageFactory, RegionResolver regionResolver, PipesPoller poller) {
        this.storage = storageFactory.create("pipes", "pipes.json",
                new TypeReference<Map<String, Pipe>>() {});
        this.regionResolver = regionResolver;
        this.poller = poller;
    }

    public void startPersistedPollers() {
        List<Pipe> allPipes = storage instanceof AccountAwareStorageBackend<Pipe> aware
                ? aware.scanAllAccounts()
                : storage.scan(key -> true);
        List<Pipe> runningPipes = allPipes.stream()
                .filter(pipe -> pipe.getCurrentState() == PipeState.RUNNING)
                .toList();
        for (Pipe pipe : runningPipes) {
            poller.startPolling(pipe);
        }
        if (!runningPipes.isEmpty()) {
            LOG.infov("Resumed polling for {0} pipe(s)", runningPipes.size());
        }
    }

    public Pipe createPipe(String name, String source, String target, String roleArn,
                           String description, DesiredState desiredState, String enrichment,
                           JsonNode sourceParameters, JsonNode targetParameters,
                           JsonNode enrichmentParameters, Map<String, String> tags,
                           String region) {
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationException", "Name is required", 400);
        }
        if (source == null || source.isBlank()) {
            throw new AwsException("ValidationException", "Source is required", 400);
        }
        if (target == null || target.isBlank()) {
            throw new AwsException("ValidationException", "Target is required", 400);
        }
        if (roleArn == null || roleArn.isBlank()) {
            throw new AwsException("ValidationException", "RoleArn is required", 400);
        }

        validateSourceConfiguration(source, sourceParameters);
        validateTargetConfiguration(target, targetParameters);

        String key = region + "::" + name;
        if (storage.get(key).isPresent()) {
            throw new AwsException("ConflictException",
                    "Pipe " + name + " already exists.", 409);
        }

        String arn = regionResolver.buildArn("pipes", region, "pipe/" + name);
        Instant now = Instant.now();

        Pipe pipe = new Pipe();
        pipe.setName(name);
        pipe.setArn(arn);
        pipe.setSource(source);
        pipe.setTarget(target);
        pipe.setRoleArn(roleArn);
        pipe.setDescription(description);
        DesiredState effectiveDesiredState = desiredState != null ? desiredState : DesiredState.RUNNING;
        pipe.setDesiredState(effectiveDesiredState);
        pipe.setCurrentState(effectiveDesiredState == DesiredState.RUNNING ? PipeState.RUNNING : PipeState.STOPPED);
        pipe.setEnrichment(enrichment);
        pipe.setSourceParameters(sourceParameters);
        pipe.setTargetParameters(targetParameters);
        pipe.setEnrichmentParameters(enrichmentParameters);
        pipe.setTags(tags != null ? new HashMap<>(tags) : new HashMap<>());
        pipe.setCreationTime(now);
        pipe.setLastModifiedTime(now);
        pipe.setAccountId(regionResolver.getAccountId());

        storage.put(key, pipe);
        LOG.infov("Created pipe: {0}", name);

        if (pipe.getCurrentState() == PipeState.RUNNING) {
            poller.startPolling(pipe);
        }
        return pipe;
    }

    public Pipe describePipe(String name, String region) {
        String key = region + "::" + name;
        return storage.get(key)
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "Pipe " + name + " does not exist.", 404));
    }

    /**
     * The UpdatePipe API: a property given as null is left as the pipe holds it.
     */
    public Pipe updatePipe(String name, String target, String roleArn, String description,
                           DesiredState desiredState, String enrichment,
                           JsonNode sourceParameters, JsonNode targetParameters,
                           JsonNode enrichmentParameters, String region) {
        return writePipeConfiguration(name, target, roleArn, description, desiredState, enrichment,
                sourceParameters, targetParameters, enrichmentParameters, region, false);
    }

    /**
     * Puts the pipe back to a configuration held in full: a property given as null is cleared, so
     * the pipe ends up carrying exactly what is passed here and nothing the caller left out.
     *
     * <p>The configuration was accepted when the pipe was written, so it is not validated again:
     * a snapshot that predates a rule added since must still be restorable, or a CloudFormation
     * rollback would fail on the very pipe it is putting back.
     */
    public Pipe restorePipe(String name, String target, String roleArn, String description,
                            DesiredState desiredState, String enrichment,
                            JsonNode sourceParameters, JsonNode targetParameters,
                            JsonNode enrichmentParameters, String region) {
        return writePipeConfiguration(name, target, roleArn, description, desiredState, enrichment,
                sourceParameters, targetParameters, enrichmentParameters, region, true);
    }

    /**
     * Writes the pipe's configuration under the two meanings an unset property carries.
     *
     * <p>With {@code clearUnsetProperties} false, a null property leaves the pipe's value alone:
     * that is what UpdatePipe promises its callers. With it true, a null property clears the pipe's
     * value, which is what putting a pipe back to a configuration recorded in full needs; that
     * configuration was accepted when it was written, so only the update path validates.
     *
     * <p>Validation runs on the same retrieved pipe the write then mutates, so a pipe replaced
     * between two lookups cannot be validated as one pipe and updated as another.
     */
    private synchronized Pipe writePipeConfiguration(String name, String target, String roleArn, String description,
                                        DesiredState desiredState, String enrichment,
                                        JsonNode sourceParameters, JsonNode targetParameters,
                                        JsonNode enrichmentParameters, String region,
                                        boolean clearUnsetProperties) {
        String key = region + "::" + name;
        Pipe pipe = storage.get(key)
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "Pipe " + name + " does not exist.", 404));

        if (!clearUnsetProperties) {
            validateSourceConfiguration(pipe.getSource(),
                    sourceParameters != null ? sourceParameters : pipe.getSourceParameters());
            validateTargetConfiguration(target != null ? target : pipe.getTarget(),
                    targetParameters != null ? targetParameters : pipe.getTargetParameters());
        }

        writeChange(key, pipe, () -> {
            writeProperty(target, clearUnsetProperties, pipe::setTarget);
            writeProperty(roleArn, clearUnsetProperties, pipe::setRoleArn);
            writeProperty(description, clearUnsetProperties, pipe::setDescription);
            writeProperty(enrichment, clearUnsetProperties, pipe::setEnrichment);
            writeProperty(sourceParameters, clearUnsetProperties, pipe::setSourceParameters);
            writeProperty(targetParameters, clearUnsetProperties, pipe::setTargetParameters);
            writeProperty(enrichmentParameters, clearUnsetProperties, pipe::setEnrichmentParameters);
            // A pipe always has a desired state: createPipe defaults it to RUNNING and currentState is
            // read off it. A null therefore leaves both alone on either path, rather than clearing a
            // state the poller and currentState would then contradict.
            if (desiredState != null) {
                applyDesiredState(pipe, desiredState);
            }
            pipe.setLastModifiedTime(Instant.now());
        });
        if (desiredState == DesiredState.RUNNING) {
            poller.startPolling(pipe);
        } else if (desiredState != null) {
            poller.stopPolling(pipe);
        }
        LOG.infov("Updated pipe: {0}", name);
        return pipe;
    }

    private static void applyDesiredState(Pipe pipe, DesiredState desiredState) {
        pipe.setDesiredState(desiredState);
        pipe.setCurrentState(desiredState == DesiredState.RUNNING ? PipeState.RUNNING : PipeState.STOPPED);
        pipe.setLastModifiedTime(Instant.now());
    }

    /**
     * Applies {@code change} to the stored {@code pipe} and writes it. The backends hand out the stored
     * instance, so a write that throws would leave the change visible to every later read while the
     * journal never received it: the pipe is put back as it was before the failure propagates. Callers are
     * synchronized, so no other change lands between the snapshot and the rollback.
     */
    private void writeChange(String key, Pipe pipe, Runnable change) {
        Pipe before = StorageJson.copy(pipe);
        try {
            change.run();
            storage.put(key, pipe);
        } catch (RuntimeException e) {
            pipe.setTarget(before.getTarget());
            pipe.setRoleArn(before.getRoleArn());
            pipe.setDescription(before.getDescription());
            pipe.setEnrichment(before.getEnrichment());
            pipe.setSourceParameters(before.getSourceParameters());
            pipe.setTargetParameters(before.getTargetParameters());
            pipe.setEnrichmentParameters(before.getEnrichmentParameters());
            pipe.setDesiredState(before.getDesiredState());
            pipe.setCurrentState(before.getCurrentState());
            pipe.setTags(before.getTags());
            pipe.setLastModifiedTime(before.getLastModifiedTime());
            throw e;
        }
    }

    /** Applies one property under the unset meaning {@code clearUnsetProperties} selects. */
    private static <T> void writeProperty(T value, boolean clearUnsetProperties, Consumer<T> setter) {
        if (value != null || clearUnsetProperties) {
            setter.accept(value);
        }
    }

    public void deletePipe(String name, String region) {
        String key = region + "::" + name;
        Pipe pipe = storage.get(key)
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "Pipe " + name + " does not exist.", 404));
        poller.stopPolling(pipe);
        poller.forget(pipe);
        storage.delete(key);
        LOG.infov("Deleted pipe: {0}", name);
    }

    public List<Pipe> listPipes(String namePrefix, String sourcePrefix, String targetPrefix,
                                DesiredState desiredState, PipeState currentState, String region) {
        String regionPrefix = region + "::";
        return storage.scan(key -> key.startsWith(regionPrefix)).stream()
                .filter(pipe -> namePrefix == null || pipe.getName().startsWith(namePrefix))
                .filter(pipe -> sourcePrefix == null || pipe.getSource().startsWith(sourcePrefix))
                .filter(pipe -> targetPrefix == null || pipe.getTarget().startsWith(targetPrefix))
                .filter(pipe -> desiredState == null || pipe.getDesiredState() == desiredState)
                .filter(pipe -> currentState == null || pipe.getCurrentState() == currentState)
                .collect(Collectors.toList());
    }

    /**
     * One page of {@link #listPipes(String, String, String, DesiredState, PipeState, String)} in name order.
     * ListPipes models Limit as 1 to 100 and NextToken as 1 to 2,048 characters. A token is signed for the
     * account, the Region and the filters it was issued for, which it does not carry, so long filters
     * cannot push it past that length and a token this instance did not issue is refused.
     */
    public PaginatedResult<Pipe> listPipes(String namePrefix, String sourcePrefix, String targetPrefix,
                                           DesiredState desiredState, PipeState currentState,
                                           Integer limit, String nextToken, String region) {
        int pageSize = Pagination.checkPageSize(limit, MAX_PAGE_SIZE, MAX_PAGE_SIZE, "ValidationException");
        return Pagination.slice(listPipes(namePrefix, sourcePrefix, targetPrefix, desiredState, currentState, region),
                Pipe::getName, pageSize, nextToken, listMarkers,
                listScope(region, namePrefix, sourcePrefix, targetPrefix, desiredState, currentState),
                token -> new AwsException("ValidationException", INVALID_TOKEN, 400));
    }

    private String listScope(String region, String namePrefix, String sourcePrefix, String targetPrefix,
                             DesiredState desiredState, PipeState currentState) {
        String[] parts = {regionResolver.getAccountId(), region, namePrefix, sourcePrefix, targetPrefix,
                desiredState == null ? null : desiredState.name(),
                currentState == null ? null : currentState.name()};
        StringBuilder scope = new StringBuilder("pipes:ListPipes");
        for (String part : parts) {
            scope.append(':').append(part == null ? "-1:" : part.length() + ":" + part);
        }
        return scope.toString();
    }

    public synchronized Pipe startPipe(String name, String region) {
        String key = region + "::" + name;
        Pipe pipe = storage.get(key)
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "Pipe " + name + " does not exist.", 404));

        writeChange(key, pipe, () -> applyDesiredState(pipe, DesiredState.RUNNING));
        poller.startPolling(pipe);
        LOG.infov("Started pipe: {0}", name);
        return pipe;
    }

    public synchronized Pipe stopPipe(String name, String region) {
        String key = region + "::" + name;
        Pipe pipe = storage.get(key)
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "Pipe " + name + " does not exist.", 404));

        writeChange(key, pipe, () -> applyDesiredState(pipe, DesiredState.STOPPED));
        poller.stopPolling(pipe);
        LOG.infov("Stopped pipe: {0}", name);
        return pipe;
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (Pipe pipe : storage.scan(k -> true)) {
            String arn = pipe.getArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(
                    arn, "pipes:pipe", "pipes",
                    parsed.region(), parsed.accountId(),
                    pipe.getCreationTime() != null ? pipe.getCreationTime() : Instant.now(),
                    pipe.getTags() != null ? pipe.getTags() : Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("pipes:pipe", "pipes", true));
    }

    @Override
    public String serviceKey() {
        return "pipes";
    }

    /**
     * Gives the pipe a new map holding its tags and {@code tags}. Tag calls run one at a time, so two of them never
     * lose one's tags, and a lookup reads one whole set.
     */
    @Override
    public synchronized void tagResource(String region, String arn, Map<String, String> tags) {
        Pipe pipe = findByArn(arn, region);
        Map<String, String> merged = new HashMap<>(pipe.getTags() != null ? pipe.getTags() : Map.of());
        merged.putAll(tags);
        writeChange(region + "::" + pipe.getName(), pipe, () -> pipe.setTags(merged));
    }

    /** Gives the pipe a new map without {@code tagKeys}, one tag call at a time, as {@link #tagResource}. */
    @Override
    public synchronized void untagResource(String region, String arn, List<String> tagKeys) {
        Pipe pipe = findByArn(arn, region);
        Map<String, String> remaining = new HashMap<>(pipe.getTags() != null ? pipe.getTags() : Map.of());
        if (tagKeys != null) {
            tagKeys.forEach(remaining::remove);
        }
        writeChange(region + "::" + pipe.getName(), pipe,
                () -> pipe.setTags(pipe.getTags() != null ? remaining : null));
    }

    /**
     * The tags of the pipe whose ARN is {@code arn} in {@code account}, read in place under the key the handlers read,
     * its name in the ARN's Region, and matched on the whole ARN it records; none when there is no such pipe.
     */
    Map<String, String> pipeTagsInAccount(String account, String arn, String name) {
        return AccountAwareStorageBackend.readInAccount(storage, account, AwsArnUtils.parse(arn).region() + "::" + name)
                .filter(pipe -> arn.equals(pipe.getArn()))
                .map(Pipe::getTags).filter(Objects::nonNull).orElse(Map.of());
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        Pipe pipe = findByArn(arn, region);
        return pipe.getTags() != null ? pipe.getTags() : Map.of();
    }

    private Pipe findByArn(String arn, String region) {
        String regionPrefix = region + "::";
        return storage.scan(key -> key.startsWith(regionPrefix)).stream()
                .filter(pipe -> arn.equals(pipe.getArn()))
                .findFirst()
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "Resource " + arn + " does not exist.", 404));
    }

    private void validateTargetConfiguration(String target, JsonNode targetParameters) {
        if (AwsArnUtils.isArnFor(target, "sqs")) {
            validateSqsTarget(target, targetParameters);
        } else if (AwsArnUtils.isArnFor(target, "kinesis")) {
            validateKinesisTarget(target, targetParameters);
        } else if (PipesTargetInvoker.isRedshiftTarget(target)) {
            validateRedshiftTarget(targetParameters);
        }
    }

    /**
     * A Redshift target runs its {@code Sqls} as one BatchExecuteStatement, which the PipeTargetRedshiftDataParameters
     * reference makes required together with {@code Database}, with 1 to 40 statements of at most 100,000
     * characters each.
     */
    private void validateRedshiftTarget(JsonNode targetParameters) {
        JsonNode parameters = targetParameters == null
                ? MissingNode.getInstance() : targetParameters.path("RedshiftDataParameters");
        if (!parameters.path("Database").isString() || JsonNodes.asText(parameters.path("Database")).isBlank()) {
            throw new AwsException("ValidationException",
                    "TargetParameters.RedshiftDataParameters.Database is required for a Redshift target.", 400);
        }
        JsonNode sqls = parameters.path("Sqls");
        if (!sqls.isArray() || sqls.size() < MIN_REDSHIFT_SQLS || sqls.size() > MAX_REDSHIFT_SQLS) {
            throw new AwsException("ValidationException",
                    "TargetParameters.RedshiftDataParameters.Sqls must hold between " + MIN_REDSHIFT_SQLS
                            + " and " + MAX_REDSHIFT_SQLS + " statements for a Redshift target.", 400);
        }
        for (JsonNode sql : sqls) {
            if (!sql.isString() || JsonNodes.asText(sql).length() > MAX_REDSHIFT_SQL_LENGTH) {
                throw new AwsException("ValidationException",
                        "Each entry of TargetParameters.RedshiftDataParameters.Sqls must be a string of at most "
                                + MAX_REDSHIFT_SQL_LENGTH + " characters.", 400);
            }
        }
    }

    private void validateSqsTarget(String target, JsonNode targetParameters) {
        boolean fifo = AwsArnUtils.resourceIfArnFor(target, "sqs").orElse("").endsWith(".fifo");
        JsonNode sqsParameters = targetParameters == null
                ? MissingNode.getInstance() : targetParameters.path("SqsQueueParameters");
        if (sqsParameters.isMissingNode() || sqsParameters.isNull()) {
            if (fifo) {
                throw validationFields(List.of(new ValidationField(
                        "TargetParameters.SqsQueueParameters", "Missing required target parameter.")));
            }
            return;
        }
        String groupId = PipesTargetInvoker.text(sqsParameters, "MessageGroupId");
        String dedupId = PipesTargetInvoker.text(sqsParameters, "MessageDeduplicationId");
        List<ValidationField> errors = new ArrayList<>();
        if (groupId != null && isInvalidDynamicPath(groupId)) {
            errors.add(new ValidationField("MessageGroupId", invalidPathMessage(groupId)));
        }
        if (dedupId != null && isInvalidDynamicPath(dedupId)) {
            errors.add(new ValidationField("MessageDeduplicationId", invalidPathMessage(dedupId)));
        }
        if (dedupId != null && !fifo) {
            errors.add(new ValidationField("MessageDeduplicationId",
                    "Parameter only applies to FIFO (first-in-first-out) queues."));
        }
        if (fifo && groupId == null) {
            errors.add(new ValidationField("MessageGroupId",
                    "MessageGroupId is required for FIFO (first-in-first-out) queues."));
        }
        if (!errors.isEmpty()) {
            throw validationFields(errors);
        }
    }

    private void validateKinesisTarget(String target, JsonNode targetParameters) {
        JsonNode kinesisParameters = targetParameters == null
                ? MissingNode.getInstance() : targetParameters.path("KinesisStreamParameters");
        if (kinesisParameters.isObject()) {
            validatePartitionKeySchema(kinesisParameters.path("PartitionKey"));
        }
        List<ValidationField> errors = new ArrayList<>();
        String resource = AwsArnUtils.resourceIfArnFor(target, "kinesis").orElse("");
        boolean plainStream = resource.startsWith("stream/") && resource.length() > "stream/".length()
                && resource.indexOf('/', "stream/".length()) < 0;
        if (!plainStream) {
            errors.add(new ValidationField("Target", "Invalid pipe target ARN"));
        } else if (!AwsArnUtils.parse(target).accountId().equals(regionResolver.getAccountId())) {
            errors.add(new ValidationField("Target", "Creating cross-account pipe is not permitted."));
        }
        if (kinesisParameters.isMissingNode() || kinesisParameters.isNull()) {
            errors.add(new ValidationField(
                    "TargetParameters.KinesisStreamParameters", "Missing required target parameter."));
        } else {
            String partitionKey = PipesTargetInvoker.text(kinesisParameters, "PartitionKey");
            if (partitionKey != null && isInvalidDynamicPath(partitionKey)) {
                errors.add(new ValidationField("PartitionKey", invalidPathMessage(partitionKey)));
            }
        }
        if (!errors.isEmpty()) {
            throw validationFields(errors);
        }
    }

    private static void validatePartitionKeySchema(JsonNode partitionKey) {
        if (partitionKey.isMissingNode()) {
            throw new AwsException("ValidationException",
                    "[object has missing required properties ([\"PartitionKey\"])]", 400);
        }
        if (!partitionKey.isString()) {
            throw new AwsException("ValidationException", "[instance type (" + jsonTypeName(partitionKey)
                    + ") does not match any allowed primitive type (allowed: [\"string\"])]", 400);
        }
        String value = JsonNodes.asText(partitionKey);
        int length = value.codePointCount(0, value.length());
        if (length > PipesTargetInvoker.MAX_PARTITION_KEY_LENGTH) {
            throw new AwsException("ValidationException", "[string \"" + value + "\" is too long (length: "
                    + length + ", maximum allowed: " + PipesTargetInvoker.MAX_PARTITION_KEY_LENGTH + ")]", 400);
        }
    }

    private static String jsonTypeName(JsonNode node) {
        if (node.isNull()) {
            return "null";
        }
        if (node.isIntegralNumber()) {
            return "integer";
        }
        if (node.isNumber()) {
            return "number";
        }
        if (node.isBoolean()) {
            return "boolean";
        }
        if (node.isString()) {
            return "string";
        }
        return node.isObject() ? "object" : "array";
    }

    private static boolean isInvalidDynamicPath(String value) {
        return value.startsWith("$.") && !TARGET_PARAMETER_PATH.matcher(value).matches();
    }

    private static String invalidPathMessage(String value) {
        return "Invalid JSON path " + value + " provided in the service target parameters.";
    }

    private static AwsException validationFields(List<ValidationField> errors) {
        ArrayNode validationErrorFields = JsonNodeFactory.instance.arrayNode();
        List<Map<String, String>> fieldList = new ArrayList<>();
        for (ValidationField error : errors) {
            validationErrorFields.addObject().put("Name", error.name()).put("Message", error.message());
            Map<String, String> field = new LinkedHashMap<>();
            field.put("name", error.name());
            field.put("message", error.message());
            fieldList.add(field);
        }
        ObjectNode message = JsonNodeFactory.instance.objectNode();
        message.set("ValidationErrorFields", validationErrorFields);
        return new AwsException("ValidationException", message.toString(), 400, Map.of("fieldList", fieldList));
    }

    private record ValidationField(String name, String message) {}

    private void validateSourceConfiguration(String source, JsonNode sourceParameters) {
        if (source == null) {
            return;
        }
        if (source.startsWith("smk://")) {
            requireKafkaParameters(sourceParameters, "SelfManagedKafkaParameters");
        } else if (AwsArnUtils.isArnFor(source, "kafka")) {
            requireKafkaParameters(sourceParameters, "ManagedStreamingKafkaParameters");
        }
        validateParallelizationFactor(source, sourceParameters);
        validateStreamRetryPolicy(sourceParameters, "KinesisStreamParameters");
        validateStreamRetryPolicy(sourceParameters, "DynamoDBStreamParameters");
    }

    /**
     * Applies the AWS bounds on a stream source's retry policy, with the messages AWS returns: -1 to 10000
     * for {@code MaximumRetryAttempts}, and -1 or 60 to 604800 for {@code MaximumRecordAgeInSeconds}.
     */
    private static void validateStreamRetryPolicy(JsonNode sourceParameters, String parameterBlock) {
        if (sourceParameters == null) {
            return;
        }
        JsonNode block = sourceParameters.path(parameterBlock);
        requireWithin(block.path("MaximumRetryAttempts"), -1, MAX_RETRY_ATTEMPTS);
        JsonNode age = block.path("MaximumRecordAgeInSeconds");
        requireWithin(age, -1, MAX_RECORD_AGE_SECONDS);
        if (age.isIntegralNumber() && age.bigIntegerValue().compareTo(BigInteger.valueOf(-1)) > 0
                && age.bigIntegerValue().compareTo(BigInteger.valueOf(MIN_RECORD_AGE_SECONDS)) < 0) {
            throw validationFields(List.of(new ValidationField("MaximumRecordAgeInSeconds",
                    "MaximumRecordAgeInSeconds must be either -1 (forever) or between " + MIN_RECORD_AGE_SECONDS
                            + " and " + MAX_RECORD_AGE_SECONDS + " (inclusive)")));
        }
    }

    /**
     * Refuses a value that is not a JSON integer, or one outside {@code minimum..maximum}, in the words of AWS's
     * schema check; an integer too large for an int is compared whole, not truncated.
     */
    private static void requireWithin(JsonNode value, int minimum, int maximum) {
        if (value.isMissingNode() || value.isNull()) {
            return;
        }
        if (!value.isIntegralNumber()) {
            throw new AwsException("ValidationException", "[instance type (" + jsonTypeName(value)
                    + ") does not match any allowed primitive type (allowed: [\"integer\"])]", 400);
        }
        BigInteger found = value.bigIntegerValue();
        if (found.compareTo(BigInteger.valueOf(maximum)) > 0) {
            throw new AwsException("ValidationException", "[numeric instance is greater than the required maximum "
                    + "(maximum: " + maximum + ", found: " + found + ")]", 400);
        }
        if (found.compareTo(BigInteger.valueOf(minimum)) < 0) {
            throw new AwsException("ValidationException", "[numeric instance is lower than the required minimum "
                    + "(minimum: " + minimum + ", found: " + found + ")]", 400);
        }
    }

    private void requireKafkaParameters(JsonNode sourceParameters, String parameterBlock) {
        if (sourceParameters == null || sourceParameters.path(parameterBlock).isMissingNode()) {
            throw new AwsException("ValidationException",
                    "SourceParameters." + parameterBlock + " is required", 400);
        }
        String topicName = JsonNodes.asText(sourceParameters.path(parameterBlock).path("TopicName"), null);
        if (topicName == null || topicName.isBlank()) {
            throw new AwsException("ValidationException",
                    "SourceParameters." + parameterBlock + ".TopicName is required", 400);
        }
    }

    /**
     * Applies the AWS bounds on {@code ParallelizationFactor}. It is a member of the Kinesis and
     * DynamoDB Stream parameter blocks only, so a value carried by a block that does not describe
     * the pipe's source is rejected rather than silently kept.
     */
    private void validateParallelizationFactor(String source, JsonNode sourceParameters) {
        if (sourceParameters == null) {
            return;
        }
        validateParallelizationFactorBlock(sourceParameters, "KinesisStreamParameters",
                "Kinesis stream", AwsArnUtils.isArnFor(source, "kinesis"));
        validateParallelizationFactorBlock(sourceParameters, "DynamoDBStreamParameters",
                "DynamoDB Stream", AwsArnUtils.isArnFor(source, "dynamodb"));
    }

    private void validateParallelizationFactorBlock(JsonNode sourceParameters, String parameterBlock,
                                                    String sourceDescription, boolean sourceMatchesBlock) {
        JsonNode factor = sourceParameters.path(parameterBlock).path("ParallelizationFactor");
        if (factor.isMissingNode() || factor.isNull()) {
            return;
        }
        String property = "SourceParameters." + parameterBlock + ".ParallelizationFactor";
        if (!sourceMatchesBlock) {
            throw new AwsException("ValidationException",
                    property + " is only supported for " + sourceDescription + " sources", 400);
        }
        if (!factor.isNumber()) {
            throw new AwsException("ValidationException",
                    property + " must be a numeric value", 400);
        }
        if (!factor.isIntegralNumber()) {
            throw new AwsException("ValidationException",
                    property + " must be an integer", 400);
        }
        // canConvertToInt keeps a value wider than an int out of the bounds check: asLong would
        // hand back the low 64 bits of a BigInteger, so 2^64 + 5 would read as 5 and be accepted.
        if (!JsonNodes.canConvertToInt(factor)
                || JsonNodes.intValue(factor) < MIN_PARALLELIZATION_FACTOR
                || JsonNodes.intValue(factor) > MAX_PARALLELIZATION_FACTOR) {
            throw new AwsException("ValidationException",
                    property + " must be between " + MIN_PARALLELIZATION_FACTOR + " and "
                            + MAX_PARALLELIZATION_FACTOR + " (got " + JsonNodes.asText(factor) + ")", 400);
        }
    }
}
