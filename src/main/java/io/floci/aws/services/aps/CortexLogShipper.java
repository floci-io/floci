package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PrometheusTimes;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.aps.model.LoggingConfiguration;
import io.floci.aws.services.aps.model.QueryLoggingConfiguration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.Closeable;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;

/**
 * Sends the lines of the managed Cortex's log that are a workspace's events to the log group its configuration names,
 * in the shapes AMP's user guide shows: with a logging configuration, the ruler's failed rule evaluations and the
 * Alertmanager dispatcher's warnings and errors; with a query logging configuration, the queries, from the API and from
 * rules, that processed more samples than its {@code qspThreshold}. A configuration sends only while it is ACTIVE.
 * Every other line, and every line of a workspace without such a configuration, is dropped.
 *
 * <p>Cortex logs in JSON ({@link CortexSidecarManager#command()}), naming the tenant,
 * {@code <accountId>_<workspaceId>}, as {@code user} or {@code org_id}. AWS does not document the log streams AMP
 * writes to, so the streams are Floci's own: the workspace ID for its events, and the workspace ID followed by
 * {@value #QUERY_STREAM_SUFFIX} for its queries.
 */
@ApplicationScoped
public class CortexLogShipper {

    static final String QUERY_STREAM_SUFFIX = "/queries";

    private static final Logger LOG = Logger.getLogger(CortexLogShipper.class);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String ACTIVE = "ACTIVE";
    private static final String RANGE_QUERY_PATH = "/api/v1/query_range";
    private static final String INSTANT_QUERY_PATH = "/api/v1/query";

    private final ContainerLogStreamer streamer;
    private final ContainerLogSink sink;
    private final ApsLoggingStore store;

    @Inject
    public CortexLogShipper(ContainerLogStreamer streamer, ContainerLogSink sink, ApsLoggingStore store) {
        this.streamer = streamer;
        this.sink = sink;
        this.store = store;
    }

    /**
     * Reads the log of the Cortex container {@code containerId} from its first line until the handle is closed, read
     * on a timer as a long-lived service container's is, so a connection Docker drops loses no line. Hand the handle
     * to the container's strict teardown, which reads the last lines before its removal.
     */
    Closeable follow(String containerId) {
        return streamer.observePolled(containerId, this::ship);
    }

    /** Sends {@code line} on when it is a workspace's event; a line that fails to go is logged and dropped. */
    void ship(String line) {
        JsonNode entry;
        try {
            entry = JSON.readTree(line);
        } catch (JacksonException expected) {
            // Not a JSON line, such as the Go runtime's first lines before Cortex's logger starts: no event.
            return;
        }
        if (!entry.isObject()) {
            return;
        }
        try {
            String message = text(entry, "msg");
            String component = text(entry, "component");
            if ("Evaluating rule failed".equals(message)) {
                ruleEvaluationFailed(entry);
            } else if ("dispatcher".equals(component)) {
                dispatcherLine(entry, message);
            } else if ("query stats".equals(message) && "ruler".equals(component)) {
                ruleQuery(entry);
            } else if ("query stats".equals(message) && "query-frontend".equals(component)) {
                apiQuery(entry);
            }
        } catch (RuntimeException e) {
            // A line of the shapes above that fails is a bug of this class; it is logged, and the lines after it, which
            // the read that gave it holds, still go.
            LOG.warnv(e, "Dropped a Cortex log line that could not be sent as an AMP event: {0}", line);
        }
    }

    // "Evaluating rule failed, name=<rule>, group=<group>, namespace=<namespace>, err=<error>" at level ERROR, as the
    // user guide's "Troubleshooting Ruler" shows it; Cortex logs it as a warning.
    private void ruleEvaluationFailed(JsonNode entry) {
        Optional<Tenant> tenant = Tenant.of(text(entry, "user"));
        if (tenant.isEmpty()) {
            return;
        }
        String name = text(entry, "name");
        String group = text(entry, "group");
        String namespace = namespace(text(entry, "file"));
        ObjectNode message = JSON.createObjectNode();
        message.put("log", "Evaluating rule failed, name=" + name + ", group=" + group + ", namespace=" + namespace
                + ", err=" + text(entry, "err"));
        message.put("level", "ERROR");
        message.put("name", name);
        message.put("group", group);
        message.put("namespace", namespace);
        sendEvent(tenant.get(), entry, message, "ruler");
    }

