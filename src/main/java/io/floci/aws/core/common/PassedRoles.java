package io.floci.aws.core.common;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * The IAM roles a request passes to a service, which the caller also needs {@code iam:PassRole} on.
 * The IAM user guide: "To pass a role (and its permissions) to an AWS service, a user must have
 * permissions to pass the role to the service." AWS's Service Reference names, for each operation
 * that passes one, the service the role goes to, which the check offers as {@code iam:PassedToService};
 * where the request carries the role differs per operation.
 *
 * <p>Most operations name their roles in plain request members, which {@link PassedRoleMembers} reads
 * from a table generated from the Service Reference and botocore's models. A member that takes a role
 * by name is read as the role IAM holds under that name, or else the one the name gives in the
 * request's account, and a role the Service Reference passes to no named service is checked with no
 * {@code iam:PassedToService}. The operations below are read here instead, since their roles are not
 * such a member.
 *
 * <p>An EC2 request names an instance profile rather than a role, and passes the roles the profile
 * holds. Launching from a launch template passes nothing here: the EC2 user guide warns that a user
 * who can create launch template versions "can potentially update a launch template to pass an IAM
 * role to an instance even if they don't have the iam:PassRole permission", so the role is checked
 * where the template is created.
 *
 * <p>IAM's {@code AddRoleToInstanceProfile} passes the role it adds to {@code ec2.amazonaws.com}, since
 * every instance running with the profile then gets that role's credentials: "The caller of this
 * operation must be granted the PassRole permission on the IAM role by a permissions policy." The
 * request names the role without its path, so it is checked on the ARN IAM holds the role under.
 *
 * <p>An Auto Scaling group is different: the EC2 Auto Scaling user guide has the permission "needed on
 * the IAM identity (user or role) that creates or updates an Auto Scaling group using a launch template
 * that specifies an instance profile", and an instance refresh to a desired configuration needs it
 * the same way. A group request passes the roles of the instance profile in each launch template it
 * names, at the version the group launches from, to {@code ec2.amazonaws.com}; a refresh's desired
 * configuration is read merged with the group, as Auto Scaling applies it. A launch configuration
 * passes its profile's roles where it is created, the one it names or else the one of the instance it
 * is made from. A service-linked role the request names and a lifecycle hook's role go
 * to {@code autoscaling.amazonaws.com}, except the default service-linked role: the permission is
 * "Needed when a nondefault service-linked role, an IAM role for a lifecycle hook, or a launch
 * template that specifies an instance profile ... is provided".
 *
 * <p>An ECS request that starts tasks from a task definition passes the definition's task role and
 * task execution role: the ECS developer guide has the role EventBridge runs scheduled tasks with
 * hold {@code iam:PassRole} "for each task execution role, task role, or task role override". A role
 * override is checked as well, not instead, since Floci runs a task with its definition's task role.
 * ECS infrastructure roles go to {@code ecs.amazonaws.com} ("To use an ECS infrastructure IAM role,
 * you must grant your user permission to pass the role to Amazon ECS"), task roles to
 * {@code ecs-tasks.amazonaws.com}.
 *
 * <p>EKS's cluster, node group, Fargate profile and add-on roles are read from the table, a cluster's
 * {@code roleArn} going to {@code eks.amazonaws.com} and its EKS Auto Mode {@code computeConfig.nodeRoleArn}
 * to {@code ec2.amazonaws.com}, as the vendored EKS role source gives them. A Pod Identity association passes its
 * {@code roleArn} to {@code pods.eks.amazonaws.com}: the EKS user guide has "The IAM principal that is
 * creating the association must have iam:PassRole." Its target role is not passed but assumed with the
 * association's role: "Pod Identity then automatically performs two role assumptions in sequence: first
 * assuming the EKS Pod Identity role, then using those credentials to assume the Target IAM Role." An
 * access entry passes its principal to {@code ec2.amazonaws.com} for the node types alone: "If you create
 * an access entry with type EC2_LINUX or EC2_WINDOWS, the IAM principal creating the access entry must
 * have the iam:PassRole permission."
 *
 * <p>An EMR cluster's service and automatic scaling roles, given by name or ARN, and the roles of the instance
 * profile its {@code JobFlowRole} names are read from the table, to the services the vendored EMR role source gives
 * them: {@code elasticmapreduce.amazonaws.com}, {@code application-autoscaling.amazonaws.com} and
 * {@code ec2.amazonaws.com}.
 *
 * <p>API Gateway's roles are read from the table for the operation its route resolves to: credentials members, the
 * value of a REST API update's patch operation whose path names one ({@code [path=/credentials]}), and the API Gateway
 * extensions of an import's OpenAPI definition, JSON or YAML, read as its service reads it
 * ({@link Lookups#openApiDefinitions}).
 *
 * <p>A CloudWatch telemetry pipeline's roles are read from the configuration its request carries, YAML as the
 * Observability Admin API reference has it ("The configuration is specified in YAML format"), at the parameters the
 * table gives of its source and its extension, as the guide's pipeline pages name them ("aws.sts_role_arn: The ARN
 * of the IAM role to assume"): the CloudWatch user guide has "The IAM principal that calls CreateTelemetryPipeline
 * needs iam:PassRole permission for any roles referenced in the pipeline configuration". They go to the service the
 * table gives the pipeline's source type, the one its source role's trust policy names, and also to the one the
 * guide gives for a lookup processor or a conditional route: "For third-party pipelines that use a lookup processor
 * or conditional routing, also allow logs.amazonaws.com in iam:PassedToService".
 *
 * <p>A CloudFormation stack's service role is checked where a request names it, and not on later
 * operations that reuse it: CloudFormation "uses this role even if the users don't have permission
 * to pass it". A self-managed StackSet that names no administration role passes the default one:
 * "Even when you don't specify the AdministrationRoleARN parameter, the IAM principal calling
 * CreateStackSet or UpdateStackSet must have iam:PassRole permission for the
 * AWSCloudFormationStackSetAdministrationRole role."
 *
 * <p>A Redshift request passes the roles it associates with a cluster, to {@code redshift.amazonaws.com}:
 * the Redshift management guide has "To associate an IAM role with a cluster, a user must have
 * iam:PassRole permission for that IAM role." A role a request names only as the cluster's default
 * passes nothing of its own, since the default is one of the roles the cluster holds ("To set an
 * associated IAM role as the default for the cluster"). A Redshift Serverless namespace's roles and a
 * scheduled action's role go to {@code redshift-serverless.amazonaws.com}, and so does a namespace's
 * default, which Floci keeps whether or not the namespace's roles hold it. Redshift takes a role only
 * under the ARN IAM holds it under, path included, so the ARN as the request names it is the role it
 * passes.
 *
 * <p>An RDS request passes to {@code rds.amazonaws.com} every role it names for the instance or cluster:
 * the role it adds or removes, a proxy's role, an export task's role, the Enhanced Monitoring role (the
 * RDS user guide: "The user that enables Enhanced Monitoring must be granted the PassRole permission."),
 * the directory role it names by name, a cluster's associated roles, and the role an option takes in its
 * {@code IAM_ROLE_ARN} setting, as SQL Server's backup and audit options do. A DMS endpoint passes to
 * {@code dms.amazonaws.com} its service access role and the roles its settings name for each engine, and
 * a replication instance the role its Kerberos settings name.
 *
 * <p>An SNS topic's delivery status roles are attributes, which "are used to give Amazon SNS write access
 * to use CloudWatch Logs on your behalf": {@code <ENDPOINT>SuccessFeedbackRoleArn} and
 * {@code <ENDPOINT>FailureFeedbackRoleArn} for each kind of endpoint. So are a platform application's
 * {@code SuccessFeedbackRoleArn} and {@code FailureFeedbackRoleArn}, a Firehose subscription's
 * {@code SubscriptionRoleArn} and the SMS {@code DeliveryStatusIAMRole}; all go to {@code sns.amazonaws.com}.
 * A CloudWatch Logs subscription filter policy names its role in its document: "To perform a
 * PutAccountPolicy subscription filter operation for any destination except a Lambda function, you must
 * also have the iam:PassRole permission."
 *
 * <p>A Service Catalog launch constraint names its launch role in its parameters document, by
 * {@code RoleArn} or by {@code LocalRoleName}, which names the role without its path, so it is checked on
 * the ARN IAM holds the role under. An SWF decision that starts a workflow execution names its Lambda role
 * in the attributes its {@code decisionType} names.
 */
final class PassedRoles {

    private static final Logger LOG = Logger.getLogger(PassedRoles.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** Reads the CBOR bodies the RPC v2 path carries, which name the role in the same member JSON does. */
    private static final ObjectMapper CBOR_MAPPER = JacksonConfig.cborMapper();
    /** The fields of an OpenAPI Path Item that hold its Operation objects, one for each HTTP method. */
    private static final Set<String> OPENAPI_OPERATIONS =
            Set.of("get", "put", "post", "delete", "options", "head", "patch", "trace");

    /** An IAM role ARN, the only resource {@code iam:PassRole} acts on. */
    private static final Pattern ROLE_ARN = Pattern.compile("^arn:[a-z0-9-]+:iam::\\d{12}:role/.+");

    private static final String LAMBDA = ServicePrincipals.of("lambda");
    private static final String EC2 = ServicePrincipals.of("ec2");
    private static final String VPC_FLOW_LOGS = ServicePrincipals.of("vpc-flow-logs");
    private static final String ECS = ServicePrincipals.of("ecs");
    private static final String ECS_TASKS = ServicePrincipals.of("ecs-tasks");
    private static final String EVENTS = ServicePrincipals.of("events");
    private static final String SCHEDULER = ServicePrincipals.of("scheduler");
    private static final String PIPES = ServicePrincipals.of("pipes");
    private static final String EKS_PODS = ServicePrincipals.of("pods.eks");
    private static final String CLOUDFORMATION = ServicePrincipals.of("cloudformation");
    private static final String AUTOSCALING = ServicePrincipals.of("autoscaling");
    private static final String REDSHIFT = ServicePrincipals.of("redshift");
    private static final String REDSHIFT_SERVERLESS = ServicePrincipals.of("redshift-serverless");
    private static final String RDS = ServicePrincipals.of("rds");
    private static final String DMS = ServicePrincipals.of("dms");
    private static final String SNS = ServicePrincipals.of("sns");
    private static final String LOGS = ServicePrincipals.of("logs");
    private static final String SERVICE_CATALOG = ServicePrincipals.of("servicecatalog");
    private static final String SWF = ServicePrincipals.of("swf");

    /** The topic attributes that name a delivery status role, a success and a failure one per kind of endpoint. */
    private static final Set<String> SNS_TOPIC_ROLES = Set.of(
            "ApplicationSuccessFeedbackRoleArn", "ApplicationFailureFeedbackRoleArn",
            "FirehoseSuccessFeedbackRoleArn", "FirehoseFailureFeedbackRoleArn",
            "HTTPSuccessFeedbackRoleArn", "HTTPFailureFeedbackRoleArn",
            "LambdaSuccessFeedbackRoleArn", "LambdaFailureFeedbackRoleArn",
            "SQSSuccessFeedbackRoleArn", "SQSFailureFeedbackRoleArn");
    private static final Set<String> SNS_SUBSCRIPTION_ROLES = Set.of("SubscriptionRoleArn");
    private static final Set<String> SNS_PLATFORM_ROLES = Set.of("SuccessFeedbackRoleArn", "FailureFeedbackRoleArn");
    private static final Set<String> SNS_SMS_ROLES = Set.of("DeliveryStatusIAMRole");
    private static final String SUBSCRIPTION_FILTER_POLICY = "SUBSCRIPTION_FILTER_POLICY";
    private static final String LAUNCH_CONSTRAINT = "LAUNCH";
    /** The SWF decisions that start a workflow execution, and the member each carries its attributes in. */
    private static final Map<String, String> SWF_EXECUTION_DECISIONS = Map.of(
            "ContinueAsNewWorkflowExecution", "continueAsNewWorkflowExecutionDecisionAttributes",
            "StartChildWorkflowExecution", "startChildWorkflowExecutionDecisionAttributes");

    /** The RDS operations whose request takes a {@code MonitoringRoleArn}. */
    private static final Set<String> RDS_MONITORING_ROLE = Set.of("rds:CreateDBCluster", "rds:CreateDBInstance",
            "rds:CreateDBInstanceReadReplica", "rds:ModifyDBCluster", "rds:ModifyDBInstance",
            "rds:RestoreDBClusterFromSnapshot", "rds:RestoreDBClusterToPointInTime");
    /** The RDS operations whose request takes a cluster's {@code AssociatedRoles}. */
    private static final Set<String> RDS_ASSOCIATED_ROLES = Set.of("rds:CreateDBCluster",
            "rds:RestoreDBClusterFromSnapshot", "rds:RestoreDBClusterToPointInTime");
    /** An associated role's ARN, in either list form the RDS handler reads, at any index. */
    private static final Pattern ASSOCIATED_ROLE =
            Pattern.compile("AssociatedRoles\\.(DBClusterAssociatedRole|member)\\.\\d+\\.RoleArn");
    /** The option setting SQL Server's backup and audit options take their role in. */
    private static final String OPTION_ROLE_SETTING = "IAM_ROLE_ARN";
    private static final String DMS_SERVICE_ACCESS_ROLE = "ServiceAccessRoleArn";
    private static final String DMS_SECRETS_ROLE = "SecretsManagerAccessRoleArn";
    /**
     * The role members of each DMS endpoint settings structure, as the DMS model gives them. Every structure
     * here is one the DMS handler stores; the others ({@code KafkaSettings}, {@code RedisSettings},
     * {@code TimestreamSettings}) name no role.
     */
    private static final Map<String, List<String>> DMS_SETTINGS_ROLES = Map.ofEntries(
            Map.entry("DynamoDbSettings", List.of(DMS_SERVICE_ACCESS_ROLE)),
            Map.entry("S3Settings", List.of(DMS_SERVICE_ACCESS_ROLE)),
            Map.entry("DmsTransferSettings", List.of(DMS_SERVICE_ACCESS_ROLE)),
            Map.entry("KinesisSettings", List.of(DMS_SERVICE_ACCESS_ROLE)),
            Map.entry("ElasticsearchSettings", List.of(DMS_SERVICE_ACCESS_ROLE)),
            Map.entry("NeptuneSettings", List.of(DMS_SERVICE_ACCESS_ROLE)),
            Map.entry("RedshiftSettings", List.of(DMS_SERVICE_ACCESS_ROLE, DMS_SECRETS_ROLE)),
            Map.entry("PostgreSQLSettings", List.of(DMS_SERVICE_ACCESS_ROLE, DMS_SECRETS_ROLE)),
            Map.entry("MySQLSettings", List.of(DMS_SERVICE_ACCESS_ROLE, DMS_SECRETS_ROLE)),
            Map.entry("MongoDbSettings", List.of(DMS_SECRETS_ROLE)),
            Map.entry("OracleSettings", List.of(DMS_SECRETS_ROLE, "SecretsManagerOracleAsmAccessRoleArn")),
            Map.entry("SybaseSettings", List.of(DMS_SECRETS_ROLE)),
            Map.entry("MicrosoftSQLServerSettings", List.of(DMS_SECRETS_ROLE)),
            Map.entry("IBMDb2Settings", List.of(DMS_SECRETS_ROLE)),
            Map.entry("DocDbSettings", List.of(DMS_SECRETS_ROLE)),
            Map.entry("GcpMySQLSettings", List.of(DMS_SECRETS_ROLE)));

    private static final String STACK_SET_ADMINISTRATION_ROLE = "AWSCloudFormationStackSetAdministrationRole";
    private static final String SERVICE_MANAGED = "SERVICE_MANAGED";
    /** The end of the default Auto Scaling service-linked role's ARN; passing that role needs no permission. */
    private static final String DEFAULT_AUTOSCALING_ROLE =
            ":role/aws-service-role/" + AUTOSCALING + "/AWSServiceRoleForAutoScaling";

    /** A role a request passes, and the service principal it is passed to; null when AWS names none. */
    record PassedRole(String roleArn, String passedToService) {
    }

    /** What a request names that holds the roles it passes, looked up in the request's account and Region. */
    interface Lookups {

        /** The ARNs of the roles an EC2 instance profile holds, looked up by its name or its ARN. */
        List<String> instanceProfileRoleArns(String profileName, String profileArn);

        /** The task role and task execution role of the ECS task definition {@code reference} names. */
        List<String> taskDefinitionRoles(String reference);

        /** The permission model of the StackSet named {@code stackSetName}; empty when there is none. */
        Optional<String> stackSetPermissionModel(String stackSetName);

        /**
         * The instance profile, by its ARN or else its name, of the launch template version an Auto Scaling
         * group launches from when it names this template and version; empty when there is none.
         */
        Optional<String> launchTemplateInstanceProfile(String templateId, String templateName, String version);

        /** The instance profile, by its ARN, a launch configuration made from this EC2 instance takes from it. */
        Optional<String> launchConfigurationInstanceProfile(String instanceId);

        /**
         * The instance profile of the launch template version the group launches from once an instance
         * refresh applies this desired configuration, each part as the request gives it or null.
         */
        Optional<String> instanceRefreshInstanceProfile(String groupName, String templateId, String templateName,
                                                        String version);

        /**
         * The ARN of the role {@code roleName}, a name with any path, names in the request's account: Batch's
         * {@code /foo/bar} is the role {@code bar} of the path {@code /foo/}.
         */
        String roleArn(String roleName);

        /**
         * The ARN, path included, of the role IAM holds under {@code roleName}, or under the name a path prefixes with
         * that path; empty when it holds none.
         */
        Optional<String> heldRoleArn(String roleName);

        /** The type of the Service Catalog constraint {@code constraintId}; empty when there is none. */
        Optional<String> serviceCatalogConstraintType(String constraintId);

        /**
         * The OpenAPI definitions a request for {@code operation} can import from its {@code body}, as its service takes
         * them and reads them before it reads the roles they name: API Gateway resolves a REST API definition's
         * {@code ${AWS::Region}}, {@code ${AWS::AccountId}} and {@code ${AWS::Partition}}, and takes an HTTP API's from
         * its body's {@code body} or {@code Body}, or else from the whole body. Empty for an operation whose service
         * says nothing, whose definition is then read where the table locates it.
         */
        default List<String> openApiDefinitions(String operation, String body) {
            return List.of();
        }
    }

    private PassedRoles() {
    }

    /**
     * The roles a request for {@code operation}, as {@code <namespace>:<Operation>}, passes; empty when the operation
     * passes none or the request names none.
     */
    static List<PassedRole> of(String operation, ContainerRequestContext ctx, Lookups lookups) {
        List<PassedRole> byHand = byHand(operation, ctx, lookups);
        return byHand != null ? byHand : fromTable(operation, PassedRoleMembers.of(operation), ctx, lookups);
    }

    /**
     * The roles a request for {@code action} passes, for an operation read here rather than from the table;
     * null for any other.
     */
    static List<PassedRole> byHand(String action, ContainerRequestContext ctx, Lookups lookups) {
        return switch (action) {
            case "lambda:CreateWebFunction" ->
                    fromJson(ctx, LAMBDA, "revisionConfig", "serviceConfig", "executionRoleArn");
            case "lambda:CreateWebFunctionRevision" -> fromJson(ctx, LAMBDA, "serviceConfig", "executionRoleArn");
            case "ec2:RunInstances", "ec2:AssociateIamInstanceProfile", "ec2:ReplaceIamInstanceProfileAssociation" ->
                    fromInstanceProfile(ctx, lookups, "IamInstanceProfile");
            case "ec2:RequestSpotInstances" ->
                    fromInstanceProfile(ctx, lookups, "LaunchSpecification.IamInstanceProfile");
            case "ec2:CreateLaunchTemplate", "ec2:CreateLaunchTemplateVersion" ->
                    fromInstanceProfile(ctx, lookups, "LaunchTemplateData.IamInstanceProfile");
            case "ec2:CreateFlowLogs" -> fromForm(ctx, VPC_FLOW_LOGS, "DeliverLogsPermissionArn");
            case "iam:AddRoleToInstanceProfile" -> instanceProfileRole(ctx, lookups);
            case "ecs:RegisterTaskDefinition", "ecs:RunTask", "ecs:StartTask", "ecs:CreateService", "ecs:UpdateService",
                 "ecs:CreateTaskSet", "ecs:CreateCapacityProvider", "ecs:UpdateCapacityProvider",
                 "scheduler:CreateSchedule", "scheduler:UpdateSchedule" -> byHandOfBody(action, jsonBody(ctx), lookups);
            case "events:PutTargets" -> fromJson(ctx, EVENTS, "Targets", "[]", "RoleArn");
            case "pipes:CreatePipe", "pipes:UpdatePipe" -> fromJson(ctx, PIPES, "RoleArn");
            case "eks:CreatePodIdentityAssociation", "eks:UpdatePodIdentityAssociation" ->
                    fromJson(ctx, EKS_PODS, "roleArn");
            case "eks:CreateAccessEntry" -> eksNodeAccessEntry(jsonBody(ctx));
            case "cloudformation:CreateStack", "cloudformation:UpdateStack", "cloudformation:DeleteStack",
                 "cloudformation:CreateChangeSet", "cloudformation:ContinueUpdateRollback" ->
                    fromForm(ctx, CLOUDFORMATION, "RoleARN");
            case "cloudformation:CreateStackSet", "cloudformation:UpdateStackSet" -> {
                Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
                yield stackSetAdministrationRole(form.get("AdministrationRoleARN"), form.get("PermissionModel"),
                        form.get("StackSetName"), lookups, "cloudformation:UpdateStackSet".equals(action));
            }
            case "autoscaling:CreateLaunchConfiguration" -> launchConfiguration(ctx, lookups);
            case "autoscaling:CreateAutoScalingGroup", "autoscaling:UpdateAutoScalingGroup" ->
                    autoScalingGroup(ctx, lookups);
            case "autoscaling:StartInstanceRefresh" -> instanceRefresh(ctx, lookups);
            case "redshift:CreateCluster", "redshift:RestoreFromClusterSnapshot" -> redshiftRoles(ctx, "IamRoles");
            case "redshift:ModifyClusterIamRoles" -> redshiftRoles(ctx, "AddIamRoles");
            case "redshift-serverless:CreateNamespace", "redshift-serverless:UpdateNamespace" -> namespaceRoles(ctx);
            case "redshift-serverless:CreateScheduledAction", "redshift-serverless:UpdateScheduledAction" ->
                    fromJson(ctx, REDSHIFT_SERVERLESS, "roleArn");
            case "rds:AddRoleToDBCluster", "rds:AddRoleToDBInstance", "rds:RemoveRoleFromDBCluster",
                 "rds:RemoveRoleFromDBInstance", "rds:CreateDBProxy", "rds:ModifyDBProxy" ->
                    fromForm(ctx, RDS, "RoleArn");
            case "rds:StartExportTask" -> fromForm(ctx, RDS, "IamRoleArn");
            case "rds:CreateDBInstance", "rds:CreateDBInstanceReadReplica", "rds:ModifyDBInstance",
                 "rds:RestoreDBInstanceFromDBSnapshot", "rds:RestoreDBInstanceToPointInTime", "rds:CreateDBCluster",
                 "rds:ModifyDBCluster", "rds:RestoreDBClusterFromSnapshot", "rds:RestoreDBClusterToPointInTime" ->
                    rdsDatabaseRoles(action, ctx, lookups);
            case "rds:ModifyOptionGroup" -> optionGroupRoles(ctx);
            case "dms:CreateEndpoint", "dms:ModifyEndpoint" -> dmsEndpointRoles(jsonBody(ctx));
            case "dms:CreateReplicationInstance", "dms:ModifyReplicationInstance" ->
                    fromJson(ctx, DMS, "KerberosAuthenticationSettings", "KeyCacheSecretIamArn");
            case "sns:CreateTopic" -> snsAttributeRoles(ctx, "Attributes", SNS_TOPIC_ROLES);
            case "sns:SetTopicAttributes" -> snsAttributeRole(ctx, SNS_TOPIC_ROLES);
            case "sns:Subscribe" -> snsAttributeRoles(ctx, "Attributes", SNS_SUBSCRIPTION_ROLES);
            case "sns:SetSubscriptionAttributes" -> snsAttributeRole(ctx, SNS_SUBSCRIPTION_ROLES);
            case "sns:CreatePlatformApplication", "sns:SetPlatformApplicationAttributes" ->
                    snsAttributeRoles(ctx, "Attributes", SNS_PLATFORM_ROLES);
            case "sns:SetSMSAttributes" -> snsAttributeRoles(ctx, "attributes", SNS_SMS_ROLES);
            case "logs:PutAccountPolicy" -> subscriptionFilterPolicyRole(jsonBody(ctx));
            case "servicecatalog:CreateConstraint" -> launchConstraintRoles(jsonBody(ctx), lookups, false);
            case "servicecatalog:UpdateConstraint" -> launchConstraintRoles(jsonBody(ctx), lookups, true);
            case "swf:RespondDecisionTaskCompleted" -> swfDecisionRoles(jsonBody(ctx));
            default -> null;
        };
    }

    /**
     * The roles a JSON request for an operation read here passes, for one that is not an HTTP request of its own (a
     * state machine's task to its integrated service), read from the members a direct request's are read from: the
     * same body for an ECS or a Scheduler request, and for a CloudFormation request the members its form parameters
     * carry. Null for any other operation.
     */
    private static List<PassedRole> byHandOfBody(String operation, JsonNode body, Lookups lookups) {
        return switch (operation) {
            case "ecs:RegisterTaskDefinition" -> ecsTaskDefinition(body, lookups);
            case "ecs:RunTask", "ecs:StartTask" -> ecsTask(body, lookups);
            case "ecs:CreateService", "ecs:UpdateService" -> ecsService(body, lookups);
            case "ecs:CreateTaskSet" -> ecsTaskDefinitionRoles(body, lookups);
            case "ecs:CreateCapacityProvider", "ecs:UpdateCapacityProvider" ->
                    ecsRoles(values(body, "managedInstancesProvider", "infrastructureRoleArn"), ECS, lookups);
            case "scheduler:CreateSchedule", "scheduler:UpdateSchedule" ->
                    passed(values(body, "Target", "RoleArn"), SCHEDULER);
            case "cloudformation:CreateStack", "cloudformation:UpdateStack", "cloudformation:DeleteStack",
                 "cloudformation:CreateChangeSet", "cloudformation:ContinueUpdateRollback" ->
                    passed(values(body, "RoleARN"), CLOUDFORMATION);
            case "cloudformation:CreateStackSet", "cloudformation:UpdateStackSet" ->
                    stackSetAdministrationRole(text(body, "AdministrationRoleARN"), text(body, "PermissionModel"),
                            text(body, "StackSetName"), lookups, "cloudformation:UpdateStackSet".equals(operation));
            default -> null;
        };
    }

    /**
     * The roles a request names in the members the table gives for its operation: from its form parameters
     * when it comes in the Query protocol, from its JSON or CBOR body, and from its XML body when it comes in the
     * REST-XML protocol (S3's {@code PutBucketReplication}, its {@code ReplicationConfiguration}'s {@code Role}).
     */
    private static List<PassedRole> fromTable(String operation, List<PassedRoleMembers.Member> members,
                                              ContainerRequestContext ctx, Lookups lookups) {
        if (members == null) {
            return List.of();
        }
        UnaryOperator<String> named = name -> lookups.heldRoleArn(name).orElseGet(() -> lookups.roleArn(name));
        Function<String, List<String>> profiles = profile -> instanceProfileRoles(lookups, profile);
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        JsonNode body = form.isEmpty() ? jsonBody(ctx) : null;
        // An OpenAPI definition is read from the body's text, JSON or YAML, as the service importing it takes it.
        String raw = form.isEmpty() && members.stream().anyMatch(member -> member.openApi() != null)
                ? IamConditionContextResolver.bodyText(ctx) : null;
        if (form.isEmpty() && body == null && raw == null) {
            return fromXml(members, IamConditionContextResolver.bodyText(ctx), named, profiles);
        }
        return fromTable(members, form, body, raw, raw == null ? List.of() : lookups.openApiDefinitions(operation, raw),
                named, profiles);
    }

    /**
     * The roles an XML body names in the members the table gives, read as a REST-XML request's condition keys are
     * ({@link XmlParser#valuesAt}): each member at the elements its path names below the document element, by the
     * names they are serialized under, a list's elements under the name its shape gives them or as {@code member}.
     * An element's text is read without the whitespace around it, which S3 keeps in a {@code Role} it accepts. None
     * when the body does not parse, which its operation refuses.
     */
    private static List<PassedRole> fromXml(List<PassedRoleMembers.Member> members, String xml,
                                            UnaryOperator<String> named, Function<String, List<String>> profiles) {
        Map<PassedRoleMembers.Member, String> paths = new LinkedHashMap<>();
        for (PassedRoleMembers.Member member : members) {
            // A pipeline configuration comes in a JSON body, never an XML one.
            if (member.pipeline() == null) {
                xmlPath(member.steps()).ifPresent(path -> paths.put(member, path));
            }
        }
        Map<String, List<String>> read = paths.isEmpty() ? null : XmlParser.valuesAt(xml, paths.values());
        if (read == null) {
            return List.of();
        }
        List<PassedRole> passed = new ArrayList<>();
        paths.forEach((member, path) -> {
            List<String> values = read.getOrDefault(path, List.of()).stream().map(String::strip).toList();
            passed.addAll(memberRoles(member, values, named, profiles));
        });
        return passed;
    }

    /**
     * The elements a member path names in an XML body, joined by dots; empty for one stepping into a map, or into the
     * elements of a list's elements, which {@code regen_iam_passed_roles.py} gives no REST-XML operation, as it gives
     * none a flattened list.
     */
    private static Optional<String> xmlPath(List<PassedRoleMembers.Step> steps) {
        List<String> elements = new ArrayList<>();
        for (PassedRoleMembers.Step step : steps) {
            if (step.name() == null || step.into() == PassedRoleMembers.Into.MAP
                    || step.into() == PassedRoleMembers.Into.KEY || step.into() == PassedRoleMembers.Into.MATCH) {
                return Optional.empty();
            }
            elements.add(step.name());
            if (step.into() == PassedRoleMembers.Into.LIST) {
                elements.add(step.key().isEmpty() ? "member" : step.key());
            }
        }
        return Optional.of(String.join(".", elements));
    }

    /**
     * The roles a JSON request for {@code operation} passes, for a call that is not an HTTP request of its own (a
     * state machine's task to its integrated service), read as a direct request's are: by hand for the operations
     * {@link #byHandOfBody} reads, and otherwise from the members the table gives the operation, a role given by name
     * being the one IAM holds under it, or else the one the name gives in the account, and an instance profile
     * passing the roles it holds. Any other operation whose roles are read by hand here, from a request of its own,
     * is not read so, and fails.
     */
    static List<PassedRole> ofBody(String operation, JsonNode body, Lookups lookups) {
        List<PassedRole> byHand = byHandOfBody(operation, body, lookups);
        if (byHand != null) {
            return byHand;
        }
        if (PassedRoleMembers.table().byHand().contains(operation)) {
            throw new IllegalArgumentException(operation + " passes roles read by hand, from a request of its own");
        }
        List<PassedRoleMembers.Member> members = PassedRoleMembers.of(operation);
        String raw = body == null ? null : body.toString();
        return members == null ? List.of() : fromTable(members, Map.of(), body, raw,
                raw == null ? List.of() : lookups.openApiDefinitions(operation, raw),
                name -> lookups.heldRoleArn(name).orElseGet(() -> lookups.roleArn(name)),
                profile -> instanceProfileRoles(lookups, profile));
    }

    /**
     * The roles the members the table gives name in a form, a JSON body or, for a member holding an OpenAPI
     * definition, each definition its service says the request's body carries ({@code served}), read once for all
     * such members, or else the definition the member holds, the whole body ({@code raw}) where it is the payload.
     */
    private static List<PassedRole> fromTable(List<PassedRoleMembers.Member> members, Map<String, String> form,
                                              JsonNode body, String raw, List<String> served,
                                              UnaryOperator<String> named, Function<String, List<String>> profiles) {
        List<PassedRole> passed = new ArrayList<>();
        boolean servedRead = false;
        for (PassedRoleMembers.Member member : members) {
            if (member.pipeline() != null) {
                List<String> texts = new ArrayList<>();
                collect(form.isEmpty() ? body : null, member.steps(), 0, texts);
                passed.addAll(pipelineRoles(member.pipeline(), texts));
                continue;
            }
            if (member.openApi() != null) {
                List<String> texts = new ArrayList<>();
                if (!served.isEmpty()) {
                    if (servedRead) {
                        continue;
                    }
                    servedRead = true;
                    texts.addAll(served);
                } else if (member.payload()) {
                    texts.add(raw);
                } else {
                    collect(form.isEmpty() ? body : null, member.steps(), 0, texts);
                }
                passed.addAll(openApiRoles(member, texts.stream()
                        .map(text -> document(text, "OpenAPI definition")).toList()));
                continue;
            }
            List<String> roles = new ArrayList<>();
            if (!form.isEmpty()) {
                if (member.queryKeys() != null) {
                    form.forEach((key, value) -> {
                        if (member.queryKeys().matcher(key).matches()) {
                            roles.add(value);
                        }
                    });
                }
            } else {
                collect(body, member.steps(), 0, roles);
            }
            passed.addAll(memberRoles(member, roles, named, profiles));
        }
        return passed;
    }

    /**
     * The roles a member's values pass, to the service the table gives it: a member naming an instance profile passes
     * the roles of the profile each value names, by its name or its ARN, as {@code profiles} finds them; one taking a
     * role by name the role {@code named} gives for a name; any other the role ARNs it holds.
     */
    private static List<PassedRole> memberRoles(PassedRoleMembers.Member member, List<String> values,
                                                UnaryOperator<String> named, Function<String, List<String>> profiles) {
        List<String> roles;
        if (member.instanceProfile()) {
            roles = new ArrayList<>();
            for (String profile : values) {
                roles.addAll(profiles.apply(profile));
            }
        } else {
            roles = member.byName() ? heldOrNamedRoles(values, named) : values;
        }
        return passed(roles, member.passedTo() == null ? null : ServicePrincipals.of(member.passedTo()));
    }

    static void collect(JsonNode node, List<PassedRoleMembers.Step> steps, int index, List<String> found) {
        if (node == null) {
            return;
        }
        if (index == steps.size()) {
            addScalar(node, found);
            return;
        }
        PassedRoleMembers.Step step = steps.get(index);
        JsonNode value = step.name() == null ? node : node.get(step.name());
        switch (step.into()) {
            case NONE -> collect(value, steps, index + 1, found);
            case KEY -> collect(value == null ? null : value.get(step.key()), steps, index + 1, found);
            case MATCH -> {
                if (value != null && value.isArray()) {
                    int equals = step.key().indexOf('=');
                    String field = step.key().substring(0, equals);
                    String held = step.key().substring(equals + 1);
                    for (JsonNode element : value) {
                        if (held.equals(JsonNodes.asText(element.path(field), null))) {
                            collect(element, steps, index + 1, found);
                        }
                    }
                }
            }
            case LIST, MAP -> {
                if (value != null && (step.into() == PassedRoleMembers.Into.LIST ? value.isArray() : value.isObject())) {
                    for (JsonNode element : value) {
                        collect(element, steps, index + 1, found);
                    }
                }
            }
        }
    }

    /**
     * A document a request carries as text, JSON or YAML: an OpenAPI definition, as API Gateway takes one ("Currently,
     * only OpenAPI definition JSON/YAML files are supported"), or a pipeline configuration; null for one that does not
     * parse, which its operation refuses.
     */
    private static JsonNode document(String text, String what) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(text);
        } catch (JacksonException expected) {
            // Not JSON, which YAML would also take but for JSON indented with tabs: read as YAML.
            try {
                return YamlHolder.MAPPER.readTree(text);
            } catch (JacksonException e) {
                LOG.debugv(e, "{0} does not parse, so it passes no role", what);
                return null;
            }
        }
    }

    /** The YAML reader, made when a definition first needs it rather than when the class is. */
    private static final class YamlHolder {
        static final ObjectMapper MAPPER = JacksonConfig.yamlMapper();
    }

    /**
     * The roles the API Gateway extensions of each OpenAPI definition name, where API Gateway reads them: an
     * extension of each Operation object, a Path Item's operations and the ANY method's, and an extension of each
     * security scheme, OpenAPI 2's security definitions and OpenAPI 3's {@code components.securitySchemes}.
     */
    private static List<PassedRole> openApiRoles(PassedRoleMembers.Member member, List<JsonNode> documents) {
        PassedRoleMembers.OpenApi openApi = member.openApi();
        List<String> roles = new ArrayList<>();
        for (JsonNode document : documents) {
            if (document == null || !document.isObject()) {
                continue;
            }
            for (JsonNode pathItem : document.path("paths")) {
                pathItem.properties().forEach(operation -> {
                    if (OPENAPI_OPERATIONS.contains(operation.getKey())
                            || operation.getKey().equals(openApi.anyMethod())) {
                        openApi.operation().forEach((extension, property) ->
                                addScalar(operation.getValue().path(extension).path(property), roles));
                    }
                });
            }
            for (JsonNode schemes : List.of(document.path("securityDefinitions"),
                    document.path("components").path("securitySchemes"))) {
                for (JsonNode scheme : schemes) {
                    openApi.securityScheme().forEach((extension, property) ->
                            addScalar(scheme.path(extension).path(property), roles));
                }
            }
        }
        return passed(roles, member.passedTo() == null ? null : ServicePrincipals.of(member.passedTo()));
    }

    /**
     * The roles each pipeline configuration names, read as CloudWatch pipelines lay one out: its {@code pipeline}
     * holds its {@code source}, keyed by the source's type ("Each pipeline must have exactly one source"), its
     * {@code processor} and its {@code sink}, each a list of entries keyed by their type, and its {@code extension}
     * sits beside it. The roles of a source's parameters and of the extension's go to the service the table gives the
     * source's type, and also to its {@code alsoPassedTo} when a processor is its {@code alsoProcessor} or a sink sets
     * its {@code alsoRouteKey}; a source type with no source role passes none. A configuration that does not parse
     * passes none, as the operation refuses it.
     */
    private static List<PassedRole> pipelineRoles(PassedRoleMembers.Pipeline pipeline, List<String> texts) {
        List<PassedRole> passed = new ArrayList<>();
        for (String text : texts) {
            JsonNode configuration = document(text, "Pipeline configuration");
            if (configuration == null || !configuration.isObject()) {
                continue;
            }
            JsonNode definition = configuration.path("pipeline");
            List<String> extensionRoles = new ArrayList<>();
            for (List<PassedRoleMembers.Step> steps : pipeline.extensionRoles()) {
                collect(configuration.path("extension"), steps, 0, extensionRoles);
            }
            boolean also = pipeline.alsoPassedTo() != null && (entries(definition.path("processor")).stream()
                    .anyMatch(processor -> processor.has(pipeline.alsoProcessor()))
                    || entries(definition.path("sink")).stream().anyMatch(sink -> sink.valueStream()
                            .anyMatch(settings -> settings.has(pipeline.alsoRouteKey()))));
            definition.path("source").properties().forEach(source -> {
                String service = pipeline.sources().get(source.getKey());
                if (service == null && !pipeline.withoutRole().contains(source.getKey())) {
                    service = pipeline.otherSources();
                }
                if (service == null) {
                    return;
                }
                List<String> roles = new ArrayList<>(extensionRoles);
                for (List<PassedRoleMembers.Step> steps : pipeline.sourceRoles()) {
                    collect(source.getValue(), steps, 0, roles);
                }
                passed.addAll(passed(roles, ServicePrincipals.of(service)));
                if (also && !pipeline.alsoPassedTo().equals(service)) {
                    passed.addAll(passed(roles, ServicePrincipals.of(pipeline.alsoPassedTo())));
                }
            });
        }
        return passed;
    }

    /** The entries of a list of a pipeline configuration, or the one entry a section gives as an object. */
    private static List<JsonNode> entries(JsonNode section) {
        List<JsonNode> entries = new ArrayList<>();
        if (section.isArray()) {
            section.forEach(entries::add);
        } else if (section.isObject()) {
            entries.add(section);
        }
        return entries;
    }

    /** Roles given by ARN or by name, a name being the role {@code named} gives for it. */
    private static List<String> heldOrNamedRoles(List<String> roles, UnaryOperator<String> named) {
        List<String> arns = new ArrayList<>();
        for (String role : roles) {
            if (!role.isBlank()) {
                arns.add(AwsArnUtils.looksLikeArn(role) ? role : named.apply(role));
            }
        }
        return arns;
    }

    /**
     * The roles among an SNS request's attributes {@code map}, read as the SNS handlers read the map: from a
     * form, each {@code map.entry.N} from 1 up to the first with no key, the last value of a key named twice;
     * from a JSON body, the {@code map} object.
     */
    private static List<PassedRole> snsAttributeRoles(ContainerRequestContext ctx, String map, Set<String> roleAttributes) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        Map<String, String> attributes = new LinkedHashMap<>();
        if (!form.isEmpty()) {
            for (int i = 1; form.get(map + ".entry." + i + ".key") != null; i++) {
                attributes.put(form.get(map + ".entry." + i + ".key"), form.get(map + ".entry." + i + ".value"));
            }
        } else {
            JsonNode body = jsonBody(ctx);
            JsonNode values = body == null ? null : body.get(map);
            if (values != null && values.isObject()) {
                values.properties().forEach(entry -> attributes.put(entry.getKey(), JsonNodes.asText(entry.getValue(), null)));
            }
        }
        List<String> roles = new ArrayList<>();
        attributes.forEach((name, value) -> {
            if (roleAttributes.contains(name)) {
                roles.add(value);
            }
        });
        return passed(roles, SNS);
    }

    /**
     * The role an SNS {@code AttributeValue} names, when its {@code AttributeName} is one that names a role; a
     * request with no value names none, and is left to SNS to answer.
     */
    private static List<PassedRole> snsAttributeRole(ContainerRequestContext ctx, Set<String> roleAttributes) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        String name;
        String value;
        if (!form.isEmpty()) {
            name = form.get("AttributeName");
            value = form.get("AttributeValue");
        } else {
            JsonNode body = jsonBody(ctx);
            name = body == null ? null : JsonNodes.asText(body.path("AttributeName"), null);
            value = body == null ? null : JsonNodes.asText(body.path("AttributeValue"), null);
        }
        if (name == null || value == null || !roleAttributes.contains(name)) {
            return List.of();
        }
        return passed(List.of(value), SNS);
    }

    /** The role a CloudWatch Logs subscription filter policy's document names; another policy names none. */
    private static List<PassedRole> subscriptionFilterPolicyRole(JsonNode body) {
        if (body == null || !SUBSCRIPTION_FILTER_POLICY.equals(JsonNodes.asText(body.path("policyType"), null))) {
            return List.of();
        }
        return passed(values(embeddedJson(body.get("policyDocument")), "RoleArn"), LOGS);
    }

    /**
     * The launch role a Service Catalog launch constraint names in its {@code Parameters}, a JSON document,
     * by {@code RoleArn} or by {@code LocalRoleName}, which names the role of that name in the caller's
     * account without its path. A constraint of another type names no launch role. An update is read by
     * the type Floci keeps for the constraint, since its request names none. The type is matched in any
     * case, since Floci keeps it as given.
     */
    private static List<PassedRole> launchConstraintRoles(JsonNode body, Lookups lookups, boolean update) {
        JsonNode parameters = body == null ? null : embeddedJson(body.get("Parameters"));
        if (parameters == null) {
            return List.of();
        }
        String type;
        if (update) {
            String id = blankToNull(JsonNodes.asText(body.path("Id"), null));
            type = id == null ? null : lookups.serviceCatalogConstraintType(id).orElse(null);
        } else {
            type = JsonNodes.asText(body.path("Type"), null);
        }
        if (!LAUNCH_CONSTRAINT.equalsIgnoreCase(type)) {
            return List.of();
        }
        List<String> roles = new ArrayList<>(values(parameters, "RoleArn"));
        for (String name : values(parameters, "LocalRoleName")) {
            if (!name.isBlank()) {
                roles.add(lookups.heldRoleArn(name).orElseGet(() -> lookups.roleArn(name)));
            }
        }
        return passed(roles, SERVICE_CATALOG);
    }

    /**
     * The roles of the decisions that start a workflow execution, each read from the attributes its
     * {@code decisionType} names, as the SWF handler reads a decision.
     */
    private static List<PassedRole> swfDecisionRoles(JsonNode body) {
        JsonNode decisions = body == null ? null : body.get("decisions");
        if (decisions == null || !decisions.isArray()) {
            return List.of();
        }
        List<String> roles = new ArrayList<>();
        for (JsonNode decision : decisions) {
            String attributes = SWF_EXECUTION_DECISIONS.get(JsonNodes.asText(decision.path("decisionType"), ""));
            if (attributes != null) {
                roles.addAll(values(decision, attributes, "lambdaRole"));
            }
        }
        return passed(roles, SWF);
    }

    /** The JSON document a string member holds; null when the member holds no JSON. */
    private static JsonNode embeddedJson(JsonNode member) {
        if (member == null || !member.isString()) {
            return null;
        }
        try {
            return MAPPER.readTree(JsonNodes.asText(member));
        } catch (JacksonException e) {
            // A document that is not JSON has no member to name a role in.
            LOG.debugv(e, "Embedded document is not JSON, so it passes no role");
            return null;
        }
    }

    /**
     * The role AddRoleToInstanceProfile adds, which {@code RoleName} names without its path: the ARN IAM
     * holds it under, or else the one the name gives, so a role IAM does not hold is checked as named.
     */
    private static List<PassedRole> instanceProfileRole(ContainerRequestContext ctx, Lookups lookups) {
        String name = blankToNull(IamConditionContextResolver.formParameters(ctx).get("RoleName"));
        return name == null
                ? List.of() : passed(List.of(lookups.heldRoleArn(name).orElseGet(() -> lookups.roleArn(name))), EC2);
    }

    private static List<PassedRole> ecsTaskDefinition(JsonNode body, Lookups lookups) {
        List<String> roles = new ArrayList<>(values(body, "taskRoleArn"));
        roles.addAll(values(body, "executionRoleArn"));
        return ecsRoles(roles, ECS_TASKS, lookups);
    }

    /** RunTask and StartTask: the task definition's roles and its overrides to the task, and the volumes' infrastructure role. */
    private static List<PassedRole> ecsTask(JsonNode body, Lookups lookups) {
        List<String> taskRoles = new ArrayList<>(taskDefinitionRoles(body, lookups));
        taskRoles.addAll(values(body, "overrides", "taskRoleArn"));
        taskRoles.addAll(values(body, "overrides", "executionRoleArn"));
        List<PassedRole> passed = new ArrayList<>(ecsRoles(taskRoles, ECS_TASKS, lookups));
        passed.addAll(ecsRoles(values(body, "volumeConfigurations", "[]", "managedEBSVolume", "roleArn"), ECS, lookups));
        return passed;
    }

    /** CreateService and UpdateService: the task definition's roles, and the infrastructure roles the service uses. */
    private static List<PassedRole> ecsService(JsonNode body, Lookups lookups) {
        List<String> infrastructure = new ArrayList<>(values(body, "role"));
        infrastructure.addAll(values(body, "loadBalancers", "[]", "advancedConfiguration", "roleArn"));
        infrastructure.addAll(values(body, "deploymentConfiguration", "lifecycleHooks", "[]", "roleArn"));
        infrastructure.addAll(values(body, "serviceConnectConfiguration", "services", "[]", "tls", "roleArn"));
        infrastructure.addAll(values(body, "volumeConfigurations", "[]", "managedEBSVolume", "roleArn"));
        infrastructure.addAll(values(body, "vpcLatticeConfigurations", "[]", "roleArn"));
        List<PassedRole> passed = new ArrayList<>(ecsTaskDefinitionRoles(body, lookups));
        passed.addAll(ecsRoles(infrastructure, ECS, lookups));
        return passed;
    }

    private static List<PassedRole> ecsTaskDefinitionRoles(JsonNode body, Lookups lookups) {
        return ecsRoles(taskDefinitionRoles(body, lookups), ECS_TASKS, lookups);
    }

    /** The roles of the task definition the request names; none when it names none. */
    private static List<String> taskDefinitionRoles(JsonNode body, Lookups lookups) {
        List<String> reference = values(body, "taskDefinition");
        return reference.isEmpty() || reference.get(0).isBlank()
                ? List.of() : lookups.taskDefinitionRoles(reference.get(0));
    }

    /**
     * ECS takes a role by its name as well as by its ARN ({@code taskRoleArn} is "The short name or
     * full Amazon Resource Name (ARN) of the IAM role"), and a name is the role in the request's account.
     */
    private static List<PassedRole> ecsRoles(List<String> roles, String service, Lookups lookups) {
        List<String> arns = new ArrayList<>();
        for (String role : roles) {
            if (!role.isBlank()) {
                arns.add(AwsArnUtils.looksLikeArn(role) ? role : lookups.roleArn(role));
            }
        }
        return passed(arns, service);
    }

    /** An EKS access entry's principal, when its type is one whose nodes run as that role. */
    private static List<PassedRole> eksNodeAccessEntry(JsonNode body) {
        List<String> type = values(body, "type");
        return type.contains("EC2_LINUX") || type.contains("EC2_WINDOWS")
                ? passed(values(body, "principalArn"), EC2) : List.of();
    }

    /**
     * The administration role a StackSet operation passes: the one it names, or else, unless the
     * StackSet uses service-managed permissions, the default one. An update goes by the StackSet's
     * own permission model, which Floci keeps whatever the request names, and one of a StackSet that
     * does not exist passes nothing.
     */
    private static List<PassedRole> stackSetAdministrationRole(String administrationRole, String permissionModel,
                                                               String stackSetName, Lookups lookups, boolean update) {
        String named = blankToNull(administrationRole);
        if (named != null) {
            return passed(List.of(named), CLOUDFORMATION);
        }
        String model = blankToNull(permissionModel);
        if (update) {
            String name = blankToNull(stackSetName);
            Optional<String> stored = name == null ? Optional.empty() : lookups.stackSetPermissionModel(name);
            if (stored.isEmpty()) {
                return List.of();
            }
            model = stored.get();
        }
        return SERVICE_MANAGED.equals(model)
                ? List.of() : passed(List.of(lookups.roleArn(STACK_SET_ADMINISTRATION_ROLE)), CLOUDFORMATION);
    }

    /** The roles of the profile a launch configuration names, or else takes from the instance it is made from. */
    private static List<PassedRole> launchConfiguration(ContainerRequestContext ctx, Lookups lookups) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        String profile = blankToNull(form.get("IamInstanceProfile"));
        String instanceId = blankToNull(form.get("InstanceId"));
        if (profile == null && instanceId != null) {
            profile = lookups.launchConfigurationInstanceProfile(instanceId).orElse(null);
        }
        return fromInstanceProfile(lookups, profile);
    }

    /**
     * StartInstanceRefresh: the roles of the launch template the group launches from once the desired
     * configuration is applied to it, which may name only a version of the group's template or keep the
     * group's version for a template it names, and those of its mixed instances policy's templates.
     */
    private static List<PassedRole> instanceRefresh(ContainerRequestContext ctx, Lookups lookups) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        String desired = "DesiredConfiguration.LaunchTemplate.";
        List<PassedRole> passed = new ArrayList<>();
        String group = blankToNull(form.get("AutoScalingGroupName"));
        if (group != null) {
            lookups.instanceRefreshInstanceProfile(group, form.get(desired + "LaunchTemplateId"),
                            form.get(desired + "LaunchTemplateName"), form.get(desired + "Version"))
                    .ifPresent(profile -> passed.addAll(fromInstanceProfile(lookups, profile)));
        }
        passed.addAll(mixedInstancesPolicyRoles(form, "DesiredConfiguration.", lookups));
        return passed;
    }

    /**
     * CreateAutoScalingGroup and UpdateAutoScalingGroup: the roles of the launch templates' instance
     * profiles, and a service-linked role and the lifecycle hooks' roles.
     */
    private static List<PassedRole> autoScalingGroup(ContainerRequestContext ctx, Lookups lookups) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        List<String> roles = new ArrayList<>();
        String serviceLinkedRole = blankToNull(form.get("ServiceLinkedRoleARN"));
        if (serviceLinkedRole != null && !serviceLinkedRole.endsWith(DEFAULT_AUTOSCALING_ROLE)) {
            roles.add(serviceLinkedRole);
        }
        for (String hook : members(form, "LifecycleHookSpecificationList")) {
            roles.add(form.get(hook + "RoleARN"));
        }
        List<PassedRole> passed = new ArrayList<>(launchTemplateRoles(form, "LaunchTemplate.", lookups));
        passed.addAll(mixedInstancesPolicyRoles(form, "", lookups));
        passed.addAll(passed(roles, AUTOSCALING));
        return passed;
    }

    /** The roles of the mixed instances policy's launch template under {@code prefix}, and of each override's. */
    private static List<PassedRole> mixedInstancesPolicyRoles(Map<String, String> form, String prefix,
                                                              Lookups lookups) {
        String mixed = prefix + "MixedInstancesPolicy.LaunchTemplate.";
        List<PassedRole> passed = new ArrayList<>(launchTemplateRoles(form, mixed + "LaunchTemplateSpecification.",
                lookups));
        for (String override : members(form, mixed + "Overrides")) {
            passed.addAll(launchTemplateRoles(form, override + "LaunchTemplateSpecification.", lookups));
        }
        return passed;
    }

    /** The roles of the instance profile in the launch template a request names under {@code template}. */
    private static List<PassedRole> launchTemplateRoles(Map<String, String> form, String template, Lookups lookups) {
        String id = blankToNull(form.get(template + "LaunchTemplateId"));
        String name = blankToNull(form.get(template + "LaunchTemplateName"));
        if (id == null && name == null) {
            return List.of();
        }
        return lookups.launchTemplateInstanceProfile(id, name, blankToNull(form.get(template + "Version")))
                .map(profile -> fromInstanceProfile(lookups, profile))
                .orElse(List.of());
    }

    /**
     * The prefix of each {@code list}.member.N, from 1 up to the first N the form holds nothing under,
     * as the handlers read numbered members.
     */
    private static List<String> members(Map<String, String> form, String list) {
        List<String> members = new ArrayList<>();
        for (int i = 1; ; i++) {
            String member = list + ".member." + i + ".";
            if (form.keySet().stream().noneMatch(key -> key.startsWith(member))) {
                return members;
            }
            members.add(member);
        }
    }

    /**
     * The roles a Redshift request lists under {@code list}, every member the Redshift handler reads: the
     * list's shape names them {@code IamRoleArn}.
     */
    private static List<PassedRole> redshiftRoles(ContainerRequestContext ctx, String list) {
        Pattern member = AwsQueryLists.memberKeys(list, "IamRoleArn");
        List<String> roles = new ArrayList<>();
        IamConditionContextResolver.formParameters(ctx).forEach((key, value) -> {
            if (member.matcher(key).matches()) {
                roles.add(value);
            }
        });
        return passed(roles, REDSHIFT);
    }

    /** A Redshift Serverless namespace's roles, and its default when they do not hold it. */
    private static List<PassedRole> namespaceRoles(ContainerRequestContext ctx) {
        JsonNode body = jsonBody(ctx);
        List<String> roles = new ArrayList<>(values(body, "iamRoles", "[]"));
        for (String defaultRole : values(body, "defaultIamRoleArn")) {
            if (!roles.contains(defaultRole)) {
                roles.add(defaultRole);
            }
        }
        return passed(roles, REDSHIFT_SERVERLESS);
    }

    /**
     * The roles an RDS instance or cluster request names: the directory role {@code DomainIAMRoleName}
     * names without its path, which is checked on the ARN IAM holds it under as
     * {@link #instanceProfileRole} checks a role name; and the {@code MonitoringRoleArn} and the
     * {@code AssociatedRoles} where the operation takes them, every associated role at any index, as the RDS
     * handler reads them.
     */
    private static List<PassedRole> rdsDatabaseRoles(String action, ContainerRequestContext ctx, Lookups lookups) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        List<String> roles = new ArrayList<>();
        String directoryRole = blankToNull(form.get("DomainIAMRoleName"));
        if (directoryRole != null) {
            roles.add(lookups.heldRoleArn(directoryRole).orElseGet(() -> lookups.roleArn(directoryRole)));
        }
        if (RDS_MONITORING_ROLE.contains(action)) {
            roles.add(form.get("MonitoringRoleArn"));
        }
        if (RDS_ASSOCIATED_ROLES.contains(action)) {
            form.forEach((key, value) -> {
                if (ASSOCIATED_ROLE.matcher(key).matches()) {
                    roles.add(value);
                }
            });
        }
        return passed(roles, RDS);
    }

    /**
     * The role each option of a ModifyOptionGroup request takes in its {@code IAM_ROLE_ARN} setting, read
     * as the RDS handler reads {@code OptionsToInclude}: in either list form, each option from 1 up to the
     * first with no {@code OptionName}, each setting up to the first with no {@code Name}, and of an option
     * naming the setting twice the last.
     */
    private static List<PassedRole> optionGroupRoles(ContainerRequestContext ctx) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        List<String> roles = new ArrayList<>();
        for (String options : List.of("OptionsToInclude.OptionConfiguration.", "OptionsToInclude.member.")) {
            for (int option = 1; form.get(options + option + ".OptionName") != null; option++) {
                String role = null;
                for (String settings : List.of(".OptionSettings.OptionSetting.", ".OptionSettings.member.")) {
                    String setting = options + option + settings;
                    for (int index = 1; form.get(setting + index + ".Name") != null; index++) {
                        if (OPTION_ROLE_SETTING.equals(form.get(setting + index + ".Name"))) {
                            role = form.get(setting + index + ".Value");
                        }
                    }
                }
                roles.add(role);
            }
        }
        return passed(roles, RDS);
    }

    /** A DMS endpoint's service access role, and the role members of each engine's settings structure it sets. */
    private static List<PassedRole> dmsEndpointRoles(JsonNode body) {
        List<String> roles = new ArrayList<>(values(body, DMS_SERVICE_ACCESS_ROLE));
        if (body != null) {
            for (Map.Entry<String, JsonNode> member : body.properties()) {
                for (String role : DMS_SETTINGS_ROLES.getOrDefault(member.getKey(), List.of())) {
                    roles.addAll(values(member.getValue(), role));
                }
            }
        }
        return passed(roles, DMS);
    }

    private static List<PassedRole> fromJson(ContainerRequestContext ctx, String service, String... path) {
        return passed(values(jsonBody(ctx), path), service);
    }

    /** The strings at {@code path} in {@code node}, where a {@code []} step takes each element of an array. */
    /**
     * A member's value as the text a handler's {@code asText()} reads it as, a number or a Boolean included, as the
     * request resources and condition keys read a body's values: a handler that takes {@code 123456} as the name
     * {@code "123456"} acts on that name. A null or a structure names nothing.
     */
    private static void addScalar(JsonNode node, List<String> found) {
        if (node.isValueNode() && !node.isNull()) {
            found.add(JsonNodes.asText(node));
        }
    }

    static List<String> values(JsonNode node, String... path) {
        List<String> found = new ArrayList<>();
        collect(node, path, 0, found);
        return found;
    }

    private static void collect(JsonNode node, String[] path, int step, List<String> found) {
        if (node == null) {
            return;
        }
        if (step == path.length) {
            addScalar(node, found);
            return;
        }
        if ("[]".equals(path[step])) {
            if (node.isArray()) {
                for (JsonNode element : node) {
                    collect(element, path, step + 1, found);
                }
            }
            return;
        }
        collect(node.get(path[step]), path, step + 1, found);
    }

    private static List<PassedRole> fromForm(ContainerRequestContext ctx, String service, String parameter) {
        String roleArn = IamConditionContextResolver.formParameters(ctx).get(parameter);
        return roleArn == null ? List.of() : passed(List.of(roleArn), service);
    }

    /** The roles of the instance profile named by {@code prefix}.Name or {@code prefix}.Arn. */
    private static List<PassedRole> fromInstanceProfile(ContainerRequestContext ctx, Lookups lookups, String prefix) {
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        String name = blankToNull(form.get(prefix + ".Name"));
        String arn = blankToNull(form.get(prefix + ".Arn"));
        if (name == null && arn == null) {
            return List.of();
        }
        return passed(lookups.instanceProfileRoleArns(name, arn), EC2);
    }

    /** The roles of the instance profile {@code profile}, given by its name or its ARN. */
    private static List<PassedRole> fromInstanceProfile(Lookups lookups, String profile) {
        return passed(instanceProfileRoles(lookups, profile), EC2);
    }

    /** The role ARNs of the instance profile {@code profile}, given by its name or its ARN; none for no profile. */
    private static List<String> instanceProfileRoles(Lookups lookups, String profile) {
        if (profile == null || profile.isBlank()) {
            return List.of();
        }
        boolean arn = AwsArnUtils.isArn(profile);
        return lookups.instanceProfileRoleArns(arn ? null : profile, arn ? profile : null);
    }

    /** The roles that are IAM role ARNs; anything else is left for the operation to refuse. */
    private static List<PassedRole> passed(List<String> roleArns, String service) {
        List<PassedRole> passed = new ArrayList<>();
        for (String roleArn : roleArns) {
            if (roleArn != null && ROLE_ARN.matcher(roleArn).matches()) {
                passed.add(new PassedRole(roleArn, service));
            }
        }
        return passed;
    }

    /**
     * The request's JSON or CBOR body, read once and kept where the other request readers look for it.
     * A gzip-encoded body is decompressed first, as {@code AwsJsonCborController} decompresses it before
     * running the request.
     */
    static JsonNode jsonBody(ContainerRequestContext ctx) {
        if (ctx.getProperty(IamConditionContextResolver.BUFFERED_JSON_BODY) instanceof JsonNode cached) {
            return cached;
        }
        byte[] body = IamConditionContextResolver.bufferEntity(ctx);
        if (body == null || body.length == 0) {
            return null;
        }
        try {
            String encoding = ctx.getHeaderString(HttpHeaders.CONTENT_ENCODING);
            if (encoding != null && AwsJsonCborController.isGZipped(List.of(encoding))) {
                body = AwsJsonCborController.decodeBody(body);
            }
            MediaType mediaType = ResteasyRequests.mediaType(ctx);
            JsonNode node = (isCbor(mediaType) ? CBOR_MAPPER : MAPPER).readTree(body);
            ctx.setProperty(IamConditionContextResolver.BUFFERED_JSON_BODY, node);
            return node;
        } catch (JacksonException | AwsException e) {
            // The operation refuses a body it cannot decompress or parse itself; nothing here names a role.
            LOG.debugv(e, "Request body cannot be read, so it passes no role");
            return null;
        }
    }

    /** Both CBOR content types arrive as {@code application/cbor}, as {@code ResourceArnBuilder} reads them. */
    private static boolean isCbor(MediaType mediaType) {
        return mediaType != null
                && "application".equalsIgnoreCase(mediaType.getType())
                && ("cbor".equalsIgnoreCase(mediaType.getSubtype())
                        || "x-amz-cbor-1.1".equalsIgnoreCase(mediaType.getSubtype()));
    }

    /** The string {@code member} of {@code body}; null when it is none. */
    private static String text(JsonNode body, String member) {
        List<String> found = values(body, member);
        return found.isEmpty() ? null : found.getFirst();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
