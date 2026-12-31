# Services Overview

Floci emulates the AWS services listed below on a single port (`4566`). All services use the real AWS wire protocol, your existing AWS CLI commands and SDK clients work without modification.

This page is the canonical reference for supported service and operation counts. Some services expose separate control-plane and data-plane rows below. Other docs (and the README) should link here rather than duplicating the table.

## Smithy RPC v2 CBOR

Services with a JSON `X-Amz-Target` endpoint also accept Smithy RPC v2 CBOR at
`POST /service/{serviceName}/operation/{operation}`, with `Content-Type: application/cbor`
and `smithy-protocol: rpc-v2-cbor`. The service name is its target prefix without the final dot;
for example, CodeBuild uses `/service/CodeBuild_20161006/operation/ListProjects`. SDKs that
select this protocol use the same operations, accounts, regions, and IAM checks as JSON clients.

Modeled blobs use CBOR byte strings. Modeled timestamps use tag 1 with epoch seconds, including
members whose JSON form is an ISO date. An operation without an output shape returns no body or
content type. Event-stream operations retain AWS event-stream framing and encode each event payload
as CBOR, including modeled binary records and timestamps. The existing root-path, `X-Amz-Target`
legacy CBOR routes retain their own dialect;
its timestamp conventions do not change.

## Service Matrix

Operation counts are exact. For dispatch-table services (Query and JSON 1.1) each count reflects one case per AWS action in the handler. For REST-based services the count reflects distinct AWS SDK operations, collapsing routes where one JAX-RS handler fans out via query-string or header markers (e.g. `PUT /{bucket}/{key}` → `PutObject`, `PutObjectTagging`, `PutObjectAcl`, etc.). `make docs-check` checks every count against the handlers that serve it, except S3's, which is kept by hand because its handlers pick most operations by query string.

