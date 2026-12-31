package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.arns.Arn;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.amp.AmpClient;
import software.amazon.awssdk.services.amp.model.CreateScraperResponse;
import software.amazon.awssdk.services.amp.model.DeleteScraperResponse;
import software.amazon.awssdk.services.amp.model.DescribeScraperLoggingConfigurationResponse;
import software.amazon.awssdk.services.amp.model.ResourceNotFoundException;
import software.amazon.awssdk.services.amp.model.ScraperComponent;
import software.amazon.awssdk.services.amp.model.ScraperComponentType;
import software.amazon.awssdk.services.amp.model.ScraperDescription;
import software.amazon.awssdk.services.amp.model.ScraperLoggingConfigurationStatusCode;
import software.amazon.awssdk.services.amp.model.ScraperStatusCode;
import software.amazon.awssdk.services.amp.model.ScraperSummary;
import software.amazon.awssdk.services.amp.model.ValidationException;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Managed Prometheus (AMP) scrapers")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AmpScraperTest {

    private static AmpClient amp;
    private static String alias;
    private static String workspaceId;
    private static String workspaceArn;
    private static String clusterArn;
    private static String scraperId;
    private static String scraperArn;

    @BeforeAll
    static void setup() {
        amp = TestFixtures.ampClient();
        alias = "sdk-test-scraper-" + System.currentTimeMillis();
        workspaceId = amp.createWorkspace(r -> r.alias(alias)).workspaceId();
        workspaceArn = amp.describeWorkspace(r -> r.workspaceId(workspaceId)).workspace().arn();
        // A cluster no account has: the scraper settles CREATION_FAILED without a collector, on any Floci.
        clusterArn = TestFixtures.arn("eks", Arn.fromString(workspaceArn).accountId().orElseThrow(),
                "cluster/" + alias);
    }

    @AfterAll
    static void cleanup() {
        if (amp != null) {
            if (scraperId != null) {
                try {
                    amp.deleteScraper(r -> r.scraperId(scraperId));
                } catch (Exception ignored) {
                    // Cleanup only: the delete test may have removed it already, and a leftover fails no assertion.
                }
            }
            try {
                amp.deleteWorkspace(r -> r.workspaceId(workspaceId));
            } catch (Exception ignored) {
                // Cleanup only: a workspace left behind fails no assertion, and closing the client must still run.
            }
            amp.close();
        }
    }

    @Test
    @Order(1)
    void defaultScraperConfigurationIsYaml() {
        String configuration = amp.getDefaultScraperConfiguration(r -> { }).configuration().asUtf8String();

        assertThat(configuration).startsWith("global:").contains("scrape_configs:");
    }

    @Test
    @Order(2)
    void createScraper() {
        SdkBytes configuration = amp.getDefaultScraperConfiguration(r -> { }).configuration();

        CreateScraperResponse response = amp.createScraper(r -> r
                .alias(alias)
                .scrapeConfiguration(c -> c.configurationBlob(configuration))
                .source(s -> s.eksConfiguration(e -> e.clusterArn(clusterArn).subnetIds("subnet-12345678")))
                .destination(d -> d.ampConfiguration(a -> a.workspaceArn(workspaceArn)))
                .tags(Map.of("team", "metrics")));

        scraperId = response.scraperId();
        scraperArn = response.arn();
        assertThat(scraperId).startsWith("s-");
        assertThat(scraperArn).endsWith(":scraper/" + scraperId);
        assertThat(response.status().statusCode()).isEqualTo(ScraperStatusCode.CREATING);
        assertThat(response.tags()).containsEntry("team", "metrics");
    }

    @Test
    @Order(3)
    void aScraperOfAMissingClusterFailsTheActiveWaiterWithItsReason() {
        // The waiter's failure acceptor is CREATION_FAILED, as the provider's create waits on it.
        assertThatThrownBy(() -> amp.waiter().waitUntilScraperActive(r -> r.scraperId(scraperId)))
                .isInstanceOf(SdkClientException.class);

        ScraperDescription described = amp.describeScraper(r -> r.scraperId(scraperId)).scraper();
        assertThat(described.status().statusCode()).isEqualTo(ScraperStatusCode.CREATION_FAILED);
        assertThat(described.statusReason()).contains(clusterArn).endsWith("does not exist.");
        assertThat(described.alias()).isEqualTo(alias);
        assertThat(Arn.fromString(described.roleArn()).resourceAsString()).startsWith(
                "role/aws-service-role/scraper.aps.amazonaws.com/AWSServiceRoleForAmazonPrometheusScraper_");
        assertThat(described.source().eksConfiguration().clusterArn()).isEqualTo(clusterArn);
        assertThat(described.destination().ampConfiguration().workspaceArn()).isEqualTo(workspaceArn);
        assertThat(described.scrapeConfiguration().configurationBlob().asUtf8String()).startsWith("global:");
        assertThat(described.createdAt()).isNotNull();
        assertThat(described.lastModifiedAt()).isNotNull();
    }

    @Test
    @Order(4)
    void listScrapersByFilters() {
        List<ScraperSummary> byAlias = amp.listScrapers(r -> r.filters(Map.of("alias", List.of(alias))))
                .scrapers();
        assertThat(byAlias).extracting(ScraperSummary::scraperId).containsExactly(scraperId);

        List<ScraperSummary> active = amp.listScrapers(r -> r.filters(Map.of("alias", List.of(alias),
                "status", List.of("ACTIVE")))).scrapers();
        assertThat(active).isEmpty();

        assertThatThrownBy(() -> amp.listScrapers(r -> r.maxResults(0)))
                .isInstanceOf(ValidationException.class);
    }

    @Test
    @Order(5)
    void scraperLoggingConfigurationLifecycle() {
        String logGroupArn = createLogGroup("/aws/vendedlogs/" + alias);

        assertThat(amp.updateScraperLoggingConfiguration(r -> r.scraperId(scraperId)
                        .loggingDestination(d -> d.cloudWatchLogs(c -> c.logGroupArn(logGroupArn)))
                        .scraperComponents(ScraperComponent.builder().type(ScraperComponentType.COLLECTOR).build()))
                .status().statusCode()).isEqualTo(ScraperLoggingConfigurationStatusCode.ACTIVE);

        DescribeScraperLoggingConfigurationResponse described = amp.describeScraperLoggingConfiguration(r -> r
                .scraperId(scraperId));
        assertThat(described.scraperId()).isEqualTo(scraperId);
        assertThat(described.loggingDestination().cloudWatchLogs().logGroupArn()).isEqualTo(logGroupArn);
        assertThat(described.scraperComponents()).extracting(ScraperComponent::type)
                .containsExactly(ScraperComponentType.COLLECTOR);
        assertThat(described.modifiedAt()).isNotNull();

        amp.deleteScraperLoggingConfiguration(r -> r.scraperId(scraperId));
        assertThatThrownBy(() -> amp.describeScraperLoggingConfiguration(r -> r.scraperId(scraperId)))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    @Order(6)
    void tagScraperRoundTrip() {
        amp.tagResource(r -> r.resourceArn(scraperArn).tags(Map.of("env", "test")));
        amp.untagResource(r -> r.resourceArn(scraperArn).tagKeys("team"));

        assertThat(amp.listTagsForResource(r -> r.resourceArn(scraperArn)).tags())
                .containsExactlyEntriesOf(Map.of("env", "test"));
    }

    @Test
    @Order(7)
    void deleteScraperThenTheDeletedWaiterSucceeds() {
        DeleteScraperResponse response = amp.deleteScraper(r -> r.scraperId(scraperId));
        assertThat(response.scraperId()).isEqualTo(scraperId);
        assertThat(response.status().statusCode()).isEqualTo(ScraperStatusCode.DELETING);

        // The waiter's success acceptor is ResourceNotFoundException, which the provider's delete waits on.
        amp.waiter().waitUntilScraperDeleted(r -> r.scraperId(scraperId));
        assertThatThrownBy(() -> amp.describeScraper(r -> r.scraperId(scraperId)))
                .isInstanceOf(ResourceNotFoundException.class);
        scraperId = null;
    }

    /** Creates the log group and returns its ARN as DescribeLogGroups gives it. */
    private static String createLogGroup(String name) {
        try (CloudWatchLogsClient logs = TestFixtures.cloudWatchLogsClient()) {
            logs.createLogGroup(r -> r.logGroupName(name));
            return logs.describeLogGroups(r -> r.logGroupNamePrefix(name)).logGroups().get(0).arn();
        }
    }
}
