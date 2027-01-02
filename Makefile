# Floci repo tasks.
#
# Action-table docs: docs/services/*.md "Supported Actions" tables are generated
# from handler source. See tools/docs/.
#
# Service-matrix docs: docs/services/index.md's Service Matrix table is checked
# against ResolvedServiceCatalog.java so a registered service can't ship undocumented.
#
# Partition literals: hardcoded arn:aws: prefixes, amazonaws.com hosts and hosted-zone
# ids in src/main are inventoried against tools/partition/baseline.tsv so the
# commercial-partition assumption can only shrink. See tools/partition/.
#
# AWS partition data: src/main/resources/aws/partitions.json is generated from botocore's
# published partition metadata (plus two CDK region rules) by tools/aws/regen_partitions.py.
# src/main/resources/aws/dynamodb-request-shapes.json is generated from botocore's DynamoDB
# model by tools/aws/regen_dynamodb_shapes.py.
# src/main/resources/aws/dynamodbstreams-request-shapes.json is generated from botocore's DynamoDB Streams
# model by tools/aws/regen_dynamodbstreams_shapes.py.
# src/main/resources/aws/elasticbeanstalk-request-shapes.json, the Elastic Beanstalk request constraints of the
# configuration template, tag, version and lifecycle operations, is generated from botocore's Elastic Beanstalk model
# by tools/aws/regen_elasticbeanstalk_shapes.py.
# src/main/resources/aws/redshift-serverless-request-shapes.json is generated from botocore's Redshift
# Serverless model by tools/aws/regen_redshift_serverless_shapes.py.
# API Gateway integration types come from the public service model via tools/aws/regen_apigateway_types.py.
# src/main/resources/aws/sesv2-request-shapes.json is generated from botocore's SES v2 model
# by tools/aws/regen_sesv2_shapes.py.
# src/main/resources/aws/sesv2-multi-region-endpoint-request-shapes.json, the constraints of the multi-region endpoint
# operations, is generated from the same model by tools/aws/regen_sesv2_multi_region_endpoint_shapes.py.
# src/main/resources/aws/apigateway-request-shapes.json is generated from botocore's API Gateway
# model by tools/aws/regen_apigateway_shapes.py.
# src/main/resources/aws/ecs-request-shapes.json is generated from botocore's ECS model
# by tools/aws/regen_ecs_shapes.py.
# src/main/resources/aws/eks-request-shapes.json is generated from botocore's EKS model
# by tools/aws/regen_eks_shapes.py.
# src/main/resources/aws/backup-request-shapes.json is generated from botocore's Backup model
# by tools/aws/regen_backup_shapes.py.
# src/main/resources/aws/codebuild-request-shapes.json is generated from botocore's CodeBuild model
# by tools/aws/regen_codebuild_shapes.py.
# src/main/resources/aws/codebuild-request-constraints.json, the constraints of its webhook, resource policy, build
# deletion, cache and visibility operations, is generated from the same model by
# tools/aws/regen_codebuild_constraint_shapes.py.
# src/main/resources/aws/ssm-request-shapes.json, secretsmanager-request-shapes.json and
# memorydb-request-shapes.json are generated from botocore's Systems Manager, Secrets Manager and MemoryDB
# models by tools/aws/regen_ssm_shapes.py, regen_secretsmanager_shapes.py and regen_memorydb_shapes.py, the first
# with the tags of a session the user guide gives, which tools/aws/fetch_ssm_conditions.py vendors.
# src/main/resources/aws/organizations-request-shapes.json is generated from botocore's Organizations
# model by tools/aws/regen_organizations_shapes.py.
# src/main/resources/aws/ecr-request-shapes.json, the ECR request constraints, is generated
# from botocore's ECR model by tools/aws/regen_ecr_shapes.py.
# src/main/resources/aws/kms-request-shapes.json, the KMS request shapes, the key members KMS
# refuses an alias in, the values it takes in a parameter, the quota each operation meets, the
# key policy of an AWS managed key and the attestation document a request carries, is generated
# from botocore's KMS model, the API reference sentences tools/aws/fetch_kms_parameter_windows.py
# vendors, the developer guide's resource quotas tools/aws/fetch_kms_resource_quotas.py vendors,
# its AWS managed key statement tools/aws/fetch_kms_conditions.py vendors and the attestation
# document tools/aws/fetch_kms_attestation.py vendors by tools/aws/regen_kms_shapes.py.
# src/main/resources/aws/codeartifact-request-shapes.json, the constraints of the CodeArtifact requests
# Floci reads the values of and the values CodeArtifact takes in a parameter, is generated from
# botocore's CodeArtifact model and the user guide sentences
# tools/aws/fetch_codeartifact_token_lifetimes.py vendors by tools/aws/regen_codeartifact_shapes.py.
# Athena request constraints for every operation are generated from botocore's Athena model
# by tools/aws/regen_athena_shapes.py.
# src/main/resources/aws/amp-request-shapes.json, the Amazon Managed Service for Prometheus request constraints for
# every operation, is generated from botocore's amp model by tools/aws/regen_amp_shapes.py.
# src/main/resources/aws/cognito-request-shapes.json, the Cognito user pools request constraints of the operations it
# lists, is generated from botocore's cognito-idp model by tools/aws/regen_cognito_shapes.py.
# src/main/resources/aws/cur-request-shapes.json, the Cost and Usage Reports request constraints
# for every operation, is generated from botocore's CUR model by tools/aws/regen_cur_shapes.py.
# src/main/resources/aws/stepfunctions-request-shapes.json, the Step Functions request constraints for every
# operation, is generated from botocore's Step Functions model by tools/aws/regen_stepfunctions_shapes.py.
# src/main/resources/aws/scheduler-request-shapes.json, the EventBridge Scheduler request constraints for every
# operation, is generated from botocore's Scheduler model by tools/aws/regen_scheduler_shapes.py.
# src/main/resources/aws/firehose-request-shapes.json, the Firehose request constraints of the HTTP endpoint
# destination operations, is generated from botocore's Firehose model by tools/aws/regen_firehose_shapes.py.
# src/main/resources/aws/pricing-request-shapes.json, the Price List Service request constraints for
# every operation, is generated from botocore's pricing model by tools/aws/regen_pricing_shapes.py.
# src/main/resources/aws/emr-containers-request-shapes.json, the EMR on EKS request constraints for
# every operation, is generated from botocore's emr-containers model by
# tools/aws/regen_emr_containers_shapes.py.
# src/main/resources/aws/bedrock-request-shapes.json, the Bedrock CreateGuardrail, UpdateGuardrail and batch
# inference request constraints, is generated from botocore's Bedrock model by tools/aws/regen_bedrock_shapes.py.
# src/main/resources/aws/bedrock-runtime-request-shapes.json, the Bedrock Runtime ApplyGuardrail and InvokeModel
# request constraints, is generated from botocore's Bedrock Runtime model by tools/aws/regen_bedrock_runtime_shapes.py.
# src/main/resources/aws/account-request-shapes.json, the Account Management request constraints of the
# contact, phone verification and account information operations, is generated from botocore's Account model by
# tools/aws/regen_account_shapes.py.
# src/main/resources/aws/acm-request-shapes.json, the ACM request constraints of the search, domain validation and
# resource tag operations, is generated from botocore's ACM model by tools/aws/regen_acm_shapes.py.
# src/main/resources/aws/bcm-data-exports-request-shapes.json, the BCM Data Exports request constraints of the tag
# and table operations, is generated from botocore's model by tools/aws/regen_bcm_data_exports_shapes.py.
# src/main/resources/aws/translate-request-shapes.json, the Translate request constraints of the terminology and
# tag operations, is generated from botocore's model by tools/aws/regen_translate_shapes.py.
# src/main/resources/aws/marketplace-reporting-request-shapes.json, the Marketplace Reporting request constraints of the
# data subscription operations, is generated from botocore's model by tools/aws/regen_marketplace_reporting_shapes.py.
# src/main/resources/aws/bcm-pricing-calculator-request-shapes.json, the BCM Pricing Calculator request constraints, is
# generated from botocore's model by tools/aws/regen_bcm_pricing_calculator_shapes.py.
# src/main/resources/aws/marketplace-discovery-request-shapes.json, the Marketplace Discovery request constraints of the
# batch, listing attribute and principal offer operations, is generated from botocore's model by
# tools/aws/regen_marketplace_discovery_shapes.py.
# src/main/resources/aws/accessanalyzer-request-shapes.json, the IAM Access Analyzer request constraints of the
# analyzer and archive rule operations, is generated from botocore's model by
# tools/aws/regen_accessanalyzer_shapes.py.
# src/main/resources/aws/detective-request-shapes.json, the Detective request constraints of the graph and tag
# operations, is generated from botocore's Detective model by tools/aws/regen_detective_shapes.py.
# src/main/resources/aws/appintegrations-request-shapes.json, the AppIntegrations request constraints of the
# application and data integration association operations, is generated from botocore's AppIntegrations model by
# tools/aws/regen_appintegrations_shapes.py.
# src/main/resources/aws/ce-request-shapes.json, the Cost Explorer request constraints of the cost category and cost
# allocation tag operations, is generated from botocore's model by tools/aws/regen_ce_shapes.py.
# src/main/resources/aws/rum-request-shapes.json, the CloudWatch RUM request constraints of the event and resource
# policy operations, is generated from botocore's RUM model by tools/aws/regen_rum_shapes.py.
# src/main/resources/aws/servicequotas-request-shapes.json, the Service Quotas request constraints of the template,
# tag, history, automatic management and utilization report operations, is generated from botocore's Service Quotas
# model by tools/aws/regen_servicequotas_shapes.py.
# src/main/resources/aws/autoscaling-request-shapes.json, the Auto Scaling request constraints of the notification,
# batch scheduled action and account setting operations, is generated from botocore's Auto Scaling service model by
# tools/aws/regen_autoscaling_shapes.py.
# src/main/resources/aws/rum-request-shapes.json, the CloudWatch RUM request constraints of the event, resource
# policy and metric operations, is generated from botocore's RUM model by tools/aws/regen_rum_shapes.py.
# src/main/resources/aws/wafv2-api-key-request-shapes.json, the WAFv2 request constraints of the API key operations, is
# generated from botocore's WAFv2 model by tools/aws/regen_wafv2_api_key_shapes.py.
# src/main/resources/aws/tagging-request-shapes.json, the Resource Groups Tagging API request constraints of the tag
# policy operations, is generated from botocore's model by tools/aws/regen_tagging_shapes.py.
# src/main/resources/aws/opensearch-request-shapes.json and elasticsearch-request-shapes.json, the request constraints of
# the VPC endpoint access, cross-cluster connection and package operations of the OpenSearch Service API and of its
# legacy one, are generated from botocore's two models by tools/aws/regen_opensearch_shapes.py and
# regen_elasticsearch_shapes.py.
# src/main/resources/aws/route53-request-shapes.json, the Route 53 request constraints of the CIDR collection operations
# and the elements their XML bodies name list items by, is generated from botocore's Route 53 model by
# tools/aws/regen_route53_shapes.py.
# src/main/resources/aws/control-catalog-request-shapes.json, the AWS Control Catalog request constraints of the
# operations listing its domains, objectives and common controls, is generated from botocore's Control Catalog model by
# tools/aws/regen_control_catalog_shapes.py. src/main/resources/aws/control-catalog.json, what those operations list,
# is copied from answers recorded with AWS by tools/aws/fetch_control_catalog.py (make control-catalog-fetch).
# src/main/resources/aws/amazonmq-configurations.json, the engine versions Amazon MQ offers and what a broker
# configuration can hold, is copied from the Amazon MQ developer guide by tools/aws/fetch_amazonmq_configurations.py
# (make amazonmq-configurations-fetch).
# src/main/resources/amplifygen3/auth-config.schema.json, the JSON Schema of the sign-in settings of an AWS Amplify Gen 3
# backend, is copied from a release of the AWS CLI by tools/aws/fetch_amplifygen3_auth_schema.py
# (make amplifygen3-auth-schema-sync).
# src/main/resources/amplifygen3/email-templates.json, the emails of that sign-in, and the test cases for them are taken
# from a release of the AWS CLI by tools/aws/fetch_amplifygen3_email_templates.py
# (make amplifygen3-email-templates-sync).
# src/main/resources/aws/cloudcontrol-request-shapes.json, the Cloud Control API request constraints of the operations
# that read, list and cancel resource requests, is generated from botocore's Cloud Control model by
# tools/aws/regen_cloudcontrol_shapes.py.
# src/main/resources/aws/mwaa-request-shapes.json, the Amazon MWAA request constraints of the environment
# create, update and list operations, is generated from botocore's MWAA model by tools/aws/regen_mwaa_shapes.py.
# src/main/resources/aws/textract-request-shapes.json, the Textract request constraints of the adapter and tag operations,
# is generated from botocore's Textract model by tools/aws/regen_textract_shapes.py.
# src/main/resources/aws/amplify-request-shapes.json, the AWS Amplify request constraints for every operation, is
# generated from botocore's Amplify model by tools/aws/regen_amplify_shapes.py.
# src/main/resources/aws/amplifybackend-request-shapes.json, the Amplify Backend request constraints for every
# operation, is generated from botocore's Amplify Backend model by tools/aws/regen_amplifybackend_shapes.py.
# src/main/resources/aws/amplifygen3-request-shapes.json, the Amplify Gen 3 request constraints for every
# operation, is generated from botocore's Amplify Gen 3 model by tools/aws/regen_amplifygen3_shapes.py.
# src/main/resources/aws/amplifyuibuilder-request-shapes.json, the Amplify UI Builder request constraints for every
# operation, is generated from botocore's UI Builder model by tools/aws/regen_amplifyuibuilder_shapes.py.
# src/main/resources/aws/kinesisanalytics-request-shapes.json, the Managed Service for Apache Flink request constraints
# of the version, logging option, VPC and maintenance operations, is generated from botocore's model by
# tools/aws/regen_kinesisanalytics_shapes.py. src/main/resources/aws/kinesisanalytics-maintenance-windows.json, the
# window each Region starts with, is read from the developer guide by
# tools/aws/fetch_kinesisanalytics_maintenance_windows.py (make kinesisanalytics-maintenance-windows-fetch).
# src/main/resources/aws/kinesisvideo-request-shapes.json, the Kinesis Video Streams request constraints of the
# stream lifecycle operations, is generated from botocore's Kinesis Video model by
# tools/aws/regen_kinesisvideo_shapes.py.
# src/main/resources/aws/s3vectors-request-shapes.json, the S3 Vectors request constraints of the operations taking
# an encryption configuration, an index mode, a logging status, a metadata configuration or a query, is generated from
# botocore's S3 Vectors model by tools/aws/regen_s3vectors_shapes.py.
# src/main/resources/aws/cloudwatch-request-shapes.json, the CloudWatch request constraints of the anomaly detector and
# Contributor Insights rule operations, is generated from botocore's model by tools/aws/regen_cloudwatch_shapes.py.
# src/main/resources/aws/sagemaker-runtime-request-shapes.json and sagemaker-endpoint-config-request-shapes.json, the
# request constraints of InvokeEndpointAsync and of an endpoint configuration's AsyncInferenceConfig, are generated from
# botocore's models by tools/aws/regen_sagemaker_runtime_shapes.py and regen_sagemaker_endpoint_config_shapes.py.
# src/main/resources/aws/sagemaker-training-job-request-shapes.json, the request constraints of a training job's
# Environment, is generated from botocore's model by tools/aws/regen_sagemaker_training_job_shapes.py.
# src/main/resources/aws/sagemaker-processing-job-request-shapes.json, the request constraints of the processing job
# operations, is generated from botocore's SageMaker model by tools/aws/regen_sagemaker_processing_job_shapes.py.
# src/main/resources/aws/xray-request-shapes.json, the X-Ray request constraints of the group, encryption and resource
# policy operations, is generated from botocore's X-Ray model by tools/aws/regen_xray_shapes.py.
# src/main/resources/aws/payment-cryptography-request-shapes.json, the Payment Cryptography
# request constraints, is generated from botocore's model by
# tools/aws/regen_payment_cryptography_shapes.py.
# src/main/resources/aws/payment-cryptography-data-request-shapes.json, the Payment Cryptography
# data plane request constraints, is generated from botocore's data plane model by
# tools/aws/regen_payment_cryptography_data_shapes.py.
# src/main/resources/aws/identitystore-request-shapes.json, the Identity Store request constraints of the
# operations it lists, is generated from botocore's model by tools/aws/regen_identitystore_shapes.py.
# src/main/resources/aws/cognito-identity-request-shapes.json, the Cognito Identity request constraints of the
# operations that describe, list and delete identities, is generated from botocore's model by
# tools/aws/regen_cognito_identity_shapes.py.
# src/main/resources/aws/appconfig-request-shapes.json, the AppConfig request constraints of the operations
# AppConfigRequestShapes checks, is generated from botocore's service model by tools/aws/regen_appconfig_shapes.py.
# src/main/resources/aws/cloudmap-request-shapes.json, the Cloud Map request constraints of the operations it lists,
# is generated from botocore's servicediscovery model by tools/aws/regen_cloudmap_shapes.py.
# src/main/resources/aws/globalaccelerator-request-shapes.json, the Global Accelerator request constraints of the
# cross-account operations, is generated from botocore's model by tools/aws/regen_globalaccelerator_shapes.py.
# src/main/resources/aws/cloudfront-keyvaluestore-request-shapes.json, the CloudFront KeyValueStore data plane
# request constraints, is generated from botocore's model by tools/aws/regen_cloudfront_keyvaluestore_shapes.py.
# src/main/resources/aws/transcribe-request-shapes.json, the Transcribe request constraints of the vocabulary and
# vocabulary filter operations, is generated from botocore's model by tools/aws/regen_transcribe_shapes.py.
# src/main/resources/aws/rds-ca-certificates.json, each Region's RDS certificate authorities, is
# generated from the certificate bundles AWS publishes by tools/aws/regen_rds_ca_certificates.py.
# src/main/resources/aws/iam-request-shapes.json, the IAM request constraints of the operations
# read from the model, is generated from botocore's IAM model by tools/aws/regen_iam_shapes.py.
# src/main/resources/aws/sts-request-shapes.json, the same for STS, with what a session
# GetFederationToken or GetSessionToken creates cannot call and the members a request passes MFA
# information in, is generated from botocore's STS model and the API reference sentences
# tools/aws/fetch_sts_session_limits.py vendors by tools/aws/regen_sts_shapes.py.
# src/main/resources/aws/emr-serverless-shapes.json, the shapes the Step Functions emr-serverless
# integrations recase against, is generated from botocore's EMR Serverless model by
# tools/aws/regen_emr_serverless_shapes.py.
# src/main/aws-sdk-models/<service>.json, what a request to any action of a service in the catalog
# is written from, is generated from the botocore model of each such service by
# tools/aws/regen_sdk_models.py.
# src/main/resources/aws/rest-routes.json, the REST routes IamActionRegistry checks a request no rule maps by,
# and IamRestRouteCoverageTest checks the rules against, is generated from every botocore model that speaks a
# REST protocol by tools/aws/regen_rest_routes.py. A model it adds also needs make
# iam-authorized-actions-sync, whose check fails until the actions of no resource type list the model's scope.
# src/main/resources/aws/iam-paginators.json, what each paged IAM list pages by, is generated
# from botocore's IAM model and paginators by tools/aws/regen_iam_paginators.py.
# src/main/resources/aws/iam-no-auth-operations.json, the operations AWS serves without credentials,
# which IamEnforcementFilter does not refuse an unsigned call on, is generated from every botocore
# model's noAuth trait by tools/aws/regen_iam_no_auth_operations.py.
# src/main/resources/aws/iam-cloudtrail-shapes.json, how a CloudTrail record names and types an IAM
# call's members and errors, is generated from botocore's IAM model by
# tools/aws/regen_iam_cloudtrail_shapes.py.
# src/main/resources/aws/network-firewall-request-shapes.json, the ListTagsForResource page bounds,
# is generated from botocore's Network Firewall model by tools/aws/regen_network_firewall_shapes.py.
# src/main/resources/aws/cloudtrail-s3-data-events.json, the name CloudTrail records each S3 data event
# under and whether it is read-only, is generated from botocore's S3 model, the S3 user guide's data
# events table, which tools/aws/fetch_cloudtrail_s3_data_events.py vendors, and AWS's S3 service
# reference by tools/aws/regen_cloudtrail_s3_data_events.py (make cloudtrail-s3-data-events-sync).
# src/main/resources/aws/cloudtrail-read-only-operations.json, whether CloudTrail records each of its
# own API operations read-only, is generated from botocore's CloudTrail model and AWS's CloudTrail
# service reference by tools/aws/regen_cloudtrail_read_only_operations.py
# (make cloudtrail-read-only-operations-sync).
# src/main/resources/aws/cloudwatch-otel-enrichment.json, the vended metrics CloudWatch's OTel
# enrichment republishes as OpenTelemetry time series, is generated from the CloudWatch user guide's
# "Supported resources and metrics" page by tools/aws/regen_cloudwatch_otel_enrichment.py
# (make cloudwatch-otel-enrichment-sync).
# src/main/resources/text/snowball, the stemming algorithms and stopwords S3 Vectors' language analyzers use, is copied
# from pinned releases of Snowball and Apache Lucene by tools/aws/fetch_snowball_stemmers.py (make snowball-sync).
# src/main/resources/aws/elasticache-otel-metrics.json, the OpenTelemetry metrics ElastiCache emits for
# node-based Valkey replication groups, is generated from the ElastiCache user guide's "OpenTelemetry
# metrics reference for Amazon ElastiCache" page by tools/aws/regen_elasticache_otel_metrics.py
# (make elasticache-otel-metrics-sync).
# src/main/resources/aws/bcm-data-exports-tables.json, the tables of AWS Data Exports with their configurations and
# columns, is copied from the Data Exports user guide's table dictionary by tools/aws/regen_bcm_data_exports_tables.py
# (make bcm-data-exports-tables-sync).
# src/main/resources/aws/aps-prometheus-apis.json, the Prometheus-compatible APIs Amazon Managed Service
# for Prometheus serves on a workspace, is generated from the AMP user guide's "Prometheus-compatible
# APIs" page and the page of each API it lists by tools/aws/regen_aps_prometheus_apis.py
# (make aps-prometheus-apis-sync).
# src/main/resources/aws/aps-quotas.json, the quotas Amazon Managed Service for Prometheus gives each workspace and
# the limits on the data it ingests, is generated from the AMP user guide's service quotas page by
# tools/aws/regen_aps_quotas.py (make aps-quotas-sync).
# src/main/resources/aws/aps-default-scraper-configuration.json, the scraper configuration
# GetDefaultScraperConfiguration answers, is the sample the AMP user guide's managed collector page prints,
# copied by tools/aws/regen_aps_default_scraper_configuration.py (make aps-default-scraper-configuration-sync).
# src/main/resources/aws/aps-eks-access-entry.json, the authentication modes an EKS cluster needs for AMP to make a
# scraper's access entry and the access entry policy AMP generates, is copied from the AMP user guide's managed
# collector page by tools/aws/regen_aps_eks_access_entry.py (make aps-eks-access-entry-sync).
# src/main/resources/aws/eks-access-policy-permissions.json, the Kubernetes permissions each EKS access policy gives,
# is read from the EKS user guide's page reviewing them, its tables' rows keyed as the AMP guide prints an access
# entry policy's rules, by tools/aws/regen_eks_access_policy_permissions.py (make eks-access-policy-permissions-sync).
# src/main/resources/aws/aps-scraper-limitations.json, the limitations of AMP's scrapers and of their configurations,
# is copied from the AMP user guide's managed collector page by tools/aws/regen_aps_scraper_limitations.py
# (make aps-scraper-limitations-sync).
# src/main/resources/aws/aps-cloudwatch-metrics.json, the metrics AMP vends to CloudWatch, is copied from the AMP user
# guide's CloudWatch metrics page by tools/aws/regen_aps_cloudwatch_metrics.py, with the dimensions
# src/main/resources/aws/cloudwatch-otel-enrichment.json gives them (make aps-cloudwatch-metrics-sync).
# src/main/resources/aws/public-access-trusted-keys.json, the condition keys S3, Lambda and Aurora DSQL
# trust to keep a resource policy that allows everyone from being public, is generated from each
# service's block public access page and the data type AWS gives each key, which
# tools/aws/fetch_public_access_trusted_keys.py vendors, and what AWS was measured to accept beyond
# them, by tools/aws/regen_public_access_trusted_keys.py (make public-access-trusted-keys-sync).
# src/main/resources/aws/sns-publisher-keys.json, each source key a service publishing to an SNS topic
# sets beside the global ones, with the services granted under it and the key whose value it holds, is
# generated from the Amazon SNS developer guide's paragraph on those keys and its policy statements,
# which tools/aws/fetch_sns_source_keys.py vendors, and the global condition keys table, by
# tools/aws/regen_sns_publisher_keys.py (make sns-source-owner-sync).
# src/main/resources/aws/lambda-permission-conditions.json, the condition each AddPermission member
# becomes in the statement Lambda adds, as Lambda spells it, is generated from the AWS Lambda developer
# guide's add-permission examples that show the statement and the condition keys the Service Reference
# gives the actions they grant, which tools/aws/fetch_lambda_permission_outputs.py vendors, the global
# condition keys table and botocore's Lambda model, by
# tools/aws/regen_lambda_permission_conditions.py (make lambda-permission-conditions-sync).
# src/main/resources/aws/sns-default-topic-policy.json, the policy Amazon SNS gives a new topic with the
# places holding the topic's ARN and its owner, is generated from the Amazon SNS developer guide's
# get-topic-attributes example and the default statements the SNS, EventBridge and Developer Tools
# console guides print, which tools/aws/fetch_sns_default_topic_policy.py vendors, by
# tools/aws/regen_sns_default_topic_policy.py (make sns-default-topic-policy-sync).
# src/main/resources/aws/role-trust-policies.json, the trust policy of each role AWS creates itself (a
# service-linked role, AWS Organizations' in a new account, IAM Identity Center's for a permission set), is
# generated from the policies AWS's documentation prints, which tools/aws/fetch_role_trust_policies.py
# vendors, by tools/aws/regen_role_trust_policies.py (make role-trust-policies-sync).
# src/main/resources/aws/iam-global-condition-keys.json, every AWS global condition key and what the
# IAM user guide says of when a request carries it, and the aws:PrincipalType of each principal, is
# generated from the guide's global condition keys page and principal key values table, which
# tools/aws/fetch_iam_global_condition_keys.py vendors, by tools/aws/regen_iam_global_condition_keys.py
# (make iam-global-condition-keys-sync).
# src/main/resources/aws/iam-principal-types.json, the principal types a policy's Principal or NotPrincipal
# may name, the principals resolved when a policy is saved or never one, and the principal of a CloudFront origin
# access identity, is generated from the IAM User Guide's policy grammar and its page on the Principal element and
# the CloudFront Developer Guide's page on an S3 origin, which tools/aws/fetch_iam_principal_types.py vendors, by
# tools/aws/regen_iam_principal_types.py (make iam-principal-types-sync).
# src/main/resources/aws/iam-access-denied-forms.json, the form each API, or each action of it, words an access denied
# message in, is generated from the messages AWS's evaluation suite records, which tools/aws/fetch_access_denied_forms.py
# vendors, the refusals a published measurement on AWS records (tools/aws/fetch_ses_address_conditions.py), and
# botocore, by tools/aws/regen_iam_access_denied_forms.py (make iam-access-denied-forms-sync).
# src/main/resources/aws/cloudcontrol-handler-requests.json, the request each Cloud Control API resource handler makes,
# is generated from the calls AWS's emulator publishes and how it words a refused one, and the refusal of a role AWS's
# evaluation suite records, which tools/aws/fetch_cloudcontrol_handler_calls.py vendors, the vendored handler
# permissions and the request resources table, by tools/aws/regen_cloudcontrol_handler_requests.py
# (make cloudcontrol-handler-requests-sync).
# src/main/resources/aws/cfn-handler-refusals.json, how CloudFormation reports a stack resource whose handler's call was
# refused, is vendored from AWS's emulator of CloudFormation and what AWS's evaluation suite records on AWS by
# tools/aws/fetch_cfn_handler_refusals.py (make cfn-handler-refusals-fetch).
# src/main/resources/aws/iot-policy-variables.json, the policy variables AWS IoT Core gives a connection
# and where the connection carries each, is generated from the IoT developer guide's pages, which
# tools/aws/fetch_iot_policy_variables.py vendors, and botocore's IoT model by
# tools/aws/regen_iot_policy_variables.py (make iot-policy-variables-sync).
# src/main/resources/aws/sts-cloudtrail-shapes.json, how a CloudTrail record names and types an STS
# call's members, is generated from botocore's STS model by tools/aws/regen_sts_cloudtrail_shapes.py.

