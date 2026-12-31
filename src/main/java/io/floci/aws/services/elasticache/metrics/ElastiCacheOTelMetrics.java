package io.floci.aws.services.elasticache.metrics;

import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Histogram;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Instrument;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Metric;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Point;
import io.floci.aws.services.cloudwatch.metrics.model.OtlpResourceMetrics.Scope;
import io.floci.aws.services.elasticache.metrics.ElastiCacheOTelMetricsTable.Row;
import io.floci.aws.services.elasticache.metrics.ElastiCacheOTelMetricsTable.Table;
import io.floci.aws.services.elasticache.metrics.NodeNetworkRates.Rates;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The OpenTelemetry metrics one node of a Valkey replication group emits, read from its server's {@code INFO} as the
 * ElastiCache user guide's metrics reference gives them ({@link ElastiCacheOTelMetricsTable}). "The {@code valkey.*}
 * metrics are reported by the cache engine through the INFO command, and the INFO field column gives the field that
 * each metric is collected from". "The {@code system.*} and {@code process.*} metrics are reported by the operating
 * system: {@code system.*} metrics describe the host as a whole, and {@code process.*} metrics describe the Valkey
 * process specifically": they are read from the kernel's own files ({@link NodeHost}), but for the main thread's CPU
 * time, which the server reports in {@code INFO} as the kernel gives it, the network rates, sampled once a second
 * ({@link NodeNetworkRates}), and the bandwidth limit, "The baseline network bandwidth for the node's instance type",
 * from the node types page; a node type it does not list has none.
 *
 * <p>A vended metric is emitted "at 60-second granularity" and a metric a resource metrics configuration selects at
 * 15-second granularity, a selected vended metric included: "Selecting a metric that is already vended raises its
 * granularity from 60 seconds to 15 seconds". Each is emitted under the scope the page gives, with the scope attribute
 * {@code cloudwatch.solution}, "The tier that emitted the datapoint": {@code vended} or {@code detailed}. Every data
 * point carries {@code valkey.role}, {@code primary} or {@code replica}, from the server's own {@code role}; the
 * resource carries the account, Region, replication group, shard and node, and the engine's name and version.
 * Floci keeps no Availability Zone for a node, so {@code cloud.availability_zone_id} is left out.
 *
 * <p>A counter or up-down counter is a cumulative sum, "accumulated over the lifetime of the node", so it starts when
 * the server did: {@code uptime_in_seconds} before the reading. An exponential histogram's data point is the
 * distribution of the rates sampled over its own interval, from the metric's previous data point. A row whose INFO
 * field ends in a placeholder, {@code cmdstat_<command>: calls}, is read from every property of that prefix, the
 * placeholder becoming the value of the row's first additional attribute and, after the colon, the field of the
 * property's own fields the value is.
 */
final class ElastiCacheOTelMetrics {

    static final String VENDED = "vended";
    static final String DETAILED = "detailed";
    /** "The valkey.* metrics are reported by the cache engine through the INFO command". */
    private static final String ENGINE_PREFIX = "valkey.";
    /** "The valkey.io.threaded.* metrics are emitted only when I/O threading is enabled." */
    private static final String THREADED_PREFIX = "valkey.io.threaded.";
    /** "Set to 1 while traffic management is active, otherwise 0", and Floci never manages a node's traffic. */
    private static final String THROTTLING = "valkey.throttling.active";
    private static final String COMMAND = "valkey.command";
    private static final String COMMAND_TYPE = "valkey.command.type";
    private static final String COMMAND_CATEGORY = "valkey.command.category";
    private static final String ROLE = "valkey.role";
    private static final String CPU_TIME = "process.cpu.time";
    private static final String CPU_MODE = "cpu.mode";
    private static final String THREAD_TYPE = "thread.type";
    private static final String DIRECTION = "network.io.direction";
    /**
     * "The number of packets that were queued or dropped because a network allowance was exceeded", and Floci sets no
     * allowance on a node's network.
     */
    private static final String ALLOWANCE_EXCEEDED = "system.network.allowance_exceeded";
    private static final String ALLOWANCE_REASON = "network.allowance_exceeded.reason";
    private static final String BANDWIDTH_LIMIT = "system.network.bandwidth.limit";
    private static final List<String> HOST_PREFIXES = List.of("system.", "process.");
    /** The host metrics read from the kernel's files ({@link NodeHost}), rather than from INFO or set to 0. */
    private static final Set<String> READ_FROM_FILES = Set.of("process.paging.faults", "system.memory.usage",
            "system.paging.usage", "system.network.io", "system.network.packet.count");
    private static final String SECONDS = "s";
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final Pattern PLACEHOLDER = Pattern.compile("^(?<prefix>[^<]*)<[^>]+>(?:: (?<field>.+))?$");
    /**
     * The value that sets a state gauge to 1, for the fields that hold a word: "Set to 1 if the node is a primary,
     * otherwise 0", which Valkey's INFO gives as {@code role:master}, and "Set to 1 if the link from the replica to its
     * primary is up, otherwise 0", {@code master_link_status:up}.
     */
    private static final Map<String, String> STATES = Map.of("role", "master", "master_link_status", "up");
    /**
     * The seconds in one unit of a time field that Valkey's INFO reference gives in another unit than the metric:
     * {@code usec}, the microseconds a command ran, {@code eventloop_duration_sum} and
     * {@code eventloop_duration_cmd_sum}, "in microseconds", and {@code total_active_defrag_time}, "in milliseconds".
     */
    private static final Map<String, Double> SECONDS_PER_UNIT = Map.of("usec", 1e-6, "eventloop_duration_sum", 1e-6,
            "eventloop_duration_cmd_sum", 1e-6, "total_active_defrag_time", 1e-3);

