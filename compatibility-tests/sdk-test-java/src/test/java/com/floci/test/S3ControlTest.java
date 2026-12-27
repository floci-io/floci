package com.floci.test;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.Isolated;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteBucketTaggingRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetBucketTaggingRequest;
import software.amazon.awssdk.services.s3.model.GetBucketTaggingResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutBucketTaggingRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.Tag;
import software.amazon.awssdk.services.s3.model.Tagging;
import software.amazon.awssdk.services.s3control.S3ControlClient;
import software.amazon.awssdk.services.s3control.model.CreateAccessPointRequest;
import software.amazon.awssdk.services.s3control.model.CreateAccessPointResponse;
import software.amazon.awssdk.services.s3control.model.DeleteAccessPointPolicyRequest;
import software.amazon.awssdk.services.s3control.model.DeleteAccessPointRequest;
import software.amazon.awssdk.services.s3control.model.DeletePublicAccessBlockRequest;
import software.amazon.awssdk.services.s3control.model.GetAccessPointPolicyRequest;
import software.amazon.awssdk.services.s3control.model.GetAccessPointPolicyStatusRequest;
import software.amazon.awssdk.services.s3control.model.GetAccessPointRequest;
import software.amazon.awssdk.services.s3control.model.GetAccessPointResponse;
import software.amazon.awssdk.services.s3control.model.GetPublicAccessBlockRequest;
import software.amazon.awssdk.services.s3control.model.GetPublicAccessBlockResponse;
import software.amazon.awssdk.services.s3control.model.ListAccessPointsRequest;
import software.amazon.awssdk.services.s3control.model.ListAccessPointsResponse;
import software.amazon.awssdk.services.s3control.model.ListTagsForResourceRequest;
import software.amazon.awssdk.services.s3control.model.ListTagsForResourceResponse;
import software.amazon.awssdk.services.s3control.model.PublicAccessBlockConfiguration;
import software.amazon.awssdk.services.s3control.model.PutAccessPointPolicyRequest;
import software.amazon.awssdk.services.s3control.model.PutPublicAccessBlockRequest;
import software.amazon.awssdk.services.s3control.model.S3ControlException;
import software.amazon.awssdk.services.s3control.model.TagResourceRequest;
import software.amazon.awssdk.services.s3control.model.UntagResourceRequest;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.*;

/**
 * Compatibility tests for S3 Control API (issue #341).
 *
 * Verifies ListTagsForResource, TagResource, and UntagResource work correctly
 * via the real AWS SDK S3ControlClient against Floci.
 *
 * Terraform AWS provider v6.x calls ListTagsForResource during bucket read-back;
 * without this API the provider marks buckets as errored even when they are created.
 */
@DisplayName("S3 Control API — ListTagsForResource / TagResource / UntagResource (#341)")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Isolated
class S3ControlTest {

    private static S3Client s3;
    private static S3ControlClient s3control;

    private static final String BUCKET      = "compat-341-bucket";
    private static final String ACCOUNT_ID  = "000000000000";
    private static final String REGION_NAME = "us-east-1";

    private static String bucketArn() {
        return "arn:aws:s3:" + REGION_NAME + ":" + ACCOUNT_ID + ":bucket/" + BUCKET;
    }

    @BeforeAll
    static void setup() {
        s3 = TestFixtures.s3Client();
        s3control = TestFixtures.s3ControlClient();

        try {
            s3.createBucket(CreateBucketRequest.builder().bucket(BUCKET).build());
        } catch (BucketAlreadyOwnedByYouException ignored) {}
    }

    @AfterAll
    static void cleanup() {
        if (s3 != null) {
            try {
                s3.deleteBucketTagging(DeleteBucketTaggingRequest.builder().bucket(BUCKET).build());
                s3.deleteBucket(DeleteBucketRequest.builder().bucket(BUCKET).build());
            } catch (Exception ignored) {}
            s3.close();
        }
        if (s3control != null) {
            s3control.close();
        }
    }

