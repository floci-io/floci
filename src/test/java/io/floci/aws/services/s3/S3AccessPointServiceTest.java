package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestEndpoint;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.model.S3AccessPoint;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class S3AccessPointServiceTest {

    /** The operation a policy is put with, as S3 Control's model names it and the route tables resolve it. */
    private static final String PUT_ACCESS_POINT_POLICY = "PutAccessPointPolicy";
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private S3Service s3Service;
    private Instance<RequestContext> ctxInstance;
    private AccountAwareStorageBackend<S3AccessPoint> store;
    private S3AccessPointService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        s3Service = mock(S3Service.class);
        when(s3Service.findBucketRegionForAccount(ACCOUNT, "my-bucket")).thenReturn(Optional.of(REGION));
        when(s3Service.findBucketRegionForAccount(ACCOUNT, "other-bucket")).thenReturn(Optional.of(REGION));
        when(s3Service.findBucketRegionForAccount(ACCOUNT, "no-such-bucket")).thenReturn(Optional.empty());
        when(s3Service.accountBlockPublicAccess(anyString())).thenReturn(S3BlockPublicAccessSettings.NONE);

        RequestContext requestContext = new RequestContext();
        requestContext.setAccountId(ACCOUNT);
        ctxInstance = mock(Instance.class);
        when(ctxInstance.isResolvable()).thenReturn(true);
        when(ctxInstance.get()).thenReturn(requestContext);

        store = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), ctxInstance, ACCOUNT);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        service = new S3AccessPointService(store, s3Service, regionResolver, new ObjectMapper());
    }

    @Test
    void createGetListAndDeleteAccessPoint() {
        S3AccessPoint created = service.create("my-ap", "my-bucket", ACCOUNT, null, null, null);
        assertEquals("my-ap", created.getName());
        assertEquals("my-bucket", created.getBucket());
        assertEquals(ACCOUNT, created.getAccountId());
        assertEquals(ACCOUNT, created.getBucketAccountId());
        assertEquals(REGION, created.getRegion());
        assertEquals("Internet", created.getNetworkOrigin());
        assertEquals("arn:aws:s3:us-east-1:000000000000:accesspoint/my-ap", created.arn());
        assertTrue(created.getAlias().endsWith("-s3alias"));
        assertTrue(created.getAlias().length() <= 63);
        assertNotNull(created.getCreationDate());

        // Default PAB is all-true
        S3BlockPublicAccessSettings pab =
                S3BlockPublicAccessSettings.parse(created.getPublicAccessBlockConfiguration());
        assertTrue(pab.blockPublicAcls());
        assertTrue(pab.ignorePublicAcls());
        assertTrue(pab.blockPublicPolicy());
        assertTrue(pab.restrictPublicBuckets());

        assertEquals(created.arn(), service.get("my-ap", ACCOUNT, REGION).arn());
        assertTrue(service.findByAlias(created.getAlias()).isPresent());
        assertTrue(service.findByArn(created.arn()).isPresent());
        assertTrue(service.findByArn(created.arn() + "/object/foo").isEmpty());
        assertTrue(service.findByArn(created.arn() + "/").isEmpty());
        assertTrue(service.findByArn("arn:aws:s3:us-east-1:" + ACCOUNT + ":accesspoint:my-ap").isEmpty());
        assertTrue(service.hasAccessPointsForBucket(ACCOUNT, "my-bucket"));

        service.create("vpc-ap", "other-bucket", ACCOUNT, null, "vpc-12345678", null);
        S3AccessPoint vpcAp = service.get("vpc-ap", ACCOUNT, REGION);
        assertEquals("VPC", vpcAp.getNetworkOrigin());
        assertEquals("vpc-12345678", vpcAp.getVpcId());

        PaginatedResult<S3AccessPoint> filtered = service.list(ACCOUNT, REGION, "my-bucket", null, null);
        assertEquals(1, filtered.items().size());
        assertEquals("my-ap", filtered.items().getFirst().getName());

        PaginatedResult<S3AccessPoint> page1 = service.list(ACCOUNT, REGION, null, 1, null);
        assertEquals(1, page1.items().size());
        assertNotNull(page1.nextToken());
        PaginatedResult<S3AccessPoint> page2 = service.list(ACCOUNT, REGION, null, 1, page1.nextToken());
        assertEquals(1, page2.items().size());

        service.delete("my-ap", ACCOUNT, REGION);
        assertFalse(service.hasAccessPointsForBucket(ACCOUNT, "my-bucket"));
        assertTrue(service.findByAlias(created.getAlias()).isEmpty());

        AwsException notFound = assertThrows(AwsException.class, () -> service.get("my-ap", ACCOUNT, REGION));
        assertEquals("NoSuchAccessPoint", notFound.getErrorCode());
        assertEquals(404, notFound.getHttpStatus());
    }

    @Test
    void aliasRespectsDns63CharLimitForMaxLengthNames() {
        String longName = "a".repeat(50);
        S3AccessPoint ap = service.create(longName, "my-bucket", ACCOUNT, null, null, null);
        assertTrue(ap.getAlias().endsWith("-s3alias"));
        assertTrue(ap.getAlias().length() <= 63, "Alias exceeded 63 chars: " + ap.getAlias());
    }

    @Test
    void createValidatesNameDuplicateAndBucket() {
        AwsException upper = assertThrows(AwsException.class,
                () -> service.create("UPPER_CASE", "my-bucket", ACCOUNT, null, null, null));
        assertEquals("InvalidURI", upper.getErrorCode());
        assertEquals(400, upper.getHttpStatus());

        AwsException tooLong = assertThrows(AwsException.class,
                () -> service.create("a".repeat(51), "my-bucket", ACCOUNT, null, null, null));
        assertEquals("InvalidURI", tooLong.getErrorCode());
        assertEquals(400, tooLong.getHttpStatus());

        AwsException tooShort = assertThrows(AwsException.class,
                () -> service.create("ab", "my-bucket", ACCOUNT, null, null, null));
        assertEquals("InvalidRequest", tooShort.getErrorCode());
        assertEquals("Your Amazon S3 AccessPoint name is invalid", tooShort.getMessage());
        assertEquals(400, tooShort.getHttpStatus());

        // Reserved -s3alias and -ext-s3alias suffixes are rejected; consecutive hyphens are permitted
        AwsException reservedSuffix = assertThrows(AwsException.class,
                () -> service.create("reports-s3alias", "my-bucket", ACCOUNT, null, null, null));
        assertEquals("InvalidRequest", reservedSuffix.getErrorCode());
        assertEquals("Your Amazon S3 AccessPoint name is invalid", reservedSuffix.getMessage());
        assertEquals(400, reservedSuffix.getHttpStatus());

        AwsException reservedExtSuffix = assertThrows(AwsException.class,
                () -> service.create("reports-ext-s3alias", "my-bucket", ACCOUNT, null, null, null));
        assertEquals("InvalidRequest", reservedExtSuffix.getErrorCode());
        assertEquals(400, reservedExtSuffix.getHttpStatus());

        S3AccessPoint doubleHyphen = service.create("reports--2026", "my-bucket", ACCOUNT, null, null, null);
        assertEquals("reports--2026", doubleHyphen.getName());
        service.delete("reports--2026", ACCOUNT, REGION);

        AwsException missingBucket = assertThrows(AwsException.class,
                () -> service.create("valid-ap", "no-such-bucket", ACCOUNT, null, null, null));
        assertEquals("InvalidRequest", missingBucket.getErrorCode());
        assertEquals("Amazon S3 AccessPoint can only be created for existing bucket", missingBucket.getMessage());
        assertEquals(400, missingBucket.getHttpStatus());

        service.create("dup-ap", "my-bucket", ACCOUNT, null, null, null);
        AwsException duplicate = assertThrows(AwsException.class,
                () -> service.create("dup-ap", "my-bucket", ACCOUNT, null, null, null));
        assertEquals("AccessPointAlreadyOwnedByYou", duplicate.getErrorCode());
        assertEquals(409, duplicate.getHttpStatus());
    }

    @Test
    void policyLifecycleAndBlockPublicPolicyEnforcement() {
        String publicPolicy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":"*","Action":"s3:GetObject",
                   "Resource":"arn:aws:s3:us-east-1:000000000000:accesspoint/%s/object/*"}]}""";
        String restrictedPolicy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::000000000000:root"},"Action":"s3:GetObject",
                   "Resource":"arn:aws:s3:us-east-1:000000000000:accesspoint/priv-ap/object/*"}]}""";

        // Default PAB blocks public policies
        service.create("priv-ap", "my-bucket", ACCOUNT, null, null, null);
        AwsException blocked = assertThrows(AwsException.class,
                () -> service.putPolicy(PUT_ACCESS_POINT_POLICY, "priv-ap", ACCOUNT, REGION,
                        publicPolicy.formatted("priv-ap")));
        assertEquals("AccessDenied", blocked.getErrorCode());
        assertEquals(403, blocked.getHttpStatus());

        service.putPolicy(PUT_ACCESS_POINT_POLICY, "priv-ap", ACCOUNT, REGION, restrictedPolicy);
        assertEquals(restrictedPolicy, service.getPolicy("priv-ap", ACCOUNT, REGION));
        assertFalse(service.isPolicyPublic("priv-ap", ACCOUNT, REGION));

        // Disabling BlockPublicPolicy allows public policies and reports IsPublic=true
        String openPab = "<PublicAccessBlockConfiguration>"
                + "<BlockPublicAcls>false</BlockPublicAcls>"
                + "<IgnorePublicAcls>false</IgnorePublicAcls>"
                + "<BlockPublicPolicy>false</BlockPublicPolicy>"
                + "<RestrictPublicBuckets>false</RestrictPublicBuckets>"
                + "</PublicAccessBlockConfiguration>";
        service.create("pub-ap", "my-bucket", ACCOUNT, null, null, openPab);
        service.putPolicy(PUT_ACCESS_POINT_POLICY, "pub-ap", ACCOUNT, REGION, publicPolicy.formatted("pub-ap"));
        assertTrue(service.isPolicyPublic("pub-ap", ACCOUNT, REGION));

        service.deletePolicy("pub-ap", ACCOUNT, REGION);
        // Deleting a policy when none is attached succeeds idempotently
        service.deletePolicy("pub-ap", ACCOUNT, REGION);
        AwsException noPolicy = assertThrows(AwsException.class,
                () -> service.getPolicy("pub-ap", ACCOUNT, REGION));
        assertEquals("NoSuchAccessPointPolicy", noPolicy.getErrorCode());
        assertEquals("The specified accesspoint policy does not exist", noPolicy.getMessage());
        assertEquals(404, noPolicy.getHttpStatus());
        AwsException noPolicyStatus = assertThrows(AwsException.class,
                () -> service.isPolicyPublic("pub-ap", ACCOUNT, REGION));
        assertEquals("NoSuchAccessPointPolicy", noPolicyStatus.getErrorCode());
        assertEquals("The specified accesspoint policy does not exist", noPolicyStatus.getMessage());
        assertEquals(404, noPolicyStatus.getHttpStatus());
    }

    /**
     * "Setting BlockPublicPolicy for a bucket [...] also causes Amazon S3 to reject calls to PutAccessPointPolicy for
     * all of the bucket's same-account access points": the bucket's setting refuses a public policy its access point's
     * own setting allows, and lets it through once the bucket no longer blocks it.
     */
    @Test
    void aSameAccountBucketsBlockPublicPolicyRefusesAPublicAccessPointPolicy() {
        String publicPolicy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":"*","Action":"s3:GetObject",
                   "Resource":"arn:aws:s3:us-east-1:000000000000:accesspoint/open-ap/object/*"}]}""";
        service.create("open-ap", "my-bucket", ACCOUNT, null, null,
                "<PublicAccessBlockConfiguration><BlockPublicPolicy>false</BlockPublicPolicy>"
                        + "</PublicAccessBlockConfiguration>");
        when(s3Service.sameAccountBucketBlockPublicAccess("my-bucket", ACCOUNT, ACCOUNT))
                .thenReturn(new S3BlockPublicAccessSettings(false, false, true, false));

        AwsException blocked = assertThrows(AwsException.class,
                () -> service.putPolicy(PUT_ACCESS_POINT_POLICY, "open-ap", ACCOUNT, REGION, publicPolicy));
        assertEquals("AccessDenied", blocked.getErrorCode());
        assertEquals(403, blocked.getHttpStatus());

        when(s3Service.sameAccountBucketBlockPublicAccess("my-bucket", ACCOUNT, ACCOUNT))
                .thenReturn(S3BlockPublicAccessSettings.NONE);
        service.putPolicy(PUT_ACCESS_POINT_POLICY, "open-ap", ACCOUNT, REGION, publicPolicy);
        assertTrue(service.isPolicyPublic("open-ap", ACCOUNT, REGION));
    }

    /**
     * An access point policy is refused, as S3 Control answered, an action S3 does not list and a role that does not
     * exist, and a resource of an access point's form that is not this access point's, the guide saying "S3 policy
     * actions for bucket operations require you to use the access point ARN for the Resource element". A condition key
     * S3 does not list, an action acting on none of the statement's resources, every resource and a bucket's are not
     * refused, no answer to them having been recorded.
     */
    @Test
    void putPolicyRefusesAnUnlistedActionAnotherAccessPointsResourceAndAMissingRole() {
        service.create("named-ap", "my-bucket", ACCOUNT, null, null, null);
        String own = "arn:aws:s3:us-east-1:000000000000:accesspoint/named-ap";
        String role = "arn:aws:iam::000000000000:role/reader";
        String statement = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"%s",
                  "Resource":"%s"%s}]}""";
        String root = "arn:aws:iam::000000000000:root";

        for (String[] refused : new String[][] {
                {statement.formatted(root, "s3:GetObjects", own + "/object/*", ""), "Policy has invalid action"},
                {statement.formatted(root, "s3:GetObject", own.replace("named-ap", "other-ap") + "/object/*", ""),
                        "Policy has invalid resource"},
                {statement.formatted(role, "s3:GetObject", own + "/object/*", ""), "Invalid principal in policy"}}) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> service.putPolicy(PUT_ACCESS_POINT_POLICY, "named-ap", ACCOUNT, REGION, refused[0]));
            assertEquals("MalformedPolicy", ex.getErrorCode());
            assertEquals(refused[1], ex.getMessage());
        }

        when(s3Service.holdsPrincipal("aws", role)).thenReturn(true);
        String unlistedKey = ",\"Condition\":{\"StringEquals\":{\"s3:NoSuchKey\":\"x\"}}";
        for (String accepted : new String[] {
                statement.formatted(role, "s3:GetObject", own + "/object/*", ""),
                statement.formatted(root, "s3:GetObject", own + "/object/*", unlistedKey),
                statement.formatted(root, "s3:GetObject", own, ""),
                statement.formatted(root, "s3:GetObject", "*", ""),
                statement.formatted(root, "s3:GetObject", "arn:aws:s3:::my-bucket/*", "")}) {
            service.putPolicy(PUT_ACCESS_POINT_POLICY, "named-ap", ACCOUNT, REGION, accepted);
            assertEquals(accepted, service.getPolicy("named-ap", ACCOUNT, REGION));
        }
    }

    /**
     * An access point policy refused for its principal names an {@code AWS} principal in the detail, as S3 Control was
     * recorded naming one; a principal of another type is refused without the detail, the case S3 Control writes its
     * type in being recorded for no other type.
     */
    @Test
    void putPolicyLocatesARefusedPrincipalOnlyWhereItsTypeIsRecorded() {
        service.create("principal-ap", "my-bucket", ACCOUNT, null, null, null);
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"%s":"%s"},"Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:us-east-1:000000000000:accesspoint/principal-ap/object/*"}]}""";

        AwsException role = assertThrows(AwsException.class, () -> service.putPolicy(PUT_ACCESS_POINT_POLICY,
                "principal-ap", ACCOUNT, REGION, policy.formatted("AWS", "arn:aws:iam::000000000000:role/missing")));
        AwsException blank = assertThrows(AwsException.class,
                () -> service.putPolicy(PUT_ACCESS_POINT_POLICY, "principal-ap", ACCOUNT, REGION,
                        policy.formatted("Service", "")));

        assertEquals(Map.of("Detail", "\"AWS\" : \"arn:aws:iam::000000000000:role/missing\""),
                role.getExtendedData());
        assertEquals("Invalid principal in policy", blank.getMessage());
        assertNull(blank.getExtendedData());
    }

    /**
     * An access point policy naming a CloudFront origin access identity is not resolved against CloudFront: AWS's
     * evaluation suite checks that of a bucket policy alone.
     */
    @Test
    void putPolicyLeavesAnOriginAccessIdentityUnresolved() {
        service.create("identity-ap", "my-bucket", ACCOUNT, null, null, null);

        service.putPolicy(PUT_ACCESS_POINT_POLICY, "identity-ap", ACCOUNT, REGION, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity EUNKNOWN"},
                  "Action":"s3:GetObject",
                  "Resource":"arn:aws:s3:us-east-1:000000000000:accesspoint/identity-ap/object/*"}]}""");

        assertTrue(service.getPolicy("identity-ap", ACCOUNT, REGION).contains("EUNKNOWN"));
    }

    @Test
    void putPolicyRejectsMalformedPolicyGrammar() {
        service.create("grammar-ap", "my-bucket", ACCOUNT, null, null, null);

        for (String bad : new String[] {"{}", "{\"Version\":\"2012-10-17\"}",
                "{\"Version\":\"2012-10-17\",\"Statement\":[]}",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\"}]}"}) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> service.putPolicy(PUT_ACCESS_POINT_POLICY, "grammar-ap", ACCOUNT, REGION, bad));
            assertEquals("MalformedPolicy", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
        }
        AwsException stillNone = assertThrows(AwsException.class,
                () -> service.getPolicy("grammar-ap", ACCOUNT, REGION));
        assertEquals("NoSuchAccessPointPolicy", stillNone.getErrorCode());
    }

    @Test
    void customRegionRetainsDeploymentPartitionInArn() {
        RegionResolver customResolver = mock(RegionResolver.class);
        when(customResolver.getDefaultRegion()).thenReturn("custom-region-1");
        when(customResolver.partitionForRegion("custom-region-1")).thenReturn("aws-us-gov");
        when(s3Service.findBucketRegionForAccount(ACCOUNT, "gov-bucket")).thenReturn(Optional.of("custom-region-1"));

        AccountAwareStorageBackend<S3AccessPoint> customStore = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), ctxInstance, ACCOUNT);
        S3AccessPointService customService = new S3AccessPointService(
                customStore, s3Service, customResolver, new ObjectMapper());
        S3AccessPoint ap = customService.create("gov-ap", "gov-bucket", ACCOUNT, null, null, null);

        assertEquals("aws-us-gov", ap.getPartition());
        assertEquals("arn:aws-us-gov:s3:custom-region-1:" + ACCOUNT + ":accesspoint/gov-ap", ap.arn());
        assertEquals("arn:aws-us-gov:s3:custom-region-1:" + ACCOUNT + ":accesspoint/gov-ap/object/a/b.txt",
                ap.objectArn("a/b.txt"));
        assertTrue(customService.findByArn(ap.arn()).isPresent());
        assertTrue(customService.findByArn(
                "arn:aws:s3:custom-region-1:" + ACCOUNT + ":accesspoint/gov-ap").isEmpty());
    }

    @Test
    void createWithExplicitCrossAccountBucketAccountIdAndAccessPointPublicClassifier() {
        String bucketAccount = "222222222222";
        when(s3Service.findBucketRegionForAccount(bucketAccount, "shared-bucket"))
                .thenReturn(Optional.of(REGION));

        S3AccessPoint crossAccountAp = service.create(
                "cross-ap", "shared-bucket", ACCOUNT, bucketAccount, null, null);
        assertEquals(ACCOUNT, crossAccountAp.getAccountId());
        assertEquals(bucketAccount, crossAccountAp.getBucketAccountId());

        // VPC-origin access points record NetworkOrigin=VPC and VpcId
        S3AccessPoint vpcAp = service.create("vpc-pub-ap", "my-bucket", ACCOUNT, null, "vpc-11223344", null);
        assertEquals("VPC", vpcAp.getNetworkOrigin());
        assertEquals("vpc-11223344", vpcAp.getVpcId());
    }

    @Test
    void accessPointRawKeyPreservesAccessPointMarkerInsideObjectKey() {
        String encodedArnPath = "/arn%3Aaws%3As3%3Aus-east-1%3A123456789012%3Aaccesspoint%2Fmy-ap"
                + "/docs/:accesspoint/x/report.txt";
        assertEquals("docs/:accesspoint/x/report.txt",
                S3ObjectKeys.fromRawPath(encodedArnPath, "/my-bucket/docs/:accesspoint/x/report.txt", "my-bucket"));

        String rawArnPath = "/arn:aws:s3:us-east-1:123456789012:accesspoint/my-ap//leading-slash.txt";
        assertEquals("/leading-slash.txt",
                S3ObjectKeys.fromRawPath(rawArnPath, "/my-bucket/leading-slash.txt", "my-bucket"));

        String encodedAliasPath = "/my-ap-abc123-%733alias/docs/my-bucket/report.txt";
        assertEquals("docs/my-bucket/report.txt",
                S3ObjectKeys.fromRawPath(encodedAliasPath, "/my-bucket/docs/my-bucket/report.txt", "my-bucket"));

        // Ordinary bucket virtual-host requests with encoded characters keep a -s3alias folder prefix intact
        assertEquals("folder-s3alias/file name.txt",
                S3ObjectKeys.fromRawPath(
                        "/folder-s3alias/file%20name.txt",
                        "/my-bucket/folder-s3alias/file name.txt",
                        "my-bucket"));
        assertEquals("folder-s3alias//sub/file name.txt",
                S3ObjectKeys.fromRawPath(
                        "/folder-s3alias//sub%2Ffile%20name.txt",
                        "/my-bucket/folder-s3alias/sub/file name.txt",
                        "my-bucket"));
    }

    @Test
    void purgeAccountRemovesOnlyClosedAccountsAliases() {
        String otherAccount = "222222222222";
        when(s3Service.findBucketRegionForAccount(otherAccount, "other-acct-bucket"))
                .thenReturn(Optional.of(REGION));

        S3AccessPoint closedAp = service.create("closed-ap", "my-bucket", ACCOUNT, null, null, null);
        S3AccessPoint keptAp = service.create("kept-ap", "other-acct-bucket", otherAccount, null, null, null);

        service.purgeAccount(ACCOUNT);
        store.deleteForAccount(ACCOUNT, REGION + "/closed-ap");

        assertTrue(service.findByAlias(closedAp.getAlias()).isEmpty());
        assertTrue(service.findByAlias(keptAp.getAlias()).isPresent());
    }

    @Test
    void tagsGivenOnCreateAreKeptAndTagResourceAndUntagResourceChangeThem() {
        S3AccessPoint created = service.create("tagged-ap", "my-bucket", ACCOUNT, null, null, null,
                Map.of("project", "trinity"));
        assertEquals(Map.of("project", "trinity"), service.tags(created.arn()));

        service.updateTags(created.arn(), existing -> {
            Map<String, String> updated = new LinkedHashMap<>(existing);
            updated.put("env", "prod");
            return updated;
        });
        assertEquals(Map.of("project", "trinity", "env", "prod"), service.tags(created.arn()));
        assertEquals(Map.of("project", "trinity", "env", "prod"),
                store.getForAccount(ACCOUNT, REGION + "/tagged-ap").orElseThrow().getTags());

        service.updateTags(created.arn(), existing -> Map.of());
        assertEquals(Map.of(), service.tags(created.arn()));
        assertEquals(Map.of(), service.tags("arn:aws:s3:us-east-1:000000000000:accesspoint/missing"));
        AwsException missing = assertThrows(AwsException.class,
                () -> service.updateTags("arn:aws:s3:us-east-1:000000000000:accesspoint/missing", Map::copyOf));
        assertEquals("NoSuchAccessPoint", missing.getErrorCode());
    }

    @Test
    void theRecordOfAnAccessPointHoldsItsMembersAsGetAccessPointAnswersThem() {
        S3AccessPoint vpc = service.create("vpc-ap", "my-bucket", ACCOUNT, null, "vpc-0a1b2c", null);
        assertEquals(Map.of("NetworkOrigin", List.of("VPC"), "VpcConfiguration.VpcId", List.of("vpc-0a1b2c")),
                service.recorded(vpc.arn(), List.of("NetworkOrigin", "VpcConfiguration.VpcId", "Missing")));
        S3AccessPoint internet = service.create("internet-ap", "my-bucket", ACCOUNT, null, null, null);
        assertEquals(Map.of("NetworkOrigin", List.of("Internet")),
                service.recorded(internet.arn(), List.of("NetworkOrigin", "VpcConfiguration.VpcId")));
    }

    @Test
    void aVpcAccessPointAllowsOnlyAConnectionThroughAnEndpointOfItsVpc() {
        S3AccessPoint vpc = service.create("vpc-only-ap", "my-bucket", ACCOUNT, null, "vpc-0a1b2c", null);
        S3AccessPoint internet = service.create("open-ap", "my-bucket", ACCOUNT, null, null, null);
        RequestConnection direct = new RequestConnection("10.0.0.5", false, Map.of());
        assertFalse(service.allows(vpc, direct));
        assertFalse(service.allows(vpc, direct.through(endpointIn("vpc-9z8y7x"))));
        assertTrue(service.allows(vpc, direct.through(endpointIn("vpc-0a1b2c"))));
        assertTrue(service.allows(internet, direct));
    }

    /**
     * The S3 user guide's block public access page reads an access point policy as a bucket policy "except in the
     * following situations": "An access point that has a VPC network origin is always considered non-public", and "An
     * access point policy that grants access to a set of access points using s3:DataAccessPointArn is considered
     * public", where the same grant keeps a bucket policy private.
     */
    @Test
    void anAccessPointPolicyIsPublicByWhatTheBlockPublicAccessPageListsForAccessPoints() {
        String toEveryone = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:GetObject",
                  "Resource":"*"}]}""";
        String toASet = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:GetObject",
                  "Resource":"*","Condition":{"StringLike":{
                    "s3:DataAccessPointArn":"arn:aws:s3:us-east-1:000000000000:accesspoint/*"}}}]}""";
        String toOne = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:GetObject",
                  "Resource":"*","Condition":{"StringEquals":{
                    "s3:DataAccessPointArn":"arn:aws:s3:us-east-1:000000000000:accesspoint/internet-ap"}}}]}""";
        S3AccessPoint internet = service.create("internet-ap", "my-bucket", ACCOUNT, null, null, null);
        S3AccessPoint vpc = service.create("vpc-ap", "my-bucket", ACCOUNT, null, "vpc-0a1b2c", null);

        assertTrue(service.isPolicyPublic(internet, toEveryone));
        assertFalse(service.isPolicyPublic(vpc, toEveryone));
        assertTrue(service.isPolicyPublic(internet, toASet));
        assertFalse(S3PublicAccessEvaluator.policyIsPublic(new ObjectMapper(), toASet));
        assertFalse(service.isPolicyPublic(internet, toOne));
    }

    /**
     * RestrictPublicBuckets "blocks all cross-account access to the access point or bucket (except by AWS service
     * principals)" whose policy is public: the access point's own account is not refused, nor anyone while its policy
     * is not public or the setting is off.
     */
    @Test
    void anAccessPointRestrictingItsPublicPolicyRefusesOnlyAnotherAccount() {
        String toEveryone = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:GetObject",
                  "Resource":"*"}]}""";
        String restrictOnly = "<PublicAccessBlockConfiguration><BlockPublicPolicy>false</BlockPublicPolicy>"
                + "<RestrictPublicBuckets>true</RestrictPublicBuckets></PublicAccessBlockConfiguration>";
        String open = "<PublicAccessBlockConfiguration><BlockPublicPolicy>false</BlockPublicPolicy>"
                + "<RestrictPublicBuckets>false</RestrictPublicBuckets></PublicAccessBlockConfiguration>";
        S3AccessPoint restricted = service.create("restricted-ap", "my-bucket", ACCOUNT, null, null, restrictOnly);
        S3AccessPoint unrestricted = service.create("open-ap", "my-bucket", ACCOUNT, null, null, open);
        S3AccessPoint vpc = service.create("vpc-ap", "my-bucket", ACCOUNT, null, "vpc-0a1b2c", restrictOnly);

        assertFalse(service.restrictsAccount(restricted, "222222222222"));
        service.putPolicy(PUT_ACCESS_POINT_POLICY, "restricted-ap", ACCOUNT, REGION, toEveryone);
        service.putPolicy(PUT_ACCESS_POINT_POLICY, "open-ap", ACCOUNT, REGION, toEveryone);
        service.putPolicy(PUT_ACCESS_POINT_POLICY, "vpc-ap", ACCOUNT, REGION, toEveryone);
        assertTrue(service.restrictsAccount(restricted, "222222222222"));
        assertFalse(service.restrictsAccount(restricted, ACCOUNT));
        assertFalse(service.restrictsAccount(unrestricted, "222222222222"));
        assertFalse(service.restrictsAccount(vpc, "222222222222"));
    }

    private static RequestEndpoint endpointIn(String vpcId) {
        return new RequestEndpoint("vpce-1", vpcId, null, "10.0.0.5", ACCOUNT, null, null, null);
    }
}
