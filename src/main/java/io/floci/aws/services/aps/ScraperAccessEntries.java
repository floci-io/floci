package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.eks.EksAccessEntryService;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;

/**
 * The access entry AMP makes for a scraper's service-linked role on the Amazon EKS cluster it scrapes. The AMP user
 * guide's "Configure Amazon EKS for scraper access with access entries" says a scraper created for a cluster whose
 * authentication mode is one it names gets an access entry giving it access to the cluster, and the role's managed
 * policy lets it delete its own role's entry in its account once it is no longer used, which a delete does here. The
 * modes are the guide's, vendored in {@value #RESOURCE} by {@code tools/aws/regen_aps_eks_access_entry.py}.
 *
 * <p>The file also holds the access entry policy the guide prints. Floci's EKS applies no access entry's permissions in
 * the cluster yet, so the entry gives the scraper's role nothing it lacked, and the policy is not read.
 */
@ApplicationScoped
class ScraperAccessEntries {

    static final String RESOURCE = "aws/aps-eks-access-entry.json";

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    private final EksService eks;
    private final EksAccessEntryService entries;

    @Inject
    ScraperAccessEntries(EksService eks, EksAccessEntryService entries) {
        this.eks = eks;
        this.entries = entries;
    }

    /** The authentication modes the guide names: a cluster in one of them gets the scraper's entry. */
    static List<String> authenticationModes() {
        return Modes.NAMES;
    }

    /**
     * Makes the entry of {@code scraper}'s role on the EKS cluster it scrapes, when the cluster's authentication mode is
     * one the guide names. Nothing for a scraper of another source, or of a cluster that is gone.
     */
    void grant(String accountId, String region, Scraper scraper) {
        cluster(accountId, region, scraper)
                .filter(cluster -> cluster.getAccessConfig() != null
                        && Modes.NAMES.contains(cluster.getAccessConfig().authenticationMode()))
                .ifPresent(cluster -> eks.ensureServiceLinkedRoleEntry(accountId, cluster, scraper.getRoleArn()));
    }

    /** Deletes the entry of {@code scraper}'s role on the EKS cluster it scrapes, when it has one. */
    void revoke(String accountId, String region, Scraper scraper) {
        cluster(accountId, region, scraper).ifPresent(cluster -> entries.deleteIfPresent(cluster, scraper.getRoleArn()));
    }

    private Optional<Cluster> cluster(String accountId, String region, Scraper scraper) {
        if (scraper.getRoleArn() == null || scraper.getSource() == null) {
            return Optional.empty();
        }
        JsonNode source = JSON.readTree(scraper.getSource()).path("eksConfiguration");
        if (!source.isObject()) {
            return Optional.empty();
        }
        return ScraperCollectorManager.cluster(eks, accountId, region, source.path("clusterArn").asString());
    }

    private static final class Modes {
        static final List<String> NAMES = load();

        private static List<String> load() {
            try (InputStream in = ScraperAccessEntries.class.getClassLoader().getResourceAsStream(RESOURCE)) {
                if (in == null) {
                    throw new IllegalStateException(RESOURCE + " is missing from the classpath");
                }
                List<String> modes = JSON.readTree(in).path("authenticationModes").valueStream()
                        .map(JsonNode::asString).toList();
                if (modes.isEmpty()) {
                    throw new IllegalStateException(RESOURCE + " names no authentication mode");
                }
                return modes;
            } catch (IOException e) {
                throw new IllegalStateException("Could not read " + RESOURCE, e);
            }
        }
    }
}
