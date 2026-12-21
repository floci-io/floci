package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils.Arn;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.LogDeliveryBuffer;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.s3.S3ResourceArns;
import io.floci.aws.services.s3.S3Service;
import io.floci.core.lifecycle.Resettable;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.zip.GZIPOutputStream;

/**
 * The access logs of the Application Load Balancers whose {@code access_logs.s3.*} attributes enable them, kept until
 * they are delivered to each one's bucket, every {@code floci.services.elbv2.access-logs-flush-interval-seconds} and
 * when Floci shuts down. Each delivery writes a load balancer's entries as gzip-compressed objects, one per load
 * balancer node and 5-minute interval, under the key the Application Load Balancers guide's "Access log files"
 * describes; Elastic Load Balancing may deliver several files for one interval, and so does Floci when an interval's
 * entries span deliveries. Delivery is best-effort, as Elastic Load Balancing's is: entries a bucket does not take are
 * dropped, and so are those beyond {@value #MAX_PENDING_RECORDS} waiting for one load balancer's next delivery.
 *
 * <p>Enabling access logs checks the bucket the way Elastic Load Balancing does, by writing the
 * {@value #TEST_FILE} object the guide's "Step 4: Verify bucket permissions" describes.
 */
@ApplicationScoped
public class ElbV2AccessLogs implements Resettable, ShutdownHook {

    static final String ENABLED_ATTRIBUTE = "access_logs.s3.enabled";
    static final String BUCKET_ATTRIBUTE = "access_logs.s3.bucket";
    static final String PREFIX_ATTRIBUTE = "access_logs.s3.prefix";
    static final Set<String> ATTRIBUTES = Set.of(ENABLED_ATTRIBUTE, BUCKET_ATTRIBUTE, PREFIX_ATTRIBUTE);
    static final String TEST_FILE = "ELBAccessLogTestFile";
    static final int MAX_PENDING_RECORDS = 100_000;

    private static final Logger LOG = Logger.getLogger(ElbV2AccessLogs.class);
    private static final long INTERVAL_SECONDS = 300;
    private static final String LOGS_FOLDER = "AWSLogs";
    private static final Set<String> KMS_ENCRYPTION = Set.of("aws:kms", "aws:kms:dsse");
    private static final String NAME_CHARACTERS = "0123456789abcdefghijklmnopqrstuvwxyz";
    private static final DateTimeFormatter DATE_FOLDER =
            DateTimeFormatter.ofPattern("yyyy/MM/dd").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter END_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmm'Z'").withZone(ZoneOffset.UTC);

    /** Where a load balancer's access logs go: its account, Region and ARN, and the bucket and prefix it names. */
    record Log(String accountId, String region, String loadBalancerArn, String bucket, String prefix) {
    }

    // One log file: the end of its 5-minute interval and the node that handled its requests.
    private record File(Instant endTime, String nodeAddress) {
    }

    private final S3Service s3Service;
    private final ServiceCallAuthorizer authorizer;
    private final LogDeliveryBuffer<Log, ElbV2AccessLogRecord> buffer;

    @Inject
    public ElbV2AccessLogs(S3Service s3Service, ServiceCallAuthorizer authorizer, EmulatorConfig config) {
        this(s3Service, authorizer, config, Clock.systemUTC(), MAX_PENDING_RECORDS);
    }

    ElbV2AccessLogs(S3Service s3Service, ServiceCallAuthorizer authorizer, EmulatorConfig config, Clock clock,
                    int maxPendingRecords) {
        this.s3Service = s3Service;
        this.authorizer = authorizer;
        EmulatorConfig.ElbV2ServiceConfig elbv2 = config.services().elbv2();
        this.buffer = new LogDeliveryBuffer<>("elbv2-access-logs", elbv2.enabled() && elbv2.accessLogsEnabled(),
                elbv2.accessLogsFlushIntervalSeconds(), clock, maxPendingRecords,
                log -> "access log entries of load balancer " + log.loadBalancerArn(),
                (log, records, now) -> RequestScopes.runAs(log.accountId(), log.region(), () -> write(log, records)));
    }

    void onStart(@Observes StartupEvent ignored) {
        buffer.start();
    }

