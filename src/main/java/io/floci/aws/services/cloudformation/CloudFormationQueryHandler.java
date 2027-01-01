package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils.Arn;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsQueryBooleans;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackInstance;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.model.StackSet;
import io.floci.aws.services.cloudformation.model.StackSetAutoDeploymentTarget;
import io.floci.aws.services.cloudformation.model.StackSetOperation;
import io.floci.aws.services.cloudformation.model.TemplateSummary;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Handles CloudFormation Query-protocol API calls (form-encoded POST, XML response).
 */
@ApplicationScoped
public class CloudFormationQueryHandler {

    private static final Logger LOG = Logger.getLogger(CloudFormationQueryHandler.class);
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_INSTANT;
    private static final String CF_NS = "http://cloudformation.amazonaws.com/doc/2010-05-15/";
    private static final List<String> ON_FAILURE_VALUES = List.of("ROLLBACK", "DELETE", "DO_NOTHING");

    private final CloudFormationService cfnService;
    /** Reads the delegation a caller holds, for the cap a stack's roles have to carry. */
    private final IamService iamService;
    /** The caller this request signed as, which says whether a delegation caps what it creates. */
    private final RequestContext requestContext;
    private final StackSetService stackSetService;
    /** Decides whether CloudFormation can assume the role a stack operation names. */
    private final CloudFormationServiceRole stackRoles;

    @Inject
    public CloudFormationQueryHandler(CloudFormationService cfnService, StackSetService stackSetService,
                                      IamService iamService, RequestContext requestContext,
                                      CloudFormationServiceRole stackRoles) {
        this.cfnService = cfnService;
        this.stackSetService = stackSetService;
        this.iamService = iamService;
        this.requestContext = requestContext;
        this.stackRoles = stackRoles;
    }

    /**
     * Refuses {@code action} naming a role CloudFormation cannot assume, before the operation changes anything
     * ({@link CloudFormationServiceRole#requireAssumable}): the role in the member AWS's emulator refuses the operation
     * for ({@link CfnHandlerRefusals#unassumableRoleMember}). A request naming no role there passes.
     */
    private void requireAssumableRole(String action, MultivaluedMap<String, String> params) {
        CfnHandlerRefusals.unassumableRoleMember(action).map(params::getFirst)
                .ifPresent(roleArn -> stackRoles.requireAssumable(roleArn, requestContext.getAccountId()));
    }

    /**
     * The permissions boundary a delegation registered for this caller, or null for any other
     * caller. Read here because provisioning runs after the request returns: the stack remembers
     * it so a role the deployment creates carries the cap, which the partner guide puts on roles
     * "created or managed through temporary access".
     */
    private String delegatedRoleBoundary() {
        return iamService.delegatedRoleBoundaryArn(requestContext.getAccessKeyId()).orElse(null);
    }

    /**
     * The IAM user or role making this request, null for another caller: the stack operation it starts acts for it, and
     * a resource that records who created it, an EKS cluster, names it.
     */
    private String callerPrincipal() {
        return iamService.resolveCallerArns(requestContext.getAccessKeyId()).map(CallerArns::userOrRoleArn)
                .orElse(null);
    }

    /**
     * What IAM asks CloudFormation of the resources a request names, the stack or the stack set a name names, reading
     * only: for a state machine's task, which has no HTTP request of its own.
     */
    public StoredResourceArns storedResourceArns() {
        return new CloudFormationStoredResourceArns(cfnService, stackSetService);
    }

    public Response handle(String action, MultivaluedMap<String, String> params, String region) {
        requireAssumableRole(action, params);
        return switch (action) {
            case "DescribeType" -> describeType(params, region);
            case "DescribeStacks" -> describeStacks(params, region);
            case "CreateStack" -> createStack(params, region);
            case "UpdateStack" -> updateStack(params, region);
            case "DeleteStack" -> deleteStack(params, region);
            case "ContinueUpdateRollback" -> continueUpdateRollback(params, region);
            case "RollbackStack" -> rollbackStack(params, region);
            case "UpdateTerminationProtection" -> updateTerminationProtection(params, region);
            case "CreateChangeSet" -> createChangeSet(params, region);
            case "DescribeChangeSet" -> describeChangeSet(params, region);
            case "ExecuteChangeSet" -> executeChangeSet(params, region);
            case "DeleteChangeSet" -> deleteChangeSet(params, region);
            case "ListChangeSets" -> listChangeSets(params, region);
            case "DescribeStackEvents" -> describeStackEvents(params, region);
            case "DescribeStackResources" -> describeStackResources(params, region);
            case "ListStackResources" -> listStackResources(params, region);
            case "GetTemplate" -> getTemplate(params, region);
            case "GetTemplateSummary" -> getTemplateSummary(params, region);
            case "ValidateTemplate" -> validateTemplate(params);
            case "ListStacks" -> listStacks(params, region);
            case "ListExports" -> listExports(params, region);
            case "SetStackPolicy" -> setStackPolicy(params, region);
            case "GetStackPolicy" -> getStackPolicy(params, region);
            case "DescribeStackResource" -> describeStackResource(params, region);
            case "DescribeOrganizationsAccess" -> describeOrganizationsAccess();
            case "ActivateOrganizationsAccess" -> activateOrganizationsAccess();
            case "CreateStackSet" -> createStackSet(params);
            case "DescribeStackSet" -> describeStackSet(params, region);
            case "ListStackSets" -> listStackSets();
            case "UpdateStackSet" -> updateStackSet(params);
            case "DeleteStackSet" -> deleteStackSet(params);
            case "CreateStackInstances" -> createStackInstances(params, region);
            case "ListStackInstances" -> listStackInstances(params);
            case "DescribeStackInstance" -> describeStackInstance(params);
            case "DeleteStackInstances" -> deleteStackInstances(params);
            case "ListStackSetOperations" -> listStackSetOperations(params);
            case "DescribeStackSetOperation" -> describeStackSetOperation(params);
            case "ListStackSetAutoDeploymentTargets" -> listStackSetAutoDeploymentTargets(params);
            default -> xmlError("UnknownAction", "Action " + action + " is not supported.", 400);
        };
    }