    // The dispatcher's warnings and errors, such as "Notify for alerts failed", with the error after the message, as
    // the user guide's "Troubleshoot alert manager" shows them.
    private void dispatcherLine(JsonNode entry, String text) {
        String level = text(entry, "level");
        if (!"warn".equals(level) && !"error".equals(level)) {
            return;
        }
        Optional<Tenant> tenant = Tenant.of(text(entry, "user"));
        if (tenant.isEmpty()) {
            return;
        }
        String error = text(entry, "err");
        ObjectNode message = JSON.createObjectNode();
        message.put("log", error == null ? text : text + ", " + error);
        message.put("level", "warn".equals(level) ? "WARN" : "ERROR");
        sendEvent(tenant.get(), entry, message, "alertmanager");
    }

    private void sendEvent(Tenant tenant, JsonNode entry, ObjectNode message, String component) {
        Optional<LoggingConfiguration> configuration = store.loggingOf(tenant.accountId(), tenant.workspaceId());
        if (configuration.isEmpty() || !ACTIVE.equals(configuration.get().getStatus())) {
            return;
        }
        send(configuration.get().getLogGroupArn(), tenant.workspaceId(), event(tenant, entry, message, component));
    }

    // A rule's query, with the samples the ruler fetched: Cortex's ruler logs no other count of them.
    private void ruleQuery(JsonNode entry) {
        Optional<Tenant> tenant = Tenant.of(text(entry, "org_id"));
        if (tenant.isEmpty()) {
            return;
        }
        ObjectNode message = JSON.createObjectNode();
        message.put("query", text(entry, "query"));
        message.put("name", text(entry, "rule"));
        message.put("kind", text(entry, "rule_kind"));
        message.put("group", text(entry, "rule_group"));
        message.put("namespace", namespace(text(entry, "namespace")));
        long samples = entry.path("fetched_samples_count").asLong();
        message.put("samples", Long.toString(samples));
        sendQuery(tenant.get(), entry, message, samples, "ruler");
    }

    // An API query, with the samples the query frontend counts as scanned, Prometheus's totalQueryableSamples. A range
    // query's times are in milliseconds, as the user guide shows them; an instant query has none of them.
    private void apiQuery(JsonNode entry) {
        String path = text(entry, "path");
        boolean range = path != null && path.endsWith(RANGE_QUERY_PATH);
        if (!range && (path == null || !path.endsWith(INSTANT_QUERY_PATH))) {
            return;
        }
        Optional<Tenant> tenant = Tenant.of(text(entry, "org_id"));
        if (tenant.isEmpty()) {
            return;
        }
        ObjectNode message = JSON.createObjectNode();
        message.put("query", text(entry, "param_query"));
        message.put("queryType", range ? "range" : "instant");
        if (range) {
            putMillis(message, "start", text(entry, "param_start"), PrometheusTimes::timeMillis);
            putMillis(message, "end", text(entry, "param_end"), PrometheusTimes::timeMillis);
            putMillis(message, "step", text(entry, "param_step"), PrometheusTimes::stepMillis);
        }
        long samples = entry.path("samples_scanned").asLong();
        message.put("samples", Long.toString(samples));
        putIfGiven(message, "userAgent", text(entry, "user_agent"));
        putIfGiven(message, "dashboardUid", text(entry, CortexSidecarClient.DASHBOARD_UID_HEADER));
        putIfGiven(message, "panelId", text(entry, CortexSidecarClient.PANEL_ID_HEADER));
        sendQuery(tenant.get(), entry, message, samples, "query-frontend");
    }