    /** The log a load balancer's {@code attributes} send its entries to, or empty when they do not enable one. */
    static Optional<Log> logOf(String accountId, String region, String loadBalancerArn,
                               Map<String, String> attributes) {
        if (!"true".equals(attributes.get(ENABLED_ATTRIBUTE))) {
            return Optional.empty();
        }
        String bucket = attributes.get(BUCKET_ATTRIBUTE);
        if (bucket == null || bucket.isEmpty()) {
            return Optional.empty();
        }
        String prefix = attributes.get(PREFIX_ATTRIBUTE);
        return Optional.of(new Log(accountId, region, loadBalancerArn, bucket, prefix == null ? "" : prefix));
    }

    /**
     * Refuses {@code attributes} that turn access logs on without a bucket, or with a prefix starting with the
     * {@code AWSLogs} folder Elastic Load Balancing adds itself, as ModifyLoadBalancerAttributes words it.
     *
     * @throws AwsException {@code ValidationError}
     */
    static void requireValid(Map<String, String> attributes) {
        if (!"true".equals(attributes.get(ENABLED_ATTRIBUTE))) {
            return;
        }
        String bucket = attributes.get(BUCKET_ATTRIBUTE);
        if (bucket == null || bucket.isEmpty()) {
            throw new AwsException("ValidationError",
                    "The key '" + BUCKET_ATTRIBUTE + "' must set in order to enable access logs", 400);
        }
        String prefix = attributes.get(PREFIX_ATTRIBUTE);
        if (prefix != null && prefix.startsWith(LOGS_FOLDER)) {
            throw new AwsException("ValidationError",
                    "The value of '" + PREFIX_ATTRIBUTE + "' cannot start with '" + LOGS_FOLDER + "'", 400);
        }
    }

    /** Keeps {@code record} for the next delivery of {@code log}. */
    void record(Log log, ElbV2AccessLogRecord record) {
        buffer.record(log, record);
    }

    /** Delivers every entry kept so far, unless a reset is under way. */
    void deliver() {
        buffer.deliver();
    }

    /**
     * Checks that Elastic Load Balancing can deliver {@code log}'s files, as enabling access logs does: it writes the
     * test file, which the bucket takes only when its policy lets Elastic Load Balancing write under the log's folder
     * and its default encryption is not SSE-KMS, the one the guide's bucket requirements rule out.
     *
     * @throws AwsException {@code InvalidConfigurationRequest} when the test file cannot be written
     */
    void requireDeliverable(Log log) {
        String key = accountFolder(log) + TEST_FILE;
        boolean written = permitted(log, key)
                && s3Service.defaultEncryptionAlgorithm(log.bucket()).filter(KMS_ENCRYPTION::contains).isEmpty()
                && writeTestFile(log, key);
        if (!written) {
            throw new AwsException("InvalidConfigurationRequest",
                    "Access Denied for bucket: " + log.bucket() + ". Please check S3bucket permission", 400);
        }
    }

    @Override
    public String shutdownHookName() {
        return "Application Load Balancer access logs";
    }

    // Before storage is flushed, so the log objects of the last entries are persisted with everything else.
    @Override
    public int shutdownOrder() {
        return ShutdownOrder.STREAM_CONSUMERS + 50;
    }

    @Override
    public void onShutdown() {
        buffer.deliverAndStop();
    }

    @Override
    public void beforeReset() {
        buffer.pause();
    }

    // Entries made before a reset would otherwise reach a bucket of the same name created after it.
    @Override
    public void clear() {
        buffer.clear();
    }

    @Override
    public void afterReset() {
        buffer.resume();
    }

