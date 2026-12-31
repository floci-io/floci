package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codebuild.CodeBuildJsonHandler;
import io.floci.aws.services.codebuild.CodeBuildService;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** The CodeBuild CFN provisioner in isolation, with the handler mocked. */
class CodeBuildCfnProvisionerTest {

    private final CodeBuildJsonHandler handler = mock(CodeBuildJsonHandler.class);
    private final CodeBuildService codeBuild = mock(CodeBuildService.class);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CodeBuildCfnProvisioner provisioner =
            new CodeBuildCfnProvisioner(handler, codeBuild, mock(RegionResolver.class), mapper);

    private ProvisionContext ctx() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "cfn-stack");
    }

    @Test
    void projectPropertiesAreLoweredIncludingIrregularBuildspec() throws Exception {
        ObjectNode project = mapper.createObjectNode();
        project.putObject("project").put("arn",
                "arn:aws:codebuild:us-east-1:000000000000:project/installer");
        when(handler.handle(eq("CreateProject"), any(), eq("us-east-1"), eq("000000000000")))
                .thenReturn(Response.ok(project).build());

        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "installer");
        props.put("ServiceRole", "arn:aws:iam::000000000000:role/build");
        ObjectNode source = props.putObject("Source");
        source.put("Type", "CODEPIPELINE");
        source.put("BuildSpec", "version: 0.2");
        props.putObject("Artifacts").put("Type", "CODEPIPELINE");
        ObjectNode environment = props.putObject("Environment");
        environment.put("ComputeType", "BUILD_GENERAL1_MEDIUM");
        environment.put("Image", "aws/codebuild/standard:7.0");
        environment.putArray("EnvironmentVariables").addObject()
                .put("Name", "PREFIX").put("Value", "AWSAccelerator").put("Type", "PLAINTEXT");

        StackResource r = new StackResource();
        r.setLogicalId("Installer");
        r.setResourceType("AWS::CodeBuild::Project");
        r.setAttributes(new HashMap<>());
        provisioner.provision(r, props, ctx());

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(handler).handle(eq("CreateProject"), request.capture(), eq("us-east-1"), eq("000000000000"));
        JsonNode sent = request.getValue();
        assertEquals("installer", sent.path("name").asString());
        assertEquals("CODEPIPELINE", sent.path("source").path("type").asString());
        assertEquals("version: 0.2", sent.path("source").path("buildspec").asString());
        assertEquals("BUILD_GENERAL1_MEDIUM", sent.path("environment").path("computeType").asString());
        assertEquals("PREFIX", sent.path("environment").path("environmentVariables")
                .get(0).path("name").asString());

        assertEquals("installer", r.getPhysicalId());
        assertEquals("arn:aws:codebuild:us-east-1:000000000000:project/installer",
                r.getAttributes().get("Arn"));
    }

    @Test
    void existingPhysicalIdRoutesToUpdateProject() throws Exception {
        when(handler.handle(eq("UpdateProject"), any(), any(), any()))
                .thenReturn(Response.ok(mapper.createObjectNode()).build());
        StackResource r = new StackResource();
        r.setLogicalId("Installer");
        r.setResourceType("AWS::CodeBuild::Project");
        r.setAttributes(new HashMap<>());
        r.setPhysicalId("installer");

        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "installer");
        provisioner.provision(r, props, ctx());

        verify(handler).handle(eq("UpdateProject"), any(), eq("us-east-1"), eq("000000000000"));
    }

    @Test
    void mapEntityFromHandlerIsConvertedNotDropped() throws Exception {
        // The real handler returns Response.ok(Map.of(...)) — a Map/POJO entity, never a JsonNode —
        // so a plain instanceof check silently drops the project and falls back to the guessed ARN.
        Map<String, Object> project = new HashMap<>();
        project.put("arn", "arn:aws:codebuild:us-east-1:000000000000:project/from-handler");
        Map<String, Object> entity = Map.of("project", project);
        when(handler.handle(eq("CreateProject"), any(), eq("us-east-1"), eq("000000000000")))
                .thenReturn(Response.ok(entity).build());

        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "installer");
        StackResource r = new StackResource();
        r.setLogicalId("Installer");
        r.setResourceType("AWS::CodeBuild::Project");
        r.setAttributes(new HashMap<>());

        provisioner.provision(r, props, ctx());

        assertEquals("arn:aws:codebuild:us-east-1:000000000000:project/from-handler",
                r.getAttributes().get("Arn"));
    }

    @Test
    void aProjectWithoutTriggersOrVisibilityMakesNoFurtherCall() throws Exception {
        when(handler.handle(eq("CreateProject"), any(), any(), any()))
                .thenReturn(Response.ok(mapper.createObjectNode()).build());

        provisioner.provision(installer(), mapper.createObjectNode().put("Name", "installer"), ctx());

        verify(handler).handle(eq("CreateProject"), any(), any(), any());
        verifyNoMoreInteractions(handler);
    }

    @Test
    void triggersAndVisibilityAreAppliedToTheCreatedProject() throws Exception {
        when(handler.handle(any(), any(), any(), any()))
                .thenAnswer(inv -> Response.ok(mapper.createObjectNode()).build());
        ObjectNode props = mapper.createObjectNode().put("Name", "installer").put("Visibility", "PUBLIC_READ")
                .put("ResourceAccessRole", "arn:aws:iam::000000000000:role/public");
        ObjectNode triggers = props.putObject("Triggers").put("Webhook", "true").put("BuildType", "BUILD");
        triggers.putArray("FilterGroups").addArray().addObject().put("Type", "EVENT").put("Pattern", "PUSH")
                .put("ExcludeMatchedPattern", false);
        triggers.putObject("ScopeConfiguration").put("Name", "acme").put("Scope", "GITHUB_ORGANIZATION");
        triggers.putObject("PullRequestBuildPolicy").put("RequiresCommentApproval", "DISABLED");

        provisioner.provision(installer(), props, ctx());

        verify(handler).handle("CreateWebhook", mapper.readTree("""
                {"projectName":"installer","buildType":"BUILD",
                 "filterGroups":[[{"type":"EVENT","pattern":"PUSH","excludeMatchedPattern":false}]],
                 "scopeConfiguration":{"name":"acme","scope":"GITHUB_ORGANIZATION"},
                 "pullRequestBuildPolicy":{"requiresCommentApproval":"DISABLED"}}"""), "us-east-1", "000000000000");
        verify(handler).handle("UpdateProjectVisibility", mapper.readTree("""
                {"projectArn":"arn:aws:codebuild:us-east-1:000000000000:project/installer",
                 "projectVisibility":"PUBLIC_READ","resourceAccessRole":"arn:aws:iam::000000000000:role/public"}"""),
                "us-east-1", "000000000000");
    }

    @Test
    void aWebhookThatIsAsTheTemplateAsksIsLeftAlone() throws Exception {
        existingWebhook("""
                {"payloadUrl":"http://localhost/hook","manualCreation":true,"status":"ACTIVE",
                 "filterGroups":[[{"type":"EVENT","pattern":"PUSH"}]]}""");
        ObjectNode props = mapper.createObjectNode().put("Name", "installer");
        props.putObject("Triggers").put("Webhook", true).putArray("FilterGroups").addArray().addObject()
                .put("Type", "EVENT").put("Pattern", "PUSH");

        provisioner.provision(installed(), props, ctx());

        verify(handler).handle(eq("UpdateProject"), any(), any(), any());
        verifyNoMoreInteractions(handler);
    }

    @Test
    void webhookSettingsTheTemplateDroppedGoBackToTheirDefaults() throws Exception {
        existingWebhook("""
                {"payloadUrl":"http://localhost/hook","branchFilter":"main","buildType":"BUILD_BATCH",
                 "filterGroups":[[{"type":"EVENT","pattern":"PUSH"}]],
                 "pullRequestBuildPolicy":{"requiresCommentApproval":"DISABLED"}}""");
        ObjectNode props = mapper.createObjectNode().put("Name", "installer");
        props.putObject("Triggers").put("Webhook", true);

        provisioner.provision(installed(), props, ctx());

        verify(handler).handle("UpdateWebhook", mapper.readTree("""
                {"projectName":"installer","branchFilter":"","buildType":"BUILD","filterGroups":[],
                 "pullRequestBuildPolicy":{"requiresCommentApproval":"ALL_PULL_REQUESTS"}}"""),
                "us-east-1", "000000000000");
    }

    private void existingWebhook(String webhook) throws Exception {
        ObjectNode answer = mapper.createObjectNode();
        answer.putObject("project").set("webhook", mapper.readTree(webhook));
        when(handler.handle(any(), any(), any(), any())).thenAnswer(inv -> Response.ok(answer).build());
    }

    private static StackResource installed() {
        StackResource resource = installer();
        resource.setPhysicalId("installer");
        return resource;
    }

    private static StackResource installer() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Installer");
        resource.setResourceType("AWS::CodeBuild::Project");
        resource.setAttributes(new HashMap<>());
        return resource;
    }
}
