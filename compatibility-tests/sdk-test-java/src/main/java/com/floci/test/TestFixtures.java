package com.floci.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.core.client.config.SdkAdvancedClientOption;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.retry.backoff.FixedDelayBackoffStrategy;
import software.amazon.awssdk.core.waiters.WaiterOverrideConfiguration;
import software.amazon.awssdk.endpoints.Endpoint;
import software.amazon.awssdk.http.Protocol;
import software.amazon.awssdk.http.nio.netty.NettyNioAsyncHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.regions.RegionMetadata;
import software.amazon.awssdk.services.accessanalyzer.AccessAnalyzerClient;
import software.amazon.awssdk.services.account.AccountClient;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.amp.AmpClient;
import software.amazon.awssdk.services.amplify.AmplifyClient;
import software.amazon.awssdk.services.amplifybackend.AmplifyBackendClient;
import software.amazon.awssdk.services.amplifygen3.AmplifyGen3Client;
import software.amazon.awssdk.services.amplifyuibuilder.AmplifyUiBuilderClient;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfigdata.AppConfigDataClient;
import software.amazon.awssdk.services.appintegrations.AppIntegrationsClient;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.appsync.AppSyncClient;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.GetQueryExecutionRequest;
import software.amazon.awssdk.services.athena.model.QueryExecutionState;
import software.amazon.awssdk.services.athena.model.QueryExecutionStatus;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.backup.BackupClient;
import software.amazon.awssdk.services.bcmpricingcalculator.BcmPricingCalculatorClient;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrockagentcore.BedrockAgentCoreClient;
import software.amazon.awssdk.services.bedrockagentcorecontrol.BedrockAgentCoreControlClient;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.budgets.BudgetsClient;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudhsmv2.CloudHsmV2Client;
import software.amazon.awssdk.services.cloudtrail.CloudTrailClient;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.codeartifact.CodeartifactClient;
import software.amazon.awssdk.services.codebuild.CodeBuildClient;
import software.amazon.awssdk.services.codedeploy.CodeDeployClient;
import software.amazon.awssdk.services.codepipeline.CodePipelineClient;
import software.amazon.awssdk.services.cognitoidentityprovider.CognitoIdentityProviderClient;
import software.amazon.awssdk.services.controlcatalog.ControlCatalogClient;
import software.amazon.awssdk.services.databasemigration.DatabaseMigrationClient;
import software.amazon.awssdk.services.datasync.DataSyncClient;
import software.amazon.awssdk.services.detective.DetectiveClient;
import software.amazon.awssdk.services.dlm.DlmClient;
import software.amazon.awssdk.services.docdb.DocDbClient;
import software.amazon.awssdk.services.dsql.DsqlClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.streams.DynamoDbStreamsClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.ec2.model.Vpc;
import software.amazon.awssdk.services.ec2instanceconnect.Ec2InstanceConnectClient;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.efs.EfsClient;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.elasticache.ElastiCacheClient;
import software.amazon.awssdk.services.elasticbeanstalk.ElasticBeanstalkClient;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.emr.EmrClient;
import software.amazon.awssdk.services.emrcontainers.EmrContainersClient;
import software.amazon.awssdk.services.emrserverless.EmrServerlessClient;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.firehose.FirehoseClient;
import software.amazon.awssdk.services.fis.FisClient;
import software.amazon.awssdk.services.globalaccelerator.GlobalAcceleratorClient;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.guardduty.GuardDutyClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.identitystore.IdentitystoreClient;
import software.amazon.awssdk.services.inspector2.Inspector2Client;
import software.amazon.awssdk.services.iot.IotClient;
import software.amazon.awssdk.services.iotdataplane.IotDataPlaneClient;
import software.amazon.awssdk.services.iotjobsdataplane.IotJobsDataPlaneClient;
import software.amazon.awssdk.services.kafka.KafkaClient;
import software.amazon.awssdk.services.kinesis.KinesisAsyncClient;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesisanalyticsv2.KinesisAnalyticsV2Client;
import software.amazon.awssdk.services.kinesisvideo.KinesisVideoClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.lambda.LambdaAsyncClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.CreateFunctionRequest;
import software.amazon.awssdk.services.lambda.model.DeleteFunctionRequest;
import software.amazon.awssdk.services.lambda.model.FunctionCode;
import software.amazon.awssdk.services.lambda.model.InvocationType;
import software.amazon.awssdk.services.lambda.model.InvokeRequest;
import software.amazon.awssdk.services.lambda.model.InvokeResponse;
import software.amazon.awssdk.services.lambda.model.Runtime;
import software.amazon.awssdk.services.lambdaweb.LambdaWebClient;
import software.amazon.awssdk.services.lightsail.LightsailClient;
import software.amazon.awssdk.services.macie2.Macie2Client;
import software.amazon.awssdk.services.marketplaceagreement.MarketplaceAgreementClient;
import software.amazon.awssdk.services.marketplacecatalog.MarketplaceCatalogClient;
import software.amazon.awssdk.services.marketplacedeployment.MarketplaceDeploymentClient;
import software.amazon.awssdk.services.marketplacediscovery.MarketplaceDiscoveryClient;
import software.amazon.awssdk.services.marketplaceentitlement.MarketplaceEntitlementClient;
import software.amazon.awssdk.services.marketplacemetering.MarketplaceMeteringClient;
import software.amazon.awssdk.services.marketplacereporting.MarketplaceReportingClient;
import software.amazon.awssdk.services.mq.MqClient;
import software.amazon.awssdk.services.neptune.NeptuneClient;
import software.amazon.awssdk.services.networkfirewall.NetworkFirewallClient;
import software.amazon.awssdk.services.oam.OamClient;
import software.amazon.awssdk.services.observabilityadmin.ObservabilityAdminClient;
import software.amazon.awssdk.services.opensearch.OpenSearchClient;
import software.amazon.awssdk.services.organizations.OrganizationsClient;
import software.amazon.awssdk.services.paymentcryptography.PaymentCryptographyClient;
import software.amazon.awssdk.services.paymentcryptographydata.PaymentCryptographyDataClient;
import software.amazon.awssdk.services.pi.PiClient;
import software.amazon.awssdk.services.pipes.PipesClient;
import software.amazon.awssdk.services.quicksight.QuickSightClient;
import software.amazon.awssdk.services.ram.RamClient;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DescribeDbInstancesRequest;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshiftdata.RedshiftDataClient;
import software.amazon.awssdk.services.redshiftserverless.RedshiftServerlessClient;
import software.amazon.awssdk.services.resourceexplorer2.ResourceExplorer2Client;
import software.amazon.awssdk.services.resourceexplorer2.ResourceExplorer2ClientBuilder;
import software.amazon.awssdk.services.resourcegroups.ResourceGroupsClient;
import software.amazon.awssdk.services.resourcegroupstaggingapi.ResourceGroupsTaggingApiClient;
import software.amazon.awssdk.services.rolesanywhere.RolesAnywhereClient;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.Change;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.services.route53.model.ChangeBatch;
import software.amazon.awssdk.services.route53.model.ChangeResourceRecordSetsRequest;
import software.amazon.awssdk.services.route53.model.CreateHostedZoneRequest;
import software.amazon.awssdk.services.route53.model.CreateHostedZoneResponse;
import software.amazon.awssdk.services.route53.model.RRType;
import software.amazon.awssdk.services.route53.model.ResourceRecord;
import software.amazon.awssdk.services.route53.model.ResourceRecordSet;
import software.amazon.awssdk.services.route53resolver.Route53ResolverClient;
import software.amazon.awssdk.services.rum.RumClient;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteMarkerEntry;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.ObjectVersion;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3control.S3ControlClient;
import software.amazon.awssdk.services.s3control.endpoints.S3ControlEndpointProvider;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3vectors.S3VectorsClient;
import software.amazon.awssdk.services.sagemaker.SageMakerClient;
import software.amazon.awssdk.services.sagemakerruntime.SageMakerRuntimeClient;
import software.amazon.awssdk.services.scheduler.SchedulerClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.securityhub.SecurityHubClient;
import software.amazon.awssdk.services.servicediscovery.ServiceDiscoveryClient;
import software.amazon.awssdk.services.servicequotas.ServiceQuotasClient;
import software.amazon.awssdk.services.ses.SesClient;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.CreateEmailIdentityRequest;
import software.amazon.awssdk.services.sesv2.model.CreateEmailIdentityResponse;
import software.amazon.awssdk.services.sesv2.model.GetEmailIdentityRequest;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.DescribeExecutionResponse;
import software.amazon.awssdk.services.sfn.model.ExecutionStatus;
import software.amazon.awssdk.services.signer.SignerClient;
import software.amazon.awssdk.services.signin.SigninClient;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.sso.SsoClient;
import software.amazon.awssdk.services.ssoadmin.SsoAdminClient;
import software.amazon.awssdk.services.ssooidc.SsoOidcClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.swf.SwfClient;
import software.amazon.awssdk.services.timestreaminfluxdb.TimestreamInfluxDbClient;
import software.amazon.awssdk.services.transfer.TransferClient;
import software.amazon.awssdk.services.verifiedpermissions.VerifiedPermissionsClient;
import software.amazon.awssdk.services.wafv2.Wafv2Client;
import software.amazon.awssdk.services.xray.XRayClient;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Shared test utilities and AWS client factories.
 */
