package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.storage.StorageCatalog;
import io.floci.aws.services.accessanalyzer.AccessAnalyzerController;
import io.floci.aws.services.account.AccountController;
import io.floci.aws.services.amazonmq.AmazonMqConfigurationController;
import io.floci.aws.services.amazonmq.AmazonMqController;
import io.floci.aws.services.amplify.AmplifyController;
import io.floci.aws.services.amplify.AmplifySiteController;
import io.floci.aws.services.amplifybackend.AmplifyBackendController;
import io.floci.aws.services.amplifygen3.AmplifyGen3Controller;
import io.floci.aws.services.amplifyuibuilder.AmplifyUiBuilderController;
import io.floci.aws.services.apigateway.ApiGatewayController;
import io.floci.aws.services.appconfig.AppConfigController;
import io.floci.aws.services.appconfig.AppConfigDataController;
import io.floci.aws.services.appintegrations.AppIntegrationsApplicationsController;
import io.floci.aws.services.appintegrations.AppIntegrationsController;
import io.floci.aws.services.appsync.AppSyncController;
import io.floci.aws.services.appsync.graphql.AppSyncExecutionController;
import io.floci.aws.services.aps.ApsAnomalyDetectorController;
import io.floci.aws.services.aps.ApsAnomalyDetectorPreviewController;
import io.floci.aws.services.aps.ApsController;
import io.floci.aws.services.aps.ApsDataPlaneController;
import io.floci.aws.services.aps.ApsScraperController;
import io.floci.aws.services.athena.AthenaRestController;
import io.floci.aws.services.backup.BackupController;
import io.floci.aws.services.backup.BackupRestoreTestingController;
import io.floci.aws.services.batch.BatchController;
import io.floci.aws.services.bedrock.BedrockController;
import io.floci.aws.services.bedrockagentcore.BedrockAgentCoreController;
import io.floci.aws.services.bedrockagentcore.BedrockAgentCoreHarnessInvokeController;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreControlController;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreGatewayController;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreGatewayRuleController;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreHarnessController;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreIdentityController;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreMemoryController;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreResourcePolicyController;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreToolsController;
import io.floci.aws.services.bedrockruntime.ApplyGuardrailController;
import io.floci.aws.services.bedrockruntime.BedrockRuntimeController;
import io.floci.aws.services.cloudfront.CloudFrontController;
import io.floci.aws.services.cloudfront.CloudFrontKeyValueStoreController;
import io.floci.aws.services.cloudfront.CloudFrontServingController;
import io.floci.aws.services.cloudwatch.metrics.OtlpMetricsController;
import io.floci.aws.services.cloudwatch.metrics.PromQlController;
import io.floci.aws.services.codeartifact.CodeArtifactController;
import io.floci.aws.services.codeartifact.CodeArtifactMavenController;
import io.floci.aws.services.codeartifact.CodeArtifactPypiController;
import io.floci.aws.services.codegurureviewer.CodeGuruReviewerController;
import io.floci.aws.services.cognito.CognitoOAuthController;
import io.floci.aws.services.cognito.CognitoWellKnownController;
import io.floci.aws.services.cognitoidentity.CognitoIdentityWellKnownController;
import io.floci.aws.services.connect.ConnectController;
import io.floci.aws.services.controlcatalog.ControlCatalogController;
import io.floci.aws.services.controltower.ControlTowerControlController;
import io.floci.aws.services.controltower.ControlTowerController;
import io.floci.aws.services.detective.DetectiveController;
import io.floci.aws.services.dlm.DlmController;
import io.floci.aws.services.dsql.DsqlController;
import io.floci.aws.services.efs.EfsController;
import io.floci.aws.services.eks.EksController;
import io.floci.aws.services.emrcontainers.EmrContainersController;
import io.floci.aws.services.emrserverless.EmrServerlessController;
import io.floci.aws.services.fis.FisController;
import io.floci.aws.services.glue.iceberg.GlueIcebergController;
import io.floci.aws.services.glue.iceberg.S3TablesIcebergController;
import io.floci.aws.services.guardduty.GuardDutyController;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.imagebuilder.ImageBuilderController;
import io.floci.aws.services.inspector2.Inspector2Controller;
import io.floci.aws.services.iot.IotAuthorizerController;
import io.floci.aws.services.iot.IotCommandController;
import io.floci.aws.services.iot.IotController;
import io.floci.aws.services.iot.IotDataController;
import io.floci.aws.services.iot.IotDomainConfigurationController;
import io.floci.aws.services.iot.IotDynamicThingGroupController;
import io.floci.aws.services.iot.IotFleetIndexingController;
import io.floci.aws.services.iot.IotJobTemplateController;
import io.floci.aws.services.iot.IotLoggingController;
import io.floci.aws.services.iot.IotPackageController;
import io.floci.aws.services.kinesisvideo.KinesisVideoController;
import io.floci.aws.services.lakeformation.LakeFormationController;
import io.floci.aws.services.lambda.LambdaAccountSettingsController;
import io.floci.aws.services.lambda.LambdaCodeSigningConfigFunctionsController;
import io.floci.aws.services.lambda.LambdaCodeSigningController;
import io.floci.aws.services.lambda.LambdaConcurrencyController;
import io.floci.aws.services.lambda.LambdaController;
import io.floci.aws.services.lambda.LambdaEventInvokeController;
import io.floci.aws.services.lambda.LambdaLayerController;
import io.floci.aws.services.lambda.LambdaProvisionedConcurrencyController;
import io.floci.aws.services.lambda.LambdaRecursionConfigController;
import io.floci.aws.services.lambda.LambdaResponseStreamController;
import io.floci.aws.services.lambda.LambdaRuntimeManagementConfigController;
import io.floci.aws.services.lambda.LambdaTagController;
import io.floci.aws.services.lambda.LambdaUrlController;
import io.floci.aws.services.lambda.durable.DurableExecutionController;
import io.floci.aws.services.lambdamicrovms.LambdaMicrovmsController;
import io.floci.aws.services.lambdamicrovms.LambdaNetworkConnectorsController;
import io.floci.aws.services.lambdaweb.LambdaWebController;
import io.floci.aws.services.macie2.MacieController;
import io.floci.aws.services.marketplace.MarketplaceCatalogController;
import io.floci.aws.services.marketplace.MarketplaceDeploymentController;
import io.floci.aws.services.marketplace.MarketplaceDiscoveryController;
import io.floci.aws.services.marketplace.MarketplaceReportingController;
import io.floci.aws.services.msk.MskController;
import io.floci.aws.services.mwaa.MwaaController;
import io.floci.aws.services.oam.OamController;
import io.floci.aws.services.observabilityadmin.ObservabilityAdminController;
import io.floci.aws.services.opensearch.ElasticsearchConnectionController;
import io.floci.aws.services.opensearch.ElasticsearchController;
import io.floci.aws.services.opensearch.ElasticsearchPackageController;
import io.floci.aws.services.opensearch.OpenSearchConnectionController;
import io.floci.aws.services.opensearch.OpenSearchController;
import io.floci.aws.services.opensearch.OpenSearchPackageController;
import io.floci.aws.services.paymentcryptography.PaymentCryptographyCardController;
import io.floci.aws.services.paymentcryptography.PaymentCryptographyCryptoController;
import io.floci.aws.services.paymentcryptography.PaymentCryptographyKekValidationController;
import io.floci.aws.services.paymentcryptography.PaymentCryptographyPinController;
import io.floci.aws.services.pipes.PipesController;
import io.floci.aws.services.quicksight.QuickSightController;
import io.floci.aws.services.quicksight.QuickSightEmbedController;
import io.floci.aws.services.ram.RamController;
import io.floci.aws.services.rdsdata.RdsDataController;
import io.floci.aws.services.resourceexplorer2.ResourceExplorer2Controller;
import io.floci.aws.services.resourcegroups.ResourceGroupsController;
import io.floci.aws.services.rolesanywhere.RolesAnywhereController;
import io.floci.aws.services.route53.Route53Controller;
import io.floci.aws.services.rum.RumController;
import io.floci.aws.services.s3.S3Controller;
import io.floci.aws.services.s3tables.S3TablesController;
import io.floci.aws.services.s3vectors.S3VectorsController;
import io.floci.aws.services.sagemaker.SageMakerRuntimeController;
import io.floci.aws.services.scheduler.SchedulerController;
import io.floci.aws.services.securityadmin.SecurityAdminController;
import io.floci.aws.services.securityhub.SecurityHubController;
import io.floci.aws.services.ses.SesAccountController;
import io.floci.aws.services.ses.SesConfigurationSetController;
import io.floci.aws.services.ses.SesContactController;
import io.floci.aws.services.ses.SesCvetController;
import io.floci.aws.services.ses.SesDedicatedIpController;
import io.floci.aws.services.ses.SesExportJobController;
import io.floci.aws.services.ses.SesIdentityController;
import io.floci.aws.services.ses.SesImportJobController;
import io.floci.aws.services.ses.SesInsightsController;
import io.floci.aws.services.ses.SesMetricsController;
import io.floci.aws.services.ses.SesMultiRegionEndpointController;
import io.floci.aws.services.ses.SesRecommendationController;
import io.floci.aws.services.ses.SesReputationEntityController;
import io.floci.aws.services.ses.SesSendController;
import io.floci.aws.services.ses.SesSuppressionController;
import io.floci.aws.services.ses.SesTagController;
import io.floci.aws.services.ses.SesTemplateController;
import io.floci.aws.services.ses.SesTenantController;
import io.floci.aws.services.signer.SignerController;
import io.floci.aws.services.signin.SigninController;
import io.floci.aws.services.ssooidc.SsoOidcController;
import io.floci.aws.services.ssoportal.SsoPortalController;
import io.floci.aws.services.swf.model.SwfConstants;
import io.floci.aws.services.xray.XrayController;
import io.floci.aws.services.xray.XraySettingsController;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@ApplicationScoped
public class ResolvedServiceCatalog implements StorageCatalog {

