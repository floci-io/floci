package io.floci.aws.services.cloudtrail;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Gzip;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cloudtrail.model.Trail;
import io.floci.aws.services.s3.S3Service;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Periodically drains queued CloudTrail records from {@link CloudTrailService}
 * and writes them as gzipped JSON log files into each trail's destination
 * S3 bucket, using AWS's documented key layout:
 *
 * <pre>{@code
 * ${prefix}AWSLogs/${accountId}/CloudTrail/${region}/yyyy/MM/dd/
 *   ${accountId}_CloudTrail_${region}_${YYYYMMDDTHHMMZ}_${rand12}.json.gz
 * }</pre>
 *
 * Real CloudTrail delivers logs with ~5 minute latency. The flush cadence
 * here is configurable so local dev / CI loops stay fast.
 */
@Startup
@ApplicationScoped
public class CloudTrailLogWriter {

    private static final Logger LOG = Logger.getLogger(CloudTrailLogWriter.class);
    static final int MAX_RECORDS_PER_LOG_FILE = 1_000;
    private static final int LOG_FILE_SLOT_MINUTES = 5;

    private static final DateTimeFormatter PATH_DATE = DateTimeFormatter.ofPattern("yyyy/MM/dd");
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmm'Z'");
    private static final String FILENAME_RAND_ALPHABET =
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

    private final EmulatorConfig config;
    private final CloudTrailService cloudTrailService;
    private final S3Service s3Service;
    private final RegionResolver regionResolver;
    private final ObjectMapper mapper;
    private final SecureRandom rng = new SecureRandom();
    private final ConcurrentHashMap<CloudTrailService.TrailKey, FlushLock> flushLocks = new ConcurrentHashMap<>();

    private ScheduledExecutorService executor;

    @Inject
    public CloudTrailLogWriter(EmulatorConfig config,
                               CloudTrailService cloudTrailService,
                               S3Service s3Service,
                               RegionResolver regionResolver,
                               ObjectMapper mapper) {
        this.config = config;
        this.cloudTrailService = cloudTrailService;
        this.s3Service = s3Service;
        this.regionResolver = regionResolver;
        this.mapper = mapper;
    }

    @PostConstruct
    void start() {
        if (!config.services().cloudtrail().enabled()) {
            return;
        }
        int interval = Math.max(1, config.services().cloudtrail().flushIntervalSeconds());
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cloudtrail-log-writer");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleAtFixedRate(this::flushAll, interval, interval, TimeUnit.SECONDS);
        LOG.infov("CloudTrail log writer started (flushIntervalSeconds={0})", interval);
    }

    void stop(@Observes ShutdownEvent event) {
        if (executor != null) {
            // Best-effort final flush so shutdown doesn't lose buffered events.
            try { flushAll(); } catch (Exception e) { LOG.warnv(e, "CloudTrail final flush on shutdown failed: some records may be lost"); }
            executor.shutdownNow();
            executor = null;
        }
    }

    /**
     * Force an immediate flush. Useful for tests and for deterministic CLI
     * verification.
     */
    public void flushNow() {
        flushAll();
    }

    private void flushAll() {
        try {
            for (CloudTrailService.TrailKey key : cloudTrailService.trailsWithPendingRecords()) {
                try {
                    RequestScopes.runAs(key.accountId(), key.region(), () -> flushTrailBatches(key));
                } catch (RuntimeException e) {
                    LOG.warnv(e, "CloudTrail log flush failed for trail {0} in {1}",
                            key.trailName(), key.region());
                }
            }
        } catch (RuntimeException outer) {
            LOG.errorv(outer, "CloudTrail log writer iteration failed");
        }
    }

    private void flushTrailBatches(CloudTrailService.TrailKey key) {
        FlushLock lock = flushLocks.compute(key, (ignored, existing) -> {
            FlushLock result = existing != null ? existing : new FlushLock();
            result.users++;
            return result;
        });
        lock.mutex.lock();
        try {
            int remaining = cloudTrailService.pendingRecordCount(key);
            while (remaining > 0) {
                int flushed = flushTrail(key);
                if (flushed == 0) {
                    return;
                }
                remaining -= flushed;
            }
        } finally {
            lock.mutex.unlock();
            flushLocks.computeIfPresent(key, (ignored, current) -> {
                if (current != lock) {
                    return current;
                }
                current.users--;
                return current.users == 0 ? null : current;
            });
        }
    }

    private static final class FlushLock {
        private final ReentrantLock mutex = new ReentrantLock();
        private int users;
    }

