package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RequestBodyReader;
import io.floci.aws.services.iam.ServiceLinkedRoles;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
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
 * holds: the table reads the profile's ARN and name, as the vendored EC2 role source gives them ("Use an instance
 * profile to pass an IAM role to an EC2 instance"), each looked up on its own, and so does a Spot Fleet request's
 * launch specifications beside its fleet role. A flow log passes its delivery role to
 * {@code vpc-flow-logs.amazonaws.com}, but not its cross-account role, which the source account's role assumes.
 * Launching from a launch template passes nothing here: the EC2 user guide warns that a user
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
 * that specifies an instance profile", and names StartInstanceRefresh among the calls that check it. The table
 * reads each launch template a group request names by its id, name and version, and passes the roles of the
 * template's instance profile to {@code ec2.amazonaws.com}; a refresh's desired template is merged with the group's,
 * as Auto Scaling applies it. A launch configuration passes its profile's roles where it is created, the one it
 * names or else the one of the instance it is made from. A service-linked role the request names and a lifecycle
 * hook's role go to {@code autoscaling.amazonaws.com}, except the default service-linked role: the permission is
 * "Needed when a nondefault service-linked role, an IAM role for a lifecycle hook, or a launch
 * template that specifies an instance profile ... is provided". The vendored Auto Scaling role source gives each.
 *
 * <p>An ECS request that starts tasks from a task definition passes the definition's task role and
 * task execution role: the ECS developer guide has the role EventBridge runs scheduled tasks with
 * hold {@code iam:PassRole} "for each task execution role, task role, or task role override". The
 * table reads that member as naming a task definition ({@code taskDefinition}), as the vendored ECS
 * role source gives it, and its overrides as well, not instead, since Floci runs a task with its
 * definition's task role. Each role goes to the service the trust policies on its guide page name:
 * {@code ecs.amazonaws.com} for an infrastructure, load balancer or lifecycle hook role,
 * {@code ecs-tasks.amazonaws.com} for a task role.
 *
 * <p>EKS's cluster, node group, Fargate profile, add-on and Pod Identity association roles are read from the
 * table, a cluster's {@code roleArn} going to {@code eks.amazonaws.com} and its EKS Auto Mode
 * {@code computeConfig.nodeRoleArn} to {@code ec2.amazonaws.com}, as the vendored EKS role source gives them, and
 * an association's {@code roleArn} to {@code pods.eks.amazonaws.com}. The association's target role is not passed
 * but assumed with its role, as that source gives it. An access entry passes its principal to
 * {@code ec2.amazonaws.com} for the node types alone, read from the table while its {@code type} is one of them, as
 * the same source gives it: "If you create an access entry with type EC2_LINUX or EC2_WINDOWS, the IAM principal
 * creating the access entry must have the iam:PassRole permission."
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
 * to pass it". A self-managed StackSet that names no administration role passes the default one, as the table reads
 * it from the vendored CloudFormation role source: "Even when you don't specify the AdministrationRoleARN parameter,
 * the IAM principal calling CreateStackSet or UpdateStackSet must have iam:PassRole permission for the
 * AWSCloudFormationStackSetAdministrationRole role." An update goes by the StackSet's own permission model, which
 * Floci keeps whatever the request names, and one of a StackSet that does not exist passes nothing.
 *
 * <p>A Redshift request's roles are read from the table, which passes the roles it associates with a cluster to
 * {@code redshift.amazonaws.com} and, as the vendored Redshift role source gives them, not the roles it
 * disassociates, the one it names as the cluster's default or the system-defined roles of its identity
 * configuration. A Redshift Serverless namespace's roles and a scheduled action's role go to
 * {@code redshift-serverless.amazonaws.com}, and so does a namespace's default, which Floci keeps whether or not
 * the namespace's roles hold it, but not the system-defined roles of its identity configuration. Redshift takes a
 * role only under the ARN IAM holds it under, path included, so the ARN as the request names it is the role it
 * passes.
 *
 * <p>An RDS request's roles are read from the table, every role it names for the instance or cluster going to
 * {@code rds.amazonaws.com}: the role it adds or removes, a proxy's role, an export task's role, the Enhanced
 * Monitoring role (the RDS user guide: "The user that enables Enhanced Monitoring must be granted the PassRole
 * permission."), the directory role it names by name and a cluster's associated roles. The reference also lists
 * {@code rds-preview.amazonaws.com}, which the vendored RDS role source gives as the service of the Database Preview
 * environment, served at an endpoint of its own. The role an option takes in its {@code IAM_ROLE_ARN} setting, as
 * SQL Server's audit and native backup options do, is the setting's {@code Value}, read beside its {@code Name} as the
 * vendored RDS role source gives it, and goes to {@code rds.amazonaws.com} too.
 *
 * <p>An SNS topic's delivery status roles are attributes, which "are used to give Amazon SNS write access
 * to use CloudWatch Logs on your behalf": {@code <ENDPOINT>SuccessFeedbackRoleArn} and
 * {@code <ENDPOINT>FailureFeedbackRoleArn} for each kind of endpoint. So are a platform application's
 * {@code SuccessFeedbackRoleArn} and {@code FailureFeedbackRoleArn}, a Firehose subscription's
 * {@code SubscriptionRoleArn} and the SMS {@code DeliveryStatusIAMRole}; all go to {@code sns.amazonaws.com}.
 * The table reads each as a key of the attributes map, or as {@code AttributeValue} beside the
 * {@code AttributeName} naming it, as the vendored SNS role source gives them.
 * A CloudWatch Logs subscription filter policy names its role in its document: "To perform a
 * PutAccountPolicy subscription filter operation for any destination except a Lambda function, you must
 * also have the iam:PassRole permission." The table reads the document's {@code RoleArn} while the policy's type
 * is that one, as the vendored CloudWatch Logs role source gives it.
 *
 * <p>A Service Catalog launch constraint names its launch role in its parameters document, by
 * {@code RoleArn} or by {@code LocalRoleName}, which names the role without its path, so it is checked on
 * the ARN IAM holds the role under. The table reads both keys of a launch constraint's parameters, as the vendored
 * Service Catalog role source gives them, by the type a create names or, for an update, the constraint's own.
 *
 * <p>An Automation runbook's content names the role it runs with: "Constant ARN assumeRole at creation. An
 * authorization check is performed to verify that the calling user is permitted to pass the given assumeRole." The
 * table reads the content's {@code assumeRole} while the document created is an Automation one, as JSON, or as YAML
 * while its {@code DocumentFormat} is YAML ("JSON is the default format"), as the vendored Systems Manager role source
 * gives it; a runbook parameter there is no role ARN, so it passes none until the runbook runs.
 */
final class PassedRoles {

    private static final Logger LOG = Logger.getLogger(PassedRoles.class);
    /** Reads within the limits the handlers' mapper has. */
    private static final ObjectMapper MAPPER = JacksonConfig.largePayloadMapperBuilder().build();
    /**
     * Reads a whole text as one JSON value, refusing what follows it, so YAML opening with a quoted key ({@code
     * "assumeRole": ...}) is not taken for the JSON string that key is.
     */
    private static final ObjectReader WHOLE_JSON = MAPPER.readerFor(JsonNode.class)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    /** The body a request sends, kept by {@link #sentJsonBody}. */
    private static final String SENT_JSON_BODY = "floci.sentJsonBody";
    /** The fields of an OpenAPI Path Item that hold its Operation objects, one for each HTTP method. */
    private static final Set<String> OPENAPI_OPERATIONS =
            Set.of("get", "put", "post", "delete", "options", "head", "patch", "trace");

    /** An IAM role ARN, the only resource {@code iam:PassRole} acts on. */
    private static final Pattern ROLE_ARN = Pattern.compile("^arn:[a-z0-9-]+:iam::\\d{12}:role/.+");
    // A runbook parameter as a runbook's assumeRole names it, "{{ AutomationAssumeRole }}".
    private static final Pattern RUNBOOK_PARAMETER = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_]+)\\s*}}");

    /**
     * A role a request passes, and the service principal it is passed to; null when AWS names none. In what
     * {@link #values} reads, {@code roleArn} is the value the member holds, which may be no role's ARN.
     */
    record PassedRole(String roleArn, String passedToService) {
    }

    /** What a request names that holds the roles it passes, looked up in the request's account and Region. */
    interface Lookups {

        /** The ARNs of the roles an EC2 instance profile holds, looked up by its name or its ARN. */
        List<String> instanceProfileRoleArns(String profileName, String profileArn);

        /**
         * The content, JSON or YAML, of the Automation runbook {@code name} (its name or ARN) at {@code version} (its
         * default for null), as its service holds it; empty when it holds no such runbook.
         */
        Optional<String> runbook(String name, String version);

        /**
         * The task role and task execution role of the ECS task definition of {@code kind} ({@code task-definition} or
         * {@code daemon-task-definition}) that {@code reference} names.
         */
        List<String> taskDefinitionRoles(String kind, String reference);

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

        /** The account the request is made in. */
        String accountId();

        /** The partition the request is made in. */
        String partition();

        /**
         * The ARN, path included, of the role IAM holds under {@code roleName}, or under the name a path prefixes with
         * that path; empty when it holds none.
         */
        Optional<String> heldRoleArn(String roleName);

        /**
         * What the member {@code member} of the resource a request for {@code operation} names {@code resource} holds,
         * as a Service Catalog constraint holds its type and a StackSet its permission model; empty when there is no
         * such resource or it holds nothing there.
         */
        Optional<String> held(String operation, String resource, String member);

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
     * The action checked on each role a request passes, as the Service Reference gives it: the one action an
     * operation's authorized actions carry the context key naming the service the role is passed to with.
     */
    static String action() {
        return PassedRoleMembers.passing().action();
    }

    /** The condition key naming the service a role is passed to ({@link PassedRole#passedToService()}). */
    static String passedToServiceKey() {
        return PassedRoleMembers.passing().serviceKey();
    }

    /**
     * The service each role a request authorized as {@code action} passes goes to, as {@code iam:PassedToService}
     * names it: one entry per role the table reads in the operations authorized as that action, null for one whose
     * service AWS does not name, and none when no such operation passes a role.
     */
    static List<String> passedToServices(String action) {
        List<String> services = new ArrayList<>();
        for (Map.Entry<String, List<PassedRoleMembers.Member>> operation : PassedRoleMembers.table().members()
                .entrySet()) {
            int colon = operation.getKey().indexOf(':');
            if (colon > 0 && IamAuthorizedActions.actionFor(operation.getKey().substring(0, colon),
                    operation.getKey().substring(colon + 1)).equalsIgnoreCase(action)) {
                for (PassedRoleMembers.Member member : operation.getValue()) {
                    services.add(member.passedTo() == null ? null : ServicePrincipals.of(member.passedTo()));
                }
            }
        }
        return services;
    }

    /**
     * The roles a request for {@code operation}, as {@code <namespace>:<Operation>}, passes; empty when the operation
     * passes none or the request names none.
     */
    static List<PassedRole> of(String operation, ContainerRequestContext ctx, Lookups lookups) {
        return roles(values(operation, ctx, lookups));
    }

    /**
     * Every value the members that pass {@code operation}'s roles hold in the request, read as {@link #of} reads them,
     * whether it is a role's ARN or not: a service may refuse a value that is none, as AWS's evaluation suite records
     * EKS refusing one ({@link CrossAccountPassRoles}). A role given by name is still the ARN the name gives.
     */
    static List<PassedRole> values(String operation, ContainerRequestContext ctx, Lookups lookups) {
        List<PassedRoleMembers.Member> members = PassedRoleMembers.of(operation);
        if (members == null) {
            return List.of();
        }
        List<PassedRoleMembers.Member> located = members.stream().filter(member -> member.in() != null).toList();
        if (located.isEmpty()) {
            return fromTable(operation, members, ctx, lookups);
        }
        List<PassedRole> passed = new ArrayList<>(locatedValues(located, ctx, pathLabels(operation, located, ctx),
                lookups));
        passed.addAll(fromTable(operation, members.stream().filter(member -> member.in() == null).toList(), ctx, lookups));
        return new ArrayList<>(new LinkedHashSet<>(passed));
    }

    /** The passed values that are roles' ARNs, the only resource {@code iam:PassRole} acts on. */
    private static List<PassedRole> roles(List<PassedRole> values) {
        List<PassedRole> roles = new ArrayList<>();
        for (PassedRole value : values) {
            if (ROLE_ARN.matcher(value.roleArn()).matches()) {
                roles.add(value);
            }
        }
        return roles;
    }

    /** The labels of the request's path, by the route it matched, where one of {@code members} is read from one. */
    private static Map<String, String> pathLabels(String operation, List<PassedRoleMembers.Member> members,
                                                  ContainerRequestContext ctx) {
        return members.stream().anyMatch(member -> member.in().startsWith("{"))
                ? IamActionRegistry.pathLabels(operation.substring(0, operation.indexOf(':')), ctx) : Map.of();
    }

    /**
     * The roles a REST request names outside its body, in its path, its query or a header, as DataZone's
     * {@code AssociateEnvironmentRole} names its {@code environmentRoleArn} in the path. Another member of the body by
     * that name is none of the operation's, so it is not read. A path label's value is the one {@code labels} gives.
     */
    static List<PassedRole> fromLocation(List<PassedRoleMembers.Member> members, ContainerRequestContext ctx,
                                         Map<String, String> labels, Lookups lookups) {
        return roles(locatedValues(members, ctx, labels, lookups));
    }

    /** As {@link #fromLocation}, every value the members hold, whether it is a role's ARN or not. */
    private static List<PassedRole> locatedValues(List<PassedRoleMembers.Member> members, ContainerRequestContext ctx,
                                                  Map<String, String> labels, Lookups lookups) {
        UnaryOperator<String> named = named(lookups);
        BiFunction<PassedRoleMembers.Member, String, List<String>> held = (member, value) -> heldRoles(lookups, member,
                value, named);
        List<PassedRole> passed = new ArrayList<>();
        for (PassedRoleMembers.Member member : members) {
            Map<String, String> values = RequestResources.locatedValues(Map.of(member.path(), member.in()), ctx, labels);
            passed.addAll(memberRoles(member, List.copyOf(values.values()), false, named, held));
        }
        return passed;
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
        UnaryOperator<String> named = named(lookups);
        BiFunction<PassedRoleMembers.Member, String, List<String>> held = (member, value) -> heldRoles(lookups, member,
                value, named);
        Map<String, String> form = IamConditionContextResolver.formParameters(ctx);
        JsonNode body = form.isEmpty() ? jsonBody(ctx) : null;
        // An OpenAPI definition is read from the body's text, JSON or YAML, as the service importing it takes it.
        String raw = form.isEmpty() && members.stream().anyMatch(member -> member.openApi() != null)
                ? IamConditionContextResolver.bodyText(ctx) : null;
        if (form.isEmpty() && body == null && raw == null) {
            return fromXml(members, IamConditionContextResolver.bodyText(ctx), named, held);
        }
        return fromTable(operation, members, form, body, raw,
                raw == null ? List.of() : lookups.openApiDefinitions(operation, raw), lookups);
    }

    /** The role a name gives: the one IAM holds under it, or else the one the name gives in the account. */
    private static UnaryOperator<String> named(Lookups lookups) {
        return name -> lookups.heldRoleArn(name).orElseGet(() -> lookups.roleArn(name));
    }

    /**
     * The roles an XML body names in the members the table gives, read as a REST-XML request's condition keys are
     * ({@link XmlParser#valuesAt}): each member at the elements its path names below the document element, by the
     * names they are serialized under, a list's elements under the name its shape gives them or as {@code member}.
     * An element's text is read without the whitespace around it, which S3 keeps in a {@code Role} it accepts. None
     * when the body does not parse, which its operation refuses.
     */
    private static List<PassedRole> fromXml(List<PassedRoleMembers.Member> members, String xml,
                                            UnaryOperator<String> named,
                                            BiFunction<PassedRoleMembers.Member, String, List<String>> held) {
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
            passed.addAll(memberRoles(member, values, false, named, held));
        });
        return passed;
    }

    /**
     * The elements a member path names in an XML body, joined by dots; empty for one stepping into a map, or into the
     * elements of a list's elements, which {@code regen_iam_passed_roles.py} gives no REST-XML operation, as it gives
     * none a flattened list.
     */
    static Optional<String> xmlPath(List<PassedRoleMembers.Step> steps) {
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
     * state machine's task to its integrated service), read as a direct request's are: from the members the table
     * gives the operation, a role given by name being the one IAM holds under it, or else the one the name gives in
     * the account, and an instance profile passing the roles it holds.
     */
    static List<PassedRole> ofBody(String operation, JsonNode body, Lookups lookups) {
        return ofRequest(operation, SentRequest.json(body), lookups);
    }

    /**
     * As {@link #ofBody}, for a JSON request or a Query request's form ({@link SentRequest}), read from the form as a
     * direct Query request's are: an SNS Subscribe passes the role its {@code SubscriptionRoleArn} attribute names.
     */
    static List<PassedRole> ofRequest(String operation, SentRequest request, Lookups lookups) {
        List<PassedRoleMembers.Member> members = PassedRoleMembers.of(operation);
        if (members == null) {
            return List.of();
        }
        if (!request.form().isEmpty()) {
            return roles(fromTable(operation, members, request.form(), null, null, List.of(), lookups));
        }
        String raw = request.body() == null ? null : request.body().toString();
        return roles(fromTable(operation, members, Map.of(), request.body(), raw,
                raw == null ? List.of() : lookups.openApiDefinitions(operation, raw), lookups));
    }

    /**
     * The roles the members the table gives name in a form, a JSON body or, for a member holding an OpenAPI
     * definition, each definition its service says the request's body carries ({@code served}), read once for all
     * such members, or else the definition the member holds, the whole body ({@code raw}) where it is the payload.
     * A role two members pass to the same service, as a Redshift Serverless namespace's default and its roles can,
     * is passed once.
     */
    private static List<PassedRole> fromTable(String operation, List<PassedRoleMembers.Member> members,
                                              Map<String, String> form, JsonNode body, String raw, List<String> served,
                                              Lookups lookups) {
        UnaryOperator<String> named = named(lookups);
        BiFunction<PassedRoleMembers.Member, String, List<String>> held = (member, value) -> heldRoles(lookups, member,
                value, named);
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
            if (!whenHolds(operation, member, form, body, lookups) || namesAny(member.unless(), form, body)) {
                continue;
            }
            if (member.launchTemplate() != null) {
                passed.addAll(passed(launchTemplateRoles(member, form, body, lookups),
                        member.passedTo() == null ? null : ServicePrincipals.of(member.passedTo())));
                continue;
            }
            if (member.runbook() != null) {
                passed.addAll(passed(runbookRoles(member, form.isEmpty() ? body : null, lookups),
                        member.passedTo() == null ? null : ServicePrincipals.of(member.passedTo())));
                continue;
            }
            List<String> roles = new ArrayList<>();
            if (!form.isEmpty()) {
                if (member.queryKeys() != null) {
                    List<String> keys = member.steps().stream()
                            .filter(step -> step.into() == PassedRoleMembers.Into.KEY)
                            .map(PassedRoleMembers.Step::key).toList();
                    form.forEach((key, value) -> {
                        Matcher matcher = member.queryKeys().matcher(key);
                        if (matcher.matches() && keyed(form, matcher, keys) && (!member.inHolder()
                                || holds(member.when(), other -> form.get(holder(member, key) + other)))) {
                            roles.add(value);
                        }
                    });
                }
            } else if (member.inHolder()) {
                List<PassedRoleMembers.Step> steps = member.steps();
                collect(body, steps.subList(0, steps.size() - 1), 0, (Consumer<JsonNode>) holder -> {
                    if (holds(member.when(), other -> JsonNodes.asText(holder.path(other), null))) {
                        collect(holder, steps, steps.size() - 1, texts(member, roles));
                    }
                });
            } else {
                collect(body, member.steps(), 0, texts(member, roles));
            }
            if (member.fallback() != null && roles.stream().allMatch(role -> blankToNull(role) == null)) {
                passed.addAll(passed(defaultRoles(operation, member, form, body, lookups),
                        member.passedTo() == null ? null : ServicePrincipals.of(member.passedTo())));
                continue;
            }
            boolean yaml = !member.documentYamlWhen().isEmpty()
                    && holds(member.documentYamlWhen(), other -> topLevel(other, form, body));
            passed.addAll(memberRoles(member, roles, yaml, named, held));
        }
        return new ArrayList<>(new LinkedHashSet<>(passed));
    }

    /**
     * The roles a member's values pass, to the service the table gives it: a member naming an instance profile, an
     * instance or a task definition passes the roles of the one each value names, as {@code held} finds them; one
     * taking a role by name the role {@code named} gives for a name; any other the role ARNs it holds; none of them a
     * role whose name the member's {@code exceptRoles} gives. A member holding a document reads it as YAML where
     * {@code yaml} says the request gives it so, and as JSON otherwise, each key's value without the whitespace around
     * it, as a YAML block scalar ends in a line break the role does not have.
     */
    private static List<PassedRole> memberRoles(PassedRoleMembers.Member member, List<String> values, boolean yaml,
                                                UnaryOperator<String> named,
                                                BiFunction<PassedRoleMembers.Member, String, List<String>> held) {
        List<String> roles;
        if (!member.document().isEmpty()) {
            roles = new ArrayList<>();
            for (String value : values) {
                JsonNode document = yaml ? embeddedYaml(value) : embeddedJson(value);
                for (PassedRoleMembers.DocumentKey key : document == null ? List.<PassedRoleMembers.DocumentKey>of()
                        : member.document()) {
                    List<String> found = new ArrayList<>();
                    collect(document, key.steps(), 0, found);
                    found.replaceAll(String::strip);
                    roles.addAll(key.byName() ? heldOrNamedRoles(found, named) : found);
                }
            }
        } else if (member.instanceProfile() || member.instance() || member.taskDefinition() != null) {
            roles = new ArrayList<>();
            for (String value : values) {
                roles.addAll(held.apply(member, value));
            }
        } else {
            roles = member.byName() ? heldOrNamedRoles(values, named) : values;
        }
        if (!member.exceptRoles().isEmpty() && member.passedTo() != null) {
            // A role exceptRoles names is the service's default service-linked role, under the service-linked path of
            // the service the member's role goes to; a role of that name under any other path is passed as any other.
            String path = ":role" + ServiceLinkedRoles.PATH + ServicePrincipals.of(member.passedTo()) + "/";
            roles = roles.stream()
                    .filter(role -> role == null || member.exceptRoles().stream().noneMatch(name -> role.endsWith(path + name)))
                    .toList();
        }
        return passed(roles, member.passedTo() == null ? null : ServicePrincipals.of(member.passedTo()));
    }

    /**
     * Whether each map entry a form parameter's name passes through, captured as {@code key0}, {@code key1} and on,
     * holds the key its step names: {@code Attributes.entry.2.value} is the topic's {@code SQSSuccessFeedbackRoleArn}
     * only where {@code Attributes.entry.2.key} is that name.
     */
    private static boolean keyed(Map<String, String> form, Matcher matcher, List<String> keys) {
        for (int index = 0; index < keys.size(); index++) {
            if (!keys.get(index).equals(form.get(matcher.group("key" + index) + ".key"))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether each other member of the request the member's {@code when} names holds one of the values it gives, read
     * from the form or the JSON body, as SNS's {@code AttributeValue} names a role only beside an {@code AttributeName}
     * that is a delivery status role, or, for a member with {@code heldBy}, the one of the resource the request names
     * there, as an update of a launch constraint goes by the constraint's type, and never for no such resource. A member
     * with no condition always holds, and so does one read beside the structure holding it ({@link PassedRoleMembers.Member#inHolder}), whose
     * condition is read value by value.
     */
    private static boolean whenHolds(String operation, PassedRoleMembers.Member member, Map<String, String> form,
                                     JsonNode body, Lookups lookups) {
        if (member.when().isEmpty() || member.inHolder()) {
            return true;
        }
        Optional<Map<String, String>> held = heldValues(operation, member, member.when().keySet(), form, body, lookups);
        if (held.isEmpty()) {
            return false;
        }
        return holds(operation, member.when(), held.get()::get);
    }

    /**
     * Whether each member a condition names holds one of the values it gives, as {@code held} reads them. A value is
     * matched in any case, as Floci keeps one as given.
     */
    private static boolean holds(Map<String, Set<String>> when, UnaryOperator<String> held) {
        return holds(null, when, held);
    }

    /**
     * Whether each member of the operation's request a condition names holds one of the values it gives, as
     * {@code held} reads them: matched in any case, or, for a member naming a resource by its id, given as the ARN that
     * id names ({@link RequestResources#namesFilled}), as SSM takes a service setting's {@code SettingId} either way.
     */
    private static boolean holds(String operation, Map<String, Set<String>> when, UnaryOperator<String> held) {
        for (Map.Entry<String, Set<String>> condition : when.entrySet()) {
            String value = held.apply(condition.getKey());
            if (value == null || condition.getValue().stream().noneMatch(expected -> value.equalsIgnoreCase(expected)
                    || operation != null && RequestResources.namesFilled(operation, condition.getKey(), expected,
                    value))) {
                return false;
            }
        }
        return true;
    }

    /**
     * The value each of {@code names} holds for a member's condition or default: the request's own, read from the
     * form or the JSON body, or, for a member with {@code heldBy}, the one of the resource the request names there, as
     * an update of a launch constraint goes by the constraint's type; null for a name holding none, or a resource that
     * does not exist. Empty when the member has {@code heldBy} and the request names no resource there. Each caller
     * matches the values its own way.
     */
    private static Optional<Map<String, String>> heldValues(String operation, PassedRoleMembers.Member member,
                                                            Set<String> names, Map<String, String> form,
                                                            JsonNode body, Lookups lookups) {
        String resource = member.heldBy() == null ? null : blankToNull(topLevel(member.heldBy(), form, body));
        if (member.heldBy() != null && resource == null) {
            return Optional.empty();
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String name : names) {
            values.put(name, resource != null ? lookups.held(operation, resource, name).orElse(null)
                    : topLevel(name, form, body));
        }
        return Optional.of(values);
    }

    /**
     * The name a form parameter of a member read beside the structure holding it gives that structure, a dot ending
     * it: {@code OptionsToInclude.OptionConfiguration.1.OptionSettings.OptionSetting.2.} for the second setting's
     * {@code Value}.
     */
    private static String holder(PassedRoleMembers.Member member, String key) {
        return key.substring(0, key.length() - member.steps().get(member.steps().size() - 1).name().length());
    }

    /**
     * The role a member's default passes where the request names none at the member: none while a member of the
     * request the default gives holds one of its values, read on an update from the resource the request names in the
     * member's {@code heldBy} instead ({@link #heldValues}), and none when there is no such resource. A value is matched
     * as given, so one in another case still passes the role, where a condition's is matched in any case: either way
     * the role is checked rather than skipped on a spelling.
     */
    private static List<String> defaultRoles(String operation, PassedRoleMembers.Member member,
                                             Map<String, String> form, JsonNode body, Lookups lookups) {
        PassedRoleMembers.Default fallback = member.fallback();
        Optional<Map<String, String>> held = heldValues(operation, member, fallback.unlessHolds().keySet(), form, body,
                lookups);
        if (held.isEmpty()) {
            return List.of();
        }
        for (Map.Entry<String, Set<String>> unless : fallback.unlessHolds().entrySet()) {
            String value = held.get().get(unless.getKey());
            // A resource the request names that does not exist passes nothing.
            if ((value == null && member.heldBy() != null) || (value != null && unless.getValue().contains(value))) {
                return List.of();
            }
        }
        return List.of(lookups.roleArn(fallback.role()));
    }

    /**
     * Whether the request names anything in one of the members given, as a launch configuration made from an instance
     * names its own instance profile, which overrides the instance's.
     */
    private static boolean namesAny(Set<String> others, Map<String, String> form, JsonNode body) {
        return others.stream().anyMatch(other -> blankToNull(topLevel(other, form, body)) != null);
    }

    /** What a member of the request itself holds, read from the form or the JSON body; null when it holds nothing. */
    private static String topLevel(String member, Map<String, String> form, JsonNode body) {
        return !form.isEmpty() ? form.get(member) : body == null ? null : JsonNodes.asText(body.path(member), null);
    }

    /**
     * The roles of the instance profile of each launch template a member names, by the keys of the structure naming it,
     * at the version it names; what the structure leaves out is taken from the template of the resource the request's
     * {@code appliedTo} member names, as a refresh's desired configuration is applied to its group.
     */
    private static List<String> launchTemplateRoles(PassedRoleMembers.Member member, Map<String, String> form,
                                                    JsonNode body, Lookups lookups) {
        PassedRoleMembers.LaunchTemplate keys = member.launchTemplate();
        List<UnaryOperator<String>> templates = new ArrayList<>();
        if (!form.isEmpty()) {
            Set<String> holders = new LinkedHashSet<>();
            for (String key : member.queryKeys() == null ? Set.<String>of() : form.keySet()) {
                Matcher matcher = member.queryKeys().matcher(key);
                if (matcher.matches()) {
                    holders.add(matcher.group("holder"));
                }
            }
            holders.forEach(holder -> templates.add(field -> form.get(holder + "." + field)));
        } else {
            List<JsonNode> nodes = new ArrayList<>();
            collect(body, member.steps(), 0, nodes::add);
            nodes.forEach(node -> templates.add(field -> JsonNodes.asText(node.path(field), null)));
        }
        String applied = keys.appliedTo() == null ? null : blankToNull(topLevel(keys.appliedTo(), form, body));
        List<String> roles = new ArrayList<>();
        for (UnaryOperator<String> template : templates) {
            String id = blankToNull(template.apply(keys.id()));
            String name = blankToNull(template.apply(keys.name()));
            String version = blankToNull(template.apply(keys.version()));
            Optional<String> profile = keys.appliedTo() != null
                    ? applied == null ? Optional.empty()
                    : lookups.instanceRefreshInstanceProfile(applied, id, name, version)
                    : id == null && name == null ? Optional.empty()
                    : lookups.launchTemplateInstanceProfile(id, name, version);
            profile.ifPresent(found -> roles.addAll(instanceProfileRoles(lookups, found)));
        }
        return roles;
    }

    /**
     * The role each Automation runbook a member names runs with, its {@code assumeRole}, which starting the automation
     * passes, as the Systems Manager guide's troubleshooting page has it ("The user attempting to start the automation
     * doesn't have PassRole permission for the assume role"): a constant ARN, or the runbook parameter it names
     * ({@code {{ AutomationAssumeRole }}}), as the parameters beside the member give it, or else as the runbook's own
     * default does. A runbook AWS owns, by its name or an ARN of it with no account, passes the role the parameters
     * give the parameter the table says names its role, and none where they give none ("If no role is specified,
     * Systems Manager Automation uses the permissions of the user that starts this runbook"); such a name is AWS's
     * runbook whatever its service holds under it, as AWS reserves its prefixes ("You can't use the following strings
     * as document name prefixes. These are reserved by AWS for use as document name prefixes"). Any other runbook its
     * service does not hold, or one giving its role any other way, passes none. Each Automation system variable the
     * table gives the account or the partition as stands in the role for the request's own.
     */
    private static List<String> runbookRoles(PassedRoleMembers.Member member, JsonNode body, Lookups lookups) {
        PassedRoleMembers.Runbook keys = member.runbook();
        List<PassedRoleMembers.Step> steps = member.steps();
        List<String> roles = new ArrayList<>();
        collect(body, steps.subList(0, steps.size() - 1), 0, (Consumer<JsonNode>) holder -> {
            String name = blankToNull(JsonNodes.asText(holder.path(steps.getLast().name()), null));
            if (name == null) {
                return;
            }
            UnaryOperator<String> given = parameter -> {
                List<String> values = new ArrayList<>();
                collect(holder.path(keys.parameters()).path(parameter), keys.values(), 0,
                        (Consumer<JsonNode>) found -> {
                            if (found.isArray()) {
                                found.forEach(value -> addScalar(value, values));
                            } else {
                                addScalar(found, values);
                            }
                        });
                return values.isEmpty() ? null : blankToNull(values.getFirst());
            };
            Optional<String> owned = PassedRoleMembers.ownedRunbookRoleParameter(
                    RequestResourceMembers.awsOwnedName(name).orElse(name));
            (owned.isPresent() ? owned.map(given)
                    : lookups.runbook(name, blankToNull(JsonNodes.asText(holder.path(keys.version()), null)))
                            .flatMap(content -> assumeRole(content, given)))
                    .map(role -> withRunbookVariables(role, lookups))
                    .ifPresent(roles::add);
        });
        return roles;
    }

    /**
     * The role with the request's account and partition in place of each Automation system variable the table gives
     * them as, as the Automation variables page describes those ("The AWS account ID of the user or role in which
     * Automation runs").
     */
    private static String withRunbookVariables(String role, Lookups lookups) {
        String resolved = role;
        for (Map.Entry<String, String> variable : PassedRoleMembers.runbookVariables().entrySet()) {
            String value = switch (variable.getKey()) {
                case "account" -> lookups.accountId();
                case "partition" -> lookups.partition();
                default -> null;
            };
            if (value != null) {
                resolved = Pattern.compile("\\{\\{\\s*" + Pattern.quote(variable.getValue()) + "\\s*}}")
                        .matcher(resolved).replaceAll(Matcher.quoteReplacement(value));
            }
        }
        return resolved;
    }

    /**
     * The role a runbook's {@code assumeRole} gives: a constant ARN, or the runbook parameter it names, as
     * {@code given} gives it or else the runbook's default; empty for none, or a runbook that does not parse.
     */
    private static Optional<String> assumeRole(String content, UnaryOperator<String> given) {
        JsonNode runbook = document(content, "Automation runbook");
        String role = runbook == null ? null : blankToNull(JsonNodes.asText(runbook.path("assumeRole"), null));
        if (role == null) {
            return Optional.empty();
        }
        Matcher parameter = RUNBOOK_PARAMETER.matcher(role.strip());
        if (!parameter.matches()) {
            return AwsArnUtils.isArn(role.strip()) ? Optional.of(role.strip()) : Optional.empty();
        }
        String value = blankToNull(given.apply(parameter.group(1)));
        return Optional.ofNullable(value != null ? value : blankToNull(JsonNodes.asText(
                runbook.path("parameters").path(parameter.group(1)).path("default"), null)));
    }

    static void collect(JsonNode node, List<PassedRoleMembers.Step> steps, int index, List<String> found) {
        collect(node, steps, index, (Consumer<JsonNode>) reached -> addScalar(reached, found));
    }

    /** Each node the steps reach from {@code node}, a structure as well as a scalar. */
    static void collect(JsonNode node, List<PassedRoleMembers.Step> steps, int index, Consumer<JsonNode> found) {
        if (node == null) {
            return;
        }
        if (index == steps.size()) {
            found.accept(node);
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
     * parse, which its operation refuses. It is JSON only when the whole text is one JSON value.
     */
    private static JsonNode document(String text, String what) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return WHOLE_JSON.readValue(text);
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

    /**
     * Whether an OpenAPI definition the request for {@code operation} imports, JSON or YAML, read as its service reads
     * it ({@link Lookups#openApiDefinitions}), gives a value under {@code key} of its own: an ImportRestApi's
     * {@code x-amazon-apigateway-policy}, the REST API's resource policy. False for a request importing none.
     */
    static boolean importedDefinitionHolds(String operation, String key, ContainerRequestContext ctx,
                                           Lookups lookups) {
        String raw = IamConditionContextResolver.formParameters(ctx).isEmpty()
                ? IamConditionContextResolver.bodyText(ctx) : null;
        if (raw == null) {
            return false;
        }
        for (String text : lookups.openApiDefinitions(operation, raw)) {
            JsonNode definition = document(text, "OpenAPI definition");
            if (definition != null && definition.isObject() && definition.hasNonNull(key)) {
                return true;
            }
        }
        return false;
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
     * Each value a member holds, as text: a member holding a JSON document as a JSON value rather than as a string, as
     * a Marketplace change's {@code DetailsDocument} holds what its {@code Details} would as a string, gives the JSON
     * text that string would carry.
     */
    private static Consumer<JsonNode> texts(PassedRoleMembers.Member member, List<String> found) {
        return node -> {
            if (!member.document().isEmpty() && node.isObject()) {
                found.add(node.toString());
            } else {
                addScalar(node, found);
            }
        };
    }

    /** The YAML document a string member holds; null when the member holds no YAML. */
    private static JsonNode embeddedYaml(String member) {
        if (member == null) {
            return null;
        }
        try {
            return YamlHolder.MAPPER.readTree(member);
        } catch (JacksonException e) {
            // A document that is not YAML has no member to name a role in.
            LOG.debugv(e, "Embedded document is not YAML, so it passes no role");
            return null;
        }
    }

    /** The JSON document a string member holds; null when the member holds no JSON. */
    private static JsonNode embeddedJson(String member) {
        if (member == null) {
            return null;
        }
        try {
            return MAPPER.readTree(member);
        } catch (JacksonException e) {
            // A document that is not JSON has no member to name a role in.
            LOG.debugv(e, "Embedded document is not JSON, so it passes no role");
            return null;
        }
    }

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

    /** The strings at {@code path} in {@code node}, where a {@code []} step takes each element of an array. */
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

    /** The roles of the instance profile {@code profile}, given by its name or its ARN. */
    /**
     * The roles the resource a member's {@code value} names holds: an instance profile's, by its name or its ARN, an
     * instance's profile's, or a task definition's, which takes a role by its name as well ("The short name or full Amazon Resource Name (ARN) of
     * the IAM role"), a name being the role {@code named} gives for it.
     */
    private static List<String> heldRoles(Lookups lookups, PassedRoleMembers.Member member, String value,
                                          UnaryOperator<String> named) {
        if (member.instance()) {
            return blankToNull(value) == null ? List.of() : lookups.launchConfigurationInstanceProfile(value)
                    .map(profile -> instanceProfileRoles(lookups, profile)).orElse(List.of());
        }
        if (member.taskDefinition() == null) {
            return instanceProfileRoles(lookups, value);
        }
        return value == null || value.isBlank() ? List.of()
                : heldOrNamedRoles(lookups.taskDefinitionRoles(member.taskDefinition(), value), named);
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
    /** The values passed to {@code service}, roles' ARNs or not, which {@link #roles} keeps to the roles of. */
    private static List<PassedRole> passed(List<String> values, String service) {
        List<PassedRole> passed = new ArrayList<>();
        for (String value : values) {
            if (value != null) {
                passed.add(new PassedRole(value, service));
            }
        }
        return passed;
    }

    /** The request's JSON or CBOR body, read once and kept where the other request readers look for it. */
    static JsonNode jsonBody(ContainerRequestContext ctx) {
        if (ctx.getProperty(IamConditionContextResolver.BUFFERED_JSON_BODY) instanceof JsonNode cached) {
            return cached;
        }
        if (IamConditionContextResolver.sendsNoJsonBody(ctx)) {
            return null;
        }
        JsonNode node = RequestBodyReader.document(ctx, IamConditionContextResolver.bufferEntity(ctx), MAPPER);
        if (node != null) {
            ctx.setProperty(IamConditionContextResolver.BUFFERED_JSON_BODY, node);
        }
        return node;
    }

    /**
     * The JSON or CBOR body the request sends, read once, whatever its members are read as: a request a route a page
     * documents takes reads as naming none ({@link IamConditionContextResolver#readNoMembers}), yet its route may
     * locate one at a position of its body.
     */
    static JsonNode sentJsonBody(ContainerRequestContext ctx) {
        if (ctx.getProperty(SENT_JSON_BODY) instanceof JsonNode cached) {
            return cached;
        }
        if (IamConditionContextResolver.sendsNoJsonBody(ctx)) {
            return null;
        }
        JsonNode node = RequestBodyReader.document(ctx, IamConditionContextResolver.sentEntity(ctx), MAPPER);
        if (node != null) {
            ctx.setProperty(SENT_JSON_BODY, node);
        }
        return node;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
