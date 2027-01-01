package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.amplifygen3.AmplifyGen3Service;
import io.floci.aws.services.amplifygen3.Gen3Domains;
import io.floci.aws.services.amplifygen3.Gen3Integrations;
import io.floci.aws.services.amplifygen3.Gen3NetworkConnectors;
import io.floci.aws.services.amplifyuibuilder.AmplifyUiBuilderService;
import io.floci.aws.services.apigateway.ApiGatewayClientCertificateService;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.appconfig.AppConfigService;
import io.floci.aws.services.applicationautoscaling.ApplicationAutoScalingService;
import io.floci.aws.services.appsync.AppSyncService;
import io.floci.aws.services.autoscaling.AutoScalingNotifications;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.backup.BackupService;
import io.floci.aws.services.batch.BatchService;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreControlService;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreMemoryService;
import io.floci.aws.services.cloudformation.provisioners.AcmCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AmplifyGen3CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AmplifyGen3ConnectCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AmplifyGen3DomainCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AmplifyUiBuilderCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayAccountCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayApiKeyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayClientCertificateCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayDocumentationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayDomainCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayGatewayResponseCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayRestApiCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayRoutingRuleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayUsagePlanCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayV2CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayV2DomainCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AppConfigCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AppSyncCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ApplicationAutoScalingCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AutoScalingGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AutoScalingLifecycleHookCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.AutoScalingScalingPolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BackupVaultCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BatchCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BedrockAgentCoreCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.BedrockCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CdkMetadataCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CfnDynamicReferences;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudFormationResourceRegistry;
import io.floci.aws.services.cloudformation.provisioners.CloudFrontCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudMapCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudTrailCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudWatchCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudWatchCompositeAlarmCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudWatchDashboardCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudWatchOTelEnrichmentCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudWatchResourceMetricsConfigurationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CodeBuildSourceCredentialCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CodeDeployCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CodeDeployDeploymentGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoIdentityProviderCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoResourceServerCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoUserPoolGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoUserPoolUserCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CognitoUserPoolUserToGroupAttachmentCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ConfigCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CustomResourceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.DsqlCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.DynamoDbCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2FlowLogCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2InstanceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2KeyPairCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2LaunchTemplateCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2NetworkAclCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2NetworkCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2SecurityGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2SecurityGroupRuleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2VpcCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2VpcEndpointCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2VpcGatewayAttachmentCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EcrCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EcrRegistryCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EcsCapacityCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EcsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EfsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EksCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ElastiCacheCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ElastiCacheServerlessCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ElbV2CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EmrCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EmrContainersCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EmrServerlessCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EmrStudioCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EventsArchiveCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EventsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EventsV2CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.EventsV2ResourcePolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.FirehoseCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.GuardDutyMalwareProtectionPlanCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamAccessKeyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamInstanceProfileCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamManagedPolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamPolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamRoleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamServiceLinkedRoleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamUserCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IotAuthorizerCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IotCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IotDomainConfigurationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.KinesisCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.KmsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaAddressingCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaCodeSigningConfigCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaEventInvokeConfigCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaEventSourceMappingCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaMicrovmsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaResourcePolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaVersionAliasCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LambdaWebCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LogsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LogsLogStreamCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.LogsMetricFilterCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.MwaaCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ObservabilityAdminTelemetryEnrichmentCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.OrganizationsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.PipesCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RdsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RedshiftClusterCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RedshiftEventSubscriptionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RedshiftIntegrationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RedshiftScheduledActionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.RedshiftServerlessCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Route53CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.S3CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.S3TablesCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.S3VectorsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SchedulerScheduleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SchedulerScheduleGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SecretTargetAttachmentCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SecretsManagerCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SesCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SesEventDestinationCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SesReceiptRuleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SignerCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SnsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SqsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SsmCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SsoInstanceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.StepFunctionsActivityCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.StepFunctionsAliasCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.StepFunctionsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.StepFunctionsVersionCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.TransferCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.VerifiedPermissionsCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.WafV2CfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.WaitConditionCfnProvisioner;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudmap.CloudMapService;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsMetricFilterService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.OTelEnrichmentService;
import io.floci.aws.services.cloudwatch.metrics.ResourceMetricsConfigurationService;
import io.floci.aws.services.codebuild.CodeBuildService;
import io.floci.aws.services.codedeploy.CodeDeployService;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.configservice.AwsConfigService;
import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.dsql.DsqlService;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.dynamodb.backend.NativeDynamoDbBackend;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.FlowLogService;
import io.floci.aws.services.ecr.EcrJsonHandler;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.container.HostVolumePolicy;
import io.floci.aws.services.efs.EfsService;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.elasticache.ElastiCacheMemcachedService;
import io.floci.aws.services.elasticache.ElastiCacheServerlessService;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.emr.EmrHandler;
import io.floci.aws.services.emr.EmrService;
import io.floci.aws.services.emr.EmrStudioService;
import io.floci.aws.services.emrcontainers.EmrContainersService;
import io.floci.aws.services.emrserverless.EmrServerlessJobRunService;
import io.floci.aws.services.emrserverless.EmrServerlessService;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.guardduty.GuardDutyService;
import io.floci.aws.services.iam.CreatedServiceLinkedRoles;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iot.IotAuthorizerService;
import io.floci.aws.services.iot.IotDomainConfigurationService;
import io.floci.aws.services.iot.IotService;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.lambda.LambdaCodeSigningConfigService;
import io.floci.aws.services.lambda.LambdaLayerService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambdamicrovms.LambdaMicrovmsService;
import io.floci.aws.services.lambdaweb.LambdaWebService;
import io.floci.aws.services.mwaa.MwaaService;
import io.floci.aws.services.observabilityadmin.ObservabilityAdminService;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.pipes.PipesService;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.redshift.RedshiftDynamoDbZeroEtlConsumer;
import io.floci.aws.services.redshift.RedshiftScheduledActionService;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3tables.S3TablesService;
import io.floci.aws.services.s3vectors.S3VectorsAccessLogs;
import io.floci.aws.services.s3vectors.S3VectorsService;
import io.floci.aws.services.scheduler.SchedulerService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ses.SesConfigurationSetService;
import io.floci.aws.services.ses.SesIdentityService;
import io.floci.aws.services.ses.SesReceiptRuleService;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.signer.SignerService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.services.transfer.TransferService;
import io.floci.aws.services.verifiedpermissions.VerifiedPermissionsService;
import io.floci.aws.services.wafv2.WafV2Service;
import org.mockito.Mockito;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.mockito.Mockito.mock;

