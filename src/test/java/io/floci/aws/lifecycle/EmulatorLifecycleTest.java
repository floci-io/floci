package io.floci.aws.lifecycle;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.amazonmq.AmazonMqService;
import io.floci.aws.services.amazonmq.AmazonMqStartupHook;
import io.floci.aws.services.amazonmq.container.RabbitMqManager;
import io.floci.aws.services.appsync.graphql.AppSyncSchemaStartupHook;
import io.floci.aws.services.appsync.graphql.SchemaCreationWorker;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricKeyIndexStartupHook;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.codeartifact.CodeArtifactService;
import io.floci.aws.services.codeartifact.CodeArtifactStartupHook;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.DocDbStartupHook;
import io.floci.aws.services.docdb.container.DocDbContainerManager;
import io.floci.aws.services.dynamodb.DynamoDbLifecycleHook;
import io.floci.aws.services.dynamodb.DynamoDbRuntime;
import io.floci.aws.services.dynamodb.backend.DynamoDbBackendLifecycle;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.aws.services.ec2.Ec2MetadataServerLifecycleHook;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2StartupHook;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.EcsStartupHook;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentialsServer;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentialsServerLifecycleHook;
import io.floci.aws.services.eks.EksRestoreHook;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.elasticache.ElastiCacheMemcachedService;
import io.floci.aws.services.elasticache.ElastiCacheMemcachedStartupHook;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.elasticache.ElastiCacheStartupHook;
import io.floci.aws.services.elasticache.container.ElastiCacheContainerManager;
import io.floci.aws.services.elasticache.container.ElastiCacheMemcachedContainerManager;
import io.floci.aws.services.elasticache.proxy.ElastiCacheProxyManager;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elb.ElbClassicStartupHook;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.ElbV2StartupHook;
import io.floci.aws.services.floci.ui.FlociUiManager;
import io.floci.aws.services.iam.IamBannerContributor;
import io.floci.aws.services.iam.IamOrphanedSessionsStartupHook;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kinesisanalytics.KinesisAnalyticsStartupHook;
import io.floci.aws.services.kinesisanalytics.KinesisAnalyticsV2Service;
import io.floci.aws.services.kinesisanalytics.container.FlinkContainerManager;
import io.floci.aws.services.lambda.DynamoDbStreamsEventSourcePoller;
import io.floci.aws.services.lambda.DynamoDbStreamsEventSourcePollerLifecycleHook;
import io.floci.aws.services.lambda.KinesisEventSourcePoller;
import io.floci.aws.services.lambda.KinesisEventSourcePollerLifecycleHook;
import io.floci.aws.services.lambda.SqsEventSourcePoller;
import io.floci.aws.services.lambda.SqsEventSourcePollerStartupHook;
import io.floci.aws.services.lambda.durable.DurableExecutionService;
import io.floci.aws.services.lambda.durable.DurableExecutionStartupHook;
import io.floci.aws.services.memorydb.MemoryDbService;
import io.floci.aws.services.memorydb.MemoryDbStartupHook;
import io.floci.aws.services.memorydb.container.MemoryDbContainerManager;
import io.floci.aws.services.memorydb.proxy.MemoryDbProxyManager;
import io.floci.aws.services.msk.MskRuntimeStartupHook;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.services.mwaa.MwaaService;
import io.floci.aws.services.mwaa.MwaaStartupHook;
import io.floci.aws.services.neptune.NeptuneService;
import io.floci.aws.services.neptune.NeptuneStartupHook;
import io.floci.aws.services.neptune.container.NeptuneContainerManager;
import io.floci.aws.services.neptune.proxy.NeptuneProxyManager;
import io.floci.aws.services.opensearch.OpenSearchService;
import io.floci.aws.services.opensearch.OpenSearchStartupHook;
import io.floci.aws.services.pipes.PipesService;
import io.floci.aws.services.pipes.PipesStartupHook;
import io.floci.aws.services.rds.RdsLifecycleHook;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.container.RdsContainerManager;
import io.floci.aws.services.rds.integration.RdsIntegrationLoader;
import io.floci.aws.services.rds.integration.RdsIntegrationLoaderStartupHook;
import io.floci.aws.services.rds.integration.RdsIntegrationReplicator;
import io.floci.aws.services.rds.integration.RdsIntegrationReplicatorStartupHook;
import io.floci.aws.services.rds.proxy.RdsProxyManager;
import io.floci.aws.services.redshift.RedshiftDynamoDbZeroEtlConsumer;
import io.floci.aws.services.redshift.RedshiftZeroEtlLifecycleHook;
import io.floci.aws.services.s3.S3KeyPathStartupHook;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.S3VersionHistoryStartupHook;
import io.floci.aws.services.sagemaker.SageMakerProcessingService;
import io.floci.aws.services.sagemaker.SageMakerService;
import io.floci.aws.services.sagemaker.SageMakerStartupHook;
import io.floci.aws.services.sagemaker.SageMakerTransformService;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.stepfunctions.StepFunctionsStartupHook;
import io.floci.aws.services.timestreaminfluxdb.TimestreamInfluxDbService;
import io.floci.aws.services.timestreaminfluxdb.TimestreamInfluxDbStartupHook;
import io.floci.aws.testing.ThreadStates;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.BannerContributor;
import io.floci.core.lifecycle.HttpStartedHook;
import io.floci.core.lifecycle.InitLifecycleState;
import io.floci.core.lifecycle.InitializationHook;
import io.floci.core.lifecycle.InitializationHooksRunner;
import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.storage.PersistentPathValidator;
import io.floci.core.storage.StorageFactory;
import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.vertx.http.HttpServerStart;
import io.vertx.core.http.HttpServerConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockMakers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.stubbing.Answer;