    /** The node a reading comes from, the replication group it belongs to, and the group's node type. */
    record Node(String accountId, String region, String groupArn, String groupId, String shardId, String nodeId,
                String engine, String engineVersion, String nodeType) {
    }

    /** Whether a command reads or writes data, and the category it belongs to; null where it has none. */
    record CommandClass(String type, String category) {
    }

    private record Sample(Map<String, String> attributes, double value) {
    }

    private ElastiCacheOTelMetrics() {
    }

    /**
     * Whether a metric read from the kernel's files is due, so the node's host must be read: one {@code selected},
     * or, when {@code vendedDue}, a vended one.
     */
    static boolean hostFilesDue(Table table, Set<String> selected, boolean vendedDue) {
        return !due(table, READ_FROM_FILES, selected, vendedDue).isEmpty();
    }

    /** Those of {@code metrics} that are due: {@code selected}, or, when {@code vendedDue}, vended. */
    static Set<String> due(Table table, Set<String> metrics, Set<String> selected, boolean vendedDue) {
        Set<String> due = new HashSet<>();
        for (Row row : table.rows()) {
            if (metrics.contains(row.metric()) && tier(row, selected, vendedDue) != null) {
                due.add(row.metric());
            }
        }
        return due;
    }

    /** The tier a row is emitted in: detailed when selected, vended when vended and due, and null for neither. */
    private static String tier(Row row, Set<String> selected, boolean vendedDue) {
        return selected.contains(row.metric()) ? DETAILED : row.vended() && vendedDue ? VENDED : null;
    }

    /**
     * The metrics {@code node} emits at {@code timeUnixNano}, read from {@code info}, from {@code host}, null when its
     * host could not be read, and from the network {@code rates} drained for each rate metric due: those
     * {@code selected}, as detailed, and, when {@code vendedDue}, the vended ones not selected; null when there are
     * none. {@code commands} classifies each command the server reports by its {@code cmdstat_} name.
     */
    static OtlpResourceMetrics metrics(Table table, Node node, ValkeyInfo info, Map<String, CommandClass> commands,
                                       NodeHost host, Map<String, Rates> rates, Set<String> selected,
                                       boolean vendedDue, long timeUnixNano) {
        long startUnixNano = timeUnixNano - parseLong(info.field("uptime_in_seconds")) * NANOS_PER_SECOND;
        String role = info.field("role");
        Map<String, String> roleAttribute = "master".equals(role) ? Map.of(ROLE, "primary")
                : "slave".equals(role) ? Map.of(ROLE, "replica") : Map.of();
        boolean threaded = "1".equals(info.field("io_threads_active"));
        Map<String, List<Metric>> tiers = new LinkedHashMap<>();
        for (Row row : table.rows()) {
            String tier = tier(row, selected, vendedDue);
            if (tier == null || row.metric().startsWith(THREADED_PREFIX) && !threaded) {
                continue;
            }
            List<Point> points = new ArrayList<>();
            if (row.instrument() == Instrument.EXPONENTIAL_HISTOGRAM) {
                Rates sampled = rates.get(row.metric());
                if (sampled != null) {
                    addRates(points, row, roleAttribute, sampled, "receive", sampled.received(), timeUnixNano);
                    addRates(points, row, roleAttribute, sampled, "transmit", sampled.transmitted(), timeUnixNano);
                }
            } else {
                List<Sample> samples = row.metric().startsWith(ENGINE_PREFIX) ? samples(table, row, info, commands)
                        : isHost(row.metric()) ? hostSamples(table, row, node, info, host) : List.of();
                for (Sample sample : samples) {
                    points.add(new Point(attributes(row, sample.attributes(), roleAttribute), startUnixNano,
                            timeUnixNano, sample.value()));
                }
            }
            if (!points.isEmpty()) {
                tiers.computeIfAbsent(tier, ignored -> new ArrayList<>())
                        .add(new Metric(row.metric(), row.unit(), row.instrument(), points));
            }
        }
        if (tiers.isEmpty()) {
            return null;
        }
        List<Scope> scopes = new ArrayList<>();
        tiers.forEach((tier, metrics) -> scopes.add(new Scope(table.scopeName(), table.scopeVersion(),
                Map.of("cloudwatch.solution", tier), metrics)));
        return new OtlpResourceMetrics(resource(node), scopes);
    }