/**
 * Builds {@link CfnResourceDispatcher} for tests without a wall of positional nulls.
 *
 * <p>The provisioner takes one constructor argument per service it still provisions, so every test
 * that built it directly had to pass 30-plus {@code null}s in the right order, and every argument
 * added or removed edited all of them. Naming only what a test actually uses keeps the intent
 * visible and, more importantly, makes the arity a one-file change: as types migrate to per-service
 * provisioners their arguments fall away, and only this class needs updating.
 *
 * <p>Tests exercising a type that has already migrated must register its provisioner with
 * {@link Builder#provisioners} rather than leaving the registry empty. With an empty registry a
 * migrated type reaches the provisioner's default arm and is stubbed with a fake ARN and
 * CREATE_COMPLETE, so the test passes while provisioning nothing.
 */
final class CfnProvisionerFixture {

    private CfnProvisionerFixture() {
    }

    /** The template engine a provisioner test hands to {@code provision}: fixed account and stack, no outputs. */
    static CloudFormationTemplateEngine engine(ObjectMapper mapper, String region, Map<String, Boolean> conditions) {
        return new CloudFormationTemplateEngine("000000000000", region, "test-stack", "stack/id",
                Map.of(), Map.of(), Map.of(), conditions, Map.of(), mapper,
                (Function<String, String>) name -> null);
    }

    static Builder builder() {
        return new Builder();
    }

    static final class Builder {

        private SignerService signerService;
        private S3Service s3Service;
        private S3VectorsService s3VectorsService;
        private S3TablesService s3TablesService;
        private SnsService snsService;
        private SesService sesService;
        private SesConfigurationSetService sesConfigurationSetService;
        private SesReceiptRuleService sesReceiptRuleService;
        private SesIdentityService sesIdentityService;
        private DynamoDbService dynamoDbService;
        private LambdaService lambdaService;
        private LambdaCodeSigningConfigService lambdaCodeSigningConfigService;
        private AppSyncService appSyncService;
        private AppConfigService appConfigService;
        private IamService iamService;
        private SsmService ssmService;
        private KmsService kmsService;
        private VerifiedPermissionsService verifiedPermissionsService;
        private SecretsManagerService secretsManagerService;
        private EventBridgeService eventBridgeService;
        private ApiGatewayService apiGatewayService;
        private ApiGatewayV2Service apiGatewayV2Service;
        private ApplicationAutoScalingService applicationAutoScalingService;
        private EcrService ecrService;
        private PipesService pipesService;
        private CognitoService cognitoService;
        private LambdaLayerService lambdaLayerService;
        private ObjectMapper objectMapper;
        private CustomResourceResponseStore customResourceResponseStore;
        private ContainerReachableEndpoint reachableEndpoint;
        private WaitConditionSignals waitConditionSignals;
        private EcsService ecsService;
        private EfsService efsService;
        private ElbV2Service elbV2Service;
        private StepFunctionsService stepFunctionsService;
        private BatchService batchService;
        private Ec2Service ec2Service;
        private RdsService rdsService;
        private EksService eksService;
        private CloudWatchLogsService logsService;
        private KinesisService kinesisService;
        private CloudWatchMetricsService cloudWatchMetricsService;
        private AutoScalingService autoScalingService;
        private AcmService acmService;
        private FirehoseService firehoseService;
        private DocDbService docDbService;
        private CloudFrontService cloudFrontService;
        private Route53Service route53Service;
        private CloudTrailService cloudTrailService;
        private SchedulerService schedulerService;
        private CodeDeployService codeDeployService;
        private EmrService emrService;
        private EmrHandler emrHandler;
        private EmrStudioService emrStudioService;
        private EmrContainersService emrContainersService;
        private EmrServerlessService emrServerlessService;
        private EmrServerlessJobRunService emrServerlessJobRunService;
        private TransferService transferService;
        // Services that back a provisioner without being a constructor argument of the
        // dispatcher. They exist only so inferredProvisioners() can wire their provisioner.
        private FlowLogService flowLogService;
        private CloudWatchDashboardsService cloudWatchDashboardsService;
        private OTelEnrichmentService otelEnrichmentService;
        private ResourceMetricsConfigurationService resourceMetricsConfigurationService;
        private ObservabilityAdminService observabilityAdminService;
        private CloudWatchLogsMetricFilterService logsMetricFilterService;
        private IotAuthorizerService iotAuthorizerService;
        private IotDomainConfigurationService iotDomainConfigurationService;
        private IotService iotService;
        private LambdaMicrovmsService lambdaMicrovmsService;
        private LambdaWebService lambdaWebService;
        private AwsConfigService awsConfigService;
        private OrganizationsService organizationsService;
        private SqsService sqsService;
        private DsqlService dsqlService;
        private SsoAdminService ssoAdminService;
        private WafV2Service wafV2Service;
        private BackupService backupService;
        private ElastiCacheService elastiCacheService;
        private ElastiCacheMemcachedService elastiCacheMemcachedService;
        private ElastiCacheServerlessService elastiCacheServerlessService;
        private AmplifyGen3Service amplifyGen3Service;
        private Gen3Domains gen3Domains;
        private Gen3NetworkConnectors gen3NetworkConnectors;
        private Gen3Integrations gen3Integrations;
        private AmplifyUiBuilderService amplifyUiBuilderService;
        private MwaaService mwaaService;
        private RedshiftService redshiftService;
        private RedshiftServerlessService redshiftServerlessService;
        private RedshiftScheduledActionService redshiftScheduledActionService;
        private CloudMapService cloudMapService;
        private CodeBuildService codeBuildService;
        private EventBridgeV2Service eventBridgeV2Service;
        private GuardDutyService guardDutyService;
        private BedrockService bedrockService;
        private BedrockAgentCoreControlService bedrockAgentCoreControlService;
        private BedrockAgentCoreMemoryService bedrockAgentCoreMemoryService;
        private CloudFormationResourceRegistry resourceRegistry;
        private boolean registryChosenByTest;
        private CfnDynamicReferences dynamicReferences;
        private EmulatorConfig config;

