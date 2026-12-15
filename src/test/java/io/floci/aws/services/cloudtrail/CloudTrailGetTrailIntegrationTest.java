package io.floci.aws.services.cloudtrail;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudtrail.CloudTrailClient;
import software.amazon.awssdk.services.cloudtrail.model.CreateTrailResponse;
import software.amazon.awssdk.services.cloudtrail.model.InvalidTrailNameException;
import software.amazon.awssdk.services.cloudtrail.model.Trail;
import software.amazon.awssdk.services.cloudtrail.model.TrailNotFoundException;

import java.net.URI;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code GetTrail} answers one trail's settings under {@code Trail}: the trail a name gives in the
 * caller's Region, or the one an ARN gives in any Region of the caller's account. Each test runs
 * in its own account.
 */
@QuarkusTest
class CloudTrailGetTrailIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void getTrailByNameReturnsTheSettingsTheTrailWasCreatedWith() {
        String name = trailName();
        try (CloudTrailClient cloudTrail = cloudTrail(newAccount(), Region.US_EAST_1)) {
            CreateTrailResponse created = cloudTrail.createTrail(r -> r.name(name).s3BucketName("logs-" + name)
                    .s3KeyPrefix("audit").isMultiRegionTrail(true).enableLogFileValidation(true));

            Trail trail = cloudTrail.getTrail(r -> r.name(name)).trail();

            assertEquals(name, trail.name());
            assertEquals(created.trailARN(), trail.trailARN());
            assertEquals("logs-" + name, trail.s3BucketName());
            assertEquals("audit", trail.s3KeyPrefix());
            assertEquals("us-east-1", trail.homeRegion());
            assertTrue(trail.includeGlobalServiceEvents());
            assertTrue(trail.isMultiRegionTrail());
            assertTrue(trail.logFileValidationEnabled());
            assertFalse(trail.isOrganizationTrail());
            assertNull(trail.kmsKeyId());
        }
    }

    @Test
    void getTrailMatchesWhatDescribeTrailsReturnsForTheTrail() {
        String name = trailName();
        try (CloudTrailClient cloudTrail = cloudTrail(newAccount(), Region.US_EAST_1)) {
            cloudTrail.createTrail(r -> r.name(name).s3BucketName("logs-" + name));

            Trail described = cloudTrail.describeTrails(r -> r.trailNameList(name)).trailList().getFirst();

            assertEquals(described, cloudTrail.getTrail(r -> r.name(name)).trail());
        }
    }

    @Test
    void getTrailByArnReachesATrailInAnotherRegionButANameDoesNot() {
        String account = newAccount();
        String name = trailName();
        String arn;
        try (CloudTrailClient home = cloudTrail(account, Region.EU_WEST_1)) {
            arn = home.createTrail(r -> r.name(name).s3BucketName("logs-" + name)).trailARN();
        }

        try (CloudTrailClient elsewhere = cloudTrail(account, Region.US_EAST_1)) {
            Trail trail = elsewhere.getTrail(r -> r.name(arn)).trail();
            assertEquals(name, trail.name());
            assertEquals("eu-west-1", trail.homeRegion());

            assertThrows(TrailNotFoundException.class, () -> elsewhere.getTrail(r -> r.name(name)));
        }
    }

    @Test
    void getTrailFollowsUpdateTrailAndDeleteTrail() {
        String name = trailName();
        try (CloudTrailClient cloudTrail = cloudTrail(newAccount(), Region.US_EAST_1)) {
            cloudTrail.createTrail(r -> r.name(name).s3BucketName("logs-" + name));

            cloudTrail.updateTrail(r -> r.name(name).s3BucketName("moved-" + name).includeGlobalServiceEvents(false));
            Trail updated = cloudTrail.getTrail(r -> r.name(name)).trail();
            assertEquals("moved-" + name, updated.s3BucketName());
            assertFalse(updated.includeGlobalServiceEvents());

            cloudTrail.deleteTrail(r -> r.name(name));
            assertThrows(TrailNotFoundException.class, () -> cloudTrail.getTrail(r -> r.name(name)));
        }
    }

    @Test
    void getTrailDoesNotAnswerAnotherAccountsTrail() {
        String name = trailName();
        String arn;
        try (CloudTrailClient owner = cloudTrail(newAccount(), Region.US_EAST_1)) {
            arn = owner.createTrail(r -> r.name(name).s3BucketName("logs-" + name)).trailARN();
        }

        try (CloudTrailClient other = cloudTrail(newAccount(), Region.US_EAST_1)) {
            assertThrows(TrailNotFoundException.class, () -> other.getTrail(r -> r.name(name)));
            assertThrows(TrailNotFoundException.class, () -> other.getTrail(r -> r.name(arn)));
        }
    }

    @Test
    void getTrailWithoutANameIsRefusedEvenWhenATrailIsCalledNull() {
        try (CloudTrailClient cloudTrail = cloudTrail(newAccount(), Region.US_EAST_1)) {
            cloudTrail.createTrail(r -> r.name("null").s3BucketName("logs-null"));

            assertThrows(InvalidTrailNameException.class, () -> cloudTrail.getTrail(r -> { }));
            assertThrows(InvalidTrailNameException.class, () -> cloudTrail.getTrail(r -> r.name("")));
            assertEquals("null", cloudTrail.getTrail(r -> r.name("null")).trail().name());
        }
    }

    private CloudTrailClient cloudTrail(String account, Region region) {
        return AwsTestClients.create(CloudTrailClient.builder(), account, region, endpoint);
    }

    private static String trailName() {
        return "get-trail-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String newAccount() {
        return String.valueOf(ThreadLocalRandom.current().nextLong(100_000_000_000L, 1_000_000_000_000L));
    }
}