    private void sendQuery(Tenant tenant, JsonNode entry, ObjectNode message, long samples, String component) {
        Optional<QueryLoggingConfiguration> configuration =
                store.queryLoggingOf(tenant.accountId(), tenant.workspaceId());
        if (configuration.isEmpty() || !ACTIVE.equals(configuration.get().getStatus())
                || samples <= configuration.get().getQspThreshold()) {
            return;
        }
        send(configuration.get().getLogGroupArn(), tenant.workspaceId() + QUERY_STREAM_SUFFIX,
                event(tenant, entry, message, component));
    }

    private static ContainerLogSink.Event event(Tenant tenant, JsonNode entry, ObjectNode message, String component) {
        ObjectNode event = JSON.createObjectNode();
        event.put("workspaceId", tenant.workspaceId());
        event.set("message", message);
        event.put("component", component);
        return new ContainerLogSink.Event(timestamp(entry), JSON.writeValueAsString(event));
    }

    /**
     * Puts {@code event} in {@code logStream} of the log group {@code logGroupArn} names, creating the stream the first
     * time. A log group deleted since the configuration was made takes nothing: the event is dropped.
     */
    private void send(String logGroupArn, String logStream, ContainerLogSink.Event event) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(logGroupArn);
        String logGroup = ApsService.logGroupName(arn);
        try {
            sink.putEvents(arn.accountId(), logGroup, logStream, List.of(event), arn.region());
        } catch (AwsException expected) {
            // The stream is created the first time an event goes to it, or again after someone deleted it.
            sink.ensureStream(arn.accountId(), logGroup, logStream, arn.region());
            try {
                sink.putEvents(arn.accountId(), logGroup, logStream, List.of(event), arn.region());
            } catch (AwsException e) {
                LOG.debugv("Dropped an AMP event for log group {0}: {1}", logGroupArn, e.getMessage());
            }
        }
    }

    /** When Cortex logged the line, or now for a line without its time. */
    private static long timestamp(JsonNode entry) {
        String ts = text(entry, "ts");
        if (ts != null) {
            try {
                return Instant.parse(ts).toEpochMilli();
            } catch (DateTimeParseException expected) {
                // Not Cortex's RFC 3339 time: the event takes the time it is sent at instead.
            }
        }
        return System.currentTimeMillis();
    }

    /**
     * The namespace of a rule file Cortex names, {@code /data/ruler/<tenant>/<namespace>}: Cortex path-escapes the
     * name, a {@code /} in it included, and keeps a {@code +} as it is.
     */
    private static String namespace(String file) {
        if (file == null) {
            return null;
        }
        String escaped = file.substring(file.lastIndexOf('/') + 1);
        try {
            return URLDecoder.decode(escaped.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException expected) {
            // Not an escape Cortex wrote: the name is given as Cortex logged it.
            return escaped;
        }
    }

    /** Puts {@code given} in milliseconds, as {@code toMillis} reads it, or as given when it cannot. */
    private static void putMillis(ObjectNode message, String name, String given,
                                  Function<String, OptionalLong> toMillis) {
        if (given != null) {
            OptionalLong millis = toMillis.apply(given);
            message.put(name, millis.isPresent() ? Long.toString(millis.getAsLong()) : given);
        }
    }

    private static void putIfGiven(ObjectNode message, String name, String value) {
        if (value != null && !value.isEmpty()) {
            message.put(name, value);
        }
    }

    private static String text(JsonNode entry, String field) {
        JsonNode value = entry.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }

    /** A Cortex tenant, {@code <accountId>_<workspaceId>}: an account ID has no underscore. */
    private record Tenant(String accountId, String workspaceId) {

        static Optional<Tenant> of(String tenant) {
            int separator = tenant == null ? -1 : tenant.indexOf('_');
            if (separator <= 0 || separator == tenant.length() - 1) {
                return Optional.empty();
            }
            return Optional.of(new Tenant(tenant.substring(0, separator), tenant.substring(separator + 1)));
        }
    }
}