        private Builder() {
            this.objectMapper = JacksonConfig.jsonMapper();
        }

        /**
         * Registers an explicit provisioner set, replacing the ones inferred from the named
         * services. Needed only for a provisioner this fixture cannot build itself, such as one
         * taking collaborators beyond a single service.
         */
        public Builder provisioners(CfnResourceProvisioner... provisioners) {
            this.resourceRegistry = new CloudFormationResourceRegistry(Arrays.asList(provisioners));
            this.registryChosenByTest = true;
            return this;
        }

        /**
         * The provisioners inferred from the services this test named, not everything CDI would
         * discover: a service the test did not name contributes nothing here.
         *
         * <p>Inferring these is what keeps a test honest across a migration. A test that names a
         * service and provisions one of its types used to keep passing when that type moved to a
         * provisioner: the empty registry sent it to the dispatcher's stub arm, which reports
         * CREATE_COMPLETE with a synthetic id, so the assertions ran against nothing. Wiring the
         * provisioner from the service means the test follows the type instead.
         *
         * <p>Covers every provisioner that takes a single service. The two that take more
         * ({@code CodeBuildCfnProvisioner}, {@code CodePipelineCfnProvisioner}) must be passed to
         * {@link Builder#provisioners} explicitly. {@code CfnProvisionerFixtureTest} fails if a new
         * provisioner is neither wired here nor listed as an exemption there, so this cannot fall
         * behind silently.
         */
        private List<CfnResourceProvisioner> inferredProvisioners() {
            ensureDynamicReferences();
            List<CfnResourceProvisioner> discovered = new ArrayList<>();
            discovered.add(new CdkMetadataCfnProvisioner());
            if (signerService != null) {
                discovered.add(new SignerCfnProvisioner(signerService));
            }
            if (stepFunctionsService != null) {
                discovered.add(new StepFunctionsCfnProvisioner(stepFunctionsService, s3Service, objectMapper));
                discovered.add(new StepFunctionsActivityCfnProvisioner(stepFunctionsService));
                discovered.add(new StepFunctionsAliasCfnProvisioner(stepFunctionsService));
                discovered.add(new StepFunctionsVersionCfnProvisioner(stepFunctionsService));
            }
            if (lambdaService != null) {
                discovered.add(new LambdaCfnProvisioner(lambdaService, lambdaLayerService, s3Service, config));
            }
            if (customResourceResponseStore != null) {
                discovered.add(new CustomResourceCfnProvisioner(lambdaService, objectMapper,
                        customResourceResponseStore, reachableEndpoint));
            }
            if (waitConditionSignals != null) {
                discovered.add(new WaitConditionCfnProvisioner(waitConditionSignals, reachableEndpoint, objectMapper));
            }
            if (s3VectorsService != null) {
                discovered.add(new S3VectorsCfnProvisioner(s3VectorsService,
                        Mockito.mock(S3VectorsAccessLogs.class)));
            }
            if (s3TablesService != null) {
                discovered.add(new S3TablesCfnProvisioner(s3TablesService));
            }
            if (s3Service != null) {
                discovered.add(new S3CfnProvisioner(s3Service));
            }
            if (snsService != null) {
                discovered.add(new SnsCfnProvisioner(snsService));
            }
            if (sesService != null && sesIdentityService != null && sesConfigurationSetService != null) {
                discovered.add(new SesCfnProvisioner(sesService, sesIdentityService, sesConfigurationSetService));
            }
            if (sesConfigurationSetService != null) {
                discovered.add(new SesEventDestinationCfnProvisioner(sesConfigurationSetService));
            }
            if (sesReceiptRuleService != null && sesIdentityService != null) {
                discovered.add(new SesReceiptRuleCfnProvisioner(sesReceiptRuleService, sesIdentityService));
            }
            if (dynamoDbService != null) {
                NativeDynamoDbBackend backend = new NativeDynamoDbBackend(null, null, null, dynamoDbService, null, null, objectMapper);
                discovered.add(new DynamoDbCfnProvisioner(new DynamoDbFacade(backend, backend,
                        new RegionResolver("us-east-1", "000000000000")),
                        Mockito.mock(CreatedServiceLinkedRoles.class)));
            }
            if (ssmService != null) {
                discovered.add(new SsmCfnProvisioner(ssmService));
            }
            if (kmsService != null) {
                discovered.add(new KmsCfnProvisioner(kmsService));
            }
            if (verifiedPermissionsService != null) {
                discovered.add(new VerifiedPermissionsCfnProvisioner(verifiedPermissionsService));
            }
            if (ecrService != null) {
                discovered.add(new EcrCfnProvisioner(ecrService));
                discovered.add(new EcrRegistryCfnProvisioner(Mockito.mock(EcrJsonHandler.class), ecrService));
            }
            if (pipesService != null) {
                discovered.add(new PipesCfnProvisioner(pipesService, objectMapper));
            }
            if (cognitoService != null) {
                discovered.add(new CognitoCfnProvisioner(cognitoService));
                discovered.add(new CognitoIdentityProviderCfnProvisioner(cognitoService));
                discovered.add(new CognitoResourceServerCfnProvisioner(cognitoService));
                discovered.add(new CognitoUserPoolGroupCfnProvisioner(cognitoService));
                discovered.add(new CognitoUserPoolUserCfnProvisioner(cognitoService));
                discovered.add(new CognitoUserPoolUserToGroupAttachmentCfnProvisioner(cognitoService));
            }
            if (cloudFrontService != null) {
                discovered.add(new CloudFrontCfnProvisioner(cloudFrontService));
            }
            if (firehoseService != null) {
                discovered.add(new FirehoseCfnProvisioner(firehoseService));
            }
            if (logsService != null) {
                discovered.add(new LogsCfnProvisioner(logsService));
                discovered.add(new LogsLogStreamCfnProvisioner(logsService));
            }
            if (logsMetricFilterService != null) {
                discovered.add(new LogsMetricFilterCfnProvisioner(logsMetricFilterService));
            }
            if (kinesisService != null) {
                discovered.add(new KinesisCfnProvisioner(kinesisService));
            }
            if (cloudWatchMetricsService != null) {
                discovered.add(new CloudWatchCfnProvisioner(cloudWatchMetricsService));
                discovered.add(new CloudWatchCompositeAlarmCfnProvisioner(cloudWatchMetricsService));
            }
            if (cloudWatchDashboardsService != null) {
                discovered.add(new CloudWatchDashboardCfnProvisioner(cloudWatchDashboardsService));
            }
            if (otelEnrichmentService != null) {
                discovered.add(new CloudWatchOTelEnrichmentCfnProvisioner(otelEnrichmentService));
            }
            if (resourceMetricsConfigurationService != null) {
                discovered.add(new CloudWatchResourceMetricsConfigurationCfnProvisioner(
                        resourceMetricsConfigurationService));
            }
            if (observabilityAdminService != null) {
                discovered.add(new ObservabilityAdminTelemetryEnrichmentCfnProvisioner(observabilityAdminService));
            }
            if (iamService != null) {
                discovered.add(new IamRoleCfnProvisioner(iamService));
                discovered.add(new IamServiceLinkedRoleCfnProvisioner(iamService));
                discovered.add(new IamUserCfnProvisioner(iamService));
                discovered.add(new IamAccessKeyCfnProvisioner(iamService));
                discovered.add(new IamInstanceProfileCfnProvisioner(iamService));
                discovered.add(new IamPolicyCfnProvisioner(iamService));
                discovered.add(new IamManagedPolicyCfnProvisioner(iamService));
            }
            if (eksService != null) {
                discovered.add(new EksCfnProvisioner(eksService));
            }
            if (elbV2Service != null) {
                discovered.add(new ElbV2CfnProvisioner(elbV2Service));
            }
            if (ecsService != null) {
                discovered.add(new EcsCapacityCfnProvisioner(ecsService));
                discovered.add(new EcsCfnProvisioner(ecsService, new EcsJsonHandler(ecsService,
                        objectMapper, Mockito.mock(HostVolumePolicy.class))));
            }
            if (efsService != null) {
                discovered.add(new EfsCfnProvisioner(efsService));
            }
            if (apiGatewayService != null) {
                discovered.add(new ApiGatewayAccountCfnProvisioner(apiGatewayService));
                discovered.add(new ApiGatewayApiKeyCfnProvisioner(apiGatewayService));
                discovered.add(new ApiGatewayClientCertificateCfnProvisioner(apiGatewayService,
                        Mockito.mock(ApiGatewayClientCertificateService.class)));
                discovered.add(new ApiGatewayDocumentationCfnProvisioner(apiGatewayService));
                discovered.add(new ApiGatewayUsagePlanCfnProvisioner(apiGatewayService));
                discovered.add(new ApiGatewayDomainCfnProvisioner(apiGatewayService));
                discovered.add(new ApiGatewayRoutingRuleCfnProvisioner(apiGatewayService));
                discovered.add(new ApiGatewayV2DomainCfnProvisioner(apiGatewayService));
                discovered.add(new ApiGatewayGatewayResponseCfnProvisioner(apiGatewayService));
                discovered.add(new ApiGatewayRestApiCfnProvisioner(apiGatewayService, s3Service, objectMapper));
            }
            if (applicationAutoScalingService != null) {
                discovered.add(new ApplicationAutoScalingCfnProvisioner(applicationAutoScalingService, objectMapper));
            }
            if (apiGatewayV2Service != null) {
                discovered.add(new ApiGatewayV2CfnProvisioner(apiGatewayV2Service, s3Service, objectMapper));
            }
            if (autoScalingService != null) {
                discovered.add(new AutoScalingGroupCfnProvisioner(autoScalingService,
                        mock(AutoScalingNotifications.class)));
                discovered.add(new AutoScalingLifecycleHookCfnProvisioner(autoScalingService));
                discovered.add(new AutoScalingScalingPolicyCfnProvisioner(autoScalingService));
            }
            if (acmService != null) {
                discovered.add(new AcmCfnProvisioner(acmService));
            }
            if (appSyncService != null) {
                discovered.add(new AppSyncCfnProvisioner(appSyncService));
            }
            if (appConfigService != null) {
                discovered.add(new AppConfigCfnProvisioner(appConfigService));
            }
            if (lambdaService != null) {
                discovered.add(new LambdaAddressingCfnProvisioner(lambdaService));
                discovered.add(new LambdaEventInvokeConfigCfnProvisioner(lambdaService));
                discovered.add(new LambdaResourcePolicyCfnProvisioner(lambdaService));
                discovered.add(new LambdaVersionAliasCfnProvisioner(lambdaService));
                discovered.add(new LambdaEventSourceMappingCfnProvisioner(lambdaService));
                if (lambdaCodeSigningConfigService != null) {
                    discovered.add(new LambdaCodeSigningConfigCfnProvisioner(lambdaCodeSigningConfigService,
                            lambdaService));
                }
            }
            if (flowLogService != null) {
                discovered.add(new Ec2FlowLogCfnProvisioner(flowLogService, ec2Service));
            }
            if (iotAuthorizerService != null) {
                discovered.add(new IotAuthorizerCfnProvisioner(iotAuthorizerService));
            }
            if (iotDomainConfigurationService != null) {
                discovered.add(new IotDomainConfigurationCfnProvisioner(iotDomainConfigurationService));
            }
            if (iotService != null) {
                discovered.add(new IotCfnProvisioner(iotService));
            }
            if (lambdaMicrovmsService != null) {
                discovered.add(new LambdaMicrovmsCfnProvisioner(lambdaMicrovmsService));
            }
            if (lambdaWebService != null) {
                discovered.add(new LambdaWebCfnProvisioner(lambdaWebService));
            }
            if (awsConfigService != null) {
                discovered.add(new ConfigCfnProvisioner(awsConfigService));
            }
            if (organizationsService != null) {
                discovered.add(new OrganizationsCfnProvisioner(organizationsService));
            }
            if (dsqlService != null) {
                discovered.add(new DsqlCfnProvisioner(dsqlService));
            }
            if (ssoAdminService != null) {
                discovered.add(new SsoInstanceCfnProvisioner(ssoAdminService,
                        new RegionResolver("us-east-1", "000000000000")));
            }
            if (sqsService != null) {
                discovered.add(new SqsCfnProvisioner(sqsService));
            }
            if (backupService != null) {
                discovered.add(new BackupVaultCfnProvisioner(backupService));
            }
            if (eventBridgeService != null) {
                discovered.add(new EventsCfnProvisioner(eventBridgeService));
                discovered.add(new EventsArchiveCfnProvisioner(eventBridgeService));
            }
            if (batchService != null) {
                discovered.add(new BatchCfnProvisioner(batchService));
            }
            if (rdsService != null) {
                discovered.add(new RdsCfnProvisioner(rdsService, dynamicReferences));
            }
            if (secretsManagerService != null) {
                discovered.add(new SecretsManagerCfnProvisioner(secretsManagerService));
                discovered.add(new SecretTargetAttachmentCfnProvisioner(
                        secretsManagerService, rdsService, docDbService, objectMapper));
            }
            if (wafV2Service != null) {
                discovered.add(new WafV2CfnProvisioner(wafV2Service));
            }
            if (ec2Service != null) {
                discovered.add(new Ec2VpcCfnProvisioner(ec2Service));
                discovered.add(new Ec2VpcEndpointCfnProvisioner(ec2Service));
                discovered.add(new Ec2VpcGatewayAttachmentCfnProvisioner(ec2Service));
                discovered.add(new Ec2NetworkAclCfnProvisioner(ec2Service));
                discovered.add(new Ec2SecurityGroupCfnProvisioner(ec2Service));
                discovered.add(new Ec2SecurityGroupRuleCfnProvisioner(ec2Service));
                discovered.add(new Ec2InstanceCfnProvisioner(ec2Service));
                discovered.add(new Ec2LaunchTemplateCfnProvisioner(ec2Service));
                discovered.add(new Ec2NetworkCfnProvisioner(ec2Service));
            }
            if (ec2Service != null && ssmService != null) {
                discovered.add(new Ec2KeyPairCfnProvisioner(ec2Service, ssmService));
            }
            if (route53Service != null) {
                discovered.add(new Route53CfnProvisioner(route53Service));
            }
            if (cloudTrailService != null) {
                discovered.add(new CloudTrailCfnProvisioner(cloudTrailService));
            }
            if (schedulerService != null) {
                discovered.add(new SchedulerScheduleGroupCfnProvisioner(schedulerService));
                discovered.add(new SchedulerScheduleCfnProvisioner(schedulerService));
            }
            if (codeDeployService != null) {
                discovered.add(new CodeDeployCfnProvisioner(codeDeployService));
                discovered.add(new CodeDeployDeploymentGroupCfnProvisioner(codeDeployService));
            }
            if (emrService != null && emrHandler != null) {
                discovered.add(new EmrCfnProvisioner(emrService, emrHandler));
            }
            if (emrStudioService != null) {
                discovered.add(new EmrStudioCfnProvisioner(emrStudioService));
            }
            if (emrContainersService != null) {
                discovered.add(new EmrContainersCfnProvisioner(emrContainersService));
            }
            if (emrServerlessService != null && emrServerlessJobRunService != null) {
                discovered.add(new EmrServerlessCfnProvisioner(emrServerlessService, emrServerlessJobRunService));
            }
            if (transferService != null) {
                discovered.add(new TransferCfnProvisioner(transferService));
            }
            if (elastiCacheService != null && elastiCacheMemcachedService != null) {
                discovered.add(new ElastiCacheCfnProvisioner(elastiCacheService, elastiCacheMemcachedService));
            }
            if (elastiCacheServerlessService != null) {
                discovered.add(new ElastiCacheServerlessCfnProvisioner(elastiCacheServerlessService));
            }
            if (amplifyGen3Service != null && config != null) {
                discovered.add(new AmplifyGen3CfnProvisioner(amplifyGen3Service, config));
            }
            if (gen3NetworkConnectors != null) {
                discovered.add(new AmplifyGen3ConnectCfnProvisioner(amplifyGen3Service, gen3NetworkConnectors,
                        gen3Integrations, config));
            }
            if (gen3Domains != null) {
                discovered.add(new AmplifyGen3DomainCfnProvisioner(gen3Domains, amplifyGen3Service, config));
            }
            if (amplifyUiBuilderService != null && config != null) {
                discovered.add(new AmplifyUiBuilderCfnProvisioner(amplifyUiBuilderService, config));
            }
            if (mwaaService != null) {
                discovered.add(new MwaaCfnProvisioner(mwaaService));
            }
            if (redshiftService != null) {
                discovered.add(new RedshiftClusterCfnProvisioner(redshiftService));
                discovered.add(new RedshiftEventSubscriptionCfnProvisioner(redshiftService));
                discovered.add(new RedshiftIntegrationCfnProvisioner(redshiftService,
                        Mockito.mock(RedshiftDynamoDbZeroEtlConsumer.class)));
            }
            if (redshiftScheduledActionService != null) {
                discovered.add(new RedshiftScheduledActionCfnProvisioner(redshiftScheduledActionService));
            }
            if (redshiftServerlessService != null) {
                discovered.add(new RedshiftServerlessCfnProvisioner(redshiftServerlessService));
            }
            if (codeBuildService != null) {
                discovered.add(new CodeBuildSourceCredentialCfnProvisioner(codeBuildService));
            }
            if (cloudMapService != null) {
                discovered.add(new CloudMapCfnProvisioner(cloudMapService));
            }
            if (eventBridgeV2Service != null) {
                discovered.add(new EventsV2CfnProvisioner(eventBridgeV2Service));
                discovered.add(new EventsV2ResourcePolicyCfnProvisioner(eventBridgeV2Service));
            }
            if (guardDutyService != null) {
                discovered.add(new GuardDutyMalwareProtectionPlanCfnProvisioner(guardDutyService));
            }
            if (bedrockService != null) {
                discovered.add(new BedrockCfnProvisioner(bedrockService));
            }
            if (bedrockAgentCoreControlService != null && bedrockAgentCoreMemoryService != null) {
                discovered.add(new BedrockAgentCoreCfnProvisioner(bedrockAgentCoreControlService,
                        bedrockAgentCoreMemoryService));
            }
            return discovered;
        }

