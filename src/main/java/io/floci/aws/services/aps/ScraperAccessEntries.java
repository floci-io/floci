package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.eks.EksAccessEntryService;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.KubernetesPolicyRule;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

/**
 * The access entry AMP makes for a scraper's service-linked role on the Amazon EKS cluster it scrapes. The AMP user
 * guide's "Configure Amazon EKS for scraper access with access entries" says a scraper created for a cluster whose
 * authentication mode is one it names gets an access entry giving it access to the cluster, and the role's managed
 * policy lets it delete its own role's entry in its account once it is no longer used, which a delete does here. The
 * modes are the guide's, vendored in {@value #RESOURCE} by {@code tools/aws/regen_aps_eks_access_entry.py}.
 *
 * <p>The file also holds the access entry policy the guide prints, which AMP generates for the scraper ("When you
 * create a scraper and let Amazon Managed Service for Prometheus generate an access entry policy for you, it generates
 * the following policy"). Its rules of effect {@code allow} go with the entry, and the cluster's authorization webhook
 * allows the scraper's requests on them where its access entries apply.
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
        return Loaded.MODES;
    }

    /** The Kubernetes rules of the access entry policy the guide prints, those of effect {@code allow}. */
    static List<KubernetesPolicyRule> rules() {
        return Loaded.RULES;
    }

    /**
     * Makes the entry of {@code scraper}'s role on the EKS cluster it scrapes, when the cluster's authentication mode is
     * one the guide names. Nothing for a scraper of another source, or of a cluster that is gone.
     */
    void grant(String accountId, String region, Scraper scraper) {
        cluster(accountId, region, scraper)
                .filter(cluster -> cluster.getAccessConfig() != null
                        && Loaded.MODES.contains(cluster.getAccessConfig().authenticationMode()))
                .ifPresent(cluster -> eks.ensureServiceLinkedRoleEntry(accountId, cluster, scraper.getRoleArn(),
                        Loaded.RULES));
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

    private static final class Loaded {
        static final List<String> MODES;
        static final List<KubernetesPolicyRule> RULES;

        static {
            JsonNode document = VendoredResources.read(RESOURCE, "AMP access entry", JSON::readTree);
            MODES = document.path("authenticationModes").valueStream().map(JsonNode::asString).toList();
            if (MODES.isEmpty()) {
                throw new IllegalStateException(RESOURCE + " names no authentication mode");
            }
            RULES = document.path("accessEntryPolicy").path("rules").valueStream()
                    .filter(rule -> "allow".equals(rule.path("effect").asString()))
                    // A rule is keyed as RBAC's PolicyRule, as an EKS access policy's row is.
                    .map(rule -> JSON.treeToValue(rule, KubernetesPolicyRule.class))
                    .toList();
            if (RULES.isEmpty()) {
                throw new IllegalStateException(RESOURCE + " gives the access entry policy no rule");
            }
        }
    }
}
