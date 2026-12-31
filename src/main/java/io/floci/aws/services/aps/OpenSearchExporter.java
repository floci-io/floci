package io.floci.aws.services.aps;

import io.floci.aws.services.opensearch.model.Domain;

import java.util.List;
import java.util.Optional;

/**
 * A scraper's managed OpenSearch exporter ({@code exporters[].openSearchConfiguration}), which AWS runs for the scraper
 * as the user guide's "Set up managed Prometheus collectors for Amazon OpenSearch Service" describes. Floci runs the
 * open-source elasticsearch_exporter ({@code floci.services.aps.opensearch-exporter-image}), whose metrics are the
 * guide's once {@link ManagedExporter.Kind#OPENSEARCH} renames their {@code elasticsearch_} prefix
 * {@code opensearch_}, against the domain's node.
 *
 * <p>The exporter signs nothing and sends no credentials, as the collector AWS runs is given none: the guide asks only
 * for VPC access and a security group open to it on 443, and the OpenSearch Service developer guide's "About access
 * policies on VPC domains" has such a domain accept "unsigned HTTP requests from any traffic that the security group
 * permits" under an open access policy. With fine-grained access control a request "must be signed with valid
 * credentials", so the Security plugin of such a domain answers the exporter {@code 401}, and none of the domain's
 * metrics are collected.
 */
final class OpenSearchExporter {

    /** The port the domain's node serves OpenSearch's REST API on, in its container. */
    static final int DOMAIN_PORT = 9200;

    private OpenSearchExporter() {
    }

    /**
     * Why the exporter cannot collect from {@code domain}, the one {@code domainArn} names in the scraper's account, or
     * empty when there is none: it does not exist, or it has no VPC access, as "Managed collectors support only
     * OpenSearch Service domains that have VPC access. Domains with public access are not supported".
     */
    static Optional<String> unmetPrerequisite(String domainArn, Domain domain) {
        if (domain == null) {
            return unmet(domainArn, "does not exist.");
        }
        if (domain.getVpcOptions() == null) {
            return unmet(domainArn, "has public access; managed collectors support only OpenSearch Service domains "
                    + "that have VPC access.");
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
