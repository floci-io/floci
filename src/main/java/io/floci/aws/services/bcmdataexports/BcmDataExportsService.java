package io.floci.aws.services.bcmdataexports;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.S3DestinationValidation;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.bcmdataexports.model.DataQuery;
import io.floci.aws.services.bcmdataexports.model.DestinationConfiguration;
import io.floci.aws.services.bcmdataexports.model.Export;
import io.floci.aws.services.bcmdataexports.model.ExportExecution;
import io.floci.aws.services.bcmdataexports.model.RefreshCadence;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * AWS BCM Data Exports management plane.
 * <p>
 * Persists {@link Export} records (keyed by {@code <accountId>::<exportArn>})
 * and {@link ExportExecution} records (keyed by
 * {@code <accountId>::<exportArn>::<executionId>}). Account-scoping mirrors
 * AWS behavior where exports are private to the owning account.
 *
 * <p>This class is management-plane only — Parquet emission lands in a
 * follow-up step on the same branch.
 *
 * @see <a href="https://docs.aws.amazon.com/aws-cost-management/latest/APIReference/API_Operations_AWS_Billing_and_Cost_Management_Data_Exports.html">BCM Data Exports API</a>
 */
@ApplicationScoped
public class BcmDataExportsService {

    private static final Logger LOG = Logger.getLogger(BcmDataExportsService.class);
    static final int MAX_PAGE_SIZE = 300;
    static final int MAX_TOKEN_LENGTH = 8192;
    private static final int MAX_TAGS = 200;

    private static final Pattern EXPORT_NAME_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Set<String> ALLOWED_FREQUENCY = Set.of("SYNCHRONOUS");
    /**
     * Floci only emits Parquet at the moment. Real AWS also accepts
     * {@code TEXT_OR_CSV} / {@code GZIP} but Floci's emission engine writes
     * Parquet unconditionally; accepting other formats would let a definition
     * persist that no consumer can read. Restrict until CSV/GZIP support lands.
     */
    private static final Set<String> ALLOWED_FORMAT = Set.of("PARQUET");
    private static final Set<String> ALLOWED_COMPRESSION = Set.of("PARQUET");
    private static final Set<String> ALLOWED_OVERWRITE = Set.of("CREATE_NEW_REPORT", "OVERWRITE_REPORT");
    private static final Set<String> ALLOWED_OUTPUT_TYPE = Set.of("CUSTOM");

    private final StorageBackend<String, Export> exportStore;
    private final StorageBackend<String, ExportExecution> executionStore;
    private final RegionResolver regionResolver;