    private final ServiceCatalog catalog;

    @Inject
    public ResolvedServiceCatalog(EmulatorConfig config) {
        this.catalog = new ServiceCatalog(List.of(
                descriptor("ssm", "ssm", config.services().ssm().enabled(), true,
                        "ssm", storageMode(config.storage().services().ssm().mode(), config.storage().mode()),
                        config.storage().services().ssm().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AmazonSSM."), Set.of("ssm"), Set.of(), Set.of()),
                descriptor("sqs", "sqs", config.services().sqs().enabled(), true,
                        "sqs", storageMode(config.storage().services().sqs().mode(), config.storage().mode()),
                        5000L, AwsNamespaces.SQS, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY, ServiceProtocol.JSON, ServiceProtocol.CBOR),
                        Set.of("AmazonSQS."), Set.of("sqs"), Set.of("SQS"), Set.of()),
                descriptor("s3", "s3", config.services().s3().enabled(), true,
                        "s3", storageMode(config.storage().services().s3().mode(), config.storage().mode()),
                        5000L, AwsNamespaces.S3, ServiceProtocol.REST_XML,
                        protocols(ServiceProtocol.REST_XML),
                        // s3express: directory-bucket (S3 Express One Zone) clients sign with it
                        Set.of(), Set.of("s3", "s3express"), Set.of(), Set.of(S3Controller.class)).withLegacyAuthorization(),
                descriptor("dynamodb", "dynamodb", config.services().dynamodb().enabled(), true,
                        "dynamodb", storageMode(config.storage().services().dynamodb().mode(), config.storage().mode()),
                        config.storage().services().dynamodb().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON, ServiceProtocol.CBOR),
                        Set.of("DynamoDB_20120810.", "DynamoDBStreams_20120810."),
                        Set.of("dynamodb"), Set.of("DynamoDB", "DynamoDB Streams"), Set.of(),
                        "DynamoDB_20111205."),
                descriptor("sns", "sns", config.services().sns().enabled(), true,
                        "sns", storageMode(config.storage().services().sns().mode(), config.storage().mode()),
                        config.storage().services().sns().flushIntervalMs(), AwsNamespaces.SNS, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY, ServiceProtocol.JSON, ServiceProtocol.CBOR),
                        Set.of("SNS_20100331."), Set.of("sns"), Set.of("SNS"), Set.of()),
                descriptor("lambda", "lambda", config.services().lambda().enabled(), true,
                        "lambda", storageMode(config.storage().services().lambda().mode(), config.storage().mode()),
                        config.storage().services().lambda().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("lambda"), Set.of(),
                        Set.of(LambdaController.class,
                                LambdaAccountSettingsController.class,
                                LambdaCodeSigningConfigFunctionsController.class,
                                LambdaCodeSigningController.class,
                                LambdaConcurrencyController.class,
                                LambdaEventInvokeController.class,
                                LambdaLayerController.class,
                                LambdaProvisionedConcurrencyController.class,
                                LambdaRecursionConfigController.class,
                                LambdaRuntimeManagementConfigController.class,
                                LambdaResponseStreamController.class,
                                LambdaTagController.class,
                                LambdaUrlController.class,
                                DurableExecutionController.class,
                                LambdaMicrovmsController.class,
                                LambdaNetworkConnectorsController.class,
                                LambdaWebController.class)),
                descriptor("apigateway", "apigateway", config.services().apigateway().enabled(), true,
                        "apigateway", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("apigateway", "execute-api"), Set.of(),
                        Set.of(ApiGatewayController.class)),
                descriptor("iam", "iam", config.services().iam().enabled(), true,
                        "iam", config.storage().mode(), 5000L, AwsNamespaces.IAM, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY),
                        Set.of(), Set.of("iam"), Set.of(), Set.of()),
                descriptor("kafka", "msk", config.services().msk().enabled(), true,
                        "msk", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("kafka"), Set.of(), Set.of(MskController.class)),
                descriptor("mq", "amazonmq", config.services().amazonmq().enabled(), true,
                        "amazonmq", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("mq"), Set.of(),
                        Set.of(AmazonMqController.class, AmazonMqConfigurationController.class)),
                descriptor("sts", "iam", config.services().iam().enabled(), false,
                        null, null, 5000L, AwsNamespaces.STS, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY),
                        Set.of(), Set.of("sts"), Set.of(), Set.of()),
                descriptor("signin", "iam", config.services().iam().enabled(), false,
                        null, null, 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("signin"), Set.of(),
                        Set.of(SigninController.class)),
                descriptor("elasticache", "elasticache", config.services().elasticache().enabled(), true,
                        "elasticache", storageMode(config.storage().services().elasticache().mode(), config.storage().mode()),
                        config.storage().services().elasticache().flushIntervalMs(), AwsNamespaces.EC, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY),
                        Set.of(), Set.of("elasticache"), Set.of(), Set.of()),
                descriptor("memorydb", "memorydb", config.services().memorydb().enabled(), true,
                        "memorydb", storageMode(config.storage().services().memorydb().mode(), config.storage().mode()),
                        config.storage().services().memorydb().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AmazonMemoryDB."), Set.of("memorydb"), Set.of(), Set.of()),
                descriptor("rds", "rds", config.services().rds().enabled(), true,
                        "rds", storageMode(config.storage().services().rds().mode(), config.storage().mode()),
                        5000L, AwsNamespaces.RDS, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY),
                        Set.of(), Set.of("rds"), Set.of(), Set.of()),
                descriptor("pi", "pi", config.services().pi().enabled() && config.services().rds().enabled(), false,
                        null, null, 5000L, null, ServiceProtocol.JSON, protocols(ServiceProtocol.JSON),
                        Set.of("PerformanceInsightsv20180227."), Set.of("pi"), Set.of(), Set.of()),
                descriptor("rds-data", "rds-data",
                        config.services().rds().enabled() && config.services().rdsData().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("rds-data"), Set.of(), Set.of(RdsDataController.class)),
                descriptor("dsql", "dsql", config.services().dsql().enabled(), true,
                        "dsql", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("dsql"), Set.of(), Set.of(DsqlController.class)),
                descriptor("neptune", "neptune", config.services().neptune().enabled(), true,
                        "neptune", storageMode(config.storage().services().neptune().mode(), config.storage().mode()),
                        5000L, AwsNamespaces.RDS, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY),
                        Set.of(), Set.of("neptune"), Set.of(), Set.of()),
                descriptor("docdb", "docdb", config.services().docdb().enabled(), true,
                        "docdb", config.storage().mode(),
                        5000L, AwsNamespaces.RDS, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY),
                        Set.of(), Set.of("docdb"), Set.of(), Set.of()),
                descriptor("redshift", "redshift", config.services().redshift().enabled(), true,
                        "redshift", storageMode(config.storage().services().redshift().mode(), config.storage().mode()),
                        5000L, AwsNamespaces.REDSHIFT, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY),
                        Set.of(), Set.of("redshift"), Set.of(), Set.of()),
                descriptor("redshift-data", "redshift-data",
                        config.services().redshift().enabled() && config.services().redshiftData().enabled(), true,
                        "redshift-data", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("RedshiftData."), Set.of("redshift-data"), Set.of(), Set.of()),
                descriptor("redshift-serverless", "redshift-serverless",
                        config.services().redshiftServerless().enabled(), true,
                        "redshiftserverless", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("RedshiftServerless."), Set.of("redshift-serverless"), Set.of(), Set.of()),

                descriptor("events", "eventbridge", config.services().eventbridge().enabled(), true,
                        "eventbridge", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AWSEvents."), Set.of("events"), Set.of(), Set.of()),
                // Signs as events too, which stays EventBridge's scope: it is routed by its RPC v2 path alone,
                // and its eventsv2 key aliases to the events IAM namespace its actions live under.
                descriptor("eventsv2", "eventbridgev2", config.services().eventbridgev2().enabled(), true,
                        "eventbridgev2", config.storage().mode(), 5000L, null, ServiceProtocol.CBOR,
                        protocols(ServiceProtocol.CBOR),
                        Set.of(), Set.of(), Set.of("AWSEventsV2"), Set.of()),
                descriptor("servicediscovery", "cloudmap", config.services().cloudmap().enabled(), true,
                        "cloudmap", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("Route53AutoNaming_v20170314."), Set.of("servicediscovery"), Set.of(), Set.of()),
                descriptor("elasticmapreduce", "emr", config.services().emr().enabled(), true,
                        "emr", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("ElasticMapReduce."), Set.of("elasticmapreduce"), Set.of(), Set.of()),
                descriptor("emr-serverless", "emrserverless", config.services().emrserverless().enabled(), true,
                        "emrserverless", storageMode(config.storage().services().emrserverless().mode(), config.storage().mode()),
                        config.storage().services().emrserverless().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("emr-serverless"), Set.of(),
                        Set.of(EmrServerlessController.class)),
                descriptor("emr-containers", "emrcontainers", config.services().emrcontainers().enabled(), true,
                        "emrcontainers", storageMode(config.storage().services().emrcontainers().mode(), config.storage().mode()),
                        config.storage().services().emrcontainers().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("emr-containers"), Set.of(),
                        Set.of(EmrContainersController.class)),
                descriptor("wafv2", "wafv2", config.services().wafv2().enabled(), true,
                        "wafv2", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AWSWAF_20190729."), Set.of("wafv2"), Set.of(), Set.of()),
                descriptor("scheduler", "scheduler", config.services().scheduler().enabled(), true,
                        "scheduler", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of(), Set.of("scheduler"), Set.of(), Set.of(SchedulerController.class)),
                descriptor("logs", "cloudwatchlogs", config.services().cloudwatchlogs().enabled(), true,
                        "cloudwatchlogs", storageMode(config.storage().services().cloudwatchlogs().mode(), config.storage().mode()),
                        config.storage().services().cloudwatchlogs().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("Logs_20140328."), Set.of("logs"), Set.of(), Set.of()),
                descriptor("monitoring", "cloudwatchmetrics", config.services().cloudwatchmetrics().enabled(), true,
                        "cloudwatchmetrics", storageMode(config.storage().services().cloudwatchmetrics().mode(), config.storage().mode()),
                        config.storage().services().cloudwatchmetrics().flushIntervalMs(), AwsNamespaces.CW, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY, ServiceProtocol.JSON, ServiceProtocol.CBOR),
                        Set.of("GraniteServiceVersion20100801."), Set.of("monitoring"),
                        Set.of("GraniteServiceVersion20100801"),
                        Set.of(OtlpMetricsController.class, PromQlController.class), "CloudWatchVersion20130116."),
                descriptor("paymentcryptography", "paymentcryptography",
                        config.services().paymentcryptography().enabled(), true,
                        "paymentcryptography",
                        storageMode(config.storage().services().paymentcryptography().mode(),
                                config.storage().mode()),
                        config.storage().services().paymentcryptography().flushIntervalMs(), null,
                        ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("PaymentCryptographyControlPlane."), Set.of("payment-cryptography"),
                        Set.of(), Set.of()),
                descriptor("payment-cryptography-data", "paymentcryptography",
                        config.services().paymentcryptography().enabled(), true,
                        "paymentcryptography",
                        storageMode(config.storage().services().paymentcryptography().mode(),
                                config.storage().mode()),
                        config.storage().services().paymentcryptography().flushIntervalMs(), null,
                        ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        // The data plane is a rest-json service of its own, and its client
                        // signs for the service, which is one scope for both of its planes; the
                        // scope its own plane is named by is an alias of that one.
                        Set.of(), Set.of("payment-cryptography", "payment-cryptography-data"), Set.of(),
                        Set.of(PaymentCryptographyCryptoController.class,
                                PaymentCryptographyPinController.class,
                                PaymentCryptographyCardController.class,
                                PaymentCryptographyKekValidationController.class)),
                descriptor("secretsmanager", "secretsmanager", config.services().secretsmanager().enabled(), true,
                        "secretsmanager", storageMode(config.storage().services().secretsmanager().mode(), config.storage().mode()),
                        config.storage().services().secretsmanager().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("secretsmanager."), Set.of("secretsmanager"), Set.of(), Set.of()),
                descriptor("apigatewayv2", "apigatewayv2", config.services().apigatewayv2().enabled(), true,
                        "apigatewayv2", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        // No credential scope: every SDK signs API Gateway v2 as apigateway, which the
                        // apigateway descriptor declares; REST /v2/apis routes by its resource class.
                        Set.of("AmazonApiGatewayV2."), Set.of(), Set.of(), Set.of()),
                descriptor("kinesis", "kinesis", config.services().kinesis().enabled(), true,
                        "kinesis", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON, ServiceProtocol.CBOR),
                        Set.of("Kinesis_20131202."), Set.of("kinesis"), Set.of(), Set.of()),
                descriptor("kinesisanalytics", "kinesisanalytics",
                        config.services().kinesisAnalytics().enabled(), true,
                        "kinesisanalytics", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("KinesisAnalytics_20180523."), Set.of("kinesisanalytics"), Set.of(), Set.of()),
                descriptor("kms", "kms", config.services().kms().enabled(), true,
                        "kms", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("TrentService."), Set.of("kms"), Set.of(), Set.of()),
                descriptor("cognito-idp", "cognito", config.services().cognito().enabled(), true,
                        "cognito", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON, ServiceProtocol.JSON, ServiceProtocol.QUERY),
                        Set.of("AWSCognitoIdentityProviderService."), Set.of("cognito-idp"), Set.of(),
                        Set.of(CognitoOAuthController.class, CognitoWellKnownController.class)),
                descriptor("states", "stepfunctions", config.services().stepfunctions().enabled(), true,
                        "stepfunctions", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON, ServiceProtocol.CBOR),
                        Set.of("AWSStepFunctions."), Set.of("states"), Set.of("SFN"), Set.of()),
                descriptor("swf", "swf", config.services().swf().enabled(), true,
                        "swf", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON, ServiceProtocol.PLAIN_JSON),
                        Set.of(SwfConstants.TARGET_PREFIX, SwfConstants.LEGACY_TARGET_PREFIX),
                        Set.of("swf"), Set.of(), Set.of()),
                descriptor("cloudformation", "cloudformation", config.services().cloudformation().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY),
                        Set.of(), Set.of("cloudformation"), Set.of(), Set.of()),
                descriptor("acm", "acm", config.services().acm().enabled(), true,
                        "acm", storageMode(config.storage().services().acm().mode(), config.storage().mode()),
                        config.storage().services().acm().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("CertificateManager."), Set.of("acm"), Set.of(), Set.of()),
                descriptor("athena", "athena", config.services().athena().enabled(), true,
                        "athena", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON, ServiceProtocol.REST_JSON),
                        Set.of("AmazonAthena."), Set.of("athena"), Set.of(), Set.of(AthenaRestController.class)),
                descriptor("glue", "glue", config.services().glue().enabled(), true,
                        "glue", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AWSGlue."), Set.of("glue"), Set.of(), Set.of(GlueIcebergController.class)),
                descriptor("firehose", "firehose", config.services().firehose().enabled(), true,
                        "firehose", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("Firehose_20150804."), Set.of("firehose"), Set.of(), Set.of()),
                descriptor("email", "ses", config.services().ses().enabled(), true,
                        "ses", config.storage().mode(), 5000L, AwsNamespaces.SES, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON, ServiceProtocol.QUERY),
                        // SES v2 signs as ses in every SDK, so sesv2 is not a credential scope.
                        Set.of(), Set.of("email", "ses"), Set.of(),
                        Set.of(SesAccountController.class, SesConfigurationSetController.class,
                                SesContactController.class, SesCvetController.class,
                                SesDedicatedIpController.class, SesExportJobController.class,
                                SesIdentityController.class,
                                SesInsightsController.class, SesMetricsController.class,
                                SesRecommendationController.class, SesReputationEntityController.class,
                                SesSendController.class,
                                SesSuppressionController.class, SesTagController.class,
                                SesTemplateController.class, SesImportJobController.class,
                                SesTenantController.class, SesMultiRegionEndpointController.class)),
                descriptor("es", "opensearch", config.services().opensearch().enabled(), true,
                        "opensearch", storageMode(config.storage().services().opensearch().mode(), config.storage().mode()),
                        config.storage().services().opensearch().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("es"), Set.of(),
                        Set.of(OpenSearchController.class, ElasticsearchController.class,
                                OpenSearchConnectionController.class, ElasticsearchConnectionController.class,
                                OpenSearchPackageController.class, ElasticsearchPackageController.class)),
                descriptor("ec2", "ec2", config.services().ec2().enabled(), true,
                        "ec2", storageMode(config.storage().services().ec2().mode(), config.storage().mode()),
                        5000L, AwsNamespaces.EC2, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY),
                        Set.of(), Set.of("ec2"), Set.of(), Set.of()),
                descriptor("ecs", "ecs", config.services().ecs().enabled(), true,
                        "ecs", storageMode(config.storage().services().ecs().mode(), config.storage().mode()),
                        config.storage().services().ecs().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AmazonEC2ContainerServiceV20141113."), Set.of("ecs"), Set.of(), Set.of()),
                descriptor("appconfig", "appconfig", config.services().appconfig().enabled(), true,
                        "appconfig", storageMode(config.storage().services().appconfig().mode(), config.storage().mode()),
                        config.storage().services().appconfig().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("appconfig"), Set.of(), Set.of(AppConfigController.class)),
                descriptor("appconfigdata", "appconfigdata", config.services().appconfigdata().enabled(), true,
                        "appconfigdata", storageMode(config.storage().services().appconfigdata().mode(), config.storage().mode()),
                        config.storage().services().appconfigdata().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("appconfigdata"), Set.of(), Set.of(AppConfigDataController.class)),
                descriptor("ecr", "ecr", config.services().ecr().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AmazonEC2ContainerRegistry_V20150921."), Set.of("ecr"), Set.of(), Set.of()),
                descriptor("resource-groups", "resource-groups", config.services().resourceGroups().enabled(), true,
                        "resource-groups", storageMode(config.storage().services().resourceGroups().mode(), config.storage().mode()),
                        config.storage().services().resourceGroups().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON), Set.of(), Set.of("resource-groups"), Set.of(),
                        Set.of(ResourceGroupsController.class)),
                descriptor("tagging", "tagging", config.services().tagging().enabled(), true,
                        "tagging", storageMode(config.storage().services().tagging().mode(), config.storage().mode()),
                        config.storage().services().tagging().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("ResourceGroupsTaggingAPI_20170126."), Set.of("tagging"), Set.of(), Set.of()),
                descriptor("bedrock", "bedrock", config.services().bedrock().enabled(), true,
                        "bedrock", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(),
                        // The control plane and bedrock-runtime both sign as "bedrock", and
                        // credential-scope registration is last-write-wins. bedrock-runtime
                        // already claims that scope; claiming it again here would move its
                        // enablement resolution onto this descriptor. Requests for these
                        // routes resolve through resourceClasses, which is checked first.
                        Set.of(), Set.of(),
                        Set.of(BedrockController.class)),
                descriptor("bedrock-runtime", "bedrock-runtime",
                        config.services().bedrockRuntime().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(),
                        // Register both signing names. boto3's service model declares
                        // signingName=bedrock for bedrock-runtime; register the endpoint
                        // id too as a safety net (catalog lookup is exact-match).
                        Set.of("bedrock", "bedrock-runtime"),
                        Set.of(),
                        Set.of(BedrockRuntimeController.class, ApplyGuardrailController.class)),
                descriptor("eks", "eks", config.services().eks().enabled(), true,
                        "eks", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("eks"), Set.of(), Set.of(EksController.class)),
                descriptor("mwaa", "mwaa", config.services().mwaa().enabled(), true,
                        "mwaa", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(),
                        // Register both the signing name and the endpoint id. botocore's service
                        // model declares signingName=airflow for mwaa (endpointPrefix=airflow too);
                        // register the "mwaa" config/external key as well as a safety net, same
                        // double-registration technique as bedrock-runtime/bedrock above.
                        Set.of("airflow", "mwaa"),
                        Set.of(),
                        Set.of(MwaaController.class)),
                descriptor("pipes", "pipes", config.services().pipes().enabled(), true,
                        "pipes", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("pipes"), Set.of(), Set.of(PipesController.class)),
                descriptor("bedrock-agentcore-control", "bedrock-agentcore-control",
                        config.services().bedrockAgentCoreControl().enabled(), true,
                        "bedrockagentcore", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("bedrock-agentcore"), Set.of(),
                        Set.of(BedrockAgentCoreControlController.class, BedrockAgentCoreIdentityController.class,
                                BedrockAgentCoreGatewayController.class, BedrockAgentCoreMemoryController.class,
                                BedrockAgentCoreToolsController.class, BedrockAgentCoreGatewayRuleController.class,
                                BedrockAgentCoreResourcePolicyController.class,
                                BedrockAgentCoreHarnessController.class)),
                descriptor("bedrock-agentcore", "bedrock-agentcore",
                        config.services().bedrockAgentCore().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of(), Set.of(),
                        Set.of(BedrockAgentCoreController.class, BedrockAgentCoreHarnessInvokeController.class)),
                descriptor("elasticloadbalancing", "elbv2", config.services().elbv2().enabled(), true,
                        "elbv2", config.storage().mode(), 5000L, AwsNamespaces.ELB_V2, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY),
                        Set.of(), Set.of("elasticloadbalancing"), Set.of(), Set.of()),
                // Classic (v1) ELB shares the elasticloadbalancing endpoint and credential scope
                // with ELBv2 above, so it claims neither here; AwsQueryController splits the two on
                // the request's Version parameter. Listed so the service and its config knob are
                // visible in status.
                descriptor("elb", "elb", config.services().elb().enabled(), true,
                        "elb", config.storage().mode(), 5000L, AwsNamespaces.ELB_CLASSIC, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY),
                        Set.of(), Set.of(), Set.of(), Set.of()),
                descriptor("codebuild", "codebuild", config.services().codebuild().enabled(), true,
                        "codebuild", storageMode(config.storage().services().codebuild().mode(), config.storage().mode()),
                        config.storage().services().codebuild().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("CodeBuild_20161006."), Set.of("codebuild"), Set.of(), Set.of()),
                descriptor("batch", "batch", config.services().batch().enabled(), true,
                        "batch", storageMode(config.storage().services().batch().mode(), config.storage().mode()),
                        config.storage().services().batch().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("batch"), Set.of(), Set.of(BatchController.class)),
                descriptor("sagemaker", "sagemaker", config.services().sagemaker().enabled(), true,
                        "sagemaker", storageMode(config.storage().services().sagemaker().mode(), config.storage().mode()),
                        config.storage().services().sagemaker().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON, ServiceProtocol.REST_JSON),
                        Set.of("SageMaker."), Set.of("sagemaker", "runtime.sagemaker"), Set.of(),
                        Set.of(SageMakerRuntimeController.class)),
                descriptor("codedeploy", "codedeploy", config.services().codedeploy().enabled(), true,
                        "codedeploy", storageMode(config.storage().services().codedeploy().mode(), config.storage().mode()),
                        config.storage().services().codedeploy().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("CodeDeploy_20141006."), Set.of("codedeploy"), Set.of(), Set.of()),
                descriptor("codepipeline", "codepipeline", config.services().codepipeline().enabled(), true,
                        "codepipeline",
                        storageMode(config.storage().services().codepipeline().mode(), config.storage().mode()),
                        config.storage().services().codepipeline().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("CodePipeline_20150709."), Set.of("codepipeline"), Set.of(), Set.of()),
                descriptor("servicequotas", "servicequotas", config.services().servicequotas().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("ServiceQuotasV20190624."), Set.of("servicequotas"), Set.of(), Set.of()),
                descriptor("ram", "ram", config.services().ram().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("ram"), Set.of(),
                        Set.of(RamController.class)),
                descriptor("config", "configservice", config.services().configservice().enabled(), true,
                        "config", storageMode(config.storage().services().config().mode(), config.storage().mode()),
                        config.storage().services().config().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("StarlingDoveService."), Set.of("config"), Set.of(), Set.of()),
                descriptor("cloudtrail", "cloudtrail", config.services().cloudtrail().enabled(), true,
                        "cloudtrail", storageMode(config.storage().services().cloudtrail().mode(), config.storage().mode()),
                        config.storage().services().cloudtrail().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("CloudTrail_20131101.",
                               "com.amazonaws.cloudtrail.v20131101.CloudTrail_20131101."),
                        Set.of("cloudtrail"), Set.of(), Set.of()),
                descriptor("lightsail", "lightsail", config.services().lightsail().enabled(), true,
                        "lightsail", storageMode(config.storage().services().lightsail().mode(), config.storage().mode()),
                        config.storage().services().lightsail().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("Lightsail_20161128."), Set.of("lightsail"), Set.of(), Set.of()),
                descriptor("cloudcontrol", "cloudcontrol", config.services().cloudcontrol().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("CloudApiService."), Set.of("cloudcontrolapi"), Set.of(), Set.of()),
                // SSO Admin (IAM Identity Center) signs with scope "sso"; its Smithy target
                // prefix is the AWS-internal codename SWBExternalService (cf. config's
                // StarlingDoveService above).
                descriptor("sso", "ssoadmin", config.services().ssoadmin().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON, ServiceProtocol.REST_JSON),
                        Set.of("SWBExternalService."), Set.of("sso", "awsssoportal"), Set.of(), Set.of(SsoPortalController.class)),
                descriptor("sso-oidc", "ssooidc", config.services().ssooidc().enabled(), true,
                        "ssooidc", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("sso-oauth"), Set.of(), Set.of(SsoOidcController.class)),
                descriptor("macie2", "macie2", config.services().macie2().enabled(), true,
                        "macie2", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON), Set.of(), Set.of("macie2"), Set.of(),
                        Set.of(MacieController.class, SecurityAdminController.class)),
                descriptor("kinesisvideo", "kinesisvideo", config.services().kinesisvideo().enabled(), true,
                        "kinesisvideo", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON), Set.of(), Set.of("kinesisvideo"), Set.of(),
                        Set.of(KinesisVideoController.class)),
                descriptor("observabilityadmin", "observabilityadmin",
                        config.services().observabilityadmin().enabled(), true, "observabilityadmin",
                        config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON), Set.of(), Set.of("observabilityadmin"), Set.of(),
                        Set.of(ObservabilityAdminController.class)),
                descriptor("account", "account", config.services().account().enabled(), true,
                        "account", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON), Set.of(), Set.of("account"), Set.of(), Set.of(AccountController.class)),
                descriptor("access-analyzer", "accessanalyzer", config.services().accessanalyzer().enabled(), true,
                        "accessanalyzer", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON), Set.of(), Set.of("access-analyzer"), Set.of(), Set.of(AccessAnalyzerController.class)),
                descriptor("identitystore", "identitystore", config.services().identitystore().enabled(), true,
                        "identitystore", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON), Set.of("AWSIdentityStore."), Set.of("identitystore"), Set.of(), Set.of()),
                descriptor("budgets", "budgets", config.services().budgets().enabled(), true,
                        "budgets", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON), Set.of("AWSBudgetServiceGateway."), Set.of("budgets"), Set.of(), Set.of()),
                descriptor("detective", "detective", config.services().detective().enabled(), true,
                        "detective", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON), Set.of(), Set.of("detective"), Set.of(), Set.of(DetectiveController.class)),
                descriptor("inspector2", "inspector2", config.services().inspector2().enabled(), true,
                        "inspector2", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON), Set.of(), Set.of("inspector2"), Set.of(), Set.of(Inspector2Controller.class)),
                descriptor("securityhub", "securityhub", config.services().securityhub().enabled(), true,
                        "securityhub", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON), Set.of(), Set.of("securityhub"), Set.of(),
                        Set.of(SecurityHubController.class, SecurityAdminController.class)),
                descriptor("autoscaling", "autoscaling", config.services().autoscaling().enabled(), true,
                        "autoscaling", config.storage().mode(), 5000L, AwsNamespaces.AUTOSCALING, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY),
                        Set.of(), Set.of("autoscaling"), Set.of(), Set.of()),
                descriptor("application-autoscaling", "applicationautoscaling",
                        config.services().applicationautoscaling().enabled(), true,
                        "applicationautoscaling", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AnyScaleFrontendService."), Set.of("application-autoscaling"),
                        Set.of(), Set.of()),
                descriptor("elasticbeanstalk", "elasticbeanstalk",
                        config.services().elasticbeanstalk().enabled(), true,
                        "elasticbeanstalk",
                        storageMode(config.storage().services().elasticbeanstalk().mode(), config.storage().mode()),
                        config.storage().services().elasticbeanstalk().flushIntervalMs(),
                        AwsNamespaces.ELASTIC_BEANSTALK, ServiceProtocol.QUERY,
                        protocols(ServiceProtocol.QUERY),
                        Set.of(), Set.of("elasticbeanstalk"), Set.of(), Set.of()),
                descriptor("backup", "backup", config.services().backup().enabled(), true,
                        "backup", storageMode(config.storage().services().backup().mode(), config.storage().mode()),
                        config.storage().services().backup().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("backup"), Set.of(),
                        Set.of(BackupController.class, BackupRestoreTestingController.class)),
                descriptor("resource-explorer-2", "resourceexplorer2",
                        config.services().resourceexplorer2().enabled(), true,
                        "resourceexplorer2",
                        storageMode(config.storage().services().resourceexplorer2().mode(), config.storage().mode()),
                        config.storage().services().resourceexplorer2().flushIntervalMs(),
                        null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("resource-explorer-2"), Set.of(),
                        Set.of(ResourceExplorer2Controller.class)),
                descriptor("fis", "fis", config.services().fis().enabled(), true,
                        "fis", storageMode(config.storage().services().fis().mode(), config.storage().mode()),
                        config.storage().services().fis().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("fis"), Set.of(), Set.of(FisController.class)),
                descriptor("ec2messages", "ec2messages", config.services().ssm().enabled(), false,
                        null, null, 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AmazonSSMMessageDeliveryService.", "EC2WindowsMessageDeliveryService."),
                        Set.of("ec2messages"), Set.of(), Set.of()),
                descriptor("ssmmessages", "ssmmessages", config.services().ssm().enabled(), false,
                        null, null, 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("ssmmessages"), Set.of(), Set.of()),
                descriptor("ec2-instance-connect", "ec2-instance-connect", config.services().ec2instanceconnect().enabled(), false,
                        null, null, 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AWSEC2InstanceConnectService."), Set.of("ec2-instance-connect"), Set.of(), Set.of()),
                descriptor("transfer", "transfer", config.services().transfer().enabled(), true,
                        "transfer", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("TransferService."), Set.of("transfer"), Set.of(), Set.of()),
                descriptor("route53", "route53", config.services().route53().enabled(), true,
                        "route53", config.storage().mode(), 5000L, AwsNamespaces.ROUTE53, ServiceProtocol.REST_XML,
                        protocols(ServiceProtocol.REST_XML),
                        Set.of(), Set.of("route53"), Set.of(), Set.of(Route53Controller.class)),
                descriptor("textract", "textract", config.services().textract().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("Textract."), Set.of("textract"), Set.of(), Set.of()),
                descriptor("comprehend", "comprehend", config.services().comprehend().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("Comprehend_20171127."), Set.of("comprehend"), Set.of(), Set.of()),
                descriptor("rekognition", "rekognition", config.services().rekognition().enabled(), true,
                        "rekognition", storageMode(config.storage().services().rekognition().mode(), config.storage().mode()),
                        config.storage().services().rekognition().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("RekognitionService."), Set.of("rekognition"), Set.of(), Set.of()),
                descriptor("pricing", "pricing", config.services().pricing().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AWSPriceListService."), Set.of("pricing", "api.pricing"), Set.of(), Set.of()),
                descriptor("transcribe", "transcribe", config.services().transcribe().enabled(), true,
                        "transcribe", storageMode(config.storage().services().transcribe().mode(), config.storage().mode()),
                        config.storage().services().transcribe().flushIntervalMs(), null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("Transcribe."), Set.of("transcribe"), Set.of(), Set.of()),
                descriptor("translate", "translate", config.services().translate().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AWSShineFrontendService_20170701."), Set.of("translate"), Set.of(), Set.of()),
                descriptor("ce", "ce", config.services().ce().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AWSInsightsIndexService."), Set.of("ce"), Set.of(), Set.of()),
                descriptor("cur", "cur", config.services().cur().enabled(), true,
                        "cur", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AWSOrigamiServiceGatewayService."), Set.of("cur"), Set.of(), Set.of()),
                descriptor("bcm-pricing-calculator", "bcmpricingcalculator",
                        config.services().bcmPricingCalculator().enabled(), true,
                        "bcmpricingcalculator", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AWSBCMPricingCalculator."), Set.of("bcm-pricing-calculator"), Set.of(), Set.of()),
                descriptor("timestream-influxdb", "timestreaminfluxdb",
                        config.services().timestreamInfluxdb().enabled(), true,
                        "timestreaminfluxdb", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AmazonTimestreamInfluxDB."), Set.of("timestream-influxdb"), Set.of(), Set.of()),
                descriptor("bcm-data-exports", "bcmdataexports", config.services().bcmDataExports().enabled(), true,
                        "bcmdataexports", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AWSBillingAndCostManagementDataExports."), Set.of("bcm-data-exports"), Set.of(), Set.of()),
                descriptor("oam", "oam", config.services().oam().enabled(), true,
                        "oam", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("oam"), Set.of(), Set.of(OamController.class)),
                descriptor("cloudfront", "cloudfront", config.services().cloudfront().enabled(), true,
                        "cloudfront", storageMode(config.storage().services().cloudfront().mode(), config.storage().mode()),
                        5000L, AwsNamespaces.CLOUDFRONT, ServiceProtocol.REST_XML,
                        protocols(ServiceProtocol.REST_XML),
                        Set.of(), Set.of("cloudfront"), Set.of(),
                        Set.of(CloudFrontController.class, CloudFrontServingController.class)),
                descriptor("cloudfront-keyvaluestore", "cloudfront-keyvaluestore",
                        config.services().cloudfront().enabled(), true,
                        null, null, 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("cloudfront-keyvaluestore"), Set.of(),
                        Set.of(CloudFrontKeyValueStoreController.class)),
                descriptor("appsync", "appsync", config.services().appsync().enabled(), true,
                        "appsync", storageMode(config.storage().services().appsync().mode(), config.storage().mode()),
                        config.storage().services().appsync().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("appsync"), Set.of(), Set.of(AppSyncController.class,
                                AppSyncExecutionController.class)),
                descriptor("s3vectors", "s3vectors", config.services().s3vectors().enabled(), true,
                        "s3vectors", storageMode(config.storage().services().s3vectors().mode(), config.storage().mode()),
                        config.storage().services().s3vectors().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("s3vectors"), Set.of(), Set.of(S3VectorsController.class)),
                descriptor("s3tables", "s3tables", config.services().s3tables().enabled(), true,
                        "s3tables", storageMode(config.storage().services().s3tables().mode(), config.storage().mode()),
                        config.storage().services().s3tables().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("s3tables"), Set.of(),
                        Set.of(S3TablesController.class, S3TablesIcebergController.class)),
                descriptor("iot", "iot", config.services().iot().enabled(), true,
                        "iot", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        // iot-jobs-data: the IoT Jobs Data Plane (GetPendingJobExecutions,
                        // DescribeJobExecution, StartNextPendingJobExecution, UpdateJobExecution)
                        // signs under its own name while IotController serves its /things/*/jobs routes,
                        // authorized under its own namespace, iotjobsdata
                        Set.of(), Set.of("iot", "execute-api", "iot-jobs-data"), Set.of(),
                        Set.of(IotController.class, IotDomainConfigurationController.class,
                                IotAuthorizerController.class, IotFleetIndexingController.class,
                                IotLoggingController.class, IotPackageController.class,
                                IotDynamicThingGroupController.class, IotJobTemplateController.class,
                                IotCommandController.class)),
                descriptor("iotdata", "iotdata", config.services().iotdata().enabled(), true,
                        "iot", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("iotdata"), Set.of(), Set.of(IotDataController.class)),
                descriptor("cloudhsmv2", "cloudhsmv2", config.services().cloudhsmv2().enabled(), true,
                        "cloudhsmv2", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("BaldrApiService."), Set.of("cloudhsm"), Set.of(), Set.of()),
                descriptor("organizations", "organizations", config.services().organizations().enabled(), true,
                        "organizations", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AWSOrganizationsV20161128."), Set.of("organizations"), Set.of(), Set.of()),
                descriptor("rum", "rum", config.services().rum().enabled(), true,
                        "rum", storageMode(config.storage().services().rum().mode(), config.storage().mode()),
                        config.storage().services().rum().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("rum"), Set.of(), Set.of(RumController.class)),
                descriptor("guardduty", "guardduty", config.services().guardduty().enabled(), true,
                        "guardduty",
                        storageMode(config.storage().services().guardduty().mode(), config.storage().mode()),
                        config.storage().services().guardduty().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("guardduty"), Set.of(),
                        Set.of(GuardDutyController.class, SecurityAdminController.class)),
                descriptor("route53resolver", "route53resolver", config.services().route53resolver().enabled(), true,
                        "route53resolver", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("Route53Resolver."), Set.of("route53resolver"), Set.of(), Set.of()),
                descriptor("connect", "connect", config.services().connect().enabled(), true,
                        "connect", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("connect"), Set.of(),
                        Set.of(ConnectController.class)),
                descriptor("app-integrations", "appintegrations",
                        config.services().appintegrations().enabled(), true,
                        "appintegrations", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("app-integrations"), Set.of(),
                        Set.of(AppIntegrationsController.class, AppIntegrationsApplicationsController.class)),
                descriptor("xray", "xray", config.services().xray().enabled(), true,
                        "xray", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("xray"), Set.of(), Set.of(XrayController.class, XraySettingsController.class)),
                descriptor("dlm", "dlm", config.services().dlm().enabled(), true,
                        "dlm", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("dlm"), Set.of(), Set.of(DlmController.class)),
                descriptor("signer", "signer", config.services().signer().enabled(), true,
                        "signer", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("signer"), Set.of(), Set.of(SignerController.class)),
                descriptor("rolesanywhere", "rolesanywhere", config.services().rolesanywhere().enabled(), true,
                        "rolesanywhere", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("rolesanywhere"), Set.of(), Set.of(RolesAnywhereController.class)),
                descriptor("amplify", "amplify", config.services().amplify().enabled(), true,
                        "amplify", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("amplify"), Set.of(),
                        Set.of(AmplifyController.class, AmplifySiteController.class)),
                descriptor("amplifybackend", "amplifybackend", config.services().amplifybackend().enabled(), true,
                        "amplifybackend", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("amplifybackend"), Set.of(), Set.of(AmplifyBackendController.class)),
                descriptor("amplifygen3", "amplifygen3", config.services().amplifygen3().enabled(), true,
                        "amplifygen3", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("amplifygen3"), Set.of(), Set.of(AmplifyGen3Controller.class)),
                descriptor("amplifyuibuilder", "amplifyuibuilder", config.services().amplifyuibuilder().enabled(), true,
                        "amplifyuibuilder", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("amplifyuibuilder"), Set.of(), Set.of(AmplifyUiBuilderController.class)),
                descriptor("imagebuilder", "imagebuilder", config.services().imagebuilder().enabled(), true,
                        "imagebuilder", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("imagebuilder"), Set.of(), Set.of(ImageBuilderController.class)),
                descriptor("cognito-identity", "cognitoidentity",
                        config.services().cognitoidentity().enabled(), true,
                        "cognitoidentity", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AWSCognitoIdentityService."), Set.of("cognito-identity"), Set.of(),
                        Set.of(CognitoIdentityWellKnownController.class)),
                descriptor("globalaccelerator", "globalaccelerator",
                        config.services().globalaccelerator().enabled(), true,
                        "globalaccelerator", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("GlobalAccelerator_V20180706."), Set.of("globalaccelerator"), Set.of(), Set.of()),
                // DataSync's Smithy service shape is FmrsService, so that is the target prefix
                // the SDK sends, not the service name.
                descriptor("datasync", "datasync", config.services().datasync().enabled(), true,
                        "datasync", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("FmrsService."), Set.of("datasync"), Set.of(), Set.of()),
                descriptor("network-firewall", "networkfirewall", config.services().networkfirewall().enabled(), true,
                        "networkfirewall", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("NetworkFirewall_20201112."), Set.of("network-firewall"), Set.of(), Set.of()),
                descriptor("servicecatalog", "servicecatalog", config.services().servicecatalog().enabled(), true,
                        "servicecatalog", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AWS242ServiceCatalogService."), Set.of("servicecatalog"), Set.of(), Set.of()),
                descriptor("controlcatalog", "controlcatalog", config.services().controlcatalog().enabled(), true,
                        "controlcatalog", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON), Set.of(), Set.of("controlcatalog"), Set.of(), Set.of(ControlCatalogController.class)),
                descriptor("controltower", "controltower", config.services().controltower().enabled(), true,
                        "controltower", storageMode(config.storage().services().controltower().mode(), config.storage().mode()),
                        config.storage().services().controltower().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("controltower"), Set.of(), Set.of(ControlTowerController.class, ControlTowerControlController.class)),
                descriptor("aps", "aps", config.services().aps().enabled(), true,
                        "aps", storageMode(config.storage().services().aps().mode(), config.storage().mode()),
                        config.storage().services().aps().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("aps"), Set.of(),
                        Set.of(ApsController.class, ApsDataPlaneController.class, ApsScraperController.class,
                                ApsAnomalyDetectorController.class, ApsAnomalyDetectorPreviewController.class)),
                descriptor("lakeformation", "lakeformation", config.services().lakeformation().enabled(), true,
                        "lakeformation",
                        storageMode(config.storage().services().lakeformation().mode(), config.storage().mode()),
                        config.storage().services().lakeformation().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("lakeformation"), Set.of(), Set.of(LakeFormationController.class)),
                descriptor("efs", "efs", config.services().efs().enabled(), true,
                        "efs",
                        storageMode(config.storage().services().efs().mode(), config.storage().mode()),
                        config.storage().services().efs().flushIntervalMs(), null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("elasticfilesystem"), Set.of(), Set.of(EfsController.class)),
                descriptor("codeguru-reviewer", "codegurureviewer",
                        config.services().codegurureviewer().enabled(), true,
                        "codegurureviewer", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("codeguru-reviewer"), Set.of(),
                        Set.of(CodeGuruReviewerController.class)),
                descriptor("codeartifact", "codeartifact", config.services().codeartifact().enabled(), true,
                        "codeartifact", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON),
                        Set.of(), Set.of("codeartifact"), Set.of(),
                        Set.of(CodeArtifactController.class,
                                CodeArtifactMavenController.class,
                                CodeArtifactPypiController.class)),
                descriptor("verifiedpermissions", "verifiedpermissions", config.services().verifiedpermissions().enabled(), true,
                        "verifiedpermissions", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("VerifiedPermissions."), Set.of("verifiedpermissions"), Set.of(), Set.of()),
                descriptor("quicksight", "quicksight", config.services().quicksight().enabled(), true,
                        "quicksight", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON), Set.of(), Set.of("quicksight"), Set.of(),
                        Set.of(QuickSightController.class, QuickSightEmbedController.class)),
                descriptor("marketplace", "marketplace", config.services().marketplace().enabled(), true,
                        "marketplace", config.storage().mode(), 5000L, null, ServiceProtocol.REST_JSON,
                        protocols(ServiceProtocol.REST_JSON, ServiceProtocol.JSON, ServiceProtocol.CBOR),
                        Set.of("AWSMPCommerceService_v20200301.", "AWSMPEntitlementService.", "AWSMPMeteringService."), Set.of("aws-marketplace"), Set.of("AWS Marketplace Entitlement Service"),
                        Set.of(MarketplaceCatalogController.class, MarketplaceDeploymentController.class, MarketplaceReportingController.class, MarketplaceDiscoveryController.class)),
                descriptor("dms", "dms", config.services().dms().enabled(), true,
                        "dms", config.storage().mode(), 5000L, null, ServiceProtocol.JSON,
                        protocols(ServiceProtocol.JSON),
                        Set.of("AmazonDMSv20160101."), Set.of("dms"), Set.of(), Set.of())
        ));
    }

    public Optional<ServiceDescriptor> byExternalKey(String externalKey) {
        return catalog.byExternalKey(externalKey);
    }

    public Optional<ServiceDescriptor> byStorageKey(String storageKey) {
        return catalog.byStorageKey(storageKey);
    }

    public Optional<ServiceDescriptor> byTarget(String target) {
        return catalog.byTarget(target);
    }

    public Optional<ServiceCatalog.TargetMatch> matchTarget(String target) {
        return catalog.matchTarget(target);
    }

    public Optional<ServiceCatalog.TargetMatch> matchPlainJsonTarget(String target) {
        return catalog.matchPlainJsonTarget(target);
    }

    public Optional<ServiceDescriptor> byCredentialScope(String credentialScope) {
        // IoT also accepts execute-api signatures, but its explicit REST routes identify IoT.
        // Without a matched service route, this signing scope belongs to API Gateway.
        if ("execute-api".equals(credentialScope)) {
            return catalog.byExternalKey("apigateway");
        }
        return catalog.byCredentialScope(credentialScope);
    }

    /** Whether the service the credential scope names answers in REST-XML, as Route 53 and CloudFront do. */
    public boolean servesRestXml(String credentialScope) {
        return credentialScope != null && byCredentialScope(credentialScope)
                .filter(descriptor -> descriptor.supportsProtocol(ServiceProtocol.REST_XML)).isPresent();
    }

    /**
     * The IAM namespace a request signed or routed under {@code credentialScope} is authorized under. IAM action
     * rules, resource ARNs and condition keys are all keyed by the namespace, and a scope that is none resolves to no
     * action, which the enforcement filter treats as ALLOW. The IoT data plane signs {@code iotdata} and is authorized
     * under {@code iot}, CloudWatch signs {@code monitoring}, and EventBridge V2's endpoint prefix, its catalog key, is
     * {@code eventsv2}: each name a client signs or is routed under that is no namespace is moved to the one the
     * Service Reference lists the client's operations under ({@link IamAuthorizedActions#namespaceOf}). A namespace is
     * never moved, so S3's {@code s3express} stays a namespace of its own, and S3 checks a request signed for it as
     * the route that serves it maps it.
     */
    public String canonicalCredentialScope(String credentialScope) {
        return IamAuthorizedActions.namespaceOf(credentialScope);
    }

    /**
     * The names a request {@code service} receives may be signed under: the scopes it registers, with the signing
     * name AWS publishes for one that is an endpoint prefix ({@link AwsPartitions#signingNames}), as AppConfig Data's
     * {@code appconfigdata} is signed {@code appconfig}. A service registers none where another one holds its signing
     * name, and then its name is the namespace of its key: {@code eventsv2} is signed {@code events}.
     */
    public Set<String> signingNames(ServiceDescriptor service) {
        if (service.credentialScopes().isEmpty()) {
            return Set.of(canonicalCredentialScope(service.externalKey()));
        }
        Set<String> names = new HashSet<>(service.credentialScopes());
        service.credentialScopes().forEach(scope -> names.addAll(AwsPartitions.signingNames(scope)));
        return names;
    }

    public Optional<ServiceDescriptor> byResourceClass(Class<?> resourceClass) {
        return catalog.byResourceClass(resourceClass);
    }

    public List<ServiceDescriptor> servicesOf(Class<?> resourceClass) {
        return catalog.servicesOf(resourceClass);
    }

    public Optional<ServiceDescriptor> byCborSdkServiceId(String serviceId) {
        return catalog.byCborSdkServiceId(serviceId);
    }

    public List<ServiceDescriptor> all() {
        return catalog.all();
    }

    public List<ServiceDescriptor> allStatusDescriptors() {
        return catalog.allStatusDescriptors();
    }

    @Override
    public List<StoredService> storedServices() {
        return all().stream()
                .filter(d -> d.enabled() && d.supportsStorage())
                .map(d -> new StoredService(d.storageKey(), d.storageMode()))
                .toList();
    }

    private static ServiceDescriptor descriptor(
            String externalKey,
            String configKey,
            boolean enabled,
            boolean includeInStatus,
            String storageKey,
            String storageMode,
            long storageFlushIntervalMs,
            String xmlNamespace,
            ServiceProtocol defaultProtocol,
            Set<ServiceProtocol> supportedProtocols,
            Set<String> targetPrefixes,
            Set<String> credentialScopes,
            Set<String> cborSdkServiceIds,
            Set<Class<?>> resourceClasses,
            String... jsonOnlyTargetPrefixes
    ) {
        Set<String> resolvedTargetPrefixes = new HashSet<>(targetPrefixes);
        resolvedTargetPrefixes.addAll(Set.of(jsonOnlyTargetPrefixes));
        return new ServiceDescriptor(
                externalKey,
                configKey,
                enabled,
                includeInStatus,
                storageKey,
                storageMode,
                storageFlushIntervalMs,
                xmlNamespace,
                defaultProtocol,
                Set.copyOf(supportedProtocols),
                Set.copyOf(resolvedTargetPrefixes),
                Set.copyOf(credentialScopes),
                Set.copyOf(cborSdkServiceIds),
                Set.copyOf(resourceClasses),
                Set.of(jsonOnlyTargetPrefixes)
        );
    }

    private static String storageMode(Optional<String> override, String globalMode) {
        return override.orElse(globalMode);
    }

    private static Set<ServiceProtocol> protocols(ServiceProtocol... protocols) {
        EnumSet<ServiceProtocol> values = EnumSet.noneOf(ServiceProtocol.class);
        values.addAll(Arrays.asList(protocols));
        return Set.copyOf(values);
    }
}
