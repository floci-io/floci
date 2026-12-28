package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntSupplier;

/**
 * Writes a sample of the visits to a site to the access log group of its environment, with the fields of the Amplify
 * User Guide, "Access log fields". Those that only a CDN has a value for are left out.
 */
@ApplicationScoped
public class Gen3AccessLogs {

    private static final Logger LOG = Logger.getLogger(Gen3AccessLogs.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AmplifyGen3Service gen3;
    private final CloudWatchLogsService logs;
    private final IntSupplier percent;

    @Inject
    public Gen3AccessLogs(AmplifyGen3Service gen3, CloudWatchLogsService logs) {
        this(gen3, logs, () -> ThreadLocalRandom.current().nextInt(100));
    }

    /** @param percent draws a number from 0 to 99, which decides whether a visit is in the sample */
    Gen3AccessLogs(AmplifyGen3Service gen3, CloudWatchLogsService logs, IntSupplier percent) {
        this.gen3 = gen3;
        this.logs = logs;
        this.percent = percent;
    }

    /** A request to a site and how it was answered. What the visitor did not send is null. */
    record Visited(Instant at, String requestId, String clientIp, String userAgent, String method, String path,
                   String query, String host, String protocol, String referer, long requestBytes, int status,
                   long responseBytes, String contentType, long millis) {
    }

    /** Called as the site's account. A visit that cannot be logged is served all the same. */
    void add(String appName, String environmentName, String region, Visited visit) {
        try {
            Gen3Environment environment = gen3.requireEnvironment(appName, environmentName, region);
            JsonNode config = environment.settings().path("Web").path("AccessLogConfig").path("CloudWatchLogsConfig");
            if (!Gen3Settings.deliversToCloudWatch(environment.settings())
                    || percent.getAsInt() >= config.path("SamplingRate").intValue(0)) {
                return;
            }
            String group = AmplifyGen3Service.logGroup(appName, environmentName);
            String stream = LocalDate.ofInstant(visit.at(), ZoneOffset.UTC).toString();
            createStream(group, stream, region);
            logs.putLogEvents(group, stream, List.of(Map.of("timestamp", visit.at().toEpochMilli(),
                    "message", MAPPER.writeValueAsString(line(environment.arn() + "/CWL", visit)))), region);
        } catch (AwsException e) {
            LOG.warnv(e, "Could not write the access log of the Amplify Gen 3 environment {0}/{1}", appName,
                    environmentName);
        }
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