PYTHON ?= python3

# Native builds. The binary is built inside the Quarkus builder container (works on macOS,
# yields a Linux binary for the host arch) with the flags CI's compatibility workflow uses:
# -Ob is the quick profile, and -H:-AOTSingleCallsiteInline is required on Mandrel 25.0.4+,
# where Quarkus 3.39 turns single-callsite inlining on and the generated REST invokers for
# AwsQueryController.dispatch and AwsJson11Controller.handle then outgrow the aarch64 branch
# range (BranchTargetOutOfBoundsException). The flag exists only on Mandrel, so it lives here
# and in the workflows rather than in application.yml.
ARCH := $(shell uname -m | sed -e 's/x86_64/amd64/' -e 's/aarch64/arm64/')
NATIVE_BUILDER ?= quay.io/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25
NATIVE_ARGS ?= -Ob,-H:-AOTSingleCallsiteInline
NATIVE_IMAGE ?= floci:local-native
COMPAT_IMAGE ?= floci:local-compat
COMPOSE_NATIVE := docker compose -f docker-compose.yml -f docker/compose.hot-reload.yml -f docker/compose.native.yml
SUITES ?= sdk-test-java

# Host builds (make native-host): the installed GraalVM or Mandrel, found the way Quarkus finds
# it, GRAALVM_HOME first, then JAVA_HOME, then the PATH. The inlining flag above is unknown to
# GraalVM, so it is added only when that native-image is Mandrel.
comma := ,
NATIVE_IMAGE_BIN = $(or $(wildcard $(GRAALVM_HOME)/bin/native-image),$(wildcard $(JAVA_HOME)/bin/native-image),$(shell command -v native-image 2>/dev/null))
NATIVE_HOST_ARGS ?= -Ob
NATIVE_HOST_FLAGS = $(NATIVE_HOST_ARGS)$(if $(findstring andrel,$(shell "$(NATIVE_IMAGE_BIN)" --version 2>/dev/null)),$(comma)-H:-AOTSingleCallsiteInline)
NATIVE_BIN = $(firstword $(wildcard target/*-runner))
PREFIX ?= $(HOME)/.local

.DEFAULT_GOAL := help
.PHONY: help dev build test native native-host run-native native-install native-image compat-image native-up native-down native-logs clean-sidecars clean-volumes compat docker-tests \
        docs-sync docs-check docs-test partition-check partition-baseline partition-audit partition-test rename-test \
        slr-check slr-table slr-fetch slr-verify slr-docs-fetch slr-docs-verify slr-emulator-fetch slr-emulator-verify slr-refusals-fetch slr-refusals-verify identity-center-guide-fetch identity-center-guide-verify cross-account-pass-role-fetch cross-account-pass-role-verify resource-policy-requirements-fetch resource-policy-requirements-verify iam-access-denied-messages-fetch iam-access-denied-messages-verify iam-quotas-fetch iam-quotas-verify iam-incomplete-arns-fetch iam-incomplete-arns-verify iam-principal-refusals-fetch iam-principal-refusals-verify control-catalog-fetch control-catalog-verify memorydb-parameters-fetch memorydb-parameters-verify amazonmq-configurations-fetch amazonmq-configurations-verify tag-policy-resource-types-fetch tag-policy-resource-types-verify sam-policies-fetch sam-policies-verify s3-policy-refusals-fetch s3-policy-refusals-verify sts-policy-arn-answers-fetch sts-policy-arn-answers-verify codebuild-sharing-actions-fetch codebuild-sharing-actions-verify stepfunctions-sdk-integrations-fetch stepfunctions-sdk-integrations-verify scheduler-templated-targets-fetch scheduler-templated-targets-verify scheduler-unsupported-actions-fetch scheduler-unsupported-actions-verify slr-audit slr-test snapshot-mine snapshot-mine-test dynamodb-stream-view-type-fetch dynamodb-stream-view-type-verify dynamodb-throttling-fetch dynamodb-throttling-verify client-tokens-fetch client-tokens-verify iam-delegation-owner-permissions-fetch iam-delegation-owner-permissions-verify kinesisanalytics-maintenance-windows-fetch kinesisanalytics-maintenance-windows-verify organizations-full-aws-access-fetch organizations-full-aws-access-verify iam-quota-refusals-fetch iam-quota-refusals-verify iam-validation-answers-fetch iam-validation-answers-verify scheduler-role-trust-fetch scheduler-role-trust-verify \
        aws-data-sync aws-data-sync-botocore aws-data-check aws-data-check-botocore aws-data-test aws-capture-test botocore-bump eks-addons-sync \
        iam-namespaces-sync iam-namespaces-check iam-namespaces-verify iam-namespaces-test \
        iam-action-resources-sync iam-action-resources-check iam-action-resources-verify \
        iam-action-resources-test iam-authorized-actions-sync iam-authorized-actions-check \
        cfn-property-types-sync cfn-property-types-check cfn-property-types-verify cfn-property-types-test \
        cfn-schema-surface-sync cfn-schema-surface-verify cfn-schema-surface-test \
        cfn-create-only-sync cfn-create-only-verify cfn-create-only-test \
        cfn-handler-permissions-sync cfn-handler-permissions-check cfn-handler-permissions-verify \
        cfn-handler-permissions-test cfn-property-gaps-sync \
        cloudcontrol-handler-requests-sync cloudcontrol-handler-requests-check \
        cloudcontrol-handler-requests-verify cloudcontrol-handler-requests-test \
        cfn-handler-refusals-fetch cfn-handler-refusals-verify cfn-handler-refusals-test \
        iam-authorized-actions-verify iam-authorized-actions-test iam-passed-roles-sync iam-passed-roles-check \
        iam-passed-roles-verify iam-passed-roles-test iam-passed-network-connectors-sync \
        iam-passed-network-connectors-check iam-passed-network-connectors-verify \
        iam-passed-network-connectors-test iam-tag-on-create-sync iam-tag-on-create-check \
        iam-tag-on-create-verify iam-tag-on-create-test iam-request-resources-sync iam-request-resources-check \
        iam-request-resources-verify iam-request-resources-test iam-data-verify \
        cloudtrail-s3-data-events-sync cloudtrail-s3-data-events-check cloudtrail-s3-data-events-verify \
        cloudtrail-read-only-operations-sync cloudtrail-read-only-operations-check \
        cloudtrail-read-only-operations-verify \
        cloudwatch-otel-enrichment-sync cloudwatch-otel-enrichment-check cloudwatch-otel-enrichment-verify \
        snowball-sync snowball-verify amplifygen3-auth-schema-sync amplifygen3-auth-schema-verify \
        amplifygen3-email-templates-sync amplifygen3-email-templates-verify \
        elasticache-otel-metrics-sync elasticache-otel-metrics-check elasticache-otel-metrics-verify \
        bcm-data-exports-tables-sync bcm-data-exports-tables-check bcm-data-exports-tables-verify \
        aps-prometheus-apis-sync aps-prometheus-apis-check aps-prometheus-apis-verify \
        aps-quotas-sync aps-quotas-check aps-quotas-verify \
        aps-default-scraper-configuration-sync aps-default-scraper-configuration-check \
        aps-default-scraper-configuration-verify \
        aps-eks-access-entry-sync aps-eks-access-entry-check aps-eks-access-entry-verify \
        eks-access-policy-permissions-sync eks-access-policy-permissions-check eks-access-policy-permissions-verify \
        aps-scraper-limitations-sync aps-scraper-limitations-check aps-scraper-limitations-verify \
        aps-cloudwatch-metrics-sync aps-cloudwatch-metrics-check aps-cloudwatch-metrics-verify \
        public-access-trusted-keys-sync public-access-trusted-keys-check public-access-trusted-keys-verify \
        sns-source-owner-sync sns-source-owner-check sns-source-owner-verify \
        lambda-permission-conditions-sync lambda-permission-conditions-check lambda-permission-conditions-verify \
        sns-default-topic-policy-sync sns-default-topic-policy-check sns-default-topic-policy-verify \
        role-trust-policies-sync role-trust-policies-check role-trust-policies-verify \
        iam-global-condition-keys-sync iam-global-condition-keys-check iam-global-condition-keys-verify \
        iam-principal-types-sync iam-principal-types-check iam-principal-types-verify \
        iam-access-denied-forms-sync iam-access-denied-forms-check iam-access-denied-forms-verify \
        iot-policy-variables-sync iot-policy-variables-check iot-policy-variables-verify \
        kms-request-shapes-verify kms-request-shapes-test \
        codeartifact-request-shapes-verify codeartifact-request-shapes-test \
        sts-session-limits-verify sts-session-limits-test

help: ## List the targets below
	@grep -hE '^[a-zA-Z_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*?## "}; {printf "  %-14s %s\n", $$1, $$2}'

dev: ## Run Floci in Quarkus dev mode (hot reload on port 4566)
	./mvnw quarkus:dev

build: ## Build the JVM package without running tests
	./mvnw clean package -DskipTests

test: ## Run the test suite; T=Class or T=Class#method narrows it (make test T=SsmIntegrationTest)
	./mvnw test $(if $(T),-Dtest='$(T)' -Dsurefire.failIfNoSpecifiedTests=false,)

native: ## Build the native binary with CI's flags and stage it in native/$(ARCH)/ (about 4 min)
	./mvnw clean package -Dnative -DskipTests -B \
		-Dquarkus.native.container-build=true \
		-Dquarkus.native.builder-image=$(NATIVE_BUILDER) \
		-Dquarkus.native.additional-build-args-append="$(NATIVE_ARGS)"
	mkdir -p native/$(ARCH)
	cp target/*-runner native/$(ARCH)/application
# The builder image has no zlib-static, so a container-built binary links zlib dynamically and
# ubi9-micro ships no libz.so.1; stage it next to the binary, where the runtime image's
# LD_LIBRARY_PATH finds it. CI builds with a host Mandrel that links zlib statically.
	docker run --rm --entrypoint cat $(NATIVE_BUILDER) /usr/lib64/libz.so.1 > native/$(ARCH)/libz.so.1

native-host: ## Build a native binary for this machine with the installed GraalVM or Mandrel, no Docker: target/floci-<version>-runner
	@test -n "$(NATIVE_IMAGE_BIN)" || { echo "native-image not found: install GraalVM or Mandrel (for example 'sdk install java 25.0.3-graal') or set GRAALVM_HOME"; exit 1; }
	@echo "native-image: $(NATIVE_IMAGE_BIN) (flags $(NATIVE_HOST_FLAGS))"
	./mvnw clean package -Dnative -DskipTests -B \
		-Dquarkus.native.additional-build-args-append="$(NATIVE_HOST_FLAGS)"
	@echo "built $(NATIVE_BIN) for $$(uname -sm)"

run-native: ## Run the host binary from native-host on port 4566, state under ./data
	@test -n "$(NATIVE_BIN)" || { echo "no target/*-runner: run 'make native-host' first"; exit 1; }
	@file "$(NATIVE_BIN)" | grep -q ELF && [ "$$(uname -s)" != Linux ] && { echo "$(NATIVE_BIN) is a Linux binary from 'make native'; run 'make native-host' for this machine"; exit 1; } || true
	$(NATIVE_BIN)

native-install: ## Copy the host binary to $(PREFIX)/bin/floci-aws (PREFIX defaults to ~/.local); `floci` is the CLI
	@test -n "$(NATIVE_BIN)" || { echo "no target/*-runner: run 'make native-host' first"; exit 1; }
	mkdir -p $(PREFIX)/bin
	cp "$(NATIVE_BIN)" $(PREFIX)/bin/floci-aws
	@echo "installed $(PREFIX)/bin/floci-aws"

native-image: ## Package native/$(ARCH)/ as $(NATIVE_IMAGE) with docker/Dockerfile.native-package
	@test -f native/$(ARCH)/application || { echo "native/$(ARCH)/application is missing: run 'make native' first"; exit 1; }
	docker build -f docker/Dockerfile.native-package --build-arg VERSION=local -t $(NATIVE_IMAGE) .

compat-image: ## Build $(COMPAT_IMAGE), the compat image (aws CLI + boto3), on $(NATIVE_IMAGE): run `make native native-image` first
	@docker image inspect $(NATIVE_IMAGE) >/dev/null 2>&1 || { echo "$(NATIVE_IMAGE) is missing: run 'make native native-image' first"; exit 1; }
	@# --builder "$$(docker context show)" pins the builder named after the current Docker context, which talks to the same daemon as
	@# the check above. BUILDX_BUILDER or `docker buildx use` may select a container-backed builder that cannot see $(NATIVE_IMAGE) and
	@# would look for the tag in a registry. Plain `default` is the default context's builder, not necessarily the current one.
	docker buildx build --builder "$$(docker context show)" --load -f docker/Dockerfile.compat --build-arg VERSION=local --build-arg BASE_IMAGE=$(NATIVE_IMAGE) -t $(COMPAT_IMAGE) .

native-up: ## Start $(NATIVE_IMAGE) with docker compose (docker/compose.native.yml overlay) and wait for health
	$(COMPOSE_NATIVE) up -d --no-build
	@for i in $$(seq 1 60); do \
		curl -fsS -o /dev/null http://localhost:4566/_floci/health 2>/dev/null && { echo "Floci is healthy on http://localhost:4566"; exit 0; }; \
		sleep 2; \
	done; echo "Floci did not become healthy in time"; $(COMPOSE_NATIVE) logs --tail=40 floci; exit 1

native-down: ## Stop the compose stack started by native-up, then the sidecar containers Floci left behind
	$(COMPOSE_NATIVE) down
	$(MAKE) clean-sidecars

clean-sidecars: ## Remove the containers Floci started (label floci=true) that outlived it: ECR registry, EC2 instances, RDS, sidecars
	@ids=$$(docker ps -aq --filter label=floci=true --filter label=floci_emulator=floci-aws); \
	if [ -n "$$ids" ]; then docker rm -f $$ids; else echo "no Floci-managed containers left"; fi

clean-volumes: ## Remove the named volumes Floci created (label floci=true): ECR registry, RDS, OpenSearch and MSK data. Gives the next start a fresh state
	@vols=$$(docker volume ls -q --filter label=floci=true --filter label=floci_emulator=floci-aws); \
	if [ -n "$$vols" ]; then docker volume rm $$vols; else echo "no Floci-managed volumes left"; fi

native-logs: ## Tail the running Floci container's log
	$(COMPOSE_NATIVE) logs -f --tail=100 floci

compat: ## Run compatibility suites against the running Floci: SUITES="sdk-test-java compat-cdk". The suites assume a fresh state: make clean-sidecars clean-volumes before native-up
	FLOCI_START=0 COMPAT_SUITES="$(SUITES)" docker/run-docker-tests.sh

docker-tests: ## Start the JVM image with compose and run every compatibility suite in Docker
	docker/run-docker-tests.sh

docs-sync: ## Regenerate the action tables in docs/services from handler source (in place)
	$(PYTHON) tools/docs/regen_action_docs.py
	$(PYTHON) tools/docs/regen_cfn_resource_types.py

docs-check: ## CI gate: regenerate and fail if anything is stale, unregistered, or undocumented
	@$(PYTHON) tools/docs/regen_action_docs.py --strict || { \
		echo ""; \
		echo "error: action-table regeneration reported problems (see warnings above)."; \
		exit 1; \
	}
	@$(PYTHON) tools/docs/regen_cfn_resource_types.py --strict || { \
		echo ""; \
		echo "error: the CloudFormation resource-type table is stale or reported problems."; \
		echo "       Run 'make docs-sync' and commit the result."; \
		exit 1; \
	}
	@git diff --exit-code -- docs/ || { \
		echo ""; \
		echo "error: docs/services action tables are out of date."; \
		echo "       Run 'make docs-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/docs/check_service_matrix.py --strict || { \
		echo ""; \
		echo "error: the Service Matrix in docs/services/index.md is out of sync (see warnings above)."; \
		exit 1; \
	}
	@! grep -rn -- '-jvm' docs README.md CONTRIBUTING.md || { \
		echo ""; \
		echo "error: docs name a '-jvm' image tag; release.yml publishes only x.y.z, latest and their -compat twins."; \
		exit 1; \
	}

docs-test: ## Run the docs tooling's unit tests
	$(PYTHON) -m pytest tools/docs -q

partition-check: ## CI gate: partition literals in src/main must match tools/partition/baseline.tsv
	@$(PYTHON) tools/partition/partition_literals.py --check || { \
		echo ""; \
		echo "error: partition literals drifted from tools/partition/baseline.tsv (see above)."; \
		echo "       Fix the new literal, or run 'make partition-baseline' after removing some."; \
		exit 1; \
	}

partition-baseline: ## Regenerate tools/partition/baseline.tsv from the current tree (commit the result)
	$(PYTHON) tools/partition/partition_literals.py --write-baseline

partition-audit: ## Print the per-package table of remaining partition literals
	@$(PYTHON) tools/partition/partition_literals.py --audit

partition-test: ## Run the partition tooling's unit tests
	$(PYTHON) -m pytest tools/partition -q

rename-test: ## Run the package rename tool's unit tests (tools/rename, reuses the partition lexer)
	$(PYTHON) -m pytest tools/rename -q

slr-check: ## CI gate: the service-linked role table must match the vendored AWS data
	@$(PYTHON) tools/slr/service_linked_roles.py --check || { \
		echo ""; \
		echo "error: src/main/resources/iam/service-linked-roles.tsv or service-linked-role-arn-reference.json"; \
		echo "       drifted (see above)."; \
		echo "       Run 'make slr-table' and commit the result."; \
		exit 1; \
	}

slr-table: ## Regenerate the service-linked role table and the ARN reference from the vendored recordings, policy documents and documentation
	$(PYTHON) tools/slr/service_linked_roles.py --refresh

slr-fetch: ## Copy the AWS-validated snapshot's service-role tests into tools/slr/recordings.json, then regenerate the table
	$(PYTHON) tools/slr/service_linked_roles.py --fetch

slr-verify: ## Fail when tools/slr/recordings.json no longer matches the AWS-validated snapshot (network)
	$(PYTHON) tools/slr/service_linked_roles.py --verify

slr-docs-fetch: ## Read AWS's service-linked role pages into tools/slr/docs.json, then regenerate the table (network)
	$(PYTHON) tools/slr/fetch_slr_docs.py --previous tools/slr/docs.json --output tools/slr/docs.json.fetched
	$(PYTHON) tools/slr/service_linked_roles.py --adopt-docs tools/slr/docs.json.fetched

slr-docs-verify: ## Fail when a page tools/slr/docs.json vendors no longer says what the file does (network)
	$(PYTHON) tools/slr/fetch_slr_docs.py --verify

slr-emulator-fetch: ## Read the service-linked role names AWS's emulator gives each principal into tools/slr/emulator.json, then regenerate the table (network; commit the result)
	$(PYTHON) tools/aws/fetch_slr_emulator_names.py
	$(PYTHON) tools/slr/service_linked_roles.py --refresh

slr-emulator-verify: ## Fail when tools/slr/emulator.json no longer matches the table of AWS's emulator (network)
	$(PYTHON) tools/aws/fetch_slr_emulator_names.py --verify

slr-refusals-fetch: ## Read what AWS's evaluation suite records IAM refusing around service-linked roles into src/main/resources/iam/service-linked-role-refusals.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_iam_slr_refusals.py

slr-refusals-verify: ## Fail when a check src/main/resources/iam/service-linked-role-refusals.json vendors no longer asserts what the file does (network)
	$(PYTHON) tools/aws/fetch_iam_slr_refusals.py --verify

identity-center-guide-fetch: ## Read what the IAM Identity Center User Guide says of IAM, every page of it, into src/main/resources/aws/identity-center-guide.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_identity_center_guide.py

identity-center-guide-verify: ## Fail when the IAM Identity Center User Guide no longer says what src/main/resources/aws/identity-center-guide.json does (network)
	$(PYTHON) tools/aws/fetch_identity_center_guide.py --verify

cross-account-pass-role-fetch: ## Read what each API answers a role of another account passed to it, as AWS's evaluation suite and the published measurements record it, into src/main/resources/aws/cross-account-pass-role.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_cross_account_pass_role.py

cross-account-pass-role-verify: ## Fail when AWS's evaluation suite or a published measurement no longer says what src/main/resources/aws/cross-account-pass-role.json does (network)
	$(PYTHON) tools/aws/fetch_cross_account_pass_role.py --verify

resource-policy-requirements-fetch: ## Read which resources' own policy must allow a request and which services' policies give nothing or only listed actions, as AWS's documentation says, into src/main/resources/aws/resource-policy-requirements.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_resource_policy_requirements.py

resource-policy-requirements-verify: ## Fail when a page src/main/resources/aws/resource-policy-requirements.json vendors no longer says what the file does (network)
	$(PYTHON) tools/aws/fetch_resource_policy_requirements.py --verify

iam-access-denied-messages-fetch: ## Read the policy types an access denied message names, as the IAM user guide words them, into src/main/resources/aws/iam-access-denied-messages.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_iam_access_denied_messages.py

iam-access-denied-messages-verify: ## Fail when the page src/main/resources/aws/iam-access-denied-messages.json vendors no longer says what the file does (network)
	$(PYTHON) tools/aws/fetch_iam_access_denied_messages.py --verify

iam-quotas-fetch: ## Read IAM's quotas and character limits, as the IAM user guide and the General Reference give them, into src/main/resources/aws/iam-quotas.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_iam_quotas.py

# src/main/resources/aws/memorydb-parameters.json, MemoryDB's engine versions, default parameter groups and the
# parameters of each family, is copied from the MemoryDB developer guide and AWS's recorded answers by
# tools/aws/fetch_memorydb_parameters.py (make memorydb-parameters-fetch).
memorydb-parameters-fetch: ## Read MemoryDB's engine versions, default parameter groups and parameters into src/main/resources/aws/memorydb-parameters.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_memorydb_parameters.py

memorydb-parameters-verify: ## Fail when the guide or the recordings src/main/resources/aws/memorydb-parameters.json vendors no longer say what the file does (network)
	$(PYTHON) tools/aws/fetch_memorydb_parameters.py --verify

MEMORYDB_PARAMETERS_PATHS := src/main/resources/aws/memorydb-parameters.json \
	tools/aws/fetch_memorydb_parameters.py tools/aws/test_fetch_memorydb_parameters.py \
	tools/aws/fetch_sqs_redrive_permissions.py tools/aws/vendored_sources.py

control-catalog-fetch: ## Read the domains, objectives, controls and control mappings of AWS Control Catalog into src/main/resources/aws/control-catalog.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_control_catalog.py

control-catalog-verify: ## Fail when the recorded answers src/main/resources/aws/control-catalog.json vendors no longer say what the file does (network)
	$(PYTHON) tools/aws/fetch_control_catalog.py --verify

amazonmq-configurations-fetch: ## Read the engine versions Amazon MQ offers and what a broker configuration can hold into src/main/resources/aws/amazonmq-configurations.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_amazonmq_configurations.py

amazonmq-configurations-verify: ## Fail when the guide pages src/main/resources/aws/amazonmq-configurations.json vendors no longer say what the file does (network)
	$(PYTHON) tools/aws/fetch_amazonmq_configurations.py --verify

kinesisanalytics-maintenance-windows-fetch: ## Read the maintenance window of each Region from the Managed Service for Apache Flink guide into src/main/resources/aws/kinesisanalytics-maintenance-windows.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_kinesisanalytics_maintenance_windows.py

kinesisanalytics-maintenance-windows-verify: ## Fail when the page src/main/resources/aws/kinesisanalytics-maintenance-windows.json vendors no longer says what the file does (network)
	$(PYTHON) tools/aws/fetch_kinesisanalytics_maintenance_windows.py --verify

iam-quotas-verify: ## Fail when the pages src/main/resources/aws/iam-quotas.json vendors no longer say what the file does (network)
	$(PYTHON) tools/aws/fetch_iam_quotas.py --verify

iam-incomplete-arns-fetch: ## Read what IAM does with an incomplete ARN in a policy, as the IAM user guide says it and AWS's evaluation suite records it, into src/main/resources/aws/iam-incomplete-arns.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_iam_incomplete_arns.py

iam-incomplete-arns-verify: ## Fail when the pages and checks src/main/resources/aws/iam-incomplete-arns.json vendors no longer say what the file does (network)
	$(PYTHON) tools/aws/fetch_iam_incomplete_arns.py --verify

iam-principal-refusals-fetch: ## Read what IAM answers a policy naming a principal it refuses, as AWS's evaluation suite records it, into src/main/resources/aws/iam-principal-refusals.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_iam_principal_refusals.py

iam-principal-refusals-verify: ## Fail when the recordings and checks src/main/resources/aws/iam-principal-refusals.json vendors no longer say what the file does (network)
	$(PYTHON) tools/aws/fetch_iam_principal_refusals.py --verify

tag-policy-resource-types-fetch: ## Read the resource types tag policies take, as the Organizations user guide lists them, into src/main/resources/aws/tag-policy-resource-types.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_tag_policy_resource_types.py

tag-policy-resource-types-verify: ## Fail when the page src/main/resources/aws/tag-policy-resource-types.json vendors no longer says what the file does (network)
	$(PYTHON) tools/aws/fetch_tag_policy_resource_types.py --verify

redshift-role-trust-fetch: ## Read what Amazon Redshift assumes an IAM role with, from its Management Guide, into src/main/resources/aws/redshift-role-trust.json (network)
	$(PYTHON) tools/aws/fetch_redshift_role_trust.py

redshift-role-trust-verify: ## Fail when the guide no longer gives what src/main/resources/aws/redshift-role-trust.json vendors (network)
	$(PYTHON) tools/aws/fetch_redshift_role_trust.py --verify

iam-delegation-owner-permissions-fetch: ## Read what IAM lets the owner of a delegation request do, from its guide and references, into src/main/resources/aws/iam-delegation-owner-permissions.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_iam_delegation_owner_permissions.py

iam-delegation-owner-permissions-verify: ## Fail when AWS no longer says what src/main/resources/aws/iam-delegation-owner-permissions.json vendors (network)
	$(PYTHON) tools/aws/fetch_iam_delegation_owner_permissions.py --verify

organizations-full-aws-access-fetch: ## Read the policies AWS manages in every organization, from botocore's example, the API Reference and the guide, into src/main/resources/aws/organizations-full-aws-access.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_organizations_full_aws_access.py

organizations-full-aws-access-verify: ## Fail when AWS no longer gives what src/main/resources/aws/organizations-full-aws-access.json vendors (network)
	$(PYTHON) tools/aws/fetch_organizations_full_aws_access.py --verify

iam-quota-refusals-fetch: ## Read what IAM answers a request past one of its quotas or limits, from AWS's evaluation suite and AWS's emulator, into src/main/resources/aws/iam-quota-refusals.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_iam_quota_refusals.py

iam-quota-refusals-verify: ## Fail when AWS's evaluation suite or AWS's emulator no longer gives what src/main/resources/aws/iam-quota-refusals.json vendors (network)
	$(PYTHON) tools/aws/fetch_iam_quota_refusals.py --verify

iam-validation-answers-fetch: ## Read what IAM and STS answer a request member breaking its constraints, and every other refusal, from AWS's evaluation suite and AWS's emulator, into src/main/resources/aws/iam-validation-answers.json (network; commit the result, then run aws-data-sync-botocore)
	$(PYTHON) tools/aws/fetch_iam_validation_answers.py

iam-validation-answers-verify: ## Fail when AWS's evaluation suite or AWS's emulator no longer gives what src/main/resources/aws/iam-validation-answers.json vendors (network)
	$(PYTHON) tools/aws/fetch_iam_validation_answers.py --verify

scheduler-role-trust-fetch: ## Read what EventBridge Scheduler assumes a schedule's role with, from its user guide, into src/main/resources/aws/scheduler-role-trust.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_scheduler_role_trust.py

scheduler-role-trust-verify: ## Fail when the guide no longer says what src/main/resources/aws/scheduler-role-trust.json vendors (network)
	$(PYTHON) tools/aws/fetch_scheduler_role_trust.py --verify

sam-policies-fetch: ## Read the policies AWS's SAM translator writes into the template it generates, from its source, into src/main/resources/aws/sam-policies.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_sam_policies.py

sam-policies-verify: ## Fail when the SAM translator no longer writes the policies src/main/resources/aws/sam-policies.json vendors (network)
	$(PYTHON) tools/aws/fetch_sam_policies.py --verify

codebuild-sharing-actions-fetch: ## Read the actions the AWS CodeBuild User Guide shares a project and a report group with, into src/main/resources/aws/codebuild-sharing-actions.json (network)
	$(PYTHON) tools/aws/fetch_codebuild_sharing_actions.py

codebuild-sharing-actions-verify: ## Fail when the pages src/main/resources/aws/codebuild-sharing-actions.json vendors no longer say what the file does (network)
	$(PYTHON) tools/aws/fetch_codebuild_sharing_actions.py --verify

s3-policy-refusals-fetch: ## Read the size the S3 user guide limits each kind of policy to, what AWS's evaluation suite records S3 answering a policy past it, and the detail AWS's emulator records S3 locating a refused statement with, into src/main/resources/aws/s3-policy-refusals.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_s3_policy_refusals.py

s3-policy-refusals-verify: ## Fail when the pages, checks and record src/main/resources/aws/s3-policy-refusals.json vendors no longer say what the file does (network)
	$(PYTHON) tools/aws/fetch_s3_policy_refusals.py --verify

sts-policy-arn-answers-fetch: ## Read what AWS's evaluation suite records STS answering the managed session policies a request names, into src/main/resources/aws/sts-policy-arn-answers.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_sts_policy_arn_answers.py

sts-policy-arn-answers-verify: ## Fail when AWS's evaluation suite no longer records what src/main/resources/aws/sts-policy-arn-answers.json says (network)
	$(PYTHON) tools/aws/fetch_sts_policy_arn_answers.py --verify

dynamodb-stream-view-type-fetch: ## Read what AWS says of changing a DynamoDB stream's view type into tools/aws/sources/dynamodb-stream-view-type.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_dynamodb_stream_view_type.py

dynamodb-stream-view-type-verify: ## Fail when the pages tools/aws/sources/dynamodb-stream-view-type.json vendors no longer say what the file does (network)
	$(PYTHON) tools/aws/fetch_dynamodb_stream_view_type.py --verify

dynamodb-throttling-fetch: ## Read what AWS says of throttling a hot partition key of DynamoDB into tools/aws/sources/dynamodb-throttling.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_dynamodb_throttling.py

dynamodb-throttling-verify: ## Fail when the pages tools/aws/sources/dynamodb-throttling.json vendors no longer say what the file does (network)
	$(PYTHON) tools/aws/fetch_dynamodb_throttling.py --verify

client-tokens-fetch: ## Read what AWS says of a request repeated with its client token into tools/aws/sources/client-tokens.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_client_tokens.py

client-tokens-verify: ## Fail when the pages tools/aws/sources/client-tokens.json vendors no longer say what the file does (network)
	$(PYTHON) tools/aws/fetch_client_tokens.py --verify

stepfunctions-sdk-integrations-fetch: ## Read the AWS SDK services and operations Step Functions integrates with, as its guide says, into tools/aws/sources/stepfunctions-sdk-integrations.json (network; commit the result, then make aws-data-sync-botocore)
	$(PYTHON) tools/aws/fetch_stepfunctions_sdk_integrations.py

stepfunctions-sdk-integrations-verify: ## Fail when the Step Functions guide no longer says what tools/aws/sources/stepfunctions-sdk-integrations.json does (network)
	$(PYTHON) tools/aws/fetch_stepfunctions_sdk_integrations.py --verify

scheduler-templated-targets-fetch: ## Read the templated targets of EventBridge Scheduler, their operations and parameters members, and the dead-letter queue permission, as its guide says, into tools/aws/sources/scheduler-templated-targets.json (network; commit the result, then make aws-data-sync-botocore)
	$(PYTHON) tools/aws/fetch_scheduler_templated_targets.py

scheduler-templated-targets-verify: ## Fail when the EventBridge Scheduler guide no longer says what tools/aws/sources/scheduler-templated-targets.json does (network)
	$(PYTHON) tools/aws/fetch_scheduler_templated_targets.py --verify

scheduler-unsupported-actions-fetch: ## Read the API action prefixes EventBridge Scheduler does not support, as its guide says, into tools/aws/sources/scheduler-unsupported-actions.json (network; commit the result, then make aws-data-sync-botocore)
	$(PYTHON) tools/aws/fetch_scheduler_unsupported_actions.py

scheduler-unsupported-actions-verify: ## Fail when the EventBridge Scheduler guide no longer says what tools/aws/sources/scheduler-unsupported-actions.json does (network)
	$(PYTHON) tools/aws/fetch_scheduler_unsupported_actions.py --verify

.PHONY: tagging-api-request-keys-fetch
tagging-api-request-keys-fetch: ## Read the request-tag keys the Service Reference lists for the actions and types of the tagging API action table into tools/aws/sources/tagging-api-request-keys.json (network; commit the result, then make iam-tagging-api-actions-sync)
	$(PYTHON) tools/aws/fetch_tagging_api_request_keys.py

slr-audit: ## Print the service-linked role table, marking names that are not derivable
	@$(PYTHON) tools/slr/service_linked_roles.py --audit

slr-test: ## Run the service-linked role tooling's unit tests
	$(PYTHON) -m pytest tools/slr -q

snapshot-mine: ## Print the answers a LocalStack checkout's AWS-validated snapshots carry (LOCALSTACK=<checkout>)
	@test -n "$(LOCALSTACK)" || { \
		echo "error: set LOCALSTACK to a LocalStack checkout, which this repository does not vendor"; \
		echo "       git clone --depth 1 https://github.com/localstack/localstack ../localstack"; \
		exit 1; \
	}
	$(PYTHON) tools/aws-capture/localstack/mine_snapshot_messages.py --localstack "$(LOCALSTACK)" $(MINE_ARGS)

snapshot-mine-test: ## Run the snapshot miner's unit tests
	$(PYTHON) -m pytest tools/aws-capture/localstack -q

botocore-bump: ## Bump the botocore pin to VERSION, move local/aws/botocore to that tag and regenerate the botocore-derived AWS data
	@test -n "$(VERSION)" || { echo "usage: make botocore-bump VERSION=<botocore release, e.g. 1.43.118>"; exit 2; }
	@test -d local/aws/botocore/.git || { echo "error: local/aws/botocore is not checked out"; exit 1; }
	@test -z "$$(git -C local/aws/botocore status --porcelain)" || { echo "error: local/aws/botocore has local changes"; exit 1; }
	git -C local/aws/botocore fetch --depth 1 --no-tags origin "refs/tags/$(VERSION)"
	git -C local/aws/botocore switch --detach --quiet FETCH_HEAD
	@grep -q "__version__ = '$(VERSION)'" local/aws/botocore/botocore/__init__.py || { \
		echo "error: local/aws/botocore at refs/tags/$(VERSION) does not report version $(VERSION)"; exit 1; }
	sed -i.bak 's/^botocore==.*/botocore==$(VERSION)/' tools/aws/requirements.txt && rm tools/aws/requirements.txt.bak
	$(MAKE) --no-print-directory aws-data-sync-botocore
	$(MAKE) --no-print-directory aws-data-check-botocore

aws-data-sync: ## Regenerate src/main/resources/aws/*.json and the IAM managed-policy catalog from local/aws (commit the result)
	$(PYTHON) tools/aws/regen_partitions.py
	$(MAKE) --no-print-directory aws-data-sync-botocore
	$(PYTHON) tools/aws/regen_region_facts.py
	$(PYTHON) tools/aws/regen_rds_ca_certificates.py
	$(PYTHON) tools/aws/regen_managed_policies.py

aws-data-sync-botocore: ## Regenerate only the AWS data derived from botocore, so a bump picks up nothing from the other local/aws sources
	$(PYTHON) tools/aws/regen_partitions.py --carry-region-flags
	$(PYTHON) tools/aws/regen_dynamodb_shapes.py
	$(PYTHON) tools/aws/regen_dynamodbstreams_shapes.py
	$(PYTHON) tools/aws/regen_elasticbeanstalk_shapes.py
	$(PYTHON) tools/aws/regen_redshift_serverless_shapes.py
	$(PYTHON) tools/aws/regen_resource_groups_shapes.py
	$(PYTHON) tools/aws/regen_logs_delivery_shapes.py
	$(PYTHON) tools/aws/regen_wafv2_shapes.py
	$(PYTHON) tools/aws/regen_wafv2_api_key_shapes.py
	$(PYTHON) tools/aws/regen_ecr_shapes.py
	$(PYTHON) tools/aws/regen_kms_shapes.py
	$(PYTHON) tools/aws/regen_codeartifact_shapes.py
	$(PYTHON) tools/aws/regen_lambda_microvm_shapes.py
	$(PYTHON) tools/aws/regen_lambda_request_shapes.py
	$(PYTHON) tools/aws/regen_athena_shapes.py
	$(PYTHON) tools/aws/regen_amp_shapes.py
	$(PYTHON) tools/aws/regen_cognito_shapes.py
	$(PYTHON) tools/aws/regen_cur_shapes.py
	$(PYTHON) tools/aws/regen_stepfunctions_shapes.py
	$(PYTHON) tools/aws/regen_scheduler_shapes.py
	$(PYTHON) tools/aws/regen_firehose_shapes.py
	$(PYTHON) tools/aws/regen_pricing_shapes.py
	$(PYTHON) tools/aws/regen_emr_containers_shapes.py
	$(PYTHON) tools/aws/regen_bedrock_shapes.py
	$(PYTHON) tools/aws/regen_bedrock_runtime_shapes.py
	$(PYTHON) tools/aws/regen_account_shapes.py
	$(PYTHON) tools/aws/regen_acm_shapes.py
	$(PYTHON) tools/aws/regen_bcm_data_exports_shapes.py
	$(PYTHON) tools/aws/regen_translate_shapes.py
	$(PYTHON) tools/aws/regen_marketplace_reporting_shapes.py
	$(PYTHON) tools/aws/regen_bcm_pricing_calculator_shapes.py
	$(PYTHON) tools/aws/regen_marketplace_discovery_shapes.py
	$(PYTHON) tools/aws/regen_accessanalyzer_shapes.py
	$(PYTHON) tools/aws/regen_detective_shapes.py
	$(PYTHON) tools/aws/regen_appintegrations_shapes.py
	$(PYTHON) tools/aws/regen_ce_shapes.py
	$(PYTHON) tools/aws/regen_rum_shapes.py
	$(PYTHON) tools/aws/regen_servicequotas_shapes.py
	$(PYTHON) tools/aws/regen_autoscaling_shapes.py
	$(PYTHON) tools/aws/regen_tagging_shapes.py
	$(PYTHON) tools/aws/regen_opensearch_shapes.py
	$(PYTHON) tools/aws/regen_elasticsearch_shapes.py
	$(PYTHON) tools/aws/regen_route53_shapes.py
	$(PYTHON) tools/aws/regen_control_catalog_shapes.py
	$(PYTHON) tools/aws/regen_cloudcontrol_shapes.py
	$(PYTHON) tools/aws/regen_mwaa_shapes.py
	$(PYTHON) tools/aws/regen_textract_shapes.py
	$(PYTHON) tools/aws/regen_amplify_shapes.py
	$(PYTHON) tools/aws/regen_amplifybackend_shapes.py
	$(PYTHON) tools/aws/regen_amplifygen3_shapes.py
	$(PYTHON) tools/aws/regen_amplifyuibuilder_shapes.py
	$(PYTHON) tools/aws/regen_kinesisanalytics_shapes.py
	$(PYTHON) tools/aws/regen_kinesisvideo_shapes.py
	$(PYTHON) tools/aws/regen_s3vectors_shapes.py
	$(PYTHON) tools/aws/regen_cloudwatch_shapes.py
	$(PYTHON) tools/aws/regen_sagemaker_endpoint_config_shapes.py
	$(PYTHON) tools/aws/regen_sagemaker_training_job_shapes.py
	$(PYTHON) tools/aws/regen_sagemaker_processing_job_shapes.py
	$(PYTHON) tools/aws/regen_sagemaker_runtime_shapes.py
	$(PYTHON) tools/aws/regen_xray_shapes.py
	$(PYTHON) tools/aws/regen_payment_cryptography_shapes.py
	$(PYTHON) tools/aws/regen_payment_cryptography_data_shapes.py
	$(PYTHON) tools/aws/regen_identitystore_shapes.py
	$(PYTHON) tools/aws/regen_cognito_identity_shapes.py
	$(PYTHON) tools/aws/regen_appconfig_shapes.py
	$(PYTHON) tools/aws/regen_cloudfront_keyvaluestore_shapes.py
	$(PYTHON) tools/aws/regen_transcribe_shapes.py
	$(PYTHON) tools/aws/regen_cloudmap_shapes.py
	$(PYTHON) tools/aws/regen_globalaccelerator_shapes.py
	$(PYTHON) tools/aws/regen_securityhub_shapes.py
	$(PYTHON) tools/aws/regen_rekognition_shapes.py
	$(PYTHON) tools/aws/regen_kinesis_shapes.py
	$(PYTHON) tools/aws/regen_eventbridgev2_shapes.py
	$(PYTHON) tools/aws/regen_config_shapes.py
	$(PYTHON) tools/aws/regen_iam_shapes.py
	$(PYTHON) tools/aws/regen_sts_shapes.py
	$(PYTHON) tools/aws/regen_apigateway_types.py
	$(PYTHON) tools/aws/regen_sesv2_shapes.py
	$(PYTHON) tools/aws/regen_sesv2_multi_region_endpoint_shapes.py
	$(PYTHON) tools/aws/regen_apigateway_shapes.py
	$(PYTHON) tools/aws/regen_apigateway_documentation_shapes.py
	$(PYTHON) tools/aws/regen_apigateway_stage_shapes.py
	$(PYTHON) tools/aws/regen_ecs_shapes.py
	$(PYTHON) tools/aws/regen_eks_shapes.py
	$(PYTHON) tools/aws/regen_backup_shapes.py
	$(PYTHON) tools/aws/regen_codebuild_shapes.py
	$(PYTHON) tools/aws/regen_codebuild_constraint_shapes.py
	$(PYTHON) tools/aws/regen_ssm_shapes.py
	$(PYTHON) tools/aws/regen_secretsmanager_shapes.py
	$(PYTHON) tools/aws/regen_memorydb_shapes.py
	$(PYTHON) tools/aws/regen_sqs_shapes.py
	$(PYTHON) tools/aws/regen_organizations_shapes.py
	$(PYTHON) tools/aws/regen_emr_serverless_shapes.py
	$(PYTHON) tools/aws/regen_rpcv2_cbor_shapes.py
	$(PYTHON) tools/aws/regen_query_services.py
	$(PYTHON) tools/aws/regen_eventbridgev2_universal_targets.py
	$(PYTHON) tools/aws/regen_sdk_models.py
	$(PYTHON) tools/aws/regen_rest_routes.py
	$(PYTHON) tools/aws/regen_iam_paginators.py
	$(PYTHON) tools/aws/regen_iam_no_auth_operations.py
	$(PYTHON) tools/aws/regen_iam_cloudtrail_shapes.py
	$(PYTHON) tools/aws/regen_network_firewall_shapes.py
	$(PYTHON) tools/aws/regen_sts_cloudtrail_shapes.py

aws-data-check: aws-data-check-botocore ## CI gate: the vendored AWS data must match a fresh generation
	@$(PYTHON) tools/aws/regen_partitions.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/partitions.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_region_facts.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/region-facts.json is out of date or malformed."; \
		echo "       Run 'make aws-data-sync' with local/aws checked out and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_rds_ca_certificates.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/rds-ca-certificates.json is out of date or malformed."; \
		echo "       Run 'tools/aws/regen_rds_ca_certificates.py --download', then 'make aws-data-sync', and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_managed_policies.py --check || { \
		echo ""; \
		echo "error: the IAM managed-policy catalog (src/main/resources/iam/managed-polic*) is out of date or malformed."; \
		echo "       Run 'make aws-data-sync' with local/aws checked out and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_eks_addon_versions.py --check || { \
		echo ""; \
		echo "error: src/main/resources/eks/addon-versions.json is malformed or misses an add-on or Kubernetes version."; \
		echo "       Run 'make eks-addons-sync' and commit the result."; \
		exit 1; \
	}

aws-data-check-botocore: ## The AWS data derived from botocore must match a fresh generation
	@$(PYTHON) tools/aws/regen_partitions.py --check --carry-region-flags || { \
		echo ""; \
		echo "error: src/main/resources/aws/partitions.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_dynamodb_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/dynamodb-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_dynamodbstreams_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/dynamodbstreams-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_elasticbeanstalk_shapes.py --check || { \
		echo "error: Elastic Beanstalk request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_iam_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_sts_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/sts-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_redshift_serverless_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/redshift-serverless-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_resource_groups_shapes.py --check || { \
		echo "error: Resource Groups request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_wafv2_shapes.py --check || { \
		echo "error: WAFv2 request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_wafv2_api_key_shapes.py --check || { \
		echo "error: WAFv2 request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_logs_delivery_shapes.py --check || { \
		echo "error: Logs delivery request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_ecr_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/ecr-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_kms_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/kms-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_codeartifact_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/codeartifact-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_lambda_microvm_shapes.py --check || { \
		echo "error: MicroVM image request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_lambda_request_shapes.py --check || { \
		echo "error: Lambda request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_athena_shapes.py --check || { \
		echo "error: Athena request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_amp_shapes.py --check || { \
		echo "error: Amazon Managed Service for Prometheus request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_cognito_shapes.py --check || { \
		echo "error: Cognito request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_cur_shapes.py --check || { \
		echo "error: CUR request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_stepfunctions_shapes.py --check || { \
		echo "error: Step Functions request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_scheduler_shapes.py --check || { \
		echo "error: Scheduler request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_firehose_shapes.py --check || { \
		echo "error: Firehose request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_pricing_shapes.py --check || { \
		echo "error: Pricing request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_emr_containers_shapes.py --check || { \
		echo "error: EMR on EKS request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_bedrock_shapes.py --check || { \
		echo "error: Bedrock request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_bedrock_runtime_shapes.py --check || { \
		echo "error: Bedrock Runtime request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_account_shapes.py --check || { \
		echo "error: Account Management request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_acm_shapes.py --check || { \
		echo "error: ACM request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_bcm_data_exports_shapes.py --check || { \
		echo "error: BCM Data Exports request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_translate_shapes.py --check || { \
		echo "error: Translate request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_marketplace_reporting_shapes.py --check || { \
		echo "error: Marketplace Reporting request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_bcm_pricing_calculator_shapes.py --check || { \
		echo "error: BCM Pricing Calculator request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_marketplace_discovery_shapes.py --check || { \
		echo "error: Marketplace Discovery request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_accessanalyzer_shapes.py --check || { \
		echo "error: Access Analyzer request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_detective_shapes.py --check || { \
		echo "error: Detective request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_appintegrations_shapes.py --check || { \
		echo "error: AppIntegrations request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_ce_shapes.py --check || { \
		echo "error: Cost Explorer request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_rum_shapes.py --check || { \
		echo "error: CloudWatch RUM request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_servicequotas_shapes.py --check || { \
		echo "error: Service Quotas request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_autoscaling_shapes.py --check || { \
		echo "error: Auto Scaling request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_tagging_shapes.py --check || { \
		echo "error: Resource Groups Tagging API request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_opensearch_shapes.py --check || { \
		echo "error: OpenSearch Service request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_elasticsearch_shapes.py --check || { \
		echo "error: legacy Elasticsearch Service request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_route53_shapes.py --check || { \
		echo "error: Route 53 request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_control_catalog_shapes.py --check || { \
		echo "error: AWS Control Catalog request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_cloudcontrol_shapes.py --check || { \
		echo "error: Cloud Control API request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_mwaa_shapes.py --check || { \
		echo "error: Amazon MWAA request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_textract_shapes.py --check || { \
		echo "error: Textract request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_amplify_shapes.py --check || { \
		echo "error: AWS Amplify request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_amplifybackend_shapes.py --check || { \
		echo "error: Amplify Backend request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_amplifygen3_shapes.py --check || { \
		echo "error: Amplify Gen 3 request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_amplifyuibuilder_shapes.py --check || { \
		echo "error: Amplify UI Builder request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_kinesisanalytics_shapes.py --check || { \
		echo "error: Managed Service for Apache Flink request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_kinesisvideo_shapes.py --check || { \
		echo "error: Kinesis Video Streams request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_s3vectors_shapes.py --check || { \
		echo "error: S3 Vectors request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_cloudwatch_shapes.py --check || { \
		echo "error: CloudWatch request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_sagemaker_endpoint_config_shapes.py --check || { \
		echo "error: SageMaker endpoint configuration request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_sagemaker_training_job_shapes.py --check || { \
		echo "error: SageMaker training job request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_sagemaker_processing_job_shapes.py --check || { \
		echo "error: SageMaker processing job request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_xray_shapes.py --check || { \
		echo "error: X-Ray request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_sagemaker_runtime_shapes.py --check || { \
		echo "error: SageMaker Runtime request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_payment_cryptography_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/payment-cryptography-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_payment_cryptography_data_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/payment-cryptography-data-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_identitystore_shapes.py --check || { \
		echo "error: Identity Store request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_cognito_identity_shapes.py --check || { \
		echo "error: Cognito Identity request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_appconfig_shapes.py --check || { \
		echo "error: AppConfig request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_globalaccelerator_shapes.py --check || { \
		echo "error: Global Accelerator request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_cloudmap_shapes.py --check || { \
		echo "error: Cloud Map request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_cloudfront_keyvaluestore_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/cloudfront-keyvaluestore-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_transcribe_shapes.py --check || { \
		echo "error: Transcribe request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_securityhub_shapes.py --check || { \
		echo "error: Security Hub request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_rekognition_shapes.py --check || { \
		echo "error: Rekognition request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_kinesis_shapes.py --check || { \
		echo "error: Kinesis request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_eventbridgev2_shapes.py --check || { \
		echo "error: EventBridge V2 request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_config_shapes.py --check || { \
		echo "error: AWS Config request shapes are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_apigateway_types.py --check || { \
		echo "error: API Gateway integration types are out of date; run 'make aws-data-sync'."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_sesv2_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/sesv2-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_sesv2_multi_region_endpoint_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/sesv2-multi-region-endpoint-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_apigateway_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/apigateway-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_apigateway_documentation_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/apigateway-documentation-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_apigateway_stage_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/apigateway-stage-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_ecs_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/ecs-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_eks_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/eks-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_backup_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/backup-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_codebuild_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/codebuild-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_codebuild_constraint_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/codebuild-request-constraints.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_ssm_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/ssm-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_secretsmanager_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/secretsmanager-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_memorydb_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/memorydb-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_sqs_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/sqs-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_organizations_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/organizations-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_emr_serverless_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/emr-serverless-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_rpcv2_cbor_shapes.py --check || { \
		echo "error: RPC v2 CBOR wire shapes are stale; run make aws-data-sync-botocore."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_query_services.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/query-services.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_eventbridgev2_universal_targets.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/eventbridgev2-universal-targets.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_sdk_models.py --check || { \
		echo ""; \
		echo "error: src/main/aws-sdk-models is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_rest_routes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/rest-routes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_iam_paginators.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-paginators.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_iam_no_auth_operations.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-no-auth-operations.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_iam_cloudtrail_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-cloudtrail-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(PYTHON) tools/aws/regen_network_firewall_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/network-firewall-request-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(MAKE) --no-print-directory cloudtrail-s3-data-events-check
	@$(MAKE) --no-print-directory cloudtrail-read-only-operations-check
	@$(MAKE) --no-print-directory public-access-trusted-keys-check
	@$(MAKE) --no-print-directory sns-source-owner-check
	@$(MAKE) --no-print-directory lambda-permission-conditions-check
	@$(MAKE) --no-print-directory sns-default-topic-policy-check
	@$(MAKE) --no-print-directory role-trust-policies-check
	@$(MAKE) --no-print-directory iam-global-condition-keys-check
	@$(MAKE) --no-print-directory iam-principal-types-check
	@$(MAKE) --no-print-directory iam-access-denied-forms-check
	@$(MAKE) --no-print-directory cloudcontrol-handler-requests-check
	@$(MAKE) --no-print-directory iot-policy-variables-check
	@$(MAKE) --no-print-directory cloudwatch-otel-enrichment-check
	@$(MAKE) --no-print-directory elasticache-otel-metrics-check
	@$(MAKE) --no-print-directory bcm-data-exports-tables-check
	@$(MAKE) --no-print-directory aps-prometheus-apis-check
	@$(MAKE) --no-print-directory aps-quotas-check
	@$(MAKE) --no-print-directory aps-default-scraper-configuration-check
	@$(MAKE) --no-print-directory aps-eks-access-entry-check
	@$(MAKE) --no-print-directory eks-access-policy-permissions-check
	@$(MAKE) --no-print-directory aps-scraper-limitations-check
	@$(MAKE) --no-print-directory aps-cloudwatch-metrics-check
	@$(PYTHON) tools/aws/regen_sts_cloudtrail_shapes.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/sts-cloudtrail-shapes.json is out of date."; \
		echo "       Run 'make aws-data-sync' and commit the result."; \
		exit 1; \
	}
	@$(MAKE) --no-print-directory iam-passed-roles-check
	@$(MAKE) --no-print-directory iam-passed-network-connectors-check
	@$(MAKE) --no-print-directory iam-tag-on-create-check
	@$(MAKE) --no-print-directory iam-request-resources-check
	@$(MAKE) --no-print-directory iam-tagging-api-actions-check

eks-addons-sync: ## Regenerate src/main/resources/eks/addon-versions.json from EKS (needs AWS credentials; commit the result)
	$(PYTHON) tools/aws/regen_eks_addon_versions.py

aws-data-test: ## Run the AWS data generators' unit tests
	$(PYTHON) -m pytest tools/aws -q

aws-capture-test: ## Run the AWS oracle capture tools' offline unit tests
	$(PYTHON) -m pytest tools/aws-capture -q

iam-namespaces-sync: ## Regenerate src/main/resources/aws/iam-service-namespaces.json from AWS (commit the result)
	$(PYTHON) tools/aws/regen_service_namespaces.py

iam-namespaces-check: ## CI gate (offline): the vendored IAM namespace list must be well-formed
	@$(PYTHON) tools/aws/regen_service_namespaces.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-service-namespaces.json is malformed."; \
		echo "       Run 'make iam-namespaces-sync' and commit the result."; \
		exit 1; \
	}

iam-namespaces-verify: ## CI gate (online): every vendored IAM namespace must still exist upstream
	@$(PYTHON) tools/aws/regen_service_namespaces.py --verify; status=$$?; \
	if [ $$status -eq 2 ]; then \
		echo ""; \
		echo "error: could not reach AWS's service reference index, so nothing was verified."; \
		exit 1; \
	elif [ $$status -ne 0 ]; then \
		echo ""; \
		echo "error: the vendored IAM namespace list names a service AWS does not publish."; \
		echo "       Run 'make iam-namespaces-sync' and commit the result."; \
		exit 1; \
	fi

iam-namespaces-test: ## Run the IAM namespace generator's unit tests
	$(PYTHON) -m pytest tools/aws/test_regen_service_namespaces.py -q

iam-action-resources-sync: ## Regenerate src/main/resources/aws/iam-action-resources.json from AWS (commit the result)
	$(PYTHON) tools/aws/regen_iam_action_resources.py

iam-action-resources-check: ## CI gate (offline): the vendored IAM action resource map must be well-formed
	@$(PYTHON) tools/aws/regen_iam_action_resources.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-action-resources.json is malformed."; \
		echo "       Run 'make iam-action-resources-sync' and commit the result."; \
		exit 1; \
	}

iam-action-resources-verify: ## CI gate (online): every vendored IAM action resource must match AWS
	@$(PYTHON) tools/aws/regen_iam_action_resources.py --verify; status=$$?; \
	if [ $$status -eq 2 ]; then \
		echo ""; \
		echo "error: could not reach AWS's IAM service reference, so nothing was verified."; \
		exit 1; \
	elif [ $$status -ne 0 ]; then \
		echo ""; \
		echo "error: the vendored IAM action resource map claims a resource AWS does not use,"; \
		echo "       so enforcement would authorize against the wrong thing."; \
		echo "       Run 'make iam-action-resources-sync' and commit the result."; \
		exit 1; \
	fi

# The paths each upstream check covers: its vendored file, its tests, its generator and the modules
# that generator imports. Given CHANGED, the paths a pull request changes, iam-data-verify runs only
# the checks covering one of them, so a pull request is not failed by drift in a file it leaves
# alone; without it, as on the weekly run, it runs every check. A changed module under tools/ also
# selects every check whose list names a module importing it, at any depth, as
# tools/aws/import_closure.py reads the imports from their source, so a list need not name a module
# its scripts import.
# CHANGED_FILE carries the same paths without putting a large diff in argv or the environment.
# The Service Reference documents every one of those generators reads come through fetch_references, which gives a
# namespace listing no operation those its vendored pages pair its actions with (S3 Express One Zone's) or those the
# other documents list its actions for (S3 Object Lambda's).
IAM_PASSED_ROLES_GENERATOR := tools/aws/regen_iam_passed_roles.py tools/aws/regen_iam_authorized_actions.py \
	tools/aws/regen_partitions.py tools/aws/regen_query_services.py tools/aws/regen_rest_routes.py \
	tools/aws/sources/s3express-permissions.json tools/aws/sources/s3-object-lambda.json
IAM_NAMESPACES_PATHS := src/main/resources/aws/iam-service-namespaces.json \
	tools/aws/regen_service_namespaces.py tools/aws/test_regen_service_namespaces.py
IAM_ACTION_RESOURCES_PATHS := src/main/resources/aws/iam-action-resources.json \
	tools/aws/regen_iam_action_resources.py tools/aws/test_regen_iam_action_resources.py
# The generator reads botocore's models, those of the pinned botocore, through the modules it imports, so they and the
# pin are its sources too, and the managed policy catalog's documents, which hold the policy a guide names.
IAM_AUTHORIZED_ACTIONS_PATHS := src/main/resources/aws/iam-authorized-actions.json \
	tools/aws/regen_iam_authorized_actions.py tools/aws/test_regen_iam_authorized_actions.py \
	tools/aws/regen_partitions.py tools/aws/regen_query_services.py tools/aws/regen_rest_routes.py \
	tools/aws/regen_iam_request_resources.py tools/aws/requirements.txt \
	src/main/resources/aws/rest-routes.json tools/aws/sources/s3-required-actions.json \
	tools/aws/fetch_s3_required_actions.py tools/aws/test_fetch_s3_required_actions.py \
	tools/aws/sources/s3-api-permissions.json tools/aws/fetch_s3_api_permissions.py \
	tools/aws/test_fetch_s3_api_permissions.py \
	tools/aws/sources/s3tables-required-permissions.json tools/aws/fetch_s3tables_required_permissions.py \
	tools/aws/test_fetch_s3tables_required_permissions.py \
	tools/aws/sources/s3express-permissions.json tools/aws/fetch_s3express_permissions.py \
	tools/aws/test_fetch_s3express_permissions.py \
	tools/aws/sources/s3-object-lambda.json tools/aws/fetch_s3_object_lambda.py \
	tools/aws/test_fetch_s3_object_lambda.py tools/aws/fetch_aps_prometheus_routes.py \
	tools/aws/sources/dynamodb-required-permissions.json tools/aws/fetch_dynamodb_required_permissions.py \
	tools/aws/test_fetch_dynamodb_required_permissions.py tools/aws/fetch_dynamodb_permissions.py \
	tools/aws/sources/dynamodb-global-tables-permissions.json tools/aws/fetch_dynamodb_global_tables_permissions.py \
	tools/aws/test_fetch_dynamodb_global_tables_permissions.py \
	tools/aws/sources/stepfunctions-version-permissions.json tools/aws/fetch_stepfunctions_version_permissions.py \
	tools/aws/test_fetch_stepfunctions_version_permissions.py \
	tools/aws/sources/s3-post-object-permissions.json tools/aws/fetch_s3_post_object_permissions.py \
	tools/aws/test_fetch_s3_post_object_permissions.py tools/aws/fetch_eks_conditions.py \
	tools/aws/test_fetch_eks_conditions.py \
	tools/aws/sources/service-principal-grants.json tools/aws/fetch_service_principal_grants.py \
	tools/aws/test_fetch_service_principal_grants.py \
	tools/aws/sources/s3-encryption-context.json tools/aws/fetch_s3_encryption_context.py \
	tools/aws/test_fetch_s3_encryption_context.py \
	tools/aws/sources/s3-conditional-requests.json tools/aws/fetch_s3_conditional_requests.py \
	tools/aws/test_fetch_s3_conditional_requests.py \
	tools/aws/sources/stepfunctions-kms-permissions.json tools/aws/fetch_stepfunctions_kms_permissions.py \
	tools/aws/test_fetch_stepfunctions_kms_permissions.py \
	tools/aws/sources/stepfunctions-task-permissions.json tools/aws/fetch_stepfunctions_task_permissions.py \
	tools/aws/test_fetch_stepfunctions_task_permissions.py \
	tools/aws/sources/rds-data-secret-permissions.json tools/aws/fetch_rds_data_secret_permissions.py \
	tools/aws/test_fetch_rds_data_secret_permissions.py \
	tools/aws/sources/vended-log-delivery-permissions.json tools/aws/fetch_vended_log_delivery_permissions.py \
	tools/aws/test_fetch_vended_log_delivery_permissions.py \
	tools/aws/sources/wafv2-association-permissions.json tools/aws/fetch_wafv2_association_permissions.py \
	tools/aws/test_fetch_wafv2_association_permissions.py \
	tools/aws/sources/amplifygen3-integration-permissions.json \
	tools/aws/fetch_amplifygen3_integration_permissions.py \
	tools/aws/test_fetch_amplifygen3_integration_permissions.py \
	tools/aws/sources/secretsmanager-kms-permissions.json tools/aws/fetch_secretsmanager_kms_permissions.py \
	tools/aws/test_fetch_secretsmanager_kms_permissions.py \
	tools/aws/sources/ssm-kms-permissions.json tools/aws/fetch_ssm_kms_permissions.py \
	tools/aws/test_fetch_ssm_kms_permissions.py \
	tools/aws/sources/aps-kms-permissions.json tools/aws/fetch_aps_kms_permissions.py \
	tools/aws/test_fetch_aps_kms_permissions.py \
	tools/aws/sources/aps-kafka-exporter-access.json tools/aws/fetch_aps_kafka_exporter_access.py \
	tools/aws/test_fetch_aps_kafka_exporter_access.py \
	tools/aws/sources/mwaa-kms-permissions.json tools/aws/fetch_mwaa_kms_permissions.py \
	tools/aws/test_fetch_mwaa_kms_permissions.py src/main/resources/aws/cfn-handler-permissions.json \
	tools/aws/sources/dynamodb-kms-permissions.json tools/aws/fetch_dynamodb_kms_permissions.py \
	tools/aws/test_fetch_dynamodb_kms_permissions.py \
	tools/aws/sources/kinesis-kms-permissions.json tools/aws/fetch_kinesis_kms_permissions.py \
	tools/aws/test_fetch_kinesis_kms_permissions.py \
	tools/aws/sources/dynamodb-request-keys.json tools/aws/fetch_dynamodb_request_keys.py \
	tools/aws/test_fetch_dynamodb_request_keys.py tools/aws/sources/dynamodb-permissions.json \
	tools/aws/test_fetch_dynamodb_permissions.py \
	tools/aws/sources/ssm-secret-references.json tools/aws/fetch_ssm_secret_references.py \
	tools/aws/test_fetch_ssm_secret_references.py \
	tools/aws/sources/elbv2-access-log-delivery.json tools/aws/fetch_elbv2_access_log_delivery.py \
	tools/aws/test_fetch_elbv2_access_log_delivery.py \
	tools/aws/sources/s3vectors-server-logs.json tools/aws/fetch_s3vectors_server_logs.py \
	tools/aws/test_fetch_s3vectors_server_logs.py src/main/resources/aws/partitions.json \
	tools/aws/sources/bedrock-guardrail-policies.json \
	tools/aws/fetch_bedrock_guardrail_policies.py \
	tools/aws/test_fetch_bedrock_guardrail_policies.py \
	tools/aws/sources/iot-broker-permissions.json \
	tools/aws/fetch_iot_broker_permissions.py \
	tools/aws/test_fetch_iot_broker_permissions.py \
	tools/aws/sources/appsync-graphql-permissions.json \
	tools/aws/fetch_appsync_graphql_permissions.py \
	tools/aws/test_fetch_appsync_graphql_permissions.py \
	tools/aws/sources/cognito-ses-senders.json tools/aws/fetch_cognito_ses_senders.py \
	tools/aws/test_fetch_cognito_ses_senders.py \
	tools/aws/sources/ses-override-permissions.json tools/aws/fetch_ses_override_permissions.py \
	tools/aws/test_fetch_ses_override_permissions.py \
	tools/aws/sources/ses-deed-permissions.json tools/aws/fetch_ses_deed_permissions.py \
	tools/aws/test_fetch_ses_deed_permissions.py \
	tools/aws/sources/eventbridgev2-target-permissions.json \
	tools/aws/fetch_eventbridgev2_target_permissions.py \
	tools/aws/test_fetch_eventbridgev2_target_permissions.py \
	tools/aws/sources/eventbridge-rule-target-permissions.json \
	tools/aws/fetch_eventbridge_rule_target_permissions.py \
	tools/aws/test_fetch_eventbridge_rule_target_permissions.py \
	tools/aws/sources/eventbridge-dead-letter-codes.json \
	tools/aws/fetch_eventbridge_dead_letter_codes.py \
	tools/aws/test_fetch_eventbridge_dead_letter_codes.py \
	tools/aws/sources/mwaa-serverless-guide.json \
	tools/aws/fetch_mwaa_serverless_guide.py \
	tools/aws/test_fetch_mwaa_serverless_guide.py \
	tools/aws/sources/sts-source-identity.json tools/aws/fetch_sts_source_identity.py \
	tools/aws/test_fetch_sts_source_identity.py tools/aws/sources/sts-session-tags.json \
	tools/aws/fetch_sts_session_tags.py tools/aws/test_fetch_sts_session_tags.py \
	tools/aws/sources/sts-oidc-claim-keys.json tools/aws/fetch_sts_oidc_claim_keys.py \
	tools/aws/test_fetch_sts_oidc_claim_keys.py \
	tools/aws/sources/iam-shared-oidc-providers.json tools/aws/fetch_iam_shared_oidc_providers.py \
	tools/aws/test_fetch_iam_shared_oidc_providers.py \
	tools/aws/sources/cognito-guide.json tools/aws/fetch_cognito_guide.py tools/aws/test_fetch_cognito_guide.py \
	tools/aws/sources/rolesanywhere-guide.json tools/aws/fetch_rolesanywhere_guide.py \
	tools/aws/test_fetch_rolesanywhere_guide.py tools/aws/guide_corpus.py tools/aws/test_guide_corpus.py \
	tools/aws/sources/dsql-guide.json tools/aws/fetch_dsql_guide.py tools/aws/test_fetch_dsql_guide.py \
	tools/aws/sources/autoscaling-guide.json tools/aws/fetch_autoscaling_guide.py \
	tools/aws/test_fetch_autoscaling_guide.py \
	tools/aws/sources/cfn-template-reference.json tools/aws/fetch_cfn_template_reference.py \
	tools/aws/test_fetch_cfn_template_reference.py \
	tools/aws/sources/appsync-guide.json tools/aws/fetch_appsync_guide.py tools/aws/test_fetch_appsync_guide.py \
	tools/aws/sources/apigateway-guide.json tools/aws/fetch_apigateway_guide.py \
	tools/aws/test_fetch_apigateway_guide.py \
	tools/aws/sources/dms-guide.json tools/aws/fetch_dms_guide.py tools/aws/test_fetch_dms_guide.py \
	tools/aws/sources/redshift-database-guide.json tools/aws/fetch_redshift_database_guide.py \
	tools/aws/test_fetch_redshift_database_guide.py \
	tools/aws/sources/redshift-management-guide.json tools/aws/fetch_redshift_management_guide.py \
	tools/aws/test_fetch_redshift_management_guide.py \
	tools/aws/sources/quicksight-guide.json tools/aws/fetch_quicksight_guide.py tools/aws/test_fetch_quicksight_guide.py \
	tools/aws/sources/sts-web-identity-session-claims.json tools/aws/fetch_sts_web_identity_session_claims.py \
	tools/aws/test_fetch_sts_web_identity_session_claims.py \
	tools/aws/sources/secretsmanager-required-permissions.json tools/aws/fetch_secretsmanager_required_permissions.py \
	tools/aws/test_fetch_secretsmanager_required_permissions.py \
	tools/aws/sources/secretsmanager-cross-account-replication.json \
	tools/aws/fetch_secretsmanager_cross_account_replication.py \
	tools/aws/test_fetch_secretsmanager_cross_account_replication.py \
	tools/aws/sources/lambda-response-permissions.json tools/aws/fetch_lambda_response_permissions.py \
	tools/aws/test_fetch_lambda_response_permissions.py \
	tools/aws/sources/bedrock-runtime-required-actions.json tools/aws/fetch_bedrock_runtime_required_actions.py \
	tools/aws/test_fetch_bedrock_runtime_required_actions.py \
	tools/aws/sources/verifiedpermissions-required-actions.json \
	tools/aws/fetch_verifiedpermissions_required_actions.py \
	tools/aws/test_fetch_verifiedpermissions_required_actions.py \
	tools/aws/sources/cloudwatch-promql-permissions.json tools/aws/fetch_cloudwatch_promql_permissions.py \
	tools/aws/test_fetch_cloudwatch_promql_permissions.py \
	tools/aws/sources/lambda-function-url-permissions.json tools/aws/fetch_lambda_function_url_permissions.py \
	tools/aws/test_fetch_lambda_function_url_permissions.py \
	tools/aws/sources/apigateway-invoke-permissions.json tools/aws/fetch_apigateway_invoke_permissions.py \
	tools/aws/test_fetch_apigateway_invoke_permissions.py \
	tools/aws/sources/lambda-sqs-mapping-permissions.json tools/aws/fetch_lambda_sqs_mapping_permissions.py \
	tools/aws/test_fetch_lambda_sqs_mapping_permissions.py src/main/resources/iam/managed-policy-documents.json \
	tools/aws/sources/iam-auth-token-permissions.json tools/aws/fetch_iam_auth_token_permissions.py \
	tools/aws/test_fetch_iam_auth_token_permissions.py \
	tools/aws/sources/iam-bearer-token-permissions.json tools/aws/fetch_iam_bearer_token_permissions.py \
	tools/aws/test_fetch_iam_bearer_token_permissions.py \
	tools/aws/sources/required-together-permissions.json tools/aws/fetch_required_together_permissions.py \
	tools/aws/test_fetch_required_together_permissions.py tools/aws/sources/codeartifact-permissions.json \
	tools/aws/fetch_codeartifact_permissions.py tools/aws/test_fetch_codeartifact_permissions.py \
	tools/aws/sources/bedrock-reranking-permissions.json tools/aws/fetch_bedrock_reranking_permissions.py \
	tools/aws/test_fetch_bedrock_reranking_permissions.py \
	tools/aws/sources/bedrock-scope-permissions.json tools/aws/fetch_bedrock_scope_permissions.py \
	tools/aws/test_fetch_bedrock_scope_permissions.py tools/aws/fetch_bedrock_guardrail_conditions.py \
	tools/aws/fetch_eks_conditions.py tools/aws/vendored_sources.py tools/aws/test_vendored_sources.py \
	tools/aws/sources/bedrock-prompt-permissions.json tools/aws/fetch_bedrock_prompt_permissions.py \
	tools/aws/test_fetch_bedrock_prompt_permissions.py \
	tools/aws/sources/bedrock-guardrail-permissions.json tools/aws/fetch_bedrock_guardrail_permissions.py \
	tools/aws/test_fetch_bedrock_guardrail_permissions.py tools/aws/sources/bedrock-guardrail-condition-keys.json \
	tools/aws/sources/instance-scheduler-permissions.json tools/aws/fetch_instance_scheduler_permissions.py \
	tools/aws/test_fetch_instance_scheduler_permissions.py \
	tools/aws/sources/guide-permissions.json tools/aws/fetch_guide_permissions.py \
	tools/aws/test_fetch_guide_permissions.py tools/aws/sources/cli-examples.json tools/aws/fetch_cli_examples.py \
	tools/aws/test_fetch_cli_examples.py src/main/resources/aws/iam-request-resources.json \
	tools/aws/sources/apigateway-authorization.json tools/aws/fetch_apigateway_authorization.py \
	tools/aws/test_fetch_apigateway_authorization.py tools/aws/sources/apigateway-roles.json \
	tools/aws/fetch_apigateway_roles.py \
	tools/aws/sources/tagging-api-permissions.json tools/aws/fetch_tagging_api_permissions.py \
	tools/aws/test_fetch_tagging_api_permissions.py
IAM_PASSED_ROLES_PATHS := src/main/resources/aws/iam-passed-roles.json $(IAM_PASSED_ROLES_GENERATOR) \
	tools/aws/served_namespaces.py tools/aws/test_served_namespaces.py \
	src/main/resources/aws/iam-service-namespaces.json \
	tools/aws/fetch_aps_kms_permissions.py tools/aws/sources/appflow-roles.json \
	tools/aws/sources/partnercentral-roles.json tools/aws/sources/securitylake-roles.json \
	tools/aws/sources/ssm-quicksetup-roles.json \
	tools/aws/test_regen_iam_passed_roles.py tools/aws/sources/eks-roles.json tools/aws/fetch_eks_roles.py \
	tools/aws/test_fetch_eks_roles.py tools/aws/sources/emr-roles.json tools/aws/fetch_emr_roles.py \
	tools/aws/test_fetch_emr_roles.py tools/aws/sources/apigateway-roles.json tools/aws/fetch_apigateway_roles.py \
	tools/aws/test_fetch_apigateway_roles.py tools/aws/sources/batch-roles.json tools/aws/fetch_batch_roles.py \
	tools/aws/test_fetch_batch_roles.py tools/aws/sources/backup-roles.json tools/aws/fetch_backup_roles.py \
	tools/aws/test_fetch_backup_roles.py tools/aws/sources/bedrock-agentcore-roles.json \
	tools/aws/fetch_bedrock_agentcore_roles.py tools/aws/test_fetch_bedrock_agentcore_roles.py \
	tools/aws/sources/observabilityadmin-roles.json \
	tools/aws/fetch_observabilityadmin_roles.py tools/aws/test_fetch_observabilityadmin_roles.py \
	tools/aws/sources/aps-roles.json tools/aws/sources/autoscaling-roles.json \
	tools/aws/sources/cloudformation-roles.json \
	tools/aws/sources/budgets-roles.json tools/aws/sources/codepipeline-roles.json \
	tools/aws/sources/cognito-idp-roles.json tools/aws/sources/dms-roles.json tools/aws/sources/ec2-roles.json \
	tools/aws/sources/ecs-roles.json tools/aws/sources/es-roles.json \
	tools/aws/sources/firehose-roles.json tools/aws/sources/glue-roles.json tools/aws/sources/logs-roles.json \
	tools/aws/sources/pipes-roles.json tools/aws/sources/quicksight-roles.json \
	tools/aws/sources/rds-roles.json \
	tools/aws/sources/redshift-roles.json tools/aws/sources/redshift-serverless-roles.json \
	tools/aws/sources/sagemaker-roles.json \
	tools/aws/sources/servicecatalog-roles.json tools/aws/sources/sns-roles.json tools/aws/sources/ssm-roles.json \
	tools/aws/fetch_member_roles.py \
	tools/aws/test_fetch_member_roles.py
IAM_PASSED_NETWORK_CONNECTORS_PATHS := src/main/resources/aws/iam-passed-network-connectors.json \
	tools/aws/regen_iam_passed_network_connectors.py $(IAM_PASSED_ROLES_GENERATOR) \
	tools/aws/test_regen_iam_passed_network_connectors.py
IAM_TAG_ON_CREATE_PATHS := src/main/resources/aws/iam-tag-on-create.json tools/aws/regen_iam_tag_on_create.py \
	tools/aws/served_namespaces.py tools/aws/test_served_namespaces.py \
	src/main/resources/aws/iam-service-namespaces.json \
	$(IAM_PASSED_ROLES_GENERATOR) tools/aws/test_regen_iam_tag_on_create.py tools/aws/sources/rds-tag-actions.json \
	tools/aws/sources/rds-condition-keys.json tools/aws/fetch_rds_conditions.py tools/aws/test_fetch_rds_conditions.py \
	tools/aws/fetch_rds_tag_actions.py tools/aws/test_fetch_rds_tag_actions.py tools/aws/sources/s3tables-tag-keys.json \
	tools/aws/fetch_s3tables_tag_keys.py tools/aws/test_fetch_s3tables_tag_keys.py \
	tools/aws/sources/s3-object-tag-keys.json tools/aws/fetch_s3_object_tag_keys.py \
	tools/aws/test_fetch_s3_object_tag_keys.py tools/aws/vendored_sources.py \
	tools/aws/sources/s3-access-points.json tools/aws/fetch_s3_access_points.py \
	tools/aws/test_fetch_s3_access_points.py \
	tools/aws/sources/s3express-permissions.json tools/aws/fetch_s3express_permissions.py \
	tools/aws/test_fetch_s3express_permissions.py \
	tools/aws/sources/s3-object-lambda.json tools/aws/fetch_s3_object_lambda.py \
	tools/aws/test_fetch_s3_object_lambda.py tools/aws/fetch_aps_prometheus_routes.py \
	tools/aws/sources/s3-multi-region-access-points.json tools/aws/fetch_s3_multi_region_access_points.py \
	tools/aws/test_fetch_s3_multi_region_access_points.py \
	tools/aws/sources/tag-member-descriptions.json tools/aws/fetch_tag_member_descriptions.py \
	tools/aws/test_fetch_tag_member_descriptions.py tools/aws/fetch_eks_conditions.py \
	tools/aws/sources/query-member-names.json tools/aws/fetch_query_member_names.py \
	tools/aws/test_fetch_query_member_names.py tools/aws/regen_rest_routes.py tools/aws/regen_iam_request_resources.py
# The generator keys on the request resources table's ARN formats and reads the Service Reference through the
# authorized-actions generator, so those are its sources too.
IAM_TAGGING_API_ACTIONS_PATHS := src/main/resources/aws/iam-tagging-api-actions.json \
	tools/aws/regen_iam_tagging_api_actions.py tools/aws/test_regen_iam_tagging_api_actions.py \
	tools/aws/sources/tagging-api-permissions.json tools/aws/fetch_tagging_api_permissions.py \
	tools/aws/test_fetch_tagging_api_permissions.py tools/aws/vendored_sources.py \
	tools/aws/sources/tagging-api-request-keys.json tools/aws/fetch_tagging_api_request_keys.py \
	tools/aws/test_fetch_tagging_api_request_keys.py \
	tools/aws/fetch_eks_conditions.py \
	src/main/resources/aws/iam-request-resources.json src/main/resources/aws/iam-global-condition-keys.json \
	src/main/resources/aws/iam-authorized-actions.json \
	tools/aws/regen_iam_authorized_actions.py tools/aws/regen_partitions.py tools/aws/regen_query_services.py
DYNAMODB_CONDITION_KEYS_PATHS := src/main/resources/aws/dynamodb-condition-keys.json \
	tools/aws/regen_dynamodb_condition_keys.py tools/aws/test_regen_dynamodb_condition_keys.py \
	tools/aws/sources/dynamodb-request-keys.json tools/aws/fetch_dynamodb_request_keys.py \
	tools/aws/test_fetch_dynamodb_request_keys.py tools/aws/sources/dynamodb-permissions.json \
	tools/aws/fetch_dynamodb_permissions.py tools/aws/test_fetch_dynamodb_permissions.py \
	tools/aws/fetch_ses_sending_conditions.py \
	tools/aws/fetch_eks_conditions.py tools/aws/request_shapes.py tools/aws/vendored_sources.py \
	tools/aws/test_fetch_ses_sending_conditions.py tools/aws/test_vendored_sources.py tools/aws/requirements.txt \
	tools/aws/regen_partitions.py tools/aws/regen_query_services.py
IAM_CONDITION_KEYS_PATHS := src/main/resources/aws/iam-condition-keys.json \
	src/main/resources/aws/iam-request-resources.json src/main/resources/aws/iam-tag-on-create.json \
	tools/aws/regen_iam_condition_keys.py tools/aws/test_regen_iam_condition_keys.py \
	tools/aws/fetch_iam_account_property_namespaces.py tools/aws/sources/iam-account-property-namespaces.json \
	tools/aws/test_fetch_iam_account_property_namespaces.py \
	tools/aws/fetch_iam_condition_key_members.py tools/aws/sources/iam-condition-key-members.json \
	tools/aws/test_fetch_iam_condition_key_members.py tools/aws/fetch_eks_conditions.py \
	tools/aws/regen_partitions.py tools/aws/regen_query_services.py
S3CONTROL_TAG_CONDITION_KEYS_PATHS := src/main/resources/aws/s3control-tag-condition-keys.json \
	tools/aws/regen_s3control_tag_condition_keys.py tools/aws/test_regen_s3control_tag_condition_keys.py \
	tools/aws/sources/s3-equated-condition-keys.json tools/aws/fetch_s3_equated_condition_keys.py \
	tools/aws/test_fetch_s3_equated_condition_keys.py tools/aws/sources/s3-signing-condition-keys.json \
	tools/aws/fetch_s3_signing_condition_keys.py tools/aws/test_fetch_s3_signing_condition_keys.py \
	tools/aws/sources/s3-object-tag-keys.json tools/aws/fetch_s3_object_tag_keys.py \
	tools/aws/test_fetch_s3_object_tag_keys.py tools/aws/vendored_sources.py \
	tools/aws/fetch_eks_conditions.py tools/aws/regen_iam_tag_on_create.py $(IAM_PASSED_ROLES_GENERATOR)
REQUEST_CONDITION_KEYS_PATHS := src/main/resources/aws/request-condition-keys.json \
	tools/aws/regen_request_condition_keys.py tools/aws/test_regen_request_condition_keys.py \
	tools/aws/regen_iam_no_auth_operations.py \
	tools/aws/regen_dynamodb_condition_keys.py tools/aws/regen_iam_tag_on_create.py $(IAM_PASSED_ROLES_GENERATOR) \
	tools/aws/sources/eventbridge-condition-keys.json tools/aws/fetch_eventbridge_conditions.py \
	tools/aws/test_fetch_eventbridge_conditions.py tools/aws/sources/eks-condition-keys.json \
	tools/aws/fetch_eks_conditions.py tools/aws/test_fetch_eks_conditions.py \
	tools/aws/sources/route53-condition-keys.json tools/aws/fetch_route53_conditions.py \
	tools/aws/test_fetch_route53_conditions.py tools/aws/sources/sts-source-identity.json \
	tools/aws/fetch_sts_source_identity.py tools/aws/test_fetch_sts_source_identity.py \
	tools/aws/sources/ec2-attribute-condition-key.json tools/aws/fetch_ec2_attribute_key.py \
	tools/aws/test_fetch_ec2_attribute_key.py \
	tools/aws/sources/ec2-equated-condition-keys.json tools/aws/fetch_ec2_equated_condition_keys.py \
	tools/aws/test_fetch_ec2_equated_condition_keys.py \
	tools/aws/sources/lambda-condition-keys.json tools/aws/fetch_lambda_conditions.py \
	tools/aws/test_fetch_lambda_conditions.py tools/aws/sources/apigateway-condition-keys.json \
	tools/aws/fetch_apigateway_conditions.py tools/aws/test_fetch_apigateway_conditions.py \
	tools/aws/sources/ec2-instance-connect-tunnel-parameters.json \
	tools/aws/fetch_eic_tunnel_parameters.py tools/aws/test_fetch_eic_tunnel_parameters.py \
	tools/aws/sources/mwaa-airflow-access.json \
	tools/aws/fetch_mwaa_airflow_access.py tools/aws/test_fetch_mwaa_airflow_access.py \
	tools/aws/sources/s3tables-condition-keys.json tools/aws/fetch_s3tables_conditions.py \
	tools/aws/test_fetch_s3tables_conditions.py tools/aws/vendored_sources.py tools/aws/test_vendored_sources.py \
	tools/aws/sources/bedrock-guardrail-condition-keys.json tools/aws/fetch_bedrock_guardrail_conditions.py \
	tools/aws/test_fetch_bedrock_guardrail_conditions.py \
	tools/aws/sources/bedrock-condition-keys.json tools/aws/fetch_bedrock_conditions.py \
	tools/aws/test_fetch_bedrock_conditions.py tools/aws/sources/bedrock-inline-agent-condition-keys.json \
	tools/aws/fetch_bedrock_inline_agent_conditions.py tools/aws/test_fetch_bedrock_inline_agent_conditions.py \
	tools/aws/sources/lambda-function-url-permissions.json tools/aws/fetch_lambda_function_url_permissions.py \
	tools/aws/test_fetch_lambda_function_url_permissions.py \
	tools/aws/sources/kms-condition-keys.json tools/aws/fetch_kms_conditions.py tools/aws/test_fetch_kms_conditions.py \
	tools/aws/sources/kms-attestation.json tools/aws/fetch_kms_attestation.py \
	tools/aws/test_fetch_kms_attestation.py \
	tools/aws/sources/rds-condition-keys.json tools/aws/fetch_rds_conditions.py \
	tools/aws/test_fetch_rds_conditions.py \
	tools/aws/sources/bedrock-agentcore-condition-keys.json tools/aws/fetch_bedrock_agentcore_conditions.py \
	tools/aws/test_fetch_bedrock_agentcore_conditions.py \
	tools/aws/sources/emr-containers-condition-keys.json tools/aws/fetch_emr_containers_conditions.py \
	tools/aws/test_fetch_emr_containers_conditions.py \
	tools/aws/sources/ecs-condition-keys.json tools/aws/fetch_ecs_conditions.py tools/aws/test_fetch_ecs_conditions.py \
	tools/aws/sources/memorydb-condition-keys.json tools/aws/fetch_memorydb_conditions.py \
	tools/aws/test_fetch_memorydb_conditions.py \
	tools/aws/sources/payment-cryptography-condition-keys.json tools/aws/fetch_payment_cryptography_conditions.py \
	tools/aws/test_fetch_payment_cryptography_conditions.py \
	tools/aws/sources/elasticbeanstalk-condition-keys.json tools/aws/fetch_elasticbeanstalk_conditions.py \
	tools/aws/test_fetch_elasticbeanstalk_conditions.py \
	tools/aws/sources/s3-condition-keys.json tools/aws/fetch_s3_conditions.py tools/aws/test_fetch_s3_conditions.py \
	tools/aws/sources/s3express-condition-keys.json tools/aws/fetch_s3express_conditions.py \
	tools/aws/test_fetch_s3express_conditions.py \
	tools/aws/sources/stepfunctions-version-permissions.json tools/aws/fetch_stepfunctions_version_permissions.py \
	tools/aws/test_fetch_stepfunctions_version_permissions.py \
	tools/aws/sources/ses-sending-conditions.json tools/aws/fetch_ses_sending_conditions.py \
	tools/aws/test_fetch_ses_sending_conditions.py tools/aws/request_shapes.py \
	tools/aws/sources/ses-mail-manager-condition-keys.json tools/aws/fetch_ses_mail_manager_conditions.py \
	tools/aws/test_fetch_ses_mail_manager_conditions.py \
	tools/aws/sources/ses-endpoint-condition-keys.json tools/aws/fetch_ses_endpoint_conditions.py \
	tools/aws/test_fetch_ses_endpoint_conditions.py \
	tools/aws/sources/ses-api-versions.json tools/aws/fetch_ses_api_versions.py tools/aws/test_fetch_ses_api_versions.py \
	tools/aws/sources/ses-address-condition-keys.json tools/aws/fetch_ses_address_conditions.py \
	tools/aws/test_fetch_ses_address_conditions.py tools/aws/regen_iam_request_resources.py \
	tools/aws/sources/cloudcontrol-handler-calls.json tools/aws/fetch_cloudcontrol_handler_calls.py \
	tools/aws/sources/powershell-service-operations.json tools/aws/fetch_powershell_service_operations.py \
	src/main/resources/aws/iam-request-resources.json src/main/resources/aws/iam-condition-keys.json \
	src/main/resources/aws/dynamodb-condition-keys.json src/main/resources/aws/iam-authorized-actions.json
DOCUMENTED_ROUTES_PATHS := src/main/resources/aws/rest-routes.json tools/aws/regen_rest_routes.py \
	tools/aws/test_regen_rest_routes.py tools/aws/regen_partitions.py tools/aws/regen_query_services.py \
	tools/aws/sources/s3tables-iceberg-rest-members.json tools/aws/fetch_s3tables_iceberg_rest_members.py \
	tools/aws/test_fetch_s3tables_iceberg_rest_members.py tools/aws/fetch_eks_conditions.py \
	tools/aws/sources/s3tables-iceberg-rest-translations.json tools/aws/fetch_s3tables_iceberg_rest_translations.py \
	tools/aws/test_fetch_s3tables_iceberg_rest_translations.py tools/aws/sources/glue-iceberg-rest-translations.json \
	tools/aws/fetch_glue_iceberg_rest_translations.py tools/aws/test_fetch_glue_iceberg_rest_translations.py \
	tools/aws/sources/glue-catalog-arns.json tools/aws/fetch_glue_catalog_arns.py \
	tools/aws/test_fetch_glue_catalog_arns.py tools/aws/vendored_sources.py tools/aws/test_vendored_sources.py \
	tools/aws/sources/bedrock-responses-routes.json tools/aws/fetch_bedrock_responses_routes.py \
	tools/aws/test_fetch_bedrock_responses_routes.py tools/aws/fetch_bedrock_guardrail_conditions.py \
	tools/aws/fetch_bedrock_reranking_permissions.py tools/aws/sources/bedrock-managed-agents-routes.json \
	tools/aws/fetch_bedrock_managed_agents_routes.py tools/aws/test_fetch_bedrock_managed_agents_routes.py \
	tools/aws/fetch_required_resource_types.py tools/aws/sources/aps-prometheus-routes.json \
	tools/aws/fetch_aps_prometheus_routes.py tools/aws/test_fetch_aps_prometheus_routes.py \
	src/main/resources/aws/aps-prometheus-apis.json tools/aws/regen_aps_prometheus_apis.py
IAM_REQUEST_RESOURCES_PATHS := src/main/resources/aws/iam-request-resources.json \
	tools/aws/served_namespaces.py tools/aws/test_served_namespaces.py \
	src/main/resources/aws/iam-service-namespaces.json src/main/resources/aws/rest-routes.json \
	tools/aws/regen_iam_request_resources.py $(IAM_PASSED_ROLES_GENERATOR) \
	tools/aws/test_regen_iam_request_resources.py tools/aws/sources/athena-glue-ddl-permissions.json \
	tools/aws/fetch_athena_glue_ddl_permissions.py tools/aws/test_fetch_athena_glue_ddl_permissions.py \
	tools/aws/fetch_pi_iam.py tools/aws/test_fetch_pi_iam.py tools/aws/sources/pi-iam.json \
	tools/aws/regen_iam_authorized_actions.py tools/aws/sources/s3-required-actions.json \
	tools/aws/sources/bedrock-runtime-required-actions.json tools/aws/fetch_bedrock_runtime_required_actions.py \
	tools/aws/test_fetch_bedrock_runtime_required_actions.py \
	tools/aws/sources/verifiedpermissions-required-actions.json \
	tools/aws/fetch_verifiedpermissions_required_actions.py \
	tools/aws/test_fetch_verifiedpermissions_required_actions.py \
	tools/aws/sources/apigateway-arn-formats.json tools/aws/fetch_apigateway_arn_formats.py \
	tools/aws/test_fetch_apigateway_arn_formats.py src/main/resources/aws/iam-authorized-actions.json \
	src/main/resources/aws/iam-passed-roles.json \
	src/main/resources/aws/iam-tag-on-create.json src/main/resources/aws/iam-passed-network-connectors.json \
	tools/aws/sources/kms-api-permissions.json tools/aws/fetch_kms_api_permissions.py \
	tools/aws/test_fetch_kms_api_permissions.py tools/aws/sources/dynamodb-permissions.json \
	tools/aws/fetch_dynamodb_permissions.py tools/aws/test_fetch_dynamodb_permissions.py \
	tools/aws/sources/iam-identifiers.json tools/aws/fetch_iam_identifiers.py tools/aws/test_fetch_iam_identifiers.py \
	tools/aws/sources/ec2-id-examples.json tools/aws/fetch_ec2_id_examples.py tools/aws/test_fetch_ec2_id_examples.py \
	tools/aws/sources/cli-examples.json tools/aws/fetch_cli_examples.py tools/aws/test_fetch_cli_examples.py \
	tools/aws/sources/guide-permissions.json tools/aws/fetch_guide_permissions.py \
	tools/aws/test_fetch_guide_permissions.py \
	tools/aws/sources/ec2-request-samples.json tools/aws/fetch_ec2_request_samples.py \
	tools/aws/test_fetch_ec2_request_samples.py \
	tools/aws/sources/ec2-condition-keys.json tools/aws/fetch_ec2_conditions.py \
	tools/aws/test_fetch_ec2_conditions.py \
	tools/aws/sources/ram-condition-keys.json tools/aws/fetch_ram_conditions.py \
	tools/aws/test_fetch_ram_conditions.py \
	tools/aws/sources/ssm-session-permissions.json tools/aws/fetch_ssm_session_permissions.py \
	tools/aws/test_fetch_ssm_session_permissions.py \
	tools/aws/sources/rds-condition-keys.json tools/aws/fetch_rds_conditions.py \
	tools/aws/test_fetch_rds_conditions.py \
	tools/aws/sources/ssm-condition-keys.json tools/aws/fetch_ssm_conditions.py \
	tools/aws/test_fetch_ssm_conditions.py \
	tools/aws/sources/sso-condition-keys.json tools/aws/fetch_sso_conditions.py \
	tools/aws/test_fetch_sso_conditions.py \
	tools/aws/sources/sqs-redrive-permissions.json tools/aws/fetch_sqs_redrive_permissions.py \
	tools/aws/test_fetch_sqs_redrive_permissions.py \
	tools/aws/sources/resource-explorer-permissions.json tools/aws/fetch_resource_explorer_permissions.py \
	tools/aws/test_fetch_resource_explorer_permissions.py \
	tools/aws/sources/smithy-required-actions.json tools/aws/fetch_smithy_required_actions.py \
	tools/aws/test_fetch_smithy_required_actions.py \
	tools/aws/sources/sqs-owner-accounts.json tools/aws/fetch_sqs_owner_accounts.py \
	tools/aws/test_fetch_sqs_owner_accounts.py \
	tools/aws/sources/sns-topic-policy-actions.json tools/aws/fetch_sns_topic_policy_actions.py \
	tools/aws/test_fetch_sns_topic_policy_actions.py \
	tools/aws/sources/lambda-cross-account-actions.json tools/aws/fetch_lambda_cross_account_actions.py \
	tools/aws/test_fetch_lambda_cross_account_actions.py \
	tools/aws/sources/dynamodb-cross-account-operations.json tools/aws/fetch_dynamodb_cross_account_operations.py \
	tools/aws/test_fetch_dynamodb_cross_account_operations.py \
	tools/aws/sources/kinesis-cross-account-actions.json tools/aws/fetch_kinesis_cross_account_actions.py \
	tools/aws/test_fetch_kinesis_cross_account_actions.py \
	tools/aws/sources/redshift-glue-catalog-policies.json tools/aws/fetch_redshift_glue_catalog_policies.py \
	tools/aws/test_fetch_redshift_glue_catalog_policies.py \
	tools/aws/sources/lambda-function-url-permissions.json \
	tools/aws/sources/eks-access-entry-principals.json tools/aws/fetch_eks_access_entry_principals.py \
	tools/aws/test_fetch_eks_access_entry_principals.py \
	tools/aws/sources/mwaa-airflow-roles.json tools/aws/fetch_mwaa_airflow_roles.py \
	tools/aws/test_fetch_mwaa_airflow_roles.py \
	tools/aws/sources/elasticbeanstalk-condition-keys.json tools/aws/fetch_elasticbeanstalk_conditions.py \
	tools/aws/test_fetch_elasticbeanstalk_conditions.py \
	tools/aws/sources/eks-condition-keys.json tools/aws/fetch_eks_conditions.py \
	tools/aws/test_fetch_eks_conditions.py \
	tools/aws/sources/kms-condition-keys.json tools/aws/fetch_kms_conditions.py \
	tools/aws/test_fetch_kms_conditions.py \
	tools/aws/sources/payment-cryptography-condition-keys.json tools/aws/fetch_payment_cryptography_conditions.py \
	tools/aws/test_fetch_payment_cryptography_conditions.py \
	tools/aws/sources/secretsmanager-required-permissions.json tools/aws/fetch_secretsmanager_required_permissions.py \
	tools/aws/test_fetch_secretsmanager_required_permissions.py \
	tools/aws/sources/secretsmanager-cross-account-replication.json \
	tools/aws/fetch_secretsmanager_cross_account_replication.py \
	tools/aws/test_fetch_secretsmanager_cross_account_replication.py \
	tools/aws/sources/ses-sending-conditions.json tools/aws/fetch_ses_sending_conditions.py \
	tools/aws/test_fetch_ses_sending_conditions.py tools/aws/request_shapes.py \
	tools/aws/sources/ses-address-condition-keys.json tools/aws/fetch_ses_address_conditions.py \
	tools/aws/test_fetch_ses_address_conditions.py \
	tools/aws/sources/ses-override-permissions.json tools/aws/fetch_ses_override_permissions.py \
	tools/aws/test_fetch_ses_override_permissions.py \
	tools/aws/sources/lambda-permissions.json tools/aws/fetch_lambda_permissions.py \
	tools/aws/test_fetch_lambda_permissions.py tools/aws/vendored_sources.py tools/aws/test_vendored_sources.py \
	tools/aws/fetch_sns_source_keys.py tools/aws/fetch_service_principal_grants.py \
	tools/aws/sources/rds-cluster-group-permissions.json tools/aws/fetch_rds_cluster_group_permissions.py \
	tools/aws/test_fetch_rds_cluster_group_permissions.py \
	tools/aws/sources/verifiedpermissions-alias-permissions.json \
	tools/aws/fetch_verifiedpermissions_alias_permissions.py \
	tools/aws/test_fetch_verifiedpermissions_alias_permissions.py \
	tools/aws/sources/required-resource-types.json tools/aws/fetch_required_resource_types.py \
	tools/aws/test_fetch_required_resource_types.py \
	tools/aws/sources/apigateway-tag-inheritance.json tools/aws/fetch_apigateway_tag_inheritance.py \
	tools/aws/test_fetch_apigateway_tag_inheritance.py \
	tools/aws/sources/s3-tag-inheritance.json tools/aws/fetch_s3_tag_inheritance.py \
	tools/aws/test_fetch_s3_tag_inheritance.py \
	tools/aws/sources/s3-access-points.json tools/aws/fetch_s3_access_points.py \
	tools/aws/test_fetch_s3_access_points.py \
	tools/aws/sources/s3express-access-points.json tools/aws/fetch_s3express_access_points.py \
	tools/aws/test_fetch_s3express_access_points.py \
	tools/aws/sources/s3-object-lambda.json tools/aws/fetch_s3_object_lambda.py \
	tools/aws/test_fetch_s3_object_lambda.py \
	tools/aws/sources/s3-multi-region-access-points.json tools/aws/fetch_s3_multi_region_access_points.py \
	tools/aws/test_fetch_s3_multi_region_access_points.py \
	tools/aws/sources/s3-typed-tag-keys.json tools/aws/fetch_s3_typed_tag_keys.py \
	tools/aws/test_fetch_s3_typed_tag_keys.py \
	tools/aws/sources/backup-arn-formats.json tools/aws/fetch_backup_arn_formats.py \
	tools/aws/test_fetch_backup_arn_formats.py \
	tools/aws/sources/dms-arn-formats.json tools/aws/fetch_dms_arn_formats.py \
	tools/aws/test_fetch_dms_arn_formats.py \
	tools/aws/sources/dms-tag-keys.json tools/aws/fetch_dms_tag_keys.py tools/aws/test_fetch_dms_tag_keys.py \
	tools/aws/sources/rds-emulator-records.json tools/aws/fetch_rds_emulator_records.py \
	tools/aws/test_fetch_rds_emulator_records.py tools/aws/guide_corpus.py tools/aws/test_guide_corpus.py \
	tools/aws/sources/cloudcontrol-handler-calls.json tools/aws/fetch_cloudcontrol_handler_calls.py \
	tools/aws/test_fetch_cloudcontrol_handler_calls.py \
	tools/aws/sources/powershell-service-operations.json tools/aws/fetch_powershell_service_operations.py \
	tools/aws/test_fetch_powershell_service_operations.py \
	tools/aws/sources/codeartifact-permissions.json tools/aws/fetch_codeartifact_permissions.py \
	tools/aws/test_fetch_codeartifact_permissions.py \
	tools/aws/sources/glue-catalog-arns.json tools/aws/fetch_glue_catalog_arns.py \
	tools/aws/test_fetch_glue_catalog_arns.py tools/aws/sources/bedrock-responses-routes.json \
	tools/aws/fetch_bedrock_responses_routes.py tools/aws/test_fetch_bedrock_responses_routes.py \
	tools/aws/fetch_bedrock_guardrail_conditions.py tools/aws/fetch_bedrock_reranking_permissions.py \
	tools/aws/sources/bedrock-managed-agents-routes.json tools/aws/fetch_bedrock_managed_agents_routes.py \
	tools/aws/test_fetch_bedrock_managed_agents_routes.py tools/aws/sources/aps-prometheus-routes.json \
	tools/aws/fetch_aps_prometheus_routes.py tools/aws/test_fetch_aps_prometheus_routes.py \
	src/main/resources/aws/aps-prometheus-apis.json tools/aws/regen_aps_prometheus_apis.py \
	tools/aws/sources/cloudwatch-dataset-events.json tools/aws/fetch_cloudwatch_dataset_events.py \
	tools/aws/test_fetch_cloudwatch_dataset_events.py
CLOUDTRAIL_S3_DATA_EVENTS_PATHS := src/main/resources/aws/cloudtrail-s3-data-events.json \
	tools/aws/sources/cloudtrail-s3-data-events.json tools/aws/fetch_cloudtrail_s3_data_events.py \
	tools/aws/test_fetch_cloudtrail_s3_data_events.py tools/aws/regen_cloudtrail_s3_data_events.py \
	tools/aws/test_regen_cloudtrail_s3_data_events.py
CLOUDTRAIL_READ_ONLY_OPERATIONS_PATHS := src/main/resources/aws/cloudtrail-read-only-operations.json \
	tools/aws/regen_cloudtrail_read_only_operations.py tools/aws/test_regen_cloudtrail_read_only_operations.py
CLOUDWATCH_OTEL_ENRICHMENT_PATHS := src/main/resources/aws/cloudwatch-otel-enrichment.json \
	tools/aws/regen_cloudwatch_otel_enrichment.py tools/aws/test_regen_cloudwatch_otel_enrichment.py
ELASTICACHE_OTEL_METRICS_PATHS := src/main/resources/aws/elasticache-otel-metrics.json \
	tools/aws/regen_elasticache_otel_metrics.py tools/aws/test_regen_elasticache_otel_metrics.py
BCM_DATA_EXPORTS_TABLES_PATHS := src/main/resources/aws/bcm-data-exports-tables.json \
	tools/aws/regen_bcm_data_exports_tables.py tools/aws/test_regen_bcm_data_exports_tables.py
APS_PROMETHEUS_APIS_PATHS := src/main/resources/aws/aps-prometheus-apis.json \
	tools/aws/regen_aps_prometheus_apis.py tools/aws/test_regen_aps_prometheus_apis.py
APS_QUOTAS_PATHS := src/main/resources/aws/aps-quotas.json tools/aws/regen_aps_quotas.py \
	tools/aws/test_regen_aps_quotas.py tools/aws/regen_aps_prometheus_apis.py
APS_DEFAULT_SCRAPER_CONFIGURATION_PATHS := src/main/resources/aws/aps-default-scraper-configuration.json \
	tools/aws/regen_aps_default_scraper_configuration.py \
	tools/aws/test_regen_aps_default_scraper_configuration.py tools/aws/regen_aps_prometheus_apis.py
# The generator checks each mode against botocore's EKS model, at the pinned version, so the modules that read the
# model and the pin are its sources too.
APS_EKS_ACCESS_ENTRY_PATHS := src/main/resources/aws/aps-eks-access-entry.json tools/aws/regen_aps_eks_access_entry.py \
	tools/aws/test_regen_aps_eks_access_entry.py tools/aws/regen_aps_prometheus_apis.py tools/aws/request_shapes.py \
	tools/aws/regen_partitions.py tools/aws/requirements.txt
# The rules are keyed as the AMP guide prints its access entry policy's, so that file is a source too, the access
# scopes are named as botocore's EKS model names them, and the page and botocore helpers are the access entry
# generator's, which it imports.
EKS_ACCESS_POLICY_PERMISSIONS_PATHS := src/main/resources/aws/eks-access-policy-permissions.json \
	tools/aws/regen_eks_access_policy_permissions.py tools/aws/test_regen_eks_access_policy_permissions.py \
	tools/aws/regen_aps_eks_access_entry.py tools/aws/regen_aps_prometheus_apis.py \
	src/main/resources/aws/aps-eks-access-entry.json tools/aws/request_shapes.py tools/aws/regen_partitions.py \
	tools/aws/requirements.txt
APS_SCRAPER_LIMITATIONS_PATHS := src/main/resources/aws/aps-scraper-limitations.json \
	tools/aws/regen_aps_scraper_limitations.py tools/aws/test_regen_aps_scraper_limitations.py \
	tools/aws/regen_aps_prometheus_apis.py
# The generator reads the dimensions from the OTel enrichment table, so that table is its source too.
APS_CLOUDWATCH_METRICS_PATHS := src/main/resources/aws/aps-cloudwatch-metrics.json \
	tools/aws/regen_aps_cloudwatch_metrics.py tools/aws/test_regen_aps_cloudwatch_metrics.py \
	tools/aws/regen_aps_prometheus_apis.py src/main/resources/aws/cloudwatch-otel-enrichment.json
SNS_SOURCE_OWNER_PATHS := src/main/resources/aws/sns-publisher-keys.json \
	tools/aws/sources/sns-source-keys.json tools/aws/fetch_sns_source_keys.py \
	tools/aws/test_fetch_sns_source_keys.py tools/aws/regen_sns_publisher_keys.py \
	tools/aws/test_regen_sns_publisher_keys.py
PUBLIC_ACCESS_TRUSTED_KEYS_PATHS := src/main/resources/aws/public-access-trusted-keys.json \
	tools/aws/sources/public-access-trusted-keys.json tools/aws/fetch_public_access_trusted_keys.py \
	tools/aws/test_fetch_public_access_trusted_keys.py tools/aws/regen_public_access_trusted_keys.py \
	tools/aws/test_regen_public_access_trusted_keys.py
LAMBDA_PERMISSION_CONDITIONS_PATHS := src/main/resources/aws/lambda-permission-conditions.json \
	tools/aws/sources/lambda-permission-outputs.json tools/aws/fetch_lambda_permission_outputs.py \
	tools/aws/test_fetch_lambda_permission_outputs.py tools/aws/regen_lambda_permission_conditions.py \
	tools/aws/test_regen_lambda_permission_conditions.py src/main/resources/aws/iam-global-condition-keys.json
SNS_DEFAULT_TOPIC_POLICY_PATHS := src/main/resources/aws/sns-default-topic-policy.json \
	tools/aws/sources/sns-default-topic-policy.json tools/aws/fetch_sns_default_topic_policy.py \
	tools/aws/test_fetch_sns_default_topic_policy.py tools/aws/regen_sns_default_topic_policy.py \
	tools/aws/test_regen_sns_default_topic_policy.py
ROLE_TRUST_POLICIES_PATHS := src/main/resources/aws/role-trust-policies.json \
	tools/aws/sources/role-trust-policies.json tools/aws/fetch_role_trust_policies.py \
	tools/aws/test_fetch_role_trust_policies.py tools/aws/regen_role_trust_policies.py \
	tools/aws/test_regen_role_trust_policies.py
IAM_GLOBAL_CONDITION_KEYS_PATHS := src/main/resources/aws/iam-global-condition-keys.json \
	tools/aws/sources/iam-global-condition-keys.json tools/aws/fetch_iam_global_condition_keys.py \
	tools/aws/test_fetch_iam_global_condition_keys.py tools/aws/regen_iam_global_condition_keys.py \
	tools/aws/test_regen_iam_global_condition_keys.py src/main/resources/aws/iam-service-namespaces.json \
	src/main/resources/aws/iam-request-resources.json
IOT_POLICY_VARIABLES_PATHS := src/main/resources/aws/iot-policy-variables.json \
	tools/aws/sources/iot-policy-variables.json tools/aws/fetch_iot_policy_variables.py \
	tools/aws/test_fetch_iot_policy_variables.py tools/aws/regen_iot_policy_variables.py \
	tools/aws/test_regen_iot_policy_variables.py
KMS_REQUEST_SHAPES_PATHS := src/main/resources/aws/kms-request-shapes.json \
	tools/aws/sources/kms-parameter-windows.json tools/aws/fetch_kms_parameter_windows.py \
	tools/aws/test_fetch_kms_parameter_windows.py tools/aws/sources/kms-resource-quotas.json \
	tools/aws/fetch_kms_resource_quotas.py tools/aws/test_fetch_kms_resource_quotas.py tools/aws/regen_kms_shapes.py \
	tools/aws/test_regen_kms_shapes.py tools/aws/fetch_iam_identifiers.py \
	tools/aws/fetch_sqs_redrive_permissions.py tools/aws/sources/kms-condition-keys.json \
	tools/aws/fetch_kms_conditions.py tools/aws/test_fetch_kms_conditions.py \
	tools/aws/sources/kms-attestation.json tools/aws/fetch_kms_attestation.py \
	tools/aws/test_fetch_kms_attestation.py
CODEARTIFACT_REQUEST_SHAPES_PATHS := src/main/resources/aws/codeartifact-request-shapes.json \
	tools/aws/sources/codeartifact-token-lifetimes.json tools/aws/fetch_codeartifact_token_lifetimes.py \
	tools/aws/test_fetch_codeartifact_token_lifetimes.py tools/aws/regen_codeartifact_shapes.py \
	tools/aws/test_regen_codeartifact_shapes.py tools/aws/fetch_iam_identifiers.py \
	tools/aws/fetch_sqs_redrive_permissions.py
STS_SESSION_LIMITS_PATHS := src/main/resources/aws/sts-request-shapes.json \
	tools/aws/sources/sts-session-limits.json tools/aws/fetch_sts_session_limits.py \
	tools/aws/test_fetch_sts_session_limits.py tools/aws/regen_sts_shapes.py tools/aws/test_regen_sts_shapes.py \
	tools/aws/fetch_iam_identifiers.py tools/aws/fetch_sqs_redrive_permissions.py tools/aws/regen_iam_passed_roles.py \
	tools/aws/validation_answers.py tools/aws/test_validation_answers.py src/main/resources/aws/iam-validation-answers.json
SLR_RECORDINGS_PATHS := tools/slr/recordings.json tools/slr/service_linked_roles.py \
	tools/slr/test_service_linked_roles.py
# The fetcher keeps a policy its page names only when the managed policy catalog holds it, so the catalog and the
# reader of it are its sources too.
SLR_DOCS_PATHS := tools/slr/docs.json tools/slr/fetch_slr_docs.py tools/slr/test_fetch_slr_docs.py \
	src/main/resources/iam/managed-policies.yaml tools/aws/regen_managed_policies.py
# The fetcher reads the emulator's catalog at its branch's head commit through the shared modules that fetch and write
# a vendored file, so those are its sources too.
SLR_EMULATOR_PATHS := tools/slr/emulator.json tools/aws/fetch_slr_emulator_names.py \
	tools/aws/test_fetch_slr_emulator_names.py tools/aws/vendored_sources.py tools/aws/fetch_eks_conditions.py
# The fetcher names each operation and gives each code its status as botocore's IAM model does, so the modules that
# read the model are its sources too.
SLR_REFUSALS_PATHS := src/main/resources/iam/service-linked-role-refusals.json tools/aws/fetch_iam_slr_refusals.py \
	tools/aws/test_fetch_iam_slr_refusals.py tools/aws/vendored_sources.py tools/aws/fetch_eks_conditions.py \
	tools/aws/request_shapes.py tools/aws/regen_partitions.py tools/aws/requirements.txt
# The fetcher takes the code of the guide's error from the refusals AWS's evaluation suite records, and its status and
# operations from botocore's IAM model, so those and the modules that read the model are its sources too.
IDENTITY_CENTER_GUIDE_PATHS := src/main/resources/aws/identity-center-guide.json \
	tools/aws/fetch_identity_center_guide.py tools/aws/test_fetch_identity_center_guide.py \
	src/main/resources/iam/service-linked-role-refusals.json tools/aws/vendored_sources.py \
	tools/aws/fetch_eks_conditions.py tools/aws/fetch_bedrock_reranking_permissions.py \
	tools/aws/fetch_secretsmanager_required_permissions.py tools/aws/fetch_sns_source_keys.py \
	tools/aws/request_shapes.py tools/aws/regen_partitions.py tools/aws/requirements.txt \
	tools/aws/fetch_access_denied_forms.py src/main/resources/iam/managed-policy-documents.json
# The fetcher reads a refusal for the operations and members the tables of passed roles and passed network connectors
# give, the checks as the access denied forms fetcher reads them, and the codes and statuses from botocore's models, so
# those are its sources too.
CROSS_ACCOUNT_PASS_ROLE_PATHS := src/main/resources/aws/cross-account-pass-role.json \
	tools/aws/fetch_cross_account_pass_role.py tools/aws/test_fetch_cross_account_pass_role.py \
	src/main/resources/aws/iam-passed-roles.json src/main/resources/aws/iam-passed-network-connectors.json \
	tools/aws/fetch_access_denied_forms.py tools/aws/vendored_sources.py \
	tools/aws/fetch_eks_conditions.py tools/aws/regen_partitions.py tools/aws/requirements.txt
# The fetcher grants a resource type only where the request resources table gives it an ARN format, so that table is
# its source too, and reads the actions a workspace policy gives through the documented routes, so are they.
RESOURCE_POLICY_REQUIREMENTS_PATHS := src/main/resources/aws/resource-policy-requirements.json \
	tools/aws/fetch_resource_policy_requirements.py tools/aws/test_fetch_resource_policy_requirements.py \
	tools/aws/vendored_sources.py tools/aws/fetch_eks_conditions.py src/main/resources/aws/iam-request-resources.json \
	$(DOCUMENTED_ROUTES_PATHS)
IAM_ACCESS_DENIED_MESSAGES_PATHS := src/main/resources/aws/iam-access-denied-messages.json \
	tools/aws/fetch_iam_access_denied_messages.py tools/aws/test_fetch_iam_access_denied_messages.py \
	tools/aws/vendored_sources.py tools/aws/fetch_eks_conditions.py
CONTROL_CATALOG_PATHS := src/main/resources/aws/control-catalog.json tools/aws/fetch_control_catalog.py \
	tools/aws/test_fetch_control_catalog.py tools/aws/vendored_sources.py tools/aws/fetch_eks_conditions.py
AMAZONMQ_CONFIGURATIONS_PATHS := src/main/resources/aws/amazonmq-configurations.json \
	tools/aws/fetch_amazonmq_configurations.py tools/aws/test_fetch_amazonmq_configurations.py \
	tools/aws/fetch_sqs_redrive_permissions.py
KINESISANALYTICS_MAINTENANCE_WINDOWS_PATHS := src/main/resources/aws/kinesisanalytics-maintenance-windows.json \
	tools/aws/fetch_kinesisanalytics_maintenance_windows.py \
	tools/aws/test_fetch_kinesisanalytics_maintenance_windows.py tools/aws/fetch_sqs_redrive_permissions.py \
	tools/aws/regen_partitions.py tools/aws/requirements.txt
IAM_QUOTAS_PATHS := src/main/resources/aws/iam-quotas.json tools/aws/fetch_iam_quotas.py \
	tools/aws/test_fetch_iam_quotas.py tools/aws/vendored_sources.py tools/aws/fetch_eks_conditions.py \
	tools/aws/fetch_glue_catalog_arns.py tools/aws/fetch_iam_identifiers.py
# The fetcher reads the suite as the access denied forms' and the managed session policies' fetchers do, and the code
# and status of the guide's error from botocore's STS model, so those and the modules that read the model are its
# sources too.
IAM_INCOMPLETE_ARNS_PATHS := src/main/resources/aws/iam-incomplete-arns.json tools/aws/fetch_iam_incomplete_arns.py \
	tools/aws/test_fetch_iam_incomplete_arns.py tools/aws/vendored_sources.py tools/aws/fetch_access_denied_forms.py \
	tools/aws/fetch_sts_policy_arn_answers.py tools/aws/request_shapes.py tools/aws/regen_partitions.py \
	tools/aws/regen_query_services.py tools/aws/requirements.txt
# The fetcher reads the suite's checks as the access denied forms' and the managed session policies' fetchers do, and
# each code's status from botocore's IAM model, so those and the modules that read the model are its sources too, as
# is the vendored policy grammar it reads the elements naming principals from.
IAM_PRINCIPAL_REFUSALS_PATHS := src/main/resources/aws/iam-principal-refusals.json \
	tools/aws/fetch_iam_principal_refusals.py tools/aws/test_fetch_iam_principal_refusals.py \
	tools/aws/sources/iam-principal-types.json \
	tools/aws/vendored_sources.py tools/aws/fetch_access_denied_forms.py tools/aws/fetch_sts_policy_arn_answers.py \
	tools/aws/request_shapes.py tools/aws/regen_partitions.py tools/aws/regen_query_services.py \
	tools/aws/requirements.txt
TAG_POLICY_RESOURCE_TYPES_PATHS := src/main/resources/aws/tag-policy-resource-types.json \
	tools/aws/fetch_tag_policy_resource_types.py tools/aws/test_fetch_tag_policy_resource_types.py \
	tools/aws/vendored_sources.py tools/aws/fetch_eks_conditions.py tools/aws/fetch_glue_catalog_arns.py \
	tools/aws/fetch_iam_identifiers.py
CODEBUILD_SHARING_ACTIONS_PATHS := src/main/resources/aws/codebuild-sharing-actions.json \
	tools/aws/fetch_codebuild_sharing_actions.py tools/aws/test_fetch_codebuild_sharing_actions.py \
	tools/aws/vendored_sources.py tools/aws/fetch_eks_conditions.py
# The fetcher names each operation as botocore's S3 model does, so the pin is its source too; the modules it imports
# are reached through their importers.
S3_POLICY_REFUSALS_PATHS := src/main/resources/aws/s3-policy-refusals.json tools/aws/fetch_s3_policy_refusals.py \
	tools/aws/test_fetch_s3_policy_refusals.py tools/aws/requirements.txt
# The fetcher places each answer by the limit the STS shapes give, the policy type's format the request resources table
# gives and the bounds IAM's shapes give, so those tables are its sources too; it names each operation as botocore
# does, so the pin is one as well, and the modules it imports are reached through their importers.
STS_POLICY_ARN_ANSWERS_PATHS := src/main/resources/aws/sts-policy-arn-answers.json \
	tools/aws/fetch_sts_policy_arn_answers.py tools/aws/test_fetch_sts_policy_arn_answers.py \
	src/main/resources/aws/sts-request-shapes.json src/main/resources/aws/iam-request-shapes.json \
	src/main/resources/aws/iam-request-resources.json tools/aws/requirements.txt
REDSHIFT_ROLE_TRUST_PATHS := src/main/resources/aws/redshift-role-trust.json tools/aws/fetch_redshift_role_trust.py \
	tools/aws/test_fetch_redshift_role_trust.py tools/aws/vendored_sources.py tools/aws/fetch_eks_conditions.py \
	tools/aws/fetch_bedrock_reranking_permissions.py tools/aws/fetch_bedrock_guardrail_conditions.py \
	tools/aws/fetch_secretsmanager_required_permissions.py tools/aws/fetch_sns_source_keys.py \
	tools/aws/fetch_service_principal_grants.py
IAM_DELEGATION_OWNER_PATHS := src/main/resources/aws/iam-delegation-owner-permissions.json \
	tools/aws/fetch_iam_delegation_owner_permissions.py tools/aws/test_fetch_iam_delegation_owner_permissions.py \
	tools/aws/vendored_sources.py
ORGANIZATIONS_FULL_AWS_ACCESS_PATHS := src/main/resources/aws/organizations-full-aws-access.json \
	tools/aws/fetch_organizations_full_aws_access.py tools/aws/test_fetch_organizations_full_aws_access.py \
	tools/aws/vendored_sources.py tools/aws/requirements.txt
IAM_QUOTA_REFUSALS_PATHS := src/main/resources/aws/iam-quota-refusals.json \
	tools/aws/fetch_iam_quota_refusals.py tools/aws/test_fetch_iam_quota_refusals.py \
	tools/aws/fetch_access_denied_forms.py tools/aws/fetch_eks_conditions.py tools/aws/request_shapes.py \
	tools/aws/regen_partitions.py tools/aws/regen_query_services.py tools/aws/vendored_sources.py \
	tools/aws/requirements.txt
# The fetcher reads AWS's emulator through the quota refusals fetcher's reader of its IAM crate.
IAM_VALIDATION_ANSWERS_PATHS := src/main/resources/aws/iam-validation-answers.json \
	tools/aws/fetch_iam_validation_answers.py tools/aws/test_fetch_iam_validation_answers.py \
	tools/aws/fetch_iam_quota_refusals.py tools/aws/fetch_access_denied_forms.py tools/aws/fetch_eks_conditions.py \
	tools/aws/regen_partitions.py tools/aws/regen_query_services.py tools/aws/request_shapes.py \
	tools/aws/vendored_sources.py tools/aws/requirements.txt
SCHEDULER_ROLE_TRUST_PATHS := src/main/resources/aws/scheduler-role-trust.json \
	tools/aws/fetch_scheduler_role_trust.py tools/aws/test_fetch_scheduler_role_trust.py \
	tools/aws/vendored_sources.py
SAM_POLICIES_PATHS := src/main/resources/aws/sam-policies.json tools/aws/fetch_sam_policies.py \
	tools/aws/test_fetch_sam_policies.py tools/aws/vendored_sources.py
DYNAMODB_STREAM_VIEW_TYPE_PATHS := tools/aws/sources/dynamodb-stream-view-type.json \
	tools/aws/fetch_dynamodb_stream_view_type.py tools/aws/test_fetch_dynamodb_stream_view_type.py \
	tools/aws/vendored_sources.py
DYNAMODB_THROTTLING_PATHS := tools/aws/sources/dynamodb-throttling.json \
	tools/aws/fetch_dynamodb_throttling.py tools/aws/test_fetch_dynamodb_throttling.py \
	tools/aws/vendored_sources.py
CLIENT_TOKENS_PATHS := tools/aws/sources/client-tokens.json tools/aws/fetch_client_tokens.py \
	tools/aws/test_fetch_client_tokens.py tools/aws/vendored_sources.py
IAM_PRINCIPAL_TYPES_PATHS := src/main/resources/aws/iam-principal-types.json \
	tools/aws/sources/iam-principal-types.json tools/aws/fetch_iam_principal_types.py \
	tools/aws/test_fetch_iam_principal_types.py tools/aws/regen_iam_principal_types.py \
	tools/aws/test_regen_iam_principal_types.py tools/aws/vendored_sources.py
IAM_ACCESS_DENIED_FORMS_PATHS := src/main/resources/aws/iam-access-denied-forms.json \
	tools/aws/sources/access-denied-forms.json tools/aws/fetch_access_denied_forms.py \
	tools/aws/test_fetch_access_denied_forms.py tools/aws/regen_iam_access_denied_forms.py \
	tools/aws/test_regen_iam_access_denied_forms.py tools/aws/vendored_sources.py tools/aws/fetch_eks_conditions.py \
	tools/aws/sources/ses-address-condition-keys.json tools/aws/fetch_ses_address_conditions.py \
	tools/aws/test_fetch_ses_address_conditions.py
STEPFUNCTIONS_SDK_INTEGRATIONS_PATHS := tools/aws/sources/stepfunctions-sdk-integrations.json \
	tools/aws/fetch_stepfunctions_sdk_integrations.py tools/aws/test_fetch_stepfunctions_sdk_integrations.py \
	tools/aws/vendored_sources.py tools/aws/fetch_eks_conditions.py
SCHEDULER_TEMPLATED_TARGETS_PATHS := tools/aws/sources/scheduler-templated-targets.json \
	tools/aws/fetch_scheduler_templated_targets.py tools/aws/test_fetch_scheduler_templated_targets.py \
	tools/aws/vendored_sources.py tools/aws/fetch_eks_conditions.py
SCHEDULER_UNSUPPORTED_ACTIONS_PATHS := tools/aws/sources/scheduler-unsupported-actions.json \
	tools/aws/fetch_scheduler_unsupported_actions.py tools/aws/test_fetch_scheduler_unsupported_actions.py \
	tools/aws/vendored_sources.py tools/aws/fetch_eks_conditions.py

iam-data-verify: ## CI gate (online): every vendored IAM file must still match AWS; CHANGED="<paths>" checks only the ones they cover
	@# Every check runs even when an earlier one fails, so one file's drift cannot hide another's
	@# state. Sequential steps in CI stop at the first failure, which once left the action
	@# resource gate unexercised while the namespace list was stale.
	@roletrust=0; taggingapi=0; redshifttrust=0; delegationowner=0; fullawsaccess=0; quotarefusals=0; validationanswers=0; schedulertrust=0; namespaces=0; actions=0; authorized=0; passed=0; connectors=0; tagged=0; requested=0; dynamodb=0; conditionkeys=0; s3control=0; requestkeys=0; routes=0; cloudtrail=0; cloudtrailreadonly=0; otelenrichment=0; elasticacheotel=0; bcmtables=0; apsapis=0; apsquotas=0; apsscraperconfig=0; apseksaccess=0; eksaccesspolicies=0; apsscraperlimits=0; apscwmetrics=0; publicaccess=0; iotvariables=0; globalkeys=0; kmswindows=0; catokens=0; stslimits=0; slrrecordings=0; slrdocs=0; slremulator=0; slrrefusals=0; crossaccount=0; resourcepolicies=0; accessdenied=0; iamquotas=0; incompletearns=0; principalrefusals=0; tagpolicytypes=0; streamviewtype=0; dynamodbthrottling=0; clienttokens=0; s3policyrefusals=0; stspolicyarns=0; codebuildsharing=0; sampolicies=0; principaltypes=0; deniedforms=0; sfnintegrations=0; schedulertargets=0; schedulerunsupported=0; snssourceowner=0; lambdaconditions=0; snsdefaultpolicy=0; controlcatalog=0; identitycenter=0; memorydbparameters=0; amazonmq=0; flinkwindows=0; \
	changed="$(strip $(CHANGED))"; \
	if [ -n "$(CHANGED_FILE)" ]; then changed=$$(cat "$(CHANGED_FILE)") || exit 1; fi; \
	modules=$$(for path in $$changed; do case "$$path" in */test_*.py) ;; tools/*.py) echo "$$path";; esac; done); \
	importers=""; \
	if [ -n "$$modules" ]; then \
		importers=" $$($(PYTHON) tools/aws/import_closure.py --importers $$modules | tr '\n' ' ') "; \
		if [ "$$importers" = "  " ]; then echo "the modules importing the changed ones are unknown: checking every file"; changed=""; fi; \
	fi; \
	covers() { \
		[ -z "$$changed" ] && return 0; \
		for path in $$changed; do case " $$1 " in *" $$path "*) return 0;; esac; done; \
		for path in $$1; do case "$$importers" in *" $$path "*) return 0;; esac; done; \
		echo "not checked, as the change touches none of its files: $$2"; \
		return 1; \
	}; \
	if covers "$(IAM_NAMESPACES_PATHS)" "the service namespace list"; then \
		$(MAKE) --no-print-directory iam-namespaces-verify || namespaces=$$?; \
	fi; \
	if covers "$(IAM_ACTION_RESOURCES_PATHS)" "the action resource map"; then \
		$(MAKE) --no-print-directory iam-action-resources-verify || actions=$$?; \
	fi; \
	if covers "$(IAM_AUTHORIZED_ACTIONS_PATHS)" "the map of operations to their IAM actions"; then \
		$(MAKE) --no-print-directory iam-authorized-actions-verify || authorized=$$?; \
	fi; \
	if covers "$(IAM_PASSED_ROLES_PATHS)" "the table of the roles operations pass"; then \
		$(MAKE) --no-print-directory iam-passed-roles-verify || passed=$$?; \
	fi; \
	if covers "$(IAM_PASSED_NETWORK_CONNECTORS_PATHS)" "the table of the network connectors operations pass"; then \
		$(MAKE) --no-print-directory iam-passed-network-connectors-verify || connectors=$$?; \
	fi; \
	if covers "$(IAM_TAG_ON_CREATE_PATHS)" "the table of the tagging actions creates need"; then \
		$(MAKE) --no-print-directory iam-tag-on-create-verify || tagged=$$?; \
	fi; \
	if covers "$(IAM_REQUEST_RESOURCES_PATHS)" "the table of the resources requests name"; then \
		$(MAKE) --no-print-directory iam-request-resources-verify || requested=$$?; \
	fi; \
	if covers "$(IAM_TAGGING_API_ACTIONS_PATHS)" "the table of the tagging actions each resource needs through the tagging API"; then \
		$(MAKE) --no-print-directory iam-tagging-api-actions-verify || taggingapi=$$?; \
	fi; \
	if covers "$(DYNAMODB_CONDITION_KEYS_PATHS)" "the DynamoDB condition key table"; then \
		$(MAKE) --no-print-directory dynamodb-condition-keys-verify || dynamodb=$$?; \
	fi; \
	if covers "$(IAM_CONDITION_KEYS_PATHS)" "the IAM condition key table"; then \
		$(MAKE) --no-print-directory iam-condition-keys-verify || conditionkeys=$$?; \
	fi; \
	if covers "$(S3CONTROL_TAG_CONDITION_KEYS_PATHS)" "the S3 Control tag condition key table"; then \
		$(MAKE) --no-print-directory s3control-tag-condition-keys-verify || s3control=$$?; \
	fi; \
	if covers "$(REQUEST_CONDITION_KEYS_PATHS)" "the request condition key table"; then \
		$(MAKE) --no-print-directory request-condition-keys-verify || requestkeys=$$?; \
	fi; \
	if covers "$(DOCUMENTED_ROUTES_PATHS)" "the REST routes AWS documents for endpoints botocore does not model"; then \
		$(MAKE) --no-print-directory documented-routes-verify || routes=$$?; \
	fi; \
	if covers "$(CLOUDTRAIL_S3_DATA_EVENTS_PATHS)" "the names CloudTrail records S3 data events under"; then \
		$(MAKE) --no-print-directory cloudtrail-s3-data-events-verify || cloudtrail=$$?; \
	fi; \
	if covers "$(CLOUDTRAIL_READ_ONLY_OPERATIONS_PATHS)" "the CloudTrail operations it records read-only"; then \
		$(MAKE) --no-print-directory cloudtrail-read-only-operations-verify || cloudtrailreadonly=$$?; \
	fi; \
	if covers "$(CLOUDWATCH_OTEL_ENRICHMENT_PATHS)" "the metrics CloudWatch's OTel enrichment republishes"; then \
		$(MAKE) --no-print-directory cloudwatch-otel-enrichment-verify || otelenrichment=$$?; \
	fi; \
	if covers "$(ELASTICACHE_OTEL_METRICS_PATHS)" "the OpenTelemetry metrics ElastiCache emits"; then \
		$(MAKE) --no-print-directory elasticache-otel-metrics-verify || elasticacheotel=$$?; \
	fi; \
	if covers "$(BCM_DATA_EXPORTS_TABLES_PATHS)" "the tables of AWS Data Exports"; then \
		$(MAKE) --no-print-directory bcm-data-exports-tables-verify || bcmtables=$$?; \
	fi; \
	if covers "$(APS_PROMETHEUS_APIS_PATHS)" "the Prometheus-compatible APIs AMP serves"; then \
		$(MAKE) --no-print-directory aps-prometheus-apis-verify || apsapis=$$?; \
	fi; \
	if covers "$(APS_QUOTAS_PATHS)" "the quotas AMP gives a workspace"; then \
		$(MAKE) --no-print-directory aps-quotas-verify || apsquotas=$$?; \
	fi; \
	if covers "$(APS_DEFAULT_SCRAPER_CONFIGURATION_PATHS)" "the default scraper configuration AMP gives"; then \
		$(MAKE) --no-print-directory aps-default-scraper-configuration-verify || apsscraperconfig=$$?; \
	fi; \
	if covers "$(APS_EKS_ACCESS_ENTRY_PATHS)" "the access entry AMP makes for a scraper"; then \
		$(MAKE) --no-print-directory aps-eks-access-entry-verify || apseksaccess=$$?; \
	fi; \
	if covers "$(EKS_ACCESS_POLICY_PERMISSIONS_PATHS)" "the Kubernetes permissions EKS access policies give"; then \
		$(MAKE) --no-print-directory eks-access-policy-permissions-verify || eksaccesspolicies=$$?; \
	fi; \
	if covers "$(APS_SCRAPER_LIMITATIONS_PATHS)" "the limitations of AMP's scrapers"; then \
		$(MAKE) --no-print-directory aps-scraper-limitations-verify || apsscraperlimits=$$?; \
	fi; \
	if covers "$(APS_CLOUDWATCH_METRICS_PATHS)" "the metrics AMP vends to CloudWatch"; then \
		$(MAKE) --no-print-directory aps-cloudwatch-metrics-verify || apscwmetrics=$$?; \
	fi; \
	if covers "$(PUBLIC_ACCESS_TRUSTED_KEYS_PATHS)" "the condition keys services trust to keep a policy private"; then \
		$(MAKE) --no-print-directory public-access-trusted-keys-verify || publicaccess=$$?; \
	fi; \
	if covers "$(IOT_POLICY_VARIABLES_PATHS)" "the policy variables AWS IoT Core gives a connection"; then \
		$(MAKE) --no-print-directory iot-policy-variables-verify || iotvariables=$$?; \
	fi; \
	if covers "$(IAM_GLOBAL_CONDITION_KEYS_PATHS)" "the global condition keys the IAM user guide describes"; then \
		$(MAKE) --no-print-directory iam-global-condition-keys-verify || globalkeys=$$?; \
	fi; \
	if covers "$(KMS_REQUEST_SHAPES_PATHS)" "the values KMS takes in a request parameter"; then \
		$(MAKE) --no-print-directory kms-request-shapes-verify || kmswindows=$$?; \
	fi; \
	if covers "$(CODEARTIFACT_REQUEST_SHAPES_PATHS)" "how long a CodeArtifact token lasts"; then \
		$(MAKE) --no-print-directory codeartifact-request-shapes-verify || catokens=$$?; \
	fi; \
	if covers "$(STS_SESSION_LIMITS_PATHS)" "what an STS session cannot call"; then \
		$(MAKE) --no-print-directory sts-session-limits-verify || stslimits=$$?; \
	fi; \
	if covers "$(SLR_RECORDINGS_PATHS)" "the recorded service-linked role creates"; then \
		$(MAKE) --no-print-directory slr-verify || slrrecordings=$$?; \
	fi; \
	if covers "$(SLR_DOCS_PATHS)" "the service-linked role pages of AWS's documentation"; then \
		$(MAKE) --no-print-directory slr-docs-verify || slrdocs=$$?; \
	fi; \
	if covers "$(SLR_EMULATOR_PATHS)" "the service-linked role names of AWS's emulator"; then \
		$(MAKE) --no-print-directory slr-emulator-verify || slremulator=$$?; \
	fi; \
	if covers "$(SLR_REFUSALS_PATHS)" "the refusals around service-linked roles AWS's evaluation suite records"; then \
		$(MAKE) --no-print-directory slr-refusals-verify || slrrefusals=$$?; \
	fi; \
	if covers "$(IDENTITY_CENTER_GUIDE_PATHS)" "what the IAM Identity Center User Guide says of IAM"; then \
		$(MAKE) --no-print-directory identity-center-guide-verify || identitycenter=$$?; \
	fi; \
	if covers "$(CROSS_ACCOUNT_PASS_ROLE_PATHS)" "what each API answers a role of another account passed to it"; then \
		$(MAKE) --no-print-directory cross-account-pass-role-verify || crossaccount=$$?; \
	fi; \
	if covers "$(RESOURCE_POLICY_REQUIREMENTS_PATHS)" "the resources whose own policy must allow a request"; then \
		$(MAKE) --no-print-directory resource-policy-requirements-verify || resourcepolicies=$$?; \
	fi; \
	if covers "$(IAM_ACCESS_DENIED_MESSAGES_PATHS)" "the policy types an access denied message names"; then \
		$(MAKE) --no-print-directory iam-access-denied-messages-verify || accessdenied=$$?; \
	fi; \
	if covers "$(CONTROL_CATALOG_PATHS)" "the domains, objectives, controls and control mappings of AWS Control Catalog"; then \
		$(MAKE) --no-print-directory control-catalog-verify || controlcatalog=$$?; \
	fi; \
	if covers "$(AMAZONMQ_CONFIGURATIONS_PATHS)" "what an Amazon MQ broker configuration can hold"; then \
		$(MAKE) --no-print-directory amazonmq-configurations-verify || amazonmq=$$?; \
	fi; \
	if covers "$(MEMORYDB_PARAMETERS_PATHS)" "MemoryDB's engine versions and parameters"; then \
		$(MAKE) --no-print-directory memorydb-parameters-verify || memorydbparameters=$$?; \
	fi; \
	if covers "$(KINESISANALYTICS_MAINTENANCE_WINDOWS_PATHS)" "the maintenance windows of Managed Service for Apache Flink"; then \
		$(MAKE) --no-print-directory kinesisanalytics-maintenance-windows-verify || flinkwindows=$$?; \
	fi; \
	if covers "$(IAM_QUOTAS_PATHS)" "IAM's quotas and character limits"; then \
		$(MAKE) --no-print-directory iam-quotas-verify || iamquotas=$$?; \
	fi; \
	if covers "$(IAM_INCOMPLETE_ARNS_PATHS)" "what IAM does with an incomplete ARN in a policy"; then \
		$(MAKE) --no-print-directory iam-incomplete-arns-verify || incompletearns=$$?; \
	fi; \
	if covers "$(IAM_PRINCIPAL_REFUSALS_PATHS)" "what IAM answers a policy naming a principal it refuses"; then \
		$(MAKE) --no-print-directory iam-principal-refusals-verify || principalrefusals=$$?; \
	fi; \
	if covers "$(TAG_POLICY_RESOURCE_TYPES_PATHS)" "the resource types tag policies take"; then \
		$(MAKE) --no-print-directory tag-policy-resource-types-verify || tagpolicytypes=$$?; \
	fi; \
	if covers "$(REDSHIFT_ROLE_TRUST_PATHS)" "what Amazon Redshift assumes a role with"; then \
		$(MAKE) --no-print-directory redshift-role-trust-verify || redshifttrust=$$?; \
	fi; \
	if covers "$(IAM_DELEGATION_OWNER_PATHS)" "what the owner of a delegation request can do"; then \
		$(MAKE) --no-print-directory iam-delegation-owner-permissions-verify || delegationowner=$$?; \
	fi; \
	if covers "$(ORGANIZATIONS_FULL_AWS_ACCESS_PATHS)" "the policies AWS manages in every organization"; then \
		$(MAKE) --no-print-directory organizations-full-aws-access-verify || fullawsaccess=$$?; \
	fi; \
	if covers "$(IAM_QUOTA_REFUSALS_PATHS)" "what IAM answers a request past one of its limits"; then \
		$(MAKE) --no-print-directory iam-quota-refusals-verify || quotarefusals=$$?; \
	fi; \
	if covers "$(IAM_VALIDATION_ANSWERS_PATHS)" "what IAM and STS answer a request they refuse"; then \
		$(MAKE) --no-print-directory iam-validation-answers-verify || validationanswers=$$?; \
	fi; \
	if covers "$(SCHEDULER_ROLE_TRUST_PATHS)" "what EventBridge Scheduler assumes a role with"; then \
		$(MAKE) --no-print-directory scheduler-role-trust-verify || schedulertrust=$$?; \
	fi; \
	if covers "$(SAM_POLICIES_PATHS)" "the policies the SAM translator writes"; then \
		$(MAKE) --no-print-directory sam-policies-verify || sampolicies=$$?; \
	fi; \
	if covers "$(CODEBUILD_SHARING_ACTIONS_PATHS)" "the actions a CodeBuild resource policy may allow"; then \
		$(MAKE) --no-print-directory codebuild-sharing-actions-verify || codebuildsharing=$$?; \
	fi; \
	if covers "$(S3_POLICY_REFUSALS_PATHS)" "what S3 answers a policy it refuses"; then \
		$(MAKE) --no-print-directory s3-policy-refusals-verify || s3policyrefusals=$$?; \
	fi; \
	if covers "$(STS_POLICY_ARN_ANSWERS_PATHS)" "what STS answers the managed session policies a request names"; then \
		$(MAKE) --no-print-directory sts-policy-arn-answers-verify || stspolicyarns=$$?; \
	fi; \
	if covers "$(DYNAMODB_STREAM_VIEW_TYPE_PATHS)" "what a DynamoDB stream allows of its view type"; then \
		$(MAKE) --no-print-directory dynamodb-stream-view-type-verify || streamviewtype=$$?; \
	fi; \
	if covers "$(DYNAMODB_THROTTLING_PATHS)" "when DynamoDB throttles a partition key"; then \
		$(MAKE) --no-print-directory dynamodb-throttling-verify || dynamodbthrottling=$$?; \
	fi; \
	if covers "$(CLIENT_TOKENS_PATHS)" "what a request repeated with its client token does"; then \
		$(MAKE) --no-print-directory client-tokens-verify || clienttokens=$$?; \
	fi; \
	if covers "$(IAM_PRINCIPAL_TYPES_PATHS)" "the principal types the IAM policy grammar gives"; then \
		$(MAKE) --no-print-directory iam-principal-types-verify || principaltypes=$$?; \
	fi; \
	if covers "$(IAM_ACCESS_DENIED_FORMS_PATHS)" "the access denied messages AWS's evaluation suite records"; then \
		$(MAKE) --no-print-directory iam-access-denied-forms-verify || deniedforms=$$?; \
	fi; \
	if covers "$(STEPFUNCTIONS_SDK_INTEGRATIONS_PATHS)" "the AWS SDK services and operations Step Functions integrates with"; then \
		$(MAKE) --no-print-directory stepfunctions-sdk-integrations-verify || sfnintegrations=$$?; \
	fi; \
	if covers "$(SCHEDULER_TEMPLATED_TARGETS_PATHS)" "the templated targets of EventBridge Scheduler"; then \
		$(MAKE) --no-print-directory scheduler-templated-targets-verify || schedulertargets=$$?; \
	fi; \
	if covers "$(SCHEDULER_UNSUPPORTED_ACTIONS_PATHS)" "the API actions EventBridge Scheduler does not support"; then \
		$(MAKE) --no-print-directory scheduler-unsupported-actions-verify || schedulerunsupported=$$?; \
	fi; \
	if covers "$(SNS_SOURCE_OWNER_PATHS)" "the source keys a service publishing to an SNS topic sets"; then \
		$(MAKE) --no-print-directory sns-source-owner-verify || snssourceowner=$$?; \
	fi; \
	if covers "$(LAMBDA_PERMISSION_CONDITIONS_PATHS)" "the conditions Lambda writes for AddPermission"; then \
		$(MAKE) --no-print-directory lambda-permission-conditions-verify || lambdaconditions=$$?; \
	fi; \
	if covers "$(SNS_DEFAULT_TOPIC_POLICY_PATHS)" "the policy SNS gives a new topic"; then \
		$(MAKE) --no-print-directory sns-default-topic-policy-verify || snsdefaultpolicy=$$?; \
	fi; \
	if covers "$(ROLE_TRUST_POLICIES_PATHS)" "the trust policies of the roles AWS creates"; then \
		$(MAKE) --no-print-directory role-trust-policies-verify || roletrust=$$?; \
	fi; \
	if [ $$namespaces -ne 0 ] || [ $$actions -ne 0 ] || [ $$authorized -ne 0 ] || [ $$passed -ne 0 ] \
			|| [ $$connectors -ne 0 ] || [ $$tagged -ne 0 ] || [ $$requested -ne 0 ] || [ $$dynamodb -ne 0 ] \
			|| [ $$conditionkeys -ne 0 ] || [ $$s3control -ne 0 ] || [ $$requestkeys -ne 0 ] || [ $$routes -ne 0 ] \
			|| [ $$cloudtrail -ne 0 ] || [ $$cloudtrailreadonly -ne 0 ] || [ $$otelenrichment -ne 0 ] || [ $$elasticacheotel -ne 0 ] || [ $$bcmtables -ne 0 ] || [ $$apsapis -ne 0 ] \
			|| [ $$apsquotas -ne 0 ] || [ $$apsscraperconfig -ne 0 ] || [ $$apseksaccess -ne 0 ] \
			|| [ $$eksaccesspolicies -ne 0 ] || [ $$apsscraperlimits -ne 0 ] || [ $$apscwmetrics -ne 0 ] \
			|| [ $$publicaccess -ne 0 ] || [ $$iotvariables -ne 0 ] || [ $$globalkeys -ne 0 ] \
			|| [ $$kmswindows -ne 0 ] || [ $$catokens -ne 0 ] || [ $$stslimits -ne 0 ] \
			|| [ $$slrrecordings -ne 0 ] || [ $$slrdocs -ne 0 ] || [ $$slremulator -ne 0 ] \
			|| [ $$slrrefusals -ne 0 ] || [ $$identitycenter -ne 0 ] || [ $$crossaccount -ne 0 ] || [ $$resourcepolicies -ne 0 ] || [ $$accessdenied -ne 0 ] || [ $$iamquotas -ne 0 ] || [ $$incompletearns -ne 0 ] || [ $$principalrefusals -ne 0 ] \
			|| [ $$tagpolicytypes -ne 0 ] || [ $$controlcatalog -ne 0 ] || [ $$memorydbparameters -ne 0 ] || [ $$amazonmq -ne 0 ] || [ $$redshifttrust -ne 0 ] || [ $$delegationowner -ne 0 ] || [ $$flinkwindows -ne 0 ] || [ $$fullawsaccess -ne 0 ] || [ $$quotarefusals -ne 0 ] || [ $$validationanswers -ne 0 ] || [ $$schedulertrust -ne 0 ] \
			|| [ $$s3policyrefusals -ne 0 ] || [ $$stspolicyarns -ne 0 ] || [ $$codebuildsharing -ne 0 ] || [ $$sampolicies -ne 0 ] || [ $$streamviewtype -ne 0 ] || [ $$dynamodbthrottling -ne 0 ] || [ $$clienttokens -ne 0 ] \
			|| [ $$principaltypes -ne 0 ] || [ $$deniedforms -ne 0 ] \
			|| [ $$sfnintegrations -ne 0 ] || [ $$schedulertargets -ne 0 ] || [ $$schedulerunsupported -ne 0 ] || [ $$snssourceowner -ne 0 ] || [ $$lambdaconditions -ne 0 ] \
			|| [ $$snsdefaultpolicy -ne 0 ] || [ $$roletrust -ne 0 ] \
			|| [ $$taggingapi -ne 0 ]; then \
		echo ""; \
		echo "error: verification failed for the following vendored IAM data:"; \
		if [ $$namespaces -ne 0 ]; then \
			echo "       the service namespace list, see its message above"; \
		fi; \
		if [ $$actions -ne 0 ]; then \
			echo "       the action resource map, see its message above"; \
		fi; \
		if [ $$authorized -ne 0 ]; then \
			echo "       the map of operations to their IAM actions, see its message above"; \
		fi; \
		if [ $$passed -ne 0 ]; then \
			echo "       the table of the roles operations pass, see its message above"; \
		fi; \
		if [ $$connectors -ne 0 ]; then \
			echo "       the table of the network connectors operations pass, see its message above"; \
		fi; \
		if [ $$tagged -ne 0 ]; then \
			echo "       the table of the tagging actions creates need, see its message above"; \
		fi; \
		if [ $$requested -ne 0 ]; then \
			echo "       the table of the resources requests name, see its message above"; \
		fi; \
		if [ $$dynamodb -ne 0 ]; then echo "       the DynamoDB condition key table"; fi; \
		if [ $$conditionkeys -ne 0 ]; then echo "       the IAM condition key table"; fi; \
		if [ $$s3control -ne 0 ]; then echo "       the S3 Control tag condition key table"; fi; \
		if [ $$requestkeys -ne 0 ]; then echo "       the request condition key table"; fi; \
		if [ $$routes -ne 0 ]; then echo "       the REST routes AWS documents, see its message above"; fi; \
		if [ $$cloudtrail -ne 0 ]; then echo "       the names CloudTrail records S3 data events under, see its message above"; fi; \
		if [ $$cloudtrailreadonly -ne 0 ]; then echo "       the CloudTrail operations it records read-only, see its message above"; fi; \
		if [ $$otelenrichment -ne 0 ]; then echo "       the metrics CloudWatch's OTel enrichment republishes, see its message above"; fi; \
		if [ $$elasticacheotel -ne 0 ]; then echo "       the OpenTelemetry metrics ElastiCache emits, see its message above"; fi; \
		if [ $$bcmtables -ne 0 ]; then echo "       the tables of AWS Data Exports, see its message above"; fi; \
		if [ $$apsapis -ne 0 ]; then echo "       the Prometheus-compatible APIs AMP serves, see its message above"; fi; \
		if [ $$apsquotas -ne 0 ]; then echo "       the quotas AMP gives a workspace, see its message above"; fi; \
		if [ $$apsscraperconfig -ne 0 ]; then echo "       the default scraper configuration AMP gives, see its message above"; fi; \
		if [ $$apseksaccess -ne 0 ]; then echo "       the access entry AMP makes for a scraper, see its message above"; fi; \
		if [ $$eksaccesspolicies -ne 0 ]; then echo "       the Kubernetes permissions EKS access policies give, see its message above"; fi; \
		if [ $$apsscraperlimits -ne 0 ]; then echo "       the limitations of AMP's scrapers, see its message above"; fi; \
		if [ $$apscwmetrics -ne 0 ]; then echo "       the metrics AMP vends to CloudWatch, see its message above"; fi; \
		if [ $$publicaccess -ne 0 ]; then echo "       the condition keys services trust to keep a policy private, see its message above"; fi; \
		if [ $$iotvariables -ne 0 ]; then echo "       the policy variables AWS IoT Core gives a connection, see its message above"; fi; \
		if [ $$globalkeys -ne 0 ]; then echo "       the global condition keys the IAM user guide describes, see its message above"; fi; \
		if [ $$kmswindows -ne 0 ]; then echo "       the values KMS takes in a request parameter, see its message above"; fi; \
		if [ $$catokens -ne 0 ]; then echo "       how long a CodeArtifact token lasts, see its message above"; fi; \
		if [ $$stslimits -ne 0 ]; then echo "       what an STS session cannot call, see its message above"; fi; \
		if [ $$slrrecordings -ne 0 ]; then echo "       the recorded service-linked role creates, see its message above"; fi; \
		if [ $$slrdocs -ne 0 ]; then echo "       the service-linked role pages of AWS's documentation, see its message above"; fi; \
		if [ $$slremulator -ne 0 ]; then echo "       the service-linked role names of AWS's emulator, see its message above"; fi; \
		if [ $$slrrefusals -ne 0 ]; then echo "       the refusals around service-linked roles AWS's evaluation suite records, see its message above"; fi; \
		if [ $$identitycenter -ne 0 ]; then echo "       what the IAM Identity Center User Guide says of IAM, see its message above"; fi; \
		if [ $$crossaccount -ne 0 ]; then echo "       what each API answers a role of another account passed to it, see its message above"; fi; \
		if [ $$resourcepolicies -ne 0 ]; then echo "       the resources whose own policy must allow a request, see its message above"; fi; \
		if [ $$accessdenied -ne 0 ]; then echo "       the policy types an access denied message names, see its message above"; fi; \
		if [ $$flinkwindows -ne 0 ]; then echo "       the maintenance windows of Managed Service for Apache Flink, see its message above"; fi; \
		if [ $$amazonmq -ne 0 ]; then echo "       what an Amazon MQ broker configuration can hold, see its message above"; fi; \
		if [ $$controlcatalog -ne 0 ]; then echo "       the ontology of AWS Control Catalog, see its message above"; fi; \
		if [ $$memorydbparameters -ne 0 ]; then echo "       MemoryDB's engine versions and parameters, see its message above"; fi; \
		if [ $$iamquotas -ne 0 ]; then echo "       IAM's quotas and character limits, see its message above"; fi; \
		if [ $$incompletearns -ne 0 ]; then echo "       what IAM does with an incomplete ARN in a policy, see its message above"; fi; \
		if [ $$principalrefusals -ne 0 ]; then echo "       what IAM answers a policy naming a principal it refuses, see its message above"; fi; \
		if [ $$tagpolicytypes -ne 0 ]; then echo "       the resource types tag policies take, see its message above"; fi; \
		if [ $$redshifttrust -ne 0 ]; then echo "       what Amazon Redshift assumes a role with, see its message above"; fi; \
		if [ $$delegationowner -ne 0 ]; then echo "       what the owner of a delegation request can do, see its message above"; fi; \
		if [ $$fullawsaccess -ne 0 ]; then echo "       the policies AWS manages in every organization, see its message above"; fi; \
		if [ $$quotarefusals -ne 0 ]; then echo "       what IAM answers a request past one of its limits, see its message above"; fi; \
		if [ $$validationanswers -ne 0 ]; then echo "       what IAM and STS answer a request they refuse, see its message above"; fi; \
		if [ $$schedulertrust -ne 0 ]; then echo "       what EventBridge Scheduler assumes a role with, see its message above"; fi; \
		if [ $$sampolicies -ne 0 ]; then echo "       the policies the SAM translator writes, see its message above"; fi; \
		if [ $$codebuildsharing -ne 0 ]; then echo "       the actions a CodeBuild resource policy may allow, see its message above"; fi; \
		if [ $$s3policyrefusals -ne 0 ]; then echo "       what S3 answers a policy it refuses, see its message above"; fi; \
		if [ $$stspolicyarns -ne 0 ]; then echo "       what STS answers the managed session policies a request names, see its message above"; fi; \
		if [ $$streamviewtype -ne 0 ]; then echo "       what a DynamoDB stream allows of its view type, see its message above"; fi; \
		if [ $$dynamodbthrottling -ne 0 ]; then echo "       when DynamoDB throttles a partition key, see its message above"; fi; \
		if [ $$clienttokens -ne 0 ]; then echo "       what a request repeated with its client token does, see its message above"; fi; \
		if [ $$principaltypes -ne 0 ]; then echo "       the principal types the IAM policy grammar gives, see its message above"; fi; \
		if [ $$deniedforms -ne 0 ]; then echo "       the access denied messages AWS's evaluation suite records, see its message above"; fi; \
		if [ $$sfnintegrations -ne 0 ]; then echo "       the AWS SDK services and operations Step Functions integrates with, see its message above"; fi; \
		if [ $$schedulertargets -ne 0 ]; then echo "       the templated targets of EventBridge Scheduler, see its message above"; fi; \
		if [ $$schedulerunsupported -ne 0 ]; then echo "       the API actions EventBridge Scheduler does not support, see its message above"; fi; \
		if [ $$snssourceowner -ne 0 ]; then echo "       the source keys a service publishing to an SNS topic sets, see its message above"; fi; \
		if [ $$lambdaconditions -ne 0 ]; then echo "       the conditions Lambda writes for AddPermission, see its message above"; fi; \
		if [ $$snsdefaultpolicy -ne 0 ]; then echo "       the policy SNS gives a new topic, see its message above"; fi; \
		if [ $$roletrust -ne 0 ]; then echo "       the trust policies of the roles AWS creates, see its message above"; fi; \
		if [ $$taggingapi -ne 0 ]; then echo "       the tagging actions each resource needs through the tagging API, see its message above"; fi; \
		exit 1; \
	fi

iam-action-resources-test: ## Run the IAM action resource generator's unit tests
	$(PYTHON) -m pytest tools/aws/test_regen_iam_action_resources.py -q

iam-authorized-actions-sync: ## Regenerate src/main/resources/aws/iam-authorized-actions.json from AWS (commit the result)
	$(PYTHON) tools/aws/regen_iam_authorized_actions.py

iam-authorized-actions-check: ## CI gate (offline): the vendored map of operations to their IAM actions must be well-formed
	@$(PYTHON) tools/aws/regen_iam_authorized_actions.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-authorized-actions.json is malformed."; \
		echo "       Run 'make iam-authorized-actions-sync' and commit the result."; \
		exit 1; \
	}

iam-authorized-actions-verify: ## CI gate (online): every vendored operation must still be authorized as AWS says
	@$(PYTHON) tools/aws/regen_iam_authorized_actions.py --verify; status=$$?; \
	if [ $$status -eq 2 ]; then \
		exit 1; \
	elif [ $$status -ne 0 ]; then \
		echo ""; \
		echo "error: the vendored map authorizes an operation as an action AWS does not check for it."; \
		echo "       Run 'make iam-authorized-actions-sync' and commit the result."; \
		exit 1; \
	fi

iam-authorized-actions-test: ## Run the IAM authorized-action generator's unit tests and those of each source it vendors
	$(PYTHON) -m pytest $(filter tools/aws/test_%.py,$(IAM_AUTHORIZED_ACTIONS_PATHS)) -q

iam-passed-roles-sync: iam-namespaces-sync ## Regenerate src/main/resources/aws/iam-passed-roles.json from AWS and botocore (commit the result)
	$(PYTHON) tools/aws/regen_iam_passed_roles.py

iam-passed-roles-check: ## CI gate (offline): every vendored role member must be what the pinned botocore gives
	@$(PYTHON) tools/aws/regen_iam_passed_roles.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-passed-roles.json is malformed or out of date."; \
		echo "       Run 'make iam-passed-roles-sync' and commit the result."; \
		exit 1; \
	}

iam-passed-roles-verify: ## CI gate (online): every vendored operation must still pass a role as AWS says
	@$(PYTHON) tools/aws/regen_iam_passed_roles.py --verify; status=$$?; \
	if [ $$status -eq 2 ]; then \
		echo ""; \
		echo "error: could not reach AWS's service reference, so nothing was verified."; \
		exit 1; \
	elif [ $$status -eq 3 ]; then \
		echo ""; \
		echo "error: the pinned botocore is not installed (pip install -r tools/aws/requirements.txt),"; \
		echo "       so nothing was verified."; \
		exit 1; \
	elif [ $$status -ne 0 ]; then \
		echo ""; \
		echo "error: the vendored table reads a role from an operation AWS does not pass it from,"; \
		echo "       or checks it for a service AWS does not pass it to."; \
		echo "       Run 'make iam-passed-roles-sync' and commit the result."; \
		exit 1; \
	fi

iam-passed-roles-test: ## Run the IAM passed role generator's unit tests
	$(PYTHON) -m pytest tools/aws/test_regen_iam_passed_roles.py -q

iam-passed-network-connectors-sync: ## Regenerate src/main/resources/aws/iam-passed-network-connectors.json from AWS and botocore (commit the result)
	$(PYTHON) tools/aws/regen_iam_passed_network_connectors.py

iam-passed-network-connectors-check: ## CI gate (offline): every vendored connector member must be what the pinned botocore gives
	@$(PYTHON) tools/aws/regen_iam_passed_network_connectors.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-passed-network-connectors.json is malformed or out of date."; \
		echo "       Run 'make iam-passed-network-connectors-sync' and commit the result."; \
		exit 1; \
	}

iam-passed-network-connectors-verify: ## CI gate (online): every vendored operation must still pass a connector as AWS says
	@$(PYTHON) tools/aws/regen_iam_passed_network_connectors.py --verify; status=$$?; \
	if [ $$status -eq 2 ]; then \
		echo ""; \
		echo "error: could not reach AWS's service reference, so nothing was verified."; \
		exit 1; \
	elif [ $$status -ne 0 ]; then \
		echo ""; \
		echo "error: the vendored table reads a connector from an operation AWS does not check it for."; \
		echo "       Run 'make iam-passed-network-connectors-sync' and commit the result."; \
		exit 1; \
	fi

iam-passed-network-connectors-test: ## Run the IAM passed network connector generator's unit tests
	$(PYTHON) -m pytest tools/aws/test_regen_iam_passed_network_connectors.py -q

iam-tag-on-create-sync: iam-namespaces-sync ## Regenerate src/main/resources/aws/iam-tag-on-create.json from AWS and botocore (commit the result)
	$(PYTHON) tools/aws/regen_iam_tag_on_create.py

iam-tag-on-create-check: ## CI gate (offline): every vendored tag member must be what the pinned botocore gives
	@$(PYTHON) tools/aws/regen_iam_tag_on_create.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-tag-on-create.json is malformed or out of date."; \
		echo "       Run 'make iam-tag-on-create-sync' and commit the result."; \
		exit 1; \
	}

iam-tag-on-create-verify: ## CI gate (online): every vendored operation must still need its tagging action as AWS says
	@$(PYTHON) tools/aws/regen_iam_tag_on_create.py --verify; status=$$?; \
	if [ $$status -eq 2 ]; then \
		echo ""; \
		echo "error: could not reach AWS's service reference, so nothing was verified."; \
		exit 1; \
	elif [ $$status -ne 0 ]; then \
		echo ""; \
		echo "error: the vendored table checks a tagging action for an operation AWS does not check it for."; \
		echo "       Run 'make iam-tag-on-create-sync' and commit the result."; \
		exit 1; \
	fi

iam-tag-on-create-test: ## Run the IAM tag-on-create generator's unit tests and those of each source it vendors
	$(PYTHON) -m pytest $(filter tools/aws/test_regen_iam_tag_on_create.py tools/aws/test_fetch_%.py,$(IAM_TAG_ON_CREATE_PATHS)) -q

iam-request-resources-sync: iam-namespaces-sync ## Regenerate src/main/resources/aws/iam-request-resources.json from AWS and botocore (commit the result)
	$(PYTHON) tools/aws/regen_iam_request_resources.py

iam-request-resources-check: ## CI gate (offline): every vendored operation's resources must be what the pinned botocore gives
	@$(PYTHON) tools/aws/regen_iam_request_resources.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-request-resources.json is malformed or out of date."; \
		echo "       Run 'make iam-request-resources-sync' and commit the result."; \
		exit 1; \
	}

iam-request-resources-verify: ## CI gate (online): every vendored operation must still be checked on the resource types AWS gives
	@$(PYTHON) tools/aws/regen_iam_request_resources.py --verify; status=$$?; \
	if [ $$status -eq 2 ]; then \
		echo ""; \
		echo "error: could not reach AWS's service reference, so nothing was verified."; \
		exit 1; \
	elif [ $$status -ne 0 ]; then \
		echo ""; \
		echo "error: the vendored table checks an operation as an action, or on resource types or"; \
		echo "       ARN formats, AWS does not give it."; \
		echo "       Run 'make iam-request-resources-sync' and commit the result."; \
		exit 1; \
	fi

iam-request-resources-test: ## Run the IAM request resource generator's unit tests and those of each page it vendors
	$(PYTHON) -m pytest $(filter tools/aws/test_%.py,$(IAM_REQUEST_RESOURCES_PATHS)) -q

.PHONY: iam-tagging-api-actions-sync iam-tagging-api-actions-check iam-tagging-api-actions-verify iam-tagging-api-actions-test
iam-tagging-api-actions-sync: ## Regenerate src/main/resources/aws/iam-tagging-api-actions.json from AWS (commit the result)
	$(PYTHON) tools/aws/regen_iam_tagging_api_actions.py

iam-tagging-api-actions-check: ## CI gate (offline): every type of the tagging API action table must hold
	@$(PYTHON) tools/aws/regen_iam_tagging_api_actions.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-tagging-api-actions.json is malformed or out of date."; \
		echo "       Run 'make iam-tagging-api-actions-sync' and commit the result."; \
		exit 1; \
	}

iam-tagging-api-actions-verify: ## CI gate (online): every type must still need the tagging actions AWS gives it
	@$(PYTHON) tools/aws/regen_iam_tagging_api_actions.py --verify; status=$$?; \
	if [ $$status -eq 2 ]; then \
		echo ""; \
		echo "error: could not reach AWS's service reference or a page of the tagging API, so nothing was verified."; \
		exit 1; \
	elif [ $$status -ne 0 ]; then \
		echo ""; \
		echo "error: the vendored table gives a resource type tagging actions AWS does not give it."; \
		echo "       Run 'make iam-tagging-api-actions-sync' and commit the result."; \
		exit 1; \
	fi

iam-tagging-api-actions-test: ## Run the IAM tagging API action generator's unit tests and those of the source it vendors
	$(PYTHON) -m pytest $(filter tools/aws/test_regen_iam_tagging_api_actions.py tools/aws/test_fetch_%.py,$(IAM_TAGGING_API_ACTIONS_PATHS)) -q

cfn-property-types-sync: ## Regenerate src/main/resources/aws/cfn-property-types.json from AWS's resource schemas (commit the result)
	$(PYTHON) tools/aws/regen_cfn_property_types.py

cfn-property-types-check: ## CI gate (offline): the vendored CloudFormation property types must be well-formed
	@$(PYTHON) tools/aws/regen_cfn_property_types.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/cfn-property-types.json is malformed."; \
		echo "       Run 'make cfn-property-types-sync' and commit the result."; \
		exit 1; \
	}

cfn-property-types-verify: ## CI gate (online): the vendored CloudFormation property types must still match AWS's schemas
	@$(PYTHON) tools/aws/regen_cfn_property_types.py --verify; status=$$?; \
	if [ $$status -eq 2 ]; then \
		echo ""; \
		echo "error: could not read AWS's CloudFormation resource schemas, so nothing was verified."; \
		exit 1; \
	elif [ $$status -ne 0 ]; then \
		echo ""; \
		echo "error: AWS has changed a resource schema the vendored property types come from."; \
		echo "       Run 'make cfn-property-types-sync' and commit the result."; \
		exit 1; \
	fi

cfn-property-types-test: ## Run the CloudFormation property type generator's unit tests
	$(PYTHON) -m pytest tools/aws/test_regen_cfn_property_types.py -q

cfn-schema-surface-sync: ## Regenerate src/test/resources/cloudformation/schema-surface.tsv from AWS's resource schemas (commit the result)
	$(PYTHON) tools/aws/regen_cfn_schema_surface.py

cfn-schema-surface-verify: ## CI gate (online): the committed CloudFormation schema surface must still match AWS's schemas
	@$(PYTHON) tools/aws/regen_cfn_schema_surface.py --verify; status=$$?; \
	if [ $$status -eq 2 ]; then \
		echo ""; \
		echo "error: could not read AWS's CloudFormation resource schemas, so nothing was verified."; \
		exit 1; \
	elif [ $$status -ne 0 ]; then \
		echo ""; \
		echo "error: AWS has changed a resource schema the CloudFormation schema surface comes from."; \
		echo "       Run 'make cfn-schema-surface-sync' and commit the result."; \
		exit 1; \
	fi

cfn-schema-surface-test: ## Run the CloudFormation schema surface generator's unit tests
	$(PYTHON) -m pytest tools/aws/test_regen_cfn_schema_surface.py -q

cfn-property-gaps-sync: ## Regenerate the rows of writable-property-gaps.tsv from the schema surface and the provisioners (commit the result)
	./mvnw test -Dtest=CfnSchemaCoverageTest#syncPropertyGaps -Dcfn.property-gaps.sync=true -Dsurefire.failIfNoSpecifiedTests=false

cfn-create-only-sync: ## Regenerate CloudFormation create-only properties, primary identifiers and update rules from AWS's resource schemas
	$(PYTHON) tools/aws/regen_cfn_create_only.py

cfn-create-only-verify: ## CI gate (online): CloudFormation create-only properties, primary identifiers and update rules must match AWS's schemas
	@$(PYTHON) tools/aws/regen_cfn_create_only.py --verify; status=$$?; \
	if [ $$status -eq 2 ]; then \
		echo ""; \
		echo "error: could not read AWS's CloudFormation resource schemas, so nothing was verified."; \
		exit 1; \
	elif [ $$status -ne 0 ]; then \
		echo ""; \
		echo "error: Vendored CloudFormation create-only properties, primary identifiers or update rules differ from AWS's schemas."; \
		echo "       Run 'make cfn-create-only-sync' and commit the result."; \
		exit 1; \
	fi

cfn-create-only-test: ## Run the CloudFormation create-only and primary identifier generator's unit tests
	$(PYTHON) -m pytest tools/aws/test_regen_cfn_create_only.py -q

cfn-handler-permissions-sync: ## Regenerate src/main/resources/aws/cfn-handler-permissions.json from AWS's resource schemas (commit the result)
	$(PYTHON) tools/aws/regen_cfn_handler_permissions.py

cfn-handler-permissions-check: ## CI gate (offline): the vendored CloudFormation handler permissions must be well-formed
	@$(PYTHON) tools/aws/regen_cfn_handler_permissions.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/cfn-handler-permissions.json is malformed."; \
		echo "       Run 'make cfn-handler-permissions-sync' and commit the result."; \
		exit 1; \
	}

cfn-handler-permissions-verify: ## CI gate (online): the vendored CloudFormation handler permissions must still match AWS's schemas
	@$(PYTHON) tools/aws/regen_cfn_handler_permissions.py --verify; status=$$?; \
	if [ $$status -eq 2 ]; then \
		echo ""; \
		echo "error: could not read AWS's CloudFormation resource schemas, so nothing was verified."; \
		exit 1; \
	elif [ $$status -ne 0 ]; then \
		echo ""; \
		echo "error: AWS has changed a resource schema the vendored handler permissions come from."; \
		echo "       Run 'make cfn-handler-permissions-sync' and commit the result."; \
		exit 1; \
	fi

cfn-handler-permissions-test: ## Run the CloudFormation handler permission generator's unit tests
	$(PYTHON) -m pytest tools/aws/test_regen_cfn_handler_permissions.py -q

cloudcontrol-handler-requests-sync: ## Regenerate src/main/resources/aws/cloudcontrol-handler-requests.json from the vendored handler calls, handler permissions and request resources (commit the result)
	$(PYTHON) tools/aws/regen_cloudcontrol_handler_requests.py

cloudcontrol-handler-requests-check: ## CI gate (offline): the Cloud Control handler requests must be what their vendored sources give
	@$(PYTHON) tools/aws/regen_cloudcontrol_handler_requests.py --check

cloudcontrol-handler-requests-verify: ## CI gate (online): the vendored Cloud Control handler calls must still be what AWS's emulator and evaluation suite publish
	@$(PYTHON) tools/aws/fetch_cloudcontrol_handler_calls.py --verify

cloudcontrol-handler-requests-test: ## Run the unit tests of the Cloud Control handler call fetcher and handler request generator
	$(PYTHON) -m pytest tools/aws/test_fetch_cloudcontrol_handler_calls.py tools/aws/test_regen_cloudcontrol_handler_requests.py -q

cfn-handler-refusals-fetch: ## Read how CloudFormation reports a resource whose handler's call was refused, from AWS's emulator and evaluation suite, into src/main/resources/aws/cfn-handler-refusals.json (network; commit the result)
	$(PYTHON) tools/aws/fetch_cfn_handler_refusals.py

cfn-handler-refusals-verify: ## CI gate (online): src/main/resources/aws/cfn-handler-refusals.json must still be what AWS's emulator and evaluation suite give
	@$(PYTHON) tools/aws/fetch_cfn_handler_refusals.py --verify

cfn-handler-refusals-test: ## Run the unit tests of the CloudFormation handler refusal fetcher
	$(PYTHON) -m pytest tools/aws/test_fetch_cfn_handler_refusals.py -q

.PHONY: dynamodb-condition-keys-sync dynamodb-condition-keys-check dynamodb-condition-keys-verify \
	dynamodb-condition-keys-test
dynamodb-condition-keys-sync: ## Regenerate DynamoDB IAM condition keys from AWS and botocore
	$(PYTHON) tools/aws/regen_dynamodb_condition_keys.py
dynamodb-condition-keys-check: ## Check DynamoDB condition request members against pinned botocore
	$(PYTHON) tools/aws/regen_dynamodb_condition_keys.py --check
dynamodb-condition-keys-verify: ## Check DynamoDB condition action keys against AWS
	$(PYTHON) tools/aws/regen_dynamodb_condition_keys.py --verify
dynamodb-condition-keys-test: ## Run the DynamoDB condition key generator's unit tests and those of the source it vendors
	$(PYTHON) -m pytest $(filter tools/aws/test_%.py,$(DYNAMODB_CONDITION_KEYS_PATHS)) -q

.PHONY: iam-condition-keys-sync iam-condition-keys-check iam-condition-keys-verify
iam-condition-keys-sync: ## Regenerate the IAM condition keys requests carry from AWS and botocore
	$(PYTHON) tools/aws/regen_iam_condition_keys.py
iam-condition-keys-check: ## Check the IAM condition key request members against pinned botocore
	$(PYTHON) tools/aws/regen_iam_condition_keys.py --check
iam-condition-keys-verify: ## Check every IAM condition key and action pair against AWS
	$(PYTHON) tools/aws/regen_iam_condition_keys.py --verify

.PHONY: s3control-tag-condition-keys-sync s3control-tag-condition-keys-check s3control-tag-condition-keys-verify
s3control-tag-condition-keys-sync: ## Regenerate the S3 actions taking s3:ResourceAccount or a signing key from AWS
	$(PYTHON) tools/aws/regen_s3control_tag_condition_keys.py
s3control-tag-condition-keys-check: ## Check offline that the S3 s3:ResourceAccount and signing key action table is well formed
	$(PYTHON) tools/aws/regen_s3control_tag_condition_keys.py --check
s3control-tag-condition-keys-verify: ## Check the S3 actions taking s3:ResourceAccount or a signing key against AWS
	$(PYTHON) tools/aws/regen_s3control_tag_condition_keys.py --verify

.PHONY: request-condition-keys-sync request-condition-keys-check request-condition-keys-verify
request-condition-keys-sync: ## Regenerate the condition keys read from requests, by name and from vendored pages, from AWS and botocore
	$(PYTHON) tools/aws/regen_request_condition_keys.py
request-condition-keys-check: ## Check the request condition key members against pinned botocore
	$(PYTHON) tools/aws/regen_request_condition_keys.py --check
request-condition-keys-verify: ## Check the request condition action keys against AWS
	$(PYTHON) tools/aws/regen_request_condition_keys.py --verify

.PHONY: documented-routes-sync legacy-routes-sync documented-routes-verify
documented-routes-sync: ## Read the REST routes AWS documents for endpoints botocore does not model again (commit the result)
	$(PYTHON) tools/aws/regen_rest_routes.py --fetch-documented
legacy-routes-sync: ## Read the legacy REST routes again from the botocore release each model's are read from (commit the result)
	$(PYTHON) tools/aws/regen_rest_routes.py --fetch-legacy
documented-routes-verify: ## CI gate (online): the vendored documented and legacy REST routes must still be what their sources give
	@status=0; \
	$(PYTHON) tools/aws/fetch_s3tables_iceberg_rest_members.py --verify || status=1; \
	$(PYTHON) tools/aws/fetch_s3tables_iceberg_rest_translations.py --verify || status=1; \
	$(PYTHON) tools/aws/fetch_glue_iceberg_rest_translations.py --verify || status=1; \
	$(PYTHON) tools/aws/fetch_glue_catalog_arns.py --verify || status=1; \
	$(PYTHON) tools/aws/fetch_bedrock_responses_routes.py --verify || status=1; \
	$(PYTHON) tools/aws/fetch_bedrock_managed_agents_routes.py --verify || status=1; \
	$(PYTHON) tools/aws/fetch_aps_prometheus_routes.py --verify || status=1; \
	$(PYTHON) tools/aws/regen_rest_routes.py --verify || status=1; \
	exit $$status

cloudtrail-s3-data-events-sync: ## Regenerate src/main/resources/aws/cloudtrail-s3-data-events.json (online; commit the result)
	$(PYTHON) tools/aws/regen_cloudtrail_s3_data_events.py

cloudtrail-s3-data-events-check: ## CI gate (offline): the vendored S3 data event names must be botocore's and the vendored page's
	@$(PYTHON) tools/aws/regen_cloudtrail_s3_data_events.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/cloudtrail-s3-data-events.json is out of date."; \
		echo "       Run 'make cloudtrail-s3-data-events-sync' and commit the result."; \
		exit 1; \
	}

cloudtrail-s3-data-events-verify: ## CI gate (online): the S3 data event names and read-only flags must still be what AWS gives
	@status=0; \
	$(PYTHON) tools/aws/fetch_cloudtrail_s3_data_events.py --verify || status=1; \
	$(PYTHON) tools/aws/regen_cloudtrail_s3_data_events.py --verify || status=1; \
	exit $$status

cloudtrail-read-only-operations-sync: ## Regenerate src/main/resources/aws/cloudtrail-read-only-operations.json (online; commit the result)
	$(PYTHON) tools/aws/regen_cloudtrail_read_only_operations.py

cloudtrail-read-only-operations-check: ## CI gate (offline): the operations the CloudTrail read-only table lists must be botocore's
	@$(PYTHON) tools/aws/regen_cloudtrail_read_only_operations.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/cloudtrail-read-only-operations.json is out of date."; \
		echo "       Run 'make cloudtrail-read-only-operations-sync' and commit the result."; \
		exit 1; \
	}

cloudtrail-read-only-operations-verify: ## CI gate (online): the CloudTrail read-only flags must still be what AWS gives
	$(PYTHON) tools/aws/regen_cloudtrail_read_only_operations.py --verify

public-access-trusted-keys-sync: ## Regenerate src/main/resources/aws/public-access-trusted-keys.json from the vendored pages (commit the result)
	$(PYTHON) tools/aws/regen_public_access_trusted_keys.py

public-access-trusted-keys-check: ## CI gate (offline): the public access trusted keys must be what the vendored pages and MEASURED give
	@$(PYTHON) tools/aws/regen_public_access_trusted_keys.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/public-access-trusted-keys.json is out of date."; \
		echo "       Run 'make public-access-trusted-keys-sync' and commit the result."; \
		exit 1; \
	}

public-access-trusted-keys-verify: ## CI gate (online): the vendored block public access pages must still say what AWS's do
	$(PYTHON) tools/aws/fetch_public_access_trusted_keys.py --verify

sns-source-owner-sync: ## Regenerate src/main/resources/aws/sns-publisher-keys.json from the vendored guide (commit the result)
	$(PYTHON) tools/aws/regen_sns_publisher_keys.py

sns-source-owner-check: ## CI gate (offline): the SNS publisher keys must be what the vendored guide gives
	@$(PYTHON) tools/aws/regen_sns_publisher_keys.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/sns-publisher-keys.json is out of date."; \
		echo "       Run 'make sns-source-owner-sync' and commit the result."; \
		exit 1; \
	}

sns-source-owner-verify: ## CI gate (online): the vendored Amazon SNS developer guide must still say what AWS's does
	$(PYTHON) tools/aws/fetch_sns_source_keys.py --verify

lambda-permission-conditions-sync: ## Regenerate src/main/resources/aws/lambda-permission-conditions.json from the vendored examples (commit the result)
	$(PYTHON) tools/aws/regen_lambda_permission_conditions.py

lambda-permission-conditions-check: ## CI gate (offline): the Lambda permission conditions must be what the vendored examples give
	@$(PYTHON) tools/aws/regen_lambda_permission_conditions.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/lambda-permission-conditions.json is out of date."; \
		echo "       Run 'make lambda-permission-conditions-sync' and commit the result."; \
		exit 1; \
	}

lambda-permission-conditions-verify: ## CI gate (online): the vendored Lambda developer guide examples must still say what AWS's do
	$(PYTHON) tools/aws/fetch_lambda_permission_outputs.py --verify

role-trust-policies-sync: ## Regenerate src/main/resources/aws/role-trust-policies.json from the vendored pages (commit the result)
	$(PYTHON) tools/aws/regen_role_trust_policies.py

role-trust-policies-check: ## CI gate (offline): the trust policies of the roles AWS creates must be what the vendored pages give
	@$(PYTHON) tools/aws/regen_role_trust_policies.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/role-trust-policies.json is out of date."; \
		echo "       Run 'make role-trust-policies-sync' and commit the result."; \
		exit 1; \
	}

role-trust-policies-verify: ## CI gate (online): the vendored pages on the roles AWS creates must still say what AWS's do
	$(PYTHON) tools/aws/fetch_role_trust_policies.py --verify

sns-default-topic-policy-sync: ## Regenerate src/main/resources/aws/sns-default-topic-policy.json from the vendored guides (commit the result)
	$(PYTHON) tools/aws/regen_sns_default_topic_policy.py

sns-default-topic-policy-check: ## CI gate (offline): the SNS default topic policy must be what the vendored guides give
	@$(PYTHON) tools/aws/regen_sns_default_topic_policy.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/sns-default-topic-policy.json is out of date."; \
		echo "       Run 'make sns-default-topic-policy-sync' and commit the result."; \
		exit 1; \
	}

sns-default-topic-policy-verify: ## CI gate (online): the vendored SNS, EventBridge and Developer Tools console guide examples must still say what AWS's do
	$(PYTHON) tools/aws/fetch_sns_default_topic_policy.py --verify

iam-global-condition-keys-sync: ## Regenerate src/main/resources/aws/iam-global-condition-keys.json from the vendored pages (commit the result)
	$(PYTHON) tools/aws/regen_iam_global_condition_keys.py

iam-global-condition-keys-check: ## CI gate (offline): the global condition keys must be what the vendored pages give
	@$(PYTHON) tools/aws/regen_iam_global_condition_keys.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-global-condition-keys.json is out of date."; \
		echo "       Run 'make iam-global-condition-keys-sync' and commit the result."; \
		exit 1; \
	}

iam-global-condition-keys-verify: ## CI gate (online): the vendored IAM user guide pages must still say what AWS's do
	$(PYTHON) tools/aws/fetch_iam_global_condition_keys.py --verify

iam-principal-types-sync: ## Regenerate src/main/resources/aws/iam-principal-types.json from the vendored policy grammar (commit the result)
	$(PYTHON) tools/aws/regen_iam_principal_types.py

iam-principal-types-check: ## CI gate (offline): the principal types must be what the vendored policy grammar gives
	@$(PYTHON) tools/aws/regen_iam_principal_types.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-principal-types.json is out of date."; \
		echo "       Run 'make iam-principal-types-sync' and commit the result."; \
		exit 1; \
	}

iam-principal-types-verify: ## CI gate (online): the vendored IAM User Guide policy grammar must still say what AWS's does
	$(PYTHON) tools/aws/fetch_iam_principal_types.py --verify

iam-access-denied-forms-sync: ## Regenerate src/main/resources/aws/iam-access-denied-forms.json from the vendored suite messages and botocore (commit the result)
	$(PYTHON) tools/aws/regen_iam_access_denied_forms.py

iam-access-denied-forms-check: ## CI gate (offline): the access denied forms must be what the vendored suite messages and botocore give
	@$(PYTHON) tools/aws/regen_iam_access_denied_forms.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iam-access-denied-forms.json is out of date."; \
		echo "       Run 'make iam-access-denied-forms-sync' and commit the result."; \
		exit 1; \
	}

iam-access-denied-forms-verify: ## CI gate (online): the vendored access denied messages must still be what AWS's evaluation suite records
	$(PYTHON) tools/aws/fetch_access_denied_forms.py --verify

iot-policy-variables-sync: ## Regenerate src/main/resources/aws/iot-policy-variables.json from the vendored pages and botocore (commit the result)
	$(PYTHON) tools/aws/regen_iot_policy_variables.py

iot-policy-variables-check: ## CI gate (offline): the IoT policy variables must be what the vendored pages and pinned botocore give
	@$(PYTHON) tools/aws/regen_iot_policy_variables.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/iot-policy-variables.json is out of date."; \
		echo "       Run 'make iot-policy-variables-sync' and commit the result."; \
		exit 1; \
	}

iot-policy-variables-verify: ## CI gate (online): the vendored IoT policy variable pages must still say what AWS's do
	$(PYTHON) tools/aws/fetch_iot_policy_variables.py --verify

kms-request-shapes-verify: ## CI gate (online): the vendored KMS API reference, quota and condition pages must still hold
	$(PYTHON) tools/aws/fetch_kms_parameter_windows.py --verify
	$(PYTHON) tools/aws/fetch_kms_resource_quotas.py --verify
	$(PYTHON) tools/aws/fetch_kms_conditions.py --verify
	$(PYTHON) tools/aws/fetch_kms_attestation.py --verify

kms-request-shapes-test: ## Run the KMS request shape generator's unit tests and those of the pages it vendors
	$(PYTHON) -m pytest $(filter tools/aws/test_%.py,$(KMS_REQUEST_SHAPES_PATHS)) -q

codeartifact-request-shapes-verify: ## CI gate (online): the vendored CodeArtifact guide sentences must still hold
	$(PYTHON) tools/aws/fetch_codeartifact_token_lifetimes.py --verify

codeartifact-request-shapes-test: ## Run the CodeArtifact request shape generator's tests and those of its page
	$(PYTHON) -m pytest $(filter tools/aws/test_%.py,$(CODEARTIFACT_REQUEST_SHAPES_PATHS)) -q

sts-session-limits-verify: ## CI gate (online): the vendored STS API reference session limits must still hold
	$(PYTHON) tools/aws/fetch_sts_session_limits.py --verify

sts-session-limits-test: ## Run the STS request shape generator's unit tests and those of the pages it vendors
	$(PYTHON) -m pytest $(filter tools/aws/test_%.py,$(STS_SESSION_LIMITS_PATHS)) -q

cloudwatch-otel-enrichment-sync: ## Regenerate src/main/resources/aws/cloudwatch-otel-enrichment.json (online; commit the result)
	$(PYTHON) tools/aws/regen_cloudwatch_otel_enrichment.py

cloudwatch-otel-enrichment-check: ## CI gate (offline): the vendored OTel enrichment table must be well formed
	@$(PYTHON) tools/aws/regen_cloudwatch_otel_enrichment.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/cloudwatch-otel-enrichment.json is malformed."; \
		echo "       Run 'make cloudwatch-otel-enrichment-sync' and commit the result."; \
		exit 1; \
	}

cloudwatch-otel-enrichment-verify: ## CI gate (online): the vendored OTel enrichment table must still be what the CloudWatch user guide gives
	$(PYTHON) tools/aws/regen_cloudwatch_otel_enrichment.py --verify

snowball-sync: ## Copy the Snowball stemmers and stopwords text search uses from their pinned releases (online; commit the result)
	$(PYTHON) tools/aws/fetch_snowball_stemmers.py

snowball-verify: ## Compare the vendored Snowball stemmers and stopwords with their pinned releases (online)
	$(PYTHON) tools/aws/fetch_snowball_stemmers.py --verify

amplifygen3-auth-schema-sync: ## Copy the schema of Amplify Gen 3's sign-in settings from its AWS CLI release (online; commit the result)
	$(PYTHON) tools/aws/fetch_amplifygen3_auth_schema.py

amplifygen3-auth-schema-verify: ## Compare the vendored schema of Amplify Gen 3's sign-in settings with its release (online)
	$(PYTHON) tools/aws/fetch_amplifygen3_auth_schema.py --verify

amplifygen3-email-templates-sync: ## Copy the sign-in emails of Amplify Gen 3 from their AWS CLI release (online; commit the result)
	$(PYTHON) tools/aws/fetch_amplifygen3_email_templates.py

amplifygen3-email-templates-verify: ## Compare the vendored sign-in emails of Amplify Gen 3 with their release (online)
	$(PYTHON) tools/aws/fetch_amplifygen3_email_templates.py --verify

elasticache-otel-metrics-sync: ## Regenerate src/main/resources/aws/elasticache-otel-metrics.json (online; commit the result)
	$(PYTHON) tools/aws/regen_elasticache_otel_metrics.py

elasticache-otel-metrics-check: ## CI gate (offline): the vendored ElastiCache OpenTelemetry metrics table must be well formed
	@$(PYTHON) tools/aws/regen_elasticache_otel_metrics.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/elasticache-otel-metrics.json is malformed."; \
		echo "       Run 'make elasticache-otel-metrics-sync' and commit the result."; \
		exit 1; \
	}

elasticache-otel-metrics-verify: ## CI gate (online): the vendored ElastiCache OpenTelemetry metrics table must still be what the ElastiCache user guide gives
	$(PYTHON) tools/aws/regen_elasticache_otel_metrics.py --verify

bcm-data-exports-tables-sync: ## Regenerate src/main/resources/aws/bcm-data-exports-tables.json (online; commit the result)
	$(PYTHON) tools/aws/regen_bcm_data_exports_tables.py

bcm-data-exports-tables-check: ## CI gate (offline): the vendored AWS Data Exports tables must be well formed
	@$(PYTHON) tools/aws/regen_bcm_data_exports_tables.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/bcm-data-exports-tables.json is malformed."; \
		echo "       Run 'make bcm-data-exports-tables-sync' and commit the result."; \
		exit 1; \
	}

bcm-data-exports-tables-verify: ## CI gate (online): the vendored AWS Data Exports tables must still be what the Data Exports user guide gives
	$(PYTHON) tools/aws/regen_bcm_data_exports_tables.py --verify

aps-prometheus-apis-sync: ## Regenerate src/main/resources/aws/aps-prometheus-apis.json (online; commit the result)
	$(PYTHON) tools/aws/regen_aps_prometheus_apis.py

aps-prometheus-apis-check: ## CI gate (offline): the vendored AMP Prometheus-compatible API table must be well formed
	@$(PYTHON) tools/aws/regen_aps_prometheus_apis.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/aps-prometheus-apis.json is malformed."; \
		echo "       Run 'make aps-prometheus-apis-sync' and commit the result."; \
		exit 1; \
	}

aps-prometheus-apis-verify: ## CI gate (online): the vendored AMP Prometheus-compatible API table must still be what the AMP user guide gives
	$(PYTHON) tools/aws/regen_aps_prometheus_apis.py --verify

aps-quotas-sync: ## Regenerate src/main/resources/aws/aps-quotas.json (online; commit the result)
	$(PYTHON) tools/aws/regen_aps_quotas.py

aps-quotas-check: ## CI gate (offline): the vendored AMP quota table must be well formed
	@$(PYTHON) tools/aws/regen_aps_quotas.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/aps-quotas.json is malformed."; \
		echo "       Run 'make aps-quotas-sync' and commit the result."; \
		exit 1; \
	}

aps-quotas-verify: ## CI gate (online): the vendored AMP quota table must still be what the AMP user guide gives
	$(PYTHON) tools/aws/regen_aps_quotas.py --verify

aps-default-scraper-configuration-sync: ## Regenerate src/main/resources/aws/aps-default-scraper-configuration.json (online; commit the result)
	$(PYTHON) tools/aws/regen_aps_default_scraper_configuration.py

aps-default-scraper-configuration-check: ## CI gate (offline): the vendored AMP default scraper configuration must be well formed
	@$(PYTHON) tools/aws/regen_aps_default_scraper_configuration.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/aps-default-scraper-configuration.json is malformed."; \
		echo "       Run 'make aps-default-scraper-configuration-sync' and commit the result."; \
		exit 1; \
	}

aps-default-scraper-configuration-verify: ## CI gate (online): the vendored AMP default scraper configuration must still be what the AMP user guide gives
	$(PYTHON) tools/aws/regen_aps_default_scraper_configuration.py --verify

aps-eks-access-entry-sync: ## Regenerate src/main/resources/aws/aps-eks-access-entry.json (online; commit the result)
	$(PYTHON) tools/aws/regen_aps_eks_access_entry.py

aps-eks-access-entry-check: ## CI gate (offline): the vendored access entry AMP makes for a scraper must be well formed
	@$(PYTHON) tools/aws/regen_aps_eks_access_entry.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/aps-eks-access-entry.json is malformed."; \
		echo "       Run 'make aps-eks-access-entry-sync' and commit the result."; \
		exit 1; \
	}

aps-eks-access-entry-verify: ## CI gate (online): the vendored access entry AMP makes for a scraper must still be what the AMP user guide says
	$(PYTHON) tools/aws/regen_aps_eks_access_entry.py --verify

eks-access-policy-permissions-sync: ## Regenerate src/main/resources/aws/eks-access-policy-permissions.json (online; commit the result)
	$(PYTHON) tools/aws/regen_eks_access_policy_permissions.py

eks-access-policy-permissions-check: ## CI gate (offline): the vendored permissions of the EKS access policies must be well formed
	@$(PYTHON) tools/aws/regen_eks_access_policy_permissions.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/eks-access-policy-permissions.json is malformed."; \
		echo "       Run 'make eks-access-policy-permissions-sync' and commit the result."; \
		exit 1; \
	}

eks-access-policy-permissions-verify: ## CI gate (online): the vendored permissions of the EKS access policies must still be what the EKS user guide says
	$(PYTHON) tools/aws/regen_eks_access_policy_permissions.py --verify

aps-scraper-limitations-sync: ## Regenerate src/main/resources/aws/aps-scraper-limitations.json (online; commit the result)
	$(PYTHON) tools/aws/regen_aps_scraper_limitations.py

aps-scraper-limitations-check: ## CI gate (offline): the vendored limitations of AMP's scrapers must be well formed
	@$(PYTHON) tools/aws/regen_aps_scraper_limitations.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/aps-scraper-limitations.json is malformed."; \
		echo "       Run 'make aps-scraper-limitations-sync' and commit the result."; \
		exit 1; \
	}

aps-scraper-limitations-verify: ## CI gate (online): the vendored limitations of AMP's scrapers must still be what the AMP user guide says
	$(PYTHON) tools/aws/regen_aps_scraper_limitations.py --verify

aps-cloudwatch-metrics-sync: ## Regenerate src/main/resources/aws/aps-cloudwatch-metrics.json (online; commit the result)
	$(PYTHON) tools/aws/regen_aps_cloudwatch_metrics.py

aps-cloudwatch-metrics-check: ## CI gate (offline): the vendored metrics AMP vends to CloudWatch must be well formed
	@$(PYTHON) tools/aws/regen_aps_cloudwatch_metrics.py --check || { \
		echo ""; \
		echo "error: src/main/resources/aws/aps-cloudwatch-metrics.json is malformed."; \
		echo "       Run 'make aps-cloudwatch-metrics-sync' and commit the result."; \
		exit 1; \
	}

aps-cloudwatch-metrics-verify: ## CI gate (online): the vendored metrics AMP vends to CloudWatch must still be what the AMP user guide says
	$(PYTHON) tools/aws/regen_aps_cloudwatch_metrics.py --verify
