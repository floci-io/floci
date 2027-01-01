package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.concurrent.WorkerResetFence;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dynamodb.model.BulkOperation;
import io.floci.aws.services.dynamodb.model.BulkOperationDescription;
import io.floci.aws.services.dynamodb.model.ConditionalCheckFailedException;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.zip.GZIPOutputStream;

/**
 * Bulk put items: StartBulkPutItems reads DynamoDB JSON records from S3 and writes each one to an
 * existing table as a PutItem would, with the record's own condition, then reports the records it
 * could not write to the output location. DescribeBulkOperation, ListBulkOperations and
 * CancelBulkOperation follow the operation.
 *
 * <p>Writes go through {@link DynamoDbService#bulkPutItem}, so stream records, Kinesis forwarding and
 * point-in-time history see them as AWS describes: every write produces a stream record, and a
 * record whose condition fails produces none.
 */
@ApplicationScoped
public class DynamoDbBulkOperationService implements Resettable {

    private static final Logger LOG = Logger.getLogger(DynamoDbBulkOperationService.class);

    static final String IN_PROGRESS = "IN_PROGRESS";
    static final String COMPLETED = "COMPLETED";
    static final String COMPLETED_WITH_ERRORS = "COMPLETED_WITH_ERRORS";
    static final String CANCELLING = "CANCELLING";
    static final String CANCELLED = "CANCELLED";
    static final String FAILED = "FAILED";

    // The orders of the botocore model's enums, which the validation messages list.
    private static final List<String> INPUT_FORMATS = List.of("DYNAMODB_JSON", "ION");
    private static final List<String> COMPRESSION_TYPES = List.of("GZIP", "ZSTD", "NONE");
    private static final List<String> SSE_ALGORITHMS = List.of("AES256", "KMS");
    private static final List<String> OUTPUT_TYPES = List.of("ERROR", "CONDITION_CHECK_FAILURE");
    private static final List<String> PERFORMANCE_TIERS = List.of("STANDARD", "ACCELERATED");
    private static final Set<String> RECORD_FIELDS =
            Set.of("Item", "ConditionExpression", "ExpressionAttributeNames", "ExpressionAttributeValues");

    private static final String S3_BUCKET_PATTERN = "^[a-z0-9A-Z]+[\\.\\-\\w]*[a-z0-9A-Z]+$";
    private static final String S3_BUCKET_OWNER_PATTERN = "[0-9]{12}";
    private static final String CLIENT_TOKEN_PATTERN = "^[^\\$]+$";
    private static final String NEXT_TOKEN_PATTERN = "([0-9a-f]{16})+";
    private static final int MIN_ARN_LENGTH = 37;
    private static final int MAX_ARN_LENGTH = 1024;
    private static final long MIN_WRITE_REQUEST_UNITS = 1024;
    private static final int DEFAULT_PAGE_SIZE = 10;
    private static final int MAX_PAGE_SIZE = 25;

    /** Concurrent operations per account and Region, counted per performance tier. */
    static final int MAX_ACTIVE_PER_TIER = 5;
    private static final Duration CLIENT_TOKEN_WINDOW = Duration.ofHours(8);
    private static final Duration LIST_WINDOW = Duration.ofDays(90);
    private static final int PERSIST_EVERY_RECORDS = 1000;

    private static final String IDEMPOTENT_MISMATCH = "DynamoDB rejected the request because you retried a request "
            + "with a different payload but with an idempotent token that was already used.";
    private static final String TOO_MANY_OPERATIONS = "Too many operations for a given subscriber.";
    private static final String CONDITION_FAILED = "The conditional request failed";
    private static final String INVALID_RECORD = "Invalid record: ";
    private static final String RESOURCE_ID_PREFIX = "bulk-operation/";

    private final DynamoDbService dynamoDbService;
    private final S3Service s3Service;
    private final DynamoDbS3InputReader s3Input;
    private final DynamoDbCallerAccess callerAccess;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final ObjectReader strictReader;
    private final AccountAwareStorageBackend<BulkOperation> store;
    private final Clock clock;
    // Held while a start checks the limits it then claims, and while a status change is stored.
    private final Object lock = new Object();
    private final Set<String> cancelRequested = ConcurrentHashMap.newKeySet();
    // A worker started before a reset stops before its next record and never stores its operation again; the reset
    // waits only for the record being written.
    private final WorkerResetFence resetFence = new WorkerResetFence(lock, "DynamoDB bulk operation",
            () -> new AwsException("ThrottlingException",
                    "Bulk operations are not accepted while the emulator is resetting.", 400));
    private volatile Executor workers = work -> Thread.ofVirtual().start(work);

    @Inject
    public DynamoDbBulkOperationService(DynamoDbService dynamoDbService, S3Service s3Service,
                                        DynamoDbCallerAccess callerAccess, RegionResolver regionResolver,
                                        ObjectMapper objectMapper, StorageFactory storageFactory) {
        this(dynamoDbService, s3Service, callerAccess, regionResolver, objectMapper,
                storageFactory.create("dynamodb", "dynamodb-bulk-operations.json",
                        new TypeReference<Map<String, BulkOperation>>() {}),
                Clock.systemUTC());
    }

    DynamoDbBulkOperationService(DynamoDbService dynamoDbService, S3Service s3Service,
                                 DynamoDbCallerAccess callerAccess, RegionResolver regionResolver,
                                 ObjectMapper objectMapper, AccountAwareStorageBackend<BulkOperation> store,
                                 Clock clock) {
        this.dynamoDbService = dynamoDbService;
        this.s3Service = s3Service;
        this.s3Input = new DynamoDbS3InputReader(s3Service);
        this.callerAccess = callerAccess;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.strictReader = objectMapper.reader()
                .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.store = store;
        this.clock = clock;
        failInterruptedOperations();
    }

