package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Gzip;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.LogDeliveryBuffer;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntSupplier;
import java.util.stream.Collectors;

/**
 * Writes a sample of the visits to a site to the access logs of its environment, with the fields of the Amplify User
 * Guide, "Access log fields". Those that only a CDN has a value for are left out. A line goes to the log group at once
 * and to the S3 bucket with the next delivery, in a gzip file for each hour of visits. What a bucket does not take is
 * dropped.
 */
@ApplicationScoped
public class Gen3AccessLogs implements Resettable, AccountPurgeable, ShutdownHook {

    private static final Logger LOG = Logger.getLogger(Gen3AccessLogs.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int DELIVERY_SECONDS = 60;
    private static final String DELIVERY = "delivery.logs";
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("yyyy/MM/dd/HH")
            .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DELIVERED = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    private final AmplifyGen3Service gen3;
    private final CloudWatchLogsService logs;
    private final S3Service s3Service;
    private final ServiceCallAuthorizer authorizer;
    private final IntSupplier percent;
    private final LogDeliveryBuffer<BucketLog, BucketLine> buffer;

    @Inject
    public Gen3AccessLogs(AmplifyGen3Service gen3, CloudWatchLogsService logs, S3Service s3Service,
                          ServiceCallAuthorizer authorizer, EmulatorConfig config, Clock clock) {
        this(gen3, logs, s3Service, authorizer, () -> ThreadLocalRandom.current().nextInt(100), clock,
                config.services().amplifygen3().enabled());
    }

    /** @param percent draws a number from 0 to 99, which decides whether a visit is in the sample */
    Gen3AccessLogs(AmplifyGen3Service gen3, CloudWatchLogsService logs, S3Service s3Service,
                   ServiceCallAuthorizer authorizer, IntSupplier percent, Clock clock, boolean enabled) {
        this.gen3 = gen3;
        this.logs = logs;
        this.s3Service = s3Service;
        this.authorizer = authorizer;
        this.percent = percent;
        this.buffer = new LogDeliveryBuffer<>("amplifygen3-access-logs", enabled, DELIVERY_SECONDS, clock,
                LogDeliveryBuffer.MAX_PENDING_RECORDS, log -> "access log lines of the Amplify Gen 3 environment "
                        + log.appName() + "/" + log.environmentName(),
                (log, lines, now) -> RequestScopes.runAs(log.accountId(), log.region(), () -> write(log, lines, now)));
    }

    /** The access log of an environment in a bucket. */
    private record BucketLog(String accountId, String region, String appName, String environmentName, String bucket) {
    }

    private record BucketLine(Instant at, String text) {
    }

    /** A request to a site and how it was answered. What the visitor did not send is null. */
    record Visited(Instant at, String requestId, String clientIp, String userAgent, String method, String path,
                   String query, String host, String protocol, String referer, long requestBytes, int status,
                   long responseBytes, String contentType, long millis) {
    }

    void onStart(@Observes StartupEvent ignored) {
        buffer.start();
    }

    /** Called as the site's account. A visit that cannot be logged is served all the same. */
    void add(String appName, String environmentName, String region, Visited visit) {
        try {
            Gen3Environment environment = gen3.requireEnvironment(appName, environmentName, region);
            JsonNode config = environment.settings().path("Web").path("AccessLogConfig");
            int drawn = percent.getAsInt();
            if (samples(config.path("S3Config"), drawn) && config.path("S3Config").hasNonNull("BucketArn")) {
                String bucket = AwsArnUtils.parse(config.path("S3Config").get("BucketArn").stringValue()).resource();
                String accountId = AwsArnUtils.parse(environment.arn()).accountId();
                buffer.record(new BucketLog(accountId, region, appName, environmentName, bucket),
                        new BucketLine(visit.at(), text(environment, "/S3", visit)));
            }
            if (samples(config.path("CloudWatchLogsConfig"), drawn)) {
                String group = AmplifyGen3Service.logGroup(appName, environmentName);
                String stream = LocalDate.ofInstant(visit.at(), ZoneOffset.UTC).toString();
                createStream(group, stream, region);
                logs.putLogEvents(group, stream, List.of(Map.of("timestamp", visit.at().toEpochMilli(),
                        "message", text(environment, "/CWL", visit))), region);
            }
        } catch (AwsException e) {
            LOG.warnv(e, "Could not write the access log of the Amplify Gen 3 environment {0}/{1}", appName,
                    environmentName);
        }
    }

    private static boolean samples(JsonNode destination, int drawn) {
        return Gen3Settings.delivers(destination) && drawn < destination.path("SamplingRate").intValue(0);
    }

    private static String text(Gen3Environment environment, String destination, Visited visit) {
        return MAPPER.writeValueAsString(line(environment.arn() + destination, visit));
    }

    /** Delivers what waits for a bucket now. */
    void deliver() {
        buffer.deliver();
    }

    private void write(BucketLog log, List<BucketLine> lines, Instant now) {
        lines.stream().collect(Collectors.groupingBy(line -> HOUR.format(line.at()))).forEach((hour, visits) -> {
            // The folders are those of the logs CloudWatch Logs delivers. AWS does not document the file's name.
            String key = "AWSLogs/" + log.accountId() + "/" + AmplifyGen3Service.SERVICE + "/" + log.region() + "/"
                    + hour + "/" + log.appName() + "_" + log.environmentName() + "_" + DELIVERED.format(now) + "_"
                    + UUID.randomUUID().toString().substring(0, 8) + ".log.gz";
            if (!permitted(log, key)) {
                LOG.warnv("Dropped {0} access log lines of the Amplify Gen 3 environment {1}/{2}: the policy of the "
                        + "bucket {3} does not let CloudWatch Logs deliver them", visits.size(), log.appName(),
                        log.environmentName(), log.bucket());
                return;
            }
            String text = visits.stream().map(line -> line.text() + "\n").collect(Collectors.joining());
            try {
                s3Service.putObject(log.bucket(), key, Gzip.compress(text.getBytes(StandardCharsets.UTF_8)),
                        "application/x-gzip", Map.of());
            } catch (RuntimeException e) {
                LOG.warnv(e, "Dropped {0} access log lines of the Amplify Gen 3 environment {1}/{2}: the bucket {3} "
                        + "took none", visits.size(), log.appName(), log.environmentName(), log.bucket());
            }
        });
    }

    /**
     * Whether the policy of the bucket lets CloudWatch Logs, which delivers the logs, write the object, as its user
     * guide has the policy ("Logs sent to Amazon S3"). AWS does not document how the delivery source is named.
     */
    private boolean permitted(BucketLog log, String key) {
        String object = S3ResourceArns.object(s3Service.bucketPartition(log.bucket()), log.bucket(), key);
        String source = AwsArnUtils.Arn.of("logs", log.region(), log.accountId(),
                "delivery-source:" + log.appName() + "-" + log.environmentName()).toString();
        List<String> writes = IamAuthorizedActions.grantedTo(DELIVERY, "s3").stream()
                .filter(S3ResourceArns::isOnObject).toList();
        return !writes.isEmpty() && writes.stream().allMatch(action -> authorizer.authorize(DELIVERY, action, object,
                source, log.accountId(), IamConditionContextResolver.withCarriedMember(Map.of(), action,
                        "^x-amz-acl", "bucket-owner-full-control")) == Decision.ALLOW);
    }

    @Override
    public String shutdownHookName() {
        return "Amplify Gen 3 access logs";
    }

    // Before storage is flushed, so that the last lines are persisted with everything else.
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

    @Override
    public void clear() {
        buffer.clear();
    }

    @Override
    public void purgeAccount(String accountId) {
        buffer.clear(log -> log.accountId().equals(accountId));
    }

    @Override
    public void afterReset() {
        buffer.resume();
    }

    private void createStream(String group, String stream, String region) {
        try {
            logs.createLogStream(group, stream, region);
        } catch (AwsException e) {
            if (!"ResourceAlreadyExistsException".equals(e.getErrorCode())) {
                throw e;
            }
        }
    }

    private static ObjectNode line(String resourceArn, Visited visit) {
        ObjectNode line = MAPPER.createObjectNode().put("resource_arn", resourceArn)
                .put("event_timestamp", visit.at().toEpochMilli()).put("surface", "web")
                .put("request_id", visit.requestId());
        putIfSent(line, "client_ip", visit.clientIp());
        putIfSent(line, "user_agent", visit.userAgent());
        line.put("method", visit.method()).put("path", visit.path());
        putIfSent(line, "query_string", visit.query());
        line.put("host", visit.host()).put("protocol", visit.protocol());
        putIfSent(line, "referer", visit.referer());
        line.put("request_bytes", visit.requestBytes()).put("status_code", visit.status())
                .put("response_bytes", visit.responseBytes());
        putIfSent(line, "content_type", visit.contentType());
        return line.put("time_taken_ms", visit.millis());
    }

    private static void putIfSent(ObjectNode line, String field, String value) {
        if (value != null) {
            line.put(field, value);
        }
    }
}