public final class TestFixtures {

    private static final URI ENDPOINT;

    static {
        String endpointStr = System.getenv("FLOCI_ENDPOINT");
        if (endpointStr == null || endpointStr.trim().isEmpty()) {
            endpointStr = "http://localhost:4566";
        }
        ENDPOINT = URI.create(endpointStr);
    }

    /**
     * The region every fixture client signs for: {@code AWS_REGION} when set (the variable the
     * SDK itself reads), else {@code us-east-1}. The China compat run sets {@code cn-north-1}, so
     * the same suite exercises a non-commercial partition end to end.
     */
    private static final Region REGION = resolveRegion();

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final StaticCredentialsProvider CREDENTIALS =
            StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test"));

    private TestFixtures() {}

    private static Region resolveRegion() {
        String region = System.getenv("AWS_REGION");
        return region == null || region.isBlank() ? Region.US_EAST_1 : Region.of(region.trim());
    }

    /**
     * Returns true when running against real AWS (no endpoint override).
     */
    public static boolean isRealAws() {
        return "aws".equalsIgnoreCase(System.getenv("FLOCI_TARGET"));
    }

    /**
     * Polls a compatibility condition while preserving each test's timeout and AWS/local cadence.
     * Terminal-state and service-exception handling stays in the condition supplied by the test.
     */
    public static void await(BooleanSupplier condition, String resourceName, String expected,
                             long timeoutNanos, long pollMillis) throws InterruptedException {
        await(condition, resourceName, expected, timeoutNanos, pollMillis, () -> "");
    }

    /**
     * A waiter override that bounds the wait by {@code timeout} and, against Floci, checks once a
     * second. A waiter otherwise sleeps out the published AWS cadence between checks, from 6
     * seconds for ECS {@code TasksStopped} and 15 for {@code ServicesStable} to 30 for the
     * CloudFormation and EKS waiters, where Floci has usually settled within one. The attempt limit
     * grows to match, since the published one is sized for the published delay. Against real AWS
     * the waiter keeps its own cadence.
     */
    public static WaiterOverrideConfiguration waiterOverride(Duration timeout) {
        WaiterOverrideConfiguration.Builder override = WaiterOverrideConfiguration.builder().waitTimeout(timeout);
        if (!isRealAws()) {
            override.backoffStrategy(FixedDelayBackoffStrategy.create(Duration.ofSeconds(1)))
                    .maxAttempts((int) timeout.toSeconds() + 1);
        }
        return override.build();
    }