        public Builder s3Vectors(S3VectorsService v) {
            this.s3VectorsService = v;
            return this;
        }

        public Builder s3Tables(S3TablesService v) {
            this.s3TablesService = v;
            return this;
        }

        public Builder signer(SignerService v) {
            this.signerService = v;
            return this;
        }

        public Builder s3(S3Service v) {
            this.s3Service = v;
            return this;
        }

        public Builder sns(SnsService v) {
            this.snsService = v;
            return this;
        }

        public Builder ses(SesService v) {
            this.sesService = v;
            return this;
        }

        public Builder sesConfigurationSets(SesConfigurationSetService v) {
            this.sesConfigurationSetService = v;
            return this;
        }

        public Builder sesIdentity(SesIdentityService v) {
            this.sesIdentityService = v;
            return this;
        }

        public Builder sesReceiptRules(SesReceiptRuleService v) {
            this.sesReceiptRuleService = v;
            return this;
        }

        public Builder dynamoDb(DynamoDbService v) {
            this.dynamoDbService = v;
            return this;
        }

        public Builder lambda(LambdaService v) {
            this.lambdaService = v;
            return this;
        }

        public Builder lambdaCodeSigningConfig(LambdaCodeSigningConfigService v) {
            this.lambdaCodeSigningConfigService = v;
            return this;
        }

