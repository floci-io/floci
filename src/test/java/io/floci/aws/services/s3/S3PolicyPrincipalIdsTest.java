package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.PolicyPrincipalIds;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.S3AccessPoint;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A bucket or access point policy keeps each role or user it names by its unique id, and shows one it can no longer map
 * back to an ARN by that id, as the IAM User Guide says and AWS's evaluation suite records {@code GetBucketPolicy}
 * answering. A user renamed is mapped back to its new ARN, the guide saying "resource-based policies in Amazon S3 are
 * automatically updated to use the new name and path".
 */
class S3PolicyPrincipalIdsTest {

    /** The operation a policy is put with, as S3 Control's model names it and the route tables resolve it. */
    private static final String PUT_ACCESS_POINT_POLICY = "PutAccessPointPolicy";
    private static final String BUCKET = "kept-principals";
    private static final String DEV = "arn:aws:iam::123456789012:user/dev";
    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[{"Sid":"DenyInsecureTransport","Effect":"Deny",\
            "Principal":{"AWS":"*"},"Action":"s3:*","Resource":"arn:aws:s3:::kept-principals/*",\
            "Condition":{"Bool":{"aws:SecureTransport":"false"}}},{"Sid":"AllowDevRead","Effect":"Allow",\
            "Principal":{"AWS":"%s"},"Action":"s3:GetObject","Resource":"arn:aws:s3:::kept-principals/*"}]}""";

    private static final String ACCESS_POINT_ACCOUNT = "000000000000";
    private static final String ACCESS_POINT = "arn:aws:s3:us-east-1:000000000000:accesspoint/reports";
    private static final String ACCESS_POINT_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Sid":"AllowRead","Effect":"Allow",\
            "Principal":{"AWS":["%s","%s"]},"Action":"s3:GetObject",\
            "Resource":"arn:aws:s3:us-east-1:000000000000:accesspoint/reports/object/*"}]}""";

    @TempDir
    Path tempDir;

    @Test
    void aBucketPolicyShowsADeletedUserByTheUniqueIdItKeptAndNotTheOneCreatedAgain() {
        IamService iam = iam();
        S3Service s3Service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir.resolve("s3"),
                false, false, iam);
        s3Service.createBucket(BUCKET, "us-east-1");
        IamUser dev = iam.createUser("dev", "/");
        String policy = POLICY.formatted(DEV);

        s3Service.putBucketPolicy("s3:PutBucketPolicy", BUCKET, policy);
        assertEquals(policy, s3Service.getBucketPolicy(BUCKET));
        iam.deleteUser("dev");
        JsonNode deleted = JacksonConfig.jsonMapper().readTree(s3Service.getBucketPolicy(BUCKET));
        iam.createUser("dev", "/");
        JsonNode again = JacksonConfig.jsonMapper().readTree(s3Service.getBucketPolicy(BUCKET));

        assertEquals(dev.getUserId(), deleted.at("/Statement/1/Principal/AWS").stringValue());
        assertEquals(JacksonConfig.jsonMapper().readTree(policy).at("/Statement/0"), deleted.at("/Statement/0"));
        assertEquals(dev.getUserId(), again.at("/Statement/1/Principal/AWS").stringValue());
    }

    /**
     * A user renamed, or moved to another path, is shown under its new ARN by the policy {@code GetBucketPolicy}
     * returns and the one a request is decided by, so it goes on being granted; one created under its old name is not.
     */
    @Test
    void aBucketPolicyShowsARenamedUserUnderItsNewArnAndNotTheOneCreatedUnderItsOldName() {
        IamService iam = iam();
        S3Service s3Service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir.resolve("s3"),
                false, false, iam);
        s3Service.createBucket(BUCKET, "us-east-1");
        iam.createUser("dev", "/");
        String policy = POLICY.formatted(DEV);
        s3Service.putBucketPolicy("s3:PutBucketPolicy", BUCKET, policy);

        iam.updateUser("dev", "developer", "/team/");
        iam.createUser("dev", "/");

        String renamed = policy.replace(DEV, "arn:aws:iam::123456789012:user/team/developer");
        assertEquals(JacksonConfig.jsonMapper().readTree(renamed),
                JacksonConfig.jsonMapper().readTree(s3Service.getBucketPolicy(BUCKET)));
        assertEquals(JacksonConfig.jsonMapper().readTree(renamed),
                JacksonConfig.jsonMapper().readTree(s3Service.findBucketPolicyInfo(BUCKET).orElseThrow().policy()));
    }

    /** The ids are kept with the bucket, so a restart neither loses them nor grants a user created again. */
    @Test
    void theKeptIdsOutliveARestart() {
        IamService iam = iam();
        S3Service first = new S3Service(persistedBuckets(), new InMemoryStorage<>(), tempDir.resolve("s3"), false,
                false, iam);
        first.createBucket(BUCKET, "us-east-1");
        IamUser dev = iam.createUser("dev", "/");
        first.putBucketPolicy("s3:PutBucketPolicy", BUCKET, POLICY.formatted(DEV));
        iam.deleteUser("dev");
        iam.createUser("dev", "/");

        S3Service restarted = new S3Service(persistedBuckets(), new InMemoryStorage<>(), tempDir.resolve("s3"), false,
                false, iam);

        JsonNode shown = JacksonConfig.jsonMapper().readTree(restarted.getBucketPolicy(BUCKET));
        assertEquals(dev.getUserId(), shown.at("/Statement/1/Principal/AWS").stringValue());
    }

    /**
     * An access point policy keeps the roles and users it names by their unique ids as a bucket policy does, the S3
     * User Guide naming "S3 resource-based policies (bucket policies and access point policies)":
     * {@code GetAccessPointPolicy} and the policy a request is decided by show a deleted user by its id, and not the one
     * created again under its name, and a renamed user under its new ARN. Deleting the policy drops the ids.
     */
    @Test
    void anAccessPointPolicyShowsADeletedUserByItsIdAndARenamedOneUnderItsNewArn() {
        IamService iam = iam();
        S3Service s3Service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir.resolve("s3"),
                false, false, iam);
        s3Service.createBucket(BUCKET, "us-east-1");
        S3AccessPointService accessPoints = accessPoints(new InMemoryStorage<>(), s3Service);
        accessPoints.create("reports", BUCKET, ACCESS_POINT_ACCOUNT, null, null, null);
        IamUser dev = iam.createUser("dev", "/");
        iam.createUser("ops", "/");
        String ops = "arn:aws:iam::123456789012:user/ops";
        String policy = ACCESS_POINT_POLICY.formatted(DEV, ops);
        accessPoints.putPolicy(PUT_ACCESS_POINT_POLICY, "reports", ACCESS_POINT_ACCOUNT, "us-east-1", policy);
        assertEquals(policy, accessPoints.getPolicy("reports", ACCESS_POINT_ACCOUNT, "us-east-1"));

        iam.deleteUser("dev");
        iam.createUser("dev", "/");
        iam.updateUser("ops", "operator", "/team/");
        iam.createUser("ops", "/");

        JsonNode expected = JacksonConfig.jsonMapper().readTree(policy.replace(DEV, dev.getUserId())
                .replace(ops, "arn:aws:iam::123456789012:user/team/operator"));
        assertEquals(expected, JacksonConfig.jsonMapper().readTree(
                accessPoints.getPolicy("reports", ACCESS_POINT_ACCOUNT, "us-east-1")));
        List<ResourcePolicy> decided = new S3ResourcePolicyProvider(s3Service, resolving(accessPoints))
                .getResourcePolicies("s3", ACCESS_POINT + "/object/key.txt");
        assertEquals(expected, JacksonConfig.jsonMapper().readTree(decided.getFirst().policyDocument()));

        accessPoints.deletePolicy("reports", ACCESS_POINT_ACCOUNT, "us-east-1");
        assertNull(accessPoints.get("reports", ACCESS_POINT_ACCOUNT, "us-east-1").getPolicyPrincipalIds());
    }

    /** An access point's ids are kept with it, so a restart neither loses them nor grants a user created again. */
    @Test
    void anAccessPointsKeptIdsOutliveARestart() {
        IamService iam = iam();
        S3Service s3Service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), tempDir.resolve("s3"),
                false, false, iam);
        s3Service.createBucket(BUCKET, "us-east-1");
        S3AccessPointService first = accessPoints(persistedAccessPoints(), s3Service);
        first.create("reports", BUCKET, ACCESS_POINT_ACCOUNT, null, null, null);
        IamUser dev = iam.createUser("dev", "/");
        IamUser ops = iam.createUser("ops", "/");
        first.putPolicy(PUT_ACCESS_POINT_POLICY, "reports", ACCESS_POINT_ACCOUNT, "us-east-1",
                ACCESS_POINT_POLICY.formatted(DEV, ops.getArn()));
        iam.deleteUser("dev");
        iam.createUser("dev", "/");

        S3AccessPointService restarted = accessPoints(persistedAccessPoints(), s3Service);

        JsonNode shown = JacksonConfig.jsonMapper().readTree(
                restarted.getPolicy("reports", ACCESS_POINT_ACCOUNT, "us-east-1"));
        assertEquals(dev.getUserId(), shown.at("/Statement/0/Principal/AWS/0").stringValue());
        assertEquals(ops.getArn(), shown.at("/Statement/0/Principal/AWS/1").stringValue());
    }

    /**
     * Only a role or user a {@code Principal} element names is kept, the guide saying so of that element: not the root,
     * not a group or service, nor one a {@code NotPrincipal} names.
     */
    @Test
    void onlyARoleOrUserAPrincipalElementNamesIsKept() {
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"AWS":["arn:aws:iam::000000000000:role/app",\
                "arn:aws:iam::000000000000:root","arn:aws:iam::000000000000:group/admins"],\
                "Service":"s3.amazonaws.com"},"Action":"s3:GetObject",\
                "Resource":"*"},{"Effect":"Deny","NotPrincipal":{"AWS":"arn:aws:iam::000000000000:user/ops"},\
                "Action":"s3:*","Resource":"*"}]}""";

        Map<String, String> kept = PolicyPrincipalIds.kept(policy, arn -> Optional.of("ID:" + arn));

        assertEquals(Map.of("arn:aws:iam::000000000000:role/app", "ID:arn:aws:iam::000000000000:role/app"), kept);
        assertEquals(Map.of(), PolicyPrincipalIds.kept("not json", arn -> Optional.of("id")));
    }

    @Test
    void aPolicyWhosePrincipalsAllMapBackIsShownAsPut() {
        String policy = POLICY.formatted(DEV) + "\n";
        Map<String, String> kept = Map.of(DEV, "AIDADEV");

        assertSame(policy, PolicyPrincipalIds.shown(policy, kept, (arn, id) -> Optional.of(arn)));
        assertSame(policy, PolicyPrincipalIds.shown(policy, null, (arn, id) -> Optional.empty()));
    }

    @Test
    void aPrincipalThatNoLongerMapsBackIsShownByItsIdInAListAndTheRestOfThePolicyKept() {
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"AWS":["arn:aws:iam::000000000000:role/app","%s"]},\
                "Action":"s3:GetObject","Resource":"*","Condition":{"NumericLessThan":{"s3:max-keys":"1.50"},\
                "ArnEquals":{"aws:PrincipalArn":"%s"}}}]}""".formatted(DEV, DEV);
        Map<String, String> kept = Map.of(DEV, "AIDADEV", "arn:aws:iam::000000000000:role/app", "AROAAPP");

        String shown = PolicyPrincipalIds.shown(policy, kept,
                (arn, id) -> arn.equals(DEV) ? Optional.empty() : Optional.of(arn));

        assertEquals(policy.replace("\"" + DEV + "\"]", "\"AIDADEV\"]"), shown);
    }

    private IamService iam() {
        EmulatorConfig config = StorageFactories.config(tempDir.resolve("iam"), "123456789012");
        return new IamService(StorageFactories.open(config, "memory"), config,
                new RegionResolver("us-east-1", "123456789012"), Clock.systemUTC());
    }

    /** Access points of {@link #ACCESS_POINT_ACCOUNT} in us-east-1, kept in {@code store}, over {@code s3Service}. */
    @SuppressWarnings("unchecked")
    private static S3AccessPointService accessPoints(StorageBackend<String, S3AccessPoint> store,
                                                     S3Service s3Service) {
        RequestContext requestContext = new RequestContext();
        requestContext.setAccountId(ACCESS_POINT_ACCOUNT);
        Instance<RequestContext> context = mock(Instance.class);
        when(context.isResolvable()).thenReturn(true);
        when(context.get()).thenReturn(requestContext);
        return new S3AccessPointService(new AccountAwareStorageBackend<>(store, context, ACCESS_POINT_ACCOUNT),
                s3Service, new RegionResolver("us-east-1", ACCESS_POINT_ACCOUNT), new ObjectMapper());
    }

    @SuppressWarnings("unchecked")
    private static Instance<S3AccessPointService> resolving(S3AccessPointService accessPoints) {
        Instance<S3AccessPointService> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(accessPoints);
        return instance;
    }

    private PersistentStorage<String, S3AccessPoint> persistedAccessPoints() {
        return persisted("access-points.json", new TypeReference<Map<String, S3AccessPoint>>() { });
    }

    private PersistentStorage<String, Bucket> persistedBuckets() {
        return persisted("buckets.json", new TypeReference<Map<String, Bucket>>() { });
    }

    /** The values kept in {@code file} of the test's directory, loaded as a restarted Floci loads them. */
    private <V> PersistentStorage<String, V> persisted(String file, TypeReference<Map<String, V>> type) {
        PersistentStorage<String, V> storage = new PersistentStorage<>(tempDir.resolve(file), type);
        storage.load();
        return storage;
    }
}
