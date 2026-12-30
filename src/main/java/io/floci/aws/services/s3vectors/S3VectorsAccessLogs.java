package io.floci.aws.services.s3vectors;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.LogDeliveryBuffer;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.s3.S3AccessLogTarget;
import io.floci.aws.services.s3.S3AccessLogs;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.ServerAccessLogObjects;
import io.floci.aws.services.s3vectors.model.VectorBucketLogging;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.ShutdownOrder;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Server access logging of vector buckets: the check of the bucket the logs go to, and the records kept until they are
 * delivered to it, every {@code floci.services.s3vectors.server-access-logs-flush-interval-seconds} and when Floci
 * shuts down. The log objects are written as S3's own server access logs are ({@link ServerAccessLogObjects}), by the
 * log delivery service, which the target bucket's policy has to let write them when IAM enforcement is on. Delivery is
 * best-effort, as S3 Vectors' is: records whose target bucket is gone or no longer meets the requirements are dropped.
 */
@ApplicationScoped
public class S3VectorsAccessLogs implements Resettable, ShutdownHook {

    private static final String NAMESPACE = "s3vectors";
    private static final String PUT_OPERATION = "PutVectorBucketLogging";
    private static final int MAX_PREFIX_BYTES = 800;
    private static final Logger LOG = Logger.getLogger(S3VectorsAccessLogs.class);

    /** A record's log, and the vector bucket's ARN, which delivers it. */
    record Source(S3AccessLogs.Log log, String bucketArn) {
    }

    private final S3VectorsService service;
    private final S3Service s3Service;
    private final IamEnforcementFilter iam;
    private final ServiceCallAuthorizer authorizer;
    private final RegionResolver regionResolver;
    private final ServerAccessLogObjects objects;
    private final LogDeliveryBuffer<Source, S3VectorsAccessLogRecord> buffer;

    @Inject
    public S3VectorsAccessLogs(S3VectorsService service, S3Service s3Service, IamEnforcementFilter iam,
                               ServiceCallAuthorizer authorizer, RegionResolver regionResolver,
                               EmulatorConfig config) {
        this(service, s3Service, iam, authorizer, regionResolver, config, Clock.systemUTC());
    }

    S3VectorsAccessLogs(S3VectorsService service, S3Service s3Service, IamEnforcementFilter iam,
                        ServiceCallAuthorizer authorizer, RegionResolver regionResolver, EmulatorConfig config,
                        Clock clock) {
        this.service = service;
        this.s3Service = s3Service;
        this.iam = iam;
        this.authorizer = authorizer;
        this.regionResolver = regionResolver;
        this.objects = new ServerAccessLogObjects(s3Service, ServerAccessLogObjects.MAX_RECORDS);
        EmulatorConfig.S3VectorsServiceConfig s3vectors = config.services().s3vectors();
        this.buffer = new LogDeliveryBuffer<>("s3vectors-server-access-logs",
                s3vectors.enabled() && s3vectors.serverAccessLogsEnabled(),
                s3vectors.serverAccessLogsFlushIntervalSeconds(), clock,
                LogDeliveryBuffer.MAX_PENDING_RECORDS,
                source -> "server access log records of vector bucket " + source.log().sourceBucket(),
                (source, records, now) -> RequestScopes.runAs(source.log().accountId(), source.log().region(),
                        () -> deliver(source, records, now)));
    }

    void onStart(@Observes StartupEvent ignored) {
        buffer.start();
    }

    /**
     * The logging configuration of {@code loggingStatus}, the {@code vectorBucketLoggingStatus} of a
     * PutVectorBucketLogging request, checked against the model's constraints; null for the empty one that turns
     * logging off.
     */
    public static VectorBucketLogging loggingOf(Object loggingStatus) {
        S3VectorsRequestShapes.checkLoggingStatus(loggingStatus);
        JsonNode enabled = JacksonConfig.jsonMapper().valueToTree(loggingStatus).path("loggingEnabled");
        return enabled.isObject() ? new VectorBucketLogging(enabled.path("targetBucket").stringValue(),
                enabled.path("targetPrefix").stringValue(), enabled.path("targetObjectKeyFormat")
                        .path("partitionedPrefix").path("partitionDateSource").stringValue()) : null;
    }

    /**
     * {@link #putLogging}, for a request of the current caller, whose own permissions on the target bucket S3 Vectors
     * checks its requirements with ("S3 Vectors uses these permissions to check the destination bucket requirements
     * when you turn on logging"): the ones the generated table gives PutVectorBucketLogging
     * ({@link IamAuthorizedActions#callerRequests}).
     */
    void putLoggingAsCaller(String bucketName, VectorBucketLogging logging, String region) {
        service.getVectorBucket(bucketName, region);
        if (logging != null) {
            String target = S3ResourceArns.bucket(regionResolver.partitionForRegion(region), logging.targetBucket());
            IamEnforcementFilter.CallerRequestCheck check = iam.callerRequestCheck();
            for (IamAuthorizedActions.RunRequest request
                    : IamAuthorizedActions.callerRequests(NAMESPACE, PUT_OPERATION)) {
                check.refusal(request.endpoint(), request.action(), target).ifPresent(refusal -> {
                    throw new AwsException("AccessDeniedException", refusal, 403);
                });
            }
        }
        putLogging(bucketName, logging, region);
    }