    /** A row's fixed values, then a point's own attributes, then the node's role. */
    private static Map<String, String> attributes(Row row, Map<String, String> own, Map<String, String> role) {
        Map<String, String> attributes = new LinkedHashMap<>(row.fixedValues());
        attributes.putAll(own);
        attributes.putAll(role);
        return attributes;
    }

    /** The distribution of the rates sampled in {@code direction} over the interval, none when there are none. */
    private static void addRates(List<Point> points, Row row, Map<String, String> role, Rates sampled,
                                 String direction, List<Double> values, long timeUnixNano) {
        if (!values.isEmpty()) {
            points.add(new Point(attributes(row, Map.of(DIRECTION, direction), role), sampled.startUnixNano(),
                    timeUnixNano, 0, Histogram.of(values)));
        }
    }

    private static Map<String, String> resource(Node node) {
        Map<String, String> resource = new LinkedHashMap<>();
        resource.put("cloud.provider", "aws");
        resource.put("cloud.region", node.region());
        resource.put("cloud.account.id", node.accountId());
        resource.put("cloud.resource_id", node.groupArn());
        resource.put("aws.elasticache.replication_group.id", node.groupId());
        resource.put("aws.elasticache.shard.id", node.shardId());
        resource.put("aws.elasticache.node.id", node.nodeId());
        resource.put("aws.elasticache.engine.name", node.engine());
        if (node.engineVersion() != null) {
            resource.put("aws.elasticache.engine.version", node.engineVersion());
        }
        return resource;
    }

    /** The values a row reads from {@code info}, each with the additional attributes that tell it apart. */
    private static List<Sample> samples(Table table, Row row, ValkeyInfo info, Map<String, CommandClass> commands) {
        if (row.infoField() == null) {
            return THROTTLING.equals(row.metric()) ? List.of(new Sample(Map.of(), 0)) : List.of();
        }
        Matcher placeholder = PLACEHOLDER.matcher(row.infoField());
        if (!placeholder.matches()) {
            Double value = value(row, row.infoField(), info.field(row.infoField()));
            return value == null ? List.of() : List.of(new Sample(Map.of(), value));
        }
        String prefix = placeholder.group("prefix");
        String field = placeholder.group("field");
        List<Sample> samples = new ArrayList<>();
        for (Map.Entry<String, String> property : info.fields().entrySet()) {
            String name = property.getKey();
            if (row.attributes().isEmpty() || !name.startsWith(prefix) || name.length() == prefix.length()) {
                continue;
            }
            String suffix = name.substring(prefix.length());
            Double value = field == null ? value(row, name, property.getValue())
                    : value(row, field, ValkeyInfo.subfields(property.getValue()).get(field));
            String attribute = row.attributes().getFirst();
            String identity = COMMAND.equals(attribute) ? suffix.replace('|', ' ').toUpperCase(Locale.ROOT) : suffix;
            if (value == null || !allowed(table, attribute, identity)) {
                continue;
            }
            Map<String, String> attributes = new LinkedHashMap<>();
            attributes.put(attribute, identity);
            CommandClass command = commands.get(suffix);
            if (COMMAND.equals(attribute) && command != null) {
                putIfAllowed(table, row, attributes, COMMAND_TYPE, command.type());
                putIfAllowed(table, row, attributes, COMMAND_CATEGORY, command.category());
            }
            samples.add(new Sample(attributes, value));
        }
        return samples;
    }