        public Builder appSync(AppSyncService v) {
            this.appSyncService = v;
            return this;
        }

        public Builder appConfig(AppConfigService v) {
            this.appConfigService = v;
            return this;
        }

        public Builder iam(IamService v) {
            this.iamService = v;
            return this;
        }

        public Builder ssm(SsmService v) {
            this.ssmService = v;
            return this;
        }

        public Builder kms(KmsService v) {
            this.kmsService = v;
            return this;
        }

        public Builder verifiedPermissions(VerifiedPermissionsService v) {
            this.verifiedPermissionsService = v;
            return this;
        }

        public Builder secretsManager(SecretsManagerService v) {
            this.secretsManagerService = v;
            return this;
        }

        public Builder eventBridge(EventBridgeService v) {
            this.eventBridgeService = v;
            return this;
        }

        public Builder apiGateway(ApiGatewayService v) {
            this.apiGatewayService = v;
            return this;
        }

        public Builder applicationAutoScaling(ApplicationAutoScalingService v) {
            this.applicationAutoScalingService = v;
            return this;
        }

        public Builder apiGatewayV2(ApiGatewayV2Service v) {
            this.apiGatewayV2Service = v;
            return this;
        }

        public Builder ecr(EcrService v) {
            this.ecrService = v;
            return this;
        }