    /** Package-private for tests: runs each operation's worker, so a test can hold one in progress. */
    void useWorkers(Executor workers) {
        this.workers = workers;
    }

    // --- StartBulkPutItems ---

    /**
     * Starts an operation. {@code recordValidator} checks each record as a PutItem request carrying the same
     * members is checked, and throws for one that PutItem would refuse.
     */
    public BulkOperationDescription start(JsonNode request, String region, Consumer<JsonNode> recordValidator) {
        validateStart(request);
        String accountId = regionResolver.getAccountId();
        String clientToken = JsonNodes.asText(request.path("ClientToken"), null);
        String tableName = DynamoDbTableNames.resolveWithRegion(
                JsonNodes.asText(request.path("TableName")), region).name();
        String tier = JsonNodes.asText(request.path("PerformanceTier"), "STANDARD");
        // A retry is compared as the first call resolved it: the table by name, however it was named, and the tier
        // with its default filled in.
        ObjectNode parameters = (ObjectNode) request.deepCopy();
        parameters.remove("ClientToken");
        parameters.put("TableName", tableName);
        parameters.put("PerformanceTier", tier);

        synchronized (lock) {
            int startedIn = resetFence.admit();
            Optional<BulkOperation> retried = clientToken == null ? Optional.empty() : findByClientToken(clientToken, region);
            if (retried.isPresent()) {
                if (!retried.get().getStartParameters().equals(parameters)) {
                    throw new AwsException("IdempotentParameterMismatchException", IDEMPOTENT_MISMATCH, 400);
                }
                return retried.get().getDescription();
            }

            TableDefinition table = dynamoDbService.describeTable(tableName, region);
            String tableStatus = table.getTableStatus();
            if (!"ACTIVE".equals(tableStatus) && !"UPDATING".equals(tableStatus)) {
                throw new AwsException("ResourceInUseException",
                        DynamoDbService.RESOURCE_IN_USE + "Table: " + table.getTableName()
                        + " is in " + tableStatus + " state", 400);
            }
            List<BulkOperation> active = activeOperations(region);
            if (active.stream().anyMatch(op -> op.getTableName().equals(table.getTableName()))) {
                throw new AwsException("ResourceInUseException",
                        DynamoDbService.RESOURCE_IN_USE + "Table: " + table.getTableName()
                        + " already has a bulk operation in progress", 400);
            }
            if (MAX_ACTIVE_PER_TIER <= active.stream()
                    .filter(op -> tier.equals(op.getDescription().getPerformanceTier())).count()) {
                throw new AwsException("LimitExceededException", TOO_MANY_OPERATIONS, 400);
            }

            Instant now = clock.instant();
            BulkOperationDescription desc = new BulkOperationDescription();
            desc.setBulkOperationArn(regionResolver.buildArn("dynamodb", region, accountId,
                    RESOURCE_ID_PREFIX + newOperationId(now)));
            desc.setBulkOperationStatus(IN_PROGRESS);
            desc.setTableDetails(List.of(new BulkOperationDescription.TableDetail(table.getTableName(), table.getTableId())));
            desc.setClientToken(clientToken);
            desc.setInputS3Configuration(request.get("InputS3Configuration"));
            desc.setOutputS3Configuration(request.get("OutputS3Configuration"));
            desc.setStartTime(DynamoDbTimestamps.epochSeconds(now));
            if (request.hasNonNull("MaxWriteRequestUnits")) {
                desc.setMaxWriteRequestUnits(request.get("MaxWriteRequestUnits").asLong());
            }
            desc.setPerformanceTier(tier);
            BulkOperation operation = new BulkOperation(desc, table.getTableName(), parameters);
            store.put(desc.getBulkOperationArn(), operation);

            // The worker gets its own copy, so the description in this response never changes under the handler.
            BulkOperation worker = objectMapper.convertValue(operation, BulkOperation.class);
            // Taken on the request's thread, which knows its caller; no worker outlives the emulator, so the caller is
            // held in the job alone and never stored.
            Job job = new Job(worker, region, accountId, table.getTableId(), table.getTableArn(), recordValidator,
                    startedIn, callerAccess.currentCaller());
            workers.execute(() -> RequestScopes.runAs(accountId, () -> resetFence.run(() -> run(job))));
            return desc;
        }
    }

