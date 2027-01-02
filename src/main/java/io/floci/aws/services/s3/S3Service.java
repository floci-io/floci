package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccessDeniedForms;
import io.floci.aws.core.common.AccessPointRequests;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsCanonicalUserId;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.BoundedMaps;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.FileTrees;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestEndpoint;
import io.floci.aws.core.common.RequestEndpoints;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ResourcePolicyRequirements;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.Utf8;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.PolicyPrincipalIds;
import io.floci.aws.services.iam.PublicAccessTrustedKeys.BlockPublicAccessSetting;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.iam.ResourcePolicyScope;
import io.floci.aws.services.iam.StoredPolicyForm;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.ChecksumAlgorithm;
import io.floci.aws.services.s3.model.ChecksumType;
import io.floci.aws.services.s3.model.CopyObjectOptions;
import io.floci.aws.services.s3.model.CopySourceConditions;
import io.floci.aws.services.s3.model.GetObjectAttributesParts;
import io.floci.aws.services.s3.model.GetObjectAttributesResult;
import io.floci.aws.services.s3.model.LambdaNotification;
import io.floci.aws.services.s3.model.MultipartUpload;
import io.floci.aws.services.s3.model.NotificationConfiguration;
import io.floci.aws.services.s3.model.ObjectAnnotation;
import io.floci.aws.services.s3.model.ObjectAttributeName;
import io.floci.aws.services.s3.model.ObjectLockRetention;
import io.floci.aws.services.s3.model.Part;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.QueueNotification;
import io.floci.aws.services.s3.model.RedirectAllRequestsTo;
import io.floci.aws.services.s3.model.S3AccessPoint;
import io.floci.aws.services.s3.model.S3Checksum;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.s3.model.S3ObjectUpdatedEvent;
import io.floci.aws.services.s3.model.TopicNotification;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.aws.services.s3.model.WebsiteRoutingRule;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.xml.XmlBuilder;
import io.floci.core.xml.XmlParser;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_ACCESS_KEY_ID;

@ApplicationScoped
public class S3Service implements Resettable, ResourceProvider, AccountPurgeable {
    private static final int MAX_LIST_BUCKETS = 10000;

    private String ownerId() {
        if (regionResolver != null) {
            return regionResolver.getAccountId();
        }
        if (bucketStore instanceof AccountAwareStorageBackend<?> aware) {
            return aware.accountId();
        }
        return "000000000000";
    }
    static final String DEFAULT_OWNER_DISPLAY_NAME = "floci";
    public static final String INTERNAL_BUCKET_PREFIX = "floci-internal-";
    public static final String REDSHIFT_SPECTRUM_SCRATCH_BUCKET =
            INTERNAL_BUCKET_PREFIX + "redshift-spectrum-scratch";
    public static final String REDSHIFT_UNLOAD_STAGING_BUCKET = INTERNAL_BUCKET_PREFIX + "redshift-unload-staging";
    public static final String REDSHIFT_UNLOAD_STAGING_TAG_VALUE = "redshift-unload-staging";
    public static final String INTERNAL_BUCKET_TAG_KEY = "floci:internal";
    public static final String REDSHIFT_SPECTRUM_SCRATCH_TAG_VALUE = "redshift-spectrum-scratch";

    /**
     * The suffix S3 Tables gives the bucket behind each table's warehouse. Such a bucket is the table's
     * storage, not a general purpose bucket, so it is left out of {@code ListBuckets} as on AWS.
     */
    public static final String TABLE_WAREHOUSE_BUCKET_SUFFIX = "--table-s3";
    private static final String S3_XML_SCHEMA_ERROR =
            "The XML you provided was not well-formed or did not validate against our published schema.";
    private static final Set<String> OBJECT_OWNERSHIP_VALUES = Set.of(
            "BucketOwnerEnforced", "BucketOwnerPreferred", "ObjectWriter");
    private static final Set<String> SUPPORTED_SERVER_SIDE_ENCRYPTION_VALUES = Set.of("AES256", "aws:kms", "aws:kms:dsse", "aws:fsx");
    private static final String SSE_C_ALGORITHM = "AES256";
    private static final int SSE_C_KEY_BYTES = 32;
    private static final int DELETE_PREFIX_PAGE_SIZE = 1000;

    @FunctionalInterface
    interface LambdaInvoker {
        void invoke(String region, String functionName, byte[] payload, InvocationType type);
    }

    private static final Logger LOG = Logger.getLogger(S3Service.class);
    /** Last {@code s3.object.sequencer} handed out, in microseconds since the epoch. */
    private final AtomicLong lastEventSequencer = new AtomicLong();
    private final AtomicLong dataGenerations = new AtomicLong();
    private final Map<String, Long> scratchWriteLimits = new ConcurrentHashMap<>();

    public void registerScratchWriteLimit(String bucketName, String key, long maxBytes) {
        if (bucketName != null && key != null && maxBytes >= 0) {
            scratchWriteLimits.put(bucketName + "\0" + key, maxBytes);
        }
    }

    public void clearScratchWriteLimit(String bucketName, String key) {
        if (bucketName != null && key != null) {
            scratchWriteLimits.remove(bucketName + "\0" + key);
        }
    }

    private Long scratchWriteLimit(String bucketName, String key) {
        return bucketName == null || key == null ? null : scratchWriteLimits.get(bucketName + "\0" + key);
    }

    private static AwsException scratchWriteTooLarge(long maxBytes) {
        return new AwsException("EntityTooLarge",
                "Your proposed upload exceeds the maximum allowed size of " + maxBytes + " bytes", 400);
    }

    private static InputStream limitScratchBody(InputStream body, long maxBytes, long reportedLimit) {
        return new InputStream() {
            private long readTotal;

            @Override
            public int read() throws IOException {
                int value = body.read();
                if (value != -1) {
                    readTotal++;
                    if (readTotal > maxBytes) {
                        throw scratchWriteTooLarge(reportedLimit);
                    }
                }
                return value;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                int read = body.read(b, off, len);
                if (read > 0) {
                    readTotal += read;
                    if (readTotal > maxBytes) {
                        throw scratchWriteTooLarge(reportedLimit);
                    }
                }
                return read;
            }

            @Override
            public void close() throws IOException {
                body.close();
            }
        };
    }

    /**
     * Who a request to S3 comes from. {@code internal} marks one Floci makes itself on a principal's behalf, such as a
     * Redshift {@code COPY} reading S3 as its role, which no filter sees, so S3 checks it under IAM enforcement too.
     * {@code connection} is the one a request to S3's endpoint arrived on, whose keys S3's own policy checks offer
     * ({@link IamConditionContextResolver#putConnectionKeys}); null for a request Floci makes itself, which arrives on
     * no connection of the caller's. {@code requestKeys} are the condition keys such a request carries for its own
     * action, read before its handler ran ({@link S3RequestKeysFilter}); null where none were read.
     */
    record RequestAuthorization(boolean signed, String accessKeyId, String sessionToken, boolean internal,
                                RequestConnection connection, RequestKeys requestKeys) {
        RequestAuthorization(boolean signed, String accessKeyId, String sessionToken) {
            this(signed, accessKeyId, sessionToken, false);
        }

        RequestAuthorization(boolean signed, String accessKeyId, String sessionToken, boolean internal) {
            this(signed, accessKeyId, sessionToken, internal, null, null);
        }

        /** This authorization for a request that arrived on {@code arrivedOn}, carrying {@code carried}. */
        RequestAuthorization over(RequestConnection arrivedOn, RequestKeys carried) {
            return new RequestAuthorization(signed, accessKeyId, sessionToken, internal, arrivedOn, carried);
        }

        /**
         * This authorization carrying none of the request's keys, for a check offered keys of its own alone: the
         * tagging action an object's tags need is offered the tag keys the tag-on-create table gives it.
         */
        RequestAuthorization withoutRequestKeys() {
            return over(connection, null);
        }

        static RequestAuthorization unsigned() {
            return new RequestAuthorization(false, null, null);
        }

        static RequestAuthorization internal(String accessKeyId, String sessionToken) {
            return new RequestAuthorization(true, accessKeyId, sessionToken, true);
        }
    }

    /**
     * The condition keys a request of {@code operation}, as {@code s3:<Operation>}, carries for {@code action}, the one
     * it is authorized as, as the enforcement filter reads them for a signed request
     * ({@link IamConditionContextResolver#resolve}).
     */
    record RequestKeys(String action, String operation, Map<String, List<String>> conditions) {

        /**
         * Whether a check of {@code checked} is one on the request's target, which the enforcement filter offers the
         * request's keys: its own action, and each the generated table gives its operation beside it there, a
         * companion ({@link IamAuthorizedActions#companions}) or an action the user guide's table marks
         * conditionally required ({@link IamAuthorizedActions#conditionallyRequired}). A copy's read of its source,
         * or a companion needed on the source, is not.
         */
        boolean carriedFor(String checked) {
            return action.equals(checked) || IamAuthorizedActions.conditionallyRequired(operation).contains(checked)
                    || IamAuthorizedActions.companions(operation).stream()
                    .anyMatch(companion -> !companion.source() && companion.action().equals(checked));
        }
    }

    record SignedPrincipalResourcePolicyEvaluation(
            ResourcePolicyDecision decision,
            String resourceOwnerAccountId
    ) {
    }

    private final StorageBackend<String, Bucket> bucketStore;
    private final StorageBackend<String, S3Object> objectStore;
    private final StorageBackend<String, ObjectAnnotation> annotationStore;
    private final Path dataRoot;
    private final boolean inMemory;
    private final ConcurrentHashMap<String, byte[]> memoryDataStore = new ConcurrentHashMap<>();
    // Annotation payload bytes, keyed by physical key like memoryDataStore. Kept out of
    // annotationStore for the same reason object bodies are kept out of objectStore: every
    // backend serializes its whole map into a single document on each flush, so payloads
    // (up to 1 MiB each, up to 1,000 per object version) must not be inline.
    private final ConcurrentHashMap<String, byte[]> memoryAnnotationStore = new ConcurrentHashMap<>();
    // Guards disk writes/deletes against a racing legacy migration for the same path (see
    // copyLegacyFileIfPresent()). Fixed-size stripes keep memory bounded, unlike a per-path
    // map that would need reference counting to ever shrink safely.
    private static final int DISK_FILE_LOCK_STRIPES = 256;
    private final ReentrantLock[] diskFileLocks = newLockStripes(DISK_FILE_LOCK_STRIPES);
    // Bucket deletion must not sweep an upload while a multipart operation is creating or using it.
    // Read locks preserve parallel multipart writes; fair, fixed stripes avoid writer starvation
    // and retaining a lock for every bucket name ever seen.
    private final ReentrantReadWriteLock[] multipartBucketLocks = newMultipartBucketLocks(256);
    // A second, finer-grained lock prevents part writes, completion and abort from racing on
    // the same upload without serializing independent uploads in the bucket.
    private final ReentrantLock[] multipartUploadLocks = newLockStripes(256);

    private static ReentrantReadWriteLock[] newMultipartBucketLocks(int count) {
        ReentrantReadWriteLock[] locks = new ReentrantReadWriteLock[count];
        for (int i = 0; i < count; i++) {
            locks[i] = new ReentrantReadWriteLock(true);
        }
        return locks;
    }

    private ReentrantReadWriteLock multipartBucketLock(String bucketName) {
        return multipartBucketLocks[Math.floorMod(bucketName.hashCode(), multipartBucketLocks.length)];
    }

    /**
     * Write lock serializing bucket lifecycle mutations ({@link #deleteBucket}) with operations
     * that attach dependent resources (such as S3 Access Points) to the bucket.
     */
    Lock bucketLifecycleLock(String bucketName) {
        return multipartBucketLock(bucketName).writeLock();
    }

    private static <T> T withLock(Lock lock, Supplier<T> operation) {
        lock.lock();
        try {
            return operation.get();
        } finally {
            lock.unlock();
        }
    }

    private static void withLock(Lock lock, Runnable operation) {
        withLock(lock, () -> {
            operation.run();
            return null;
        });
    }

    private <T> T withMultipartBucketReadLock(String bucketName, Supplier<T> operation) {
        return withLock(multipartBucketLock(bucketName).readLock(), operation);
    }

    private void withMultipartBucketReadLock(String bucketName, Runnable operation) {
        withLock(multipartBucketLock(bucketName).readLock(), operation);
    }

    private void withMultipartBucketWriteLock(String bucketName, Runnable operation) {
        withLock(multipartBucketLock(bucketName).writeLock(), operation);
    }

    private ReentrantLock multipartUploadLock(String uploadId) {
        return multipartUploadLocks[Math.floorMod(uploadId.hashCode(), multipartUploadLocks.length)];
    }

    private <T> T withMultipartOperationLock(String bucketName, String uploadId, Supplier<T> operation) {
        return withMultipartBucketReadLock(bucketName, () -> withLock(multipartUploadLock(uploadId), operation));
    }

    private void withMultipartOperationLock(String bucketName, String uploadId, Runnable operation) {
        withMultipartBucketReadLock(bucketName, () -> withLock(multipartUploadLock(uploadId), operation));
    }

    private static ReentrantLock[] newLockStripes(int count) {
        ReentrantLock[] locks = new ReentrantLock[count];
        for (int i = 0; i < count; i++) {
            locks[i] = new ReentrantLock();
        }
        return locks;
    }
    // Memory mode keeps an object in one byte array; this is the largest the JDK reliably allocates.
    static final long MAX_IN_MEMORY_OBJECT_SIZE = Integer.MAX_VALUE - 8;
    // Directory under .multipart where a streamed part or object body is written before it is
    // published. Upload IDs are UUIDs, so it never collides with an upload's own directory, and the
    // sweep at startup and reset clears it with them.
    private static final String INCOMING_BODIES = ".incoming";
    // Upload ID to part bytes, keyed by each part's storage ID.
    private final ConcurrentHashMap<String, Map<String, byte[]>> memoryMultipartStore = new ConcurrentHashMap<>();
    private record MultipartPosition(String bucket, String key, String ownerAccountId, Instant initiated) {}

    private static final int REMOVED_MULTIPART_POSITION_LIMIT = 1000;
    private final Map<String, MultipartPosition> removedMultipartPositions = BoundedMaps.leastRecentlyUsed(REMOVED_MULTIPART_POSITION_LIMIT);
    private final ConcurrentHashMap<String, MultipartUpload> multipartUploads = new ConcurrentHashMap<>();
    // Permanently deleted versions by versionedKey, so a ListObjectVersions marker naming one still
    // resumes where that version stood.
    private static final int REMOVED_VERSION_POSITION_LIMIT = 1000;
    private final Map<String, S3Object> removedVersionPositions = BoundedMaps.leastRecentlyUsed(REMOVED_VERSION_POSITION_LIMIT);
    // Account-level (S3 Control) Block Public Access config, one entry per AWS account.
    // Distinct from the bucket-level configuration held on each Bucket. Block Public Access is a
    // security control that LZA applies once per governed account, so it is StorageFactory-backed
    // like every other piece of S3 state rather than held in memory: a restart must not silently
    // drop it. Always addressed through the explicit *ForAccount overloads — the account comes
    // from the validated x-amz-account-id header, and the account namespace here is never global
    // (globalBucketNamespace widens bucket resolution only, never this).
    private final AccountAwareStorageBackend<String> accountPublicAccessBlockStore;
    private static final String ACCOUNT_PUBLIC_ACCESS_BLOCK_KEY = "publicAccessBlock";

    private final SqsService sqsService;
    private final SnsService snsService;
    private final LambdaService lambdaService;
    private final Instance<LambdaService> lambdaServiceProvider;
    private final LambdaInvoker lambdaInvoker;
    private final EventBridgeService eventBridgeService;
    private final Event<S3ObjectUpdatedEvent> s3UpdatedEvent;
    private final RegionResolver regionResolver;
    private final String baseUrl;
    private final ObjectMapper objectMapper;
    private final boolean enforceAuth;
    private final boolean enforceIam;
    private final IamService iamService;
    private final boolean globalBucketNamespace;
    private final IamPolicyEvaluator policyEvaluator;
    private final ServiceCallAuthorizer serviceCalls;
    private final Clock clock;
    private final long restoreCompletionDelaySeconds;
    /** Routes a request through the VPC endpoint its client's route sends it through; null routes none. */
    private final RequestEndpoints requestEndpoints;

    @Inject
    Instance<S3AccessPointService> accessPointServiceInstance;

    @Inject
    Instance<RequestContext> requestContextInstance;

    @Inject
    Instance<CloudFrontService> cloudFrontServiceInstance;

    @Inject
    public S3Service(StorageFactory storageFactory, EmulatorConfig config,
                     SqsService sqsService, SnsService snsService,
                     Instance<LambdaService> lambdaServiceProvider,
                     EventBridgeService eventBridgeService,
                     Event<S3ObjectUpdatedEvent> s3UpdatedEvent,
                     RegionResolver regionResolver,
                     ObjectMapper objectMapper,
                     IamService iamService, Clock clock, RequestEndpoints requestEndpoints,
                     ServiceCallAuthorizer serviceCalls) {
        this(
                storageFactory.create("s3", "s3-buckets.json",
                        new TypeReference<Map<String, Bucket>>() {
                        }),
                storageFactory.create("s3", "s3-objects.json",
                        new TypeReference<Map<String, S3Object>>() {
                        }, WriteProfile.APPEND_HEAVY),
                storageFactory.create("s3", "s3-annotations.json",
                        new TypeReference<Map<String, ObjectAnnotation>>() {
                        }),
                storageFactory.create("s3", "s3-account-public-access-block.json",
                        new TypeReference<Map<String, String>>() {
                        }),
                Path.of(config.storage().persistentPath()).resolve("s3"),
                "memory".equals(config.storage().services().s3().mode().orElse(config.storage().mode())),
                sqsService, snsService, null, lambdaServiceProvider, null,
                eventBridgeService, s3UpdatedEvent,
                regionResolver,
                config.effectiveBaseUrl(), objectMapper,
                config.services().s3().enforceAuth(), config.services().iam().enforcementEnabled(), iamService,
                config.services().s3().globalBucketNamespace(), clock,
                config.services().s3().restoreCompletionDelaySeconds(), requestEndpoints, serviceCalls
        );
    }

    public S3Service(StorageFactory storageFactory, EmulatorConfig config,
                     SqsService sqsService, SnsService snsService,
                     Instance<LambdaService> lambdaServiceProvider,
                     EventBridgeService eventBridgeService,
                     Event<S3ObjectUpdatedEvent> s3UpdatedEvent,
                     RegionResolver regionResolver,
                     ObjectMapper objectMapper,
                     IamService iamService, Clock clock) {
        this(storageFactory, config, sqsService, snsService, lambdaServiceProvider, eventBridgeService,
                s3UpdatedEvent, regionResolver, objectMapper, iamService, clock, null, null);
    }

    public S3Service(StorageFactory storageFactory, EmulatorConfig config,
                     SqsService sqsService, SnsService snsService,
                     Instance<LambdaService> lambdaServiceProvider,
                     EventBridgeService eventBridgeService,
                     Event<S3ObjectUpdatedEvent> s3UpdatedEvent,
                     RegionResolver regionResolver,
                     ObjectMapper objectMapper,
                     IamService iamService) {
        this(storageFactory, config, sqsService, snsService, lambdaServiceProvider,
                eventBridgeService, s3UpdatedEvent, regionResolver, objectMapper, iamService, Clock.systemUTC());
    }

    /**
     * Package-private constructor for testing.
     */
    S3Service(StorageBackend<String, Bucket> bucketStore,
              StorageBackend<String, S3Object> objectStore,
              Path dataRoot, boolean inMemory) {
        this(bucketStore, objectStore, defaultAnnotationStore(), defaultAccountPublicAccessBlockStore(),
                dataRoot, inMemory, null, null, null, null, null, null, null,
                null, "http://localhost:4566", JacksonConfig.jsonMapper(), false, false, null, false);
    }

    S3Service(StorageBackend<String, Bucket> bucketStore,
              StorageBackend<String, S3Object> objectStore,
              Path dataRoot, boolean inMemory, Clock clock, long restoreCompletionDelaySeconds) {
        this(bucketStore, objectStore, defaultAnnotationStore(), defaultAccountPublicAccessBlockStore(),
                dataRoot, inMemory, null, null, null, null, null, null, null,
                null, "http://localhost:4566", JacksonConfig.jsonMapper(), false, false, null, false,
                clock, restoreCompletionDelaySeconds);
    }

    S3Service(StorageBackend<String, Bucket> bucketStore,
              StorageBackend<String, S3Object> objectStore,
              Path dataRoot, boolean inMemory,
              boolean enforceAuth, IamService iamService) {
        this(bucketStore, objectStore, defaultAnnotationStore(), defaultAccountPublicAccessBlockStore(),
                dataRoot, inMemory, null, null, null, null, null, null, null,
                null, "http://localhost:4566", JacksonConfig.jsonMapper(), enforceAuth, false, iamService, false);
    }

    /** Package-private constructor for testing account-level Block Public Access persistence. */
    S3Service(StorageBackend<String, Bucket> bucketStore,
              StorageBackend<String, S3Object> objectStore,
              AccountAwareStorageBackend<String> accountPublicAccessBlockStore,
              Path dataRoot, boolean inMemory) {
        this(bucketStore, objectStore, defaultAnnotationStore(), accountPublicAccessBlockStore,
                dataRoot, inMemory, null, null, null, null, null, null, null,
                null, "http://localhost:4566", JacksonConfig.jsonMapper(), false, false, null, false);
    }

    /** Package-private constructor for testing the global-bucket-namespace resolution flag. */
    S3Service(StorageBackend<String, Bucket> bucketStore,
              StorageBackend<String, S3Object> objectStore,
              Path dataRoot, boolean inMemory, boolean globalBucketNamespace) {
        this(bucketStore, objectStore, defaultAnnotationStore(), defaultAccountPublicAccessBlockStore(),
                dataRoot, inMemory, null, null, null, null, null, null, null,
                null, "http://localhost:4566", JacksonConfig.jsonMapper(), false, false, null, globalBucketNamespace);
    }

    S3Service(StorageBackend<String, Bucket> bucketStore,
              StorageBackend<String, S3Object> objectStore,
              Path dataRoot, boolean inMemory,
              LambdaService lambdaService,
              RegionResolver regionResolver) {
        this(bucketStore, objectStore, defaultAnnotationStore(), defaultAccountPublicAccessBlockStore(),
                dataRoot, inMemory, null, null, lambdaService, null, null, null, null,
                regionResolver, "http://localhost:4566", JacksonConfig.jsonMapper(), false, false, null, false);
    }

    S3Service(StorageBackend<String, Bucket> bucketStore,
              StorageBackend<String, S3Object> objectStore,
              Path dataRoot, boolean inMemory,
              LambdaInvoker lambdaInvoker,
              RegionResolver regionResolver) {
        this(bucketStore, objectStore, defaultAnnotationStore(), defaultAccountPublicAccessBlockStore(),
                dataRoot, inMemory, null, null, null, null, lambdaInvoker, null, null,
                regionResolver, "http://localhost:4566", JacksonConfig.jsonMapper(), false, false, null, false);
    }

    /** In-memory account-level Block Public Access store for the package-private test constructors. */
    private static AccountAwareStorageBackend<String> defaultAccountPublicAccessBlockStore() {
        return AccountAwareStorageBackend.inMemory("000000000000");
    }

    /** In-memory annotation store for the package-private test constructors. */
    private static AccountAwareStorageBackend<ObjectAnnotation> defaultAnnotationStore() {
        return AccountAwareStorageBackend.inMemory("000000000000");
    }

    private S3Service(StorageBackend<String, Bucket> bucketStore,
                      StorageBackend<String, S3Object> objectStore,
                      AccountAwareStorageBackend<ObjectAnnotation> annotationStore,
                      AccountAwareStorageBackend<String> accountPublicAccessBlockStore,
                      Path dataRoot, boolean inMemory, SqsService sqsService, SnsService snsService,
                      LambdaService lambdaService,
                      Instance<LambdaService> lambdaServiceProvider,
                      LambdaInvoker lambdaInvoker,
                      EventBridgeService eventBridgeService,
                      Event<S3ObjectUpdatedEvent> s3UpdatedEvent,
                      RegionResolver regionResolver, String baseUrl, ObjectMapper objectMapper,
                      boolean enforceAuth, boolean enforceIam, IamService iamService,
                      boolean globalBucketNamespace) {
        this(bucketStore, objectStore, annotationStore, accountPublicAccessBlockStore,
                dataRoot, inMemory, sqsService, snsService, lambdaService, lambdaServiceProvider,
                lambdaInvoker, eventBridgeService, s3UpdatedEvent, regionResolver, baseUrl,
                objectMapper, enforceAuth, enforceIam, iamService, globalBucketNamespace,
                Clock.systemUTC(), 0);
    }

    private S3Service(StorageBackend<String, Bucket> bucketStore,
                      StorageBackend<String, S3Object> objectStore,
                      AccountAwareStorageBackend<ObjectAnnotation> annotationStore,
                      AccountAwareStorageBackend<String> accountPublicAccessBlockStore,
                      Path dataRoot, boolean inMemory, SqsService sqsService, SnsService snsService,
                      LambdaService lambdaService,
                      Instance<LambdaService> lambdaServiceProvider,
                      LambdaInvoker lambdaInvoker,
                      EventBridgeService eventBridgeService,
                      Event<S3ObjectUpdatedEvent> s3UpdatedEvent,
                      RegionResolver regionResolver, String baseUrl, ObjectMapper objectMapper,
                      boolean enforceAuth, boolean enforceIam, IamService iamService,
                      boolean globalBucketNamespace, Clock clock, long restoreCompletionDelaySeconds) {
        this(bucketStore, objectStore, annotationStore, accountPublicAccessBlockStore, dataRoot, inMemory, sqsService,
                snsService, lambdaService, lambdaServiceProvider, lambdaInvoker, eventBridgeService, s3UpdatedEvent,
                regionResolver, baseUrl, objectMapper, enforceAuth, enforceIam, iamService, globalBucketNamespace,
                clock, restoreCompletionDelaySeconds, null, null);
    }

    private S3Service(StorageBackend<String, Bucket> bucketStore,
                      StorageBackend<String, S3Object> objectStore,
                      AccountAwareStorageBackend<ObjectAnnotation> annotationStore,
                      AccountAwareStorageBackend<String> accountPublicAccessBlockStore,
                      Path dataRoot, boolean inMemory, SqsService sqsService, SnsService snsService,
                      LambdaService lambdaService,
                      Instance<LambdaService> lambdaServiceProvider,
                      LambdaInvoker lambdaInvoker,
                      EventBridgeService eventBridgeService,
                      Event<S3ObjectUpdatedEvent> s3UpdatedEvent,
                      RegionResolver regionResolver, String baseUrl, ObjectMapper objectMapper,
                      boolean enforceAuth, boolean enforceIam, IamService iamService,
                      boolean globalBucketNamespace, Clock clock, long restoreCompletionDelaySeconds,
                      RequestEndpoints requestEndpoints, ServiceCallAuthorizer serviceCalls) {
        this.bucketStore = bucketStore;
        this.objectStore = objectStore;
        this.annotationStore = annotationStore;
        this.accountPublicAccessBlockStore = accountPublicAccessBlockStore;
        this.dataRoot = dataRoot;
        this.inMemory = inMemory;
        this.sqsService = sqsService;
        this.snsService = snsService;
        this.lambdaService = lambdaService;
        this.lambdaServiceProvider = lambdaServiceProvider;
        this.lambdaInvoker = lambdaInvoker;
        this.eventBridgeService = eventBridgeService;
        this.s3UpdatedEvent = s3UpdatedEvent;
        this.regionResolver = regionResolver;
        this.baseUrl = baseUrl;
        this.objectMapper = objectMapper;
        this.enforceAuth = enforceAuth;
        this.enforceIam = enforceIam;
        this.iamService = iamService;
        this.globalBucketNamespace = globalBucketNamespace;
        this.policyEvaluator = new IamPolicyEvaluator(objectMapper);
        this.clock = clock;
        this.restoreCompletionDelaySeconds = Math.max(0, restoreCompletionDelaySeconds);
        this.requestEndpoints = requestEndpoints;
        this.serviceCalls = serviceCalls;
        if (!inMemory) {
            try {
                Files.createDirectories(dataRoot);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to create S3 data directory: " + dataRoot, e);
            }
            deleteMultipartFiles();
        }
    }

    public void clear() {
        memoryDataStore.clear();
        memoryAnnotationStore.clear();
        memoryMultipartStore.clear();
        multipartUploads.clear();
        removedMultipartPositions.clear();
        removedVersionPositions.clear();
        if (!inMemory) {
            // The reset above erases the annotation metadata through storageFactory.clearAll(),
            // so detached .s3ann payload files become unreachable: sweep the annotation payload
            // root for every account partition (reset runs outside request context, so the
            // default account alone is not enough). Mirrors the metadata erase; the pre-existing
            // .s3data behavior is unchanged.
            deleteAnnotationPayloadRoots();
            deleteMultipartFiles();
        }
    }

    /**
     * Removes the bytes of the account's objects and annotations, and the multipart uploads to its buckets. The
     * buckets go first, so that no write puts bytes back.
     */
    @Override
    public void purgeAccount(String accountId) {
        deleteBucketsForPurge(accountId);
        for (MultipartUpload upload : multipartUploads.values()) {
            if (accountId.equals(upload.getOwnerAccountId())) {
                withMultipartOperationLock(upload.getBucket(), upload.getUploadId(), () -> {
                    if (!inMemory) {
                        // First, so that an upload whose files stay is still there for the next purge.
                        deleteForPurge(dataRoot.resolve(".multipart").resolve(upload.getUploadId()));
                    }
                    cleanupMultipart(upload.getUploadId());
                });
            }
        }
        if (inMemory) {
            String prefix = accountId + "/";
            memoryDataStore.keySet().removeIf(key -> key.startsWith(prefix));
            memoryAnnotationStore.keySet().removeIf(key -> key.startsWith(prefix));
            return;
        }
        deleteForPurge(dataRoot.resolve(ACCOUNT_STORAGE_ROOT).resolve(accountId));
    }

    /**
     * Deletes the account's buckets under the locks {@link #deleteBucket} takes: a write under way has stored its
     * bytes by then, and one that comes later finds no bucket.
     */
    private void deleteBucketsForPurge(String accountId) {
        AccountAwareStorageBackend<Bucket> aware = accountAwareBucketStore();
        if (aware == null) {
            return;
        }
        for (String bucketName : aware.keysIncludingLegacyForAccount(accountId, key -> true)) {
            withMultipartBucketWriteLock(bucketName, () ->
                    AccountAwareStorageBackend.readInAccount(aware, accountId, bucketName).ifPresent(bucket -> {
                        synchronized (bucket) {
                            AccountAwareStorageBackend.deleteInRecordAccount(aware, accountId, bucketName);
                        }
                    }));
        }
    }

    private static void deleteForPurge(Path directory) {
        try {
            FileTrees.delete(directory);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to delete the S3 files of a closed account in " + directory, e);
        }
    }

    /**
     * Deletes the part and assembled files of every multipart upload. Uploads are tracked only in
     * memory, so at startup or after a reset these files belong to uploads that no longer exist, and
     * an assembly a crash interrupted can be as large as the object it was building.
     */
    private void deleteMultipartFiles() {
        Path multipartRoot = dataRoot.resolve(".multipart");
        if (!Files.isDirectory(multipartRoot)) {
            return;
        }
        try (Stream<Path> uploads = Files.list(multipartRoot)) {
            long count = uploads.count();
            if (count > 0) {
                LOG.infov("Removing the files of {0} multipart uploads that no longer exist under {1}", count, multipartRoot);
            }
        } catch (IOException e) {
            LOG.warnv(e, "Failed to list {0} before removing it", multipartRoot);
        }
        deleteDirectory(multipartRoot);
    }

    private void deleteAnnotationPayloadRoots() {
        Path accountsRoot = dataRoot.resolve(ACCOUNT_STORAGE_ROOT);
        if (!Files.isDirectory(accountsRoot)) {
            return;
        }
        try (var accounts = Files.list(accountsRoot)) {
            for (Path account : accounts.toList()) {
                Path annotationsRoot = account.resolve(ANNOTATION_STORAGE_ROOT);
                if (Files.isDirectory(annotationsRoot)) {
                    deleteDirectory(annotationsRoot);
                }
            }
        } catch (IOException e) {
            LOG.errorv(e, "Failed to reset annotation payload files under {0}", accountsRoot);
        }
    }

    public Bucket createBucket(String bucketName, String region) {
        return createBucket(bucketName, region, null, null, null, null, null, null, null);
    }

    public Bucket createBucket(String bucketName, String region, String requestedOwnership,
                               String cannedAcl, String grantRead, String grantWrite,
                               String grantFullControl, String grantReadAcp, String grantWriteAcp) {
        return createBucket(bucketName, region, requestedOwnership, cannedAcl, grantRead, grantWrite,
                grantFullControl, grantReadAcp, grantWriteAcp, Map.of());
    }

    /**
     * CreateBucket with the tags its {@code CreateBucketConfiguration} carries, set on the new bucket before it is
     * stored, so no other request sees it untagged; a repeated create of a bucket the caller already owns, which the
     * default Region answers as done, leaves that bucket's tags as they are, ABAC or not.
     */
    public Bucket createBucket(String bucketName, String region, String requestedOwnership,
                               String cannedAcl, String grantRead, String grantWrite,
                               String grantFullControl, String grantReadAcp, String grantWriteAcp,
                               Map<String, String> tags) {
        return createBucket(bucketName, region, requestedOwnership, cannedAcl, grantRead, grantWrite,
                grantFullControl, grantReadAcp, grantWriteAcp, tags, null);
    }

    /**
     * CreateBucket with the reported location constraint its body carried, so GetBucketLocation can
     * return the legacy {@code EU} value for a bucket whose canonical Region is {@code eu-west-1}.
     */
    public Bucket createBucket(String bucketName, String region, String requestedOwnership,
                               String cannedAcl, String grantRead, String grantWrite,
                               String grantFullControl, String grantReadAcp, String grantWriteAcp,
                               Map<String, String> tags, String locationConstraint) {
        return createBucket(bucketName, region, requestedOwnership, cannedAcl, grantRead, grantWrite,
                grantFullControl, grantReadAcp, grantWriteAcp, false, false, tags, locationConstraint);
    }

    /** Creates an account-scoped Floci staging bucket, independently of the public bucket namespace. */
    public Bucket createInternalBucket(String bucketName, String region) {
        return createBucket(bucketName, region, null, null, null, null, null, null, null, true, false, Map.of(), null);
    }

    /** Creates service-owned S3 state without adding a bucket to the customer's ListBuckets result. */
    public Bucket createServiceOwnedBucket(String bucketName, String region) {
        return createBucket(bucketName, region, null, null, null, null, null, null, null, true, true, Map.of(), null);
    }

    private Bucket createBucket(String bucketName, String region, String requestedOwnership,
                                String cannedAcl, String grantRead, String grantWrite,
                                String grantFullControl, String grantReadAcp, String grantWriteAcp,
                                boolean internal, boolean serviceOwned, Map<String, String> tags,
                                String locationConstraint) {
        requirePathSafeBucketName(bucketName);
        String ownership = requestedOwnership == null ? "BucketOwnerEnforced" : requestedOwnership;
        if (!OBJECT_OWNERSHIP_VALUES.contains(ownership)) {
            throw new AwsException("InvalidArgument", "Invalid x-amz-object-ownership value: " + ownership, 400);
        }
        String resolvedAcl = resolveObjectAclXml(cannedAcl, grantRead, grantWrite,
                grantFullControl, grantReadAcp, grantWriteAcp);
        // The S3 user guide's ACL overview says S3 ignores some canned ACLs where a bucket is created with them.
        String requestedAcl = IamAuthorizedActions.cannedAcl(cannedAcl)
                .filter(acl -> acl.ignoredCreating().contains("bucket")).isPresent() ? null : resolvedAcl;
        if ("BucketOwnerEnforced".equals(ownership)
                && (!isBlank(grantRead) || !isBlank(grantWrite) || !isBlank(grantReadAcp)
                || !isBlank(grantWriteAcp)
                || (!isBlank(grantFullControl) && !isOnlyOwnerFullControlGrant(ownerId(), grantFullControl))
                || S3AclPublicAccessEvaluator.aclGrantsNonOwner(requestedAcl, ownerId()))) {
            throw new AwsException("InvalidBucketAclWithObjectOwnership",
                    "Bucket cannot have ACLs set with ObjectOwnership's BucketOwnerEnforced setting", 400);
        }
        if (S3AclPublicAccessEvaluator.aclIsPublic(requestedAcl) && S3BlockPublicAccessRefusals.refuses("CreateBucket",
                NEW_BUCKET_BLOCK_PUBLIC_ACCESS.mostRestrictive(accountBlockPublicAccess(ownerId())),
                accessPointBlockPublicAccess(bucketName), S3BlockPublicAccessSettings.NONE)) {
            throw new AwsException("InvalidBucketAclWithBlockPublicAccessError",
                    "Bucket cannot have public ACLs set with BlockPublicAccess enabled", 400);
        }
        // Share deletion's name lock so checking availability and publishing an owner are atomic.
        return withLock(multipartBucketLock(bucketName).writeLock(),
                () -> createBucketLocked(bucketName, region, ownership, requestedAcl, internal, serviceOwned, tags,
                        locationConstraint));
    }

    private Bucket createBucketLocked(String bucketName, String region, String ownership, String requestedAcl,
                                      boolean internal, boolean serviceOwned, Map<String, String> tags,
                                      String locationConstraint) {
        Optional<Bucket> existing = bucketStore.get(bucketName);
        if (existing.isPresent()) {
            Bucket bucket = existing.get();
            if (!internal && bucket.isServiceOwned()) {
                throw bucketAlreadyExists();
            }
            if (!internal && isDefaultS3Region(bucket.getRegion()) && isDefaultS3Region(region)) {
                LOG.infov("Bucket already exists in default region, treating CreateBucket as idempotent: {0}", bucketName);
                return bucket;
            }
            throw new AwsException("BucketAlreadyOwnedByYou",
                    "Your previous request to create the named bucket succeeded and you already own it.", 409);
        }
        if (!internal && globalBucketNamespace && resolveBucketEntry(bucketName).isPresent()) {
            throw bucketAlreadyExists();
        }

        Bucket bucket = new Bucket(bucketName);
        bucket.setRegion(region);
        bucket.setLocationConstraint(locationConstraint);
        bucket.setServiceOwned(serviceOwned);
        bucket.setOwnershipControlsConfiguration(ownershipControlsXml(ownership));
        bucket.setAcl(requestedAcl);
        if (!tags.isEmpty()) {
            bucket.setTags(new HashMap<>(tags));
        }
        bucketStore.put(bucketName, bucket);
        LOG.infov("Created bucket: {0} in region: {1}", bucketName, region);
        return bucket;
    }

    private static AwsException bucketAlreadyExists() {
        return new AwsException("BucketAlreadyExists",
                "The requested bucket name is not available. The bucket namespace is shared by all users of the system. "
                        + "Please select a different name and try again.",
                409);
    }

    private static String ownershipControlsXml(String ownership) {
        return new XmlBuilder()
                .start("OwnershipControls", AwsNamespaces.S3)
                .start("Rule")
                .elem("ObjectOwnership", ownership)
                .end("Rule")
                .end("OwnershipControls")
                .build();
    }

    private static boolean isDefaultS3Region(String region) {
        return region == null || region.isBlank() || "us-east-1".equalsIgnoreCase(region); // partition-literal: S3's idempotent CreateBucket rule is literally us-east-1 in every partition
    }

    public void deleteBucket(String bucketName) {
        withMultipartBucketWriteLock(bucketName, () -> {
            ensureBucketExists(bucketName);
            Bucket bucket = bucketStore.get(bucketName)
                    .orElseThrow(() -> noSuchBucket());

            // Multipart operations take the stripe before the bucket monitor, so a delete cannot
            // sweep their temporary parts or miss an upload created just after its scan.
            synchronized (bucket) {
                deleteBucketLocked(bucketName, bucket.getVersioningStatus() != null);
            }
            LOG.infov("Deleted bucket: {0}", bucketName);
        });
    }

    private void deleteBucketLocked(String bucketName, boolean hasVersioningState) {
        if (!objectStore.scan(key -> key.startsWith(bucketPrefix(bucketName))).isEmpty()) {
            throw new AwsException("BucketNotEmpty",
                    hasVersioningState
                            ? "The bucket you tried to delete is not empty. You must delete all versions in the bucket."
                            : "The bucket you tried to delete is not empty", 409);
        }
        S3AccessPointService apService = resolveAccessPointService();
        if (apService != null && apService.hasAccessPointsForBucket(ownerId(), bucketName)) {
            throw new AwsException("BucketHasAccessPointsAttached",
                    "Bucket has access points attached and cannot be deleted.", 400);
        }

        // Outstanding uploads belong to this bucket incarnation. Do not let a later
        // owner of the same name discover or complete them.
        for (MultipartUpload upload : multipartUploads.values()) {
            if (bucketName.equals(upload.getBucket()) && ownerId().equals(upload.getOwnerAccountId())) {
                cleanupMultipart(upload.getUploadId());
            }
        }

        bucketStore.delete(bucketName);
        deleteAllAnnotationsForBucket(bucketName);
        if (inMemory) {
            String prefix = ownerId() + "/" + bucketName + "/";
            memoryDataStore.keySet().removeIf(k -> k.startsWith(prefix));
            memoryAnnotationStore.keySet().removeIf(k -> k.startsWith(prefix));
        } else {
            deleteDirectory(bucketDirectory(dataRoot.resolve(ACCOUNT_STORAGE_ROOT).resolve(ownerId()),
                    bucketName));
            deleteDirectory(bucketDirectory(dataRoot.resolve(ACCOUNT_STORAGE_ROOT).resolve(ownerId())
                    .resolve(ANNOTATION_STORAGE_ROOT), bucketName));
        }
    }

    public List<Bucket> listBuckets() {
        return bucketStore.scan(key -> true).stream()
                .filter(bucket -> !bucket.isServiceOwned() && !isScratchBucket(bucket))
                .filter(bucket -> !bucket.getName().endsWith(TABLE_WAREHOUSE_BUCKET_SUFFIX))
                .toList();
    }

    public PaginatedResult<Bucket> listBuckets(Integer maxBuckets, String continuationToken,
                                               String prefix, String bucketRegion) {
        if (maxBuckets != null && (maxBuckets < 1 || maxBuckets > MAX_LIST_BUCKETS)) {
            throw new AwsException("InvalidArgument",
                    "max-buckets must be between 1 and " + MAX_LIST_BUCKETS + ".", 400);
        }
        List<Bucket> buckets = listBuckets().stream()
                .filter(bucket -> prefix == null || bucket.getName().startsWith(prefix))
                .filter(bucket -> bucketRegion == null || bucketRegion.isBlank()
                        || bucketRegion.equals(listedBucketRegion(bucket)))
                .toList();
        return Pagination.paginate(buckets, Bucket::getName,
                maxBuckets == null ? Integer.MAX_VALUE : maxBuckets, continuationToken,
                "buckets:" + ownerId(),
                token -> new AwsException("InvalidArgument", "The continuation token provided is incorrect.", 400));
    }

    /**
     * The Region {@code ListBuckets} reports for a bucket, and the one its {@code bucket-region} filter
     * matches against: the Region the bucket records, or the configured default for a bucket stored before
     * buckets recorded their Region. Reporting and filtering have to agree, or a filtered page lists a
     * bucket under a Region the caller did not ask for.
     */
    String listedBucketRegion(Bucket bucket) {
        String region = bucket.getRegion();
        if (region != null && !region.isBlank()) {
            return region;
        }
        return regionResolver == null ? null : regionResolver.getDefaultRegion();
    }

    private static boolean isScratchBucket(Bucket bucket) {
        return Arrays.stream(S3ScratchSpace.values()).anyMatch(space -> space.matchesBucket(bucket));
    }

    /** Not for authorization: it can resolve another account's bucket. Use the overload that names the account. */
    public boolean isScratchBucket(String bucketName) {
        return resolveBucket(bucketName).filter(S3Service::isScratchBucket).isPresent();
    }

    /**
     * Whether {@code accountId} itself owns the scratch bucket. With a global bucket namespace the plain
     * lookup falls back to another account's bucket of the same name, which a transfer session must never reach.
     */
    public boolean isScratchBucket(String bucketName, String accountId) {
        return accountId != null && resolveBucketEntry(bucketName)
                .filter(entry -> accountId.equals(entry.account()))
                .map(AccountAwareStorageBackend.OwnedEntry::value)
                .filter(S3Service::isScratchBucket)
                .isPresent();
    }

    public String getBucketOwnerAccountId(String bucketName) {
        return resolveBucketEntry(bucketName)
                .map(AccountAwareStorageBackend.OwnedEntry::account)
                .orElseThrow(() -> noSuchBucket());
    }

    boolean bucketOwnershipIsEnforced(String bucketName) {
        return resolveBucketEntry(bucketName)
                .map(entry -> ownershipIsEnforced(entry.value()))
                .orElseThrow(() -> noSuchBucket());
    }

    public void putBucketLogging(String bucketName, String loggingConfigurationXml) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());

        String targetName = XmlParser.extractFirst(loggingConfigurationXml, "TargetBucket", null);
        if (targetName == null) {
            if (XmlParser.extractElementTree(loggingConfigurationXml, "LoggingEnabled") != null) {
                throw new AwsException("MalformedXML",
                        "The XML you provided was not well-formed or did not validate against our published schema", 400);
            }
            updateBucket(bucketName, bucket, () -> bucket.setLoggingConfiguration(null));
        } else {
            // The bucket store scopes both lookups to the source owner, even with a global namespace.
            Bucket target = bucketStore.get(targetName).orElseThrow(() -> new AwsException(
                    "InvalidTargetBucketForLogging", "The target bucket for logging does not exist", 400));
            if (!Objects.equals(listedBucketRegion(bucket), listedBucketRegion(target))) {
                throw new AwsException("CrossLocationLoggingProhibited",
                        "Cross-location logging not allowed. Buckets in one geographic location cannot log information "
                                + "to a bucket in another location.", 403);
            }
            updateBucket(bucketName, bucket, () -> bucket.setLoggingConfiguration(loggingConfigurationXml));
        }
    }

    public String getBucketLogging(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());

        if (bucket.getLoggingConfiguration() == null || bucket.getLoggingConfiguration().isBlank()) {
            return new XmlBuilder()
                    .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .start("BucketLoggingStatus", AwsNamespaces.S3)
                    .end("BucketLoggingStatus")
                    .build();
        }

        return bucket.getLoggingConfiguration();
    }

    /**
     * The bucket's server access log, in the account that owns it, which a request from another account reaches with
     * {@code globalBucketNamespace} as it reaches the bucket; empty when the bucket logs nothing, or there is none.
     */
    Optional<S3AccessLogs.Log> accessLog(String bucketName) {
        return resolveBucketEntry(bucketName).flatMap(owned -> S3AccessLogTarget.parse(
                        owned.value().getLoggingConfiguration())
                .map(target -> new S3AccessLogs.Log(owned.account(), findBucketRegion(bucketName).orElse(null),
                        bucketName, target)));
    }

    public S3Object putObject(String bucketName, String key, byte[] data,
                              String contentType, Map<String, String> metadata) {
        return putObject(bucketName, key, data, contentType, metadata, new PutObjectOptions());
    }

    public S3Object putObject(String bucketName, String key, byte[] data,
                              String contentType, Map<String, String> metadata,
                              String objectLockMode, Instant retainUntilDate, String legalHoldStatus) {
        return putObject(bucketName, key, data, contentType, metadata,
                new PutObjectOptions()
                        .withObjectLockMode(objectLockMode)
                        .withRetainUntilDate(retainUntilDate)
                        .withLegalHoldStatus(legalHoldStatus));
    }

    public S3Object putObject(String bucketName, String key, byte[] data,
                              String contentType, Map<String, String> metadata, String storageClass,
                              String objectLockMode, Instant retainUntilDate, String legalHoldStatus) {
        return putObject(bucketName, key, data, contentType, metadata,
                new PutObjectOptions()
                        .withStorageClass(storageClass)
                        .withObjectLockMode(objectLockMode)
                        .withRetainUntilDate(retainUntilDate)
                        .withLegalHoldStatus(legalHoldStatus));
    }

    public S3Object putObject(String bucketName, String key, byte[] data,
                              String contentType, Map<String, String> metadata, String storageClass,
                              String contentEncoding,
                              String objectLockMode, Instant retainUntilDate, String legalHoldStatus,
                              String contentDisposition, String cacheControl, String serverSideEncryption, String acl) {
        return putObject(bucketName, key, data, contentType, metadata,
                new PutObjectOptions()
                        .withStorageClass(storageClass)
                        .withContentEncoding(contentEncoding)
                        .withObjectLockMode(objectLockMode)
                        .withRetainUntilDate(retainUntilDate)
                        .withLegalHoldStatus(legalHoldStatus)
                        .withContentDisposition(contentDisposition)
                        .withCacheControl(cacheControl)
                        .withServerSideEncryption(serverSideEncryption)
                        .withAcl(acl));
    }

    public S3Object putObject(String bucketName, String key, byte[] data,
                              String contentType, Map<String, String> metadata, PutObjectOptions options) {
        return putObject(null, bucketName, key, data, contentType, metadata, options);
    }

    /**
     * Stores an object written by {@code writerAccount}, as
     * {@link #postObject(String, String, String, byte[], String, Map, PutObjectOptions)} does, without changing the
     * request scope that resolves the bucket. The request's account where null.
     */
    public S3Object putObject(String writerAccount, String bucketName, String key, byte[] data,
                              String contentType, Map<String, String> metadata, PutObjectOptions options) {
        return createObject(writerAccount, bucketName, key, data, contentType, metadata,
                (options != null ? options : new PutObjectOptions()).withStoringOperation("PutObject"),
                "ObjectCreated:Put");
    }

    /** Like {@link #putObject(String, String, byte[], String, Map)}, with the body read from a stream. */
    public S3Object putObjectFromStream(String bucketName, String key, InputStream body,
                                        String contentType, Map<String, String> metadata) {
        return putObject(bucketName, key, body, UploadChecksums.NONE, contentType, metadata, new PutObjectOptions());
    }

    /**
     * Stores an object streamed from {@code body}, checked against {@code checksums}, without holding
     * it in memory in the disk-backed modes. Everything the request alone decides is checked before
     * any of the body is read, so a write that cannot succeed fails without transferring it. The body
     * is staged on disk with its ETag and checksum worked out as it arrives, then moved into place
     * like an assembled multipart object. A body of more than 5 GiB, the most S3 takes in one
     * PutObject, fails with EntityTooLarge as soon as it passes that.
     */
    S3Object putObject(String bucketName, String key, InputStream body, UploadChecksums checksums,
                       String contentType, Map<String, String> metadata, PutObjectOptions options) {
        return putObject(bucketName, key, body, checksums, contentType, metadata, options, -1);
    }

    S3Object putObject(String bucketName, String key, InputStream body, UploadChecksums checksums,
                       String contentType, Map<String, String> metadata, PutObjectOptions options,
                       long declaredSize) {
        requirePublicObjectKey(key);
        PutObjectOptions effectiveOptions = (options != null ? options : new PutObjectOptions())
                .withStoringOperation("PutObject");
        checksums.requireWellFormedContentMd5();
        AccountAwareStorageBackend.OwnedEntry<Bucket> checkedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        rejectUploadAclWhenOwnershipEnforced(checkedBucket.value(), checkedBucket.account(), effectiveOptions, ownerId());
        rejectObjectLockWithoutLockEnabled(checkedBucket.value(), effectiveOptions);
        String normalizedServerSideEncryption = normalizeServerSideEncryption(effectiveOptions.getServerSideEncryption());
        SseCustomerKey customerKey = validateSseCustomerKey(effectiveOptions.getSseCustomerAlgorithm(),
                effectiveOptions.getSseCustomerKey(), effectiveOptions.getSseCustomerKeyMd5());
        rejectConflictingServerSideEncryption(normalizedServerSideEncryption, customerKey);
        rejectBlockedSseCustomerEncryption(checkedBucket.value(), bucketName, key, customerKey);
        rejectKmsKeyIdWithoutKmsEncryption(normalizedServerSideEncryption, effectiveOptions.getSseKmsKeyId());
        ChecksumAlgorithm declared = ChecksumAlgorithm.fromWireValue(effectiveOptions.getChecksumAlgorithm());
        // Checked again under the bucket lock when the object is stored; this only spares a transfer.
        checkWritePreconditions(bucketName, key, effectiveOptions.getIfMatch(), effectiveOptions.getIfNoneMatch());
        // A checksum the client sent is stored as sent; otherwise the declared algorithm's, or CRC64NVME.
        ChecksumAlgorithm computed = effectiveOptions.getClientChecksum() != null ? null
                : declared != null ? declared : ChecksumAlgorithm.CRC64NVME;
        Long scratchLimit = scratchWriteLimit(bucketName, key);
        if (scratchLimit != null) {
            if (declaredSize > scratchLimit) {
                throw scratchWriteTooLarge(scratchLimit);
            }
            body = limitScratchBody(body, scratchLimit, scratchLimit);
        }
        if (inMemory) {
            VerifiedBody verified = readVerified(body, checksums, "PutObject of " + bucketName + "/" + key,
                    declaredSize, computed);
            S3Object object = storeObject(checkedBucket, bucketName, key, new BytesBody(verified.data()),
                    contentType, metadata, verified.checksum(), null, effectiveOptions, verified.eTag());
            fireNotifications(bucketName, key, "ObjectCreated:Put", object);
            return object;
        }

        DigestingInputStream digests = new DigestingInputStream(body,
                digestAlgorithms(checksums, computed), MAX_PUT_OBJECT_SIZE);
        Path staged = stageBody(digests);
        try {
            checksums.verify(digests.md5(), digests::checksum);
            verifyChunkedTrailers(body, digests, checksums);
            S3Object object = storeObject(checkedBucket, bucketName, key, new AssembledBody(staged, digests.size()),
                    contentType, metadata, computedChecksum(digests, computed), null, effectiveOptions,
                    digests.eTag());
            fireNotifications(bucketName, key, "ObjectCreated:Put", object);
            return object;
        } finally {
            deleteQuietly(staged, "staged body of an object that was not stored");
        }
    }

    public S3Object postObject(String bucketName, String key, byte[] data,
                               String contentType, Map<String, String> metadata) {
        return postObject(bucketName, key, data, contentType, metadata, new PutObjectOptions());
    }

    public S3Object postObject(String bucketName, String key, byte[] data,
                               String contentType, Map<String, String> metadata, PutObjectOptions options) {
        return postObject(null, bucketName, key, data, contentType, metadata, options);
    }

    /**
     * A browser POST upload written by {@code writerAccount}, the account of the form's credential, as a PutObject is
     * written by its caller's: the object's owner where the bucket's ownership controls leave it to the writer, and
     * the account its KMS key is read in. The request's account where null.
     */
    public S3Object postObject(String writerAccount, String bucketName, String key, byte[] data,
                               String contentType, Map<String, String> metadata, PutObjectOptions options) {
        return createObject(writerAccount, bucketName, key, data, contentType, metadata,
                (options != null ? options : new PutObjectOptions())
                        .withStoringOperation(IamAuthorizedActions.postObjectFields()), "ObjectCreated:Post");
    }

    private S3Object createObject(String writerAccount, String bucketName, String key, byte[] data,
                                  String contentType, Map<String, String> metadata,
                                  PutObjectOptions options, String eventName) {
        S3Object object = storeObject(bucketName, key, new BytesBody(data), contentType, metadata, null, null,
                options, null, writerAccount == null ? ownerId() : writerAccount);
        fireNotifications(bucketName, key, eventName, object);
        return object;
    }

    private S3Object storeObject(String bucketName, String key, ObjectBody body,
                                 String contentType, Map<String, String> metadata,
                                 S3Checksum checksum, List<Part> parts, PutObjectOptions options, String eTag) {
        return storeObject(null, bucketName, key, body, contentType, metadata, checksum, parts,
                options, eTag, ownerId());
    }

    private S3Object storeObject(String bucketName, String key, ObjectBody body,
                                 String contentType, Map<String, String> metadata,
                                 S3Checksum checksum, List<Part> parts, PutObjectOptions options, String eTag,
                                 String aclRequestAccount) {
        return storeObject(null, bucketName, key, body, contentType, metadata, checksum, parts,
                options, eTag, aclRequestAccount);
    }

    /**
     * Stores the object, and with {@code checkedBucket} given, only in that bucket: an upload checked
     * against a bucket that was deleted while its body arrived fails with NoSuchBucket rather than
     * landing in a bucket created under the same name since, whose policy it was never checked
     * against. Without one, the bucket found here must still be there once its monitor is held.
     *
     * <p>A write that rests on a bucket ACL's grant admitting it in this request on who owns the object
     * under {@code key} ({@link S3OwnershipAdmissions}) is checked again under the bucket monitor, and
     * refused once the grant no longer admits it, as when another request has written the object since.
     */
    private S3Object storeObject(AccountAwareStorageBackend.OwnedEntry<Bucket> checkedBucket,
                                 String bucketName, String key, ObjectBody body,
                                 String contentType, Map<String, String> metadata,
                                 S3Checksum checksum, List<Part> parts, PutObjectOptions options, String eTag) {
        return storeObject(checkedBucket, bucketName, key, body, contentType, metadata, checksum,
                parts, options, eTag, ownerId());
    }

    private S3Object storeObject(AccountAwareStorageBackend.OwnedEntry<Bucket> checkedBucket,
                                 String bucketName, String key, ObjectBody body,
                                 String contentType, Map<String, String> metadata,
                                 S3Checksum checksum, List<Part> parts, PutObjectOptions options, String eTag,
                                 String aclRequestAccount) {
        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        Bucket bucket = ownedBucket.value();
        List<S3OwnershipAdmissions.Admission> admitted = S3OwnershipAdmissions.admitted(bucketName, key);
        synchronized (bucket) {
            requireNotDeleted(checkedBucket != null ? checkedBucket.value() : bucket, bucketName);
            requireStillAdmitted(admitted, bucketName, key);
            return storeObjectInternal(ownedBucket.account(), bucket, bucketName, key, body,
                    contentType, metadata, checksum, parts, options, eTag, aclRequestAccount);
        }
    }

    /**
     * Fails with NoSuchBucket once {@code bucket} is deleted, for a write that found it before it held the bucket's
     * monitor, which deleting the bucket also holds. A bucket is created once and keeps its instance until it is
     * deleted, so the instance tells one bucket of a name from another.
     */
    private void requireNotDeleted(Bucket bucket, String bucketName) {
        if (resolveBucketEntry(bucketName).map(current -> current.value() != bucket).orElse(true)) {
            throw noSuchBucket();
        }
    }

    /**
     * The body of an object being stored: bytes already in memory, or a file on disk, which is moved
     * into place instead of being read back.
     */
    private sealed interface ObjectBody permits BytesBody, AssembledBody {
        long size();
    }

    private record BytesBody(byte[] data) implements ObjectBody {
        @Override
        public long size() {
            return data.length;
        }
    }

    /**
     * A body already on disk that is moved into place: an assembled multipart object, the pinned file
     * of a copy source, or a streamed PutObject body. It is stored with an ETag and checksum worked
     * out beforehand, since computing either here would mean reading the whole file under the bucket
     * lock.
     */
    private record AssembledBody(Path file, long size) implements ObjectBody { }

    private S3Object storeObjectInternal(String bucketOwnerAccount, Bucket bucket,
                                         String bucketName, String key, ObjectBody body,
                                         String contentType, Map<String, String> metadata,
                                         S3Checksum checksum, List<Part> parts, PutObjectOptions options,
                                         String eTag, String aclRequestAccount) {
        PutObjectOptions effectiveOptions = options != null ? options : new PutObjectOptions();
        String normalizedServerSideEncryption = normalizeServerSideEncryption(effectiveOptions.getServerSideEncryption());
        SseCustomerKey sseCustomerKey = validateSseCustomerKey(effectiveOptions.getSseCustomerAlgorithm(), effectiveOptions.getSseCustomerKey(), effectiveOptions.getSseCustomerKeyMd5());
        rejectConflictingServerSideEncryption(normalizedServerSideEncryption, sseCustomerKey);
        rejectBlockedSseCustomerEncryption(bucket, bucketName, key, sseCustomerKey);
        rejectKmsKeyIdWithoutKmsEncryption(normalizedServerSideEncryption, effectiveOptions.getSseKmsKeyId());
        checkWritePreconditions(bucketName, key, effectiveOptions.getIfMatch(), effectiveOptions.getIfNoneMatch());

        byte[] data = body instanceof BytesBody bytes ? bytes.data() : null;
        S3Object object = new S3Object(bucketName, key, body.size(), contentType,
                eTag != null ? eTag : computeETag(data));
        String objectOwnerAccount = objectOwnerAccount(bucket, bucketOwnerAccount,
                aclRequestAccount, effectiveOptions.getAcl());
        object.setOwnerAccountId(objectOwnerAccount);
        object.setUploadingAccountId(aclRequestAccount);
        object.setData(data);
        if (metadata != null) {
            object.getMetadata().putAll(metadata);
        }
        object.setStorageClass(ObjectAttributeName.normalizeStorageClass(effectiveOptions.getStorageClass()));
        ChecksumAlgorithm validatedChecksumAlgorithm = ChecksumAlgorithm.fromWireValue(effectiveOptions.getChecksumAlgorithm());
        S3Checksum resolvedChecksum = checksum != null ? copyChecksum(checksum)
                : effectiveOptions.getClientChecksum() != null ? copyChecksum(effectiveOptions.getClientChecksum())
                : S3Checksum.fullObject(validatedChecksumAlgorithm, data);
        object.setChecksum(resolvedChecksum);
        object.setParts(Part.copyAll(parts));
        object.setContentEncoding(effectiveOptions.getContentEncoding());
        object.setContentDisposition(effectiveOptions.getContentDisposition());
        object.setCacheControl(effectiveOptions.getCacheControl());
        object.setWebsiteRedirectLocation(validatedWebsiteRedirectLocation(effectiveOptions.getWebsiteRedirectLocation()));
        // An object written with neither an encryption header nor an SSE-C key is encrypted with the
        // bucket's default encryption.
        ObjectEncryption encryption = normalizedServerSideEncryption == null && sseCustomerKey == null
                ? defaultEncryption(bucket)
                : new ObjectEncryption(normalizedServerSideEncryption, effectiveOptions.getSseKmsKeyId());
        object.setServerSideEncryption(encryption.algorithm());
        object.setSseKmsKeyId(encryption.keptKmsKeyId());
        object.setBucketKeyEnabled(usesBucketKey(bucket, encryption, effectiveOptions.getBucketKeyEnabled()));
        object.setSseKmsEncryptionContext(keptEncryptionContext(encryption,
                effectiveOptions.getSseKmsEncryptionContext()));
        if (sseCustomerKey != null) {
            object.setSseCustomerAlgorithm(sseCustomerKey.algorithm());
            object.setSseCustomerKeyMd5(sseCustomerKey.keyMd5());
        }
        Optional<String> acceptedAs = ownershipAcceptedAcl(bucket, bucketOwnerAccount, effectiveOptions,
                aclRequestAccount);
        rejectObjectLockWithoutLockEnabled(bucket, effectiveOptions);
        // An ACL a bucket whose ACLs are disabled accepts is stored as the canned ACL it is a form of, the owner's
        // FULL_CONTROL alone, whichever form it came in, as AWS's evaluation suite records it read back once ACLs are
        // enabled again (s3-oc-enforced-accepts-owner-only-canned-acls-on-put-object,
        // bucket-owner-preferred-restores-per-version-acls-after-enforcement).
        String objectAcl = acceptedAs.isPresent()
                ? cannedAclXml(objectOwnerAccount, bucketOwnerAccount, acceptedAs.get())
                : resolveObjectAclXml(objectOwnerAccount, bucketOwnerAccount,
                        effectiveOptions.getAcl(), effectiveOptions.getGrantRead(),
                        effectiveOptions.getGrantWrite(), effectiveOptions.getGrantFullControl(),
                        effectiveOptions.getGrantReadAcp(), effectiveOptions.getGrantWriteAcp());
        // A Block Public Access setting refuses the operation storing the object a public ACL where the generated
        // table says it does. The bucket and its owner are already resolved here, so they are read without a second
        // lookup.
        if (objectAcl != null && S3AclPublicAccessEvaluator.aclIsPublic(objectAcl)) {
            Optional<BlockPublicAccessSetting> refusing = S3BlockPublicAccessRefusals.refusing(
                    effectiveOptions.getStoringOperation(),
                    bucketBlockPublicAccess(bucket).mostRestrictive(accountBlockPublicAccess(bucketOwnerAccount)),
                    accessPointBlockPublicAccess(bucketName), S3BlockPublicAccessSettings.NONE);
            if (refusing.isPresent()) {
                LOG.debugv("Block Public Access rejected a public ACL on {0} {1}/{2}",
                        effectiveOptions.getStoringOperation(), bucketName, key);
                throw blockPublicAccessDenied(refusing.get(), effectiveOptions.getStoringOperation(), bucketName,
                        key, currentAccessKeyId());
            }
        }
        object.setAcl(objectAcl);
        if (effectiveOptions.getTagging() != null && !effectiveOptions.getTagging().isEmpty()) {
            object.setTags(new HashMap<>(effectiveOptions.getTagging()));
        }
        // Assigned before any metadata publication so persistent and WAL stores retain the same
        // write order used by in-memory promotion. A failed body write may consume a value, which
        // is harmless because sequencers only need to be monotonic for writes that become visible.
        object.setEventSequencer(nextEventSequencer());

        if (bucket.isVersioningEnabled()) {
            String versionId = UUID.randomUUID().toString();
            object.setVersionId(versionId);
            object.setLatest(true);
            // Doubles as this object's dataGeneration token (see the field's javadoc on
            // S3Object) - reusing versionId needs no extra random value.
            object.setDataGeneration(versionId);

            // Preserve the current null version before replacing its canonical body.
            String latestKey = objectKey(bucketName, key);
            S3Object nullVersionToArchive = null;
            S3Object previous = resolveObjectForAccount(bucketOwnerAccount, latestKey).orElse(null);
            if (previous != null) {
                S3Object prev = previous;
                if (prev.getVersionId() == null && !prev.isDeleteMarker()) {
                    // Preserve the current null body before the canonical file is replaced. Its
                    // metadata is copied and published only after the replacement body succeeds,
                    // so a failed PUT cannot demote or duplicate the still-current null version.
                    nullVersionToArchive = copyObject(prev);
                }
            }

            // Apply lock fields from request or bucket default
            applyObjectLock(object, bucket,
                    effectiveOptions.getObjectLockMode(),
                    effectiveOptions.getRetainUntilDate(),
                    effectiveOptions.getLegalHoldStatus());

            // Write the body before publishing metadata: getObject's optimistic read (see
            // getLatestObject) relies on a generation only ever becoming visible in objectStore
            // once its file is fully on disk, or a reader could see the new dataGeneration and
            // still read the previous write's bytes underneath it. Write the fresh, not-yet-
            // referenced versioned file first and the shared canonical file last: if the
            // versioned write fails, the canonical file - which unlocked GETs already associate
            // with the still-unpublished previous generation - is never touched, so a concurrent
            // GET can't observe corrupted "latest" bytes paired with the old metadata.
            S3Object priorNullHistory = nullVersionToArchive != null
                    ? resolveObjectForAccount(bucketOwnerAccount, versionedKey(bucketName, key, "null"))
                            .map(S3Service::copyObject).orElse(null)
                    : null;
            boolean archived = false;
            try {
                if (nullVersionToArchive != null) {
                    archiveCurrentFile(bucketOwnerAccount, bucketName, key);
                    archived = true;
                }
                if (body instanceof AssembledBody assembled) {
                    Path versionedPath = resolveVersionedPath(bucketOwnerAccount, bucketName, key, versionId);
                    moveIntoPlace(assembled.file(), versionedPath);
                    linkIntoPlace(versionedPath, resolveObjectPath(bucketOwnerAccount, bucketName, key));
                } else {
                    writeVersionedFile(bucketOwnerAccount, bucketName, key, versionId, data);
                    writeFile(bucketOwnerAccount, bucketName, key, data);
                }
                if (previous != null && (previous.getVersionId() != null || previous.isDeleteMarker())) {
                    previous.setLatest(false);
                    putObjectForAccount(bucketOwnerAccount,
                            versionedKey(bucketName, key, storedVersionId(previous)), previous);
                }
                if (nullVersionToArchive != null) {
                    nullVersionToArchive.setLatest(false);
                    putObjectForAccount(bucketOwnerAccount,
                            versionedKey(bucketName, key, "null"), nullVersionToArchive);
                }
                // Release the cached payload before publishing: once objectStore.put makes this
                // instance visible to other threads, a concurrent getObject can hold a reference to
                // it (copyObject reads getData() without any lock) and race this null-out otherwise.
                object.setData(null);
                // Store versioned copy and update latest pointer
                putObjectForAccount(bucketOwnerAccount, versionedKey(bucketName, key, versionId), object);
                putObjectForAccount(bucketOwnerAccount, latestKey, object);
            } catch (RuntimeException e) {
                if (archived) {
                    restoreNullAfterFailedWrite(bucketOwnerAccount, bucketName, key,
                            previous, priorNullHistory, versionId, e);
                }
                throw e;
            }
            LOG.debugv("Put versioned object: {0}/{1} v={2} ({3} bytes)", bucketName, key, versionId, body.size());
        } else {
            S3Object prev = resolveObjectForAccount(
                    bucketOwnerAccount, objectKey(bucketName, key)).orElse(null);
            // Check lock protection on the existing object before overwriting
            if (bucket.isObjectLockEnabled() && prev != null && !prev.isDeleteMarker()) {
                checkLockProtection(prev, false);
            }

            boolean hasArchivedNull = checkArchivedNullLock(bucketOwnerAccount, bucketName, key, false);

            // Apply lock fields from request or bucket default
            applyObjectLock(object, bucket,
                    effectiveOptions.getObjectLockMode(),
                    effectiveOptions.getRetainUntilDate(),
                    effectiveOptions.getLegalHoldStatus());

            // A fresh per-write token, compared by getObject's optimistic read against a
            // later re-read of this same field to detect a concurrent overwrite - see the
            // dataGeneration javadoc on S3Object.
            object.setDataGeneration(nextDataGeneration());

            // Write the body before publishing metadata - see the comment in the versioned
            // branch above; the same ordering requirement applies here.
            if (body instanceof AssembledBody assembled) {
                moveIntoPlace(assembled.file(), resolveObjectPath(bucketOwnerAccount, bucketName, key));
            } else {
                writeFile(bucketOwnerAccount, bucketName, key, data);
            }
            // Release the cached payload before publishing - see the comment in the versioned
            // branch above; the same race applies here.
            object.setData(null);
            try {
                putObjectForAccount(bucketOwnerAccount, objectKey(bucketName, key), object);
            } catch (RuntimeException e) {
                if (hasArchivedNull && prev != null) {
                    restoreCurrentAfterFailedPublication(bucketOwnerAccount, bucketName, key, prev, e);
                }
                throw e;
            }
            // In a suspended bucket the version or delete marker this write replaces stays as noncurrent.
            if (prev != null && prev.getVersionId() != null) {
                prev.setLatest(false);
                putObjectForAccount(bucketOwnerAccount, versionedKey(bucketName, key, prev.getVersionId()), prev);
            }
            // Retain archived null history and annotations until publication succeeds.
            // Annotation readers share this bucket monitor, so they cannot observe the
            // replacement with the old annotations while cleanup is pending.
            deleteArchivedNullVersion(bucketOwnerAccount, bucketName, key, false);
            deleteAllAnnotationsFor(bucketName, key, null);
            LOG.debugv("Put object: {0}/{1} ({2} bytes)", bucketName, key, body.size());
        }
        return object;
    }

    private void checkWritePreconditions(String bucketName, String key, String ifMatch, String ifNoneMatch) {
        if (ifMatch == null && ifNoneMatch == null) {
            return;
        }

        S3Object existing;
        try {
            existing = headObject(bucketName, key);
        }
        catch (AwsException e) {
            if ("NoSuchKey".equals(e.getErrorCode()) && ifMatch == null) {
                return;
            }
            throw e;
        }

        if (ifMatch != null && !eTagMatches(ifMatch, existing.getETag())) {
            throw new S3PreconditionFailedException("If-Match");
        }
        if (ifNoneMatch != null && eTagMatches(ifNoneMatch, existing.getETag())) {
            throw new S3PreconditionFailedException("If-None-Match");
        }
    }

    private boolean eTagMatches(String headerValue, String eTag) {
        String normalizedETag = normalizeEntityTag(eTag);
        for (String candidate : headerValue.split(",")) {
            String normalizedCandidate = normalizeEntityTag(candidate);
            if ("*".equals(normalizedCandidate) || normalizedCandidate.equals(normalizedETag)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Applies the {@code x-amz-copy-source-if-*} preconditions to the source of a copy. The pairing
     * rules are the ones S3 documents for CopyObject: a matching {@code if-match} makes
     * {@code if-unmodified-since} irrelevant, and a matching {@code if-none-match} fails whatever
     * {@code if-modified-since} says. Unlike a conditional GET, every failure is a 412, never a 304.
     * Dates compare at second precision, the resolution of an HTTP date and of Last-Modified. S3
     * documents no {@code <Condition>} value for these, so the error carries none, as a failed
     * conditional GET does here.
     */
    private void checkCopySourcePreconditions(S3Object source, CopySourceConditions conditions) {
        if (conditions == null) {
            return;
        }
        Instant lastModified = source.getLastModified().truncatedTo(ChronoUnit.SECONDS);
        if (conditions.ifMatch() != null && !eTagMatches(conditions.ifMatch(), source.getETag())) {
            throw new S3PreconditionFailedException(null);
        }
        if (conditions.ifUnmodifiedSince() != null && conditions.ifMatch() == null
                && lastModified.isAfter(conditions.ifUnmodifiedSince())) {
            throw new S3PreconditionFailedException(null);
        }
        if (conditions.ifNoneMatch() != null && eTagMatches(conditions.ifNoneMatch(), source.getETag())) {
            throw new S3PreconditionFailedException(null);
        }
        if (conditions.ifModifiedSince() != null && conditions.ifNoneMatch() == null
                && !lastModified.isAfter(conditions.ifModifiedSince())) {
            throw new S3PreconditionFailedException(null);
        }
    }

    static String normalizeEntityTag(String value) {
        String normalized = value == null ? "" : value.trim();
        if (normalized.length() >= 2 && normalized.startsWith("\"") && normalized.endsWith("\"")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return normalized;
    }

    /** Authorizes a listing of the bucket by {@code operation}, as the action the IAM table gives it. */
    public void authorizeListBucket(String operation, String bucketName, RequestAuthorization authorization) {
        authorizeBucketRead(bucketName, S3ObjectActions.forOperation(operation), authorization);
    }

    /** Authorizes a read of the object by {@code operation}, as the action the IAM table gives it. */
    public void authorizeGetObject(String operation, String bucketName, String key, String versionId,
                                   RequestAuthorization authorization) {
        authorizeReadOfObject(operation, bucketName, key, versionId, S3ObjectActions.forOperation(operation),
                authorization);
    }

    /**
     * Authorizes the read of the object a request setting a precondition compares against, as {@code action}, the one
     * the S3 user guide names for it ({@link IamAuthorizedActions#preconditions}). A missing object is told apart by
     * no other action, as the IAM table gives none for the request.
     */
    public void authorizePreconditionRead(String bucketName, String key, String action,
                                          RequestAuthorization authorization) {
        authorizeReadOfObject(null, bucketName, key, null, action, authorization);
    }

    /**
     * Authorizes the read of a copy's source as {@code action}, the one the IAM table gives the copy
     * ({@link IamAuthorizedActions#copySource}). A missing source is told apart by no other action, as the IAM table
     * gives none for a copy.
     */
    public void authorizeCopySourceRead(String bucketName, String key, String versionId, String action,
                                        RequestAuthorization authorization) {
        authorizeReadOfObject(null, bucketName, key, versionId, action, authorization);
    }

    /**
     * Authorizes a read of an object as {@code action}. An unsigned read by {@code operation}, null for a read the
     * request makes by none of its own, of a key that does not exist is checked instead as the action the IAM table
     * gives that operation for telling a missing object apart ({@link IamAuthorizedActions#missingObject}), where it
     * gives one.
     */
    private void authorizeReadOfObject(String operation, String bucketName, String key, String versionId,
                                       String action, RequestAuthorization authorization) {
        String listing = missingObjectAction(operation);
        if (listing != null && checksAccess(authorization) && versionId == null && isUnsignedRequest(authorization)
                && !readableObjectExists(bucketName, key)) {
            authorizeBucketRead(bucketName, listing, authorization);
            return;
        }
        authorizeObjectRead(bucketName, key, versionId, action, authorization);
    }

    /**
     * The action the IAM table gives a read by {@code operation} of a missing object to be told apart by, null for
     * none or for a read by no operation.
     */
    private static String missingObjectAction(String operation) {
        return operation == null ? null : IamAuthorizedActions.missingObject("s3", operation).orElse(null);
    }

    /**
     * Authorizes a read of an object's data or metadata by {@code operation}, as the action the IAM table gives it. A
     * key that does not exist, or whose current version is a delete marker, is answered {@code NoSuchKey} only when
     * the caller may also take the action the table gives the operation for telling a missing object apart
     * ({@link IamAuthorizedActions#missingObject}), {@code s3:ListBucket} on the bucket for GetObject, HeadObject,
     * GetObjectAttributes and SelectObjectContent, and on the access point a read is made through, as a listing through
     * it is ({@link #throughAccessPoint}), and {@code AccessDenied} otherwise, signed or not. A signed caller
     * needs the read itself first. A version a request names is not covered.
     */
    public void authorizeObjectDataRead(String operation, String bucketName, String key, String versionId,
                                        RequestAuthorization authorization) {
        if (checksAccess(authorization) && isUnsignedRequest(authorization)
                && IamAuthorizedActions.anonymousRefused("s3", operation)) {
            // The operation's botocore page refuses every anonymous request, whatever the bucket policy grants
            // ("Amazon S3 Select does not support anonymous access.").
            throw accessDeniedException(bucketName, key);
        }
        String action = S3ObjectActions.forOperation(operation);
        if (checksAccess(authorization) && versionId == null && !isUnsignedRequest(authorization)) {
            // The read first, which refuses an unknown key before the bucket's existence is told.
            authorizeObjectRead(bucketName, key, null, action, authorization);
            String listing = missingObjectAction(operation);
            if (listing != null && !readableObjectExists(bucketName, key)) {
                authorizeBucketRead(bucketName, listing, authorization);
            }
            return;
        }
        authorizeReadOfObject(operation, bucketName, key, versionId, action, authorization);
    }

    /** Whether {@code key} has no current version in the bucket, or only a delete marker. */
    public boolean currentObjectMissing(String bucketName, String key) {
        return !readableObjectExists(bucketName, key);
    }

    /** Authorizes an unsigned read of the object by {@code operation}, as a service forwarding one makes it. */
    public void authorizeAnonymousRead(String operation, String bucketName, String key) {
        authorizeGetObject(operation, bucketName, key, null, RequestAuthorization.unsigned());
    }

    public void authorizeAnonymousGetObject(String bucketName, String key) {
        authorizeGetObject(S3Requests.objectRead(bucketName, key), bucketName, key, null,
                RequestAuthorization.unsigned());
    }

    /** Authorize an unsigned {@code s3:ListBucket}; see {@link #authorizeAnonymousGetObject}. */
    public void authorizeAnonymousListBucket(String bucketName) {
        authorizeListBucket(S3Requests.listing(bucketName, null), bucketName, RequestAuthorization.unsigned());
    }

    /** Authorize an unsigned {@code s3:PutObject}; see {@link #authorizeAnonymousGetObject}. */
    public void authorizeAnonymousPutObject(String bucketName, String key) {
        authorizePutObject(S3Requests.objectWrite(bucketName, key), bucketName, key, RequestAuthorization.unsigned());
    }

    /** Authorize an unsigned {@code s3:DeleteObject}; see {@link #authorizeAnonymousGetObject}. */
    public void authorizeAnonymousDeleteObject(String bucketName, String key) {
        authorizeDeleteObject(S3Requests.objectDelete(bucketName, key), bucketName, key, null,
                RequestAuthorization.unsigned());
    }

    /**
     * Authorize {@code s3:GetObject} as a signed principal (an IAM role session's access key),
     * reusing the identity-policy + resource-policy evaluation a genuine SigV4 request goes
     * through. Used for Redshift {@code COPY ... IAM_ROLE '<arn>'}.
     */
    public void authorizeSignedGetObject(String accessKeyId, String sessionToken, String bucketName, String key) {
        authorizeGetObject(S3Requests.objectRead(bucketName, key), bucketName, key, null,
                RequestAuthorization.internal(accessKeyId, sessionToken));
    }

    /** Authorize a signed {@code s3:PutObject}; see {@link #authorizeSignedGetObject}. */
    public void authorizeSignedPutObject(String accessKeyId, String sessionToken, String bucketName, String key) {
        authorizePutObject(S3Requests.objectWrite(bucketName, key), bucketName, key,
                RequestAuthorization.internal(accessKeyId, sessionToken));
    }

    /** Authorize a signed {@code s3:ListBucket}; see {@link #authorizeSignedGetObject}. */
    public void authorizeSignedListBucket(String accessKeyId, String sessionToken, String bucketName) {
        authorizeListBucket(S3Requests.listing(bucketName, null), bucketName,
                RequestAuthorization.internal(accessKeyId, sessionToken));
    }

    /**
     * Authorize a signed {@code s3:ListBucket} that lists under {@code prefix}. The bucket policy sees
     * {@code s3:prefix} as a real listing offers it, so a statement conditioned on the prefix matches
     * instead of failing on the absent key.
     */
    public void authorizeSignedListBucket(String accessKeyId, String sessionToken, String bucketName, String prefix) {
        authorizeBucketRead(bucketName, S3ObjectActions.forOperation(S3Requests.listing(bucketName, prefix)),
                RequestAuthorization.internal(accessKeyId, sessionToken), S3ConditionKeys.listing(bucketName, prefix));
    }

    /** Authorize a signed {@code s3:DeleteObject}; see {@link #authorizeSignedGetObject}. */
    public void authorizeSignedDeleteObject(String accessKeyId, String sessionToken, String bucketName, String key) {
        authorizeDeleteObject(S3Requests.objectDelete(bucketName, key), bucketName, key, null,
                RequestAuthorization.internal(accessKeyId, sessionToken));
    }

    /**
     * Checks a read CloudFront makes of an S3 origin through an origin access control, as its service principal. The
     * bucket policy sees the request a service makes on its own behalf, {@code aws:SourceArn} naming the distribution.
     */
    public void authorizeCloudFrontOacGetObject(
            String operation, String bucketName, String key, String distributionArn) {
        authorizeCloudFrontGetObject(
                operation,
                bucketName,
                key,
                RequestPrincipal.service(ServicePrincipals.of("cloudfront")),
                distributionArn,
                null);
    }

    public void authorizeCloudFrontOaiGetObject(
            String operation, String bucketName, String key, String originAccessIdentityId,
            String canonicalUserId) {
        authorizeCloudFrontGetObject(
                operation,
                bucketName,
                key,
                RequestPrincipal.iam(StoredPolicyForm.originAccessIdentityPrincipal(regionResolver.getPartition(),
                        originAccessIdentityId)),
                null,
                canonicalUserId);
    }

    /**
     * Checks a read CloudFront forwards to an S3 origin with the viewer's own signature, under an origin access control
     * that does not override it. No filter has seen that signature at S3, so it is checked here as a call made on the
     * viewer's behalf, and a forwarded key IAM does not hold is refused, under IAM enforcement as under
     * {@code enforce-auth}. {@code viewerSessionToken} is the session token a viewer signing with temporary
     * credentials sends with its signature.
     */
    public void authorizeCloudFrontViewerGetObject(
            String operation, String bucketName, String key, String viewerAuthorization, String viewerSessionToken) {
        RequestAuthorization parsed = S3RequestAuthorizationParser.parseIfRequired(enforceAuth, checksAccess(),
                viewerAuthorization, new MultivaluedHashMap<>(), viewerSessionToken);
        RequestAuthorization authorization = parsed.signed()
                ? RequestAuthorization.internal(parsed.accessKeyId(), parsed.sessionToken())
                : parsed;
        authorizeObjectDataRead(operation, bucketName, key, null, authorization);
    }

    /**
     * @param sourceArn the distribution an origin access control reads for, which the bucket policy sees as
     *                  {@code aws:SourceArn}; null for an origin access identity, whose user signs the read
     */
    private void authorizeCloudFrontGetObject(
            String operation,
            String bucketName,
            String key,
            RequestPrincipal principal,
            String sourceArn,
            String canonicalUserId) {
        if (!checksAccess()) {
            return;
        }
        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        Bucket bucket = ownedBucket.value();
        String resourceArn = S3ResourceArns.object(bucketPartition(bucketName), bucketName, key);
        String read = S3ObjectActions.forOperation(operation);
        boolean ignorePublicAcls = blockPublicAccessFor(bucket, ownedBucket.account()).ignorePublicAcls();
        S3PublicAccessEvaluator.PublicAccessDecision decision = cloudFrontPolicyDecision(ownedBucket, principal,
                sourceArn, read, resourceArn);
        if (decision == S3PublicAccessEvaluator.PublicAccessDecision.DENY
                || (decision != S3PublicAccessEvaluator.PublicAccessDecision.ALLOW
                        && !canonicalUserObjectAclAdmits(bucket, bucketName, key, canonicalUserId, read,
                                ignorePublicAcls))) {
            throw new AwsException("AccessDenied", "Access Denied", 403);
        }
        // S3 answers a key that does not exist, or whose current version is a delete marker, with
        // NoSuchKey only when the requester may also take the action the IAM table gives GetObject for telling a
        // missing object apart, s3:ListBucket on the bucket, and with AccessDenied otherwise.
        String listing = missingObjectAction(operation);
        if (listing != null && !readableObjectExists(bucketName, key)) {
            S3PublicAccessEvaluator.PublicAccessDecision listDecision = cloudFrontPolicyDecision(ownedBucket,
                    principal, sourceArn, listing, S3ResourceArns.bucket(bucketPartition(bucketName), bucketName));
            boolean listGranted = listDecision == S3PublicAccessEvaluator.PublicAccessDecision.ALLOW
                    || canonicalUserBucketAclAdmits(bucket, canonicalUserId, listing, ignorePublicAcls)
                    || (!ignorePublicAcls && publicAclAdmits(bucket, bucketName, null, null, listing));
            if (listDecision == S3PublicAccessEvaluator.PublicAccessDecision.DENY || !listGranted) {
                throw new AwsException("AccessDenied", "Access Denied", 403);
            }
        }
    }

    void authorizeBucketRead(String bucketName, String action, RequestAuthorization authorization) {
        authorizeBucketRead(bucketName, action, authorization, null);
    }

    void authorizeBucketRead(String bucketName, String action, RequestAuthorization authorization,
                             Map<String, List<String>> requestConditions) {
        String bucketArn = S3ResourceArns.bucket(bucketPartition(bucketName), bucketName);
        authorizeS3Read(bucketName, null, null, action, bucketArn, authorization, requestConditions);
    }

    /**
     * Checks a request no bucket policy can decide, CreateBucket of {@code bucketName}, whose bucket does not exist
     * yet, and ListBuckets, for a null {@code bucketName}, whose action {@code s3:ListAllMyBuckets} acts on no resource
     * at all: the Service Reference lists no resource type for it. A bucket policy is the only thing that can grant an
     * anonymous caller anything, so an unsigned request is refused outright, and a signed one only needs a key S3
     * accepts, {@code IamEnforcementFilter} having decided it under IAM enforcement, and the policy of a VPC endpoint
     * the request was made through to allow {@code action}, called in {@code region}, which each key that takes the
     * Region called ({@link IamGlobalConditionKeys#regionCalledKeys}) gives it, no bucket giving it one here.
     */
    void authorizeWithoutBucketPolicy(RequestAuthorization authorization, String action, String bucketName,
                                      String region) {
        if (!checksAccess(authorization)) {
            return;
        }
        authorizeSignedRequest(authorization);
        if (isUnsignedRequest(authorization)) {
            throw new AwsException("AccessDenied", "Access Denied", 403);
        }
        RequestConnection connection = routedConnection(authorization, action, region);
        if (connection == null || connection.endpoint() == null) {
            return;
        }
        CallerArns caller = resolveCaller(authorization.accessKeyId()).orElse(null);
        String resourceArn = bucketName == null ? "*" : S3ResourceArns.bucket(requestPartition(), bucketName);
        Map<String, List<String>> context = new HashMap<>(bucketPolicyContext(caller, ownerId(), action,
                withRequestKeys(authorization, action, null), connection));
        IamGlobalConditionKeys.regionCalledKeys().forEach(key -> context.putIfAbsent(key, List.of(region)));
        if (refusedByEndpoint(connection, RequestPrincipal.caller(caller), action, resourceArn, context)) {
            throw new AwsException("AccessDenied", "Access Denied", 403);
        }
    }

    void authorizeBucketWrite(String bucketName, String action, RequestAuthorization authorization) {
        refuseOutsideOwnerAccountAfterIam(bucketName, action, authorization);
        if (!checksAccess(authorization)) {
            return;
        }

        authorizeSignedRequest(authorization);
        RequestAuthorization requestAuthorization = authorization != null
                ? authorization
                : RequestAuthorization.unsigned();
        if (requestAuthorization.signed()) {
            String bucketArn = S3ResourceArns.bucket(bucketPartition(bucketName), bucketName);
            authorizeSignedBucketPolicy(bucketName, null, null, action, bucketArn, requestAuthorization, null);
            return;
        }

        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        Bucket bucket = ownedBucket.value();

        String bucketArn = S3ResourceArns.bucket(bucketPartition(bucketName), bucketName);
        S3PublicAccessEvaluator.PublicAccessDecision policyDecision =
                anonymousPolicyDecision(ownedBucket, action, bucketArn, null, requestAuthorization);
        if (policyDecision == S3PublicAccessEvaluator.PublicAccessDecision.DENY) {
            throw accessDeniedException(bucketName, null);
        }
        if (policyDecision == S3PublicAccessEvaluator.PublicAccessDecision.ALLOW) {
            if (restrictsPublicPolicy(blockPublicAccessFor(bucket, ownedBucket.account()), bucket)) {
                LOG.debugv("RestrictPublicBuckets withheld anonymous {0} on bucket {1}", action, bucketName);
                throw accessDeniedException(bucketName, null);
            }
            // An anonymous caller is in no account, so not in the owner's.
            refuseOutsideOwnerAccount(action);
            return;
        }

        throw accessDeniedException(bucketName, null);
    }

    /**
     * Authorizes a read of one object, or of the version {@code versionId} names, which is checked as
     * the action's version counterpart (see {@link S3ObjectActions#forVersion}), as IAM checks it.
     */
    void authorizeObjectRead(String bucketName, String key, String versionId, String action, RequestAuthorization authorization) {
        String objectArn = S3ResourceArns.object(bucketPartition(bucketName), bucketName, key);
        authorizeS3Read(bucketName, key, versionId, S3ObjectActions.forVersion(action, versionId), objectArn,
                authorization, null);
    }

    void authorizePutObject(String operation, String bucketName, String key, RequestAuthorization authorization) {
        authorizeObjectWrite(bucketName, key, S3ObjectActions.forOperation(operation), authorization);
    }

    /** Authorizes a delete of the object by {@code operation}, as the action the IAM table gives it for the version. */
    void authorizeDeleteObject(String operation, String bucketName, String key, String versionId,
                               RequestAuthorization authorization) {
        authorizeObjectWrite(bucketName, key,
                S3ObjectActions.forVersion(IamAuthorizedActions.actionFor("s3", operation), versionId),
                authorization);
    }

    void authorizeObjectWrite(String bucketName, String key, String action, RequestAuthorization authorization) {
        authorizeObjectWrite(bucketName, key, null, action, authorization, null);
    }

    /**
     * Authorizes a setting an object creation applies besides creating the object, its ACL, tags,
     * retention or legal hold (see {@link S3ObjectActions#objectCreationActions}), as
     * {@link #authorizeObjectWrite} authorizes the creation. A public bucket policy that decides the
     * setting's action decides it for an anonymous request, and so does a public ACL whose grant the S3 user guide's
     * ACL overview maps to it: a WRITE grant on the bucket maps to {@code s3:PutObject} alone, so it admits no setting.
     */
    void authorizeObjectCreationSetting(String bucketName, String key, String action,
                                        RequestAuthorization authorization,
                                        Map<String, List<String>> requestConditions) {
        authorizeObjectWrite(bucketName, key, null, action, authorization, requestConditions);
    }

    /**
     * Authorizes a write of one object, or of the version {@code versionId} names, which is checked as
     * the action's version counterpart (see {@link S3ObjectActions#forVersion}), as IAM checks it. A
     * signed request's bucket policy is evaluated with {@code requestConditions}, the condition keys
     * the request itself offers, such as the tags and Object Lock settings it applies, besides the
     * ones that say who is calling. An anonymous request's public-policy check has no condition
     * context.
     */
    void authorizeObjectWrite(String bucketName, String key, String versionId, String requestedAction,
                              RequestAuthorization authorization, Map<String, List<String>> requestConditions) {
        if (!checksAccess(authorization)) {
            return;
        }

        String action = S3ObjectActions.forVersion(requestedAction, versionId);
        authorizeSignedRequest(authorization);
        RequestAuthorization requestAuthorization = authorization != null
                ? authorization
                : RequestAuthorization.unsigned();
        requestConditions = withExistingObjectTags(requestConditions, action, bucketName, key, versionId);
        if (requestAuthorization.signed()) {
            String objectArn = S3ResourceArns.object(bucketPartition(bucketName), bucketName, key);
            authorizeSignedBucketPolicy(bucketName, key, versionId, action, objectArn, requestAuthorization,
                    requestConditions);
            return;
        }

        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        Bucket bucket = ownedBucket.value();
        S3BlockPublicAccessSettings blockPublicAccess =
                blockPublicAccessFor(bucket, ownedBucket.account());

        String objectArn = S3ResourceArns.object(bucketPartition(bucketName), bucketName, key);
        S3PublicAccessEvaluator.PublicAccessDecision policyDecision =
                anonymousPolicyDecision(ownedBucket, action, objectArn, requestConditions, requestAuthorization);
        if (policyDecision == S3PublicAccessEvaluator.PublicAccessDecision.DENY) {
            throw accessDeniedException(bucketName, key);
        }
        if (policyDecision == S3PublicAccessEvaluator.PublicAccessDecision.ALLOW) {
            if (restrictsPublicPolicy(blockPublicAccess, bucket)) {
                LOG.debugv("RestrictPublicBuckets withheld anonymous {0} on bucket {1}", action, bucketName);
                throw accessDeniedException(bucketName, key);
            }
            return;
        }
        if (publicAclAdmitsUnblocked(blockPublicAccess, bucket, bucketName, key, versionId, action)) {
            ownershipGrantDecided(bucketName, key, action, null);
            return;
        }

        throw accessDeniedException(bucketName, key);
    }

    /**
     * Checks only credential validity, not per-resource authorization. Batch callers use this to
     * fail the whole request on a bad access key, rather than the same InvalidAccessKeyId
     * surfacing as a per-resource error on every item. Under IAM enforcement alone it also refuses
     * a key the request names on a route {@code IamEnforcementFilter} maps no action for, such as
     * DeleteObjects or a browser POST form, whose key the filter has not checked: read as signed,
     * such a request would otherwise skip the checks S3 makes of an anonymous one.
     */
    void authorizeSignedRequest(RequestAuthorization authorization) {
        if (!checksAccess()) {
            return;
        }
        RequestAuthorization requestAuthorization = authorization != null
                ? authorization
                : RequestAuthorization.unsigned();
        if (requestAuthorization.signed() && !holdsKey(requestAuthorization)) {
            throw new AwsException("InvalidAccessKeyId",
                    "The AWS Access Key Id you provided does not exist in our records.", 403);
        }
    }

    /**
     * Whether S3 accepts the key a signed request names: under {@code enforce-auth} one whose secret, and session
     * token, verify its signature; under IAM enforcement alone, where S3 verifies no signature, one IAM holds, as
     * {@code IamEnforcementFilter} requires of every request it decides: an account's root key, or a key or session
     * IAM knows. A request Floci makes on a principal's behalf carries a credential it resolved itself, which is held
     * to its session token as under {@code enforce-auth}.
     */
    private boolean holdsKey(RequestAuthorization authorization) {
        if (enforceAuth || authorization.internal()) {
            return isKnownAccessKey(authorization);
        }
        String accessKeyId = authorization.accessKeyId();
        return accessKeyId != null && (LEGACY_ACCESS_KEY_ID.equals(accessKeyId)
                || AccountResolver.isAccountId(accessKeyId)
                || iamService != null && iamService.isKnownAccessKey(accessKeyId));
    }

    /**
     * Whether S3's own checks are on, {@code floci.services.s3.enforce-auth}: access for every request, and the
     * signatures {@code S3HeaderSignatureFilter} and {@code PreSignedUrlFilter} verify.
     */
    public boolean isAuthEnforced() {
        return enforceAuth;
    }

    /**
     * Whether S3 checks access for a caller {@code IamEnforcementFilter} does not decide: under {@code enforce-auth}
     * every caller, and under IAM enforcement an anonymous request, which the filter leaves to S3 to decide from the
     * bucket policy, ACLs and Block Public Access as AWS does, a read CloudFront makes of an origin, and a call Floci
     * makes on a principal's behalf, such as a Redshift {@code COPY}. A request's {@code Authorization} header or
     * presigned query is read whenever this holds, so a signed request is never taken for an anonymous one.
     */
    public boolean checksAccess() {
        return enforceAuth || enforceIam;
    }

    /**
     * Whether S3 decides this request's access itself: any request under {@code enforce-auth}, and under IAM
     * enforcement alone an anonymous one and one Floci makes on a principal's behalf, a signed one having been
     * decided by {@code IamEnforcementFilter}.
     */
    public boolean checksAccess(RequestAuthorization authorization) {
        return enforceAuth || enforceIam && (isUnsignedRequest(authorization) || authorization.internal());
    }

    private void authorizeS3Read(String bucketName, String key, String versionId, String action, String resourceArn,
                                 RequestAuthorization authorization, Map<String, List<String>> requestConditions) {
        refuseOutsideOwnerAccountAfterIam(bucketName, action, authorization);
        if (!checksAccess(authorization)) {
            return;
        }

        RequestAuthorization requestAuthorization = authorization != null
                ? authorization
                : RequestAuthorization.unsigned();
        requestConditions = withExistingObjectTags(requestConditions, action, bucketName, key, versionId);

        if (requestAuthorization.signed()) {
            authorizeSignedBucketPolicy(bucketName, key, versionId, action, resourceArn, requestAuthorization,
                    requestConditions);
            return;
        }

        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        Bucket bucket = ownedBucket.value();
        S3BlockPublicAccessSettings blockPublicAccess =
                blockPublicAccessFor(bucket, ownedBucket.account());

        S3PublicAccessEvaluator.PublicAccessDecision policyDecision =
                anonymousPolicyDecision(ownedBucket, action, resourceArn, requestConditions, requestAuthorization);
        if (policyDecision == S3PublicAccessEvaluator.PublicAccessDecision.DENY) {
            throw accessDeniedException(bucketName, key);
        }
        if (policyDecision == S3PublicAccessEvaluator.PublicAccessDecision.ALLOW) {
            if (restrictsPublicPolicy(blockPublicAccess, bucket)) {
                LOG.debugv("RestrictPublicBuckets withheld anonymous {0} on bucket {1}", action, bucketName);
                throw accessDeniedException(bucketName, key);
            }
            // An anonymous caller is in no account, so not in the owner's.
            refuseOutsideOwnerAccount(action);
            return;
        }
        if (publicAclAdmitsUnblocked(blockPublicAccess, bucket, bucketName, key, versionId, action)) {
            return;
        }

        throw accessDeniedException(bucketName, key);
    }

    /**
     * {@code RestrictPublicBuckets} confines a bucket whose policy is public to the owner
     * account, so the public statement stops granting anything to an anonymous or cross-account
     * caller. One public statement makes the whole policy public, which is why the status is
     * evaluated over the policy rather than over the statement that happened to match.
     */
    private boolean restrictsPublicPolicy(S3BlockPublicAccessSettings settings, Bucket bucket) {
        return settings.restrictPublicBuckets()
                && S3PublicAccessEvaluator.policyIsPublic(objectMapper, shownPolicy(bucket));
    }

    /**
     * {@code requestConditions} with {@code s3:ExistingObjectTag/<key>} for each tag of the object version the request
     * targets, when the Service Reference gives {@code action} the key ({@link S3ControlTagConditionKeys}), as
     * {@code IamConditionContextResolver} gives it a request IAM decides. An object that does not exist, or has no
     * tags, offers none.
     */
    private Map<String, List<String>> withExistingObjectTags(Map<String, List<String>> requestConditions, String action,
                                                             String bucketName, String key, String versionId) {
        if (key == null || !S3ControlTagConditionKeys.takes(action, S3ControlTagConditionKeys.EXISTING_OBJECT_TAG)) {
            return requestConditions;
        }
        Map<String, String> tags;
        try {
            tags = getObjectTagging(bucketName, key, versionId);
        } catch (AwsException ignored) {
            // No object or version to read the tags of (NoSuchKey, NoSuchVersion, a delete marker): it has no tags
            // to offer, and the request itself answers with that error once authorized.
            return requestConditions;
        }
        if (tags.isEmpty()) {
            return requestConditions;
        }
        Map<String, List<String>> conditions = requestConditions == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(requestConditions);
        tags.forEach((tagKey, value) -> conditions.putIfAbsent(
                S3ControlTagConditionKeys.EXISTING_OBJECT_TAG_PREFIX + tagKey, List.of(value)));
        return conditions;
    }

    private void authorizeSignedBucketPolicy(
            String bucketName,
            String key,
            String versionId,
            String action,
            String resourceArn,
            RequestAuthorization authorization,
            Map<String, List<String>> requestConditions) {
        if (!isKnownAccessKey(authorization)) {
            throw new AwsException("InvalidAccessKeyId",
                    "The AWS Access Key Id you provided does not exist in our records.", 403);
        }

        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucketEntry = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        Bucket bucket = ownedBucketEntry.value();
        String bucketOwner = ownedBucketEntry.account();

        CallerArns caller = resolveCaller(authorization.accessKeyId()).orElse(null);
        String principalArn = caller == null ? null : caller.callerArn();
        boolean sameAccountAsOwner = isSameAccountAsBucketOwner(authorization.accessKeyId(), principalArn, bucketOwner);

        // RestrictPublicBuckets blocks cross-account access derived from a public bucket policy,
        // including the non-public delegation a statement naming a specific account would grant.
        // AWS exempts AWS service principals; this path is only ever reached by an IAM principal,
        // so there is nothing to exempt here.
        if (!sameAccountAsOwner && restrictsPublicPolicy(blockPublicAccessFor(bucket, bucketOwner), bucket)) {
            LOG.debugv("RestrictPublicBuckets withheld cross-account {0} on bucket {1}", action, bucketName);
            throw accessDeniedException(bucketName, key);
        }

        RequestConnection connection = routedConnection(authorization, action, bucket.getRegion());
        Map<String, List<String>> requested = bucketPolicyContext(caller, bucketOwner, action,
                withRequestKeys(authorization, action, requestConditions), connection);
        Map<String, List<String>> context = withBucketKeys(requested, resourceArn, bucket);
        ThroughAccessPoint through = throughAccessPoint(resourceArn, action);
        if (through != null) {
            context = new HashMap<>(context);
            context.putAll(through.keys());
            Map<String, List<String>> pointContext = withAccessPointKeys(requested, through, action);
            if (refusedByEndpoint(connection, RequestPrincipal.caller(caller), action, through.resourceArn(),
                    pointContext)) {
                throw accessDeniedException(bucketName, key);
            }
            authorizeAccessPointPolicy(through, caller, authorization, action, pointContext, bucketName, key);
        }
        if (refusedByEndpoint(connection, RequestPrincipal.caller(caller), action, resourceArn, context)) {
            throw accessDeniedException(bucketName, key);
        }
        // The owner's root calls the operations botocore names past the bucket policy, which only a VPC endpoint's
        // policy, checked above, and Organizations policies, which IamEnforcementFilter checks, can refuse it.
        if (sameAccountAsOwner && caller != null && IamAuthorizedActions.rootPastPolicy(caller.callerArn(), action)) {
            return;
        }

        String policy = shownPolicy(bucket);
        if (policy != null && !policy.isBlank()) {
            ResourcePolicyDecision decision = policyEvaluator.evaluateResourcePolicyFor(
                    List.of(policy),
                    RequestPrincipal.caller(caller),
                    action,
                    resourceArn,
                    context);
            if (decision == ResourcePolicyDecision.EXPLICIT_DENY) {
                throw accessDeniedException(bucketName, key);
            }
            if (decision == ResourcePolicyDecision.ALLOW || decision == ResourcePolicyDecision.ALLOW_DIRECT
                    || decision == ResourcePolicyDecision.ALLOW_ACCOUNT) {
                if (!sameAccountAsOwner) {
                    refuseOutsideOwnerAccount(action);
                }
                return;
            }
        }
        if (sameAccountAsOwner || aclGrantsCaller(bucketName, key, versionId, action, resourceArn, principalArn)) {
            return;
        }
        throw accessDeniedException(bucketName, key);
    }

    /**
     * Whether the ACL of the bucket or object version a request of another account reaches grants the caller's account
     * {@code action} ({@link #aclGrantsAccount}), on a resource whose grants allow their grantees as the vendored
     * resource policy requirements give them ({@link ResourcePolicyRequirements#grantsAllow}): the S3 user guide's ACL
     * overview says "It defines which AWS accounts or groups are granted access and the type of access", so a grant
     * decides as a bucket policy naming the account does, and an explicit Deny in the bucket policy, refused before
     * this, still wins.
     */
    private boolean aclGrantsCaller(String bucketName, String key, String versionId, String action, String resourceArn,
                                    String principalArn) {
        String callerAccount = extractAccountId(principalArn);
        if (callerAccount == null || !ResourcePolicyRequirements.grantsAllow(resourceArn)
                || !aclGrantsAccount(bucketName, key, versionId, action, callerAccount)) {
            return false;
        }
        ownershipGrantDecided(bucketName, key, action, callerAccount);
        return true;
    }

    /**
     * Refuses a caller that holds {@code action}'s permission but is outside the bucket owner's account, for an
     * operation botocore's S3 model says only that account may call ({@link IamAuthorizedActions#ownerAccountOnly}):
     * "If you have the correct permissions, but you're not using an identity that belongs to the bucket owner's
     * account, Amazon S3 returns a 405 Method Not Allowed error". Nothing for any other action.
     */
    private static void refuseOutsideOwnerAccount(String action) {
        IamAuthorizedActions.ownerAccountOnly(action).ifPresent(rule -> {
            throw new AwsException(rule.outsideCode(), "The specified method is not allowed against this resource.",
                    rule.outsideStatus());
        });
    }

    /**
     * Under IAM enforcement alone, which decides a signed request in {@code IamEnforcementFilter} before S3 sees it, a
     * caller outside the bucket owner's account that IAM allowed holds the permission, so it is refused an operation
     * only that account may call ({@link #refuseOutsideOwnerAccount}). Under {@code enforce-auth} S3's own check of
     * the bucket policy refuses it ({@link #authorizeSignedBucketPolicy}).
     */
    private void refuseOutsideOwnerAccountAfterIam(String bucketName, String action,
                                                   RequestAuthorization authorization) {
        if (enforceAuth || !enforceIam || authorization == null || !authorization.signed() || authorization.internal()
                || IamAuthorizedActions.ownerAccountOnly(action).isEmpty()) {
            return;
        }
        String owner = resolveBucketEntry(bucketName).orElseThrow(() -> noSuchBucket()).account();
        CallerArns caller = resolveCaller(authorization.accessKeyId()).orElse(null);
        if (!isSameAccountAsBucketOwner(authorization.accessKeyId(), caller == null ? null : caller.callerArn(),
                owner)) {
            refuseOutsideOwnerAccount(action);
        }
    }

    /**
     * {@code requestConditions} with the keys the request carries, as S3 read them before its handler ran
     * ({@link RequestAuthorization#requestKeys}), for a check of {@code action} on the request's target
     * ({@link RequestKeys#carriedFor}), so a policy limiting the action by what the request sends, its body, headers
     * or query string, decides it by that, as {@code IamEnforcementFilter} decides a signed request it checks: an
     * upload's {@code s3:PutObjectAcl} for its {@code x-amz-acl} is checked with the upload's
     * {@code s3:x-amz-acl}. The keys S3 gives the request itself take precedence. {@code requestConditions} alone for
     * any other check, such as a copy's read of its source.
     */
    private static Map<String, List<String>> withRequestKeys(RequestAuthorization authorization, String action,
                                                             Map<String, List<String>> requestConditions) {
        RequestKeys carried = authorization == null ? null : authorization.requestKeys();
        if (carried == null || !carried.carriedFor(action)) {
            return requestConditions;
        }
        Map<String, List<String>> merged = new HashMap<>(carried.conditions());
        if (requestConditions != null) {
            merged.putAll(requestConditions);
        }
        return merged;
    }

    /**
     * The signing caller's two ARNs: the caller ARN a bucket policy's {@code Principal} is matched
     * against, and the request's {@code aws:PrincipalArn}, which for a role session is the role's ARN,
     * path included, rather than the session's. A key IAM does not know is treated as its account's
     * root, which is both.
     */
    private Optional<CallerArns> resolveCaller(String accessKeyId) {
        if (accessKeyId == null || accessKeyId.isBlank()) {
            return Optional.empty();
        }
        if (iamService != null) {
            Optional<CallerArns> callerArns = iamService.resolveCallerArns(accessKeyId);
            if (callerArns.isPresent()) {
                return callerArns;
            }
        }
        String account = accessKeyId.matches("\\d{12}") ? accessKeyId : ownerId();
        String rootArn = regionResolver.buildGlobalArn("iam", account, "root");
        CallerArns root = CallerArns.accountRoot(rootArn, account);
        return Optional.of(iamService == null ? root
                : root.withOrganization(iamService.organizationContextOf(account).orElse(null)));
    }

    /**
     * The request context a bucket policy is evaluated with here: the caller is an IAM principal,
     * never a service, and the keys that say who is calling are the ones
     * {@link CallerArns#putPrincipalKeys} writes, so a bucket policy sees the same principal
     * whether S3 evaluates it or the enforcement filter does. For a role session
     * {@code aws:PrincipalArn} is the role's ARN. {@code requestConditions}, when present, are the keys
     * the request itself offers, such as an object creation's tags and Object Lock settings.
     * The keys of {@link #requestContext} are there too.
     */
    private static Map<String, List<String>> bucketPolicyContext(CallerArns caller, String bucketOwner, String action,
                                                                 Map<String, List<String>> requestConditions,
                                                                 RequestConnection connection) {
        Map<String, List<String>> context = requestContext(bucketOwner, action, requestConditions, connection);
        IamGlobalConditionKeys.put(context, ValueSource.SERVICE_PRINCIPAL, List.of("false"));
        if (caller != null) {
            caller.putPrincipalKeys(context);
        }
        return Map.copyOf(context);
    }

    /**
     * The keys any request to the bucket offers, an anonymous one included: {@code requestConditions}, when present,
     * {@code aws:CurrentTime}, {@code aws:EpochTime} and the values the IAM user guide gives a call the principal makes
     * directly ({@link IamConditionContextResolver#putDirectCallValues}), unless the request says otherwise, as on
     * every request, {@code aws:ResourceAccount}, the bucket owner's account, as on every request to
     * a resource its account owns, and {@code s3:ResourceAccount} for an {@code action} that takes it
     * ({@link IamConditionContextResolver#putResourceAccountKeys}), and the keys of the connection it arrived on
     * ({@link IamConditionContextResolver#putConnectionKeys}). {@link #withBucketKeys} adds the bucket's own. The
     * principal keys are the caller's to add, an IAM principal's ({@link #bucketPolicyContext}) or an anonymous
     * caller's ({@link IamConditionContextResolver#putAnonymousPrincipalKeys}).
     */
    private static Map<String, List<String>> requestContext(String bucketOwner, String action,
                                                            Map<String, List<String>> requestConditions,
                                                            RequestConnection connection) {
        Map<String, List<String>> context = new HashMap<>();
        if (requestConditions != null) {
            context.putAll(requestConditions);
        }
        IamConditionContextResolver.putResourceAccountKeys(context, bucketOwner, action);
        IamConditionContextResolver.putDirectCallValues(context);
        IamConditionContextResolver.putConnectionKeys(context, connection, action);
        IamConditionContextResolver.putRequestTime(context);
        return context;
    }

    /**
     * The keys S3 offers a request an IAM principal makes for {@code action} on {@code resourceArn}, an S3 bucket or
     * object, for a call Floci makes on a principal's behalf and checks outside S3, such as a Redshift {@code COPY}:
     * those of {@link #requestContext} for the bucket's owner, {@code aws:PrincipalIsAWSService}, the bucket's tags,
     * and for an object the tags of its current version ({@link #withExistingObjectTags}). They take precedence over
     * the keys the request itself offers, as in S3's own context. There is none of the keys of a connection
     * ({@link IamConditionContextResolver#putConnectionKeys}), the call Floci makes arriving on no connection of the
     * caller's, and no principal key, which is the caller's to add.
     */
    public Map<String, List<String>> principalRequestContext(String action, String resourceArn) {
        String bucketName = S3ResourceArns.bucketOf(resourceArn);
        Optional<AccountAwareStorageBackend.OwnedEntry<Bucket>> ownedBucket = resolveBucketEntry(bucketName);
        Map<String, List<String>> context = bucketPolicyContext(null,
                ownedBucket.map(AccountAwareStorageBackend.OwnedEntry::account).orElse(null), action, null, null);
        return ownedBucket
                .map(owned -> withExistingObjectTags(withBucketKeys(context, resourceArn, owned.value()), action,
                        bucketName, S3ResourceArns.keyOf(resourceArn), null))
                .orElse(context);
    }

    private boolean isSameAccountAsBucketOwner(String accessKeyId, String principalArn, String bucketOwnerAccount) {
        String owner = bucketOwnerAccount != null ? bucketOwnerAccount : ownerId();
        return (LEGACY_ACCESS_KEY_ID.equals(accessKeyId) && owner.equals(ownerId()))
                || (accessKeyId != null && accessKeyId.equals(owner))
                || (principalArn != null && owner.equals(extractAccountId(principalArn)));
    }

    private static String extractAccountId(String arn) {
        if (!AwsArnUtils.isArn(arn)) {
            return null;
        }
        String account = AwsArnUtils.parse(arn).accountId();
        return account.matches("\\d{12}") ? account : null;
    }

    /** The AccessDenied S3 answers a read or write of {@code key} in {@code bucketName}, or of the bucket for null. */
    public static AwsException accessDeniedException(String bucketName, String key) {
        String resourcePath = key != null ? "/" + bucketName + "/" + key : "/" + bucketName;
        return new AwsException("AccessDenied", "Access Denied", 403, Map.of("Resource", resourcePath));
    }

    SignedPrincipalResourcePolicyEvaluation signedPrincipalResourcePolicyDecision(
            String bucketName,
            String action,
            String resourceArn,
            RequestAuthorization authorization) {
        return signedPrincipalResourcePolicyDecision(bucketName, null, null, action, resourceArn, authorization);
    }

    /**
     * {@link #signedPrincipalResourcePolicyDecision(String, String, String, RequestAuthorization)} for {@code action}
     * on the object {@code key} names, with the tags of the version {@code versionId} names, or the current one, as
     * {@code s3:ExistingObjectTag/<key>} where the action takes the key: a copy's read of its source is decided with
     * the tags of the version it reads, as that version's own read is.
     */
    SignedPrincipalResourcePolicyEvaluation signedPrincipalResourcePolicyDecision(
            String bucketName,
            String key,
            String versionId,
            String action,
            String resourceArn,
            RequestAuthorization authorization) {
        if (authorization == null || !authorization.signed()
                || LEGACY_ACCESS_KEY_ID.equals(authorization.accessKeyId()) || iamService == null) {
            return new SignedPrincipalResourcePolicyEvaluation(ResourcePolicyDecision.NEUTRAL, null);
        }

        Optional<CallerArns> caller = resolveCaller(authorization.accessKeyId());
        if (caller.isEmpty()) {
            return new SignedPrincipalResourcePolicyEvaluation(ResourcePolicyDecision.NEUTRAL, null);
        }

        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        String policy = shownPolicy(ownedBucket.value());
        if (policy == null || policy.isBlank()) {
            return new SignedPrincipalResourcePolicyEvaluation(ResourcePolicyDecision.NEUTRAL, ownedBucket.account());
        }
        Map<String, List<String>> context = withExistingObjectTags(withBucketKeys(bucketPolicyContext(caller.get(),
                        ownedBucket.account(), action, null, routedConnection(authorization, action,
                                ownedBucket.value().getRegion())), resourceArn, ownedBucket.value()),
                action, bucketName, key, versionId);
        // A resource read through an access point offers the bucket's policy the access point's keys, as S3's own
        // check of it does (#authorizeSignedBucketPolicy).
        ThroughAccessPoint through = throughAccessPoint(resourceArn, action);
        if (through != null) {
            context = new HashMap<>(context);
            context.putAll(through.keys());
        }
        ResourcePolicyDecision decision = policyEvaluator.evaluateResourcePolicyFor(List.of(policy),
                RequestPrincipal.caller(caller.get()), action, resourceArn, context);
        return new SignedPrincipalResourcePolicyEvaluation(decision, ownedBucket.account());
    }

    /**
     * {@link #signedPrincipalResourcePolicyDecision(String, String, String, String, String, RequestAuthorization)} on
     * the resource through the access point the request reads {@code resourceArn} through
     * ({@link #throughAccessPoint}), by the access point's policy, with the keys the read offers it
     * ({@link #withAccessPointKeys}) and the tags of the version {@code versionId} names, or the current one; null for
     * a read through none. The resource is the evaluation's {@code resourceArn}.
     */
    ThroughAccessPointEvaluation signedPrincipalAccessPointDecision(String bucketName, String key, String versionId,
                                                                    String action, String resourceArn,
                                                                    RequestAuthorization authorization) {
        ThroughAccessPoint through = throughAccessPoint(resourceArn, action);
        if (through == null) {
            return null;
        }
        String policy = through.policy();
        Optional<CallerArns> caller = authorization == null || !authorization.signed() ? Optional.empty()
                : resolveCaller(authorization.accessKeyId());
        ResourcePolicyDecision decision = ResourcePolicyDecision.NEUTRAL;
        if (caller.isPresent() && policy != null && !policy.isBlank()) {
            Map<String, List<String>> requested = withExistingObjectTags(bucketPolicyContext(caller.get(),
                    through.accessPoint().getAccountId(), action, null, routedConnection(authorization, action,
                            through.accessPoint().getRegion())), action, bucketName, key, versionId);
            decision = policyEvaluator.evaluateResourcePolicyFor(List.of(policy),
                    RequestPrincipal.caller(caller.get()), action, through.resourceArn(),
                    withAccessPointKeys(requested, through, action));
        }
        return new ThroughAccessPointEvaluation(through.resourceArn(),
                new SignedPrincipalResourcePolicyEvaluation(decision, through.accessPoint().getAccountId()));
    }

    /** A resource through an access point, and its policy's decision of a caller's request on it. */
    record ThroughAccessPointEvaluation(String resourceArn, SignedPrincipalResourcePolicyEvaluation evaluation) {
    }

    private boolean readableObjectExists(String bucketName, String key) {
        ensureBucketExists(bucketName);
        return resolveObject(objectKey(bucketName, key))
                .filter(object -> !object.isDeleteMarker())
                .isPresent();
    }

    /**
     * Whether a public ACL admits an anonymous {@code action}: a grant to the predefined group the S3 user guide's ACL
     * overview says admits unsigned requests (the AllUsers group, {@link IamAuthorizedActions#aclGroupAdmitsUnsigned}),
     * on the bucket or on the object version {@code key} and {@code versionId} name, of a permission the overview maps
     * to the action ({@link IamAuthorizedActions#aclGrantAdmits}). An action a grant admits only to create a new object
     * ({@link IamAuthorizedActions#aclAdmitsNewObjectsOnly}) is admitted on a key that holds no object: an anonymous
     * caller owns neither the bucket nor an object, whose owners alone the overview lets delete or overwrite one. A
     * bucket whose ownership is enforced reads no ACL.
     */
    private boolean publicAclAdmits(Bucket bucket, String bucketName, String key, String versionId, String action) {
        if (ownershipIsEnforced(bucket)) {
            return false;
        }
        if (S3AclPublicAccessEvaluator.aclAdmitsPublic(bucket.getAcl(), true, action)
                && (key == null || !IamAuthorizedActions.aclAdmitsNewObjectsOnly(action)
                        || !readableObjectExists(bucketName, key))) {
            return true;
        }
        return key != null && findStoredVersion(bucketName, key, versionId)
                .map(StoredVersion::object)
                .filter(object -> !object.isDeleteMarker())
                .map(object -> S3AclPublicAccessEvaluator.aclAdmitsPublic(object.getAcl(), false, action))
                .orElse(false);
    }

    /**
     * {@link S3PublicAccessEvaluator#policyDecision} for CloudFront's read, with the keys its request offers: for an
     * origin access control those of a call a service makes on its own behalf, {@code aws:SourceArn} naming the
     * distribution as the CloudFront Developer Guide's policies match it, and for an origin access identity's user
     * those of a signed request. An object read also offers the tags of the object's current version
     * ({@link #withExistingObjectTags}), as any other read of it does.
     */
    private S3PublicAccessEvaluator.PublicAccessDecision cloudFrontPolicyDecision(
            AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket, RequestPrincipal principal, String sourceArn,
            String action, String resourceArn) {
        Bucket bucket = ownedBucket.value();
        Map<String, List<String>> context = principal.type() == RequestPrincipal.Type.SERVICE
                ? IamConditionContextResolver.serviceCallContext(principal.servicePrincipal(), resourceArn,
                        ownedBucket.account(), sourceArn, null, action)
                : bucketPolicyContext(null, ownedBucket.account(), action, null, null);
        return S3PublicAccessEvaluator.policyDecision(policyEvaluator, shownPolicy(bucket), principal, action,
                resourceArn, withExistingObjectTags(withBucketKeys(context, resourceArn, bucket), action,
                        S3ResourceArns.bucketOf(resourceArn), S3ResourceArns.keyOf(resourceArn), null));
    }

    /**
     * {@link S3PublicAccessEvaluator#publicPolicyDecision} with the keys S3 offers an anonymous request on this
     * bucket: those of {@link #requestContext} and an anonymous caller's principal keys
     * ({@link IamConditionContextResolver#putAnonymousPrincipalKeys}), with the keys the request carries
     * ({@link #withRequestKeys}).
     */
    private S3PublicAccessEvaluator.PublicAccessDecision anonymousPolicyDecision(
            AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket, String action, String resourceArn,
            Map<String, List<String>> requestConditions, RequestAuthorization authorization) {
        Bucket bucket = ownedBucket.value();
        RequestConnection connection = routedConnection(authorization, action, bucket.getRegion());
        Map<String, List<String>> context = requestContext(ownedBucket.account(), action,
                withRequestKeys(authorization, action, requestConditions), connection);
        IamConditionContextResolver.putAnonymousPrincipalKeys(context);
        ThroughAccessPoint through = throughAccessPoint(resourceArn, action);
        if (through != null) {
            Map<String, List<String>> pointContext = withAccessPointKeys(context, through, action);
            context.putAll(through.keys());
            // The access point must permit the request as well, which for a caller of no account is a public grant of
            // its policy that RestrictPublicBuckets does not withhold.
            if (refusedByEndpoint(connection, RequestPrincipal.anonymous(), action, through.resourceArn(), pointContext)
                    || S3PublicAccessEvaluator.publicPolicyDecision(policyEvaluator,
                    through.policy(), action, through.resourceArn(), pointContext)
                    != S3PublicAccessEvaluator.PublicAccessDecision.ALLOW
                    || accessPointRestrictsPublicPolicy(through.accessPoint())) {
                return S3PublicAccessEvaluator.PublicAccessDecision.DENY;
            }
        }
        Map<String, List<String>> bucketContext = withBucketKeys(Map.copyOf(context), resourceArn, bucket);
        if (refusedByEndpoint(connection, RequestPrincipal.anonymous(), action, resourceArn, bucketContext)) {
            return S3PublicAccessEvaluator.PublicAccessDecision.DENY;
        }
        return S3PublicAccessEvaluator.publicPolicyDecision(policyEvaluator, shownPolicy(bucket), action, resourceArn,
                bucketContext);
    }

    /**
     * A resource through the access point a request was made through, which a check of the request's own resource
     * is decided on as well ({@link AccessPointRequests#through}): the user guide says "both the access point and the
     * underlying bucket [...] must permit the request". With the access point and its condition keys
     * ({@link AccessPointRequests#keys}), and the access point's policy as it is shown and evaluated
     * ({@link S3AccessPointService#shownPolicy}).
     */
    private record ThroughAccessPoint(String resourceArn, S3AccessPoint accessPoint, Map<String, List<String>> keys,
                                      String policy) {
    }

    /**
     * The resource through the access point the request was made through that {@code resourceArn} pairs with, for
     * a check of {@code action} by the operation the request was matched to ({@link AccessPointRequests#through(String,
     * String, List, String)}); null for a request made through none, or a resource paired with no access point type.
     */
    private ThroughAccessPoint throughAccessPoint(String resourceArn, String action) {
        String accessPointArn = S3AccessPointLookup.currentAccessPointArn(requestContextInstance);
        String operation = S3AccessPointLookup.currentAccessPointOperation(requestContextInstance);
        S3AccessPointService service = resolveAccessPointService();
        if (accessPointArn == null || service == null) {
            return null;
        }
        List<String> checked = AccessPointRequests.through(operation, action, List.of(resourceArn), accessPointArn);
        if (checked.size() < 2) {
            return null;
        }
        return service.findByArn(accessPointArn)
                .map(found -> new ThroughAccessPoint(checked.getFirst(), found,
                        AccessPointRequests.keys(operation, accessPointArn, service::recorded, member -> false),
                        service.shownPolicy(found)))
                .orElse(null);
    }

    /**
     * {@code context}, the keys a request offers before the bucket's own ({@link #withBucketKeys}), as it offers them
     * on {@code through}'s resource: with the access point's keys, its account as the resource's
     * ({@link IamConditionContextResolver#putResourceAccountKeys}), its Region as the one called, as the bucket's is,
     * and the tags of the resource through it ({@link IamConditionContextResolver#resourceTags}), the access point's,
     * which {@code aws:ResourceTag} "covers ... only" for "S3 actions performed via an access point ARN".
     */
    private Map<String, List<String>> withAccessPointKeys(Map<String, List<String>> context,
                                                          ThroughAccessPoint through, String action) {
        Map<String, List<String>> keys = new HashMap<>(context);
        keys.putAll(through.keys());
        IamConditionContextResolver.putResourceAccountKeys(keys, through.accessPoint().getAccountId(), action);
        String region = through.accessPoint().getRegion();
        if (region != null && !region.isBlank() && IamGlobalConditionKeys.calledInResourceRegion("s3")) {
            IamGlobalConditionKeys.regionCalledKeys().forEach(key -> keys.putIfAbsent(key, List.of(region)));
        }
        return IamConditionContextResolver.withResourceTags(keys,
                IamConditionContextResolver.resourceTags(through.resourceArn(), this::storedTags));
    }


    /**
     * Refuses a signed request through an access point its policy does not permit on {@code through}'s resource, as
     * {@link #authorizeSignedBucketPolicy} decides the bucket's: an explicit deny refuses it, and a caller outside the
     * access point's account needs a grant ("To create an access point to a bucket that's owned by another account
     * [...] the bucket owner must update the bucket policy", the access point's policy granting another account's
     * caller as a bucket policy does).
     */
    private void authorizeAccessPointPolicy(ThroughAccessPoint through, CallerArns caller,
                                            RequestAuthorization authorization, String action,
                                            Map<String, List<String>> context, String bucketName, String key) {
        String principalArn = caller == null ? null : caller.callerArn();
        boolean sameAccount = isSameAccountAsBucketOwner(authorization.accessKeyId(), principalArn,
                through.accessPoint().getAccountId());
        String policy = through.policy();
        ResourcePolicyDecision decision = policy == null || policy.isBlank() ? ResourcePolicyDecision.NEUTRAL
                : policyEvaluator.evaluateResourcePolicyFor(List.of(policy), RequestPrincipal.caller(caller), action,
                        through.resourceArn(), context);
        boolean granted = decision == ResourcePolicyDecision.ALLOW || decision == ResourcePolicyDecision.ALLOW_DIRECT
                || decision == ResourcePolicyDecision.ALLOW_ACCOUNT;
        // RestrictPublicBuckets "restricts access to an access point or bucket with a public policy" to its owner's
        // account, so another account's caller is refused what a public policy of the access point grants.
        boolean restricted = !sameAccount && accessPointRestrictsPublicPolicy(through.accessPoint());
        if (decision == ResourcePolicyDecision.EXPLICIT_DENY || !sameAccount && !granted || restricted) {
            throw accessDeniedException(bucketName, key);
        }
    }

    /**
     * Whether {@code accessPoint} allows a request for {@code action} made over {@code connection}
     * ({@link S3AccessPointService#allows}), the connection made through the VPC endpoint the route of its client
     * sends it through to the access point's Region ({@link RequestEndpoints#route}). A request for no action, a CORS
     * preflight, is routed as one to the access point's service ({@link RequestEndpoints#routeTo}).
     */
    boolean connectionAllowedBy(S3AccessPoint accessPoint, RequestConnection connection, String action) {
        S3AccessPointService service = resolveAccessPointService();
        RequestConnection routed;
        if (requestEndpoints == null || connection == null) {
            routed = connection;
        } else if (action != null) {
            routed = requestEndpoints.route(connection, action, accessPoint.getRegion());
        } else {
            routed = requestEndpoints.routeTo(connection, AwsArnUtils.parse(accessPoint.arn()).service(),
                    accessPoint.getRegion());
        }
        return service == null || service.allows(accessPoint, routed);
    }

    S3AccessPointService resolveAccessPointService() {
        return S3AccessPointLookup.resolveService(accessPointServiceInstance);
    }

    private S3AccessPoint currentAccessPointForBucket(String bucketName) {
        return S3AccessPointLookup.currentAccessPointForBucket(
                accessPointServiceInstance, requestContextInstance, bucketName).orElse(null);
    }

    private String routedBucketAccountId(String bucketName) {
        return S3AccessPointLookup.routedBucketAccountId(requestContextInstance, bucketName);
    }

    /** Whether {@code accessPoint}'s {@code RestrictPublicBuckets} applies to it, its policy being public. */
    private boolean accessPointRestrictsPublicPolicy(S3AccessPoint accessPoint) {
        S3AccessPointService service = resolveAccessPointService();
        return service != null && service.restrictsPublicPolicy(accessPoint);
    }

    private S3BlockPublicAccessSettings accessPointBlockPublicAccess(String bucketName) {
        S3AccessPoint accessPoint = currentAccessPointForBucket(bucketName);
        if (accessPoint == null) {
            return S3BlockPublicAccessSettings.NONE;
        }
        S3AccessPointService apService = resolveAccessPointService();
        return apService == null ? S3BlockPublicAccessSettings.NONE
                : apService.effectivePublicAccessBlock(accessPoint);
    }

    /**
     * The connection {@code authorization}'s request arrived on, made through the VPC endpoint the route of its client
     * sends a request for {@code action} called in {@code region} through ({@link RequestEndpoints#route}): for a
     * request on a bucket, the bucket's, S3 serving a bucket only at the endpoint of its own Region
     * ({@link IamGlobalConditionKeys#calledInResourceRegion}). Null for a request Floci makes itself.
     */
    private RequestConnection routedConnection(RequestAuthorization authorization, String action, String region) {
        if (authorization == null) {
            return null;
        }
        return requestEndpoints == null ? authorization.connection()
                : requestEndpoints.route(authorization.connection(), action, region);
    }

    /**
     * Whether the policy of the VPC endpoint {@code connection} was made through refuses the request
     * ({@link RequestEndpoint#refusal}), which S3 then answers Access Denied, its policy deciding beside the bucket's.
     */
    private boolean refusedByEndpoint(RequestConnection connection, RequestPrincipal principal, String action,
                                      String resourceArn, Map<String, List<String>> context) {
        RequestEndpoint endpoint = connection == null ? null : connection.endpoint();
        return endpoint != null && endpoint.refusal(policyEvaluator, principal, action, resourceArn, context) != null;
    }

    /**
     * The policy of {@code bucketName} when {@code accountId} owns the bucket, for a call Floci makes on a principal's
     * behalf whose identity policies are evaluated outside S3, such as a Redshift {@code COPY}: within one account a
     * bucket policy grants on its own, as the identity policies do. Empty for a bucket of another account, whose policy
     * S3 checks itself, or one with no policy.
     */
    public Optional<String> policyOfBucketOwnedBy(String bucketName, String accountId) {
        return resolveBucketEntry(bucketName)
                .filter(owned -> accountId.equals(owned.account()))
                .map(owned -> shownPolicy(owned.value()))
                .filter(policy -> policy != null && !policy.isBlank());
    }

    private static boolean isUnsignedRequest(RequestAuthorization authorization) {
        return authorization == null || !authorization.signed();
    }

    private boolean isKnownAccessKey(RequestAuthorization authorization) {
        String accessKeyId = authorization != null ? authorization.accessKeyId() : null;
        if (accessKeyId == null || accessKeyId.isBlank()) {
            return false;
        }
        if (LEGACY_ACCESS_KEY_ID.equals(accessKeyId)) {
            return true;
        }
        return iamService != null
                && iamService.findSecretKey(accessKeyId, authorization.sessionToken()).isPresent();
    }

    /**
     * Whether the bucket ACL grants {@code canonicalUserId} a permission the ACL overview maps to {@code action}.
     * Where Block Public Access ignores public ACLs ({@code ignorePublicAcls}), a public one grants nothing: the
     * setting "causes Amazon S3 to ignore all public ACLs on this bucket and objects in this bucket".
     */
    private boolean canonicalUserBucketAclAdmits(Bucket bucket, String canonicalUserId, String action,
                                                 boolean ignorePublicAcls) {
        if (ownershipIsEnforced(bucket)) {
            return false;
        }
        return S3AclPublicAccessEvaluator.aclAdmitsCanonicalUser(bucket.getAcl(), true, action, canonicalUserId,
                ignorePublicAcls);
    }

    /** As {@link #canonicalUserBucketAclAdmits}, for the ACL of the object {@code key} names. */
    private boolean canonicalUserObjectAclAdmits(
            Bucket bucket, String bucketName, String key, String canonicalUserId, String action,
            boolean ignorePublicAcls) {
        if (ownershipIsEnforced(bucket)) {
            return false;
        }
        return objectStore.get(objectKey(bucketName, key))
                .filter(object -> !object.isDeleteMarker())
                .map(object -> S3AclPublicAccessEvaluator.aclAdmitsCanonicalUser(object.getAcl(), false, action,
                        canonicalUserId, ignorePublicAcls))
                .orElse(false);
    }

    /**
     * Whether the bucket {@code bucketName} refuses the account {@code accountId} because {@code RestrictPublicBuckets}
     * restricts its public policy ({@link #restrictsPublicPolicy}) to the account that owns it: the setting "blocks all
     * cross-account access" to such a bucket, the delegation a statement naming another account would grant included.
     * The owner's account, and a bucket this instance does not hold, are not refused.
     */
    public boolean restrictsAccount(String bucketName, String accountId) {
        return resolveBucketEntry(bucketName).map(owned -> restrictsAccount(owned, accountId)).orElse(false);
    }

    /**
     * As {@link #restrictsAccount(String, String)}, for the bucket a control-plane tagging ARN names in the account
     * {@code bucketAccountId}, whose policy {@link #findBucketPolicyInfoForAccount} reads.
     */
    public boolean restrictsAccount(String bucketAccountId, String bucketName, String accountId) {
        return resolveBucketEntryForAccount(bucketAccountId, bucketName)
                .map(owned -> restrictsAccount(owned, accountId))
                .orElse(false);
    }

    private boolean restrictsAccount(AccountAwareStorageBackend.OwnedEntry<Bucket> owned, String accountId) {
        return !owned.account().equals(accountId)
                && restrictsPublicPolicy(blockPublicAccessFor(owned.value(), owned.account()), owned.value());
    }

    /**
     * Whether the ACL of the bucket {@code bucketName} names, or of the object version {@code key} and
     * {@code versionId} name (its current version for a null {@code versionId}), grants the account {@code accountId}
     * a permission the S3 user guide's ACL overview maps to {@code action}
     * ({@link IamAuthorizedActions#aclGrantAdmits}): a grant to the account's canonical user ID, or to the AllUsers or
     * AuthenticatedUsers group, of which a signed caller is a member, unless Block Public Access ignores the bucket's
     * public ACLs. A grant admitting an action only to create a new object
     * ({@link IamAuthorizedActions#aclAdmitsNewObjectsOnly}) admits it on a key that holds no object, or one the
     * account owns, as the overview lets "the bucket and object owners of existing objects" overwrite one. The
     * deletion it lets them make ({@link IamAuthorizedActions#aclAdmitsOwnersOnly}) is admitted to an account the
     * bucket's ACL grants what that grant creates new objects with, on an object stored under {@code key} that the
     * account owns as the bucket's owner or the object's. The account owning the object version needs no grant on it
     * for an action a grant on an object admits ({@link IamAuthorizedActions#aclObjectGrantAdmits}): the S3 user guide
     * says that where the object's owner "is also the parent account to which the IAM principal belongs, it can
     * configure object permissions in a user policy". A bucket whose ownership is enforced reads no ACL, and one whose
     * public policy {@code RestrictPublicBuckets} restricts grants another account nothing: the setting "blocks all
     * cross-account access" to it.
     */
    public boolean aclGrantsAccount(String bucketName, String key, String versionId, String action,
                                    String accountId) {
        Optional<AccountAwareStorageBackend.OwnedEntry<Bucket>> owned = resolveBucketEntry(bucketName);
        if (owned.isEmpty() || accountId == null || ownershipIsEnforced(owned.get().value())) {
            return false;
        }
        Bucket bucket = owned.get().value();
        S3BlockPublicAccessSettings blockPublicAccess = blockPublicAccessFor(bucket, owned.get().account());
        if (!accountId.equals(owned.get().account()) && restrictsPublicPolicy(blockPublicAccess, bucket)) {
            return false;
        }
        boolean publicGroups = !blockPublicAccess.ignorePublicAcls();
        String canonicalUserId = AwsCanonicalUserId.forAccount(accountId);
        if (IamAuthorizedActions.aclAdmitsOwnersOnly(action)) {
            return key != null && ownsStoredObject(owned.get(), bucketName, key, accountId, false)
                    && IamAuthorizedActions.aclNewObjectsOnly().stream().allMatch(created ->
                            S3AclPublicAccessEvaluator.aclAdmitsAccount(bucket.getAcl(), true, created,
                                    canonicalUserId, publicGroups));
        }
        if (S3AclPublicAccessEvaluator.aclAdmitsAccount(bucket.getAcl(), true, action, canonicalUserId, publicGroups)
                && (key == null || !IamAuthorizedActions.aclAdmitsNewObjectsOnly(action)
                        || ownsStoredObject(owned.get(), bucketName, key, accountId, true))) {
            return true;
        }
        return key != null && findStoredVersion(bucketName, key, versionId)
                .map(StoredVersion::object)
                .filter(object -> !object.isDeleteMarker())
                .map(object -> accountId.equals(object.getOwnerAccountId())
                        && IamAuthorizedActions.aclObjectGrantAdmits(action)
                        || S3AclPublicAccessEvaluator.aclAdmitsAccount(object.getAcl(), false, action,
                                canonicalUserId, publicGroups))
                .orElse(false);
    }

    /**
     * Keeps, for the delete or the store to check again under the bucket monitor ({@link S3OwnershipAdmissions}), a
     * request on the object under {@code key} that an ACL grant admitted the account {@code accountId}, or an anonymous
     * caller where it is null, on who owns the object, where nothing else the bucket holds allowed it: a deletion the
     * grant admits the object's owners ({@link IamAuthorizedActions#aclAdmitsOwnersOnly}), and a write it admits on a
     * key that holds no object or one the caller owns ({@link IamAuthorizedActions#aclAdmitsNewObjectsOnly}). Nothing
     * for another action, or for the bucket owner's account, whose requests no grant decides.
     */
    void ownershipGrantDecided(String bucketName, String key, String action, String accountId) {
        if (key == null || key.isEmpty() || !IamAuthorizedActions.aclAdmitsOwnersOnly(action)
                && !IamAuthorizedActions.aclAdmitsNewObjectsOnly(action)) {
            return;
        }
        resolveBucketEntry(bucketName)
                .filter(owned -> !owned.account().equals(accountId))
                .ifPresent(owned -> S3OwnershipAdmissions.admitted(
                        new S3OwnershipAdmissions.Admission(bucketName, key, action, accountId)));
    }

    /**
     * Refuses the request on the object under {@code key} once a grant no longer admits one of the {@code admitted}
     * requests it was decided on ({@link #ownershipGrantDecided}), with the bucket monitor held: an account's grant as
     * {@link #aclGrantsAccount} reads it, an anonymous caller's as the access check does ({@link #publicAclAdmits}
     * where Block Public Access lets the bucket's public ACLs count).
     */
    private void requireStillAdmitted(List<S3OwnershipAdmissions.Admission> admitted, String bucketName, String key) {
        for (S3OwnershipAdmissions.Admission admission : admitted) {
            boolean admits = admission.accountId() != null
                    ? aclGrantsAccount(bucketName, key, null, admission.action(), admission.accountId())
                    : publicAclStillAdmits(bucketName, key, admission.action());
            if (!admits) {
                throw accessDeniedException(bucketName, key);
            }
        }
    }

    private boolean publicAclStillAdmits(String bucketName, String key, String action) {
        return resolveBucketEntry(bucketName).map(owned -> publicAclAdmitsUnblocked(
                blockPublicAccessFor(owned.value(), owned.account()), owned.value(), bucketName, key, null, action))
                .orElse(false);
    }

    /**
     * Whether a public ACL grant admits an anonymous {@code action} that Block Public Access leaves it to decide:
     * {@code IgnorePublicAcls} ignores the grant, and RestrictPublicBuckets "also rejects all anonymous (or unsigned)
     * calls" to a bucket whose policy is public.
     */
    private boolean publicAclAdmitsUnblocked(S3BlockPublicAccessSettings blockPublicAccess, Bucket bucket,
                                             String bucketName, String key, String versionId, String action) {
        return !blockPublicAccess.ignorePublicAcls() && !restrictsPublicPolicy(blockPublicAccess, bucket)
                && publicAclAdmits(bucket, bucketName, key, versionId, action);
    }

    /**
     * Whether the object stored under {@code key}, not a delete marker, is one the account {@code accountId} owns as
     * the owner of the bucket {@code owned} or of the object; {@code whenMissing} when the key holds none.
     */
    private boolean ownsStoredObject(AccountAwareStorageBackend.OwnedEntry<Bucket> owned, String bucketName,
                                     String key, String accountId, boolean whenMissing) {
        return resolveObject(objectKey(bucketName, key))
                .filter(object -> !object.isDeleteMarker())
                .map(object -> accountId.equals(owned.account()) || accountId.equals(object.getOwnerAccountId()))
                .orElse(whenMissing);
    }

    private void applyObjectLock(S3Object object, Bucket bucket,
                                 String objectLockMode, Instant retainUntilDate, String legalHoldStatus) {
        Instant now = Instant.now();
        if (objectLockMode != null) {
            object.setObjectLockMode(objectLockMode);
            object.setRetainUntilDate(retainUntilDate);
            object.setRetentionModifiedAt(now);
        } else if (bucket.isObjectLockEnabled() && bucket.getDefaultRetention() != null) {
            ObjectLockRetention def = bucket.getDefaultRetention();
            object.setObjectLockMode(def.mode());
            long days = "Years".equals(def.unit()) ? (long) def.value() * 365 : def.value();
            object.setRetainUntilDate(now.plusSeconds(days * 86400L));
            object.setRetentionModifiedAt(now);
        }
        if (legalHoldStatus != null) {
            object.setLegalHoldStatus(legalHoldStatus);
            object.setLegalHoldModifiedAt(now);
        }
    }

    /**
     * Whether deleting the version {@code versionId} names, the current version when it is null,
     * would remove an object under active governance-mode retention: the deletes the user guide's
     * permissions table requires {@code s3:BypassGovernanceRetention} for ("Required if you want to
     * delete an object that's protected by governance mode"). It follows where
     * {@link #deleteObjectLocked} checks the lock, so a delete that only adds a delete marker over a
     * versioned object overrides nothing.
     */
    public boolean deleteOverridesGovernanceRetention(String bucketName, String key, String versionId) {
        Optional<AccountAwareStorageBackend.OwnedEntry<Bucket>> bucket = resolveBucketEntry(bucketName);
        if (bucket.isEmpty()) {
            return false;
        }
        if (versionId == null && bucket.get().value().isVersioningEnabled()) {
            return false;
        }
        return isGovernanceRetentionActive(bucketName, key, versionId);
    }

    /**
     * Whether setting {@code retainUntil} on the version {@code versionId} names would shorten or
     * remove its active governance-mode retention, the change {@link #putObjectRetention} refuses
     * without a bypass and the permissions table requires {@code s3:BypassGovernanceRetention} for
     * ("Required if you want to bypass the governance mode of an Object Lock retention
     * configuration"). A null {@code retainUntil} removes the retention.
     */
    public boolean retentionChangeOverridesGovernance(String bucketName, String key, String versionId,
                                                      Instant retainUntil) {
        // A missing bucket, object or version has no retention to override, and the change itself
        // reports it missing.
        return resolveBucketEntry(bucketName)
                .flatMap(bucket -> findStoredObject(bucket, bucketName, key, versionId))
                .filter(object -> !object.isDeleteMarker())
                .filter(object -> "GOVERNANCE".equals(object.getObjectLockMode()))
                .map(S3Object::getRetainUntilDate)
                .filter(lockedUntil -> Instant.now().isBefore(lockedUntil))
                .filter(lockedUntil -> retainUntil == null || retainUntil.isBefore(lockedUntil))
                .isPresent();
    }

    /** The message S3 sends beside the 403 AccessDenied of any call an Object Lock retention or legal hold bars. */
    private static final String OBJECT_LOCK_DENIED = "Access Denied because object protected by object lock.";

    private void checkLockProtection(S3Object obj, boolean bypassGovernance) {
        if ("ON".equals(obj.getLegalHoldStatus())) {
            throw new AwsException("AccessDenied", OBJECT_LOCK_DENIED, 403);
        }
        if (obj.getRetainUntilDate() != null && Instant.now().isBefore(obj.getRetainUntilDate())) {
            if ("COMPLIANCE".equals(obj.getObjectLockMode())) {
                throw new AwsException("AccessDenied", OBJECT_LOCK_DENIED, 403);
            }
            if ("GOVERNANCE".equals(obj.getObjectLockMode()) && !bypassGovernance) {
                throw new AwsException("AccessDenied", OBJECT_LOCK_DENIED, 403);
            }
        }
    }

    public S3Object getObject(String bucketName, String key) {
        return getObject(bucketName, key, null);
    }

    public S3Object getObject(String bucketName, String key, String versionId) {
        if ("null".equals(versionId)) {
            Snapshot<byte[]> snapshot = readNullVersionSnapshot(bucketName, key,
                    location -> location.archived()
                            ? readVersionedFile(location.accountId(), bucketName, key, "null")
                            : readFile(location.accountId(), bucketName, key),
                    data -> { });
            snapshot.object().setData(snapshot.body());
            return snapshot.object();
        }
        if (versionId != null) {
            // An explicit version's file is immutable once written (see storeObjectInternal) and
            // never reused by a later PUT, so this pairing can never race a concurrent overwrite.
            String bucketOwnerAccount = resolveBucketEntry(bucketName)
                    .orElseThrow(() -> noSuchBucket())
                    .account();
            S3Object obj = getObjectMetadata(bucketName, key, versionId);
            obj.setData(readVersionedFile(bucketOwnerAccount, bucketName, key, versionId));
            return obj;
        }
        return getLatestObject(bucketName, key, versionId);
    }

    /**
     * Reads the "latest" object without locking against a concurrent overwrite for the
     * (potentially slow) metadata read or file read, while still never pairing one write's
     * metadata with another write's bytes. storeObjectInternal stamps every write with a fresh,
     * random dataGeneration and, critically, always finishes writing the file for that generation
     * before publishing metadata that names it (see the write-ordering comment in
     * storeObjectInternal) - so a generation can only become visible in objectStore once its
     * bytes are already on disk. This is a seqlock-style optimistic read: read the metadata, read
     * the file, then re-read the metadata's dataGeneration under the bucket monitor and compare it
     * to the first read. That re-read can only happen either fully before or fully after any
     * single write's monitor-held publish, so an unchanged token proves no write completed while
     * this read was in flight; combined with the write-before-publish ordering, that also proves
     * the file read - which happened after the first metadata read, and therefore after that
     * generation's file was already written - cannot have observed an earlier, stale generation's
     * bytes. A change (or a concurrent delete) means an overwrite landed mid-read, so the whole
     * read is retried. Objects written before this scheme existed have no dataGeneration recorded;
     * since nothing can concurrently overwrite a key without immediately stamping one, a null
     * token is only ever observed when untouched, and untouched means nothing to race against.
     */
    private S3Object getLatestObject(String bucketName, String key, String versionId) {
        Snapshot<byte[]> snapshot = readLatestSnapshot(bucketName, key, versionId,
                account -> readFile(account, bucketName, key), data -> { });
        snapshot.object().setData(snapshot.body());
        return snapshot.object();
    }

    private record Snapshot<B>(S3Object object, B body) { }

    private record NullVersionLocation(String accountId, String storeKey, boolean archived) { }

    /**
     * Reads the named null version while keeping its metadata and body location together across a
     * concurrent overwrite. A null version starts at the plain key, then moves to a reserved
     * history key when a versioned write replaces it. The generation alone cannot detect that move
     * because the logical version keeps its token, so the recheck compares both the token and the
     * store key.
     */
    private <B> Snapshot<B> readNullVersionSnapshot(String bucketName, String key,
                                                    Function<NullVersionLocation, B> readBody,
                                                    Consumer<B> discard) {
        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        Bucket bucket = ownedBucket.value();
        String accountId = ownedBucket.account();
        for (int attempt = 0; attempt < 10_000; attempt++) {
            StoredVersion stored = findStoredVersionForAccount(accountId, bucketName, key, "null")
                    .orElseThrow(() -> noSuchVersion(key, "null"));
            if (stored.object().isDeleteMarker()) {
                throw new S3DeleteMarkerException(stored.object());
            }
            S3Object object = copyObject(stored.object());
            boolean archived = stored.storeKey().equals(versionedKey(bucketName, key, "null"));
            NullVersionLocation location = new NullVersionLocation(accountId, stored.storeKey(), archived);
            if (!archived && bucket.getVersioningStatus() != null) {
                synchronized (bucket) {
                    StoredVersion current = findStoredVersionForAccount(accountId, bucketName, key, "null")
                            .orElse(null);
                    if (current != null && current.storeKey().equals(location.storeKey())
                            && Objects.equals(current.object().getDataGeneration(), object.getDataGeneration())) {
                        // Pin canonical null bytes while archival and promotion cannot move them.
                        return new Snapshot<>(object, readBody.apply(location));
                    }
                }
                continue;
            }
            B body;
            try {
                body = readBody.apply(location);
            } catch (UncheckedIOException e) {
                synchronized (bucket) {
                    StoredVersion current = findStoredVersionForAccount(accountId, bucketName, key, "null")
                            .orElse(null);
                    if (current != null && current.storeKey().equals(location.storeKey())
                            && Objects.equals(current.object().getDataGeneration(), object.getDataGeneration())) {
                        throw e;
                    }
                }
                continue;
            }
            synchronized (bucket) {
                StoredVersion current = findStoredVersionForAccount(accountId, bucketName, key, "null")
                        .orElse(null);
                if (current != null && current.storeKey().equals(location.storeKey())
                        && Objects.equals(current.object().getDataGeneration(), object.getDataGeneration())
                        && (archived || bucket.getVersioningStatus() == null)) {
                    return new Snapshot<>(object, body);
                }
            }
            discard.accept(body);
        }
        throw new IllegalStateException(
                "getObject retry limit exceeded for " + bucketName + "/" + key
                        + " version null - the object is either under sustained concurrent overwrite or the "
                        + "metadata/data resolution paths disagree about where the null version lives");
    }

    /**
     * The optimistic read described on {@link #getLatestObject}, for any body type: {@code readBody}
     * gets the bucket owner's account and {@code discard} releases a body read during a race. It reads
     * the object at the plain key, which is the current version when {@code versionId} is null.
     * Named null-version reads use {@link #readNullVersionSnapshot} because that version can move
     * from the plain key to archived history without changing its data-generation token.
     */
    private <B> Snapshot<B> readLatestSnapshot(String bucketName, String key, String versionId,
                                               Function<String, B> readBody, Consumer<B> discard) {
        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        Bucket bucket = ownedBucket.value();
        String bucketOwnerAccount = ownedBucket.account();
        String storeKey = objectKey(bucketName, key);
        // A genuine race only ever needs a retry or two; this bound exists so a resolution bug
        // (the recheck disagreeing with getObjectMetadata about where this key lives) fails loudly
        // with a clear error instead of spinning forever re-reading the file and exhausting the heap.
        for (int attempt = 0; attempt < 10_000; attempt++) {
            S3Object obj = copyObject(requireStoredObject(ownedBucket, bucketName, key, versionId));
            if (obj.getVersionId() == null && bucket.getVersioningStatus() != null) {
                synchronized (bucket) {
                    S3Object current = resolveObjectForAccount(bucketOwnerAccount, storeKey).orElse(null);
                    if (current != null && !current.isDeleteMarker() && current.getVersionId() == null
                            && Objects.equals(current.getDataGeneration(), obj.getDataGeneration())) {
                        // Once versioning is set, read or pin canonical null bytes while the
                        // bucket monitor keeps archival and promotion from moving the body.
                        return new Snapshot<>(obj, readBody.apply(bucketOwnerAccount));
                    }
                }
                continue;
            }
            B body;
            try {
                body = readBody.apply(bucketOwnerAccount);
            } catch (UncheckedIOException e) {
                synchronized (bucket) {
                    S3Object current = resolveObjectForAccount(bucketOwnerAccount, storeKey).orElse(null);
                    if (current != null && !current.isDeleteMarker()
                            && Objects.equals(current.getDataGeneration(), obj.getDataGeneration())
                            && (obj.getVersionId() != null || bucket.getVersioningStatus() == null)) {
                        throw e;
                    }
                }
                continue;
            }
            synchronized (bucket) {
                S3Object current = resolveObjectForAccount(bucketOwnerAccount, storeKey).orElse(null);
                if (current != null && !current.isDeleteMarker()
                        && Objects.equals(current.getDataGeneration(), obj.getDataGeneration())
                        && (obj.getVersionId() != null || bucket.getVersioningStatus() == null)) {
                    return new Snapshot<>(obj, body);
                }
            }
            discard.accept(body);
            // A concurrent overwrite (or delete) landed mid-read; retry against the new state.
        }
        throw new IllegalStateException(
                "getObject retry limit exceeded for " + bucketName + "/" + key
                        + " - the object is either under sustained concurrent overwrite or the "
                        + "metadata/data resolution paths disagree about where this key lives");
    }

    /**
     * An object's metadata and an open stream over the body that matches it. In memory mode the
     * object also holds the whole body.
     */
    public record ObjectRead(S3Object object, InputStream body) implements Closeable {
        @Override
        public void close() throws IOException {
            body.close();
        }
    }

    /**
     * Like {@link #getObject}, but the body is an open stream instead of a byte array, so serving
     * a large object does not load it into the heap. Every write replaces the object file with an
     * atomic move, so a file opened for the matching generation keeps returning that generation's
     * bytes even if the key is overwritten while the stream is read. The caller closes the result.
     */
    public ObjectRead openObject(String bucketName, String key, String versionId) {
        if (inMemory) {
            S3Object obj = getObject(bucketName, key, versionId);
            return new ObjectRead(obj, new ByteArrayInputStream(obj.getData()));
        }
        if ("null".equals(versionId)) {
            Snapshot<FileChannel> snapshot = readNullVersionSnapshot(bucketName, key,
                    location -> openForRead(location.archived()
                            ? resolveVersionedPathForRead(location.accountId(), bucketName, key, "null")
                            : resolveObjectPathForRead(location.accountId(), bucketName, key)),
                    S3Service::closeQuietly);
            return objectRead(snapshot.object(), snapshot.body());
        }
        if (versionId == null) {
            Snapshot<FileChannel> snapshot = readLatestSnapshot(bucketName, key, versionId,
                    account -> openForRead(resolveObjectPathForRead(account, bucketName, key)),
                    S3Service::closeQuietly);
            return objectRead(snapshot.object(), snapshot.body());
        }
        String bucketOwnerAccount = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket())
                .account();
        S3Object obj = getObjectMetadata(bucketName, key, versionId);
        return objectRead(obj, openForRead(
                resolveVersionedPathForRead(bucketOwnerAccount, bucketName, key, versionId)));
    }

    private static ObjectRead objectRead(S3Object obj, FileChannel channel) {
        try {
            long fileSize = channel.size();
            if (fileSize != obj.getSize()) {
                throw new IllegalStateException("S3 object file for " + obj.getBucketName() + "/"
                        + obj.getKey() + " has " + fileSize + " bytes but metadata declares "
                        + obj.getSize() + "; serving it would corrupt the response framing");
            }
        } catch (IOException e) {
            closeQuietly(channel);
            throw new UncheckedIOException("Failed to read S3 object file size", e);
        } catch (RuntimeException e) {
            closeQuietly(channel);
            throw e;
        }
        return new ObjectRead(obj, Channels.newInputStream(channel));
    }

    private static FileChannel openForRead(Path path) {
        try {
            return FileChannel.open(path, StandardOpenOption.READ);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to open S3 object file", e);
        }
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Nothing was read from it; closing is best effort.
        }
    }

    public S3Object headObject(String bucketName, String key) {
        return headObject(bucketName, key, null);
    }

    public S3Object headObject(String bucketName, String key, String versionId) {
        return getObjectMetadata(bucketName, key, versionId);
    }

    /** Returns true when the (latest-version) object exists, without throwing on a miss. */
    public boolean objectExists(String bucketName, String key) {
        try {
            getObjectMetadata(bucketName, key, null);
            return true;
        } catch (AwsException e) {
            // Only a genuine miss means "does not exist"; surface any other storage error (e.g.
            // NoSuchBucket) instead of masking it as absent, which would let callers act on a wrong
            // answer (e.g. issue a website redirect that hides the real failure).
            if ("NoSuchKey".equals(e.getErrorCode()) || "NoSuchVersion".equals(e.getErrorCode())) {
                return false;
            }
            throw e;
        }
    }

    /** Whether the version {@code versionId} names, the current one when it is null, is a delete marker. */
    public boolean isDeleteMarker(String bucketName, String key, String versionId) {
        return resolveBucketEntry(bucketName)
                .flatMap(bucket -> findStoredObject(bucket, bucketName, key, versionId))
                .map(S3Object::isDeleteMarker)
                .orElse(false);
    }

    public InputStream openObjectStream(String bucketName, String key, String versionId) {
        if ("null".equals(versionId)) {
            return openObject(bucketName, key, versionId).body();
        }
        getObjectMetadata(bucketName, key, versionId);
        String bucketOwnerAccount = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket())
                .account();
        if (inMemory) {
            byte[] data = versionId != null
                    ? memoryDataStore.get(physicalVersionedKey(bucketOwnerAccount, bucketName, key, versionId))
                    : memoryDataStore.get(physicalKey(bucketOwnerAccount, bucketName, key));
            if (data == null) {
                throw new IllegalStateException("S3 object data is missing for " + bucketName + "/" + key);
            }
            return new ByteArrayInputStream(data);
        }
        try {
            Path path = versionId != null
                    ? resolveVersionedPathForRead(bucketOwnerAccount, bucketName, key, versionId)
                    : resolveObjectPathForRead(bucketOwnerAccount, bucketName, key);
            return Files.newInputStream(path);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to open S3 object stream", e);
        }
    }

    public S3Object getObjectMetadata(String bucketName, String key, String versionId) {
        return copyObject(getStoredObject(bucketName, key, versionId));
    }

    public GetObjectAttributesResult getObjectAttributes(String bucketName, String key, String versionId,
                                                         Set<ObjectAttributeName> attributes,
                                                         Integer maxParts, Integer partNumberMarker) {
        S3Object object = getObjectMetadata(bucketName, key, versionId);

        GetObjectAttributesResult result = new GetObjectAttributesResult();
        result.setLastModified(object.getLastModified());
        result.setVersionId(object.getVersionId());

        if (attributes.contains(ObjectAttributeName.E_TAG)) {
            result.setETag(object.getETag());
        }
        if (attributes.contains(ObjectAttributeName.STORAGE_CLASS)) {
            result.setStorageClass(object.getStorageClass());
        }
        if (attributes.contains(ObjectAttributeName.OBJECT_SIZE)) {
            result.setObjectSize(object.getSize());
        }
        if (attributes.contains(ObjectAttributeName.CHECKSUM)) {
            result.setChecksum(object.getChecksum() == null ? null : object.getChecksum().forObjectAttributes());
        }
        if (attributes.contains(ObjectAttributeName.OBJECT_PARTS) && object.getParts() != null && !object.getParts().isEmpty()) {
            result.setObjectParts(buildObjectParts(object, maxParts, partNumberMarker));
        }

        return result;
    }

    private S3Object getStoredObject(String bucketName, String key, String versionId) {
        return getStoredObjectEntry(bucketName, key, versionId).value();
    }

    /**
     * The version {@code versionId} names, or the current version when it is null. The literal
     * {@code "null"} names the null version only (see {@link #isNamedVersion}), and a key without one
     * answers as any missing version does.
     */
    private AccountAwareStorageBackend.OwnedEntry<S3Object> getStoredObjectEntry(
            String bucketName, String key, String versionId) {
        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());

        return new AccountAwareStorageBackend.OwnedEntry<>(ownedBucket.account(),
                requireStoredObject(ownedBucket, bucketName, key, versionId));
    }

    private S3Object requireStoredObject(AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket,
                                         String bucketName, String key, String versionId) {
        S3Object object = findStoredObject(ownedBucket, bucketName, key, versionId)
                .orElseThrow(() -> versionId != null ? noSuchVersion(key, versionId) : noSuchKey(key));
        if (object.isDeleteMarker()) {
            throw new S3DeleteMarkerException(object);
        }
        return object;
    }

    private static AwsException noSuchBucket() {
        return new AwsException("NoSuchBucket", "The specified bucket does not exist", 404);
    }

    private static AwsException noSuchKey(String key) {
        return new AwsException("NoSuchKey", "The specified key does not exist.", 404, Map.of("Key", key));
    }

    private static AwsException noSuchVersion(String key, String versionId) {
        return new AwsException("NoSuchVersion", "The specified version does not exist.", 404,
                Map.of("Key", key, "VersionId", versionId));
    }

    /** The stored version {@code versionId} names, the current one when it is null, delete markers included. */
    private Optional<S3Object> findStoredObject(AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket,
                                                String bucketName, String key, String versionId) {
        return findStoredVersionForAccount(ownedBucket.account(), bucketName, key, versionId)
                .map(StoredVersion::object);
    }

    /**
     * One resolved metadata entry and the store key that supplied it. The store key matters for
     * named null-version body reads: that version can move from the plain key to its reserved
     * history key without changing its data-generation token.
     */
    private record StoredVersion(String storeKey, S3Object object) { }

    private Optional<StoredVersion> findStoredVersion(String bucketName, String key, String versionId) {
        return findStoredVersion(bucketName, key, versionId, this::resolveObject);
    }

    private Optional<StoredVersion> findStoredVersionForAccount(
            String accountId, String bucketName, String key, String versionId) {
        return findStoredVersion(bucketName, key, versionId,
                storeKey -> resolveObjectForAccount(accountId, storeKey));
    }

    private Optional<StoredVersion> findStoredVersion(String bucketName, String key, String versionId,
                                                      Function<String, Optional<S3Object>> lookup) {
        String latestKey = objectKey(bucketName, key);
        if (versionId == null) {
            return lookup.apply(latestKey).map(object -> new StoredVersion(latestKey, object));
        }
        if ("null".equals(versionId)) {
            Optional<StoredVersion> currentNull = lookup.apply(latestKey)
                    .filter(object -> key.equals(object.getKey()))
                    .filter(object -> isNamedVersion(object, versionId))
                    .map(object -> new StoredVersion(latestKey, object));
            if (currentNull.isPresent()) {
                return currentNull;
            }
        }
        String historyKey = versionedKey(bucketName, key, versionId);
        return lookup.apply(historyKey)
                .filter(object -> !"null".equals(versionId) || key.equals(object.getKey()))
                .filter(object -> isNamedVersion(object, versionId))
                .map(object -> new StoredVersion(historyKey, object));
    }

    /**
     * Whether {@code object} is the version {@code versionId}
     * names. The literal {@code "null"} names only the null version, an object without a version id:
     * a current version that has one is not it, so resolution must continue to the null-version
     * history entry.
     */
    private static boolean isNamedVersion(S3Object object, String versionId) {
        return !"null".equals(versionId) || object.getVersionId() == null;
    }

    // AWS lists part-level checksums only for composite objects; a full-object multipart object
    // reports its part count alone.
    private GetObjectAttributesParts buildObjectParts(S3Object object, Integer maxParts, Integer partNumberMarker) {
        List<Part> sortedParts = new ArrayList<>(Part.copyAll(object.getParts()));
        sortedParts.sort(Comparator.comparingInt(Part::getPartNumber));
        if (object.getChecksum() == null || object.getChecksum().getChecksumType() != ChecksumType.COMPOSITE) {
            GetObjectAttributesParts countOnly = new GetObjectAttributesParts();
            countOnly.setPartsCount(sortedParts.size());
            return countOnly;
        }

        int max = (maxParts == null || maxParts <= 0) ? 1000 : maxParts;
        int marker = Math.max(partNumberMarker != null ? partNumberMarker : 0, 0);

        List<Part> visibleParts = sortedParts.stream()
                .filter(part -> part.getPartNumber() > marker)
                .toList();
        List<Part> returnedParts = visibleParts.stream().limit(max).toList();

        GetObjectAttributesParts result = new GetObjectAttributesParts();
        result.setPartChecksumsAvailable(true);
        result.setMaxParts(max);
        result.setPartNumberMarker(marker);
        result.setParts(returnedParts);
        result.setPartsCount(sortedParts.size());
        result.setTruncated(visibleParts.size() > returnedParts.size());
        result.setNextPartNumberMarker(returnedParts.isEmpty()
                ? marker
                : returnedParts.get(returnedParts.size() - 1).getPartNumber());
        return result;
    }

    public S3Object deleteObject(String bucketName, String key) {
        return deleteObject(bucketName, key, null, false);
    }

    public S3Object deleteObject(String bucketName, String key, String versionId) {
        return deleteObject(bucketName, key, versionId, false);
    }

    public S3Object deleteObject(String bucketName, String key, String versionId, boolean bypassGovernance) {
        return deleteObject(bucketName, key, versionId, bypassGovernance, null);
    }

    /**
     * Deletes an object, first checking an {@code If-Match} precondition when one is given.
     *
     * <p>As on S3, the precondition is evaluated against the current version of the key even
     * when {@code versionId} addresses an older one: a missing key, or a current delete marker,
     * answers {@code NoSuchKey}, and an ETag that does not match answers {@code 412}.
     *
     * <p>A deletion that rests on a bucket ACL's grant admitting it in this request on the caller owning the
     * object ({@link S3OwnershipAdmissions}) is checked again under the bucket monitor, and refused once the
     * grant no longer admits it, as when another request has written over the object since.
     */
    public S3Object deleteObject(String bucketName, String key, String versionId, boolean bypassGovernance,
                                 String ifMatch) {
        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        Bucket bucket = ownedBucket.value();
        List<S3OwnershipAdmissions.Admission> admitted = versionId == null
                ? S3OwnershipAdmissions.admitted(bucketName, key)
                : List.of();

        // The bucket monitor serializes this against PutObject's annotation cleanup and the
        // annotation subresource writes, which hold the same monitor (storeObjectInternal
        // already runs under it via storeObject). The precondition is checked under it too,
        // so a concurrent overwrite cannot land between the check and the delete.
        Supplier<S3Object> locked = () -> {
            synchronized (bucket) {
                requireStillAdmitted(admitted, bucketName, key);
                checkDeletePrecondition(bucketName, key, ifMatch);
                return deleteObjectLocked(bucket, bucketName, key, versionId, bypassGovernance, OBJECT_REMOVED_EVENT);
            }
        };
        if (objectStore instanceof AccountAwareStorageBackend<?> aware
                && ownedBucket.account().equals(aware.accountId())) {
            return locked.get();
        }
        return RequestScopes.callAs(ownedBucket.account(), locked);
    }

    /**
     * Deletes every object whose key starts with {@code prefix}. The bucket monitor is held across the
     * listing, the authorization of each key and the deletes, so a concurrent PutObject cannot land
     * between them and survive. {@code authorizeDelete} runs for every key before the first delete, so
     * a denial removes nothing.
     */
    public int deleteObjectsWithPrefix(String bucketName, String prefix, Consumer<String> authorizeDelete) {
        Bucket bucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket())
                .value();
        synchronized (bucket) {
            List<String> keys = new ArrayList<>();
            String continuationToken = null;
            do {
                ListObjectsResult page = listObjectsWithPrefixes(
                        bucketName, prefix, null, DELETE_PREFIX_PAGE_SIZE, continuationToken, null);
                for (S3Object object : page.objects()) {
                    keys.add(object.getKey());
                }
                continuationToken = page.isTruncated() ? page.nextContinuationToken() : null;
            } while (continuationToken != null);
            for (String key : keys) {
                authorizeDelete.accept(key);
            }
            for (String key : keys) {
                deleteObject(bucketName, key);
            }
            return keys.size();
        }
    }

    // A current delete marker answers 404 NoSuchKey, the same as a missing key. That is deliberate:
    // the S3 conditional-deletes guide says "If the latest version of the object is a delete marker,
    // the object doesn't exist and the DeleteObject API will fail and return a 412 Precondition
    // Failed response", but real S3 (general purpose bucket, ap-southeast-2, measured 2026-09-07)
    // answered 404 NoSuchKey for If-Match: * over a current delete marker. Follow the measurement.
    private void checkDeletePrecondition(String bucketName, String key, String ifMatch) {
        if (ifMatch == null) {
            return;
        }
        S3Object current = objectStore.get(objectKey(bucketName, key)).orElse(null);
        if (current == null || current.isDeleteMarker()) {
            throw noSuchKey(key);
        }
        // S3 reads the header of a delete as one ETag, so a list of them matches none.
        String expected = normalizeEntityTag(ifMatch);
        if (!"*".equals(expected) && !expected.equals(normalizeEntityTag(current.getETag()))) {
            throw new S3PreconditionFailedException("If-Match");
        }
    }

    /** Refuses a delete that would bypass a governance lock in a bucket without Object Lock. */
    void requireObjectLockForBypass(String bucketName) {
        resolveBucketEntry(bucketName)
                .map(AccountAwareStorageBackend.OwnedEntry::value)
                .filter(bucket -> !bucket.isObjectLockEnabled())
                .ifPresent(bucket -> {
                    throw S3DeleteRefusals.bypassWithoutObjectLock();
                });
    }

    /**
     * Deletes as DeleteObject does. {@code removalEvent} is the notification event family the
     * deletion is reported under: {@code ObjectRemoved} for a request, {@code LifecycleExpiration}
     * when a lifecycle rule expires the object.
     */
    private S3Object deleteObjectLocked(Bucket bucket, String bucketName, String key,
                                        String versionId, boolean bypassGovernance, String removalEvent) {
        if (bucket.isVersioningEnabled() && versionId == null) {
            // A delete marker preserves the previous version, including its lock settings.
            S3Object previous = objectStore.get(objectKey(bucketName, key)).orElse(null);
            boolean preservesNull = previous != null && !previous.isDeleteMarker()
                    && previous.getVersionId() == null;
            S3Object priorNullHistory = preservesNull
                    ? objectStore.get(versionedKey(bucketName, key, "null")).map(S3Service::copyObject).orElse(null)
                    : null;
            S3Object deleteMarker = new S3Object(bucketName, key, new byte[0], null);
            String markerId = UUID.randomUUID().toString();
            deleteMarker.setVersionId(markerId);
            deleteMarker.setDeleteMarker(true);
            deleteMarker.setLatest(true);
            deleteMarker.setEventSequencer(nextEventSequencer());

            boolean archived = false;
            try {
                if (preservesNull) {
                    archiveCurrentFile(ownerId(), bucketName, key);
                    archived = true;
                    S3Object archivedNull = copyObject(previous);
                    archivedNull.setLatest(false);
                    objectStore.put(versionedKey(bucketName, key, "null"), archivedNull);
                } else if (previous != null && (previous.getVersionId() != null || previous.isDeleteMarker())) {
                    previous.setLatest(false);
                    objectStore.put(versionedKey(bucketName, key, storedVersionId(previous)), previous);
                }
                objectStore.put(versionedKey(bucketName, key, markerId), deleteMarker);
                objectStore.put(objectKey(bucketName, key), deleteMarker);
            } catch (RuntimeException e) {
                if (archived) {
                    restoreNullAfterFailedWrite(ownerId(), bucketName, key,
                            previous, priorNullHistory, markerId, e);
                }
                throw e;
            }
            deleteFile(bucketName, key);
            LOG.debugv("Created delete marker: {0}/{1} v={2}", bucketName, key, markerId);
            fireNotifications(bucketName, key, removalEvent + ":DeleteMarkerCreated", deleteMarker);
            return deleteMarker;
        } else if (versionId == null && bucket.getVersioningStatus() != null) {
            // A suspended bucket replaces the null version, or a null delete marker, with a null delete marker.
            S3Object previous = objectStore.get(objectKey(bucketName, key)).orElse(null);
            if (previous != null && previous.getVersionId() == null && !previous.isDeleteMarker()) {
                checkLockProtection(previous, bypassGovernance);
            }
            checkArchivedNullLock(ownerId(), bucketName, key, bypassGovernance);
            S3Object deleteMarker = new S3Object(bucketName, key, new byte[0], null);
            deleteMarker.setDeleteMarker(true);
            deleteMarker.setLatest(true);
            deleteMarker.setEventSequencer(nextEventSequencer());
            if (previous != null && previous.getVersionId() != null) {
                previous.setLatest(false);
                objectStore.put(versionedKey(bucketName, key, previous.getVersionId()), previous);
            }
            deleteArchivedNullVersion(ownerId(), bucketName, key, true);
            objectStore.put(objectKey(bucketName, key), deleteMarker);
            deleteFile(bucketName, key);
            deleteAllAnnotationsFor(bucketName, key, null);
            LOG.debugv("Created null delete marker: {0}/{1}", bucketName, key);
            fireNotifications(bucketName, key, removalEvent + ":DeleteMarkerCreated", deleteMarker);
            return deleteMarker;
        } else if (versionId != null) {
            String historyKey = versionedKey(bucketName, key, versionId);
            S3Object toDelete = objectStore.get(historyKey)
                    .filter(existing -> !"null".equals(versionId) || key.equals(existing.getKey()))
                    .filter(existing -> isNamedVersion(existing, versionId))
                    .orElse(null);
            if (toDelete == null && "null".equals(versionId)) {
                // A current null version or null delete marker exists only at the plain latest key.
                toDelete = objectStore.get(objectKey(bucketName, key))
                        .filter(candidate -> key.equals(candidate.getKey()))
                        .filter(candidate -> candidate.getVersionId() == null)
                        .orElse(null);
                if (toDelete == null) {
                    return null;
                }
            }
            if (toDelete != null && !toDelete.isDeleteMarker()) {
                checkLockProtection(toDelete, bypassGovernance);
            }
            // Permanently delete a specific version (metadata + file data)
            objectStore.delete(historyKey);
            if (toDelete != null) {
                removedVersionPositions.put(versionedKey(bucketName, key, reportedVersionId(toDelete)), toDelete);
            }
            deleteVersionedFile(bucketName, key, versionId);
            deleteAllAnnotationsFor(bucketName, key, normalizeNullVersionId(versionId));
            LOG.debugv("Permanently deleted version: {0}/{1} v={2}", bucketName, key, versionId);
            // Promote the next most-recent version when the deleted one was the latest
            String latestKey = objectKey(bucketName, key);
            objectStore.get(latestKey).ifPresent(latest -> {
                if (versionId.equals(storedVersionId(latest))) {
                    String vPrefix = versionedKey(bucketName, key, "");
                    List<S3Object> remaining = objectStore.scan(k -> k.startsWith(vPrefix))
                            .stream()
                            .filter(candidate -> key.equals(candidate.getKey()))
                            .collect(Collectors.toCollection(ArrayList::new));
                    objectStore.get(versionedKey(bucketName, key, "null")).ifPresent(remaining::add);
                    if (remaining.isEmpty()) {
                        objectStore.delete(latestKey);
                        deleteFile(bucketName, key);
                    } else {
                        S3Object newLatest = copyObject(remaining.stream()
                                .max(WRITE_ORDER)
                                .orElseThrow());
                        if (newLatest.getVersionId() == null) {
                            newLatest.setDataGeneration(nextDataGeneration());
                        }
                        // The promoted version's body becomes current before its metadata is
                        // published, the order storeObjectInternal writes in, so a concurrent GET
                        // never pairs the promoted version with the deleted version's bytes.
                        // Delete markers have no versioned file.
                        if (!newLatest.isDeleteMarker()) {
                            promoteVersionedFile(bucketName, key, storedVersionId(newLatest));
                        }
                        newLatest.setLatest(true);
                        objectStore.put(versionedKey(bucketName, key, storedVersionId(newLatest)), newLatest);
                        objectStore.put(latestKey, newLatest);
                        if (newLatest.isDeleteMarker()) {
                            deleteFile(bucketName, key);
                        }
                    }
                }
            });
            if (toDelete != null) {
                fireNotifications(bucketName, key, removalEvent + ":Delete", toDelete);
            }
            return toDelete;
        } else {
            S3Object existing = objectStore.get(objectKey(bucketName, key)).orElse(null);
            // Check lock on the non-versioned object before delete
            if (existing != null && !existing.isDeleteMarker()) {
                checkLockProtection(existing, bypassGovernance);
            }
            // Non-versioned delete
            checkArchivedNullLock(ownerId(), bucketName, key, bypassGovernance);
            deleteArchivedNullVersion(ownerId(), bucketName, key, true);
            objectStore.delete(objectKey(bucketName, key));
            deleteFile(bucketName, key);
            deleteAllAnnotationsFor(bucketName, key, null);
            LOG.debugv("Deleted object: {0}/{1}", bucketName, key);
            fireNotifications(bucketName, key, removalEvent + ":Delete", null);
            return null;
        }
    }

    /**
     * Returns whether the requested object version is currently protected by an active
     * GOVERNANCE retention period. The bypass permission is only relevant for those versions;
     * an {@code x-amz-bypass-governance-retention} header on an otherwise unprotected batch
     * entry must not make that entry require {@code s3:BypassGovernanceRetention}.
     */
    public boolean isGovernanceRetentionActive(String bucketName, String key, String versionId) {
        String bucketOwnerAccount = getBucketOwnerAccountId(bucketName);
        S3Object object = findStoredVersionForAccount(bucketOwnerAccount, bucketName, key, versionId)
                .map(StoredVersion::object)
                .orElse(null);
        return object != null
                && !object.isDeleteMarker()
                && "GOVERNANCE".equals(object.getObjectLockMode())
                && object.getRetainUntilDate() != null
                && Instant.now().isBefore(object.getRetainUntilDate());
    }

    public record ListObjectsResult(List<S3Object> objects, List<String> commonPrefixes, boolean isTruncated, String nextContinuationToken) {}

    public List<S3Object> listObjects(String bucketName, String prefix, String delimiter, int maxKeys) {
        return listObjectsWithPrefixes(bucketName, prefix, delimiter, maxKeys, null, null).objects();
    }

    public ListObjectsResult listObjectsWithPrefixes(String bucketName, String prefix, String delimiter, int maxKeys) {
        return listObjectsWithPrefixes(bucketName, prefix, delimiter, maxKeys, null, null);
    }

    private static final Comparator<S3Object> BY_KEY = Comparator.comparing(S3Object::getKey);

    public ListObjectsResult listObjectsWithPrefixes(String bucketName, String prefix, String delimiter, int maxKeys,
                                                     String continuationToken, String startAfter) {
        String bucketOwnerAccount = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket())
                .account();

        String keyPrefix = bucketName + "/";
        String fullPrefix = prefix != null ? keyPrefix + prefix : keyPrefix;
        List<S3Object> storedObjects = scanCurrentObjects(bucketOwnerAccount, bucketName, fullPrefix);

        // continuation-token takes precedence; it encodes the last key seen on a previous page.
        String filterKey = continuationToken != null ? continuationToken : startAfter;
        List<S3Object> allObjects = new ArrayList<>(storedObjects.size());
        for (S3Object obj : storedObjects) {
            if (!obj.isDeleteMarker() && (filterKey == null || obj.getKey().compareTo(filterKey) > 0)) {
                allObjects.add(obj);
            }
        }

        // see https://docs.aws.amazon.com/AmazonS3/latest/userguide/using-prefixes.html
        List<String> commonPrefixes = List.of();

        if (delimiter != null && !delimiter.isEmpty()) {
            DelimiterGroups<S3Object> groups = groupByDelimiter(allObjects, prefix, delimiter, S3Object::getKey);
            allObjects = groups.direct();
            commonPrefixes = groups.commonPrefixes();
            if (filterKey != null) {
                commonPrefixes.removeIf(cp -> cp.compareTo(filterKey) <= 0);
            }
        }

        allObjects.sort(BY_KEY);

        // S3 counts both direct objects and common prefixes.
        // Each common prefix group (e.g. "docs/") uses one entry regardless of
        // how many keys it contains. Merge both sorted lists lexicographically
        // and stop at maxKeys to try to match S3 ListObjectsV2 behavior.
        // see https://docs.aws.amazon.com/AmazonS3/latest/API/API_ListObjectsV2.html
        boolean isTruncated = false;
        String nextContinuationToken = null;
        if (maxKeys >= 0) {
            List<S3Object> limitedObjects = new ArrayList<>(Math.min(maxKeys, allObjects.size()));
            List<String> limitedPrefixes = new ArrayList<>(Math.min(maxKeys, commonPrefixes.size()));
            int count = 0;
            int directObjectCount = 0;
            int commonPrefixCount = 0;
            String lastEmittedKey = null;
            while (count < maxKeys && (directObjectCount < allObjects.size() || commonPrefixCount < commonPrefixes.size())) {
                String objectKey = directObjectCount < allObjects.size() ? allObjects.get(directObjectCount).getKey() : null;
                String prefixKey = commonPrefixCount < commonPrefixes.size() ? commonPrefixes.get(commonPrefixCount) : null;
                if (objectKey != null && (prefixKey == null || objectKey.compareTo(prefixKey) <= 0)) {
                    limitedObjects.add(allObjects.get(directObjectCount++));
                    lastEmittedKey = objectKey;
                } else {
                    limitedPrefixes.add(commonPrefixes.get(commonPrefixCount++));
                    lastEmittedKey = prefixKey;
                }
                count++;
            }
            // max-keys=0 is a valid request for an empty page: AWS answers it with IsTruncated=false
            // and no continuation token even when the bucket has more objects.
            isTruncated = maxKeys > 0
                    && (directObjectCount < allObjects.size() || commonPrefixCount < commonPrefixes.size());
            if (isTruncated) {
                nextContinuationToken = lastEmittedKey;
            }
            allObjects = limitedObjects;
            commonPrefixes = limitedPrefixes;
        }

        return new ListObjectsResult(allObjects, commonPrefixes, isTruncated, nextContinuationToken);
    }

    /** The current versions under {@code fullPrefix}: no version history entries and no archived null versions. */
    private List<S3Object> scanCurrentObjects(String bucketOwnerAccount, String bucketName, String fullPrefix) {
        String nullPrefix = nullVersionPrefix(bucketName);
        String historyPrefix = versionPrefix(bucketName);
        if (objectStore instanceof AccountAwareStorageBackend<?> aware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<S3Object> typed = (AccountAwareStorageBackend<S3Object>) aware;
            String account = bucketOwnerAccount != null ? bucketOwnerAccount : typed.accountId();
            String rawPrefix = AccountAwareStorageBackend.rawKey(account, fullPrefix);
            String rawNullPrefix = AccountAwareStorageBackend.rawKey(account, nullPrefix);
            String rawHistoryPrefix = AccountAwareStorageBackend.rawKey(account, historyPrefix);
            return typed.scanRaw(raw -> raw.startsWith(rawPrefix)
                    && !raw.startsWith(rawHistoryPrefix)
                    && !raw.startsWith(rawNullPrefix));
        }
        return objectStore.scan(key -> key.startsWith(fullPrefix)
                && !key.startsWith(historyPrefix)
                && !key.startsWith(nullPrefix));
    }

    private record DelimiterGroups<T>(List<T> direct, List<String> commonPrefixes) {}

    private static <T> DelimiterGroups<T> groupByDelimiter(List<T> items, String prefix, String delimiter,
                                                         Function<T, String> keyExtractor) {
        List<T> direct = new ArrayList<>();
        Set<String> prefixes = new LinkedHashSet<>();
        for (T item : items) {
            String key = keyExtractor.apply(item);
            int index = delimiter == null || delimiter.isEmpty() ? -1
                    : key.indexOf(delimiter, prefix == null ? 0 : prefix.length());
            if (index < 0) {
                direct.add(item);
            } else {
                prefixes.add(key.substring(0, index + delimiter.length()));
            }
        }
        List<String> commonPrefixes = new ArrayList<>(prefixes);
        Collections.sort(commonPrefixes);
        return new DelimiterGroups<>(direct, commonPrefixes);
    }

    public S3Object copyObject(String sourceBucket, String sourceKey,
                               String destBucket, String destKey) {
        return copyObject(sourceBucket, sourceKey, destBucket, destKey, new CopyObjectOptions());
    }

    public S3Object copyObject(String sourceBucket, String sourceKey,
                               String destBucket, String destKey, String versionId) {
        return copyObject(sourceBucket, sourceKey, destBucket, destKey, null, new CopyObjectOptions());
    }

    public S3Object copyObject(String sourceBucket, String sourceKey,
                               String destBucket, String destKey,
                               String metadataDirective, Map<String, String> replacementMetadata,
                               String storageClass, String contentType) {
        return copyObject(sourceBucket, sourceKey, destBucket, destKey,
                new CopyObjectOptions()
                        .withMetadataDirective(metadataDirective)
                        .withReplacementMetadata(replacementMetadata)
                        .withStorageClass(storageClass)
                        .withContentType(contentType));
    }

    public S3Object copyObject(String sourceBucket, String sourceKey,
                               String destBucket, String destKey,
                               String metadataDirective, Map<String, String> replacementMetadata,
                               String storageClass, String contentType, String contentEncoding,
                               String contentDisposition, String cacheControl, String serverSideEncryption, String acl) {
        return copyObject(sourceBucket, sourceKey, destBucket, destKey,
                new CopyObjectOptions()
                        .withMetadataDirective(metadataDirective)
                        .withReplacementMetadata(replacementMetadata)
                        .withStorageClass(storageClass)
                        .withContentType(contentType)
                        .withContentEncoding(contentEncoding)
                        .withContentDisposition(contentDisposition)
                        .withCacheControl(cacheControl)
                        .withServerSideEncryption(serverSideEncryption)
                        .withAcl(acl));
    }

    public S3Object copyObject(String sourceBucket, String sourceKey,
                               String destBucket, String destKey, String versionId,
                               String metadataDirective, Map<String, String> replacementMetadata,
                               String storageClass, String contentType, String contentEncoding,
                               String contentDisposition, String cacheControl, String serverSideEncryption, String acl) {
        return copyObject(sourceBucket, sourceKey, destBucket, destKey, versionId,
                new CopyObjectOptions()
                        .withMetadataDirective(metadataDirective)
                        .withReplacementMetadata(replacementMetadata)
                        .withStorageClass(storageClass)
                        .withContentType(contentType)
                        .withContentEncoding(contentEncoding)
                        .withContentDisposition(contentDisposition)
                        .withCacheControl(cacheControl)
                        .withServerSideEncryption(serverSideEncryption)
                        .withAcl(acl));
    }
    public S3Object copyObject(String sourceBucket, String sourceKey,
                               String destBucket, String destKey, String versionId, CopyObjectOptions options)
    {
        return copyObjectVersion(sourceBucket, sourceKey, destBucket, destKey, versionId, options).object();
    }

    /** A copy and the version id of the source object it was copied from, null when the source has none. */
    public record CopiedObject(S3Object object, String sourceVersionId) { }

    public CopiedObject copyObjectVersion(String sourceBucket, String sourceKey,
                                          String destBucket, String destKey, String versionId,
                                          CopyObjectOptions options) {
        return copyObjectVersion(sourceBucket, sourceKey, destBucket, destKey, versionId, options, null);
    }

    public CopiedObject copyObjectVersion(String sourceBucket, String sourceKey,
                                          String destBucket, String destKey, String versionId,
                                          CopyObjectOptions options, S3AccessPoint sourceAccessPoint) {
        CopyObjectOptions effectiveOptions = options != null ? options : new CopyObjectOptions();
        CopySource source = withAccessPointRoute(sourceAccessPoint,
                () -> pinCopySource(sourceBucket, sourceKey, versionId));
        S3Object copy = copyPinnedSource(sourceBucket, sourceKey, destBucket, destKey, source, effectiveOptions);
        return new CopiedObject(copy, source.object().getVersionId());
    }

    private <T> T withAccessPointRoute(S3AccessPoint accessPoint, Supplier<T> action) {
        return S3AccessPointLookup.withAccessPointRoute(requestContextInstance, accessPoint, action);
    }

    public S3Object copyObject(String sourceBucket, String sourceKey,
                               String destBucket, String destKey, CopyObjectOptions options) {
        CopyObjectOptions effectiveOptions = options != null ? options : new CopyObjectOptions();
        return copyPinnedSource(sourceBucket, sourceKey, destBucket, destKey,
                pinCopySource(sourceBucket, sourceKey, null), effectiveOptions);
    }

    private S3Object copyPinnedSource(String sourceBucket, String sourceKey, String destBucket, String destKey,
                                      CopySource source, CopyObjectOptions effectiveOptions) {
        try {
            requireArchivedObjectReadable(source.object(), ARCHIVED_COPY_SOURCE_MESSAGE);
            validatedWebsiteRedirectLocation(effectiveOptions.getWebsiteRedirectLocation());
            checkCopySourcePreconditions(source.object(), effectiveOptions.getCopySourceConditions());
            validateSseCustomerAccess(source.object(),
                    effectiveOptions.getCopySourceSseCustomerAlgorithm(),
                    effectiveOptions.getCopySourceSseCustomerKey(),
                    effectiveOptions.getCopySourceSseCustomerKeyMd5());
            requireCopyableSize(source.object());
            return copyS3Object(sourceBucket, sourceKey, destBucket, destKey, source, effectiveOptions);
        } finally {
            // A stored copy moved its pinned file into place, so this only removes one a failed
            // copy left behind.
            if (source.pinnedFile() != null) {
                deleteQuietly(source.pinnedFile(), "pinned copy source that was not stored");
            }
        }
    }

    // S3 copies at most 5 GiB in one CopyObject; a larger object is copied with UploadPartCopy.
    static final long MAX_COPY_OBJECT_SOURCE_SIZE = 5L * 1024 * 1024 * 1024;

    // The most one part of a multipart upload can hold, per S3's multipart upload limits.
    static final long MAX_PART_SIZE = 5L * 1024 * 1024 * 1024;
    static final long MIN_PART_SIZE = 5L * 1024 * 1024;

    // The User Guide's "up to 5 GB" in one PutObject, read as 5 GiB like CopyObject's 5 GB limit;
    // a larger object is uploaded in parts.
    static final long MAX_PUT_OBJECT_SIZE = 5L * 1024 * 1024 * 1024;

    /**
     * The message of S3's {@code EntityTooLarge} error as S3 sends it, which is not the wording of the
     * error code table's description.
     */
    static final String ENTITY_TOO_LARGE_MESSAGE = "Your proposed upload exceeds the maximum allowed size";

    /** S3's error for an upload over the most it takes, naming the size proposed and the most allowed. */
    static AwsException entityTooLarge(long proposedSize, long maxSizeAllowed) {
        return new AwsException("EntityTooLarge", ENTITY_TOO_LARGE_MESSAGE, 400,
                Map.of("ProposedSize", proposedSize, "MaxSizeAllowed", maxSizeAllowed));
    }

    /** The same error for a body that ran past the most allowed before its whole size was known. */
    static AwsException entityTooLarge(long maxSizeAllowed) {
        return new AwsException("EntityTooLarge", ENTITY_TOO_LARGE_MESSAGE, 400,
                Map.of("MaxSizeAllowed", maxSizeAllowed));
    }

    /**
     * The message of S3's {@code EntityTooSmall} error as S3 sends it, which, like
     * {@link #ENTITY_TOO_LARGE_MESSAGE}, is not the wording of the error code table's description.
     */
    static final String ENTITY_TOO_SMALL_MESSAGE = "Your proposed upload is smaller than the minimum allowed size";

    /** S3's error for an upload under the least it takes, naming the size proposed and the least allowed. */
    static AwsException entityTooSmall(long proposedSize, long minSizeAllowed) {
        return new AwsException("EntityTooSmall", ENTITY_TOO_SMALL_MESSAGE, 400,
                Map.of("ProposedSize", proposedSize, "MinSizeAllowed", minSizeAllowed));
    }

    /** The same error for an undersized multipart part, identifying its number and ETag. */
    static AwsException entityTooSmall(long proposedSize, long minSizeAllowed, int partNumber, String eTag) {
        return new AwsException("EntityTooSmall", ENTITY_TOO_SMALL_MESSAGE, 400,
                Map.of("ProposedSize", proposedSize, "MinSizeAllowed", minSizeAllowed,
                        "PartNumber", partNumber, "ETag", eTag));
    }

    static void requireCopyableSize(S3Object source) {
        if (source.getSize() > MAX_COPY_OBJECT_SOURCE_SIZE) {
            throw new AwsException("InvalidRequest",
                    "The specified copy source is larger than the maximum allowable size for a copy source: "
                            + MAX_COPY_OBJECT_SOURCE_SIZE, 400);
        }
    }

    /**
     * The source of a copy, held for the length of the copy: its metadata and, in disk modes, a
     * temporary hard link to the file generation that metadata describes. The link keeps those
     * bytes even if the source is overwritten meanwhile, since an object file is only ever replaced
     * by a rename, and the copy can store the file without reading it into memory. In memory mode
     * the bytes come with the object, as before.
     */
    private record CopySource(S3Object object, Path pinnedFile, String bucketAccountId) { }

    /** A copy's body, with the ETag and checksum to store it under (null to compute them from bytes). */
    private record CopyBody(ObjectBody body, String eTag, S3Checksum checksum) { }

    private static final Pattern SINGLE_PART_ETAG = Pattern.compile("[0-9a-f]{32}");

    private CopySource pinCopySource(String bucketName, String key, String versionId) {
        String bucketOwnerAccount = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket())
                .account();
        // The size limit is checked on the metadata before anything is pinned: without hard links,
        // pinning copies the file, and a source too large to copy must not be duplicated to refuse it.
        S3Object metadata = getObjectMetadata(bucketName, key, versionId);
        requireCopyableSize(metadata);
        // Likewise an unrestored archive source: refuse it on the metadata, before a pin can copy the file.
        requireArchivedObjectReadable(metadata, ARCHIVED_COPY_SOURCE_MESSAGE);
        if (inMemory) {
            return new CopySource(getObject(bucketName, key, versionId), null, bucketOwnerAccount);
        }
        if ("null".equals(versionId)) {
            Snapshot<Path> snapshot = readNullVersionSnapshot(bucketName, key,
                    location -> pinFile(location.archived()
                            ? resolveVersionedPathForRead(location.accountId(), bucketName, key, "null")
                            : resolveObjectPathForRead(location.accountId(), bucketName, key)),
                    pinned -> deleteQuietly(pinned, "pinned null-version copy source of a read that raced an overwrite"));
            return checkedCopySource(snapshot.object(), snapshot.body(), bucketOwnerAccount);
        }
        if (versionId == null) {
            Snapshot<Path> snapshot = readLatestSnapshot(bucketName, key, versionId,
                    account -> pinFile(resolveObjectPathForRead(account, bucketName, key)),
                    pinned -> deleteQuietly(pinned, "pinned copy source of a read that raced an overwrite"));
            return checkedCopySource(snapshot.object(), snapshot.body(), bucketOwnerAccount);
        }
        S3Object obj = getObjectMetadata(bucketName, key, versionId);
        return checkedCopySource(obj, pinFile(
                resolveVersionedPathForRead(bucketOwnerAccount, bucketName, key, versionId)),
                bucketOwnerAccount);
    }

    private CopySource checkedCopySource(S3Object obj, Path pinned, String bucketAccountId) {
        long fileSize;
        try {
            fileSize = Files.size(pinned);
        } catch (IOException e) {
            deleteQuietly(pinned, "pinned copy source whose size could not be read");
            throw new UncheckedIOException("Failed to read an S3 object file", e);
        }
        if (fileSize != obj.getSize()) {
            deleteQuietly(pinned, "pinned copy source whose size does not match its metadata");
            throw new IllegalStateException("S3 object file for " + obj.getBucketName() + "/"
                    + obj.getKey() + " has " + fileSize + " bytes but metadata declares " + obj.getSize());
        }
        return new CopySource(obj, pinned, bucketAccountId);
    }

    /**
     * A temporary hard link to {@code file} beside it, or a copy where the filesystem has no hard
     * links. A failed pin removes whatever it created, since the caller never gets its path.
     */
    private Path pinFile(Path file) {
        Path pinned = file.resolveSibling(tempSiblingName());
        try {
            try {
                Files.createLink(pinned, file);
            } catch (UnsupportedOperationException | FileSystemException e) {
                LOG.debugv(e, "No hard link for {0}, copying it to pin a copy source", file);
                Files.copy(file, pinned);
            }
            return pinned;
        } catch (IOException e) {
            deleteQuietly(pinned, "partly pinned copy source");
            throw new UncheckedIOException("Failed to pin the copy source", e);
        }
    }

    /**
     * The copy's body, ETag and checksum. In disk modes the pinned file is the body, and it is read,
     * once, only for what cannot carry over from the source: a single-part source's ETag is the MD5
     * of its bytes and stays, while a multipart one's has to be computed; the source's checksum
     * stays unless a new or composite one has to become a full-object checksum.
     */
    private CopyBody copyBody(CopySource source, S3Checksum effectiveChecksum, ChecksumAlgorithm copyChecksumAlgorithm) {
        S3Object object = source.object();
        if (source.pinnedFile() == null) {
            return new CopyBody(new BytesBody(object.getData()), null, effectiveChecksum);
        }
        boolean needsETag = !SINGLE_PART_ETAG.matcher(stripSurroundingQuotes(object.getETag())).matches();
        S3Checksum.Calculator calculator = effectiveChecksum == null ? S3Checksum.calculator(copyChecksumAlgorithm) : null;
        String eTag = object.getETag();
        if (needsETag || calculator != null) {
            String md5ETag = hashFile(source.pinnedFile(), needsETag, calculator);
            if (needsETag) {
                eTag = md5ETag;
            }
        }
        return new CopyBody(new AssembledBody(source.pinnedFile(), object.getSize()), eTag,
                calculator != null ? calculator.fullObject() : effectiveChecksum);
    }

    /** Reads {@code file} once, feeding {@code checksum} if given; returns its MD5 ETag when {@code md5}. */
    private static String hashFile(Path file, boolean md5, S3Checksum.Calculator checksum) {
        try {
            MessageDigest digest = md5 ? Digests.md5Digest() : null;
            byte[] buffer = new byte[1 << 20];
            try (InputStream in = Files.newInputStream(file)) {
                for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                    if (digest != null) {
                        digest.update(buffer, 0, read);
                    }
                    if (checksum != null) {
                        checksum.update(buffer, 0, read);
                    }
                }
            }
            return digest == null ? null : "\"" + bytesToHex(digest.digest()) + "\"";
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read an S3 object file", e);
        }
    }

    // --- Versioning Operations ---

    /**
     * Sets the bucket's versioning status. Versioning cannot be suspended on a bucket with Object
     * Lock, and S3 was recorded refusing it with {@code 409 InvalidBucketState}; enabling it again
     * is accepted. The check and the write take the bucket monitor that
     * {@link #putObjectLockConfiguration} takes, so a concurrent suspend and lock cannot both pass.
     */
    public void putBucketVersioning(String bucketName, String status) {
        Bucket bucket = requireBucket(bucketName);
        if (!"Enabled".equals(status) && !"Suspended".equals(status)) {
            throw new AwsException("MalformedXML",
                    "Versioning status must be 'Enabled' or 'Suspended'.", 400);
        }
        synchronized (bucket) {
            requireSameRecord(bucketName, bucket);
            if ("Suspended".equals(status) && bucket.isObjectLockEnabled()) {
                throw new AwsException("InvalidBucketState",
                        "An Object Lock configuration is present on this bucket, so the versioning state "
                                + "cannot be changed.", 409);
            }
            bucket.setVersioningStatus(status);
            bucketStore.put(bucketName, bucket);
        }
        LOG.infov("Set versioning for bucket {0}: {1}", bucketName, status);
    }

    public String getBucketVersioning(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        return bucket.getVersioningStatus();
    }

    /** Whether the bucket carries Object Lock, without the 404 GetObjectLockConfiguration answers when it has not. */
    public boolean isObjectLockEnabled(String bucketName) {
        return bucketStore.get(bucketName)
                .map(Bucket::isObjectLockEnabled)
                .orElse(false);
    }

    /** Whether the bucket has its requester pay for requests; false when the calling account has no such bucket. */
    public boolean isRequesterPays(String bucketName) {
        return bucketStore.get(bucketName)
                .map(Bucket::getRequestPaymentPayer)
                .filter("Requester"::equals)
                .isPresent();
    }

    /** Captures only the bucket settings CloudFormation can change during an in-place update. */
    public String snapshotBucketConfiguration(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("bucketName", bucketName);
        snapshot.put("versioningStatus", bucket.getVersioningStatus());
        snapshot.put("corsConfiguration", bucket.getCorsConfiguration());
        snapshot.put("publicAccessBlockConfiguration", bucket.getPublicAccessBlockConfiguration());
        snapshot.put("publicAccessBlockDeleted", bucket.isPublicAccessBlockDeleted());
        snapshot.put("encryptionConfiguration", bucket.getEncryptionConfiguration());
        snapshot.put("lifecycleConfiguration", bucket.getLifecycleConfiguration());
        snapshot.put("transitionDefaultMinimumObjectSize", bucket.getTransitionDefaultMinimumObjectSize());
        snapshot.put("ownershipControlsConfiguration", bucket.getOwnershipControlsConfiguration());
        snapshot.put("loggingConfiguration", bucket.getLoggingConfiguration());
        snapshot.set("websiteConfiguration", objectMapper.valueToTree(bucket.getWebsiteConfiguration()));
        snapshot.set("tags", objectMapper.valueToTree(bucket.getTags()));
        snapshot.set("notificationConfiguration", objectMapper.valueToTree(bucket.getNotificationConfiguration()));
        snapshot.put("objectLockEnabled", bucket.isObjectLockEnabled());
        ObjectLockRetention retention = bucket.getDefaultRetention();
        if (retention == null) {
            snapshot.putNull("objectLockDefaultRetention");
        } else {
            ObjectNode retentionNode = objectMapper.createObjectNode();
            retentionNode.put("mode", retention.mode());
            retentionNode.put("unit", retention.unit());
            retentionNode.put("value", retention.value());
            snapshot.set("objectLockDefaultRetention", retentionNode);
        }
        return snapshot.toString();
    }

    /** Restores a CloudFormation update snapshot without revalidating notification destinations. */
    public void restoreBucketConfiguration(String bucketName, String rawSnapshot) {
        JsonNode snapshot;
        NotificationConfiguration notifications;
        WebsiteConfiguration website;
        Map<String, String> tags;
        try {
            snapshot = objectMapper.readTree(rawSnapshot);
            if (snapshot == null || !snapshot.isObject() || !bucketName.equals(JsonNodes.asText(snapshot.path("bucketName")))
                    || !snapshot.has("notificationConfiguration") || !snapshot.path("tags").isObject()) {
                throw new IllegalArgumentException("Invalid bucket configuration snapshot for " + bucketName);
            }
            JsonNode notificationNode = snapshot.get("notificationConfiguration");
            notifications = notificationNode.isNull() ? null
                    : objectMapper.treeToValue(notificationNode, NotificationConfiguration.class);
            website = snapshot.hasNonNull("websiteConfiguration")
                    ? objectMapper.treeToValue(snapshot.get("websiteConfiguration"), WebsiteConfiguration.class) : null;
            tags = objectMapper.convertValue(snapshot.get("tags"), new TypeReference<Map<String, String>>() {});
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read bucket configuration snapshot for " + bucketName, e);
        }
        String versioning = snapshotText(snapshot, "versioningStatus");
        String cors = snapshotText(snapshot, "corsConfiguration");
        String publicAccessBlock = snapshotText(snapshot, "publicAccessBlockConfiguration");
        String encryption = snapshotText(snapshot, "encryptionConfiguration");
        String lifecycle = snapshotText(snapshot, "lifecycleConfiguration");
        String transitionSize = snapshotText(snapshot, "transitionDefaultMinimumObjectSize");
        String ownership = snapshotText(snapshot, "ownershipControlsConfiguration");
        if (!snapshot.path("publicAccessBlockDeleted").isBoolean()) {
            throw new IllegalArgumentException("Missing bucket public access block snapshot state");
        }
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        updateBucket(bucketName, bucket, () -> {
            bucket.setVersioningStatus(versioning);
            bucket.setCorsConfiguration(cors);
            bucket.setPublicAccessBlockConfiguration(publicAccessBlock);
            bucket.setPublicAccessBlockDeleted(JsonNodes.asBoolean(snapshot.path("publicAccessBlockDeleted"), false));
            bucket.setEncryptionConfiguration(encryption);
            bucket.setLifecycleConfiguration(lifecycle);
            bucket.setTransitionDefaultMinimumObjectSize(transitionSize);
            bucket.setOwnershipControlsConfiguration(ownership);
            if (snapshot.has("loggingConfiguration")) {
                bucket.setLoggingConfiguration(snapshotText(snapshot, "loggingConfiguration"));
            }
            if (snapshot.has("websiteConfiguration")) {
                bucket.setWebsiteConfiguration(website);
            }
            bucket.setTags(tags);
            bucket.setNotificationConfiguration(notifications);
            restoreObjectLock(snapshot, bucket);
        });
    }

    /**
     * Restores the Object Lock state the snapshot carries. A snapshot saved before the field existed
     * leaves the bucket's state as it is, and a retention is read back only when the snapshot carries
     * a full one.
     */
    private void restoreObjectLock(JsonNode snapshot, Bucket bucket) {
        JsonNode enabled = snapshot.get("objectLockEnabled");
        if (enabled == null || !enabled.isBoolean()) {
            return;
        }
        bucket.setObjectLockEnabled(JsonNodes.asBoolean(enabled, false));
        JsonNode retention = snapshot.get("objectLockDefaultRetention");
        if (retention != null && !retention.isNull()) {
            String mode = JsonNodes.asText(retention.path("mode"), null);
            String unit = JsonNodes.asText(retention.path("unit"), null);
            int value = JsonNodes.asInt(retention.path("value"), 0);
            if (mode != null && unit != null && value > 0) {
                bucket.setDefaultRetention(new ObjectLockRetention(mode, unit, value));
            }
        } else {
            bucket.setDefaultRetention(null);
        }
    }

    private static String snapshotText(JsonNode snapshot, String field) {
        JsonNode value = snapshot.get(field);
        if (value == null) {
            throw new IllegalArgumentException("Missing bucket configuration snapshot field: " + field);
        }
        return value.isNull() ? null : JsonNodes.asText(value);
    }

    public record ListVersionsResult(List<S3Object> versions, List<String> commonPrefixes, boolean isTruncated,
                                     String nextKeyMarker, String nextVersionIdMarker) {}

    private record ListedVersionIdentity(String key, String versionId) { }

    public ListVersionsResult listObjectVersions(String bucketName, String prefix, int maxKeys, String keyMarker) {
        return listObjectVersions(bucketName, prefix, null, maxKeys, keyMarker, null);
    }

    /**
     * Lists every version and delete marker under {@code prefix}, optionally grouped by {@code delimiter}.
     *
     * <p>{@code maxKeys} bounds the number of entries in the response, where each {@code Version}, each
     * {@code DeleteMarker} and each {@code CommonPrefixes} group counts as one entry, exactly as AWS counts
     * them. A page may therefore end part-way through the versions of a single key, which is why a truncated
     * response carries both {@code NextKeyMarker} and {@code NextVersionIdMarker}: the pair identifies the
     * last entry returned, and the next request resumes at the entry immediately after it.
     *
     * @param versionIdMarker version id of the last entry of the previous page; only meaningful together with
     *                        {@code keyMarker}; a deleted version still resumes where it stood, and one
     *                        Floci has no position for lists every version of the key still stored
     */
    public ListVersionsResult listObjectVersions(String bucketName, String prefix, String delimiter, int maxKeys,
                                                 String keyMarker, String versionIdMarker) {
        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        if (objectStore instanceof AccountAwareStorageBackend<?> aware
                && !ownedBucket.account().equals(aware.accountId())) {
            return RequestScopes.callAs(ownedBucket.account(),
                    () -> listObjectVersionsInScope(bucketName, prefix, delimiter, maxKeys, keyMarker,
                            versionIdMarker));
        }
        return listObjectVersionsInScope(bucketName, prefix, delimiter, maxKeys, keyMarker, versionIdMarker);
    }

    private ListVersionsResult listObjectVersionsInScope(String bucketName, String prefix, String delimiter,
                                                         int maxKeys, String keyMarker, String versionIdMarker) {

        String keyPrefix = bucketName + "/";
        String fullPrefix = prefix != null ? keyPrefix + prefix : keyPrefix;

        // The version history: every version under the version namespace, and archived null versions. A store key
        // there starts with the namespace and the object's key, so the prefix narrows the scan and the object's own
        // key settles it, since a prefix running into the separator would also match a shorter key's versions.
        String historyPrefix = versionPrefix(bucketName);
        String nullPrefix = nullVersionPrefix(bucketName);
        List<S3Object> versions = new ArrayList<>();
        objectStore.scan(key -> key.startsWith(historyPrefix + (prefix != null ? prefix : "")))
                .stream()
                .filter(object -> prefix == null || object.getKey().startsWith(prefix))
                .forEach(versions::add);
        objectStore.scan(key -> key.startsWith(nullPrefix))
                .stream()
                .filter(object -> prefix == null || object.getKey().startsWith(prefix))
                .forEach(versions::add);

        // Also include non-versioned objects (stored only at their object key, versionId == null).
        // These are objects uploaded when versioning was disabled or before versioning was enabled.
        // Versioned latest-pointer entries (also stored at the plain key) are excluded because
        // they have a non-null versionId; their history entry is already captured above.
        objectStore.scan(key -> key.startsWith(fullPrefix) && !key.startsWith(historyPrefix)
                        && !key.startsWith(nullPrefix))
                .stream()
                .filter(obj -> obj.getVersionId() == null)
                // A promoted null version is indexed under both the plain latest key and its
                // reserved history key. That history entry already appears in the scan above, so
                // adding the plain alias would list it twice.
                .filter(obj -> objectStore.get(versionedKey(bucketName, obj.getKey(), "null"))
                        .filter(history -> obj.getKey().equals(history.getKey()))
                        .filter(history -> history.getVersionId() == null)
                        .isEmpty())
                .forEach(versions::add);

        Map<ListedVersionIdentity, S3Object> distinctVersions = new LinkedHashMap<>();
        for (S3Object version : versions) {
            distinctVersions.putIfAbsent(
                    new ListedVersionIdentity(version.getKey(), storedVersionId(version)), version);
        }
        versions = new ArrayList<>(distinctVersions.values());

        List<String> commonPrefixes = List.of();
        if (delimiter != null && !delimiter.isEmpty()) {
            DelimiterGroups<S3Object> groups = groupByDelimiter(versions, prefix, delimiter, S3Object::getKey);
            versions = groups.direct();
            commonPrefixes = groups.commonPrefixes();
        }

        // Sort by key, then newest first
        versions.sort((a, b) -> {
            int keyCompare = a.getKey().compareTo(b.getKey());
            if (keyCompare != 0) return keyCompare;
            return WRITE_ORDER.compare(b, a);
        });

        // Apply the marker filter. Without a version-id-marker the marker is an exclusive lower bound on the
        // key; with one, the previous page stopped inside keyMarker, so the versions of that key that follow
        // the named version are still owed to the caller.
        if (keyMarker != null && !keyMarker.isEmpty()) {
            final String km = keyMarker;
            commonPrefixes = commonPrefixes.stream()
                    .filter(cp -> cp.compareTo(km) > 0)
                    .collect(java.util.stream.Collectors.toCollection(ArrayList::new));

            if (versionIdMarker != null && !versionIdMarker.isEmpty()) {
                List<S3Object> markerKeyVersions = new ArrayList<>();
                List<S3Object> laterKeys = new ArrayList<>();
                for (S3Object v : versions) {
                    int keyCompare = v.getKey().compareTo(km);
                    if (keyCompare == 0) {
                        markerKeyVersions.add(v);
                    } else if (keyCompare > 0) {
                        laterKeys.add(v);
                    }
                }
                // A client that deletes each page before requesting the next one names a version that is gone.
                // Its recorded position still says where to resume; without one (after a restart, or once
                // evicted) every version of keyMarker still stored is listed.
                S3Object marker = markerKeyVersions.stream()
                        .filter(v -> versionIdMarker.equals(reportedVersionId(v)))
                        .findFirst()
                        .orElseGet(() -> removedVersionPositions.get(versionedKey(bucketName, km, versionIdMarker)));
                List<S3Object> remaining = new ArrayList<>(marker == null ? markerKeyVersions
                        : markerKeyVersions.stream().filter(v -> WRITE_ORDER.compare(v, marker) < 0).toList());
                remaining.addAll(laterKeys);
                versions = remaining;
            } else {
                versions = versions.stream()
                        .filter(v -> v.getKey().compareTo(km) > 0)
                        .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
            }
        }

        boolean isTruncated = false;
        String nextKeyMarker = null;
        String nextVersionIdMarker = null;
        if (maxKeys >= 0) {
            List<S3Object> pageVersions = new ArrayList<>();
            List<String> pagePrefixes = new ArrayList<>();
            int vIdx = 0;
            int cpIdx = 0;

            // Merge versions and common prefixes in key order, one response entry at a time, so that
            // maxKeys bounds Version/DeleteMarker entries as well as CommonPrefixes groups.
            while (pageVersions.size() + pagePrefixes.size() < maxKeys
                    && (vIdx < versions.size() || cpIdx < commonPrefixes.size())) {
                String vKey = vIdx < versions.size() ? versions.get(vIdx).getKey() : null;
                String cpKey = cpIdx < commonPrefixes.size() ? commonPrefixes.get(cpIdx) : null;

                if (vKey != null && (cpKey == null || vKey.compareTo(cpKey) <= 0)) {
                    S3Object version = versions.get(vIdx++);
                    pageVersions.add(version);
                    nextKeyMarker = version.getKey();
                    nextVersionIdMarker = reportedVersionId(version);
                } else {
                    String commonPrefix = commonPrefixes.get(cpIdx++);
                    pagePrefixes.add(commonPrefix);
                    nextKeyMarker = commonPrefix;
                    nextVersionIdMarker = null;
                }
            }

            isTruncated = maxKeys > 0 && (vIdx < versions.size() || cpIdx < commonPrefixes.size());
            if (!isTruncated) {
                nextKeyMarker = null;
                nextVersionIdMarker = null;
            }
            versions = pageVersions;
            commonPrefixes = pagePrefixes;
        }
        return new ListVersionsResult(versions, commonPrefixes, isTruncated, nextKeyMarker, nextVersionIdMarker);
    }

    /**
     * Version id as it appears in a {@code ListObjectVersions} response: objects stored while versioning was
     * off have no version id, and AWS reports those as the literal string {@code "null"}. Markers echoed back
     * by a client therefore have to be compared against that same rendering.
     */
    private static String reportedVersionId(S3Object object) {
        return object.getVersionId() != null ? object.getVersionId() : "null";
    }

    // --- Head Bucket / Bucket Location ---

    public void headBucket(String bucketName) {
        ensureBucketExists(bucketName);
    }

    public String getBucketRegion(String bucketName) {
        ensureBucketExists(bucketName);
        return resolveBucket(bucketName).map(Bucket::getRegion).orElse(null);
    }

    /**
     * The LocationConstraint GetBucketLocation reports: the legacy EU constraint when the bucket was
     * created with it, otherwise the bucket's Region (null for us-east-1).
     */
    public String getBucketLocation(String bucketName) {
        ensureBucketExists(bucketName);
        return resolveBucket(bucketName)
                .map(bucket -> bucket.getLocationConstraint() != null
                        ? bucket.getLocationConstraint()
                        : bucket.getRegion())
                .orElse(null);
    }

    /**
     * The Region the bucket lives in, empty when no bucket of that name resolves. A bucket stored before buckets
     * recorded their Region is in the default one, as {@code ListBuckets} reports it.
     */
    public Optional<String> findBucketRegion(String bucketName) {
        Optional<Bucket> bucket = resolveBucket(bucketName);
        if (bucket.isEmpty()) {
            return Optional.empty();
        }
        String region = bucket.get().getRegion();
        if (region != null && !region.isBlank()) {
            return Optional.of(region);
        }
        return regionResolver == null ? Optional.empty() : Optional.of(regionResolver.getDefaultRegion());
    }

    /**
     * The Region of {@code bucketName} owned by {@code accountId}, empty when that account has no
     * such bucket. Used by S3 Control operations that name an explicit {@code BucketAccountId}
     * even when {@code global-bucket-namespace} is disabled.
     */
    public Optional<String> findBucketRegionForAccount(String accountId, String bucketName) {
        String account = namedAccount(accountId);
        AccountAwareStorageBackend<Bucket> aware = accountAwareBucketStore();
        Optional<Bucket> bucket = aware != null
                ? aware.getForAccount(account, bucketName)
                : resolveBucketEntry(bucketName)
                        .filter(entry -> account.equals(entry.account()))
                        .map(AccountAwareStorageBackend.OwnedEntry::value);
        if (bucket.isEmpty()) {
            return Optional.empty();
        }
        String region = bucket.get().getRegion();
        if (region != null && !region.isBlank()) {
            return Optional.of(region);
        }
        return regionResolver == null ? Optional.empty() : Optional.of(regionResolver.getDefaultRegion());
    }

    /**
     * Refuses a request whose bucket another account owns than the one it expects, and one whose expected owner is
     * no AWS account ID, an empty value included, with {@code 400 InvalidBucketOwnerAWSAccountID}. No expected
     * owner (null), or a bucket that does not exist, is left to the request itself, which answers
     * {@code NoSuchBucket} for the second. {@code key} is null for a request on the bucket.
     */
    public void requireExpectedBucketOwner(String bucketName, String key, String expectedOwner) {
        if (expectedOwner == null) {
            return;
        }
        if (!AccountResolver.isAccountId(expectedOwner)) {
            throw new AwsException("InvalidBucketOwnerAWSAccountID",
                    "The value of the expected bucket owner parameter must be an AWS Account ID... ["
                            + expectedOwner + "]", 400);
        }
        Optional<AccountAwareStorageBackend.OwnedEntry<Bucket>> bucket = resolveBucketEntry(bucketName);
        if (bucket.isPresent() && !expectedOwner.equals(bucket.get().account())) {
            throw accessDeniedException(bucketName, key);
        }
    }

    // --- Batch Delete ---

    public record DeleteResult(String key, String versionId, boolean deleteMarker, String deleteMarkerVersionId) {
    }

    public record DeleteError(String key, String versionId, String code, String message) {
    }

    public record DeleteObjectsResult(List<DeleteResult> deleted, List<DeleteError> errors) {
    }

    public DeleteObjectsResult deleteObjects(String bucketName, List<DeleteObjectsEntry> entries) {
        return deleteObjects(bucketName, entries, false);
    }

    public DeleteObjectsResult deleteObjects(String bucketName, List<DeleteObjectsEntry> entries,
                                             boolean bypassGovernance) {
        return deleteObjects(bucketName, entries, entry -> bypassGovernance);
    }

    /** Deletes each entry, bypassing governance retention only for the entries {@code bypassGovernance} names. */
    public DeleteObjectsResult deleteObjects(String bucketName, List<DeleteObjectsEntry> entries,
                                             Predicate<DeleteObjectsEntry> bypassGovernance) {
        ensureBucketExists(bucketName);
        List<DeleteResult> deleted = new ArrayList<>();
        List<DeleteError> errors = new ArrayList<>();
        for (DeleteObjectsEntry entry : entries) {
            try {
                S3Object result = deleteObject(bucketName, entry.key(), entry.versionId(),
                        bypassGovernance.test(entry), entry.eTag());
                if (result != null && result.isDeleteMarker()) {
                    deleted.add(new DeleteResult(entry.key(), entry.versionId(), true, storedVersionId(result)));
                } else {
                    deleted.add(new DeleteResult(entry.key(), entry.versionId(), false, null));
                }
            } catch (AwsException e) {
                errors.add(new DeleteError(entry.key(), entry.versionId(), e.getErrorCode(), e.getMessage()));
            } catch (Exception e) {
                errors.add(new DeleteError(entry.key(), entry.versionId(), "InternalError", e.getMessage()));
            }
        }
        return new DeleteObjectsResult(deleted, errors);
    }

    // --- Object Tagging ---

    /** The tags of one object version, and that version's id: null for an object stored without one. */
    public record ObjectTaggingResult(String versionId, Map<String, String> tags) {
    }

    public void putObjectTagging(String bucketName, String key, Map<String, String> tags) {
        putObjectTagging(bucketName, key, null, tags);
    }

    /**
     * Replaces the tags of the version {@code versionId} names, or of the current version when it is
     * null, and returns that version's id.
     */
    public String putObjectTagging(String bucketName, String key, String versionId, Map<String, String> tags) {
        return updateObjectTagging(bucketName, key, versionId, "PUT", tags != null ? tags : new HashMap<>());
    }

    public Map<String, String> getObjectTagging(String bucketName, String key) {
        return getObjectTagging(bucketName, key, null);
    }

    /**
     * Tags of one version, or of the current version when {@code versionId} is null; "null" names the
     * null version only. The IAM condition context reads {@code s3:ExistingObjectTag} here, so these
     * must be the tags of the version a request reaches. GetObjectTagging reads
     * {@link #getObjectTaggingResult}.
     */
    public Map<String, String> getObjectTagging(String bucketName, String key, String versionId) {
        S3Object obj = getStoredObject(bucketName, key, versionId);
        return obj.getTags() != null ? obj.getTags() : Map.of();
    }

    /**
     * The tags of the version {@code versionId} names, or of the current version when it is null,
     * with that version's id. "null" names the null version only, and a delete marker is refused.
     */
    public ObjectTaggingResult getObjectTaggingResult(String bucketName, String key, String versionId) {
        S3Object obj = getTaggingTargetEntry(bucketName, key, versionId, "GET").value();
        return new ObjectTaggingResult(obj.getVersionId(), obj.getTags() != null ? obj.getTags() : Map.of());
    }

    public void deleteObjectTagging(String bucketName, String key) {
        deleteObjectTagging(bucketName, key, null);
    }

    /**
     * Removes the tags of the version {@code versionId} names, or of the current version when it is
     * null, and returns that version's id.
     */
    public String deleteObjectTagging(String bucketName, String key, String versionId) {
        return updateObjectTagging(bucketName, key, versionId, "DELETE", new HashMap<>());
    }

    /**
     * Gives the version a tagging request names the tags {@code tags}. It runs under the bucket
     * monitor that writes, deletes and the lifecycle sweep hold, so the version is resolved and
     * rewritten in one step: a version deleted between the lookup and the write is not written back,
     * and the sweep never sees the tags it matched a rule against change before it acts.
     */
    private String updateObjectTagging(String bucketName, String key, String versionId, String method,
                                       Map<String, String> tags) {
        Bucket bucket = resolveBucket(bucketName)
                .orElseThrow(() -> noSuchBucket());
        S3Object obj;
        String sequencer;
        synchronized (bucket) {
            AccountAwareStorageBackend.OwnedEntry<S3Object> ownedObject =
                    getTaggingTargetEntry(bucketName, key, versionId, method);
            obj = ownedObject.value();
            obj.setTags(tags);
            putObjectMetadataForAccount(ownedObject.account(), bucketName, key, obj);
            LOG.debugv("{0} tags of object: {1}/{2} version {3}", method, bucketName, key, obj.getVersionId());
            sequencer = nextEventSequencer();
        }
        // Fired outside the bucket monitor, like the annotation events.
        String eventName = "PUT".equals(method) ? "ObjectTagging:Put" : "ObjectTagging:Delete";
        fireNotifications(bucketName, key, eventName, obj, sequencer);
        return obj.getVersionId();
    }

    /**
     * The version a tagging request acts on: the one {@code versionId} names, or the current version
     * when it is null, with "null" naming the null version only (see {@link #isNamedVersion}). A
     * delete marker, named or current, has no tags:
     * S3 refuses the request with MethodNotAllowed, naming the method and the marker.
     */
    private AccountAwareStorageBackend.OwnedEntry<S3Object> getTaggingTargetEntry(
            String bucketName, String key, String versionId, String method) {
        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        // GetObjectTagging names the key with its bucket.
        String namedKey = "GET".equals(method) ? bucketName + "/" + key : key;
        S3Object object = findStoredVersionForAccount(ownedBucket.account(), bucketName, key, versionId)
                .map(StoredVersion::object)
                .orElseThrow(() -> versionId != null ? noSuchVersion(namedKey, versionId) : noSuchKey(namedKey));
        if (object.isDeleteMarker()) {
            throw new AwsException("MethodNotAllowed",
                    "The specified method is not allowed against this resource.", 405,
                    Map.of("Method", method, "ResourceType", "DeleteMarker"));
        }
        return new AccountAwareStorageBackend.OwnedEntry<>(ownedBucket.account(), object);
    }

    // --- Object Annotations ---

    public static final int MAX_ANNOTATIONS_PER_VERSION = 1_000;
    public static final int MAX_ANNOTATION_RESULTS = 1_000;
    private static final int MAX_ANNOTATION_NAME_BYTES = 512;
    private static final int MAX_ANNOTATION_PAYLOAD_BYTES = 1_048_576;
    // '@' can never occur in a valid annotation name, so this separator cannot be produced by a
    // name itself. Object keys CAN contain '@' and '#', which is why annotationParentKey
    // URL-encodes the key before appending the separators.
    private static final String ANNOTATION_SEPARATOR = "@ann@";
    private static final String ANNOTATION_DATA_SUFFIX = ".s3ann";
    private static final String ANNOTATION_STORAGE_ROOT = ".annotations";

    /** maxAnnotationResults carries the effective limit (default applied) so callers echo the value the service enforced. */
    public record ListObjectAnnotationsResult(List<ObjectAnnotation> annotations, boolean isTruncated,
                                              String nextContinuationToken, int maxAnnotationResults) {}

    public ObjectAnnotation putObjectAnnotation(String bucketName, String key, String annotationName,
                                                String versionId, byte[] payload, String ifMatch,
                                                ChecksumAlgorithm checksumAlgorithm) {
        Bucket bucket = resolveBucket(bucketName).orElseThrow(S3Service::noSuchBucket);
        S3Object[] notificationTarget = {null};
        ObjectAnnotation annotation;
        String sequencer;
        synchronized (bucket) {
            requireNotDeleted(bucket, bucketName);
            S3Object parent = resolveParentObject(bucketName, key, versionId);
            versionId = normalizeNullVersionId(versionId);
            // Symmetric with deleteObjectAnnotation: an annotation put must not add or replace
            // an annotation on a retention-protected version, or the delete path's protection
            // is circumvented by a re-put.
            checkLockProtection(parent, false);
            if (parent.getSseCustomerAlgorithm() != null) {
                // AWS rejects annotations on SSE-C encrypted objects.
                throw new AwsException("InvalidRequest",
                        "Server-side encryption with customer-provided keys is not supported for annotations.", 400);
            }
            if (ifMatch != null && !eTagMatches(ifMatch, parent.getETag())) {
                throw new S3PreconditionFailedException("If-Match");
            }
            validateAnnotationName(annotationName);
            validateAnnotationPayload(payload);

            String parentKey = parentStoreKey(bucketName, key, versionId, parent);
            String storeKey = annotationStoreKey(parentKey, annotationName);
            ChecksumAlgorithm algorithm = checksumAlgorithm != null ? checksumAlgorithm : ChecksumAlgorithm.CRC64NVME;
            annotation = new ObjectAnnotation(bucketName, key, parent.getVersionId(),
                    annotationName, payload.length, S3Object.computeETag(payload), Instant.now(),
                    algorithm.name(), algorithm.compute(payload));
            annotation.setServerSideEncryption(parent.getServerSideEncryption());

            ObjectAnnotation toStore = annotation;
            runInRoutedAccount(bucketName, () -> {
                // Account-scoped, like every annotation write: in globalBucketNamespace mode a
                // cross-account probe would let the caller bypass the per-version limit by reading
                // another account's entry, while the put itself lands in the caller's partition.
                boolean isUpdate = annotationStore.get(storeKey).isPresent();
                // Check-then-act against concurrent annotation puts is safe: this method holds the
                // bucket monitor, the same one storeObject's overwrite cleanup holds.
                if (!isUpdate && countAnnotations(parentKey) >= MAX_ANNOTATIONS_PER_VERSION) {
                    throw new AwsException("AnnotationLimitExceeded",
                            "The maximum number of annotations for this object version has been reached.", 400);
                }
                // Write the payload before publishing metadata, mirroring storeObjectInternal's
                // write-before-publish ordering.
                writeAnnotationPayload(toStore, payload);
                annotationStore.put(storeKey, toStore);
            });
            LOG.debugv("Put annotation {0} on object: {1}/{2}", annotationName, bucketName, key);
            notificationTarget[0] = parent;
            sequencer = nextEventSequencer();
        }
        // Fired outside the bucket monitor (the storeObject callers' pattern): a slow SQS/SNS/
        // Lambda delivery must not block every other write and annotation op on the bucket.
        fireNotifications(bucketName, key, "ObjectAnnotation:Put", notificationTarget[0], sequencer);
        return annotation;
    }

    public ObjectAnnotation getObjectAnnotation(String bucketName, String key, String annotationName,
                                                String versionId) {
        Bucket bucket = resolveBucket(bucketName).orElseThrow(S3Service::noSuchBucket);
        synchronized (bucket) {
            S3Object parent = resolveParentObject(bucketName, key, versionId);
            versionId = normalizeNullVersionId(versionId);
            validateAnnotationName(annotationName);
            String storeKey = annotationStoreKey(parentStoreKey(bucketName, key, versionId, parent), annotationName);
            return callInRoutedAccount(bucketName, () -> annotationStore.get(storeKey))
                    .orElseThrow(() -> new AwsException("NoSuchAnnotation",
                            "The specified annotation does not exist.", 404));
        }
    }

    public byte[] readObjectAnnotationPayload(ObjectAnnotation annotation) {
        byte[] payload = callInRoutedAccount(annotation.getBucketName(), () -> readAnnotationPayload(annotation));
        if (payload == null) {
            throw new AwsException("NoSuchAnnotation",
                    "The specified annotation does not exist.", 404);
        }
        return payload;
    }

    public ListObjectAnnotationsResult listObjectAnnotations(String bucketName, String key,
                                                             String annotationPrefix,
                                                             Integer maxAnnotationResults,
                                                             String continuationToken, String versionId) {
        Bucket bucket = resolveBucket(bucketName).orElseThrow(S3Service::noSuchBucket);
        synchronized (bucket) {
            S3Object parent = resolveParentObject(bucketName, key, versionId);
            versionId = normalizeNullVersionId(versionId);
            int limit = maxAnnotationResults != null ? maxAnnotationResults : MAX_ANNOTATION_RESULTS;
            if (limit < 1 || limit > MAX_ANNOTATION_RESULTS) {
                throw new AwsException("InvalidArgument",
                        "max-annotation-results must be between 1 and 1000.", 400);
            }
            validateAnnotationPrefix(annotationPrefix);
            String startAfter = decodeAnnotationContinuationToken(continuationToken);

            String parentKey = parentStoreKey(bucketName, key, versionId, parent);
            List<ObjectAnnotation> matches = callInRoutedAccount(bucketName,
                    () -> annotationStore.scan(k -> k.startsWith(parentKey + ANNOTATION_SEPARATOR)))
                    .stream()
                    .filter(a -> annotationPrefix == null || a.getAnnotationName().startsWith(annotationPrefix))
                    .sorted(Comparator.comparing(ObjectAnnotation::getAnnotationName))
                    .toList();
            if (startAfter != null) {
                matches = matches.stream()
                        .filter(a -> a.getAnnotationName().compareTo(startAfter) > 0)
                        .toList();
            }
            boolean truncated = matches.size() > limit;
            List<ObjectAnnotation> page = truncated ? new ArrayList<>(matches.subList(0, limit)) : matches;
            String nextToken = truncated ? encodeAnnotationContinuationToken(page.get(page.size() - 1).getAnnotationName()) : null;
            return new ListObjectAnnotationsResult(page, truncated, nextToken, limit);
        }
    }

    /**
     * Whether the version {@code versionId} names, or the current version when it is null, carries any annotation,
     * which a copy under the {@code COPY} annotation directive carries over to the object it creates
     * ({@link #snapshotAnnotations}). A missing object, version or delete marker is refused as a read of it is.
     */
    public boolean hasObjectAnnotations(String bucketName, String key, String versionId) {
        S3Object object = getStoredObject(bucketName, key, versionId);
        String parentKey = annotationParentKey(object.getBucketName(), object.getKey(), object.getVersionId());
        return callInRoutedAccount(bucketName,
                () -> !annotationStore.scan(k -> k.startsWith(parentKey + ANNOTATION_SEPARATOR)).isEmpty());
    }

    /** Returns the parent object's versionId (null in non-versioned buckets) for the response header. */
    public String deleteObjectAnnotation(String bucketName, String key, String annotationName,
                                         String versionId, String ifMatch, boolean bypassGovernance) {
        Bucket bucket = resolveBucket(bucketName).orElseThrow(S3Service::noSuchBucket);
        S3Object[] notificationTarget = {null};
        String parentVersionId;
        String sequencer;
        synchronized (bucket) {
            S3Object parent = resolveParentObject(bucketName, key, versionId);
            versionId = normalizeNullVersionId(versionId);
            // Deleting an annotation on a locked version follows DeleteObject's rules: governance
            // retention needs x-amz-bypass-governance-retention, compliance and legal hold always block.
            checkLockProtection(parent, bypassGovernance);
            if (ifMatch != null && !eTagMatches(ifMatch, parent.getETag())) {
                throw new S3PreconditionFailedException("If-Match");
            }
            validateAnnotationName(annotationName);
            String parentKey = parentStoreKey(bucketName, key, versionId, parent);
            String storeKey = annotationStoreKey(parentKey, annotationName);
            boolean deleted = callInRoutedAccount(bucketName, () -> {
                // Account-scoped existence check, like the objectStore delete path: a cross-account
                // probe would report another account's annotation, which this delete must not remove.
                ObjectAnnotation existing = annotationStore.get(storeKey).orElse(null);
                if (existing == null) {
                    return false;
                }
                annotationStore.delete(storeKey);
                deleteAnnotationPayload(existing);
                return true;
            });
            if (!deleted) {
                // Deleting a nonexistent annotation is not an error (idempotent), but the parent
                // object still had to exist and pass its precondition check above.
                return parent.getVersionId();
            }
            LOG.debugv("Deleted annotation {0} from object: {1}/{2}", annotationName, bucketName, key);
            parentVersionId = parent.getVersionId();
            notificationTarget[0] = parent;
            sequencer = nextEventSequencer();
        }
        // Fired outside the bucket monitor, as in putObjectAnnotation.
        fireNotifications(bucketName, key, "ObjectAnnotation:Delete", notificationTarget[0], sequencer);
        return parentVersionId;
    }

    /**
     * ListObjectVersions reports the null version with the literal VersionId {@code "null"}, and a
     * version-echoing client sends it back. Once {@link #resolveParentObject} has found that version,
     * its annotations are those of the entry at the plain object key.
     */
    private static String normalizeNullVersionId(String versionId) {
        return "null".equals(versionId) ? null : versionId;
    }

    /** Removes every annotation attached to one object version (metadata + payload). */
    private void deleteAllAnnotationsFor(String bucketName, String key, String versionId) {
        runInRoutedAccount(bucketName, () -> {
            if (annotationStore.isEmpty()) {
                return;
            }
            String parentKey = annotationParentKey(bucketName, key, versionId);
            for (ObjectAnnotation annotation
                    : annotationStore.scan(k -> k.startsWith(parentKey + ANNOTATION_SEPARATOR))) {
                annotationStore.delete(annotationStoreKey(parentKey, annotation.getAnnotationName()));
                deleteAnnotationPayload(annotation);
            }
        });
    }

    /** Removes every annotation in a bucket (metadata + payload); used by DeleteBucket. */
    private void deleteAllAnnotationsForBucket(String bucketName) {
        runInRoutedAccount(bucketName, () -> {
            for (ObjectAnnotation annotation : annotationStore.scan(k -> k.startsWith(bucketName + "/"))) {
                String parentKey = parentKeyOf(annotation);
                annotationStore.delete(annotationStoreKey(parentKey, annotation.getAnnotationName()));
                deleteAnnotationPayload(annotation);
            }
        });
    }

    private <T> T callInRoutedAccount(String bucketName, Supplier<T> action) {
        String routedAccount = routedBucketAccountId(bucketName);
        if (routedAccount != null) {
            return RequestScopes.callAs(routedAccount, action);
        }
        return action.get();
    }

    private void runInRoutedAccount(String bucketName, Runnable action) {
        callInRoutedAccount(bucketName, () -> {
            action.run();
            return null;
        });
    }

    private int countAnnotations(String parentKey) {
        return (int) annotationStore.scan(k -> k.startsWith(parentKey + ANNOTATION_SEPARATOR)).size();
    }

    private String annotationStoreKey(String parentKey, String annotationName) {
        return parentKey + ANNOTATION_SEPARATOR + annotationName;
    }

    /**
     * Resolves the annotation-store key of the object version an annotation request targets.
     * An absent versionId means the current latest object: the latest entry's own versionId when
     * the bucket is versioned, otherwise the plain object key. The delete-marker check lives in
     * {@link #resolveParentObject}.
     */
    private String parentStoreKey(String bucketName, String key, String versionId, S3Object parent) {
        if (versionId != null) {
            return annotationParentKey(bucketName, key, versionId);
        }
        return parent.getVersionId() != null
                ? annotationParentKey(bucketName, key, parent.getVersionId())
                : annotationParentKey(bucketName, key, null);
    }

    /**
     * Builds the annotation identity for one object version. Unlike the objectStore key scheme,
     * this must be injective: {@code '@'} and {@code "#v#"} mark the separators, and an S3 object
     * key may contain any character, so the key is URL-encoded first. Encoded keys never contain
     * '@', '#' or bare '%', so no other object's identity can forge these separators or extend
     * another object's scan prefix.
     */
    private String annotationParentKey(String bucketName, String key, String versionId) {
        return bucketName + "/" + annotationIdentity(key, versionId);
    }

    private String annotationIdentity(String key, String versionId) {
        String encodedKey = URLEncoder.encode(key, StandardCharsets.UTF_8);
        return versionId != null ? encodedKey + "#v#" + versionId : encodedKey;
    }

    /**
     * Resolves the object a subresource request targets, "null" naming the null version only (see
     * {@link #isNamedVersion}); a delete-marker latest reads as absent.
     */
    private S3Object resolveParentObject(String bucketName, String key, String versionId) {
        S3Object object = findStoredVersion(bucketName, key, versionId)
                .map(StoredVersion::object)
                .orElseThrow(() -> versionId != null ? noSuchVersion(key, versionId) : noSuchKey(key));
        if (object.isDeleteMarker()) {
            throw noSuchKey(key);
        }
        return object;
    }

    private void validateAnnotationName(String annotationName) {
        if (annotationName == null || annotationName.isBlank()) {
            throw new AwsException("InvalidAnnotationName",
                    "The annotation name must not be empty or consist only of whitespace.", 400);
        }
        if (annotationName.getBytes(StandardCharsets.UTF_8).length > MAX_ANNOTATION_NAME_BYTES) {
            throw new AwsException("AnnotationNameTooLong",
                    "The annotation name exceeds the maximum length of 512 bytes.", 400);
        }
        for (int i = 0; i < annotationName.length(); ) {
            int codePoint = annotationName.codePointAt(i);
            if (!isAllowedAnnotationNameCodePoint(codePoint)) {
                throw new AwsException("InvalidAnnotationName",
                        "The annotation name contains invalid characters.", 400);
            }
            i += Character.charCount(codePoint);
        }
        String lowercased = annotationName.toLowerCase(Locale.ROOT);
        if (lowercased.startsWith("aws") || lowercased.startsWith("s3")) {
            throw new AwsException("InvalidAnnotationName",
                    "Annotation names must not start with 'aws' or 's3'.", 400);
        }
    }

    private static boolean isAllowedAnnotationNameCodePoint(int codePoint) {
        return Character.isLetter(codePoint) || Character.isDigit(codePoint)
                || codePoint == '_' || codePoint == '.' || codePoint == '-';
    }

    private void validateAnnotationPrefix(String annotationPrefix) {
        if (annotationPrefix == null || annotationPrefix.isEmpty()) {
            return;
        }
        for (int i = 0; i < annotationPrefix.length(); ) {
            int codePoint = annotationPrefix.codePointAt(i);
            if (!isAllowedAnnotationNameCodePoint(codePoint)) {
                throw new AwsException("InvalidPrefix",
                        "The annotation prefix you have provided is invalid.", 400);
            }
            i += Character.charCount(codePoint);
        }
    }

    private void validateAnnotationPayload(byte[] payload) {
        if (payload == null || payload.length < 1) {
            throw new AwsException("InvalidRequest",
                    "The annotation payload must be between 1 byte and 1 MiB in size.", 400);
        }
        if (payload.length > MAX_ANNOTATION_PAYLOAD_BYTES) {
            throw new AwsException("InvalidRequest",
                    "The annotation payload exceeds the maximum size of 1 MiB.", 400);
        }
        if (!ObjectAnnotation.isValidUtf8(payload)) {
            throw new AwsException("UnsupportedMediaType",
                    "The annotation payload is not valid UTF-8 encoded text.", 415);
        }
    }

    private String encodeAnnotationContinuationToken(String lastAnnotationName) {
        return Base64Url.encode(lastAnnotationName);
    }

    private String decodeAnnotationContinuationToken(String token) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        try {
            return Base64Url.decode(token);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidArgument", "The continuation token you provided is invalid.", 400);
        }
    }

    // Annotation payload bytes live outside the annotation store, the same way object bodies
    // live outside s3-objects.json: in memoryAnnotationStore in memory mode, .s3ann files on disk.

    private String physicalAnnotationKey(String parentKey, String annotationName) {
        return ownerId() + "/" + annotationStoreKey(parentKey, annotationName);
    }

    private Path resolveAnnotationPath(String bucketName, String key, String versionId, String annotationName) {
        Path bucketDir = bucketDirectory(dataRoot.resolve(ACCOUNT_STORAGE_ROOT).resolve(ownerId())
                .resolve(ANNOTATION_STORAGE_ROOT), bucketName);
        // Both directory components are SHA-256 hex of our own injective identity (the object key
        // is URL-encoded inside it), so the path is bounded in length, filesystem-safe, and
        // collision-free across object keys that contain '#v#', '@', or path-like characters.
        // Cleanup is metadata-driven, so the mapping never needs to be reversed.
        // Every path component below bucketDir is SHA-256 hex, so no traversal is possible.
        Path parentDir = bucketDir.resolve(Digests.sha256Hex(annotationIdentity(key, versionId)));
        return parentDir.resolve(Digests.sha256Hex(annotationName) + ANNOTATION_DATA_SUFFIX);
    }

    private void writeAnnotationPayload(ObjectAnnotation annotation, byte[] payload) {
        if (inMemory) {
            memoryAnnotationStore.put(physicalAnnotationKey(
                    parentKeyOf(annotation), annotation.getAnnotationName()), payload);
            return;
        }
        Path filePath = resolveAnnotationPath(annotation.getBucketName(), annotation.getKey(),
                annotation.getVersionId(), annotation.getAnnotationName());
        ReentrantLock lock = diskFileLock(filePath);
        lock.lock();
        try {
            atomicWrite(filePath, payload);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write S3 annotation payload file", e);
        } finally {
            lock.unlock();
        }
    }

    /** Returns the payload bytes, or {@code null} when the payload is gone while its metadata survived. */
    private byte[] readAnnotationPayload(ObjectAnnotation annotation) {
        if (inMemory) {
            return memoryAnnotationStore.get(physicalAnnotationKey(
                    parentKeyOf(annotation), annotation.getAnnotationName()));
        }
        Path filePath = resolveAnnotationPath(annotation.getBucketName(), annotation.getKey(),
                annotation.getVersionId(), annotation.getAnnotationName());
        // The same lock writeAnnotationPayload and deleteAnnotationPayload hold: without it a
        // concurrent delete between the existence check and the read surfaces as an
        // UncheckedIOException (HTTP 500) instead of the intended NoSuchAnnotation (404).
        ReentrantLock lock = diskFileLock(filePath);
        lock.lock();
        try {
            if (!Files.exists(filePath)) {
                return null;
            }
            return Files.readAllBytes(filePath);
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read S3 annotation payload file", e);
        } finally {
            lock.unlock();
        }
    }

    private void deleteAnnotationPayload(ObjectAnnotation annotation) {
        if (inMemory) {
            memoryAnnotationStore.remove(physicalAnnotationKey(
                    parentKeyOf(annotation), annotation.getAnnotationName()));
            return;
        }
        Path filePath = resolveAnnotationPath(annotation.getBucketName(), annotation.getKey(),
                annotation.getVersionId(), annotation.getAnnotationName());
        ReentrantLock lock = diskFileLock(filePath);
        lock.lock();
        try {
            Files.deleteIfExists(filePath);
        } catch (IOException e) {
            LOG.errorv(e, "Failed to delete S3 annotation payload file for {0}/{1} / {2}",
                    annotation.getBucketName(), annotation.getKey(), annotation.getAnnotationName());
        } finally {
            lock.unlock();
        }
    }

    private String parentKeyOf(ObjectAnnotation annotation) {
        return annotationParentKey(annotation.getBucketName(), annotation.getKey(), annotation.getVersionId());
    }

    // --- Bucket Tagging ---

    public void putBucketTagging(String bucketName, Map<String, String> tags) {
        putBucketTaggingForAccount(null, bucketName, tags);
    }

    public Map<String, String> getBucketTagging(String bucketName) {
        return getBucketTaggingForAccount(null, bucketName);
    }

    /**
     * The tags of the bucket a control-plane tagging ARN names: the bucket of that name in
     * {@code accountId}'s partition, the calling account's when the ARN carries none, as the
     * global form does not. A bucket another account owns is read exactly where it lives and
     * never fallen back to the caller's same-named one: the ARN names another account's bucket
     * or no bucket at all, and either way the answer is {@code NoSuchBucket}.
     */
    public Map<String, String> getBucketTaggingForAccount(String accountId, String bucketName) {
        Bucket bucket = bucketForAccount(accountId, bucketName);
        return bucket.getTags() != null ? bucket.getTags() : Map.of();
    }

    /** Replaces the tags of the bucket a control-plane tagging ARN names, in the partition it names. */
    public void putBucketTaggingForAccount(String accountId, String bucketName, Map<String, String> tags) {
        updateBucketTaggingForAccount(accountId, bucketName, false,
                existing -> tags != null ? tags : new HashMap<>());
    }

    public void mergeBucketTaggingForAccount(String accountId, String bucketName, Map<String, String> tags) {
        updateBucketTaggingForAccount(accountId, bucketName, false, existing -> {
            Map<String, String> updated = new HashMap<>(existing);
            updated.putAll(tags);
            return updated;
        });
    }

    public void removeBucketTagsForAccount(String accountId, String bucketName, List<String> tagKeys) {
        updateBucketTaggingForAccount(accountId, bucketName, false, existing -> {
            Map<String, String> updated = new HashMap<>(existing);
            tagKeys.forEach(updated::remove);
            return updated;
        });
    }

    /**
     * Applies {@code update} to the bucket's tags under its lock; {@code refusedUnderAbac} refuses the change, the tags
     * left as they were, when the bucket has ABAC enabled, as PutBucketTagging and DeleteBucketTagging are then.
     */
    private void updateBucketTaggingForAccount(String accountId, String bucketName, boolean refusedUnderAbac,
                                               UnaryOperator<Map<String, String>> update) {
        Bucket bucket = bucketForAccount(accountId, bucketName);
        synchronized (bucket) {
            if (bucketForAccount(accountId, bucketName) != bucket) {
                throw noSuchBucket();
            }
            if (refusedUnderAbac && ABAC_ENABLED.equals(bucket.getAbacStatus())) {
                throw taggingRefusedUnderAbac();
            }
            Map<String, String> existing = bucket.getTags() != null ? bucket.getTags() : Map.of();
            bucket.setTags(update.apply(existing));
            writeBucketForAccount(namedAccount(accountId), bucketName, bucket);
        }
        LOG.debugv("Updated tags on bucket {0} of account {1}", bucketName, namedAccount(accountId));
    }

    /**
     * The bucket of that name in the account a tagging ARN names, resolved the same way for the
     * tag read, the tag write and the policy lookup. The calling account's own partition is read
     * through {@link StorageBackend#get}, which also migrates pre-multi-account data; another
     * account's is read exactly, and a store with no partitions at all has the one bucket the
     * name can mean.
     */
    private Bucket bucketForAccount(String accountId, String bucketName) {
        String account = namedAccount(accountId);
        AccountAwareStorageBackend<Bucket> aware = accountAwareBucketStore();
        Optional<Bucket> bucket = account.equals(ownerId()) || aware == null
                ? bucketStore.get(bucketName)
                : aware.getForAccount(account, bucketName);
        return bucket.orElseThrow(() -> noSuchBucket());
    }

    /** Writes a bucket back to the partition {@link #bucketForAccount} read it from. */
    private void writeBucketForAccount(String account, String bucketName, Bucket bucket) {
        AccountAwareStorageBackend<Bucket> aware = accountAwareBucketStore();
        if (!account.equals(ownerId()) && aware != null) {
            aware.putForAccount(account, bucketName, bucket);
        } else {
            bucketStore.put(bucketName, bucket);
        }
    }

    /** The account an ARN names: its own account field, the calling account's when it carries none. */
    private String namedAccount(String accountId) {
        return accountId != null && !accountId.isBlank() ? accountId : ownerId();
    }

    @SuppressWarnings("unchecked")
    private AccountAwareStorageBackend<Bucket> accountAwareBucketStore() {
        return bucketStore instanceof AccountAwareStorageBackend<?> aware
                ? (AccountAwareStorageBackend<Bucket>) aware : null;
    }

    /** The configuration a PutBucketWebsite body holds, checked as S3 checks it. */
    public static WebsiteConfiguration parseWebsiteConfiguration(String xml) {
        return S3WebsiteConfigurationXml.parse(xml);
    }

    public void putBucketWebsite(String bucketName, WebsiteConfiguration config) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        updateBucket(bucketName, bucket, () -> bucket.setWebsiteConfiguration(config));
        LOG.infov("Set website configuration for bucket: {0}", bucketName);
    }

    public WebsiteConfiguration getBucketWebsite(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        if (bucket.getWebsiteConfiguration() == null) {
            throw new AwsException("NoSuchWebsiteConfiguration", "The specified bucket does not have a website configuration.", 404);
        }
        return bucket.getWebsiteConfiguration();
    }

    public void deleteBucketWebsite(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        updateBucket(bucketName, bucket, () -> bucket.setWebsiteConfiguration(null));
        LOG.infov("Deleted website configuration for bucket: {0}", bucketName);
    }

    /**
     * What a website-endpoint request resolves to. The service decides <em>what</em> to serve;
     * the controller decides how to render it as HTTP. Keeping the decision here means the policy
     * is unit-testable without standing up the HTTP layer.
     */
    public sealed interface WebsiteResolution {

        /** Serve {@code object} (already read and authorized) as the response body. */
        record ServeObject(String key, S3Object object) implements WebsiteResolution {}

        /**
         * The request names a "folder" that only exists as a prefix with an index document
         * beneath it: redirect to the slash-terminated form so the page's relative asset URLs
         * resolve against the right base. The target is built by the caller, which is the only
         * layer that knows the raw request path.
         */
        record RedirectToDirectory() implements WebsiteResolution {}

        /** Serve the bucket's custom error document with {@code status}. */
        record ErrorDocument(S3Object object, int status) implements WebsiteResolution {}

        /** No usable custom error document: render S3's built-in error page with {@code status}. */
        record DefaultError(int status) implements WebsiteResolution {}

        /** Not a website request — fall through to the normal object path. */
        record NotAWebsite() implements WebsiteResolution {}

        /**
         * The bucket redirects every website request to another host ({@code RedirectAllRequestsTo}).
         * A null {@code protocol} keeps the protocol of the request. The caller builds the target from
         * the raw request path.
         */
        record RedirectToHost(String hostName, String protocol) implements WebsiteResolution {}

        /** The object carries {@code x-amz-website-redirect-location}: answer 301 with {@code location}. */
        record RedirectToObjectLocation(String location) implements WebsiteResolution {}

        /**
         * One of the bucket's {@code RoutingRules} applies. The caller builds the target from the raw request path.
         */
        record RedirectByRule(WebsiteRoutingRule rule) implements WebsiteResolution {}
    }

    /**
     * Resolve a request against a bucket's website configuration.
     * <p>
     * {@code directoryRequest} is the caller's answer to "did the client ask for a directory?" —
     * the routing layer strips the trailing slash from the object key, so only the caller can see
     * the slash that distinguishes {@code /docs/} (serve {@code docs/index.html}) from
     * {@code /docs} (redirect to {@code /docs/}). The site root is always a directory request.
     * <p>
     * A routing rule that names no error code applies before the object is looked up, so it redirects a key that
     * exists or that the caller may not read, and wins over the object's own redirect location.
     * <p>
     * Returns {@link WebsiteResolution.NotAWebsite} when the request should be served by the
     * normal object path — an exact object hit, or a bucket with no website configuration. The
     * index read is authorized (a no-op unless S3 auth enforcement is enabled), matching the
     * object-serving path.
     */
    public WebsiteResolution resolveWebsiteRequest(String method, String bucket, String key, boolean directoryRequest,
                                                   RequestAuthorization authorization) {
        WebsiteConfiguration cfg;
        try {
            cfg = getBucketWebsite(bucket);
        } catch (AwsException e) {
            // Only "no website configuration" means fall through to normal handling; a real error
            // (e.g. NoSuchBucket) must propagate rather than be masked as "not a website".
            if (!"NoSuchWebsiteConfiguration".equals(e.getErrorCode())) {
                throw e;
            }
            return new WebsiteResolution.NotAWebsite();
        }
        RedirectAllRequestsTo redirectAll = cfg.getRedirectAllRequestsTo();
        if (redirectAll != null) {
            return new WebsiteResolution.RedirectToHost(redirectAll.getHostName(), redirectAll.getProtocol());
        }
        String index = cfg.getIndexDocument();
        if (index == null) {
            return new WebsiteResolution.NotAWebsite();
        }
        boolean directory = key.isEmpty() || directoryRequest;
        String prefix = key.endsWith("/") ? key.substring(0, key.length() - 1) : key;
        String requestedKey = directory && !prefix.isEmpty() ? prefix + "/" : key;
        WebsiteRoutingRule rule = S3WebsiteRouting.beforeLookup(cfg.getRoutingRules(), requestedKey);
        if (rule != null) {
            return new WebsiteResolution.RedirectByRule(rule);
        }

        if (directory) {
            String indexKey = prefix.isEmpty() ? index : prefix + "/" + index;
            try {
                authorizeGetObject(websiteRead(method, bucket, indexKey), bucket, indexKey, null, authorization);
                // Metadata only: the controller fetches the body atomically itself when the
                // request actually needs one (GET), so HEAD website requests never load it.
                S3Object indexObject = headObject(bucket, indexKey, null);
                if (indexObject.getWebsiteRedirectLocation() != null) {
                    return new WebsiteResolution.RedirectToObjectLocation(indexObject.getWebsiteRedirectLocation());
                }
                return new WebsiteResolution.ServeObject(indexKey, indexObject);
            } catch (AwsException e) {
                if (!isWebsiteErrorDocumentTrigger(e)) {
                    throw e;
                }
                return resolveFailure(method, bucket, cfg, requestedKey, authorization, e.getHttpStatus());
            }
        }
        String objectRedirect = websiteRedirectLocationOf(method, bucket, prefix, authorization);
        if (objectRedirect != null) {
            return new WebsiteResolution.RedirectToObjectLocation(objectRedirect);
        }
        // Not slash-terminated: an exact object is served by the normal path; a prefix that exists
        // only as a "folder" (an index document lives beneath it) redirects to the slash-terminated
        // form, matching real S3.
        if (!objectExists(bucket, prefix) && objectExists(bucket, prefix + "/" + index)) {
            return new WebsiteResolution.RedirectToDirectory();
        }
        return new WebsiteResolution.NotAWebsite();
    }

    /**
     * The redirect location an object carries, or {@code null} when the object is absent, has none,
     * or the caller may not read it. An unauthorized read is not reported here: it falls through to
     * the normal object path, which answers it as it always has.
     */
    private String websiteRedirectLocationOf(String method, String bucket, String key,
                                             RequestAuthorization authorization) {
        if (!objectExists(bucket, key)) {
            return null;
        }
        try {
            authorizeGetObject(websiteRead(method, bucket, key), bucket, key, null, authorization);
        } catch (AwsException e) {
            return null;
        }
        return headObject(bucket, key, null).getWebsiteRedirectLocation();
    }

    /**
     * Resolve the error response for a website request that already failed, so a website endpoint
     * answers with the routing rule for that error or the bucket's error document rather than S3's REST XML.
     * <p>
     * Returns {@link WebsiteResolution.NotAWebsite} when the bucket has no website configuration.
     * Any other failure propagates, so the caller renders the real error instead of hiding it
     * behind an error document.
     */
    public WebsiteResolution resolveWebsiteError(String method, String bucket, String key,
                                                 RequestAuthorization authorization,
                                                 int status) {
        try {
            return resolveFailure(method, bucket, getBucketWebsite(bucket), key, authorization, status);
        } catch (AwsException e) {
            if (!"NoSuchWebsiteConfiguration".equals(e.getErrorCode())) {
                throw e;
            }
            return new WebsiteResolution.NotAWebsite();
        }
    }

    private WebsiteResolution resolveFailure(String method, String bucket, WebsiteConfiguration cfg, String key,
                                             RequestAuthorization authorization, int status) {
        int responseStatus = status == 403 ? 403 : 404;
        WebsiteRoutingRule rule = S3WebsiteRouting.afterError(cfg.getRoutingRules(), key, responseStatus);
        if (rule != null) {
            return new WebsiteResolution.RedirectByRule(rule);
        }
        if (cfg.getErrorDocument() == null) {
            return new WebsiteResolution.DefaultError(responseStatus);
        }
        try {
            authorizeGetObject(websiteRead(method, bucket, cfg.getErrorDocument()), bucket, cfg.getErrorDocument(),
                    null, authorization);
            S3Object object = getObject(bucket, cfg.getErrorDocument());
            requireArchivedObjectReadable(object);
            return new WebsiteResolution.ErrorDocument(object, responseStatus);
        } catch (AwsException e) {
            if (!isWebsiteErrorDocumentTrigger(e)) {
                throw e;
            }
            return new WebsiteResolution.DefaultError(responseStatus);
        }
    }

    /**
     * Whether a failure should be answered with the bucket's website error document rather than
     * S3's REST XML error. Callers use this to decide whether the website error path is worth
     * attempting at all.
     */
    /**
     * The operation a website endpoint's read of {@code key}, for a request sent with {@code method}, is: the one the
     * generated route table gives the method on the object's path, a website endpoint serving objects alone, "Amazon S3
     * website endpoints support only GET and HEAD requests".
     */
    private static String websiteRead(String method, String bucket, String key) {
        return IamActionRegistry.routedOperation("s3", method, "/" + bucket + "/" + key,
                        new MultivaluedHashMap<>())
                .orElseThrow(() -> new IllegalStateException("The generated route table gives a website read by "
                        + method + " no S3 operation"));
    }

    public static boolean isWebsiteErrorDocumentTrigger(AwsException e) {
        return "NoSuchKey".equals(e.getErrorCode()) || "AccessDenied".equals(e.getErrorCode())
                || "InvalidObjectState".equals(e.getErrorCode());
    }

    static final int MAX_WEBSITE_REDIRECT_LOCATION_BYTES = 2048;

    /**
     * Validates an {@code x-amz-website-redirect-location} value: an absent or empty value means no
     * redirect; otherwise it must be a path ({@code /...}) or an absolute http or https URL, of at most
     * 2 KB in UTF-8.
     */
    static String validatedWebsiteRedirectLocation(String location) {
        if (location == null || location.isEmpty()) {
            return null;
        }
        if (!location.startsWith("/") && !location.startsWith("http://") && !location.startsWith("https://")) {
            throw new AwsException("InvalidRedirectLocation",
                    "The website redirect location must have a prefix of '/', 'http://' or 'https://'.", 400);
        }
        if (location.getBytes(StandardCharsets.UTF_8).length > MAX_WEBSITE_REDIRECT_LOCATION_BYTES) {
            throw new AwsException("InvalidRedirectLocation",
                    "The website redirect location must be at most 2048 bytes.", 400);
        }
        return location;
    }

    public void deleteBucketTagging(String bucketName) {
        putBucketTagging(bucketName, Map.of());
    }

    /**
     * PutBucketTagging, which a bucket with ABAC enabled refuses: its tags then change only by TagResource and
     * UntagResource, and the refused request leaves them as they were.
     */
    public void putBucketTaggingOutsideAbac(String bucketName, Map<String, String> tags) {
        updateBucketTaggingForAccount(null, bucketName, true, existing -> tags != null ? tags : new HashMap<>());
    }

    /** DeleteBucketTagging, which a bucket with ABAC enabled refuses as it does PutBucketTagging. */
    public void deleteBucketTaggingOutsideAbac(String bucketName) {
        updateBucketTaggingForAccount(null, bucketName, true, existing -> Map.of());
    }

    // --- ABAC ---

    /**
     * Sets whether the bucket's tags control access to it (PutBucketAbac): {@code Enabled} or {@code Disabled}, spelled
     * so; any other status is refused, the bucket's left as it was. Written to the bucket's owner, as its other
     * configurations are.
     */
    public void putBucketAbac(String bucketName, String status) {
        if (!ABAC_ENABLED.equals(status) && !ABAC_DISABLED.equals(status)) {
            throw malformedAbacXml();
        }
        // Under the lock the tag writes hold: a PutBucketTagging that saw ABAC disabled finishes before it is set.
        mutateBucket(bucketName, bucket -> bucket.setAbacStatus(status));
        LOG.infov("Set ABAC for bucket {0}: {1}", bucketName, status);
    }

    /**
     * The bucket's ABAC status (GetBucketAbac): {@code Disabled} until PutBucketAbac sets another. Read from the
     * bucket's owner, as {@link #putBucketAbac} writes it.
     */
    public String getBucketAbac(String bucketName) {
        String status = resolveBucket(bucketName).orElseThrow(S3Service::noSuchBucket).getAbacStatus();
        return status != null ? status : ABAC_DISABLED;
    }

    /**
     * The tags of the general purpose bucket the ARN names, as {@code aws:ResourceTag} reads them: only once ABAC is
     * enabled on it, S3 evaluating the key "only after you enable ABAC on your bucket", and none before; none for an
     * ARN of an object, whose tag conditions read its bucket's (the request-resources table gives an object its bucket
     * as its tag parent), or naming no bucket. Bucket names are one namespace here, a request signed for any partition
     * reaching the same bucket, so the ARN's partition is not matched against the bucket's. Read in place, no legacy
     * entry moved: the caller's bucket or, with {@code globalBucketNamespace}, the one of that name another account
     * owns; copied under the lock its tag writes hold. The tags of the access point an access point's ARN names
     * ({@link S3AccessPointService#tags}).
     */
    public Map<String, String> storedTags(String arn) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException expected) {
            // Not an ARN: it names no bucket.
            return Map.of();
        }
        S3AccessPointService accessPoints = resolveAccessPointService();
        if (accessPoints != null && AwsArnUtils.isArnFor(arn, "s3", "accesspoint")) {
            // An access point's tags need no ABAC enabled: "Amazon S3 Access Points support attribute-based access
            // control (ABAC) using tags".
            return accessPoints.tags(arn);
        }
        String name = parsed.resource();
        if (!"s3".equals(parsed.service()) || !parsed.region().isEmpty() || !parsed.accountId().isEmpty()
                || name.isEmpty() || name.contains("/")) {
            return Map.of();
        }
        return storedBucket(name).map(S3Service::abacTags).orElse(Map.of());
    }

    /**
     * The bucket of that name, read in place: the routed account's, the caller's, or with the global namespace any
     * account's.
     */
    private Optional<Bucket> storedBucket(String bucketName) {
        String bucketAccount = routedBucketAccountId(bucketName);
        if (bucketAccount != null) {
            return AccountAwareStorageBackend.readInAccount(bucketStore, bucketAccount, bucketName);
        }
        Optional<Bucket> own = AccountAwareStorageBackend.readInAccount(bucketStore, ownerId(), bucketName);
        if (own.isPresent() || !globalBucketNamespace) {
            return own;
        }
        if (!(bucketStore instanceof AccountAwareStorageBackend<?> aware)) {
            return Optional.empty();
        }
        @SuppressWarnings("unchecked")
        AccountAwareStorageBackend<Bucket> typed = (AccountAwareStorageBackend<Bucket>) aware;
        return typed.findAllAccountEntries(bucketName).stream()
                .map(AccountAwareStorageBackend.AccountEntry::value)
                .findFirst();
    }

    /**
     * {@code context} with the keys the bucket gives a request to {@code resourceArn}: the bucket's Region under each
     * key that takes the Region called ({@link IamGlobalConditionKeys#regionCalledKeys}), when {@code context} names
     * none, S3 serving a bucket only at its own Region's endpoint
     * ({@link IamGlobalConditionKeys#calledInResourceRegion}), and the keys the bucket's tags give the resource once
     * ABAC is enabled on the bucket, as IAM reads them:
     * {@code aws:ResourceTag} and {@code s3:BucketTag}, an object's being those of the bucket the policy is the
     * bucket's.
     */
    private static Map<String, List<String>> withBucketKeys(Map<String, List<String>> context, String resourceArn,
                                                            Bucket bucket) {
        Map<String, List<String>> keys = new HashMap<>(context);
        if (bucket.getRegion() != null && !bucket.getRegion().isBlank()
                && IamGlobalConditionKeys.calledInResourceRegion("s3")) {
            List<String> region = List.of(bucket.getRegion());
            IamGlobalConditionKeys.regionCalledKeys().forEach(key -> keys.putIfAbsent(key, region));
        }
        Map<String, String> tags = abacTags(bucket);
        return IamConditionContextResolver.withResourceTags(
                IamConditionContextResolver.withResourceTags(keys,
                        IamConditionContextResolver.resourceTagKeys(resourceArn, tags)),
                IamConditionContextResolver.containerTagKeys(resourceArn, container -> tags));
    }

    private static Map<String, String> abacTags(Bucket bucket) {
        synchronized (bucket) {
            return ABAC_ENABLED.equals(bucket.getAbacStatus()) && bucket.getTags() != null
                    ? new LinkedHashMap<>(bucket.getTags()) : Map.of();
        }
    }

    static AwsException malformedAbacXml() {
        return new AwsException("MalformedXML",
                "The XML you provided was not well-formed or did not validate against our published schema", 400);
    }

    private static AwsException taggingRefusedUnderAbac() {
        return new AwsException("BadRequest", "This S3 general purpose bucket has attribute-based access control "
                + "(ABAC) enabled. To add tags to this bucket, initiate a TagResource request. To delete tags from "
                + "this bucket, initiate an UntagResource request.", 400);
    }

    // --- Metrics Configurations ---

    private static final String ABAC_ENABLED = "Enabled";
    private static final String ABAC_DISABLED = "Disabled";
    private static final String S3_XML_DECLARATION = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>";

    /**
     * Stores a CloudWatch request metrics configuration under {@code id}, replacing any
     * configuration already stored under it. floci records the configuration and returns it; no
     * metrics are produced from it.
     */
    public void putBucketMetricsConfiguration(String bucketName, String id, String innerXml) {
        Bucket bucket = requireBucket(bucketName);
        // Read-modify-write of the bucket record, so it takes the same monitor as the other
        // bucket-scoped mutations: without it two concurrent puts of different ids both start from
        // the same map and one of the configurations is lost.
        synchronized (bucket) {
            requireSameRecord(bucketName, bucket);
            Map<String, String> configurations = bucket.getMetricsConfigurations() != null
                    ? new java.util.LinkedHashMap<>(bucket.getMetricsConfigurations())
                    : new java.util.LinkedHashMap<>();
            configurations.put(id, innerXml);
            bucket.setMetricsConfigurations(configurations);
            bucketStore.put(bucketName, bucket);
        }
        LOG.debugv("Put metrics configuration {0} on bucket: {1}", id, bucketName);
    }

    public String getBucketMetricsConfiguration(String bucketName, String id) {
        Bucket bucket = requireBucket(bucketName);
        String innerXml = bucket.getMetricsConfigurations() == null
                ? null : bucket.getMetricsConfigurations().get(id);
        if (innerXml == null) {
            throw noSuchMetricsConfiguration();
        }
        return S3_XML_DECLARATION + new XmlBuilder()
                .start("MetricsConfiguration", AwsNamespaces.S3)
                .raw(innerXml)
                .end("MetricsConfiguration")
                .build();
    }

    /**
     * Lists every metrics configuration on the bucket. AWS pages these with a continuation token
     * once there are more than 100; floci returns them all in one unpaged response, ordered by id
     * so that the listing is stable.
     */
    public String listBucketMetricsConfigurations(String bucketName) {
        Bucket bucket = requireBucket(bucketName);
        Map<String, String> configurations = bucket.getMetricsConfigurations() != null
                ? bucket.getMetricsConfigurations() : Map.of();

        XmlBuilder xml = new XmlBuilder().start("ListMetricsConfigurationsResult", AwsNamespaces.S3);
        configurations.keySet().stream().sorted().forEach(id -> xml
                .start("MetricsConfiguration")
                .raw(configurations.get(id))
                .end("MetricsConfiguration"));
        return S3_XML_DECLARATION + xml
                .elem("IsTruncated", false)
                .end("ListMetricsConfigurationsResult")
                .build();
    }

    public void deleteBucketMetricsConfiguration(String bucketName, String id) {
        Bucket bucket = requireBucket(bucketName);
        // Same monitor as the put: the existence check and the write have to be one step, or a
        // concurrent put of another id is dropped by the write that follows it.
        synchronized (bucket) {
            requireSameRecord(bucketName, bucket);
            Map<String, String> configurations = bucket.getMetricsConfigurations();
            if (configurations == null || !configurations.containsKey(id)) {
                throw noSuchMetricsConfiguration();
            }
            Map<String, String> remaining = new java.util.LinkedHashMap<>(configurations);
            remaining.remove(id);
            bucket.setMetricsConfigurations(remaining);
            bucketStore.put(bucketName, bucket);
        }
        LOG.debugv("Deleted metrics configuration {0} from bucket: {1}", id, bucketName);
    }

    private Bucket requireBucket(String bucketName) {
        return bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
    }

    /**
     * Re-reads the bucket under its monitor and checks it is still the same record. Presence alone
     * is not enough: a bucket deleted and recreated under the same name leaves a different record
     * in the store, and writing the resolved one back would replace the new bucket with the old
     * one's state.
     */
    private void requireSameRecord(String bucketName, Bucket resolved) {
        if (bucketStore.get(bucketName).orElse(null) != resolved) {
            throw noSuchBucket();
        }
    }

    /**
     * Applies {@code change} to a bucket the caller resolved and stores it, under the bucket's monitor, which
     * deleting the bucket also holds. A bucket deleted since is not stored again.
     */
    private void updateBucket(String bucketName, Bucket bucket, Runnable change) {
        synchronized (bucket) {
            requireSameRecord(bucketName, bucket);
            change.run();
            bucketStore.put(bucketName, bucket);
        }
    }

    private static AwsException noSuchMetricsConfiguration() {
        return new AwsException("NoSuchConfiguration", "The specified configuration does not exist.", 404);
    }

    // --- Intelligent-Tiering Configurations ---

    /**
     * Stores an Intelligent-Tiering configuration under {@code id}, replacing any configuration
     * already stored under it. floci records the configuration and returns it; no objects are
     * transitioned between tiers because of it.
     */
    public void putBucketIntelligentTieringConfiguration(String bucketName, String id, String innerXml) {
        Bucket bucket = requireBucket(bucketName);
        // Read-modify-write of the bucket record, so it takes the same monitor as the other
        // bucket-scoped mutations: without it two concurrent puts of different ids both start from
        // the same map and one of the configurations is lost.
        synchronized (bucket) {
            requireSameRecord(bucketName, bucket);
            Map<String, String> configurations = bucket.getIntelligentTieringConfigurations() != null
                    ? new java.util.LinkedHashMap<>(bucket.getIntelligentTieringConfigurations())
                    : new java.util.LinkedHashMap<>();
            configurations.put(id, innerXml);
            bucket.setIntelligentTieringConfigurations(configurations);
            bucketStore.put(bucketName, bucket);
        }
        LOG.debugv("Put intelligent-tiering configuration {0} on bucket: {1}", id, bucketName);
    }

    public String getBucketIntelligentTieringConfiguration(String bucketName, String id) {
        Bucket bucket = requireBucket(bucketName);
        String innerXml = bucket.getIntelligentTieringConfigurations() == null
                ? null : bucket.getIntelligentTieringConfigurations().get(id);
        if (innerXml == null) {
            throw noSuchIntelligentTieringConfiguration();
        }
        return S3_XML_DECLARATION + new XmlBuilder()
                .start("IntelligentTieringConfiguration", AwsNamespaces.S3)
                .raw(innerXml)
                .end("IntelligentTieringConfiguration")
                .build();
    }

    /**
     * Lists every Intelligent-Tiering configuration on the bucket. AWS pages these with a
     * continuation token; floci returns them all in one unpaged response, ordered by id so that
     * the listing is stable.
     */
    public String listBucketIntelligentTieringConfigurations(String bucketName) {
        Bucket bucket = requireBucket(bucketName);
        Map<String, String> configurations = bucket.getIntelligentTieringConfigurations() != null
                ? bucket.getIntelligentTieringConfigurations() : Map.of();

        XmlBuilder xml = new XmlBuilder().start("ListBucketIntelligentTieringConfigurationsResult",
                AwsNamespaces.S3);
        configurations.keySet().stream().sorted().forEach(id -> xml
                .start("IntelligentTieringConfiguration")
                .raw(configurations.get(id))
                .end("IntelligentTieringConfiguration"));
        return S3_XML_DECLARATION + xml
                .elem("IsTruncated", false)
                .end("ListBucketIntelligentTieringConfigurationsResult")
                .build();
    }

    public void deleteBucketIntelligentTieringConfiguration(String bucketName, String id) {
        Bucket bucket = requireBucket(bucketName);
        // Same monitor as the put: the existence check and the write have to be one step, or a
        // concurrent put of another id is dropped by the write that follows it.
        synchronized (bucket) {
            requireSameRecord(bucketName, bucket);
            Map<String, String> configurations = bucket.getIntelligentTieringConfigurations();
            if (configurations == null || !configurations.containsKey(id)) {
                throw noSuchIntelligentTieringConfiguration();
            }
            Map<String, String> remaining = new java.util.LinkedHashMap<>(configurations);
            remaining.remove(id);
            bucket.setIntelligentTieringConfigurations(remaining);
            bucketStore.put(bucketName, bucket);
        }
        LOG.debugv("Deleted intelligent-tiering configuration {0} from bucket: {1}", id, bucketName);
    }

    private static AwsException noSuchIntelligentTieringConfiguration() {
        return new AwsException("NoSuchConfiguration", "The specified configuration does not exist.", 404);
    }

    // --- Analytics Configurations ---

    /**
     * Stores an analytics configuration under {@code id}, replacing any configuration
     * already stored under it. floci records the configuration and returns it; nothing is
     * produced from it.
     */
    public void putBucketAnalyticsConfiguration(String bucketName, String id, String innerXml) {
        Bucket bucket = requireBucket(bucketName);
        // Read-modify-write of the bucket record, so it takes the same monitor as the other
        // bucket-scoped mutations: without it two concurrent puts of different ids both start from
        // the same map and one of the configurations is lost.
        synchronized (bucket) {
            requireSameRecord(bucketName, bucket);
            Map<String, String> configurations = bucket.getAnalyticsConfigurations() != null
                    ? new java.util.LinkedHashMap<>(bucket.getAnalyticsConfigurations())
                    : new java.util.LinkedHashMap<>();
            configurations.put(id, innerXml);
            bucket.setAnalyticsConfigurations(configurations);
            bucketStore.put(bucketName, bucket);
        }
        LOG.debugv("Put analytics configuration {0} on bucket: {1}", id, bucketName);
    }

    public String getBucketAnalyticsConfiguration(String bucketName, String id) {
        Bucket bucket = requireBucket(bucketName);
        String innerXml = bucket.getAnalyticsConfigurations() == null
                ? null : bucket.getAnalyticsConfigurations().get(id);
        if (innerXml == null) {
            throw noSuchAnalyticsConfiguration();
        }
        return S3_XML_DECLARATION + new XmlBuilder()
                .start("AnalyticsConfiguration", AwsNamespaces.S3)
                .raw(innerXml)
                .end("AnalyticsConfiguration")
                .build();
    }

    /**
     * Lists every analytics configuration on the bucket. AWS pages these with a continuation
     * token; floci returns them all in one unpaged response, ordered by id so that the listing is
     * stable.
     */
    public String listBucketAnalyticsConfigurations(String bucketName) {
        Bucket bucket = requireBucket(bucketName);
        Map<String, String> configurations = bucket.getAnalyticsConfigurations() != null
                ? bucket.getAnalyticsConfigurations() : Map.of();

        XmlBuilder xml = new XmlBuilder().start("ListBucketAnalyticsConfigurationResult", AwsNamespaces.S3);
        configurations.keySet().stream().sorted().forEach(id -> xml
                .start("AnalyticsConfiguration")
                .raw(configurations.get(id))
                .end("AnalyticsConfiguration"));
        return S3_XML_DECLARATION + xml
                .elem("IsTruncated", false)
                .end("ListBucketAnalyticsConfigurationResult")
                .build();
    }

    public void deleteBucketAnalyticsConfiguration(String bucketName, String id) {
        Bucket bucket = requireBucket(bucketName);
        // Same monitor as the put: the existence check and the write have to be one step, or a
        // concurrent put of another id is dropped by the write that follows it.
        synchronized (bucket) {
            requireSameRecord(bucketName, bucket);
            Map<String, String> configurations = bucket.getAnalyticsConfigurations();
            if (configurations == null || !configurations.containsKey(id)) {
                throw noSuchAnalyticsConfiguration();
            }
            Map<String, String> remaining = new java.util.LinkedHashMap<>(configurations);
            remaining.remove(id);
            bucket.setAnalyticsConfigurations(remaining);
            bucketStore.put(bucketName, bucket);
        }
        LOG.debugv("Deleted analytics configuration {0} from bucket: {1}", id, bucketName);
    }

    private static AwsException noSuchAnalyticsConfiguration() {
        return new AwsException("NoSuchConfiguration", "The specified configuration does not exist.", 404);
    }

    // --- Inventory Configurations ---

    /**
     * Stores an inventory configuration under {@code id}, replacing any configuration
     * already stored under it. floci records the configuration and returns it; nothing is
     * produced from it.
     */
    public void putBucketInventoryConfiguration(String bucketName, String id, String innerXml) {
        Bucket bucket = requireBucket(bucketName);
        // Read-modify-write of the bucket record, so it takes the same monitor as the other
        // bucket-scoped mutations: without it two concurrent puts of different ids both start from
        // the same map and one of the configurations is lost.
        synchronized (bucket) {
            requireSameRecord(bucketName, bucket);
            Map<String, String> configurations = bucket.getInventoryConfigurations() != null
                    ? new java.util.LinkedHashMap<>(bucket.getInventoryConfigurations())
                    : new java.util.LinkedHashMap<>();
            configurations.put(id, innerXml);
            bucket.setInventoryConfigurations(configurations);
            bucketStore.put(bucketName, bucket);
        }
        LOG.debugv("Put inventory configuration {0} on bucket: {1}", id, bucketName);
    }

    public String getBucketInventoryConfiguration(String bucketName, String id) {
        Bucket bucket = requireBucket(bucketName);
        String innerXml = bucket.getInventoryConfigurations() == null
                ? null : bucket.getInventoryConfigurations().get(id);
        if (innerXml == null) {
            throw noSuchInventoryConfiguration();
        }
        return S3_XML_DECLARATION + new XmlBuilder()
                .start("InventoryConfiguration", AwsNamespaces.S3)
                .raw(innerXml)
                .end("InventoryConfiguration")
                .build();
    }

    /**
     * Lists every inventory configuration on the bucket. AWS pages these with a continuation
     * token; floci returns them all in one unpaged response, ordered by id so that the listing is
     * stable.
     */
    public String listBucketInventoryConfigurations(String bucketName) {
        Bucket bucket = requireBucket(bucketName);
        Map<String, String> configurations = bucket.getInventoryConfigurations() != null
                ? bucket.getInventoryConfigurations() : Map.of();

        XmlBuilder xml = new XmlBuilder().start("ListInventoryConfigurationsResult", AwsNamespaces.S3);
        configurations.keySet().stream().sorted().forEach(id -> xml
                .start("InventoryConfiguration")
                .raw(configurations.get(id))
                .end("InventoryConfiguration"));
        return S3_XML_DECLARATION + xml
                .elem("IsTruncated", false)
                .end("ListInventoryConfigurationsResult")
                .build();
    }

    public void deleteBucketInventoryConfiguration(String bucketName, String id) {
        Bucket bucket = requireBucket(bucketName);
        // Same monitor as the put: the existence check and the write have to be one step, or a
        // concurrent put of another id is dropped by the write that follows it.
        synchronized (bucket) {
            requireSameRecord(bucketName, bucket);
            Map<String, String> configurations = bucket.getInventoryConfigurations();
            if (configurations == null || !configurations.containsKey(id)) {
                throw noSuchInventoryConfiguration();
            }
            Map<String, String> remaining = new java.util.LinkedHashMap<>(configurations);
            remaining.remove(id);
            bucket.setInventoryConfigurations(remaining);
            bucketStore.put(bucketName, bucket);
        }
        LOG.debugv("Deleted inventory configuration {0} from bucket: {1}", id, bucketName);
    }

    private static AwsException noSuchInventoryConfiguration() {
        return new AwsException("NoSuchConfiguration", "The specified configuration does not exist.", 404);
    }

    // --- Object Lock Configuration ---

    public void setBucketObjectLockEnabled(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        updateBucket(bucketName, bucket, bucket::setBucketObjectLockEnabled);
        LOG.infov("Enabled Object Lock for bucket: {0}", bucketName);
    }

    /**
     * CreateBucket with Object Lock: enables versioning and Object Lock in one step under the bucket
     * monitor, so no versioning request can suspend the new bucket between the two.
     */
    public void enableObjectLockOnCreate(String bucketName) {
        Bucket bucket = requireBucket(bucketName);
        synchronized (bucket) {
            requireSameRecord(bucketName, bucket);
            bucket.setVersioningStatus("Enabled");
            bucket.setBucketObjectLockEnabled();
            bucketStore.put(bucketName, bucket);
        }
        LOG.infov("Enabled versioning and Object Lock for bucket: {0}", bucketName);
    }

    /**
     * Object Lock works only with versioned buckets, and S3 was recorded refusing a configuration on a
     * bucket whose versioning is unset or suspended with {@code 409 InvalidBucketState}. Takes the
     * bucket monitor {@link #putBucketVersioning} takes.
     */
    public void putObjectLockConfiguration(String bucketName, String mode, String unit, int value) {
        Bucket bucket = requireBucket(bucketName);
        synchronized (bucket) {
            requireSameRecord(bucketName, bucket);
            if (!bucket.isVersioningEnabled()) {
                throw new AwsException("InvalidBucketState",
                        "Versioning must be 'Enabled' on the bucket to apply a Object Lock configuration", 409);
            }
            bucket.setBucketObjectLockEnabled();
            if (mode != null && unit != null && value > 0) {
                bucket.setDefaultRetention(new ObjectLockRetention(mode, unit, value));
            } else {
                bucket.setDefaultRetention(null);
            }
            bucketStore.put(bucketName, bucket);
        }
        LOG.infov("Set Object Lock configuration for bucket: {0}, mode={1}, unit={2}, value={3}",
                bucketName, mode, unit, value);
    }

    public ObjectLockRetention getObjectLockConfiguration(String bucketName) {
        // The bucket an access point routes the read to, in its own account, as every read through one finds it.
        Bucket bucket = resolveBucket(bucketName)
                .orElseThrow(() -> noSuchBucket());
        if (!bucket.isObjectLockEnabled()) {
            throw new AwsException("ObjectLockConfigurationNotFoundError",
                    "Object Lock configuration does not exist for this bucket", 404);
        }
        return bucket.getDefaultRetention();
    }

    /**
     * An object has Object Lock settings only in a bucket with Object Lock enabled. S3 was recorded
     * refusing retention and legal hold on any other bucket with this error.
     */
    private static void requireObjectLockEnabled(Bucket bucket) {
        if (!bucket.isObjectLockEnabled()) {
            throw new AwsException("InvalidRequest", "Bucket is missing Object Lock Configuration", 400);
        }
    }

    /**
     * Refuses the Object Lock settings an object is created with in a bucket without Object Lock, as
     * retention and legal hold are refused there: a mode, a retain-until date or a legal hold that is
     * ON. A legal hold that is OFF sets no lock.
     */
    private static void rejectObjectLockWithoutLockEnabled(Bucket bucket, PutObjectOptions options) {
        if (options.getObjectLockMode() != null || options.getRetainUntilDate() != null
                || "ON".equals(options.getLegalHoldStatus())) {
            requireObjectLockEnabled(bucket);
        }
    }

    /**
     * The version a retention or legal-hold request names. S3 was recorded refusing these requests
     * on a bucket without Object Lock before it looks for the key.
     */
    private AccountAwareStorageBackend.OwnedEntry<S3Object> getLockableObjectEntry(
            String bucketName, String key, String versionId) {
        requireObjectLockEnabled(resolveBucket(bucketName)
                .orElseThrow(() -> noSuchBucket()));
        return getStoredObjectEntry(bucketName, key, versionId);
    }

    public void putObjectRetention(String bucketName, String key, String versionId,
                                   String mode, Instant retainUntil, boolean bypassGovernance) {
        Bucket bucket = resolveBucket(bucketName)
                .orElseThrow(() -> noSuchBucket());
        synchronized (bucket) {
            AccountAwareStorageBackend.OwnedEntry<S3Object> ownedObject =
                    getLockableObjectEntry(bucketName, key, versionId);
            S3Object obj = ownedObject.value();

            // A mode without a date, or a mode S3 does not know, is malformed, as S3 was recorded
            // answering; a date without a mode is refused the same way, since GetObjectRetention reads a
            // retention by its mode. A retention naming neither removes it.
            if ((mode == null) != (retainUntil == null)
                    || (mode != null && !"GOVERNANCE".equals(mode) && !"COMPLIANCE".equals(mode))) {
                throw new AwsException("MalformedXML",
                        "The XML you provided was not well-formed or did not validate against our published schema", 400);
            }

            boolean activeComplianceRetention = "COMPLIANCE".equals(obj.getObjectLockMode())
                    && obj.getRetainUntilDate() != null
                    && Instant.now().isBefore(obj.getRetainUntilDate());

            // Active COMPLIANCE mode cannot be changed or removed, even when the
            // retention date is unchanged or extended.
            if (activeComplianceRetention && !"COMPLIANCE".equals(mode)) {
                throw new AwsException("AccessDenied",
                        OBJECT_LOCK_DENIED, 403);
            }

            // Active COMPLIANCE mode: retainUntil cannot be shortened.
            if (activeComplianceRetention
                    && retainUntil != null
                    && retainUntil.isBefore(obj.getRetainUntilDate())) {
                throw new AwsException("AccessDenied",
                        OBJECT_LOCK_DENIED, 403);
            }

            // Check bypass permission for existing governance lock when shortening/removing
            if ("GOVERNANCE".equals(obj.getObjectLockMode())
                    && obj.getRetainUntilDate() != null
                    && Instant.now().isBefore(obj.getRetainUntilDate())
                    && !bypassGovernance) {
                if (retainUntil == null || retainUntil.isBefore(obj.getRetainUntilDate())) {
                    throw new AwsException("AccessDenied",
                            OBJECT_LOCK_DENIED, 403);
                }
            }

            obj.setObjectLockMode(mode);
            obj.setRetainUntilDate(retainUntil);
            obj.setRetentionModifiedAt(Instant.now());
            putObjectMetadataForAccount(ownedObject.account(), bucketName, key, obj);
            LOG.debugv("Set retention on {0}/{1}: mode={2}, until={3}", bucketName, key, mode, retainUntil);
        }
    }

    /** The object version's retention and legal hold as they stand, whether or not it has either. */
    public S3Object getObjectLockState(String bucketName, String key, String versionId) {
        return getLockableObjectEntry(bucketName, key, versionId).value();
    }

    public S3Object getObjectRetention(String bucketName, String key, String versionId) {
        S3Object object = getLockableObjectEntry(bucketName, key, versionId).value();
        if (object.getObjectLockMode() == null) {
            throw noSuchObjectLockConfiguration();
        }
        return object;
    }

    /** S3 was recorded answering a read of a retention or legal hold the object does not have with this error. */
    private static AwsException noSuchObjectLockConfiguration() {
        return new AwsException("NoSuchObjectLockConfiguration",
                "The specified object does not have a ObjectLock configuration", 404);
    }

    public void putObjectLegalHold(String bucketName, String key, String versionId, String status) {
        Bucket bucket = resolveBucket(bucketName)
                .orElseThrow(() -> noSuchBucket());
        synchronized (bucket) {
            AccountAwareStorageBackend.OwnedEntry<S3Object> ownedObject =
                    getLockableObjectEntry(bucketName, key, versionId);
            S3Object obj = ownedObject.value();
            obj.setLegalHoldStatus(status);
            obj.setLegalHoldModifiedAt(Instant.now());
            putObjectMetadataForAccount(ownedObject.account(), bucketName, key, obj);
            LOG.debugv("Set legal hold on {0}/{1}: {2}", bucketName, key, status);
        }
    }

    public S3Object getObjectLegalHold(String bucketName, String key, String versionId) {
        S3Object object = getLockableObjectEntry(bucketName, key, versionId).value();
        if (object.getLegalHoldStatus() == null) {
            throw noSuchObjectLockConfiguration();
        }
        return object;
    }

    // --- Multipart Upload Operations ---

    public MultipartUpload initiateMultipartUpload(String bucket, String key, String contentType) {
        return initiateMultipartUpload(bucket, key, contentType, null, null, null, null, null);
    }

    public MultipartUpload initiateMultipartUpload(String bucket, String key, String contentType,
                                                   Map<String, String> metadata, String storageClass) {
        return initiateMultipartUpload(bucket, key, contentType, metadata, storageClass, null, null, null);
    }

    public MultipartUpload initiateMultipartUpload(String bucket, String key, String contentType,
                                                   Map<String, String> metadata, String storageClass,
                                                   String contentDisposition, String serverSideEncryption, String acl) {
        return initiateMultipartUpload(bucket, key, contentType, metadata, storageClass, contentDisposition,
                serverSideEncryption, acl, null, null, null, null, null, null, null);
    }

    public MultipartUpload initiateMultipartUpload(String bucket, String key, String contentType,
                                                   Map<String, String> metadata, String storageClass,
                                                   String contentDisposition, String serverSideEncryption, String acl,
                                                   String sseCustomerAlgorithm, String sseCustomerKey, String sseCustomerKeyMd5,
                                                   String checksumAlgorithm) {
        return initiateMultipartUpload(bucket, key, contentType, metadata, storageClass, contentDisposition,
                serverSideEncryption, acl, null, sseCustomerAlgorithm, sseCustomerKey, sseCustomerKeyMd5,
                checksumAlgorithm, null, null);
    }

    public MultipartUpload initiateMultipartUpload(String bucket, String key, String contentType,
                                                   Map<String, String> metadata, String storageClass,
                                                   String contentDisposition, String serverSideEncryption, String acl,
                                                   String sseCustomerAlgorithm, String sseCustomerKey, String sseCustomerKeyMd5,
                                                   String checksumAlgorithm, Map<String, String> tagging) {
        return initiateMultipartUpload(bucket, key, contentType, metadata, storageClass, contentDisposition,
                serverSideEncryption, acl, null, sseCustomerAlgorithm, sseCustomerKey, sseCustomerKeyMd5,
                checksumAlgorithm, null, tagging);
    }

    public MultipartUpload initiateMultipartUpload(String bucket, String key, String contentType,
                                                   Map<String, String> metadata, String storageClass,
                                                   String contentDisposition, String serverSideEncryption, String acl,
                                                   String sseCustomerAlgorithm, String sseCustomerKey, String sseCustomerKeyMd5,
                                                   String checksumAlgorithm, String checksumType,
                                                   Map<String, String> tagging) {
        return initiateMultipartUpload(bucket, key, contentType, metadata, storageClass, contentDisposition,
                serverSideEncryption, acl, null, sseCustomerAlgorithm, sseCustomerKey, sseCustomerKeyMd5,
                checksumAlgorithm, checksumType, tagging);
    }

    public MultipartUpload initiateMultipartUpload(String bucket, String key, String contentType,
                                                   Map<String, String> metadata, String storageClass,
                                                   String contentDisposition, String serverSideEncryption, String acl,
                                                   String sseKmsKeyId,
                                                   String sseCustomerAlgorithm, String sseCustomerKey, String sseCustomerKeyMd5,
                                                   String checksumAlgorithm, String checksumType,
                                                   Map<String, String> tagging) {
        return initiateMultipartUpload(bucket, key, contentType, metadata, checksumType, new PutObjectOptions()
                .withStorageClass(storageClass)
                .withContentDisposition(contentDisposition)
                .withServerSideEncryption(serverSideEncryption)
                .withAcl(acl)
                .withSseKmsKeyId(sseKmsKeyId)
                .withSseCustomerAlgorithm(sseCustomerAlgorithm)
                .withSseCustomerKey(sseCustomerKey)
                .withSseCustomerKeyMd5(sseCustomerKeyMd5)
                .withChecksumAlgorithm(checksumAlgorithm)
                .withTagging(tagging));
    }

    /**
     * Starts a multipart upload of an object that gets {@code objectOptions} when it completes, as a
     * PutObject takes them: its storage class, content encoding, cache control, encryption, checksum
     * algorithm, canned ACL or grants, tags and Object Lock settings. The ACL is checked here, so one
     * S3 refuses fails the upload's creation rather than its completion.
     */
    public MultipartUpload initiateMultipartUpload(String bucket, String key, String contentType,
                                                   Map<String, String> metadata, String checksumType,
                                                   PutObjectOptions objectOptions) {
        requirePublicObjectKey(key);
        String storageClass = objectOptions.getStorageClass();
        String contentDisposition = objectOptions.getContentDisposition();
        String serverSideEncryption = objectOptions.getServerSideEncryption();
        String acl = objectOptions.getAcl();
        String sseKmsKeyId = objectOptions.getSseKmsKeyId();
        String sseCustomerAlgorithm = objectOptions.getSseCustomerAlgorithm();
        String sseCustomerKey = objectOptions.getSseCustomerKey();
        String sseCustomerKeyMd5 = objectOptions.getSseCustomerKeyMd5();
        String checksumAlgorithm = objectOptions.getChecksumAlgorithm();
        Map<String, String> tagging = objectOptions.getTagging();
        return withMultipartBucketReadLock(bucket, () -> {
            ensureBucketExists(bucket);
            Bucket destination = resolveBucket(bucket)
                    .orElseThrow(() -> noSuchBucket());
            requireNotDeleted(destination, bucket);
            String ownerAccount = getBucketOwnerAccountId(bucket);
            rejectUploadAclWhenOwnershipEnforced(destination, ownerAccount, objectOptions, ownerId());
            rejectObjectLockWithoutLockEnabled(destination, objectOptions);
            rejectPublicAclWhenBlocked("CreateMultipartUpload", bucket, key, resolveObjectAclXml(ownerAccount,
                    ownerAccount, acl, objectOptions.getGrantRead(), objectOptions.getGrantWrite(),
                    objectOptions.getGrantFullControl(), objectOptions.getGrantReadAcp(),
                    objectOptions.getGrantWriteAcp()));
            String normalizedServerSideEncryption = normalizeServerSideEncryption(serverSideEncryption);
            SseCustomerKey customerKey = validateSseCustomerKey(sseCustomerAlgorithm, sseCustomerKey, sseCustomerKeyMd5);
            rejectConflictingServerSideEncryption(normalizedServerSideEncryption, customerKey);
            rejectBlockedSseCustomerEncryption(destination, bucket, key, customerKey);
            MultipartUpload upload = new MultipartUpload(bucket, key, contentType);
            upload.setUploadId(orderedMultipartUploadId(upload.getInitiated(), upload.getUploadId()));
            upload.setOwnerAccountId(getBucketOwnerAccountId(bucket));
            upload.setInitiatorAccountId(ownerId());
            if (metadata != null) {
                upload.getMetadata().putAll(metadata);
            }
            upload.setStorageClass(ObjectAttributeName.normalizeStorageClass(storageClass));
            upload.setContentDisposition(contentDisposition);
            upload.setContentEncoding(objectOptions.getContentEncoding());
            upload.setCacheControl(objectOptions.getCacheControl());
            upload.setWebsiteRedirectLocation(validatedWebsiteRedirectLocation(objectOptions.getWebsiteRedirectLocation()));
            ObjectEncryption requested = new ObjectEncryption(normalizedServerSideEncryption, sseKmsKeyId);
            upload.setServerSideEncryption(requested.algorithm());
            upload.setSseKmsKeyId(requested.keptKmsKeyId());
            if (normalizedServerSideEncryption == null && customerKey == null) {
                ObjectEncryption encryption = defaultEncryption(destination);
                upload.setDefaultServerSideEncryption(encryption.algorithm());
                upload.setDefaultSseKmsKeyId(encryption.keptKmsKeyId());
            }
            ObjectEncryption effective = new ObjectEncryption(upload.effectiveServerSideEncryption(),
                    upload.effectiveSseKmsKeyId());
            upload.setBucketKeyEnabled(usesBucketKey(destination, effective, objectOptions.getBucketKeyEnabled()));
            upload.setSseKmsEncryptionContext(keptEncryptionContext(effective,
                    objectOptions.getSseKmsEncryptionContext()));
            if (customerKey != null) {
                upload.setSseCustomerAlgorithm(customerKey.algorithm());
                upload.setSseCustomerKeyMd5(customerKey.keyMd5());
            }
            upload.setAcl(acl);
            upload.setGrantRead(objectOptions.getGrantRead());
            upload.setGrantWrite(objectOptions.getGrantWrite());
            upload.setGrantFullControl(objectOptions.getGrantFullControl());
            upload.setGrantReadAcp(objectOptions.getGrantReadAcp());
            upload.setGrantWriteAcp(objectOptions.getGrantWriteAcp());
            upload.setObjectLockMode(objectOptions.getObjectLockMode());
            upload.setRetainUntilDate(objectOptions.getRetainUntilDate());
            upload.setLegalHoldStatus(objectOptions.getLegalHoldStatus());
            ChecksumAlgorithm algorithm = ChecksumAlgorithm.fromWireValue(checksumAlgorithm);
            ChecksumType requestedChecksumType = ChecksumType.fromWireValue(checksumType);
            if (requestedChecksumType != null && algorithm == null) {
                throw new AwsException("InvalidRequest",
                        "The x-amz-checksum-type header can only be used with the x-amz-checksum-algorithm header.", 400);
            }
            upload.setChecksumAlgorithm(algorithm);
            upload.setChecksumType(algorithm == null ? null : algorithm.multipartType(requestedChecksumType));
            if (tagging != null && !tagging.isEmpty()) {
                upload.setTagging(new HashMap<>(tagging));
            }

            if (inMemory) {
                memoryMultipartStore.put(upload.getUploadId(), new ConcurrentHashMap<>());
            } else {
                try {
                    Files.createDirectories(dataRoot.resolve(".multipart").resolve(upload.getUploadId()));
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to create multipart temp directory", e);
                }
            }

            multipartUploads.put(upload.getUploadId(), upload);
            LOG.infov("Initiated multipart upload: {0}/{1}, uploadId={2}", bucket, key, upload.getUploadId());
            return upload;
        });
    }

    public String uploadPart(String bucket, String key, String uploadId, int partNumber, byte[] data) {
        return uploadPart(bucket, key, uploadId, partNumber, data, null, null, null);
    }

    public String uploadPart(String bucket, String key, String uploadId, int partNumber, byte[] data,
                             String sseCustomerAlgorithm, String sseCustomerKey, String sseCustomerKeyMd5) {
        return storePart(bucket, key, uploadId, partNumber, data, sseCustomerAlgorithm, sseCustomerKey, sseCustomerKeyMd5)
                .getETag();
    }

    /** Stores one part and returns it, with the ETag and the checksum the upload's algorithm gives it. */
    public Part storePart(String bucket, String key, String uploadId, int partNumber, byte[] data,
                          String sseCustomerAlgorithm, String sseCustomerKey, String sseCustomerKeyMd5) {
        return withMultipartOperationLock(bucket, uploadId, () -> {
            MultipartUpload upload = getMultipartUpload(bucket, key, uploadId);
            if (partNumber < 1 || partNumber > 10000) {
                throw PartRange.invalidPartNumber(Integer.toString(partNumber));
            }
            validateSseCustomerAccess(upload, sseCustomerAlgorithm, sseCustomerKey, sseCustomerKeyMd5);

            // Each upload of a part gets its own storage, so a record and the bytes it describes are
            // published together and never change: a re-upload adds new bytes and drops the old ones.
            String storageId = partNumber + "-" + UUID.randomUUID();
            Long scratchLimit = scratchWriteLimit(bucket, key);
            if (scratchLimit != null) {
                long otherParts = upload.getParts().values().stream()
                        .filter(part -> part.getPartNumber() != partNumber)
                        .mapToLong(Part::getSize)
                        .sum();
                if (otherParts + data.length > scratchLimit) {
                    throw scratchWriteTooLarge(scratchLimit);
                }
            }
            if (inMemory) {
                // A re-uploaded part number replaces its earlier part, so that part does not count.
                long otherParts = upload.getParts().values().stream()
                        .filter(part -> part.getPartNumber() != partNumber)
                        .mapToLong(Part::getSize)
                        .sum();
                requireFitsInMemory("Multipart upload " + uploadId, otherParts + data.length);
                memoryMultipartStore.get(uploadId).put(storageId, data);
            } else {
                Path partPath = dataRoot.resolve(".multipart").resolve(uploadId).resolve(storageId);
                try {
                    Files.write(partPath, data, StandardOpenOption.CREATE_NEW);
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to write multipart part", e);
                }
            }

            String eTag = computeETag(data);
            Part part = new Part(partNumber, eTag, data.length);
            part.setChecksum(S3Checksum.of(upload.getChecksumAlgorithm(), data));
            part.setStorageId(storageId);
            Part replaced = upload.getParts().put(partNumber, part);
            if (replaced != null) {
                discardPartBytes(uploadId, replaced);
            }
            LOG.debugv("Uploaded part {0} for upload {1} ({2} bytes)", partNumber, uploadId, data.length);
            return part;
        });
    }

    /**
     * Stores one part streamed from {@code body}, checked against {@code checksums}, without holding it
     * in memory in the disk-backed modes. The upload is checked before any of the body is read. The
     * body is staged outside the upload's directory and outside any lock, so parts of one upload still
     * arrive in parallel and a slow client never holds up the bucket's other multipart operations. Only
     * once it has passed its checks is it moved into the upload and its record published, under the
     * upload's lock, so an upload aborted or completed meanwhile fails the part with NoSuchUpload. A
     * body of more than 5 GiB, the most one part holds, fails with EntityTooLarge as soon as it
     * passes that.
     */
    Part storePart(String bucket, String key, String uploadId, int partNumber, InputStream body,
                   UploadChecksums checksums,
                   String sseCustomerAlgorithm, String sseCustomerKey, String sseCustomerKeyMd5) {
        checksums.requireWellFormedContentMd5();
        Long scratchLimit = scratchWriteLimit(bucket, key);
        long[] scratchRemaining = new long[]{-1L};
        ChecksumAlgorithm declared = withMultipartOperationLock(bucket, uploadId, () -> {
            MultipartUpload upload = getMultipartUpload(bucket, key, uploadId);
            if (partNumber < 1 || partNumber > 10000) {
                throw PartRange.invalidPartNumber(Integer.toString(partNumber));
            }
            validateSseCustomerAccess(upload, sseCustomerAlgorithm, sseCustomerKey, sseCustomerKeyMd5);
            if (scratchLimit != null) {
                long otherParts = upload.getParts().values().stream()
                        .filter(part -> part.getPartNumber() != partNumber)
                        .mapToLong(Part::getSize)
                        .sum();
                if (otherParts > scratchLimit) {
                    throw scratchWriteTooLarge(scratchLimit);
                }
                scratchRemaining[0] = scratchLimit - otherParts;
            }
            return upload.getChecksumAlgorithm();
        });
        if (scratchLimit != null) {
            body = limitScratchBody(body, scratchRemaining[0], scratchLimit);
        }
        if (inMemory) {
            byte[] data = readVerified(body, checksums, "Multipart upload " + uploadId, -1, null).data();
            return storePart(bucket, key, uploadId, partNumber, data,
                    sseCustomerAlgorithm, sseCustomerKey, sseCustomerKeyMd5);
        }
        ChecksumAlgorithm algorithm = declared != null ? declared : ChecksumAlgorithm.CRC64NVME;
        DigestingInputStream digests = new DigestingInputStream(body,
                digestAlgorithms(checksums, algorithm), MAX_PART_SIZE);
        Path staged = stageBody(digests);
        try {
            checksums.verify(digests.md5(), digests::checksum);
            verifyChunkedTrailers(body, digests, checksums);
            S3Checksum partChecksum = new S3Checksum();
            partChecksum.setValueFor(algorithm, digests.checksum(algorithm));
            return withMultipartOperationLock(bucket, uploadId, () -> {
                MultipartUpload upload = getMultipartUpload(bucket, key, uploadId);
                String storageId = partNumber + "-" + UUID.randomUUID();
                try {
                    Files.move(staged, dataRoot.resolve(".multipart").resolve(uploadId).resolve(storageId),
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to write multipart part", e);
                }
                Part part = new Part(partNumber, digests.eTag(), digests.size());
                part.setChecksum(partChecksum);
                part.setStorageId(storageId);
                Part replaced = upload.getParts().put(partNumber, part);
                if (replaced != null) {
                    discardPartBytes(uploadId, replaced);
                }
                LOG.debugv("Uploaded part {0} for upload {1} ({2} bytes)", partNumber, uploadId, digests.size());
                return part;
            });
        } finally {
            deleteQuietly(staged, "staged part of an upload that was not stored");
        }
    }

    /**
     * Reads a memory-mode upload body into one array, checked against {@code checksums}, failing
     * with EntityTooLarge once it outgrows the largest array the JDK allocates.
     */
    /** A body read whole, with its ETag and stored checksum taken from the same pass over the bytes. */
    private record VerifiedBody(byte[] data, String eTag, S3Checksum checksum) { }

    private static VerifiedBody readVerified(InputStream body, UploadChecksums checksums, String upload,
                                             long declaredSize, ChecksumAlgorithm computed) {
        // The memory cap is lower than the most S3 takes in one body, so it is the limit here.
        DigestingInputStream digests = new DigestingInputStream(body, digestAlgorithms(checksums, computed),
                Long.MAX_VALUE);
        byte[] data = readWithin(digests, MAX_IN_MEMORY_OBJECT_SIZE, declaredSize,
                readSoFar -> warnTooLargeForMemory(upload, readSoFar));
        checksums.verify(digests.md5(), digests::checksum);
        verifyChunkedTrailers(body, digests, checksums);
        return new VerifiedBody(data, digests.eTag(), computedChecksum(digests, computed));
    }

    /** The full object checksum of {@code computed} from the stream, or null when the client's is stored. */
    private static S3Checksum computedChecksum(DigestingInputStream digests, ChecksumAlgorithm computed) {
        if (computed == null) {
            return null;
        }
        S3Checksum checksum = new S3Checksum();
        checksum.setValueFor(computed, digests.checksum(computed));
        checksum.setChecksumType(ChecksumType.FULL_OBJECT);
        return checksum;
    }

    /**
     * Reads all of {@code body} into one array, failing with EntityTooLarge once it passes
     * {@code maxSize}, after telling {@code tooLarge} how many bytes it had read by then.
     */
    static byte[] readWithin(InputStream body, long maxSize, LongConsumer tooLarge) {
        return readWithin(body, maxSize, -1, tooLarge);
    }

    private static final long MAX_EXACT_READ = 64L * 1024 * 1024;

    /**
     * Like {@link #readWithin(InputStream, long, LongConsumer)}, sizing the array from the length the
     * request declared. A body shorter or longer than declared is still read in full.
     */
    static byte[] readWithin(InputStream body, long maxSize, long declaredSize, LongConsumer tooLarge) {
        if (declaredSize < 0 || declaredSize > maxSize || declaredSize > MAX_EXACT_READ) {
            return readGrowing(body, maxSize, declaredSize, new byte[0], tooLarge);
        }
        byte[] exact = new byte[(int) declaredSize];
        try {
            int filled = body.readNBytes(exact, 0, exact.length);
            if (filled < exact.length) {
                return Arrays.copyOf(exact, filled);
            }
            int extra = body.read();
            if (extra < 0) {
                return exact;
            }
            byte[] prefix = Arrays.copyOf(exact, exact.length + 1);
            prefix[exact.length] = (byte) extra;
            return readGrowing(body, maxSize, declaredSize, prefix, tooLarge);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read the upload body", e);
        }
    }

    private static byte[] readGrowing(InputStream body, long maxSize, long declaredSize, byte[] prefix,
                                      LongConsumer tooLarge) {
        if (prefix.length > maxSize) {
            tooLarge.accept(prefix.length);
            throw entityTooLarge(maxSize);
        }
        int initial = declaredSize >= 0 ? (int) Math.min(declaredSize, 1024 * 1024) : 32;
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(initial, prefix.length));
        out.write(prefix, 0, prefix.length);
        byte[] buffer = new byte[64 * 1024];
        try {
            for (int read = body.read(buffer); read >= 0; read = body.read(buffer)) {
                long readSoFar = (long) out.size() + read;
                if (readSoFar > maxSize) {
                    tooLarge.accept(readSoFar);
                    // The rest of the body is not read, so its whole size is not known to name.
                    throw entityTooLarge(maxSize);
                }
                out.write(buffer, 0, read);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read the upload body", e);
        }
        return out.toByteArray();
    }

    /**
     * Algorithms hashed as a body is read. A trailing checksum is hashed only when
     * {@code x-amz-trailer} named it, which is the only trailer line that is checked.
     */
    private static Set<ChecksumAlgorithm> digestAlgorithms(UploadChecksums checksums, ChecksumAlgorithm stored) {
        Set<ChecksumAlgorithm> algorithms = EnumSet.noneOf(ChecksumAlgorithm.class);
        algorithms.addAll(checksums.algorithms());
        if (stored != null) {
            algorithms.add(stored);
        }
        if (checksums.trailerAlgorithm() != null) {
            algorithms.add(checksums.trailerAlgorithm());
        }
        return algorithms;
    }

    private static void verifyChunkedTrailers(InputStream body, DigestingInputStream digests,
                                              UploadChecksums checksums) {
        if (body instanceof AwsChunkedInputStream chunked) {
            checksums.verifyTrailers(chunked, digests::checksum);
        }
    }

    /**
     * Writes a streamed body to a new file under the staging directory and returns it. The file is
     * deleted if the body fails partway, so on return the caller owns it.
     */
    private Path stageBody(InputStream body) {
        Path staged = dataRoot.resolve(".multipart").resolve(INCOMING_BODIES).resolve(UUID.randomUUID().toString());
        try {
            Files.createDirectories(staged.getParent());
            Files.copy(body, staged);
            return staged;
        } catch (IOException e) {
            deleteQuietly(staged, "partly staged upload body");
            throw new UncheckedIOException("Failed to write the upload body", e);
        } catch (RuntimeException e) {
            deleteQuietly(staged, "partly staged upload body");
            throw e;
        }
    }

    /**
     * Drops the bytes of a part a re-upload replaced, once the new record is published, so no record
     * ever names bytes that changed after it was written.
     */
    private void discardPartBytes(String uploadId, Part replaced) {
        if (inMemory) {
            Map<String, byte[]> memoryParts = memoryMultipartStore.get(uploadId);
            if (memoryParts != null) {
                memoryParts.remove(replaced.getStorageId());
            }
        } else {
            deleteQuietly(dataRoot.resolve(".multipart").resolve(uploadId).resolve(replaced.getStorageId()),
                    "bytes of a multipart part that was uploaded again");
        }
    }

    public String uploadPartCopy(String destBucket, String destKey, String uploadId, int partNumber,
                                  String sourceBucket, String sourceKey, String sourceVersionId,
                                  String copySourceRange) {
        return uploadPartCopy(destBucket, destKey, uploadId, partNumber, sourceBucket, sourceKey,
                sourceVersionId, copySourceRange, SseCustomerHeaders.EMPTY, SseCustomerHeaders.EMPTY);
    }

    public String uploadPartCopy(String destBucket, String destKey, String uploadId, int partNumber,
                                  String sourceBucket, String sourceKey, String sourceVersionId,
                                  String copySourceRange,
                                  SseCustomerHeaders copySourceSseCustomerHeaders,
                                  SseCustomerHeaders sseCustomerHeaders) {
        return uploadPartCopy(destBucket, destKey, uploadId, partNumber, sourceBucket, sourceKey,
                sourceVersionId, copySourceRange, copySourceSseCustomerHeaders, sseCustomerHeaders,
                CopySourceConditions.NONE).part().getETag();
    }

    /** A copied part and the version id of the source object it was copied from, null when the source has none. */
    public record CopiedPart(Part part, String sourceVersionId) { }

    public CopiedPart uploadPartCopy(String destBucket, String destKey, String uploadId, int partNumber,
                                  String sourceBucket, String sourceKey, String sourceVersionId,
                                  String copySourceRange,
                                  SseCustomerHeaders copySourceSseCustomerHeaders,
                                  SseCustomerHeaders sseCustomerHeaders,
                                  CopySourceConditions copySourceConditions) {
        return uploadPartCopy(destBucket, destKey, uploadId, partNumber, sourceBucket, sourceKey, sourceVersionId,
                copySourceRange, copySourceSseCustomerHeaders, sseCustomerHeaders, copySourceConditions, null);
    }

    public CopiedPart uploadPartCopy(String destBucket, String destKey, String uploadId, int partNumber,
                                  String sourceBucket, String sourceKey, String sourceVersionId,
                                  String copySourceRange,
                                  SseCustomerHeaders copySourceSseCustomerHeaders,
                                  SseCustomerHeaders sseCustomerHeaders,
                                  CopySourceConditions copySourceConditions,
                                  S3AccessPoint sourceAccessPoint) {
        // The source is streamed the way GetObject serves it, and only the copied range is read,
        // straight into the part the way a streamed UploadPart body is, so neither the source nor
        // the part has to fit in memory in the disk-backed modes.
        try (ObjectRead read = withAccessPointRoute(sourceAccessPoint,
                () -> openObject(sourceBucket, sourceKey, sourceVersionId))) {
            S3Object source = read.object();
            requireArchivedObjectReadable(source, ARCHIVED_COPY_SOURCE_MESSAGE);
            checkCopySourcePreconditions(source, copySourceConditions);
            validateSseCustomerAccess(source,
                    copySourceSseCustomerHeaders.algorithm(),
                    copySourceSseCustomerHeaders.key(),
                    copySourceSseCustomerHeaders.keyMd5());
            CopySourceRange range = CopySourceRange.parse(copySourceRange, source.getSize());
            if (range.length() > MAX_PART_SIZE) {
                throw entityTooLarge(range.length(), MAX_PART_SIZE);
            }
            Part part = storePart(destBucket, destKey, uploadId, partNumber,
                    new ByteRangeInputStream(read.body(), range.first(), range.length()), UploadChecksums.NONE,
                    sseCustomerHeaders.algorithm(), sseCustomerHeaders.key(), sseCustomerHeaders.keyMd5());
            return new CopiedPart(part, source.getVersionId());
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to close the copy source", e);
        }
    }

    /** An inclusive byte range of a copy source. Offsets are longs, since a source can pass 2 GiB. */
    record CopySourceRange(long first, long last) {

        private static final String HEADER = "x-amz-copy-source-range";
        private static final Pattern FORM = Pattern.compile("bytes=(\\d+)-(\\d+)");

        long length() {
            return last - first + 1;
        }

        /**
         * The range an x-amz-copy-source-range header names, or the whole source when there is no
         * header. The errors are the ones S3 returns, as recorded in LocalStack's AWS-validated
         * snapshot for UploadPartCopy: anything but one {@code bytes=first-last} range with
         * {@code first <= last}, a range that ends past the source, and a range that starts past it.
         */
        static CopySourceRange parse(String header, long sourceSize) {
            if (header == null || header.isBlank()) {
                return new CopySourceRange(0, sourceSize - 1);
            }
            Matcher matcher = FORM.matcher(header);
            if (!matcher.matches()) {
                throw malformed(header);
            }
            long first;
            long last;
            try {
                first = Long.parseLong(matcher.group(1));
                last = Long.parseLong(matcher.group(2));
            } catch (NumberFormatException e) {
                throw malformed(header);
            }
            if (first > last) {
                throw malformed(header);
            }
            // A range whose first byte does not exist starts past the source, the case S3 answers
            // with InvalidRequest; one that only runs over the end names the source size instead.
            if (first >= sourceSize) {
                throw new AwsException("InvalidRequest",
                        "The specified copy range is invalid for the source object size", 400);
            }
            if (last >= sourceSize) {
                throw S3ArgumentRefusals.invalidArgument(
                        "Range specified is not valid for source object of size: " + sourceSize, HEADER, header);
            }
            return new CopySourceRange(first, last);
        }

        private static AwsException malformed(String header) {
            return S3ArgumentRefusals.invalidArgument("The x-amz-copy-source-range value must be of the form"
                    + " bytes=first-last where first and last are the zero-based offsets of the first and last"
                    + " bytes to copy", HEADER, header);
        }
    }

    public S3Object completeMultipartUpload(String bucket, String key, String uploadId, List<Integer> partNumbers,
                                            String checksumType, S3Checksum expectedChecksum) {
        return completeMultipartUpload(bucket, key, uploadId, partNumbers, Map.of(), Map.of(), checksumType,
                expectedChecksum);
    }

    public S3Object completeMultipartUpload(String bucket, String key, String uploadId, List<Integer> partNumbers,
                                            Map<Integer, S3Checksum> partChecksums,
                                            String checksumType, S3Checksum expectedChecksum) {
        return completeMultipartUpload(bucket, key, uploadId, partNumbers, Map.of(), partChecksums, checksumType,
                expectedChecksum);
    }

    public S3Object completeMultipartUpload(String bucket, String key, String uploadId, List<Integer> partNumbers,
                                            Map<Integer, String> partETags, Map<Integer, S3Checksum> partChecksums,
                                            String checksumType, S3Checksum expectedChecksum) {
        return completeMultipartUpload(bucket, key, uploadId, partNumbers, partETags, partChecksums,
                checksumType, expectedChecksum, null);
    }

    public S3Object completeMultipartUpload(String bucket, String key, String uploadId, List<Integer> partNumbers,
                                            Map<Integer, String> partETags, Map<Integer, S3Checksum> partChecksums,
                                            String checksumType, S3Checksum expectedChecksum, Long expectedObjectSize) {
        return completeMultipartUpload(bucket, key, uploadId, partNumbers, partETags, partChecksums,
                checksumType, expectedChecksum, expectedObjectSize, null, null);
    }

    /**
     * {@code ifMatch} and {@code ifNoneMatch} are judged by storeObject under the bucket's monitor,
     * together with the write, so concurrent conditional completions on one key cannot all succeed.
     */
    public S3Object completeMultipartUpload(String bucket, String key, String uploadId, List<Integer> partNumbers,
                                            Map<Integer, String> partETags, Map<Integer, S3Checksum> partChecksums,
                                            String checksumType, S3Checksum expectedChecksum, Long expectedObjectSize,
                                            String ifMatch, String ifNoneMatch) {
        S3Object completed = withMultipartOperationLock(bucket, uploadId, () -> {
            MultipartUpload upload = getMultipartUpload(bucket, key, uploadId);

            ChecksumAlgorithm algorithm = upload.getChecksumAlgorithm() != null ? upload.getChecksumAlgorithm() : ChecksumAlgorithm.CRC64NVME;
            ChecksumType storedChecksumType = upload.getChecksumType() != null ? upload.getChecksumType() : ChecksumType.FULL_OBJECT;

            // Each record is read once, and everything below, the bytes included, follows these records.
            List<Part> parts = new ArrayList<>(partNumbers.size());
            int previousPartNumber = 0;
            for (int num : partNumbers) {
                if (num <= previousPartNumber) {
                    throw new AwsException("InvalidPartOrder",
                            "The list of parts was not in ascending order.", 400);
                }
                previousPartNumber = num;
                Part part = upload.getParts().get(num);
                if (part == null) {
                    throw new AwsException("InvalidPart",
                            "One or more of the specified parts could not be found. Part " + num + " is missing.", 400);
                }
                if (!partETags.isEmpty() && !etagsMatch(part.getETag(), partETags.get(num))) {
                    throw new AwsException("InvalidPart",
                            "One or more of the specified parts could not be found. Part " + num
                                    + " has an invalid ETag.", 400);
                }
                validatePartChecksum(upload.getChecksumAlgorithm(), storedChecksumType, num, part, partChecksums.get(num));
                parts.add(part);
            }

            validateCompleteChecksumType(algorithm, storedChecksumType, ChecksumType.fromWireValue(checksumType));
            long objectSize = parts.stream().mapToLong(Part::getSize).sum();
            if (expectedObjectSize != null && expectedObjectSize != objectSize) {
                throw new AwsException("InvalidRequest", "The provided 'x-amz-mp-object-size' header value "
                        + expectedObjectSize + " does not match what was computed: " + objectSize, 400);
            }
            if (inMemory) {
                requireFitsInMemory("Multipart upload " + uploadId, objectSize);
            }

            // Concatenate parts in order
            try {
                MessageDigest md = Digests.md5Digest();
                for (Part part : parts) {
                    // A part ETag is the MD5 of that part, so the composite hashes it without rehashing the data
                    String partETag = stripSurroundingQuotes(part.getETag());
                    md.update(HexFormat.of().parseHex(partETag));
                }

                // Composite ETag: MD5 of concatenated part MD5s, suffixed with part count
                String compositeETag = "\"" + bytesToHex(md.digest()) + "-" + partNumbers.size() + "\"";

                // Both checksum types come from the stored part checksums, so a mismatch is rejected
                // before any part is read.
                List<Part> completedParts = Part.copyAll(parts);
                S3Checksum checksum = storedChecksumType == ChecksumType.COMPOSITE
                        ? S3Checksum.composite(algorithm, completedParts.stream()
                                .map(part -> part.getChecksum().valueFor(algorithm)).toList())
                        : S3Checksum.fullObject(algorithm, completedParts);
                if (expectedChecksum != null && expectedChecksum.hasAnyValue()) {
                    validateExpectedChecksum(checksum, expectedChecksum);
                }

                for (int index = 0; index < parts.size() - 1; index++) {
                    Part part = parts.get(index);
                    if (part.getSize() < MIN_PART_SIZE) {
                        throw entityTooSmall(part.getSize(), MIN_PART_SIZE, part.getPartNumber(),
                                stripSurroundingQuotes(part.getETag()));
                    }
                }

                ObjectBody body = inMemory
                        ? new BytesBody(concatenateParts(uploadId, parts))
                        : assembleParts(uploadId, parts);
                S3Object object;
                try {
                    object = storeObject(bucket, key, body, upload.getContentType(), upload.getMetadata(),
                            checksum, completedParts,
                            new PutObjectOptions()
                                    .withStorageClass(upload.getStorageClass())
                                    .withContentDisposition(upload.getContentDisposition())
                                    .withContentEncoding(upload.getContentEncoding())
                                    .withCacheControl(upload.getCacheControl())
                                    .withWebsiteRedirectLocation(upload.getWebsiteRedirectLocation())
                                    .withServerSideEncryption(upload.effectiveServerSideEncryption())
                                    .withSseKmsKeyId(upload.effectiveSseKmsKeyId())
                                    .withBucketKeyEnabled(upload.isBucketKeyEnabled())
                                    .withSseKmsEncryptionContext(upload.getSseKmsEncryptionContext())
                                    .withAcl(upload.getAcl())
                                    .withGrantRead(upload.getGrantRead())
                                    .withGrantWrite(upload.getGrantWrite())
                                    .withGrantFullControl(upload.getGrantFullControl())
                                    .withGrantReadAcp(upload.getGrantReadAcp())
                                    .withGrantWriteAcp(upload.getGrantWriteAcp())
                                    .withObjectLockMode(upload.getObjectLockMode())
                                    .withRetainUntilDate(upload.getRetainUntilDate())
                                    .withLegalHoldStatus(upload.getLegalHoldStatus())
                                    .withTagging(upload.getTagging())
                                    .withIfMatch(ifMatch)
                                    .withIfNoneMatch(ifNoneMatch),
                            compositeETag,
                            upload.getInitiatorAccountId() != null ? upload.getInitiatorAccountId() : ownerId());
                } finally {
                    // A stored body was moved away, so this only removes the file of a failed store and
                    // leaves the parts in place for a retry or an abort.
                    if (body instanceof AssembledBody assembled) {
                        deleteQuietly(assembled.file(), "assembled multipart object that was not stored");
                    }
                }
                if (upload.getSseCustomerAlgorithm() != null) {
                    object.setSseCustomerAlgorithm(upload.getSseCustomerAlgorithm());
                    object.setSseCustomerKeyMd5(upload.getSseCustomerKeyMd5());
                    // Encrypted with the customer's key, not the bucket default the store applied.
                    object.setServerSideEncryption(null);
                    object.setSseKmsKeyId(null);
                }
                String bucketOwnerAccount = resolveBucketEntry(bucket)
                        .map(AccountAwareStorageBackend.OwnedEntry::account)
                        .orElseThrow(() -> noSuchBucket());
                putObjectMetadataForAccount(bucketOwnerAccount, bucket, key, object);

                // Cleanup
                cleanupMultipart(uploadId);
                LOG.infov("Completed multipart upload: {0}/{1}, uploadId={2}, parts={3}",
                        bucket, key, uploadId, partNumbers.size());
                return object;
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to read multipart parts", e);
            }
        });
        fireNotifications(bucket, key, "ObjectCreated:CompleteMultipartUpload", completed);
        return completed;
    }

    /**
     * Rejects an upload that memory mode could not hold in one byte array, with the error S3 gives an
     * object over its size limit, naming the upload's size and the most memory mode holds, so it fails
     * at the part that crosses the limit instead of running the heap out of memory or overflowing the
     * array size at completion.
     */
    private static void requireFitsInMemory(String upload, long uploadSize) {
        if (uploadSize > MAX_IN_MEMORY_OBJECT_SIZE) {
            warnTooLargeForMemory(upload, uploadSize);
            throw entityTooLarge(uploadSize, MAX_IN_MEMORY_OBJECT_SIZE);
        }
    }

    private static void warnTooLargeForMemory(String upload, long uploadSize) {
        LOG.warnv("{0} would hold {1} bytes, over the {2} an object can have in memory storage mode; set FLOCI_STORAGE_SERVICES_S3_MODE=persistent for larger objects",
                upload, uploadSize, MAX_IN_MEMORY_OBJECT_SIZE);
    }

    /**
     * Copies the in-memory bytes of {@code parts}, in order, into one array sized to the total
     * upload. The total is measured on the arrays being copied, so it holds whatever the records say.
     */
    private byte[] concatenateParts(String uploadId, List<Part> parts) {
        Map<String, byte[]> memoryParts = memoryMultipartStore.getOrDefault(uploadId, Map.of());
        byte[][] partData = new byte[parts.size()][];
        long totalSize = 0;
        for (int i = 0; i < parts.size(); i++) {
            partData[i] = memoryParts.get(parts.get(i).getStorageId());
            if (partData[i] == null) {
                throw missingPartData(parts.get(i));
            }
            totalSize += partData[i].length;
        }
        requireFitsInMemory("Multipart upload " + uploadId, totalSize);
        byte[] allData = new byte[(int) totalSize];
        int offset = 0;
        for (byte[] part : partData) {
            System.arraycopy(part, 0, allData, offset, part.length);
            offset += part.length;
        }
        return allData;
    }

    /**
     * Copies the part files, in order, into one file in the upload's directory for storeObject to
     * move into place. The copy runs file to file, so the object never passes through the heap
     * whatever its size, and it happens before the bucket lock is taken. The file name is unique
     * per call, so two Completes racing on one upload never write the same file.
     */
    private AssembledBody assembleParts(String uploadId, List<Part> parts) throws IOException {
        Path partsDir = dataRoot.resolve(".multipart").resolve(uploadId);
        Path assembled = partsDir.resolve("assembled-" + UUID.randomUUID());
        long totalSize = 0;
        try (FileChannel out = FileChannel.open(assembled, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            for (Part part : parts) {
                try {
                    appendPart(partsDir.resolve(part.getStorageId()), part, out);
                } catch (NoSuchFileException e) {
                    throw missingPartData(part);
                }
                totalSize += part.getSize();
            }
        } catch (IOException | RuntimeException e) {
            deleteQuietly(assembled, "partially assembled multipart object");
            throw e;
        }
        return new AssembledBody(assembled, totalSize);
    }

    /**
     * Appends part {@code part} from {@code partFile} to {@code out}, failing if the file does not
     * hold the size recorded for the part: the ETag and checksum the object is stored with were
     * built from that record.
     */
    static void appendPart(Path partFile, Part part, FileChannel out) throws IOException {
        long size = part.getSize();
        try (FileChannel in = FileChannel.open(partFile, StandardOpenOption.READ)) {
            long position = 0;
            while (position < size) {
                long transferred = in.transferTo(position, size - position, out);
                if (transferred <= 0) {
                    break;
                }
                position += transferred;
            }
            if (position != size || in.size() != size) {
                throw new IOException("Part " + part.getPartNumber() + " changed size during assembly");
            }
        }
    }

    /** A part whose record names bytes that are no longer stored. */
    private static AwsException missingPartData(Part part) {
        return new AwsException("InvalidPart", "One or more of the specified parts could not be found. Part "
                + part.getPartNumber() + " has no stored data.", 400);
    }

    private boolean etagsMatch(String storedETag, String submittedETag) {
        return stripSurroundingQuotes(storedETag).equals(stripSurroundingQuotes(submittedETag));
    }

    private String stripSurroundingQuotes(String eTag) {
        if (eTag == null) {
            return null;
        }
        if (eTag.length() >= 2 && eTag.startsWith("\"") && eTag.endsWith("\"")) {
            return eTag.substring(1, eTag.length() - 1);
        }
        return eTag;
    }

    public void abortMultipartUpload(String bucket, String key, String uploadId) {
        withMultipartOperationLock(bucket, uploadId, () -> {
            getMultipartUpload(bucket, key, uploadId);
            cleanupMultipart(uploadId);
            LOG.infov("Aborted multipart upload: {0}/{1}, uploadId={2}", bucket, key, uploadId);
        });
    }

    public List<MultipartUpload> listMultipartUploads(String bucket) {
        ensureBucketExists(bucket);
        String ownerAccountId = getBucketOwnerAccountId(bucket);
        return multipartUploads.values().stream()
                .filter(u -> u.getBucket().equals(bucket)
                        && (u.getOwnerAccountId() == null || ownerAccountId.equals(u.getOwnerAccountId())))
                .toList();
    }

    public record MultipartListingEntry(String key, MultipartUpload upload) {}

    public record ListMultipartUploadsResult(List<MultipartListingEntry> entries, boolean isTruncated,
                                             String nextKeyMarker, String nextUploadIdMarker) {}

    public ListMultipartUploadsResult listMultipartUploads(String bucket, String prefix, String delimiter,
                                                           String keyMarker, String uploadIdMarker, int max) {
        List<MultipartUpload> uploads = listMultipartUploads(bucket).stream()
                .filter(upload -> prefix == null || upload.getKey().startsWith(prefix)).toList();
        DelimiterGroups<MultipartUpload> groups = groupByDelimiter(uploads, prefix, delimiter, MultipartUpload::getKey);
        List<MultipartListingEntry> entries = new ArrayList<>();
        groups.direct().forEach(upload -> entries.add(new MultipartListingEntry(upload.getKey(), upload)));
        groups.commonPrefixes().forEach(key -> entries.add(new MultipartListingEntry(key, null)));
        Comparator<MultipartListingEntry> order = Comparator
                .comparing(MultipartListingEntry::key, S3Service::compareMultipartKeys)
                .thenComparing(entry -> entry.upload() == null ? Instant.MIN : entry.upload().getInitiated())
                .thenComparing(entry -> entry.upload() == null ? "" : entry.upload().getUploadId());
        entries.sort(order);
        MultipartListingEntry markedUpload = entries.stream()
                .filter(entry -> entry.upload() != null && entry.key().equals(keyMarker)
                        && entry.upload().getUploadId().equals(uploadIdMarker))
                .findFirst().orElse(null);
        MultipartPosition removedMarker = uploadIdMarker == null ? null : removedMultipartPositions.get(uploadIdMarker);
        if (removedMarker != null && (!removedMarker.bucket().equals(bucket)
                || !removedMarker.key().equals(keyMarker)
                || !Objects.equals(removedMarker.ownerAccountId(), getBucketOwnerAccountId(bucket)))) {
            removedMarker = null;
        }
        Instant markerInitiated = markedUpload != null ? markedUpload.upload().getInitiated()
                : removedMarker != null ? removedMarker.initiated() : multipartMarkerInitiated(uploadIdMarker);
        List<MultipartListingEntry> remaining = entries.stream().filter(entry -> {
            if (keyMarker == null) {
                return true;
            }
            int comparison = compareMultipartKeys(entry.key(), keyMarker);
            return comparison > 0 || (comparison == 0 && uploadIdMarker != null && entry.upload() != null
                    && (markerInitiated != null
                            ? entry.upload().getInitiated().isAfter(markerInitiated)
                                || (entry.upload().getInitiated().equals(markerInitiated)
                                    && entry.upload().getUploadId().compareTo(uploadIdMarker) > 0)
                            : entry.upload().getUploadId().compareTo(uploadIdMarker) > 0));
        }).toList();
        boolean truncated = max > 0 && remaining.size() > max;
        List<MultipartListingEntry> page = remaining.subList(0, Math.min(max, remaining.size()));
        MultipartListingEntry last = truncated ? page.getLast() : null;
        return new ListMultipartUploadsResult(page, truncated, last == null ? null : last.key(),
                last == null ? null : last.upload() == null ? "" : last.upload().getUploadId());
    }

    // UUIDv8 custom fields retain the exact initiation time without changing the opaque UUID wire shape.
    // This lets pagination survive history eviction. The remaining 54 bits are random.
    private static String orderedMultipartUploadId(Instant initiated, String randomId) {
        int subMillisecondNanos = initiated.getNano() % 1_000_000;
        long most = (initiated.toEpochMilli() << 16) | 0x8000L | (subMillisecondNanos >>> 8);
        long least = 0x8000_0000_0000_0000L | ((long) (subMillisecondNanos & 0xff) << 54)
                | (UUID.fromString(randomId).getLeastSignificantBits() & 0x003f_ffff_ffff_ffffL);
        return new UUID(most, least).toString();
    }

    private static Instant multipartMarkerInitiated(String uploadId) {
        if (uploadId == null) {
            return null;
        }
        try {
            UUID id = UUID.fromString(uploadId);
            if (id.version() != 8 || id.variant() != 2) {
                return null;
            }
            int subMillisecondNanos = (int) (((id.getMostSignificantBits() & 0xfff) << 8)
                    | ((id.getLeastSignificantBits() >>> 54) & 0xff));
            if (subMillisecondNanos >= 1_000_000) {
                return null;
            }
            return Instant.ofEpochMilli(id.getMostSignificantBits() >>> 16).plusNanos(subMillisecondNanos);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static int compareMultipartKeys(String left, String right) {
        return Arrays.compareUnsigned(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }

    public MultipartUpload listParts(String bucket, String key, String uploadId) {
        return getMultipartUpload(bucket, key, uploadId);
    }

    /**
     * A KMS key an object, an upload or a write names, as it names it ({@code name}: a key id, an alias or an ARN),
     * with the account a name that is no ARN is read in, null for the caller's, the Region of the bucket it encrypts
     * in, and the bucket and the key of the object it encrypts, whose ARN, or the bucket's under an S3 Bucket Key
     * ({@code bucketKey}), is the encryption context S3 sends with it, beside the pairs the object's write provided
     * ({@code context}, null for none).
     */
    public record NamedKmsKey(String name, String account, String region, String bucket, String key,
                              boolean bucketKey, Map<String, String> context) {
    }

    /**
     * The KMS key an object written to {@code bucketName} with the encryption headers {@code serverSideEncryption} and
     * {@code sseKmsKeyId} is encrypted with, as a write applies them: theirs, else, for a write naming neither an
     * encryption nor a customer-provided key ({@code customerKey}), the bucket's default. Either is read in the
     * caller's account, as the {@code PutBucketEncryption} reference says of a default ("If you use a KMS key alias
     * instead, then AWS KMS resolves the key within the requester's account."), and a write using KMS under neither
     * naming a key is encrypted with the key the generated table gives ({@link ObjectEncryption#kmsKeyName()}: the
     * AWS managed key "from the uploading account"). Null for a write under no KMS key (SSE-S3, SSE-C), one whose
     * encryption the write refuses, or a bucket S3 does not hold, which the write reports. The write's S3 Bucket Key
     * choice ({@code bucketKey}, null for none) and the encryption context pairs it provides ({@code context}) are
     * applied as the write applies them.
     */
    public NamedKmsKey creationKmsKey(String bucketName, String key, String serverSideEncryption, String sseKmsKeyId,
                                      boolean customerKey, Boolean bucketKey, Map<String, String> context) {
        Optional<Bucket> bucket = resolveBucket(bucketName);
        if (bucket.isEmpty()) {
            return null;
        }
        String algorithm;
        try {
            algorithm = normalizeServerSideEncryption(serverSideEncryption);
        } catch (AwsException ignored) {
            // The write refuses the encryption itself.
            return null;
        }
        ObjectEncryption encryption = algorithm == null && !customerKey ? defaultEncryption(bucket.get())
                : new ObjectEncryption(algorithm, sseKmsKeyId);
        String name = encryption.kmsKeyName();
        return name == null ? null
                : new NamedKmsKey(name, null, findBucketRegion(bucketName).orElse(null), bucketName, key,
                usesBucketKey(bucket.get(), encryption, bucketKey), keptEncryptionContext(encryption, context));
    }

    /**
     * The body of the request S3 sends KMS for {@code key}: the encryption context the generated table gives
     * ({@link IamAuthorizedActions.ForwardedContext}), one pair holding the ARN of the object {@code key} encrypts or
     * of its bucket, as the object uses an S3 Bucket Key or not, after the pairs its write provided where the table
     * says S3 sends them; null where the table gives none. A provided pair whose key is S3's own in another case is
     * left out: a condition key is read without regard to case, and S3's pair is the one it appends.
     */
    public ObjectNode forwardedKmsRequest(IamAuthorizedActions.ForwardedContext context, NamedKmsKey key) {
        if (context == null) {
            return null;
        }
        String partition = bucketPartition(key.bucket());
        String arn = "object".equals(context.arn(key.bucketKey()))
                ? S3ResourceArns.object(partition, key.bucket(), key.key())
                : S3ResourceArns.bucket(partition, key.bucket());
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        ObjectNode pairs = request.putObject(context.member());
        if (context.provided() && key.context() != null) {
            for (Map.Entry<String, String> pair : key.context().entrySet()) {
                if (!pair.getKey().equalsIgnoreCase(context.key())) {
                    pairs.put(pair.getKey(), pair.getValue());
                }
            }
        }
        pairs.put(context.key(), arn);
        return request;
    }

    /**
     * The KMS key {@code object} is encrypted with, as it recorded it, else, for one using KMS and naming none, the
     * key the generated table gives ({@link ObjectEncryption#kmsKeyName()}), read in the account that wrote it, as the
     * write read it ({@link #creationKmsKey}): "the AWS managed key (aws/s3) from the uploading account is used for
     * encryption and required for decryption". An object recorded before its writer was is read in its owner's
     * account. Null for a delete marker or one under no KMS key.
     */
    public NamedKmsKey objectKmsKey(S3Object object) {
        String name = object.isDeleteMarker() ? null
                : new ObjectEncryption(object.getServerSideEncryption(), object.getSseKmsKeyId()).kmsKeyName();
        return name == null ? null : new NamedKmsKey(name, object.getUploadingAccountId() != null
                ? object.getUploadingAccountId() : object.getOwnerAccountId(),
                findBucketRegion(object.getBucketName()).orElse(null), object.getBucketName(), object.getKey(),
                object.isBucketKeyEnabled(), object.getSseKmsEncryptionContext());
    }

    /**
     * The KMS key the version {@code versionId} names of {@code bucketName}'s {@code key}, or its current version, is
     * encrypted with ({@link #objectKmsKey(S3Object)}); null as well for an object S3 does not hold, which the request
     * reading it reports.
     */
    public NamedKmsKey objectKmsKey(String bucketName, String key, String versionId) {
        try {
            return objectKmsKey(getStoredObject(bucketName, key, versionId));
        } catch (AwsException ignored) {
            // The request reports the object missing.
            return null;
        }
    }

    /**
     * The KMS key an upload's parts and the object it completes are encrypted with, as it recorded it when created
     * (the one its request named, else the bucket's default, else, using KMS, the key the generated table gives:
     * {@link ObjectEncryption#kmsKeyName()}), read in its initiator's account, as {@link #creationKmsKey} reads it;
     * null for one under no KMS key, or an upload S3 does not hold, which the request reports.
     */
    public NamedKmsKey uploadKmsKey(String bucket, String key, String uploadId) {
        MultipartUpload upload;
        try {
            upload = getMultipartUpload(bucket, key, uploadId);
        } catch (AwsException ignored) {
            // The request reports the upload missing.
            return null;
        }
        String name = new ObjectEncryption(upload.effectiveServerSideEncryption(), upload.effectiveSseKmsKeyId())
                .kmsKeyName();
        return name == null ? null
                : new NamedKmsKey(name, upload.getInitiatorAccountId(), findBucketRegion(bucket).orElse(null), bucket,
                key, upload.isBucketKeyEnabled(), upload.getSseKmsEncryptionContext());
    }

    /**
     * The encryption condition keys of an upload's parts and completion: what it recorded when created, read as the
     * request condition key table reads the headers of {@code entry}, the operation that created it
     * ({@link IamConditionContextResolver#uploadEntry}), from those S3 answers its encryption in
     * ({@link #uploadEncryptionHeaders}).
     */
    public Map<String, List<String>> multipartEncryptionConditions(String entry, String bucket, String key,
                                                                   String uploadId) {
        return multipartEncryptionConditions(entry, bucket, key, uploadId, (conditions, account, region) -> conditions);
    }

    /**
     * {@link #multipartEncryptionConditions(String, String, String, String)} as {@code reading} reads them where S3
     * reads a KMS key the upload names ({@link #uploadKmsKey}): in the account of the upload's initiator, null where it
     * recorded none, and the bucket's Region.
     */
    public Map<String, List<String>> multipartEncryptionConditions(String entry, String bucket, String key,
                                                                   String uploadId, KmsKeyConditionsReading reading) {
        MultipartUpload upload = getMultipartUpload(bucket, key, uploadId);
        return reading.read(IamConditionContextResolver.headerConditions(entry, false,
                uploadEncryptionHeaders(upload)::get), upload.getInitiatorAccountId(),
                findBucketRegion(bucket).orElse(null));
    }

    /**
     * The headers S3 answers the encryption an upload recorded when it was created in, each with its value: the
     * encryption it asked for, or the bucket's default when it asked for none, and the KMS key it names. An upload
     * recording none answers neither.
     */
    static Map<String, String> uploadEncryptionHeaders(MultipartUpload upload) {
        return encryptionHeaders(upload.effectiveServerSideEncryption(), upload.effectiveSseKmsKeyId());
    }

    /**
     * The headers a write sends for its encryption, each with its value: the encryption {@code serverSideEncryption}
     * asks for and the KMS key {@code sseKmsKeyId} names, neither where null. What a service writing an object for
     * its caller offers the request condition key table, as a signed write's headers are.
     */
    public static Map<String, String> encryptionHeaders(String serverSideEncryption, String sseKmsKeyId) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (serverSideEncryption != null) {
            headers.put("x-amz-server-side-encryption", serverSideEncryption);
        }
        if (sseKmsKeyId != null) {
            headers.put("x-amz-server-side-encryption-aws-kms-key-id", sseKmsKeyId);
        }
        return headers;
    }

    /**
     * The keys among {@code keys} of what an upload recorded when created ({@link #multipartEncryptionConditions}), as
     * {@code reading} reads them: those the request condition key table gives a part or a completion
     * ({@link IamConditionContextResolver#uploadKeys}); null where {@code reading} reads none. Throws
     * {@code NoSuchUpload} for an upload not held.
     */
    public Map<String, List<String>> uploadConditions(String operation, List<String> keys, String bucket, String key,
                                                      String uploadId, KmsKeyConditionsReading reading) {
        Map<String, List<String>> recorded = multipartEncryptionConditions(
                IamConditionContextResolver.uploadEntry(operation), bucket, key, uploadId, reading);
        if (recorded == null) {
            return null;
        }
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        recorded.forEach((name, values) -> {
            if (keys.contains(name)) {
                conditions.put(name, values);
            }
        });
        return conditions;
    }

    /**
     * Encryption condition keys as a request's policies read them, a KMS key they name read in {@code account} and
     * {@code region}, where S3 reads it.
     */
    @FunctionalInterface
    public interface KmsKeyConditionsReading {
        Map<String, List<String>> read(Map<String, List<String>> conditions, String account, String region);
    }

    /**
     * Checks a part, a part copy or a completion against the bucket policy, with the keys the request condition key
     * table gives {@code operation} from what its upload recorded ({@link IamConditionContextResolver#uploadKeys}: a
     * part's and a completion's encryption, as measured on AWS), as the reading {@code readings} gives the operation,
     * as {@code <namespace>:<Operation>}, reads them where S3 reads the upload's KMS key: the table's reading of them
     * ({@link IamConditionContextResolver#uploadKeysReading}). An upload not held is
     * answered before the policy where the table gives that answer ({@link IamConditionContextResolver#uploadNotHeld}),
     * and otherwise offers no keys.
     */
    void authorizeMultipartWrite(String operation, String bucket, String key, String uploadId,
                                 RequestAuthorization authorization,
                                 Function<String, KmsKeyConditionsReading> readings) {
        if (!checksAccess(authorization)) {
            return;
        }
        authorizeSignedRequest(authorization);
        String routed = "s3:" + operation;
        String action = S3ObjectActions.forOperation(operation);
        List<String> keys = IamConditionContextResolver.uploadKeys(routed, action);
        Map<String, List<String>> conditions = null;
        if (!keys.isEmpty()) {
            try {
                conditions = uploadConditions(routed, keys, bucket, key, uploadId, readings.apply(routed));
            } catch (AwsException expected) {
                // uploadConditions throws only NoSuchUpload, for an upload not held, which has no record to offer
                // keys from: the request is answered so before the policy where the table gives that answer, and is
                // otherwise checked with none of the keys, as the filter checks it.
                if (expected.getErrorCode().equals(IamConditionContextResolver.uploadNotHeld(routed))) {
                    throw expected;
                }
            }
        }
        authorizeObjectWrite(bucket, key, null, action, authorization, conditions);
    }

    public MultipartUpload getMultipartUpload(String bucket, String key, String uploadId) {
        MultipartUpload upload = multipartUploads.get(uploadId);
        if (upload == null || !upload.getBucket().equals(bucket) || !upload.getKey().equals(key)
                || (upload.getOwnerAccountId() != null
                        && !upload.getOwnerAccountId().equals(getBucketOwnerAccountId(bucket)))) {
            throw new AwsException("NoSuchUpload",
                    "The specified upload does not exist. The upload ID may be invalid, or the upload may have been aborted or completed.", 404);
        }
        return upload;
    }

    // --- Notification Configuration ---

    public void putBucketNotificationConfiguration(String bucketName, NotificationConfiguration config) {
        putBucketNotificationConfiguration(bucketName, config, false);
    }

    public void putBucketNotificationConfiguration(String bucketName, NotificationConfiguration config,
                                                   boolean skipDestinationValidation) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());

        List<NotificationDestination> destinations = notificationDestinations(config);
        if (!skipDestinationValidation) {
            String bucketArn = notificationBucketArn(bucketName, listedBucketRegion(bucket));
            String owner = ownerId();
            List<DestinationFailure> failures = new ArrayList<>();
            for (NotificationDestination destination : destinations) {
                boolean exists = notificationDestinationExists(destination);
                if (!exists || !mayDeliverNotification(destination.service(), destination.arn(), bucketArn, owner)) {
                    failures.add(destinationFailure(destination, exists));
                }
            }
            if (!failures.isEmpty()) {
                throw invalidNotificationDestinations(failures);
            }

            String testEvent = s3TestEvent(bucketName);
            for (NotificationDestination destination : destinations) {
                try {
                    if (!destination.accountId().equals(owner)
                            && ("sns".equals(destination.service())
                                    || enforceIam && "sqs".equals(destination.service()))) {
                        // SNS publish still resolves topics in the caller's account.
                        continue;
                    }
                    if ("sqs".equals(destination.service())) {
                        sqsService.sendMessage(sqsUrlFromArn(destination.arn()), testEvent, null,
                                destination.region());
                    } else if ("sns".equals(destination.service())) {
                        snsService.publish(destination.arn(), null, testEvent, "Amazon S3 Notification",
                                destination.region());
                    }
                } catch (AwsException e) {
                    failures.add(new DestinationFailure(destination, e.getMessage()));
                }
            }
            if (!failures.isEmpty()) {
                throw invalidNotificationDestinations(failures);
            }
        }

        synchronized (bucket) {
            requireSameRecord(bucketName, bucket);
            bucket.setNotificationConfiguration(config);
            bucketStore.put(bucketName, bucket);
        }
        LOG.infov("Set notification configuration for bucket: {0}", bucketName);
    }

    private record NotificationDestination(String arn, String service, String region, String accountId) {}

    private record DestinationFailure(NotificationDestination destination, String reason) {}

    private static List<NotificationDestination> notificationDestinations(NotificationConfiguration config) {
        List<NotificationDestination> destinations = new ArrayList<>();
        for (QueueNotification queue : config.getQueueConfigurations()) {
            destinations.add(notificationDestination(queue.queueArn(), "Queue", "sqs"));
        }
        for (TopicNotification topic : config.getTopicConfigurations()) {
            destinations.add(notificationDestination(topic.topicArn(), "Topic", "sns"));
        }
        for (LambdaNotification lambda : config.getLambdaFunctionConfigurations()) {
            destinations.add(notificationDestination(lambda.functionArn(), "CloudFunction", "lambda"));
        }
        return destinations;
    }

    private static NotificationDestination notificationDestination(String arn, String argumentName,
                                                                   String service) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException e) {
            throw invalidNotificationArn(arn, argumentName);
        }
        boolean validResource = switch (service) {
            case "sqs" -> AwsArnShapes.isSqsQueueName(parsed.resource());
            case "sns" -> parsed.resource().matches("[A-Za-z0-9_-]{1,256}")
                    || parsed.resource().matches("[A-Za-z0-9_-]{1,251}\\.fifo");
            case "lambda" -> parsed.resource().matches(
                    "function:[A-Za-z0-9_-]{1,64}(?::[A-Za-z0-9_$-]{1,128})?");
            default -> false;
        };
        if (!parsed.partition().matches(AwsArnUtils.PARTITION_REGEX)
                || !parsed.service().equals(service)
                || !parsed.region().matches("[a-z0-9-]+")
                || !parsed.accountId().matches("[0-9]{12}")
                || !validResource
                || AwsRegions.isRegionId(parsed.region())
                        && !parsed.partition().equals(AwsRegions.partitionFor(parsed.region()))) {
            throw invalidNotificationArn(arn, argumentName);
        }
        return new NotificationDestination(arn, service, parsed.region(), parsed.accountId());
    }

    private static AwsException invalidNotificationArn(String arn, String argumentName) {
        return S3ArgumentRefusals.invalidArgument("The ARN could not be parsed", argumentName, arn);
    }

    private boolean notificationDestinationExists(NotificationDestination destination) {
        return switch (destination.service()) {
            case "sqs" -> sqsService != null
                    && sqsService.queueExists(sqsUrlFromArn(destination.arn()), destination.region());
            case "sns" -> snsService != null && snsService.topicExists(destination.arn(), destination.region());
            case "lambda" -> lambdaNotificationDestinationExists(destination);
            default -> false;
        };
    }

    private boolean lambdaNotificationDestinationExists(NotificationDestination destination) {
        LambdaService service = resolveLambdaService();
        if (service == null) {
            return false;
        }
        try {
            LambdaFunction function = service.getFunction(destination.region(), destination.arn(), null);
            return destination.accountId().equals(AwsArnUtils.accountOrDefault(function.getFunctionArn(), null));
        } catch (AwsException e) {
            LOG.debugv("Lambda notification destination {0} is unavailable: {1} ({2})",
                    destination.arn(), e.getErrorCode(), e.getMessage());
            return false;
        }
    }

    private static DestinationFailure destinationFailure(NotificationDestination destination, boolean exists) {
        String reason = switch (destination.service()) {
            case "sqs", "sns" -> {
                String type = "sqs".equals(destination.service()) ? "queue" : "topic";
                yield exists
                        ? "Permissions on the destination " + type + " do not allow S3 to publish notifications from this bucket"
                        : "The destination " + type + " does not exist";
            }
            case "lambda" -> "Not authorized to invoke function [" + destination.arn() + "]";
            default -> "The destination does not exist";
        };
        return new DestinationFailure(destination, reason);
    }

    private static AwsException invalidNotificationDestinations(List<DestinationFailure> failures) {
        Map<String, Object> details = new LinkedHashMap<>();
        for (int index = 0; index < failures.size(); index++) {
            DestinationFailure failure = failures.get(index);
            NotificationDestination destination = failure.destination();
            String argument = "lambda".equals(destination.service())
                    ? destination.arn() + ", null" : destination.arn();
            details.put("ArgumentName" + (index + 1), argument);
            details.put("ArgumentValue" + (index + 1), failure.reason());
        }
        return new AwsException("InvalidArgument",
                "Unable to validate the following destination configurations", 400, details);
    }

    private String s3TestEvent(String bucketName) {
        ObjectNode event = objectMapper.createObjectNode();
        event.put("Service", "Amazon S3");
        event.put("Event", "s3:TestEvent");
        event.put("Time", Instant.now().toString());
        event.put("Bucket", bucketName);
        event.put("RequestId", UUID.randomUUID().toString());
        event.put("HostId", UUID.randomUUID().toString());
        return event.toString();
    }

    public NotificationConfiguration getBucketNotificationConfiguration(String bucketName) {
        Bucket bucket = resolveBucket(bucketName)
                .orElseThrow(() -> noSuchBucket());
        NotificationConfiguration config = bucket.getNotificationConfiguration();
        return config != null ? config : new NotificationConfiguration();
    }

    // ──────────────────────────── Policy, CORS, Lifecycle, ACL ────────────────────────────

    public record BucketPolicyInfo(String policy, String ownerAccountId) {}

    public Optional<BucketPolicyInfo> findBucketPolicyInfo(String bucketName) {
        return resolveBucketEntry(bucketName)
                .map(entry -> new BucketPolicyInfo(shownPolicy(entry.value()), entry.account()));
    }

    /**
     * The policy of the bucket a control-plane tagging ARN names, in the account the ARN names:
     * the same bucket {@link #getBucketTaggingForAccount} reads the tags of, so a bucket policy
     * denying the control actions reaches the bucket the handler acts on. The calling account
     * keeps {@link #findBucketPolicyInfo}'s resolution, which spans partitions under the global
     * bucket namespace.
     */
    public Optional<BucketPolicyInfo> findBucketPolicyInfoForAccount(String accountId, String bucketName) {
        return resolveBucketEntryForAccount(accountId, bucketName)
                .map(entry -> new BucketPolicyInfo(shownPolicy(entry.value()), entry.account()));
    }

    /** The bucket {@link #findBucketPolicyInfoForAccount} reads the policy of. */
    private Optional<AccountAwareStorageBackend.OwnedEntry<Bucket>> resolveBucketEntryForAccount(
            String accountId, String bucketName) {
        String account = namedAccount(accountId);
        AccountAwareStorageBackend<Bucket> aware = accountAwareBucketStore();
        if (account.equals(ownerId()) || aware == null) {
            return resolveBucketEntry(bucketName);
        }
        return aware.getForAccount(account, bucketName)
                .map(bucket -> new AccountAwareStorageBackend.OwnedEntry<>(account, bucket));
    }

    public Optional<String> findBucketPolicy(String bucketName) {
        return findBucketPolicyInfo(bucketName)
                .map(BucketPolicyInfo::policy)
                .filter(policy -> !policy.isBlank());
    }

    public String getBucketPolicy(String bucketName) {
        Bucket bucket = resolveBucket(bucketName)
                .orElseThrow(() -> noSuchBucket());
        if (bucket.getPolicy() == null) {
            throw new AwsException("NoSuchBucketPolicy", "The bucket policy does not exist", 404);
        }
        return shownPolicy(bucket);
    }

    /** Returns whether the bucket policy grants public access according to S3 policy-status rules. */
    public boolean isBucketPolicyPublic(String bucketName) {
        return S3PublicAccessEvaluator.policyIsPublic(objectMapper, getBucketPolicy(bucketName));
    }

    /**
     * Checks in the order AWS does: a missing bucket, then a policy that breaks the grammar
     * ({@code MalformedPolicy}, see {@link S3BucketPolicyValidator}), then {@code BlockPublicPolicy},
     * which rejects a bucket policy that grants public access. As on AWS that check runs whoever the
     * caller is, so it does not sit behind {@code enforce-auth}, and it leaves an already-stored
     * public policy alone: the setting blocks the write, not the read.
     */
    public void putBucketPolicy(String operation, String bucketName, String policy) {
        putBucketPolicy(operation, bucketName, policy, null);
    }

    /**
     * As {@link #putBucketPolicy(String, String, String)}, naming the caller of {@code callerAccessKeyId} in the
     * refusal as AWS does. Without a key there is no caller to name, and the refusal stays the bare
     * {@code Access Denied}.
     */
    public void putBucketPolicy(String operation, String bucketName, String policy, String callerAccessKeyId) {
        if (resolveBucketEntry(bucketName).isEmpty()) {
            throw noSuchBucket();
        }
        // The ids are read before the check, so a principal the check finds is one whose id is kept.
        Map<String, String> principalIds = PolicyPrincipalIds.kept(policy, this::heldPrincipalId);
        String partition = bucketPartition(bucketName);
        S3BucketPolicyValidator.validate(policy, ResourcePolicyScope.of(operation,
                S3ResourceArns.bucket(partition, bucketName)),
                arn -> principalIds.containsKey(arn) || holdsPrincipal(partition, arn));
        if (S3PublicAccessEvaluator.policyIsPublic(objectMapper, policy)) {
            Optional<BlockPublicAccessSetting> refusing = S3BlockPublicAccessRefusals.refusing("PutBucketPolicy",
                    resourceBlockPublicAccess(bucketName), accessPointBlockPublicAccess(bucketName),
                    S3BlockPublicAccessSettings.NONE);
            if (refusing.isPresent()) {
                LOG.debugv("BlockPublicPolicy rejected a public bucket policy on bucket {0}", bucketName);
                throw blockPublicAccessDenied(refusing.get(), "PutBucketPolicy", bucketName, null,
                        callerAccessKeyId);
            }
        }
        mutateBucket(bucketName, bucket -> {
            bucket.setPolicy(policy);
            bucket.setPolicyPrincipalIds(principalIds.isEmpty() ? null : principalIds);
        });
    }

    /**
     * Whether the principal a policy of a resource in {@code partition} names by {@code arn} exists: a CloudFront
     * origin access identity CloudFront holds, named in that partition, or one IAM holds under that exact ARN.
     */
    boolean holdsPrincipal(String partition, String arn) {
        if (StoredPolicyForm.originAccessIdentity(arn).isPresent()) {
            return StoredPolicyForm.originAccessIdentity(partition, arn)
                    .map(id -> cloudFrontServiceInstance.get().holdsCloudFrontOriginAccessIdentity(id))
                    .orElse(false);
        }
        return iamService != null && iamService.matchHeldPrincipalArn(arn) == IamService.PrincipalArnMatch.EXACT;
    }

    public void deleteBucketPolicy(String bucketName) {
        mutateBucket(bucketName, bucket -> {
            bucket.setPolicy(null);
            bucket.setPolicyPrincipalIds(null);
        });
    }

    /**
     * The unique id of the role or user IAM holds under exactly {@code arn}, which a bucket or access point policy
     * naming it keeps it by ({@link S3PolicyPrincipalIds}); empty without IAM.
     */
    Optional<String> heldPrincipalId(String arn) {
        return iamService == null ? Optional.empty() : iamService.heldPrincipalId(arn);
    }

    /**
     * The policy of {@code bucket} as it is shown and evaluated: a role or user it names written as the ARN IAM holds
     * the unique id it was kept by under now, a user renamed under its new name and path, and as that id when IAM holds
     * it no more, the principal deleted, or another created under its name ({@link S3PolicyPrincipalIds#shown}).
     */
    private String shownPolicy(Bucket bucket) {
        return PolicyPrincipalIds.shown(bucket.getPolicy(), bucket.getPolicyPrincipalIds(), this::heldPrincipalArn);
    }

    /**
     * The ARN IAM holds the role or user of unique id {@code id} under, in the account of {@code keptArn}, the ARN a
     * bucket or access point policy named it by when it kept the id; empty without IAM.
     */
    Optional<String> heldPrincipalArn(String keptArn, String id) {
        return iamService == null ? Optional.empty() : iamService.heldPrincipalArnById(keptArn, id);
    }

    public String getBucketCors(String bucketName) {
        Bucket bucket = resolveBucket(bucketName)
                .orElseThrow(() -> noSuchBucket());
        if (bucket.getCorsConfiguration() == null) {
            throw new AwsException("NoSuchCORSConfiguration", "The CORS configuration does not exist", 404);
        }
        return bucket.getCorsConfiguration();
    }

    /**
     * The CORS rule a request matched. {@code allowHeaders} is the preflight's
     * Access-Control-Allow-Headers value, or null when the preflight asked for no headers.
     */
    public record CorsEvalResult(
        String allowedOrigin,
        List<String> allowedMethods,
        String allowHeaders,
        List<String> exposeHeaders,
        int maxAgeSeconds
    ) {}

    /**
     * Evaluates a CORS request (preflight or actual) against the bucket's CORS configuration.
     *
     * @param bucketName     the bucket to check
     * @param origin         the Origin header value from the browser request
     * @param requestMethod  the Access-Control-Request-Method (for preflight) or the HTTP method (for actual requests)
     * @param requestHeaders the Access-Control-Request-Headers values (may be empty for actual requests)
     * @return the matching CORS rule details, or empty if no rule matches
     */
    public Optional<CorsEvalResult> evaluateCors(String bucketName, String origin,
                                                  String requestMethod, List<String> requestHeaders) {
        Bucket bucket = resolveBucket(bucketName).orElse(null);
        if (bucket == null || bucket.getCorsConfiguration() == null) return Optional.empty();

        String corsXml = bucket.getCorsConfiguration();
        List<Map<String, List<String>>> rules = XmlParser.extractGroupsMulti(corsXml, "CORSRule");

        for (Map<String, List<String>> rule : rules) {
            List<String> allowedOrigins = rule.getOrDefault("AllowedOrigin", List.of());
            List<String> allowedMethods = rule.getOrDefault("AllowedMethod", List.of());
            List<String> allowedHeaders = rule.getOrDefault("AllowedHeader", List.of());
            List<String> exposeHeaders  = rule.getOrDefault("ExposeHeader",  List.of());
            List<String> maxAgeList     = rule.getOrDefault("MaxAgeSeconds", List.of());
            int maxAge = 0;
            if (!maxAgeList.isEmpty()) {
                String maxAgeRaw = maxAgeList.get(0);
                if (maxAgeRaw != null) {
                    String trimmed = maxAgeRaw.trim();
                    if (!trimmed.isEmpty()) {
                        try {
                            maxAge = Integer.parseInt(trimmed);
                        } catch (NumberFormatException ignored) {
                            // Treat invalid MaxAgeSeconds as no max-age (equivalent to 0)
                        }
                    }
                }
            }

            boolean originMatches = allowedOrigins.contains("*")
                || (origin != null && allowedOrigins.stream().anyMatch(ao -> matchesCorsOrigin(ao, origin)));
            if (!originMatches) continue;

            if (requestMethod != null
                    && allowedMethods.stream().noneMatch(m -> m.equalsIgnoreCase(requestMethod))) continue;

            if (requestHeaders != null && !requestHeaders.isEmpty()) {
                boolean headersOk = allowedHeaders.contains("*")
                    || requestHeaders.stream().allMatch(rh ->
                        allowedHeaders.stream().anyMatch(ah -> matchesCorsHeader(ah, rh)));
                if (!headersOk) continue;
            }

            String echoOrigin = allowedOrigins.contains("*") ? "*" : origin;
            // S3 sends back the headers the preflight asked for, and no Access-Control-Allow-Headers
            // when it asked for none. An AllowedHeader such as x-amz-* is a pattern, not a header name
            // a browser can match, so the requested names are listed; a bare * still answers *.
            String allowHeaders = requestHeaders == null || requestHeaders.isEmpty() ? null
                    : allowedHeaders.contains("*") ? "*" : String.join(", ", requestHeaders);
            return Optional.of(new CorsEvalResult(echoOrigin, allowedMethods, allowHeaders, exposeHeaders, maxAge));
        }
        return Optional.empty();
    }

    /**
     * Matches an AllowedHeader against a header named in Access-Control-Request-Headers. Header
     * names are case-insensitive, and like an AllowedOrigin an AllowedHeader may hold one {@code *}
     * wildcard, as in {@code x-amz-*}.
     */
    private static boolean matchesCorsHeader(String pattern, String header) {
        return matchesCorsOrigin(pattern.toLowerCase(Locale.ROOT), header.toLowerCase(Locale.ROOT));
    }

    /**
     * Matches an AllowedOrigin pattern against a concrete Origin header value.
     *
     * <p>AWS S3 CORS allows at most one {@code *} wildcard anywhere in the pattern
     * (e.g. {@code *}, {@code http://*.example.com}, {@code http://app-*.example.com}).
     * The {@code *} matches zero or more characters at that position in the origin string.
     * The concrete Origin is always treated as an exact scheme+host+port string.
     */
    private static boolean matchesCorsOrigin(String pattern, String origin) {
        if ("*".equals(pattern)) return true;
        int star = pattern.indexOf('*');
        if (star < 0) {
            return pattern.equals(origin);
        }
        // Single wildcard: split into prefix and suffix around the '*'
        String prefix = pattern.substring(0, star);
        String suffix = pattern.substring(star + 1);
        // The wildcard may match zero or more characters, so the origin must be at
        // least as long as prefix+suffix combined (no overlap allowed).
        return origin.length() >= prefix.length() + suffix.length()
                && origin.startsWith(prefix)
                && origin.endsWith(suffix);
    }

    public void putBucketCors(String bucketName, String cors) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        updateBucket(bucketName, bucket, () -> bucket.setCorsConfiguration(cors));
    }

    public void deleteBucketCors(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        updateBucket(bucketName, bucket, () -> bucket.setCorsConfiguration(null));
    }

    public static final String DEFAULT_TRANSITION_DEFAULT_MIN_OBJECT_SIZE = "all_storage_classes_128K";

    public record LifecycleConfigurationResult(String xml, String transitionDefaultMinimumObjectSize) {}

    public LifecycleConfigurationResult getBucketLifecycle(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        if (bucket.getLifecycleConfiguration() == null) {
            throw new AwsException("NoSuchLifecycleConfiguration", "The lifecycle configuration does not exist", 404);
        }
        String size = bucket.getTransitionDefaultMinimumObjectSize();
        if (size == null) {
            size = DEFAULT_TRANSITION_DEFAULT_MIN_OBJECT_SIZE;
        }
        return new LifecycleConfigurationResult(bucket.getLifecycleConfiguration(), size);
    }

    /**
     * The lifecycle configuration changes under the bucket monitor the lifecycle sweep applies rules
     * under, so a sweep never expires an object by a rule that was replaced or removed before it acted.
     */
    public String putBucketLifecycle(String bucketName, String lifecycle, String transitionDefaultMinimumObjectSize) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        String size = (transitionDefaultMinimumObjectSize == null || transitionDefaultMinimumObjectSize.isBlank())
                ? DEFAULT_TRANSITION_DEFAULT_MIN_OBJECT_SIZE
                : transitionDefaultMinimumObjectSize;
        updateBucket(bucketName, bucket, () -> {
            bucket.setLifecycleConfiguration(lifecycle);
            bucket.setTransitionDefaultMinimumObjectSize(size);
        });
        return size;
    }

    public void deleteBucketLifecycle(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        updateBucket(bucketName, bucket, () -> {
            bucket.setLifecycleConfiguration(null);
            bucket.setTransitionDefaultMinimumObjectSize(null);
        });
    }

    private static final String OBJECT_REMOVED_EVENT = "ObjectRemoved";
    private static final String LIFECYCLE_EXPIRATION_EVENT = "LifecycleExpiration";

    /**
     * The versions of one key in the order they were written: by last-modified time, then by the
     * sequencer each write takes under the bucket lock, so versions stored within one millisecond
     * keep their order, including after persisted metadata is reloaded. Older stored entries that
     * predate the sequencer fall back to version id order, which is at least stable across reads.
     */
    private static final Comparator<S3Object> WRITE_ORDER = Comparator
            .comparing(S3Object::getLastModified)
            .thenComparing(S3Object::getEventSequencer, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(S3Object::getVersionId, Comparator.nullsFirst(Comparator.naturalOrder()));

    /**
     * The {@code x-amz-expiration} header for an object being returned or just written: the
     * earliest expiration an enabled rule's Days or Date sets for it, and that rule's id. Null
     * when no rule applies. Only the current version carries the header.
     */
    public String expirationHeader(S3Object object) {
        if (object == null || object.getBucketName() == null || object.isDeleteMarker() || !object.isLatest()) {
            return null;
        }
        String lifecycle = resolveBucket(object.getBucketName()).map(Bucket::getLifecycleConfiguration).orElse(null);
        if (lifecycle == null) {
            return null;
        }
        S3LifecycleConfiguration.Expiry expiry = S3LifecycleConfiguration.parse(lifecycle).currentVersionExpiry(
                object.getKey(), object.getTags(), object.getSize(), object.getLastModified());
        return expiry == null ? null : expiry.header();
    }

    /**
     * Applies the expiration actions of every bucket's lifecycle configuration as they stand at
     * {@code now}, each bucket in its owning account. S3 runs lifecycle asynchronously, so this is
     * driven by {@link S3LifecycleSweeper} rather than by requests. A bucket that fails does not
     * hold back the others, and the run then fails with every bucket's error, so a sweep that went
     * wrong never looks like one that completed.
     */
    void applyLifecycleExpiration(Instant now) {
        Map<String, List<AccountAwareStorageBackend.AccountEntry<Bucket>>> byAccount = new LinkedHashMap<>();
        for (AccountAwareStorageBackend.AccountEntry<Bucket> entry : bucketsInEveryAccount()) {
            if (entry.value().getLifecycleConfiguration() != null) {
                byAccount.computeIfAbsent(entry.accountId(), accountId -> new ArrayList<>()).add(entry);
            }
        }
        List<String> failedBuckets = new ArrayList<>();
        List<RuntimeException> failures = new ArrayList<>();
        byAccount.forEach((accountId, buckets) -> {
            Set<String> bucketNames = new HashSet<>();
            buckets.forEach(entry -> bucketNames.add(entry.key()));
            Map<String, Map<String, KeyHistory>> histories;
            try {
                histories = RequestScopes.callAs(accountId, () -> keyHistories(bucketNames));
            } catch (RuntimeException e) {
                failedBuckets.addAll(bucketNames);
                failures.add(e);
                return;
            }
            for (AccountAwareStorageBackend.AccountEntry<Bucket> entry : buckets) {
                try {
                    RequestScopes.runAs(accountId, entry.value().getRegion(), () -> applyLifecycleExpiration(
                            entry.key(), histories.getOrDefault(entry.key(), Map.of()), now));
                } catch (RuntimeException e) {
                    failedBuckets.add(entry.key());
                    failures.add(e);
                }
            }
        });
        if (!failures.isEmpty()) {
            IllegalStateException failure = new IllegalStateException(
                    "S3 lifecycle sweep failed for buckets " + failedBuckets);
            failures.forEach(failure::addSuppressed);
            throw failure;
        }
    }

    private List<AccountAwareStorageBackend.AccountEntry<Bucket>> bucketsInEveryAccount() {
        if (bucketStore instanceof AccountAwareStorageBackend<?> aware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<Bucket> typed = (AccountAwareStorageBackend<Bucket>) aware;
            return typed.scanAllAccountEntries(bucketName -> true);
        }
        List<AccountAwareStorageBackend.AccountEntry<Bucket>> buckets = new ArrayList<>();
        for (String bucketName : bucketStore.keys()) {
            bucketStore.get(bucketName).ifPresent(bucket ->
                    buckets.add(new AccountAwareStorageBackend.AccountEntry<>(null, bucketName, bucket)));
        }
        return buckets;
    }

    /** One key's stored entries: the entry at the plain key, null when there is none, and every versioned entry. */
    private record KeyHistory(S3Object current, List<S3Object> versions) { }

    /** What a sweep does to one key: permanently delete these versions, then expire the current one or not. */
    private record LifecyclePlan(List<String> versionsToDelete, boolean expireCurrent) {
        boolean isEmpty() {
            return versionsToDelete.isEmpty() && !expireCurrent;
        }
    }

    /** A bucket's lifecycle rules, parsed again only when its stored configuration has changed. */
    private static final class LifecycleRules {
        private String xml;
        private S3LifecycleConfiguration rules = S3LifecycleConfiguration.EMPTY;

        S3LifecycleConfiguration of(Bucket bucket) {
            String stored = bucket.getLifecycleConfiguration();
            if (!Objects.equals(stored, xml)) {
                xml = stored;
                rules = S3LifecycleConfiguration.parse(stored);
            }
            return rules;
        }
    }

    private void applyLifecycleExpiration(String bucketName, Map<String, KeyHistory> histories, Instant now) {
        Bucket bucket = bucketStore.get(bucketName).orElse(null);
        LifecycleRules rules = new LifecycleRules();
        if (bucket == null || rules.of(bucket).rules().isEmpty()) {
            return;
        }
        // Each key is planned from the unlocked snapshot, then read again, planned again and applied
        // under the bucket monitor. Writes, tagging, Object Lock changes and lifecycle configuration
        // changes hold the same monitor, so what is applied is what the key and the rules are now.
        for (Map.Entry<String, KeyHistory> entry : histories.entrySet()) {
            String key = entry.getKey();
            if (planLifecycle(rules.of(bucket), key, entry.getValue(), now).isEmpty()) {
                continue;
            }
            synchronized (bucket) {
                if (bucketStore.get(bucketName).orElse(null) != bucket) {
                    return;
                }
                KeyHistory history = rereadKeyHistory(bucketName, key, entry.getValue());
                if (history == null) {
                    continue;
                }
                LifecyclePlan plan = planLifecycle(rules.of(bucket), key, history, now);
                for (String versionId : plan.versionsToDelete()) {
                    expireByLifecycle(bucket, bucketName, key, versionId);
                }
                if (plan.expireCurrent()) {
                    expireByLifecycle(bucket, bucketName, key, null);
                }
            }
        }
        abortIncompleteMultipartUploads(bucket, bucketName, rules, now);
    }

    /**
     * Every key of the named buckets in the current account, from one pass over the object store.
     * A key with versions but no plain-key entry is included: a versioning-suspended bucket leaves
     * one after DeleteObject.
     */
    private Map<String, Map<String, KeyHistory>> keyHistories(Set<String> bucketNames) {
        Map<String, Map<String, S3Object>> currents = new HashMap<>();
        Map<String, Map<String, List<S3Object>>> versions = new HashMap<>();
        for (String storeKey : objectStore.keys()) {
            int slash = storeKey.indexOf('/');
            String bucketName = slash < 0 ? null : storeKey.substring(0, slash);
            if (!bucketNames.contains(bucketName)) {
                continue;
            }
            S3Object stored = objectStore.get(storeKey).orElse(null);
            if (stored == null) {
                continue;
            }
            if (storeKey.equals(objectKey(bucketName, stored.getKey()))) {
                currents.computeIfAbsent(bucketName, name -> new HashMap<>()).put(stored.getKey(), stored);
            } else {
                versions.computeIfAbsent(bucketName, name -> new HashMap<>())
                        .computeIfAbsent(stored.getKey(), key -> new ArrayList<>()).add(stored);
            }
        }
        Map<String, Map<String, KeyHistory>> histories = new HashMap<>();
        for (String bucketName : bucketNames) {
            Map<String, S3Object> bucketCurrents = currents.getOrDefault(bucketName, Map.of());
            Map<String, List<S3Object>> bucketVersions = versions.getOrDefault(bucketName, Map.of());
            Set<String> keys = new HashSet<>(bucketCurrents.keySet());
            keys.addAll(bucketVersions.keySet());
            Map<String, KeyHistory> bucketHistories = new TreeMap<>();
            for (String key : keys) {
                bucketHistories.put(key, new KeyHistory(bucketCurrents.get(key), bucketVersions.getOrDefault(key, List.of())));
            }
            histories.put(bucketName, bucketHistories);
        }
        return histories;
    }

    /**
     * One key's entries as they are now, read directly at the store keys the snapshot saw, or null
     * when the key has been written since. Every write replaces the plain-key entry, so while it is
     * unchanged the key's versions are the snapshot's, less any deleted since.
     */
    private KeyHistory rereadKeyHistory(String bucketName, String key, KeyHistory snapshot) {
        S3Object current = objectStore.get(objectKey(bucketName, key)).orElse(null);
        if (!sameWrite(current, snapshot.current())) {
            return null;
        }
        List<S3Object> versions = new ArrayList<>();
        for (S3Object version : snapshot.versions()) {
            objectStore.get(versionedKey(bucketName, key, storedVersionId(version))).ifPresent(versions::add);
        }
        return new KeyHistory(current, versions);
    }

    private static boolean sameWrite(S3Object stored, S3Object seen) {
        if (stored == null || seen == null) {
            return stored == seen;
        }
        return stored == seen
                || (Objects.equals(stored.getVersionId(), seen.getVersionId())
                        && Objects.equals(stored.getDataGeneration(), seen.getDataGeneration())
                        && Objects.equals(stored.getLastModified(), seen.getLastModified())
                        && stored.isDeleteMarker() == seen.isDeleteMarker());
    }

    /**
     * Decides which lifecycle actions are due on one key. A noncurrent version has been noncurrent
     * since its successor, the next newer version, was created. Versions under Object Lock
     * retention or a legal hold are never planned for deletion.
     *
     * <p>A key with no plain-key entry has only noncurrent versions. The newest of them stopped
     * being current when its successor was deleted, a time Floci does not record, so it is not
     * aged by NoncurrentDays; it still counts as a newer version for the ones below it.
     */
    private LifecyclePlan planLifecycle(S3LifecycleConfiguration lifecycle, String key, KeyHistory history,
                                        Instant now) {
        S3Object current = history.current();
        String currentVersionId = current == null ? null : current.getVersionId();
        List<S3Object> noncurrent = history.versions().stream()
                .filter(version -> current == null || !Objects.equals(version.getVersionId(), currentVersionId))
                .sorted(WRITE_ORDER.reversed())
                .toList();
        List<String> deletions = new ArrayList<>();
        Instant successorCreated = current == null ? null : current.getLastModified();
        for (int newer = 0; newer < noncurrent.size(); newer++) {
            S3Object version = noncurrent.get(newer);
            if (successorCreated != null && !lockedAgainstDeletion(version)
                    && lifecycle.expiresNoncurrentVersion(key, version.getTags(), version.getSize(),
                            successorCreated, newer, now)) {
                deletions.add(storedVersionId(version));
            }
            successorCreated = version.getLastModified();
        }
        if (current == null) {
            return new LifecyclePlan(deletions, false);
        }
        if (current.isDeleteMarker()) {
            if (noncurrent.isEmpty()
                    && lifecycle.removesExpiredObjectDeleteMarker(key, current.getLastModified(), now)) {
                deletions.add(storedVersionId(current));
            }
            return new LifecyclePlan(deletions, false);
        }
        S3LifecycleConfiguration.Expiry expiry = lifecycle.currentVersionExpiry(
                key, current.getTags(), current.getSize(), current.getLastModified());
        return new LifecyclePlan(deletions, expiry != null && !now.isBefore(expiry.date()));
    }

    private boolean lockedAgainstDeletion(S3Object version) {
        try {
            checkLockProtection(version, false);
            return false;
        } catch (AwsException expected) {
            // Lifecycle cannot bypass retention, so a version DeleteObject would refuse is left alone.
            return true;
        }
    }

    /**
     * Expires as DeleteObject would, reported as a lifecycle expiration: a null {@code versionId}
     * expires the current version, a delete marker in a versioning-enabled or suspended bucket and a
     * deletion otherwise, and a version id deletes that version permanently.
     */
    private void expireByLifecycle(Bucket bucket, String bucketName, String key, String versionId) {
        try {
            deleteObjectLocked(bucket, bucketName, key, versionId, false, LIFECYCLE_EXPIRATION_EVENT);
            LOG.debugv("Lifecycle expired {0}/{1} v={2}", bucketName, key, versionId);
        } catch (AwsException e) {
            // Object Lock protects the object; lifecycle leaves it in place, as on S3.
            LOG.debugv("Lifecycle left {0}/{1} v={2} in place: {3}", bucketName, key, versionId, e.getMessage());
        }
    }

    /**
     * Aborts the bucket's incomplete multipart uploads that an AbortIncompleteMultipartUpload rule
     * has made due. Each abort holds the upload's lock and then the bucket monitor, the order
     * DeleteBucket takes them in, and is applied only while the bucket is still the one the sweep
     * started on and the rules still make it due, so an upload in a bucket deleted and created again
     * under the same name is never aborted under the old bucket's rules.
     */
    private void abortIncompleteMultipartUploads(Bucket bucket, String bucketName, LifecycleRules rules, Instant now) {
        String ownerAccountId = ownerId();
        for (MultipartUpload upload : List.copyOf(multipartUploads.values())) {
            if (!bucketName.equals(upload.getBucket())
                    || (upload.getOwnerAccountId() != null && !ownerAccountId.equals(upload.getOwnerAccountId()))
                    || upload.getInitiated() == null
                    || !rules.of(bucket).abortsUpload(upload.getKey(), upload.getInitiated(), now)) {
                continue;
            }
            withMultipartOperationLock(bucketName, upload.getUploadId(), () -> {
                synchronized (bucket) {
                    if (bucketStore.get(bucketName).orElse(null) == bucket
                            && multipartUploads.get(upload.getUploadId()) == upload
                            && rules.of(bucket).abortsUpload(upload.getKey(), upload.getInitiated(), now)) {
                        cleanupMultipart(upload.getUploadId());
                        LOG.debugv("Lifecycle aborted multipart upload {0}/{1}, uploadId={2}",
                                bucketName, upload.getKey(), upload.getUploadId());
                    }
                }
            });
        }
    }

    public String getBucketAcl(String bucketName) {
        AccountAwareStorageBackend.OwnedEntry<Bucket> entry = resolveBucketEntry(bucketName)
                .orElseThrow(S3Service::noSuchBucket);
        Bucket bucket = entry.value();
        String bucketOwner = entry.account() != null ? entry.account() : ownerId();
        String acl = !ownershipIsEnforced(bucket) && bucket.getAcl() != null
                ? bucket.getAcl() : defaultAclXml(bucketOwner);
        return effectiveAcl("GetBucketAcl", acl, blockPublicAccessFor(bucket, bucketOwner));
    }

    /**
     * The ACL {@code operation} answers with: {@code acl} as S3 enforces it, its grants to the public groups left out,
     * where the generated table says the operation returns the effective permissions under a setting {@code inForce}
     * holds ("Calls to GetBucketAcl and GetObjectAcl always return the effective permissions in place").
     */
    private static String effectiveAcl(String operation, String acl, S3BlockPublicAccessSettings inForce) {
        return S3BlockPublicAccessRefusals.returnsEffectivePermissions(operation, inForce)
                ? S3AclPolicy.withoutPublicGroupGrants(acl) : acl;
    }

    public void putBucketAcl(String bucketName, String bodyAcl, String cannedAcl, String grantRead,
                              String grantWrite, String grantFullControl, String grantReadAcp, String grantWriteAcp) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        String resolvedAcl = resolveObjectAclXml(
                cannedAcl, grantRead, grantWrite, grantFullControl, grantReadAcp, grantWriteAcp);
        String newAcl = resolvedAcl != null ? resolvedAcl : (bodyAcl.isBlank() ? null : bodyAcl);
        // Block Public Access is consulted before the bucket's Object Ownership: on a bucket whose ACLs are disabled
        // a public ACL is refused AccessDenied, any other AccessControlListNotSupported (aws-emulator-evaluation-suite,
        // bucket-acl-write-blocked-by-ownership-enforced, acl-disabled-bucket-rejects-put-object-acl).
        rejectPublicAclWhenBlocked("PutBucketAcl", bucketName, null, newAcl);
        rejectAclWhenOwnershipEnforced(bucket);
        updateBucket(bucketName, bucket, () -> bucket.setAcl(newAcl));
    }

    public String getObjectAcl(String bucketName, String key, String versionId) {
        AccountAwareStorageBackend.OwnedEntry<S3Object> ownedObject =
                getStoredObjectEntry(bucketName, key, versionId);
        S3Object obj = ownedObject.value();
        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        Bucket bucket = ownedBucket.value();
        boolean enforced = ownershipIsEnforced(bucket);
        String acl = !enforced && obj.getAcl() != null
                ? obj.getAcl()
                : defaultAclXml(effectiveObjectOwnerAccount(obj, ownedObject.account(), enforced));
        return effectiveAcl("GetObjectAcl", acl, blockPublicAccessFor(bucket, ownedBucket.account()));
    }

    public void putObjectAcl(String bucketName, String key, String versionId, String bodyAcl, String cannedAcl,
                              String grantRead, String grantWrite, String grantFullControl,
                              String grantReadAcp, String grantWriteAcp) {
        Bucket bucket = resolveBucket(bucketName)
                .orElseThrow(() -> noSuchBucket());
        synchronized (bucket) {
            AccountAwareStorageBackend.OwnedEntry<S3Object> ownedObject =
                    getStoredObjectEntry(bucketName, key, versionId);
            S3Object obj = ownedObject.value();
            String resolvedAcl = resolveObjectAclXml(effectiveObjectOwnerAccount(obj, ownedObject.account(), false),
                    ownedObject.account(), cannedAcl, grantRead,
                    grantWrite, grantFullControl, grantReadAcp, grantWriteAcp);
            String newAcl = resolvedAcl != null ? resolvedAcl : (bodyAcl.isBlank() ? null : bodyAcl);
            // As for a bucket's ACL, Block Public Access is consulted before the bucket's Object Ownership
            // (aws-emulator-evaluation-suite, acl-disabled-bucket-rejects-put-object-acl).
            rejectPublicAclWhenBlocked("PutObjectAcl", bucketName, key, newAcl);
            rejectAclWhenOwnershipEnforced(bucket);
            obj.setAcl(newAcl);
            putObjectMetadataForAccount(ownedObject.account(), bucketName, key, obj);
        }
    }

    private static void rejectAclWhenOwnershipEnforced(Bucket bucket) {
        if (ownershipIsEnforced(bucket)) {
            throw new AwsException("AccessControlListNotSupported", "The bucket does not allow ACLs", 400);
        }
    }

    /**
     * Refuses an upload, by the account {@code aclRequestAccount} into a bucket {@code ownerAccount} owns, carrying an
     * ACL the bucket's Object Ownership setting does not accept. Where the setting disables ACLs, the S3 user guide's
     * Object Ownership page says "your bucket accepts only PUT requests that do not specify an ACL or PUT requests with
     * bucket owner full control ACLs, for example, the bucket-owner-full-control canned ACL or equivalent forms of this
     * ACL expressed in XML", the canned ACL being the one the generated table names
     * ({@link IamAuthorizedActions#objectOwnership}). An ACL is such a form where it grants nothing that canned ACL
     * does not grant this writer and bucket owner, and gives the bucket owner all it gives the bucket owner: written
     * by the bucket owner, {@code private} and {@code bucket-owner-read} give it full control alone, and are accepted.
     */
    private static void rejectUploadAclWhenOwnershipEnforced(Bucket bucket, String ownerAccount,
                                                             PutObjectOptions options, String aclRequestAccount) {
        ownershipAcceptedAcl(bucket, ownerAccount, options, aclRequestAccount);
    }

    /**
     * The canned ACL an upload's ACL is a form of where the bucket's Object Ownership setting disables ACLs and accepts
     * it, as {@link #rejectUploadAclWhenOwnershipEnforced} decides it; none where the setting leaves ACLs enabled or
     * the upload carries no ACL.
     */
    private static Optional<String> ownershipAcceptedAcl(Bucket bucket, String ownerAccount,
                                                         PutObjectOptions options, String aclRequestAccount) {
        if (!ownershipIsEnforced(bucket)) {
            return Optional.empty();
        }
        Optional<List<AclEntry>> requested = requestedAclEntries(aclRequestAccount, ownerAccount, options);
        boolean withoutAcl = requested.filter(List::isEmpty).isPresent();
        if (withoutAcl) {
            return Optional.empty();
        }
        Optional<String> acceptedAcl = IamAuthorizedActions.objectOwnership(objectOwnershipOf(bucket))
                .map(IamAuthorizedActions.ObjectOwnershipSetting::accepts);
        Optional<List<AclEntry>> accepted = acceptedAcl
                .flatMap(acl -> cannedAclEntries(aclRequestAccount, ownerAccount, acl));
        if (accepted.isPresent() && requested.isPresent() && isAcceptedForm(requested.get(), accepted.get(),
                new AclGrantee(CANONICAL_USER_GRANTEE, AwsCanonicalUserId.forAccount(ownerAccount)))) {
            return acceptedAcl;
        }
        throw new AwsException("AccessControlListNotSupported", "The bucket does not allow ACLs", 400);
    }

    /**
     * A grantee as a grant header names it: its kind, the header's {@code id}, {@code uri} or {@code emailAddress}
     * (a name the table gives a canned ACL's grant keeps the table's kind), and its value; a group's URI and a
     * canonical user's ID spelled alike are two grantees.
     */
    private record AclGrantee(String kind, String value) {
    }

    /** A grant of an ACL permission to a grantee. */
    private record AclEntry(AclGrantee grantee, String permission) {
    }

    /**
     * Whether {@code requested} grants nothing {@code accepted} does not, a permission an accepted grant to the same
     * grantee covers included, and gives {@code bucketOwner} everything {@code accepted} gives it.
     */
    private static boolean isAcceptedForm(List<AclEntry> requested, List<AclEntry> accepted, AclGrantee bucketOwner) {
        return requested.stream().allMatch(entry -> holds(accepted, entry))
                && accepted.stream().filter(entry -> entry.grantee().equals(bucketOwner))
                        .allMatch(entry -> holds(requested, entry));
    }

    private static boolean holds(List<AclEntry> entries, AclEntry wanted) {
        return entries.stream().anyMatch(entry -> entry.grantee().equals(wanted.grantee())
                && IamAuthorizedActions.aclPermissionCovers(entry.permission(), wanted.permission()));
    }

    /**
     * The grants the canned ACL {@code cannedAcl} makes on an object {@code writerAccount} writes into a bucket
     * {@code bucketOwnerAccount} owns, the default ACL's included, as the generated table gives them; none for a
     * canned ACL the S3 user guide's ACL overview does not give.
     */
    private static Optional<List<AclEntry>> cannedAclEntries(String writerAccount, String bucketOwnerAccount,
                                                             String cannedAcl) {
        return IamAuthorizedActions.cannedAcl(cannedAcl).map(canned -> {
            List<AclEntry> entries = new ArrayList<>();
            for (IamAuthorizedActions.AclGrant grant : Stream.concat(
                    IamAuthorizedActions.defaultAclGrants().stream(), canned.grants().stream()).toList()) {
                String owner = grant.toBucketOwner() ? bucketOwnerAccount : writerAccount;
                AclGrantee grantee = grant.toOwner()
                        ? new AclGrantee(CANONICAL_USER_GRANTEE, AwsCanonicalUserId.forAccount(owner))
                        : new AclGrantee(grant.toGroup() ? GROUP_GRANTEE : grant.kind(), grant.value());
                grant.permissions().forEach(permission -> entries.add(new AclEntry(grantee, permission)));
            }
            return List.copyOf(entries);
        });
    }

    /**
     * The grants an upload's ACL headers make, by {@code writerAccount} into a bucket {@code bucketOwnerAccount} owns:
     * its canned ACL's, or its grant headers', a grantee named by either account's ID read as that account's canonical
     * user, and no grant where the upload carries no ACL; none where the headers cannot be read as one ACL (a canned
     * ACL the overview does not give, both forms together, a grant header holding anything but grantees).
     */
    private static Optional<List<AclEntry>> requestedAclEntries(String writerAccount, String bucketOwnerAccount,
                                                                PutObjectOptions options) {
        Map<String, String> headers = grantHeaders(options.getGrantRead(), options.getGrantWrite(),
                options.getGrantFullControl(), options.getGrantReadAcp(), options.getGrantWriteAcp());
        boolean granted = headers.values().stream().anyMatch(header -> !isBlank(header));
        if (!isBlank(options.getAcl())) {
            return granted ? Optional.empty() : cannedAclEntries(writerAccount, bucketOwnerAccount, options.getAcl());
        }
        List<AclEntry> entries = new ArrayList<>();
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if (isBlank(header.getValue())) {
                continue;
            }
            for (String token : header.getValue().split(",", -1)) {
                Matcher matcher = GRANTEE_TOKEN_PATTERN.matcher(token.trim());
                if (!matcher.matches()) {
                    return Optional.empty();
                }
                String kind = matcher.group(1);
                String value = matcher.group(2);
                boolean accountId = CANONICAL_USER_GRANTEE.equals(kind)
                        && (value.equals(writerAccount) || value.equals(bucketOwnerAccount));
                entries.add(new AclEntry(new AclGrantee(kind, accountId ? AwsCanonicalUserId.forAccount(value) : value),
                        header.getKey()));
            }
        }
        return Optional.of(List.copyOf(entries));
    }

    /** The Object Ownership setting of {@code bucket}, as its ownership controls give it; null where they are none. */
    private static String objectOwnershipOf(Bucket bucket) {
        return XmlParser.extractFirst(bucket.getOwnershipControlsConfiguration(), "ObjectOwnership", null);
    }

    /**
     * Whether an {@code x-amz-grant-full-control} header grants the owner alone, which ownership
     * enforcement tolerates. The owner is named by its canonical user ID, the form S3 reports
     * and clients echo back; the account ID form is still accepted for grants written when
     * Floci reported the account itself.
     */
    private static boolean isOnlyOwnerFullControlGrant(String ownerAccount, String header) {
        if (isBlank(header)) {
            return false;
        }
        String canonicalId = AwsCanonicalUserId.forAccount(ownerAccount);
        for (String grantee : header.split(",", -1)) {
            String token = grantee.trim();
            if (!("id=\"" + canonicalId + "\"").equals(token)
                    && !("id=\"" + ownerAccount + "\"").equals(token)) {
                return false;
            }
        }
        return true;
    }

    private static boolean ownershipIsEnforced(Bucket bucket) {
        return bucket.isObjectOwnershipEnforced();
    }

    /**
     * The account owning an object {@code writerAccount} writes into {@code bucket} with the canned ACL
     * {@code cannedAcl}: the bucket owner where the bucket's Object Ownership setting disables ACLs, or where it is the
     * setting the S3 user guide's Object Ownership page says gives the bucket owner the new objects other accounts
     * write with that canned ACL ("The bucket owner owns and has full control over new objects that other accounts
     * write to the bucket with the bucket-owner-full-control canned ACL",
     * {@link IamAuthorizedActions#objectOwnership}).
     */
    private static String objectOwnerAccount(Bucket bucket, String bucketOwnerAccount,
                                             String writerAccount, String cannedAcl) {
        if (ownershipIsEnforced(bucket) || cannedAcl != null
                && IamAuthorizedActions.objectOwnership(objectOwnershipOf(bucket))
                        .map(IamAuthorizedActions.ObjectOwnershipSetting::ownedByBucketOwnerWith)
                        .filter(cannedAcl::equals).isPresent()) {
            return bucketOwnerAccount;
        }
        return writerAccount;
    }

    static String effectiveObjectOwnerAccount(S3Object object, String bucketOwnerAccount,
                                              boolean ownershipEnforced) {
        return ownershipEnforced || object.getOwnerAccountId() == null
                ? bucketOwnerAccount : object.getOwnerAccountId();
    }

    /**
     * Returns the bucket's server-side encryption configuration as XML.
     * <p>
     * Buckets that have never been configured return the AWS default (SSE-S3 / {@code AES256});
     * since January 2023 AWS applies SSE-S3 as the base level of encryption on every bucket and
     * never returns 404 for {@code GetBucketEncryption}. New buckets outside Bahrain and UAE also
     * report SSE-C blocking.
     */
    public String getBucketEncryption(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        if (bucket.getEncryptionConfiguration() == null) {
            XmlBuilder response = new XmlBuilder()
                    .start("ServerSideEncryptionConfiguration", AwsNamespaces.S3)
                      .start("Rule")
                        .start("ApplyServerSideEncryptionByDefault")
                          .elem("SSEAlgorithm", "AES256")
                        .end("ApplyServerSideEncryptionByDefault")
                        .elem("BucketKeyEnabled", "false");
            if (blocksSseCustomerEncryptionByDefault(bucket)) {
                response.start("BlockedEncryptionTypes")
                        .elem("EncryptionType", "SSE-C")
                        .end("BlockedEncryptionTypes");
            }
            return response.end("Rule").end("ServerSideEncryptionConfiguration").build();
        }
        String configuration = bucket.getEncryptionConfiguration();
        XmlParser.XmlElement root = XmlParser.parseDocumentElementTree(configuration);
        XmlParser.XmlElement rule = root == null ? null : root.child("Rule");
        if (!blocksSseCustomerEncryptionByDefault(bucket) || rule == null
                || rule.child("BlockedEncryptionTypes") != null) {
            return configuration;
        }
        XmlBuilder response = new XmlBuilder(configuration.length() + 100)
                .start("ServerSideEncryptionConfiguration", AwsNamespaces.S3);
        for (XmlParser.XmlElement child : root.children()) {
            if (child == rule) {
                response.start("Rule");
                for (XmlParser.XmlElement field : rule.children()) {
                    appendBucketEncryptionElement(response, field);
                }
                response.start("BlockedEncryptionTypes")
                        .elem("EncryptionType", "SSE-C")
                        .end("BlockedEncryptionTypes")
                        .end("Rule");
            } else {
                appendBucketEncryptionElement(response, child);
            }
        }
        return response.end("ServerSideEncryptionConfiguration").build();
    }

    private static void appendBucketEncryptionElement(XmlBuilder response, XmlParser.XmlElement element) {
        if (element.children().isEmpty()) {
            response.elem(element.name(), element.rawText());
            return;
        }
        response.start(element.name());
        for (XmlParser.XmlElement child : element.children()) {
            appendBucketEncryptionElement(response, child);
        }
        response.end(element.name());
    }

    public void putBucketEncryption(String bucketName, String encryptionXml) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        updateBucket(bucketName, bucket,
                () -> bucket.setEncryptionConfiguration(validateEncryptionConfiguration(encryptionXml)));
    }

    /**
     * The configuration a bucket stores, as the request sent it. AWS refuses a body that is not
     * well-formed XML, holds no {@code Rule}, or whose {@code ApplyServerSideEncryptionByDefault}
     * lacks the required {@code SSEAlgorithm} enum or names an algorithm S3 does not serve with
     * {@code MalformedXML}, and one that pairs a {@code KMSMasterKeyID} with another algorithm or
     * carries a KMS key id with a control character with {@code InvalidArgument}. Storing a
     * refused body would not only diverge from
     * AWS: a key id with a line break written into a response header makes every later read of the
     * bucket fail. A {@code Rule} without {@code ApplyServerSideEncryptionByDefault} stays valid,
     * as the Blocking SSE-C examples in the S3 User Guide send, and a second {@code Rule} is
     * refused, as AWS turns a multi-rule body down.
     */
    private static String validateEncryptionConfiguration(String encryptionXml) {
        XmlParser.XmlElement root = XmlParser.parseDocumentElementTree(encryptionXml);
        XmlParser.XmlElement rule = root == null ? null : root.child("Rule");
        if (rule == null || root.count("Rule") != 1) {
            throw new AwsException("MalformedXML",
                    "The XML you provided was not well-formed or did not validate against our published schema",
                    400);
        }
        XmlParser.XmlElement byDefault = rule.child("ApplyServerSideEncryptionByDefault");
        if (byDefault == null) {
            return encryptionXml;
        }
        XmlParser.XmlElement algorithm = byDefault.child("SSEAlgorithm");
        String value = algorithm == null ? null : algorithm.text();
        if (value == null || !SUPPORTED_SERVER_SIDE_ENCRYPTION_VALUES.contains(value)) {
            throw new AwsException("MalformedXML", S3_XML_SCHEMA_ERROR, 400);
        }
        XmlParser.XmlElement key = byDefault.child("KMSMasterKeyID");
        if (key == null) {
            return encryptionXml;
        }
        String keyId = key.text();
        if (!isKmsEncryption(value)) {
            throw S3ArgumentRefusals.invalidArgument(
                    "a KMSMasterKeyID is not applicable if the default sse algorithm is not aws:kms"
                            + " or aws:kms:dsse", "ApplyServerSideEncryptionByDefault", null);
        }
        if (hasControlCharacter(keyId)) {
            throw new AwsException("InvalidArgument",
                    "The KMSMasterKeyID you provided does not use valid characters", 400);
        }
        return encryptionXml;
    }

    private static boolean hasControlCharacter(String value) {
        return value.chars().anyMatch(character -> character < 0x20 || character == 0x7f);
    }

    public void deleteBucketEncryption(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        updateBucket(bucketName, bucket, () -> bucket.setEncryptionConfiguration(null));
    }

    /**
     * What AWS reports for a bucket nobody configured: since April 2023 every new bucket starts with
     * all four Block Public Access settings on. The bucket stores no configuration; the default is
     * applied when the configuration is read and when the write paths enforce it.
     */
    static final String DEFAULT_PUBLIC_ACCESS_BLOCK_XML = new XmlBuilder()
            .start("PublicAccessBlockConfiguration", AwsNamespaces.S3)
            .elem("BlockPublicAcls", true)
            .elem("IgnorePublicAcls", true)
            .elem("BlockPublicPolicy", true)
            .elem("RestrictPublicBuckets", true)
            .end("PublicAccessBlockConfiguration")
            .build();
    /** The settings a bucket starts with, which a CreateBucket's ACL is read against. */
    private static final S3BlockPublicAccessSettings NEW_BUCKET_BLOCK_PUBLIC_ACCESS =
            S3BlockPublicAccessSettings.parse(DEFAULT_PUBLIC_ACCESS_BLOCK_XML);

    public String getPublicAccessBlock(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        if (bucket.getPublicAccessBlockConfiguration() != null) {
            return bucket.getPublicAccessBlockConfiguration();
        }
        if (bucket.isPublicAccessBlockDeleted()) {
            throw new AwsException("NoSuchPublicAccessBlockConfiguration",
                    "The public access block configuration was not found", 404);
        }
        return DEFAULT_PUBLIC_ACCESS_BLOCK_XML;
    }

    public void putPublicAccessBlock(String bucketName, String xml) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        updateBucket(bucketName, bucket, () -> {
            bucket.setPublicAccessBlockConfiguration(xml);
            bucket.setPublicAccessBlockDeleted(false);
        });
    }

    public void deletePublicAccessBlock(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        updateBucket(bucketName, bucket, () -> {
            bucket.setPublicAccessBlockConfiguration(null);
            bucket.setPublicAccessBlockDeleted(true);
        });
    }

    /**
     * The Block Public Access settings in force on a bucket a call is made on: its own configuration combined with the
     * bucket owner account's, most restrictive wins. A bucket that does not resolve blocks nothing; the caller is about
     * to fail on NoSuchBucket anyway.
     */
    private S3BlockPublicAccessSettings resourceBlockPublicAccess(String bucketName) {
        return resolveBucketEntry(bucketName)
                .map(owned -> bucketBlockPublicAccess(owned.value()).mostRestrictive(
                        accountBlockPublicAccess(owned.account())))
                .orElse(S3BlockPublicAccessSettings.NONE);
    }

    private S3BlockPublicAccessSettings blockPublicAccessFor(Bucket bucket, String bucketOwnerAccount) {
        return bucketBlockPublicAccess(bucket)
                .mostRestrictive(accountBlockPublicAccess(bucketOwnerAccount))
                .mostRestrictive(accessPointBlockPublicAccess(bucket.getName()));
    }

    /** A bucket nobody configured enforces the default it reports; an explicit or deleted configuration does not. */
    private static S3BlockPublicAccessSettings bucketBlockPublicAccess(Bucket bucket) {
        if (bucket.getPublicAccessBlockConfiguration() == null && !bucket.isPublicAccessBlockDeleted()) {
            return S3BlockPublicAccessSettings.parse(DEFAULT_PUBLIC_ACCESS_BLOCK_XML);
        }
        return S3BlockPublicAccessSettings.parse(bucket.getPublicAccessBlockConfiguration());
    }

    /**
     * The Block Public Access settings in force, as on a bucket a call is made on ({@link #resourceBlockPublicAccess}),
     * on the bucket {@code bucketName} of the account {@code bucketAccountId} where that account is
     * {@code accountId}: the bucket of an access point of the same account. None for a bucket of another account or one
     * that does not resolve; the bucket is read in its own account's namespace, never in the caller's.
     */
    S3BlockPublicAccessSettings sameAccountBucketBlockPublicAccess(String bucketName, String bucketAccountId,
                                                                   String accountId) {
        if (bucketAccountId == null || !bucketAccountId.equals(accountId)) {
            return S3BlockPublicAccessSettings.NONE;
        }
        return resolveBucketEntryForAccount(bucketAccountId, bucketName)
                .filter(owned -> bucketAccountId.equals(owned.account()))
                .map(owned -> bucketBlockPublicAccess(owned.value()).mostRestrictive(
                        accountBlockPublicAccess(owned.account())))
                .orElse(S3BlockPublicAccessSettings.NONE);
    }

    S3BlockPublicAccessSettings accountBlockPublicAccess(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            return S3BlockPublicAccessSettings.NONE;
        }
        return accountPublicAccessBlockStore
                .getForAccount(accountId, ACCOUNT_PUBLIC_ACCESS_BLOCK_KEY)
                .map(S3BlockPublicAccessSettings::parse)
                .orElse(S3BlockPublicAccessSettings.NONE);
    }

    /**
     * Refuses {@code operation}, which would store {@code acl} on {@code bucketName} or its object {@code key} (null
     * for the bucket), where a Block Public Access setting in force refuses it a public ACL, as the generated table
     * says, with the denial {@link #blockPublicAccessDenied} words. AWS applies this whoever the caller is, so it does
     * not sit behind {@code enforce-auth}: the call fails for a signed and an unsigned caller alike.
     */
    private void rejectPublicAclWhenBlocked(String operation, String bucketName, String key, String acl) {
        if (acl == null || !S3AclPublicAccessEvaluator.aclIsPublic(acl)) {
            return;
        }
        Optional<BlockPublicAccessSetting> refusing = S3BlockPublicAccessRefusals.refusing(operation,
                resourceBlockPublicAccess(bucketName), accessPointBlockPublicAccess(bucketName),
                S3BlockPublicAccessSettings.NONE);
        if (refusing.isPresent()) {
            LOG.debugv("Block Public Access rejected a public ACL on {0} {1}", operation, bucketName);
            throw blockPublicAccessDenied(refusing.get(), operation, bucketName, key, currentAccessKeyId());
        }
    }

    /**
     * The AccessDenied the Block Public Access setting {@code setting} refuses {@code operation} on {@code key} in
     * {@code bucketName}, or on the bucket for a null key, with. Where AWS's emulator words the call's refusal with a
     * constant, the generated table gives it as the message ("public ACLs are prevented by the BlockPublicAcls setting
     * in S3 Block Public Access." for CreateMultipartUpload). Otherwise a caller signing with
     * {@code callerAccessKeyId} is named in S3's form of an access denied message ({@link AccessDeniedForms}), ending
     * with the reason the S3 user guide's 403 page gives the setting ("because public ACLs are prevented by the
     * BlockPublicAcls setting in S3 Block Public Access."); the action it names is the one the page's example of the
     * setting names where that example refuses the same call ({@code s3:CopyObject} for CopyObject), and the action
     * IAM authorizes the call as otherwise. An unsigned caller, or a setting the page gives no reason of its own, gets
     * the bare {@code Access Denied}.
     */
    private AwsException blockPublicAccessDenied(BlockPublicAccessSetting setting, String operation,
                                                 String bucketName, String key, String callerAccessKeyId) {
        String resource = key == null ? "/" + bucketName : "/" + bucketName + "/" + key;
        String worded = setting.messages().get(operation);
        if (worded != null) {
            return new AwsException("AccessDenied", worded, 403, Map.of("Resource", resource));
        }
        String partition = bucketPartition(bucketName);
        String resourceArn = key == null ? S3ResourceArns.bucket(partition, bucketName)
                : S3ResourceArns.object(partition, bucketName, key);
        String action = AccessDeniedMessages.blockPublicAccessAction(setting.name(), operation)
                .orElseGet(() -> S3ObjectActions.forOperation(operation));
        return resolveCaller(callerAccessKeyId)
                .flatMap(caller -> AccessDeniedMessages.blockPublicAccessReason(setting.name())
                        .flatMap(reason -> AccessDeniedForms.apiMessage("s3", caller.callerArn(), action,
                                resourceArn, reason)))
                .map(message -> new AwsException("AccessDenied", message, 403, Map.of("Resource", resource)))
                .orElseGet(() -> accessDeniedException(bucketName, key));
    }

    /** The access key the request being served is signed with; null outside a request or for an unsigned one. */
    private String currentAccessKeyId() {
        if (requestContextInstance == null || !requestContextInstance.isResolvable()) {
            return null;
        }
        try {
            return requestContextInstance.get().getAccessKeyId();
        } catch (ContextNotActiveException expected) {
            // Outside an active HTTP request scope there is no caller to name.
            return null;
        }
    }

    // --- Account-level (S3 Control) Public Access Block ---
    // AWS s3control PutPublicAccessBlock / GetPublicAccessBlock / DeletePublicAccessBlock,
    // keyed by AccountId (from the x-amz-account-id header). AWS LZA's
    // Custom::PutPublicAccessBlock custom resource drives these during the LoggingStack deploy.
    // S3ControlController checks the header against the caller before any of these run.

    public void putAccountPublicAccessBlock(String accountId, String configXml) {
        accountPublicAccessBlockStore.putForAccount(
                requireAccountId(accountId), ACCOUNT_PUBLIC_ACCESS_BLOCK_KEY, configXml);
    }

    public String getAccountPublicAccessBlock(String accountId) {
        return accountPublicAccessBlockStore
                .getForAccount(requireAccountId(accountId), ACCOUNT_PUBLIC_ACCESS_BLOCK_KEY)
                .orElseThrow(() -> new AwsException("NoSuchPublicAccessBlockConfiguration",
                        "The public access block configuration was not found", 404));
    }

    public void deleteAccountPublicAccessBlock(String accountId) {
        accountPublicAccessBlockStore.deleteForAccount(
                requireAccountId(accountId), ACCOUNT_PUBLIC_ACCESS_BLOCK_KEY);
    }

    /** The s3control {@code AccountId} shape: {@code pattern ^\d{12}$}. */
    private static final Pattern ACCOUNT_ID_PATTERN = Pattern.compile("\\d{12}");

    /**
     * The account id is the storage partition key for every account-level Block Public Access
     * operation, so a value outside the modelled shape would file a security configuration under
     * a partition no account can address again. Reject it before it reaches the store.
     */
    private static String requireAccountId(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw new AwsException("InvalidRequest",
                    "The x-amz-account-id header is required.", 400);
        }
        if (!ACCOUNT_ID_PATTERN.matcher(accountId).matches()) {
            throw new AwsException("InvalidRequest",
                    "The x-amz-account-id header must be a 12-digit AWS account ID.", 400);
        }
        return accountId;
    }

    public String getBucketOwnershipControls(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        if (bucket.getOwnershipControlsConfiguration() == null) {
            throw new AwsException("OwnershipControlsNotFoundError",
                    "The bucket ownership controls were not found.", 404);
        }
        return bucket.getOwnershipControlsConfiguration();
    }

    public void putBucketOwnershipControls(String bucketName, String ownershipControlsXml) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        validateOwnershipControls(ownershipControlsXml);
        if (XmlParser.containsValue(ownershipControlsXml, "ObjectOwnership", "BucketOwnerEnforced")
                && S3AclPublicAccessEvaluator.aclGrantsNonOwner(bucket.getAcl(), ownerId())) {
            throw new AwsException("InvalidBucketAclWithObjectOwnership",
                    "Bucket cannot have ACLs set with ObjectOwnership's BucketOwnerEnforced setting", 400);
        }
        updateBucket(bucketName, bucket, () -> bucket.setOwnershipControlsConfiguration(ownershipControlsXml));
    }

    /** Validates the same ownership document for direct S3 calls and CloudFormation templates. */
    public static void validateOwnershipControls(String xml) {
        if (!"OwnershipControls".equals(XmlParser.rootElementName(xml))) {
            throw new AwsException("MalformedXML", S3_XML_SCHEMA_ERROR, 400);
        }
        XmlParser.XmlElement controls = XmlParser.extractElementTree(xml, "OwnershipControls");
        long ruleCount = controls.count("Rule");
        if (ruleCount != 1) {
            throw new AwsException("MalformedXML", S3_XML_SCHEMA_ERROR, 400);
        }
        XmlParser.XmlElement rule = controls.child("Rule");
        XmlParser.XmlElement ownership = rule.child("ObjectOwnership");
        if (rule.count("ObjectOwnership") != 1 || ownership == null) {
            throw new AwsException("MalformedXML", S3_XML_SCHEMA_ERROR, 400);
        }
        if (!OBJECT_OWNERSHIP_VALUES.contains(ownership.text())) {
            throw new AwsException("MalformedXML", S3_XML_SCHEMA_ERROR, 400);
        }
    }

    public void deleteBucketOwnershipControls(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        updateBucket(bucketName, bucket, () -> bucket.setOwnershipControlsConfiguration(null));
    }

    public String getBucketReplication(String bucketName) {
        Bucket bucket = resolveBucket(bucketName)
                .orElseThrow(() -> noSuchBucket());
        if (bucket.getReplicationConfiguration() == null) {
            throw new AwsException("ReplicationConfigurationNotFoundError",
                    "The replication configuration was not found", 404);
        }
        return bucket.getReplicationConfiguration();
    }

    /**
     * Stores the bucket replication configuration for round-trip fidelity. The document is
     * validated minimally (well-formed as a whole, one {@code Role} and at least one {@code Rule}
     * with a {@code Destination/Bucket}) and stored verbatim; Floci performs no actual replication.
     */
    public void putBucketReplication(String bucketName, String replicationXml) {
        mutateBucket(bucketName, bucket -> {
            // The whole document is parsed, as S3 parses it: one that is not well-formed after its
            // configuration ends is refused, not stored for the part that parsed.
            XmlParser.XmlElement root = XmlParser.parseDocumentElementTree(replicationXml);
            if (root == null || !"ReplicationConfiguration".equals(root.name())) {
                throw new AwsException("MalformedXML",
                        "The XML you provided was not well-formed or did not validate against our published schema.",
                        400);
            }
            List<Map<String, List<String>>> rules = XmlParser.extractGroupsMulti(replicationXml, "Rule");
            // Role is a required scalar member of ReplicationConfiguration (botocore
            // s3/2006-03-01/service-2.json: "Role":{"shape":"Role"}, a string), read from the
            // configuration's own children and counted as Destination's Bucket is below: a second
            // Role, or one holding elements, does not validate, and the one Role there is is the
            // role IAM checks iam:PassRole on.
            List<XmlParser.XmlElement> roles = root.children().stream()
                    .filter(c -> "Role".equals(c.name())).toList();
            XmlParser.XmlElement role = roles.size() == 1 && roles.get(0).children().isEmpty() ? roles.get(0) : null;
            // A document-wide count of Rule vs Destination elements can't tell a well-formed
            // document from one where a rule has two Destinations and another has none (the
            // totals still balance). Destination is a direct child of Rule, so walking the parsed
            // element tree and inspecting each Rule's own children is the only way to require
            // that every rule carries exactly its own destination.
            List<XmlParser.XmlElement> ruleElements = root.children().stream()
                    .filter(c -> "Rule".equals(c.name())).toList();
            if (role == null || role.text().isBlank() || ruleElements.isEmpty()) {
                throw new AwsException("MalformedXML",
                        "The XML you provided was not well-formed or did not validate against our published schema.",
                        400);
            }
            // ReplicationRule/Status is Required: Yes with enum Enabled|Disabled. Storing an
            // out-of-enum status would have GetBucketReplication echo back a document AWS
            // would never have accepted.
            for (Map<String, List<String>> rule : rules) {
                List<String> statuses = rule.getOrDefault("Status", List.of());
                if (statuses.size() != 1 || !REPLICATION_RULE_STATUSES.contains(statuses.get(0))) {
                    throw new AwsException("MalformedXML",
                            "The XML you provided was not well-formed or did not validate against "
                                    + "our published schema.", 400);
                }
            }
            // Destination is Required: Yes on Rule, and ReplicationRuleAndOperator/Destination.Bucket
            // is Required: Yes on Destination — checked against each rule's own children, not the
            // document as a whole.
            for (XmlParser.XmlElement ruleElement : ruleElements) {
                List<XmlParser.XmlElement> ruleDestinations = ruleElement.children().stream()
                        .filter(c -> "Destination".equals(c.name())).toList();
                // Bucket is a required *scalar* member of Destination (botocore
                // s3/2006-03-01/service-2.json: "Bucket":{"shape":"BucketName"}), not a list.
                // child("Bucket") returns only the first match, so a Destination with two Bucket
                // elements must be counted explicitly rather than silently accepting the first.
                List<XmlParser.XmlElement> bucketElements = ruleDestinations.size() == 1
                        ? ruleDestinations.get(0).children().stream()
                                .filter(c -> "Bucket".equals(c.name())).toList()
                        : List.of();
                XmlParser.XmlElement bucketElement = bucketElements.size() == 1
                        ? bucketElements.get(0) : null;
                if (bucketElement == null || bucketElement.text().isBlank()) {
                    throw new AwsException("MalformedXML",
                            "The XML you provided was not well-formed or did not validate against "
                                    + "our published schema.", 400);
                }
            }
            bucket.setReplicationConfiguration(replicationXml);
        });
    }

    /** The {@code ReplicationRuleStatus} enum from the S3 model. */
    private static final Set<String> REPLICATION_RULE_STATUSES = Set.of("Enabled", "Disabled");

    public void deleteBucketReplication(String bucketName) {
        mutateBucket(bucketName, bucket -> bucket.setReplicationConfiguration(null));
    }

    /**
     * Stores the bucket Request Payment configuration. AWS only allows the values
     * {@code BucketOwner} and {@code Requester}; we accept either and reject anything
     * else with {@code MalformedXML} to match the real S3 behavior.
     */
    public void putBucketRequestPayment(String bucketName, String requestPaymentXml) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        String requestedPayer = XmlParser.extractFirst(requestPaymentXml, "Payer", null);
        if (requestedPayer == null) {
            throw new AwsException("MalformedXML",
                    "The XML you provided was not well-formed or did not validate against our published schema.",
                    400);
        }
        String payer = requestedPayer.trim();
        if (!"BucketOwner".equals(payer) && !"Requester".equals(payer)) {
            throw new AwsException("MalformedXML",
                    "The XML you provided was not well-formed or did not validate against our published schema.",
                    400);
        }
        updateBucket(bucketName, bucket, () -> bucket.setRequestPaymentPayer(payer));
    }

    /**
     * Returns the bucket Request Payment configuration as XML. Buckets that have
     * never been configured return the AWS default ({@code BucketOwner}); this matches
     * real S3, which never returns 404 for {@code GetBucketRequestPayment}.
     */
    public String getBucketRequestPayment(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        String payer = bucket.getRequestPaymentPayer() != null ? bucket.getRequestPaymentPayer() : "BucketOwner";
        return new XmlBuilder()
                .start("RequestPaymentConfiguration", AwsNamespaces.S3)
                .elem("Payer", payer)
                .end("RequestPaymentConfiguration")
                .build();
    }

    /**
     * Stores the bucket Transfer Acceleration state. The AccelerateConfiguration root
     * is required, so a body that does not parse to one is rejected with
     * {@code MalformedXML}; the Status element inside it is optional in the AWS schema,
     * so a configuration without one is accepted and leaves the stored state unchanged.
     * AWS only allows the values {@code Enabled} and {@code Suspended}.
     */
    public void putBucketAccelerateConfiguration(String bucketName, String accelerateXml) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        if (!"AccelerateConfiguration".equals(XmlParser.rootElementName(accelerateXml))) {
            throw new AwsException("MalformedXML",
                    "The XML you provided was not well-formed or did not validate against our published schema.",
                    400);
        }
        String requestedStatus = XmlParser.extractFirst(accelerateXml, "Status", null);
        if (requestedStatus == null) {
            return;
        }
        String status = requestedStatus.trim();
        if (!"Enabled".equals(status) && !"Suspended".equals(status)) {
            throw new AwsException("MalformedXML",
                    "The XML you provided was not well-formed or did not validate against our published schema.",
                    400);
        }
        updateBucket(bucketName, bucket, () -> bucket.setAccelerateStatus(status));
    }

    /**
     * Returns the bucket Transfer Acceleration state as XML. A bucket that has never
     * been configured returns an {@code AccelerateConfiguration} with no Status element
     * rather than an error, matching real S3.
     */
    public String getBucketAccelerateConfiguration(String bucketName) {
        Bucket bucket = bucketStore.get(bucketName)
                .orElseThrow(() -> noSuchBucket());
        return new XmlBuilder()
                .start("AccelerateConfiguration", AwsNamespaces.S3)
                .elem("Status", bucket.getAccelerateStatus())
                .end("AccelerateConfiguration")
                .build();
    }

    public record RestoreStatus(boolean inProgress, Instant expiryDate) { }

    public RestoreStatus restoreStatus(S3Object object) {
        return restoreStatus(object, clock.instant());
    }

    private static final String ARCHIVED_READ_MESSAGE = "The operation is not valid for the object's storage class";
    private static final String ARCHIVED_COPY_SOURCE_MESSAGE =
            "Operation is not valid for the source object's storage class";

    public void requireArchivedObjectReadable(S3Object object) {
        requireArchivedObjectReadable(object, ARCHIVED_READ_MESSAGE);
    }

    /** The bar is the same for a copy source, which S3 words for the object being copied from. */
    private void requireArchivedObjectReadable(S3Object object, String message) {
        if (isArchivedStorageClass(object.getStorageClass())) {
            RestoreStatus restore = restoreStatus(object);
            if (restore == null || restore.inProgress()) {
                throw new AwsException("InvalidObjectState", message, 403,
                        Map.of("StorageClass", object.getStorageClass()));
            }
        }
    }

    private static boolean isArchivedStorageClass(String storageClass) {
        return "GLACIER".equals(storageClass) || "DEEP_ARCHIVE".equals(storageClass);
    }

    private static RestoreStatus restoreStatus(S3Object object, Instant now) {
        Instant completedAt = object.getRestoreCompletionAt();
        Instant expiresAt = object.getRestoreExpiryAt();
        if (completedAt == null || expiresAt == null || !now.isBefore(expiresAt)) {
            return null;
        }
        return now.isBefore(completedAt)
                ? new RestoreStatus(true, null)
                : new RestoreStatus(false, expiresAt);
    }

    /** Returns true for a newly started restore, false when extending a completed restore. */
    public boolean restoreObject(String bucketName, String key, String versionId, String restoreXml) {
        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName)
                .orElseThrow(() -> noSuchBucket());
        synchronized (ownedBucket.value()) {
            S3Object object = copyObject(requireStoredObject(ownedBucket, bucketName, key, versionId));
            ParsedRestore request = parseRestore(restoreXml, object.getStorageClass());
            int days = request.days();
            if (!isArchivedStorageClass(object.getStorageClass())) {
                throw new AwsException("InvalidObjectState",
                        "Restore is not allowed for the object's current storage class", 403);
            }

            Instant now = clock.instant();
            RestoreStatus status = restoreStatus(object, now);
            if (status != null && status.inProgress()) {
                // A faster tier upgrades the running restore, keeping its due time and expiry;
                // the same or a slower tier asks for the restore already running.
                if (!isFasterTier(request.tier(), object.getRestoreTier())) {
                    throw new AwsException("RestoreAlreadyInProgress", "Object restore is already in progress", 409);
                }
                object.setRestoreTier(request.tier());
                putObjectMetadataForAccount(ownedBucket.account(), bucketName, key, object);
                return true;
            }
            object.setRestoreTier(request.tier());
            boolean started = status == null;
            try {
                Instant completedAt = started ? now.plusSeconds(restoreCompletionDelaySeconds) : now;
                Instant expiration = completedAt.plus(days, ChronoUnit.DAYS);
                Instant midnight = expiration.truncatedTo(ChronoUnit.DAYS);
                object.setRestoreCompletionAt(completedAt);
                // S3 rounds the temporary copy's expiry up to the next UTC midnight.
                object.setRestoreExpiryAt(expiration.equals(midnight)
                        ? midnight : midnight.plus(1, ChronoUnit.DAYS));
            } catch (DateTimeException | ArithmeticException e) {
                throw malformedRestoreRequest();
            }
            putObjectMetadataForAccount(ownedBucket.account(), bucketName, key, object);
            return started;
        }
    }

    private record ParsedRestore(int days, String tier) { }

    private static final List<String> RESTORE_TIERS_FASTEST_FIRST = List.of("Expedited", "Standard", "Bulk");

    private static boolean isFasterTier(String requested, String running) {
        return RESTORE_TIERS_FASTEST_FIRST.indexOf(requested)
                < RESTORE_TIERS_FASTEST_FIRST.indexOf(running == null ? "Standard" : running);
    }

    private static ParsedRestore parseRestore(String restoreXml, String storageClass) {
        XmlParser.XmlElement root = XmlParser.parseDocumentElementTree(restoreXml);
        if (root == null || !"RestoreRequest".equals(root.name()) || !root.text().isEmpty()
                || root.count("Days") != 1
                || root.count("Type") != 0 || root.count("SelectParameters") != 0
                || root.count("OutputLocation") != 0 || root.count("Tier") > 1
                || root.count("GlacierJobParameters") > 1 || root.count("Description") > 1
                || root.children().stream().anyMatch(child -> !Set.of("Days", "Tier",
                        "GlacierJobParameters", "Description").contains(child.name()))) {
            throw malformedRestoreRequest();
        }
        XmlParser.XmlElement daysElement = root.child("Days");
        if (!daysElement.children().isEmpty()) {
            throw malformedRestoreRequest();
        }
        XmlParser.XmlElement tier = root.child("Tier");
        String requestedTier = tier != null ? tier.text() : "Standard";
        if (tier != null) {
            validateRestoreTier(tier);
        }
        XmlParser.XmlElement glacierJobParameters = root.child("GlacierJobParameters");
        if (glacierJobParameters != null) {
            if (!glacierJobParameters.text().isEmpty() || glacierJobParameters.children().size() != 1
                    || glacierJobParameters.count("Tier") != 1) {
                throw malformedRestoreRequest();
            }
            XmlParser.XmlElement glacierTier = glacierJobParameters.child("Tier");
            validateRestoreTier(glacierTier);
            requestedTier = tier != null ? requestedTier : glacierTier.text();
        }
        XmlParser.XmlElement description = root.child("Description");
        if (description != null && !description.children().isEmpty()) {
            throw malformedRestoreRequest();
        }
        // Either tier element can ask for Expedited, whichever of the two requestedTier took.
        boolean expedited = "Expedited".equals(requestedTier)
                || glacierJobParameters != null && "Expedited".equals(glacierJobParameters.child("Tier").text());
        if ("DEEP_ARCHIVE".equals(storageClass) && expedited) {
            throw new AwsException("InvalidTier",
                    "Retrieval option is not supported by this storage class.", 400);
        }
        try {
            int days = Integer.parseInt(daysElement.text());
            if (days > 0) {
                return new ParsedRestore(days, requestedTier);
            }
            throw new AwsException("InvalidArgument", "restoration days should be at least 1", 400);
        } catch (NumberFormatException ignored) {
            // A non-numeric Days is a malformed request (non-positive Days answered InvalidArgument above).
        }
        throw malformedRestoreRequest();
    }

    private static void validateRestoreTier(XmlParser.XmlElement tier) {
        if (!tier.children().isEmpty() || !RESTORE_TIERS_FASTEST_FIRST.contains(tier.text())) {
            throw malformedRestoreRequest();
        }
    }

    private static AwsException malformedRestoreRequest() {
        return new AwsException("MalformedXML",
                "The XML you provided was not well-formed or did not validate against our published schema.", 400);
    }

    /** The ACL S3 creates with a resource {@code ownerAccount} owns, as the generated table gives its grants. */
    private static String defaultAclXml(String ownerAccount) {
        List<String> grants = tableGrants(ownerAccount, ownerAccount, IamAuthorizedActions.defaultAclGrants());
        return objectAclXml(ownerAccount, grants.toArray(new String[0]));
    }

    /**
     * Resolves the ACL to store for an object/bucket from a canned ACL and/or the explicit
     * ACL grant headers (x-amz-grant-read, x-amz-grant-write, x-amz-grant-full-control,
     * x-amz-grant-read-acp, x-amz-grant-write-acp). A canned ACL together with any grant header is
     * refused with 400 InvalidRequest, as S3 does; blank values count as absent. Grant headers give
     * the ACL their grants alone, the owner's included only where a header names it. Returns null if
     * neither is set, so callers can fall back to a pre-existing ACL (e.g. an explicit
     * AccessControlPolicy XML body).
     */
    String resolveObjectAclXml(String cannedAcl, String grantRead, String grantWrite,
                                String grantFullControl, String grantReadAcp, String grantWriteAcp) {
        return resolveObjectAclXml(ownerId(), ownerId(), cannedAcl, grantRead, grantWrite,
                grantFullControl, grantReadAcp, grantWriteAcp);
    }

    /**
     * As {@link #resolveObjectAclXml(String, String, String, String, String, String)}, for a resource
     * {@code ownerAccount} owns in a bucket {@code bucketOwnerAccount} owns, the owner a canned ACL's grant to the
     * bucket owner names.
     */
    private String resolveObjectAclXml(String ownerAccount, String bucketOwnerAccount, String cannedAcl,
                                       String grantRead, String grantWrite,
                                       String grantFullControl, String grantReadAcp,
                                       String grantWriteAcp) {
        boolean hasGrants = !isBlank(grantRead) || !isBlank(grantWrite) || !isBlank(grantFullControl)
                || !isBlank(grantReadAcp) || !isBlank(grantWriteAcp);
        if (!isBlank(cannedAcl) && hasGrants) {
            throw new AwsException("InvalidRequest", "Specifying both Canned ACLs and Header Grants is not allowed", 400);
        }
        if (!isBlank(cannedAcl)) {
            return cannedAclXml(ownerAccount, bucketOwnerAccount, cannedAcl);
        }
        if (!hasGrants) {
            return null;
        }
        List<String> grants = new ArrayList<>();
        grantHeaders(grantRead, grantWrite, grantFullControl, grantReadAcp, grantWriteAcp)
                .forEach((permission, header) -> appendGrantHeader(grants, header, permission));
        return objectAclXml(ownerAccount, grants.toArray(new String[0]));
    }

    /** Each {@code x-amz-grant-*} header of a request, by the ACL permission it grants. */
    private static Map<String, String> grantHeaders(String grantRead, String grantWrite, String grantFullControl,
                                                    String grantReadAcp, String grantWriteAcp) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("READ", grantRead);
        headers.put("WRITE", grantWrite);
        headers.put("FULL_CONTROL", grantFullControl);
        headers.put("READ_ACP", grantReadAcp);
        headers.put("WRITE_ACP", grantWriteAcp);
        return headers;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    // Matches a single grantee token from an x-amz-grant-* header value, e.g.
    // uri="http://acs.amazonaws.com/groups/global/AllUsers" or id="<canonical-id>". AWS allows
    // a comma-separated list of these per header.
    private static final Pattern GRANTEE_TOKEN_PATTERN = Pattern.compile("(uri|id|emailAddress)=\"([^\"]*)\"");
    private static final String CANONICAL_USER_GRANTEE = "id";
    private static final String GROUP_GRANTEE = "uri";

    private void appendGrantHeader(List<String> grants, String headerValue, String permission) {
        if (isBlank(headerValue)) {
            return;
        }
        Matcher matcher = GRANTEE_TOKEN_PATTERN.matcher(headerValue);
        boolean matched = false;
        while (matcher.find()) {
            matched = true;
            grants.add(granteeGrant(matcher.group(1), matcher.group(2), permission));
        }
        if (!matched) {
            throw new AwsException("InvalidArgument", "Malformed ACL grant header: " + headerValue, 400);
        }
    }

    private String granteeGrant(String granteeType, String granteeValue, String permission) {
        return switch (granteeType) {
            case "uri" -> groupGrant(granteeValue, permission);
            // Floci has no directory of external accounts, so an explicit CanonicalUser grant is
            // stored using the caller-supplied ID verbatim as both ID and display name.
            case "id" -> canonicalUserGrant(granteeValue, granteeValue, permission);
            default -> throw new AwsException("NotImplemented",
                    "Explicit ACL grants by emailAddress are not supported.", 501);
        };
    }

    /**
     * The ACL the canned ACL {@code cannedAcl} gives a resource {@code ownerAccount} owns in a bucket
     * {@code bucketOwnerAccount} owns, as the S3 user guide's ACL overview says S3 makes it ("it adds the predefined
     * grants to the ACL of the resource"): the default ACL's grants, then the canned ACL's, as the generated table
     * gives them.
     */
    private static String cannedAclXml(String ownerAccount, String bucketOwnerAccount, String cannedAcl) {
        IamAuthorizedActions.CannedAcl canned = IamAuthorizedActions.cannedAcl(cannedAcl)
                .orElseThrow(() -> new AwsException("InvalidArgument", "Unsupported x-amz-acl value: " + cannedAcl,
                        400));
        List<IamAuthorizedActions.AclGrant> grants = new ArrayList<>(IamAuthorizedActions.defaultAclGrants());
        grants.addAll(canned.grants());
        return objectAclXml(ownerAccount,
                tableGrants(ownerAccount, bucketOwnerAccount, grants).toArray(new String[0]));
    }

    /**
     * Each grant of {@code grants} as an ACL grant element, a grant to an owner given to the bucket's
     * ({@code bucketOwnerAccount}) where it names the bucket owner, else to the resource's ({@code ownerAccount}); a
     * permission a grant the grantee already holds covers is left out, as is a grantee the overview gives no ID for
     * (the Amazon EC2 of aws-exec-read).
     */
    private static List<String> tableGrants(String ownerAccount, String bucketOwnerAccount,
                                            List<IamAuthorizedActions.AclGrant> grants) {
        Map<String, List<String>> held = new HashMap<>();
        List<String> found = new ArrayList<>();
        for (IamAuthorizedActions.AclGrant grant : grants) {
            if (!grant.toGroup() && !grant.toOwner()) {
                continue;
            }
            String grantee = grant.toGroup() ? grant.value()
                    : AwsCanonicalUserId.forAccount(grant.toBucketOwner() ? bucketOwnerAccount : ownerAccount);
            List<String> permissions = held.computeIfAbsent(grantee, key -> new ArrayList<>());
            for (String permission : grant.permissions()) {
                if (permissions.stream().noneMatch(had -> IamAuthorizedActions.aclPermissionCovers(had, permission))) {
                    permissions.add(permission);
                    found.add(grant.toGroup() ? groupGrant(grantee, permission)
                            : canonicalUserGrant(grantee, DEFAULT_OWNER_DISPLAY_NAME, permission));
                }
            }
        }
        return found;
    }

    static String normalizeServerSideEncryption(String serverSideEncryption) {
        if (serverSideEncryption == null) {
            return null;
        }

        String normalized = serverSideEncryption.trim();
        if (normalized.isEmpty()) {
            return null;
        }

        if (!SUPPORTED_SERVER_SIDE_ENCRYPTION_VALUES.contains(normalized)) {
            throw new AwsException("InvalidArgument",
                    "Unsupported x-amz-server-side-encryption value: " + normalized, 400);
        }

        return normalized;
    }

    /**
     * Whether a write's SSE-C headers ask for a customer-provided key, as the write reads them
     * ({@link #validateSseCustomerKey}): any of the three with text, a blank one being no header. A write asking for
     * none is encrypted under the bucket's default.
     */
    static boolean namesCustomerKey(String algorithm, String key, String keyMd5) {
        return hasText(algorithm) || hasText(key) || hasText(keyMd5);
    }

    static SseCustomerKey validateSseCustomerKey(String algorithm, String key, String keyMd5) {
        if (!namesCustomerKey(algorithm, key, keyMd5)) {
            return null;
        }
        if (!hasText(algorithm) || !hasText(key) || !hasText(keyMd5)) {
            throw new AwsException("InvalidRequest",
                    "SSE-C requests require algorithm, key, and key MD5 headers.", 400);
        }
        String normalizedAlgorithm = algorithm.trim();
        if (!SSE_C_ALGORITHM.equals(normalizedAlgorithm)) {
            throw new AwsException("InvalidArgument",
                    "Unsupported x-amz-server-side-encryption-customer-algorithm value: " + normalizedAlgorithm, 400);
        }
        String normalizedKey = key.trim();
        String computedMd5 = computeSseCustomerKeyMd5(normalizedKey);
        if (!computedMd5.equals(keyMd5.trim())) {
            throw new AwsException("InvalidDigest",
                    "The x-amz-server-side-encryption-customer-key-MD5 value is invalid.", 400);
        }
        return new SseCustomerKey(normalizedAlgorithm, computedMd5);
    }

    static void validateSseCustomerAccess(S3Object object, String algorithm, String key, String keyMd5) {
        if (object.getSseCustomerAlgorithm() == null) {
            return;
        }
        SseCustomerKey requestKey = validateSseCustomerKey(algorithm, key, keyMd5);
        if (requestKey == null) {
            throw new AwsException("InvalidRequest",
                    "SSE-C encrypted objects require customer key headers.", 400);
        }
        if (!object.getSseCustomerAlgorithm().equals(requestKey.algorithm()) ||
                !object.getSseCustomerKeyMd5().equals(requestKey.keyMd5())) {
            throw new AwsException("AccessDenied",
                    "The provided SSE-C customer key does not match the object.", 403);
        }
    }

    static void validateSseCustomerAccess(MultipartUpload upload, String algorithm, String key, String keyMd5) {
        if (upload.getSseCustomerAlgorithm() == null) {
            if (hasText(algorithm) || hasText(key) || hasText(keyMd5)) {
                throw new AwsException("InvalidRequest",
                        "SSE-C headers are not valid for multipart uploads initiated without SSE-C.", 400);
            }
            return;
        }
        SseCustomerKey requestKey = validateSseCustomerKey(algorithm, key, keyMd5);
        if (requestKey == null) {
            throw new AwsException("InvalidRequest",
                    "SSE-C multipart uploads require customer key headers.", 400);
        }
        if (!upload.getSseCustomerAlgorithm().equals(requestKey.algorithm()) ||
                !upload.getSseCustomerKeyMd5().equals(requestKey.keyMd5())) {
            throw new AwsException("AccessDenied",
                    "The provided SSE-C customer key does not match the multipart upload.", 403);
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static void rejectConflictingServerSideEncryption(String serverSideEncryption, SseCustomerKey sseCustomerKey) {
        if (serverSideEncryption != null && sseCustomerKey != null) {
            throw new AwsException("InvalidRequest",
                    "SSE-C cannot be combined with x-amz-server-side-encryption.", 400);
        }
    }

    private void rejectBlockedSseCustomerEncryption(Bucket bucket, String bucketName, String key,
                                                    SseCustomerKey customerKey) {
        if (customerKey == null || !blocksSseCustomerEncryption(bucket)) {
            return;
        }
        throw accessDeniedException(bucketName, key);
    }

    private boolean blocksSseCustomerEncryptionByDefault(Bucket bucket) {
        String region = bucket.getRegion() != null ? bucket.getRegion()
                : regionResolver != null ? regionResolver.getDefaultRegion() : null;
        return !"me-south-1".equals(region) && !"me-central-1".equals(region); // partition-literal: S3 exempts Bahrain and UAE from default SSE-C blocking
    }

    private boolean blocksSseCustomerEncryption(Bucket bucket) {
        if (bucket.getEncryptionConfiguration() == null) {
            return blocksSseCustomerEncryptionByDefault(bucket);
        }
        XmlParser.XmlElement root = XmlParser.parseDocumentElementTree(bucket.getEncryptionConfiguration());
        XmlParser.XmlElement rule = root == null ? null : root.child("Rule");
        XmlParser.XmlElement blocked = rule == null ? null : rule.child("BlockedEncryptionTypes");
        if (blocked == null) {
            return blocksSseCustomerEncryptionByDefault(bucket);
        }
        return blocked.children().size() != 1
                || !"EncryptionType".equals(blocked.children().getFirst().name())
                || !"NONE".equals(blocked.children().getFirst().text());
    }

    /**
     * Whether a request or a stored object carries a KMS key id without {@code aws:kms} or
     * {@code aws:kms:dsse} encryption: the id only means something with one of those algorithms,
     * and AWS refuses a write that carries it with any other algorithm or with none, an empty
     * value included.
     */
    static boolean kmsKeyIdWithoutKmsEncryption(String serverSideEncryption, String sseKmsKeyId) {
        return sseKmsKeyId != null
                && !"aws:kms".equals(serverSideEncryption)
                && !"aws:kms:dsse".equals(serverSideEncryption);
    }

    private static void rejectKmsKeyIdWithoutKmsEncryption(String serverSideEncryption, String sseKmsKeyId) {
        if (kmsKeyIdWithoutKmsEncryption(serverSideEncryption, sseKmsKeyId)) {
            throw new AwsException("InvalidArgument",
                    "Server Side Encryption with AWS KMS managed key requires HTTP header x-amz-server-side-encryption : aws:kms", 400);
        }
    }

    private static String computeSseCustomerKeyMd5(String key) {
        try {
            byte[] decodedKey = Base64.getDecoder().decode(key.trim());
            if (decodedKey.length != SSE_C_KEY_BYTES) {
                throw new AwsException("InvalidArgument",
                        "The x-amz-server-side-encryption-customer-key must be a 256-bit key.", 400);
            }
            return Base64.getEncoder().encodeToString(Digests.md5(decodedKey));
        }
        catch (IllegalArgumentException e) {
            throw new AwsException("InvalidArgument",
                    "The x-amz-server-side-encryption-customer-key value is not valid base64.", 400);
        }
    }

    record SseCustomerKey(String algorithm, String keyMd5) {}

    /** A server-side encryption and the KMS key id that came with it; {@link #keptKmsKeyId()} applies the rule that keeps it. */
    record ObjectEncryption(String algorithm, String kmsKeyId) {

        /** The key id this encryption keeps: only {@code aws:kms} and {@code aws:kms:dsse} carry one. */
        String keptKmsKeyId() {
            return usesKms() ? kmsKeyId : null;
        }

        /**
         * The KMS key this encryption encrypts with: the one it keeps, else, using KMS, the key the generated table
         * gives a write naming none ({@link IamAuthorizedActions#defaultKmsKey}): "If an AWS KMS key Amazon Resource
         * Name (ARN) or alias is not provided at request time or through the bucket's default encryption
         * configuration, the AWS managed key (aws/s3) from the uploading account is used". Null for none using KMS.
         */
        String kmsKeyName() {
            String kept = keptKmsKeyId();
            return kept != null || !usesKms() ? kept : IamAuthorizedActions.defaultKmsKey("s3");
        }

        /** Whether S3 asks AWS KMS for the keys of this encryption: {@code aws:kms} and {@code aws:kms:dsse}. */
        boolean usesKms() {
            return isKmsEncryption(algorithm);
        }
    }

    /** The header a write provides encryption context pairs of its own in. */
    static final String ENCRYPTION_CONTEXT_HEADER = "x-amz-server-side-encryption-context";

    /** Reads an {@link #ENCRYPTION_CONTEXT_HEADER} value whole: one JSON value, and nothing after it. */
    private static final ObjectReader ENCRYPTION_CONTEXT_READER = JacksonConfig.jsonMapper().reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /**
     * The encryption context pairs a write provides in {@link #ENCRYPTION_CONTEXT_HEADER}, as the PutObject reference
     * says it holds them ("The value of this header is a Base64 encoded string of a UTF-8 encoded JSON, which contains
     * the encryption context as key-value pairs"); null for a write sending none. Any other value is refused with the
     * InvalidArgument S3 answers, naming the header.
     */
    public static Map<String, String> providedEncryptionContext(String header) {
        if (header == null) {
            return null;
        }
        JsonNode context;
        try {
            context = ENCRYPTION_CONTEXT_READER.readTree(StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(Base64.getDecoder().decode(header))).toString());
        } catch (IllegalArgumentException | CharacterCodingException | JacksonException ignored) {
            // Not Base64, not UTF-8, or not one JSON value: S3 answers with its own InvalidArgument, naming the header.
            throw malformedEncryptionContext(header);
        }
        if (context == null || !context.isObject()) {
            throw malformedEncryptionContext(header);
        }
        Map<String, String> pairs = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> pair : context.properties()) {
            if (!pair.getValue().isString()) {
                throw malformedEncryptionContext(header);
            }
            pairs.put(pair.getKey(), pair.getValue().stringValue(null));
        }
        return pairs;
    }

    private static AwsException malformedEncryptionContext(String header) {
        return S3ArgumentRefusals.invalidArgument("The header '" + ENCRYPTION_CONTEXT_HEADER + "' shall be"
                + " Base64-encoded UTF-8 string holding JSON which represents a string-string map",
                ENCRYPTION_CONTEXT_HEADER, header);
    }

    /**
     * Whether an object or upload written to {@code bucket} under {@code encryption} uses an S3 Bucket Key: only one
     * under SSE-KMS ("S3 Bucket Keys aren't supported for dual-layer server-side encryption with AWS Key Management
     * Service (AWS KMS) keys (DSSE-KMS)"), as the write's {@code requested} choice says where it makes one ("you can
     * include the x-amz-server-side-encryption-bucket-key-enabled header with a true or false value in your request,
     * to override the bucket setting"), else as the bucket's default encryption does ("If you submit a PUT or COPY
     * request for a KMS-encrypted object into a bucket with S3 Bucket Keys enabled, your object level operation will
     * automatically use S3 Bucket Keys unless you disable the keys in the request header").
     */
    private static boolean usesBucketKey(Bucket bucket, ObjectEncryption encryption, Boolean requested) {
        if (!"aws:kms".equals(encryption.algorithm())) {
            return false;
        }
        if (requested != null) {
            return requested;
        }
        XmlParser.XmlElement rule = encryptionRule(bucket);
        XmlParser.XmlElement enabled = rule == null ? null : rule.child("BucketKeyEnabled");
        return enabled != null && "true".equalsIgnoreCase(enabled.text().trim());
    }

    /** The encryption context pairs an object or upload under {@code encryption} keeps: none where KMS is not used. */
    private static Map<String, String> keptEncryptionContext(ObjectEncryption encryption, Map<String, String> pairs) {
        return encryption.usesKms() && pairs != null ? new LinkedHashMap<>(pairs) : null;
    }

    /**
     * The encryption S3 applies to an object written to {@code bucket} without encryption headers: the
     * bucket's default encryption, read from the first rule's {@code ApplyServerSideEncryptionByDefault},
     * or SSE-S3 ({@code AES256}) for a bucket with none, the base level of encryption S3 has applied to
     * every bucket since January 5, 2023. A stored configuration that does not parse everywhere, or has no
     * supported algorithm there, counts as none.
     */
    private static ObjectEncryption defaultEncryption(Bucket bucket) {
        XmlParser.XmlElement rule = encryptionRule(bucket);
        XmlParser.XmlElement byDefault = rule == null ? null : rule.child("ApplyServerSideEncryptionByDefault");
        XmlParser.XmlElement algorithm = byDefault == null ? null : byDefault.child("SSEAlgorithm");
        if (algorithm == null || !SUPPORTED_SERVER_SIDE_ENCRYPTION_VALUES.contains(algorithm.text())) {
            return new ObjectEncryption("AES256", null);
        }
        XmlParser.XmlElement key = byDefault.child("KMSMasterKeyID");
        return new ObjectEncryption(algorithm.text(), key == null || key.text().isBlank() ? null : key.text());
    }

    /** The {@code Rule} of {@code bucket}'s default encryption configuration; null for a bucket with none. */
    private static XmlParser.XmlElement encryptionRule(Bucket bucket) {
        XmlParser.XmlElement root = XmlParser.parseDocumentElementTree(bucket.getEncryptionConfiguration());
        return root == null ? null : root.child("Rule");
    }

    record SseCustomerHeaders(String algorithm, String key, String keyMd5) {
        static final SseCustomerHeaders EMPTY = new SseCustomerHeaders(null, null, null);
    }

    private static String canonicalUserGrant(String id, String displayName, String permission) {
        return new XmlBuilder()
                .start("Grant")
                .raw("<Grantee xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:type=\"CanonicalUser\">")
                .elem("ID", id)
                .elem("DisplayName", displayName)
                .raw("</Grantee>")
                .elem("Permission", permission)
                .end("Grant")
                .build();
    }

    private static String groupGrant(String uri, String permission) {
        return new XmlBuilder()
                .start("Grant")
                .raw("<Grantee xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:type=\"Group\">")
                .elem("URI", uri)
                .raw("</Grantee>")
                .elem("Permission", permission)
                .end("Grant")
                .build();
    }

    private static String objectAclXml(String ownerAccount, String... grants) {
        XmlBuilder xml = new XmlBuilder()
                .start("AccessControlPolicy")
                .start("Owner")
                .elem("ID", AwsCanonicalUserId.forAccount(ownerAccount))
                .elem("DisplayName", DEFAULT_OWNER_DISPLAY_NAME)
                .end("Owner")
                .start("AccessControlList");
        for (String grant : grants) {
            xml.raw(grant);
        }
        return xml.end("AccessControlList")
                .end("AccessControlPolicy")
                .build();
    }

    private String notificationBucketArn(String bucketName, String region) {
        String partition = regionResolver != null
                ? regionResolver.partitionForRegion(region) : AwsRegions.partitionFor(region);
        return S3ResourceArns.bucket(partition, bucketName);
    }

    private boolean mayDeliverNotification(String namespace, String destinationArn, String bucketArn, String owner) {
        if (!enforceIam) {
            return true;
        }
        List<String> actions = IamAuthorizedActions.grantedTo("s3", namespace);
        return !actions.isEmpty() && actions.stream().allMatch(action ->
                serviceCalls.authorize("s3", action, destinationArn, bucketArn, owner) == Decision.ALLOW);
    }

    private void fireNotifications(String bucketName, String key, String eventName, S3Object obj) {
        fireNotifications(bucketName, key, eventName, obj, eventSequencer(eventName, obj));
    }

    /**
     * Fires the event with a {@code sequencer} the caller took under the bucket lock, so it orders
     * against other writes to the key the way they were applied, however late the event is built.
     */
    private void fireNotifications(String bucketName, String key, String eventName, S3Object obj,
                                   String sequencer) {
        if (s3UpdatedEvent != null && eventName.startsWith("ObjectCreated")) {
            s3UpdatedEvent.fire(new S3ObjectUpdatedEvent(bucketName, key));
        }
        if (sqsService == null && snsService == null && lambdaService == null
                && lambdaServiceProvider == null && lambdaInvoker == null && eventBridgeService == null) {
            return;
        }
        AccountAwareStorageBackend.OwnedEntry<Bucket> ownedBucket = resolveBucketEntry(bucketName).orElse(null);
        if (ownedBucket == null) {
            return;
        }
        Bucket bucket = ownedBucket.value();
        NotificationConfiguration config = bucket.getNotificationConfiguration();
        if (config == null || config.isEmpty()) {
            return;
        }

        String region = listedBucketRegion(bucket);
        String eventTime = DateTimeFormatter.ISO_INSTANT.format(Instant.now());
        String requestId = UUID.randomUUID().toString();
        String bucketArn = notificationBucketArn(bucketName, region);
        ObjectNode event = buildS3Event(bucketName, key, eventName, obj, region, bucketArn, ownedBucket.account(),
                bucket.isVersioningEnabled(), sequencer, eventTime, requestId);

        for (QueueNotification qn : config.getQueueConfigurations()) {
            if (qn.events().stream().anyMatch(p -> matchesEvent(p, eventName)) && qn.matchesKey(key)) {
                try {
                    if (!mayDeliverNotification("sqs", qn.queueArn(), bucketArn, ownedBucket.account())) {
                        continue;
                    }
                    String eventJson = notificationEventJson(event, qn.id());
                    sqsService.sendMessage(sqsUrlFromArn(qn.queueArn()), eventJson, null,
                            extractRegionFromArn(qn.queueArn()));
                    LOG.debugv("Fired S3 event {0} to SQS {1}", eventName, qn.queueArn());
                } catch (Exception e) {
                    LOG.warnv("Failed to deliver S3 event to SQS {0}: {1}", qn.queueArn(), e.getMessage());
                }
            }
        }

        for (TopicNotification tn : config.getTopicConfigurations()) {
            if (tn.events().stream().anyMatch(p -> matchesEvent(p, eventName)) && tn.matchesKey(key)) {
                try {
                    if (!mayDeliverNotification("sns", tn.topicArn(), bucketArn, ownedBucket.account())) {
                        continue;
                    }
                    String eventJson = notificationEventJson(event, tn.id());
                    snsService.publish(tn.topicArn(), null, eventJson, "Amazon S3 Notification",
                            extractRegionFromArn(tn.topicArn()));
                    LOG.debugv("Fired S3 event {0} to SNS {1}", eventName, tn.topicArn());
                } catch (Exception e) {
                    LOG.warnv("Failed to deliver S3 event to SNS {0}: {1}", tn.topicArn(), e.getMessage());
                }
            }
        }

        if (lambdaInvoker != null || resolveLambdaService() != null) {
            for (LambdaNotification ln : config.getLambdaFunctionConfigurations()) {
                if (ln.events().stream().anyMatch(p -> matchesEvent(p, eventName)) && ln.matchesKey(key)) {
                    try {
                        String lambdaRegion = extractRegionFromArn(ln.functionArn());
                        String functionName = extractLambdaFunctionName(ln.functionArn());
                        if (lambdaRegion == null || functionName == null) {
                            throw new AwsException("InvalidParameterValueException",
                                    "Invalid Lambda function ARN: " + ln.functionArn(), 400);
                        }
                        if (!mayDeliverNotification("lambda", ln.functionArn(), bucketArn, ownedBucket.account())) {
                            continue;
                        }
                        String eventJson = notificationEventJson(event, ln.id());
                        invokeLambda(lambdaRegion, ln.functionArn(), eventJson.getBytes(StandardCharsets.UTF_8));
                        LOG.debugv("Fired S3 event {0} to Lambda {1}", eventName, ln.functionArn());
                    } catch (Exception e) {
                        LOG.warnv("Failed to deliver S3 event to Lambda {0}: {1}", ln.functionArn(), e.getMessage());
                    }
                }
            }
        }

        if (config.isEventBridgeEnabled() && eventBridgeService != null) {
            try {
                String detailType = switch (eventName) {
                    case "ObjectAnnotation:Put" -> "Object Annotation Created";
                    case "ObjectAnnotation:Delete" -> "Object Annotation Removed";
                    case "ObjectTagging:Put" -> "Object Tags Added";
                    case "ObjectTagging:Delete" -> "Object Tags Deleted";
                    default -> eventName.startsWith("ObjectCreated") ? "Object Created" : "Object Deleted";
                };
                Map<String, Object> entry = EventBridgeService.serviceEventEntry("aws.s3", detailType,
                        buildS3EventBridgeDetail(bucketName, key, eventName, obj, region),
                        bucketArn);
                String busAccount = ownedBucket.account().equals(ownerId()) ? null : ownedBucket.account();
                eventBridgeService.putEvents(List.of(entry), region, busAccount);
                LOG.debugv("Fired S3 event {0} to EventBridge default bus", eventName);
            } catch (Exception e) {
                LOG.warnv("Failed to deliver S3 event to EventBridge: {0}", e.getMessage());
            }
        }
    }

    private String buildS3EventBridgeDetail(String bucketName, String key, String eventName,
                                            S3Object obj, String region) {
        try {
            long size = obj != null ? obj.getSize() : 0;
            String eTag = obj != null && obj.getETag() != null ? obj.getETag().replace("\"", "") : "";
            ObjectNode detail = objectMapper.createObjectNode();
            detail.put("version", "0");
            ObjectNode bucketNode = detail.putObject("bucket");
            bucketNode.put("name", bucketName);
            ObjectNode objectNode = detail.putObject("object");
            objectNode.put("key", key);
            objectNode.put("size", size);
            objectNode.put("etag", eTag);
            if (obj != null && obj.getVersionId() != null) {
                objectNode.put("version-id", obj.getVersionId());
            }
            detail.put("request-id", UUID.randomUUID().toString());
            // A lifecycle deletion is S3's own: "source-ip-address - ... Only present for events
            // triggered by an S3 request."
            if (isLifecycleEvent(eventName)) {
                detail.put("requester", ServicePrincipals.of("s3"));
            } else {
                detail.put("requester", "aws:emulator");
                detail.put("source-ip-address", "127.0.0.1");
            }
            String reason = eventBridgeReason(eventName);
            if (reason != null) {
                detail.put("reason", reason);
            }
            String deletionType = eventBridgeDeletionType(eventName);
            if (deletionType != null) {
                detail.put("deletion-type", deletionType);
            }
            return objectMapper.writeValueAsString(detail);
        } catch (Exception e) {
            return "{}";
        }
    }

    /**
     * EventBridge names the API rather than the classic notification event. Object Tags Added
     * and Object Tags Deleted carry no reason, so tagging events return null.
     */
    private static String eventBridgeReason(String eventName) {
        return switch (eventName) {
            case "ObjectTagging:Put", "ObjectTagging:Delete" -> null;
            case "ObjectCreated:Put" -> "PutObject";
            case "ObjectCreated:Post" -> "POST Object";
            case "ObjectCreated:Copy" -> "CopyObject";
            case "ObjectCreated:CompleteMultipartUpload" -> "CompleteMultipartUpload";
            case "ObjectRemoved:Delete", "ObjectRemoved:DeleteMarkerCreated" -> "DeleteObject";
            case "ObjectAnnotation:Put" -> "PutObjectAnnotation";
            case "ObjectAnnotation:Delete" -> "DeleteObjectAnnotation";
            default -> isLifecycleEvent(eventName) ? "Lifecycle Expiration" : eventName;
        };
    }

    private static boolean isLifecycleEvent(String eventName) {
        return eventName.startsWith(LIFECYCLE_EXPIRATION_EVENT + ":");
    }

    private static String eventBridgeDeletionType(String eventName) {
        return switch (eventName) {
            case "ObjectRemoved:Delete", "LifecycleExpiration:Delete" -> "Permanently Deleted";
            case "ObjectRemoved:DeleteMarkerCreated", "LifecycleExpiration:DeleteMarkerCreated" -> "Delete Marker Created";
            default -> null;
        };
    }

    private boolean matchesEvent(String pattern, String eventName) {
        String full = "s3:" + eventName;
        if (pattern.endsWith("*")) {
            return full.startsWith(pattern.substring(0, pattern.length() - 1));
        }
        return full.equals(pattern);
    }

    private String sqsUrlFromArn(String arn) {
        try {
            return AwsArnUtils.arnToQueueUrl(arn, baseUrl);
        } catch (IllegalArgumentException e) {
            return arn;
        }
    }

    private static String extractRegionFromArn(String arn) {
        return AwsArnUtils.regionOrDefault(arn, null);
    }

    private static String extractLambdaFunctionName(String functionArn) {
        if (functionArn == null) {
            return null;
        }
        int functionMarker = functionArn.indexOf(":function:");
        if (functionMarker < 0) {
            return null;
        }
        return functionArn.substring(functionMarker + ":function:".length());
    }

    private LambdaService resolveLambdaService() {
        if (lambdaService != null) {
            return lambdaService;
        }
        if (lambdaServiceProvider != null && lambdaServiceProvider.isResolvable()) {
            return lambdaServiceProvider.get();
        }
        return null;
    }

    private void invokeLambda(String region, String functionName, byte[] payload) {
        if (lambdaInvoker != null) {
            lambdaInvoker.invoke(region, functionName, payload, InvocationType.Event);
            return;
        }
        LambdaService service = resolveLambdaService();
        if (service != null) {
            service.invoke(region, functionName, payload, InvocationType.Event);
        }
    }

    private ObjectNode buildS3Event(String bucketName, String key, String eventName,
                                    S3Object obj, String region, String bucketArn, String bucketOwner,
                                    boolean isVersionEnabled, String sequencer,
                                    String eventTime, String requestId) {
        try {
            long size = obj != null ? obj.getSize() : 0;
            String eTag = obj != null && obj.getETag() != null ? obj.getETag().replace("\"", "") : "";
            ObjectNode bucketNode = objectMapper.createObjectNode();
            bucketNode.put("name", bucketName);
            bucketNode.putObject("ownerIdentity").put("principalId", bucketOwner);
            bucketNode.put("arn", bucketArn);

            ObjectNode objectNode = objectMapper.createObjectNode();
            objectNode.put("key", formEncodedKey(key));
            objectNode.put("size", size);
            objectNode.put("eTag", eTag);
            if(isVersionEnabled) {
                String versionId = obj !=null && obj.getVersionId()!=null ? obj.getVersionId() : "";
                objectNode.put("versionId", versionId);
            }
            objectNode.put("sequencer", sequencer);
            ObjectNode s3Node = objectMapper.createObjectNode();
            s3Node.put("s3SchemaVersion", "1.0");
            s3Node.put("configurationId", "emulator");
            s3Node.set("bucket", bucketNode);
            s3Node.set("object", objectNode);

            ObjectNode record = objectMapper.createObjectNode();
            record.put("eventVersion", "2.1");
            record.put("eventSource", "aws:s3");
            record.put("awsRegion", region);
            record.put("eventTime", eventTime);
            record.put("eventName", eventName);
            // The user guide's s3:LifecycleExpiration:Delete example names S3 itself as both.
            boolean lifecycle = isLifecycleEvent(eventName);
            record.putObject("userIdentity").put("principalId", lifecycle ? ServicePrincipals.of("s3") : "AWS:EMULATOR");
            record.putObject("requestParameters")
                    .put("sourceIPAddress", lifecycle ? ServicePrincipals.of("s3") : "127.0.0.1");
            record.putObject("responseElements")
                    .put("x-amz-request-id", requestId)
                    .put("x-amz-id-2", requestId);
            record.set("s3", s3Node);

            ObjectNode root = objectMapper.createObjectNode();
            root.putArray("Records").add(record);
            return root;
        } catch (Exception e) {
            LOG.warnv("Failed to build S3 event for {0}: {1}", bucketName, e.getMessage());
            ObjectNode empty = objectMapper.createObjectNode();
            empty.putArray("Records");
            return empty;
        }
    }

    private String notificationEventJson(ObjectNode event, String configurationId) {
        ObjectNode copy = event.deepCopy();
        if (copy.path("Records").path(0).path("s3") instanceof ObjectNode s3) {
            s3.put("configurationId",
                    configurationId == null || configurationId.isBlank() ? "emulator" : configurationId);
        }
        return objectMapper.writeValueAsString(copy);
    }

    /**
     * The key as S3 writes it into an event record or a listing with {@code encoding-type=url}:
     * form URL-encoded (a space is {@code +}, a {@code +} is {@code %2B}) with {@code /} left as is,
     * so consumers decode it the documented way, with {@code unquote_plus} or {@code URLDecoder}.
     */
    static String formEncodedKey(String key) {
        if (key == null) {
            return null;
        }
        return URLEncoder.encode(key, StandardCharsets.UTF_8).replace("%2F", "/");
    }

    /**
     * The sequencer a created object was given when it was stored. Any other event names an object
     * that already existed, whose stored sequencer belongs to its own creation, so it gets a new one:
     * the delete paths fire inside the bucket lock, so that value is still taken under it.
     */
    private String eventSequencer(String eventName, S3Object obj) {
        if (eventName.startsWith("ObjectCreated") && obj != null && obj.getEventSequencer() != null) {
            return obj.getEventSequencer();
        }
        return nextEventSequencer();
    }

    /**
     * An 18-digit uppercase hex value that increases with every event this process emits, so two
     * events for one key compare in the order they happened, as S3's sequencer does. It is seeded
     * from the clock, so values keep increasing across a restart too.
     */
    private String nextEventSequencer() {
        long nowMicros = ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now());
        long value = lastEventSequencer.updateAndGet(last -> Math.max(last + 1, nowMicros));
        return toSequencer(value);
    }

    private String nextDataGeneration() {
        return Long.toString(dataGenerations.incrementAndGet());
    }

    static String toSequencer(long value) {
        return "00" + HexFormat.of().withUpperCase().toHexDigits(value);
    }

    private void cleanupMultipart(String uploadId) {
        MultipartUpload removed = multipartUploads.remove(uploadId);
        if (removed != null) {
            MultipartPosition position = new MultipartPosition(removed.getBucket(), removed.getKey(),
                    removed.getOwnerAccountId(), removed.getInitiated());
            removedMultipartPositions.put(uploadId, position);
            boolean hasRemaining = multipartUploads.values().stream().anyMatch(upload ->
                    upload.getBucket().equals(position.bucket()) && upload.getKey().equals(position.key())
                            && Objects.equals(upload.getOwnerAccountId(), position.ownerAccountId()));
            if (!hasRemaining) {
                removedMultipartPositions.values().removeIf(previous -> previous.bucket().equals(position.bucket())
                        && previous.key().equals(position.key())
                        && Objects.equals(previous.ownerAccountId(), position.ownerAccountId()));
            }
        }
        if (inMemory) {
            memoryMultipartStore.remove(uploadId);
        } else {
            deleteDirectory(dataRoot.resolve(".multipart").resolve(uploadId));
        }
    }

    private static void validateCompleteChecksumType(ChecksumAlgorithm algorithm, ChecksumType storedType,
                                                     ChecksumType requestedType) {
        if (requestedType == null) {
            return;
        }
        if (requestedType == ChecksumType.FULL_OBJECT && !algorithm.supports(ChecksumType.FULL_OBJECT)) {
            throw new AwsException("InvalidRequest",
                    "The algorithm type you specified in x-amz-checksum- header is invalid.", 400);
        }
        if (requestedType != storedType) {
            throw new AwsException("InvalidRequest",
                    "The upload was created using the " + storedType + " checksum mode. "
                            + "The complete request must use the same checksum mode.", 400);
        }
    }

    // As on S3: a COMPOSITE upload needs the checksum of every part in the request body, a checksum for
    // another algorithm is a BadDigest, a wrong value an InvalidPart. FULL_OBJECT uploads need none.
    private static void validatePartChecksum(ChecksumAlgorithm declared, ChecksumType storedType, int partNumber,
                                             Part uploaded, S3Checksum expected) {
        if (expected == null || !expected.hasAnyValue()) {
            if (declared != null && storedType == ChecksumType.COMPOSITE) {
                throw new AwsException("InvalidRequest", "The upload was created using a " + declared.wireValue()
                        + " checksum. The complete request must include the checksum for each part. It was missing for part "
                        + partNumber + " in the request.", 400);
            }
            return;
        }
        ChecksumAlgorithm algorithm = declared != null && expected.valueFor(declared) != null ? declared : expected.algorithm();
        if (declared != null && algorithm != declared) {
            throw new AwsException("BadDigest", "The " + algorithm.wireValue() + " you specified for part " + partNumber
                    + " did not match what we received.", 400);
        }
        if (!expected.valueFor(algorithm).equals(uploaded.getChecksum().valueFor(algorithm))) {
            throw new AwsException("InvalidPart",
                    "One or more of the specified parts could not be found.  The part may not have been uploaded, "
                            + "or the specified entity tag may not match the part's entity tag.", 400);
        }
    }

    // AWS accepts a composite value with or without its "-N" suffix, but a wrong suffix is a BadDigest.
    private static void validateExpectedChecksum(S3Checksum computed, S3Checksum expected) {
        for (ChecksumAlgorithm algorithm : ChecksumAlgorithm.values()) {
            String expectedValue = expected.valueFor(algorithm);
            if (expectedValue == null) {
                continue;
            }
            String computedValue = computed.valueFor(algorithm);
            boolean matches = expectedValue.equals(computedValue)
                    || (computed.getChecksumType() == ChecksumType.COMPOSITE
                            && expectedValue.equals(S3Checksum.withoutPartCount(computedValue)));
            if (!matches) {
                throw new AwsException("BadDigest", "The " + algorithm.wireValue()
                        + " you specified did not match the calculated checksum.", 400);
            }
        }
    }

    private static S3Object copyObject(S3Object source) {
        return new S3Object(source);
    }

    private static S3Checksum copyChecksum(S3Checksum source) {
        return source == null ? null : source.copy();
    }

    private static String computeETag(byte[] data) {
        return "\"" + Digests.md5Hex(data) + "\"";
    }

    private static String bytesToHex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }

    private void ensureBucketExists(String bucketName) {
        if (resolveBucket(bucketName).isEmpty()) {
            throw noSuchBucket();
        }
    }

    public boolean bucketExists(String bucketName) {
        return resolveBucket(bucketName).isPresent();
    }

    /** Whether S3 encrypts with a key it asks AWS KMS for under {@code algorithm}, SSE-KMS or DSSE-KMS. */
    public static boolean isKmsEncryption(String algorithm) {
        return "aws:kms".equals(algorithm) || "aws:kms:dsse".equals(algorithm);
    }

    /**
     * The server-side encryption S3 applies to an object written to the bucket without encryption headers, such as
     * {@code AES256} or {@code aws:kms}, or empty when there is no such bucket.
     */
    public Optional<String> defaultEncryptionAlgorithm(String bucketName) {
        return resolveBucket(bucketName).map(bucket -> defaultEncryption(bucket).algorithm());
    }

    /**
     * Whether the calling account has the bucket, which is the lookup {@link #createBucket} makes.
     * Unlike {@link #bucketExists}, it never spans other accounts' buckets.
     */
    public boolean ownsBucket(String bucketName) {
        return bucketStore.get(bucketName).isPresent();
    }

    /**
     * Resolves a bucket for existence/access. With {@code globalBucketNamespace} enabled, the
     * lookup spans every account's partition (AWS bucket names are globally unique and reachable
     * cross-account); otherwise it stays scoped to the calling account. Write-side ownership
     * checks (CreateBucket, DeleteBucket) intentionally do not use this; they remain account-scoped.
     */
    private Optional<Bucket> resolveBucket(String bucketName) {
        return resolveBucketEntry(bucketName).map(AccountAwareStorageBackend.OwnedEntry::value);
    }

    /**
     * The partition a bucket's ARN is written in: the partition of the bucket's own region, not
     * the request's. Bucket names are one namespace here, so a request signed for another
     * partition can still reach the bucket, and a policy naming it must match as written. A
     * bucket that does not exist yet takes the request's partition, where it would be created.
     */
    public String bucketPartition(String bucketName) {
        return resolveBucket(bucketName)
                .map(Bucket::getRegion)
                .map(AwsRegions::partitionFor)
                .orElseGet(this::requestPartition);
    }

    private String requestPartition() {
        return regionResolver != null ? regionResolver.getPartition() : AwsRegions.partitionFor(null);
    }

    private Optional<AccountAwareStorageBackend.OwnedEntry<Bucket>> resolveBucketEntry(String bucketName) {
        String bucketAccount = routedBucketAccountId(bucketName);
        if (bucketAccount != null && bucketStore instanceof AccountAwareStorageBackend<?> aware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<Bucket> typed = (AccountAwareStorageBackend<Bucket>) aware;
            return typed.getForAccount(bucketAccount, bucketName)
                    .map(bucket -> new AccountAwareStorageBackend.OwnedEntry<>(bucketAccount, bucket));
        }
        if (globalBucketNamespace && bucketStore instanceof AccountAwareStorageBackend<?> aware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<Bucket> typed = (AccountAwareStorageBackend<Bucket>) aware;
            return typed.findAnyAccountEntry(bucketName);
        }
        return bucketStore.get(bucketName)
                .map(bucket -> new AccountAwareStorageBackend.OwnedEntry<>(ownerId(), bucket));
    }

    /**
     * Resolves an existing bucket and applies a configuration mutation, persisting it back to the
     * bucket's <em>owning</em> account partition. With {@code globalBucketNamespace} enabled the
     * bucket is resolved cross-account (mirroring {@link #resolveBucket}) and written back to its
     * owner via {@link AccountAwareStorageBackend#putForAccount} — so a cross-account custom-resource
     * caller (e.g. LZA's {@code Custom::S3PutBucketReplication} Lambda, which calls back under the
     * management-account context) cannot fork a phantom bucket into its own partition or silently
     * drop the config on the real bucket. With the flag off this is exactly the original
     * account-scoped get-mutate-put.
     *
     * <p>The {@code mutation} runs after existence is established and before the write-back, so it
     * may perform bucket-dependent validation and throw (e.g. {@code MalformedXML}); a throw skips
     * the write, matching the original methods' fail-before-persist behavior. It runs under the bucket's
     * monitor, and not at all once the bucket is deleted, as in {@link #updateBucket}.
     */
    private void mutateBucket(String bucketName, java.util.function.Consumer<Bucket> mutation) {
        if (globalBucketNamespace && bucketStore instanceof AccountAwareStorageBackend<?> aware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<Bucket> typed = (AccountAwareStorageBackend<Bucket>) aware;
            AccountAwareStorageBackend.OwnedEntry<Bucket> owned = typed.findAnyAccountEntry(bucketName)
                    .orElseThrow(() -> noSuchBucket());
            Bucket bucket = owned.value();
            synchronized (bucket) {
                if (typed.getForAccount(owned.account(), bucketName).orElse(null) != bucket) {
                    throw noSuchBucket();
                }
                mutation.accept(bucket);
                typed.putForAccount(owned.account(), bucketName, bucket);
            }
        } else {
            Bucket bucket = requireBucket(bucketName);
            updateBucket(bucketName, bucket, () -> mutation.accept(bucket));
        }
    }

    /**
     * Resolves an object for read access. Mirrors {@link #resolveBucket}: cross-account when
     * {@code globalBucketNamespace} is enabled, otherwise account-scoped.
     */
    private Optional<S3Object> resolveObject(String storeKey) {
        int slash = storeKey.indexOf('/');
        if (slash > 0) {
            String bucketAccount = routedBucketAccountId(storeKey.substring(0, slash));
            if (bucketAccount != null) {
                return resolveObjectForAccount(bucketAccount, storeKey);
            }
        }
        String numericBucket = numericBucketName(storeKey);
        if (numericBucket != null) {
            return resolveBucketEntry(numericBucket)
                    .flatMap(bucket -> resolveObjectForAccount(bucket.account(), storeKey));
        }
        if (globalBucketNamespace && objectStore instanceof AccountAwareStorageBackend<?> aware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<S3Object> typed = (AccountAwareStorageBackend<S3Object>) aware;
            return typed.findAnyAccount(storeKey);
        }
        return objectStore.get(storeKey);
    }

    private Optional<S3Object> resolveObjectForAccount(String accountId, String storeKey) {
        if (objectStore instanceof AccountAwareStorageBackend<?> aware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<S3Object> typed = (AccountAwareStorageBackend<S3Object>) aware;
            return typed.getForAccount(accountId, storeKey)
                    .or(() -> typed.getLegacyForAccount(accountId, storeKey))
                    .or(() -> migrateNumericBucketObject(typed, accountId, storeKey));
        }
        return objectStore.get(storeKey);
    }

    private Optional<S3Object> migrateNumericBucketObject(
            AccountAwareStorageBackend<S3Object> objects, String accountId, String storeKey) {
        String bucketName = numericBucketName(storeKey);
        if (bucketName == null || !accountId.equals(objects.defaultAccountId())) {
            return Optional.empty();
        }
        AccountAwareStorageBackend.OwnedEntry<Bucket> bucket = resolveBucketEntry(bucketName).orElse(null);
        if (bucket == null || !accountId.equals(bucket.account())
                || !bucketName.equals(bucket.value().getName())) {
            return Optional.empty();
        }
        synchronized (bucket.value()) {
            // A numeric bucket can look like an account prefix. Only the stored S3 identity
            // distinguishes its legacy object from another account's unrelated scoped entry.
            return objects.getForAccountMigratingLegacyKeys(accountId, storeKey, List.of(),
                    object -> matchesStoredObjectKey(bucketName, storeKey, object));
        }
    }

    private static String numericBucketName(String storeKey) {
        if (!AccountAwareStorageBackend.hasAccountPrefix(storeKey)) {
            return null;
        }
        return storeKey.substring(0, 12);
    }

    private boolean matchesStoredObjectKey(String bucketName, String storeKey, S3Object object) {
        if (!bucketName.equals(object.getBucketName()) || object.getKey() == null) {
            return false;
        }
        return storeKey.equals(objectKey(bucketName, object.getKey()))
                || storeKey.equals(versionedKey(bucketName, object.getKey(), storedVersionId(object)));
    }

    private void putObjectForAccount(String accountId, String storeKey, S3Object object) {
        if (objectStore instanceof AccountAwareStorageBackend<?> aware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<S3Object> typed = (AccountAwareStorageBackend<S3Object>) aware;
            typed.putForAccount(accountId, storeKey, object);
            return;
        }
        objectStore.put(storeKey, object);
    }

    private void deleteObjectForAccount(String accountId, String storeKey) {
        if (objectStore instanceof AccountAwareStorageBackend<?> aware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<S3Object> typed = (AccountAwareStorageBackend<S3Object>) aware;
            typed.deleteForAccount(accountId, storeKey);
            return;
        }
        objectStore.delete(storeKey);
    }

    /**
     * Persists a metadata change to one stored object. The current version of a versioned object
     * is indexed under both its version key and the latest key, so both entries are written: the
     * journaled object store replays each entry on its own, and writing one would bring the
     * other back with the old metadata after a restart. The latest key is written only while it
     * still refers to this object, checked under the bucket lock that puts and deletes hold, so a
     * concurrent overwrite or delete marker is never replaced by the object it superseded.
     */
    private void putObjectMetadataForAccount(String accountId, String bucketName, String key, S3Object object) {
        Bucket bucket = resolveBucket(bucketName)
                .orElseThrow(() -> noSuchBucket());
        synchronized (bucket) {
            String latestKey = objectKey(bucketName, key);
            String versionId = object.getVersionId();
            S3Object latest = resolveObjectForAccount(accountId, latestKey).orElse(null);
            boolean isCurrent = latest == object
                    || (latest != null && !latest.isDeleteMarker()
                            && Objects.equals(versionId, latest.getVersionId())
                            && Objects.equals(object.getDataGeneration(), latest.getDataGeneration()));
            String historyKey = versionedKey(bucketName, key, storedVersionId(object));
            boolean hasHistoryEntry = versionId != null
                    || resolveObjectForAccount(accountId, historyKey)
                            .filter(existing -> key.equals(existing.getKey()))
                            .filter(existing -> existing.getVersionId() == null)
                            .filter(existing -> Objects.equals(
                                    existing.getDataGeneration(), object.getDataGeneration()))
                            .isPresent();
            if (hasHistoryEntry) {
                object.setLatest(isCurrent);
                putObjectForAccount(accountId, historyKey, object);
            }
            if (isCurrent) {
                putObjectForAccount(accountId, latestKey, object);
            }
        }
    }

    private String bucketPrefix(String bucketName) {
        return bucketName + "/";
    }

    private String objectKey(String bucketName, String key) {
        requirePublicObjectKey(key);
        return bucketName + "/" + key;
    }

    // An object is stored at "<bucket>/<key>", and S3 object keys can contain any text, so version history kept
    // beside the objects would share their namespace: a version once stored at "<bucket>/<key>#v#<versionId>" was
    // also the store key of the object named "<key>#v#<versionId>". History lives in two namespaces no object key
    // reaches, the null version in one and every other version in the other, and requirePublicObjectKey keeps
    // them out of reach. Within the version namespace the version id, which never contains '#', follows the last
    // "#v#", so no two versions share a store key either.
    private static final String NULL_VERSION_STORAGE_PREFIX = "\0null-version/";
    private static final String VERSION_STORAGE_PREFIX = "\0version/";
    private static final String VERSION_SEPARATOR = "#v#";

    private static void requirePublicObjectKey(String key) {
        if (key.startsWith(NULL_VERSION_STORAGE_PREFIX) || key.startsWith(VERSION_STORAGE_PREFIX)) {
            throw new AwsException("InvalidArgument", "The specified object key is not valid.", 400);
        }
    }

    private static String nullVersionPrefix(String bucketName) {
        return bucketName + "/" + NULL_VERSION_STORAGE_PREFIX;
    }

    private static String versionPrefix(String bucketName) {
        return bucketName + "/" + VERSION_STORAGE_PREFIX;
    }

    /** The store key of one version of an object; package-private so tests name stored versions as the service does. */
    static String versionedKey(String bucketName, String key, String versionId) {
        requirePublicObjectKey(key);
        if ("null".equals(versionId)) {
            return nullVersionPrefix(bucketName) + key;
        }
        return versionPrefix(bucketName) + key + VERSION_SEPARATOR + versionId;
    }

    /**
     * Moves the version history stored before it had a namespace of its own, at {@code <bucket>/<key>#v#<versionId>}
     * beside the objects, to the store key {@link #versionedKey} gives it now. An entry there is a version rather
     * than an object when its store key is not its own object's, which also finds a version that a later object
     * named like it displaced. Each entry stays in the account that owns it: an unprefixed entry from before
     * accounts is the default account's, as reads treat it, even when its bucket's name looks like an account id.
     * An entry whose new store key already holds something other than that version stays where it is, so the move
     * never discards one of two entries; an entry there that is the version is one a move cut short wrote, and the
     * old copy goes. Runs at startup, after the stores load and before any request.
     */
    public void migrateLegacyVersionHistory() {
        int moved = 0;
        int kept = 0;
        if (objectStore instanceof AccountAwareStorageBackend<?> aware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<S3Object> typed = (AccountAwareStorageBackend<S3Object>) aware;
            for (Map.Entry<String, S3Object> entry : typed.scanAllAccountsWithRawKeys().entrySet()) {
                String rawKey = entry.getKey();
                if (!rawKey.contains(VERSION_SEPARATOR)) {
                    continue;
                }
                S3Object stored = entry.getValue();
                String bucketPrefix = stored.getBucketName() + "/";
                boolean scoped = AccountAwareStorageBackend.hasAccountPrefix(rawKey)
                        && rawKey.startsWith(bucketPrefix, 13);
                String storeKey = scoped ? rawKey.substring(13) : rawKey;
                String destination = legacyVersionDestination(storeKey, stored);
                if (destination == null) {
                    continue;
                }
                String accountId = scoped ? rawKey.substring(0, 12) : typed.defaultAccountId();
                Optional<S3Object> occupant = typed.getForAccount(accountId, destination);
                if (occupant.isPresent() && !sameVersion(occupant.get(), stored)) {
                    keepLegacyVersion(rawKey, destination);
                    kept++;
                    continue;
                }
                if (occupant.isEmpty()) {
                    typed.putForAccount(accountId, destination, stored);
                }
                typed.deleteRaw(rawKey);
                moved++;
            }
        } else {
            for (String storeKey : new ArrayList<>(objectStore.keys())) {
                if (!storeKey.contains(VERSION_SEPARATOR)) {
                    continue;
                }
                S3Object stored = objectStore.get(storeKey).orElse(null);
                String destination = stored == null ? null : legacyVersionDestination(storeKey, stored);
                if (destination == null) {
                    continue;
                }
                Optional<S3Object> occupant = objectStore.get(destination);
                if (occupant.isPresent() && !sameVersion(occupant.get(), stored)) {
                    keepLegacyVersion(storeKey, destination);
                    kept++;
                    continue;
                }
                if (occupant.isEmpty()) {
                    objectStore.put(destination, stored);
                }
                objectStore.delete(storeKey);
                moved++;
            }
        }
        if (moved > 0 || kept > 0) {
            LOG.infov("Moved {0} S3 version history entries into the version namespace; kept {1} in place", moved,
                    kept);
        }
    }

    private static void keepLegacyVersion(String storeKey, String destination) {
        LOG.warnv("Kept the S3 version history entry at {0} in place: {1} already holds another entry",
                storeKey, destination);
    }

    private static boolean sameVersion(S3Object occupant, S3Object version) {
        return Objects.equals(occupant.getBucketName(), version.getBucketName())
                && Objects.equals(occupant.getKey(), version.getKey())
                && storedVersionId(occupant).equals(storedVersionId(version));
    }

    /** Where a version stored at {@code storeKey} under the old layout belongs now, or null for any other entry. */
    private String legacyVersionDestination(String storeKey, S3Object stored) {
        String bucketName = stored.getBucketName();
        String key = stored.getKey();
        if (bucketName == null || key == null || !storeKey.startsWith(bucketName + "/")
                || key.startsWith(NULL_VERSION_STORAGE_PREFIX) || key.startsWith(VERSION_STORAGE_PREFIX)) {
            return null;
        }
        String inBucket = storeKey.substring(bucketName.length() + 1);
        if (inBucket.equals(key) || !inBucket.contains(VERSION_SEPARATOR)
                || inBucket.startsWith(NULL_VERSION_STORAGE_PREFIX) || inBucket.startsWith(VERSION_STORAGE_PREFIX)) {
            return null;
        }
        return versionedKey(bucketName, key, storedVersionId(stored));
    }

    private static String storedVersionId(S3Object object) {
        return object.getVersionId() != null ? object.getVersionId() : "null";
    }

    /**
     * Moves each body that earlier releases kept at a folded path to the path {@link #resolveObjectPath} and
     * {@link #resolveVersionedPath} give its key now. Those releases dropped a key's leading slashes and let the path
     * resolve its ".", ".." and empty segments, so keys such as {@code file.txt}, {@code docs/../file.txt} and
     * {@code /file.txt} shared one file, holding whichever of them was written last. The entries of one folded path
     * are settled together by {@link #migrateFoldedGroup}, versions first, so the file a current version is rebuilt
     * from is already at its own path. Runs at startup, after the stores load and the version history moves, and
     * before any request. A body already at its new path stays, so a second start changes nothing, and a folded path
     * that cannot be settled is left as it is, with a warning, rather than stopping the start.
     */
    public void migrateFoldedKeyPaths() {
        if (inMemory) {
            return;
        }
        List<AccountAwareStorageBackend.AccountEntry<S3Object>> entries =
                AccountAwareStorageBackend.entriesOnceInEveryAccount(objectStore, ownerId(), storeKey -> true);
        Set<String> foldingBuckets = new HashSet<>();
        for (AccountAwareStorageBackend.AccountEntry<S3Object> entry : entries) {
            String key = entry.value().getKey();
            if (key != null && foldsOnDisk(key, false)) {
                foldingBuckets.add(entry.accountId() + "/" + entry.value().getBucketName());
            }
        }
        if (foldingBuckets.isEmpty()) {
            return;
        }
        Map<Path, List<StoredBody>> byFoldedPath = new LinkedHashMap<>();
        for (AccountAwareStorageBackend.AccountEntry<S3Object> entry : entries) {
            if (foldingBuckets.contains(entry.accountId() + "/" + entry.value().getBucketName())) {
                StoredBody body = storedBody(entry);
                if (body != null) {
                    byFoldedPath.computeIfAbsent(body.foldedPath(), path -> new ArrayList<>()).add(body);
                }
            }
        }
        FoldedPathCounts counts = new FoldedPathCounts();
        for (boolean versions : new boolean[] {true, false}) {
            for (List<StoredBody> group : byFoldedPath.values()) {
                if (group.get(0).version() == versions && group.stream().anyMatch(StoredBody::moves)) {
                    try {
                        migrateFoldedGroup(group, counts);
                    } catch (RuntimeException e) {
                        LOG.warnv(e, "Left the S3 object bodies at {0} where they are", group.get(0).foldedPath());
                    }
                }
            }
        }
        if (counts.moved > 0 || counts.rebuilt > 0 || counts.removed > 0) {
            LOG.infov("Moved {0} S3 object bodies to paths of their own keys, rebuilt {1} from their versions, "
                    + "and removed {2} objects whose bodies another key had overwritten", counts.moved,
                    counts.rebuilt, counts.removed);
        }
    }

    /** The body an object or version entry has on disk, or null for a delete marker or any other entry. */
    private StoredBody storedBody(AccountAwareStorageBackend.AccountEntry<S3Object> entry) {
        S3Object object = entry.value();
        String bucketName = object.getBucketName();
        String key = object.getKey();
        if (bucketName == null || key == null || object.isDeleteMarker()) {
            return null;
        }
        String accountId = entry.accountId();
        try {
            if (entry.key().equals(objectKey(bucketName, key))) {
                return new StoredBody(accountId, entry.key(), object, false,
                        resolveObjectPath(accountId, bucketName, key), foldedObjectPath(accountId, bucketName, key),
                        objectsDirectory(accountId, bucketName));
            }
            String versionId = storedVersionId(object);
            if (entry.key().equals(versionedKey(bucketName, key, versionId))) {
                return new StoredBody(accountId, entry.key(), object, true,
                        resolveVersionedPath(accountId, bucketName, key, versionId),
                        foldedVersionedPath(accountId, bucketName, key, versionId),
                        versionsDirectory(accountId, bucketName));
            }
        } catch (AwsException e) {
            LOG.warnv("Left the body of S3 object {0}/{1} where it is: {2}", bucketName, key, e.getMessage());
        }
        return null;
    }

    /**
     * Gives the bodies one folded path held to the entries they belong to. A current version whose own version file
     * holds its body is linked to that file. The file at the folded path, or, when there is none, the legacy layout's
     * file there, goes to the entries it holds the body of, see {@link #sourceTakers}; when no other key reached the
     * folded path, that is its only entry, which a read before the upgrade served the same file. A legacy file is
     * always checked, since a delete never removed one. Every other entry is removed when the folded file is there,
     * as it holds another key's body and so its own was overwritten, and left as it was when no file is there to
     * tell.
     */
    private void migrateFoldedGroup(List<StoredBody> group, FoldedPathCounts counts) {
        Path folded = group.get(0).foldedPath();
        // An entry whose body an earlier start already moved has it in place and takes no part.
        List<StoredBody> pending = group.stream()
                .filter(body -> !body.moves() || !Files.isRegularFile(body.path(), LinkOption.NOFOLLOW_LINKS))
                .toList();
        if (pending.stream().noneMatch(StoredBody::moves)) {
            return;
        }
        Map<StoredBody, Path> ownVersions = new LinkedHashMap<>();
        for (StoredBody body : pending) {
            Path own = ownVersionFile(body);
            if (own != null) {
                ownVersions.put(body, own);
            }
        }
        boolean scoped = Files.isRegularFile(folded, LinkOption.NOFOLLOW_LINKS);
        Path source = scoped ? folded : legacyFoldedFile(pending);
        List<StoredBody> takers;
        if (source == null) {
            takers = List.of();
        } else if (scoped && group.size() == 1) {
            takers = pending;
        } else {
            takers = sourceTakers(pending, source, ownVersions);
        }
        List<StoredBody> receivers = takers.stream().filter(body -> !ownVersions.containsKey(body)).toList();
        boolean foldedKept = Stream.concat(receivers.stream(), ownVersions.keySet().stream())
                .anyMatch(body -> body.path().equals(folded));
        for (StoredBody body : receivers) {
            if (body.path().equals(folded)) {
                continue;
            }
            if (!scoped) {
                copyLegacyFileIfPresent(source, body.path());
            } else if (!foldedKept && body == receivers.get(receivers.size() - 1)) {
                moveIntoPlace(folded, body.path());
            } else {
                linkIntoPlace(folded, body.path());
            }
            counts.moved++;
        }
        for (Map.Entry<StoredBody, Path> own : ownVersions.entrySet()) {
            Path target = own.getKey().path();
            if (!Files.exists(target) || !isSameFile(own.getValue(), target)) {
                linkIntoPlace(own.getValue(), target);
                counts.rebuilt++;
            }
        }
        for (StoredBody body : pending) {
            if (scoped && !receivers.contains(body) && !ownVersions.containsKey(body)) {
                AccountAwareStorageBackend.deleteInRecordAccount(objectStore, body.accountId(), body.storeKey());
                LOG.warnv("Removed S3 object {0}/{1}{2} of account {3}: it shared one body file with another key, "
                        + "and that file no longer holds its body", body.object().getBucketName(), body.object().getKey(),
                        body.version() ? " (version " + storedVersionId(body.object()) + ")" : "",
                        body.accountId());
                counts.removed++;
            }
        }
        if (scoped && !foldedKept) {
            // No entry keeps the folded path, and every one it held the body of has it elsewhere now.
            deleteQuietly(folded, "S3 object file no key uses since the key paths moved");
            deleteEmptyDirectories(folded.getParent(), group.get(0).root());
        }
    }

    /**
     * The entries of {@code pending} that {@code source} holds the body of: each one whose size and single-part ETag,
     * the MD5 of its bytes, the file matches, or whose own version file it is. When there is none, the one written
     * last of those whose size it matches and whose ETag cannot be checked against it, as a multipart upload's
     * cannot. Empty when the file is no entry's body.
     */
    private List<StoredBody> sourceTakers(List<StoredBody> pending, Path source, Map<StoredBody, Path> ownVersions) {
        List<StoredBody> byContent = new ArrayList<>();
        List<StoredBody> bySize = new ArrayList<>();
        for (StoredBody body : pending) {
            Path own = ownVersions.get(body);
            BodyMatch match = own != null && isSameFile(own, source)
                    ? BodyMatch.CONTENT
                    : bodyMatch(body.object(), source);
            if (match == BodyMatch.CONTENT) {
                byContent.add(body);
            } else if (match == BodyMatch.SIZE) {
                bySize.add(body);
            }
        }
        if (!byContent.isEmpty()) {
            return byContent;
        }
        return bySize.stream()
                .max(Comparator.comparing(body -> body.object().getLastModified(),
                        Comparator.nullsFirst(Comparator.naturalOrder())))
                .map(List::of)
                .orElse(List.of());
    }

    /** How far a file is shown to hold an object's body: not at all, by its size, or by its content. */
    private enum BodyMatch { NONE, SIZE, CONTENT }

    /**
     * How far {@code file} is shown to hold {@code object}'s body. A single-part ETag is the MD5 of the bytes, so it
     * settles the question; a multipart one is not checked, which leaves the size.
     */
    private BodyMatch bodyMatch(S3Object object, Path file) {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != object.getSize()) {
                return BodyMatch.NONE;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read the size of an S3 object file", e);
        }
        String eTag = stripSurroundingQuotes(object.getETag());
        if (eTag == null || !SINGLE_PART_ETAG.matcher(eTag.toLowerCase(Locale.ROOT)).matches()) {
            return BodyMatch.SIZE;
        }
        return hashFile(file, true, null).equalsIgnoreCase("\"" + eTag + "\"")
                ? BodyMatch.CONTENT
                : BodyMatch.NONE;
    }

    /**
     * A current entry's own version file, the one {@link #resolveVersionedPath} gives its version id, the null one
     * included, when it is there and holds the entry's body; null otherwise.
     */
    private Path ownVersionFile(StoredBody body) {
        if (body.version()) {
            return null;
        }
        S3Object object = body.object();
        Path file = resolveVersionedPath(body.accountId(), object.getBucketName(), object.getKey(),
                storedVersionId(object));
        return bodyMatch(object, file) != BodyMatch.NONE ? file : null;
    }

    /** The legacy layout's file at the folded path of {@code pending}, or null when that layout has none there. */
    private Path legacyFoldedFile(List<StoredBody> pending) {
        StoredBody body = pending.get(0);
        S3Object object = body.object();
        if (!legacyLayoutHolds(object.getKey(), body.version() ? "" : DATA_SUFFIX)) {
            return null;
        }
        Path legacy = body.version()
                ? legacyVersionedPath(object.getBucketName(), object.getKey(), storedVersionId(object))
                : legacyObjectPath(object.getBucketName(), object.getKey());
        return Files.isRegularFile(legacy, LinkOption.NOFOLLOW_LINKS) ? legacy : null;
    }

    private static boolean isSameFile(Path first, Path second) {
        try {
            return Files.isSameFile(first, second);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to compare two S3 object files", e);
        }
    }

    /**
     * Removes {@code directory} and its parents below {@code root} while they are empty, so a directory a folded
     * key needed, such as {@code a.s3data}, no longer stands where another key's body file goes.
     */
    private static void deleteEmptyDirectories(Path directory, Path root) {
        for (Path current = directory; current != null && current.startsWith(root) && !current.equals(root);
                current = current.getParent()) {
            try {
                Files.delete(current);
            } catch (DirectoryNotEmptyException | NoSuchFileException expected) {
                // A directory still in use, or already gone, ends the climb: every parent above it is in use too.
                return;
            } catch (IOException e) {
                LOG.warnv(e, "Failed to remove the empty S3 directory {0}", current);
                return;
            }
        }
    }

    /**
     * One body on disk: the store entry it belongs to, whether that entry is a version, the path this release keeps
     * it at, the folded path earlier releases kept it at, and the bucket directory both lie under.
     */
    private record StoredBody(String accountId, String storeKey, S3Object object, boolean version, Path path,
                              Path foldedPath, Path root) {
        boolean moves() {
            return !path.equals(foldedPath);
        }
    }

    private static final class FoldedPathCounts {
        private int moved;
        private int rebuilt;
        private int removed;
    }

    private static final String DATA_SUFFIX = ".s3data";

    // Linux file names cap at 255 bytes; S3 key segments have no cap, so a segment over its
    // budget below is stored as a readable prefix plus the SHA-256 of the whole segment.
    private static final int MAX_FILE_NAME_BYTES = 255;
    private static final char ENCODED_SEGMENT_SEPARATOR = '~';
    private static final int SHA256_HEX_CHARS = 64;

    // Windows refuses these characters in a file name, treats '\' as a separator, strips a
    // trailing dot and reserves device names such as NUL, all of which S3 accepts in a key, so
    // there such a segment is encoded as well.
    private static final boolean WINDOWS_FILE_NAMES =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    private static final String WINDOWS_RESERVED_CHARS = "<>:\"|?*\\";
    // Microsoft's file naming rules reserve these names with any extension too (NUL.txt is NUL),
    // and count the superscript digits ¹, ² and ³ as digits in COM and LPT names. Windows
    // versions differ in which of these still open a device, so following the documented rules
    // keeps a key on the same file whichever version runs Floci.
    private static final Set<String> WINDOWS_DEVICE_NAMES = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "COM¹", "COM²", "COM³",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
            "LPT¹", "LPT²", "LPT³");

    // A 12-digit bucket name is valid on S3 and would otherwise collide with an account ID,
    // making dataRoot/<accountId>/... indistinguishable from the legacy dataRoot/<bucket>/...
    // layout. A leading "." keeps this namespace unreachable by any real bucket name.
    private static final String ACCOUNT_STORAGE_ROOT = ".accounts";
    private static final String VERSION_STORAGE_ROOT = ".versions";
    private static final Set<String> RESERVED_BUCKET_NAMES = Set.of(
            ACCOUNT_STORAGE_ROOT, VERSION_STORAGE_ROOT, ANNOTATION_STORAGE_ROOT);

    /**
     * Floci does not hold bucket names to AWS's DNS rules, but a name must still be one directory:
     * on the disk-backed stores anything else climbs out of the owning account's directory or
     * collides with Floci's reserved storage directories.
     */
    private static void requirePathSafeBucketName(String bucketName) {
        boolean pathSafe = bucketName != null
                && !bucketName.isBlank()
                && !bucketName.contains("/")
                && !bucketName.contains("\\")
                && bucketName.indexOf('\0') < 0
                && !".".equals(bucketName)
                && !"..".equals(bucketName)
                && !RESERVED_BUCKET_NAMES.contains(bucketName);
        if (!pathSafe) {
            throw new AwsException("InvalidBucketName", "The specified bucket is not valid.", 400);
        }
    }

    /**
     * One bucket's directory, asserted to sit directly under {@code parent}. Checked on the
     * resolved path, not the name, so a bucket persisted before the name was refused is caught too.
     */
    private static Path bucketDirectory(Path parent, String bucketName) {
        requirePathSafeBucketName(bucketName);
        Path resolved = parent.resolve(bucketName).normalize();
        if (!parent.normalize().equals(resolved.getParent())) {
            throw new AwsException("InvalidBucketName", "The specified bucket is not valid.", 400);
        }
        return resolved;
    }

    /**
     * Encodes the '/'-separated segments of an object key into names the filesystem can hold.
     * A segment within its byte budget that the filesystem can hold as written is kept, unless
     * it has the encoded-name shape. A longer one, one Windows cannot hold when running there, and any
     * segment shaped like an encoded one so a crafted short key cannot land on an encoded name,
     * becomes a readable prefix, '~', and the SHA-256 of the whole segment. The digest keeps the
     * encoded segments distinct; recognizing the encoded-name shape prevents raw segments from
     * aliasing them. Listing reads keys from the object store, never from these names, so the encoding
     * never needs reversing. The last segment is stored with {@code lastSegmentSuffix} appended,
     * so the suffix counts toward its byte budget and is part of the name Windows has to hold.
     */
    private static String encodePathSegments(String key, String lastSegmentSuffix) {
        String[] segments = key.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            segments[i] = encodePathSegment(segments[i], i == segments.length - 1 ? lastSegmentSuffix : "");
        }
        return String.join("/", segments);
    }

    /**
     * The path below the bucket's directory {@code key} is stored at, its last segment named with
     * {@code lastSegmentSuffix} in mind; that segment is the body file itself when {@code lastIsFile},
     * and a directory otherwise. A key that {@link #foldsOnDisk} gets the single name
     * {@link #foldingKeyName}, and every other key its encoded segments.
     */
    private static String diskKeyPath(String key, String lastSegmentSuffix, boolean lastIsFile) {
        return foldsOnDisk(key, lastIsFile) ? foldingKeyName(key) : encodePathSegments(key, lastSegmentSuffix);
    }

    /**
     * Whether a path would fold a directory segment of {@code key} onto another key's path: an empty
     * one, which a leading or repeated slash makes, "." or "..", which a path resolves away, or one
     * ending in the data suffix, the name of a body file. The last segment counts unless
     * {@code lastIsFile}.
     */
    private static boolean foldsOnDisk(String key, boolean lastIsFile) {
        for (String segment : directorySegments(key, lastIsFile)) {
            if (isResolvedAway(segment) || segment.endsWith(DATA_SUFFIX)) {
                return true;
            }
        }
        return false;
    }

    /** The segments of {@code key} that are directories on disk: all but the last when {@code lastIsFile}. */
    private static List<String> directorySegments(String key, boolean lastIsFile) {
        String[] segments = key.split("/", -1);
        return Arrays.asList(segments).subList(0, lastIsFile ? segments.length - 1 : segments.length);
    }

    /**
     * The one name a key that {@link #foldsOnDisk} is stored under, in place of its segments: the
     * separator and the SHA-256 of the key behind a slash. Its length is the same however many
     * segments the key has. No encoded segment takes it, since a segment never holds a slash, and no
     * raw one does either, since it has the encoded-name shape.
     */
    private static String foldingKeyName(String key) {
        return ENCODED_SEGMENT_SEPARATOR + Digests.sha256Hex("/" + key);
    }

    private static String withoutLeadingSlashes(String key) {
        int start = 0;
        while (start < key.length() && key.charAt(start) == '/') {
            start++;
        }
        return key.substring(start);
    }

    /** Whether a path resolves a component named {@code segment} away: an empty name, "." or "..". */
    private static boolean isResolvedAway(String segment) {
        return segment.isEmpty() || segment.equals(".") || segment.equals("..");
    }

    private static String encodePathSegment(String segment, String suffix) {
        int budget = MAX_FILE_NAME_BYTES - suffix.length();
        boolean representable = !WINDOWS_FILE_NAMES || isWindowsFileName(segment + suffix);
        if (representable && utf8Length(segment) <= budget && !hasEncodedShape(segment, budget)) {
            return segment;
        }
        String prefix = Utf8.truncate(segment, budget - 1 - SHA256_HEX_CHARS);
        if (WINDOWS_FILE_NAMES) {
            prefix = windowsSafePrefix(prefix);
        }
        return prefix + ENCODED_SEGMENT_SEPARATOR + Digests.sha256Hex(segment);
    }

    /** Whether Windows stores a file or directory named {@code name} exactly as written. */
    static boolean isWindowsFileName(String name) {
        if (name.equals(".") || name.equals("..")) {
            return true;
        }
        for (int i = 0; i < name.length(); i++) {
            if (isWindowsReservedChar(name.charAt(i))) {
                return false;
            }
        }
        return !name.endsWith(".") && !name.endsWith(" ") && !namesWindowsDevice(name);
    }

    /** Whether the part of {@code name} before its first dot, less trailing spaces, is a Windows device. */
    private static boolean namesWindowsDevice(String name) {
        int end = name.indexOf('.');
        if (end < 0) {
            end = name.length();
        }
        while (end > 0 && name.charAt(end - 1) == ' ') {
            end--;
        }
        return WINDOWS_DEVICE_NAMES.contains(name.substring(0, end).toUpperCase(Locale.ROOT));
    }

    /**
     * The readable prefix of an encoded name, made safe for Windows: each character Windows refuses
     * becomes '_', and so does the first dot when the part before it names a device, because
     * Microsoft's naming rules still read NUL.txt~digest as NUL. Each swapped character is one
     * UTF-8 byte, as '_' is.
     */
    static String windowsSafePrefix(String prefix) {
        StringBuilder safe = new StringBuilder(prefix.length());
        for (int i = 0; i < prefix.length(); i++) {
            char c = prefix.charAt(i);
            safe.append(isWindowsReservedChar(c) ? '_' : c);
        }
        int dot = safe.indexOf(".");
        if (dot >= 0 && namesWindowsDevice(safe.substring(0, dot))) {
            safe.setCharAt(dot, '_');
        }
        return safe.toString();
    }

    private static boolean isWindowsReservedChar(char c) {
        return c < 0x20 || WINDOWS_RESERVED_CHARS.indexOf(c) >= 0;
    }

    /** Whether {@code segment} could itself be the output of {@link #encodePathSegment}. */
    private static boolean hasEncodedShape(String segment, int budget) {
        if (utf8Length(segment) > budget || segment.length() <= SHA256_HEX_CHARS) {
            return false;
        }
        if (segment.charAt(segment.length() - SHA256_HEX_CHARS - 1) != ENCODED_SEGMENT_SEPARATOR) {
            return false;
        }
        for (int i = segment.length() - SHA256_HEX_CHARS; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if ((c < '0' || c > '9') && (c < 'a' || c > 'f')
                    && (!WINDOWS_FILE_NAMES || c < 'A' || c > 'F')) {
                return false;
            }
        }
        return true;
    }

    private static int utf8Length(String segment) {
        return segment.getBytes(StandardCharsets.UTF_8).length;
    }

    // Unlike bucketStore/objectStore, object bytes get no automatic account prefixing — two
    // accounts can own a bucket named "orders" and would collide here without this scoping.
    private String physicalKey(String bucketName, String key) {
        return physicalKey(ownerId(), bucketName, key);
    }

    private String physicalKey(String accountId, String bucketName, String key) {
        return accountId + "/" + objectKey(bucketName, key);
    }

    private String physicalVersionedKey(String bucketName, String key, String versionId) {
        return physicalVersionedKey(ownerId(), bucketName, key, versionId);
    }

    private String physicalVersionedKey(String accountId, String bucketName, String key, String versionId) {
        return accountId + "/" + versionedKey(bucketName, key, versionId);
    }

    private Path resolveObjectPath(String bucketName, String key) {
        return resolveObjectPath(ownerId(), bucketName, key);
    }

    private Path resolveObjectPath(String accountId, String bucketName, String key) {
        requireKeyWithinBucket(key, true);
        return pathWithin(objectsDirectory(accountId, bucketName), diskKeyPath(key, DATA_SUFFIX, true) + DATA_SUFFIX);
    }

    private Path objectsDirectory(String accountId, String bucketName) {
        return bucketDirectory(dataRoot.resolve(ACCOUNT_STORAGE_ROOT).resolve(accountId), bucketName);
    }

    /**
     * Refuses a key whose ".." segments climb above the bucket. Only a directory can climb: when the
     * key's last segment is a body file ({@code lastIsFile}), it carries the data suffix, so ".." is an
     * ordinary name there.
     */
    private static void requireKeyWithinBucket(String key, boolean lastIsFile) {
        if (key.indexOf("..") < 0) {
            return;
        }
        int depth = 0;
        for (String segment : directorySegments(key, lastIsFile)) {
            if (segment.equals("..")) {
                if (depth == 0) {
                    throw new AwsException("InvalidKey", "The specified key is invalid.", 400);
                }
                depth--;
            } else if (!isResolvedAway(segment)) {
                depth++;
            }
        }
    }

    /**
     * {@code relative} under {@code root}, refused when one of its components is a name a path
     * resolves away. {@link #diskKeyPath} leaves none, so one there, such as in a version id, would
     * make the path name another body than the one asked for. The components are read from the text,
     * since parsing a path already drops an empty one.
     */
    static Path pathWithin(Path root, String relative) {
        for (String component : relative.split("/", -1)) {
            if (isResolvedAway(component)) {
                throw new AwsException("InvalidKey", "The specified key is invalid.", 400);
            }
        }
        Path resolved = root.resolve(relative);
        if (!resolved.startsWith(root)) {
            throw new AwsException("InvalidKey", "The specified key is invalid.", 400);
        }
        return resolved;
    }

    /** Where releases before keys had body paths of their own kept {@code key}'s current body. */
    private Path foldedObjectPath(String accountId, String bucketName, String key) {
        return objectsDirectory(accountId, bucketName)
                .resolve(encodePathSegments(withoutLeadingSlashes(key), DATA_SUFFIX) + DATA_SUFFIX).normalize();
    }

    /**
     * Whether a read may copy {@code key}'s body in from the legacy layout, which used the raw key as
     * the path with {@code lastSegmentSuffix} appended. That layout dropped leading slashes and let
     * the filesystem resolve ".", ".." and repeated slashes, so its file for a key that
     * {@link #foldsOnDisk} may be another key's, and is never read for it.
     */
    private static boolean hasLegacyPath(String key, String lastSegmentSuffix) {
        return !foldsOnDisk(key, !lastSegmentSuffix.isEmpty()) && legacyLayoutHolds(key, lastSegmentSuffix);
    }

    /**
     * Whether the legacy layout can represent {@code key} without Windows folding or rejecting a
     * component. On Windows it cannot hold a name Windows refuses, and probing for one would throw,
     * open a device, or find the file of a different key that Windows folds onto the same name.
     */
    private static boolean legacyLayoutHolds(String key, String lastSegmentSuffix) {
        if (!WINDOWS_FILE_NAMES) {
            return true;
        }
        String[] segments = key.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            String name = i == segments.length - 1 ? segments[i] + lastSegmentSuffix : segments[i];
            if (!isWindowsFileName(name)) {
                return false;
            }
        }
        return true;
    }

    private Path legacyObjectPath(String bucketName, String key) {
        Path bucketDir = dataRoot.resolve(bucketName).normalize();
        return legacyPathWithin(bucketDir, bucketDir.resolve(withoutLeadingSlashes(key) + DATA_SUFFIX));
    }

    /** {@code path} normalized, refused unless it stays under {@code root}. */
    private static Path legacyPathWithin(Path root, Path path) {
        Path normalized = path.normalize();
        if (!normalized.startsWith(root)) {
            throw new AwsException("InvalidKey", "The specified key is invalid.", 400);
        }
        return normalized;
    }

    /**
     * Resolves the path for a read, copying in a legacy-layout file if present. Reads only —
     * a write/delete ({@link #resolveObjectPath}) must never touch legacy data, since it isn't
     * known to belong to any one account and two accounts can share a bucket name. Copying
     * (not moving) leaves the ambiguous source in place so every account that reads it gets
     * its own copy.
     */
    private Path resolveObjectPathForRead(String bucketName, String key) {
        return resolveObjectPathForRead(ownerId(), bucketName, key);
    }

    private Path resolveObjectPathForRead(String accountId, String bucketName, String key) {
        Path resolved = resolveObjectPath(accountId, bucketName, key);
        if (hasLegacyPath(key, DATA_SUFFIX)) {
            copyLegacyFileIfPresent(legacyObjectPath(bucketName, key), resolved);
        }
        return resolved;
    }

    private Path resolveVersionedPath(String bucketName, String key, String versionId) {
        return resolveVersionedPath(ownerId(), bucketName, key, versionId);
    }

    private Path resolveVersionedPath(String accountId, String bucketName, String key, String versionId) {
        requireKeyWithinBucket(key, false);
        return pathWithin(versionsDirectory(accountId, bucketName),
                diskKeyPath(key, "", false) + "/" + versionId + DATA_SUFFIX);
    }

    private Path versionsDirectory(String accountId, String bucketName) {
        return bucketDirectory(
                dataRoot.resolve(ACCOUNT_STORAGE_ROOT).resolve(accountId).resolve(VERSION_STORAGE_ROOT), bucketName);
    }

    /** Where releases before keys had body paths of their own kept the body of one version of {@code key}. */
    private Path foldedVersionedPath(String accountId, String bucketName, String key, String versionId) {
        return versionsDirectory(accountId, bucketName).resolve(encodePathSegments(withoutLeadingSlashes(key), ""))
                .resolve(versionId + DATA_SUFFIX).normalize();
    }

    private Path legacyVersionedPath(String bucketName, String key, String versionId) {
        Path bucketDir = dataRoot.resolve(VERSION_STORAGE_ROOT).resolve(bucketName).normalize();
        return legacyPathWithin(bucketDir,
                bucketDir.resolve(withoutLeadingSlashes(key)).resolve(versionId + DATA_SUFFIX));
    }

    /** Read-only counterpart of {@link #resolveObjectPathForRead} for versioned objects. */
    private Path resolveVersionedPathForRead(String bucketName, String key, String versionId) {
        return resolveVersionedPathForRead(ownerId(), bucketName, key, versionId);
    }

    private Path resolveVersionedPathForRead(String accountId, String bucketName, String key, String versionId) {
        Path resolved = resolveVersionedPath(accountId, bucketName, key, versionId);
        if (hasLegacyPath(key, "")) {
            copyLegacyFileIfPresent(legacyVersionedPath(bucketName, key, versionId), resolved);
        }
        return resolved;
    }

    private ReentrantLock diskFileLock(Path path) {
        // A stripe collision just serializes unrelated paths — safe, unlike a map entry.
        return diskFileLocks[Math.floorMod(path.hashCode(), diskFileLocks.length)];
    }

    /**
     * Copies in a legacy file for {@code newPath}, under the same lock {@link #writeFile}/
     * {@link #deleteFile} hold for that path — otherwise a concurrent write could land its
     * real content and then be silently clobbered by a racing legacy copy.
     */
    private void copyLegacyFileIfPresent(Path legacyPath, Path newPath) {
        if (!Files.exists(legacyPath)) {
            return;
        }
        ReentrantLock lock = diskFileLock(newPath);
        lock.lock();
        try {
            if (Files.exists(newPath)) {
                return;
            }
            Files.createDirectories(newPath.getParent());
            Files.copy(legacyPath, newPath);
        } catch (IOException e) {
            // A failed copy can leave newPath truncated, which would wrongly look
            // "already migrated" on a later retry — clean it up before rethrowing.
            deleteQuietly(newPath, "partially-copied legacy S3 object file, so a later read can retry migration");
            throw new UncheckedIOException("Failed to copy legacy S3 object file to account-scoped layout", e);
        } finally {
            lock.unlock();
        }
    }

    private void deleteQuietly(Path path, String reason) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            LOG.warnv(e, "Failed to delete {0} ({1})", path, reason);
        }
    }

    private void writeVersionedFile(String bucketName, String key, String versionId, byte[] data) {
        writeVersionedFile(ownerId(), bucketName, key, versionId, data);
    }

    private void writeVersionedFile(
            String accountId, String bucketName, String key, String versionId, byte[] data) {
        if (inMemory) {
            memoryDataStore.put(physicalVersionedKey(accountId, bucketName, key, versionId), data);
            return;
        }
        Path filePath = resolveVersionedPath(accountId, bucketName, key, versionId);
        ReentrantLock lock = diskFileLock(filePath);
        lock.lock();
        try {
            atomicWrite(filePath, data);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write versioned S3 object file", e);
        } finally {
            lock.unlock();
        }
    }

    /** Preserves the canonical body under the literal null-version history path. */
    private void archiveCurrentFile(String accountId, String bucketName, String key) {
        if (inMemory) {
            byte[] data = memoryDataStore.get(physicalKey(accountId, bucketName, key));
            if (data == null) {
                throw new IllegalStateException("S3 object data is missing for " + bucketName + "/" + key);
            }
            memoryDataStore.put(physicalVersionedKey(accountId, bucketName, key, "null"), data);
            return;
        }
        linkIntoPlace(resolveObjectPathForRead(accountId, bucketName, key),
                resolveVersionedPath(accountId, bucketName, key, "null"));
    }

    private void restoreNullAfterFailedWrite(String accountId, String bucketName, String key,
                                              S3Object previous, S3Object priorHistory,
                                              String failedVersionId, RuntimeException failure) {
        try {
            if (inMemory) {
                memoryDataStore.put(physicalKey(accountId, bucketName, key),
                        memoryDataStore.get(physicalVersionedKey(accountId, bucketName, key, "null")));
            } else {
                linkIntoPlace(resolveVersionedPath(accountId, bucketName, key, "null"),
                        resolveObjectPath(accountId, bucketName, key));
            }
            S3Object restored = copyObject(previous);
            restored.setDataGeneration(nextDataGeneration());
            putObjectForAccount(accountId, objectKey(bucketName, key), restored);
            deleteObjectForAccount(accountId, versionedKey(bucketName, key, failedVersionId));
            if (priorHistory != null) {
                priorHistory.setDataGeneration(restored.getDataGeneration());
                putObjectForAccount(accountId, versionedKey(bucketName, key, "null"), priorHistory);
            } else {
                deleteObjectForAccount(accountId, versionedKey(bucketName, key, "null"));
                deleteVersionedFile(accountId, bucketName, key, "null");
            }
            deleteVersionedFile(accountId, bucketName, key, failedVersionId);
        } catch (RuntimeException recoveryFailure) {
            failure.addSuppressed(recoveryFailure);
            LOG.errorv(recoveryFailure, "Failed to restore null version after failed write: {0}/{1}", bucketName, key);
        }
    }

    private void restoreCurrentAfterFailedPublication(String accountId, String bucketName, String key,
                                                       S3Object previous, RuntimeException failure) {
        try {
            if (previous.isDeleteMarker()) {
                deleteFile(accountId, bucketName, key);
            } else if (inMemory) {
                byte[] original = memoryDataStore.get(
                        physicalVersionedKey(accountId, bucketName, key, storedVersionId(previous)));
                memoryDataStore.put(physicalKey(accountId, bucketName, key), Objects.requireNonNull(original));
            } else {
                linkIntoPlace(resolveVersionedPathForRead(accountId, bucketName, key, storedVersionId(previous)),
                        resolveObjectPath(accountId, bucketName, key));
            }
            S3Object restored = copyObject(previous);
            restored.setDataGeneration(nextDataGeneration());
            putObjectForAccount(accountId, versionedKey(bucketName, key, storedVersionId(restored)), restored);
            putObjectForAccount(accountId, objectKey(bucketName, key), restored);
        } catch (RuntimeException recoveryFailure) {
            failure.addSuppressed(recoveryFailure);
            LOG.errorv(recoveryFailure, "Failed to restore current version after failed publication: {0}/{1}",
                    bucketName, key);
        }
    }

    private boolean checkArchivedNullLock(String accountId, String bucketName, String key,
                                         boolean bypassGovernance) {
        Optional<S3Object> archived = resolveObjectForAccount(accountId, versionedKey(bucketName, key, "null"))
                .filter(object -> key.equals(object.getKey()))
                .filter(object -> object.getVersionId() == null && !object.isDeleteMarker());
        archived.ifPresent(object -> checkLockProtection(object, bypassGovernance));
        return archived.isPresent();
    }

    private void deleteArchivedNullVersion(
            String accountId, String bucketName, String key, boolean deleteAnnotations) {
        String storeKey = versionedKey(bucketName, key, "null");
        boolean archived = resolveObjectForAccount(accountId, storeKey)
                .filter(object -> key.equals(object.getKey()))
                .filter(object -> object.getVersionId() == null)
                .isPresent();
        if (!archived) {
            return;
        }
        deleteObjectForAccount(accountId, storeKey);
        deleteVersionedFile(accountId, bucketName, key, "null");
        if (deleteAnnotations) {
            deleteAllAnnotationsFor(bucketName, key, null);
        }
    }

    private byte[] readVersionedFile(String accountId, String bucketName, String key, String versionId) {
        if (inMemory) {
            return memoryDataStore.get(physicalVersionedKey(accountId, bucketName, key, versionId));
        }
        try {
            return Files.readAllBytes(resolveVersionedPathForRead(accountId, bucketName, key, versionId));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read versioned S3 object file", e);
        }
    }

    private void writeFile(String bucketName, String key, byte[] data) {
        writeFile(ownerId(), bucketName, key, data);
    }

    private void writeFile(String accountId, String bucketName, String key, byte[] data) {
        if (inMemory) {
            memoryDataStore.put(physicalKey(accountId, bucketName, key), data);
            return;
        }
        Path filePath = resolveObjectPath(accountId, bucketName, key);
        ReentrantLock lock = diskFileLock(filePath);
        lock.lock();
        try {
            atomicWrite(filePath, data);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write S3 object file", e);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Writes {@code data} to {@code filePath} such that a concurrent reader ({@link #readFile})
     * always observes either the complete previous file or the complete new one — never a
     * truncated view. {@code Files.write} truncates-then-writes in place, so a reader that opens
     * the path mid-write reads a short or empty file; under LZA's Bootstrap fan-out that torn
     * read surfaced as an empty {@code src-Config} secondary source. Writing to a unique sibling
     * temp file and atomically renaming it over the target closes that window. The temp name is
     * unique per call so concurrent writers to the same key never clobber each other's temp file;
     * whichever rename lands last wins, and every rename is all-or-nothing. It is also
     * constant-length, because a name derived from the target's would exceed the 255-byte
     * file-name limit for a target at that limit.
     */
    private void atomicWrite(Path filePath, byte[] data) throws IOException {
        Files.createDirectories(filePath.getParent());
        Path tmp = filePath.resolveSibling(tempSiblingName());
        try {
            Files.write(tmp, data);
            replaceAtomically(tmp, filePath);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void replaceAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            // Rare filesystems (some network mounts) reject ATOMIC_MOVE; fall back to a plain
            // replace. This narrows but does not fully close the window, which is acceptable only
            // because the default overlay/ext filesystems used here support atomic rename.
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // A name derived from the target's, like the earlier "<target>.tmp-<uuid>", would run past
    // the 255-byte file-name limit for a target at that limit. This one is constant-length and
    // still unique per call, and never collides with an object file (those end in ".s3data").
    private static String tempSiblingName() {
        return ".tmp-" + UUID.randomUUID();
    }

    /**
     * Moves an assembled multipart object to {@code target} with the same all-or-nothing rename
     * {@link #atomicWrite} ends with: a concurrent reader sees the previous file or the whole new
     * one, and the move costs the same whatever the object's size.
     */
    private void moveIntoPlace(Path source, Path target) {
        ReentrantLock lock = diskFileLock(target);
        lock.lock();
        try {
            Files.createDirectories(target.getParent());
            replaceAtomically(source, target);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to move assembled S3 object file into place", e);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Gives {@code target} the file already stored at {@code source} through a hard link, so a body
     * a versioned object already has on disk is shared instead of being copied under the bucket
     * lock. Sharing the file is safe because no object file is ever modified in place: every write
     * replaces its path with a rename, which leaves the file under the other name untouched.
     * A filesystem without hard links gets a copy instead.
     */
    private void linkIntoPlace(Path source, Path target) {
        ReentrantLock lock = diskFileLock(target);
        lock.lock();
        Path tmp = target.resolveSibling(tempSiblingName());
        try {
            Files.createDirectories(target.getParent());
            try {
                Files.createLink(tmp, source);
            } catch (UnsupportedOperationException | FileSystemException e) {
                LOG.debugv(e, "No hard link for {0}, copying {1} instead", target, source);
                Files.copy(source, tmp);
            }
            replaceAtomically(tmp, target);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to link S3 object file into place", e);
        } finally {
            deleteQuietly(tmp, "temporary link of an S3 object file that was not put in place");
            lock.unlock();
        }
    }

    /**
     * Makes the stored body of {@code versionId} the key's current body without reading it, so a
     * version of any size can be promoted: on disk the current file becomes a hard link to the
     * version's file, and in memory both entries share the version's array.
     */
    private void promoteVersionedFile(String bucketName, String key, String versionId) {
        if (inMemory) {
            byte[] data = memoryDataStore.get(physicalVersionedKey(bucketName, key, versionId));
            if (data != null) {
                memoryDataStore.put(physicalKey(bucketName, key), data);
            } else {
                deleteFile(bucketName, key);
            }
            return;
        }
        linkIntoPlace(resolveVersionedPathForRead(bucketName, key, versionId), resolveObjectPath(bucketName, key));
    }

    private byte[] readFile(String bucketName, String key) {
        return readFile(ownerId(), bucketName, key);
    }

    private byte[] readFile(String accountId, String bucketName, String key) {
        if (inMemory) {
            return memoryDataStore.get(physicalKey(accountId, bucketName, key));
        }
        try {
            return Files.readAllBytes(resolveObjectPathForRead(accountId, bucketName, key));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read S3 object file", e);
        }
    }

    private void deleteFile(String bucketName, String key) {
        deleteFile(ownerId(), bucketName, key);
    }

    private void deleteFile(String accountId, String bucketName, String key) {
        if (inMemory) {
            memoryDataStore.remove(physicalKey(accountId, bucketName, key));
            return;
        }
        Path filePath = resolveObjectPath(accountId, bucketName, key);
        ReentrantLock lock = diskFileLock(filePath);
        lock.lock();
        try {
            Files.deleteIfExists(filePath);
        } catch (IOException e) {
            LOG.errorv(e, "Failed to delete S3 object file: {0}/{1}", bucketName, key);
        } finally {
            lock.unlock();
        }
    }

    private void deleteVersionedFile(String bucketName, String key, String versionId) {
        deleteVersionedFile(ownerId(), bucketName, key, versionId);
    }

    private void deleteVersionedFile(String accountId, String bucketName, String key, String versionId) {
        if (inMemory) {
            memoryDataStore.remove(physicalVersionedKey(accountId, bucketName, key, versionId));
            return;
        }
        Path filePath = resolveVersionedPath(accountId, bucketName, key, versionId);
        ReentrantLock lock = diskFileLock(filePath);
        lock.lock();
        try {
            Files.deleteIfExists(filePath);
        } catch (IOException e) {
            LOG.errorv(e, "Failed to delete versioned S3 object file: {0}/{1} v={2}", bucketName, key, versionId);
        } finally {
            lock.unlock();
        }
    }

    private void deleteDirectory(Path dir) {
        try {
            FileTrees.delete(dir);
        } catch (IOException e) {
            LOG.errorv(e, "Failed to delete directory: {0}", dir);
        }
    }

    private S3Object copyS3Object(String sourceBucket, String sourceKey,
                          String destBucket, String destKey, CopySource copySource, CopyObjectOptions options) {
        S3Object source = copySource.object();
        ensureBucketExists(destBucket);
        CopyObjectOptions effectiveOptions = options != null ? options : new CopyObjectOptions();
        String normalizedServerSideEncryption = normalizeServerSideEncryption(effectiveOptions.getServerSideEncryption());
        SseCustomerKey destinationCustomerKey = validateSseCustomerKey(
                effectiveOptions.getSseCustomerAlgorithm(),
                effectiveOptions.getSseCustomerKey(),
                effectiveOptions.getSseCustomerKeyMd5());
        rejectConflictingServerSideEncryption(normalizedServerSideEncryption, destinationCustomerKey);
        Bucket destination = resolveBucket(destBucket).orElseThrow(() -> noSuchBucket());
        rejectBlockedSseCustomerEncryption(destination, destBucket, destKey, destinationCustomerKey);

        boolean replaceMetadata = "REPLACE".equalsIgnoreCase(effectiveOptions.getMetadataDirective());
        Map<String, String> metadata = replaceMetadata ? new LinkedHashMap<>() : new LinkedHashMap<>(source.getMetadata());
        if (replaceMetadata && effectiveOptions.getReplacementMetadata() != null) {
            metadata.putAll(effectiveOptions.getReplacementMetadata());
        }

        // REPLACE takes these headers from the request only; an omitted one is not carried over,
        // and an omitted Content-Type becomes S3's binary/octet-stream.
        String effectiveContentType = replaceMetadata
                ? (effectiveOptions.getContentType() != null ? effectiveOptions.getContentType() : "binary/octet-stream")
                : source.getContentType();
        // A copy does not inherit the source's storage class: absent the header it is STANDARD, which
        // is what makes a copy of a restored archive object readable.
        String effectiveStorageClass = effectiveOptions.getStorageClass();
        String effectiveContentEncoding = replaceMetadata
                ? effectiveOptions.getContentEncoding()
                : source.getContentEncoding();
        String effectiveContentDisposition = replaceMetadata
                ? effectiveOptions.getContentDisposition()
                : source.getContentDisposition();
        String effectiveCacheControl = replaceMetadata
                ? effectiveOptions.getCacheControl()
                : source.getCacheControl();
        String effectiveSseKmsKeyId = new ObjectEncryption(normalizedServerSideEncryption,
                effectiveOptions.getSseKmsKeyId()).keptKmsKeyId();
        Boolean effectiveBucketKey = copiedBucketKey(effectiveOptions.getBucketKeyEnabled(), source);
        boolean replaceTags = "REPLACE".equalsIgnoreCase(effectiveOptions.getTaggingDirective());
        Map<String, String> effectiveTags = replaceTags
                ? effectiveOptions.getReplacementTagging()
                : source.getTags();

        // A copy is written as one object without a part manifest; a composite source gets a
        // full-object checksum recomputed with its algorithm, as AWS does.
        S3Checksum effectiveChecksum = source.getChecksum();
        ChecksumAlgorithm copyChecksumAlgorithm = ChecksumAlgorithm.fromWireValue(effectiveOptions.getChecksumAlgorithm());
        if (copyChecksumAlgorithm == null && effectiveChecksum != null
                && effectiveChecksum.getChecksumType() == ChecksumType.COMPOSITE) {
            copyChecksumAlgorithm = effectiveChecksum.algorithm();
        }
        if (copyChecksumAlgorithm != null) {
            effectiveChecksum = null;
        }
        // Prepared before any bucket monitor is taken, so reading a large source to hash it never
        // holds up other writes to either bucket.
        CopyBody body = copyBody(copySource, effectiveChecksum, copyChecksumAlgorithm);

        // Annotations travel with the copy by default (x-amz-annotation-directive COPY). They are
        // snapshotted before storeObject: a self-copy (same bucket and key) or a pre-versioning
        // overwrite deletes the shared annotation entries as part of the overwrite, so metadata
        // and payload must be read beforehand. The snapshot holds payload bytes in memory, the
        // same profile as the source body copy itself.
        boolean copyAnnotations = !"EXCLUDE".equalsIgnoreCase(effectiveOptions.getAnnotationDirective());
        AccountAwareStorageBackend.OwnedEntry<Bucket> destEntry = resolveBucketEntry(destBucket)
                .orElseThrow(() -> noSuchBucket());
        boolean selfCopy = sourceBucket.equals(destBucket)
                && Objects.equals(copySource.bucketAccountId(), destEntry.account());
        // resolveBucket (not requireBucket): with globalBucketNamespace the bucket can belong to
        // another account, and this must be the same instance the write path (storeObject) locks.
        AccountAwareStorageBackend<Bucket> awareBuckets = accountAwareBucketStore();
        Bucket sourceMonitor = (copySource.bucketAccountId() != null && awareBuckets != null
                ? awareBuckets.getForAccount(copySource.bucketAccountId(), sourceBucket)
                : resolveBucket(sourceBucket))
                .orElseThrow(() -> noSuchBucket());
        List<AnnotationSnapshot> sourceAnnotations = List.of();
        if (copyAnnotations && !selfCopy) {
            // Cross-bucket copy: the destination overwrite cannot touch the source's annotation
            // entries, so a monitor-guarded snapshot is enough. Holding the source monitor across
            // storeObject here would risk a deadlock with a concurrent reverse copy.
            synchronized (sourceMonitor) {
                sourceAnnotations = snapshotAnnotations(source, copySource.bucketAccountId());
            }
        }

        // A copy is written as one object, so it keeps the ETag storeObject computed (the MD5 of the
        // whole content) instead of the source's, which for a multipart source ends in "-N". As on S3.
        if (selfCopy) {
            // The overwrite deletes the shared annotation entries, so snapshot, overwrite, and
            // restore must be atomic against annotation writes: all three under the bucket
            // monitor, which storeObject re-enters for the same bucket.
            S3Object[] result = {null};
            synchronized (sourceMonitor) {
                if (copyAnnotations) {
                    sourceAnnotations = snapshotAnnotations(source, copySource.bucketAccountId());
                }
                result[0] = storeObjectCopy(destBucket, destKey, body, metadata,
                        effectiveContentType, effectiveStorageClass, effectiveContentEncoding,
                        effectiveContentDisposition, effectiveCacheControl, normalizedServerSideEncryption,
                        effectiveSseKmsKeyId, effectiveBucketKey, effectiveOptions, copyChecksumAlgorithm,
                        effectiveTags);
                if (copyAnnotations) {
                    restoreAnnotations(sourceAnnotations, destBucket, destKey, result[0], destEntry.account());
                }
            }
            // Fired outside the bucket monitor, matching the cross-bucket path.
            LOG.debugv("Copied object: {0}/{1} -> {2}/{3}", sourceBucket, sourceKey, destBucket, destKey);
            fireNotifications(destBucket, destKey, "ObjectCreated:Copy", result[0]);
            return result[0];
        }
        // Publish and restore under the DESTINATION bucket monitor: an overwrite of the
        // destination key is serialized against the restore, so the copied annotations can
        // never attach to a newer, unrelated object that lands in between (the annotations'
        // plain-key identity is shared by every non-versioned object at this key). The source
        // monitor above was already released, so the two locks are never held together and a
        // concurrent reverse copy cannot deadlock. resolveBucket (not requireBucket) keeps
        // cross-account destinations working with globalBucketNamespace, and returns the same
        // instance storeObject locks, so this monitor re-enters the write path's own.
        S3Object[] result = {null};
        synchronized (resolveBucket(destBucket)
                .orElseThrow(() -> noSuchBucket())) {
            result[0] = storeObjectCopy(destBucket, destKey, body, metadata,
                    effectiveContentType, effectiveStorageClass, effectiveContentEncoding,
                    effectiveContentDisposition, effectiveCacheControl, normalizedServerSideEncryption,
                    effectiveSseKmsKeyId, effectiveBucketKey, effectiveOptions, copyChecksumAlgorithm,
                    effectiveTags);
            if (copyAnnotations) {
                restoreAnnotations(sourceAnnotations, destBucket, destKey, result[0], destEntry.account());
            }
        }
        // Fired outside the bucket monitor, matching the self-copy path.
        LOG.debugv("Copied object: {0}/{1} -> {2}/{3}", sourceBucket, sourceKey, destBucket, destKey);
        fireNotifications(destBucket, destKey, "ObjectCreated:Copy", result[0]);
        return result[0];
    }

    private S3Object storeObjectCopy(String destBucket, String destKey, CopyBody body,
                                     Map<String, String> metadata,
                                     String effectiveContentType, String effectiveStorageClass,
                                     String effectiveContentEncoding, String effectiveContentDisposition,
                                     String effectiveCacheControl, String effectiveServerSideEncryption,
                                     String effectiveSseKmsKeyId, Boolean effectiveBucketKey,
                                     CopyObjectOptions effectiveOptions, ChecksumAlgorithm copyChecksumAlgorithm,
                                     Map<String, String> effectiveTags) {
        return storeObject(destBucket, destKey, body.body(), effectiveContentType,
                metadata, body.checksum(), null,
                new PutObjectOptions()
                        .withStorageClass(effectiveStorageClass)
                        .withContentEncoding(effectiveContentEncoding)
                        .withContentDisposition(effectiveContentDisposition)
                        .withCacheControl(effectiveCacheControl)
                        .withWebsiteRedirectLocation(validatedWebsiteRedirectLocation(effectiveOptions.getWebsiteRedirectLocation()))
                        .withServerSideEncryption(effectiveServerSideEncryption)
                        .withSseKmsKeyId(effectiveSseKmsKeyId)
                        .withBucketKeyEnabled(effectiveBucketKey)
                        .withSseKmsEncryptionContext(effectiveOptions.getSseKmsEncryptionContext())
                        .withSseCustomerAlgorithm(effectiveOptions.getSseCustomerAlgorithm())
                        .withSseCustomerKey(effectiveOptions.getSseCustomerKey())
                        .withSseCustomerKeyMd5(effectiveOptions.getSseCustomerKeyMd5())
                        .withAcl(effectiveOptions.getAcl())
                        .withGrantRead(effectiveOptions.getGrantRead())
                        .withGrantWrite(effectiveOptions.getGrantWrite())
                        .withGrantFullControl(effectiveOptions.getGrantFullControl())
                        .withGrantReadAcp(effectiveOptions.getGrantReadAcp())
                        .withGrantWriteAcp(effectiveOptions.getGrantWriteAcp())
                        .withObjectLockMode(effectiveOptions.getObjectLockMode())
                        .withRetainUntilDate(effectiveOptions.getRetainUntilDate())
                        .withLegalHoldStatus(effectiveOptions.getLegalHoldStatus())
                        .withChecksumAlgorithm(copyChecksumAlgorithm != null ? copyChecksumAlgorithm.name() : null)
                        .withTagging(effectiveTags)
                        .withIfMatch(effectiveOptions.getIfMatch())
                        .withIfNoneMatch(effectiveOptions.getIfNoneMatch())
                        .withStoringOperation("CopyObject"),
                body.eTag());
    }

    /**
     * The S3 Bucket Key choice a copy of {@code source} writes with: its own {@code requested} one, else the source's
     * Bucket Key where it has one ("S3 Bucket Key settings are inherited from the bucket configuration unless the
     * source objects already has an S3 Bucket Key configured"), else none, leaving it to the destination bucket's.
     * The source's encryption context is not copied ("The additional encryption context of the source object won't
     * be copied to the destination object").
     */
    static Boolean copiedBucketKey(Boolean requested, S3Object source) {
        return requested != null ? requested : source != null && source.isBucketKeyEnabled() ? Boolean.TRUE : null;
    }

    /**
     * The S3 Bucket Key choice a copy of the version {@code versionId} names of {@code bucketName}'s {@code key}, or
     * of its current version, writes with ({@link #copiedBucketKey(Boolean, S3Object)}); its own {@code requested}
     * one for a source S3 does not hold, which the copy reports.
     */
    public Boolean copiedBucketKey(Boolean requested, String bucketName, String key, String versionId) {
        if (requested != null) {
            return requested;
        }
        try {
            return copiedBucketKey(null, getStoredObject(bucketName, key, versionId));
        } catch (AwsException ignored) {
            // The copy reports the source missing.
            return null;
        }
    }

    private record AnnotationSnapshot(ObjectAnnotation metadata, byte[] payload) {}

    private List<AnnotationSnapshot> snapshotAnnotations(S3Object source, String accountId) {
        if (accountId != null) {
            return RequestScopes.callAs(accountId, () -> snapshotAnnotations(source));
        }
        return snapshotAnnotations(source);
    }

    private List<AnnotationSnapshot> snapshotAnnotations(S3Object source) {
        String sourceParentKey = annotationParentKey(source.getBucketName(), source.getKey(), source.getVersionId());
        List<AnnotationSnapshot> snapshots = new ArrayList<>();
        for (ObjectAnnotation annotation : annotationStore.scan(k -> k.startsWith(sourceParentKey + ANNOTATION_SEPARATOR))) {
            byte[] payload = readAnnotationPayload(annotation);
            if (payload != null) {
                snapshots.add(new AnnotationSnapshot(annotation, payload));
            }
        }
        return snapshots;
    }

    private void restoreAnnotations(List<AnnotationSnapshot> snapshots, String destBucket, String destKey,
                                    S3Object copy, String accountId) {
        if (snapshots.isEmpty()) {
            return;
        }
        if (accountId != null) {
            RequestScopes.callAs(accountId, () -> {
                restoreAnnotations(snapshots, destBucket, destKey, copy);
                return null;
            });
            return;
        }
        restoreAnnotations(snapshots, destBucket, destKey, copy);
    }

    private void restoreAnnotations(List<AnnotationSnapshot> snapshots, String destBucket, String destKey,
                                    S3Object copy) {
        if (copy.getSseCustomerAlgorithm() != null) {
            // The destination copy is SSE-C encrypted: annotations cannot live on it, the same
            // rule a direct PutObjectAnnotation enforces.
            return;
        }
        String destParentKey = annotationParentKey(destBucket, destKey, copy.getVersionId());
        // The destination object is already published, so a mid-restore failure must not leave a
        // partial annotation set behind (a failed copy whose retry would find partial state).
        // Every restored annotation is tracked before its writes; on failure the written
        // annotations are rolled back best-effort, leaving the destination with none of the
        // copied annotations rather than a partial set.
        List<ObjectAnnotation> restored = new ArrayList<>();
        try {
            for (AnnotationSnapshot snapshot : snapshots) {
                // The payload bytes are identical, so the source annotation's ETag and checksum
                // are preserved; only the identity fields and lastModified are recomputed.
                ObjectAnnotation copied = new ObjectAnnotation(destBucket, destKey, copy.getVersionId(),
                        snapshot.metadata().getAnnotationName(), snapshot.metadata().getSize(),
                        snapshot.metadata().getETag(), Instant.now(),
                        snapshot.metadata().getChecksumAlgorithm(), snapshot.metadata().getChecksumValue());
                copied.setServerSideEncryption(copy.getServerSideEncryption());
                restored.add(copied);
                writeAnnotationPayload(copied, snapshot.payload());
                annotationStore.put(annotationStoreKey(destParentKey, copied.getAnnotationName()), copied);
            }
        } catch (RuntimeException e) {
            for (ObjectAnnotation restoredAnnotation : restored) {
                try {
                    annotationStore.delete(annotationStoreKey(destParentKey, restoredAnnotation.getAnnotationName()));
                    deleteAnnotationPayload(restoredAnnotation);
                } catch (RuntimeException rollbackError) {
                    LOG.warnv(rollbackError, "Failed to roll back annotation {0} on copy destination {1}/{2}",
                            restoredAnnotation.getAnnotationName(), destBucket, destKey);
                }
            }
            throw e;
        }
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (Bucket bucket : listBuckets()) {
            resources.add(new ExplorerResource(
                    AwsArnUtils.Arn.global(AwsRegions.partitionFor(bucket.getRegion() != null
                            ? bucket.getRegion() : regionResolver.getDefaultRegion()), "s3", "", bucket.getName()).toString(),
                    "s3:bucket",
                    "s3",
                    bucket.getRegion() != null ? bucket.getRegion() : regionResolver.getDefaultRegion(),
                    regionResolver.getAccountId(),
                    bucket.getCreationDate() != null ? bucket.getCreationDate() : Instant.now(),
                    bucket.getTags() != null ? bucket.getTags() : Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("s3:bucket", "s3", true));
    }
}