    /**
     * Sends the server access logs of a vector bucket to {@code logging}, or with null turns them off. A target that
     * does not meet the requirements is refused ({@link #requireTarget}).
     */
    void putLogging(String bucketName, VectorBucketLogging logging, String region) {
        service.getVectorBucket(bucketName, region);
        requireTarget(logging, region);
        service.putLogging(bucketName, logging, region);
    }

    /**
     * Refuses a {@code logging} whose target bucket does not meet a requirement S3 Vectors checks: that it is in the
     * account and Region of the vector bucket, {@code region}, has no KMS default encryption and no Object Lock. The
     * guide says the error names the requirement, not how, so the wording is Floci's. Null, no logging, has none.
     */
    public void requireTarget(VectorBucketLogging logging, String region) {
        if (logging != null) {
            if (logging.targetPrefix().getBytes(StandardCharsets.UTF_8).length > MAX_PREFIX_BYTES) {
                throw invalid("The target prefix must have at most " + MAX_PREFIX_BYTES + " bytes in UTF-8 encoding");
            }
            unmetRequirement(logging.targetBucket(), region).ifPresent(unmet -> {
                throw invalid(unmet);
            });
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    /** The first requirement S3 Vectors checks that the current account's bucket {@code target} does not meet. */
    private Optional<String> unmetRequirement(String target, String region) {
        if (!s3Service.ownsBucket(target)) {
            return Optional.of("The target bucket must exist and be owned by the same AWS account as the vector bucket");
        }
        if (!s3Service.findBucketRegion(target).filter(region::equals).isPresent()) {
            return Optional.of("The target bucket must be in the same AWS Region as the vector bucket");
        }
        if (s3Service.defaultEncryptionAlgorithm(target).filter(S3Service::isKmsEncryption).isPresent()) {
            return Optional.of("The target bucket must not use SSE-KMS or DSSE-KMS default encryption");
        }
        if (s3Service.isObjectLockEnabled(target)) {
            return Optional.of("The target bucket must not have S3 Object Lock enabled");
        }
        return Optional.empty();
    }

    /** Where the records of requests to a vector bucket of the request's account go, or empty when it does not log. */
    Optional<Source> sourceOf(String bucketName, String region) {
        return service.existingBucket(bucketName, region).filter(bucket -> bucket.getLogging() != null)
                .map(bucket -> {
                    VectorBucketLogging logging = bucket.getLogging();
                    S3AccessLogTarget target = new S3AccessLogTarget(logging.targetBucket(), logging.targetPrefix(),
                            "DeliveryTime".equals(logging.partitionDateSource())
                                    ? S3AccessLogTarget.KeyFormat.DELIVERY_TIME
                                    : S3AccessLogTarget.KeyFormat.EVENT_TIME);
                    return new Source(new S3AccessLogs.Log(regionResolver.getAccountId(), region, bucketName, target),
                            bucket.getVectorBucketArn());
                });
    }

    /** Keeps {@code record} for the next delivery of {@code source}'s log. */
    void record(Source source, S3VectorsAccessLogRecord record) {
        buffer.record(source, record);
    }

    /** Delivers every record kept so far, unless a reset is under way. */
    void deliver() {
        buffer.deliver();
    }

    private void deliver(Source source, List<S3VectorsAccessLogRecord> records, Instant now) {
        String target = source.log().target().bucket();
        Optional<String> unmet = unmetRequirement(target, source.log().region());
        if (unmet.isPresent() || s3Service.isRequesterPays(target)) {
            LOG.debugv("Dropped {0} server access log records of vector bucket {1}: {2}", records.size(),
                    source.log().sourceBucket(), unmet.orElse("The target bucket has Requester Pays enabled"));
            return;
        }
        IamAuthorizedActions.ServiceDelivery delivery = IamAuthorizedActions.vectorBucketLogDelivery();
        String partition = s3Service.bucketPartition(target);
        objects.write(source.log(), records, S3VectorsAccessLogRecord::time, S3VectorsAccessLogRecord::line, now,
                key -> authorizer.authorize(delivery.service(), delivery.action(),
                        S3ResourceArns.object(partition, target, key), source.bucketArn(),
                        source.log().accountId()) == Decision.ALLOW);
    }

    @Override
    public String shutdownHookName() {
        return "S3 Vectors server access logs";
    }

    // Before storage is flushed, so the log objects of the last records are persisted with everything else.
    @Override
    public int shutdownOrder() {
        return ShutdownOrder.STREAM_CONSUMERS + 60;
    }

    @Override
    public void onShutdown() {
        buffer.deliverAndStop();
    }

    @Override
    public void beforeReset() {
        buffer.pause();
    }

    // Records made before a reset would otherwise reach a target bucket of the same name created after it.
    @Override
    public void clear() {
        buffer.clear();
    }

    @Override
    public void afterReset() {
        buffer.resume();
    }
}
