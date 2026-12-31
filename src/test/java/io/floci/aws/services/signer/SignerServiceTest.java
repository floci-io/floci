package io.floci.aws.services.signer;

import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.signer.model.SigningJob;
import io.floci.aws.services.signer.model.SigningProfile;
import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockMakers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SignerServiceTest {

    private static final String REGION = "us-east-1";
    private static final String CERT_ARN = "arn:aws:acm:us-east-1:000000000000:certificate/abc";
    private static final Integer MAX_PAGE = Integer.valueOf(25);
    private static final String ACCOUNT = "000000000000";
    private static final String PROFILE_ARN =
            "arn:aws:signer:us-east-1:" + ACCOUNT + ":/signing-profiles/MyProfile";

    private static final String PAYLOAD = "{\"targetArtifact\": {\"size\": 1234}}";
    private static final String HASH = "ab".repeat(96);

    @TempDir
    private static Path tls;
    private static FlociCertificateAuthority authority;

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private final NotationSigner notation = new NotationSigner(() -> authority, objectMapper);
    private AccountAwareStorageBackend<SigningProfile> profiles;
    private AccountAwareStorageBackend<SigningJob> jobs;
    private SignerService service;
    private SignerService mockSigning;

    @BeforeAll
    static void createAuthority() {
        authority = FlociCertificateAuthority.loadOrCreate(tls);
    }

    @BeforeEach
    void setUp() {
        profiles = AccountAwareStorageBackend.inMemory(ACCOUNT);
        jobs = AccountAwareStorageBackend.inMemory(ACCOUNT);
        service = new SignerService(profiles, jobs, false, notation);
        mockSigning = new SignerService(profiles, jobs, true, notation);
    }

    @Test
    void putSigningProfileKeepsPlatformOverridesAndTags() throws Exception {
        SigningProfile created = service.putSigningProfile("MyProfile", profileRequest(), REGION);

        assertEquals(PROFILE_ARN, created.getArn());
        assertTrue(created.getProfileVersion().matches("[0-9a-zA-Z]{10}"));
        assertEquals(PROFILE_ARN + "/" + created.getProfileVersion(), created.getProfileVersionArn());
        assertEquals("AWSLambda-SHA384-ECDSA", created.getPlatformId());
        assertEquals("AWS Lambda", created.getPlatformDisplayName());
        assertEquals("Active", created.getStatus());
        assertEquals("DAYS", created.getSignatureValidityPeriodType());
        assertEquals(135, created.getSignatureValidityPeriodValue().intValue());
        assertEquals("SHA-384", created.getOverrides().path("signingConfiguration")
                .path("hashAlgorithm").asString());
        assertEquals("env", created.getTags().keySet().iterator().next());
    }

    @Test
    void putSigningProfileOnAnExistingNameMintsAVersionAndKeepsTagsItWasNotGiven() throws Exception {
        String firstVersion = service.putSigningProfile("MyProfile", profileRequest(), REGION)
                .getProfileVersion();
        SigningProfile second = service.putSigningProfile("MyProfile",
                objectMapper.readTree("{\"platformId\":\"AWSLambda-SHA384-ECDSA\"}"), REGION);

        assertFalse(firstVersion.equals(second.getProfileVersion()));
        assertEquals(1, second.getTags().size());
        assertEquals("test", second.getTags().get("env"));
        assertEquals("DAYS", second.getSignatureValidityPeriodType());
        assertEquals(135, second.getSignatureValidityPeriodValue().intValue());
    }

    @Test
    void putSigningProfileRejectsAnUnknownPlatformAndAnOutOfRangeValidity() throws Exception {
        AwsException platform = assertThrows(AwsException.class, () -> service.putSigningProfile(
                "MyProfile", objectMapper.readTree("{\"platformId\":\"Not-A-Platform\"}"), REGION));
        assertEquals("ValidationException", platform.getErrorCode());

        JsonNode tooLong = objectMapper.readTree("""
                {"platformId":"AWSLambda-SHA384-ECDSA",
                 "signatureValidityPeriod":{"type":"DAYS","value":9999}}
                """);
        AwsException validity = assertThrows(AwsException.class,
                () -> service.putSigningProfile("MyProfile", tooLong, REGION));
        assertEquals("ValidationException", validity.getErrorCode());

        AwsException name = assertThrows(AwsException.class,
                () -> service.putSigningProfile("bad name?", profileRequest(), REGION));
        assertEquals("ValidationException", name.getErrorCode());
    }

    @Test
    void revokeSigningProfileRecordsTheReasonAndRefusesAStaleVersion() throws Exception {
        SigningProfile profile = service.putSigningProfile("MyProfile", profileRequest(), REGION);
        String revoke = "{\"profileVersion\":\"" + profile.getProfileVersion()
                + "\",\"reason\":\"key compromise\",\"effectiveTime\":\"2026-01-01T00:00:00Z\"}";

        SigningProfile revoked = service.revokeSigningProfile("MyProfile",
                objectMapper.readTree(revoke), REGION);

        assertEquals("Revoked", revoked.getStatus());
        assertEquals("key compromise", revoked.getStatusReason());
        assertEquals(1767225600L, revoked.getRevocationEffectiveFrom().longValue());
        assertNotNull(revoked.getRevokedAt());

        JsonNode stale = objectMapper.readTree(
                "{\"profileVersion\":\"aaaaaaaaaa\",\"reason\":\"x\",\"effectiveTime\":\"2026-01-01T00:00:00Z\"}");
        AwsException refused = assertThrows(AwsException.class,
                () -> service.revokeSigningProfile("MyProfile", stale, REGION));
        assertEquals("ValidationException", refused.getErrorCode());
    }

    /**
     * A permission naming a role keeps it by unique id, as the profile's policy does ({@link KeptPrincipalFixture}):
     * once the role is deleted the permission is listed and decided as that id.
     */
    @Test
    void aProfilePermissionKeepsItsPrincipalByUniqueId(@TempDir Path iamDir) throws Exception {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(iamDir);
        service.useIamService(fixture.iam());
        SigningProfile profile = service.putSigningProfile("MyProfile", profileRequest(), REGION);
        service.addProfilePermission("MyProfile", objectMapper.readTree("{\"action\":\"signer:StartSigningJob\","
                + "\"principal\":\"" + KeptPrincipalFixture.ROLE_ARN + "\",\"statementId\":\"role\"}"), REGION);

        fixture.recreateRole("");
        assertEquals(fixture.roleId(), service.listProfilePermissions("MyProfile", REGION).getFirst().getPrincipal());
        assertEquals(fixture.roleId(), service.permissionsOn(profile.getArn()).getFirst().getPrincipal());
    }

    @Test
    void profilePermissionsMoveTheRevisionAndRequireTheCurrentOneToRemove() throws Exception {
        service.putSigningProfile("MyProfile", profileRequest(), REGION);
        String revisionId = service.addProfilePermission("MyProfile",
                objectMapper.readTree("{\"action\":\"signer:StartSigningJob\","
                        + "\"principal\":\"123456789012\",\"statementId\":\"cross-account\"}"), REGION);

        List<SigningProfile.ProfilePermission> permissions =
                service.listProfilePermissions("MyProfile", REGION);
        assertEquals(1, permissions.size());
        assertEquals("signer:StartSigningJob", permissions.get(0).getAction());
        assertNotNull(revisionId);

        AwsException stale = assertThrows(AwsException.class,
                () -> service.removeProfilePermission("MyProfile", "cross-account", "rev-1", REGION));
        assertEquals("ConflictException", stale.getErrorCode());

        String nextRevision = service.removeProfilePermission(
                "MyProfile", "cross-account", revisionId, REGION);
        assertFalse(revisionId.equals(nextRevision));
        assertTrue(service.listProfilePermissions("MyProfile", REGION).isEmpty());
    }

    @Test
    void aPermissionToSignAPayloadIsGrantedLikeTheOtherActions() throws Exception {
        service.putSigningProfile("MyProfile", profileRequest(), REGION);

        String revisionId = service.addProfilePermission("MyProfile", objectMapper.readTree(
                "{\"action\":\"signer:SignPayload\",\"principal\":\"123456789012\","
                        + "\"statementId\":\"sign-payload\"}"), REGION);

        List<SigningProfile.ProfilePermission> permissions =
                service.listProfilePermissions("MyProfile", REGION);
        assertEquals(1, permissions.size());
        assertEquals("signer:SignPayload", permissions.get(0).getAction());
        assertNotNull(revisionId);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.addProfilePermission("MyProfile", objectMapper.readTree(
                        "{\"action\":\"signer:DeleteSigningProfile\","
                                + "\"principal\":\"123456789012\",\"statementId\":\"bogus\"}"),
                        REGION));
        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void aJobFailsWhenNothingWritesTheSignedObject() throws Exception {
        service.putSigningProfile("MyProfile", profileRequest(), REGION);

        SigningJob job = service.startSigningJob(objectMapper.readTree(jobRequest("token-1")), REGION);

        assertEquals("Failed", job.getStatus());
        assertNull(job.getSignedObjectBucketName());
        assertNull(job.getSignedObjectKey());
        assertNull(job.getSignatureExpiresAt());
        assertTrue(job.getStatusReason().contains("does not sign artifacts"));
        assertEquals(job.getJobId(),
                service.describeSigningJob(job.getJobId(), REGION).getJobId());

        AwsException refused = assertThrows(AwsException.class, () -> service.revokeSignature(
                job.getJobId(), objectMapper.readTree("{\"reason\":\"x\"}"), REGION));
        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void aConfiguredMockJobSucceedsAndCanBeRevoked() throws Exception {
        SigningProfile profile = mockSigning.putSigningProfile("MyProfile", profileRequest(), REGION);

        SigningJob job = mockSigning.startSigningJob(
                objectMapper.readTree(jobRequest("token-mock")), REGION);

        assertEquals("Succeeded", job.getStatus());
        assertEquals(profile.getProfileVersion(), job.getProfileVersion());
        assertEquals("artifacts", job.getSourceBucketName());
        assertEquals("out/app.zip", job.getSignedObjectKey());
        assertEquals("signed", job.getSignedObjectBucketName());
        assertNotNull(job.getSignatureExpiresAt());

        SigningJob revoked = mockSigning.revokeSignature(job.getJobId(),
                objectMapper.readTree("{\"reason\":\"artifact withdrawn\"}"), REGION);
        assertTrue(revoked.isRevoked());
        assertEquals("artifact withdrawn", revoked.getRevocationReason());
    }

    /**
     * The cross-account permissions AddProfilePermission grants on a profile are those IAM takes as its policy, and
     * as the policy of a job signed with it; a profile the account does not hold grants nothing.
     */
    @Test
    void aProfilesPermissionsApplyToItAndToTheJobsSignedWithIt() throws Exception {
        SigningProfile profile = mockSigning.putSigningProfile("MyProfile", profileRequest(), REGION);
        mockSigning.addProfilePermission("MyProfile", objectMapper.readTree(
                "{\"action\":\"signer:GetSigningProfile\",\"principal\":\"111122223333\",\"statementId\":\"reader\"}"),
                REGION);
        SigningJob job = mockSigning.startSigningJob(objectMapper.readTree(jobRequest("token-permissions")), REGION);

        assertEquals(List.of("reader"), mockSigning.permissionsOn(profile.getArn()).stream()
                .map(SigningProfile.ProfilePermission::getStatementId).toList());
        assertEquals(List.of("reader"), mockSigning.permissionsOn(job.getJobArn()).stream()
                .map(SigningProfile.ProfilePermission::getStatementId).toList());
        assertEquals(List.of(), mockSigning.permissionsOn(
                "arn:aws:signer:us-east-1:" + ACCOUNT + ":/signing-profiles/Missing"));
    }

    /**
     * A permission of one profile version holds for that version alone: a job keeps the grants of the version that
     * signed it after the profile moves to a new version, and the profile has the grants of its own version.
     */
    @Test
    void aJobsGrantsAreThoseOfTheProfileVersionThatSignedIt() throws Exception {
        String first = mockSigning.putSigningProfile("MyProfile", profileRequest(), REGION).getProfileVersion();
        mockSigning.addProfilePermission("MyProfile", objectMapper.readTree("{\"action\":\"signer:RevokeSignature\","
                + "\"principal\":\"111122223333\",\"statementId\":\"first\",\"profileVersion\":\"" + first + "\"}"), REGION);
        SigningJob job = mockSigning.startSigningJob(objectMapper.readTree(jobRequest("token-first")), REGION);
        SigningProfile second = mockSigning.putSigningProfile("MyProfile", profileRequest(), REGION);
        mockSigning.addProfilePermission("MyProfile", objectMapper.readTree("{\"action\":\"signer:RevokeSignature\","
                + "\"principal\":\"111122223333\",\"statementId\":\"second\",\"profileVersion\":\""
                + second.getProfileVersion() + "\"}"), REGION);

        assertEquals(List.of("first"), mockSigning.permissionsOn(job.getJobArn()).stream()
                .map(SigningProfile.ProfilePermission::getStatementId).toList());
        assertEquals(List.of("second"), mockSigning.permissionsOn(second.getArn()).stream()
                .map(SigningProfile.ProfilePermission::getStatementId).toList());
    }

    /** A job another account owns, revoked by its {@code jobOwner}, is saved in that account and not the caller's. */
    @Test
    void aJobRevokedByItsOwnerStaysInItsOwnersAccount() throws Exception {
        mockSigning.putSigningProfile("MyProfile", profileRequest(), REGION);
        SigningJob job = mockSigning.startSigningJob(objectMapper.readTree(jobRequest("token-owner")), REGION);
        String key = REGION + "::" + job.getJobId();
        jobs.putForAccount("111122223333", key, job);
        jobs.delete(key);

        SigningJob revoked = mockSigning.revokeSignature(job.getJobId(),
                objectMapper.readTree("{\"jobOwner\":\"111122223333\",\"reason\":\"withdrawn\"}"), REGION);

        assertTrue(revoked.isRevoked());
        assertTrue(jobs.getForAccount("111122223333", key).orElseThrow().isRevoked());
        assertTrue(jobs.get(key).isEmpty());
    }

    @Test
    void startSigningJobRefusesARevokedProfileAndAMissingSource() throws Exception {
        SigningProfile profile = service.putSigningProfile("MyProfile", profileRequest(), REGION);
        service.revokeSigningProfile("MyProfile", objectMapper.readTree(
                "{\"profileVersion\":\"" + profile.getProfileVersion()
                        + "\",\"reason\":\"retired\",\"effectiveTime\":\"2026-01-01T00:00:00Z\"}"),
                REGION);

        AwsException revoked = assertThrows(AwsException.class, () -> service.startSigningJob(
                objectMapper.readTree("{\"profileName\":\"MyProfile\",\"source\":{\"s3\":"
                        + "{\"bucketName\":\"a\",\"key\":\"k\",\"version\":\"1\"}},"
                        + "\"destination\":{\"s3\":{\"bucketName\":\"b\"}},"
                        + "\"clientRequestToken\":\"token-revoked\"}"), REGION));
        assertEquals("ValidationException", revoked.getErrorCode());

        service.putSigningProfile("Other", profileRequest(), REGION);
        AwsException noVersion = assertThrows(AwsException.class, () -> service.startSigningJob(
                objectMapper.readTree("{\"profileName\":\"Other\",\"source\":{\"s3\":"
                        + "{\"bucketName\":\"a\",\"key\":\"k\"}},"
                        + "\"destination\":{\"s3\":{\"bucketName\":\"b\"}},"
                        + "\"clientRequestToken\":\"token-no-version\"}"), REGION));
        assertEquals("ValidationException", noVersion.getErrorCode());
    }

    @Test
    void listsPageAndFilterByPlatformAndRegion() throws Exception {
        service.putSigningProfile("Alpha", profileRequest(), REGION);
        service.putSigningProfile("Beta", profileRequest(), REGION);
        service.putSigningProfile("Gamma", objectMapper.readTree(
                "{\"platformId\":\"Notation-OCI-SHA384-ECDSA\"}"), REGION);

        SignerService.Page<SigningProfile> firstPage =
                service.listSigningProfiles(REGION, null, null, false, 2, null);
        assertEquals(2, firstPage.items().size());
        assertEquals("Alpha", firstPage.items().get(0).getProfileName());
        assertNotNull(firstPage.nextToken());

        SignerService.Page<SigningProfile> secondPage =
                service.listSigningProfiles(REGION, null, null, false, 2, firstPage.nextToken());
        assertEquals(1, secondPage.items().size());
        assertEquals("Gamma", secondPage.items().get(0).getProfileName());
        assertNull(secondPage.nextToken());

        SignerService.Page<SigningProfile> byPlatform = service.listSigningProfiles(
                REGION, "Notation-OCI-SHA384-ECDSA", null, false, MAX_PAGE, null);
        assertEquals(1, byPlatform.items().size());

        assertTrue(service.listSigningProfiles("eu-west-1", null, null, false, MAX_PAGE, null)
                .items().isEmpty());
    }

    @Test
    void tagsAreManagedThroughTheSharedTagHandler() throws Exception {
        service.putSigningProfile("MyProfile", profileRequest(), REGION);

        service.tagResource(REGION, PROFILE_ARN, Map.of("team", "platform"));
        Map<String, String> tags = service.listTags(REGION, PROFILE_ARN);
        assertEquals("platform", tags.get("team"));
        assertEquals("test", tags.get("env"));

        service.untagResource(REGION, PROFILE_ARN, List.of("env"));
        assertEquals(Map.of("team", "platform"), service.listTags(REGION, PROFILE_ARN));

        assertEquals("signer", service.serviceKey());
    }

    /**
     * IAM's tag lookup reads the tags of the profile whose ARN it is given, as tag calls leave them, and those of a
     * profile stored before storage was account-aware, in place, without migrating it; nothing for an ARN of another
     * account or Region, or of no profile.
     */
    @Test
    void storedTagsAreTheTagsOfTheProfileTheArnNames() throws Exception {
        service.putSigningProfile("MyProfile", profileRequest(), REGION);
        service.tagResource(REGION, PROFILE_ARN, Map.of("team", "data"));
        service.untagResource(REGION, PROFILE_ARN, List.of("env"));

        InMemoryStorage<String, SigningProfile> raw = new InMemoryStorage<>();
        SignerService legacyStore = new SignerService(new AccountAwareStorageBackend<>(raw, null, ACCOUNT), jobs,
                false, notation);
        SigningProfile legacy = new SigningProfile();
        legacy.setProfileName("Legacy");
        legacy.setArn("arn:aws:signer:us-east-1:" + ACCOUNT + ":/signing-profiles/Legacy");
        legacy.setTags(Map.of("tier", "web"));
        raw.put(REGION + "::Legacy", legacy);

        assertEquals(Map.of("team", "data"), service.storedTags(PROFILE_ARN));
        assertEquals(Map.of("tier", "web"), legacyStore.storedTags(legacy.getArn()));
        assertTrue(raw.get(REGION + "::Legacy").isPresent());
        assertEquals(Map.of(), service.storedTags(PROFILE_ARN.replace(ACCOUNT, "111122223333")));
        assertEquals(Map.of(), service.storedTags(PROFILE_ARN.replace("us-east-1", "eu-west-1")));
        assertEquals(Map.of(), service.storedTags(PROFILE_ARN + "0"));
        assertEquals(Map.of(), service.storedTags("arn:aws:acm:us-east-1:" + ACCOUNT + ":certificate/MyProfile"));
    }

    /**
     * A request's {@code profileOwner} or {@code jobOwner} names the account its profile or job is read in, as AWS
     * reads it: another account's profile of that name, never the caller's own; one that account does not hold is
     * not found, and an owner that is no account id is refused.
     */
    @Test
    void anOwnerMemberNamesTheAccountItsResourceIsReadIn() throws Exception {
        SigningProfile own = service.putSigningProfile("MyProfile", profileRequest(), REGION);
        SigningProfile foreign = new SigningProfile();
        foreign.setProfileName("MyProfile");
        foreign.setArn("arn:aws:signer:us-east-1:111122223333:/signing-profiles/MyProfile");
        foreign.setStatus("Active");
        profiles.putForAccount("111122223333", REGION + "::MyProfile", foreign);

        assertEquals(foreign.getArn(), service.getSigningProfile("MyProfile", "111122223333", REGION).getArn());
        assertEquals(own.getArn(), service.getSigningProfile("MyProfile", ACCOUNT, REGION).getArn());
        assertEquals(own.getArn(), service.getSigningProfile("MyProfile", null, REGION).getArn());
        AwsException none = assertThrows(AwsException.class,
                () -> service.getSigningProfile("MyProfile", "444455556666", REGION));
        assertEquals("ResourceNotFoundException", none.getErrorCode());
        AwsException invalid = assertThrows(AwsException.class,
                () -> service.getSigningProfile("MyProfile", "mine", REGION));
        assertEquals("ValidationException", invalid.getErrorCode());
        AwsException noJob = assertThrows(AwsException.class, () -> service.revokeSignature("job-1",
                objectMapper.readTree("{\"jobOwner\":\"111122223333\",\"reason\":\"compromised\"}"), REGION));
        assertEquals("ResourceNotFoundException", noJob.getErrorCode());
    }

    @Test
    void cancelKeepsTheProfileAsCanceledAndStopsNewJobs() throws Exception {
        SigningProfile active = service.putSigningProfile("MyProfile", profileRequest(), REGION);

        service.cancelSigningProfile("MyProfile", REGION);

        SigningProfile canceled = service.getSigningProfile("MyProfile", REGION);
        assertEquals("Canceled", canceled.getStatus());
        assertEquals(active.getArn(), canceled.getArn());
        assertEquals(active.getProfileVersion(), canceled.getProfileVersion());
        assertTrue(service.listSigningProfiles(REGION, null, null, null, MAX_PAGE, null).items().isEmpty());
        assertEquals(1, service.listSigningProfiles(REGION, null, null, true, MAX_PAGE, null)
                .items().size());
        assertEquals(1, service.listSigningProfiles(REGION, null, List.of("Canceled"), null,
                MAX_PAGE, null).items().size());

        AwsException noJob = assertThrows(AwsException.class,
                () -> service.startSigningJob(objectMapper.readTree(jobRequest("token-canceled")), REGION));
        assertEquals("ValidationException", noJob.getErrorCode());

        // Cancelling again is a no-op, and a put brings the name back as a new active version.
        service.cancelSigningProfile("MyProfile", REGION);
        assertEquals("Canceled", service.getSigningProfile("MyProfile", REGION).getStatus());
        assertEquals("Active", service.putSigningProfile("MyProfile", profileRequest(), REGION)
                .getStatus());
    }

    @Test
    void aRevokedProfileCannotBeCanceledAndForeignArnsAreRefused() throws Exception {
        SigningProfile profile = service.putSigningProfile("MyProfile", profileRequest(), REGION);
        service.revokeSigningProfile("MyProfile", objectMapper.readTree(
                "{\"profileVersion\":\"" + profile.getProfileVersion()
                        + "\",\"reason\":\"retired\",\"effectiveTime\":\"2026-01-01T00:00:00Z\"}"),
                REGION);

        AwsException revoked = assertThrows(AwsException.class,
                () -> service.cancelSigningProfile("MyProfile", REGION));
        assertEquals("ConflictException", revoked.getErrorCode());

        AwsException foreign = assertThrows(AwsException.class, () -> service.listTags(REGION,
                "arn:aws:signer:us-east-1:" + ACCOUNT + ":/signing-jobs/not-a-profile"));
        assertEquals("ValidationException", foreign.getErrorCode());
    }

    private JsonNode profileRequest() throws Exception {
        return objectMapper.readTree("""
                {"platformId":"AWSLambda-SHA384-ECDSA",
                 "signingMaterial":{"certificateArn":"arn:aws:acm:us-east-1:000000000000:certificate/abc"},
                 "signatureValidityPeriod":{"type":"DAYS","value":135},
                 "overrides":{"signingConfiguration":{"hashAlgorithm":"SHA-384"},
                              "signingImageFormat":"JSON"},
                 "signingParameters":{"SignatureFormat":"SHA-384"},
                 "tags":{"env":"test"}}
                """);
    }

    @Test
    void rePuttingAProfileKeepsTheMembersTheRequestOmits() throws Exception {
        service.putSigningProfile("MyProfile", profileRequest(), REGION);

        service.putSigningProfile("MyProfile", objectMapper.readTree(
                "{\"platformId\":\"AWSLambda-SHA384-ECDSA\"}"), REGION);

        SigningProfile reread = service.getSigningProfile("MyProfile", REGION);
        assertEquals(CERT_ARN, reread.getSigningMaterialCertificateArn());
        assertEquals("SHA-384", reread.getOverrides().path("signingConfiguration")
                .path("hashAlgorithm").asString());
        assertEquals("SHA-384", reread.getSigningParameters().get("SignatureFormat"));
    }

    @Test
    void tagKeysFollowTheAwsPattern() throws Exception {
        SigningProfile profile = service.putSigningProfile("MyProfile", objectMapper.readTree("""
                {"platformId":"AWSLambda-SHA384-ECDSA",
                 "tags":{"Env1":"a","k8s-app":"b","owner/team:x":"c"}}
                """), REGION);

        assertEquals("a", profile.getTags().get("Env1"));
        assertEquals("b", profile.getTags().get("k8s-app"));

        for (String rejected : new String[] {"Cost Center", "owner@team"}) {
            AwsException e = assertThrows(AwsException.class, () -> service.putSigningProfile(
                    "MyProfile", objectMapper.readTree("{\"platformId\":\"AWSLambda-SHA384-ECDSA\","
                            + "\"tags\":{\"" + rejected + "\":\"x\"}}"), REGION));
            assertEquals("ValidationException", e.getErrorCode(), rejected);
        }
    }

    @Test
    void theClientRequestTokenMakesStartSigningJobIdempotent() throws Exception {
        service.putSigningProfile("MyProfile", profileRequest(), REGION);
        JsonNode request = objectMapper.readTree(jobRequest("token-same"));

        SigningJob first = service.startSigningJob(request, REGION);
        SigningJob retried = service.startSigningJob(request, REGION);

        assertEquals(first.getJobId(), retried.getJobId());
        assertEquals(1, service.listSigningJobs(REGION, null, null, null, MAX_PAGE, null).items().size());

        AwsException missingToken = assertThrows(AwsException.class,
                () -> service.startSigningJob(objectMapper.readTree("""
                        {"profileName":"MyProfile",
                         "source":{"s3":{"bucketName":"artifacts","key":"app.zip","version":"1"}},
                         "destination":{"s3":{"bucketName":"signed"}}}
                        """), REGION));
        assertEquals("ValidationException", missingToken.getErrorCode());
    }

    @Test
    void anArnFromAnotherAccountIsRefused() throws Exception {
        service.putSigningProfile("MyProfile", profileRequest(), REGION);

        AwsException foreign = assertThrows(AwsException.class, () -> service.listTags(REGION,
                "arn:aws:signer:us-east-1:999999999999:/signing-profiles/MyProfile"));

        assertEquals("ResourceNotFoundException", foreign.getErrorCode());
        assertEquals("test", service.listTags(REGION, PROFILE_ARN).get("env"));
    }

    @Test
    void aJobWithoutAValidityPeriodUsesTheDefaultSignerApplies() throws Exception {
        service.putSigningProfile("MyProfile", objectMapper.readTree(
                "{\"platformId\":\"AWSLambda-SHA384-ECDSA\"}"), REGION);

        Instant createdAt = Instant.parse("2027-01-31T12:00:00Z");
        SigningJob job;
        try (MockedStatic<Instant> clock = Mockito.mockStatic(Instant.class,
                Mockito.withSettings().mockMaker(MockMakers.INLINE).defaultAnswer(Mockito.CALLS_REAL_METHODS))) {
            clock.when(Instant::now).thenReturn(createdAt);
            job = mockSigning.startSigningJob(objectMapper.readTree(jobRequest("token-default")), REGION);
        }

        assertEquals(createdAt.getEpochSecond(), job.getCreatedAt());
        assertEquals(Instant.parse("2038-04-30T12:00:00Z").getEpochSecond(), job.getSignatureExpiresAt());
    }

    @Test
    void aJobOnAPlatformWithoutRevocationCannotBeRevoked() throws Exception {
        mockSigning.putSigningProfile("IotProfile", objectMapper.readTree(
                "{\"platformId\":\"AWSIoTDeviceManagement-SHA256-ECDSA\"}"), REGION);
        SigningJob job = mockSigning.startSigningJob(
                objectMapper.readTree(jobRequest("token-iot", "IotProfile")), REGION);

        assertNull(job.getSignatureExpiresAt());
        AwsException refused = assertThrows(AwsException.class, () -> mockSigning.revokeSignature(
                job.getJobId(), objectMapper.readTree("{\"reason\":\"x\"}"), REGION));
        assertEquals("ValidationException", refused.getErrorCode());
    }

    @Test
    void aPayloadIsSignedIntoANotationEnvelope() throws Exception {
        SigningProfile profile = notationProfile();

        SignerService.SignedPayload signed = service.signPayload(payloadRequest(PAYLOAD), REGION);

        SigningJob job = signed.job();
        assertEquals(Map.of("com.amazonaws.signer.signingProfileVersion", profile.getProfileVersionArn(),
                "com.amazonaws.signer.signingJob", job.getJobArn()), signed.metadata());
        JsonNode envelope = objectMapper.readTree(signed.signature());
        assertEquals(PAYLOAD, new String(decoded(envelope, "payload"), StandardCharsets.UTF_8));
        JsonNode header = objectMapper.readTree(decoded(envelope, "protected"));
        assertEquals("ES384", header.path("alg").asString());
        assertEquals("application/vnd.cncf.notary.payload.v1+json", header.path("cty").asString());
        assertEquals("notary.x509.signingAuthority", header.path("io.cncf.notary.signingScheme").asString());
        assertEquals("com.amazonaws.signer.notation.plugin",
                header.path("io.cncf.notary.verificationPlugin").asString());
        assertEquals(job.getJobArn(), header.path("com.amazonaws.signer.signingJob").asString());
        assertEquals(Instant.ofEpochSecond(job.getCreatedAt()).toString(),
                header.path("io.cncf.notary.authenticSigningTime").asString());
        assertEquals(Instant.ofEpochSecond(job.getSignatureExpiresAt()).toString(),
                header.path("io.cncf.notary.expiry").asString());
        assertEquals(6, header.path("crit").size());
        header.path("crit").forEach(name -> assertTrue(header.has(name.asString()), name.asString()));

        JsonNode chain = envelope.path("header").path("x5c");
        assertEquals(2, chain.size());
        X509Certificate leaf = certificate(chain.get(0));
        assertEquals(authority.certificate(), certificate(chain.get(1)));
        leaf.verify(authority.certificate().getPublicKey());
        assertEquals(List.of("1.3.6.1.5.5.7.3.3"), leaf.getExtendedKeyUsage());
        Signature signature = Signature.getInstance("SHA384withECDSAinP1363Format");
        signature.initVerify(leaf.getPublicKey());
        signature.update((envelope.path("protected").asString() + "." + envelope.path("payload").asString())
                .getBytes(StandardCharsets.US_ASCII));
        assertTrue(signature.verify(decoded(envelope, "signature")));

        SigningJob stored = service.describeSigningJob(job.getJobId(), REGION);
        assertEquals("Succeeded", stored.getStatus());
        assertEquals("Completed signing.", stored.getStatusReason());
    }

    /** The first use of the CA creates it, which can take longer than a second. */
    @Test
    void theFirstSignaturesChainIsValidAtItsSigningTime(@TempDir Path unused) throws Exception {
        SignerService first = new SignerService(profiles, jobs, false,
                new NotationSigner(() -> FlociCertificateAuthority.loadOrCreate(unused), objectMapper));
        notationProfile();
        SignerService.SignedPayload signed = first.signPayload(payloadRequest(PAYLOAD), REGION);
        Date signedAt = Date.from(Instant.ofEpochSecond(signed.job().getCreatedAt()));
        for (JsonNode der : objectMapper.readTree(signed.signature()).path("header").path("x5c")) {
            certificate(der).checkValidity(signedAt);
        }
    }

    @Test
    void aPayloadThatCannotBeSignedLeavesNoJob() throws Exception {
        assertRefused("ResourceNotFoundException", "Signing profile Notation does not exist.",
                () -> service.signPayload(payloadRequest(PAYLOAD), REGION));
        notationProfile();
        assertRefused("ValidationException", "Payload does not meet size requirements: [1B - 4096B]",
                () -> service.signPayload(payloadRequest("x".repeat(4097)), REGION));
        assertRefused("ValidationException", "Payload does not meet size requirements: [1B - 4096B]",
                () -> service.signPayload(payloadRequest(""), REGION));
        ObjectNode otherFormat = payloadRequest(PAYLOAD).put("payloadFormat", "text/plain");
        assertRefused("ValidationException",
                "payloadFormat text/plain is not application/vnd.cncf.notary.payload.v1+json.",
                () -> service.signPayload(otherFormat, REGION));
        service.putSigningProfile("MyProfile", profileRequest(), REGION);
        assertRefused("ValidationException", "Signing platform AWSLambda-SHA384-ECDSA does not sign payloads.",
                () -> service.signPayload(payloadRequest(PAYLOAD).put("profileName", "MyProfile"), REGION));
        service.cancelSigningProfile("Notation", REGION);
        assertRefused("ValidationException", "Signing profile with name: Notation is in state Canceled",
                () -> service.signPayload(payloadRequest(PAYLOAD), REGION));
        assertTrue(service.listSigningJobs(REGION, null, null, null, MAX_PAGE, null).items().isEmpty());
    }

    @Test
    void aRevokedSignatureAndProfileVersionAreReported() throws Exception {
        SigningProfile profile = notationProfile();
        String versionArn = profile.getProfileVersionArn();
        SigningJob job = service.signPayload(payloadRequest(PAYLOAD), REGION).job();
        SigningJob other = service.signPayload(payloadRequest(PAYLOAD), REGION).job();
        assertEquals(List.of(), revocations("2026-06-01T00:00:00Z", versionArn, job.getJobArn()));

        service.revokeSignature(job.getJobId(), objectMapper.readTree("{\"reason\":\"x\"}"), REGION);
        assertEquals(List.of(job.getJobArn()), revocations("2026-06-01T00:00:00Z", versionArn, job.getJobArn()));
        assertEquals(List.of(), revocations("2026-06-01T00:00:00Z", versionArn, other.getJobArn()));

        service.revokeSigningProfile("Notation", objectMapper.createObjectNode()
                .put("profileVersion", profile.getProfileVersion()).put("reason", "x")
                .put("effectiveTime", "2026-05-01T00:00:00Z"), REGION);
        assertEquals(List.of(versionArn), revocations("2026-06-01T00:00:00Z", versionArn, other.getJobArn()));
        assertEquals(List.of(), revocations("2026-04-30T23:59:59Z", versionArn, other.getJobArn()));

        String newVersionArn = notationProfile().getProfileVersionArn();
        assertEquals(List.of(versionArn), revocations("2026-06-01T00:00:00Z", versionArn, other.getJobArn()));
        assertEquals(List.of(), revocations("2026-06-01T00:00:00Z", newVersionArn, other.getJobArn()));
    }

    @Test
    void revocationStatusRefusesWhatAwsRefuses() {
        String version = "arn:aws:signer:us-east-1:111122223333:/signing-profiles/n/aaaaaaaaaa";
        String job = "arn:aws:signer:us-east-1:111122223333:/signing-jobs/aaaaaaaaaaaaaaaaaaaa";
        String past = "2026-06-01T00:00:00Z";
        assertEquals(List.of(), revocations(past, version, job));
        assertRefused("ValidationException", "Invalid profileVersionArn: " + job,
                () -> revocations(past, job, job));
        assertRefused("ValidationException",
                "Invalid signatureTimestamp: 2066-01-02T03:04:05Z must be earlier than present time",
                () -> revocations("2066-01-02T03:04:05Z", version, job));
        assertRefused("ValidationException", "certificateHashes must not be null or empty",
                () -> service.getRevocationStatus(past, "Notation-OCI-SHA384-ECDSA", version, job, List.of()));
        for (int length : new int[] {127, 257}) {
            String hash = "a".repeat(length);
            assertRefused("ValidationException",
                    "Certificate hash " + hash + " must be hexadecimal and between 128 and 256 bits long",
                    () -> service.getRevocationStatus(past, "Notation-OCI-SHA384-ECDSA", version, job,
                            List.of(hash)));
        }
        assertRefused("ValidationException", "1 validation error detected: Value 'bad platform!' at 'platformId' "
                        + "failed to satisfy constraint: Member must satisfy regular expression pattern: "
                        + "^[a-zA-Z0-9_-]+$",
                () -> service.getRevocationStatus(past, "bad platform!", version, job, List.of(HASH)));
        assertRefused("ValidationException", "Invalid platformId: MyMadeUpPlatform-123_x",
                () -> service.getRevocationStatus(past, "MyMadeUpPlatform-123_x", version, job, List.of(HASH)));
        assertEquals(List.of(), service.getRevocationStatus(past, "Notation-OCI-SHA384-ECDSA", version, job,
                Collections.nCopies(5, HASH)));
        assertRefused("ValidationException", "certificateHashes must not contain more than 5 hashes",
                () -> service.getRevocationStatus(past, "Notation-OCI-SHA384-ECDSA", version, job,
                        Collections.nCopies(6, HASH)));
        String longJob = job + "j".repeat(2049 - job.length());
        assertRefused("ValidationException", "1 validation error detected: Value '" + longJob + "' at 'jobArn' "
                        + "failed to satisfy constraint: Member must have length less than or equal to 2048",
                () -> revocations(past, version, longJob));
    }

    private List<String> revocations(String signedAt, String versionArn, String jobArn) {
        return service.getRevocationStatus(signedAt, "Notation-OCI-SHA384-ECDSA", versionArn, jobArn, List.of(HASH));
    }

    private SigningProfile notationProfile() {
        return service.putSigningProfile("Notation",
                objectMapper.createObjectNode().put("platformId", "Notation-OCI-SHA384-ECDSA"), REGION);
    }

    private ObjectNode payloadRequest(String payload) {
        return objectMapper.createObjectNode().put("profileName", "Notation")
                .put("payload", payload.getBytes(StandardCharsets.UTF_8))
                .put("payloadFormat", "application/vnd.cncf.notary.payload.v1+json");
    }

    private static byte[] decoded(JsonNode envelope, String member) {
        return Base64.getUrlDecoder().decode(envelope.path(member).asString());
    }

    private static X509Certificate certificate(JsonNode der) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(
                new ByteArrayInputStream(Base64.getDecoder().decode(der.asString())));
    }

    private static void assertRefused(String code, String message, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals(code, refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }

    private static String jobRequest(String token) {
        return jobRequest(token, "MyProfile");
    }

    private static String jobRequest(String token, String profileName) {
        return "{\"profileName\":\"" + profileName + "\","
                + "\"source\":{\"s3\":{\"bucketName\":\"artifacts\",\"key\":\"app.zip\",\"version\":\"1\"}},"
                + "\"destination\":{\"s3\":{\"bucketName\":\"signed\",\"prefix\":\"out/\"}},"
                + "\"clientRequestToken\":\"" + token + "\"}";
    }
}