    private boolean writeTestFile(Log log, String key) {
        // Not an access log file and holding no entries, as the guide says of it; only its presence matters.
        String body = "Access logs enabled for " + loadBalancerId(log.loadBalancerArn()) + "\n";
        try {
            s3Service.putObject(log.bucket(), key, body.getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
            return true;
        } catch (RuntimeException e) {
            LOG.debugv(e, "Load balancer {0} could not write {1} to bucket {2}",
                    log.loadBalancerArn(), key, log.bucket());
            return false;
        }
    }

    private void write(Log log, List<ElbV2AccessLogRecord> records) {
        // A file for each node every 5 minutes, named after the end of the interval its entries were made in.
        Map<File, List<ElbV2AccessLogRecord>> files = new LinkedHashMap<>();
        records.forEach(record -> files.computeIfAbsent(new File(intervalEnd(record.time()), record.ipAddress()),
                ignored -> new ArrayList<>()).add(record));
        files.forEach((file, fileRecords) -> {
            String key = key(log, file.endTime(), file.nodeAddress());
            if (!permitted(log, key)) {
                LOG.debugv("Dropped {0} access log entries of load balancer {1}: bucket {2} does not let Elastic Load"
                        + " Balancing write {3}", fileRecords.size(), log.loadBalancerArn(), log.bucket(), key);
                return;
            }
            try {
                // The load balancer sets no content type for the file, so it has S3's default.
                s3Service.putObject(log.bucket(), key, gzippedLines(fileRecords), "binary/octet-stream", Map.of());
            } catch (RuntimeException e) {
                LOG.warnv(e, "Dropped {0} access log entries of load balancer {1}: bucket {2} took none",
                        fileRecords.size(), log.loadBalancerArn(), log.bucket());
            }
        });
    }

    // Compressed line by line, so a file of many entries is never held uncompressed as well.
    private static byte[] gzippedLines(List<ElbV2AccessLogRecord> records) {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (Writer out = new OutputStreamWriter(new GZIPOutputStream(compressed), StandardCharsets.UTF_8)) {
            for (ElbV2AccessLogRecord record : records) {
                out.write(record.line());
                out.write('\n');
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return compressed.toByteArray();
    }

    // With IAM enforcement on, the bucket policy has to let the log delivery service, or in a Region that has one the
    // legacy Elastic Load Balancing account, do what the generated table says the guide's policy grants
    // (IamAuthorizedActions#loadBalancerLogDelivery); with it off every call is allowed.
    private boolean permitted(Log log, String key) {
        IamAuthorizedActions.LoadBalancerLogDelivery delivery = IamAuthorizedActions.loadBalancerLogDelivery();
        String objectArn = S3ResourceArns.object(s3Service.bucketPartition(log.bucket()), log.bucket(), key);
        if (authorizer.authorize(delivery.service(), delivery.action(), objectArn, log.loadBalancerArn(),
                log.accountId()) == Decision.ALLOW) {
            return true;
        }
        Optional<String> legacyAccount = delivery.legacyAccount(log.region());
        if (legacyAccount.isEmpty()) {
            return false;
        }
        String principal = Arn.global(AwsRegions.partitionFor(log.region()), "iam", legacyAccount.get(), "root")
                .toString();
        return authorizer.authorizeAccount(principal, delivery.action(), objectArn, log.loadBalancerArn(),
                log.accountId()) == Decision.ALLOW;
    }

    /** The key of the file of {@code log}'s entries made in the interval ending at {@code endTime} on a node. */
    static String key(Log log, Instant endTime, String nodeAddress) {
        StringBuilder random = new StringBuilder();
        ThreadLocalRandom.current().ints(8, 0, NAME_CHARACTERS.length())
                .forEach(index -> random.append(NAME_CHARACTERS.charAt(index)));
        String service = log.accountId() + "_elasticloadbalancing_" + log.region();
        // The date folder is the end time's, as the file name's; AWS delivers both from the same instant.
        return accountFolder(log) + "elasticloadbalancing/" + log.region() + "/" + DATE_FOLDER.format(endTime) + "/"
                + service + "_" + loadBalancerId(log.loadBalancerArn()).replace('/', '.') + "_"
                + END_TIME.format(endTime) + "_" + nodeAddress + "_" + random + ".log.gz";
    }

    /** The end of the 5-minute interval {@code time} falls in: 23:40 for any time from 23:35 up to 23:40. */
    static Instant intervalEnd(Instant time) {
        return Instant.ofEpochSecond(Math.floorDiv(time.getEpochSecond(), INTERVAL_SECONDS) * INTERVAL_SECONDS
                + INTERVAL_SECONDS);
    }

    /** A load balancer's resource ID, such as {@code app/my-lb/50dc6c495c0c9188}, from its ARN. */
    static String loadBalancerId(String loadBalancerArn) {
        int start = loadBalancerArn.indexOf(":loadbalancer/");
        return start < 0 ? loadBalancerArn : loadBalancerArn.substring(start + ":loadbalancer/".length());
    }

    private static String accountFolder(Log log) {
        return (log.prefix().isEmpty() ? "" : log.prefix() + "/") + LOGS_FOLDER + "/" + log.accountId() + "/";
    }
}