        public Builder pipes(PipesService v) {
            this.pipesService = v;
            return this;
        }

        public Builder cognito(CognitoService v) {
            this.cognitoService = v;
            return this;
        }

        public Builder lambdaLayer(LambdaLayerService v) {
            this.lambdaLayerService = v;
            return this;
        }

        public Builder objectMapper(ObjectMapper v) {
            this.objectMapper = v;
            return this;
        }

        public Builder customResourceResponseStore(CustomResourceResponseStore v) {
            this.customResourceResponseStore = v;
            return this;
        }

        public Builder reachableEndpoint(ContainerReachableEndpoint v) {
            this.reachableEndpoint = v;
            return this;
        }

        public Builder waitConditionSignals(WaitConditionSignals v) {
            this.waitConditionSignals = v;
            return this;
        }

        public Builder ecs(EcsService v) {
            this.ecsService = v;
            return this;
        }

        public Builder efs(EfsService v) {
            this.efsService = v;
            return this;
        }

        public Builder elbV2(ElbV2Service v) {
            this.elbV2Service = v;
            return this;
        }

        public Builder stepFunctions(StepFunctionsService v) {
            this.stepFunctionsService = v;
            return this;
        }

        public Builder batch(BatchService v) {
            this.batchService = v;
            return this;
        }