    @Test
    @Order(1)
    @DisplayName("listTagsForResource: returns tags set via standard PutBucketTagging")
    void listTagsForResourceReturnsBucketTags() {
        s3.putBucketTagging(PutBucketTaggingRequest.builder()
                .bucket(BUCKET)
                .tagging(Tagging.builder()
                        .tagSet(
                                Tag.builder().key("Environment").value("dev").build(),
                                Tag.builder().key("ManagedBy").value("terraform").build())
                        .build())
                .build());

        ListTagsForResourceResponse response = s3control.listTagsForResource(
                ListTagsForResourceRequest.builder()
                        .accountId(ACCOUNT_ID)
                        .resourceArn(bucketArn())
                        .build());

        Map<String, String> tags = response.tags().stream()
                .collect(Collectors.toMap(
                        software.amazon.awssdk.services.s3control.model.Tag::key,
                        software.amazon.awssdk.services.s3control.model.Tag::value));

        assertThat(tags).containsEntry("Environment", "dev")
                        .containsEntry("ManagedBy", "terraform");
    }

    @Test
    @Order(2)
    @DisplayName("listTagsForResource: untagged bucket returns empty tag list")
    void listTagsForResourceEmptyBucket() {
        s3.deleteBucketTagging(DeleteBucketTaggingRequest.builder().bucket(BUCKET).build());

        ListTagsForResourceResponse response = s3control.listTagsForResource(
                ListTagsForResourceRequest.builder()
                        .accountId(ACCOUNT_ID)
                        .resourceArn(bucketArn())
                        .build());

        assertThat(response.tags()).isEmpty();
    }