import java.io.IOException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EmulatorLifecycleTest {

    /** Every shutdown step, in the order onStop ran them before the services registered their own hooks. */
    private static final List<String> SHUTDOWN_ORDER = List.of(
            "DynamoDB Streams poller",
            "Kinesis poller",
            "Redshift zero-ETL consumer",
            "storage flush",
            "container teardown: beginShutdown",
            "container teardown: beginTeardown",
            "RDS instance starts",
            "EC2 metadata server",
            "ECS task-role credentials server",
            "ElastiCache proxy",
            "RDS proxy",
            "MemoryDB proxy",
            "Neptune proxy",
            "ElastiCache container",
            "ElastiCache Memcached container",
            "RDS container",
            "MemoryDB container",
            "DocDB container",
            "Neptune container",
            "RabbitMQ",
            "Flink",
            "ECR registry",
            "Floci UI",
            "container teardown: stopManagedContainers",
            "DynamoDB backend",
            "storage shutdown");

    @Mock private StorageFactory storageFactory;
    @Mock private ServiceRegistry serviceRegistry;
    @Mock private EmulatorConfig config;
    @Mock private EmulatorConfig.StorageConfig storageConfig;
    @Mock private EmulatorConfig.ServicesConfig servicesConfig;
    @Mock private EmulatorConfig.LambdaServiceConfig lambdaServiceConfig;
    @Mock private EmulatorConfig.Ec2ServiceConfig ec2ServiceConfig;
    @Mock private EmulatorConfig.EcsServiceConfig ecsServiceConfig;
    @Mock private EmulatorConfig.EcsTaskRoleCredentialsConfig ecsTaskRoleCredentialsConfig;
    @Mock private EmulatorConfig.EksServiceConfig eksServiceConfig;
    @Mock private EmulatorConfig.CodeArtifactServiceConfig codeArtifactServiceConfig;
    @Mock private EmulatorConfig.ElbV2ServiceConfig elbv2ServiceConfig;
    @Mock private EmulatorConfig.ElbServiceConfig elbServiceConfig;
    @Mock private IamService iamService;
    @Mock private EmulatorConfig.ElastiCacheServiceConfig elastiCacheServiceConfig;
    @Mock private ElastiCacheService elastiCacheService;
    @Mock private ElastiCacheMemcachedService elastiCacheMemcachedService;
    @Mock private MemoryDbService memoryDbService;
    @Mock private EmulatorConfig.MemoryDbServiceConfig memoryDbServiceConfig;
    @Mock private NeptuneService neptuneService;
    @Mock private EmulatorConfig.NeptuneServiceConfig neptuneServiceConfig;
    @Mock private RdsService rdsService;
    @Mock private TimestreamInfluxDbService timestreamInfluxDbService;
    @Mock private EmulatorConfig.TimestreamInfluxDbServiceConfig timestreamInfluxDbServiceConfig;
    @Mock private ElbV2Service elbV2Service;
    @Mock private ElbClassicService elbClassicService;
    @Mock private EcsService ecsService;
    @Mock private SageMakerService sageMakerService;
    @Mock private SageMakerProcessingService sageMakerProcessingService;
    @Mock private SageMakerTransformService sageMakerTransformService;
    @Mock private AmazonMqService amazonMqService;
    @Mock private KinesisAnalyticsV2Service kinesisAnalyticsService;
    @Mock private EmulatorConfig.KinesisAnalyticsServiceConfig kinesisAnalyticsServiceConfig;
    @Mock private OpenSearchService openSearchService;
    @Mock private EmulatorConfig.OpenSearchServiceConfig openSearchServiceConfig;
    @Mock private MwaaService mwaaService;
    @Mock private MskService mskService;
    @Mock private EmulatorConfig.MskServiceConfig mskServiceConfig;
    @Mock private DocDbService docDbService;
    @Mock private EmulatorConfig.DocDbServiceConfig docDbServiceConfig;
    @Mock private EmulatorConfig.MwaaServiceConfig mwaaServiceConfig;
    @Mock private EmulatorConfig.AmazonMqServiceConfig amazonMqServiceConfig;
    @Mock private EmulatorConfig.SageMakerServiceConfig sageMakerServiceConfig;
    @Mock private EksService eksService;
    @Mock private CodeArtifactService codeArtifactService;
    @Mock private CloudWatchMetricsService cloudWatchMetricsService;
    @Mock private InitializationHooksRunner initializationHooksRunner;
    @Mock private SqsEventSourcePoller sqsPoller;
    @Mock private KinesisEventSourcePoller kinesisPoller;
    @Mock private DynamoDbStreamsEventSourcePoller dynamodbStreamsPoller;
    @Mock private PipesService pipesService;
    @Mock private Ec2Service ec2Service;
    @Mock private Ec2MetadataServer ec2MetadataServer;
    @Mock private EcsTaskRoleCredentialsServer ecsTaskRoleCredentialsServer;
    @Mock private InitLifecycleState initLifecycleState;
    @Mock private PersistentPathValidator persistentPathValidator;
    @Mock private EmulatorConfig.TlsConfig tlsConfig;
    @Mock private EmulatorConfig.IamServiceConfig iamServiceConfig;
    @Mock private SchemaCreationWorker schemaCreationWorker;
    @Mock private StepFunctionsService stepFunctionsService;
    @Mock private DurableExecutionService durableExecutionService;
    @Mock private S3Service s3Service;
    @Mock private Instance<ContainerTeardown> containerTeardowns;
    @Mock private Instance<StartupHook> startupHooks;
    @Mock private Instance<ShutdownHook> shutdownHooks;
    @Mock private Instance<HttpStartedHook> httpStartedHooks;
    @Mock private Instance<BannerContributor> bannerContributors;
    // The services' shutdown hooks, with their real hook methods: what they stop is all a mock.
    private ElastiCacheProxyManager elastiCacheProxyManager;
    private RdsProxyManager rdsProxyManager;
    private MemoryDbProxyManager memoryDbProxyManager;
    private NeptuneProxyManager neptuneProxyManager;
    private ElastiCacheContainerManager elastiCacheContainerManager;
    private ElastiCacheMemcachedContainerManager elastiCacheMemcachedContainerManager;
    private RdsContainerManager rdsContainerManager;
    private MemoryDbContainerManager memoryDbContainerManager;
    private DocDbContainerManager docDbContainerManager;
    private NeptuneContainerManager neptuneContainerManager;
    private RabbitMqManager rabbitMqManager;
    private FlinkContainerManager flinkContainerManager;
    private EcrRegistryManager ecrRegistryManager;
    private FlociUiManager flociUiManager;
    @Mock private DynamoDbRuntime dynamoDbRuntime;
    @Mock private RedshiftDynamoDbZeroEtlConsumer redshiftZeroEtlConsumer;
    @Mock private RdsIntegrationLoader rdsIntegrationLoader;
    @Mock private RdsIntegrationReplicator rdsIntegrationReplicator;
    // The stream consumers', backends' and RDS hooks: real beans around the mocked services, as CDI would make them.
    private DynamoDbLifecycleHook dynamoDbHook;
    private SqsEventSourcePollerStartupHook sqsPollerHook;
    private KinesisEventSourcePollerLifecycleHook kinesisPollerHook;
    private DynamoDbStreamsEventSourcePollerLifecycleHook dynamodbStreamsPollerHook;
    private PipesStartupHook pipesHook;
    private RedshiftZeroEtlLifecycleHook redshiftZeroEtlHook;
    private RdsLifecycleHook rdsHook;
    private RdsIntegrationLoaderStartupHook rdsIntegrationLoaderHook;
    private RdsIntegrationReplicatorStartupHook rdsIntegrationReplicatorHook;
    // The state recovery, side server, EKS restore and banner hooks: real beans around the mocked services.
    private CloudWatchMetricKeyIndexStartupHook cloudWatchMetricKeyIndexHook;
    private IamOrphanedSessionsStartupHook iamOrphanedSessionsHook;
    private AppSyncSchemaStartupHook appSyncSchemaHook;
    private StepFunctionsStartupHook stepFunctionsHook;
    private DurableExecutionStartupHook durableExecutionHook;
    private S3VersionHistoryStartupHook s3VersionHistoryHook;
    private S3KeyPathStartupHook s3KeyPathHook;
    private Ec2MetadataServerLifecycleHook ec2MetadataServerHook;
    private EcsTaskRoleCredentialsServerLifecycleHook ecsTaskRoleCredentialsServerHook;
    private EksRestoreHook eksRestoreHook;
    private IamBannerContributor iamBannerContributor;

    private EmulatorLifecycle emulatorLifecycle;

    @BeforeEach
    void setUp() {
        Mockito.lenient().when(config.services()).thenReturn(servicesConfig);
        Mockito.lenient().when(servicesConfig.memorydb()).thenReturn(memoryDbServiceConfig);
        Mockito.lenient().when(servicesConfig.ec2()).thenReturn(ec2ServiceConfig);
        Mockito.lenient().when(servicesConfig.ecs()).thenReturn(ecsServiceConfig);
        Mockito.lenient().when(ecsServiceConfig.taskRoleCredentials()).thenReturn(ecsTaskRoleCredentialsConfig);
        Mockito.lenient().when(ecsTaskRoleCredentialsConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(ecsServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(ec2ServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(servicesConfig.elbv2()).thenReturn(elbv2ServiceConfig);
        Mockito.lenient().when(elbv2ServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(servicesConfig.elasticache()).thenReturn(elastiCacheServiceConfig);
        Mockito.lenient().when(elastiCacheServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(servicesConfig.elb()).thenReturn(elbServiceConfig);
        Mockito.lenient().when(elbServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(servicesConfig.lambda()).thenReturn(lambdaServiceConfig);
        Mockito.lenient().when(lambdaServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(servicesConfig.eks()).thenReturn(eksServiceConfig);
        Mockito.lenient().when(eksServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(servicesConfig.codeartifact()).thenReturn(codeArtifactServiceConfig);
        Mockito.lenient().when(codeArtifactServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(servicesConfig.kinesisAnalytics()).thenReturn(kinesisAnalyticsServiceConfig);
        Mockito.lenient().when(kinesisAnalyticsServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(servicesConfig.opensearch()).thenReturn(openSearchServiceConfig);
        Mockito.lenient().when(openSearchServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(servicesConfig.mwaa()).thenReturn(mwaaServiceConfig);
        Mockito.lenient().when(mwaaServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(servicesConfig.msk()).thenReturn(mskServiceConfig);
        Mockito.lenient().when(mskServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(servicesConfig.docdb()).thenReturn(docDbServiceConfig);
        Mockito.lenient().when(servicesConfig.neptune()).thenReturn(neptuneServiceConfig);
        Mockito.lenient().when(neptuneServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(docDbServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(servicesConfig.amazonmq()).thenReturn(amazonMqServiceConfig);
        Mockito.lenient().when(amazonMqServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(servicesConfig.sagemaker()).thenReturn(sageMakerServiceConfig);
        Mockito.lenient().when(sageMakerServiceConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(servicesConfig.timestreamInfluxdb()).thenReturn(timestreamInfluxDbServiceConfig);
        Mockito.lenient().when(timestreamInfluxDbServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(servicesConfig.iam()).thenReturn(iamServiceConfig);
        Mockito.lenient().when(iamServiceConfig.enforcementEnabled()).thenReturn(false);
        Mockito.lenient().when(config.tls()).thenReturn(tlsConfig);
        Mockito.lenient().when(tlsConfig.enabled()).thenReturn(false);
        Mockito.lenient().when(config.port()).thenReturn(4566);

        elastiCacheProxyManager = hookMock(ElastiCacheProxyManager.class);
        rdsProxyManager = hookMock(RdsProxyManager.class);
        memoryDbProxyManager = hookMock(MemoryDbProxyManager.class);
        neptuneProxyManager = hookMock(NeptuneProxyManager.class);
        elastiCacheContainerManager = hookMock(ElastiCacheContainerManager.class);
        elastiCacheMemcachedContainerManager = hookMock(ElastiCacheMemcachedContainerManager.class);
        rdsContainerManager = hookMock(RdsContainerManager.class);
        memoryDbContainerManager = hookMock(MemoryDbContainerManager.class);
        docDbContainerManager = hookMock(DocDbContainerManager.class);
        neptuneContainerManager = hookMock(NeptuneContainerManager.class);
        rabbitMqManager = hookMock(RabbitMqManager.class);
        flinkContainerManager = hookMock(FlinkContainerManager.class);
        ecrRegistryManager = hookMock(EcrRegistryManager.class);
        flociUiManager = hookMock(FlociUiManager.class);
        dynamoDbHook = new DynamoDbLifecycleHook(dynamoDbRuntime);
        sqsPollerHook = new SqsEventSourcePollerStartupHook(sqsPoller);
        kinesisPollerHook = new KinesisEventSourcePollerLifecycleHook(kinesisPoller);
        dynamodbStreamsPollerHook = new DynamoDbStreamsEventSourcePollerLifecycleHook(dynamodbStreamsPoller);
        pipesHook = new PipesStartupHook(pipesService);
        redshiftZeroEtlHook = new RedshiftZeroEtlLifecycleHook(redshiftZeroEtlConsumer);
        rdsHook = new RdsLifecycleHook(rdsService);
        rdsIntegrationLoaderHook = new RdsIntegrationLoaderStartupHook(rdsIntegrationLoader);
        rdsIntegrationReplicatorHook = new RdsIntegrationReplicatorStartupHook(rdsIntegrationReplicator);
        cloudWatchMetricKeyIndexHook = new CloudWatchMetricKeyIndexStartupHook(cloudWatchMetricsService);
        iamOrphanedSessionsHook = new IamOrphanedSessionsStartupHook(iamService);
        appSyncSchemaHook = new AppSyncSchemaStartupHook(schemaCreationWorker);
        stepFunctionsHook = new StepFunctionsStartupHook(stepFunctionsService);
        durableExecutionHook = new DurableExecutionStartupHook(config, durableExecutionService);
        s3VersionHistoryHook = new S3VersionHistoryStartupHook(s3Service);
        s3KeyPathHook = new S3KeyPathStartupHook(s3Service);
        ec2MetadataServerHook = new Ec2MetadataServerLifecycleHook(config, ec2MetadataServer);
        ecsTaskRoleCredentialsServerHook = new EcsTaskRoleCredentialsServerLifecycleHook(config,
                ecsTaskRoleCredentialsServer);
        eksRestoreHook = new EksRestoreHook(config, eksService, ec2MetadataServerHook);
        iamBannerContributor = new IamBannerContributor(config);
        // Listed backwards: the lifecycle orders them itself, whatever order CDI lists them in.
        List<ShutdownHook> hooks = allShutdownHooks().reversed();
        Mockito.lenient().when(shutdownHooks.iterator()).thenAnswer(ignored -> hooks.iterator());

        // Listed backwards too, for the same reason.
        List<StartupHook> startup = allStartupHooks().reversed();
        Mockito.lenient().when(startupHooks.iterator()).thenAnswer(ignored -> startup.iterator());
        Mockito.lenient().when(httpStartedHooks.iterator()).thenAnswer(ignored -> List.of(eksRestoreHook).iterator());
        Mockito.lenient().when(bannerContributors.iterator())
                .thenAnswer(ignored -> List.of(iamBannerContributor).iterator());

        emulatorLifecycle = new EmulatorLifecycle(
                storageFactory, serviceRegistry, config, initializationHooksRunner, initLifecycleState,
                containerTeardowns, bannerContributors, startupHooks, httpStartedHooks, shutdownHooks,
                persistentPathValidator);
        Mockito.lenient().when(containerTeardowns.iterator())
                .thenReturn(Collections.emptyIterator());
    }

    @Test
    void preparesContainerOwnersBeforeRetiringSharedCredentials() {
        ContainerTeardown first = Mockito.mock(ContainerTeardown.class);
        ContainerTeardown second = Mockito.mock(ContainerTeardown.class);
        when(containerTeardowns.iterator()).thenAnswer(ignored -> List.of(first, second).iterator());
        when(ecsTaskRoleCredentialsConfig.enabled()).thenReturn(true);

        emulatorLifecycle.onStop(new ShutdownEvent());

        InOrder order = Mockito.inOrder(first, second, storageFactory, ecsTaskRoleCredentialsServer);
        order.verify(storageFactory).flushAll();
        order.verify(first).beginTeardown();
        order.verify(second).beginTeardown();
        order.verify(ecsTaskRoleCredentialsServer).stop();
        order.verify(first).stopManagedContainers();
        order.verify(second).stopManagedContainers();
        order.verify(storageFactory).shutdownAll();
        verify(first).beginTeardown();
        verify(second).beginTeardown();
    }

    /** A lease owner learns the teardown is a shutdown before any teardown is prepared or drained. */
    @Test
    void marksTheShutdownOnEveryContainerOwnerBeforePreparingAny() {
        ContainerTeardown first = Mockito.mock(ContainerTeardown.class);
        ContainerTeardown second = Mockito.mock(ContainerTeardown.class);
        when(containerTeardowns.iterator()).thenAnswer(ignored -> List.of(first, second).iterator());

        emulatorLifecycle.onStop(new ShutdownEvent());

        InOrder order = Mockito.inOrder(first, second);
        order.verify(first).beginShutdown();
        order.verify(second).beginShutdown();
        order.verify(first).beginTeardown();
        order.verify(second).beginTeardown();
        order.verify(first).stopManagedContainers();
    }

    /** The shutdown hooks of the services that register one, in the order they stop today. */
    private List<ShutdownHook> allShutdownHooks() {
        return List.of(dynamodbStreamsPollerHook, kinesisPollerHook, redshiftZeroEtlHook, rdsHook,
                ec2MetadataServerHook, ecsTaskRoleCredentialsServerHook, elastiCacheProxyManager, rdsProxyManager, memoryDbProxyManager, neptuneProxyManager,
                elastiCacheContainerManager, elastiCacheMemcachedContainerManager, rdsContainerManager,
                memoryDbContainerManager, docDbContainerManager, neptuneContainerManager, rabbitMqManager,
                flinkContainerManager, ecrRegistryManager, flociUiManager, dynamoDbHook);
    }

    /**
     * A mock of a service's bean that runs its real {@link ShutdownHook} methods, so its name, its order and the
     * method its hook calls are the production ones, while every other method, including what the hook calls, is
     * a plain mock method.
     */
    private static <T extends ShutdownHook> T hookMock(Class<T> type) {
        Set<String> hookMethods = Set.of("shutdownHookName", "shutdownOrder", "onShutdown");
        return Mockito.mock(type, invocation ->
                invocation.getMethod().getParameterCount() == 0 && hookMethods.contains(invocation.getMethod().getName())
                        ? invocation.callRealMethod()
                        : Answers.RETURNS_DEFAULTS.answer(invocation));
    }

    /** Records each shutdown step's call in {@code calls}, under the name of the step in {@link #SHUTDOWN_ORDER}. */
    private ContainerTeardown recordShutdownSteps(List<String> calls) {
        Mockito.lenient().when(ec2ServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(ec2ServiceConfig.mock()).thenReturn(false);
        Mockito.lenient().when(ecsTaskRoleCredentialsConfig.enabled()).thenReturn(true);
        ContainerTeardown teardown = Mockito.mock(ContainerTeardown.class);
        Mockito.lenient().when(containerTeardowns.iterator()).thenAnswer(ignored -> List.of(teardown).iterator());
        Mockito.lenient().doAnswer(record(calls, "DynamoDB Streams poller")).when(dynamodbStreamsPoller).shutdown();
        Mockito.lenient().doAnswer(record(calls, "Kinesis poller")).when(kinesisPoller).shutdown();
        Mockito.lenient().doAnswer(record(calls, "Redshift zero-ETL consumer")).when(redshiftZeroEtlConsumer).shutdown();
        Mockito.lenient().doAnswer(record(calls, "storage flush")).when(storageFactory).flushAll();
        Mockito.lenient().doAnswer(record(calls, "container teardown: beginShutdown")).when(teardown).beginShutdown();
        Mockito.lenient().doAnswer(record(calls, "container teardown: beginTeardown")).when(teardown).beginTeardown();
        Mockito.lenient().doAnswer(record(calls, "RDS instance starts")).when(rdsService).shutdownInstanceStarts();
        Mockito.lenient().doAnswer(record(calls, "EC2 metadata server")).when(ec2MetadataServer).stop();
        Mockito.lenient().doAnswer(record(calls, "ECS task-role credentials server")).when(ecsTaskRoleCredentialsServer).stop();
        Mockito.lenient().doAnswer(record(calls, "ElastiCache proxy")).when(elastiCacheProxyManager).stopAll();
        Mockito.lenient().doAnswer(record(calls, "RDS proxy")).when(rdsProxyManager).stopAll();
        Mockito.lenient().doAnswer(record(calls, "MemoryDB proxy")).when(memoryDbProxyManager).stopAll();
        Mockito.lenient().doAnswer(record(calls, "Neptune proxy")).when(neptuneProxyManager).stopAll();
        Mockito.lenient().doAnswer(record(calls, "ElastiCache container")).when(elastiCacheContainerManager).stopAll();
        Mockito.lenient().doAnswer(record(calls, "ElastiCache Memcached container"))
                .when(elastiCacheMemcachedContainerManager).stopAll();
        Mockito.lenient().doAnswer(record(calls, "RDS container")).when(rdsContainerManager).stopAll();
        Mockito.lenient().doAnswer(record(calls, "MemoryDB container")).when(memoryDbContainerManager).stopAll();
        Mockito.lenient().doAnswer(record(calls, "DocDB container")).when(docDbContainerManager).stopAll();
        Mockito.lenient().doAnswer(record(calls, "Neptune container")).when(neptuneContainerManager).stopAll();
        Mockito.lenient().doAnswer(record(calls, "RabbitMQ")).when(rabbitMqManager).stopAll();
        Mockito.lenient().doAnswer(record(calls, "Flink")).when(flinkContainerManager).stopAll();
        Mockito.lenient().doAnswer(record(calls, "ECR registry")).when(ecrRegistryManager).shutdown();
        Mockito.lenient().doAnswer(record(calls, "Floci UI")).when(flociUiManager).shutdown();
        Mockito.lenient().doAnswer(record(calls, "container teardown: stopManagedContainers"))
                .when(teardown).stopManagedContainers();
        Mockito.lenient().doAnswer(record(calls, "DynamoDB backend")).when(dynamoDbRuntime).stop();
        Mockito.lenient().doAnswer(record(calls, "storage shutdown")).when(storageFactory).shutdownAll();
        return teardown;
    }

    private static Answer<Void> record(List<String> calls, String step) {
        return ignored -> {
            calls.add(step);
            return null;
        };
    }

    @Test
    void runsTheServicesShutdownHooksAndItsOwnStepsInTheirFixedOrder() {
        List<String> calls = new ArrayList<>();
        recordShutdownSteps(calls);

        emulatorLifecycle.onStop(new ShutdownEvent());

        assertEquals(SHUTDOWN_ORDER, calls);
    }

    @Test
    void ordersTheShutdownHooksTheSameWhateverOrderCdiListsThemIn() {
        List<String> calls = new ArrayList<>();
        recordShutdownSteps(calls);
        List<ShutdownHook> shuffled = new ArrayList<>(allShutdownHooks());
        Collections.shuffle(shuffled, new Random(42));
        when(shutdownHooks.iterator()).thenAnswer(ignored -> shuffled.iterator());

        emulatorLifecycle.onStop(new ShutdownEvent());

        assertEquals(SHUTDOWN_ORDER, calls);
    }

    @Test
    void aFailingShutdownHookIsLoggedAndTheRemainingStepsStillRun() {
        List<String> calls = new ArrayList<>();
        recordShutdownSteps(calls);
        doThrow(new IllegalStateException("proxy failed")).when(rdsProxyManager).stopAll();
        doThrow(new IllegalStateException("registry failed")).when(ecrRegistryManager).shutdown();

        List<String> messages = lifecycleLogMessages(() -> emulatorLifecycle.onStop(new ShutdownEvent()));

        List<String> expected = new ArrayList<>(SHUTDOWN_ORDER);
        expected.removeAll(List.of("RDS proxy", "ECR registry"));
        assertEquals(expected, calls);
        assertTrue(messages.contains("Shutdown cleanup failed for RDS proxy; continuing with the remaining steps"),
                () -> "Missing the RDS proxy failure in " + messages);
        assertTrue(messages.contains("Shutdown cleanup failed for ECR registry; continuing with the remaining steps"),
                () -> "Missing the ECR registry failure in " + messages);
    }

    @Test
    void aShutdownHookThatCannotBeCreatedIsSkippedAndTheRemainingStepsStillRun() {
        List<String> calls = new ArrayList<>();
        recordShutdownSteps(calls);
        ShutdownHook broken = Mockito.mock(ShutdownHook.class);
        when(broken.shutdownOrder()).thenThrow(new IllegalStateException("bean creation failed"));
        List<ShutdownHook> hooks = new ArrayList<>(allShutdownHooks());
        hooks.add(3, broken);
        when(shutdownHooks.iterator()).thenAnswer(ignored -> hooks.iterator());

        emulatorLifecycle.onStop(new ShutdownEvent());

        assertEquals(SHUTDOWN_ORDER, calls);
        verify(broken, never()).onShutdown();
    }

    /** Every startup step, in the order onStart ran them before the services registered their own hooks. */
    private static final List<String> STARTUP_ORDER = List.of(
            "BOOT hooks",
            "boot completed",
            "persistent path validation",
            "enabled services",
            "storage load",
            "CloudWatch metric key index",
            "IAM Lambda execution-role sessions",
            "IAM EC2 instance sessions",
            "IAM ECS task-role sessions",
            "AppSync orphans",
            "AppSync schemas",
            "Step Functions abandoned executions",
            "Lambda durable executions",
            "S3 version history",
            "S3 key paths",
            "DynamoDB backend",
            "SQS pollers",
            "Kinesis pollers",
            "DynamoDB Streams pollers",
            "Pipes pollers",
            "Redshift zero-ETL consumer",
            "RDS runtime",
            "RDS integration loads",
            "RDS integration replication",
            "MemoryDB",
            "Timestream InfluxDB",
            "ElastiCache",
            "ElastiCache Memcached",
            "SageMaker",
            "Amazon MQ",
            "Kinesis Analytics",
            "OpenSearch",
            "MWAA",
            "DocumentDB",
            "Neptune",
            "EC2 metadata server",
            "EC2",
            "ELBv2",
            "ELB",
            "ECS",
            "CodeArtifact",
            "MSK",
            "ECS task-role credentials server",
            "start completed",
            "ready completed");

    /** The services' startup hooks, real beans around the mocked services, in the order they ran before. */
    private List<StartupHook> allStartupHooks() {
        List<StartupHook> hooks = new ArrayList<>(stateRecoveryStartupHooks());
        hooks.addAll(ungatedStartupHooks());
        hooks.addAll(serviceGatedStartupHooks());
        hooks.addAll(sideServerStartupHooks());
        return hooks;
    }

    /** The hooks that repair the loaded state, right after the storage load. */
    private List<StartupHook> stateRecoveryStartupHooks() {
        return List.of(cloudWatchMetricKeyIndexHook, iamOrphanedSessionsHook, appSyncSchemaHook, stepFunctionsHook,
                durableExecutionHook, s3VersionHistoryHook, s3KeyPathHook);
    }

    /** The hooks that start the side servers containers call into. */
    private List<StartupHook> sideServerStartupHooks() {
        return List.of(ec2MetadataServerHook, ecsTaskRoleCredentialsServerHook);
    }

    /**
     * The hooks of the backend, the stream consumers, RDS and EC2, which run whatever the services' settings, as their
     * steps always did: the DynamoDB runtime and EC2 check their own setting, the others have work only when their
     * resources exist.
     */
    private List<StartupHook> ungatedStartupHooks() {
        return List.of(dynamoDbHook, sqsPollerHook, kinesisPollerHook, dynamodbStreamsPollerHook, pipesHook,
                redshiftZeroEtlHook, rdsHook, rdsIntegrationLoaderHook, rdsIntegrationReplicatorHook,
                new Ec2StartupHook(ec2Service));
    }

    /** The runtime-restore hooks that each check their own service's enabled setting. */
    private List<StartupHook> serviceGatedStartupHooks() {
        return List.of(
                new MemoryDbStartupHook(config, memoryDbService),
                new TimestreamInfluxDbStartupHook(config, timestreamInfluxDbService),
                new ElastiCacheStartupHook(config, elastiCacheService),
                new ElastiCacheMemcachedStartupHook(config, elastiCacheMemcachedService),
                new SageMakerStartupHook(config, sageMakerService, sageMakerProcessingService,
                        sageMakerTransformService),
                new AmazonMqStartupHook(config, amazonMqService),
                new KinesisAnalyticsStartupHook(config, kinesisAnalyticsService),
                new OpenSearchStartupHook(config, openSearchService),
                new MwaaStartupHook(config, mwaaService),
                new DocDbStartupHook(config, docDbService),
                new NeptuneStartupHook(config, neptuneService),
                new ElbV2StartupHook(config, elbV2Service),
                new ElbClassicStartupHook(config, elbClassicService),
                new EcsStartupHook(config, ecsService),
                new CodeArtifactStartupHook(config, codeArtifactService),
                new MskRuntimeStartupHook(config, mskService));
    }

    /** The services behind the startup hooks. */
    private Object[] startupHookServices() {
        return new Object[] {memoryDbService, timestreamInfluxDbService, elastiCacheService,
                elastiCacheMemcachedService, sageMakerService, amazonMqService, kinesisAnalyticsService,
                openSearchService, mwaaService, docDbService, neptuneService, elbV2Service, elbClassicService,
                ecsService, codeArtifactService, mskService};
    }

    /** Turns on every service with a startup step, so every step of {@link #STARTUP_ORDER} has work to do. */
    private void enableEveryStartupStep() {
        stubStorageConfig();
        // Lenient: a test that fails the startup part-way never reaches the later steps' settings.
        Mockito.lenient().when(lambdaServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(memoryDbServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(timestreamInfluxDbServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(elastiCacheServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(sageMakerServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(amazonMqServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(kinesisAnalyticsServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(openSearchServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(mwaaServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(mskServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(docDbServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(neptuneServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(elbv2ServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(elbServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(ecsServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(codeArtifactServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(ec2ServiceConfig.enabled()).thenReturn(true);
        Mockito.lenient().when(ec2ServiceConfig.mock()).thenReturn(false);
        Mockito.lenient().when(ecsTaskRoleCredentialsConfig.enabled()).thenReturn(true);
    }

    /**
     * Records each startup step's call in {@code calls}, under the name of the step in {@link #STARTUP_ORDER}. The
     * restores that report their failures in the background complete with {@code restoreResult}.
     */
    private void recordStartupSteps(List<String> calls, CompletableFuture<Void> restoreResult) throws Exception {
        Mockito.lenient().doAnswer(record(calls, "BOOT hooks")).when(initializationHooksRunner)
                .run(InitializationHook.BOOT);
        Mockito.lenient().doAnswer(record(calls, "boot completed")).when(initLifecycleState).markBootCompleted();
        Mockito.lenient().doAnswer(record(calls, "persistent path validation")).when(persistentPathValidator)
                .validateAtBoot();
        Mockito.lenient().doAnswer(record(calls, "enabled services")).when(serviceRegistry).logEnabledServices();
        Mockito.lenient().doAnswer(record(calls, "storage load")).when(storageFactory).loadAll();
        Mockito.lenient().doAnswer(record(calls, "CloudWatch metric key index")).when(cloudWatchMetricsService)
                .buildMetricKeyIndex();
        Mockito.lenient().when(iamService.sweepOrphanedLambdaExecutionRoleSessions())
                .thenAnswer(recordReturning(calls, "IAM Lambda execution-role sessions", 0));
        Mockito.lenient().when(iamService.sweepOrphanedEc2InstanceSessions())
                .thenAnswer(recordReturning(calls, "IAM EC2 instance sessions", 0));
        Mockito.lenient().when(iamService.sweepOrphanedEcsTaskRoleSessions())
                .thenAnswer(recordReturning(calls, "IAM ECS task-role sessions", 0));
        Mockito.lenient().doAnswer(record(calls, "AppSync orphans")).when(schemaCreationWorker).recoverOrphans();
        Mockito.lenient().doAnswer(record(calls, "AppSync schemas")).when(schemaCreationWorker).rehydrateSchemas();
        Mockito.lenient().doAnswer(record(calls, "Step Functions abandoned executions")).when(stepFunctionsService)
                .abortAbandonedExecutions();
        Mockito.lenient().doAnswer(record(calls, "Lambda durable executions")).when(durableExecutionService)
                .recoverAfterRestart();
        Mockito.lenient().doAnswer(record(calls, "S3 version history")).when(s3Service).migrateLegacyVersionHistory();
        Mockito.lenient().doAnswer(record(calls, "S3 key paths")).when(s3Service).migrateFoldedKeyPaths();
        Mockito.lenient().doAnswer(record(calls, "DynamoDB backend")).when(dynamoDbRuntime).start();
        Mockito.lenient().doAnswer(record(calls, "SQS pollers")).when(sqsPoller).startPersistedPollers();
        Mockito.lenient().doAnswer(record(calls, "Kinesis pollers")).when(kinesisPoller).startPersistedPollers();
        Mockito.lenient().doAnswer(record(calls, "DynamoDB Streams pollers")).when(dynamodbStreamsPoller)
                .startPersistedPollers();
        Mockito.lenient().doAnswer(record(calls, "Pipes pollers")).when(pipesService).startPersistedPollers();
        Mockito.lenient().doAnswer(record(calls, "Redshift zero-ETL consumer")).when(redshiftZeroEtlConsumer)
                .startPersistedIntegrations();
        Mockito.lenient().doAnswer(record(calls, "RDS runtime")).when(rdsService).restorePersistedRuntime();
        Mockito.lenient().doAnswer(record(calls, "RDS integration loads")).when(rdsIntegrationLoader)
                .resumeInterruptedLoads();
        Mockito.lenient().doAnswer(record(calls, "RDS integration replication")).when(rdsIntegrationReplicator)
                .resumeReplication();
        Mockito.lenient().when(memoryDbService.restorePersistedRuntime())
                .thenAnswer(recordReturning(calls, "MemoryDB", restoreResult));
        Mockito.lenient().doAnswer(record(calls, "Timestream InfluxDB")).when(timestreamInfluxDbService)
                .restorePersistedRuntime();
        Mockito.lenient().when(elastiCacheService.restorePersistedRuntime())
                .thenAnswer(recordReturning(calls, "ElastiCache", restoreResult));
        Mockito.lenient().when(elastiCacheMemcachedService.restorePersistedRuntime())
                .thenAnswer(recordReturning(calls, "ElastiCache Memcached", restoreResult));
        Mockito.lenient().doAnswer(record(calls, "SageMaker")).when(sageMakerService).restorePersistedRuntime();
        Mockito.lenient().when(amazonMqService.restorePersistedRuntime())
                .thenAnswer(recordReturning(calls, "Amazon MQ", restoreResult));
        Mockito.lenient().when(kinesisAnalyticsService.restorePersistedRuntime())
                .thenAnswer(recordReturning(calls, "Kinesis Analytics", restoreResult));
        Mockito.lenient().when(openSearchService.restorePersistedRuntime())
                .thenAnswer(recordReturning(calls, "OpenSearch", restoreResult));
        Mockito.lenient().when(mwaaService.restorePersistedRuntime())
                .thenAnswer(recordReturning(calls, "MWAA", restoreResult));
        Mockito.lenient().when(docDbService.restorePersistedRuntime())
                .thenAnswer(recordReturning(calls, "DocumentDB", restoreResult));
        Mockito.lenient().when(neptuneService.restorePersistedRuntime())
                .thenAnswer(recordReturning(calls, "Neptune", restoreResult));
        Mockito.lenient().doAnswer(record(calls, "EC2")).when(ec2Service).seedDefaultRegionIfEnabled();
        Mockito.lenient().doAnswer(record(calls, "ELBv2")).when(elbV2Service).restorePersistedRuntime();
        Mockito.lenient().doAnswer(record(calls, "ELB")).when(elbClassicService).restorePersistedRuntime();
        Mockito.lenient().doAnswer(record(calls, "ECS")).when(ecsService).restorePersistedRuntime();
        Mockito.lenient().doAnswer(record(calls, "CodeArtifact")).when(codeArtifactService).seedRootPackageGroups();
        Mockito.lenient().when(mskService.restorePersistedRuntime())
                .thenAnswer(recordReturning(calls, "MSK", restoreResult));
        Mockito.lenient().when(ec2MetadataServer.start()).thenAnswer(recordReturning(calls,
                "EC2 metadata server", CompletableFuture.<Void>completedFuture(null)));
        Mockito.lenient().when(ecsTaskRoleCredentialsServer.start()).thenAnswer(recordReturning(calls,
                "ECS task-role credentials server", CompletableFuture.<Void>completedFuture(null)));
        Mockito.lenient().when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        Mockito.lenient().when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);
        Mockito.lenient().doAnswer(record(calls, "start completed")).when(initLifecycleState).markStartCompleted();
        Mockito.lenient().doAnswer(record(calls, "ready completed")).when(initLifecycleState).markReadyCompleted();
    }

    private static <T> Answer<T> recordReturning(List<String> calls, String step, T result) {
        return ignored -> {
            calls.add(step);
            return result;
        };
    }

    @Test
    void runsTheServicesStartupHooksAndItsOwnStepsInTodaysOrder() throws Exception {
        enableEveryStartupStep();
        List<String> calls = new ArrayList<>();
        recordStartupSteps(calls, CompletableFuture.completedFuture(null));

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        assertEquals(STARTUP_ORDER, calls);
    }

    @Test
    void ordersTheStartupHooksTheSameWhateverOrderCdiListsThemIn() throws Exception {
        enableEveryStartupStep();
        List<String> calls = new ArrayList<>();
        recordStartupSteps(calls, CompletableFuture.completedFuture(null));
        List<StartupHook> shuffled = new ArrayList<>(allStartupHooks());
        Collections.shuffle(shuffled, new Random(42));
        when(startupHooks.iterator()).thenAnswer(ignored -> shuffled.iterator());

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        assertEquals(STARTUP_ORDER, calls);
    }

    @Test
    void aDisabledServicesStartupHookLeavesTheServiceUntouched() throws Exception {
        stubStorageConfig();
        // Every service the hooks start is disabled; setUp leaves these two on.
        when(timestreamInfluxDbServiceConfig.enabled()).thenReturn(false);
        when(codeArtifactServiceConfig.enabled()).thenReturn(false);
        List<String> calls = new ArrayList<>();
        recordStartupSteps(calls, CompletableFuture.completedFuture(null));

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));
        for (StartupHook hook : serviceGatedStartupHooks()) {
            hook.onStartup();
        }

        Mockito.verifyNoInteractions(startupHookServices());
        List<String> expected = new ArrayList<>(STARTUP_ORDER);
        expected.removeAll(List.of("MemoryDB", "Timestream InfluxDB", "ElastiCache", "ElastiCache Memcached",
                "SageMaker", "Amazon MQ", "Kinesis Analytics", "OpenSearch", "MWAA", "DocumentDB", "Neptune", "ELBv2",
                "ELB", "ECS", "CodeArtifact", "MSK",
                // Off in setUp too, and unrelated to the hooks.
                "Lambda durable executions", "EC2 metadata server", "ECS task-role credentials server"));
        assertEquals(expected, calls);
    }

    /** A restore that throws on the boot thread fails the startup, as it did, and no later step runs. */
    @Test
    void aStartupHookThatThrowsFailsTheStartupBeforeTheLaterSteps() throws Exception {
        enableEveryStartupStep();
        List<String> calls = new ArrayList<>();
        recordStartupSteps(calls, CompletableFuture.completedFuture(null));
        doThrow(new IllegalStateException("corrupt load balancer record")).when(elbV2Service).restorePersistedRuntime();

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));

        assertEquals("corrupt load balancer record", failure.getMessage());
        assertEquals(STARTUP_ORDER.subList(0, STARTUP_ORDER.indexOf("ELBv2")), calls);
    }

    /**
     * A restore that reports its failures through its future only catches what fails in the background: one that
     * throws before handing back a future fails the startup, as it did.
     */
    @Test
    void aBackgroundRestoreThatThrowsBeforeReturningFailsTheStartup() throws Exception {
        enableEveryStartupStep();
        List<String> calls = new ArrayList<>();
        recordStartupSteps(calls, CompletableFuture.completedFuture(null));
        doThrow(new IllegalStateException("no MemoryDB store")).when(memoryDbService).restorePersistedRuntime();

        assertThrows(IllegalStateException.class, () -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));

        assertEquals(STARTUP_ORDER.subList(0, STARTUP_ORDER.indexOf("MemoryDB")), calls);
    }

    /**
     * The restores that must not stop Floci starting log their failure under the lifecycle's category, with the
     * messages and levels they always had, and every later step still runs.
     */
    @Test
    void theRestoresThatMayFailLogTheirFailureAndTheStartupGoesOn() throws Exception {
        enableEveryStartupStep();
        List<String> calls = new ArrayList<>();
        recordStartupSteps(calls, CompletableFuture.failedFuture(new IllegalStateException("boom")));
        doAnswer(ignored -> {
            calls.add("SageMaker");
            throw new IllegalStateException("Could not restore SageMaker endpoint demo");
        }).when(sageMakerService).restorePersistedRuntime();

        List<LogRecord> records = LogCapture.captureFromThisThread(EmulatorLifecycle.class,
                () -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));

        assertEquals(STARTUP_ORDER, calls);
        List<String> failures = records.stream()
                .filter(r -> r.getLevel().intValue() >= Level.WARNING.intValue())
                .map(r -> r.getLevel().getName() + " " + LogCapture.formatted(r))
                .toList();
        assertEquals(List.of(
                "WARN MemoryDB runtime restoration failed",
                "WARN ElastiCache replication group restore failed: boom",
                "WARN ElastiCache Memcached restore failed: boom",
                "ERROR Failed to restore persisted SageMaker endpoints at startup",
                "ERROR Failed to restore persisted Amazon MQ brokers at startup",
                "ERROR Failed to restore persisted Kinesis Analytics V2 applications at startup",
                "ERROR Failed to restore persisted OpenSearch domains at startup",
                "ERROR Failed to restore persisted MWAA environments at startup",
                "ERROR Failed to restore persisted DocumentDB clusters at startup",
                "ERROR Failed to restore persisted Neptune clusters at startup",
                "ERROR Failed to restore persisted MSK clusters at startup"), failures);
    }

    private void stubStorageConfig() {
        when(config.storage()).thenReturn(storageConfig);
        when(storageConfig.mode()).thenReturn("in-memory");
        when(storageConfig.persistentPath()).thenReturn("/app/data");
    }

    @Test
    @DisplayName("Should run BOOT hooks before loading storage, then mark boot complete")
    void shouldRunBootHooksBeforeStorageLoad() throws IOException, InterruptedException {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(initializationHooksRunner, storageFactory, initLifecycleState,
                iamService, rdsService);
        inOrder.verify(initializationHooksRunner).run(InitializationHook.BOOT);
        inOrder.verify(initLifecycleState).markBootCompleted();
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(iamService).sweepOrphanedLambdaExecutionRoleSessions();
        inOrder.verify(iamService).sweepOrphanedEc2InstanceSessions();
        inOrder.verify(rdsService).restorePersistedRuntime();
    }

    @Test
    void givesStoredCodeArtifactDomainsTheirRootPackageGroupOnceStorageIsLoaded() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(storageFactory, codeArtifactService);
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(codeArtifactService).seedRootPackageGroups();
    }

    @Test
    void startsTheDynamoDbBackendAfterStorageLoadAndBeforeItsStreamConsumers() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(storageFactory, dynamoDbRuntime, dynamodbStreamsPoller, pipesService,
                redshiftZeroEtlConsumer);
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(dynamoDbRuntime).start();
        inOrder.verify(dynamodbStreamsPoller).startPersistedPollers();
        inOrder.verify(pipesService).startPersistedPollers();
        inOrder.verify(redshiftZeroEtlConsumer).startPersistedIntegrations();
    }

    @Test
    void stopsStreamConsumersBeforeTheFlushAndTheBackendBeforeStorageShutdown() {
        emulatorLifecycle.onStop(Mockito.mock(ShutdownEvent.class));

        InOrder inOrder = Mockito.inOrder(dynamodbStreamsPoller, kinesisPoller, redshiftZeroEtlConsumer,
                storageFactory, flociUiManager, dynamoDbRuntime);
        inOrder.verify(dynamodbStreamsPoller).shutdown();
        inOrder.verify(kinesisPoller).shutdown();
        inOrder.verify(redshiftZeroEtlConsumer).shutdown();
        inOrder.verify(storageFactory).flushAll();
        inOrder.verify(flociUiManager).shutdown();
        inOrder.verify(dynamoDbRuntime).stop();
        inOrder.verify(storageFactory).shutdownAll();
    }

    @Test
    void stopsTheZeroEtlConsumerWhenTheStreamsPollerShutdownFails() {
        doThrow(new IllegalStateException("poller shutdown failed")).when(dynamodbStreamsPoller).shutdown();

        emulatorLifecycle.onStop(Mockito.mock(ShutdownEvent.class));

        verify(redshiftZeroEtlConsumer).shutdown();
    }

    /** The backend, stream consumer and RDS steps that moved onto hooks, as STARTUP_ORDER names them. */
    private static final String[] BACKEND_CONSUMER_AND_RDS_STARTUP_STEPS = {"DynamoDB backend", "SQS pollers",
        "Kinesis pollers", "DynamoDB Streams pollers", "Pipes pollers", "Redshift zero-ETL consumer", "RDS runtime",
        "RDS integration loads", "RDS integration replication"};

    private void failStartupStep(String step, RuntimeException failure) {
        switch (step) {
            case "DynamoDB backend" -> doThrow(failure).when(dynamoDbRuntime).start();
            case "SQS pollers" -> doThrow(failure).when(sqsPoller).startPersistedPollers();
            case "Kinesis pollers" -> doThrow(failure).when(kinesisPoller).startPersistedPollers();
            case "DynamoDB Streams pollers" -> doThrow(failure).when(dynamodbStreamsPoller).startPersistedPollers();
            case "Pipes pollers" -> doThrow(failure).when(pipesService).startPersistedPollers();
            case "Redshift zero-ETL consumer" -> doThrow(failure).when(redshiftZeroEtlConsumer)
                    .startPersistedIntegrations();
            case "RDS runtime" -> doThrow(failure).when(rdsService).restorePersistedRuntime();
            case "RDS integration loads" -> doThrow(failure).when(rdsIntegrationLoader).resumeInterruptedLoads();
            case "RDS integration replication" -> doThrow(failure).when(rdsIntegrationReplicator).resumeReplication();
            case "CloudWatch metric key index" -> doThrow(failure).when(cloudWatchMetricsService).buildMetricKeyIndex();
            case "IAM Lambda execution-role sessions" -> doThrow(failure).when(iamService)
                    .sweepOrphanedLambdaExecutionRoleSessions();
            case "IAM EC2 instance sessions" -> doThrow(failure).when(iamService).sweepOrphanedEc2InstanceSessions();
            case "IAM ECS task-role sessions" -> doThrow(failure).when(iamService).sweepOrphanedEcsTaskRoleSessions();
            case "AppSync orphans" -> doThrow(failure).when(schemaCreationWorker).recoverOrphans();
            case "AppSync schemas" -> doThrow(failure).when(schemaCreationWorker).rehydrateSchemas();
            case "Step Functions abandoned executions" -> doThrow(failure).when(stepFunctionsService)
                    .abortAbandonedExecutions();
            case "Lambda durable executions" -> doThrow(failure).when(durableExecutionService).recoverAfterRestart();
            case "S3 version history" -> doThrow(failure).when(s3Service).migrateLegacyVersionHistory();
            case "S3 key paths" -> doThrow(failure).when(s3Service).migrateFoldedKeyPaths();
            case "EC2 metadata server" -> doThrow(failure).when(ec2MetadataServer).start();
            case "ECS task-role credentials server" -> doThrow(failure).when(ecsTaskRoleCredentialsServer).start();
            default -> throw new IllegalArgumentException(step);
        }
    }

    /** These steps never caught their failures: one that throws still fails the startup before any later step. */
    @ParameterizedTest
    @ValueSource(strings = {"DynamoDB backend", "SQS pollers", "Kinesis pollers", "DynamoDB Streams pollers",
        "Pipes pollers", "Redshift zero-ETL consumer", "RDS runtime", "RDS integration loads",
        "RDS integration replication"})
    void aFailingBackendConsumerOrRdsStartupHookFailsTheStartupBeforeTheLaterSteps(String step) throws Exception {
        enableEveryStartupStep();
        List<String> calls = new ArrayList<>();
        recordStartupSteps(calls, CompletableFuture.completedFuture(null));
        IllegalStateException failure = new IllegalStateException(step + " failed");
        failStartupStep(step, failure);

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));

        assertSame(failure, thrown);
        assertEquals(STARTUP_ORDER.subList(0, STARTUP_ORDER.indexOf(step)), calls);
    }

    private void failShutdownStep(String step, RuntimeException failure) {
        switch (step) {
            case "DynamoDB Streams poller" -> doThrow(failure).when(dynamodbStreamsPoller).shutdown();
            case "Kinesis poller" -> doThrow(failure).when(kinesisPoller).shutdown();
            case "Redshift zero-ETL consumer" -> doThrow(failure).when(redshiftZeroEtlConsumer).shutdown();
            case "RDS instance starts" -> doThrow(failure).when(rdsService).shutdownInstanceStarts();
            case "DynamoDB backend" -> doThrow(failure).when(dynamoDbRuntime).stop();
            case "EC2 metadata server" -> doThrow(failure).when(ec2MetadataServer).stop();
            case "ECS task-role credentials server" -> doThrow(failure).when(ecsTaskRoleCredentialsServer).stop();
            default -> throw new IllegalArgumentException(step);
        }
    }

    /** Each of these steps still runs in isolation: its failure is logged under its name and the rest still run. */
    @ParameterizedTest
    @ValueSource(strings = {"DynamoDB Streams poller", "Kinesis poller", "Redshift zero-ETL consumer",
        "RDS instance starts", "DynamoDB backend", "EC2 metadata server", "ECS task-role credentials server"})
    void aFailingBackendConsumerOrRdsShutdownHookIsLoggedAndTheRemainingStepsStillRun(String step) {
        List<String> calls = new ArrayList<>();
        recordShutdownSteps(calls);
        failShutdownStep(step, new IllegalStateException(step + " failed"));

        List<String> messages = lifecycleLogMessages(() -> emulatorLifecycle.onStop(new ShutdownEvent()));

        List<String> expected = new ArrayList<>(SHUTDOWN_ORDER);
        expected.remove(step);
        assertEquals(expected, calls);
        assertTrue(messages.contains("Shutdown cleanup failed for " + step + "; continuing with the remaining steps"),
                () -> "Missing the " + step + " failure in " + messages);
    }

    /**
     * The lifecycle never checked a service's setting before these steps, and the hooks do not either: with Lambda,
     * DynamoDB and every other service off, each still runs, and what it starts decides for itself.
     */
    @Test
    void theBackendConsumerAndRdsHooksRunWhateverTheServicesSettings() throws Exception {
        stubStorageConfig();
        List<String> calls = new ArrayList<>();
        recordStartupSteps(calls, CompletableFuture.completedFuture(null));

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));
        emulatorLifecycle.onStop(new ShutdownEvent());

        assertTrue(calls.containsAll(List.of(BACKEND_CONSUMER_AND_RDS_STARTUP_STEPS)),
                () -> "Missing steps in " + calls);
        verify(dynamodbStreamsPoller).shutdown();
        verify(kinesisPoller).shutdown();
        verify(redshiftZeroEtlConsumer).shutdown();
        verify(rdsService).shutdownInstanceStarts();
        verify(dynamoDbRuntime).stop();
    }

    /** The DynamoDB hook starts and stops the backend through the runtime, which leaves it alone while disabled. */
    @Test
    void theDynamoDbHookDrivesTheBackendOnlyWhileDynamoDbIsEnabled() {
        DynamoDbBackendLifecycle backend = Mockito.mock(DynamoDbBackendLifecycle.class);
        EmulatorConfig.DynamoDbServiceConfig dynamoDbConfig = Mockito.mock(EmulatorConfig.DynamoDbServiceConfig.class);
        when(servicesConfig.dynamodb()).thenReturn(dynamoDbConfig);
        DynamoDbLifecycleHook hook = new DynamoDbLifecycleHook(new DynamoDbRuntime(backend, config));

        when(dynamoDbConfig.enabled()).thenReturn(false);
        hook.onStartup();
        hook.onShutdown();
        Mockito.verifyNoInteractions(backend);

        when(dynamoDbConfig.enabled()).thenReturn(true);
        hook.onStartup();
        hook.onShutdown();
        InOrder order = Mockito.inOrder(backend);
        order.verify(backend).start();
        order.verify(backend).stop();
    }

    /**
     * The lifecycle reads every hook's order and name before the first step: doing so must leave the service behind
     * it untouched, so it is still created by the step itself, after the storage load, as before.
     */
    @Test
    void readingABackendConsumerOrRdsHooksOrderAndNameLeavesItsServiceUntouched() {
        for (StartupHook hook : ungatedStartupHooks()) {
            hook.startupOrder();
            hook.startupHookName();
        }
        for (ShutdownHook hook : List.<ShutdownHook>of(dynamoDbHook, kinesisPollerHook, dynamodbStreamsPollerHook,
                redshiftZeroEtlHook, rdsHook)) {
            hook.shutdownOrder();
            hook.shutdownHookName();
        }

        Mockito.verifyNoInteractions(dynamoDbRuntime, sqsPoller, kinesisPoller, dynamodbStreamsPoller, pipesService,
                redshiftZeroEtlConsumer, rdsService, rdsIntegrationLoader, rdsIntegrationReplicator, ec2Service);
    }

    @Test
    @DisplayName("Should restore ELBv2 persisted runtime after loading storage when elbv2 is enabled")
    void shouldRestoreElbV2PersistedRuntimeAfterStorageLoad() {
        // The restore has to happen after the bean is constructed, not from @PostConstruct, or
        // ElbV2DataPlane's callback re-enters bean creation (#1913). Pin the ordering so the call
        // cannot be dropped or moved back into construction unnoticed.
        stubStorageConfig();
        when(elbv2ServiceConfig.enabled()).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(storageFactory, elbV2Service);
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(elbV2Service).restorePersistedRuntime();
    }

    @Test
    @DisplayName("Should not restore ELBv2 persisted runtime when elbv2 is disabled")
    void shouldNotRestoreElbV2PersistedRuntimeWhenDisabled() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        Mockito.verify(elbV2Service, Mockito.never()).restorePersistedRuntime();
    }

    @Test
    void restoresPersistedEcsServicesAtBootAfterStorageAndLoadBalancers() {
        // EcsService is created lazily, and creating it is what loads its stores and starts the
        // reconciler. Without this call a restart leaves every persisted service without tasks
        // until the first ECS request.
        stubStorageConfig();
        when(elbv2ServiceConfig.enabled()).thenReturn(true);
        when(ecsServiceConfig.enabled()).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(storageFactory, elbV2Service, ecsService);
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(elbV2Service).restorePersistedRuntime();
        inOrder.verify(ecsService).restorePersistedRuntime();
    }

    @Test
    void quarkusRunsTheBootRestoresWithoutWaitingForARequest() throws NoSuchMethodException {
        // EcsService and EksService are created lazily, and creating them is what restores their
        // persisted state; the tests above show onStart and onHttpStart do it. They only run at
        // boot because the container fires them: onStart observes StartupEvent and onHttpStart
        // observes HttpServerStart, on a bean the container manages.
        assertTrue(EmulatorLifecycle.class.isAnnotationPresent(ApplicationScoped.class));
        Method onStart = EmulatorLifecycle.class.getDeclaredMethod("onStart", StartupEvent.class);
        assertTrue(onStart.getParameters()[0].isAnnotationPresent(Observes.class));
        Method onHttpStart = EmulatorLifecycle.class.getDeclaredMethod("onHttpStart", HttpServerStart.class);
        assertTrue(onHttpStart.getParameters()[0].isAnnotationPresent(ObservesAsync.class));
    }

    @Test
    void restoresPersistedEksClustersOnceTheHttpPortListens() throws Exception {
        stubStorageConfig();
        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));
        verify(eksService, never()).restorePersistedRuntime();

        emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566)));
        verify(eksService).restorePersistedRuntime();
    }

    @Test
    void restoresPersistedEksClustersOnlyOnceTheImdsServerHasStarted() throws Exception {
        stubStorageConfig();
        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(false);
        when(eksServiceConfig.imds()).thenReturn(true);
        CompletableFuture<Void> imdsStarted = new CompletableFuture<>();
        when(ec2MetadataServer.start()).thenReturn(imdsStarted);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);
        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        Thread httpStart = Thread.ofVirtual().start(() ->
                emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566))));
        verify(eksService, Mockito.after(300).never()).restorePersistedRuntime();

        imdsStarted.complete(null);
        httpStart.join(5000);
        verify(eksService).restorePersistedRuntime();
    }

    @Test
    void restoresPersistedEksClustersAfterTheStartAndReadyHooks() throws Exception {
        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(true);

        emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566)));

        InOrder inOrder = Mockito.inOrder(initializationHooksRunner, initLifecycleState, eksService);
        inOrder.verify(initializationHooksRunner).run(InitializationHook.START);
        inOrder.verify(initializationHooksRunner).run(InitializationHook.READY);
        inOrder.verify(initLifecycleState).markReadyCompleted();
        inOrder.verify(eksService).restorePersistedRuntime();
    }

    @Test
    void aFailedEksRestoreLeavesTheEmulatorReady() throws Exception {
        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);
        doThrow(new IllegalStateException("corrupt cluster record")).when(eksService).restorePersistedRuntime();

        try (MockedStatic<Quarkus> quarkus = Mockito.mockStatic(Quarkus.class,
                Mockito.withSettings().mockMaker(MockMakers.INLINE))) {
            emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566)));
            quarkus.verify(Quarkus::asyncExit, never());
        }
        verify(initLifecycleState).markReadyCompleted();
    }

    @Test
    void leavesEksUntouchedAtBootWhenEksIsDisabled() throws Exception {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));
        emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566)));

        verify(eksService, Mockito.never()).restorePersistedRuntime();
    }

    @Test
    void leavesEksUntouchedAtBootInMockMode() throws Exception {
        stubStorageConfig();
        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));
        emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566)));

        verify(eksService, Mockito.never()).restorePersistedRuntime();
    }

    @Test
    void leavesEcsUntouchedAtBootWhenEcsIsDisabled() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(ecsService, never()).restorePersistedRuntime();
    }

    @Test
    @DisplayName("Should restore ElastiCache persisted runtime after loading storage when elasticache is enabled")
    void shouldRestoreElastiCachePersistedRuntimeAfterStorageLoad() {
        stubStorageConfig();
        when(elastiCacheServiceConfig.enabled()).thenReturn(true);
        when(elastiCacheService.restorePersistedRuntime())
                .thenReturn(CompletableFuture.completedFuture(null));
        when(elastiCacheMemcachedService.restorePersistedRuntime())
                .thenReturn(CompletableFuture.completedFuture(null));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(storageFactory, elastiCacheService, elastiCacheMemcachedService);
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(elastiCacheService).restorePersistedRuntime();
        inOrder.verify(elastiCacheMemcachedService).restorePersistedRuntime();
    }

    @Test
    void restoresPersistedSageMakerEndpointsAfterStorageLoad() {
        stubStorageConfig();
        when(sageMakerServiceConfig.enabled()).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(storageFactory, sageMakerService);
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(sageMakerService).restorePersistedRuntime();
    }

    @Test
    void aFailedSageMakerRestoreDoesNotStopTheOtherRestores() {
        stubStorageConfig();
        when(sageMakerServiceConfig.enabled()).thenReturn(true);
        when(elbv2ServiceConfig.enabled()).thenReturn(true);
        doThrow(new IllegalStateException("Could not restore SageMaker endpoint demo of account 000000000000"))
                .when(sageMakerService).restorePersistedRuntime();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(elbV2Service).restorePersistedRuntime();
        verify(initLifecycleState).markReadyCompleted();
    }

    @Test
    void restoresPersistedFlinkApplicationsAfterStorageLoad() {
        stubStorageConfig();
        when(kinesisAnalyticsServiceConfig.enabled()).thenReturn(true);
        when(kinesisAnalyticsService.restorePersistedRuntime()).thenReturn(CompletableFuture.completedFuture(null));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(storageFactory, kinesisAnalyticsService);
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(kinesisAnalyticsService).restorePersistedRuntime();
    }

    @Test
    void aFailedFlinkRestoreDoesNotStopTheOtherRestores() {
        stubStorageConfig();
        when(kinesisAnalyticsServiceConfig.enabled()).thenReturn(true);
        when(elbv2ServiceConfig.enabled()).thenReturn(true);
        when(kinesisAnalyticsService.restorePersistedRuntime()).thenReturn(CompletableFuture.failedFuture(
                new IllegalStateException("Could not restore Kinesis Analytics V2 application demo")));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(elbV2Service).restorePersistedRuntime();
        verify(initLifecycleState).markReadyCompleted();
    }

    @Test
    void leavesFlinkApplicationsUntouchedWhenKinesisAnalyticsIsDisabled() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(kinesisAnalyticsService, never()).restorePersistedRuntime();
    }

    @Test
    void restoresPersistedOpenSearchDomainsAfterStorageLoad() {
        stubStorageConfig();
        when(openSearchServiceConfig.enabled()).thenReturn(true);
        when(openSearchService.restorePersistedRuntime()).thenReturn(CompletableFuture.completedFuture(null));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(storageFactory, openSearchService);
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(openSearchService).restorePersistedRuntime();
    }

    @Test
    void aFailedOpenSearchRestoreDoesNotStopTheOtherRestores() {
        stubStorageConfig();
        when(openSearchServiceConfig.enabled()).thenReturn(true);
        when(elbv2ServiceConfig.enabled()).thenReturn(true);
        when(openSearchService.restorePersistedRuntime()).thenReturn(CompletableFuture.failedFuture(
                new IllegalStateException("Could not restore OpenSearch domain demo")));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(elbV2Service).restorePersistedRuntime();
        verify(initLifecycleState).markReadyCompleted();
    }

    @Test
    void leavesOpenSearchDomainsUntouchedWhenOpenSearchIsDisabled() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(openSearchService, never()).restorePersistedRuntime();
    }

    @Test
    void restoresPersistedMwaaEnvironmentsAfterStorageLoad() {
        stubStorageConfig();
        when(mwaaServiceConfig.enabled()).thenReturn(true);
        when(mwaaService.restorePersistedRuntime()).thenReturn(CompletableFuture.completedFuture(null));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(storageFactory, mwaaService);
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(mwaaService).restorePersistedRuntime();
    }

    @Test
    void aFailedMwaaRestoreDoesNotStopTheOtherRestores() {
        stubStorageConfig();
        when(mwaaServiceConfig.enabled()).thenReturn(true);
        when(elbv2ServiceConfig.enabled()).thenReturn(true);
        when(mwaaService.restorePersistedRuntime()).thenReturn(CompletableFuture.failedFuture(
                new IllegalStateException("Could not restore MWAA environment demo")));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(elbV2Service).restorePersistedRuntime();
        verify(initLifecycleState).markReadyCompleted();
    }

    @Test
    void restoresPersistedDocDbClustersAfterStorageLoad() {
        stubStorageConfig();
        when(docDbServiceConfig.enabled()).thenReturn(true);
        when(docDbService.restorePersistedRuntime()).thenReturn(CompletableFuture.completedFuture(null));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(storageFactory, docDbService);
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(docDbService).restorePersistedRuntime();
    }

    @Test
    void aFailedDocDbRestoreDoesNotStopTheOtherRestores() {
        stubStorageConfig();
        when(docDbServiceConfig.enabled()).thenReturn(true);
        when(elbv2ServiceConfig.enabled()).thenReturn(true);
        when(docDbService.restorePersistedRuntime()).thenReturn(CompletableFuture.failedFuture(
                new IllegalStateException("Could not restore DocumentDB cluster demo")));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(elbV2Service).restorePersistedRuntime();
        verify(initLifecycleState).markReadyCompleted();
    }

    @Test
    void restoresPersistedNeptuneClustersAfterStorageLoad() {
        stubStorageConfig();
        when(neptuneServiceConfig.enabled()).thenReturn(true);
        when(neptuneService.restorePersistedRuntime()).thenReturn(CompletableFuture.completedFuture(null));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(storageFactory, neptuneService);
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(neptuneService).restorePersistedRuntime();
    }

    @Test
    void aFailedNeptuneRestoreDoesNotStopTheOtherRestores() {
        stubStorageConfig();
        when(neptuneServiceConfig.enabled()).thenReturn(true);
        when(elbv2ServiceConfig.enabled()).thenReturn(true);
        when(neptuneService.restorePersistedRuntime()).thenReturn(CompletableFuture.failedFuture(
                new IllegalStateException("Could not restore Neptune cluster demo")));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(elbV2Service).restorePersistedRuntime();
        verify(initLifecycleState).markReadyCompleted();
    }

    @Test
    void leavesNeptuneClustersUntouchedWhenNeptuneIsDisabled() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(neptuneService, never()).restorePersistedRuntime();
    }

    @Test
    void leavesDocDbClustersUntouchedWhenDocDbIsDisabled() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(docDbService, never()).restorePersistedRuntime();
    }

    @Test
    void leavesMwaaEnvironmentsUntouchedWhenMwaaIsDisabled() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(mwaaService, never()).restorePersistedRuntime();
    }

    @Test
    void restoresPersistedAmazonMqBrokersAfterStorageLoad() {
        stubStorageConfig();
        when(amazonMqServiceConfig.enabled()).thenReturn(true);
        when(amazonMqService.restorePersistedRuntime()).thenReturn(CompletableFuture.completedFuture(null));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(storageFactory, amazonMqService);
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(amazonMqService).restorePersistedRuntime();
    }

    @Test
    void aFailedAmazonMqRestoreDoesNotStopTheOtherRestores() {
        stubStorageConfig();
        when(amazonMqServiceConfig.enabled()).thenReturn(true);
        when(elbv2ServiceConfig.enabled()).thenReturn(true);
        when(amazonMqService.restorePersistedRuntime()).thenReturn(CompletableFuture.failedFuture(
                new IllegalStateException("Could not restore Amazon MQ broker us-east-1::b-1 of account 000000000000")));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(elbV2Service).restorePersistedRuntime();
        verify(initLifecycleState).markReadyCompleted();
    }

    @Test
    void leavesAmazonMqBrokersUntouchedWhenAmazonMqIsDisabled() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(amazonMqService, never()).restorePersistedRuntime();
    }

    @Test
    void leavesSageMakerEndpointsUntouchedWhenSageMakerIsDisabled() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(sageMakerService, never()).restorePersistedRuntime();
    }

    @Test
    @DisplayName("Should not restore ElastiCache persisted runtime when elasticache is disabled")
    void shouldNotRestoreElastiCachePersistedRuntimeWhenDisabled() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        Mockito.verify(elastiCacheService, Mockito.never()).restorePersistedRuntime();
        Mockito.verify(elastiCacheMemcachedService, Mockito.never()).restorePersistedRuntime();
    }

    @Test
    @DisplayName("Should rehydrate AppSync schemas after orphan recovery on startup")
    void shouldRehydrateAppSyncSchemasAfterOrphanRecovery() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(storageFactory, schemaCreationWorker);
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(schemaCreationWorker).recoverOrphans();
        inOrder.verify(schemaCreationWorker).rehydrateSchemas();
    }

    @Test
    @DisplayName("Should abort abandoned Step Functions executions after loading storage")
    void shouldAbortAbandonedStepFunctionsExecutionsAfterStorageLoad() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(storageFactory, stepFunctionsService);
        inOrder.verify(storageFactory).loadAll();
        inOrder.verify(stepFunctionsService).abortAbandonedExecutions();
    }

    @Test
    @DisplayName("Should validate the persistent path after BOOT hooks and before loading storage")
    void shouldValidatePersistentPathBeforeStorageLoad() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        InOrder inOrder = Mockito.inOrder(initLifecycleState, persistentPathValidator, storageFactory);
        inOrder.verify(initLifecycleState).markBootCompleted();
        inOrder.verify(persistentPathValidator).validateAtBoot();
        inOrder.verify(storageFactory).loadAll();
    }

    @Test
    @DisplayName("Should abort startup when the persistent path validation fails")
    void shouldAbortStartupWhenPersistentPathValidationFails() {
        stubStorageConfig();
        doThrow(new IllegalStateException("Persistent storage path '/app/data' is not writable"))
                .when(persistentPathValidator).validateAtBoot();

        assertThrows(IllegalStateException.class,
                () -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));
        Mockito.verify(storageFactory, Mockito.never()).loadAll();
    }

    @Test
    @DisplayName("Should log Ready immediately when no startup or ready hooks exist")
    void shouldLogReadyImmediatelyWhenNoHooksExist() throws IOException, InterruptedException {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(storageFactory).loadAll();
        verify(initLifecycleState).markStartCompleted();
        verify(initLifecycleState).markReadyCompleted();
        verify(initializationHooksRunner, never()).run(InitializationHook.START);
    }

    @Test
    @DisplayName("Should defer hook execution when startup hooks exist")
    void shouldDeferHookExecutionWhenHooksExist() throws IOException, InterruptedException {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(storageFactory).loadAll();
        // run() is NOT called synchronously from onStart — it will be called by onHttpStart
        verify(initializationHooksRunner, never()).run(InitializationHook.START);
        verify(initLifecycleState, never()).markStartCompleted();
    }

    @Test
    @DisplayName("onHttpStart on port 4566 (non-TLS) triggers hook execution and marks lifecycle completed")
    void onHttpStart_nonTls_triggersHooksOnPort4566() throws IOException, InterruptedException {
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566)));

        verify(initializationHooksRunner).run(InitializationHook.START);
        verify(initLifecycleState).markStartCompleted();
    }

    @Test
    @DisplayName("onHttpStart on a non-default floci.port (non-TLS) triggers hook execution (#2437)")
    void onHttpStart_nonTls_triggersHooksOnCustomPort() throws IOException, InterruptedException {
        Mockito.lenient().when(config.port()).thenReturn(4577);
        emulatorLifecycle.httpPort = 4577;
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(true);

        emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4577)));

        verify(initializationHooksRunner).run(InitializationHook.START);
        verify(initializationHooksRunner).run(InitializationHook.READY);
        verify(initLifecycleState).markStartCompleted();
        verify(initLifecycleState).markReadyCompleted();
    }

    @Test
    @DisplayName("onHttpStart on quarkus.http.port overridden alone (non-TLS) triggers hook execution")
    void onHttpStart_nonTls_triggersHooksOnHttpPortOverride() throws IOException, InterruptedException {
        // QUARKUS_HTTP_PORT=4811 with floci.port left at 4566: the server listens on 4811.
        emulatorLifecycle.httpPort = 4811;
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4811)));

        verify(initializationHooksRunner).run(InitializationHook.START);
        verify(initLifecycleState).markStartCompleted();
    }

    @Test
    @DisplayName("onHttpStart on wrong port (non-TLS) is ignored")
    void onHttpStart_nonTls_ignoresWrongPort() throws IOException, InterruptedException {

        emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4510)));

        verify(initializationHooksRunner, never()).run(InitializationHook.START);
        verify(initLifecycleState, never()).markStartCompleted();
    }

    @Test
    @DisplayName("onHttpStart on port 4510 (TLS mode) triggers hook execution and marks lifecycle completed")
    void onHttpStart_tls_triggersHooksOnBackendPort4510() throws IOException, InterruptedException {
        // TlsConfigSource pins quarkus.http.port to the internal HTTP backend.
        emulatorLifecycle.httpPort = 4510;
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4510)));

        verify(initializationHooksRunner).run(InitializationHook.START);
        verify(initLifecycleState).markStartCompleted();
    }

    @Test
    @DisplayName("onHttpStart on port 4566 (TLS mode) is ignored — public port is not the backend port")
    void onHttpStart_tls_ignoresPublicPort4566() throws IOException, InterruptedException {
        // TlsConfigSource pins quarkus.http.port to the internal HTTP backend.
        emulatorLifecycle.httpPort = 4510;

        emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566)));

        verify(initializationHooksRunner, never()).run(InitializationHook.START);
        verify(initLifecycleState, never()).markStartCompleted();
    }

    @Test
    @DisplayName("onHttpStart exits the process when a startup hook is interrupted")
    void onHttpStart_hookInterrupted_exitsProcess() throws IOException, InterruptedException {
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);
        doThrow(new InterruptedException("interrupted"))
                .when(initializationHooksRunner).run(InitializationHook.START);

        Thread.interrupted();
        try (MockedStatic<Quarkus> quarkus = Mockito.mockStatic(Quarkus.class,
                Mockito.withSettings().mockMaker(MockMakers.INLINE))) {
            try {
                emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566)));

                assertTrue(Thread.currentThread().isInterrupted(),
                        "Interrupt flag must be restored so the JVM sees the request to stop");
            } finally {
                Thread.interrupted();
            }
            quarkus.verify(Quarkus::asyncExit);
        }
    }

    @Test
    @DisplayName("Should run shutdown hooks in the pre-shutdown phase, before the HTTP server stops")
    void shouldRunShutdownHooksInPreShutdownPhase() throws IOException, InterruptedException {
        emulatorLifecycle.onPreShutdown(Mockito.mock(ShutdownDelayInitiatedEvent.class));

        verify(initializationHooksRunner).run(InitializationHook.STOP);
        // Resource cleanup must NOT happen in pre-shutdown; it belongs to ShutdownEvent.
        verify(storageFactory, never()).shutdownAll();
        verify(elastiCacheProxyManager, never()).stopAll();
        verify(rdsProxyManager, never()).stopAll();
        verify(neptuneProxyManager, never()).stopAll();
    }

    @Test
    @DisplayName("Should swallow RuntimeException from shutdown hook scripts")
    void shouldSwallowRuntimeExceptionFromShutdownHook() throws IOException, InterruptedException {
        doThrow(new IllegalStateException("boom")).when(initializationHooksRunner).run(InitializationHook.STOP);

        emulatorLifecycle.onPreShutdown(Mockito.mock(ShutdownDelayInitiatedEvent.class));

        verify(initializationHooksRunner).run(InitializationHook.STOP);
    }

    @Test
    @DisplayName("Should swallow IOException from shutdown hook scripts so resource cleanup still runs")
    void shouldSwallowIOExceptionFromShutdownHook() throws IOException, InterruptedException {
        doThrow(new IOException("io")).when(initializationHooksRunner).run(InitializationHook.STOP);

        emulatorLifecycle.onPreShutdown(Mockito.mock(ShutdownDelayInitiatedEvent.class));

        verify(initializationHooksRunner).run(InitializationHook.STOP);
    }

    @Test
    @DisplayName("Should swallow InterruptedException from shutdown hooks without poisoning cleanup thread")
    void shouldSwallowInterruptedExceptionWithoutPropagatingInterrupt() throws IOException, InterruptedException {
        doThrow(new InterruptedException("interrupted")).when(initializationHooksRunner).run(InitializationHook.STOP);

        Thread.interrupted();
        try {
            emulatorLifecycle.onPreShutdown(Mockito.mock(ShutdownDelayInitiatedEvent.class));
            // The thread must NOT be left interrupted: ShutdownEvent cleanup runs next and
            // interruptible I/O inside stopAll()/shutdownAll() would short-circuit otherwise.
            assertFalse(Thread.currentThread().isInterrupted(),
                    "Interrupt flag must not leak into ShutdownEvent cleanup");
        } finally {
            Thread.interrupted();
        }
        verify(initializationHooksRunner).run(InitializationHook.STOP);
    }

    @Test
    @DisplayName("Should clean up resources on ShutdownEvent without running hooks again")
    void shouldCleanUpResourcesOnShutdownWithoutRunningHooks() throws IOException, InterruptedException {
        emulatorLifecycle.onStop(Mockito.mock(ShutdownEvent.class));

        verify(elastiCacheProxyManager).stopAll();
        verify(rdsProxyManager).stopAll();
        verify(neptuneProxyManager).stopAll();
        verify(elastiCacheContainerManager).stopAll();
        verify(rdsContainerManager).stopAll();
        verify(docDbContainerManager).stopAll();
        verify(neptuneContainerManager).stopAll();
        verify(storageFactory).shutdownAll();
        // Hooks are handled by onPreShutdown, never from ShutdownEvent.
        verify(initializationHooksRunner, never()).run(InitializationHook.STOP);
    }

    @Test
    @DisplayName("onStop flushes storage BEFORE the slow container teardown, and shuts it down last")
    void shouldFlushStorageBeforeContainerTeardown() {
        emulatorLifecycle.onStop(Mockito.mock(ShutdownEvent.class));

        // The disk flush must run before the blocking Docker container teardown so a graceful
        // shutdown can't be cut off by the SIGTERM grace window before data is persisted
        // (regression guard for issue #1521). shutdownAll() still runs last to stop the flush
        // schedulers and capture any shutdown-time writes.
        InOrder inOrder = Mockito.inOrder(storageFactory, rdsService, rdsProxyManager, rdsContainerManager,
                elastiCacheContainerManager);
        inOrder.verify(storageFactory).flushAll();
        inOrder.verify(rdsService).shutdownInstanceStarts();
        inOrder.verify(rdsProxyManager).stopAll();
        inOrder.verify(elastiCacheContainerManager).stopAll();
        inOrder.verify(rdsContainerManager).stopAll();
        inOrder.verify(storageFactory).shutdownAll();
    }

    @Test
    @DisplayName("Should continue cleanup and shut down storage when the initial flush fails")
    void shouldContinueCleanupWhenInitialFlushFails() {
        doThrow(new IllegalStateException("flush failed")).when(storageFactory).flushAll();

        emulatorLifecycle.onStop(Mockito.mock(ShutdownEvent.class));

        verify(elastiCacheProxyManager).stopAll();
        verify(rdsProxyManager).stopAll();
        verify(storageFactory).shutdownAll();
    }

    @Test
    @DisplayName("Should continue cleanup after a middle resource cleanup fails")
    void shouldContinueCleanupAfterMiddleResourceFailure() {
        doThrow(new IllegalStateException("proxy failed")).when(rdsProxyManager).stopAll();

        emulatorLifecycle.onStop(Mockito.mock(ShutdownEvent.class));

        verify(memoryDbProxyManager).stopAll();
        verify(neptuneProxyManager).stopAll();
        verify(storageFactory).shutdownAll();
    }

    @Test
    @DisplayName("Should shut down storage when a late resource cleanup fails")
    void shouldShutDownStorageAfterLateResourceFailure() {
        doThrow(new IllegalStateException("UI shutdown failed")).when(flociUiManager).shutdown();

        emulatorLifecycle.onStop(Mockito.mock(ShutdownEvent.class));

        verify(storageFactory).shutdownAll();
    }

    @Test
    @DisplayName("Should still run full resource cleanup when a pre-shutdown hook fails")
    void shouldRunFullCleanupAfterFailingPreShutdownHook() throws IOException, InterruptedException {
        doThrow(new IOException("hook blew up")).when(initializationHooksRunner).run(InitializationHook.STOP);

        emulatorLifecycle.onPreShutdown(Mockito.mock(ShutdownDelayInitiatedEvent.class));
        emulatorLifecycle.onStop(Mockito.mock(ShutdownEvent.class));

        verify(initializationHooksRunner).run(InitializationHook.STOP);
        verify(elastiCacheProxyManager).stopAll();
        verify(rdsProxyManager).stopAll();
        verify(neptuneProxyManager).stopAll();
        verify(elastiCacheContainerManager).stopAll();
        verify(rdsContainerManager).stopAll();
        verify(docDbContainerManager).stopAll();
        verify(neptuneContainerManager).stopAll();
        verify(storageFactory).shutdownAll();
    }

    // --- LocalStack-parity "Ready." log line ---

    /** Collects the messages EmulatorLifecycle logs while {@code action} runs. */
    private List<String> lifecycleLogMessages(Runnable action) {
        return LogCapture.capture(EmulatorLifecycle.class, action).stream().map(LogCapture::formatted).toList();
    }

    @Test
    @DisplayName("Should emit the LocalStack-parity \"Ready.\" line after the banner by default")
    void shouldEmitParityReadyLineByDefault() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        List<String> messages =
                lifecycleLogMessages(() -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));

        assertEquals(1, messages.stream().filter("Ready."::equals).count(),
                "Exactly one parity \"Ready.\" line must be emitted");
        int banner = messages.indexOf("=== AWS Local Emulator Ready ===");
        assertTrue(banner >= 0, "The Floci ready banner must still be emitted");
        assertTrue(messages.indexOf("Ready.") > banner,
                "The parity line must follow the banner");
    }

    @Test
    @DisplayName("Should not emit the parity \"Ready.\" line when LOCALSTACK_PARITY=false")
    void shouldNotEmitParityReadyLineWhenParityDisabled() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);
        emulatorLifecycle.localstackParity = "false";

        List<String> messages =
                lifecycleLogMessages(() -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));

        assertFalse(messages.contains("Ready."),
                "No parity line may be emitted when parity is disabled");
        assertTrue(messages.contains("=== AWS Local Emulator Ready ==="),
                "The Floci ready banner must still be emitted");
    }

    @Test
    @DisplayName("Should report in the banner that IAM enforcement is disabled by default")
    void shouldReportIamEnforcementDisabledInBanner() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        List<String> messages =
                lifecycleLogMessages(() -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));

        assertTrue(messages.contains("IAM:       policy enforcement disabled"
                        + " (set FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true to enforce)"),
                "The banner must say enforcement is off and name the flag that turns it on");
    }

    @Test
    @DisplayName("Should report in the banner that IAM enforcement is enabled when configured")
    void shouldReportIamEnforcementEnabledInBanner() {
        stubStorageConfig();
        when(iamServiceConfig.enforcementEnabled()).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        List<String> messages =
                lifecycleLogMessages(() -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));

        assertTrue(messages.contains("IAM:       policy enforcement enabled"),
                "The banner must say enforcement is on");
    }

    @Test
    @DisplayName("Should emit the parity \"Ready.\" line on the deferred onHttpStart ready path too")
    void shouldEmitParityReadyLineOnHttpStartPath() throws IOException, InterruptedException {
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        List<String> messages = lifecycleLogMessages(() ->
                emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566))));

        assertEquals(1, messages.stream().filter("Ready."::equals).count(),
                "Exactly one parity \"Ready.\" line must be emitted on the hook path");
    }

    @Test
    @DisplayName("Should start and stop EC2 metadata server when EKS IMDS is enabled")
    void shouldStartAndStopMetadataServerWhenEksImdsEnabled() {
        stubStorageConfig();
        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(false);
        when(eksServiceConfig.imds()).thenReturn(true);
        when(ec2MetadataServer.start()).thenReturn(CompletableFuture.completedFuture(null));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));
        verify(ec2MetadataServer).start();

        emulatorLifecycle.onStop(Mockito.mock(ShutdownEvent.class));
        verify(ec2MetadataServer).stop();
    }

    @Test
    @DisplayName("Should not start EC2 metadata server when EKS IMDS is disabled")
    void shouldNotStartMetadataServerWhenEksImdsDisabled() {
        stubStorageConfig();
        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(false);
        when(eksServiceConfig.imds()).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));
        verify(ec2MetadataServer, never()).start();
    }

    @Test
    void shouldStartAndStopEcsTaskRoleCredentialsServerWhenEnabled() {
        stubStorageConfig();
        when(ecsTaskRoleCredentialsConfig.enabled()).thenReturn(true);
        when(ecsTaskRoleCredentialsServer.start()).thenReturn(CompletableFuture.completedFuture(null));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));
        verify(ecsTaskRoleCredentialsServer).start();

        emulatorLifecycle.onStop(Mockito.mock(ShutdownEvent.class));
        verify(ecsTaskRoleCredentialsServer).stop();
    }

    @Test
    void shouldNotStartEcsTaskRoleCredentialsServerWhenDisabled() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));
        verify(ecsTaskRoleCredentialsServer, never()).start();

        emulatorLifecycle.onStop(Mockito.mock(ShutdownEvent.class));
        verify(ecsTaskRoleCredentialsServer, never()).stop();
    }

    @Test
    void shouldSweepOrphanedEcsTaskRoleSessionsOnStartup() {
        stubStorageConfig();
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        verify(iamService).sweepOrphanedEcsTaskRoleSessions();
    }

    // --- State recovery, side servers, the post-HTTP hooks and the banner contributors ---

    /**
     * Runs {@code action}, recording in {@code calls} each line of INFO or above that EmulatorLifecycle's category
     * logs from this thread, as {@code "log <LEVEL> <message>"}, between the steps the mocks record.
     */
    private static void recordLifecycleLog(List<String> calls, Runnable action) {
        LogCapture.listenFromThisThread(EmulatorLifecycle.class, record -> {
            if (record.getLevel().intValue() >= Level.INFO.intValue()) {
                calls.add("log " + record.getLevel().getName() + " " + LogCapture.formatted(record));
            }
        }, action);
    }

    private static HttpStartedHook recordingHttpStartedHook(String name, int order, List<String> calls) {
        return new HttpStartedHook() {
            @Override
            public String httpStartedHookName() {
                return name;
            }

            @Override
            public int httpStartedOrder() {
                return order;
            }

            @Override
            public void onHttpStarted() {
                calls.add(name);
            }
        };
    }

    private static BannerContributor banner(String name, int order, String... lines) {
        return new BannerContributor() {
            @Override
            public String bannerContributorName() {
                return name;
            }

            @Override
            public int bannerOrder() {
                return order;
            }

            @Override
            public List<String> bannerLines() {
                return List.of(lines);
            }
        };
    }

    private static final String IAM_DISABLED_LINE =
            "IAM:       policy enforcement disabled (set FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true to enforce)";

    /** The banner, line for line and level for level, as onStart logged it before IAM contributed its own line. */
    private static List<String> bannerBefore(String iamLine) {
        return List.of(
                "log INFO === AWS Local Emulator  Starting ===",
                "log INFO Endpoint:  http://0.0.0.0:4566",
                "log INFO Region:    us-east-1  Account: 000000000000",
                "log INFO Storage:   in-memory  Path: /app/data",
                "log INFO TLS:       disabled (HTTP only)",
                "log INFO " + iamLine);
    }

    private void stubBannerConfig() {
        stubStorageConfig();
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.defaultAccountId()).thenReturn("000000000000");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void logsTheBannerUnchangedWithTheIamLineAfterTlsAndBeforeTheFirstStartupStep(boolean enforced) throws Exception {
        stubBannerConfig();
        when(iamServiceConfig.enforcementEnabled()).thenReturn(enforced);
        List<String> calls = new ArrayList<>();
        recordStartupSteps(calls, CompletableFuture.completedFuture(null));

        recordLifecycleLog(calls, () -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));

        List<String> expected = new ArrayList<>(bannerBefore(enforced
                ? "IAM:       policy enforcement enabled" : IAM_DISABLED_LINE));
        expected.add("BOOT hooks");
        assertEquals(expected, calls.subList(0, expected.size()));
        // Nothing else is logged until the startup is ready.
        assertEquals(List.of("log INFO === AWS Local Emulator Ready ===", "log INFO Ready."),
                calls.stream().filter(c -> c.startsWith("log ")).skip(6).toList());
    }

    @Test
    void logsTheContributedBannerLinesByOrderAfterItsOwnAndBeforeTheFirstStartupStep() throws Exception {
        stubBannerConfig();
        List<String> calls = new ArrayList<>();
        recordStartupSteps(calls, CompletableFuture.completedFuture(null));
        // Listed out of order: the lifecycle orders them itself.
        List<BannerContributor> contributors = List.of(banner("late", 20, "Late:      a", "Late:      b"),
                iamBannerContributor, banner("empty", 15), banner("early", 5, "Early:     x"));
        when(bannerContributors.iterator()).thenAnswer(ignored -> contributors.iterator());

        recordLifecycleLog(calls, () -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));

        List<String> expected = new ArrayList<>(bannerBefore(IAM_DISABLED_LINE).subList(0, 5));
        expected.addAll(List.of("log INFO Early:     x", "log INFO " + IAM_DISABLED_LINE, "log INFO Late:      a",
                "log INFO Late:      b", "BOOT hooks"));
        assertEquals(expected, calls.subList(0, expected.size()));
    }

    /** The post-HTTP hooks run after the init hooks, the ready marks and the ready banner, in their own order. */
    @Test
    void runsThePostHttpHooksAfterTheStartAndReadyHooksAndTheReadyBanner() throws Exception {
        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(true);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(true);
        List<String> calls = new ArrayList<>();
        doAnswer(record(calls, "START hooks")).when(initializationHooksRunner).run(InitializationHook.START);
        doAnswer(record(calls, "start completed")).when(initLifecycleState).markStartCompleted();
        doAnswer(record(calls, "READY hooks")).when(initializationHooksRunner).run(InitializationHook.READY);
        doAnswer(record(calls, "ready completed")).when(initLifecycleState).markReadyCompleted();
        doAnswer(record(calls, "EKS clusters")).when(eksService).restorePersistedRuntime();
        // Listed backwards: the lifecycle orders them itself.
        List<HttpStartedHook> hooks = List.of(recordingHttpStartedHook("later", 20, calls), eksRestoreHook);
        when(httpStartedHooks.iterator()).thenAnswer(ignored -> hooks.iterator());

        recordLifecycleLog(calls, () ->
                emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566))));

        assertEquals(List.of("START hooks", "start completed", "READY hooks", "ready completed",
                "log INFO === AWS Local Emulator Ready ===", "log INFO Ready.", "EKS clusters", "later"), calls);
    }

    /** Without start or ready hooks the startup already logged ready, so the post-HTTP hooks run straight away. */
    @Test
    void runsThePostHttpHooksStraightAwayWhenThereAreNoStartOrReadyHooks() throws Exception {
        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);
        List<String> calls = new ArrayList<>();
        doAnswer(record(calls, "EKS clusters")).when(eksService).restorePersistedRuntime();
        List<HttpStartedHook> hooks = List.of(recordingHttpStartedHook("later", 20, calls), eksRestoreHook);
        when(httpStartedHooks.iterator()).thenAnswer(ignored -> hooks.iterator());

        recordLifecycleLog(calls, () ->
                emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566))));

        assertEquals(List.of("EKS clusters", "later"), calls);
        verify(initializationHooksRunner, never()).run(InitializationHook.START);
        verify(initializationHooksRunner, never()).run(InitializationHook.READY);
        verify(initLifecycleState, never()).markStartCompleted();
        verify(initLifecycleState, never()).markReadyCompleted();
    }

    /** The EKS restore starts only once the IMDS server the startup started listens, however late that is. */
    @Test
    void restoresEksClustersOnlyAfterALateImdsStartCompletes() throws Exception {
        stubStorageConfig();
        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(false);
        when(eksServiceConfig.imds()).thenReturn(true);
        CompletableFuture<Void> imdsStarted = new CompletableFuture<>();
        when(ec2MetadataServer.start()).thenReturn(imdsStarted);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        doAnswer(record(calls, "EKS restore")).when(eksService).restorePersistedRuntime();
        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        AtomicReference<Throwable> httpStartFailure = new AtomicReference<>();
        Thread httpStart = Thread.ofVirtual().start(() -> {
            try {
                emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566)));
            } catch (Throwable t) {
                httpStartFailure.set(t);
            }
        });
        Thread.State state = ThreadStates.awaitState(httpStart, ThreadStates.PARKED_OR_DONE, Duration.ofSeconds(5),
                "the post-HTTP hooks to wait on the IMDS start");
        assertNotEquals(Thread.State.TERMINATED, state, "the post-HTTP hooks finished without waiting for IMDS");
        assertEquals(List.of(), calls, "the EKS restore ran before the IMDS server listened");

        calls.add("IMDS listening");
        imdsStarted.complete(null);
        assertTrue(httpStart.join(Duration.ofSeconds(5)), "the post-HTTP hooks did not finish once IMDS listened");

        assertNull(httpStartFailure.get());
        assertEquals(List.of("IMDS listening", "EKS restore"), calls);
    }

    /** When the startup did not start the IMDS server, the EKS restore has nothing to wait for. */
    @Test
    void restoresEksClustersWithoutWaitingWhenTheImdsServerWasNotStarted() throws Exception {
        stubStorageConfig();
        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(false);
        when(eksServiceConfig.imds()).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);
        emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class));

        assertTrue(ec2MetadataServerHook.started().isDone());
        assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566))));

        verify(ec2MetadataServer, never()).start();
        verify(eksService).restorePersistedRuntime();
    }

    /** An IMDS start that fails is logged as it was, and the EKS restore still runs rather than hanging or failing. */
    @Test
    void aFailedImdsStartIsLoggedAndTheEksRestoreStillRuns() throws Exception {
        stubStorageConfig();
        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(false);
        when(eksServiceConfig.imds()).thenReturn(true);
        when(ec2MetadataServer.start())
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("port 1338 in use")));
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);

        List<String> messages = lifecycleLogMessages(() -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));
        emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566)));

        assertTrue(messages.contains("EC2 IMDS server failed to start: port 1338 in use"),
                () -> "Missing the IMDS failure in " + messages);
        verify(eksService).restorePersistedRuntime();
    }

    @Test
    void aFailedEcsTaskRoleCredentialsServerStartIsLoggedAndTheStartupGoesOn() throws Exception {
        enableEveryStartupStep();
        List<String> calls = new ArrayList<>();
        recordStartupSteps(calls, CompletableFuture.completedFuture(null));
        // doAnswer, so stubbing does not call the recording answer recordStartupSteps set.
        doAnswer(recordReturning(calls, "ECS task-role credentials server",
                CompletableFuture.failedFuture(new IllegalStateException("bind"))))
                .when(ecsTaskRoleCredentialsServer).start();

        List<LogRecord> records = LogCapture.captureFromThisThread(EmulatorLifecycle.class,
                () -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));

        assertEquals(STARTUP_ORDER, calls);
        assertEquals(List.of("WARN ECS task-role credentials server failed to start: bind"), records.stream()
                .filter(r -> r.getLevel().intValue() >= Level.WARNING.intValue())
                .map(r -> r.getLevel().getName() + " " + LogCapture.formatted(r))
                .toList());
    }

    /**
     * A failing post-HTTP hook, the EKS restore included, is logged and the other hooks still run; none of them
     * shuts the emulator down, with start hooks or without.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailingPostHttpHookIsLoggedAndTheEmulatorKeepsGoing(boolean withStartHooks) throws Exception {
        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(withStartHooks);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);
        doThrow(new IllegalStateException("corrupt cluster record")).when(eksService).restorePersistedRuntime();
        List<String> calls = new ArrayList<>();
        HttpStartedHook broken = new HttpStartedHook() {
            @Override
            public String httpStartedHookName() {
                return "broken";
            }

            @Override
            public int httpStartedOrder() {
                return 5;
            }

            @Override
            public void onHttpStarted() {
                throw new IllegalStateException("boom");
            }
        };
        List<HttpStartedHook> hooks = List.of(recordingHttpStartedHook("later", 20, calls), eksRestoreHook, broken);
        when(httpStartedHooks.iterator()).thenAnswer(ignored -> hooks.iterator());

        List<LogRecord> records;
        try (MockedStatic<Quarkus> quarkus = Mockito.mockStatic(Quarkus.class,
                Mockito.withSettings().mockMaker(MockMakers.INLINE))) {
            records = LogCapture.captureFromThisThread(EmulatorLifecycle.class, () ->
                    emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566))));
            quarkus.verify(Quarkus::asyncExit, never());
        }

        assertEquals(List.of("later"), calls);
        assertEquals(List.of("ERROR Post-start step failed for broken; the emulator keeps running",
                "ERROR Failed to restore persisted EKS clusters at startup"), records.stream()
                .filter(r -> r.getLevel().intValue() >= Level.WARNING.intValue())
                .map(r -> r.getLevel().getName() + " " + LogCapture.formatted(r))
                .toList());
        if (withStartHooks) {
            verify(initLifecycleState).markReadyCompleted();
        }
    }

    @Test
    void aPostHttpHookThatCannotBeCreatedIsSkippedAndTheOthersStillRun() throws Exception {
        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.START)).thenReturn(false);
        when(initializationHooksRunner.hasHooks(InitializationHook.READY)).thenReturn(false);
        HttpStartedHook broken = Mockito.mock(HttpStartedHook.class);
        when(broken.httpStartedOrder()).thenThrow(new IllegalStateException("bean creation failed"));
        List<HttpStartedHook> hooks = List.of(broken, eksRestoreHook);
        when(httpStartedHooks.iterator()).thenAnswer(ignored -> hooks.iterator());

        try (MockedStatic<Quarkus> quarkus = Mockito.mockStatic(Quarkus.class,
                Mockito.withSettings().mockMaker(MockMakers.INLINE))) {
            emulatorLifecycle.onHttpStart(new HttpServerStart(new HttpServerConfig().setPort(4566)));
            quarkus.verify(Quarkus::asyncExit, never());
        }

        verify(broken, never()).onHttpStarted();
        verify(eksService).restorePersistedRuntime();
    }

    /** These steps never caught their failures: one that throws still fails the startup before any later step. */
    @ParameterizedTest
    @ValueSource(strings = {"CloudWatch metric key index", "IAM Lambda execution-role sessions",
        "IAM EC2 instance sessions", "IAM ECS task-role sessions", "AppSync orphans", "AppSync schemas",
        "Step Functions abandoned executions", "Lambda durable executions", "S3 version history", "S3 key paths",
        "EC2 metadata server", "ECS task-role credentials server"})
    void aFailingStateRecoveryOrSideServerStartupHookFailsTheStartupBeforeTheLaterSteps(String step)
            throws Exception {
        enableEveryStartupStep();
        List<String> calls = new ArrayList<>();
        recordStartupSteps(calls, CompletableFuture.completedFuture(null));
        IllegalStateException failure = new IllegalStateException(step + " failed");
        failStartupStep(step, failure);

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));

        assertSame(failure, thrown);
        assertEquals(STARTUP_ORDER.subList(0, STARTUP_ORDER.indexOf(step)), calls);
    }

    @Test
    void logsTheOrphanedSessionsItRemovesUnderTheLifecycleCategory() {
        stubStorageConfig();
        when(iamService.sweepOrphanedLambdaExecutionRoleSessions()).thenReturn(2);
        when(iamService.sweepOrphanedEc2InstanceSessions()).thenReturn(0);
        when(iamService.sweepOrphanedEcsTaskRoleSessions()).thenReturn(4);

        List<String> messages = lifecycleLogMessages(() -> emulatorLifecycle.onStart(Mockito.mock(StartupEvent.class)));

        assertTrue(messages.contains("Removed 2 orphaned Lambda execution-role session(s)"), messages::toString);
        assertTrue(messages.contains("Removed 4 orphaned ECS task-role session(s)"), messages::toString);
        assertFalse(messages.stream().anyMatch(m -> m.contains("EC2 instance session")), messages::toString);
    }

    @Test
    void stopsTheEcsTaskRoleCredentialsServerABuildStartedWhileEcsCredentialsAreOff() {
        when(ecsTaskRoleCredentialsServer.isRunning()).thenReturn(true);

        emulatorLifecycle.onStop(new ShutdownEvent());

        verify(ecsTaskRoleCredentialsServer).stop();
    }

    @Test
    void leavesTheImdsServerAloneAtShutdownWhenNothingNeedsIt() {
        emulatorLifecycle.onStop(new ShutdownEvent());

        verify(ec2MetadataServer, never()).stop();
    }

    /** The IMDS server is needed by EC2 outside mock mode, EKS with IMDS outside mock mode, and EMR's docker runner. */
    @Test
    void theImdsServerIsNeededOnlyByTheServicesThatServeContainersThroughIt() {
        EmulatorConfig.EmrServiceConfig emr = Mockito.mock(EmulatorConfig.EmrServiceConfig.class);
        when(servicesConfig.emr()).thenReturn(emr);
        assertFalse(ec2MetadataServerHook.isMetadataServerNeeded());

        when(ec2ServiceConfig.enabled()).thenReturn(true);
        when(ec2ServiceConfig.mock()).thenReturn(true);
        assertFalse(ec2MetadataServerHook.isMetadataServerNeeded());
        when(ec2ServiceConfig.mock()).thenReturn(false);
        assertTrue(ec2MetadataServerHook.isMetadataServerNeeded());
        when(ec2ServiceConfig.enabled()).thenReturn(false);

        when(eksServiceConfig.enabled()).thenReturn(true);
        when(eksServiceConfig.mock()).thenReturn(false);
        when(eksServiceConfig.imds()).thenReturn(true);
        assertTrue(ec2MetadataServerHook.isMetadataServerNeeded());
        when(eksServiceConfig.imds()).thenReturn(false);
        assertFalse(ec2MetadataServerHook.isMetadataServerNeeded());
        when(eksServiceConfig.enabled()).thenReturn(false);

        when(emr.enabled()).thenReturn(true);
        when(emr.runnerMode()).thenReturn("DOCKER");
        assertTrue(ec2MetadataServerHook.isMetadataServerNeeded());
        when(emr.runnerMode()).thenReturn("mock");
        assertFalse(ec2MetadataServerHook.isMetadataServerNeeded());
    }

    /**
     * The lifecycle reads every hook's order and name, and the banner, before the first step: doing so must leave
     * the services behind these hooks untouched, so they are still created by the steps themselves, as before.
     */
    @Test
    void readingTheStateRecoveryServerEksAndBannerHooksLeavesTheirServicesUntouched() {
        for (StartupHook hook : stateRecoveryStartupHooks()) {
            hook.startupOrder();
            hook.startupHookName();
        }
        for (StartupHook hook : sideServerStartupHooks()) {
            hook.startupOrder();
            hook.startupHookName();
        }
        for (ShutdownHook hook : List.<ShutdownHook>of(ec2MetadataServerHook, ecsTaskRoleCredentialsServerHook)) {
            hook.shutdownOrder();
            hook.shutdownHookName();
        }
        eksRestoreHook.httpStartedOrder();
        eksRestoreHook.httpStartedHookName();
        ec2MetadataServerHook.started();
        ec2MetadataServerHook.isMetadataServerNeeded();
        iamBannerContributor.bannerOrder();
        iamBannerContributor.bannerContributorName();
        iamBannerContributor.bannerLines();

        Mockito.verifyNoInteractions(cloudWatchMetricsService, iamService, schemaCreationWorker, stepFunctionsService,
                durableExecutionService, s3Service, ec2MetadataServer, ecsTaskRoleCredentialsServer, eksService);
    }
}