        public Builder ec2(Ec2Service v) {
            this.ec2Service = v;
            return this;
        }

        public Builder rds(RdsService v) {
            this.rdsService = v;
            return this;
        }

        public Builder route53(Route53Service v) {
            this.route53Service = v;
            return this;
        }

        public Builder cloudTrail(CloudTrailService v) {
            this.cloudTrailService = v;
            return this;
        }

        public Builder scheduler(SchedulerService v) {
            this.schedulerService = v;
            return this;
        }

        public Builder codeDeploy(CodeDeployService v) {
            this.codeDeployService = v;
            return this;
        }

        public Builder emr(EmrService v) {
            this.emrService = v;
            return this;
        }

        public Builder emrHandler(EmrHandler v) {
            this.emrHandler = v;
            return this;
        }

        public Builder emrStudio(EmrStudioService v) {
            this.emrStudioService = v;
            return this;
        }

        public Builder emrContainers(EmrContainersService v) {
            this.emrContainersService = v;
            return this;
        }

        public Builder emrServerless(EmrServerlessService v) {
            this.emrServerlessService = v;
            return this;
        }

        public Builder emrServerlessJobRuns(EmrServerlessJobRunService v) {
            this.emrServerlessJobRunService = v;
            return this;
        }

        public Builder transfer(TransferService v) {
            this.transferService = v;
            return this;
        }

        public Builder eks(EksService v) {
            this.eksService = v;
            return this;
        }

        public Builder logs(CloudWatchLogsService v) {
            this.logsService = v;
            return this;
        }

        public Builder kinesis(KinesisService v) {
            this.kinesisService = v;
            return this;
        }

        public Builder cloudWatchMetrics(CloudWatchMetricsService v) {
            this.cloudWatchMetricsService = v;
            return this;
        }

        public Builder autoScaling(AutoScalingService v) {
            this.autoScalingService = v;
            return this;
        }

        public Builder acm(AcmService v) {
            this.acmService = v;
            return this;
        }

        public Builder firehose(FirehoseService v) {
            this.firehoseService = v;
            return this;
        }

        public Builder docDb(DocDbService v) {
            this.docDbService = v;
            return this;
        }

        public Builder cloudFront(CloudFrontService v) {
            this.cloudFrontService = v;
            return this;
        }

        public Builder flowLog(FlowLogService v) {
            this.flowLogService = v;
            return this;
        }

        public Builder cloudWatchDashboards(CloudWatchDashboardsService v) {
            this.cloudWatchDashboardsService = v;
            return this;
        }

        public Builder otelEnrichment(OTelEnrichmentService v) {
            this.otelEnrichmentService = v;
            return this;
        }

        public Builder resourceMetricsConfigurations(ResourceMetricsConfigurationService v) {
            this.resourceMetricsConfigurationService = v;
            return this;
        }

        public Builder observabilityAdmin(ObservabilityAdminService v) {
            this.observabilityAdminService = v;
            return this;
        }

        public Builder logsMetricFilters(CloudWatchLogsMetricFilterService v) {
            this.logsMetricFilterService = v;
            return this;
        }