    @Test
    @Order(3)
    @DisplayName("tagResource: tags set via S3 Control are visible through standard GetBucketTagging")
    void tagResourceVisibleThroughStandardApi() {
        s3control.tagResource(TagResourceRequest.builder()
                .accountId(ACCOUNT_ID)
                .resourceArn(bucketArn())
                .tags(
                        software.amazon.awssdk.services.s3control.model.Tag.builder()
                                .key("Team").value("platform").build(),
                        software.amazon.awssdk.services.s3control.model.Tag.builder()
                                .key("CostCenter").value("engineering").build())
                .build());

        GetBucketTaggingResponse tagging = s3.getBucketTagging(
                GetBucketTaggingRequest.builder().bucket(BUCKET).build());

        Map<String, String> tags = tagging.tagSet().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));

        assertThat(tags).containsEntry("Team", "platform")
                        .containsEntry("CostCenter", "engineering");
    }

    @Test
    @Order(4)
    @DisplayName("tagResource: adds and updates tags while preserving unrelated keys")
    void tagResourceMergesTags() {
        s3control.tagResource(TagResourceRequest.builder()
                .accountId(ACCOUNT_ID)
                .resourceArn(bucketArn())
                .tags(
                        software.amazon.awssdk.services.s3control.model.Tag.builder()
                                .key("Team").value("storage").build(),
                        software.amazon.awssdk.services.s3control.model.Tag.builder()
                                .key("NewOnly").value("yes").build())
                .build());

        ListTagsForResourceResponse response = s3control.listTagsForResource(
                ListTagsForResourceRequest.builder()
                        .accountId(ACCOUNT_ID)
                        .resourceArn(bucketArn())
                        .build());

        Map<String, String> tags = response.tags().stream()
                .collect(Collectors.toMap(
                        software.amazon.awssdk.services.s3control.model.Tag::key,
                        software.amazon.awssdk.services.s3control.model.Tag::value));

        assertThat(tags).containsExactlyInAnyOrderEntriesOf(
                Map.of("Team", "storage", "CostCenter", "engineering", "NewOnly", "yes"));
    }

    @Test
    @Order(5)
    @DisplayName("untagResource: removes specific keys, leaves others intact")
    void untagResourceRemovesSpecificKeys() {
        // Set two tags first
        s3control.tagResource(TagResourceRequest.builder()
                .accountId(ACCOUNT_ID)
                .resourceArn(bucketArn())
                .tags(
                        software.amazon.awssdk.services.s3control.model.Tag.builder()
                                .key("Keep").value("me").build(),
                        software.amazon.awssdk.services.s3control.model.Tag.builder()
                                .key("Remove").value("me").build())
                .build());

        s3control.untagResource(UntagResourceRequest.builder()
                .accountId(ACCOUNT_ID)
                .resourceArn(bucketArn())
                .tagKeys(List.of("Remove"))
                .build());

        ListTagsForResourceResponse response = s3control.listTagsForResource(
                ListTagsForResourceRequest.builder()
                        .accountId(ACCOUNT_ID)
                        .resourceArn(bucketArn())
                        .build());

        Map<String, String> tags = response.tags().stream()
                .collect(Collectors.toMap(
                        software.amazon.awssdk.services.s3control.model.Tag::key,
                        software.amazon.awssdk.services.s3control.model.Tag::value));

        assertThat(tags).containsEntry("Keep", "me")
                        .doesNotContainKey("Remove");
    }

    @Test
    @Order(6)
    @DisplayName("listTagsForResource: non-existent bucket returns 404 NoSuchBucket")
    void listTagsForResourceNonExistentBucketThrows() {
        assertThatThrownBy(() -> s3control.listTagsForResource(
                ListTagsForResourceRequest.builder()
                        .accountId(ACCOUNT_ID)
                        .resourceArn("arn:aws:s3:" + REGION_NAME + ":" + ACCOUNT_ID + ":bucket/does-not-exist-341")
                        .build()))
                .isInstanceOf(S3ControlException.class)
                .satisfies(e -> assertThat(((S3ControlException) e).statusCode()).isEqualTo(404));
    }

    @Test
    @Order(7)
    @DisplayName("listTagsForResource: accepts plain S3 ARN (arn:aws:s3:::bucket) — Go SDK v2 / Terraform provider v6 (#556)")
    void listTagsForResourceWithPlainS3Arn() {
        s3.putBucketTagging(PutBucketTaggingRequest.builder()
                .bucket(BUCKET)
                .tagging(Tagging.builder()
                        .tagSet(Tag.builder().key("PlainArn").value("works").build())
                        .build())
                .build());

        // Plain ARN form used by Terraform provider v6 / Go SDK v2 for general-purpose buckets
        String plainArn = "arn:aws:s3:::" + BUCKET;
        ListTagsForResourceResponse response = s3control.listTagsForResource(
                ListTagsForResourceRequest.builder()
                        .accountId(ACCOUNT_ID)
                        .resourceArn(plainArn)
                        .build());

        Map<String, String> tags = response.tags().stream()
                .collect(Collectors.toMap(
                        software.amazon.awssdk.services.s3control.model.Tag::key,
                        software.amazon.awssdk.services.s3control.model.Tag::value));

        assertThat(tags).containsEntry("PlainArn", "works");
    }

    // --- Account-level Block Public Access (s3control Put/Get/DeletePublicAccessBlock) ---
    // Exercised by AWS LZA's Custom::PutPublicAccessBlock custom resource during LoggingStack deploy.

    @Test
    @Order(8)
    @DisplayName("putPublicAccessBlock: account-level config is set and read back")
    void putAndGetAccountPublicAccessBlock() {
        s3control.putPublicAccessBlock(PutPublicAccessBlockRequest.builder()
                .accountId(ACCOUNT_ID)
                .publicAccessBlockConfiguration(PublicAccessBlockConfiguration.builder()
                        .blockPublicAcls(true)
                        .ignorePublicAcls(true)
                        .blockPublicPolicy(true)
                        .restrictPublicBuckets(true)
                        .build())
                .build());

        GetPublicAccessBlockResponse resp = s3control.getPublicAccessBlock(
                GetPublicAccessBlockRequest.builder().accountId(ACCOUNT_ID).build());

        PublicAccessBlockConfiguration cfg = resp.publicAccessBlockConfiguration();
        assertThat(cfg.blockPublicAcls()).isTrue();
        assertThat(cfg.ignorePublicAcls()).isTrue();
        assertThat(cfg.blockPublicPolicy()).isTrue();
        assertThat(cfg.restrictPublicBuckets()).isTrue();
    }

    @Test
    @Order(9)
    @DisplayName("putPublicAccessBlock: absent flags default to false")
    void putAccountPublicAccessBlockPartialDefaultsFalse() {
        s3control.putPublicAccessBlock(PutPublicAccessBlockRequest.builder()
                .accountId(ACCOUNT_ID)
                .publicAccessBlockConfiguration(PublicAccessBlockConfiguration.builder()
                        .blockPublicAcls(true)
                        .build())
                .build());

        PublicAccessBlockConfiguration cfg = s3control.getPublicAccessBlock(
                GetPublicAccessBlockRequest.builder().accountId(ACCOUNT_ID).build())
                .publicAccessBlockConfiguration();
        assertThat(cfg.blockPublicAcls()).isTrue();
        assertThat(cfg.restrictPublicBuckets()).isFalse();
    }

    @Test
    @Order(10)
    @DisplayName("deletePublicAccessBlock: removes account-level config (subsequent get 404s)")
    void deleteAccountPublicAccessBlock() {
        s3control.putPublicAccessBlock(PutPublicAccessBlockRequest.builder()
                .accountId(ACCOUNT_ID)
                .publicAccessBlockConfiguration(PublicAccessBlockConfiguration.builder()
                        .blockPublicAcls(true).build())
                .build());

        s3control.deletePublicAccessBlock(DeletePublicAccessBlockRequest.builder()
                .accountId(ACCOUNT_ID).build());

        assertThatThrownBy(() -> s3control.getPublicAccessBlock(
                GetPublicAccessBlockRequest.builder().accountId(ACCOUNT_ID).build()))
                .isInstanceOf(S3ControlException.class)
                .satisfies(e -> assertThat(((S3ControlException) e).statusCode()).isEqualTo(404));
    }

    @Test
    @Order(11)
    @DisplayName("accessPoints: create, get, list, policy CRUD, data-plane via alias, and delete")
    void accessPointFullLifecycle() {
        String apName = "compat-sdk-ap";
        try {
            CreateAccessPointResponse created = s3control.createAccessPoint(
                    CreateAccessPointRequest.builder()
                            .accountId(ACCOUNT_ID)
                            .name(apName)
                            .bucket(BUCKET)
                            .publicAccessBlockConfiguration(PublicAccessBlockConfiguration.builder()
                                    .blockPublicAcls(true)
                                    .ignorePublicAcls(true)
                                    .blockPublicPolicy(false)
                                    .restrictPublicBuckets(false)
                                    .build())
                            .build());
            assertThat(created.accessPointArn())
                    .isEqualTo("arn:aws:s3:" + REGION_NAME + ":" + ACCOUNT_ID + ":accesspoint/" + apName);
            assertThat(created.alias()).endsWith("-s3alias");

            GetAccessPointResponse fetched = s3control.getAccessPoint(
                    GetAccessPointRequest.builder().accountId(ACCOUNT_ID).name(apName).build());
            assertThat(fetched.name()).isEqualTo(apName);
            assertThat(fetched.bucket()).isEqualTo(BUCKET);
            assertThat(fetched.alias()).isEqualTo(created.alias());

            ListAccessPointsResponse listed = s3control.listAccessPoints(
                    ListAccessPointsRequest.builder().accountId(ACCOUNT_ID).bucket(BUCKET).build());
            assertThat(listed.accessPointList()).anyMatch(ap -> apName.equals(ap.name()));

            String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                    + "\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT_ID + ":root\"},"
                    + "\"Action\":\"s3:GetObject\",\"Resource\":\"" + created.accessPointArn() + "/object/*\"}]}";
            s3control.putAccessPointPolicy(PutAccessPointPolicyRequest.builder()
                    .accountId(ACCOUNT_ID).name(apName).policy(policy).build());

            assertThat(s3control.getAccessPointPolicy(GetAccessPointPolicyRequest.builder()
                    .accountId(ACCOUNT_ID).name(apName).build()).policy()).contains("s3:GetObject");
            assertThat(s3control.getAccessPointPolicyStatus(GetAccessPointPolicyStatusRequest.builder()
                    .accountId(ACCOUNT_ID).name(apName).build()).policyStatus().isPublic()).isFalse();

            // Put and read an object through the access point alias via S3Client
            s3.putObject(PutObjectRequest.builder().bucket(created.alias()).key("sdk-ap.txt").build(),
                    RequestBody.fromString("hello-from-sdk"));
            String body = s3.getObjectAsBytes(GetObjectRequest.builder()
                    .bucket(created.alias()).key("sdk-ap.txt").build()).asUtf8String();
            assertThat(body).isEqualTo("hello-from-sdk");

            s3control.deleteAccessPointPolicy(DeleteAccessPointPolicyRequest.builder()
                    .accountId(ACCOUNT_ID).name(apName).build());
            s3control.deleteAccessPoint(DeleteAccessPointRequest.builder()
                    .accountId(ACCOUNT_ID).name(apName).build());
        } finally {
            try {
                s3.deleteObject(DeleteObjectRequest.builder().bucket(BUCKET).key("sdk-ap.txt").build());
            } catch (Exception ignored) {
                // Best-effort cleanup: the object may not have been created if an earlier assertion failed.
            }
            try {
                s3control.deleteAccessPoint(DeleteAccessPointRequest.builder()
                        .accountId(ACCOUNT_ID).name(apName).build());
            } catch (Exception ignored) {
                // Best-effort cleanup: the test body already deletes the access point on the happy path.
            }
        }
    }
}
