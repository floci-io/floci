package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * The limitations the AMP user guide gives a scraper, its configuration and the collector that runs it, as
 * {@link ApsScraperLimitations} reads them from the vendored page.
 *
 * <p>An account has at most the "Collectors" limitation's scrapers in a Region, and a scraper's cluster and workspace
 * are in its Region ("Region").
 *
 * <p>A configuration is refused when it breaks one of those its "Scraper configuration" section lists: a scrape
 * interval, the global one or a job's, below the "Scrape interval" limitation's; a {@code static_configs} target whose
 * host is neither an IP address ("Targets") nor the one server name the "DNS resolution" limitation recognizes; or a
 * job's authorization that is not the "Authorization" limitation's, Bearer pointing to its file: an
 * {@code authorization} section other than the example it prints ({@code type} omitted or Bearer, as its note says), a
 * {@code bearer_token_file} naming another file, or a bearer token, basic or OAuth 2.0 authorization, which point to no
 * file. A configuration that is no YAML mapping, or a value Prometheus could not read, is left to the collector, which
 * refuses it as Prometheus does. A setting a merge key ({@code <<}) gives is read as Prometheus reads it
 * ({@link CortexYaml#applyMerges}).
 *
 * <p>The collector's configuration holds every response to the "Metrics response" limitation's size: the global
 * {@code body_size_limit} and any job's larger one, or one of 0 or null (no limit), become it.
 */
final class ScraperLimits {

    static final String SCRAPE_INTERVAL = "Scrape interval";
    static final String TARGETS = "Targets";
    static final String DNS_RESOLUTION = "DNS resolution";
    static final String AUTHORIZATION = "Authorization";
    static final String METRICS_RESPONSE = "Metrics response";
    static final String COLLECTORS = "Collectors";
    static final String REGION = "Region";

    private static final String RESPONSE_UNIT = "megabytes (MB)";

    private ScraperLimits() {
    }

    /** The most scrapers an account has in a Region: the "Collectors" limitation. */
    static long maxScrapers() {
        return ApsScraperLimitations.table().scraper(COLLECTORS).requireValue();
    }

    /** The "Collectors" limitation's sentence, which a create past it answers with. */
    static String scrapersLimitation() {
        return ApsScraperLimitations.table().scraper(COLLECTORS).text();
    }

    /**
     * Why a scraper of {@code region} cannot use {@code arn}, its cluster or workspace ({@code what}), when that is of
     * another Region; empty when it is of the scraper's Region, or is no ARN, which the lookup that follows refuses.
     * The guide's sentence comes first: a status reason is cut at the model's 256 characters, and a workspace's ARN or
     * a long cluster name would otherwise cut the limitation rather than the ARN.
     */
    static Optional<String> otherRegion(String what, String arn, String region) {
        if (!AwsArnUtils.isArn(arn) || region.equals(AwsArnUtils.parse(arn).region())) {
            return Optional.empty();
        }
        return Optional.of(ApsScraperLimitations.table().scraper(REGION).text() + " The " + what + " " + arn
                + " is in another Region than the scraper.");
    }

    /**
     * Why the configuration, base64 as the request gives it, breaks a limitation of the "Scraper configuration"
     * section, or empty when it breaks none.
     */
    static Optional<String> violation(String configurationBlob) {
        Node root;
        try {
            root = CortexYaml.compose(Base64.getDecoder().decode(configurationBlob));
        } catch (IllegalArgumentException expected) {
            // No Base64 is refused before this is asked, and no YAML is left to the collector, which reports
            // Prometheus's reason, as the class says: neither is a limitation's to refuse.
            return Optional.empty();
        }
        if (!(root instanceof MappingNode configuration)) {
            return Optional.empty();
        }
        CortexYaml.applyMerges(configuration);
        ApsScraperLimitations limitations = ApsScraperLimitations.table();
        if (CortexYaml.member(configuration, "global") instanceof MappingNode global) {
            CortexYaml.applyMerges(global);
            Optional<String> interval = intervalViolation(limitations, "global", global);
            if (interval.isPresent()) {
                return interval;
            }
        }
        if (CortexYaml.member(configuration, "scrape_configs") instanceof SequenceNode jobs) {
            for (Node node : jobs.getValue()) {
                if (node instanceof MappingNode job) {
                    CortexYaml.applyMerges(job);
                    String name = "job " + CortexYaml.scalar(job, "job_name");
                    Optional<String> violation = intervalViolation(limitations, name, job)
                            .or(() -> targetViolation(limitations, name, job))
                            .or(() -> authorizationViolation(limitations, name, job));
                    if (violation.isPresent()) {
                        return violation;
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<String> intervalViolation(ApsScraperLimitations limitations, String where,
                                                      MappingNode mapping) {
        ApsScraperLimitations.Limitation limitation = limitations.configuration(SCRAPE_INTERVAL);
        String interval = CortexYaml.scalar(mapping, "scrape_interval");
        Duration duration = PrometheusUnits.duration(interval);
        if (duration == null || duration.compareTo(Duration.ofSeconds(limitation.valueIn("seconds"))) >= 0) {
            return Optional.empty();
        }
        return Optional.of("The " + where + " has scrape_interval " + interval + ": " + limitation.text());
    }

    private static Optional<String> targetViolation(ApsScraperLimitations limitations, String job,
                                                    MappingNode mapping) {
        if (!(CortexYaml.member(mapping, "static_configs") instanceof SequenceNode groups)) {
            return Optional.empty();
        }
        List<String> names = limitations.configuration(DNS_RESOLUTION).code();
        for (Node group : groups.getValue()) {
            if (group instanceof MappingNode targets) {
                CortexYaml.applyMerges(targets);
            }
            if (group instanceof MappingNode targets
                    && CortexYaml.member(targets, "targets") instanceof SequenceNode list) {
                for (Node target : list.getValue()) {
                    String address = CortexYaml.text(target);
                    if (address != null && !isIpAddress(host(address)) && !names.contains(host(address))) {
                        return Optional.of("The " + job + " has the target " + address + ": "
                                + limitations.configuration(TARGETS).text() + " "
                                + limitations.configuration(DNS_RESOLUTION).text());
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<String> authorizationViolation(ApsScraperLimitations limitations, String job,
                                                           MappingNode mapping) {
        ApsScraperLimitations.Limitation limitation = limitations.configuration(AUTHORIZATION);
        MappingNode example = example(limitation);
        String file = CortexYaml.scalar(example, "credentials_file");
        boolean allowed = true;
        if (CortexYaml.member(mapping, "authorization") instanceof Node authorization
                && !CortexYaml.isNull(authorization)) {
            if (authorization instanceof MappingNode section) {
                CortexYaml.applyMerges(section);
            }
            allowed = authorization instanceof MappingNode section && file.equals(
                    CortexYaml.scalar(section, "credentials_file"))
                    && section.getValue().stream().allMatch(entry -> {
                        String key = CortexYaml.text(entry.getKeyNode());
                        return key != null && CortexYaml.text(entry.getValueNode()) != null
                                && CortexYaml.text(entry.getValueNode()).equals(CortexYaml.scalar(example, key));
                    });
        }
        String tokenFile = CortexYaml.scalar(mapping, "bearer_token_file");
        if (tokenFile != null && !tokenFile.equals(file)) {
            allowed = false;
        }
        for (String other : List.of("bearer_token", "basic_auth", "oauth2")) {
            if (!CortexYaml.isNull(CortexYaml.member(mapping, other))) {
                allowed = false;
            }
        }
        return allowed ? Optional.empty() : Optional.of("The " + job + " has another authorization: "
                + limitation.text() + " " + limitation.listing().strip());
    }

    /** The authorization section the limitation prints. */
    private static MappingNode example(ApsScraperLimitations.Limitation limitation) {
        Node listing = limitation.listing() == null ? null : CortexYaml.compose(limitation.listing());
        if (listing instanceof MappingNode document
                && CortexYaml.member(document, "authorization") instanceof MappingNode section
                && CortexYaml.scalar(section, "credentials_file") != null) {
            return section;
        }
        throw new IllegalStateException(ApsScraperLimitations.RESOURCE_NAME
                + " no longer prints the authorization section a scraper's configuration must have");
    }

    /**
     * Holds every response the collector scrapes to the "Metrics response" limitation's size: the configuration's
     * global {@code body_size_limit} becomes it unless it is smaller, and so does a job's that is larger, 0 or null.
     * A configuration without a {@code global} section, or with a null one, gets one in its place; one whose
     * {@code global} is no mapping is left for Prometheus to refuse.
     */
    static void limitResponses(MappingNode configuration) {
        long megabytes = ApsScraperLimitations.table().scraper(METRICS_RESPONSE).valueIn(RESPONSE_UNIT);
        String limit = megabytes + "MB";
        long bytes = megabytes << 20;
        CortexYaml.applyMerges(configuration);
        NodeTuple entry = CortexYaml.tuple(configuration, "global");
        if (entry == null || CortexYaml.isNull(entry.getValueNode())) {
            MappingNode global = new MappingNode(Tag.MAP, new ArrayList<>(), DumperOptions.FlowStyle.BLOCK);
            if (entry == null) {
                configuration.getValue().add(new NodeTuple(scalar("global"), global));
            } else {
                configuration.getValue().set(configuration.getValue().indexOf(entry),
                        new NodeTuple(entry.getKeyNode(), global));
            }
            limit(global, limit, bytes, true);
        } else if (entry.getValueNode() instanceof MappingNode global) {
            CortexYaml.applyMerges(global);
            limit(global, limit, bytes, true);
        }
        if (CortexYaml.member(configuration, "scrape_configs") instanceof SequenceNode jobs) {
            for (Node job : jobs.getValue()) {
                if (job instanceof MappingNode mapping) {
                    CortexYaml.applyMerges(mapping);
                    limit(mapping, limit, bytes, false);
                }
            }
        }
    }

    /**
     * Gives {@code mapping} the limit: in place of a {@code body_size_limit} that is 0, null (which Prometheus reads as
     * 0) or larger, and, for the global one, where it has none. One Prometheus would not read is left for it to refuse.
     */
    private static void limit(MappingNode mapping, String limit, long bytes, boolean global) {
        NodeTuple entry = CortexYaml.tuple(mapping, "body_size_limit");
        if (entry == null) {
            if (global) {
                mapping.getValue().add(new NodeTuple(scalar("body_size_limit"), scalar(limit)));
            }
            return;
        }
        Long current = CortexYaml.isNull(entry.getValueNode()) ? Long.valueOf(0)
                : PrometheusUnits.bytes(CortexYaml.text(entry.getValueNode()));
        if (current != null && (current == 0 || current > bytes)) {
            mapping.getValue().set(mapping.getValue().indexOf(entry), new NodeTuple(entry.getKeyNode(), scalar(limit)));
        }
    }

    /** The host of a target, {@code host:port}, {@code [address]:port} or a host alone. */
    private static String host(String target) {
        if (target.startsWith("[")) {
            int end = target.indexOf(']');
            return end < 0 ? target : target.substring(1, end);
        }
        int colon = target.lastIndexOf(':');
        return colon < 0 || target.indexOf(':') != colon ? target : target.substring(0, colon);
    }

    private static boolean isIpAddress(String host) {
        try {
            InetAddress.ofLiteral(host);
            return true;
        } catch (IllegalArgumentException expected) {
            // The answer for a host name, which no literal address parses as: what the caller asks.
            return false;
        }
    }

    private static ScalarNode scalar(String value) {
        return (ScalarNode) ((MappingNode) CortexYaml.compose("value: " + value)).getValue().getFirst().getValueNode();
    }
}
