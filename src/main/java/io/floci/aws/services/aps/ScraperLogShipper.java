package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.aps.model.ScraperLoggingConfiguration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.Closeable;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Sends a scraper's collector events to the log group of its logging configuration, as AMP's vended logs: the
 * collector's warnings and errors, and its failed scrapes, which the Prometheus agent logs at debug level, each in the
 * structure the user guide's "Monitor collectors with vended logs" gives,
 * {@code component}, {@code timestamp}, {@code message} and {@code scrapeConfigId}. The message keeps the fields the
 * Prometheus agent logged, its {@code msg} as {@code message} and its {@code err} as {@code error}, as the page's
 * "Connection refused" example shows them. The agent's discovery lines are SERVICE_DISCOVERY, its remote write lines
 * EXPORTER and its scrape lines COLLECTOR; only the components the configuration names are sent. AWS does not
 * document the log stream, so it is Floci's own: the scraper ID.
 */
@ApplicationScoped
public class ScraperLogShipper {

    private static final Logger LOG = Logger.getLogger(ScraperLogShipper.class);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final Set<String> LEVELS = Set.of("WARN", "ERROR");
    /** The one debug line sent: a failed scrape, the page's "Connection refused" example. */
    private static final String SCRAPE_FAILED = "Scrape failed";
    /** The agent's own fields, which the event carries as its component and timestamp, or not at all. */
    private static final Set<String> AGENT_FIELDS = Set.of("time", "level", "source", "component", "logger");
    private static final Map<String, String> RENAMED = Map.of("msg", "message", "err", "error");

    private final ContainerLogStreamer streamer;
    private final ContainerLogSink sink;
    private final ApsScraperStore store;

    @Inject
    public ScraperLogShipper(ContainerLogStreamer streamer, ContainerLogSink sink, ApsScraperStore store) {
        this.streamer = streamer;
        this.sink = sink;
        this.store = store;
    }

    /**
     * Reads the collector's log from its first line, hands each line to {@code watcher}, and sends the scraper's
     * events. Close the handle, or give it to the container's removal, to stop.
     */
    Closeable follow(String accountId, String region, String scraperId, String containerId,
                     Consumer<String> watcher) {
        return streamer.observePolled(containerId, line -> {
            watcher.accept(line);
            ship(accountId, region, scraperId, line);
        });
    }

    /** Sends {@code line} on when it is an event of a component the scraper logs; one that fails to go is dropped. */
    void ship(String accountId, String region, String scraperId, String line) {
        JsonNode entry;
        try {
            entry = JSON.readTree(line);
        } catch (JacksonException expected) {
            // Not a JSON line, such as the Go runtime's before the agent's logger starts: no event.
            return;
        }
        if (!entry.isObject() || !isEvent(entry)) {
            return;
        }
        String component = component(text(entry, "component"));
        if (component == null) {
            return;
        }
        Optional<ScraperLoggingConfiguration> configuration = store.loggingIn(accountId, region, scraperId)
                .filter(found -> ApsScraperService.ACTIVE.equals(found.getStatus()))
                .filter(found -> logs(found, component));
        if (configuration.isEmpty()) {
            return;
        }
        try {
            ApsLogDelivery.send(sink, configuration.get().getLogGroupArn(), scraperId,
                    event(scraperId, entry, component));
        } catch (RuntimeException e) {
            LOG.warnv(e, "Dropped a collector log line of AMP scraper {0}", scraperId);
        }
    }

    /** Whether the agent's line is one AMP sends: a warning, an error or a failed scrape. */
    private static boolean isEvent(JsonNode entry) {
        return LEVELS.contains(text(entry, "level")) || SCRAPE_FAILED.equals(text(entry, "msg"));
    }

    /**
     * The component of a line the agent logged under {@code agentComponent}: its Kubernetes discovery and client
     * lines are SERVICE_DISCOVERY, its remote write lines EXPORTER, its scrape lines COLLECTOR; null for any other.
     */
    static String component(String agentComponent) {
        if (agentComponent == null) {
            return null;
        }
        if (agentComponent.contains("discovery") || agentComponent.equals("k8s_client_runtime")) {
            return "SERVICE_DISCOVERY";
        }
        if (agentComponent.equals("remote")) {
            return "EXPORTER";
        }
        if (agentComponent.contains("scrape")) {
            return "COLLECTOR";
        }
        return null;
    }

    private static boolean logs(ScraperLoggingConfiguration configuration, String component) {
        for (JsonNode logged : JSON.readTree(configuration.getScraperComponents())) {
            if (component.equals(logged.path("type").asString(null))) {
                return true;
            }
        }
        return false;
    }

    private static ContainerLogSink.Event event(String scraperId, JsonNode entry, String component) {
        Instant time = time(entry);
        ObjectNode message = JSON.createObjectNode();
        entry.properties().forEach(field -> {
            if (!AGENT_FIELDS.contains(field.getKey())) {
                message.set(RENAMED.getOrDefault(field.getKey(), field.getKey()), field.getValue());
            }
        });
        ObjectNode event = JSON.createObjectNode();
        event.put("component", component);
        event.put("timestamp", time.truncatedTo(ChronoUnit.MILLIS).toString());
        event.set("message", message);
        event.put("scrapeConfigId", scraperId);
        return new ContainerLogSink.Event(time.toEpochMilli(), JSON.writeValueAsString(event));
    }

    /** When the agent logged the line, or now for a line without its time. */
    private static Instant time(JsonNode entry) {
        String time = text(entry, "time");
        if (time != null) {
            try {
                return Instant.parse(time);
            } catch (DateTimeParseException expected) {
                // Not the agent's RFC 3339 time: the event takes the time it is sent at instead.
            }
        }
        return Instant.now();
    }

    private static String text(JsonNode entry, String field) {
        JsonNode value = entry.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }
}