| Service | Endpoint | Protocol | Supported operations |
|---|---|---|---|
| [SSM](ssm.md) | `POST /` + `X-Amz-Target: AmazonSSM.*` / `AmazonSSMMessageDeliveryService.*`; Session Manager WebSockets | JSON 1.1 / WebSocket | 59 |
| [SQS](sqs.md) | `POST /` with `Action=` param | Query / JSON | 23 |
| [SNS](sns.md) | `POST /` with `Action=` param | Query / JSON | 40 |
| [S3](s3.md) | `/{bucket}/{key}` | REST XML | 60 |
| [S3 Vectors](s3vectors.md) | `POST /{OperationName}` | REST JSON | 21 |
| [S3 Tables](s3tables.md) | `/buckets`, `/namespaces/*`, `/tables/*`, `/tag/*` | REST JSON | 36 |
| [DynamoDB](dynamodb.md) | `POST /` + `X-Amz-Target: DynamoDB_20120810.*` | JSON 1.1 | 62 |
| [DynamoDB Streams](dynamodb.md#streams) | `POST /` + `X-Amz-Target: DynamoDBStreams_20120810.*` | JSON 1.1 | 4 |
| [Lambda](lambda.md) | `/2015-03-31/functions/...` + `/2025-12-01/durable-executions/...` | REST JSON | 76 |
| [Lambda MicroVMs](lambda-microvms.md) | `/2025-09-09/...` + `/2026-04-04/...` | REST JSON | 23 |
| [Lambda Web Functions](lambda-web-functions.md) | `/2025-03-07/web-functions/...` | REST JSON | 20 |
| [API Gateway v1](api-gateway.md) | `/restapis/...`, `/clientcertificates/...` | REST JSON | 113 |
| [API Gateway v2](api-gateway.md#v2) | `/v2/apis/...` | REST JSON | 71 (+ the data plane) |
| [IAM](iam.md) | `POST /` with `Action=` param | Query | 181 |
| [STS](sts.md) | `POST /` with `Action=` param | Query | 11 |
| [AWS Sign-In](iam.md#aws-sign-in-login-credentials) | `/v1/authorize`, `/v1/token` | REST JSON | 2 |
| [Organizations](organizations.md) | `POST /` + `X-Amz-Target: AWSOrganizationsV20161128.*` | JSON 1.1 | 56 |
| [Cognito](cognito.md) | `POST /` + `X-Amz-Target: AWSCognitoIdentityProviderService.*` | JSON 1.1 | 105 |
| [Cognito Identity](cognitoidentity.md) | `POST /` + `X-Amz-Target: AWSCognitoIdentityService.*` | JSON 1.1 | 23 |
| [Global Accelerator](globalaccelerator.md) | `POST /` + `X-Amz-Target: GlobalAccelerator_V20180706.*` | JSON 1.1 | 29 |
| [KMS](kms.md) | `POST /` + `X-Amz-Target: TrentService.*` | JSON 1.1 | 56 |
| [CloudHSM v2](cloudhsmv2.md) | `POST /` + `X-Amz-Target: BaldrApiService.*` | JSON 1.1 | 18 |
| [Kinesis](kinesis.md) | `POST /` + `X-Amz-Target: Kinesis_20131202.*` | JSON 1.1 | 35 |
| [Managed Service for Apache Flink](kinesisanalytics.md) | `POST /` + `X-Amz-Target: KinesisAnalytics_20180523.*` | JSON 1.1 | 22 |
| [Kinesis Video Streams](kinesisvideo.md) | `/createStream`, `/describeStream`, `/listStreams`, `/deleteStream` | REST JSON | 4 |
| [Payment Cryptography](payment-cryptography.md) | `POST /` + `X-Amz-Target: PaymentCryptographyControlPlane.*` | JSON 1.0 | 32 |
| [Payment Cryptography data plane](payment-cryptography-data.md) | `POST /keys/{KeyIdentifier}/encrypt` and the rest | REST JSON | 15 |
| [Secrets Manager](secrets-manager.md) | `POST /` + `X-Amz-Target: secretsmanager.*` | JSON 1.1 | 26 |
| [Step Functions](step-functions.md) | `POST /` + `X-Amz-Target: AmazonStatesService.*` | JSON 1.1 | 35 |
| [SWF](swf.md) | `POST /` + `X-Amz-Target: SimpleWorkflowService.*` | JSON 1.0 | 39 |
| [CloudFormation](cloudformation.md) | `POST /` with `Action=` param | Query | 37 |
| [Cloud Control API](cloudcontrol.md) | `POST /` + `X-Amz-Target: CloudApiService.*` | JSON 1.1 | 8 |
| [EventBridge](eventbridge.md) | `POST /` + `X-Amz-Target: AmazonEventBridge.*` | JSON 1.1 | 41 |
| [EventBridge V2](eventbridgev2.md) | `POST /service/AWSEventsV2/operation/*` | Smithy RPC v2 CBOR | 26 |
| [EventBridge Scheduler](scheduler.md) | `/schedules/*`, `/schedule-groups/*`, `/tags/*` | REST JSON | 12 |
| [EventBridge Pipes](pipes.md) | `/v1/pipes/*` | REST JSON | 10 |
| [CloudWatch OAM](oam.md) | REST paths such as `POST /CreateSink` and `POST /CreateLink` | REST JSON | 15 |
| [CloudWatch Observability Admin](observabilityadmin.md) | `POST /StartTelemetryEnrichment`, `POST /StopTelemetryEnrichment`, `POST /GetTelemetryEnrichmentStatus` | REST JSON | 3 |
| [CloudWatch Logs](cloudwatch.md) | `POST /` + `X-Amz-Target: Logs.*` | JSON 1.1 | 57 |
| [CloudWatch Metrics](cloudwatch.md#metrics) | `POST /` with `Action=` or JSON 1.1 | Query / JSON | 44 |
| [CloudWatch RUM](rum.md) | `/appmonitor`, `/appmonitor/{name}`, `/appmonitor/{name}/data`, `/appmonitor/{name}/policy`, `/appmonitors`, `/appmonitors/{id}/`, `/rummetrics/{name}/metrics`, `/rummetrics/{name}/metricsdestination`, `/tags/*` | REST JSON | 20 |
| [X-Ray](xray.md) | `/TraceSegments`, `/Traces`, `/TraceSummaries`, `/ServiceGraph`, `/TraceGraph`, `/Groups`, `/CreateGroup`, `/EncryptionConfig`, `/PutResourcePolicy`, `/GetSamplingRules`, `/CreateSamplingRule`, `/SamplingTargets`, `/TelemetryRecords`, `/TagResource`, `/UntagResource`, `/ListTagsForResource` | REST JSON | 24 |
| [GuardDuty](guardduty.md) | `/detector`, `/detector/{detectorId}`, `/detector/{detectorId}/admin`, `/admin/*`, `/tags/*` | REST JSON | 25 |
| [AWS Account Management](account.md) | `/putAlternateContact`, `/getAlternateContact`, `/deleteAlternateContact`, `/putContactInformation`, `/getContactInformation`, `/sendPhoneNumberVerification`, `/verifyPhoneNumber`, `/getAccountInformation`, `/putAccountName`, `/listRegions`, `/getRegionOptStatus`, `/enableRegion`, `/disableRegion`, `/getPrimaryEmail`, `/startPrimaryEmailUpdate`, `/acceptPrimaryEmailUpdate`, `/getPrimaryEmailUpdateStatus`, `/getGovCloudAccountInformation`, `/putMpaConfiguration`, `/getMpaConfiguration`, `/deleteMpaConfiguration` | REST JSON | 21 |
| [IAM Access Analyzer](access-analyzer.md) | `/analyzer`, `/analyzer/{name}`, `/analyzer/{name}/archive-rule`, `/policy/validation`, `/tags/{arn}` | REST JSON | 13 |
| [IAM Identity Center (SSO Admin)](ssoadmin.md) | `POST /` + `X-Amz-Target: SWBExternalService.*` | JSON 1.1 | 79 |
| [IAM Identity Center OIDC](ssooidc.md) | `/client/register`, `/device_authorization`, `/token`, `/token?aws_iam=t`, `/authorize`, `/device` | REST JSON | 4 |
| [IAM Identity Center Access Portal](ssoportal.md) | `/assignment/accounts`, `/assignment/roles`, `/federation/credentials`, `/logout` | REST JSON | 4 |
| [Identity Store](identitystore.md) | `POST /` + `X-Amz-Target: AWSIdentityStore.*` | JSON 1.1 | 22 |
| [Amazon Macie](macie2.md) | `/admin`, `/macie`, `/admin/configuration` | REST JSON | 8 |
| [Amazon Inspector](inspector2.md) | `/delegatedadminaccounts/*`, `/status/batch/get`, `/enable`, `/disable`, `/organizationconfiguration/*` | REST JSON | 8 |
| [Amazon Verified Permissions](verifiedpermissions.md) | `POST /` + `X-Amz-Target: VerifiedPermissions.*` | JSON 1.0 | 34 |
| [Security Hub](securityhub.md) | `/organization/*`, `/accounts`, `/findingAggregator/*`, `/configurationPolicy*`, `/standards*`, `/members*`, `/tags/*`, `/findings*`, `/insights*`, `/actionTargets*`, `/automationrules/*` | REST JSON | 48 |
| [Amazon Detective](detective.md) | `/orgs/*`, `/graphs/list`, `/graph`, `/graph/*`, `/tags/*` | REST JSON | 13 |
| [Amazon Connect](connect.md) | `/instance`, `/instance/{instanceId}/*`, `/tags/*` | REST JSON | 15 |
| [Amazon AppIntegrations](appintegrations.md) | `/eventIntegrations/*`, `/dataIntegrations/*`, `/applications/*`, `/tags/*` | REST JSON | 23 |
| [Amazon Data Lifecycle Manager](dlm.md) | `/policies`, `/policies/{policyId}`, `/tags/{resourceArn}` | REST JSON | 8 |
| [ElastiCache](elasticache.md) | `POST /` with `Action=` param + TCP proxy | Query + RESP | 39 |
| [MemoryDB](memorydb.md) | `POST /` + `X-Amz-Target: AmazonMemoryDB.*` + TCP proxy | JSON 1.1 + RESP | 23 |
| [Aurora DSQL](dsql.md) | `/cluster`, `/cluster/{identifier}`, `/cluster/{identifier}/policy` + TLS endpoint | REST JSON + wire | 9 |
| [RDS](rds.md) | `POST /` with `Action=` param + TCP proxy | Query + wire | 126 |
| [RDS Data API](rds-data.md) | `/Execute`, `/BatchExecute`, `/BeginTransaction`, `/CommitTransaction`, `/RollbackTransaction` | REST JSON | 5 |
| [Performance Insights](pi.md) | `POST /` + `X-Amz-Target: PerformanceInsightsv20180227.*` | JSON 1.1 | 6 |
| [Timestream for InfluxDB](timestream-influxdb.md) | `POST /` + `X-Amz-Target: AmazonTimestreamInfluxDB.*` + InfluxDB container | JSON 1.0 + InfluxDB HTTP | 24 |
| [MSK](msk.md) | `/v1/clusters/...`, `/api/v2/clusters/...` + Redpanda broker | REST JSON + Kafka | 25 |
| [Amazon MQ](amazonmq.md) | `/v1/brokers/...`, `/v1/configurations/...` + RabbitMQ broker | REST JSON + AMQP | 16 |
| [MWAA](mwaa.md) | `/` REST paths for environments + CLI/web proxy | REST JSON | 11 |
| [Athena](athena.md) | `/workgroups`, `/query-executions`, ..., or `POST /` + `X-Amz-Target: AmazonAthena.*` | REST JSON / JSON 1.1 | 35 |
| [Glue](glue.md) | `POST /` + `X-Amz-Target: AWSGlue.*` | JSON 1.1 | 145 |
| [Lake Formation](lakeformation.md) | `POST /<Action>` | REST JSON | 17 |
| [Neptune](neptune.md) | `POST /` with `Action=` param + Gremlin TCP proxy | Query + WebSocket | 14 |
| [DocumentDB](docdb.md) | `POST /` with `Action=` param + MongoDB container | Query + MongoDB wire | 17 |
| [DMS](dms.md) | `POST /` + `X-Amz-Target: AmazonDMSv20160101.*` | JSON 1.1 | 32 |
| [QuickSight](quicksight.md) | `/accounts/{AwsAccountId}/...` | REST JSON, metadata only | 26 |
| [Redshift](redshift.md) | `POST /` with `Action=` param + PostgreSQL container | Query + PostgreSQL wire (+ CFN) | 74 |
| [Redshift Data API](redshift-data.md) | `POST /` + `X-Amz-Target: RedshiftData.*` | JSON 1.1 | 12 |
| [Redshift Serverless](redshift-serverless.md) | `POST /` + `X-Amz-Target: RedshiftServerless.*` | JSON 1.1 | 58 |
| [EMR](emr.md) | `POST /` + `X-Amz-Target: ElasticMapReduce.*` | JSON 1.1 | 64 |
| [EMR on EKS](emr-containers.md) | `/virtualclusters/*`, `/jobtemplates/*`, `/securityconfigurations/*`, `/tags/*` | REST JSON | 25 |
| [EMR Serverless](emr-serverless.md) | `/applications/*`, `/tags/*` | REST JSON | 22 |
| [Data Firehose](firehose.md) | `POST /` + `X-Amz-Target: Firehose_20150804.*` | JSON 1.1 | 12 |
| [ECS](ecs.md) | `POST /` + `X-Amz-Target: AmazonEC2ContainerServiceV20141113.*` | JSON 1.1 | 59 |
| [EFS](efs.md) | `/2015-02-01/...` | REST JSON | 32 |
| [EC2](ec2.md) | `POST /` with `Action=` param | EC2 Query | 247 |
| [EC2 Instance Connect](ec2-instance-connect.md) | `POST /` + `X-Amz-Target: AWSEC2InstanceConnectService.*` | JSON 1.1 | 2 |
| [Lightsail](lightsail.md) | `POST /` + `X-Amz-Target: Lightsail_20161128.*` | JSON 1.1 | 79 (of 161 recognized; the rest answer `UnsupportedOperation`) |
| [ACM](acm.md) | `POST /` + `X-Amz-Target: CertificateManager.*` | JSON 1.1 | 21 |
| [ECR](ecr.md) | `POST /` + `X-Amz-Target: AmazonEC2ContainerRegistry_V20150921.*` (control plane) and `/v2/...` (data plane proxied to `registry:2`) | JSON 1.1 + OCI Distribution | 49 |
| [AWS Resource Groups](resource-groups.md) | `/groups`, `/groups-list`, `/get-group`, `/get-group-query`, `/delete-group`, `/group-resources`, `/list-group-resources`, `/update-group`, `/update-group-query`, `/get-group-configuration`, `/put-group-configuration`, `/ungroup-resources`, `/resources/*`, `/get-account-settings`, `/update-account-settings` | REST JSON | 18 |
| [Resource Groups Tagging API](resource-groups-tagging.md) | `POST /` + `X-Amz-Target: ResourceGroupsTaggingAPI_20170126.*` | JSON 1.1 | 9 |
| [Resource Explorer](resource-explorer.md) | `POST /{OperationName}`, rewritten to `/_re2/*` for the four paths S3 Vectors also claims | REST JSON | 32 |
| [SES](ses.md) | `POST /` with `Action=` param | Query | 70 |
| [SES v2](ses.md#v2) | `/v2/email/*` | REST JSON | 107 |
| [OpenSearch](opensearch.md) | `/2021-01-01/opensearch/...`, legacy `/2015-01-01/es/...` | REST JSON | 75 |
| [AppConfig](appconfig.md) | `/applications/...`, `/deploymentstrategies/...`, `/settings` | REST JSON | 35 |
| [AppConfigData](appconfig.md#data-plane) | `/configurationsessions`, `/configuration` | REST JSON | 2 |
| [AppSync](appsync.md) | `/v1/apis/...` | REST JSON | 58 |
| [Amazon Bedrock](bedrock.md) | `/guardrails`, `/guardrails/{guardrailIdentifier}`, `/foundation-models`, `/foundation-models/{modelIdentifier}`, `/inference-profiles`, `/inference-profiles/{inferenceProfileIdentifier}`, `/resource-policy`, `/resource-policy/{resourceArn}`, `/tagResource`, `/untagResource`, `/listTagsForResource`, `/enforcedGuardrailsConfiguration`, `/enforcedGuardrailsConfiguration/{configId}`, `/logging/modelinvocations` | REST JSON | 24 |
| [Bedrock Runtime](bedrock-runtime.md) | `/model/{modelId}/converse`, `/model/{modelId}/converse-stream`, `/model/{modelId}/invoke`, `/model/{modelId}/count-tokens` | REST JSON | 4 (`InvokeModelWithResponseStream` answers 501 except with the `cli` backend) |
| [Bedrock AgentCore Control](bedrock-agentcore.md) | `/runtimes/*`, `/gateways/*`, `/memories/*`, `/identities/*`, `/browsers*`, `/browser-profiles*`, `/code-interpreters*`, `/harnesses*`, `/resourcepolicy/*`, `/tags/{resourceArn}` | REST JSON | 71 (+ 3 tagging via shared `/tags/{arn}` route) |
| [Bedrock AgentCore](bedrock-agentcore.md#data-plane-invokeagentruntime) | `/runtimes/{agentRuntimeArn}/invocations` | REST JSON (binary payload) | 1 (canned-response stub) |
| [EKS](eks.md) | `/clusters`, `/clusters/{name}`, `/access-policies`, `/tags/{resourceArn}` | REST JSON | 39 |
| [ELB v2](elb.md) | `POST /` with `Action=` param | Query | 37 |
| [ELB Classic (v1)](elb-classic.md) | `POST /` with `Action=` and `Version=2012-06-01` | Query | 20 |
| [WAF v2](wafv2.md) | `POST /` + `X-Amz-Target: AWSWAF_20190729.*` | JSON 1.1 | 39 |
| [Auto Scaling](autoscaling.md) | `POST /` with `Action=` param | Query | 68 |
| [Application Auto Scaling](applicationautoscaling.md) | `POST /` + `X-Amz-Target: AnyScaleFrontendService.*` | JSON 1.1 | 14 |
| [Elastic Beanstalk](elastic-beanstalk.md) | `POST /` with `Action=` or `Operation=` param | Query | 22 |
| [CodeBuild](codebuild.md) | `POST /` + `X-Amz-Target: CodeBuild_20161006.*` | JSON 1.1 | 29 |
| [AWS Batch](batch.md) | `/v1/...` | REST JSON | 24 |
| [CodeDeploy](codedeploy.md) | `POST /` + `X-Amz-Target: CodeDeploy_20141006.*` | JSON 1.1 | 43 |
| [CodePipeline](codepipeline.md) | `POST /` + `X-Amz-Target: CodePipeline_20150709.*` | JSON 1.1 | 44 |
| [AWS Amplify](amplify.md) | `/apps`, `/webhooks`, `/artifacts`, `/tags/{resourceArn}` | REST JSON | 37 |
| [AWS Amplify Backend](amplifybackend.md) | `/backend`, `/s3Buckets` | REST JSON | 31 |
| [AWS Amplify Gen 3](amplifygen3.md) | `/apps`, `/domains`, `/source-uploads`, `/runtime`, `/violations`, `/network-connectors`, `/integration-types`, `/integration-configurations`, `/integration-connections`, `/git-connections`, `/branches`, `/tags/{resourceArn}` | REST JSON | 83 |
| [AWS Amplify UI Builder](amplifyuibuilder.md) | `/app/{appId}/environment/{environmentName}`, `/export/app`, `/tokens/{provider}`, `/tags/{resourceArn}` | REST JSON | 28 |
| [EC2 Image Builder](imagebuilder.md) | `/CreateInfrastructureConfiguration`, `/GetInfrastructureConfiguration`, `/ListInfrastructureConfigurations`, `/UpdateInfrastructureConfiguration`, `/DeleteInfrastructureConfiguration`, `/tags/{resourceArn}` | REST JSON | 10 |
| [AWS Signer](signer.md) | `/signing-profiles`, `/signing-jobs`, `/signing-platforms`, `/revocations` | REST JSON | 19 |
| [IAM Roles Anywhere](rolesanywhere.md) | `/trustanchors`, `/profiles`, `/crls`, `/subjects`, `/put-notifications-settings`, `/reset-notifications-settings` | REST JSON | 30 |
| [AWS Network Firewall](network-firewall.md) | `POST /` + `X-Amz-Target: NetworkFirewall_20201112.*` | JSON 1.0 | 37 |
| [AWS Service Catalog](service-catalog.md) | `POST /` + `X-Amz-Target: AWS242ServiceCatalogService.*` | JSON 1.1 | 90 |
| [Service Quotas](servicequotas.md) | `POST /` + `X-Amz-Target: ServiceQuotasV20190624.*` | JSON 1.1 | 26 |
| [AWS Budgets](budgets.md) | `POST /` + `X-Amz-Target: AWSBudgetServiceGateway.*` | JSON 1.1 | 28 |
| [AWS RAM](ram.md) | `POST /{operationname}` (lowercase), `DELETE /deleteresourceshare` | REST JSON | 16 |
| [Control Catalog](controlcatalog.md) | `/get-control`, `/list-controls`, `/domains`, `/objectives`, `/common-controls`, `/list-control-mappings` | REST JSON | 6 |
| [AWS Marketplace](marketplace.md) | Marketplace Catalog API | REST JSON | 70 |
| [Control Tower](controltower.md) | `/list-landingzones`, `/get-landingzone`, `/create-landingzone`, `/*-baseline*` | REST JSON | 28 |
| [Managed Prometheus (AMP)](managed-prometheus.md) | `/workspaces/*`, `/workspaces/*/rulegroupsnamespaces/*`, `/workspaces/*/alertmanager/definition`, `/workspaces/*/configuration`, `/workspaces/*/logging`, `/workspaces/*/logging/query`, `/workspaces/*/policy`, `/workspaces/*/anomalydetectors/*`, `/scrapers/*`, `/scrapers/*/logging-configuration`, `/scraperconfiguration`, `/tags/*`; Prometheus-compatible APIs at `/workspaces/*/api/v1/*` and `/workspaces/*/alertmanager/api/v2/*` (Cortex) and `/workspaces/*/anomalydetectors/preview` | REST JSON | 44 |
| [AWS Backup](backup.md) | `/backup-vaults/*`, `/logically-air-gapped-backup-vaults/*`, `/backup/plans/*`, `/backup-jobs/*`, `/audit/*`, `/restore-testing/*`, `/account-settings`, `/supported-resource-types` | REST JSON | 55 |
| [AWS FIS](fis.md) | `/experimentTemplates/*`, `/experiments/*`, `/actions/*`, `/targetResourceTypes/*`, `/safetyLevers/*`, `/tags/*` | REST JSON | 26 |
| [CodeGuru Reviewer](codegurureviewer.md) | `/associations`, `/associations/{associationArn}`, `/tags/*` | REST JSON | 7 |
| [CodeArtifact](codeartifact.md) | `/v1/domain*`, `/v1/repository*`, `/v1/package`, `/v1/package/version*`, `/v1/package-group*`, `/v1/list-associated-packages`, `/v1/get-associated-package-group`, `/v1/tag*`, `/v1/authorization-token`, `/codeartifact/maven/*`, `/codeartifact/npm/*`, `/codeartifact/pypi/*` | REST JSON | 48 |
| [CloudFront](cloudfront.md) | `/2020-05-31/distribution/*`, `/2020-05-31/cache-policy/*`, `/2020-05-31/function/*`, `/2020-05-31/key-value-store/*` | REST XML | 121 |
| [CloudFront KeyValueStore](cloudfront.md#key-value-stores) | `/key-value-stores/*` | REST JSON | 6 |
| [Route53](route53.md) | `/2013-04-01/hostedzone/*`, `/2013-04-01/healthcheck/*`, `/2013-04-01/change/*`, `/2013-04-01/delegationset/*`, `/2013-04-01/cidrcollection/*` | REST XML | 39 |
| [Route 53 Resolver](route53resolver.md) | `POST /` + `X-Amz-Target: Route53Resolver.*` | JSON 1.1 | 28 |
| [Amazon SageMaker](sagemaker.md) | `POST /` + `X-Amz-Target: SageMaker.*` | JSON 1.1 | 30 |
| [SageMaker Runtime](sagemaker.md#endpoint-hosting) | `/endpoints/{EndpointName}/invocations`, `/endpoints/{EndpointName}/invocations-response-stream`, `/endpoints/{EndpointName}/async-invocations` | REST (binary payload) | 3 |
| [Cloud Map](cloudmap.md) | `POST /` + `X-Amz-Target: Route53AutoNaming_v20170314.*` | JSON 1.1 | 30 |
| [AWS Config](config.md) | `POST /` + `X-Amz-Target: StarlingDoveService.*` | JSON 1.1 | 43 |
| [CloudTrail](cloudtrail.md) | `POST /` + `X-Amz-Target: com.amazonaws.cloudtrail.v20131101.CloudTrail_20131101.*` | JSON 1.1 | 15 |
| [Textract](textract.md) | `POST /` + `X-Amz-Target: Textract.*` | JSON 1.1 | 14 |
| [Comprehend](comprehend.md) | `POST /` + `X-Amz-Target: Comprehend_20171127.*` | JSON 1.1 | 5 |
| [Rekognition](rekognition.md) | `POST /` + `X-Amz-Target: RekognitionService.*` | JSON 1.1 | 22 |
| [Translate](translate.md) | `POST /` + `X-Amz-Target: AWSShineFrontendService_20170701.*` | JSON 1.1 | 10 |
| [Transcribe](transcribe.md) | `POST /` + `X-Amz-Target: Transcribe.*` | JSON 1.1 | 22 |
| [Pricing](pricing.md) | `POST /` + `X-Amz-Target: AWSPriceListService.*` | JSON 1.1 | 5 |
| [Cost Explorer](ce.md) | `POST /` + `X-Amz-Target: AWSInsightsIndexService.*` | JSON 1.1 | 28 |
| [Cost and Usage Reports](cur.md) | `POST /` + `X-Amz-Target: AWSOrigamiServiceGatewayService.*` | JSON 1.1 | 7 |
| [BCM Pricing Calculator](bcm-pricing-calculator.md) | `POST /` + `X-Amz-Target: AWSBCMPricingCalculator.*` | JSON 1.0 | 14 |
| [BCM Data Exports](bcm-data-exports.md) | `POST /` + `X-Amz-Target: AWSBillingAndCostManagementDataExports.*` | JSON 1.1 | 12 |
| [Transfer Family](transfer.md) | `POST /` + `X-Amz-Target: TransferService.*` | JSON 1.1 | 17 |
| [DataSync](datasync.md) | `POST /` + `X-Amz-Target: FmrsService.*` | JSON 1.1 | 53 |
| [IoT Core](iot.md) | `/things/...`, `/endpoint`, rules/policies REST paths | REST JSON | 114 |
| [IoT Data](iot.md#iot-data) | `/things/{thingName}/shadow`, MQTT topics | REST JSON | 11 |

**Lambda, ElastiCache, RDS, MSK, MWAA, ECS, EKS, and OpenSearch** spin up real Docker containers and support IAM authentication and SigV4 request signing, the same auth flow as production AWS. They are not the only ones: [Real Docker Integration](https://github.com/floci-io/floci#real-docker-integration) lists the other container-backed services with their default images. **RDS Data API** executes SQL against the local RDS containers through AWS-compatible REST JSON routes.

**ECR** proxies Docker Distribution traffic to a shared `registry:2` container so the stock `docker` client can push and pull image bytes against repositories returned by the AWS-shaped control plane. **EKS** (real mode) starts a k3s container per cluster and exposes the Kubernetes API server on a host port. **OpenSearch** (real mode) starts an `opensearchproject/opensearch` container per domain and exposes the data-plane REST API on a host port. **DocumentDB** starts a real `mongo` container per cluster and returns its host and port as the cluster endpoint, so any MongoDB driver can connect against the MongoDB-compatible wire protocol.

## Common Setup

Before calling any service, configure your AWS client to point to Floci:

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test
```

`AWS_ENDPOINT_URL` is the standard env var recognised by the AWS CLI v2 and AWS SDKs v2+, so no `--endpoint-url` flag is needed on each command.