    @Inject
    public BcmDataExportsService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory.create("bcmdataexports", "bcm-exports.json",
                        new TypeReference<Map<String, Export>>() {}),
                storageFactory.create("bcmdataexports", "bcm-executions.json",
                        new TypeReference<Map<String, ExportExecution>>() {}),
                regionResolver);
    }

    BcmDataExportsService(StorageBackend<String, Export> exportStore,
                          StorageBackend<String, ExportExecution> executionStore,
                          RegionResolver regionResolver) {
        this.exportStore = exportStore;
        this.executionStore = executionStore;
        this.regionResolver = regionResolver;
    }

    /** {@code CreateExport} — creates and persists a new {@link Export}. */
    public Export createExport(Export incoming, Map<String, String> resourceTags, String region) {
        validateExport(incoming);
        String accountId = regionResolver.getAccountId();

        if (findByName(incoming.getName()) != null) {
            throw new AwsException("ValidationException",
                    "An export with the name " + incoming.getName() + " already exists.", 400);
        }

        String exportArn = regionResolver.buildArn("bcm-data-exports", region, accountId,
                "export/" + incoming.getName());
        long now = System.currentTimeMillis();
        incoming.setExportArn(exportArn);
        incoming.setCreatedAt(now);
        incoming.setLastUpdatedAt(now);
        incoming.setExportStatus("HEALTHY");
        incoming.setOwnerAccountId(accountId);
        if (resourceTags != null) {
            incoming.setResourceTags(new HashMap<>(resourceTags));
        }

        exportStore.put(exportKey(exportArn), incoming);
        LOG.infov("Created BCM export: {0} (arn={1})", incoming.getName(), exportArn);
        return incoming;
    }

    /**
     * The tags of the caller's export the ARN names, the {@code ResourceTags} its create gave it, read in place; empty
     * for an ARN of another account or naming no export this service holds. Every change stores a new set of tags, so
     * the copy read is of one whole set.
     */
    public Map<String, String> storedTags(String exportArn) {
        String account = regionResolver.getAccountId();
        if (!AwsArnUtils.isArnFor(exportArn, "bcm-data-exports")
                || !account.equals(AwsArnUtils.parse(exportArn).accountId())) {
            return Map.of();
        }
        return AccountAwareStorageBackend.readInAccount(exportStore, account, exportKey(exportArn))
                .map(Export::getResourceTags)
                .<Map<String, String>>map(LinkedHashMap::new)
                .orElse(Map.of());
    }

    /** {@code GetExport} — returns the {@link Export} matching {@code exportArn}. */
    public Export getExport(String exportArn) {
        requireNonEmpty(exportArn, "ExportArn");
        return exportStore.get(exportKey(exportArn))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Export " + exportArn + " not found.", 400));
    }

    /** Returns one account-scoped page for {@code ListExports}. */
    public PaginatedResult<Export> listExports(Integer maxResults, String nextToken) {
        return Pagination.paginate(exportStore.scan(key -> true), Export::getExportArn, maxResults, nextToken,
                MAX_PAGE_SIZE, MAX_PAGE_SIZE, MAX_TOKEN_LENGTH, "ValidationException",
                "ListExports:" + regionResolver.getAccountId());
    }

    /**
     * Returns every export across every account, grouped by
     * {@code ownerAccountId}. Used by the background emission scheduler to
     * iterate exports outside a request scope.
     */
    public Map<String, List<Export>> listAllExportsByAccount() {
        Collection<Export> all;
        if (exportStore instanceof AccountAwareStorageBackend<?> aware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<Export> typed =
                    (AccountAwareStorageBackend<Export>) aware;
            all = typed.scanAllAccounts();
        } else {
            all = exportStore.scan(key -> true);
        }
        Map<String, List<Export>> result = new LinkedHashMap<>();
        for (Export export : all) {
            String account = export.getOwnerAccountId();
            if (account == null || account.isEmpty()) {
                account = regionResolver.getAccountId();
            }
            result.computeIfAbsent(account, a -> new ArrayList<>()).add(export);
        }
        return result;
    }

    /** {@code UpdateExport} — replaces an export's mutable fields. */
    public synchronized Export updateExport(String exportArn, Export incoming) {
        requireNonEmpty(exportArn, "ExportArn");
        validateExport(incoming);
        String key = exportKey(exportArn);
        Export existing = exportStore.get(key).orElseThrow(() -> new AwsException(
                "ResourceNotFoundException",
                "Export " + exportArn + " not found.", 400));

        incoming.setExportArn(exportArn);
        incoming.setCreatedAt(existing.getCreatedAt());
        incoming.setLastUpdatedAt(System.currentTimeMillis());
        incoming.setExportStatus(existing.getExportStatus() == null ? "HEALTHY" : existing.getExportStatus());
        incoming.setOwnerAccountId(existing.getOwnerAccountId() != null
                ? existing.getOwnerAccountId() : regionResolver.getAccountId());
        if (incoming.getResourceTags() == null || incoming.getResourceTags().isEmpty()) {
            incoming.setResourceTags(existing.getResourceTags());
        }
        exportStore.put(key, incoming);
        LOG.infov("Updated BCM export: {0}", exportArn);
        return incoming;
    }

    /** {@code DeleteExport} — removes an export. Idempotent. */
    public synchronized Export deleteExport(String exportArn) {
        requireNonEmpty(exportArn, "ExportArn");
        String key = exportKey(exportArn);
        Export existing = exportStore.get(key).orElse(null);
        if (existing == null) {
            return null;
        }
        exportStore.delete(key);
        // Also remove any executions tied to this export to avoid orphan records.
        String execPrefix = exportArn + "::";
        for (String execKey : new ArrayList<>(executionStore.keys())) {
            if (execKey.startsWith(execPrefix)) {
                executionStore.delete(execKey);
            }
        }
        LOG.infov("Deleted BCM export: {0}", exportArn);
        return existing;
    }

    /** {@code TagResource} — adds the tags to the export's, replacing the value of a key it already has. */
    public synchronized void tagResource(String resourceArn, Map<String, String> tags) {
        Export export = taggedExport(resourceArn);
        Map<String, String> next = new HashMap<>(export.getResourceTags());
        next.putAll(tags);
        if (next.size() > MAX_TAGS) {
            throw new AwsException("ValidationException", "An export can have at most " + MAX_TAGS + " tags.", 400);
        }
        export.setResourceTags(next);
        exportStore.put(exportKey(resourceArn), export);
    }

    /** {@code UntagResource} — removes the tags with the given keys from the export. */
    public synchronized void untagResource(String resourceArn, List<String> tagKeys) {
        Export export = taggedExport(resourceArn);
        Map<String, String> next = new HashMap<>(export.getResourceTags());
        tagKeys.forEach(next::remove);
        export.setResourceTags(next);
        exportStore.put(exportKey(resourceArn), export);
    }

    /** Returns one page of the export's tags, in the order of their keys. */
    public PaginatedResult<Map.Entry<String, String>> listTagsForResource(String resourceArn, Integer maxResults,
                                                                          String nextToken) {
        List<Map.Entry<String, String>> tags = List.copyOf(taggedExport(resourceArn).getResourceTags().entrySet());
        return Pagination.paginate(tags, Map.Entry::getKey, maxResults, nextToken,
                MAX_PAGE_SIZE, MAX_PAGE_SIZE, MAX_TOKEN_LENGTH, "ValidationException",
                "ListTagsForResource:" + regionResolver.getAccountId() + ":" + resourceArn);
    }

    private Export taggedExport(String resourceArn) {
        return exportStore.get(exportKey(resourceArn))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Resource " + resourceArn + " not found.", 400));
    }

    /** Returns one page of recorded executions for the export. */
    public PaginatedResult<ExportExecution> listExecutions(String exportArn, Integer maxResults, String nextToken) {
        requireNonEmpty(exportArn, "ExportArn");
        if (exportStore.get(exportKey(exportArn)).isEmpty()) {
            throw new AwsException("ResourceNotFoundException",
                    "Export " + exportArn + " not found.", 400);
        }
        String prefix = exportArn + "::";
        return Pagination.paginate(executionStore.scan(key -> key.startsWith(prefix)), ExportExecution::getExecutionId,
                maxResults, nextToken, MAX_PAGE_SIZE, MAX_PAGE_SIZE, MAX_TOKEN_LENGTH, "ValidationException",
                "ListExecutions:" + regionResolver.getAccountId() + ":" + exportArn);
    }

    /** {@code GetExecution} — returns one execution record. */
    public ExportExecution getExecution(String exportArn, String executionId) {
        requireNonEmpty(exportArn, "ExportArn");
        requireNonEmpty(executionId, "ExecutionId");
        return executionStore.get(executionKey(exportArn, executionId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Execution " + executionId + " not found.", 400));
    }

    // ── Internal helpers exposed package-private for the emitter (next step) ──

    /**
     * Records a fresh execution under {@code accountId}. Used by the emission
     * scheduler. Writes through {@link io.floci.aws.core.storage.AccountAwareStorageBackend#putForAccount}
     * when available so background calls outside a request scope still land in
     * the correct account partition.
     */
    public ExportExecution recordExecution(String accountId, String exportArn, String createdBy) {
        ExportExecution exec = new ExportExecution();
        exec.setExecutionId(UUID.randomUUID().toString());
        exec.setExportArn(exportArn);
        exec.setExportStatus("INITIATION_IN_PROCESS");
        exec.setCreatedBy(createdBy);
        exec.setCreatedAt(System.currentTimeMillis());
        String key = executionKey(exportArn, exec.getExecutionId());
        if (executionStore instanceof AccountAwareStorageBackend<?> aware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<ExportExecution> typed =
                    (AccountAwareStorageBackend<ExportExecution>) aware;
            typed.putForAccount(accountId, key, exec);
        } else {
            executionStore.put(key, exec);
        }
        return exec;
    }

    /**
     * Extracts the account-id segment from a BCM export ARN. Returns the default
     * account when the ARN doesn't carry one — matches Floci's single-account
     * behavior for callers that don't pass a 12-digit access key.
     */
    public String accountIdFromArn(String arn) {
        return AwsArnUtils.accountOrDefault(arn, regionResolver.getAccountId());
    }

    public void completeExecution(String accountId, ExportExecution exec, boolean success, String reason) {
        exec.setExportStatus(success ? "DELIVERY_SUCCESS" : "DELIVERY_FAILURE");
        exec.setCompletedAt(System.currentTimeMillis());
        if (reason != null) {
            exec.setStatusReason(reason);
        }
        String key = executionKey(exec.getExportArn(), exec.getExecutionId());
        if (executionStore instanceof AccountAwareStorageBackend<?> aware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<ExportExecution> typed =
                    (AccountAwareStorageBackend<ExportExecution>) aware;
            typed.putForAccount(accountId, key, exec);
        } else {
            executionStore.put(key, exec);
        }
    }

    private Export findByName(String name) {
        for (Export candidate : exportStore.scan(key -> true)) {
            if (name.equals(candidate.getName())) {
                return candidate;
            }
        }
        return null;
    }

    private void validateExport(Export e) {
        if (e == null) {
            throw new AwsException("ValidationException", "Export is required.", 400);
        }
        requireNonEmpty(e.getName(), "Export.Name");
        if (!EXPORT_NAME_PATTERN.matcher(e.getName()).matches()) {
            throw new AwsException("ValidationException",
                    "Export.Name may only contain alphanumeric characters, hyphens, and underscores.", 400);
        }
        if (e.getName().length() > 128) {
            throw new AwsException("ValidationException",
                    "Export.Name must be at most 128 characters long.", 400);
        }
        DataQuery dq = e.getDataQuery();
        if (dq == null || dq.getQueryStatement() == null || dq.getQueryStatement().isEmpty()) {
            throw new AwsException("ValidationException",
                    "Export.DataQuery.QueryStatement is required.", 400);
        }
        validateDestination(e.getDestinationConfigurations());
        validateRefreshCadence(e.getRefreshCadence());
    }

    private void validateDestination(DestinationConfiguration dest) {
        if (dest == null || dest.getS3Destination() == null) {
            throw new AwsException("ValidationException",
                    "Export.DestinationConfigurations.S3Destination is required.", 400);
        }
        DestinationConfiguration.S3Destination s3 = dest.getS3Destination();
        requireNonEmpty(s3.getS3Bucket(), "S3Destination.S3Bucket");
        S3DestinationValidation.requireValidBucketName(s3.getS3Bucket(), "S3Destination.S3Bucket");
        requireNonEmpty(s3.getS3Region(), "S3Destination.S3Region");
        if (s3.getS3Prefix() == null) {
            s3.setS3Prefix("");
        } else if (!s3.getS3Prefix().isEmpty()) {
            S3DestinationValidation.requireSafeKeySegment(s3.getS3Prefix(), "S3Destination.S3Prefix");
        }
        DestinationConfiguration.S3OutputConfigurations out = s3.getS3OutputConfigurations();
        if (out != null) {
            if (out.getFormat() != null && !ALLOWED_FORMAT.contains(out.getFormat())) {
                throw new AwsException("ValidationException",
                        "S3OutputConfigurations.Format must be one of " + ALLOWED_FORMAT, 400);
            }
            if (out.getCompression() != null && !ALLOWED_COMPRESSION.contains(out.getCompression())) {
                throw new AwsException("ValidationException",
                        "S3OutputConfigurations.Compression must be one of " + ALLOWED_COMPRESSION, 400);
            }
            if (out.getOverwrite() != null && !ALLOWED_OVERWRITE.contains(out.getOverwrite())) {
                throw new AwsException("ValidationException",
                        "S3OutputConfigurations.Overwrite must be one of " + ALLOWED_OVERWRITE, 400);
            }
            if (out.getOutputType() != null && !ALLOWED_OUTPUT_TYPE.contains(out.getOutputType())) {
                throw new AwsException("ValidationException",
                        "S3OutputConfigurations.OutputType must be one of " + ALLOWED_OUTPUT_TYPE, 400);
            }
        }
    }

    private void validateRefreshCadence(RefreshCadence cadence) {
        if (cadence == null) {
            throw new AwsException("ValidationException",
                    "Export.RefreshCadence is required.", 400);
        }
        if (!ALLOWED_FREQUENCY.contains(cadence.getFrequency())) {
            throw new AwsException("ValidationException",
                    "RefreshCadence.Frequency must be one of " + ALLOWED_FREQUENCY, 400);
        }
    }

    private static String exportKey(String exportArn) {
        return exportArn;
    }

    private static String executionKey(String exportArn, String executionId) {
        return exportArn + "::" + executionId;
    }

    private static void requireNonEmpty(String value, String field) {
        if (value == null || value.isEmpty()) {
            throw SmithyValidationErrors.validationException(
                    "Value at '" + field + "' failed to satisfy constraint: Member must not be null.");
        }
    }

}
