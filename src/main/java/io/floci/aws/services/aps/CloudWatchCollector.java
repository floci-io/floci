package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.aps.model.Scraper;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * The collector of a scraper writing to a CloudWatch dataset: an OpenTelemetry collector, AWS's ADOT build
 * ({@code floci.services.aps.cloudwatch-collector-image}), as the CloudWatch user guide's managed collectors scrape
 * "using OpenTelemetry Protocol (OTLP)" and deliver "to the CloudWatch OTLP endpoint". Its Prometheus receiver scrapes
 * with the scraper's configuration and keeps each scraped name as it is, {@code _total} included, as the guide's
 * queries name them; {@code job} and {@code instance} become the {@code service.name} and {@code service.instance.id}
 * resource attributes, which CloudWatch queries as {@code @resource.service.name}. A resource processor adds the cloud
 * attributes the guide says every metric carries, the scraper's account and Region, under the keys CloudWatch's own
 * OpenTelemetry enrichment gives them. Its OTLP/HTTP exporter writes to Floci's CloudWatch metrics endpoint, signed
 * SigV4 for {@code monitoring} in the dataset's Region, inside the per-request limits the guide's collector example
 * names, "1 MB uncompressed and 1,000 datapoints": batches of its 200 data points, which {@code send_batch_max_size}
 * keeps to 200 when one scrape brings more, and an exporter batch sized in bytes, which splits 200 points that carry
 * more than 1 MB.
 */
final class CloudWatchCollector {

    static final String CONFIG_FILE = "etc/floci/collector.yaml";
    /** The collector's line once every component started. */
    static final String READY = "Everything is ready. Begin running and processing data.";
    /** What precedes Prometheus's own error in the collector's line about a scrape configuration it refuses. */
    static final String REFUSED = "failed to unmarshal yaml to prometheus config object: ";
    /** What starts the error the collector prints, over one or more lines, when it cannot start. */
    static final String FAILED = "Error: ";
    /** What the collector's last line before it exits carries after such an error. */
    static final String FINISHED = "application run finished with error: ";
    /** CloudWatch's one dataset: "Only the default dataset is supported" (CloudWatch API Reference, GetDataset). */
    static final String DEFAULT_DATASET = "dataset/default";

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    /** The members of a scrape configuration the collector does not use: it delivers to CloudWatch itself. */
    private static final Set<String> DELIVERY = Set.of("remote_write", "remote_read");

    private CloudWatchCollector() {
    }

    /**
     * Why the collector cannot write to {@code datasetArn}: it names a dataset other than the default one, the only
     * dataset CloudWatch has, which "is implicit for every account in every Region". Empty for the default dataset.
     */
    static Optional<String> missingDataset(String datasetArn) {
        try {
            if (DEFAULT_DATASET.equals(AwsArnUtils.parse(datasetArn).resource())) {
                return Optional.empty();
            }
        } catch (IllegalArgumentException | NullPointerException expected) {
            // Not an ARN: no dataset by that name either.
        }
        return Optional.of("The dataset " + datasetArn + " does not exist.");
    }

    /**
     * The collector's configuration: the scraper's scrape configuration as its Prometheus receiver's, without the
     * {@code remote_write} and {@code remote_read} that "do not apply, because the collector handles delivery to
     * CloudWatch" (CloudWatch user guide, Scraper configuration), and every {@code $} in a value doubled, as the
     * collector reads {@code $} as the start of a variable and {@code $$} as the character. For a scraper with a
     * managed exporter, the exporter's job is {@link ManagedExporter#pointJob pointed} at it first, so the values it
     * writes are doubled too. Empty when the scrape configuration is no YAML mapping.
     *
     * @param accountId the scraper's account, which the metrics' {@code cloud.account.id} names
     * @param region    the scraper's Region, which the metrics' {@code cloud.region} names
     */
    static Optional<String> configuration(Scraper scraper, String datasetArn, String accountId, String region,
                                          String flociBaseUrl, ManagedExporter exporter) {
        return configuration(scraper, datasetArn, accountId, region, flociBaseUrl, exporter, Map.of(), null);
    }

