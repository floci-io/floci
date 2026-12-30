package io.floci.aws.services.aps;

import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.eks.EksAccessEntryService;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.AccessConfig;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.KubernetesPolicyRule;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ScraperAccessEntriesTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String CLUSTER = "arn:aws:eks:us-east-1:000000000000:cluster/metrics";
    private static final String ROLE = "arn:aws:iam::000000000000:role/aws-service-role/scraper.aps.amazonaws.com/"
            + "AWSServiceRoleForAmazonPrometheusScraper_1234abcd-56ef-7";

    private final EksService eks = mock(EksService.class);
    private final EksAccessEntryService entries = mock(EksAccessEntryService.class);
    private final ScraperAccessEntries accessEntries = new ScraperAccessEntries(eks, entries);

    @Test
    void aClusterInAModeTheGuideNamesGetsTheEntryOfTheScrapersRole() {
        assertFalse(ScraperAccessEntries.authenticationModes().isEmpty());
        for (String mode : ScraperAccessEntries.authenticationModes()) {
            Cluster cluster = cluster(new AccessConfig(mode, false));

            accessEntries.grant(ACCOUNT, REGION, scraper("{\"eksConfiguration\": {\"clusterArn\": \"" + CLUSTER
                    + "\"}}"));

            verify(eks).ensureServiceLinkedRoleEntry(ACCOUNT, cluster, ROLE, ScraperAccessEntries.rules());
        }
    }

    // Catches: a key of the guide's rules read under another name, which leaves a rule allowing nothing, or a rule of
    // the policy the guide prints dropped.
    @Test
    void theEntryCarriesTheRulesOfTheAccessEntryPolicyTheGuidePrints() {
        List<KubernetesPolicyRule> rules = ScraperAccessEntries.rules();

        assertEquals(4, rules.size());
        assertTrue(rules.contains(new KubernetesPolicyRule(null, null, List.of("get"), List.of("/metrics"))));
        assertTrue(rules.contains(new KubernetesPolicyRule(List.of("metrics.eks.amazonaws.com"),
                List.of("kcm/metrics", "ksh/metrics"), List.of("get"), null)));
        assertTrue(rules.stream().anyMatch(rule -> rule.apiGroups().equals(List.of(""))
                && rule.resources().contains("nodes/metrics") && rule.verbs().equals(List.of("get", "list", "watch"))));
    }

    @Test
    void aClusterInAModeTheGuideDoesNotNameGetsNoEntry() {
        // The mode EKS has besides the guide's: the aws-auth ConfigMap alone, which the guide's manual setup is for.
        cluster(new AccessConfig("CONFIG_MAP", true));
        accessEntries.grant(ACCOUNT, REGION, scraper("{\"eksConfiguration\": {\"clusterArn\": \"" + CLUSTER + "\"}}"));
        cluster(null);
        accessEntries.grant(ACCOUNT, REGION, scraper("{\"eksConfiguration\": {\"clusterArn\": \"" + CLUSTER + "\"}}"));

        verify(eks, never()).ensureServiceLinkedRoleEntry(any(), any(), any(), any());
    }

    @Test
    void aDeleteRemovesTheEntryOfTheScrapersRoleOnItsCluster() {
        Cluster cluster = cluster(new AccessConfig("CONFIG_MAP", true));

        accessEntries.revoke(ACCOUNT, REGION, scraper("{\"eksConfiguration\": {\"clusterArn\": \"" + CLUSTER + "\"}}"));

        verify(entries).deleteIfPresent(cluster, ROLE);
    }

    @Test
    void aScraperOfAnotherSourceOrOfAClusterThatIsGoneOrNotItsAccountsHasNoEntry() {
        for (String source : new String[] {
                "{\"vpcConfiguration\": {\"subnetIds\": [\"subnet-1\"]}}",
                "{\"eksConfiguration\": {\"clusterArn\": \"" + CLUSTER + "\"}}",
                "{\"eksConfiguration\": {\"clusterArn\": \"arn:aws:eks:us-east-1:111111111111:cluster/metrics\"}}"}) {
            accessEntries.grant(ACCOUNT, REGION, scraper(source));
            accessEntries.revoke(ACCOUNT, REGION, scraper(source));
        }

        verify(eks, never()).ensureServiceLinkedRoleEntry(any(), any(), any(), any());
        verifyNoInteractions(entries);
    }

    private Cluster cluster(AccessConfig accessConfig) {
        Cluster cluster = new Cluster();
        cluster.setName("metrics");
        cluster.setArn(CLUSTER);
        cluster.setAccessConfig(accessConfig);
        when(eks.findAuthenticationCluster(ACCOUNT, REGION, "metrics")).thenReturn(Optional.of(cluster));
        return cluster;
    }

    private static Scraper scraper(String source) {
        Scraper scraper = new Scraper();
        scraper.setRoleArn(ROLE);
        scraper.setSource(source);
        return scraper;
    }
}