    private void validateStart(JsonNode request) {
        List<String> violations = new ArrayList<>();
        String tableName = JsonNodes.asText(request.path("TableName"), null);
        if (tableName == null) {
            violations.add(SmithyValidationErrors.notNull("tableName"));
        } else {
            addIfPresent(violations, SmithyValidationErrors.lengthOutOfRange("tableName", tableName, 1, MAX_ARN_LENGTH));
        }
        String clientToken = JsonNodes.asText(request.path("ClientToken"), null);
        if (clientToken != null && !clientToken.matches(CLIENT_TOKEN_PATTERN)) {
            violations.add(SmithyValidationErrors.pattern("clientToken", clientToken, CLIENT_TOKEN_PATTERN));
        }

        JsonNode input = request.get("InputS3Configuration");
        if (input == null || input.isNull()) {
            violations.add(SmithyValidationErrors.notNull("inputS3Configuration"));
        } else {
            validateBucket(violations, input, "inputS3Configuration.");
            String format = JsonNodes.asText(input.path("InputFormat"), null);
            if (format == null) {
                violations.add(SmithyValidationErrors.notNull("inputS3Configuration.inputFormat"));
            } else if (!INPUT_FORMATS.contains(format)) {
                violations.add(SmithyValidationErrors.notInEnum(format, "inputS3Configuration.inputFormat", INPUT_FORMATS));
            }
            String compression = JsonNodes.asText(input.path("InputCompressionType"), null);
            if (compression != null && !COMPRESSION_TYPES.contains(compression)) {
                violations.add(SmithyValidationErrors.notInEnum(compression,
                        "inputS3Configuration.inputCompressionType", COMPRESSION_TYPES));
            }
        }

        JsonNode output = request.get("OutputS3Configuration");
        if (output == null || output.isNull()) {
            violations.add(SmithyValidationErrors.notNull("outputS3Configuration"));
        } else {
            validateBucket(violations, output, "outputS3Configuration.");
            String sse = JsonNodes.asText(output.path("S3SseAlgorithm"), null);
            if (sse != null && !SSE_ALGORITHMS.contains(sse)) {
                violations.add(SmithyValidationErrors.notInEnum(sse, "outputS3Configuration.s3SseAlgorithm", SSE_ALGORITHMS));
            }
            String kmsKeyId = JsonNodes.asText(output.path("S3SseKmsKeyId"), null);
            if (kmsKeyId != null) {
                addIfPresent(violations, SmithyValidationErrors.lengthOutOfRange(
                        "outputS3Configuration.s3SseKmsKeyId", kmsKeyId, 1, 2048));
            }
            JsonNode outputType = output.get("OutputType");
            if (outputType == null || outputType.isNull()) {
                violations.add(SmithyValidationErrors.notNull("outputS3Configuration.outputType"));
            } else {
                List<String> types = new ArrayList<>();
                outputType.forEach(type -> types.add(JsonNodes.asText(type)));
                if (!OUTPUT_TYPES.containsAll(types)) {
                    violations.add(SmithyValidationErrors.notAllInEnum(types, "outputS3Configuration.outputType", OUTPUT_TYPES));
                }
            }
        }

        JsonNode units = request.get("MaxWriteRequestUnits");
        if (units != null && !units.isNull() && units.asLong() < MIN_WRITE_REQUEST_UNITS) {
            violations.add(SmithyValidationErrors.valueTooSmall("maxWriteRequestUnits", units.asString(), MIN_WRITE_REQUEST_UNITS));
        }
        String tier = JsonNodes.asText(request.path("PerformanceTier"), null);
        if (tier != null && !PERFORMANCE_TIERS.contains(tier)) {
            violations.add(SmithyValidationErrors.notInEnum(tier, "performanceTier", PERFORMANCE_TIERS));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }

        // The documentation's rules beyond the model, checked once the request is well formed.
        if (JsonNodes.asText(output.path("S3Bucket"), null) == null) {
            throw new AwsException("ValidationException",
                    "OutputS3Configuration must specify S3Bucket and OutputType", 400);
        }
        if (output.path("OutputType").isEmpty()) {
            throw new AwsException("ValidationException",
                    "OutputS3Configuration.OutputType must include ERROR, CONDITION_CHECK_FAILURE or both", 400);
        }
        String sse = JsonNodes.asText(output.path("S3SseAlgorithm"), null);
        boolean hasKmsKey = output.hasNonNull("S3SseKmsKeyId");
        if ("KMS".equals(sse) && !hasKmsKey) {
            throw new AwsException("ValidationException",
                    "S3SseKmsKeyId is required when S3SseAlgorithm is KMS", 400);
        }
        if (!"KMS".equals(sse) && hasKmsKey) {
            throw new AwsException("ValidationException",
                    "S3SseKmsKeyId can be specified only when S3SseAlgorithm is KMS", 400);
        }
        // Floci reads the formats ImportTable reads; AWS also reads Ion and ZSTD.
        if ("ION".equals(JsonNodes.asText(input.path("InputFormat")))) {
            throw new AwsException("ValidationException",
                    "Unsupported InputFormat: ION. Floci reads DYNAMODB_JSON only", 400);
        }
        if ("ZSTD".equals(JsonNodes.asText(input.path("InputCompressionType"), "NONE"))) {
            throw new AwsException("ValidationException",
                    "Unsupported InputCompressionType: ZSTD. Floci accepts NONE or GZIP", 400);
        }
    }

    private static void validateBucket(List<String> violations, JsonNode config, String pathPrefix) {
        String bucket = JsonNodes.asText(config.path("S3Bucket"), null);
        if (bucket == null) {
            if (pathPrefix.startsWith("input")) {
                violations.add(SmithyValidationErrors.notNull(pathPrefix + "s3Bucket"));
            }
        } else {
            addIfPresent(violations, SmithyValidationErrors.lengthOutOfRange(pathPrefix + "s3Bucket", bucket, 0, 255));
            if (!bucket.matches(S3_BUCKET_PATTERN)) {
                violations.add(SmithyValidationErrors.pattern(pathPrefix + "s3Bucket", bucket, S3_BUCKET_PATTERN));
            }
        }
        String owner = JsonNodes.asText(config.path("S3BucketOwner"), null);
        if (owner != null && !owner.matches(S3_BUCKET_OWNER_PATTERN)) {
            violations.add(SmithyValidationErrors.pattern(pathPrefix + "s3BucketOwner", owner, S3_BUCKET_OWNER_PATTERN));
        }
        String prefix = JsonNodes.asText(config.path("S3KeyPrefix"), null);
        if (prefix != null) {
            addIfPresent(violations, SmithyValidationErrors.lengthOutOfRange(pathPrefix + "s3KeyPrefix", prefix, 0, 1024));
        }
    }

    private static void addIfPresent(List<String> violations, String violation) {
        if (violation != null) {
            violations.add(violation);
        }
    }