        public Builder iotAuthorizer(IotAuthorizerService v) {
            this.iotAuthorizerService = v;
            return this;
        }

        public Builder iotDomainConfiguration(IotDomainConfigurationService v) {
            this.iotDomainConfigurationService = v;
            return this;
        }

        public Builder iot(IotService v) {
            this.iotService = v;
            return this;
        }

        public Builder lambdaMicrovms(LambdaMicrovmsService v) {
            this.lambdaMicrovmsService = v;
            return this;
        }

        public Builder lambdaWeb(LambdaWebService v) {
            this.lambdaWebService = v;
            return this;
        }

        public Builder awsConfig(AwsConfigService v) {
            this.awsConfigService = v;
            return this;
        }

        public Builder organizations(OrganizationsService v) {
            this.organizationsService = v;
            return this;
        }

        public Builder dsql(DsqlService v) {
            this.dsqlService = v;
            return this;
        }

        public Builder ssoAdmin(SsoAdminService v) {
            this.ssoAdminService = v;
            return this;
        }

        public Builder sqs(SqsService v) {
            this.sqsService = v;
            return this;
        }

        public Builder wafV2(WafV2Service v) {
            this.wafV2Service = v;
            return this;
        }

        public Builder backup(BackupService v) {
            this.backupService = v;
            return this;
        }

        /** The cache cluster provisioner needs both engines' services; name this and elastiCacheMemcached. */
        public Builder elastiCache(ElastiCacheService s) {
            this.elastiCacheService = s;
            return this;
        }

        public Builder elastiCacheMemcached(ElastiCacheMemcachedService s) {
            this.elastiCacheMemcachedService = s;
            return this;
        }

        public Builder elastiCacheServerless(ElastiCacheServerlessService s) {
            this.elastiCacheServerlessService = s;
            return this;
        }

        public Builder amplifyGen3Service(AmplifyGen3Service s) {
            this.amplifyGen3Service = s;
            return this;
        }

        public Builder gen3NetworkConnectors(Gen3NetworkConnectors s) {
            this.gen3NetworkConnectors = s;
            return this;
        }

        public Builder gen3Integrations(Gen3Integrations s) {
            this.gen3Integrations = s;
            return this;
        }

        public Builder gen3Domains(Gen3Domains s) {
            this.gen3Domains = s;
            return this;
        }

        public Builder amplifyUiBuilderService(AmplifyUiBuilderService s) {
            this.amplifyUiBuilderService = s;
            return this;
        }

        public Builder mwaaService(MwaaService s) {
            this.mwaaService = s;
            return this;
        }

        public Builder redshiftService(RedshiftService s) {
            this.redshiftService = s;
            return this;
        }

        public Builder redshift(RedshiftService s) {
            return redshiftService(s);
        }

        public Builder redshiftScheduledActionService(RedshiftScheduledActionService s) {
            this.redshiftScheduledActionService = s;
            return this;
        }

        public Builder redshiftServerlessService(RedshiftServerlessService s) {
            this.redshiftServerlessService = s;
            return this;
        }

        public Builder codeBuild(CodeBuildService v) {
            this.codeBuildService = v;
            return this;
        }

        public Builder cloudMap(CloudMapService v) {
            this.cloudMapService = v;
            return this;
        }

        public Builder eventBridgeV2(EventBridgeV2Service v) {
            this.eventBridgeV2Service = v;
            return this;
        }

        public Builder guardDuty(GuardDutyService v) {
            this.guardDutyService = v;
            return this;
        }

        public Builder bedrock(BedrockService v) {
            this.bedrockService = v;
            return this;
        }

        public Builder bedrockAgentCoreControl(BedrockAgentCoreControlService v) {
            this.bedrockAgentCoreControlService = v;
            return this;
        }

        public Builder bedrockAgentCoreMemory(BedrockAgentCoreMemoryService v) {
            this.bedrockAgentCoreMemoryService = v;
            return this;
        }

        public Builder registry(CloudFormationResourceRegistry v) {
            this.resourceRegistry = v;
            this.registryChosenByTest = true;
            return this;
        }

        public Builder dynamicReferences(CfnDynamicReferences v) {
            this.dynamicReferences = v;
            return this;
        }

        public Builder config(EmulatorConfig v) {
            this.config = v;
            return this;
        }

        /**
         * Wires {@link CfnDynamicReferences} from the services already named, the way CDI does in
         * production, so a test resolving {{@code resolve:ssm:...}} does not have to know that
         * resolution moved out of the provisioner.
         *
         * <p>Called before the registry is built, not only from {@link #build()}: RdsCfnProvisioner
         * takes it as a constructor argument, so inferring the provisioners needs it in hand.
         */
        private void ensureDynamicReferences() {
            if (dynamicReferences == null) {
                dynamicReferences = new CfnDynamicReferences(
                        secretsManagerService, ssmService, objectMapper);
            }
        }

        /** The registry {@link #build()} would use: explicit if the test chose one, else inferred. */
        CloudFormationResourceRegistry buildRegistry() {
            return registryChosenByTest
                    ? resourceRegistry
                    : new CloudFormationResourceRegistry(inferredProvisioners());
        }

        public CfnResourceDispatcher build() {
            if (!registryChosenByTest) {
                resourceRegistry = buildRegistry();
            }
            ensureDynamicReferences();
            return new CfnResourceDispatcher(
                    objectMapper,
                    resourceRegistry,
                    dynamicReferences,
                    config);
        }
    }
}