    /**
     * As {@link #configuration(Scraper, String, String, String, String, ManagedExporter)}, the exporter's job keeping
     * only the metrics naming what {@code kept} holds and reaching the exporter with {@code tls}, or none
     * ({@link ManagedExporter#pointJob(MappingNode, Map, ExporterTls)}).
     */
    static Optional<String> configuration(Scraper scraper, String datasetArn, String accountId, String region,
                                          String flociBaseUrl, ManagedExporter exporter, Map<String, String> kept,
                                          ExporterTls tls) {
        Node root;
        try {
            root = CortexYaml.compose(Base64.getDecoder().decode(scraper.getConfigurationBlob()));
        } catch (IllegalArgumentException expected) {
            // Not Base64 or not YAML: the caller gives the reason.
            return Optional.empty();
        }
        if (!(root instanceof MappingNode scrapeConfiguration)) {
            return Optional.empty();
        }
        List<NodeTuple> members = new ArrayList<>();
        for (NodeTuple member : scrapeConfiguration.getValue()) {
            String key = CortexYaml.text(member.getKeyNode());
            if (key == null || !DELIVERY.contains(key)) {
                members.add(member);
            }
        }
        scrapeConfiguration.setValue(members);
        if (exporter != null) {
            exporter.pointJob(scrapeConfiguration, kept, tls);
        }
        ScraperLimits.limitResponses(scrapeConfiguration);
        escapeValues(scrapeConfiguration, Collections.newSetFromMap(new IdentityHashMap<>()));

        MappingNode collector = (MappingNode) CortexYaml.compose("""
                extensions:
                  sigv4auth:
                    region: %s
                    service: monitoring
                receivers:
                  prometheus:
                    config: null
                processors:
                  resource:
                    attributes:
                      - key: cloud.provider
                        value: aws
                        action: upsert
                      - key: cloud.account.id
                        value: %s
                        action: upsert
                      - key: cloud.region
                        value: %s
                        action: upsert
                  batch:
                    send_batch_size: 200
                    send_batch_max_size: 200
                exporters:
                  otlp_http:
                    metrics_endpoint: %s
                    auth:
                      authenticator: sigv4auth
                    sending_queue:
                      batch:
                        sizer: bytes
                        max_size: 1000000
                service:
                  extensions: [sigv4auth]
                  telemetry:
                    logs:
                      encoding: json
                      level: debug
                  pipelines:
                    metrics:
                      receivers: [prometheus]
                      processors: [resource, batch]
                      exporters: [otlp_http]
                """.formatted(quoted(AwsArnUtils.parse(datasetArn).region()), quoted(accountId), quoted(region),
                quoted(flociBaseUrl + "/v1/metrics")));
        MappingNode prometheus = (MappingNode) CortexYaml.member(
                (MappingNode) CortexYaml.member(collector, "receivers"), "prometheus");
        NodeTuple placeholder = CortexYaml.tuple(prometheus, "config");
        prometheus.setValue(List.of(new NodeTuple(placeholder.getKeyNode(), scrapeConfiguration)));
        return Optional.of(CortexYaml.serialize(collector));
    }

    /**
     * A reader of the collector's log lines, in order, that settles {@code loaded} from the line that says every
     * component started, or from the error the collector prints before it exits: Prometheus's own error for a scrape
     * configuration Prometheus refuses, otherwise the collector's whole error, such as the receiver's
     * {@code unsupported features} or a credential it cannot read.
     */
    static Consumer<String> loadWatch(CompletableFuture<Optional<String>> loaded) {
        // The error's lines so far; guarded by itself, as the log may be read on more than one thread in turn.
        List<String> failure = new ArrayList<>();
        return line -> {
            synchronized (failure) {
                if (loaded.isDone()) {
                    return;
                }
                int refused = line.indexOf(REFUSED);
                if (refused >= 0) {
                    loaded.complete(Optional.of("The scrape configuration is not valid: "
                            + line.substring(refused + REFUSED.length()).strip()));
                } else if (line.contains(FINISHED)) {
                    String error = failure.isEmpty()
                            ? line.substring(line.indexOf(FINISHED) + FINISHED.length()).strip()
                            : String.join("\n", failure);
                    loaded.complete(Optional.of("The collector did not start: " + error));
                } else if (line.startsWith(FAILED)) {
                    failure.clear();
                    failure.add(line.substring(FAILED.length()).strip());
                } else if (!failure.isEmpty()) {
                    if (!line.isBlank()) {
                        failure.add(line.strip());
                    }
                } else if (READY.equals(message(line))) {
                    loaded.complete(Optional.empty());
                }
            }
        };
    }

    /** The {@code msg} of one of the collector's JSON lines; null for another line, such as its version line. */
    private static String message(String line) {
        try {
            return JSON.readTree(line).path("msg").asString(null);
        } catch (JacksonException expected) {
            // Not one of the collector's JSON lines: its version line and its error before it exits are plain text.
            return null;
        }
    }

    /**
     * Doubles every {@code $} in the values under {@code node}; keys stay as written, as the collector expands values
     * only. A node an alias repeats is changed once.
     */
    private static void escapeValues(Node node, Set<Node> seen) {
        if (!seen.add(node)) {
            return;
        }
        if (node instanceof MappingNode mapping) {
            List<NodeTuple> members = new ArrayList<>();
            for (NodeTuple member : mapping.getValue()) {
                Node value = member.getValueNode();
                escapeValues(value, seen);
                members.add(new NodeTuple(member.getKeyNode(), escaped(value)));
            }
            mapping.setValue(members);
        } else if (node instanceof SequenceNode sequence) {
            List<Node> items = sequence.getValue();
            for (int i = 0; i < items.size(); i++) {
                escapeValues(items.get(i), seen);
                items.set(i, escaped(items.get(i)));
            }
        }
    }

    private static Node escaped(Node node) {
        if (node instanceof ScalarNode scalar && scalar.getValue().indexOf('$') >= 0) {
            return new ScalarNode(scalar.getTag(), scalar.getValue().replace("$", "$$"), scalar.getStartMark(),
                    scalar.getEndMark(), scalar.getScalarStyle());
        }
        return node;
    }

    /** {@code value} as a double-quoted YAML scalar, which a JSON string is, so the collector reads it as text. */
    private static String quoted(String value) {
        return JSON.writeValueAsString(value);
    }
}