    private Optional<BulkOperation> findByClientToken(String clientToken, String region) {
        Instant oldest = clock.instant().minus(CLIENT_TOKEN_WINDOW);
        return operationsIn(region).stream()
                .filter(op -> clientToken.equals(op.getDescription().getClientToken()))
                .filter(op -> !DynamoDbTimestamps.instantOf(op.getDescription().getStartTime()).isBefore(oldest))
                .findFirst();
    }

    private List<BulkOperation> activeOperations(String region) {
        return operationsIn(region).stream()
                .filter(op -> isActive(op.getDescription().getBulkOperationStatus()))
                .toList();
    }

    private static boolean isActive(String status) {
        return IN_PROGRESS.equals(status) || CANCELLING.equals(status);
    }

    private List<BulkOperation> operationsIn(String region) {
        return store.scan(k -> true).stream()
                .filter(op -> region.equals(AwsArnUtils.parse(op.getDescription().getBulkOperationArn()).region()))
                .toList();
    }

    /** The documented form: the start millisecond in 14 digits, then 8 hex digits. */
    private static String newOperationId(Instant now) {
        return String.format("%014d-%08x", now.toEpochMilli(), ThreadLocalRandom.current().nextInt());
    }

    // --- DescribeBulkOperation, CancelBulkOperation, ListBulkOperations ---

    public BulkOperationDescription describe(JsonNode request, String region) {
        return find(requireArn(request), region).getDescription();
    }

    /**
     * Asks a running operation to stop. AWS documents only the CANCELLING answer; an operation that
     * already ended is answered with the status it ended in.
     */
    public BulkOperationDescription cancel(JsonNode request, String region) {
        String arn = requireArn(request);
        synchronized (lock) {
            BulkOperation operation = find(arn, region);
            BulkOperationDescription desc = operation.getDescription();
            if (IN_PROGRESS.equals(desc.getBulkOperationStatus())) {
                cancelRequested.add(arn);
                desc.setBulkOperationStatus(CANCELLING);
                store.put(arn, operation);
            }
            return desc;
        }
    }

    public record ListResult(List<BulkOperationDescription> operations, String nextToken) {}

    public ListResult list(JsonNode request, String region) {
        JsonNode maxResultsNode = request.get("MaxResults");
        int pageSize = DEFAULT_PAGE_SIZE;
        List<String> violations = new ArrayList<>();
        if (maxResultsNode != null && !maxResultsNode.isNull()) {
            pageSize = maxResultsNode.asInt();
            addIfPresent(violations, SmithyValidationErrors.outOfRange("maxResults", pageSize, 1, MAX_PAGE_SIZE));
        }
        String nextToken = JsonNodes.asText(request.path("NextToken"), null);
        if (nextToken != null) {
            addIfPresent(violations, SmithyValidationErrors.lengthOutOfRange("nextToken", nextToken, 1, 1024));
            if (!nextToken.matches(NEXT_TOKEN_PATTERN)) {
                violations.add(SmithyValidationErrors.pattern("nextToken", nextToken, NEXT_TOKEN_PATTERN));
            }
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }

        // An operation id starts with its start millisecond, so ids in reverse order are most recent first.
        String after = nextToken == null ? null : decodeToken(nextToken);
        Instant oldest = clock.instant().minus(LIST_WINDOW);
        List<BulkOperationDescription> listed = operationsIn(region).stream()
                .map(BulkOperation::getDescription)
                .filter(desc -> !DynamoDbTimestamps.instantOf(desc.getStartTime()).isBefore(oldest))
                .filter(desc -> after == null || operationId(desc).compareTo(after) < 0)
                .sorted(Comparator.comparing(DynamoDbBulkOperationService::operationId).reversed())
                .toList();
        if (listed.size() <= pageSize) {
            return new ListResult(listed, null);
        }
        List<BulkOperationDescription> page = listed.subList(0, pageSize);
        return new ListResult(page, encodeToken(operationId(page.get(pageSize - 1))));
    }

    private static String operationId(BulkOperationDescription desc) {
        String arn = desc.getBulkOperationArn();
        return arn.substring(arn.indexOf(RESOURCE_ID_PREFIX) + RESOURCE_ID_PREFIX.length());
    }

    /** The token pattern takes hex digits in groups of 16, so the id's hex is padded with zero bytes. */
    static String encodeToken(String operationId) {
        StringBuilder hex = new StringBuilder(HexFormat.of().formatHex(operationId.getBytes(StandardCharsets.UTF_8)));
        while (hex.length() % 16 != 0) {
            hex.append("00");
        }
        return hex.toString();
    }

    static String decodeToken(String token) {
        byte[] bytes = HexFormat.of().parseHex(token);
        int length = bytes.length;
        while (0 < length && bytes[length - 1] == 0) {
            length--;
        }
        return new String(bytes, 0, length, StandardCharsets.UTF_8);
    }

