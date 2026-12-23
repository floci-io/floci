package io.floci.aws.services.aps;

import io.floci.aws.services.opensearch.OpenSearchService;
import io.floci.aws.services.opensearch.model.Domain;

import java.util.List;
import java.util.Optional;

/**
 * A scraper's managed OpenSearch exporter ({@code exporters[].openSearchConfiguration}), which AWS runs for the scraper
 * as the user guide's "Set up managed Prometheus collectors for Amazon OpenSearch Service" describes. Floci runs the
 * open-source elasticsearch_exporter ({@code floci.services.aps.opensearch-exporter-image}), whose metrics are the
 * guide's once {@link ManagedExporter.Kind#OPENSEARCH} renames their {@code elasticsearch_} prefix
 * {@code opensearch_}, against the domain's node.
 */
final class OpenSearchExporter {

    /** The port the domain's node serves OpenSearch's REST API on, in its container. */
    static final int DOMAIN_PORT = 9200;

    private OpenSearchExporter() {
    }

    /**
     * Why the exporter cannot collect from {@code domain}, the one {@code domainArn} names in the scraper's account, or
     * empty when there is none: it does not exist, or it has no VPC access, as "Managed collectors support only
     * OpenSearch Service domains that have VPC access. Domains with public access are not supported". A domain running
     * the Security plugin takes only signed or authenticated requests, which Floci does not make for it yet.
     */
    static Optional<String> unmetPrerequisite(String domainArn, Domain domain) {
        if (domain == null) {
            return unmet(domainArn, "does not exist.");
        }
        if (domain.getVpcOptions() == null) {
            return unmet(domainArn, "has public access; managed collectors support only OpenSearch Service domains "
                    + "that have VPC access.");
        }
        if (OpenSearchService.runsSecurityPlugin(domain)) {
            return unmet(domainArn, "has fine-grained access control: Floci does not sign the managed OpenSearch "
                    + "exporter's requests yet.");
        }
        return Optional.empty();
    }

    /**
     * The exporter's arguments: the domain's node at {@code address}, and the collectors whose metrics the guide lists:
     * cluster health and nodes, every node, the indices with their settings and shards, and the cluster settings.
     */
    static List<String> command(String address) {
        return List.of("--es.uri=http://" + address + ":" + DOMAIN_PORT, "--es.all", "--es.indices",
                "--es.indices_settings", "--es.shards", "--collector.clustersettings");
    }

    private static Optional<String> unmet(String domainArn, String why) {
        return Optional.of("The Amazon OpenSearch Service domain " + domainArn + " " + why);
    }
}