    private Response describeType(MultivaluedMap<String, String> params, String region) {
        String type = params.getFirst("Type");
        String typeName = params.getFirst("TypeName");
        String arn = params.getFirst("Arn");
        if (arn == null && (type == null || typeName == null)) {
            return xmlError("ValidationError", "Specify Type and TypeName, or Arn.", 400);
        }

        CfnResourceSchemas.Schema routingRule = CfnResourceSchemas.routingRule();
        String typeArn = Arn.of("cloudformation", region, "",
                "type/resource/" + routingRule.typeName().replace("::", "-")).toString();
        boolean matches = arn == null
                ? "RESOURCE".equals(type) && routingRule.typeName().equals(typeName)
                : typeArn.equals(arn);
        if (!matches || params.containsKey("VersionId") || params.containsKey("PublisherId")
                || params.containsKey("PublicVersionNumber")) {
            String identifier = arn == null ? typeName : arn;
            return xmlError("TypeNotFoundException", "The type '" + identifier + "' cannot be found.", 404);
        }

        String xml = new XmlBuilder()
                .start("DescribeTypeResponse", CF_NS)
                .start("DescribeTypeResult")
                .elem("Arn", typeArn)
                .elem("Type", "RESOURCE")
                .elem("TypeName", routingRule.typeName())
                .elem("IsDefaultVersion", "true")
                .elem("Description", routingRule.description())
                .elem("SourceUrl", routingRule.sourceUrl())
                .elem("Schema", routingRule.json())
                .elem("ProvisioningType", "FULLY_MUTABLE")
                .elem("DeprecatedStatus", "LIVE")
                .elem("Visibility", "PUBLIC")
                .end("DescribeTypeResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("DescribeTypeResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── DescribeStacks ────────────────────────────────────────────────────────

    private Response describeStacks(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        try {
            List<Stack> stacks = cfnService.describeStacks(stackName, region);
            XmlBuilder xml = new XmlBuilder()
                    .start("DescribeStacksResponse", CF_NS)
                    .start("DescribeStacksResult")
                    .start("Stacks");
            for (Stack s : stacks) {
                xml.raw(stackToXml(s));
            }
            xml.end("Stacks").end("DescribeStacksResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("DescribeStacksResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── CreateStack ───────────────────────────────────────────────────────────

    private Response createStack(MultivaluedMap<String, String> params, String region) {
        String roleArn = params.getFirst("RoleARN");
        String stackName = params.getFirst("StackName");
        String templateBody = params.getFirst("TemplateBody");
        String templateUrl = params.getFirst("TemplateURL");
        Map<String, String> parameters = extractParameters(params);
        List<String> capabilities = extractList(params, "Capabilities.member.");
        List<String> resourceTypes = resourceTypes(params);
        Map<String, String> tags = extractTags(params);
        String stackPolicy = cfnService.resolveStackPolicy(params.getFirst("StackPolicyBody"),
                params.getFirst("StackPolicyURL"), " to be applied after stack creation");

        boolean terminationProtection = Boolean.parseBoolean(params.getFirst("EnableTerminationProtection"));
        String onFailure = onFailure(params.getFirst("OnFailure"), params.getFirst("DisableRollback"));
        ChangeSet initial = cfnService.createChangeSetForCreateStack(stackName, "initial-create",
                templateBody, templateUrl, parameters, capabilities, resourceTypes, tags, region,
                terminationProtection, stackPolicy);
        cfnService.recordDelegatedRoleBoundary(initial.getStackId(), region, delegatedRoleBoundary());
        cfnService.recordOnFailure(initial.getStackId(), region, onFailure);
        cfnService.recordChangeSetRole(initial, region, roleArn);
        try {
            cfnService.executeChangeSetWithToken(initial.getStackId(), initial.getChangeSetId(), region,
                    params.getFirst("ClientRequestToken"), callerPrincipal(), false);
        } catch (AwsException e) {
            if (terminationProtection) {
                cfnService.clearProtectionAfterRejectedCreate(stackName, initial, region);
            }
            throw e;
        }

        String xml = new XmlBuilder()
                .start("CreateStackResponse", CF_NS)
                .start("CreateStackResult")
                .elem("StackId", initial.getStackId())
                .end("CreateStackResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("CreateStackResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    /** The request's {@code OnFailure}, with {@code DisableRollback=true} read as {@code DO_NOTHING}. */
    private static String onFailure(String onFailure, String disableRollback) {
        if (onFailure == null) {
            return Boolean.parseBoolean(disableRollback) ? "DO_NOTHING" : null;
        }
        if (disableRollback != null) {
            throw new AwsException("ValidationError",
                    "You can specify either DisableRollback or OnFailure, but not both.", 400);
        }
        if (!ON_FAILURE_VALUES.contains(onFailure)) {
            throw SmithyValidationErrors.validationError(
                    SmithyValidationErrors.notInEnum(onFailure, "onFailure", ON_FAILURE_VALUES));
        }
        return onFailure;
    }

    /** An optional boolean, false when absent; a value that is not a boolean is refused, not read as false. */
    private static boolean booleanParam(MultivaluedMap<String, String> params, String name) {
        String value = params.getFirst(name);
        return value != null && AwsQueryBooleans.parse(value);
    }

    // ── UpdateStack ───────────────────────────────────────────────────────────

    private Response updateStack(MultivaluedMap<String, String> params, String region) {
        String roleArn = params.getFirst("RoleARN");
        String stackName = params.getFirst("StackName");
        String templateBody = params.getFirst("TemplateBody");
        String templateUrl = params.getFirst("TemplateURL");
        boolean usePreviousTemplate = Boolean.parseBoolean(params.getFirst("UsePreviousTemplate"));
        cfnService.validateTemplateSource(templateBody, templateUrl, usePreviousTemplate);
        Map<String, String> parameters =
                extractParameters(params, cfnService.currentParameters(stackName, region));
        List<String> capabilities = extractList(params, "Capabilities.member.");
        List<String> resourceTypes = resourceTypes(params);
        Map<String, String> tags = extractTags(params);
        String stackPolicy = cfnService.resolveStackPolicy(params.getFirst("StackPolicyBody"),
                params.getFirst("StackPolicyURL"), " to be applied after stack update");

        boolean disableRollback = booleanParam(params, "DisableRollback");
        cfnService.requireDisableRollbackWhenPaused(stackName, region, disableRollback);

        String changeSetName = "update-" + UUID.randomUUID().toString().substring(0, 8);
        ChangeSet cs = usePreviousTemplate
                ? cfnService.createChangeSetFromPreviousTemplate(stackName, changeSetName,
                        parameters, capabilities, resourceTypes, tags, region, stackPolicy)
                : cfnService.createChangeSetForUpdateStack(stackName, changeSetName,
                        templateBody, templateUrl, parameters, capabilities, resourceTypes, tags, region, stackPolicy);
        // An update that submits what the stack already has is refused, and leaves no change set
        // behind, as UpdateStack does on AWS.
        if (CloudFormationService.NO_CHANGES_REASON.equals(cs.getStatusReason())) {
            cfnService.deleteChangeSet(stackName, cs.getChangeSetName(), region);
            return xmlError("ValidationError", "No updates are to be performed.", 400);
        }
        // An update is managing the stack's roles, which the guide caps the same way as creating
        // them, so the cap this caller's delegation registers travels with the stack from here too.
        cfnService.recordDelegatedRoleBoundary(cs.getStackId(), region, delegatedRoleBoundary());
        cfnService.recordChangeSetRole(cs, region, roleArn);
        cfnService.executeChangeSetWithToken(cs.getStackId(), cs.getChangeSetId(), region,
                params.getFirst("ClientRequestToken"), callerPrincipal(), disableRollback);

        String xml = new XmlBuilder()
                .start("UpdateStackResponse", CF_NS)
                .start("UpdateStackResult")
                .elem("StackId", cs.getStackId())
                .end("UpdateStackResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("UpdateStackResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── DeleteStack ───────────────────────────────────────────────────────────

    private Response deleteStack(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        List<String> retainResources = extractList(params, "RetainResources.member.");
        try {
            cfnService.deleteStackForRequest(stackName, retainResources, region, params.getFirst("ClientRequestToken"),
                    params.getFirst("RoleARN"));
            String xml = new XmlBuilder()
                    .start("DeleteStackResponse", CF_NS)
                    .raw(AwsQueryResponse.responseMetadata())
                    .end("DeleteStackResponse")
                    .build();
            return Response.ok(xml).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── ContinueUpdateRollback ───────────────────────────────────────────────

    private Response continueUpdateRollback(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        List<String> resourcesToSkip = extractList(params, "ResourcesToSkip.member.");
        boolean forceRollback = Boolean.parseBoolean(params.getFirst("ForceRollback"));
        // ClientRequestToken goes on the status events the operation sends; a repeated one is not
        // refused, as Floci does not deduplicate retried requests.
        try {
            cfnService.continueUpdateRollback(stackName, resourcesToSkip, forceRollback, region,
                    params.getFirst("ClientRequestToken"), params.getFirst("RoleARN"));
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
        String xml = new XmlBuilder()
                .start("ContinueUpdateRollbackResponse", CF_NS)
                .raw("<ContinueUpdateRollbackResult/>")
                .raw(AwsQueryResponse.responseMetadata())
                .end("ContinueUpdateRollbackResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── RollbackStack ─────────────────────────────────────────────────────────

    private Response rollbackStack(MultivaluedMap<String, String> params, String region) {
        String stackId;
        try {
            stackId = cfnService.rollbackStack(params.getFirst("StackName"),
                    booleanParam(params, "RetainExceptOnCreate"), region, params.getFirst("ClientRequestToken"),
                    params.getFirst("RoleARN"));
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
        String xml = new XmlBuilder()
                .start("RollbackStackResponse", CF_NS)
                .start("RollbackStackResult")
                .elem("StackId", stackId)
                .end("RollbackStackResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("RollbackStackResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── UpdateTerminationProtection ─────────────────────────────────────────────

    private Response updateTerminationProtection(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        boolean enabled = Boolean.parseBoolean(params.getFirst("EnableTerminationProtection"));
        try {
            Stack stack = cfnService.updateTerminationProtection(stackName, enabled, region);
            String xml = new XmlBuilder()
                    .start("UpdateTerminationProtectionResponse", CF_NS)
                    .start("UpdateTerminationProtectionResult")
                    .elem("StackId", stack.getStackId())
                    .end("UpdateTerminationProtectionResult")
                    .raw(AwsQueryResponse.responseMetadata())
                    .end("UpdateTerminationProtectionResponse")
                    .build();
            return Response.ok(xml).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── SetStackPolicy / GetStackPolicy ─────────────────────────────────────────

    private Response setStackPolicy(MultivaluedMap<String, String> params, String region) {
        try {
            cfnService.setStackPolicy(params.getFirst("StackName"), params.getFirst("StackPolicyBody"),
                    params.getFirst("StackPolicyURL"), region);
            return Response.ok(emptyResult("SetStackPolicyResponse")).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response getStackPolicy(MultivaluedMap<String, String> params, String region) {
        try {
            String policy = cfnService.getStackPolicy(params.getFirst("StackName"), region);
            String xml = new XmlBuilder()
                    .start("GetStackPolicyResponse", CF_NS)
                    .start("GetStackPolicyResult")
                    .elem("StackPolicyBody", policy)
                    .end("GetStackPolicyResult")
                    .raw(AwsQueryResponse.responseMetadata())
                    .end("GetStackPolicyResponse")
                    .build();
            return Response.ok(xml).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── CreateChangeSet ───────────────────────────────────────────────────────

    private Response createChangeSet(MultivaluedMap<String, String> params, String region) {
        String roleArn = params.getFirst("RoleARN");
        String stackName = params.getFirst("StackName");
        String changeSetName = params.getFirst("ChangeSetName");
        String changeSetType = params.getFirst("ChangeSetType");
        String templateBody = params.getFirst("TemplateBody");
        String templateUrl = params.getFirst("TemplateURL");
        boolean usePreviousTemplate = Boolean.parseBoolean(params.getFirst("UsePreviousTemplate"));
        if (usePreviousTemplate && "CREATE".equalsIgnoreCase(changeSetType)) {
            throw new AwsException("ValidationError",
                    "UsePreviousTemplate cannot be specified for a CREATE change set", 400);
        }
        cfnService.validateTemplateSource(templateBody, templateUrl, usePreviousTemplate);
        Map<String, String> parameters =
                extractParameters(params, cfnService.currentParameters(stackName, region));
        List<String> capabilities = extractList(params, "Capabilities.member.");
        List<String> resourceTypes = resourceTypes(params);
        Map<String, String> tags = extractTags(params);

        // The CreateChangeSet operation, unlike the change sets CreateStack/UpdateStack build
        // internally, may attach a CREATE change set to a stack still in REVIEW_IN_PROGRESS.
        ChangeSet cs = usePreviousTemplate
                ? cfnService.createChangeSetForRequestUsingPreviousTemplate(stackName, changeSetName,
                        parameters, capabilities, resourceTypes, tags, region)
                : cfnService.createChangeSetForRequest(stackName, changeSetName, changeSetType,
                        templateBody, templateUrl, parameters, capabilities, resourceTypes, tags, region);
        cfnService.recordChangeSetRole(cs, region, roleArn);

        String xml = new XmlBuilder()
                .start("CreateChangeSetResponse", CF_NS)
                .start("CreateChangeSetResult")
                .elem("Id", cs.getChangeSetId())
                .elem("StackId", cs.getStackId())
                .end("CreateChangeSetResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("CreateChangeSetResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── DescribeChangeSet ─────────────────────────────────────────────────────

    private Response describeChangeSet(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        String changeSetName = params.getFirst("ChangeSetName");
        try {
            ChangeSet cs = cfnService.describeChangeSet(stackName, changeSetName, region);
            List<CloudFormationService.ResourceChange> changes = cfnService.computeChangeSetChanges(cs, region);
            XmlBuilder xml = new XmlBuilder()
                    .start("DescribeChangeSetResponse", CF_NS)
                    .start("DescribeChangeSetResult")
                    .elem("ChangeSetId", cs.getChangeSetId())
                    .elem("ChangeSetName", cs.getChangeSetName())
                    .elem("StackId", cs.getStackId())
                    .elem("StackName", cs.getStackName())
                    .elem("Status", cs.getStatus())
                    .elem("ExecutionStatus", cs.getExecutionStatus())
                    .elem("StatusReason", cs.getStatusReason())
                    .start("Changes");
            for (CloudFormationService.ResourceChange change : changes) {
                xml.start("member")
                   .elem("Type", "Resource")
                   .start("ResourceChange")
                   .elem("Action", change.action())
                   .elem("LogicalResourceId", change.logicalResourceId())
                   .elem("PhysicalResourceId", change.physicalResourceId())
                   .elem("ResourceType", change.resourceType())
                   .elem("Replacement", change.replacement())
                   .raw(scopeAndDetails(change))
                   .end("ResourceChange")
                   .end("member");
            }
            xml.end("Changes")
               .elem("CreationTime", ISO.format(cs.getCreationTime()))
               .end("DescribeChangeSetResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("DescribeChangeSetResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private static String scopeAndDetails(CloudFormationService.ResourceChange change) {
        XmlBuilder xml = new XmlBuilder();
        if (change.scope().isEmpty()) {
            xml.raw("<Scope/>");
        } else {
            xml.start("Scope");
            change.scope().forEach(attribute -> xml.elem("member", attribute));
            xml.end("Scope");
        }
        if (change.details().isEmpty()) {
            return xml.raw("<Details/>").build();
        }
        xml.start("Details");
        for (CloudFormationService.ChangeDetail detail : change.details()) {
            xml.start("member")
               .start("Target")
               .elem("Attribute", detail.attribute())
               .elem("Name", detail.name())
               .elem("RequiresRecreation", detail.requiresRecreation())
               .end("Target")
               .elem("Evaluation", detail.evaluation())
               .elem("ChangeSource", detail.changeSource())
               .elem("CausingEntity", detail.causingEntity())
               .end("member");
        }
        return xml.end("Details").build();
    }

    // ── ExecuteChangeSet ──────────────────────────────────────────────────────

    private Response executeChangeSet(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        String changeSetName = params.getFirst("ChangeSetName");
        try {
            cfnService.executeChangeSetForRequest(stackName, changeSetName, region,
                    params.getFirst("ClientRequestToken"), callerPrincipal(),
                    booleanParam(params, "DisableRollback"));
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
        String xml = new XmlBuilder()
                .start("ExecuteChangeSetResponse", CF_NS)
                .raw("<ExecuteChangeSetResult/>")
                .raw(AwsQueryResponse.responseMetadata())
                .end("ExecuteChangeSetResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── DeleteChangeSet ───────────────────────────────────────────────────────

    private Response deleteChangeSet(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        String changeSetName = params.getFirst("ChangeSetName");
        try {
            cfnService.deleteChangeSet(stackName, changeSetName, region);
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
        String xml = new XmlBuilder()
                .start("DeleteChangeSetResponse", CF_NS)
                .raw("<DeleteChangeSetResult/>")
                .raw(AwsQueryResponse.responseMetadata())
                .end("DeleteChangeSetResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── ListChangeSets ────────────────────────────────────────────────────────

    private Response listChangeSets(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        XmlBuilder xml = new XmlBuilder()
                .start("ListChangeSetsResponse", CF_NS)
                .start("ListChangeSetsResult")
                .start("Summaries");
        try {
            List<Stack> stacks = cfnService.describeStacks(stackName, region);
            if (!stacks.isEmpty()) {
                for (ChangeSet cs : stacks.get(0).changeSetsSnapshot().values()) {
                    xml.start("member")
                       .elem("ChangeSetName", cs.getChangeSetName())
                       .elem("ChangeSetId", cs.getChangeSetId())
                       .elem("Status", cs.getStatus())
                       .elem("ExecutionStatus", cs.getExecutionStatus())
                       .end("member");
                }
            }
        } catch (Exception e) {
            LOG.debugv("Stack not found for listChangeSets: {0}", e.getMessage());
        }
        xml.end("Summaries").end("ListChangeSetsResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("ListChangeSetsResponse");
        return Response.ok(xml.build()).type("text/xml").build();
    }

    // ── DescribeStackEvents ───────────────────────────────────────────────────

    private Response describeStackEvents(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        try {
            List<StackEvent> events = cfnService.describeStackEvents(stackName, region);
            XmlBuilder xml = new XmlBuilder()
                    .start("DescribeStackEventsResponse", CF_NS)
                    .start("DescribeStackEventsResult")
                    .start("StackEvents");
            for (StackEvent e : events) {
                xml.start("member")
                   .elem("EventId", e.getEventId())
                   .elem("StackId", e.getStackId())
                   .elem("StackName", e.getStackName())
                   .elem("LogicalResourceId", e.getLogicalResourceId())
                   .elem("PhysicalResourceId", e.getPhysicalResourceId())
                   .elem("ResourceType", e.getResourceType())
                   .elem("ResourceStatus", e.getResourceStatus())
                   .elem("ResourceStatusReason", e.getResourceStatusReason())
                   .elem("ClientRequestToken", e.getClientRequestToken())
                   .elem("Timestamp", ISO.format(e.getTimestamp()))
                   .end("member");
            }
            xml.end("StackEvents").end("DescribeStackEventsResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("DescribeStackEventsResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── DescribeStackResources ────────────────────────────────────────────────

    private Response describeStackResources(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        try {
            CloudFormationService.StackResourcesView view = cfnService.describeStackResourcesView(stackName,
                    params.getFirst("LogicalResourceId"), params.getFirst("PhysicalResourceId"), region);
            // The view carries the stack's own name and id, not what the caller passed: that may
            // be an ARN, or absent entirely when the call named only a PhysicalResourceId.
            return stackResourcesXml(view);
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response listStackResources(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        try {
            List<StackResource> resources = cfnService.describeStackResources(stackName, region);
            XmlBuilder xml = new XmlBuilder()
                    .start("ListStackResourcesResponse", CF_NS)
                    .start("ListStackResourcesResult")
                    .start("StackResourceSummaries");
            for (StackResource r : resources) {
                xml.start("member")
                   .elem("LogicalResourceId", r.getLogicalId())
                   .elem("PhysicalResourceId", r.getPhysicalId())
                   .elem("ResourceType", r.getResourceType())
                   .elem("ResourceStatus", r.getStatus())
                   .elem("LastUpdatedTimestamp", ISO.format(r.getTimestamp()))
                   .end("member");
            }
            xml.end("StackResourceSummaries").end("ListStackResourcesResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("ListStackResourcesResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response describeStackResource(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        String logicalId = params.getFirst("LogicalResourceId");
        List<String> missing = new ArrayList<>();
        if (stackName == null) {
            missing.add(SmithyValidationErrors.notNull("stackName"));
        }
        if (logicalId == null) {
            missing.add(SmithyValidationErrors.notNull("logicalResourceId"));
        }
        if (!missing.isEmpty()) {
            return xmlError("ValidationError", SmithyValidationErrors.message(missing), 400);
        }
        try {
            CloudFormationService.StackResourcesView view =
                    cfnService.describeStackResourceView(stackName, region);
            StackResource res = view.resources().stream()
                    .filter(r -> logicalId.equals(r.getLogicalId()))
                    .findFirst()
                    .orElseThrow(() -> new AwsException("ValidationError",
                            "Resource " + logicalId + " does not exist for stack " + stackName, 400));
            String xml = new XmlBuilder()
                    .start("DescribeStackResourceResponse", CF_NS)
                    .start("DescribeStackResourceResult")
                    .start("StackResourceDetail")
                    .elem("StackName", view.stackName())
                    .elem("StackId", view.stackId())
                    .elem("LogicalResourceId", res.getLogicalId())
                    .elem("PhysicalResourceId", res.getPhysicalId())
                    .elem("ResourceType", res.getResourceType())
                    .elem("ResourceStatus", res.getStatus())
                    .elem("ResourceStatusReason", res.getStatusReason())
                    .elem("LastUpdatedTimestamp", ISO.format(res.getTimestamp()))
                    .end("StackResourceDetail")
                    .end("DescribeStackResourceResult")
                    .raw(AwsQueryResponse.responseMetadata())
                    .end("DescribeStackResourceResponse")
                    .build();
            return Response.ok(xml).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── GetTemplate ───────────────────────────────────────────────────────────

    private Response getTemplate(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        String changeSetName = params.getFirst("ChangeSetName");
        String templateStage = params.getFirst("TemplateStage");
        try {
            CloudFormationService.StagedTemplate template =
                    cfnService.getTemplate(stackName, changeSetName, templateStage, region);
            XmlBuilder xml = new XmlBuilder()
                    .start("GetTemplateResponse", CF_NS)
                    .start("GetTemplateResult")
                    .elem("TemplateBody", template.body());

            xml.start("StagesAvailable");
            for (String stage : template.stagesAvailable()) {
                xml.elem("member", stage);
            }
            xml.end("StagesAvailable");

            xml.end("GetTemplateResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("GetTemplateResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── GetTemplateSummary ────────────────────────────────────────────────────

    private Response getTemplateSummary(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        String templateBody = params.getFirst("TemplateBody");
        String templateUrl = params.getFirst("TemplateURL");
        try {
            TemplateSummary summary = cfnService.getTemplateSummary(stackName, templateBody, templateUrl, region);

            XmlBuilder xml = new XmlBuilder()
                    .start("GetTemplateSummaryResponse", CF_NS)
                    .start("GetTemplateSummaryResult");

            xml.start("ResourceTypes");
            for (String type : summary.resourceTypes()) {
                xml.elem("member", type);
            }
            xml.end("ResourceTypes");

            xml.elem("Version", summary.version());
            xml.elem("Description", summary.description());

            xml.start("Parameters");
            for (TemplateSummary.ParameterDeclaration p : summary.parameters()) {
                xml.start("member")
                   .elem("ParameterKey", p.parameterKey())
                   .elem("DefaultValue", p.defaultValue())
                   .elem("NoEcho", p.noEcho())
                   .elem("Description", p.description())
                   .elem("ParameterType", p.parameterType());
                xml.start("ParameterConstraints");
                if (!p.allowedValues().isEmpty()) {
                    xml.start("AllowedValues");
                    for (String allowedValue : p.allowedValues()) {
                        xml.elem("member", allowedValue);
                    }
                    xml.end("AllowedValues");
                }
                xml.end("ParameterConstraints");
                xml.end("member");
            }
            xml.end("Parameters");

            xml.start("Capabilities");
            for (String capability : summary.capabilities()) {
                xml.elem("member", capability);
            }
            xml.end("Capabilities");
            xml.elem("CapabilitiesReason", summary.capabilitiesReason());

            xml.start("DeclaredTransforms");
            for (String transform : summary.declaredTransforms()) {
                xml.elem("member", transform);
            }
            xml.end("DeclaredTransforms");

            xml.start("ResourceIdentifierSummaries").end("ResourceIdentifierSummaries");
            xml.elem("Metadata", summary.metadata());

            xml.end("GetTemplateSummaryResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("GetTemplateSummaryResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── ValidateTemplate ──────────────────────────────────────────────────────

    private Response validateTemplate(MultivaluedMap<String, String> params) {
        try {
            cfnService.validateTemplate(params.getFirst("TemplateBody"), params.getFirst("TemplateURL"));
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
        String xml = new XmlBuilder()
                .start("ValidateTemplateResponse", CF_NS)
                .start("ValidateTemplateResult")
                .raw("<Parameters/><Capabilities/><CapabilitiesReason/>")
                .end("ValidateTemplateResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("ValidateTemplateResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── ListStacks ────────────────────────────────────────────────────────────

    private Response listStacks(MultivaluedMap<String, String> params, String region) {
        List<String> statusFilter = extractList(params, "StackStatusFilter.member.");
        XmlBuilder xml = new XmlBuilder()
                .start("ListStacksResponse", CF_NS)
                .start("ListStacksResult")
                .start("StackSummaries");
        for (Stack s : cfnService.listStacks(region)) {
            String status = cfnService.reportedStackStatus(s);
            if (!statusFilter.isEmpty() && !statusFilter.contains(status)) {
                continue;
            }
            xml.start("member")
               .elem("StackId", s.getStackId())
               .elem("StackName", s.getStackName())
               .elem("StackStatus", status)
               .elem("CreationTime", ISO.format(s.getCreationTime()));
            if (s.getDeletionTime() != null) {
                xml.elem("DeletionTime", ISO.format(s.getDeletionTime()));
            }
            xml.end("member");
        }
        xml.end("StackSummaries").end("ListStacksResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("ListStacksResponse");
        return Response.ok(xml.build()).type("text/xml").build();
    }

    // ── ListExports ─────────────────────────────────────────────────────────

    private Response listExports(MultivaluedMap<String, String> params, String region) {
        Map<String, CloudFormationService.ExportEntry> exportEntries = cfnService.listExports(region);
        XmlBuilder xml = new XmlBuilder()
                .start("ListExportsResponse", CF_NS)
                .start("ListExportsResult")
                .start("Exports");
        for (CloudFormationService.ExportEntry entry : exportEntries.values()) {
            xml.start("member")
               .elem("ExportingStackId", entry.exportingStackId())
               .elem("Name", entry.name())
               .elem("Value", entry.value())
               .end("member");
        }
        xml.end("Exports").end("ListExportsResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("ListExportsResponse");
        return Response.ok(xml.build()).type("text/xml").build();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private String stackToXml(Stack s) {
        String status = cfnService.reportedStackStatus(s);
        String reason = "DELETE_IN_PROGRESS".equals(status) ? null : s.getStatusReason();
        XmlBuilder xml = new XmlBuilder().start("member")
                .elem("StackId", s.getStackId())
                .elem("StackName", s.getStackName())
                .elem("StackStatus", status)
                .elem("EnableTerminationProtection", String.valueOf(s.isEnableTerminationProtection()))
                .elem("DisableRollback",
                        String.valueOf(s.isRollbackDisabled() || "DO_NOTHING".equals(s.getOnFailure())))
                .elem("CreationTime", ISO.format(s.getCreationTime()));
        if (s.getLastUpdatedTime() != null) {
            xml.elem("LastUpdatedTime", ISO.format(s.getLastUpdatedTime()));
        }
        if (s.getDeletionTime() != null) {
            xml.elem("DeletionTime", ISO.format(s.getDeletionTime()));
        }
        if (reason != null) {
            xml.elem("StackStatusReason", reason);
        }
        if (s.getRoleArn() != null) {
            xml.elem("RoleARN", s.getRoleArn());
        }
        xml.start("Capabilities");
        for (String cap : s.getCapabilities()) {
            xml.elem("member", cap);
        }
        xml.end("Capabilities");
        xml.start("Parameters");
        s.parametersSnapshot().forEach((k, v) ->
                xml.start("member")
                   .elem("ParameterKey", k)
                   .elem("ParameterValue", v)
                   .end("member"));
        xml.end("Parameters");
        xml.start("Outputs");
        Map<String, String> outputExportNames = s.outputExportNamesSnapshot();
        s.outputsSnapshot().forEach((k, v) -> {
            xml.start("member")
               .elem("OutputKey", k)
               .elem("OutputValue", v);
            String exportName = outputExportNames.get(k);
            if (exportName != null) {
                xml.elem("ExportName", exportName);
            }
            xml.end("member");
        });
        xml.end("Outputs");
        xml.start("Tags");
        s.tagsSnapshot().forEach((k, v) ->
                xml.start("member")
                   .elem("Key", k)
                   .elem("Value", v)
                   .end("member"));
        xml.end("Tags");
        xml.end("member");
        return xml.build();
    }

    private Response stackResourcesXml(CloudFormationService.StackResourcesView view) {
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeStackResourcesResponse", CF_NS)
                .start("DescribeStackResourcesResult")
                .start("StackResources");
        for (StackResource r : view.resources()) {
            xml.start("member")
               .elem("StackName", view.stackName())
               .elem("StackId", view.stackId())
               .elem("LogicalResourceId", r.getLogicalId())
               .elem("PhysicalResourceId", r.getPhysicalId())
               .elem("ResourceType", r.getResourceType())
               .elem("ResourceStatus", r.getStatus())
               .elem("Timestamp", ISO.format(r.getTimestamp()))
               .end("member");
        }
        xml.end("StackResources").end("DescribeStackResourcesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeStackResourcesResponse");
        return Response.ok(xml.build()).type("text/xml").build();
    }

    private Map<String, String> extractParameters(MultivaluedMap<String, String> params) {
        return extractParameters(params, Map.of());
    }

    /**
     * @param previousParameters the stack's currently deployed parameters, consulted when a member
     *                           sets {@code UsePreviousValue=true} instead of a {@code ParameterValue}.
     *                           A member naming one that has no deployed value is left out: there is
     *                           no value to keep, so the template's Default applies, or none.
     */
    private Map<String, String> extractParameters(
            MultivaluedMap<String, String> params, Map<String, String> previousParameters) {
        Map<String, String> result = new HashMap<>();
        for (int i = 1; ; i++) {
            String key = params.getFirst("Parameters.member." + i + ".ParameterKey");
            if (key == null) {
                break;
            }
            String value;
            if (Boolean.parseBoolean(params.getFirst("Parameters.member." + i + ".UsePreviousValue"))) {
                value = previousParameters.get(key);
                if (value == null) {
                    continue;
                }
            } else {
                value = params.getFirst("Parameters.member." + i + ".ParameterValue");
            }
            result.put(key, value != null ? value : "");
        }
        return result;
    }

    private Map<String, String> extractTags(MultivaluedMap<String, String> params) {
        Map<String, String> result = new HashMap<>();
        int i = 1;
        while (true) {
            String key = params.getFirst("Tags.member." + i + ".Key");
            String value = params.getFirst("Tags.member." + i + ".Value");
            if (key == null) {
                break;
            }
            result.put(key, value != null ? value : "");
            i++;
        }
        boolean supplied = params.keySet().stream().anyMatch(name ->
                "Tags".equals(name) || "Tags.member".equals(name) || name.startsWith("Tags.member."));
        return supplied ? result : null;
    }

    /**
     * The resource types a create or update says it works with, {@code ResourceTypes}, read as every Query list is
     * ({@link AwsQueryLists}), so the stack is held to the same list IAM's {@code cloudformation:ResourceTypes} reads.
     */
    private static List<String> resourceTypes(MultivaluedMap<String, String> params) {
        return AwsQueryLists.values(params, "ResourceTypes", null);
    }

    private List<String> extractList(MultivaluedMap<String, String> params, String prefix) {
        List<String> result = new ArrayList<>();
        int i = 1;
        while (true) {
            String val = params.getFirst(prefix + i);
            if (val == null) {
                break;
            }
            result.add(val);
            i++;
        }
        return result;
    }

    private String emptyResult(String responseName) {
        return new XmlBuilder()
                .start(responseName, CF_NS)
                .raw(AwsQueryResponse.responseMetadata())
                .end(responseName)
                .build();
    }

    // ── StackSets ─────────────────────────────────────────────────────────────

    private Response describeOrganizationsAccess() {
        String xml = new XmlBuilder().start("DescribeOrganizationsAccessResponse", CF_NS)
                .start("DescribeOrganizationsAccessResult")
                .elem("Status", stackSetService.isOrganizationsAccessEnabled() ? "ENABLED" : "DISABLED")
                .end("DescribeOrganizationsAccessResult").raw(AwsQueryResponse.responseMetadata())
                .end("DescribeOrganizationsAccessResponse").build();
        return Response.ok(xml).type("text/xml").build();
    }

    private Response activateOrganizationsAccess() {
        try {
            stackSetService.activateOrganizationsAccess();
            String xml = new XmlBuilder().start("ActivateOrganizationsAccessResponse", CF_NS)
                    .start("ActivateOrganizationsAccessResult").end("ActivateOrganizationsAccessResult")
                    .raw(AwsQueryResponse.responseMetadata()).end("ActivateOrganizationsAccessResponse").build();
            return Response.ok(xml).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response listStackSetAutoDeploymentTargets(MultivaluedMap<String, String> params) {
        try {
            List<StackSetAutoDeploymentTarget> targets =
                    stackSetService.listStackSetAutoDeploymentTargets(params.getFirst("StackSetName"));
            XmlBuilder xml = new XmlBuilder().start("ListStackSetAutoDeploymentTargetsResponse", CF_NS)
                    .start("ListStackSetAutoDeploymentTargetsResult").start("Summaries");
            for (StackSetAutoDeploymentTarget target : targets) {
                xml.start("member").elem("OrganizationalUnitId", target.getOrganizationalUnitId()).start("Regions");
                for (String region : target.getRegions()) xml.elem("member", region);
                xml.end("Regions").end("member");
            }
            xml.end("Summaries").end("ListStackSetAutoDeploymentTargetsResult")
                    .raw(AwsQueryResponse.responseMetadata()).end("ListStackSetAutoDeploymentTargetsResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response createStackSet(MultivaluedMap<String, String> params) {
        try {
            StackSet ss = stackSetService.createStackSet(
                    params.getFirst("StackSetName"),
                    cfnService.resolveTemplateBody(params.getFirst("TemplateBody"), params.getFirst("TemplateURL")),
                    extractParameters(params),
                    extractList(params, "Capabilities.member."),
                    extractTags(params),
                    params.getFirst("Description"),
                    params.getFirst("PermissionModel"),
                    Boolean.parseBoolean(params.getFirst("AutoDeployment.Enabled")),
                    Boolean.parseBoolean(params.getFirst("AutoDeployment.RetainStacksOnAccountRemoval")),
                    Boolean.parseBoolean(params.getFirst("ManagedExecution.Active")));
            String xml = new XmlBuilder()
                    .start("CreateStackSetResponse", CF_NS)
                    .start("CreateStackSetResult")
                    .elem("StackSetId", ss.getStackSetId())
                    .end("CreateStackSetResult")
                    .raw(AwsQueryResponse.responseMetadata())
                    .end("CreateStackSetResponse")
                    .build();
            return Response.ok(xml).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response describeStackSet(MultivaluedMap<String, String> params, String region) {
        try {
            StackSet ss = stackSetService.describeStackSet(params.getFirst("StackSetName"));
            XmlBuilder xml = new XmlBuilder()
                    .start("DescribeStackSetResponse", CF_NS)
                    .start("DescribeStackSetResult")
                    .start("StackSet")
                    .elem("StackSetName", ss.getStackSetName())
                    .elem("StackSetId", ss.getStackSetId())
                    .elem("StackSetARN", stackSetService.stackSetArn(ss, region))
                    .elem("Status", ss.getStatus())
                    .elem("Description", ss.getDescription())
                    .elem("TemplateBody", ss.getTemplateBody())
                    .elem("PermissionModel", ss.getPermissionModel());
            if ("SERVICE_MANAGED".equals(ss.getPermissionModel())) {
                xml.start("AutoDeployment")
                        .elem("Enabled", Boolean.toString(ss.isAutoDeploymentEnabled()))
                        .elem("RetainStacksOnAccountRemoval", Boolean.toString(ss.isRetainStacksOnAccountRemoval()))
                        .end("AutoDeployment");
            }
            xml.start("ManagedExecution")
                    .elem("Active", Boolean.toString(ss.isManagedExecutionActive()))
                    .end("ManagedExecution");
            appendCapabilities(xml, ss.getCapabilities());
            appendParameters(xml, ss.getParameters());
            appendStackSetTags(xml, ss.getTags());
            if ("SERVICE_MANAGED".equals(ss.getPermissionModel())) {
                List<String> targets = stackSetService.organizationalUnitIds(ss.getStackSetName());
                if (!targets.isEmpty()) {
                    xml.start("OrganizationalUnitIds");
                    targets.forEach(target -> xml.elem("member", target));
                    xml.end("OrganizationalUnitIds");
                }
            }
            xml.end("StackSet").end("DescribeStackSetResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("DescribeStackSetResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response listStackSets() {
        XmlBuilder xml = new XmlBuilder()
                .start("ListStackSetsResponse", CF_NS)
                .start("ListStackSetsResult")
                .start("Summaries");
        for (StackSet ss : stackSetService.listStackSets()) {
            xml.start("member")
               .elem("StackSetName", ss.getStackSetName())
               .elem("StackSetId", ss.getStackSetId())
               .elem("Status", ss.getStatus())
               .elem("Description", ss.getDescription())
               .end("member");
        }
        xml.end("Summaries").end("ListStackSetsResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("ListStackSetsResponse");
        return Response.ok(xml.build()).type("text/xml").build();
    }

    private Response updateStackSet(MultivaluedMap<String, String> params) {
        try {
            String stackSetName = params.getFirst("StackSetName");
            StackSet current = stackSetService.describeStackSet(stackSetName);
            Map<String, String> previousParameters =
                    cfnService.parametersWithDefaults(current.getTemplateBody(), current.getParameters());
            StackSetOperation op = stackSetService.updateStackSet(
                    stackSetName,
                    cfnService.resolveTemplateBody(params.getFirst("TemplateBody"), params.getFirst("TemplateURL")),
                    extractParameters(params, previousParameters),
                    extractList(params, "Capabilities.member."),
                    extractTags(params),
                    params.getFirst("Description"),
                    params.getFirst("OperationId"),
                    params.containsKey("AutoDeployment.Enabled")
                            ? Boolean.parseBoolean(params.getFirst("AutoDeployment.Enabled")) : null,
                    params.containsKey("AutoDeployment.RetainStacksOnAccountRemoval")
                            ? Boolean.parseBoolean(params.getFirst("AutoDeployment.RetainStacksOnAccountRemoval")) : null,
                    params.containsKey("ManagedExecution.Active")
                            ? Boolean.parseBoolean(params.getFirst("ManagedExecution.Active")) : null);
            return operationResponse("UpdateStackSet", op.getOperationId());
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response deleteStackSet(MultivaluedMap<String, String> params) {
        try {
            stackSetService.deleteStackSet(params.getFirst("StackSetName"));
            return Response.ok(AwsQueryResponse.envelopeEmptyResult("DeleteStackSet", CF_NS)).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response createStackInstances(MultivaluedMap<String, String> params, String region) {
        try {
            StackSetOperation op = stackSetService.createStackInstances(
                    params.getFirst("StackSetName"),
                    extractList(params, "Accounts.member."),
                    resolveRegions(params, region),
                    extractList(params, "DeploymentTargets.OrganizationalUnitIds.member."),
                    params.getFirst("OperationId"));
            return operationResponse("CreateStackInstances", op.getOperationId());
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response listStackInstances(MultivaluedMap<String, String> params) {
        try {
            List<StackInstance> list = stackSetService.listStackInstances(
                    params.getFirst("StackSetName"),
                    params.getFirst("StackInstanceAccount"),
                    params.getFirst("StackInstanceRegion"));
            XmlBuilder xml = new XmlBuilder()
                    .start("ListStackInstancesResponse", CF_NS)
                    .start("ListStackInstancesResult")
                    .start("Summaries");
            for (StackInstance inst : list) {
                xml.start("member")
                   .elem("StackSetId", inst.getStackSetId())
                   .elem("Account", inst.getAccount())
                   .elem("Region", inst.getRegion())
                   .elem("OrganizationalUnitId", inst.getOrganizationalUnitId())
                   .elem("StackId", inst.getStackId())
                   .elem("Status", inst.getStatus())
                   .start("StackInstanceStatus")
                     .elem("DetailedStatus", inst.getDetailedStatus())
                   .end("StackInstanceStatus")
                   .elem("StatusReason", inst.getStatusReason())
                   .end("member");
            }
            xml.end("Summaries").end("ListStackInstancesResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("ListStackInstancesResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response describeStackInstance(MultivaluedMap<String, String> params) {
        try {
            StackInstance inst = stackSetService.describeStackInstance(
                    params.getFirst("StackSetName"),
                    params.getFirst("StackInstanceAccount"),
                    params.getFirst("StackInstanceRegion"));
            String xml = new XmlBuilder()
                    .start("DescribeStackInstanceResponse", CF_NS)
                    .start("DescribeStackInstanceResult")
                    .start("StackInstance")
                      .elem("StackSetId", inst.getStackSetId())
                      .elem("Account", inst.getAccount())
                      .elem("Region", inst.getRegion())
                      .elem("StackId", inst.getStackId())
                      .elem("Status", inst.getStatus())
                      .start("StackInstanceStatus")
                        .elem("DetailedStatus", inst.getDetailedStatus())
                      .end("StackInstanceStatus")
                      .elem("StatusReason", inst.getStatusReason())
                    .end("StackInstance")
                    .end("DescribeStackInstanceResult")
                    .raw(AwsQueryResponse.responseMetadata())
                    .end("DescribeStackInstanceResponse")
                    .build();
            return Response.ok(xml).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response deleteStackInstances(MultivaluedMap<String, String> params) {
        try {
            StackSetOperation op = stackSetService.deleteStackInstances(
                    params.getFirst("StackSetName"),
                    extractList(params, "Accounts.member."),
                    extractList(params, "Regions.member."),
                    extractList(params, "DeploymentTargets.OrganizationalUnitIds.member."),
                    Boolean.parseBoolean(params.getFirst("RetainStacks")));
            return operationResponse("DeleteStackInstances", op.getOperationId());
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response listStackSetOperations(MultivaluedMap<String, String> params) {
        try {
            List<StackSetOperation> ops = stackSetService.listStackSetOperations(params.getFirst("StackSetName"));
            XmlBuilder xml = new XmlBuilder()
                    .start("ListStackSetOperationsResponse", CF_NS)
                    .start("ListStackSetOperationsResult")
                    .start("Summaries");
            for (StackSetOperation op : ops) {
                xml.start("member")
                   .elem("OperationId", op.getOperationId())
                   .elem("Action", op.getAction())
                   .elem("Status", op.getStatus())
                   .elem("CreationTimestamp", ISO.format(op.getCreationTimestamp()));
                if (op.getEndTimestamp() != null) {
                    xml.elem("EndTimestamp", ISO.format(op.getEndTimestamp()));
                }
                xml.end("member");
            }
            xml.end("Summaries").end("ListStackSetOperationsResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("ListStackSetOperationsResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response describeStackSetOperation(MultivaluedMap<String, String> params) {
        try {
            StackSetOperation op = stackSetService.describeStackSetOperation(
                    params.getFirst("StackSetName"), params.getFirst("OperationId"));
            XmlBuilder xml = new XmlBuilder()
                    .start("DescribeStackSetOperationResponse", CF_NS)
                    .start("DescribeStackSetOperationResult")
                    .start("StackSetOperation")
                      .elem("OperationId", op.getOperationId())
                      .elem("Action", op.getAction())
                      .elem("Status", op.getStatus())
                      .elem("CreationTimestamp", ISO.format(op.getCreationTimestamp()));
            if (op.getEndTimestamp() != null) {
                xml.elem("EndTimestamp", ISO.format(op.getEndTimestamp()));
            }
            xml.end("StackSetOperation").end("DescribeStackSetOperationResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("DescribeStackSetOperationResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response operationResponse(String action, String operationId) {
        String xml = new XmlBuilder()
                .start(action + "Response", CF_NS)
                .start(action + "Result")
                .elem("OperationId", operationId)
                .end(action + "Result")
                .raw(AwsQueryResponse.responseMetadata())
                .end(action + "Response")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    /** Falls back to the request region when no explicit Regions are supplied. */
    private List<String> resolveRegions(MultivaluedMap<String, String> params, String region) {
        List<String> regions = extractList(params, "Regions.member.");
        return regions.isEmpty() ? List.of(region) : regions;
    }

    private void appendCapabilities(XmlBuilder xml, List<String> capabilities) {
        if (capabilities == null || capabilities.isEmpty()) {
            return;
        }
        xml.start("Capabilities");
        for (String c : capabilities) {
            xml.elem("member", c);
        }
        xml.end("Capabilities");
    }

    private void appendParameters(XmlBuilder xml, Map<String, String> parameters) {
        if (parameters == null || parameters.isEmpty()) {
            return;
        }
        xml.start("Parameters");
        for (Map.Entry<String, String> e : parameters.entrySet()) {
            xml.start("member")
               .elem("ParameterKey", e.getKey())
               .elem("ParameterValue", e.getValue())
               .end("member");
        }
        xml.end("Parameters");
    }

    private void appendStackSetTags(XmlBuilder xml, Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) {
            return;
        }
        xml.start("Tags");
        tags.forEach((key, value) -> xml.start("member")
                .elem("Key", key)
                .elem("Value", value)
                .end("member"));
        xml.end("Tags");
    }

    private Response xmlError(String code, String message, int status) {
        String xml = new XmlBuilder()
                .start("ErrorResponse", CF_NS)
                .start("Error")
                .elem("Type", "Sender")
                .elem("Code", code)
                .elem("Message", message)
                .end("Error")
                .raw(AwsQueryResponse.responseMetadata())
                .end("ErrorResponse")
                .build();
        return Response.status(status).entity(xml).type("text/xml").build();
    }
}
