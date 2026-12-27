package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * A bucket policy keeps each role or user it names by its unique id, and shows one it can no longer map back to an ARN
 * by that id, as the IAM User Guide says and AWS's evaluation suite records {@code GetBucketPolicy} answering. A user
 * renamed is mapped back to its new ARN, the guide saying "resource-based policies in Amazon S3 are automatically
 * updated to use the new name and path".
 */
class S3PolicyPrincipalIdsTest {

    private static final String BUCKET = "kept-principals";
    private static final String DEV = "arn:aws:iam::123456789012:user/dev";
    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[{"Sid":"DenyInsecureTransport","Effect":"Deny",\
            "Principal":{"AWS":"*"},"Action":"s3:*","Resource":"arn:aws:s3:::kept-principals/*",\
            "Condition":{"Bool":{"aws:SecureTransport":"false"}}},{"Sid":"AllowDevRead","Effect":"Allow",\
            "Principal":{"AWS":"%s"},"Action":"s3:GetObject","Resource":"arn:aws:s3:::kept-principals/*"}]}""";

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

        s3Service.putBucketPolicy(BUCKET, policy);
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
        s3Service.putBucketPolicy(BUCKET, policy);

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
        first.putBucketPolicy(BUCKET, POLICY.formatted(DEV));
        iam.deleteUser("dev");
        iam.createUser("dev", "/");

        S3Service restarted = new S3Service(persistedBuckets(), new InMemoryStorage<>(), tempDir.resolve("s3"), false,
                false, iam);

        JsonNode shown = JacksonConfig.jsonMapper().readTree(restarted.getBucketPolicy(BUCKET));
        assertEquals(dev.getUserId(), shown.at("/Statement/1/Principal/AWS").stringValue());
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

        Map<String, String> kept = S3PolicyPrincipalIds.kept(policy, arn -> Optional.of("ID:" + arn));

        assertEquals(Map.of("arn:aws:iam::000000000000:role/app", "ID:arn:aws:iam::000000000000:role/app"), kept);
        assertEquals(Map.of(), S3PolicyPrincipalIds.kept("not json", arn -> Optional.of("id")));
    }

    @Test
    void aPolicyWhosePrincipalsAllMapBackIsShownAsPut() {
        String policy = POLICY.formatted(DEV) + "\n";
        Map<String, String> kept = Map.of(DEV, "AIDADEV");

        assertSame(policy, S3PolicyPrincipalIds.shown(policy, kept, (arn, id) -> Optional.of(arn)));
        assertSame(policy, S3PolicyPrincipalIds.shown(policy, null, (arn, id) -> Optional.empty()));
    }

    @Test
    void aPrincipalThatNoLongerMapsBackIsShownByItsIdInAListAndTheRestOfThePolicyKept() {
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"AWS":["arn:aws:iam::000000000000:role/app","%s"]},\
                "Action":"s3:GetObject","Resource":"*","Condition":{"NumericLessThan":{"s3:max-keys":"1.50"},\
                "ArnEquals":{"aws:PrincipalArn":"%s"}}}]}""".formatted(DEV, DEV);
        Map<String, String> kept = Map.of(DEV, "AIDADEV", "arn:aws:iam::000000000000:role/app", "AROAAPP");

        String shown = S3PolicyPrincipalIds.shown(policy, kept,
                (arn, id) -> arn.equals(DEV) ? Optional.empty() : Optional.of(arn));

        assertEquals(policy.replace("\"" + DEV + "\"]", "\"AIDADEV\"]"), shown);
    }

    private IamService iam() {
        EmulatorConfig config = StorageFactories.config(tempDir.resolve("iam"), "123456789012");
        return new IamService(StorageFactories.open(config, "memory"), config,
                new RegionResolver("us-east-1", "123456789012"), Clock.systemUTC());
    }

    private PersistentStorage<String, Bucket> persistedBuckets() {
        PersistentStorage<String, Bucket> buckets = new PersistentStorage<>(tempDir.resolve("buckets.json"),
                new TypeReference<Map<String, Bucket>>() { });
        buckets.load();
        return buckets;
    }
}
