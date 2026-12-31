package io.floci.aws.services.iam;

import io.floci.aws.testing.AccessKeyUploads;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKeyLastUsed;
import software.amazon.awssdk.services.iam.model.GetAccessKeyLastUsedResponse;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sts.StsClient;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request signed with an access key is recorded as the key's last use, which GetAccessKeyLastUsed and the
 * credential report answer from, as the IAM API reference ({@code AccessKeyLastUsed}) and the IAM User Guide's
 * credential report page document them.
 *
 * <p>Each test runs in an account of its own, signed for by its 12-digit account-root key, so the credential report
 * it generates is the first of that account: IAM reuses a report generated within the past four hours. Uses are
 * stamped on the service's clock, which the tests' {@code MutableClock} replaces.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AccessKeyLastUsedIntegrationTest {

    @Inject
    Clock clock;

    private static final String ALLOW_CALLS = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":[\"sqs:ListQueues\",\"s3:ListAllMyBuckets\",\"s3:PutObject\"],\"Resource\":\"*\"}]}";

    @Test
    void aKeyNeverUsedReadsAsNeverUsed() {
        String account = account();
        try (IamClient admin = admin(account)) {
            Key key = userWithKeys(admin, null, 1).getFirst();

            GetAccessKeyLastUsedResponse answer = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.id()));

            assertEquals(key.user(), answer.userName());
            assertNull(answer.accessKeyLastUsed().lastUsedDate());
            assertEquals("N/A", answer.accessKeyLastUsed().serviceName());
            assertEquals("N/A", answer.accessKeyLastUsed().region());
            Map<String, String> row = reportRow(admin, key.user());
            assertEquals("N/A", row.get("access_key_1_last_used_date"));
            assertEquals("N/A", row.get("access_key_1_last_used_region"));
            assertEquals("N/A", row.get("access_key_1_last_used_service"));
        }
    }

    @Test
    void aSignedCallIsRecordedWithItsServiceNamespaceAndRegion() {
        String account = account();
        try (IamClient admin = admin(account)) {
            List<Key> keys = userWithKeys(admin, ALLOW_CALLS, 2);
            Key second = keys.get(1);
            Instant before = clock.instant().truncatedTo(ChronoUnit.SECONDS);
            try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), second.id(), second.secret(),
                    Region.EU_WEST_1)) {
                sqs.listQueues();
            }
            Instant after = clock.instant();

            AccessKeyLastUsed used = admin.getAccessKeyLastUsed(r -> r.accessKeyId(second.id())).accessKeyLastUsed();
            assertBetween(before, used.lastUsedDate(), after);
            assertEquals("sqs", used.serviceName());
            assertEquals("eu-west-1", used.region());
            assertNull(admin.getAccessKeyLastUsed(r -> r.accessKeyId(keys.getFirst().id()))
                    .accessKeyLastUsed().lastUsedDate());

            Map<String, String> row = reportRow(admin, second.user());
            assertEquals("N/A", row.get("access_key_1_last_used_date"));
            assertEquals("N/A", row.get("access_key_1_last_used_region"));
            assertEquals("N/A", row.get("access_key_1_last_used_service"));
            assertBetween(before, OffsetDateTime.parse(row.get("access_key_2_last_used_date")).toInstant(), after);
            assertEquals("eu-west-1", row.get("access_key_2_last_used_region"));
            assertEquals("sqs", row.get("access_key_2_last_used_service"));
        }
    }

    @Test
    void onlyTheFirstUseInAFifteenMinuteSpanIsRecorded() {
        String account = account();
        try (IamClient admin = admin(account)) {
            Key key = userWithKeys(admin, ALLOW_CALLS, 1).getFirst();
            try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), key.id(), key.secret(), Region.EU_WEST_1);
                 StsClient sts = AwsTestClients.create(StsClient.builder(), key.id(), key.secret(),
                         Region.US_WEST_2)) {
                sqs.listQueues();
                Instant first = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.id()))
                        .accessKeyLastUsed().lastUsedDate();
                sts.getCallerIdentity();

                AccessKeyLastUsed used = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.id()))
                        .accessKeyLastUsed();
                assertEquals(first, used.lastUsedDate());
                assertEquals("sqs", used.serviceName());
                assertEquals("eu-west-1", used.region());
            }
        }
    }

    @Test
    void aCallTheKeysPoliciesRefuseIsStillAUse() {
        String account = account();
        try (IamClient admin = admin(account)) {
            Key key = userWithKeys(admin, null, 1).getFirst();
            try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), key.id(), key.secret(),
                    Region.EU_WEST_1)) {
                AwsServiceException refused = assertThrows(AwsServiceException.class, sqs::listQueues);
                assertTrue(refused.awsErrorDetails().errorCode().startsWith("AccessDenied"),
                        refused.awsErrorDetails().errorCode());
            }

            AccessKeyLastUsed used = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.id())).accessKeyLastUsed();
            assertNotNull(used.lastUsedDate());
            assertEquals("sqs", used.serviceName());
        }
    }

    @Test
    void anInactiveKeysRefusedCallIsNoUse() {
        String account = account();
        try (IamClient admin = admin(account)) {
            Key key = userWithKeys(admin, ALLOW_CALLS, 1).getFirst();
            admin.updateAccessKey(r -> r.userName(key.user()).accessKeyId(key.id()).status("Inactive"));
            try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), key.id(), key.secret(),
                    Region.EU_WEST_1)) {
                assertThrows(AwsServiceException.class, sqs::listQueues);
            }

            AccessKeyLastUsed used = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.id())).accessKeyLastUsed();
            assertNull(used.lastUsedDate());
            assertEquals("N/A", used.serviceName());
        }
    }

    @Test
    void theCredentialReportLeavesOutTheRegionOfAnS3Use() {
        String account = account();
        try (IamClient admin = admin(account)) {
            Key key = userWithKeys(admin, ALLOW_CALLS, 1).getFirst();
            try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), key.id(), key.secret(),
                    Region.EU_WEST_1)) {
                s3.listBuckets();
            }

            AccessKeyLastUsed used = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.id())).accessKeyLastUsed();
            assertEquals("s3", used.serviceName());
            assertEquals("eu-west-1", used.region());
            Map<String, String> row = reportRow(admin, key.user());
            assertFalse("N/A".equals(row.get("access_key_1_last_used_date")));
            assertEquals("N/A", row.get("access_key_1_last_used_region"));
            assertEquals("s3", row.get("access_key_1_last_used_service"));
        }
    }

    @Test
    void aBrowserPreflightToAPresignedUrlIsNoUse() {
        String account = account();
        try (IamClient admin = admin(account)) {
            Key key = userWithKeys(admin, ALLOW_CALLS, 1).getFirst();
            URI url = AccessKeyUploads.presignedPut(key.id(), key.secret(), bucket(account), "preflighted.txt");

            AccessKeyUploads.preflight(url, "PUT");

            AccessKeyLastUsed unused = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.id())).accessKeyLastUsed();
            assertNull(unused.lastUsedDate());
            assertEquals("N/A", unused.serviceName());
        }
    }

    /**
     * In the default account, signed for by the {@code test} credential: a POST names its credential in its form only,
     * so S3 finds its bucket in the account of a request naming none.
     */
    @Test
    void aPresignedPostUploadIsAUse() {
        String account = "test";
        try (IamClient admin = admin(account)) {
            Key key = userWithKeys(admin, ALLOW_CALLS, 1).getFirst();
            Instant before = clock.instant().truncatedTo(ChronoUnit.SECONDS);

            AccessKeyUploads.postUpload(bucket(account), "posted.txt", key.id(), key.secret())
                    .then().statusCode(204);

            AccessKeyLastUsed used = admin.getAccessKeyLastUsed(r -> r.accessKeyId(key.id())).accessKeyLastUsed();
            assertBetween(before, used.lastUsedDate(), clock.instant());
            assertEquals("s3", used.serviceName());
            assertEquals("us-east-1", used.region());
        }
    }

    private record Key(String user, String id, String secret) {}

    private static List<Key> userWithKeys(IamClient admin, String policy, int count) {
        String user = "last-used-" + UUID.randomUUID().toString().substring(0, 8);
        admin.createUser(r -> r.userName(user));
        if (policy != null) {
            admin.putUserPolicy(r -> r.userName(user).policyName("calls").policyDocument(policy));
        }
        return IntStream.range(0, count)
                .mapToObj(i -> admin.createAccessKey(r -> r.userName(user)).accessKey())
                .map(created -> new Key(user, created.accessKeyId(), created.secretAccessKey()))
                .toList();
    }

    private static Map<String, String> reportRow(IamClient admin, String user) {
        admin.generateCredentialReport();
        List<String> lines = admin.getCredentialReport().content().asUtf8String().lines().toList();
        List<String> columns = Arrays.asList(lines.getFirst().split(",", -1));
        String row = lines.stream().filter(line -> line.startsWith(user + ",")).findFirst()
                .orElseThrow(() -> new AssertionError("no row for " + user + " in " + lines));
        List<String> cells = Arrays.asList(row.split(",", -1));
        return columns.stream().collect(Collectors.toMap(Function.identity(),
                column -> cells.get(columns.indexOf(column))));
    }

    private static void assertBetween(Instant before, Instant actual, Instant after) {
        assertNotNull(actual);
        assertTrue(!actual.isBefore(before) && !actual.isAfter(after),
                actual + " is not between " + before + " and " + after);
    }

    private static String bucket(String account) {
        String bucket = "last-used-" + UUID.randomUUID().toString().substring(0, 8);
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, Region.US_EAST_1)) {
            s3.createBucket(r -> r.bucket(bucket));
        }
        return bucket;
    }

    private static IamClient admin(String account) {
        return AwsTestClients.create(IamClient.builder(), account, Region.US_EAST_1);
    }

    private static String account() {
        return String.valueOf(ThreadLocalRandom.current().nextLong(200_000_000_000L, 999_999_999_999L));
    }
}
