package io.floci.aws.core.common;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.elasticache.ElastiCacheClient;
import software.amazon.awssdk.services.elasticloadbalancing.ElasticLoadBalancingClient;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.DataKeyPairSpec;
import software.amazon.awssdk.services.kms.model.DataKeySpec;
import software.amazon.awssdk.services.kms.model.EncryptionAlgorithmSpec;
import software.amazon.awssdk.services.kms.model.GrantOperation;
import software.amazon.awssdk.services.kms.model.KeyMetadata;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;
import software.amazon.awssdk.services.kms.model.OriginType;
import software.amazon.awssdk.services.kms.model.Tag;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A condition on a service key a request names as one of its members, by the key's own name, reads that member: a
 * caller allowed everything but denied an operation when the key holds a value is refused a request carrying that
 * value, and served one carrying another, in a JSON body, a Query form (a list there too), an XML body S3 names as
 * its whole payload, and beside the keys a namespace's own reader gives (S3's, Lambda's).
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class NamedRequestConditionKeysIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ECS = "AmazonEC2ContainerServiceV20141113.";
    private static final String CLOUD_MAP = "Route53AutoNaming_v20170314.";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aSecretsManagerNameIsReadFromItsJsonBody() {
        String suffix = suffix();
        UserCredentials user = deniedWhen("secretsmanager:CreateSecret",
                "{\"StringLike\":{\"secretsmanager:Name\":\"denied-*\"}}");
        try (SecretsManagerClient admin = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT,
                Region.US_EAST_1, endpoint);
             SecretsManagerClient caller = AwsTestClients.create(SecretsManagerClient.builder(), user.accessKeyId(),
                     user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            denied(() -> caller.createSecret(r -> r.name("denied-" + suffix).secretString("s")));
            caller.createSecret(r -> r.name("allowed-" + suffix).secretString("s"));
            admin.deleteSecret(r -> r.secretId("allowed-" + suffix).forceDeleteWithoutRecovery(true));
        }
    }

    @Test
    void aKmsKeySpecIsReadFromItsJsonBody() {
        UserCredentials user = deniedWhen("kms:CreateKey", "{\"StringEquals\":{\"kms:KeySpec\":\"RSA_2048\"}}");
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient caller = AwsTestClients.create(KmsClient.builder(), user.accessKeyId(),
                     user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            denied(() -> caller.createKey(r -> r.keySpec(KeySpec.RSA_2048).keyUsage(KeyUsageType.SIGN_VERIFY)));
            String keyId = caller.createKey(r -> r.keySpec(KeySpec.SYMMETRIC_DEFAULT)).keyMetadata().keyId();
            admin.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(7));
        }
    }

    @Test
    void anElastiCacheParameterGroupNameIsReadFromItsQueryForm() {
        String suffix = suffix();
        UserCredentials user = deniedWhen("elasticache:CreateCacheParameterGroup",
                "{\"StringLike\":{\"elasticache:CacheParameterGroupName\":\"denied-*\"}}");
        try (ElastiCacheClient admin = AwsTestClients.create(ElastiCacheClient.builder(), ACCOUNT, Region.US_EAST_1,
                endpoint);
             ElastiCacheClient caller = AwsTestClients.create(ElastiCacheClient.builder(), user.accessKeyId(),
                     user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            denied(() -> caller.createCacheParameterGroup(r -> r.cacheParameterGroupName("denied-" + suffix)
                    .cacheParameterGroupFamily("redis7").description("d")));
            caller.createCacheParameterGroup(r -> r.cacheParameterGroupName("allowed-" + suffix)
                    .cacheParameterGroupFamily("redis7").description("d"));
            admin.deleteCacheParameterGroup(r -> r.cacheParameterGroupName("allowed-" + suffix));
        }
    }

    /**
     * A list in a Query form is read value by value, each of the parameters the SDK numbers it as: CreateStack's
     * ResourceTypes, as {@code cloudformation:ResourceTypes}.
     */
    @Test
    void aCloudFormationResourceTypesListIsReadFromItsQueryForm() {
        String suffix = suffix();
        UserCredentials user = deniedWhen("cloudformation:CreateStack",
                "{\"ForAnyValue:StringLike\":{\"cloudformation:ResourceTypes\":\"AWS::IAM::*\"}}");
        String template = """
                {"Resources":{"Handle":{"Type":"AWS::CloudFormation::WaitConditionHandle"}}}""";
        try (CloudFormationClient admin = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.US_EAST_1, endpoint);
             CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(), user.accessKeyId(),
                     user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            denied(() -> caller.createStack(r -> r.stackName("denied-" + suffix).templateBody(template)
                    .resourceTypes("AWS::CloudFormation::WaitConditionHandle", "AWS::IAM::Role")));
            caller.createStack(r -> r.stackName("allowed-" + suffix).templateBody(template)
                    .resourceTypes("AWS::CloudFormation::WaitConditionHandle"));
            admin.deleteStack(r -> r.stackName("allowed-" + suffix));
        }
    }

    /**
     * CreateBucket's body is its CreateBucketConfiguration, whose LocationConstraint is read beside the keys S3's own
     * reader gives.
     */
    @Test
    void anS3LocationConstraintIsReadFromTheConfigurationThatIsItsWholeBody() {
        String suffix = suffix();
        UserCredentials user = deniedWhen("s3:CreateBucket",
                "{\"StringEquals\":{\"s3:locationconstraint\":\"eu-west-1\"}}");
        try (S3Client admin = s3(ACCOUNT, "test", Region.EU_WEST_2);
             S3Client denied = s3(user.accessKeyId(), user.secretAccessKey(), Region.EU_WEST_1);
             S3Client served = s3(user.accessKeyId(), user.secretAccessKey(), Region.EU_WEST_2)) {
            denied(() -> denied.createBucket(r -> r.bucket("denied-" + suffix)
                    .createBucketConfiguration(c -> c.locationConstraint("eu-west-1"))));
            served.createBucket(r -> r.bucket("allowed-" + suffix)
                    .createBucketConfiguration(c -> c.locationConstraint("eu-west-2")));
            admin.deleteBucket(r -> r.bucket("allowed-" + suffix));
        }
    }

    /** Lambda's own reader gives a web function endpoint's keys; AddPermission's Principal is read beside them. */
    @Test
    void aLambdaPrincipalIsReadBesideTheKeysLambdasOwnReaderGives() {
        UserCredentials user = deniedWhen("lambda:AddPermission",
                "{\"StringEquals\":{\"lambda:Principal\":\"sns.amazonaws.com\"}}");
        String function = "missing-" + suffix();
        try (LambdaClient caller = AwsTestClients.create(LambdaClient.builder(), user.accessKeyId(),
                user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            denied(() -> caller.addPermission(r -> r.functionName(function).statementId("s")
                    .action("lambda:InvokeFunction").principal("sns.amazonaws.com")));
            // Another principal is not refused, so the request reaches Lambda, which has no such function.
            assertThrows(ResourceNotFoundException.class, () -> caller.addPermission(r -> r.functionName(function)
                    .statementId("s").action("lambda:InvokeFunction").principal("s3.amazonaws.com")));
        }
    }

    /**
     * A key holding a list, named as a list member is in the plural, is read from each of its values: each of
     * UpdateFunctionConfiguration's {@code Layers} as {@code lambda:Layer}.
     */
    @Test
    void aLambdaLayerIsReadFromEachOfTheLayersAFunctionIsGiven() {
        String layer = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":layer:";
        UserCredentials layers = deniedWhen("lambda:UpdateFunctionConfiguration",
                "{\"ForAnyValue:StringLike\":{\"lambda:Layer\":\"arn:aws:lambda:*:*:layer:denied-*\"}}");
        String function = "missing-" + suffix();
        try (LambdaClient caller = AwsTestClients.create(LambdaClient.builder(), layers.accessKeyId(),
                layers.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            denied(() -> caller.updateFunctionConfiguration(r -> r.functionName(function)
                    .layers(layer + "allowed:1", layer + "denied-one:1")));
            reached(() -> caller.updateFunctionConfiguration(r -> r.functionName(function)
                    .layers(layer + "allowed:1")));
        }
    }

    /** Each of CreateService's awsvpc {@code subnets} is read as {@code ecs:subnet}. */
    @Test
    void anEcsSubnetIsReadFromEachAwsvpcSubnetOfAService() {
        UserCredentials subnets = deniedWhen("ecs:CreateService",
                "{\"ForAnyValue:StringEquals\":{\"ecs:subnet\":\"subnet-denied\"}}");
        String service = "{\"cluster\":\"missing-" + suffix() + "\",\"serviceName\":\"s\",\"networkConfiguration\":"
                + "{\"awsvpcConfiguration\":{\"subnets\":[\"subnet-allowed\"%s]}}}";
        json("ecs", ECS + "CreateService", subnets.accessKeyId(), service.formatted(",\"subnet-denied\""))
                .statusCode(400).body(containsString("AccessDenied"));
        json("ecs", ECS + "CreateService", subnets.accessKeyId(), service.formatted(""))
                .body(not(containsString("AccessDenied")));
    }

    /**
     * Each of a load balancer's {@code Subnets} and {@code SecurityGroups}, numbered in a Query form, is read as
     * {@code elasticloadbalancing:Subnet} and {@code elasticloadbalancing:SecurityGroup}.
     */
    @Test
    void aLoadBalancersSubnetsAndSecurityGroupsAreReadFromEachOfThem() {
        String balancer = "arn:aws:elasticloadbalancing:us-east-1:" + ACCOUNT + ":loadbalancer/app/missing-"
                + suffix() + "/0123456789abcdef";
        UserCredentials balancerSubnets = deniedWhen("elasticloadbalancing:SetSubnets",
                "{\"ForAnyValue:StringEquals\":{\"elasticloadbalancing:Subnet\":\"subnet-denied\"}}");
        try (ElasticLoadBalancingV2Client caller = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(),
                balancerSubnets.accessKeyId(), balancerSubnets.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            denied(() -> caller.setSubnets(r -> r.loadBalancerArn(balancer).subnets("subnet-allowed",
                    "subnet-denied")));
            reached(() -> caller.setSubnets(r -> r.loadBalancerArn(balancer).subnets("subnet-allowed")));
        }

        String classic = "missing-" + suffix();
        UserCredentials groups = deniedWhen("elasticloadbalancing:ApplySecurityGroupsToLoadBalancer",
                "{\"ForAnyValue:StringEquals\":{\"elasticloadbalancing:SecurityGroup\":\"sg-denied\"}}");
        try (ElasticLoadBalancingClient caller = AwsTestClients.create(ElasticLoadBalancingClient.builder(),
                groups.accessKeyId(), groups.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            denied(() -> caller.applySecurityGroupsToLoadBalancer(r -> r.loadBalancerName(classic)
                    .securityGroups("sg-allowed", "sg-denied")));
            reached(() -> caller.applySecurityGroupsToLoadBalancer(r -> r.loadBalancerName(classic)
                    .securityGroups("sg-allowed")));
        }
    }

    /**
     * ELBv2 takes a load balancer's subnets as {@code Subnets} or as {@code SubnetMappings}, "either subnets or subnet
     * mappings", so {@code elasticloadbalancing:Subnet} holds the {@code SubnetId} of each mapping, past a gap in their
     * numbers and in a request declaring no {@code Version} too. The Classic API's CreateLoadBalancer has no such
     * member, so one added to its request gives the key nothing.
     */
    @Test
    void aLoadBalancersSubnetMappingsAreReadFromEachOfThem() {
        String balancer = "arn:aws:elasticloadbalancing:us-east-1:" + ACCOUNT + ":loadbalancer/net/missing-"
                + suffix() + "/0123456789abcdef";
        String onSubnet = "{\"ForAnyValue:StringEquals\":{\"elasticloadbalancing:Subnet\":\"subnet-denied\"}}";
        UserCredentials setting = deniedWhen("elasticloadbalancing:SetSubnets", onSubnet);
        try (ElasticLoadBalancingV2Client caller = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(),
                setting.accessKeyId(), setting.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            denied(() -> caller.setSubnets(r -> r.loadBalancerArn(balancer).subnetMappings(
                    m -> m.subnetId("subnet-allowed"), m -> m.subnetId("subnet-denied"))));
            reached(() -> caller.setSubnets(r -> r.loadBalancerArn(balancer).subnetMappings(
                    m -> m.subnetId("subnet-allowed"))));
        }

        String creating = deniedWhen("elasticloadbalancing:CreateLoadBalancer", onSubnet).accessKeyId();
        Map<String, String> gapped = Map.of("Action", "CreateLoadBalancer", "Name", "gap-" + suffix(),
                "SubnetMappings.member.1.SubnetId", "subnet-allowed",
                "SubnetMappings.member.3.SubnetId", "subnet-denied");
        elb(creating, "2015-12-01", gapped).statusCode(403).body(containsString("AccessDenied"));
        elb(creating, null, gapped).statusCode(403).body(containsString("AccessDenied"));
        elb(creating, "2015-12-01", Map.of("Action", "CreateLoadBalancer", "Name", "gap-" + suffix(),
                "Subnets.member.1", "subnet-allowed", "Subnets.member.3", "subnet-denied"))
                .statusCode(403).body(containsString("AccessDenied"));

        Map<String, String> classic = Map.of("Action", "CreateLoadBalancer", "LoadBalancerName", "gap-" + suffix(),
                "Subnets.member.1", "subnet-allowed", "SubnetMappings.member.1.SubnetId", "subnet-denied");
        elb(creating, "2012-06-01", classic).body(not(containsString("AccessDenied")));
        // With no Version the LoadBalancerName sends it to the Classic API, so its mapping counts for nothing there
        // either: it is no way to meet an allow the subnet it attaches does not.
        elb(creating, null, classic).body(not(containsString("AccessDenied")));
        String authorization = auth(ACCOUNT, "iam");
        String name = "only-" + suffix();
        UserCredentials onlyDenied = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "named-keys", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Action":"elasticloadbalancing:CreateLoadBalancer","Resource":"*","Condition":%s}]}"""
                .formatted(onSubnet));
        for (String version : new String[]{"2012-06-01", null, "2011-01-01"}) {
            elb(onlyDenied.accessKeyId(), version, classic).statusCode(403).body(containsString("AccessDenied"));
        }
        elb(creating, "2012-06-01", Map.of("Action", "CreateLoadBalancer", "LoadBalancerName", "gap-" + suffix(),
                "Subnets.member.1", "subnet-allowed", "Subnets.member.3", "subnet-denied"))
                .statusCode(403).body(containsString("AccessDenied"));
    }

    private ValidatableResponse elb(String accessKeyId, String version, Map<String, String> parameters) {
        RequestSpecification request = given().port(endpoint.getPort())
                .header("Authorization", auth(accessKeyId, "elasticloadbalancing"))
                .contentType("application/x-www-form-urlencoded").formParams(parameters);
        if (version != null) {
            request.formParam("Version", version);
        }
        return request.post("/").then();
    }

    /**
     * A boolean member is read as AWS's JSON deserializers read one: a {@code MultiRegion} of {@code "yes"} is
     * {@code true}, so a deny on {@code kms:MultiRegion} being true refuses it, and one of {@code "no"} is served. A
     * number, which they refuse before the request is authorized, names nothing ({@code EksClusterConditions}).
     */
    @Test
    void aKmsMultiRegionFlagIsReadAsTheDeserializerReadsIt() {
        UserCredentials user = deniedWhen("kms:CreateKey", "{\"Bool\":{\"kms:MultiRegion\":\"true\"}}");
        json("kms", "TrentService.CreateKey", user.accessKeyId(), "{\"MultiRegion\":\"yes\"}").statusCode(400)
                .body(containsString("AccessDenied"));
        String keyId = json("kms", "TrentService.CreateKey", user.accessKeyId(), "{\"MultiRegion\":\"no\"}")
                .statusCode(200).extract().jsonPath().getString("KeyMetadata.KeyId");
        json("kms", "TrentService.ScheduleKeyDeletion", ACCOUNT,
                "{\"KeyId\":\"" + keyId + "\",\"PendingWindowInDays\":7}").statusCode(200);
    }

    /**
     * A CreateKey making a multi-Region key holds {@code kms:MultiRegionKeyType} as {@code PRIMARY}, the type of the key
     * it makes, and one making a key in one Region holds none: the KMS developer guide's page on creating multi-Region
     * primary keys says the key can "allow or deny permission to create multi-Region primary keys", made by a CreateKey
     * whose MultiRegion is True, and its sample of {@code create-key --multi-region} answers PRIMARY. The member's own
     * value, {@code true}, is not the key's.
     */
    @Test
    void aKmsCreateKeyMakingAMultiRegionKeyHoldsItsPrimaryKeyType() {
        UserCredentials byPrimary = deniedWhen("kms:CreateKey",
                "{\"StringEquals\":{\"kms:MultiRegionKeyType\":\"PRIMARY\"}}");
        UserCredentials byFlag = deniedWhen("kms:CreateKey", "{\"StringEquals\":{\"kms:MultiRegionKeyType\":\"true\"}}");
        UserCredentials byNone = deniedWhen("kms:CreateKey", "{\"Null\":{\"kms:MultiRegionKeyType\":\"true\"}}");
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient primaryCaller = kms(byPrimary);
             KmsClient flagCaller = kms(byFlag);
             KmsClient noneCaller = kms(byNone)) {
            List<String> created = new ArrayList<>();
            try {
                denied(() -> primaryCaller.createKey(r -> r.multiRegion(true)));
                created.add(primaryCaller.createKey(r -> r.multiRegion(false)).keyMetadata().keyId());
                created.add(primaryCaller.createKey(r -> r.description("one Region")).keyMetadata().keyId());
                created.add(flagCaller.createKey(r -> r.multiRegion(true)).keyMetadata().keyId());
                denied(() -> noneCaller.createKey(r -> r.multiRegion(false)));
                created.add(noneCaller.createKey(r -> r.multiRegion(true)).keyMetadata().keyId());
            } finally {
                scheduleDeletion(admin, created);
            }
        }
    }

    /**
     * A key holding an ARN whose member takes a name too holds the ARN of the resource the name names:
     * {@code ecs:cluster} is the cluster's ARN whether a ListServices, whose own resources read nothing from its
     * cluster, names it by its ARN or by its name, so a condition on the ARN refuses both and one on the name alone
     * matches neither. A task set's {@code ecs:service} given by its name is the ARN of the service of that name in
     * the cluster the request names.
     */
    @Test
    void anArnKeyHoldsTheArnOfTheResourceItsMemberNamesByName() {
        String id = suffix();
        String cluster = "denied-" + id;
        UserCredentials byArn = deniedWhen("ecs:ListServices",
                "{\"ArnLike\":{\"ecs:cluster\":\"arn:aws:ecs:*:*:cluster/denied-*\"}}");
        json("ecs", ECS + "ListServices", byArn.accessKeyId(),
                "{\"cluster\":\"arn:aws:ecs:us-east-1:" + ACCOUNT + ":cluster/" + cluster + "\"}").statusCode(400)
                .body(containsString("AccessDenied"));
        json("ecs", ECS + "ListServices", byArn.accessKeyId(), "{\"cluster\":\"" + cluster + "\"}").statusCode(400)
                .body(containsString("AccessDenied"));
        json("ecs", ECS + "ListServices", byArn.accessKeyId(), "{\"cluster\":\"allowed-" + id + "\"}")
                .body(not(containsString("AccessDenied")));
        UserCredentials byName = deniedWhen("ecs:ListServices", "{\"StringLike\":{\"ecs:cluster\":\"denied-*\"}}");
        json("ecs", ECS + "ListServices", byName.accessKeyId(), "{\"cluster\":\"" + cluster + "\"}")
                .body(not(containsString("AccessDenied")));
        UserCredentials service = deniedWhen("ecs:CreateTaskSet", "{\"ArnEquals\":{\"ecs:service\":"
                + "\"arn:aws:ecs:us-east-1:" + ACCOUNT + ":service/" + cluster + "/api\"}}");
        String taskSet = "{\"cluster\":\"" + cluster + "\",\"service\":\"%s\",\"taskDefinition\":\"web\"}";
        json("ecs", ECS + "CreateTaskSet", service.accessKeyId(), taskSet.formatted("api")).statusCode(400)
                .body(containsString("AccessDenied"));
        json("ecs", ECS + "CreateTaskSet", service.accessKeyId(), taskSet.formatted("other"))
                .body(not(containsString("AccessDenied")));
    }

    /**
     * {@code secretsmanager:SecretId} of a request naming its secret by name is the ARN Secrets Manager holds the
     * secret under, the characters it adds to the name included, so a condition on that exact ARN refuses a
     * GetSecretValue naming the secret either way, and serves one naming another secret.
     */
    @Test
    void aSecretNamedByItsNameIsCheckedOnTheArnSecretsManagerHoldsItUnder() {
        String id = suffix();
        try (SecretsManagerClient admin = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT,
                Region.US_EAST_1, endpoint)) {
            List<String> created = new ArrayList<>();
            try {
                String held = admin.createSecret(r -> r.name("held-" + id).secretString("s")).arn();
                created.add(held);
                created.add(admin.createSecret(r -> r.name("other-" + id).secretString("s")).arn());
                UserCredentials user = deniedWhen("secretsmanager:GetSecretValue",
                        "{\"ArnEquals\":{\"secretsmanager:SecretId\":\"" + held + "\"}}");
                try (SecretsManagerClient caller = AwsTestClients.create(SecretsManagerClient.builder(),
                        user.accessKeyId(), user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
                    denied(() -> caller.getSecretValue(r -> r.secretId("held-" + id)));
                    denied(() -> caller.getSecretValue(r -> r.secretId(held)));
                    caller.getSecretValue(r -> r.secretId("other-" + id));
                }
            } finally {
                for (String secret : created) {
                    admin.deleteSecret(r -> r.secretId(secret).forceDeleteWithoutRecovery(true));
                }
            }
        }
    }

    /**
     * {@code emr-containers:JobTemplateArn} of a StartJobRun is the ARN of the job template its {@code jobTemplateId}
     * gives by its ID, so a condition on the ARN EMR on EKS holds the template under refuses a run started from that
     * template, and serves one started from another.
     */
    @Test
    void aJobRunIsCheckedOnTheArnOfTheTemplateItsIdNames() {
        String eks = "named-keys-" + suffix();
        rest(ACCOUNT, "eks").body(("{\"name\":\"%s\",\"roleArn\":\"arn:aws:iam::%s:role/eks-role\","
                + "\"version\":\"1.29\",\"accessConfig\":{\"authenticationMode\":\"CONFIG_MAP\"}}")
                .formatted(eks, ACCOUNT))
                .post("/clusters").then().statusCode(200);
        cleanup.register(() -> rest(ACCOUNT, "eks").delete("/clusters/" + eks));
        String cluster = rest(ACCOUNT, "emr-containers").body(("{\"name\":\"%s\",\"clientToken\":\"%s\","
                + "\"containerProvider\":{\"type\":\"EKS\",\"id\":\"%s\",\"info\":{\"eksInfo\":"
                + "{\"namespace\":\"spark\"}}}}").formatted(eks, suffix(), eks))
                .post("/virtualclusters").then().statusCode(200).extract().path("id");
        cleanup.register(() -> rest(ACCOUNT, "emr-containers").delete("/virtualclusters/" + cluster));
        String held = jobTemplate();
        String other = jobTemplate();
        UserCredentials user = deniedWhen("emr-containers:StartJobRun",
                "{\"ArnEquals\":{\"emr-containers:JobTemplateArn\":\"" + held + "\"}}");
        String run = "{\"clientToken\":\"%s\",\"jobTemplateId\":\"%s\"}";
        String heldId = held.substring(held.lastIndexOf('/') + 1);
        String otherId = other.substring(other.lastIndexOf('/') + 1);

        rest(user.accessKeyId(), "emr-containers").body(run.formatted(suffix(), heldId))
                .post("/virtualclusters/" + cluster + "/jobruns").then().statusCode(403)
                .body(containsString("emr-containers:StartJobRun")).body(containsString("with an explicit deny"));
        rest(user.accessKeyId(), "emr-containers").body(run.formatted(suffix(), otherId))
                .post("/virtualclusters/" + cluster + "/jobruns").then().statusCode(200);
    }

    /**
     * An EKS cluster request is checked with {@code eks:kubeApiServerConfig}, "whether the kube-api-server
     * configuration is present in the create / update cluster request", true where it carries the
     * {@code kubeApiServerConfig}: a deny on it refuses a cluster made with one, and serves one made without it.
     */
    @Test
    void anEksClusterMadeWithAnApiServerConfigurationIsCheckedAsOne() {
        UserCredentials user = deniedWhen("eks:CreateCluster", "{\"Bool\":{\"eks:kubeApiServerConfig\":\"true\"}}");
        String cluster = "{\"name\":\"%s\",\"roleArn\":\"arn:aws:iam::%s:role/eks-role\",\"version\":\"1.29\"%s}";
        rest(user.accessKeyId(), "eks").body(cluster.formatted("named-keys-" + suffix(), ACCOUNT,
                        ",\"kubeApiServerConfig\":{\"eventTtl\":\"10m\"}"))
                .post("/clusters").then().statusCode(403)
                .body(containsString("eks:CreateCluster")).body(containsString("with an explicit deny"));
        String plain = "named-keys-" + suffix();
        cleanup.register(() -> rest(ACCOUNT, "eks").delete("/clusters/" + plain));
        rest(user.accessKeyId(), "eks").body(cluster.formatted(plain, ACCOUNT, "")).post("/clusters").then()
                .statusCode(200);
    }

    /**
     * ECS's keys whose members its documentation names: a deny where {@code ecs:fargate-ephemeral-storage-kms-key} is
     * null, the Fargate ephemeral storage page's own example, refuses a cluster made without a
     * {@code fargateEphemeralStorageKmsKeyId} and serves one made with it; and a deny on
     * {@code ecs:enable-execute-command} being {@code true} refuses a service made with ECS Exec turned on, and not one
     * made without it, while the ECS Exec page's allow where the key is {@code false}, so that "users can only launch
     * tasks when ECS Exec is turned off", serves a service leaving ECS Exec out, which has it off, and refuses one
     * turning it on.
     */
    @Test
    void anEcsRequestIsCheckedWithTheMembersItsDocumentationNames() {
        UserCredentials clusters = deniedWhen("ecs:CreateCluster",
                "{\"Null\":{\"ecs:fargate-ephemeral-storage-kms-key\":\"true\"}}");
        String cluster = "{\"clusterName\":\"%s\"%s}";
        json("ecs", ECS + "CreateCluster", clusters.accessKeyId(), cluster.formatted("named-keys-" + suffix(), ""))
                .statusCode(400).body(containsString("AccessDenied")).body(containsString("with an explicit deny"));
        String keyed = "named-keys-" + suffix();
        cleanup.register(() -> json("ecs", ECS + "DeleteCluster", ACCOUNT, "{\"cluster\":\"" + keyed + "\"}"));
        json("ecs", ECS + "CreateCluster", clusters.accessKeyId(), cluster.formatted(keyed,
                ",\"configuration\":{\"managedStorageConfiguration\":"
                        + "{\"fargateEphemeralStorageKmsKeyId\":\"a1b2c3d4-5678-90ab-cdef-EXAMPLE11111\"}}"))
                .statusCode(200);
        String family = "named-keys-" + suffix();
        json("ecs", ECS + "RegisterTaskDefinition", ACCOUNT, ("{\"family\":\"%s\",\"containerDefinitions\":"
                + "[{\"name\":\"web\",\"image\":\"nginx\",\"memory\":128}]}").formatted(family)).statusCode(200);
        cleanup.register(() -> json("ecs", ECS + "DeregisterTaskDefinition", ACCOUNT,
                "{\"taskDefinition\":\"" + family + ":1\"}"));
        String service = "{\"cluster\":\"" + keyed + "\",\"serviceName\":\"%s\",\"taskDefinition\":\"" + family
                + "\",\"desiredCount\":0%s}";
        UserCredentials services = deniedWhen("ecs:CreateService",
                "{\"StringEquals\":{\"ecs:enable-execute-command\":\"true\"}}");
        json("ecs", ECS + "CreateService", services.accessKeyId(), service.formatted("exec",
                ",\"enableExecuteCommand\":true")).statusCode(400).body(containsString("AccessDenied"))
                .body(containsString("with an explicit deny"));
        createService(services, service.formatted("plain", ""), keyed, "plain");
        String authorization = auth(ACCOUNT, "iam");
        String name = "named-keys-" + suffix();
        UserCredentials execOff = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "named-keys", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ecs:RunTask","ecs:StartTask",
                "ecs:CreateService","ecs:UpdateService"],"Resource":"*",
                "Condition":{"StringEquals":{"ecs:enable-execute-command":"false"}}}]}""");
        createService(execOff, service.formatted("off", ""), keyed, "off");
        json("ecs", ECS + "CreateService", execOff.accessKeyId(), service.formatted("on",
                ",\"enableExecuteCommand\":true")).statusCode(400).body(containsString("AccessDenied"));
    }

    /** A service {@code user} makes in {@code cluster}, deleted after the test. */
    private void createService(UserCredentials user, String body, String cluster, String service) {
        cleanup.register(() -> json("ecs", ECS + "DeleteService", ACCOUNT,
                "{\"cluster\":\"" + cluster + "\",\"service\":\"" + service + "\",\"force\":true}"));
        json("ecs", ECS + "CreateService", user.accessKeyId(), body).statusCode(200);
    }

    /**
     * {@code ecs:namespace} of a request naming the Cloud Map namespace of its Service Connect configuration, or the
     * one whose services it lists, by its name is the ARN Cloud Map holds that namespace under, so a condition on that
     * ARN refuses a request naming the namespace either way, and serves one naming another namespace.
     */
    @Test
    void anEcsNamespaceNamedByItsNameIsCheckedOnTheArnCloudMapHoldsItUnder() {
        String held = "held-" + suffix();
        String other = "other-" + suffix();
        String heldArn = cloudMapNamespace(held);
        cloudMapNamespace(other);
        UserCredentials listing = deniedWhen("ecs:ListServicesByNamespace",
                "{\"ArnEquals\":{\"ecs:namespace\":\"" + heldArn + "\"}}");
        String byNamespace = "{\"namespace\":\"%s\"}";
        for (String named : List.of(held, heldArn)) {
            json("ecs", ECS + "ListServicesByNamespace", listing.accessKeyId(), byNamespace.formatted(named))
                    .statusCode(400).body(containsString("AccessDenied"))
                    .body(containsString("with an explicit deny"));
        }
        json("ecs", ECS + "ListServicesByNamespace", listing.accessKeyId(), byNamespace.formatted(other))
                .body(not(containsString("AccessDenied")));
        UserCredentials creating = deniedWhen("ecs:CreateService",
                "{\"ArnEquals\":{\"ecs:namespace\":\"" + heldArn + "\"}}");
        String service = "{\"cluster\":\"named-keys-%s\",\"serviceName\":\"api\",\"taskDefinition\":\"web\","
                + "\"serviceConnectConfiguration\":{\"enabled\":true,\"namespace\":\"%s\"}}";
        json("ecs", ECS + "CreateService", creating.accessKeyId(), service.formatted(suffix(), held)).statusCode(400)
                .body(containsString("AccessDenied")).body(containsString("with an explicit deny"));
        json("ecs", ECS + "CreateService", creating.accessKeyId(), service.formatted(suffix(), other))
                .body(not(containsString("AccessDenied")));
    }

    /**
     * Cloud Map's own requests name a namespace by its ID, which is never looked up as a name: a GetNamespace naming
     * one namespace's ID is checked on that namespace's ARN even where another namespace has that ID as its name, so a
     * deny on the ARN refuses it, and serves a GetNamespace naming the other namespace's ID.
     */
    @Test
    void aCloudMapNamespaceNamedByItsIdIsCheckedOnItsOwnArnWhereAnotherHasThatIdAsItsName() {
        String held = cloudMapNamespace("held-" + suffix());
        String id = held.substring(held.lastIndexOf('/') + 1);
        String other = cloudMapNamespace(id);
        String otherId = other.substring(other.lastIndexOf('/') + 1);
        UserCredentials user = deniedOn("servicediscovery:GetNamespace", held, null);
        json("servicediscovery", CLOUD_MAP + "GetNamespace", user.accessKeyId(), "{\"Id\":\"" + id + "\"}")
                .statusCode(400).body(containsString("AccessDenied")).body(containsString("with an explicit deny"));
        json("servicediscovery", CLOUD_MAP + "GetNamespace", user.accessKeyId(), "{\"Id\":\"" + otherId + "\"}")
                .statusCode(200);
    }

    /** The ARN of a new HTTP namespace of Cloud Map named {@code name}, deleted after the test. */
    private String cloudMapNamespace(String name) {
        json("servicediscovery", CLOUD_MAP + "CreateHttpNamespace", ACCOUNT, "{\"Name\":\"" + name + "\"}")
                .statusCode(200);
        cleanup.register(() -> {
            String id = cloudMapNamespaceField(name, "Id");
            if (id != null) {
                json("servicediscovery", CLOUD_MAP + "DeleteNamespace", ACCOUNT, "{\"Id\":\"" + id + "\"}");
            }
        });
        return cloudMapNamespaceField(name, "Arn");
    }

    /** {@code field} of the caller's Cloud Map namespace named {@code name}; null when it has none of that name. */
    private String cloudMapNamespaceField(String name, String field) {
        return json("servicediscovery", CLOUD_MAP + "ListNamespaces", ACCOUNT, "{}").statusCode(200).extract()
                .jsonPath().getString("Namespaces.find { it.Name == '" + name + "' }." + field);
    }

    /** A job template EMR on EKS holds, by its ARN, deleted after the test. */
    private String jobTemplate() {
        ValidatableResponse created = rest(ACCOUNT, "emr-containers").body(("{\"name\":\"named-keys-%s\","
                + "\"clientToken\":\"%s\",\"jobTemplateData\":{\"executionRoleArn\":\"arn:aws:iam::%s:role/emr-job\","
                + "\"releaseLabel\":\"emr-7.5.0-latest\",\"jobDriver\":{\"sparkSubmitJobDriver\":"
                + "{\"entryPoint\":\"s3://bucket/job.py\"}}}}").formatted(suffix(), suffix(), ACCOUNT))
                .post("/jobtemplates").then().statusCode(200);
        String id = created.extract().path("id");
        cleanup.register(() -> rest(ACCOUNT, "emr-containers").delete("/jobtemplates/" + id));
        return created.extract().path("arn");
    }

    /** A REST request to {@code service}, signed as {@code accessKeyId}. */
    private RequestSpecification rest(String accessKeyId, String service) {
        return given().port(endpoint.getPort()).contentType("application/json")
                .header("Authorization", auth(accessKeyId, service));
    }

    /**
     * AgentCore's memory event reads carry their actor and session in the path, decoded as the handler decodes them,
     * and none by a member a caller adds to the query or the body; an event stored gives them in its body, with each
     * custom namespace variable under its name.
     */
    @Test
    void anAgentCoreEventsActorSessionAndNamespaceVariablesAreRead() {
        String memory = "/memories/missing-0123456789";
        String denied = "/actor/team%2Falice/sessions/";
        String byActor = deniedWhen("bedrock-agentcore:*",
                "{\"StringEquals\":{\"bedrock-agentcore:actorId\":\"team/alice\"}}").accessKeyId();
        for (String actor : new String[]{denied, "/actor/bob/sessions/"}) {
            boolean refused = actor.equals(denied);
            String event = memory + actor + "s1/events/0000001#0a";
            agentCore(byActor, refused, "GET", event, "");
            agentCore(byActor, refused, "DELETE", event, "");
            agentCore(byActor, refused, "POST", memory + actor + "s1?actorId=bob", "{\"actorId\":\"team/alice\"}");
        }
        String bySession = deniedWhen("bedrock-agentcore:*",
                "{\"StringEquals\":{\"bedrock-agentcore:sessionId\":\"s1\"}}").accessKeyId();
        agentCore(bySession, true, "POST", memory + "/actor/bob/sessions/s1", "{}");
        agentCore(bySession, false, "POST", memory + "/actor/bob/sessions/s2", "{}");
        String written = "{\"actorId\":\"%s\",\"sessionId\":\"%s\",\"eventTimestamp\":1700000000,\"payload\":[]}";
        agentCore(byActor, true, "POST", memory + "/events", written.formatted("team/alice", "s1"));
        agentCore(byActor, false, "POST", memory + "/events", written.formatted("bob", "s1"));
        agentCore(bySession, true, "POST", memory + "/events", written.formatted("bob", "s1"));
        agentCore(bySession, false, "POST", memory + "/events", written.formatted("bob", "s2"));

        String byTenant = deniedWhen("bedrock-agentcore:CreateEvent",
                "{\"StringNotEquals\":{\"bedrock-agentcore:namespaceVariable/orgname\":\"acme\"}}").accessKeyId();
        String stored = "{\"actorId\":\"bob\",\"eventTimestamp\":1700000000,\"payload\":[],"
                + "\"extractionConfig\":{\"namespaceVariables\":{%s}}}";
        agentCore(byTenant, false, "POST", memory + "/events", stored.formatted("\"orgname\":\"acme\""));
        agentCore(byTenant, true, "POST", memory + "/events",
                stored.formatted("\"orgname\":\"globex\",\"teamname\":\"acme\""));
        agentCore(byTenant, true, "POST", memory + "/events", stored.formatted(""));
    }

    /** Sends an AgentCore request and checks whether IAM refuses it; the memory it names does not exist. */
    private void agentCore(String accessKeyId, boolean refused, String method, String path, String body) {
        RequestSpecification request = rest(accessKeyId, "bedrock-agentcore").urlEncodingEnabled(false);
        String sent = path.replace("#", "%23");
        ValidatableResponse answered = (body.isEmpty() ? request : request.body(body)).request(method, sent).then();
        if (refused) {
            answered.statusCode(403).body(containsString("not authorized to perform"));
        } else {
            answered.statusCode(not(equalTo(403))).body(not(containsString("not authorized to perform")));
        }
    }

    /**
     * A key naming a path of members reads the member at that path from the top of the request:
     * {@code codebuild:vpcConfig.vpcId}, CreateProject's {@code vpcConfig.vpcId}. A key holding a variable is read
     * under the name each element of its list fills it with:
     * {@code codebuild:secondarySources/${sourceIdentifier}.location}, each secondary source's location under its
     * identifier.
     */
    @Test
    void aCodeBuildPathKeyAndAKeyHoldingAVariableReadTheMembersTheyName() {
        UserCredentials byPath = deniedWhen("codebuild:CreateProject",
                "{\"StringEquals\":{\"codebuild:vpcConfig.vpcId\":\"vpc-denied\"}}");
        String vpc = ",\"vpcConfig\":{\"vpcId\":\"%s\",\"subnets\":[\"subnet-1\"],\"securityGroupIds\":[\"sg-1\"]}";
        createProject(byPath, vpc.formatted("vpc-denied")).statusCode(400).body(containsString("AccessDenied"));
        servedProject(byPath, vpc.formatted("vpc-other"));
        UserCredentials byVariable = deniedWhen("codebuild:CreateProject",
                "{\"StringLike\":{\"codebuild:secondarySources/restricted.location\":\"*\"}}");
        String source = ",\"secondarySources\":[{\"type\":\"S3\",\"sourceIdentifier\":\"%s\","
                + "\"location\":\"bucket/source.zip\"}]";
        createProject(byVariable, source.formatted("restricted")).statusCode(400)
                .body(containsString("AccessDenied"));
        servedProject(byVariable, source.formatted("other"));
    }

    /**
     * {@code codebuild:environment.privilegedMode} carries no value for a number, as IAM reads no boolean from one, so
     * CodeBuild refuses the number before it reads it as {@code true}: a {@code Bool} deny on privileged projects is
     * never passed by {@code "privilegedMode": 1}. Text names a boolean in any case, as IAM reads it, so
     * {@code "fAlsE"} creates an unprivileged project.
     */
    @Test
    void aCodeBuildPrivilegedModeDenyIsNotPassedByANumber() {
        UserCredentials user = deniedWhen("codebuild:CreateProject",
                "{\"Bool\":{\"codebuild:environment.privilegedMode\":\"true\"}}");

        privilegedProject(user, "true").statusCode(400).body(containsString("AccessDenied"));
        privilegedProject(user, "1").statusCode(400)
                .body(containsString("SerializationException"))
                .body(containsString("NUMBER_VALUE can not be converted to a Boolean"));
        JsonPath created = privilegedProject(user, "\"fAlsE\"").statusCode(200).extract().jsonPath();
        String name = created.getString("project.name");
        try {
            assertFalse(created.getBoolean("project.environment.privilegedMode"));
        } finally {
            json("codebuild", "CodeBuild_20161006.DeleteProject", ACCOUNT, "{\"name\":\"" + name + "\"}")
                    .statusCode(200);
        }
    }

    /** A CodeBuild CreateProject request whose environment's {@code privilegedMode} is {@code value}, as JSON. */
    private ValidatableResponse privilegedProject(UserCredentials user, String value) {
        return json("codebuild", "CodeBuild_20161006.CreateProject", user.accessKeyId(), ("{\"name\":\"named-keys-%s\","
                + "\"source\":{\"type\":\"NO_SOURCE\",\"buildspec\":\"version: 0.2\"},"
                + "\"artifacts\":{\"type\":\"NO_ARTIFACTS\"},\"environment\":{\"type\":\"LINUX_CONTAINER\","
                + "\"image\":\"aws/codebuild/standard:7.0\",\"computeType\":\"BUILD_GENERAL1_SMALL\","
                + "\"privilegedMode\":%s},\"serviceRole\":\"arn:aws:iam::%s:role/named-keys\"}")
                .formatted(suffix(), value, ACCOUNT));
    }

    /**
     * A number names no boolean, so IAM gives it no {@code ssm:Overwrite} and Parameter Store refuses it before reading
     * it, where reading it as true would overwrite past a deny on true. {@code "TRUE"} is true to both.
     */
    @Test
    void aParameterStoreOverwriteDenyIsNotPassedByANumber() {
        UserCredentials user = deniedWhen("ssm:PutParameter", "{\"Bool\":{\"ssm:Overwrite\":\"true\"}}");
        String name = "/named-keys/" + suffix();
        String put = "{\"Name\":\"" + name + "\",\"Type\":\"String\",\"Value\":\"v\",\"Overwrite\":%s}";

        json("ssm", "AmazonSSM.PutParameter", user.accessKeyId(), put.formatted("false")).statusCode(200);
        cleanup.register(() -> json("ssm", "AmazonSSM.DeleteParameter", ACCOUNT, "{\"Name\":\"" + name + "\"}"));
        json("ssm", "AmazonSSM.PutParameter", user.accessKeyId(), put.formatted("true")).statusCode(400)
                .body(containsString("AccessDenied"));
        json("ssm", "AmazonSSM.PutParameter", user.accessKeyId(), put.formatted("\"TRUE\"")).statusCode(400)
                .body(containsString("AccessDenied"));
        json("ssm", "AmazonSSM.PutParameter", user.accessKeyId(), put.formatted("1")).statusCode(400)
                .body(containsString("SerializationException"))
                .body(containsString("NUMBER_VALUE can not be converted to a Boolean"));
        json("ssm", "AmazonSSM.GetParameter", ACCOUNT, "{\"Name\":\"" + name + "\"}").statusCode(200)
                .body(containsString("\"Version\":1"));
        json("ssm", "AmazonSSM.PutParameter", ACCOUNT, put.formatted("\"TRUE\"")).statusCode(200)
                .body(containsString("\"Version\":2"));
    }

    /**
     * A number names no boolean, so IAM gives it no {@code secretsmanager:ForceDeleteWithoutRecovery} and Secrets
     * Manager refuses it before reading it, where reading it as true would delete past a deny on true.
     */
    @Test
    void aSecretsManagerForceDeleteDenyIsNotPassedByANumber() {
        UserCredentials user = deniedWhen("secretsmanager:DeleteSecret",
                "{\"Bool\":{\"secretsmanager:ForceDeleteWithoutRecovery\":\"true\"}}");
        String name = "named-keys-" + suffix();
        String delete = "{\"SecretId\":\"" + name + "\",\"ForceDeleteWithoutRecovery\":%s}";
        json("secretsmanager", "secretsmanager.CreateSecret", ACCOUNT,
                "{\"Name\":\"" + name + "\",\"SecretString\":\"s\"}").statusCode(200);
        cleanup.register(() -> json("secretsmanager", "secretsmanager.DeleteSecret", ACCOUNT,
                delete.formatted("true")));

        json("secretsmanager", "secretsmanager.DeleteSecret", user.accessKeyId(), delete.formatted("true"))
                .statusCode(400).body(containsString("AccessDenied"));
        json("secretsmanager", "secretsmanager.DeleteSecret", user.accessKeyId(), delete.formatted("\"TRUE\""))
                .statusCode(400).body(containsString("AccessDenied"));
        json("secretsmanager", "secretsmanager.DeleteSecret", user.accessKeyId(), delete.formatted("1"))
                .statusCode(400)
                .body(containsString("SerializationException"))
                .body(containsString("NUMBER_VALUE can not be converted to a Boolean"));
        json("secretsmanager", "secretsmanager.DescribeSecret", ACCOUNT, "{\"SecretId\":\"" + name + "\"}")
                .statusCode(200).body(not(containsString("DeletedDate")));
        json("secretsmanager", "secretsmanager.DeleteSecret", ACCOUNT, delete.formatted("\"TRUE\""))
                .statusCode(200);
        json("secretsmanager", "secretsmanager.DescribeSecret", ACCOUNT, "{\"SecretId\":\"" + name + "\"}")
                .statusCode(400).body(containsString("ResourceNotFoundException"));
    }

    /**
     * A number names no boolean, so IAM gives it no {@code memorydb:TLSEnabled} and MemoryDB refuses it before
     * reading it, where reading it as true would create a cluster past a deny on true.
     */
    @Test
    void aMemoryDbTlsDenyIsNotPassedByANumber() {
        UserCredentials user = deniedWhen("memorydb:CreateCluster", "{\"Bool\":{\"memorydb:TLSEnabled\":\"true\"}}");
        String create = "{\"ClusterName\":\"named-keys-" + suffix() + "\",\"NodeType\":\"db.t4g.small\","
                + "\"ACLName\":\"open-access\",\"TLSEnabled\":%s}";

        json("memorydb", "AmazonMemoryDB.CreateCluster", user.accessKeyId(), create.formatted("true"))
                .statusCode(400).body(containsString("AccessDenied"));
        json("memorydb", "AmazonMemoryDB.CreateCluster", user.accessKeyId(), create.formatted("1"))
                .statusCode(400)
                .body(containsString("SerializationException"))
                .body(containsString("NUMBER_VALUE can not be converted to a Boolean"));
    }

    /**
     * A create giving no {@code TLSEnabled} is checked with {@code memorydb:TLSEnabled} true, as the Service
     * Authorization Reference's row says the key "defaults to true value if parameter is not present".
     */
    @Test
    void aMemoryDbCreateGivingNoTlsIsCheckedAsTrue() {
        UserCredentials user = deniedWhen("memorydb:CreateCluster", "{\"Bool\":{\"memorydb:TLSEnabled\":\"true\"}}");

        json("memorydb", "AmazonMemoryDB.CreateCluster", user.accessKeyId(), "{\"ClusterName\":\"named-keys-"
                + suffix() + "\",\"NodeType\":\"db.t4g.small\",\"ACLName\":\"open-access\"}")
                .statusCode(400).body(containsString("AccessDenied"));
    }

    /**
     * {@code memorydb:UserAuthenticationMode} is the {@code Type} of a new user's {@code AuthenticationMode}, which the
     * Service Authorization Reference's row names "the UserAuthenticationMode.Type parameter in the request".
     */
    @Test
    void aMemoryDbUserIsCheckedOnTheTypeOfItsAuthenticationMode() {
        UserCredentials user = deniedWhen("memorydb:CreateUser",
                "{\"StringEquals\":{\"memorydb:UserAuthenticationMode\":\"iam\"}}");
        String name = "named-keys-" + suffix();
        String create = "{\"UserName\":\"" + name + "\",\"AccessString\":\"on ~* +@all\",\"AuthenticationMode\":%s}";
        cleanup.register(() -> json("memorydb", "AmazonMemoryDB.DeleteUser", ACCOUNT,
                "{\"UserName\":\"" + name + "\"}"));

        json("memorydb", "AmazonMemoryDB.CreateUser", user.accessKeyId(), create.formatted("{\"Type\":\"iam\"}"))
                .statusCode(400).body(containsString("AccessDenied"));
        json("memorydb", "AmazonMemoryDB.CreateUser", user.accessKeyId(),
                create.formatted("{\"Type\":\"password\",\"Passwords\":[\"named-keys-password\"]}"))
                .statusCode(200);
    }

    /**
     * {@code kms:EncryptionContext:${EncryptionContextKey}} is read once for each pair of the request's encryption
     * context, under its key, which a policy names letter case aside, as KMS's guide says: "The key name is not case
     * sensitive."
     */
    @Test
    void aKmsEncryptionContextPairIsReadUnderItsKey() {
        UserCredentials user = deniedWhen("kms:Encrypt",
                "{\"StringEquals\":{\"kms:EncryptionContext:Stage\":\"prod\"}}");
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient caller = AwsTestClients.create(KmsClient.builder(), user.accessKeyId(),
                     user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            String keyId = admin.createKey(r -> r.description("encryption context")).keyMetadata().keyId();
            try {
                SdkBytes plaintext = SdkBytes.fromUtf8String("p");
                denied(() -> caller.encrypt(r -> r.keyId(keyId).plaintext(plaintext)
                        .encryptionContext(Map.of("Stage", "prod"))));
                denied(() -> caller.encrypt(r -> r.keyId(keyId).plaintext(plaintext)
                        .encryptionContext(Map.of("stage", "prod"))));
                caller.encrypt(r -> r.keyId(keyId).plaintext(plaintext).encryptionContext(Map.of("Stage", "dev")));
                caller.encrypt(r -> r.keyId(keyId).plaintext(plaintext).encryptionContext(Map.of("Team", "prod")));
            } finally {
                admin.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(7));
            }
        }
    }

    /**
     * {@code kms:EncryptionContextKeys} holds the key of each pair of the request's encryption context, without its
     * value, as the Service Authorization Reference says: "This condition key evaluates only the key in each key-value
     * encryption context pair".
     */
    @Test
    void aKmsEncryptionContextKeysAreReadWithoutTheirValues() {
        UserCredentials user = deniedWhen("kms:Encrypt",
                "{\"ForAnyValue:StringEquals\":{\"kms:EncryptionContextKeys\":\"Stage\"}}");
        // Denied any key but Team: a blank key is a key of the context KMS keeps, so it is outside the list too.
        UserCredentials listed = deniedWhen("kms:Encrypt",
                "{\"ForAnyValue:StringNotEquals\":{\"kms:EncryptionContextKeys\":[\"Team\"]}}");
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient caller = AwsTestClients.create(KmsClient.builder(), user.accessKeyId(),
                     user.secretAccessKey(), Region.US_EAST_1, endpoint);
             KmsClient teams = AwsTestClients.create(KmsClient.builder(), listed.accessKeyId(),
                     listed.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            String keyId = admin.createKey(r -> r.description("encryption context keys")).keyMetadata().keyId();
            try {
                SdkBytes plaintext = SdkBytes.fromUtf8String("p");
                denied(() -> caller.encrypt(r -> r.keyId(keyId).plaintext(plaintext)
                        .encryptionContext(Map.of("Stage", "any", "Team", "a"))));
                caller.encrypt(r -> r.keyId(keyId).plaintext(plaintext).encryptionContext(Map.of("Team", "Stage")));
                caller.encrypt(r -> r.keyId(keyId).plaintext(plaintext));
                teams.encrypt(r -> r.keyId(keyId).plaintext(plaintext).encryptionContext(Map.of("Team", "a")));
                denied(() -> teams.encrypt(r -> r.keyId(keyId).plaintext(plaintext)
                        .encryptionContext(Map.of("Team", "a", " ", "extra"))));
            } finally {
                admin.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(7));
            }
        }
    }

    /**
     * {@code kms:CallerAccount} holds the caller's account, as the Service Authorization Reference says: "based on the
     * AWS account ID of the caller".
     */
    @Test
    void aKmsRequestCarriesItsCallersAccount() {
        UserCredentials ours = deniedWhen("kms:DescribeKey",
                "{\"StringEquals\":{\"kms:CallerAccount\":\"" + ACCOUNT + "\"}}");
        UserCredentials others = deniedWhen("kms:DescribeKey",
                "{\"StringEquals\":{\"kms:CallerAccount\":\"111122223333\"}}");
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient denied = AwsTestClients.create(KmsClient.builder(), ours.accessKeyId(),
                     ours.secretAccessKey(), Region.US_EAST_1, endpoint);
             KmsClient served = AwsTestClients.create(KmsClient.builder(), others.accessKeyId(),
                     others.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            String keyId = admin.createKey(r -> r.description("caller account")).keyMetadata().keyId();
            try {
                denied(() -> denied.describeKey(r -> r.keyId(keyId)));
                served.describeKey(r -> r.keyId(keyId));
            } finally {
                admin.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(7));
            }
        }
    }

    /**
     * {@code kms:RequestAlias} is the alias a request names its key by, as an alias name or an alias ARN, and nothing
     * when it names the key by its ID or ARN: the KMS developer guide says the KeyId "must be a matching alias name or
     * alias ARN".
     */
    @Test
    void aKmsRequestAliasIsTheAliasItsKeyIdNames() {
        String alias = "alias/named-keys-" + suffix();
        UserCredentials user = deniedWhen("kms:DescribeKey",
                "{\"StringEquals\":{\"kms:RequestAlias\":\"" + alias + "\"}}");
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient caller = kms(user)) {
            KeyMetadata key = admin.createKey(r -> r.description("request alias")).keyMetadata();
            try {
                admin.createAlias(r -> r.aliasName(alias).targetKeyId(key.keyId()));
                String aliasArn = key.arn().substring(0, key.arn().lastIndexOf(":key/") + 1) + alias;
                denied(() -> caller.describeKey(r -> r.keyId(alias)));
                denied(() -> caller.describeKey(r -> r.keyId(aliasArn)));
                caller.describeKey(r -> r.keyId(key.keyId()));
                caller.describeKey(r -> r.keyId(key.arn()));
            } finally {
                try {
                    admin.deleteAlias(r -> r.aliasName(alias));
                } finally {
                    admin.scheduleKeyDeletion(r -> r.keyId(key.keyId()).pendingWindowInDays(7));
                }
            }
        }
    }

    /**
     * {@code kms:EncryptionAlgorithm} is {@code SYMMETRIC_DEFAULT} on a data key request, which carries no algorithm,
     * and on an Encrypt giving none, and {@code kms:PolicyName} is {@code default} on a GetKeyPolicy giving no name:
     * the KMS developer guide gives both keys those values where the request does not.
     */
    @Test
    void aKmsKeyTheRequestGivesNoValueForHoldsTheValueTheGuideGivesIt() {
        String symmetric = "{\"StringEquals\":{\"kms:EncryptionAlgorithm\":\"SYMMETRIC_DEFAULT\"}}";
        UserCredentials dataKeys = deniedWhen("kms:GenerateDataKey", symmetric);
        UserCredentials encrypts = deniedWhen("kms:Encrypt", symmetric);
        // A negated operator matches a key the request lacks: the default keeps the data key served.
        UserCredentials others = deniedWhen("kms:GenerateDataKey",
                "{\"StringNotEquals\":{\"kms:EncryptionAlgorithm\":\"SYMMETRIC_DEFAULT\"}}");
        UserCredentials policies = deniedWhen("kms:GetKeyPolicy",
                "{\"StringEquals\":{\"kms:PolicyName\":\"default\"}}");
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient dataKeyCaller = kms(dataKeys);
             KmsClient encryptCaller = kms(encrypts);
             KmsClient otherCaller = kms(others);
             KmsClient policyCaller = kms(policies)) {
            String keyId = admin.createKey(r -> r.description("default values")).keyMetadata().keyId();
            try {
                denied(() -> dataKeyCaller.generateDataKey(r -> r.keyId(keyId).keySpec(DataKeySpec.AES_256)));
                denied(() -> encryptCaller.encrypt(r -> r.keyId(keyId).plaintext(SdkBytes.fromUtf8String("x"))));
                otherCaller.generateDataKey(r -> r.keyId(keyId).keySpec(DataKeySpec.AES_256));
                denied(() -> policyCaller.getKeyPolicy(r -> r.keyId(keyId)));
                denied(() -> policyCaller.getKeyPolicy(r -> r.keyId(keyId).policyName("default")));
            } finally {
                admin.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(7));
            }
        }
    }

    /**
     * A CreateGrant request carries its operations as {@code kms:GrantOperations}, the encryption context constraint
     * it has as {@code kms:GrantConstraintType}, not its SourceArn, and that SourceArn as
     * {@code kms:GrantConstraintSourceArn}, as the KMS developer guide names them.
     */
    @Test
    void aKmsGrantsOperationsConstraintTypeAndSourceArnAreRead() {
        UserCredentials types = deniedWhen("kms:CreateGrant",
                "{\"StringEquals\":{\"kms:GrantConstraintType\":\"EncryptionContextEquals\"}}");
        UserCredentials operations = deniedWhen("kms:CreateGrant",
                "{\"ForAnyValue:StringEquals\":{\"kms:GrantOperations\":\"Decrypt\"}}");
        String table = "arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":table/named-keys";
        UserCredentials sources = deniedWhen("kms:CreateGrant",
                "{\"ArnLike\":{\"kms:GrantConstraintSourceArn\":\"" + table + "\"}}");
        String grantee = "arn:aws:iam::" + ACCOUNT + ":root";
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient typeCaller = kms(types);
             KmsClient operationCaller = kms(operations);
             KmsClient sourceCaller = kms(sources)) {
            String keyId = admin.createKey(r -> r.description("grant keys")).keyMetadata().keyId();
            try {
                denied(() -> typeCaller.createGrant(r -> r.keyId(keyId).granteePrincipal(grantee)
                        .operations(GrantOperation.ENCRYPT)
                        .constraints(c -> c.encryptionContextEquals(Map.of("Team", "a")))));
                typeCaller.createGrant(r -> r.keyId(keyId).granteePrincipal(grantee).operations(GrantOperation.ENCRYPT)
                        .constraints(c -> c.encryptionContextSubset(Map.of("Team", "a"))));
                typeCaller.createGrant(r -> r.keyId(keyId).granteePrincipal(grantee).operations(GrantOperation.ENCRYPT)
                        .constraints(c -> c.sourceArn(table)));
                denied(() -> operationCaller.createGrant(r -> r.keyId(keyId).granteePrincipal(grantee)
                        .operations(GrantOperation.ENCRYPT, GrantOperation.DECRYPT)));
                operationCaller.createGrant(r -> r.keyId(keyId).granteePrincipal(grantee)
                        .operations(GrantOperation.ENCRYPT));
                denied(() -> sourceCaller.createGrant(r -> r.keyId(keyId).granteePrincipal(grantee)
                        .operations(GrantOperation.ENCRYPT).constraints(c -> c.sourceArn(table))));
                sourceCaller.createGrant(r -> r.keyId(keyId).granteePrincipal(grantee)
                        .operations(GrantOperation.ENCRYPT));
            } finally {
                admin.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(7));
            }
        }
    }

    /**
     * {@code kms:DataKeyPairSpec} is a GenerateDataKeyPair's KeyPairSpec, {@code kms:KeyOrigin} a CreateKey's Origin,
     * and {@code kms:ScheduleKeyDeletionPendingWindowInDays} a ScheduleKeyDeletion's PendingWindowInDays, the
     * parameters the KMS developer guide names; a CreateKey giving no Origin carries no {@code kms:KeyOrigin}, the
     * guide giving the key no value there.
     */
    @Test
    void aKmsKeyIsReadFromTheParameterTheGuideNames() {
        UserCredentials pairs = deniedWhen("kms:GenerateDataKeyPair",
                "{\"StringEquals\":{\"kms:DataKeyPairSpec\":\"RSA_2048\"}}");
        UserCredentials origins = deniedWhen("kms:CreateKey", "{\"StringEquals\":{\"kms:KeyOrigin\":\"EXTERNAL\"}}");
        UserCredentials unnamed = deniedWhen("kms:CreateKey", "{\"Null\":{\"kms:KeyOrigin\":\"true\"}}");
        UserCredentials windows = deniedWhen("kms:ScheduleKeyDeletion",
                "{\"NumericLessThanEquals\":{\"kms:ScheduleKeyDeletionPendingWindowInDays\":\"21\"}}");
        List<String> created = new ArrayList<>();
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient pairCaller = kms(pairs);
             KmsClient originCaller = kms(origins);
             KmsClient unnamedCaller = kms(unnamed);
             KmsClient windowCaller = kms(windows)) {
            String keyId = admin.createKey(r -> r.description("named parameters")).keyMetadata().keyId();
            created.add(keyId);
            try {
                denied(() -> pairCaller.generateDataKeyPair(r -> r.keyId(keyId).keyPairSpec(DataKeyPairSpec.RSA_2048)));
                pairCaller.generateDataKeyPair(r -> r.keyId(keyId).keyPairSpec(DataKeyPairSpec.ECC_NIST_P256));
                denied(() -> originCaller.createKey(r -> r.origin(OriginType.EXTERNAL)));
                created.add(originCaller.createKey(r -> r.description("no origin")).keyMetadata().keyId());
                denied(() -> unnamedCaller.createKey(r -> r.description("no origin")));
                created.add(unnamedCaller.createKey(r -> r.origin(OriginType.AWS_KMS)).keyMetadata().keyId());
                denied(() -> windowCaller.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(7)));
                windowCaller.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(30));
                created.remove(keyId);
            } finally {
                for (String deleted : created) {
                    admin.scheduleKeyDeletion(r -> r.keyId(deleted).pendingWindowInDays(7));
                }
            }
        }
    }

    /**
     * {@code kms:TrailingDaysWithoutKeyUsage} is read from the record of the key DisableKey and ScheduleKeyDeletion act
     * on: the whole days since its last use, none for a key just used. A deny on DisableKey below one day refuses it,
     * one from one day on lets it through, and a deny on ScheduleKeyDeletion below 90 days refuses it. The days a used
     * key's record gives from its last use are read in {@code IamConditionContextResolverTest}, at a fixed clock.
     */
    @Test
    void aKmsKeysTrailingDaysWithoutUsageAreReadFromItsRecord() {
        UserCredentials recent = deniedWhen("kms:DisableKey",
                "{\"NumericLessThan\":{\"kms:TrailingDaysWithoutKeyUsage\":\"1\"}}");
        UserCredentials idle = deniedWhen("kms:DisableKey",
                "{\"NumericGreaterThanEquals\":{\"kms:TrailingDaysWithoutKeyUsage\":\"1\"}}");
        UserCredentials deleting = deniedWhen("kms:ScheduleKeyDeletion",
                "{\"NumericLessThan\":{\"kms:TrailingDaysWithoutKeyUsage\":\"90\"}}");
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient recentCaller = kms(recent);
             KmsClient idleCaller = kms(idle);
             KmsClient deletingCaller = kms(deleting)) {
            String keyId = admin.createKey(r -> r.description("trailing days")).keyMetadata().keyId();
            try {
                admin.encrypt(r -> r.keyId(keyId).plaintext(SdkBytes.fromUtf8String("used")));
                denied(() -> recentCaller.disableKey(r -> r.keyId(keyId)));
                idleCaller.disableKey(r -> r.keyId(keyId));
                admin.enableKey(r -> r.keyId(keyId));
                denied(() -> deletingCaller.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(7)));
            } finally {
                admin.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(7));
            }
        }
    }

    /**
     * The properties of the key an operation acts on are read from its record, on any operation authorized for a key,
     * as the Service Authorization Reference gives {@code kms:KeySpec}, {@code kms:KeyUsage}, {@code kms:KeyOrigin},
     * {@code kms:MultiRegion} and {@code kms:MultiRegionKeyType}: a deny on a value refuses the operation on a key
     * holding it and serves it on one that does not, a key in one Region holding no multi-Region key type.
     */
    @Test
    void aKmsKeysPropertiesAreReadFromItsRecordOnTheOperationsActingOnIt() {
        UserCredentials bySpec = deniedWhen("kms:DescribeKey",
                "{\"StringEquals\":{\"kms:KeySpec\":\"SYMMETRIC_DEFAULT\"}}");
        UserCredentials byUsage = deniedWhen("kms:DescribeKey",
                "{\"StringEquals\":{\"kms:KeyUsage\":\"SIGN_VERIFY\"}}");
        UserCredentials byOrigin = deniedWhen("kms:DescribeKey", "{\"StringEquals\":{\"kms:KeyOrigin\":\"EXTERNAL\"}}");
        UserCredentials byMultiRegion = deniedWhen("kms:Encrypt", "{\"Bool\":{\"kms:MultiRegion\":\"true\"}}");
        UserCredentials byType = deniedWhen("kms:DescribeKey",
                "{\"StringEquals\":{\"kms:MultiRegionKeyType\":\"PRIMARY\"}}");
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient specCaller = kms(bySpec);
             KmsClient usageCaller = kms(byUsage);
             KmsClient originCaller = kms(byOrigin);
             KmsClient multiRegionCaller = kms(byMultiRegion);
             KmsClient typeCaller = kms(byType)) {
            List<String> created = new ArrayList<>();
            try {
                String symmetric = admin.createKey(r -> r.description("properties")).keyMetadata().keyId();
                created.add(symmetric);
                String signing = admin.createKey(r -> r.keyUsage(KeyUsageType.SIGN_VERIFY).keySpec(KeySpec.RSA_2048))
                        .keyMetadata().keyId();
                created.add(signing);
                String external = admin.createKey(r -> r.origin(OriginType.EXTERNAL)).keyMetadata().keyId();
                created.add(external);
                String primary = admin.createKey(r -> r.multiRegion(true)).keyMetadata().keyId();
                created.add(primary);

                denied(() -> specCaller.describeKey(r -> r.keyId(symmetric)));
                specCaller.describeKey(r -> r.keyId(signing));
                denied(() -> usageCaller.describeKey(r -> r.keyId(signing)));
                usageCaller.describeKey(r -> r.keyId(symmetric));
                denied(() -> originCaller.describeKey(r -> r.keyId(external)));
                originCaller.describeKey(r -> r.keyId(symmetric));
                denied(() -> multiRegionCaller.encrypt(r -> r.keyId(primary).plaintext(SdkBytes.fromUtf8String("a"))));
                multiRegionCaller.encrypt(r -> r.keyId(symmetric).plaintext(SdkBytes.fromUtf8String("a")));
                denied(() -> typeCaller.describeKey(r -> r.keyId(primary)));
                typeCaller.describeKey(r -> r.keyId(symmetric));
            } finally {
                for (String keyId : created) {
                    admin.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(7));
                }
            }
        }
    }

    /**
     * {@code kms:ResourceAliases} holds the name of each alias associated with the key an operation acts on, however
     * the request names the key, as the KMS developer guide says ("It does not matter whether or how the KMS key is
     * identified in the request"): a deny on an alias refuses the operation on the key it points at, named by its ID,
     * and serves it on a key holding another alias; once the alias is moved, the deny follows it to its new key.
     */
    @Test
    void aKmsKeysAliasesAreReadFromItsRecordOnTheOperationsActingOnIt() {
        String denied = "alias/named-keys-denied-" + suffix();
        String other = "alias/named-keys-other-" + suffix();
        UserCredentials user = deniedWhen("kms:DescribeKey",
                "{\"ForAnyValue:StringEquals\":{\"kms:ResourceAliases\":\"" + denied + "\"}}");
        List<String> created = new ArrayList<>();
        List<String> aliases = new ArrayList<>();
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient caller = kms(user)) {
            try {
                String aliased = admin.createKey(r -> r.description("aliased")).keyMetadata().keyId();
                created.add(aliased);
                String unaliased = admin.createKey(r -> r.description("unaliased")).keyMetadata().keyId();
                created.add(unaliased);
                admin.createAlias(r -> r.aliasName(denied).targetKeyId(aliased));
                aliases.add(denied);
                admin.createAlias(r -> r.aliasName(other).targetKeyId(unaliased));
                aliases.add(other);

                denied(() -> caller.describeKey(r -> r.keyId(aliased)));
                caller.describeKey(r -> r.keyId(unaliased));

                admin.updateAlias(r -> r.aliasName(denied).targetKeyId(unaliased));
                caller.describeKey(r -> r.keyId(aliased));
                denied(() -> caller.describeKey(r -> r.keyId(unaliased)));
            } finally {
                // Only the aliases made are deleted, so a setup failing before one does not hide its own error.
                aliases.forEach(alias -> admin.deleteAlias(r -> r.aliasName(alias)));
                scheduleDeletion(admin, created);
            }
        }
    }

    /**
     * A key policy gives {@code kms:ResourceAliases} no value: the KMS developer guide lists it for "IAM policies
     * only", so a key policy denying the caller on the key's alias leaves the request to its identity policies, while
     * its deny on {@code kms:KeySpec}, which key policies read, refuses it.
     */
    @Test
    void aKmsKeyPolicyReadsNoResourceAliases() {
        String alias = "alias/named-keys-policy-" + suffix();
        String name = "named-keys-" + suffix();
        String authorization = auth(ACCOUNT, "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "named-keys", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""");
        String keyPolicy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"},
                {"Effect":"Deny","Principal":{"AWS":"arn:aws:iam::%s:user/%s"},"Action":"kms:DescribeKey",
                "Resource":"*","Condition":%s}]}""";
        List<String> created = new ArrayList<>();
        List<String> aliases = new ArrayList<>();
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient caller = kms(user)) {
            try {
                String byAlias = admin.createKey(r -> r.policy(keyPolicy.formatted(ACCOUNT, ACCOUNT, name,
                        "{\"ForAnyValue:StringEquals\":{\"kms:ResourceAliases\":\"" + alias + "\"}}")))
                        .keyMetadata().keyId();
                created.add(byAlias);
                String bySpec = admin.createKey(r -> r.policy(keyPolicy.formatted(ACCOUNT, ACCOUNT, name,
                        "{\"StringEquals\":{\"kms:KeySpec\":\"SYMMETRIC_DEFAULT\"}}"))).keyMetadata().keyId();
                created.add(bySpec);
                admin.createAlias(r -> r.aliasName(alias).targetKeyId(byAlias));
                aliases.add(alias);

                caller.describeKey(r -> r.keyId(byAlias));
                denied(() -> caller.describeKey(r -> r.keyId(bySpec)));
            } finally {
                aliases.forEach(made -> admin.deleteAlias(r -> r.aliasName(made)));
                scheduleDeletion(admin, created);
            }
        }
    }

    /**
     * A key policy gives {@code aws:ResourceTag/tag-key} no value: the KMS developer guide says it "is supported only
     * in IAM policies. It isn't supported in key policies", so a key policy denying the caller on the key's tag leaves
     * the request to its identity policies, while an identity policy denying it on the same tag refuses it.
     */
    @Test
    void aKmsKeyPolicyReadsNoResourceTag() {
        String name = "named-keys-" + suffix();
        String authorization = auth(ACCOUNT, "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "named-keys", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""");
        String onTag = "{\"StringEquals\":{\"aws:ResourceTag/team\":\"finance\"}}";
        UserCredentials identityDenied = deniedWhen("kms:DescribeKey", onTag);
        String keyPolicy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"},
                {"Effect":"Deny","Principal":{"AWS":"arn:aws:iam::%s:user/%s"},"Action":"kms:DescribeKey",
                "Resource":"*","Condition":%s}]}""".formatted(ACCOUNT, ACCOUNT, name, onTag);
        List<String> created = new ArrayList<>();
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient caller = kms(user);
             KmsClient identityCaller = kms(identityDenied)) {
            try {
                String tagged = admin.createKey(r -> r.policy(keyPolicy)
                        .tags(Tag.builder().tagKey("team").tagValue("finance").build())).keyMetadata().keyId();
                created.add(tagged);

                caller.describeKey(r -> r.keyId(tagged));
                denied(() -> identityCaller.describeKey(r -> r.keyId(tagged)));
            } finally {
                scheduleDeletion(admin, created);
            }
        }
    }

    /**
     * A ReEncrypt's parts each read their own side of it: {@code kms:ReEncryptOnSameKey} is whether its destination
     * key, by ID or by alias, is the key its ciphertext was encrypted under, as the KMS developer guide says ("the same
     * one used for the original encryption"); {@code kms:ReEncryptFrom} takes {@code kms:RequestAlias} from its
     * SourceKeyId and {@code kms:EncryptionAlgorithm} from its SourceEncryptionAlgorithm, {@code SYMMETRIC_DEFAULT}
     * where it gives none, and {@code kms:ReEncryptTo} both from its destination members.
     */
    @Test
    void aKmsReEncryptsPartsEachReadTheirOwnSide() {
        String alias = "alias/named-keys-" + suffix();
        UserCredentials sameKeys = deniedWhen("kms:ReEncryptTo", "{\"Bool\":{\"kms:ReEncryptOnSameKey\":\"false\"}}");
        UserCredentials sourceAliases = deniedWhen("kms:ReEncryptFrom",
                "{\"StringEquals\":{\"kms:RequestAlias\":\"" + alias + "\"}}");
        UserCredentials rsaDestinations = deniedWhen("kms:ReEncryptTo",
                "{\"StringEquals\":{\"kms:EncryptionAlgorithm\":\"RSAES_OAEP_SHA_256\"}}");
        // A negated operator matches a key the request lacks: the default keeps the re-encryption served.
        UserCredentials symmetricSources = deniedWhen("kms:ReEncryptFrom",
                "{\"StringNotEquals\":{\"kms:EncryptionAlgorithm\":\"SYMMETRIC_DEFAULT\"}}");
        List<String> created = new ArrayList<>();
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient sameCaller = kms(sameKeys);
             KmsClient aliasCaller = kms(sourceAliases);
             KmsClient rsaCaller = kms(rsaDestinations);
             KmsClient symmetricCaller = kms(symmetricSources)) {
            boolean aliased = false;
            try {
                String source = admin.createKey(r -> r.description("re-encrypt source")).keyMetadata().keyId();
                created.add(source);
                String other = admin.createKey(r -> r.description("re-encrypt destination")).keyMetadata().keyId();
                created.add(other);
                String rsa = admin.createKey(r -> r.keySpec(KeySpec.RSA_2048).keyUsage(KeyUsageType.ENCRYPT_DECRYPT))
                        .keyMetadata().keyId();
                created.add(rsa);
                admin.createAlias(r -> r.aliasName(alias).targetKeyId(source));
                aliased = true;
                SdkBytes blob = admin.encrypt(r -> r.keyId(source).plaintext(SdkBytes.fromUtf8String("x")))
                        .ciphertextBlob();
                sameCaller.reEncrypt(r -> r.ciphertextBlob(blob).destinationKeyId(source));
                sameCaller.reEncrypt(r -> r.ciphertextBlob(blob).destinationKeyId(alias));
                denied(() -> sameCaller.reEncrypt(r -> r.ciphertextBlob(blob).destinationKeyId(other)));
                denied(() -> aliasCaller.reEncrypt(r -> r.ciphertextBlob(blob).sourceKeyId(alias)
                        .destinationKeyId(other)));
                aliasCaller.reEncrypt(r -> r.ciphertextBlob(blob).destinationKeyId(alias));
                denied(() -> rsaCaller.reEncrypt(r -> r.ciphertextBlob(blob).destinationKeyId(rsa)
                        .destinationEncryptionAlgorithm(EncryptionAlgorithmSpec.RSAES_OAEP_SHA_256)));
                rsaCaller.reEncrypt(r -> r.ciphertextBlob(blob).destinationKeyId(other));
                symmetricCaller.reEncrypt(r -> r.ciphertextBlob(blob).destinationKeyId(rsa)
                        .destinationEncryptionAlgorithm(EncryptionAlgorithmSpec.RSAES_OAEP_SHA_256));
                denied(() -> symmetricCaller.reEncrypt(r -> r.ciphertextBlob(blob).destinationKeyId(other)
                        .sourceEncryptionAlgorithm(EncryptionAlgorithmSpec.RSAES_OAEP_SHA_1)));
            } finally {
                try {
                    if (aliased) {
                        admin.deleteAlias(r -> r.aliasName(alias));
                    }
                } finally {
                    scheduleDeletion(admin, created);
                }
            }
        }
    }

    /**
     * A ReEncrypt's {@code kms:ReEncryptFrom} holds the encryption context it decrypts with, its
     * SourceEncryptionContext, and its {@code kms:ReEncryptTo} the one it encrypts with, its
     * DestinationEncryptionContext, as {@code kms:EncryptionContext:<key>} and {@code kms:EncryptionContextKeys}, which
     * the KMS developer guide gives ReEncrypt; neither part holds the other's.
     */
    @Test
    void aKmsReEncryptsPartsEachReadTheirOwnEncryptionContext() {
        UserCredentials teams = deniedWhen("kms:ReEncryptFrom",
                "{\"StringEquals\":{\"kms:EncryptionContext:Team\":\"a\"}}");
        UserCredentials stages = deniedWhen("kms:ReEncryptTo",
                "{\"ForAnyValue:StringEquals\":{\"kms:EncryptionContextKeys\":\"Stage\"}}");
        Map<String, String> team = Map.of("Team", "a");
        Map<String, String> stage = Map.of("Stage", "b");
        List<String> created = new ArrayList<>();
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient teamCaller = kms(teams);
             KmsClient stageCaller = kms(stages)) {
            try {
                String source = admin.createKey(r -> r.description("re-encrypt context source")).keyMetadata()
                        .keyId();
                created.add(source);
                String destination = admin.createKey(r -> r.description("re-encrypt context destination"))
                        .keyMetadata().keyId();
                created.add(destination);
                SdkBytes teamBlob = admin.encrypt(r -> r.keyId(source).plaintext(SdkBytes.fromUtf8String("x"))
                        .encryptionContext(team)).ciphertextBlob();
                SdkBytes stageBlob = admin.encrypt(r -> r.keyId(source).plaintext(SdkBytes.fromUtf8String("x"))
                        .encryptionContext(stage)).ciphertextBlob();
                denied(() -> teamCaller.reEncrypt(r -> r.ciphertextBlob(teamBlob).sourceEncryptionContext(team)
                        .destinationKeyId(destination)));
                teamCaller.reEncrypt(r -> r.ciphertextBlob(stageBlob).sourceEncryptionContext(stage)
                        .destinationKeyId(destination).destinationEncryptionContext(team));
                denied(() -> stageCaller.reEncrypt(r -> r.ciphertextBlob(teamBlob).sourceEncryptionContext(team)
                        .destinationKeyId(destination).destinationEncryptionContext(stage)));
                stageCaller.reEncrypt(r -> r.ciphertextBlob(stageBlob).sourceEncryptionContext(stage)
                        .destinationKeyId(destination));
            } finally {
                scheduleDeletion(admin, created);
            }
        }
    }

    /** Schedules the deletion of each of {@code keys}, every one tried even when one before it fails. */
    private static void scheduleDeletion(KmsClient admin, List<String> keys) {
        RuntimeException failed = null;
        for (String key : keys) {
            try {
                admin.scheduleKeyDeletion(r -> r.keyId(key).pendingWindowInDays(7));
            } catch (RuntimeException e) {
                if (failed == null) {
                    failed = e;
                } else {
                    failed.addSuppressed(e);
                }
            }
        }
        if (failed != null) {
            throw failed;
        }
    }

    private KmsClient kms(UserCredentials user) {
        return AwsTestClients.create(KmsClient.builder(), user.accessKeyId(), user.secretAccessKey(), Region.US_EAST_1,
                endpoint);
    }

    /** A CodeBuild CreateProject request, with {@code extra} members, signed as {@code user}. */
    private ValidatableResponse createProject(UserCredentials user, String extra) {
        return json("codebuild", "CodeBuild_20161006.CreateProject", user.accessKeyId(), ("{\"name\":\"named-keys-%s\","
                + "\"source\":{\"type\":\"NO_SOURCE\",\"buildspec\":\"version: 0.2\"},"
                + "\"artifacts\":{\"type\":\"NO_ARTIFACTS\"},\"environment\":{\"type\":\"LINUX_CONTAINER\","
                + "\"image\":\"aws/codebuild/standard:7.0\",\"computeType\":\"BUILD_GENERAL1_SMALL\"},"
                + "\"serviceRole\":\"arn:aws:iam::%s:role/named-keys\"%s}").formatted(suffix(), ACCOUNT, extra));
    }

    /** A CreateProject request the deny does not refuse, its project deleted. */
    private void servedProject(UserCredentials user, String extra) {
        String name = createProject(user, extra).statusCode(200).extract().jsonPath().getString("project.name");
        json("codebuild", "CodeBuild_20161006.DeleteProject", ACCOUNT, "{\"name\":\"" + name + "\"}")
                .statusCode(200);
    }

    /** A new user allowed everything, but denied {@code action} under {@code condition}. */
    private UserCredentials deniedWhen(String action, String condition) {
        return deniedOn(action, "*", condition);
    }

    /**
     * A new user allowed everything, but denied {@code action} on {@code resource}, under {@code condition} where one
     * is given.
     */
    private UserCredentials deniedOn(String action, String resource, String condition) {
        String name = "named-keys-" + suffix();
        String authorization = auth(ACCOUNT, "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "named-keys", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"},
                {"Effect":"Deny","Action":"%s","Resource":"%s"%s}]}""".formatted(action, resource,
                condition == null ? "" : ",\"Condition\":" + condition));
        return user;
    }

    /**
     * A Payment Cryptography export is checked with {@code payment-cryptography:WrappingKeyIdentifier}, "the
     * WrappingKeyIdentifier specified in the request", in whichever member of its key material holds one, and with
     * {@code payment-cryptography:ExportKeyMaterial}, "the type of key material being exported [Tr34KeyBlock,
     * Tr31KeyBlock, ...]", the name of the member it gives: a deny on either refuses the export it names, and lets an
     * export naming another past IAM to the service.
     */
    @Test
    void aPaymentCryptographyExportIsCheckedOnItsWrappingKeyAndTheTypeOfItsKeyMaterial() {
        String export = "{\"ExportKeyIdentifier\":\"alias/named-keys-" + suffix() + "\",\"KeyMaterial\":%s}";
        String tr31 = "{\"Tr31KeyBlock\":{\"WrappingKeyIdentifier\":\"%s\"}}";
        String tr34 = "{\"Tr34KeyBlock\":{\"CertificateAuthorityPublicKeyIdentifier\":\"alias/named-keys-ca\","
                + "\"WrappingKeyCertificate\":\"Y2VydA==\",\"ExportToken\":\"export-token\","
                + "\"KeyBlockFormat\":\"X9_TR34_2012\"}}";
        UserCredentials wrapping = deniedWhen("payment-cryptography:ExportKey",
                "{\"StringEquals\":{\"payment-cryptography:WrappingKeyIdentifier\":\"alias/named-keys-kek\"}}");

        paymentCryptographyExport(wrapping.accessKeyId(),
                export.formatted(tr31.formatted("alias/named-keys-kek")))
                .body(containsString("AccessDenied"));
        paymentCryptographyExport(wrapping.accessKeyId(),
                export.formatted(tr31.formatted("alias/named-keys-other")))
                .body(not(containsString("AccessDenied")));

        UserCredentials material = deniedWhen("payment-cryptography:ExportKey",
                "{\"StringEquals\":{\"payment-cryptography:ExportKeyMaterial\":\"Tr34KeyBlock\"}}");
        paymentCryptographyExport(material.accessKeyId(), export.formatted(tr34))
                .body(containsString("AccessDenied"));
        paymentCryptographyExport(material.accessKeyId(),
                export.formatted(tr31.formatted("alias/named-keys-kek")))
                .body(not(containsString("AccessDenied")));
    }

    /**
     * A Payment Cryptography export is checked with {@code payment-cryptography:ExportDukptInitialKey}, "whether the
     * request is to export a DUKPT initial key", true where it carries the ExportDukptInitialKey of its
     * ExportAttributes, as the user guide's sample of exporting one does: a deny on it refuses that export, and lets an
     * export of the key itself past IAM to the service.
     */
    @Test
    void aPaymentCryptographyExportOfADukptInitialKeyIsCheckedAsOne() {
        String export = "{\"ExportKeyIdentifier\":\"alias/named-keys-" + suffix() + "\",\"KeyMaterial\":"
                + "{\"Tr31KeyBlock\":{\"WrappingKeyIdentifier\":\"alias/named-keys-kek\"}}%s}";
        UserCredentials initial = deniedWhen("payment-cryptography:ExportKey",
                "{\"Bool\":{\"payment-cryptography:ExportDukptInitialKey\":\"true\"}}");

        paymentCryptographyExport(initial.accessKeyId(), export.formatted(",\"ExportAttributes\":"
                + "{\"ExportDukptInitialKey\":{\"KeySerialNumber\":\"12345678901234560001\"}}"))
                .body(containsString("AccessDenied"));
        paymentCryptographyExport(initial.accessKeyId(), export.formatted(""))
                .body(not(containsString("AccessDenied")));
    }

    /** A Payment Cryptography export, to its control plane, an awsJson 1.0 API, signed as {@code accessKeyId}. */
    private ValidatableResponse paymentCryptographyExport(String accessKeyId, String body) {
        return json("payment-cryptography", "PaymentCryptographyControlPlane.ExportKey", accessKeyId, body,
                "application/x-amz-json-1.0");
    }

    /** A JSON request to {@code target}, as {@code <prefix>.<Operation>}, signed as {@code accessKeyId}. */
    private ValidatableResponse json(String service, String target, String accessKeyId, String body) {
        return json(service, target, accessKeyId, body, "application/x-amz-json-1.1");
    }

    /** As {@link #json(String, String, String, String)}, in the awsJson version {@code contentType} names. */
    private ValidatableResponse json(String service, String target, String accessKeyId, String body,
                                     String contentType) {
        return given().port(endpoint.getPort()).contentType(contentType).header("X-Amz-Target", target)
                .header("Authorization", auth(accessKeyId, service)).body(body.getBytes(StandardCharsets.UTF_8))
                .post("/").then();
    }

    private S3Client s3(String accessKeyId, String secretAccessKey, Region region) {
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true), accessKeyId, secretAccessKey, region,
                endpoint);
    }

    /** Refused by the deny, with the status each protocol gives it: 400 over JSON, 403 otherwise. */
    private static void denied(Executable call) {
        AwsServiceException error = assertThrows(AwsServiceException.class, call);
        assertTrue(error.awsErrorDetails().errorCode().startsWith("AccessDenied"), error.getMessage());
        assertTrue(error.getMessage().contains("with an explicit deny"), error.getMessage());
    }

    /** Not refused by the deny: the request reaches the service, which may refuse it for reasons of its own. */
    private static void reached(Executable call) {
        try {
            call.execute();
        } catch (AwsServiceException e) {
            assertFalse(e.awsErrorDetails().errorCode().startsWith("AccessDenied"), e.getMessage());
        } catch (Throwable e) {
            throw new AssertionError(e);
        }
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