    private static String requireArn(JsonNode request) {
        String arn = JsonNodes.asText(request.path("BulkOperationArn"), null);
        if (arn == null) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull("bulkOperationArn"));
        }
        String violation = SmithyValidationErrors.lengthOutOfRange("bulkOperationArn", arn, MIN_ARN_LENGTH, MAX_ARN_LENGTH);
        if (violation != null) {
            throw SmithyValidationErrors.validationException(violation);
        }
        return arn;
    }

    private BulkOperation find(String arn, String region) {
        return store.get(arn)
                .filter(op -> region.equals(AwsArnUtils.parse(arn).region()))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Requested resource not found: BulkOperation: " + arn + " not found", 400));
    }

    // --- The worker ---

    /** Thrown when the target table disappears under a running operation. */
    private static final class TableGoneException extends RuntimeException {
        TableGoneException(String message) {
            super(message);
        }
    }

    /**
     * The records and per-object results the operation reports to S3 once it ends. Closed when the worker exits,
     * whether or not the reports were written, so their compressors release native memory then rather than at GC.
     */
    private static final class Report implements AutoCloseable {
        final ReportFile errors = new ReportFile();
        final ReportFile conditionCheckFailures = new ReportFile();
        final List<String> manifest = new ArrayList<>();

        @Override
        public void close() {
            try {
                errors.close();
            } finally {
                conditionCheckFailures.close();
            }
        }
    }

    /** One report's lines, gzipped as they are added, so a run holds only their compressed bytes. */
    private static final class ReportFile {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private GZIPOutputStream gzip;

        void add(String line) {
            try {
                if (gzip == null) {
                    gzip = new GZIPOutputStream(bytes);
                }
                gzip.write(line.getBytes(StandardCharsets.UTF_8));
                gzip.write('\n');
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        boolean isEmpty() {
            return gzip == null;
        }

        byte[] finish() {
            try {
                gzip.finish();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return bytes.toByteArray();
        }

        /** Ends the compressor; after {@link #finish()} this only releases it. */
        void close() {
            if (gzip == null) {
                return;
            }
            try {
                gzip.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /** What reading one object did: its manifest status, the records it read, and the bytes it consumed of its size. */
    private record ObjectResult(String status, long processed, long bytes, long size, String etag) {}

    /**
     * One operation's run: the worker's copy of it, what its records are checked and written against, and the caller
     * it reads and writes Amazon S3 as.
     */
    private record Job(BulkOperation operation, String region, String accountId, String tableId, String tableArn,
                       Consumer<JsonNode> recordValidator, int startedIn, DynamoDbCallerAccess.Caller caller) {
        String tableName() {
            return operation.getTableName();
        }
    }

    /** The partition of the Region the operation runs in, which its Amazon S3 ARNs name. */
    private String partition(Job job) {
        return regionResolver.partitionForRegion(job.region());
    }

    private boolean stale(Job job) {
        return !resetFence.isCurrent(job.startedIn());
    }

    private void run(Job job) {
        if (stale(job)) {
            return;
        }
        try (Report report = new Report()) {
            run(job, report);
        }
    }

    private void run(Job job, Report report) {
        BulkOperation operation = job.operation();
        String accountId = job.accountId();
        BulkOperationDescription desc = operation.getDescription();
        String arn = desc.getBulkOperationArn();
        JsonNode input = desc.getInputS3Configuration();
        String bucket = JsonNodes.asText(input.path("S3Bucket"));
        String prefix = JsonNodes.asText(input.path("S3KeyPrefix"), "");
        String bucketOwner = JsonNodes.asText(input.path("S3BucketOwner"), null);
        Set<String> outputTypes = outputTypes(desc);
        try {
            job.caller().requireAllowed(DynamoDbCallerAccess.INPUT,
                    S3ResourceArns.bucket(partition(job), bucket));
            List<S3Object> objects = s3Input.list(bucket, prefix, bucketOwner, accountId);
            if (objects.isEmpty()) {
                fail(desc, "ValidationException", "No objects found under s3://" + bucket + "/" + prefix);
            } else {
                desc.setTotalInputBytes(objects.stream().mapToLong(S3Object::getSize).sum());
                persist(job);
                readObjects(job, bucket, objects, outputTypes, report);
            }
        } catch (TableGoneException e) {
            fail(desc, "DynamoDBResourceNotFoundException", e.getMessage());
        } catch (DynamoDbCallerAccess.OperationFailure e) {
            LOG.infov("Bulk operation {0} failed: S3 may not make a request as its caller: {1}", arn, e.getMessage());
            fail(desc, e.getErrorCode(), e.getMessage());
        } catch (AwsException e) {
            Optional<DynamoDbS3InputReader.Failure> failure = DynamoDbS3InputReader.bucketFailure(e, bucket);
            if (failure.isPresent()) {
                fail(desc, failure.get().code(), failure.get().message());
            } else {
                LOG.errorv(e, "Bulk operation failed: {0}", arn);
                fail(desc, e.getErrorCode(), e.getMessage());
            }
        } catch (RuntimeException e) {
            LOG.errorv(e, "Bulk operation failed: {0}", arn);
            fail(desc, "InternalServerError", e.getMessage());
        }

        if (stale(job)) {
            LOG.infov("Bulk operation {0} abandoned by an emulator reset", arn);
            return;
        }
        writeOutput(job, report);
        // Decided, stored and the cancel flag cleared under the lock cancel takes, so a cancel accepted while the
        // reports were written ends the operation CANCELLED rather than being overwritten.
        synchronized (lock) {
            if (!FAILED.equals(desc.getBulkOperationStatus())) {
                if (cancelRequested.contains(arn)) {
                    desc.setBulkOperationStatus(CANCELLED);
                    desc.setFailureCode("RequestCancelled");
                    desc.setFailureMessage("The bulk operation was cancelled by request");
                } else {
                    desc.setBulkOperationStatus(0 < desc.getFailedItemCount() ? COMPLETED_WITH_ERRORS : COMPLETED);
                }
            }
            desc.setEndTime(DynamoDbTimestamps.epochSeconds(clock.instant()));
            cancelRequested.remove(arn);
            persist(job);
        }
        LOG.infov("Bulk operation {0} {1}: processed={2}, failed={3}", arn, desc.getBulkOperationStatus(),
                desc.getProcessedItemCount(), desc.getFailedItemCount());
    }

    private void readObjects(Job job, String bucket, List<S3Object> objects, Set<String> outputTypes, Report report) {
        BulkOperationDescription desc = job.operation().getDescription();
        String partition = regionResolver.partitionForRegion(job.region());
        boolean unreadBytes = false;
        for (S3Object object : objects) {
            if (stale(job)) {
                return;
            }
            boolean cancelled = cancelRequested.contains(desc.getBulkOperationArn());
            Optional<AwsException> lost = cancelled ? Optional.empty() : lostPermission(job);
            if (lost.isPresent()) {
                // Decided under the lock cancel takes, so a cancel accepted while the caller was checked again ends
                // the operation CANCELLED, as one accepted while the reports are written does.
                synchronized (lock) {
                    cancelled = cancelRequested.contains(desc.getBulkOperationArn());
                    if (!cancelled) {
                        fail(desc, lost.get().getErrorCode(), lost.get().getMessage());
                        return;
                    }
                }
            }
            String sourceArn = AwsArnUtils.Arn.global(partition, "s3", "", bucket + "/" + object.getKey()).toString();
            ObjectNode manifestLine = objectMapper.createObjectNode().put("inputSourceArn", sourceArn);
            ObjectResult result = cancelled
                    ? new ObjectResult("NOT_PROCESSED", 0, 0, object.getSize(), object.getETag())
                    : readObject(job, bucket, object, sourceArn, outputTypes, report);
            manifestLine.put("fileProcessingStatus", result.status());
            ArrayNode ranges = manifestLine.putArray("processedRanges");
            if (0 < result.processed()) {
                ranges.addArray().add(0).add(result.processed() - 1);
            }
            manifestLine.put("etag", unquoted(result.etag()));
            report.manifest.add(manifestLine.toString());
            desc.setProcessedInputBytes(desc.getProcessedInputBytes() + result.bytes());
            persist(job);
            unreadBytes |= result.bytes() < result.size();
        }
        synchronized (lock) {
            if (unreadBytes && !cancelRequested.contains(desc.getBulkOperationArn())) {
                fail(desc, "ValidationException", "An input object could not be read to its end");
            }
        }
    }

    /**
     * What the caller has lost of what DynamoDB checks again before each input object is read, with the code the table
     * gives it, which fails the operation, the items already written staying in the table; nothing while it holds all.
     */
    private Optional<AwsException> lostPermission(Job job) {
        try {
            job.caller().requireStillAllowed(job.tableArn());
            return Optional.empty();
        } catch (AwsException e) {
            LOG.infov("Bulk operation {0}: its caller no longer holds what it started with: {1}",
                    job.operation().getDescription().getBulkOperationArn(), e.getMessage());
            return Optional.of(e);
        }
    }

    /**
     * Reads one object from one snapshot of it, so its records and the ETag in the manifest are the same generation.
     * A line that is not a record, JSON or UTF-8, stops the object: the records before it are its processed range.
     * The bytes are the object's size when it was read to the end, and otherwise those read from S3 before it stopped.
     */
    private ObjectResult readObject(Job job, String bucket, S3Object listed, String sourceArn,
                                    Set<String> outputTypes, Report report) {
        BulkOperationDescription desc = job.operation().getDescription();
        boolean gzip = "GZIP".equals(JsonNodes.asText(desc.getInputS3Configuration().path("InputCompressionType"), "NONE"));
        long index = 0;
        long consumed = 0;
        long size = listed.getSize();
        String etag = listed.getETag();
        try (DynamoDbS3InputReader.ObjectLines lines = open(job, bucket, listed.getKey(), gzip)) {
            size = lines.object().getSize();
            etag = lines.object().getETag();
            while (true) {
                String text;
                try {
                    text = lines.next();
                } catch (CharacterCodingException e) {
                    desc.setProcessedItemCount(desc.getProcessedItemCount() + 1);
                    return invalidLine(desc, report, outputTypes, sourceArn, index,
                            INVALID_RECORD + "the line is not valid UTF-8", lines);
                } finally {
                    consumed = lines.consumed();
                }
                if (text == null) {
                    break;
                }
                if (stale(job) || cancelRequested.contains(desc.getBulkOperationArn())) {
                    return new ObjectResult("PARTIALLY_PROCESSED", index, consumed, size, etag);
                }
                if (text.isBlank()) {
                    continue;
                }
                desc.setProcessedItemCount(desc.getProcessedItemCount() + 1);
                JsonNode record;
                try {
                    record = parseRecord(text);
                } catch (IllegalArgumentException e) {
                    return invalidLine(desc, report, outputTypes, sourceArn, index, e.getMessage(), lines);
                }
                if (!writeRecord(job, record, sourceArn, index, outputTypes, report)) {
                    desc.setFailedItemCount(desc.getFailedItemCount() + 1);
                }
                index++;
                if (index % PERSIST_EVERY_RECORDS == 0) {
                    persist(job);
                }
            }
            return new ObjectResult("FULLY_PROCESSED", index, size, size, etag);
        } catch (AwsException e) {
            if (e instanceof DynamoDbCallerAccess.OperationFailure
                    || DynamoDbS3InputReader.bucketFailure(e, bucket).isPresent()) {
                throw e;
            }
            // The object went away after it was listed, or S3 would not serve it: it is reported and left unread.
            desc.setFailedItemCount(desc.getFailedItemCount() + 1);
            report(report.errors, outputTypes, "ERROR", sourceArn, null, e.getMessage(), null, null);
            return new ObjectResult(index == 0 ? "NOT_PROCESSED" : "PARTIALLY_PROCESSED", index, consumed, size, etag);
        } catch (IOException e) {
            // A decompression error, or a line past the record bound, stops the object; the records before it stay
            // written.
            desc.setFailedItemCount(desc.getFailedItemCount() + 1);
            report(report.errors, outputTypes, "ERROR", sourceArn, null, String.valueOf(e.getMessage()), null, null);
            return new ObjectResult("PARTIALLY_PROCESSED", index, consumed, size, etag);
        }
    }

    /**
     * Opens an input object once the caller may read it, and use the KMS key the snapshot read is encrypted under, in
     * the order S3's GetObject decides them; a refusal fails the operation, the read's with S3's {@code AccessDenied}
     * as a bucket's does, the key's with the code the table gives it.
     */
    private DynamoDbS3InputReader.ObjectLines open(Job job, String bucket, String key, boolean gzip)
            throws IOException {
        String arn = S3ResourceArns.object(partition(job), bucket, key);
        job.caller().requireAllowed(DynamoDbCallerAccess.INPUT, arn);
        return s3Input.open(bucket, key, gzip, object -> job.caller()
                .requireKeyAllowed(DynamoDbCallerAccess.INPUT, arn, () -> s3Service.objectKmsKey(object)));
    }

    /** A line that is not a record: it stops its object, and AWS reports it without an index. */
    private ObjectResult invalidLine(BulkOperationDescription desc, Report report, Set<String> outputTypes,
                                     String sourceArn, long processed, String message,
                                     DynamoDbS3InputReader.ObjectLines lines) {
        desc.setFailedItemCount(desc.getFailedItemCount() + 1);
        report(report.errors, outputTypes, "ERROR", sourceArn, null, message, null, null);
        return new ObjectResult("PARTIALLY_PROCESSED", processed, lines.consumed(), lines.object().getSize(),
                lines.object().getETag());
    }

    private JsonNode parseRecord(String line) {
        JsonNode record;
        try {
            record = DynamoDbLoneSurrogates.replace(strictReader.readTree(line));
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Invalid JSON: " + e.getOriginalMessage());
        }
        if (record == null || !record.isObject()) {
            throw new IllegalArgumentException("Invalid record structure: a record must be a JSON object");
        }
        for (String field : record.propertyNames()) {
            if (!RECORD_FIELDS.contains(field)) {
                throw new IllegalArgumentException("Invalid record structure: unknown field " + field);
            }
        }
        if (!record.path("Item").isObject()) {
            throw new IllegalArgumentException("Invalid record structure: the record has no Item object");
        }
        try {
            DynamoDbRequestShapes.check("PutItem", record);
        } catch (AwsException e) {
            throw new IllegalArgumentException(INVALID_RECORD + e.getMessage());
        }
        return record;
    }

    /**
     * Writes one record as PutItem would. Returns false for a record that failed validation; a
     * record whose condition fails is skipped, which AWS does not count as a failure.
     */
    private boolean writeRecord(Job job, JsonNode record, String sourceArn, long index,
                                Set<String> outputTypes, Report report) {
        JsonNode item = record.get("Item");
        String condition = record.hasNonNull("ConditionExpression")
                ? JsonNodes.asText(record.get("ConditionExpression")) : null;
        JsonNode names = record.get("ExpressionAttributeNames");
        JsonNode values = record.get("ExpressionAttributeValues");
        try {
            job.recordValidator().accept(record);
            // DeleteTable takes this lock, so the table found here is the one written: a table deleted and created
            // again under the same name is another table, which the operation must not write.
            synchronized (dynamoDbService.tableControlLock(job.tableName(), job.region())) {
                String tableId = dynamoDbService.findTableForItemCall(job.tableName(), job.region())
                        .map(TableDefinition::getTableId)
                        .orElse(null);
                if (!job.tableId().equals(tableId)) {
                    throw new TableGoneException("Requested resource not found: Table: " + job.tableName() + " not found");
                }
                dynamoDbService.bulkPutItem(job.tableName(), DynamoDbMapOrder.sortedItem(item), condition, names, values,
                        job.region(), "ALL_OLD");
            }
        } catch (ConditionalCheckFailedException e) {
            report(report.conditionCheckFailures, outputTypes, "CONDITION_CHECK_FAILURE", sourceArn, index,
                    CONDITION_FAILED, item, e.getItem());
        } catch (TableGoneException e) {
            throw e;
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                throw new TableGoneException(e.getMessage());
            }
            report(report.errors, outputTypes, "ERROR", sourceArn, index, e.getMessage(), item, null);
            return false;
        } catch (RuntimeException e) {
            report(report.errors, outputTypes, "ERROR", sourceArn, index, String.valueOf(e.getMessage()), item, null);
            return false;
        }
        return true;
    }

    private void report(ReportFile lines, Set<String> outputTypes, String type, String sourceArn, Long index,
                        String message, JsonNode newImage, JsonNode oldImage) {
        if (!outputTypes.contains(type)) {
            return;
        }
        ObjectNode line = objectMapper.createObjectNode();
        ObjectNode location = line.putObject("itemLocation").put("inputSourceArn", sourceArn);
        if (index != null) {
            location.put("itemIndex", index);
        }
        line.putArray("errorMessages").add(message);
        if (newImage != null) {
            line.set("newImage", newImage);
        }
        if (oldImage != null) {
            line.set("oldImage", oldImage);
        }
        lines.add(line.toString());
    }

    private static Set<String> outputTypes(BulkOperationDescription desc) {
        Set<String> types = new HashSet<>();
        desc.getOutputS3Configuration().path("OutputType").forEach(type -> types.add(JsonNodes.asText(type)));
        return types;
    }

    /**
     * Writes the manifest and any report files under
     * {@code <prefix>/AWSDynamoDB/BulkOperation/<account>:<operation id>}, the layout AWS documents.
     * A report file is written only when at least one record belongs to its type, and each once the caller may write
     * it.
     */
    private void writeOutput(Job job, Report report) {
        BulkOperationDescription desc = job.operation().getDescription();
        String accountId = job.accountId();
        JsonNode output = desc.getOutputS3Configuration();
        String bucket = JsonNodes.asText(output.path("S3Bucket"));
        String prefix = JsonNodes.asText(output.path("S3KeyPrefix"), null);
        String root = (prefix == null || prefix.isEmpty() ? "" : prefix.endsWith("/") ? prefix : prefix + "/")
                + "AWSDynamoDB/BulkOperation/" + accountId + ":" + operationId(desc);
        PutObjectOptions options = new PutObjectOptions();
        String sse = JsonNodes.asText(output.path("S3SseAlgorithm"), null);
        if ("KMS".equals(sse)) {
            options.withServerSideEncryption("aws:kms").withSseKmsKeyId(JsonNodes.asText(output.path("S3SseKmsKeyId")));
        } else if ("AES256".equals(sse)) {
            options.withServerSideEncryption("AES256");
        }
        try {
            if (!s3Input.ownedByExpectedOwner(bucket, JsonNodes.asText(output.path("S3BucketOwner"), null),
                    accountId)) {
                throw new AwsException("AccessDenied", DynamoDbS3InputReader.ACCESS_DENIED, 403);
            }
            if (!report.errors.isEmpty()) {
                put(job, bucket, root + "-0/output/errors/output-00000.json.gz",
                        report.errors.finish(), "application/octet-stream", options);
            }
            if (!report.conditionCheckFailures.isEmpty()) {
                put(job, bucket, root + "-0/output/condition-check-failures/output-00000.json.gz",
                        report.conditionCheckFailures.finish(), "application/octet-stream", options);
            }
            if (!report.manifest.isEmpty()) {
                put(job, bucket, root + "/manifest-files.json",
                        String.join("\n", report.manifest).concat("\n").getBytes(StandardCharsets.UTF_8),
                        "application/json", options);
            }
        } catch (DynamoDbCallerAccess.OperationFailure e) {
            LOG.warnv("Bulk operation {0} could not write its output: {1}", desc.getBulkOperationArn(), e.getMessage());
            fail(desc, e.getErrorCode(), "Manifest is not available. " + e.getMessage());
        } catch (AwsException e) {
            String code = "NoSuchBucket".equals(e.getErrorCode()) ? "S3NoSuchBucket" : "S3" + e.getErrorCode();
            LOG.warnv("Bulk operation {0} could not write its output: {1}", desc.getBulkOperationArn(), e.getMessage());
            fail(desc, code, "Manifest is not available. " + e.getMessage());
        } catch (RuntimeException e) {
            // A disk-backed S3 write fails with UncheckedIOException; the operation must still end.
            LOG.warnv(e, "Bulk operation {0} could not write its output", desc.getBulkOperationArn());
            fail(desc, "InternalServerError", "Manifest is not available. " + e.getMessage());
        }
    }

    /**
     * Writes one output object once the caller may write it, and use the KMS key it is encrypted under, its own
     * ({@code options}) or the bucket's default, with the S3 Bucket Key the write uses, in the order S3's PutObject
     * decides them; a refusal throws, the write's S3's {@code AccessDenied}, the key's the failure with the code the
     * table gives it.
     */
    private void put(Job job, String bucket, String key, byte[] body, String contentType, PutObjectOptions options) {
        String arn = S3ResourceArns.object(partition(job), bucket, key);
        job.caller().requireAllowed(DynamoDbCallerAccess.OUTPUT, arn);
        job.caller().requireKeyAllowed(DynamoDbCallerAccess.OUTPUT, arn, () -> s3Service.creationKmsKey(bucket,
                key, options.getServerSideEncryption(), options.getSseKmsKeyId(), false,
                options.getBucketKeyEnabled(), Map.of()));
        s3Service.putObject(bucket, key, body, contentType, Map.of(), options);
    }

    private static String unquoted(String etag) {
        return etag != null && etag.length() >= 2 && etag.startsWith("\"") ? etag.substring(1, etag.length() - 1) : etag;
    }

    private static void fail(BulkOperationDescription desc, String code, String message) {
        desc.setBulkOperationStatus(FAILED);
        desc.setFailureCode(code);
        desc.setFailureMessage(message);
    }

    /**
     * Stores the worker's copy; a cancellation stored meanwhile keeps the CANCELLING status it set. A worker a reset
     * left behind stores nothing, so it cannot bring back an operation the reset removed.
     */
    private void persist(Job job) {
        synchronized (lock) {
            if (stale(job)) {
                return;
            }
            BulkOperation operation = job.operation();
            BulkOperationDescription desc = operation.getDescription();
            if (IN_PROGRESS.equals(desc.getBulkOperationStatus())
                    && cancelRequested.contains(desc.getBulkOperationArn())) {
                desc.setBulkOperationStatus(CANCELLING);
            }
            store.put(desc.getBulkOperationArn(), objectMapper.convertValue(operation, BulkOperation.class));
        }
    }

    @Override
    public void beforeReset() {
        resetFence.beforeReset();
    }

    @Override
    public void clear() {
        // The operation store is wiped by StorageFactory.
        cancelRequested.clear();
    }

    @Override
    public void afterReset() {
        resetFence.afterReset();
    }

    /** No worker survives a restart, so an operation it left running would stay IN_PROGRESS forever. */
    private void failInterruptedOperations() {
        BigDecimal now = DynamoDbTimestamps.epochSeconds(clock.instant());
        for (AccountAwareStorageBackend.AccountEntry<BulkOperation> entry : store.scanAllAccountEntries(k -> true)) {
            BulkOperationDescription desc = entry.value().getDescription();
            if (!isActive(desc.getBulkOperationStatus())) {
                continue;
            }
            fail(desc, "InterruptedByRestart", "The emulator restarted before the bulk operation finished");
            desc.setEndTime(now);
            store.putForAccount(entry.accountId(), entry.key(), entry.value());
        }
    }
}