    private int flushTrail(CloudTrailService.TrailKey key) {
        Trail trail = cloudTrailService.getTrail(key.region(), key.trailName());
        if (trail == null) {
            // Trail was deleted while records were pending: drop them.
            cloudTrailService.discardPendingRecords(key);
            return 0;
        }

        List<ObjectNode> records = cloudTrailService.drainPendingRecords(key, MAX_RECORDS_PER_LOG_FILE);
        if (records.isEmpty()) {
            return 0;
        }

        byte[] payload;
        String objectKey;
        try {
            payload = serializeAndGzip(records);
            String accountId = regionResolver.getAccountId();
            // Use the event region for the S3 delivery path so multi-region trail
            // events from us-west-2 land under CloudTrail/us-west-2, not the trail's home region.
            objectKey = buildObjectKey(trail, accountId, key.eventRegion());
            s3Service.putObject(trail.s3BucketName(), objectKey, payload,
                    "application/x-gzip", Map.of());
            LOG.debugv("CloudTrail wrote {0} records to s3://{1}/{2}",
                    records.size(), trail.s3BucketName(), objectKey);
        } catch (RuntimeException e) {
            // Re-queue so records survive the failed flush and are retried next cycle.
            cloudTrailService.requeueRecords(key, records);
            try {
                cloudTrailService.recordDeliveryFailure(key, deliveryError(e));
            } catch (RuntimeException statusError) {
                LOG.warnv(statusError, "CloudTrail delivery failure status update failed for trail {0}", key.trailName());
            }
            LOG.warnv(e, "CloudTrail flush failed for trail {0} ({1} records re-queued)",
                    key.trailName(), records.size());
            throw e;
        }
        try {
            cloudTrailService.recordDeliverySuccess(key, System.currentTimeMillis());
        } catch (RuntimeException e) {
            LOG.warnv(e, "CloudTrail delivery success status update failed for trail {0}", key.trailName());
        }
        cloudTrailService.completeDelivery(key);

        // The write above already succeeded and durably delivered the records:
        // from here on, records must never be re-queued. Doing so on a failure
        // in this block would deliver the same batch to S3 again next flush.
        try {
            // This write goes straight to S3Service, bypassing the HTTP-facing
            // S3Controller that normally emits data events for API-driven puts.
            // Any trail whose selector matches its own destination bucket must
            // still see its own deliveries: that is the real circular-logging
            // behavior (issue #1192 / PR #1194) this emulator exists to prove,
            // unless the trail turns RecursiveLogging off.
            cloudTrailService.emitS3DataEvent(CloudTrailService.S3EventInput.builder()
                    .region(key.eventRegion())
                    .eventName("PutObject")
                    .bucketName(trail.s3BucketName())
                    .key(objectKey)
                    .accessKeyId(null)
                    .sourceIp(null)
                    .userAgent(ServicePrincipals.of("cloudtrail"))
                    .bytesIn(payload.length)
                    .bytesOut(0)
                    .errorCode(null)
                    .errorMessage(null)
                    .eventTimeMillis(System.currentTimeMillis())
                    .cloudTrailDelivery(true)
                    .build());
        } catch (RuntimeException e) {
            LOG.warnv(e, "CloudTrail self-delivery event emission failed for trail {0} "
                    + "(write already succeeded, records not re-queued)", key.trailName());
        }
        return records.size();
    }

    private String deliveryError(RuntimeException e) {
        String message = e.getMessage() == null ? "" : ": " + e.getMessage();
        if (e instanceof AwsException awsException) {
            return awsException.getErrorCode() + message;
        }
        return e.getClass().getSimpleName() + message;
    }

    private byte[] serializeAndGzip(List<ObjectNode> records) {
        ObjectNode envelope = mapper.createObjectNode();
        ArrayNode arr = envelope.putArray("Records");
        for (ObjectNode r : records) {
            arr.add(r);
        }
        try {
            return Gzip.compress(mapper.writeValueAsBytes(envelope));
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize CloudTrail records", e);
        }
    }

    /**
     * The end of the five-minute slot {@code time} falls in, which names the log files CloudTrail
     * delivers for it: several files can share a slot.
     */
    static LocalDateTime endOfSlot(LocalDateTime time) {
        LocalDateTime minute = time.truncatedTo(ChronoUnit.MINUTES);
        return minute.plusMinutes(LOG_FILE_SLOT_MINUTES - minute.getMinute() % LOG_FILE_SLOT_MINUTES);
    }

    private String buildObjectKey(Trail trail, String accountId, String region) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        String prefix = trail.s3KeyPrefix() == null || trail.s3KeyPrefix().isEmpty()
                ? "" : trail.s3KeyPrefix() + (trail.s3KeyPrefix().endsWith("/") ? "" : "/");
        String datePath = PATH_DATE.format(now);
        String fileTs = FILE_TS.format(endOfSlot(now));
        String rand = randomFilenameSuffix(16);
        return prefix
                + "AWSLogs/" + accountId
                + "/CloudTrail/" + region
                + "/" + datePath + "/"
                + accountId + "_CloudTrail_" + region + "_" + fileTs + "_" + rand + ".json.gz";
    }

    private String randomFilenameSuffix(int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(FILENAME_RAND_ALPHABET.charAt(rng.nextInt(FILENAME_RAND_ALPHABET.length())));
        }
        return sb.toString();
    }
}