    /** Polls a condition and appends lazily produced diagnostics when the wait expires. */
    public static void await(BooleanSupplier condition, String resourceName, String expected,
                             long timeoutNanos, long pollMillis, Supplier<String> timeoutDetails)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeoutNanos;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(pollMillis);
        }
        throw new AssertionError(resourceName + " timed out waiting for " + expected + timeoutDetails.get());
    }

    /** Opens a JDBC connection, retrying for up to 60 seconds while the database endpoint starts. */
    public static Connection awaitJdbcConnection(String url, Properties properties)
            throws SQLException, InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        SQLException last = null;
        while (System.nanoTime() < deadline) {
            try {
                return DriverManager.getConnection(url, properties);
            } catch (SQLException e) {
                last = e;
                Thread.sleep(1000);
            }
        }
        throw last != null ? last : new SQLException("Timed out waiting for " + url);
    }

    /** The region every fixture client signs for, for tests that build or compare region-scoped values. */
    public static Region region() {
        return REGION;
    }

    /**
     * The first availability zone of {@link #region()} ({@code us-east-1a}, {@code cn-north-1a}, ...),
     * for tests that must place a resource in a zone. A zone literal only exists in one region, so a
     * hardcoded one fails as soon as the suite runs anywhere else.
     */
    public static String availabilityZone() {
        return REGION.id() + "a";
    }

    /**
     * A default subnet in each of the first two availability zones of {@link #region()}'s default VPC,
     * for tests that create a load balancer: CreateLoadBalancer needs subnets for every type, and an
     * Application Load Balancer needs them in two zones.
     */
    public static List<String> defaultVpcSubnets() {
        try (Ec2Client ec2 = ec2Client()) {
            List<Vpc> defaults = ec2.describeVpcs(r -> r.filters(f -> f.name("is-default").values("true"))).vpcs();
            if (defaults.isEmpty()) {
                throw new IllegalStateException("no default VPC in " + REGION.id() + " to put a load balancer in");
            }
            String vpcId = defaults.get(0).vpcId();
            Map<String, String> byZone = new TreeMap<>();
            for (Subnet subnet : ec2.describeSubnets(r -> r.filters(f -> f.name("vpc-id").values(vpcId)))
                    .subnets()) {
                if (Boolean.TRUE.equals(subnet.defaultForAz())) {
                    byZone.putIfAbsent(subnet.availabilityZone(), subnet.subnetId());
                }
            }
            if (byZone.size() < 2) {
                throw new IllegalStateException("default VPC " + vpcId + " has default subnets in "
                        + byZone.keySet() + ", and an Application Load Balancer needs two availability zones");
            }
            return byZone.values().stream().limit(2).toList();
        }
    }

    /**
     * The partition of {@link #region()} ({@code aws}, {@code aws-cn}, {@code aws-us-gov}, ...), from
     * the SDK's own region metadata, so a test pins the partition its clients actually sign in. A region
     * the SDK does not know is taken as commercial.
     */
    public static String partition() {
        RegionMetadata metadata = REGION.metadata();
        return metadata == null ? "aws" : metadata.partition().id();
    }

    /**
     * The DNS suffix of {@link #region()}'s partition ({@code amazonaws.com}, {@code amazonaws.com.cn}, ...), from
     * the SDK's own region metadata. A region the SDK does not know is taken as commercial.
     */
    public static String dnsSuffix() {
        RegionMetadata metadata = REGION.metadata();
        return metadata == null ? "amazonaws.com" : metadata.partition().dnsSuffix();
    }

    /**
     * The implicit global region of {@link #partition()}, where a partition-global resource such as a
     * certificate CloudFront requests lives ({@code us-east-1}, {@code cn-northwest-1}, ...). The SDK's
     * region metadata does not carry it, so the values come from the published partitions data.
     */
    public static Region globalRegion() {
        return Region.of(switch (partition()) {
            case "aws" -> "us-east-1";
            case "aws-cn" -> "cn-northwest-1";
            case "aws-us-gov" -> "us-gov-west-1";
            case "aws-eusc" -> "eusc-de-east-1";
            case "aws-iso" -> "us-iso-east-1";
            case "aws-iso-b" -> "us-isob-east-1";
            case "aws-iso-e" -> "eu-isoe-west-1";
            case "aws-iso-f" -> "us-isof-south-1";
            default -> throw new IllegalStateException("no global region known for partition " + partition());
        });
    }

    /**
     * A second region in {@link #partition()}, for tests that need a peer of {@link #region()}: a global
     * table replica, a resource named in another region. AWS refuses a region of another partition there,
     * so a commercial literal fails as soon as the suite runs elsewhere. In the commercial partition it is
     * {@code eu-west-1} ({@code us-west-2} from {@code eu-west-1}); elsewhere the first other region of the
     * partition, and empty in a partition of one region (EUSC), where the test has nothing to run against.
     */
    public static Optional<Region> otherRegionInPartition() {
        if ("aws".equals(partition())) {
            return Optional.of(Region.EU_WEST_1.equals(REGION) ? Region.US_WEST_2 : Region.EU_WEST_1);
        }
        return Region.regions().stream()
                .filter(region -> !region.isGlobalRegion() && !region.equals(REGION))
                .filter(region -> {
                    RegionMetadata metadata = region.metadata();
                    return metadata != null && partition().equals(metadata.partition().id());
                })
                .min(Comparator.comparing(Region::id));
    }

    /** A regional ARN in the fixture partition and region. */
    public static String arn(String service, String accountId, String resource) {
        return arn(service, REGION.id(), accountId, resource);
    }

    /** A regional ARN in the fixture partition and the given region of that partition. */
    public static String arn(String service, String region, String accountId, String resource) {
        return "arn:" + partition() + ":" + service + ":" + region + ":" + accountId + ":" + resource;
    }

    /** A regionless ARN (IAM, SSO, Organizations, ...) in the fixture partition. */
    public static String globalArn(String service, String accountId, String resource) {
        return "arn:" + partition() + ":" + service + "::" + accountId + ":" + resource;
    }

    /**
     * Generate a unique name for test resources.
     */
    public static String uniqueName() {
        return "junit-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * Generate a unique name with a prefix.
     */
    public static String uniqueName(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * Get the Floci endpoint URI.
     */
    public static URI endpoint() {
        return ENDPOINT;
    }

    /**
     * HTTP client for emulator-only browser flows. Floci uses a local test CA when TLS is enabled,
     * so these direct browser requests trust the emulator certificate instead of the JVM truststore.
     */
    public static HttpClient emulatorHttpClient() {
        try {
            X509TrustManager trustAll = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {}

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {}

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, new TrustManager[] {trustAll}, new SecureRandom());
            return HttpClient.newBuilder().sslContext(sslContext).build();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to configure emulator HTTP client", e);
        }
    }

    /**
     * The texts Floci sent to a phone number, oldest first, from its SMS inspection endpoint. The endpoint
     * keeps an SMS for the account that sent it and answers this unsigned request for the default account,
     * the one the fixture clients act as. Its order is the store's, hence the sort by timestamp.
     */
    public static List<String> textedMessages(String phoneNumber) throws IOException, InterruptedException {
        URI uri = ENDPOINT.resolve("/_aws/sns?phone=" + URLEncoder.encode(phoneNumber, StandardCharsets.UTF_8));
        HttpResponse<String> response = emulatorHttpClient().send(
                HttpRequest.newBuilder(uri).GET().timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("GET " + uri + " answered " + response.statusCode());
        }
        List<JsonNode> messages = new ArrayList<>();
        JSON.readTree(response.body()).path("messages").forEach(messages::add);
        messages.sort(Comparator.comparing(message -> Instant.parse(message.path("Timestamp").asText())));
        return messages.stream().map(message -> message.path("Message").asText()).toList();
    }

    /**
     * Get the proxy host for direct TCP connections (JDBC, Redis).
     */
    public static String proxyHost() {
        return ENDPOINT.getHost();
    }

    /**
     * A TLS context that trusts only the CA Floci serves at {@code /_floci/ca.pem}, for a client
     * that verifies an endpoint Floci signs, such as a DSQL cluster or an encrypted cache.
     */
    public static SSLContext flociCaTrust() throws IOException, InterruptedException, GeneralSecurityException {
        HttpResponse<String> ca = emulatorHttpClient().send(
                HttpRequest.newBuilder(ENDPOINT.resolve("/_floci/ca.pem")).build(),
                HttpResponse.BodyHandlers.ofString());
        KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null, null);
        int index = 0;
        for (Certificate certificate : CertificateFactory.getInstance("X.509").generateCertificates(
                new ByteArrayInputStream(ca.body().getBytes(StandardCharsets.US_ASCII)))) {
            trusted.setCertificateEntry("floci-" + index++, certificate);
        }
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        return context;
    }

    // ============================================
    // Lambda dispatch availability probe
    // ============================================

    private static volatile Boolean lambdaDispatchAvailable;

    /**
     * Checks whether Lambda REQUEST_RESPONSE invocation works in the current
     * environment. Creates a minimal no-op function, invokes it, and tears it
     * down. The result is memoized so it runs at most once per JVM.
     *
     * Thread-safe: uses double-checked locking so parallel test classes don't
     * race the probe.
     *
     * Returns false on transport-level failures (timeout, connection refused,
     * SDK client timeout) so tests skip cleanly when Docker-in-Docker is
     * unavailable in CI. Unexpected service errors propagate as test failures.
     */
    public static boolean isLambdaDispatchAvailable() {
        if (lambdaDispatchAvailable != null) {
            return lambdaDispatchAvailable;
        }
        synchronized (TestFixtures.class) {
            if (lambdaDispatchAvailable != null) {
                return lambdaDispatchAvailable;
            }
            String probeFn = uniqueName("probe-lambda-dispatch");
            LambdaClient probe = lambdaClient();
            try {
                probe.createFunction(CreateFunctionRequest.builder()
                        .functionName(probeFn)
                        .runtime(Runtime.NODEJS20_X)
                        .role("arn:aws:iam::000000000000:role/lambda-role")
                        .handler("index.handler")
                        .code(FunctionCode.builder()
                                .zipFile(SdkBytes.fromByteArray(probeZip()))
                                .build())
                        .build());
                InvokeResponse response = probe.invoke(InvokeRequest.builder()
                        .functionName(probeFn)
                        .invocationType(InvocationType.REQUEST_RESPONSE)
                        .payload(SdkBytes.fromUtf8String("{}"))
                        .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(30)))
                        .build());
                lambdaDispatchAvailable = response.statusCode() == 200;
            } catch (SdkClientException e) {
                // SDK-level timeout or connection failure (wraps ConnectException,
                // ApiCallTimeoutException, etc.)
                lambdaDispatchAvailable = false;
            } finally {
                try {
                    probe.deleteFunction(DeleteFunctionRequest.builder()
                            .functionName(probeFn).build());
                } catch (Exception ignored) {
                }
                probe.close();
            }
            return lambdaDispatchAvailable;
        }
    }

    /** A Node.js deployment package whose handler answers 200, for a function the test only has to create. */
    static byte[] probeZip() {
        String code = "exports.handler = async () => ({ statusCode: 200 });";
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(baos)) {
                zos.putNextEntry(new ZipEntry("index.js"));
                zos.write(code.getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            return baos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("Failed to build probe ZIP", e);
        }
    }

    // ============================================
    // AWS Client Factories
    // ============================================

        public static CloudHsmV2Client cloudHsmV2Client() {
        return CloudHsmV2Client.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static OrganizationsClient organizationsClient() {
        return organizationsClient("test");
    }

    public static OrganizationsClient organizationsClient(String accountId) {
        return OrganizationsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static AccountClient accountClient() {
        return accountClient("test");
    }

    public static AccountClient accountClient(String accountId) {
        return AccountClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static RedshiftServerlessClient redshiftServerlessClient() {
        return RedshiftServerlessClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static AccessAnalyzerClient accessAnalyzerClient() {
        return AccessAnalyzerClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SsoAdminClient ssoAdminClient() {
        return SsoAdminClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SsoAdminClient ssoAdminClient(String accountId) {
        return SsoAdminClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static SsoOidcClient ssoOidcClient() {
        return SsoOidcClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SsoClient ssoPortalClient() {
        return SsoClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static IdentitystoreClient identityStoreClient() {
        return IdentitystoreClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static BudgetsClient budgetsClient() {
        return BudgetsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static BudgetsClient budgetsClient(String accountId) {
        return BudgetsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static Macie2Client macie2Client() {
        return macie2Client("test");
    }

    public static Macie2Client macie2Client(String accountId) {
        return Macie2Client.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static ControlCatalogClient controlCatalogClient() {
        return ControlCatalogClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static QuickSightClient quickSightClient() {
        return QuickSightClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static NetworkFirewallClient networkFirewallClient() {
        return NetworkFirewallClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static ServiceQuotasClient serviceQuotasClient() {
        return ServiceQuotasClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static MarketplaceCatalogClient marketplaceCatalogClient() {
        return marketplaceCatalogClient(CREDENTIALS);
    }

    public static MarketplaceCatalogClient marketplaceCatalogClient(String accountId) {
        return marketplaceCatalogClient(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")));
    }

    private static MarketplaceCatalogClient marketplaceCatalogClient(StaticCredentialsProvider credentials) {
        return MarketplaceCatalogClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(credentials)
                .build();
    }

    public static MarketplaceAgreementClient marketplaceAgreementClient() {
        return MarketplaceAgreementClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static MarketplaceEntitlementClient marketplaceEntitlementClient() {
        return MarketplaceEntitlementClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static VerifiedPermissionsClient verifiedPermissionsClient() {
        return VerifiedPermissionsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static MarketplaceDeploymentClient marketplaceDeploymentClient() {
        return MarketplaceDeploymentClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static MarketplaceReportingClient marketplaceReportingClient() {
        return MarketplaceReportingClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static MarketplaceMeteringClient marketplaceMeteringClient() {
        return MarketplaceMeteringClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static MarketplaceDiscoveryClient marketplaceDiscoveryClient() {
        return MarketplaceDiscoveryClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static DetectiveClient detectiveClient(String accountId) {
        return DetectiveClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static Inspector2Client inspector2Client(String accountId) {
        return Inspector2Client.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static SecurityHubClient securityHubClient(String accountId) {
        return SecurityHubClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static SsmClient ssmClient() {
        return SsmClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SqsClient sqsClient() {
        return SqsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SnsClient snsClient() {
        return SnsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SigninClient signinClient() {
        return SigninClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static S3Client s3Client() {
        return S3Client.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .forcePathStyle(true)
                .build();
    }

    /** Removes objects, versions and delete markers before a test deletes its bucket. */
    public static void deleteBucketContents(S3Client s3, String bucket) {
        String token = null;
        do {
            ListObjectsV2Response response = s3.listObjectsV2(ListObjectsV2Request.builder()
                    .bucket(bucket).continuationToken(token).build());
            for (S3Object object : response.contents()) {
                s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(object.key()).build());
            }
            token = response.isTruncated() ? response.nextContinuationToken() : null;
        } while (token != null);

        // Collect every page before deleting: deleting a page invalidates its resume marker.
        List<ObjectVersion> versions = new ArrayList<>();
        List<DeleteMarkerEntry> markers = new ArrayList<>();
        String keyMarker = null;
        String versionMarker = null;
        do {
            ListObjectVersionsResponse response = s3.listObjectVersions(
                    ListObjectVersionsRequest.builder()
                            .bucket(bucket).keyMarker(keyMarker).versionIdMarker(versionMarker).build());
            versions.addAll(response.versions());
            markers.addAll(response.deleteMarkers());
            keyMarker = response.isTruncated() ? response.nextKeyMarker() : null;
            versionMarker = response.isTruncated() ? response.nextVersionIdMarker() : null;
        } while (keyMarker != null);
        for (ObjectVersion version : versions) {
            s3.deleteObject(DeleteObjectRequest.builder()
                    .bucket(bucket).key(version.key()).versionId(version.versionId()).build());
        }
        for (DeleteMarkerEntry marker : markers) {
            s3.deleteObject(DeleteObjectRequest.builder()
                    .bucket(bucket).key(marker.key()).versionId(marker.versionId()).build());
        }
    }

    /** Async client with the Java-based multipart support enabled (5 MiB threshold and parts), for the transfer manager. */
    public static S3AsyncClient s3MultipartAsyncClient() {
        long fiveMiB = 5L * 1024 * 1024;
        return S3AsyncClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .forcePathStyle(true)
                .multipartEnabled(true)
                .multipartConfiguration(b -> b.thresholdInBytes(fiveMiB).minimumPartSizeInBytes(fiveMiB))
                .build();
    }

    /**
     * S3 client using virtual-hosted style addressing (no forcePathStyle).
     *
     * <p>The endpoint base is resolved in priority order:
     * <ol>
     *   <li>{@code FLOCI_S3_VHOST_ENDPOINT} env var — set this to {@code http://floci:4566}
     *       in Docker test environments and point the test container's DNS at the Floci
     *       container so that {@code <bucket>.floci} resolves via Floci's embedded DNS.</li>
     *   <li>{@code s3.localhost.floci.io} — Floci's own public wildcard DNS, resolves to 127.0.0.1.</li>
     *   <li>{@code s3.localhost.localstack.cloud} — LocalStack's public wildcard DNS, fallback.</li>
     * </ol>
     */
    public static S3Client s3VirtualHostClient() {
        URI virtualHostEndpoint;
        String vhostEndpoint = System.getenv("FLOCI_S3_VHOST_ENDPOINT");
        if (vhostEndpoint != null && !vhostEndpoint.trim().isEmpty()) {
            virtualHostEndpoint = URI.create(vhostEndpoint);
        } else {
            int port = ENDPOINT.getPort() > 0 ? ENDPOINT.getPort() : 80;
            String host = resolveVirtualHostBase(port);
            virtualHostEndpoint = URI.create("http://" + host + ":" + port);
        }
        return S3Client.builder()
                .endpointOverride(virtualHostEndpoint)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    /**
     * Returns true when the S3 virtual-host endpoint is resolvable.
     * When {@code FLOCI_S3_VHOST_ENDPOINT} is set the environment is
     * assumed to have working DNS (e.g. --dns pointing at Floci).
     */
    public static boolean isS3VirtualHostResolvable() {
        String vhostEndpoint = System.getenv("FLOCI_S3_VHOST_ENDPOINT");
        if (vhostEndpoint != null && !vhostEndpoint.trim().isEmpty()) {
            return true;
        }
        return isDnsResolvable("s3.localhost.floci.io") || isDnsResolvable("s3.localhost.localstack.cloud");
    }

    private static String resolveVirtualHostBase(int port) {
        if (isDnsResolvable("s3.localhost.floci.io")) {
            return "s3.localhost.floci.io";
        }
        return "s3.localhost.localstack.cloud";
    }

    private static boolean isDnsResolvable(String hostname) {
        try {
            InetAddress.getByName(hostname);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * S3 Control client for the S3 Control API (/v20180820/...).
     * Host prefix injection (account-ID prepended to host) is disabled so requests
     * go to the configured endpoint directly rather than 000000000000.localhost:4566.
     */
    public static S3ControlClient s3ControlClient() {
        URI endpoint = ENDPOINT;
        return S3ControlClient.builder()
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .endpointProvider((S3ControlEndpointProvider) params ->
                        CompletableFuture.completedFuture(
                                Endpoint.builder().url(endpoint).build()))
                .build();
    }

    public static DynamoDbClient dynamoDbClient() {
        return DynamoDbClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static DynamoDbStreamsClient dynamoDbStreamsClient() {
        return DynamoDbStreamsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static LambdaClient lambdaClient() {
        return LambdaClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static LambdaAsyncClient lambdaAsyncClient() {
        return LambdaAsyncClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .httpClientBuilder(NettyNioAsyncHttpClient.builder()
                        .protocol(Protocol.HTTP1_1))
                .build();
    }

    public static LambdaWebClient lambdaWebClient() {
        return LambdaWebClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static IamClient iamClient() {
        return iamClient("test");
    }

    public static IamClient iamClient(String accountId) {
        return IamClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static TransferClient transferClient() {
        return TransferClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static StsClient stsClient() {
        return StsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static StsClient stsClient(String accountId) {
        return StsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static KafkaClient kafkaClient() {
        return KafkaClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static MqClient mqClient() {
        return MqClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static KinesisAnalyticsV2Client kinesisAnalyticsV2Client() {
        return KinesisAnalyticsV2Client.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static AthenaClient athenaClient() {
        return AthenaClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    static QueryExecutionStatus awaitAthenaQueryTerminal(
            AthenaClient athena, String queryExecutionId, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            QueryExecutionStatus status = athena.getQueryExecution(
                    GetQueryExecutionRequest.builder()
                            .queryExecutionId(queryExecutionId)
                            .build())
                    .queryExecution()
                    .status();
            QueryExecutionState state = status.state();
            if (state != QueryExecutionState.QUEUED && state != QueryExecutionState.RUNNING) {
                return status;
            }

            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) {
                return status;
            }
            long sleepMillis = Math.min(500, Math.max(1, Duration.ofNanos(remainingNanos).toMillis()));
            Thread.sleep(sleepMillis);
        }
    }

    /**
     * The stack's status once it is no longer {@code *_IN_PROGRESS}, or its last status at the timeout.
     * It checks every 50 ms against Floci, where a stack usually finishes in milliseconds, as the
     * integration tests' {@code CfnStackWaits} does, and every 500 ms against real AWS.
     */
    public static String awaitStackTerminal(CloudFormationClient cfn, String stackName, Duration timeout)
            throws InterruptedException {
        long pollMillis = isRealAws() ? 500 : 50;
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            String status = cfn.describeStacks(request -> request.stackName(stackName))
                    .stacks().get(0).stackStatusAsString();
            if (!status.endsWith("_IN_PROGRESS")) {
                return status;
            }
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) {
                return status;
            }
            Thread.sleep(Math.min(pollMillis, Math.max(1, Duration.ofNanos(remainingNanos).toMillis())));
        }
    }

    /**
     * The execution's description once it is no longer {@code RUNNING}, or its last description at the
     * timeout. It checks every 50 ms against Floci and every 500 ms against real AWS, like
     * {@link #awaitStackTerminal}.
     */
    public static DescribeExecutionResponse awaitExecutionTerminal(SfnClient sfn, String executionArn, Duration timeout)
            throws InterruptedException {
        long pollMillis = isRealAws() ? 500 : 50;
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            DescribeExecutionResponse execution = sfn.describeExecution(request -> request.executionArn(executionArn));
            if (execution.status() != ExecutionStatus.RUNNING) {
                return execution;
            }
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) {
                return execution;
            }
            Thread.sleep(Math.min(pollMillis, Math.max(1, Duration.ofNanos(remainingNanos).toMillis())));
        }
    }

    public static GlueClient glueClient() {
        return GlueClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static ResourceGroupsClient resourceGroupsClient() {
        return ResourceGroupsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static ResourceGroupsTaggingApiClient resourceGroupsTaggingApiClient() {
        return ResourceGroupsTaggingApiClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static FirehoseClient firehoseClient() {
        return FirehoseClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static KmsClient kmsClient() {
        return kmsClient(REGION);
    }

    public static KmsClient kmsClient(Region region) {
        return KmsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(region)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    /**
     * The Payment Cryptography control plane. The real service is an awsJson 1.0 service
     * that signs for {@code payment-cryptography}, and the SDK talks to it through the
     * {@code PaymentCryptographyControlPlane} target prefix.
     */
    public static PaymentCryptographyClient paymentCryptographyClient() {
        return paymentCryptographyClient(REGION);
    }

    public static PaymentCryptographyClient paymentCryptographyClient(Region region) {
        return PaymentCryptographyClient.builder()
                .endpointOverride(ENDPOINT)
                .region(region)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    /**
     * The Payment Cryptography data plane. The real service is a rest-json service of its
     * own, at its own host, so the client talks to it over the paths of that protocol.
     */
    public static PaymentCryptographyDataClient paymentCryptographyDataClient() {
        return PaymentCryptographyDataClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SecretsManagerClient secretsManagerClient() {
        return SecretsManagerClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static AmpClient ampClient() {
        return AmpClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static KinesisClient kinesisClient() {
        return KinesisClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static KinesisVideoClient kinesisVideoClient() {
        return KinesisVideoClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static ObservabilityAdminClient observabilityAdminClient() {
        return ObservabilityAdminClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static KinesisAsyncClient kinesisAsyncClient() {
        return KinesisAsyncClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .httpClientBuilder(NettyNioAsyncHttpClient.builder()
                        .protocol(Protocol.HTTP1_1))
                .build();
    }

    public static CloudWatchClient cloudWatchClient() {
        return CloudWatchClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static CloudWatchLogsClient cloudWatchLogsClient() {
        return CloudWatchLogsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static CognitoIdentityProviderClient cognitoClient() {
        return CognitoIdentityProviderClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static CloudFormationClient cloudFormationClient() {
        return CloudFormationClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static CloudFrontClient cloudFrontClient() {
        return CloudFrontClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static EventBridgeClient eventBridgeClient() {
        return EventBridgeClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static EventBridgeV2Client eventBridgeV2Client() {
        return EventBridgeV2Client.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static ServiceDiscoveryClient serviceDiscoveryClient() {
        return ServiceDiscoveryClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                // DiscoverInstances carries a "data-" host prefix; injecting it would
                // rewrite the custom endpoint host (data-<host>) and break resolution.
                .overrideConfiguration(o -> o.putAdvancedOption(
                        SdkAdvancedClientOption.DISABLE_HOST_PREFIX_INJECTION, Boolean.TRUE))
                .build();
    }

    public static CloudTrailClient cloudTrailClient() {
        return cloudTrailClient(REGION);
    }

    public static CloudTrailClient cloudTrailClient(Region region) {
        return CloudTrailClient.builder()
                .endpointOverride(ENDPOINT)
                .region(region)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static EmrClient emrClient() {
        return EmrClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static EmrContainersClient emrContainersClient() {
        return EmrContainersClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static EmrServerlessClient emrServerlessClient() {
        return EmrServerlessClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static Wafv2Client wafv2Client() {
        return Wafv2Client.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SfnClient sfnClient() {
        return SfnClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SwfClient swfClient() {
        return swfClient(REGION);
    }

    /**
     * SWF names are unique per region, so cross-region tests need two clients pointed at the
     * same emulator with different regions.
     */
    public static SwfClient swfClient(Region region) {
        return SwfClient.builder()
                .endpointOverride(ENDPOINT)
                .region(region)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SesClient sesClient() {
        return SesClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SesV2Client sesV2Client() {
        return SesV2Client.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    /**
     * An SES v2 client acting as {@code accountId}, which the emulator reads from a 12-digit access
     * key: SES allows one contact list per account, so a test that needs its own list uses an
     * account no other test touches.
     */
    public static SesV2Client sesV2Client(String accountId) {
        return SesV2Client.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static Route53Client route53Client() {
        return route53Client("test");
    }

    public static Route53Client route53Client(String accessKeyId) {
        return Route53Client.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(accessKeyId, "test")))
                .build();
    }

    public static void verifySesDomainIdentityViaRoute53(SesV2Client sesV2, String domain) {
        CreateEmailIdentityResponse identity = sesV2.createEmailIdentity(CreateEmailIdentityRequest.builder()
                .emailIdentity(domain)
                .build());
        List<String> tokens = identity.dkimAttributes() != null ? identity.dkimAttributes().tokens() : null;
        if (tokens == null || tokens.isEmpty()) {
            throw new IllegalStateException("CreateEmailIdentity did not return DKIM tokens for " + domain);
        }
        String signingHostedZone = identity.dkimAttributes().signingHostedZone();
        if (signingHostedZone == null || signingHostedZone.isBlank()) {
            throw new IllegalStateException("CreateEmailIdentity did not return SigningHostedZone for " + domain);
        }

        try (Route53Client route53 = route53Client()) {
            CreateHostedZoneResponse zone = route53.createHostedZone(CreateHostedZoneRequest.builder()
                    .name(domain)
                    .callerReference(uniqueName("ses-dkim-zone"))
                    .build());

            List<Change> changes = tokens.stream()
                    .map(token -> Change.builder()
                            .action(ChangeAction.CREATE)
                            .resourceRecordSet(ResourceRecordSet.builder()
                                    .name(token + "._domainkey." + domain)
                                    .type(RRType.CNAME)
                                    .ttl(300L)
                                    .resourceRecords(ResourceRecord.builder()
                                            .value(token + "." + signingHostedZone)
                                            .build())
                                    .build())
                            .build())
                    .toList();

            route53.changeResourceRecordSets(ChangeResourceRecordSetsRequest.builder()
                    .hostedZoneId(stripHostedZonePrefix(zone.hostedZone().id()))
                    .changeBatch(ChangeBatch.builder().changes(changes).build())
                    .build());
        }

        for (int i = 0; i < 10; i++) {
            boolean verified = sesV2.getEmailIdentity(GetEmailIdentityRequest.builder()
                    .emailIdentity(domain)
                    .build())
                    .verifiedForSendingStatus();
            if (verified) {
                return;
            }
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while waiting for SES identity verification", e);
            }
        }

        throw new IllegalStateException("SES identity was not verified after publishing DKIM records for " + domain);
    }

    private static String stripHostedZonePrefix(String hostedZoneId) {
        String prefix = "/hostedzone/";
        return hostedZoneId != null && hostedZoneId.startsWith(prefix)
                ? hostedZoneId.substring(prefix.length())
                : hostedZoneId;
    }

    public static DsqlClient dsqlClient() {
        return DsqlClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static RdsClient rdsClient() {
        return RdsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static PiClient piClient() {
        return PiClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static void waitForAvailableDbInstance(RdsClient client, String id) {
        Duration timeout = Duration.ofMinutes(isRealAws() ? 30 : 2);
        DescribeDbInstancesRequest request = DescribeDbInstancesRequest.builder().dbInstanceIdentifier(id).build();
        client.waiter().waitUntilDBInstanceAvailable(request, waiterOverride(timeout))
                .matched().response().orElseThrow();
    }

    public static DatabaseMigrationClient databaseMigrationClient() {
        return DatabaseMigrationClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static RumClient rumClient() {
        return RumClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static FisClient fisClient() {
        return FisClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static GuardDutyClient guardDutyClient() {
        return guardDutyClient("test");
    }

    public static GuardDutyClient guardDutyClient(String accountId) {
        return GuardDutyClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static RamClient ramClient() {
        return ramClient("test");
    }

    public static RamClient ramClient(String accountId) {
        return RamClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static CodeartifactClient codeArtifactClient() {
        return CodeartifactClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static DocDbClient docDbClient() {
        return DocDbClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static NeptuneClient neptuneClient() {
        return NeptuneClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static ElastiCacheClient elastiCacheClient() {
        return ElastiCacheClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static ElasticBeanstalkClient elasticBeanstalkClient() {
        return ElasticBeanstalkClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static ApiGatewayClient apiGatewayClient() {
        return ApiGatewayClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static ApiGatewayV2Client apiGatewayV2Client() {
        return ApiGatewayV2Client.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static OpenSearchClient openSearchClient() {
        return OpenSearchClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static Ec2Client ec2Client() {
        return ec2Client("test");
    }

    public static Ec2Client ec2Client(String accessKeyId) {
        return Ec2Client.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(accessKeyId, "test")))
                .build();
    }

    public static AcmClient acmClient() {
        return acmClient(REGION);
    }

    /**
     * An ACM client signing for {@code region}: a certificate CloudFront requests lives in the partition's
     * global region ({@code us-east-1}, {@code cn-northwest-1}), which need not be {@link #region()}.
     */
    public static AcmClient acmClient(Region region) {
        return AcmClient.builder()
                .endpointOverride(ENDPOINT)
                .region(region)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static EcrClient ecrClient() {
        return EcrClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static EcsClient ecsClient() {
        return EcsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static EksClient eksClient() {
        return EksClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SchedulerClient schedulerClient() {
        return SchedulerClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static ApplicationAutoScalingClient applicationAutoScalingClient() {
        return ApplicationAutoScalingClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static AutoScalingClient autoScalingClient() {
        return AutoScalingClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static AppConfigClient appConfigClient() {
        return AppConfigClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static AppConfigDataClient appConfigDataClient() {
        return AppConfigDataClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static AppIntegrationsClient appIntegrationsClient() {
        return AppIntegrationsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static XRayClient xrayClient() {
        return XRayClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static DlmClient dlmClient() {
        return DlmClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SignerClient signerClient() {
        return SignerClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static AmplifyClient amplifyClient() {
        return AmplifyClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static AmplifyBackendClient amplifyBackendClient() {
        return AmplifyBackendClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static AmplifyGen3Client amplifyGen3Client() {
        return AmplifyGen3Client.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static AmplifyUiBuilderClient amplifyUiBuilderClient() {
        return AmplifyUiBuilderClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static RolesAnywhereClient rolesAnywhereClient() {
        return RolesAnywhereClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static PipesClient pipesClient() {
        return PipesClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static BedrockClient bedrockClient() {
        return BedrockClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static BedrockClient bedrockClient(String accountId) {
        return BedrockClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static BedrockAgentCoreControlClient bedrockAgentCoreControlClient() {
        return BedrockAgentCoreControlClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static BedrockAgentCoreControlClient bedrockAgentCoreControlClient(String accountId) {
        return BedrockAgentCoreControlClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    public static BedrockAgentCoreClient bedrockAgentCoreClient() {
        return BedrockAgentCoreClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static BedrockRuntimeAsyncClient bedrockRuntimeAsyncClient() {
        return BedrockRuntimeAsyncClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .httpClientBuilder(NettyNioAsyncHttpClient.builder()
                        .protocol(Protocol.HTTP1_1))
                .build();
    }

    public static IotClient iotClient() {
        return iotClient(CREDENTIALS);
    }

    public static IotClient iotClient(String accountId) {
        return iotClient(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")));
    }

    private static IotClient iotClient(StaticCredentialsProvider credentials) {
        return IotClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(credentials)
                .build();
    }

    public static IotDataPlaneClient iotDataClient() {
        return IotDataPlaneClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static IotJobsDataPlaneClient iotJobsDataClient() {
        return IotJobsDataPlaneClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static ElasticLoadBalancingV2Client elbV2Client() {
        return ElasticLoadBalancingV2Client.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static CodeBuildClient codeBuildClient() {
        return CodeBuildClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SageMakerClient sageMakerClient() {
        return SageMakerClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static SageMakerRuntimeClient sageMakerRuntimeClient() {
        return SageMakerRuntimeClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static CodeDeployClient codeDeployClient() {
        return CodeDeployClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static CodePipelineClient codePipelineClient() {
        return CodePipelineClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static BackupClient backupClient() {
        return BackupClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static OamClient oamClient() {
        return OamClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static BcmPricingCalculatorClient bcmPricingCalculatorClient() {
        return BcmPricingCalculatorClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static TimestreamInfluxDbClient timestreamInfluxDbClient() {
        return TimestreamInfluxDbClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static ResourceExplorer2Client resourceExplorer2Client() {
        return resourceExplorer2Client(REGION);
    }

    /**
     * Resource Explorer 2 client bound to an explicit region. The emulator auto-provisions an
     * index only in the default region, so CreateIndex/DeleteIndex tests use a different region
     * to exercise a real create against a region that starts with no index.
     */
    public static ResourceExplorer2Client resourceExplorer2Client(Region region) {
        ResourceExplorer2ClientBuilder builder = ResourceExplorer2Client.builder().region(region);
        if (!isRealAws()) {
            builder.endpointOverride(ENDPOINT).credentialsProvider(CREDENTIALS);
        }
        return builder.build();
    }

    public static AppSyncClient appSyncClient() {
        return AppSyncClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static LightsailClient lightsailClient() {
        return LightsailClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static S3VectorsClient s3vectorsClient() {
        return S3VectorsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static S3TablesClient s3tablesClient() {
        return S3TablesClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static Route53ResolverClient route53ResolverClient() {
        return Route53ResolverClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static GlobalAcceleratorClient globalAcceleratorClient() {
        return GlobalAcceleratorClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static Ec2InstanceConnectClient ec2InstanceConnectClient() {
        return Ec2InstanceConnectClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static EfsClient efsClient() {
        return EfsClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static RedshiftClient redshiftClient() {
        return RedshiftClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static RedshiftClient redshiftClient(String accountId) {
        return RedshiftClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accountId, "test")))
                .build();
    }

    /** Connects to the PostgreSQL database {@code dev} behind a Redshift cluster, retrying for up to a minute while it starts. */
    public static Connection awaitRedshiftConnection(String host, int port, String username, String password)
            throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(60));
        SQLException lastFailure = null;
        while (Instant.now().isBefore(deadline)) {
            try {
                Properties properties = new Properties();
                properties.setProperty("user", username);
                properties.setProperty("password", password);
                properties.setProperty("sslmode", "disable");
                properties.setProperty("connectTimeout", "5");
                return DriverManager.getConnection("jdbc:postgresql://" + host + ":" + port + "/dev", properties);
            } catch (SQLException e) {
                lastFailure = e;
                Thread.sleep(1000);
            }
        }
        throw lastFailure != null
                ? lastFailure
                : new SQLException("Timed out waiting for Redshift connection at " + host + ":" + port);
    }

    public static RedshiftDataClient redshiftDataClient() {
        return RedshiftDataClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }

    public static DataSyncClient dataSyncClient() {
        return DataSyncClient.builder()
                .endpointOverride(ENDPOINT)
                .region(REGION)
                .credentialsProvider(CREDENTIALS)
                .build();
    }
}