    /**
     * The values of a host metric: the main thread's CPU time in each mode, from the server's
     * {@code used_cpu_user_main_thread} and {@code used_cpu_sys_main_thread}, no packet over an allowance for each
     * reason, the baseline bandwidth of the node's type, and the rest from {@code host}, none when it is null.
     */
    private static List<Sample> hostSamples(Table table, Row row, Node node, ValkeyInfo info, NodeHost host) {
        if (CPU_TIME.equals(row.metric())) {
            List<Sample> samples = new ArrayList<>();
            addCpuTime(samples, row, info, "user", "used_cpu_user_main_thread");
            addCpuTime(samples, row, info, "system", "used_cpu_sys_main_thread");
            return samples;
        }
        if (ALLOWANCE_EXCEEDED.equals(row.metric())) {
            return table.values().getOrDefault(ALLOWANCE_REASON, List.of()).stream()
                    .map(reason -> new Sample(Map.of(ALLOWANCE_REASON, reason), 0)).toList();
        }
        if (BANDWIDTH_LIMIT.equals(row.metric())) {
            Double limit = node.nodeType() == null ? null : table.bandwidthLimits().get(node.nodeType());
            return limit == null ? List.of() : List.of(new Sample(Map.of(), limit));
        }
        if (host == null || !READ_FROM_FILES.contains(row.metric())) {
            return List.of();
        }
        return switch (row.metric()) {
            case "process.paging.faults" ->
                    List.of(new Sample(Map.of("system.paging.fault.type", "major"), host.majorFaults()));
            case "system.memory.usage" -> List.of(new Sample(Map.of(), host.availableBytes()));
            case "system.paging.usage" -> List.of(new Sample(Map.of(), host.swapUsedBytes()));
            case "system.network.io" -> directions(host.receivedBytes(), host.transmittedBytes());
            case "system.network.packet.count" -> directions(host.receivedPackets(), host.transmittedPackets());
            default -> List.of();
        };
    }

    private static void addCpuTime(List<Sample> samples, Row row, ValkeyInfo info, String mode, String field) {
        Double seconds = value(row, field, info.field(field));
        if (seconds != null) {
            samples.add(new Sample(Map.of(CPU_MODE, mode, THREAD_TYPE, "main"), seconds));
        }
    }

    private static List<Sample> directions(long received, long transmitted) {
        return List.of(new Sample(Map.of(DIRECTION, "receive"), received),
                new Sample(Map.of(DIRECTION, "transmit"), transmitted));
    }

    private static boolean isHost(String metric) {
        return HOST_PREFIXES.stream().anyMatch(metric::startsWith);
    }

    /**
     * The number {@code raw} holds, in the row's unit; null when the server does not report it or it is not a number.
     * {@code field} names the field it came from, which tells a state's word and a time's unit.
     */
    private static Double value(Row row, String field, String raw) {
        if (raw == null) {
            return null;
        }
        String one = STATES.get(field);
        if (one != null) {
            return one.equals(raw) ? 1.0 : 0.0;
        }
        double value;
        try {
            value = Double.parseDouble(raw);
        } catch (NumberFormatException ignored) {
            // A field that holds no number has no value to emit, as the Javadoc says.
            return null;
        }
        return SECONDS.equals(row.unit()) ? value * SECONDS_PER_UNIT.getOrDefault(field, 1.0) : value;
    }

    /** Whether {@code value} is one the page lists for {@code attribute}, or the page lists none for it. */
    private static boolean allowed(Table table, String attribute, String value) {
        List<String> listed = table.values().get(attribute);
        return listed == null || listed.contains(value);
    }

    private static void putIfAllowed(Table table, Row row, Map<String, String> attributes, String attribute,
                                     String value) {
        if (value != null && row.attributes().contains(attribute) && allowed(table, attribute, value)) {
            attributes.put(attribute, value);
        }
    }

    private static long parseLong(String value) {
        try {
            return value == null ? 0 : Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            // An uptime that is not a number starts the sums at the reading itself.
            return 0;
        }
    }
}
