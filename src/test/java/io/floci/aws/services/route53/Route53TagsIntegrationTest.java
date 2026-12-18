package io.floci.aws.services.route53;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.NoSuchHealthCheckException;
import software.amazon.awssdk.services.route53.model.NoSuchHostedZoneException;
import software.amazon.awssdk.services.route53.model.Tag;
import software.amazon.awssdk.services.route53.model.TagResourceType;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class Route53TagsIntegrationTest {

    private Route53Client route53;

    @BeforeEach
    void createClient() {
        route53 = AwsTestClients.create(Route53Client.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void closeClient() {
        route53.close();
    }

    @Test
    void changeTagsOfAMissingHostedZoneIsRefused() {
        NoSuchHostedZoneException error = assertThrows(NoSuchHostedZoneException.class,
                () -> route53.changeTagsForResource(r -> r.resourceType(TagResourceType.HOSTEDZONE)
                        .resourceId("ZMISSING")
                        .addTags(Tag.builder().key("a").value("b").build())));

        assertEquals(404, error.statusCode());
        assertEquals("NoSuchHostedZone", error.awsErrorDetails().errorCode());
        assertEquals("No hosted zone found with ID: ZMISSING", error.awsErrorDetails().errorMessage());
    }

    @Test
    void listTagsOfAMissingHostedZoneIsRefused() {
        NoSuchHostedZoneException error = assertThrows(NoSuchHostedZoneException.class,
                () -> route53.listTagsForResource(r -> r.resourceType(TagResourceType.HOSTEDZONE)
                        .resourceId("ZMISSING")));

        assertEquals("No hosted zone found with ID: ZMISSING", error.awsErrorDetails().errorMessage());
    }

    @Test
    void changeTagsOfAMissingHealthCheckIsRefused() {
        NoSuchHealthCheckException error = assertThrows(NoSuchHealthCheckException.class,
                () -> route53.changeTagsForResource(r -> r.resourceType(TagResourceType.HEALTHCHECK)
                        .resourceId("missing-check")
                        .addTags(Tag.builder().key("a").value("b").build())));

        assertEquals(404, error.statusCode());
        assertEquals("No health check found with ID: missing-check", error.awsErrorDetails().errorMessage());
    }

    @Test
    void listTagsOfAMissingHealthCheckIsRefused() {
        assertThrows(NoSuchHealthCheckException.class,
                () -> route53.listTagsForResource(r -> r.resourceType(TagResourceType.HEALTHCHECK)
                        .resourceId("missing-check")));
    }

    @Test
    void tagsOfADeletedHostedZoneAreNoLongerListed() {
        String zoneId = route53.createHostedZone(r -> r.name("tags-" + UUID.randomUUID().toString().substring(0, 8)
                + ".example.com.").callerReference(UUID.randomUUID().toString())).hostedZone().id()
                .replace("/hostedzone/", "");
        try {
            route53.changeTagsForResource(r -> r.resourceType(TagResourceType.HOSTEDZONE).resourceId(zoneId)
                    .addTags(Tag.builder().key("team").value("dns").build()));
            assertEquals("dns", route53.listTagsForResource(r -> r.resourceType(TagResourceType.HOSTEDZONE)
                    .resourceId(zoneId)).resourceTagSet().tags().getFirst().value());
        } finally {
            route53.deleteHostedZone(r -> r.id(zoneId));
        }

        assertThrows(NoSuchHostedZoneException.class,
                () -> route53.listTagsForResource(r -> r.resourceType(TagResourceType.HOSTEDZONE)
                        .resourceId(zoneId)));
    }
}
