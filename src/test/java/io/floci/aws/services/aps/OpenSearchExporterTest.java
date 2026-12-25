package io.floci.aws.services.aps;

import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.VpcOptions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OpenSearchExporterTest {

    private static final String DOMAIN = "arn:aws:es:us-west-2:000000000000:domain/logs";

    // Catches: a scraper running for a domain its exporter cannot reach as AWS's does: a missing one, or one with
    // public access, which "are not supported".
    @Test
    void aDomainTheExporterCannotCollectFromIsRefusedWithWhy() {
        Domain open = vpcDomain();
        open.setVpcOptions(null);

        assertEquals(Optional.of("The Amazon OpenSearch Service domain " + DOMAIN + " does not exist."),
                OpenSearchExporter.unmetPrerequisite(DOMAIN, null));
        assertEquals(Optional.of("The Amazon OpenSearch Service domain " + DOMAIN + " has public access; managed "
                        + "collectors support only OpenSearch Service domains that have VPC access."),
                OpenSearchExporter.unmetPrerequisite(DOMAIN, open));
        assertEquals(Optional.empty(), OpenSearchExporter.unmetPrerequisite(DOMAIN, vpcDomain()));
    }

    // Catches: a scraper failed for a domain with fine-grained access control, running or starting while its image
    // downloads. AWS's collector has only network prerequisites, so it reads such a domain unsigned as any other, and
    // the domain's Security plugin refuses it.
    @Test
    void aDomainWithFineGrainedAccessControlIsCollectedFromAsAnyOther() {
        Domain running = vpcDomain();
        running.setSecurityPluginEnabled(true);
        Domain starting = vpcDomain();
        starting.setEngineVersion("OpenSearch_2.19");
        starting.setSecurityPluginMasterUser("admin");
        starting.setMasterUserPasswordHash("$2y$12$hash");

        assertEquals(Optional.empty(), OpenSearchExporter.unmetPrerequisite(DOMAIN, running));
        assertEquals(Optional.empty(), OpenSearchExporter.unmetPrerequisite(DOMAIN, starting));
    }

    // Catches: a collector left out, whose metrics the guide lists: the indices', their settings' and shards', or the
    // cluster settings'; or credentials in the domain's address, which AWS gives its collector none of.
    @Test
    void theExporterReadsTheDomainsNodeWithEveryCollectorTheGuideListsMetricsOf() {
        assertEquals(List.of("--es.uri=http://172.17.0.5:9200", "--es.all", "--es.indices", "--es.indices_settings",
                "--es.shards", "--collector.clustersettings"), OpenSearchExporter.command("172.17.0.5"));
    }

    private static Domain vpcDomain() {
        Domain domain = new Domain();
        domain.setVpcOptions(new VpcOptions());
        return domain;
    }
}
