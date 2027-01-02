package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsCanonicalUserId;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.redshift.RedshiftZeroEtlEndpoints;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.MultipartUpload;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * S3 bucket names are globally unique in AWS: a bucket lives in one account but is legitimately
 * reachable cross-account (subject to policy). The Landing Zone Accelerator relies on this — every
 * member account publishes CDK assets to one shared {@code cdk-accel-assets-<mgmt>-<region>} bucket
 * owned by the management account. floci's default per-account bucket isolation breaks that path.
 *
 * <p>With {@code globalBucketNamespace} enabled, bucket/object <em>resolution</em> spans accounts
 * while <em>listing</em> stays owner-scoped. Default-off preserves the existing isolation model
 * (guarded by {@code PreSignedUrlAccountResolutionIntegrationTest}).
 */
class S3GlobalBucketNamespaceTest {

    private static final String DEFAULT_ACCT = "000000000000";
    private static final String ACCOUNT_A = "000000000001";
    private static final String ACCOUNT_B = "000000000002";

    private final AtomicReference<String> caller = new AtomicReference<>(DEFAULT_ACCT);

    @Test
    void redshiftS3IntegrationSourceMustBelongToTheCallerEvenWithGlobalNamespace() {
        Instance<RequestContext> context = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, DEFAULT_ACCT);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, DEFAULT_ACCT);
        S3Service service = new S3Service(buckets, objects, Path.of("s3-gns-redshift-test"), true, true);
        RedshiftZeroEtlEndpoints endpoints = new RedshiftZeroEtlEndpoints(null, null, service,
                new RegionResolver("us-east-1", DEFAULT_ACCT));
        caller.set(ACCOUNT_A);
        service.createBucket("redshift-source", "us-east-1");
        assertEquals("us-east-1", endpoints.sourceBucketRegion(ACCOUNT_A, "us-east-1", "redshift-source"));

        caller.set(ACCOUNT_B);
        assertEquals("us-east-1", service.getBucketRegion("redshift-source"));
        AwsException error = assertThrows(AwsException.class,
                () -> endpoints.sourceBucketRegion(ACCOUNT_B, "us-east-1", "redshift-source"));

        assertEquals("IntegrationSourceNotFoundFault", error.getErrorCode());
        assertEquals(404, error.getHttpStatus());
    }

    @Test
    void scratchBucketOfAnotherAccountIsNotReachableThroughAGlobalNamespace() throws Exception {
        Instance<RequestContext> context = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, DEFAULT_ACCT);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, DEFAULT_ACCT);
        S3Service service = new S3Service(buckets, objects, Path.of("s3-gns-scratch-test"), true, true);
        caller.set(ACCOUNT_A);
        S3ScratchSpace.SPECTRUM.ensureBucket(service, "us-east-1");

        assertTrue(service.isScratchBucket(S3ScratchSpace.SPECTRUM.bucketName(), ACCOUNT_A));
        caller.set(ACCOUNT_B);
        assertFalse(service.isScratchBucket(S3ScratchSpace.SPECTRUM.bucketName(), ACCOUNT_B));
        S3ScratchSpace.SPECTRUM.ensureBucket(service, "us-east-1");
        assertTrue(service.isScratchBucket(S3ScratchSpace.SPECTRUM.bucketName(), ACCOUNT_B));
    }

    @SuppressWarnings("unchecked")
    @Test
    void aBucketsAccessLogIsItsOwnersWhenAnotherAccountReachesIt() {
        Instance<RequestContext> context = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, DEFAULT_ACCT);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, DEFAULT_ACCT);
        S3Service service = new S3Service(buckets, objects, Path.of("s3-gns-access-log-test"), true, true);
        caller.set(ACCOUNT_A);
        service.createBucket("logged-source", "eu-west-1");
        service.createBucket("logged-target", "eu-west-1");
        service.putBucketLogging("logged-source", "<BucketLoggingStatus><LoggingEnabled>"
                + "<TargetBucket>logged-target</TargetBucket><TargetPrefix>p/</TargetPrefix>"
                + "</LoggingEnabled></BucketLoggingStatus>");

        caller.set(ACCOUNT_B);
        S3AccessLogs.Log log = service.accessLog("logged-source").orElseThrow();

        assertEquals(new S3AccessLogs.Log(ACCOUNT_A, "eu-west-1", "logged-source",
                new S3AccessLogTarget("logged-target", "p/", S3AccessLogTarget.KeyFormat.SIMPLE)), log);
        assertFalse(service.ownsBucket("logged-target"));
        service.createBucket("other-source", "eu-west-1");
        AwsException error = assertThrows(AwsException.class,
                () -> service.putBucketLogging("other-source", "<BucketLoggingStatus><LoggingEnabled>"
                        + "<TargetBucket>logged-target</TargetBucket><TargetPrefix/>"
                        + "</LoggingEnabled></BucketLoggingStatus>"));
        assertEquals("InvalidTargetBucketForLogging", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
    }

    private Instance<RequestContext> mutableContext() {
        RequestContext rc = mock(RequestContext.class);
        when(rc.getAccountId()).thenAnswer(inv -> caller.get());
        Instance<RequestContext> inst = mock(Instance.class);
        when(inst.get()).thenReturn(rc);
        return inst;
    }

    @Test
    void legacyGovernanceRetentionIsReadableOnlyByTheDefaultOwnerBeforeMigration() {
        Instance<RequestContext> context = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, DEFAULT_ACCT);
        StorageBackend<String, S3Object> rawObjects = new InMemoryStorage<>();
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(rawObjects, context, DEFAULT_ACCT);
        S3Service service = new S3Service(buckets, objects, Path.of("s3-legacy-retention-test"), true, false);
        service.createBucket("legacy-retention-bucket", "us-east-1");
        service.putBucketVersioning("legacy-retention-bucket", "Enabled");
        service.setBucketObjectLockEnabled("legacy-retention-bucket");
        S3Object object = service.putObject("legacy-retention-bucket", "object.txt",
                "payload".getBytes(UTF_8), "text/plain", Map.of());
        String version = object.getVersionId();
        service.putObjectRetention("legacy-retention-bucket", "object.txt", version,
                "GOVERNANCE", Instant.parse("2035-01-01T00:00:00Z"), true);
        String currentKey = "legacy-retention-bucket/object.txt";
        String versionKey = S3Service.versionedKey("legacy-retention-bucket", "object.txt", version);
        for (String key : List.of(currentKey, versionKey)) {
            rawObjects.put(key, objects.getForAccount(DEFAULT_ACCT, key).orElseThrow());
            rawObjects.delete(DEFAULT_ACCT + "/" + key);
        }

        assertTrue(service.isGovernanceRetentionActive("legacy-retention-bucket", "object.txt", version));
        assertTrue(service.deleteOverridesGovernanceRetention("legacy-retention-bucket", "object.txt", version));
        assertTrue(rawObjects.get(versionKey).isPresent());
        assertTrue(objects.getForAccount(DEFAULT_ACCT, versionKey).isEmpty());
        caller.set(ACCOUNT_A);
        service.createBucket("legacy-retention-bucket", "us-east-1");
        assertFalse(service.isGovernanceRetentionActive("legacy-retention-bucket", "object.txt", version));
        assertTrue(objects.getForAccount(ACCOUNT_A, versionKey).isEmpty());
        assertTrue(rawObjects.get(versionKey).isPresent());
        caller.set(DEFAULT_ACCT);
        service.deleteObject("legacy-retention-bucket", "object.txt", version, true);
        assertTrue(objects.getForAccount(DEFAULT_ACCT, versionKey).isEmpty());
        assertTrue(rawObjects.get(versionKey).isEmpty());
    }

    @Test
    void crossAccountListingsReadTheOwnersObjectsAndPreservePrefixPagination() {
        Instance<RequestContext> context = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, DEFAULT_ACCT);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, DEFAULT_ACCT);
        S3Service service = new S3Service(buckets, objects, Path.of("s3-gns-listing-test"), true, true);
        caller.set(ACCOUNT_A);
        service.createBucket("owner-listing-bucket", "us-east-1");
        service.putObject("owner-listing-bucket", "one.txt", "one".getBytes(UTF_8), "text/plain", Map.of());
        service.putObject("owner-listing-bucket", "nested/two.txt", "two".getBytes(UTF_8),
                "text/plain", Map.of());
        caller.set(ACCOUNT_B);
        service.putObject("owner-listing-bucket", "three.txt", "three".getBytes(UTF_8), "text/plain", Map.of());
        assertEquals(List.of("nested/two.txt", "one.txt", "three.txt"),
                service.listObjects("owner-listing-bucket", null, null, 100).stream()
                        .map(S3Object::getKey).toList());
        S3Service.ListObjectsResult first =
                service.listObjectsWithPrefixes("owner-listing-bucket", null, "/", 1, null, null);
        assertEquals(List.of("nested/"), first.commonPrefixes());
        assertTrue(first.isTruncated());
        S3Service.ListObjectsResult next =
                service.listObjectsWithPrefixes("owner-listing-bucket", null, "/", 100,
                        first.nextContinuationToken(), null);
        assertEquals(List.of("one.txt", "three.txt"), next.objects().stream().map(S3Object::getKey).toList());
        assertEquals(List.of("nested/two.txt"),
                service.listObjects("owner-listing-bucket", "nested/", null, 100).stream()
                        .map(S3Object::getKey).toList());
        assertTrue(service.listBuckets().isEmpty());
        assertTrue(objects.scanForAccount(ACCOUNT_B, key -> true).isEmpty());
    }

    @Test
    void crossAccountObjectOwnerFollowsOwnershipChanges() {
        S3Service service = globalOwnerService();
        caller.set(ACCOUNT_A);
        createBucketWithOwnership(service, "owner-switch-bucket", "ObjectWriter");
        caller.set(ACCOUNT_B);
        putOwnedObject(service, "owner-switch-bucket", "writer.txt", null);

        caller.set(ACCOUNT_A);
        assertObjectOwner(service, "owner-switch-bucket", "writer.txt", ACCOUNT_B);
        setOwnership(service, "owner-switch-bucket", "BucketOwnerEnforced");
        assertObjectOwner(service, "owner-switch-bucket", "writer.txt", ACCOUNT_A);
        setOwnership(service, "owner-switch-bucket", "ObjectWriter");
        assertObjectOwner(service, "owner-switch-bucket", "writer.txt", ACCOUNT_B);
    }

    @Test
    void crossAccountObjectOwnerFollowsBucketOwnershipModes() {
        S3Service service = globalOwnerService();
        caller.set(ACCOUNT_A);
        createBucketWithOwnership(service, "owner-enforced-bucket", "BucketOwnerEnforced");
        caller.set(ACCOUNT_B);
        putOwnedObject(service, "owner-enforced-bucket", "enforced.txt", null);
        caller.set(ACCOUNT_A);
        assertObjectOwner(service, "owner-enforced-bucket", "enforced.txt", ACCOUNT_A);

        createBucketWithOwnership(service, "owner-preferred-bucket", "BucketOwnerPreferred");
        caller.set(ACCOUNT_B);
        putOwnedObject(service, "owner-preferred-bucket", "writer.txt", null);
        putOwnedObject(service, "owner-preferred-bucket", "bucket-owner.txt", "bucket-owner-full-control");
        caller.set(ACCOUNT_A);
        assertObjectOwner(service, "owner-preferred-bucket", "writer.txt", ACCOUNT_B);
        assertObjectOwner(service, "owner-preferred-bucket", "bucket-owner.txt", ACCOUNT_A);

        createBucketWithOwnership(service, "owner-writer-acl-bucket", "ObjectWriter");
        caller.set(ACCOUNT_B);
        putOwnedObject(service, "owner-writer-acl-bucket", "writer-grant.txt", "bucket-owner-full-control");
        caller.set(ACCOUNT_A);
        assertObjectOwner(service, "owner-writer-acl-bucket", "writer-grant.txt", ACCOUNT_B);
        assertTrue(service.getObjectAcl("owner-writer-acl-bucket", "writer-grant.txt", null)
                .contains("<ID>" + AwsCanonicalUserId.forAccount(ACCOUNT_A) + "</ID>"));
        caller.set(ACCOUNT_B);
        service.putObjectAcl("owner-writer-acl-bucket", "writer-grant.txt", null,
                "", "bucket-owner-full-control", null, null, null, null, null);
        caller.set(ACCOUNT_A);
        assertObjectOwner(service, "owner-writer-acl-bucket", "writer-grant.txt", ACCOUNT_B);
        assertTrue(service.getObjectAcl("owner-writer-acl-bucket", "writer-grant.txt", null)
                .contains("<ID>" + AwsCanonicalUserId.forAccount(ACCOUNT_A) + "</ID>"));
    }

    /**
     * A bucket whose ACLs are disabled accepts an upload whose ACL grants nothing beyond what the canned ACL the Object
     * Ownership page names (bucket-owner-full-control) grants the writer and the bucket owner, and gives the bucket
     * owner full control: AWS stores the bucket owner's private, bucket-owner-full-control and bucket-owner-read
     * uploads and refuses a grant to the LogDelivery group (aws-emulator-evaluation-suite,
     * s3-oc-enforced-accepts-owner-only-canned-acls-on-put-object,
     * s3-oc-enforced-put-object-with-a-grant-header-rejected).
     */
    @Test
    void aBucketWithoutAclsAcceptsOnlyUploadsGivingTheBucketOwnerFullControl() {
        S3Service service = globalOwnerService();
        String bucket = "owner-enforced-acl-forms";
        String ownerId = AwsCanonicalUserId.forAccount(ACCOUNT_A);
        caller.set(ACCOUNT_A);
        createBucketWithOwnership(service, bucket, "BucketOwnerEnforced");
        for (String accepted : List.of("private", "bucket-owner-full-control", "bucket-owner-read")) {
            assertDoesNotThrow(() -> putOwnedObject(service, bucket, accepted, accepted), accepted);
        }
        assertDoesNotThrow(() -> putWithGrant(service, bucket, "own-grant",
                new PutObjectOptions().withGrantFullControl("id=\"" + ownerId + "\"")));
        assertDoesNotThrow(() -> putWithGrant(service, bucket, "own-account-grant",
                new PutObjectOptions().withGrantFullControl("id=\"" + ACCOUNT_A + "\"")));
        for (String refused : List.of("public-read", "authenticated-read", "aws-exec-read", "log-delivery-write")) {
            assertAclsNotSupported(() -> putOwnedObject(service, bucket, refused, refused), refused);
        }
        assertAclsNotSupported(() -> putWithGrant(service, bucket, "log-delivery",
                new PutObjectOptions().withGrantRead("uri=\"http://acs.amazonaws.com/groups/s3/LogDelivery\"")),
                "a grant to the LogDelivery group");
        assertAclsNotSupported(() -> putWithGrant(service, bucket, "owner-read",
                new PutObjectOptions().withGrantRead("id=\"" + ownerId + "\"")), "a READ grant to the owner");
        assertAclsNotSupported(() -> putWithGrant(service, bucket, "owner-id-as-group",
                new PutObjectOptions().withGrantFullControl("uri=\"" + ownerId + "\"")),
                "a grant to a group spelled as the owner's canonical ID");
        assertAclsNotSupported(() -> putWithGrant(service, bucket, "both",
                new PutObjectOptions().withAcl("private").withGrantFullControl("id=\"" + ownerId + "\"")),
                "a canned ACL beside a grant header");

        caller.set(ACCOUNT_B);
        String writerId = AwsCanonicalUserId.forAccount(ACCOUNT_B);
        assertDoesNotThrow(() -> putOwnedObject(service, bucket, "writer-full-control", "bucket-owner-full-control"));
        assertDoesNotThrow(() -> putWithGrant(service, bucket, "writer-owner-grant",
                new PutObjectOptions().withGrantFullControl("id=\"" + writerId + "\",id=\"" + ownerId + "\"")));
        assertAclsNotSupported(() -> putOwnedObject(service, bucket, "writer-private", "private"),
                "another account's private");
        assertAclsNotSupported(() -> putOwnedObject(service, bucket, "writer-read", "bucket-owner-read"),
                "another account's bucket-owner-read");

        // Once ACLs are enabled again, an ACL accepted while they were disabled reads back as the owner's
        // FULL_CONTROL alone, whichever form it came in.
        caller.set(ACCOUNT_A);
        setOwnership(service, bucket, "ObjectWriter");
        String grantHeaderForm = service.getObjectAcl(bucket, "writer-owner-grant", null);
        assertEquals(service.getObjectAcl(bucket, "writer-full-control", null), grantHeaderForm);
        assertFalse(grantHeaderForm.contains(writerId), grantHeaderForm);
        assertTrue(grantHeaderForm.contains("<ID>" + ownerId + "</ID>"), grantHeaderForm);
    }

    private static void putWithGrant(S3Service service, String bucket, String key, PutObjectOptions options) {
        service.putObject(bucket, key, "payload".getBytes(UTF_8), "text/plain", Map.of(), options);
    }

    private static void assertAclsNotSupported(Runnable upload, String what) {
        AwsException refused = assertThrows(AwsException.class, upload::run, what);
        assertEquals("AccessControlListNotSupported", refused.getErrorCode(), what);
    }

    @Test
    void deletingOwnershipControlsRestoresWriterOwnershipForNewObjects() {
        S3Service service = globalOwnerService();
        caller.set(ACCOUNT_A);
        createBucketWithOwnership(service, "owner-controls-deleted-bucket", "BucketOwnerPreferred");
        caller.set(ACCOUNT_B);
        putOwnedObject(service, "owner-controls-deleted-bucket", "before.txt", "bucket-owner-full-control");
        caller.set(ACCOUNT_A);
        assertObjectOwner(service, "owner-controls-deleted-bucket", "before.txt", ACCOUNT_A);
        service.deleteBucketOwnershipControls("owner-controls-deleted-bucket");
        caller.set(ACCOUNT_B);
        putOwnedObject(service, "owner-controls-deleted-bucket", "after.txt", "bucket-owner-full-control");
        caller.set(ACCOUNT_A);
        assertObjectOwner(service, "owner-controls-deleted-bucket", "before.txt", ACCOUNT_A);
        assertObjectOwner(service, "owner-controls-deleted-bucket", "after.txt", ACCOUNT_B);
    }

    @Test
    void copyAndMultipartCompletionKeepTheObjectWriterAsOwner() {
        S3Service service = globalOwnerService();
        caller.set(ACCOUNT_A);
        createBucketWithOwnership(service, "owner-copy-mpu-bucket", "ObjectWriter");
        caller.set(ACCOUNT_B);
        putOwnedObject(service, "owner-copy-mpu-bucket", "source.txt", null);
        service.copyObject("owner-copy-mpu-bucket", "source.txt", "owner-copy-mpu-bucket", "copy.txt");
        MultipartUpload upload = service.initiateMultipartUpload(
                "owner-copy-mpu-bucket", "multipart.txt", "text/plain");
        service.uploadPart("owner-copy-mpu-bucket", "multipart.txt", upload.getUploadId(), 1,
                "part-one".getBytes(UTF_8));
        service.completeMultipartUpload("owner-copy-mpu-bucket", "multipart.txt", upload.getUploadId(),
                List.of(1), null, null);
        caller.set(ACCOUNT_A);
        assertObjectOwner(service, "owner-copy-mpu-bucket", "source.txt", ACCOUNT_B);
        assertObjectOwner(service, "owner-copy-mpu-bucket", "copy.txt", ACCOUNT_B);
        assertObjectOwner(service, "owner-copy-mpu-bucket", "multipart.txt", ACCOUNT_B);
    }

    /**
     * A WRITE grant on a bucket lets another account delete an object it owns there, and no other: the S3 user guide's
     * ACL overview allows "the bucket and object owners of existing objects" their deletions, which the DeleteObject
     * page says always need {@code s3:DeleteObject}. It gives no version deletion, and an account the bucket no longer
     * grants WRITE deletes nothing, even an object it owns.
     */
    @Test
    void aWriteGrantLetsAnotherAccountDeleteOnlyAnObjectItOwns() {
        S3Service service = globalOwnerService();
        String bucket = "owner-delete-bucket";
        String grantee = "id=\"" + AwsCanonicalUserId.forAccount(ACCOUNT_B) + "\"";
        String delete = S3ObjectActions.forOperation("DeleteObject");
        caller.set(ACCOUNT_A);
        createBucketWithOwnership(service, bucket, "ObjectWriter");
        putOwnedObject(service, bucket, "owners.txt", null);
        service.putBucketAcl(bucket, null, null, null, grantee, null, null, null);
        caller.set(ACCOUNT_B);
        putOwnedObject(service, bucket, "writers.txt", null);
        caller.set(ACCOUNT_A);

        assertTrue(service.aclGrantsAccount(bucket, "writers.txt", null, delete, ACCOUNT_B));
        assertFalse(service.aclGrantsAccount(bucket, "owners.txt", null, delete, ACCOUNT_B));
        assertFalse(service.aclGrantsAccount(bucket, "missing.txt", null, delete, ACCOUNT_B));
        assertFalse(service.aclGrantsAccount(bucket, null, null, delete, ACCOUNT_B));
        assertFalse(service.aclGrantsAccount(bucket, "writers.txt", "v1",
                S3ObjectActions.forVersion(delete, "v1"), ACCOUNT_B));

        service.putBucketAcl(bucket, null, null, grantee, null, null, null, null);
        assertFalse(service.aclGrantsAccount(bucket, "writers.txt", null, delete, ACCOUNT_B));
    }

    private S3Service globalOwnerService() {
        Instance<RequestContext> context = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, DEFAULT_ACCT);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, DEFAULT_ACCT);
        return new S3Service(buckets, objects, Path.of("s3-gns-owner-test"), true, true);
    }

    private static void createBucketWithOwnership(S3Service service, String bucket, String ownership) {
        service.createBucket(bucket, "us-east-1", ownership, null, null, null, null, null, null);
    }

    private static void setOwnership(S3Service service, String bucket, String ownership) {
        service.putBucketOwnershipControls(bucket, "<OwnershipControls><Rule><ObjectOwnership>"
                + ownership + "</ObjectOwnership></Rule></OwnershipControls>");
    }

    private static void putOwnedObject(S3Service service, String bucket, String key, String cannedAcl) {
        service.putObject(bucket, key, "payload".getBytes(UTF_8), "text/plain", Map.of(),
                new PutObjectOptions().withAcl(cannedAcl));
    }

    private static void assertObjectOwner(S3Service service, String bucket, String key, String ownerAccount) {
        S3Object object = service.listObjects(bucket, key, null, 100).getFirst();
        assertEquals(key, object.getKey());
        assertEquals(ownerAccount, S3Service.effectiveObjectOwnerAccount(object,
                service.getBucketOwnerAccountId(bucket), service.bucketOwnershipIsEnforced(bucket)));
        assertTrue(service.getObjectAcl(bucket, key, null)
                .contains("<Owner><ID>" + AwsCanonicalUserId.forAccount(ownerAccount) + "</ID>"));
    }

    /**
     * CreateBucket only sees the caller's own buckets, so a caller that wants to know whether it
     * just created one asks ownsBucket, which stays owner-scoped where bucketExists spans accounts.
     */
    @Test
    void ownsBucketIsOwnerScopedWhereBucketExistsSpansAccounts() {
        Instance<RequestContext> ctx = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        S3Service globalNs = new S3Service(buckets, objects, Path.of("s3-gns-test"), true, true);

        caller.set(ACCOUNT_A);
        globalNs.createBucket("owned-by-a", "us-west-2");
        assertTrue(globalNs.ownsBucket("owned-by-a"));

        caller.set(ACCOUNT_B);
        assertTrue(globalNs.bucketExists("owned-by-a"));
        assertFalse(globalNs.ownsBucket("owned-by-a"));
    }

    @Test
    void bucketOwnedByOneAccountIsResolvableCrossAccountButNotListed() {
        Instance<RequestContext> ctx = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);

        S3Service globalNs = new S3Service(buckets, objects, Path.of("s3-gns-test"), true, true);
        S3Service isolatedNs = new S3Service(buckets, objects, Path.of("s3-gns-test"), true, false);

        // Account A owns the shared bucket and publishes a template into it.
        caller.set(ACCOUNT_A);
        globalNs.createBucket("shared-assets-bucket", "us-west-2");
        byte[] template = "{\"Resources\":{}}".getBytes(UTF_8);
        globalNs.putObject("shared-assets-bucket", "template.json", template, "application/json", Map.of());

        // Account B is a different account (a member account in LZA terms).
        caller.set(ACCOUNT_B);

        // (1) HeadBucket resolves cross-account.
        assertDoesNotThrow(() -> globalNs.headBucket("shared-assets-bucket"));

        // (1) GetBucketLocation returns the owner's region cross-account.
        assertEquals("us-west-2", globalNs.getBucketRegion("shared-assets-bucket"));

        // (2) GetObject reads the owner's object cross-account.
        assertArrayEquals(template,
                globalNs.getObject("shared-assets-bucket", "template.json").getData());

        // (2b) The LZA central-assets path: a member account publishes its own asset into the
        // management-owned bucket (existence check must resolve cross-account), then reads it back.
        byte[] memberAsset = "member-payload".getBytes(UTF_8);
        assertDoesNotThrow(() ->
                globalNs.putObject("shared-assets-bucket", "member-asset.json", memberAsset,
                        "application/json", Map.of()));
        assertTrue(objects.getForAccount(
                        ACCOUNT_A, "shared-assets-bucket/member-asset.json").isPresent(),
                "a cross-account write must persist in the bucket owner's partition");
        assertTrue(objects.getForAccount(
                        ACCOUNT_B, "shared-assets-bucket/member-asset.json").isEmpty(),
                "a cross-account write must not create a shadow object in the caller's partition");
        assertArrayEquals(memberAsset,
                globalNs.getObject("shared-assets-bucket", "member-asset.json").getData());

        // (3) Listing stays owner-scoped: account B does not see account A's bucket.
        assertTrue(globalNs.listBuckets().stream()
                        .noneMatch(b -> "shared-assets-bucket".equals(b.getName())),
                "ListBuckets must remain owner-scoped even with global namespace enabled");

        // (4) Default-off preserves isolation: the same cross-account HeadBucket is NoSuchBucket.
        AwsException notFound = assertThrows(AwsException.class,
                () -> isolatedNs.headBucket("shared-assets-bucket"));
        assertEquals("NoSuchBucket", notFound.getErrorCode());
    }

    /**
     * Cross-account bucket-config <em>mutation</em>. LZA's {@code Custom::S3PutBucketReplication}
     * custom resource runs a Lambda in the source (member) account that owns the bucket, but that
     * Lambda calls back into floci under the default/management account context. The mutation must
     * resolve the bucket cross-account (not 404) AND persist back to the <em>owner's</em> partition —
     * a naive resolve-then-{@code put} would fork a phantom bucket into the caller's partition and
     * silently lose the config on the real bucket.
     */
    @Test
    void putBucketReplicationResolvesAndWritesBackToOwnerCrossAccount() {
        Instance<RequestContext> ctx = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        S3Service globalNs = new S3Service(buckets, objects, Path.of("s3-gns-repl-test"), true, true);

        // The source (member) account owns the ELB access-logs bucket.
        caller.set(ACCOUNT_A);
        globalNs.createBucket("elb-access-logs-bucket", "us-east-1");

        // The replication custom-resource Lambda calls back under the default/management context.
        caller.set(DEFAULT_ACCT);
        String xml = "<ReplicationConfiguration>"
                + "<Role>arn:aws:iam::000000000001:role/replication</Role>"
                + "<Rule><Status>Enabled</Status>"
                + "<Destination><Bucket>arn:aws:s3:::central-logs</Bucket></Destination></Rule>"
                + "</ReplicationConfiguration>";
        assertDoesNotThrow(() -> globalNs.putBucketReplication("elb-access-logs-bucket", xml));

        // Persisted on the OWNER's bucket (account A), not the caller's partition.
        Bucket owned = buckets.getForAccount(ACCOUNT_A, "elb-access-logs-bucket")
                .orElseThrow(() -> new AssertionError("bucket vanished from owner partition"));
        assertEquals(xml, owned.getReplicationConfiguration());

        // No phantom bucket forked into the caller's default partition.
        assertTrue(buckets.getForAccount(DEFAULT_ACCT, "elb-access-logs-bucket").isEmpty(),
                "cross-account replication write must not fork a bucket into the caller's account");
    }

    /**
     * The write side of {@code Custom::S3PutBucketReplication} resolves and persists cross-account
     * (see {@link #putBucketReplicationResolvesAndWritesBackToOwnerCrossAccount}); the read side
     * must resolve just as far, or the custom resource's own follow-up
     * {@code GetBucketReplication} — and any other management-account reader — sees
     * {@code NoSuchBucket} on a bucket that plainly exists in its owning account.
     */
    @Test
    void getBucketReplicationResolvesCrossAccount() {
        Instance<RequestContext> ctx = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        S3Service globalNs = new S3Service(buckets, objects, Path.of("s3-gns-repl-read-test"), true, true);

        caller.set(ACCOUNT_A);
        globalNs.createBucket("elb-access-logs-bucket-2", "us-east-1");
        String xml = "<ReplicationConfiguration>"
                + "<Role>arn:aws:iam::000000000001:role/replication</Role>"
                + "<Rule><Status>Enabled</Status>"
                + "<Destination><Bucket>arn:aws:s3:::central-logs</Bucket></Destination></Rule>"
                + "</ReplicationConfiguration>";
        globalNs.putBucketReplication("elb-access-logs-bucket-2", xml);

        caller.set(DEFAULT_ACCT);
        assertEquals(xml, globalNs.getBucketReplication("elb-access-logs-bucket-2"));
    }

    /**
     * Bucket-policy operations were left on the direct {@code bucketStore.get}/{@code put} path when
     * global namespace resolution was added — unlike replication and object read/write, they never got
     * wired through {@code resolveBucket}/{@code mutateBucket}. A management-account caller (as the LZA
     * Logging stage's policy-application step runs) must be able to put/get/delete a policy on a bucket
     * owned by a member account.
     */
    @Test
    void bucketPolicyResolvesAndPersistsCrossAccount() {
        Instance<RequestContext> ctx = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        S3Service globalNs = new S3Service(buckets, objects, Path.of("s3-gns-policy-test"), true, true);

        caller.set(ACCOUNT_A);
        globalNs.createBucket("central-logs-bucket", "us-east-1");

        caller.set(DEFAULT_ACCT);
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\",\"Principal\":\"*\","
                + "\"Action\":\"s3:DeleteBucket\",\"Resource\":\"arn:aws:s3:::central-logs-bucket\"}]}";
        assertDoesNotThrow(() -> globalNs.putBucketPolicy("s3:PutBucketPolicy", "central-logs-bucket", policy));
        assertEquals(policy, globalNs.getBucketPolicy("central-logs-bucket"));

        // Persisted on the OWNER's bucket (account A), not forked into the caller's partition.
        Bucket owned = buckets.getForAccount(ACCOUNT_A, "central-logs-bucket")
                .orElseThrow(() -> new AssertionError("bucket vanished from owner partition"));
        assertEquals(policy, owned.getPolicy());
        assertTrue(buckets.getForAccount(DEFAULT_ACCT, "central-logs-bucket").isEmpty(),
                "cross-account putBucketPolicy must not fork a bucket into the caller's account");

        assertDoesNotThrow(() -> globalNs.deleteBucketPolicy("central-logs-bucket"));
        AwsException notFound = assertThrows(AwsException.class,
                () -> globalNs.getBucketPolicy("central-logs-bucket"));
        assertEquals("NoSuchBucketPolicy", notFound.getErrorCode());
    }

    @Test
    void objectMetadataOperationsResolveAndPersistCrossAccount() {
        Instance<RequestContext> ctx = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        S3Service globalNs = new S3Service(
                buckets, objects, Path.of("s3-gns-object-metadata-test"), true, true);

        caller.set(ACCOUNT_A);
        globalNs.createBucket("shared-metadata-bucket", "us-east-1");
        globalNs.deletePublicAccessBlock("shared-metadata-bucket");
        globalNs.putBucketOwnershipControls("shared-metadata-bucket", "<OwnershipControls><Rule>"
                + "<ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>");
        globalNs.putBucketVersioning("shared-metadata-bucket", "Enabled");
        globalNs.setBucketObjectLockEnabled("shared-metadata-bucket");
        S3Object created = globalNs.putObject(
                "shared-metadata-bucket", "object.txt", "payload".getBytes(UTF_8),
                "text/plain", Map.of());
        String versionId = created.getVersionId();

        caller.set(ACCOUNT_B);
        globalNs.putObjectTagging(
                "shared-metadata-bucket", "object.txt", Map.of("environment", "shared"));
        assertEquals(Map.of("environment", "shared"),
                globalNs.getObjectTagging("shared-metadata-bucket", "object.txt"));

        Instant retainUntil = Instant.parse("2035-01-01T00:00:00Z");
        globalNs.putObjectRetention(
                "shared-metadata-bucket", "object.txt", versionId,
                "GOVERNANCE", retainUntil, true);
        assertEquals(retainUntil, globalNs.getObjectRetention(
                "shared-metadata-bucket", "object.txt", versionId).getRetainUntilDate());

        globalNs.putObjectLegalHold("shared-metadata-bucket", "object.txt", null, "ON");
        assertEquals("ON", globalNs.getObjectLegalHold(
                "shared-metadata-bucket", "object.txt", null).getLegalHoldStatus());

        String defaultAcl = globalNs.getObjectAcl(
                "shared-metadata-bucket", "object.txt", versionId);
        assertTrue(defaultAcl.contains(AwsCanonicalUserId.forAccount(ACCOUNT_A)));
        assertFalse(defaultAcl.contains(AwsCanonicalUserId.forAccount(ACCOUNT_B)));
        globalNs.putObjectAcl(
                "shared-metadata-bucket", "object.txt", versionId,
                "", "public-read", null, null, null, null, null);
        String storedAcl = globalNs.getObjectAcl(
                "shared-metadata-bucket", "object.txt", versionId);
        assertTrue(storedAcl.contains(AwsCanonicalUserId.forAccount(ACCOUNT_A)));
        assertFalse(storedAcl.contains(AwsCanonicalUserId.forAccount(ACCOUNT_B)));

        globalNs.deleteObjectTagging("shared-metadata-bucket", "object.txt");
        assertTrue(globalNs.getObjectTagging("shared-metadata-bucket", "object.txt").isEmpty());

        String currentKey = "shared-metadata-bucket/object.txt";
        String versionKey = S3Service.versionedKey("shared-metadata-bucket", "object.txt", versionId);
        S3Object ownerVersion = objects.getForAccount(ACCOUNT_A, versionKey)
                .orElseThrow(() -> new AssertionError("version vanished from owner partition"));
        assertEquals(retainUntil, ownerVersion.getRetainUntilDate());
        assertEquals(storedAcl, ownerVersion.getAcl());
        assertTrue(objects.getForAccount(ACCOUNT_A, currentKey).isPresent());
        assertTrue(objects.getForAccount(ACCOUNT_B, currentKey).isEmpty(),
                "cross-account metadata writes must not create a caller shadow object");
        assertTrue(objects.getForAccount(ACCOUNT_B, versionKey).isEmpty(),
                "cross-account version metadata writes must stay in the owner partition");
    }

    @Test
    void completeMultipartUploadCrossAccountStoresTheVersionInTheOwnerPartitionOnly() {
        Instance<RequestContext> ctx = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        S3Service globalNs = new S3Service(
                buckets, objects, Path.of("s3-gns-multipart-test"), true, true);

        caller.set(ACCOUNT_A);
        globalNs.createBucket("shared-multipart-bucket", "us-east-1");
        globalNs.putBucketVersioning("shared-multipart-bucket", "Enabled");

        caller.set(ACCOUNT_B);
        MultipartUpload upload = globalNs.initiateMultipartUpload(
                "shared-multipart-bucket", "object.bin", "application/octet-stream");
        globalNs.uploadPart("shared-multipart-bucket", "object.bin", upload.getUploadId(), 1,
                "payload".getBytes(UTF_8));
        String versionId = globalNs.completeMultipartUpload("shared-multipart-bucket", "object.bin",
                upload.getUploadId(), List.of(1), null, null).getVersionId();

        String currentKey = "shared-multipart-bucket/object.bin";
        String versionKey = S3Service.versionedKey("shared-multipart-bucket", "object.bin", versionId);
        assertTrue(objects.getForAccount(ACCOUNT_A, currentKey).isPresent());
        assertTrue(objects.getForAccount(ACCOUNT_A, versionKey).isPresent());
        assertTrue(objects.getForAccount(ACCOUNT_B, currentKey).isEmpty(),
                "a cross-account multipart completion must not create a caller shadow object");
        assertTrue(objects.getForAccount(ACCOUNT_B, versionKey).isEmpty(),
                "a cross-account multipart completion must not create a caller shadow version");
    }

    @Test
    void ownerPrivateMultipartUploadCanBeCompletedByAnotherAccount() {
        Instance<RequestContext> ctx = mutableContext();
        AccountAwareStorageBackend<Bucket> buckets =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        AccountAwareStorageBackend<S3Object> objects =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), ctx, DEFAULT_ACCT);
        S3Service globalNs = new S3Service(
                buckets, objects, Path.of("s3-gns-private-multipart-test"), true, true);

        String bucket = "shared-private-multipart-bucket";
        String key = "object.bin";
        caller.set(ACCOUNT_A);
        globalNs.createBucket(bucket, "us-east-1");
        MultipartUpload upload = globalNs.initiateMultipartUpload(bucket, key,
                "application/octet-stream", Map.of(), null, new PutObjectOptions().withAcl("private"));
        globalNs.uploadPart(bucket, key, upload.getUploadId(), 1, "payload".getBytes(UTF_8));

        caller.set(ACCOUNT_B);
        AwsException rejected = assertThrows(AwsException.class, () -> globalNs.initiateMultipartUpload(
                bucket, "unauthorized-private.bin", "application/octet-stream", Map.of(), null,
                new PutObjectOptions().withAcl("private")));
        assertEquals("AccessControlListNotSupported", rejected.getErrorCode());
        assertDoesNotThrow(() -> globalNs.completeMultipartUpload(
                bucket, key, upload.getUploadId(), List.of(1), null, null));

        assertTrue(objects.getForAccount(ACCOUNT_A, bucket + "/" + key).isPresent());
        assertTrue(objects.getForAccount(ACCOUNT_B, bucket + "/" + key).isEmpty());
    }
}
