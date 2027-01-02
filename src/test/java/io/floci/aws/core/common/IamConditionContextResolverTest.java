package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.dynamodb.backend.DynamoDbItemAccess;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess;
import io.floci.aws.services.dynamodb.backend.NativeDynamoDbBackend;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.Ec2ContainerManager;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2StoredResourceArns;
import io.floci.aws.services.ec2.model.Image;
import io.floci.aws.services.ec2.model.KeyPair;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.TransitGatewayVpcAttachment;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VpcPeeringConnection;
import io.floci.aws.services.ec2.model.VpcPeeringConnectionVpcInfo;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.lambdaweb.LambdaWebService;
import io.floci.aws.services.lambdaweb.model.WebFunctionEndpoint;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.S3StoredResourceArns;
import io.floci.aws.testing.MockQueryRequests;
import io.floci.aws.testing.ParallelLocks;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class IamConditionContextResolverTest {

    private static final String INSTANCE = "arn:aws:ec2:us-east-1:123456789012:instance/i-0123456789abcdef0";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private DynamoDbService dynamoDbService;
    private Instance<DynamoDbFacade> dynamoDbFacadeInstance;
    private Ec2Service ec2Service;
    private S3Service s3Service;
    private IamService iamService;
    private LambdaWebService lambdaWebService;
    private RequestContext requestContext;
    private EmulatorConfig config;
    private IamConditionContextResolver resolver;
    private ResolvedServiceCatalog serviceCatalog;

    @Test
    void theOperationBotocoreDoesNotModelIsTheOneItsVendoredSourceNames() {
        assertEquals(Optional.of("ec2-instance-connect:OpenTunnel"),
                IamConditionContextResolver.parameterOperation("ec2-instance-connect"));
        assertTrue(IamConditionContextResolver.parameterOperation("sqs").isEmpty());
    }

    /**
     * MWAA's authorization check is the operation the MWAA user guide's CloudTrail records show, and the user's IAM
     * Identity Center groups go in the member whose key the guide says holds them.
     */
    @Test
    void anAuthorizationCheckIsTheOperationItsGuideNamesAndCarriesTheUsersGroupsInTheMemberItGivesThem() {
        assertEquals("airflow:CheckAuthorization", IamConditionContextResolver.authorizedOperation("airflow"));
        assertEquals("TeamNames", IamConditionContextResolver.identityCenterGroupsMember("airflow:CheckAuthorization"));
        assertThrows(IllegalStateException.class, () -> IamConditionContextResolver.authorizedOperation("sqs"));
        assertThrows(IllegalStateException.class,
                () -> IamConditionContextResolver.identityCenterGroupsMember("sqs:SendMessage"));
    }

    /**
     * A flat form's list, which the request condition key table spells with {@code *} for each value's number, is
     * read as a Query handler reads it: under the generic {@code member}, a name the table gives, or a bare number,
     * in the order of the numbers, past a gap too; a plain member is its one parameter.
     */
    @Test
    void aFormListIsReadAsAQueryHandlerReadsIt() {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("TransitiveTagKeys.member.3", "Cost");
        form.put("TransitiveTagKeys.member.1", "Project");
        form.put("TransitiveTagKeys.10", "Team");
        form.put("TransitiveTagKeysOther.member.2", "no");
        form.put("SubnetIds.SubnetIdentifier.1", "subnet-a");
        form.put("RoleSessionName", "s");
        assertEquals(List.of("Project", "Cost", "Team"),
                IamConditionContextResolver.formValues(form, "TransitiveTagKeys.member.*"));
        assertEquals(List.of("subnet-a"), IamConditionContextResolver.formValues(form, "SubnetIds.SubnetIdentifier.*"));
        assertEquals(List.of(), IamConditionContextResolver.formValues(form, "SubnetIds.member.*"));
        assertEquals(List.of("s"), IamConditionContextResolver.formValues(form, "RoleSessionName"));
        assertEquals(List.of(), IamConditionContextResolver.formValues(form, "ExternalId"));
    }

    /** A path through a list of structures is read in each of its members, in order, each list as above. */
    @Test
    void aFormPathThroughAListOfStructuresIsReadInEachMember() {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("Destinations.member.2.Destination.ToAddresses.member.1", "c@example.com");
        form.put("Destinations.member.1.Destination.ToAddresses.member.2", "b@example.com");
        form.put("Destinations.member.1.Destination.ToAddresses.member.1", "a@example.com");
        form.put("Destinations.member.1.Destination.CcAddresses.member.1", "cc@example.com");
        form.put("Destinations.member.3.ReplacementTags.member.1.Name", "n");
        assertEquals(List.of("a@example.com", "b@example.com", "c@example.com"), IamConditionContextResolver
                .formValues(form, "Destinations.member.*.Destination.ToAddresses.member.*"));
        assertEquals(List.of("cc@example.com"), IamConditionContextResolver
                .formValues(form, "Destinations.member.*.Destination.CcAddresses.member.*"));
        assertEquals(List.of(), IamConditionContextResolver
                .formValues(form, "Destinations.member.*.Destination.BccAddresses.member.*"));
    }

    /**
     * A v1 send's Query form gives ses:FromAddress and ses:FromDisplayName its Source's address and display name,
     * ses:Recipients every address of its Destination and ses:FeedbackAddress its ReturnPath's, as the AWS emulator
     * reads them; a TenantName or EndpointId member, v2's, gives none. A v2 send's JSON body gives its TenantName, its
     * EndpointId as ses:MultiRegionEndpointId, and the addresses of the members the SES API v2 reference gives as
     * them, its FromEmailAddress's, its Destination's and its FeedbackForwardingEmailAddress's, and no v1 member it
     * carries gives anything.
     */
    @Test
    void aSendIsReadForTheAddressesItsOwnApiCarries() {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("Action", "SendEmail");
        form.put("Source", "\"Me\" <me@example.com>");
        form.put("Destination.ToAddresses.member.1", "To <to@example.com>");
        form.put("Destination.BccAddresses.member.1", "bcc@example.com");
        form.put("ReturnPath", "bounce@example.com");
        form.put("TenantName", "t1");
        form.put("EndpointId", "abcdef12.g3h");
        assertEquals(Map.of("ses:FromAddress", List.of("me@example.com"), "ses:FromDisplayName", List.of("Me"),
                        "ses:Recipients", List.of("to@example.com", "bcc@example.com"),
                        "ses:FeedbackAddress", List.of("bounce@example.com")),
                resolver.requestConditions("ses:SendEmail", new SentRequest(null, form), "us-east-1",
                        "000000000000"));
        assertEquals(Map.of("ses:TenantName", List.of("t1"), "ses:MultiRegionEndpointId", List.of("abcdef12.g3h"),
                        "ses:FromAddress", List.of("me@example.com"), "ses:Recipients", List.of("to@example.com")),
                resolver.requestConditions("ses:SendEmail", SentRequest.json(json("""
                        {"FromEmailAddress":"me@example.com","Source":"Other <o@example.com>",
                         "ReturnPath":"b@example.com","Destination":{"ToAddresses":["to@example.com"]},
                         "TenantName":"t1","EndpointId":"abcdef12.g3h"}""")),
                "us-east-1", "000000000000"));
        assertEquals(Map.of("ses:FromAddress", List.of("me@example.com"), "ses:FromDisplayName", List.of("Me"),
                        "ses:Recipients", List.of("to@example.com", "cc@example.com", "bcc@example.com"),
                        "ses:FeedbackAddress", List.of("bounce@example.com")),
                resolver.requestConditions("ses:SendEmail", SentRequest.json(json("""
                        {"FromEmailAddress":"Me <me@example.com>","FeedbackForwardingEmailAddress":"bounce@example.com",
                         "Destination":{"ToAddresses":["to@example.com"],"CcAddresses":["Cc <cc@example.com>"],
                                        "BccAddresses":["bcc@example.com"]}}""")),
                "us-east-1", "000000000000"));
    }

    /** A bulk send's recipients are every destination's, each list read in order. */
    @Test
    void aBulkSendsRecipientsAreEveryDestinationsAddresses() {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("Source", "me@example.com");
        form.put("Destinations.member.1.Destination.ToAddresses.member.1", "a@example.com");
        form.put("Destinations.member.2.Destination.CcAddresses.member.1", "B <b@example.com>");
        assertEquals(List.of("a@example.com", "b@example.com"), resolver.requestConditions(
                "ses:SendBulkTemplatedEmail", new SentRequest(null, form), "us-east-1", "000000000000")
                .get("ses:Recipients"));
    }

    /**
     * A raw send naming no Source is read for its message's first From line, one naming no Destinations for every
     * address of its To, Cc and Bcc lines, and every one for its Return-Path; a Source or Destinations it names is read
     * alone, its message's lines aside, a display name included.
     */
    @Test
    void aRawSendIsReadForItsMessagesLinesWhereItsMembersGiveNone() {
        String message = "From: \"Header\" <header@example.com>\r\nFrom: other@example.com\r\n"
                + "To: a@example.com, B <b@example.com>\r\nCc: c@example.com\r\nTo: d@example.com\r\n"
                + "Return-Path: <bounce@example.com>\r\nSubject: s\r\n\r\nbody";
        Map<String, String> form = new LinkedHashMap<>();
        form.put("RawMessage.Data", Base64.getEncoder().encodeToString(message.getBytes(StandardCharsets.UTF_8)));
        assertEquals(Map.of("ses:FromAddress", List.of("header@example.com"),
                        "ses:FromDisplayName", List.of("Header"),
                        "ses:Recipients", List.of("a@example.com", "b@example.com", "d@example.com", "c@example.com"),
                        "ses:FeedbackAddress", List.of("bounce@example.com")),
                resolver.requestConditions("ses:SendRawEmail", new SentRequest(null, form), "us-east-1",
                        "000000000000"));
        form.put("Source", "me@example.com");
        form.put("Destinations.member.1", "x@example.com");
        assertEquals(Map.of("ses:FromAddress", List.of("me@example.com"),
                        "ses:Recipients", List.of("x@example.com"),
                        "ses:FeedbackAddress", List.of("bounce@example.com")),
                resolver.requestConditions("ses:SendRawEmail", new SentRequest(null, form), "us-east-1",
                        "000000000000"));
    }

    /**
     * A v2 raw send leaving its {@code FromEmailAddress} out is read for its message's first From line, and one
     * leaving its {@code Destination} out for every address of its To, Cc and Bcc lines, as a capture on AWS shows
     * such a send taking its sender and recipients from them; a member it gives is read alone, its message's lines
     * aside. No line stands in for its {@code FeedbackForwardingEmailAddress}.
     */
    @Test
    void aV2RawSendIsReadForItsMessagesLinesWhereItsMembersGiveNone() {
        String message = "From: \"Header\" <header@example.com>\r\nFrom: other@example.com\r\n"
                + "To: a@example.com, B <b@example.com>\r\nCc: c@example.com\r\n"
                + "Return-Path: <bounce@example.com>\r\nSubject: s\r\n\r\nbody";
        ObjectNode body = mapper.createObjectNode();
        body.putObject("Content").putObject("Raw").put("Data",
                Base64.getEncoder().encodeToString(message.getBytes(StandardCharsets.UTF_8)));
        Map<String, List<String>> read = resolver.requestConditions("ses:SendEmail", SentRequest.json(body),
                "us-east-1", "000000000000");
        assertEquals(List.of("header@example.com"), read.get("ses:FromAddress"));
        assertEquals(List.of("Header"), read.get("ses:FromDisplayName"));
        assertEquals(List.of("a@example.com", "b@example.com", "c@example.com"), read.get("ses:Recipients"));
        assertNull(read.get("ses:FeedbackAddress"));
        body.put("FromEmailAddress", "me@example.com");
        body.putObject("Destination").putArray("ToAddresses").add("x@example.com");
        read = resolver.requestConditions("ses:SendEmail", SentRequest.json(body), "us-east-1", "000000000000");
        assertEquals(List.of("me@example.com"), read.get("ses:FromAddress"));
        assertNull(read.get("ses:FromDisplayName"));
        assertEquals(List.of("x@example.com"), read.get("ses:Recipients"));
    }

    /**
     * What a create read through its targets makes besides them (CreateFlowLogs' flow log) holds none of their
     * tags or generated resource keys; the contexts the same once without them give one. An operation read
     * through no targets keeps its contexts as they are.
     */
    @Test
    void whatACreateMakesBesideItsTargetsHoldsNoneOfTheirTagsOrKeys() {
        Map<String, List<String>> request = Map.of("aws:RequestTag/env", List.of("prod"), "aws:TagKeys",
                List.of("env"));
        Map<String, List<String>> first = new HashMap<>(request);
        first.put("aws:ResourceTag/team", List.of("a"));
        first.put("ec2:ResourceTag/team", List.of("a"));
        first.put("ec2:Vpc", List.of("arn:aws:ec2:us-east-1:000000000000:vpc/vpc-one"));
        Map<String, List<String>> second = new HashMap<>(request);
        second.put("aws:ResourceTag/team", List.of("b"));
        second.put("ec2:NetworkInterfaceID", List.of("eni-two"));
        assertEquals(List.of(request),
                IamConditionContextResolver.withoutTargetKeys("ec2:CreateFlowLogs", List.of(first, second)));
        List<Map<String, List<String>>> untargeted = List.of(first);
        assertSame(untargeted, IamConditionContextResolver.withoutTargetKeys("ec2:CreateFleet", untargeted));
    }

    /** An ARN's resource type is the one of its namespace whose ARN format it fits. */
    @Test
    void anArnsResourceTypeIsTheOneWhoseFormatItFits() {
        assertEquals("replicationgroup", IamConditionContextResolver.resourceType("elasticache",
                "arn:aws:elasticache:us-east-1:111111111111:replicationgroup:cache-01"));
        assertEquals("serverlesscache", IamConditionContextResolver.resourceType("elasticache",
                "arn:aws:elasticache:us-east-1:111111111111:serverlesscache:cache-02"));
        assertEquals("cluster", IamConditionContextResolver.resourceType("memorydb",
                "arn:aws:memorydb:us-east-1:111111111111:cluster/cluster-01"));
        assertNull(IamConditionContextResolver.resourceType("elasticache", "arn:aws:sqs:us-east-1:111111111111:q"));
        assertNull(IamConditionContextResolver.resourceType(null, "arn:aws:sqs:us-east-1:111111111111:q"));
    }
    /**
     * A Bedrock inference request is checked with the guardrail it applies as AWS gives
     * {@code bedrock:GuardrailIdentifier}: its ARN, {@code :} and a numeric version, its ARN alone for the DRAFT
     * version, a guardrail named by its ID being the one of that ID in the caller's account and the request's Region,
     * read from InvokeModel's headers beside its service tier, and from Converse's {@code guardrailConfig},
     * beside its {@code serviceTier}'s type, which the table gives under Converse's own name though AWS authorizes
     * it as {@code bedrock:InvokeModel}. StartAsyncInvoke, authorized the same, carries neither, so InvokeModel's
     * headers are not read for it.
     */
    @Test
    void aBedrockGuardrailIsItsArnAndNumericVersionOrItsArnAloneForDraft() {
        String guardrail = "arn:aws:bedrock:us-east-1:000000000000:guardrail/gr1";
        ContainerRequestContext invoke = mock(ContainerRequestContext.class);
        when(invoke.getHeaderString("X-Amzn-Bedrock-GuardrailIdentifier")).thenReturn(guardrail);
        when(invoke.getHeaderString("X-Amzn-Bedrock-GuardrailVersion")).thenReturn("2");
        when(invoke.getHeaderString("X-Amzn-Bedrock-Service-Tier")).thenReturn("flex");
        assertEquals(Map.of("bedrock:GuardrailIdentifier", List.of(guardrail + ":2"),
                "bedrock:ServiceTier", List.of("flex")), resolver.resolve("bedrock", "bedrock:InvokeModel", invoke));
        when(invoke.getHeaderString("X-Amzn-Bedrock-GuardrailVersion")).thenReturn("DRAFT");
        assertEquals(List.of(guardrail),
                resolver.resolve("bedrock", "bedrock:InvokeModel", invoke).get("bedrock:GuardrailIdentifier"));
        // A guardrail named by its ID is the caller's guardrail of that ID, its ARN followed by the version as before.
        String callers = "arn:aws:bedrock:us-east-1:123456789012:guardrail/gr1";
        when(invoke.getHeaderString("X-Amzn-Bedrock-GuardrailIdentifier")).thenReturn("gr1");
        assertEquals(List.of(callers),
                resolver.resolve("bedrock", "bedrock:InvokeModel", invoke).get("bedrock:GuardrailIdentifier"));
        when(invoke.getHeaderString("X-Amzn-Bedrock-GuardrailVersion")).thenReturn("3");
        assertEquals(List.of(callers + ":3"),
                resolver.resolve("bedrock", "bedrock:InvokeModel", invoke).get("bedrock:GuardrailIdentifier"));
        // A malformed ARN, which Bedrock refuses rather than reading as an ID, names no guardrail of that ID.
        when(invoke.getHeaderString("X-Amzn-Bedrock-GuardrailIdentifier")).thenReturn("arn:aws:bedrock");
        assertFalse(resolver.resolve("bedrock", "bedrock:InvokeModel", invoke)
                .containsKey("bedrock:GuardrailIdentifier"));

        ContainerRequestContext converse = mock(ContainerRequestContext.class);
        when(converse.getProperty(IamEnforcementFilter.RESOLVED_OPERATION_PROPERTY)).thenReturn("bedrock:Converse");
        when(converse.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"guardrailConfig":{"guardrailIdentifier":"%s","guardrailVersion":"1"},
                 "serviceTier":{"type":"priority"}}""".formatted(guardrail)));
        when(converse.getHeaderString("X-Amzn-Bedrock-GuardrailIdentifier")).thenReturn(guardrail);
        when(converse.getHeaderString("X-Amzn-Bedrock-GuardrailVersion")).thenReturn("DRAFT");
        when(converse.getHeaderString("X-Amzn-Bedrock-Service-Tier")).thenReturn("flex");
        assertEquals(Map.of("bedrock:GuardrailIdentifier", List.of(guardrail + ":1"),
                        "bedrock:ServiceTier", List.of("priority")),
                resolver.resolve("bedrock", "bedrock:InvokeModel", converse));
        String byId = "{\"guardrailConfig\":{\"guardrailIdentifier\":\"gr1\",\"guardrailVersion\":\"DRAFT\"}}";
        when(converse.getProperty("floci.bufferedJsonBody")).thenReturn(json(byId));
        assertEquals(List.of(callers),
                resolver.resolve("bedrock", "bedrock:InvokeModel", converse).get("bedrock:GuardrailIdentifier"));
        // A request a service sends as the caller names the caller's guardrail.
        assertEquals(List.of("arn:aws:bedrock:us-east-1:222222222222:guardrail/gr1"), resolver.jsonRequestConditions(
                "bedrock:Converse", json(byId), "us-east-1", "222222222222").get("bedrock:GuardrailIdentifier"));

        ContainerRequestContext async = mock(ContainerRequestContext.class);
        when(async.getProperty(IamEnforcementFilter.RESOLVED_OPERATION_PROPERTY))
                .thenReturn("bedrock:StartAsyncInvoke");
        when(async.getHeaderString("X-Amzn-Bedrock-GuardrailIdentifier")).thenReturn(guardrail);
        when(async.getHeaderString("X-Amzn-Bedrock-GuardrailVersion")).thenReturn("DRAFT");
        when(async.getHeaderString("X-Amzn-Bedrock-Service-Tier")).thenReturn("flex");
        assertNull(resolver.resolve("bedrock", "bedrock:InvokeModel", async));
    }

    /**
     * Bedrock's control plane and agents read the keys the user guide and the reference give the request's members of
     * at those members' paths: {@code bedrock:DataRetentionMode} the mode PutAccountDataRetention sets and
     * CreateProject's {@code dataRetention.mode}, none where the request sets no mode, as the guide's example's
     * {@code Null} condition expects; {@code bedrock:TrustedAccessProgramOptIn} the {@code optIn} an enrollment
     * stores; and {@code bedrock:InlineAgentName} the {@code agentName} of the agent InvokeInlineAgent invokes, not a
     * collaborator's.
     */
    @Test
    void bedrockReadsTheRetentionModeTheOptInAndTheInlineAgentNameAtTheirPaths() throws Exception {
        assertEquals(Map.of("bedrock:DataRetentionMode", List.of("none")), resolver.resolve("bedrock",
                "bedrock:PutAccountDataRetention", webRequest("PUT", "/data-retention", "{\"mode\":\"none\"}")));
        assertEquals(Map.of("bedrock:DataRetentionMode", List.of("aws_review")), resolver.resolve("bedrock",
                "bedrock:CreateProject", webRequest("POST", "/projects",
                        "{\"name\":\"p\",\"dataRetention\":{\"mode\":\"aws_review\"}}")));
        Map<String, List<String>> unset = resolver.resolve("bedrock", "bedrock:UpdateProject",
                webRequest("POST", "/projects/proj_1", "{\"name\":\"renamed\"}"));
        assertTrue(unset == null || !unset.containsKey("bedrock:DataRetentionMode"), String.valueOf(unset));
        assertEquals(Map.of("bedrock:TrustedAccessProgramOptIn", List.of("enabled")), resolver.resolve("bedrock",
                "bedrock:PutTrustedAccessProgramAccountEnrollment", webRequest("PUT",
                        "/trusted-access-programs/openai-zdr/account-enrollment", "{\"optIn\":\"enabled\"}")));
        assertEquals(Map.of("bedrock:InlineAgentName", List.of("AgentName-123")), resolver.resolve("bedrock",
                "bedrock:InvokeInlineAgent", webRequest("POST", "/agents/s1",
                        "{\"agentName\":\"AgentName-123\",\"collaborators\":[{\"agentName\":\"helper\"}]}")));
    }

    /** A SageMaker Runtime invocation is checked with the model its target model header names. */
    @Test
    void aSageMakerInvocationIsCheckedWithTheTargetModelItsHeaderNames() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getHeaderString("X-Amzn-SageMaker-Target-Model")).thenReturn("company_a/model.tar.gz");
        assertEquals(Map.of("sagemaker:TargetModel", List.of("company_a/model.tar.gz")),
                resolver.resolve("sagemaker", "sagemaker:InvokeEndpoint", request));
        when(request.getHeaderString("X-Amzn-SageMaker-Target-Model")).thenReturn("");
        assertNull(resolver.resolve("sagemaker", "sagemaker:InvokeEndpoint", request));
    }

    @Test
    void eksRequestConditionsUseModeledPathsAndLeaveOmissionsAbsent() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"accessConfig":{"authenticationMode":"API","bootstrapClusterCreatorAdminPermissions":false},
                 "resourcesVpcConfig":{"endpointPrivateAccess":true,"endpointPublicAccess":false}}"""));
        Map<String, List<String>> create = resolver.resolve("eks", "eks:CreateCluster", request);
        assertEquals(Map.of("eks:authenticationMode", List.of("API"),
                "eks:bootstrapClusterCreatorAdminPermissions", List.of("false"),
                "eks:endpointPrivateAccess", List.of("true"), "eks:endpointPublicAccess", List.of("false")), create);
        Map<String, List<String>> update = resolver.resolve("eks", "eks:UpdateClusterConfig", request);
        assertEquals(3, update.size());
        assertFalse(update.containsKey("eks:bootstrapClusterCreatorAdminPermissions"));
        assertNull(resolver.resolve("eks", "eks:DescribeCluster", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"accessConfig":{"authenticationMode":null},"resourcesVpcConfig":{"endpointPrivateAccess":[]}}"""));
        assertNull(resolver.resolve("eks", "eks:CreateCluster", request));
        assertNull(resolver.resolve("eks", "eks:UpdateClusterConfig", request));
    }

    /**
     * The Service Authorization Reference gives {@code eks:kubeApiServerConfig}, {@code eks:kubeControllerManagerConfig}
     * and {@code eks:kubeSchedulerConfig} as "whether the kube-api-server configuration is present in the create /
     * update cluster request" and the like: each is true where the request has the configuration of the key's name,
     * and absent where it has none, or a null one.
     */
    @Test
    void eksClusterRequestIsCheckedWithTheControlPlaneConfigurationsItCarries() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"name":"prod","kubeApiServerConfig":{"eventTtl":"10m"},"kubeControllerManagerConfig":null}"""));
        for (String action : List.of("eks:CreateCluster", "eks:UpdateClusterConfig")) {
            Map<String, List<String>> context = resolver.resolve("eks", action, request);
            assertEquals(List.of("true"), context.get("eks:kubeApiServerConfig"), action);
            assertFalse(context.containsKey("eks:kubeControllerManagerConfig"), String.valueOf(context));
            assertFalse(context.containsKey("eks:kubeSchedulerConfig"), String.valueOf(context));
        }
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"name":"prod",\
                "kubeSchedulerConfig":{"nodeResourcesFit":{"scoringStrategy":{"type":"LeastAllocated"}}}}"""));
        for (String action : List.of("eks:CreateCluster", "eks:UpdateClusterConfig")) {
            assertEquals(Map.of("eks:kubeSchedulerConfig", List.of("true")), resolver.resolve("eks", action, request),
                    action);
        }
    }

    /**
     * ECS's keys whose members its documentation names: {@code ecs:enable-execute-command}, the ECS Exec page's
     * {@code --enable-execute-command} flag, as a string; {@code ecs:enable-ecs-managed-tags}, the
     * {@code enableECSManagedTags} the Service Authorization Reference's row names; and
     * {@code ecs:fargate-ephemeral-storage-kms-key}, the {@code fargateEphemeralStorageKmsKeyId} the page on Fargate
     * ephemeral storage names. A request carrying none of them, or a null one, gives none, but for a launch leaving
     * out ECS Exec, which has it off: botocore models RunTask's {@code enableExecuteCommand} as a boolean that is not
     * boxed, and UpdateService's as one that is, which keeps the service's value.
     */
    @Test
    @SuppressWarnings("unchecked")
    void ecsRequestIsCheckedWithTheMembersItsDocumentationNames() {
        // ECS's cluster key is looked up among the stored resources, of which there are none here.
        Instance<StoredResourceArns> stored = mock(Instance.class);
        when(stored.iterator()).thenAnswer(invocation -> List.<StoredResourceArns>of().iterator());
        IamConditionContextResolver resolver = new IamConditionContextResolver(mock(Instance.class),
                mock(Instance.class), mock(Instance.class), mock(Instance.class), mock(Instance.class), spellings(),
                stored, mock(Instance.class), requestContext, new RegionResolver("us-east-1", "123456789012"), config,
                null, serviceCatalog, Clock.systemUTC());
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"cluster":"prod","taskDefinition":"web","enableExecuteCommand":true,"enableECSManagedTags":false}"""));
        Map<String, List<String>> task = resolver.resolve("ecs", "ecs:RunTask", request);
        assertEquals(List.of("true"), task.get("ecs:enable-execute-command"));
        Map<String, List<String>> service = resolver.resolve("ecs", "ecs:CreateService", request);
        assertEquals(List.of("true"), service.get("ecs:enable-execute-command"));
        assertEquals(List.of("false"), service.get("ecs:enable-ecs-managed-tags"));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"clusterName":"prod","configuration":{"managedStorageConfiguration":\
                {"fargateEphemeralStorageKmsKeyId":"a1b2c3d4-5678-90ab-cdef-EXAMPLE11111"}}}"""));
        assertEquals(Map.of("ecs:fargate-ephemeral-storage-kms-key", List.of("a1b2c3d4-5678-90ab-cdef-EXAMPLE11111")),
                resolver.resolve("ecs", "ecs:CreateCluster", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"clusterName":"prod","configuration":{"managedStorageConfiguration":\
                {"fargateEphemeralStorageKmsKeyId":null}},"enableExecuteCommand":null}"""));
        assertNull(resolver.resolve("ecs", "ecs:CreateCluster", request));
        assertEquals(Map.of("ecs:enable-execute-command", List.of("false")),
                resolver.resolve("ecs", "ecs:RunTask", request));
        Map<String, List<String>> kept = resolver.resolve("ecs", "ecs:UpdateService", request);
        assertTrue(kept == null || !kept.containsKey("ecs:enable-execute-command"), String.valueOf(kept));
    }

    /**
     * The keys of an attestation document hold what the service's own reader gives of it, asked once for all of them;
     * one it refuses gives none.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aDocumentAServiceReadsItselfIsReadOnceForEveryKeyOfIt() throws Exception {
        CountingDocuments documents = new CountingDocuments();
        IamConditionContextResolver reading = new IamConditionContextResolver(mock(Instance.class),
                mock(Instance.class), mock(Instance.class), mock(Instance.class), mock(Instance.class),
                spellings(documents), mock(Instance.class), mock(Instance.class), requestContext,
                new RegionResolver("us-east-1", "123456789012"), config, null, serviceCatalog);
        String request = "{\"Recipient\":{\"AttestationDocument\":\"%s\"}}";

        assertEquals(Map.of("kms:RecipientAttestation:ImageSha384", List.of("aa"),
                        "kms:RecipientAttestation:PCR0", List.of("aa"), "kms:RecipientAttestation:PCR3", List.of("bb")),
                reading.resolve("kms", "kms:GenerateRandom", webRequest("POST", "/", request.formatted("signed"))));
        assertEquals(List.of("AttestationDocumentType:signed"), documents.read);
        assertNull(reading.resolve("kms", "kms:GenerateRandom",
                webRequest("POST", "/", request.formatted("{\\\"pcrs\\\":{\\\"0\\\":\\\"aa\\\"}}"))));
    }

    /**
     * A key naming a path of members reads the member at that path, and a key holding a variable is read once for
     * each entry or element its member steps through, under the name each fills the variable with: KMS's encryption
     * context by each pair's key, CodeBuild's secondary sources by each source's identifier. A blank key, an element
     * with no identifier or a null one, and an entry holding no value fill nothing; a blank value is a value. A later
     * element of a name replaces an earlier one, as CodeBuild's build takes the last environment variable of a name.
     * A key holding no variable read from the same member takes every name itself, a blank one, one holding no value
     * and one holding a JSON null included, as KMS keeps each pair: {@code kms:EncryptionContextKeys}, the key of each
     * pair. An Encrypt giving no algorithm uses {@code SYMMETRIC_DEFAULT}.
     */
    @Test
    void aPathKeyReadsItsMemberAndAVariableIsFilledByEachEntryOrElement() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"KeyId":"k","EncryptionContext":{"AppName":"ExampleApp","Stage":"prod","":"blank",
                 "Owner":" ","Nested":{"a":"b"},"Nulled":null}}"""));
        Map<String, List<String>> encrypt = resolver.resolve("kms", "kms:Encrypt", request);
        assertEquals(Map.of("kms:EncryptionContext:AppName", List.of("ExampleApp"),
                "kms:EncryptionContext:Stage", List.of("prod"), "kms:EncryptionContext:Owner", List.of(" "),
                "kms:EncryptionContextKeys", List.of("AppName", "Stage", "", "Owner", "Nested", "Nulled"),
                "kms:EncryptionAlgorithm", List.of("SYMMETRIC_DEFAULT")), encrypt);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"name":"p","vpcConfig":{"vpcId":"vpc-1"},
                 "environment":{"environmentVariables":[{"name":"MODE","value":"safe"},{"name":"MODE","value":"open"}]},
                 "secondarySources":[{"sourceIdentifier":"second","location":"bucket/a","insecureSsl":true},
                                     {"location":"bucket/b"},{"sourceIdentifier":null,"location":"bucket/c"}]}"""));
        Map<String, List<String>> project = resolver.resolve("codebuild", "codebuild:CreateProject", request);
        assertEquals(List.of("vpc-1"), project.get("codebuild:vpcConfig.vpcId"));
        assertEquals(List.of("bucket/a", "bucket/b", "bucket/c"), project.get("codebuild:secondarySources.location"));
        assertEquals(List.of("bucket/a"), project.get("codebuild:secondarySources/second.location"));
        assertEquals(List.of("true"), project.get("codebuild:secondarySources/second.insecureSsl"));
        assertEquals(List.of("open"), project.get("codebuild:environment.environmentVariables/MODE.value"));
        assertFalse(project.keySet().stream().anyMatch(key -> key.contains("${") || key.contains("/null.")),
                project.toString());
    }

    /**
     * A key holding a qualifier takes the version number or alias name each ARN its request names ends in, nothing for
     * an unqualified ARN or a map run's, and, for a request writing an alias, the alias's name as it is.
     */
    @Test
    void aQualifierKeyTakesTheVersionOrAliasTheRequestNames() {
        String machine = "arn:aws:states:us-east-1:111122223333:stateMachine:orders";
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json(
                "{\"stateMachineArn\":\"" + machine + ":7\"}"));
        assertEquals(Map.of("states:StateMachineQualifier", List.of("7")),
                resolver.resolve("states", "states:DescribeStateMachine", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json(
                "{\"stateMachineArn\":\"" + machine + "\"}"));
        assertNull(resolver.resolve("states", "states:DescribeStateMachine", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json(
                "{\"mapRunArn\":\"arn:aws:states:us-east-1:111122223333:mapRun:orders/run:0123\"}"));
        assertNull(resolver.resolve("states", "states:ListExecutions", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("{\"name\":\"PROD\","
                + "\"routingConfiguration\":[{\"stateMachineVersionArn\":\"" + machine + ":1\",\"weight\":60},"
                + "{\"stateMachineVersionArn\":\"" + machine + ":2\",\"weight\":40}]}"));
        assertEquals(Map.of("states:StateMachineQualifier", List.of("1", "2", "PROD")),
                resolver.resolve("states", "states:CreateStateMachineAlias", request));
    }

    /**
     * A key holding a name takes it from an alias name or an alias ARN, and nothing from a key ID, a key ARN or another
     * service's ARN; a key holding the names of some members takes those its request has, not the others its member
     * holds nor one that is a JSON null, which KMS reads as no constraint; and a key the request gives no value for
     * holds the value the table gives it: {@code SYMMETRIC_DEFAULT} on a data key request, {@code default} for a
     * GetKeyPolicy without a PolicyName, but the algorithm an Encrypt names where it names one.
     */
    @Test
    void aKeyTakesTheNameOfAnAliasTheTypesOfAGrantAndTheValueTheRequestGivesNone() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("{\"KeyId\":\"alias/finance-key\"}"));
        assertEquals(Map.of("kms:RequestAlias", List.of("alias/finance-key")),
                resolver.resolve("kms", "kms:DescribeKey", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"KeyId":"arn:aws:kms:us-west-2:111122223333:alias/finance-key"}"""));
        assertEquals(Map.of("kms:RequestAlias", List.of("alias/finance-key")),
                resolver.resolve("kms", "kms:DescribeKey", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"KeyId":"arn:aws:kms:us-west-2:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab"}"""));
        assertNull(resolver.resolve("kms", "kms:DescribeKey", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"KeyId":"arn:aws:sns:us-west-2:111122223333:alias/finance-key"}"""));
        assertNull(resolver.resolve("kms", "kms:DescribeKey", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"KeyId":"k","GranteePrincipal":"arn:aws:iam::111122223333:root","Operations":["Encrypt","Decrypt"],
                 "Constraints":{"EncryptionContextEquals":{"Team":"a"},
                                "SourceArn":"arn:aws:dynamodb:us-east-1:111122223333:table/t"}}"""));
        Map<String, List<String>> grant = resolver.resolve("kms", "kms:CreateGrant", request);
        assertEquals(List.of("EncryptionContextEquals"), grant.get("kms:GrantConstraintType"));
        assertEquals(List.of("arn:aws:dynamodb:us-east-1:111122223333:table/t"),
                grant.get("kms:GrantConstraintSourceArn"));
        assertEquals(List.of("Encrypt", "Decrypt"), grant.get("kms:GrantOperations"));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"KeyId":"k","GranteePrincipal":"arn:aws:iam::111122223333:root","Operations":["Encrypt"],
                 "Constraints":{"EncryptionContextEquals":null}}"""));
        assertNull(resolver.resolve("kms", "kms:CreateGrant", request).get("kms:GrantConstraintType"));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("{\"KeyId\":\"k\",\"NumberOfBytes\":32}"));
        assertEquals(Map.of("kms:EncryptionAlgorithm", List.of("SYMMETRIC_DEFAULT")),
                resolver.resolve("kms", "kms:GenerateDataKey", request));
        assertEquals(Map.of("kms:PolicyName", List.of("default")),
                resolver.resolve("kms", "kms:GetKeyPolicy", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"KeyId":"k","Plaintext":"eA==","EncryptionAlgorithm":"RSAES_OAEP_SHA_256"}"""));
        assertEquals(Map.of("kms:EncryptionAlgorithm", List.of("RSAES_OAEP_SHA_256")),
                resolver.resolve("kms", "kms:Encrypt", request));
    }

    /**
     * MemoryDB's keys hold what the Service Authorization Reference's rows say: {@code memorydb:TLSEnabled} "the
     * TLSEnabled parameter present in the request or defaults to true value if parameter is not present", so true on
     * a create giving none and on a multi-Region cluster's delete, whose request has no such parameter, but nothing on
     * a create giving a number, which is present and names no boolean, and
     * {@code memorydb:UserAuthenticationMode} "the UserAuthenticationMode.Type parameter in the request", the
     * {@code Type} of a user's {@code AuthenticationMode}.
     */
    @Test
    void memoryDbReadsTlsOrTrueAndTheTypeOfAUsersAuthenticationMode() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody"))
                .thenReturn(json("{\"ClusterName\":\"c\",\"TLSEnabled\":false}"));
        assertEquals(Map.of("memorydb:TLSEnabled", List.of("false")),
                resolver.resolve("memorydb", "memorydb:CreateCluster", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("{\"ClusterName\":\"c\"}"));
        assertEquals(Map.of("memorydb:TLSEnabled", List.of("true")),
                resolver.resolve("memorydb", "memorydb:CreateCluster", request));
        // A number is present, and names no boolean: the key holds nothing, neither true nor the default.
        when(request.getProperty("floci.bufferedJsonBody"))
                .thenReturn(json("{\"ClusterName\":\"c\",\"TLSEnabled\":1}"));
        assertNull(resolver.resolve("memorydb", "memorydb:CreateCluster", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("{\"MultiRegionClusterName\":\"m\"}"));
        assertEquals(Map.of("memorydb:TLSEnabled", List.of("true")),
                resolver.resolve("memorydb", "memorydb:DeleteMultiRegionCluster", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"UserName":"u","AccessString":"on ~* +@all","AuthenticationMode":{"Type":"iam"}}"""));
        assertEquals(Map.of("memorydb:UserAuthenticationMode", List.of("iam")),
                resolver.resolve("memorydb", "memorydb:CreateUser", request));
    }

    /**
     * Payment Cryptography's keys a key exchange carries hold what the Service Authorization Reference's rows say:
     * {@code payment-cryptography:WrappingKeyIdentifier} and the other identifiers "the <member> specified in the
     * request", read in whichever member of the request's key material holds one, and
     * {@code payment-cryptography:ImportKeyMaterial} and {@code ExportKeyMaterial} "the type of key material being
     * imported [RootCertificatePublicKey, ...]", the name of the member of the key material the request gives.
     */
    @Test
    void paymentCryptographyReadsAKeyExchangesIdentifiersAndTheTypeOfItsKeyMaterial() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"ExportKeyIdentifier":"alias/data",\
                "KeyMaterial":{"Tr31KeyBlock":{"WrappingKeyIdentifier":"alias/kek"}}}"""));
        assertEquals(Map.of("payment-cryptography:ExportKeyMaterial", List.of("Tr31KeyBlock"),
                        "payment-cryptography:WrappingKeyIdentifier", List.of("alias/kek")),
                resolver.resolve("payment-cryptography", "payment-cryptography:ExportKey", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"KeyMaterial":{"Tr34KeyBlock":{"CertificateAuthorityPublicKeyIdentifier":"alias/ca",\
                "WrappingKeyIdentifier":"alias/kek","ImportToken":"t","KeyBlockFormat":"X9_TR34_2012"}}}"""));
        assertEquals(Map.of("payment-cryptography:CertificateAuthorityPublicKeyIdentifier", List.of("alias/ca"),
                        "payment-cryptography:ImportKeyMaterial", List.of("Tr34KeyBlock"),
                        "payment-cryptography:WrappingKeyIdentifier", List.of("alias/kek")),
                resolver.resolve("payment-cryptography", "payment-cryptography:ImportKey", request));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"KeyMaterial":{"DiffieHellmanTr31KeyBlock":{"PrivateKeyIdentifier":"alias/ecdh",\
                "CertificateAuthorityPublicKeyIdentifier":"alias/ca"}}}"""));
        assertEquals(Map.of("payment-cryptography:CertificateAuthorityPublicKeyIdentifier", List.of("alias/ca"),
                        "payment-cryptography:ImportKeyMaterial", List.of("DiffieHellmanTr31KeyBlock"),
                        "payment-cryptography:PrivateKeyIdentifier", List.of("alias/ecdh")),
                resolver.resolve("payment-cryptography", "payment-cryptography:ImportKey", request));
    }

    /**
     * Payment Cryptography's ExportDukptInitialKey, "whether the request is to export a DUKPT initial key", is true on
     * an export carrying the ExportDukptInitialKey of its ExportAttributes, as the user guide's sample of exporting one
     * does, and holds nothing on an export carrying other attributes, or none.
     */
    @Test
    void paymentCryptographyExportIsOfADukptInitialKeyWhereItCarriesTheAttributesOfOne() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"ExportKeyIdentifier":"alias/bdk",\
                "KeyMaterial":{"Tr31KeyBlock":{"WrappingKeyIdentifier":"alias/kek"}},\
                "ExportAttributes":{"ExportDukptInitialKey":{"KeySerialNumber":"12345678901234560001"}}}"""));
        assertEquals(List.of("true"), resolver.resolve("payment-cryptography", "payment-cryptography:ExportKey",
                request).get("payment-cryptography:ExportDukptInitialKey"));
        for (String attributes : List.of(",\"ExportAttributes\":{\"KeyCheckValueAlgorithm\":\"ANSI_X9_24\"}", "")) {
            when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                    {"ExportKeyIdentifier":"alias/data",\
                    "KeyMaterial":{"Tr31KeyBlock":{"WrappingKeyIdentifier":"alias/kek"}}%s}""".formatted(attributes)));
            Map<String, List<String>> context = resolver.resolve("payment-cryptography",
                    "payment-cryptography:ExportKey", request);
            assertFalse(context.containsKey("payment-cryptography:ExportDukptInitialKey"), String.valueOf(context));
            assertEquals(List.of("alias/kek"), context.get("payment-cryptography:WrappingKeyIdentifier"));
        }
    }

    /**
     * A key the KMS developer guide says "only applies for Forward access sessions" holds the value its example allows
     * the services integrated with AWS KMS with on the request a service makes for its caller, and none on the caller's
     * own: {@code kms:GrantIsForAWSResource} is true on the CreateGrant AMP makes for a workspace's key, beside the
     * members the request carries and the endpoint it comes through, and absent from a principal's own CreateGrant and
     * from a forwarded action the guide does not give it on.
     */
    @Test
    void aKeyThatAppliesOnlyToAServicesCallHoldsItsValueOnTheRequestAServiceMakesAlone() {
        String raw = "{\"KeyId\":\"k\",\"GranteePrincipal\":\"aps.us-east-1.amazonaws.com\","
                + "\"Operations\":[\"Decrypt\"]}";
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json(raw));
        Map<String, List<String>> own = resolver.resolve("kms", "kms:CreateGrant", request);
        assertEquals(List.of("aps.us-east-1.amazonaws.com"), own.get("kms:GranteePrincipal"));
        assertFalse(own.containsKey("kms:GrantIsForAWSResource"), String.valueOf(own));
        String key = "arn:aws:kms:us-east-1:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        IamConditionContextResolver forwarding = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "kms";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }
        });
        IamAuthorizedActions.Forwarded grant = new IamAuthorizedActions.Forwarded("kms:CreateGrant", "key",
                "kms:ViaService", "aps", false, null, null, null, null);
        Map<String, List<String>> forwarded = forwarding.forwardedConditions(grant, key, "us-east-1", "aws",
                "111122223333", json(raw));
        assertEquals(List.of("true"), forwarded.get("kms:GrantIsForAWSResource"));
        assertEquals(List.of("aps.us-east-1.amazonaws.com"), forwarded.get("kms:ViaService"));
        assertEquals(List.of("aps.us-east-1.amazonaws.com"), forwarded.get("kms:GranteePrincipal"));
        IamAuthorizedActions.Forwarded describe = new IamAuthorizedActions.Forwarded("kms:DescribeKey", "key",
                "kms:ViaService", "aps", false, null, null, null, null);
        assertFalse(forwarding.forwardedConditions(describe, key, "us-east-1", "aws", "111122223333", null)
                .containsKey("kms:GrantIsForAWSResource"));
    }

    /**
     * A request a service makes for its caller holds the principal of that service under each key the IAM user guide's
     * forward access sessions page names ("populated with the service principal of the service that initiated the FAS
     * call"), beside {@code aws:ViaAWSService}: the {@code kms:GenerateDataKey} S3 asks for a PutObject holds
     * {@code s3.amazonaws.com}, the page's own example being S3's call to KMS.
     */
    @Test
    void aForwardedRequestHoldsThePrincipalOfTheServiceMakingIt() {
        String key = "arn:aws:kms:us-east-1:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        IamConditionContextResolver forwarding = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "kms";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }
        });
        IamAuthorizedActions.Forwarded generate = new IamAuthorizedActions.Forwarded("kms:GenerateDataKey", "key",
                "kms:ViaService", "s3", false, null, null, null, null);
        Map<String, List<String>> forwarded = forwarding.forwardedConditions(generate, key, "us-east-1", "aws",
                "111122223333", null);
        assertEquals(List.of("true"), forwarded.get("aws:ViaAWSService"));
        for (String calledVia : List.of("aws:CalledVia", "aws:CalledViaFirst", "aws:CalledViaLast")) {
            assertEquals(List.of("s3.amazonaws.com"), forwarded.get(calledVia), calledVia);
        }
        assertEquals(List.of("s3.us-east-1.amazonaws.com"), forwarded.get("kms:ViaService"));
    }

    /**
     * A key the table gives its own value for a value of its member takes that value, and nothing for another: a
     * CreateKey whose MultiRegion is true holds {@code kms:MultiRegionKeyType} as {@code PRIMARY}, as the KMS developer
     * guide's page on creating multi-Region primary keys answers, beside {@code kms:MultiRegion} as {@code true}, and
     * one whose MultiRegion is false or absent holds no type. A value its caller carries is taken the same way.
     */
    @Test
    void aKeyTakesTheValueTheTableGivesForItsMembersValue() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("{\"MultiRegion\":true}"));
        Map<String, List<String>> primary = resolver.resolve("kms", "kms:CreateKey", request);
        assertEquals(List.of("PRIMARY"), primary.get("kms:MultiRegionKeyType"));
        assertEquals(List.of("true"), primary.get("kms:MultiRegion"));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("{\"MultiRegion\":false}"));
        Map<String, List<String>> single = resolver.resolve("kms", "kms:CreateKey", request);
        assertNull(single.get("kms:MultiRegionKeyType"));
        assertEquals(List.of("false"), single.get("kms:MultiRegion"));
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("{\"Description\":\"one Region\"}"));
        Map<String, List<String>> none = resolver.resolve("kms", "kms:CreateKey", request);
        assertTrue(none == null || !none.containsKey("kms:MultiRegionKeyType"));
        assertEquals(Map.of("kms:MultiRegion", List.of("true"), "kms:MultiRegionKeyType", List.of("PRIMARY")),
                IamConditionContextResolver.withCarriedMember(Map.of(), "kms:CreateKey", "MultiRegion", "true"));
        assertEquals(Map.of("kms:MultiRegion", List.of("false")),
                IamConditionContextResolver.withCarriedMember(Map.of(), "kms:CreateKey", "MultiRegion", "false"));
    }

    /**
     * Each part of a ReEncrypt reads its own side of the request: {@code kms:ReEncryptFrom} the alias its source key
     * is named by, its source algorithm, {@code SYMMETRIC_DEFAULT} where it names none, and its source encryption
     * context, {@code kms:ReEncryptTo} its destination's; and each takes {@code kms:ReEncryptOnSameKey} from the keys
     * the parts are checked on, but none where a part is checked on no one key or the operation has one part.
     */
    @Test
    void eachPartOfAReEncryptReadsItsOwnSide() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"CiphertextBlob":"AA==","SourceKeyId":"alias/source","DestinationKeyId":"alias/destination",
                 "DestinationEncryptionAlgorithm":"RSAES_OAEP_SHA_256","SourceEncryptionContext":{"Team":"a"},
                 "DestinationEncryptionContext":{"Stage":"b"}}"""));
        assertEquals(Map.of("kms:RequestAlias", List.of("alias/source"),
                        "kms:EncryptionAlgorithm", List.of("SYMMETRIC_DEFAULT"),
                        "kms:EncryptionContext:Team", List.of("a"), "kms:EncryptionContextKeys", List.of("Team")),
                resolver.resolve("kms", "kms:ReEncryptFrom", request));
        assertEquals(Map.of("kms:RequestAlias", List.of("alias/destination"),
                        "kms:EncryptionAlgorithm", List.of("RSAES_OAEP_SHA_256"),
                        "kms:EncryptionContext:Stage", List.of("b"), "kms:EncryptionContextKeys", List.of("Stage")),
                resolver.resolve("kms", "kms:ReEncryptTo", request));
        String key = "arn:aws:kms:us-east-1:111122223333:key/a";
        String other = "arn:aws:kms:us-east-1:111122223333:key/b";
        List<Map<String, List<String>>> contexts = List.of(Map.of("kms:CallerAccount", List.of("111122223333")));
        assertEquals(List.of(Map.of("kms:CallerAccount", List.of("111122223333"),
                        "kms:ReEncryptOnSameKey", List.of("true"))),
                IamConditionContextResolver.withSameResourceKeys(contexts, "kms:ReEncryptTo",
                        List.of(List.of(key), List.of(key))));
        assertEquals(List.of("false"), IamConditionContextResolver.withSameResourceKeys(contexts, "kms:ReEncryptFrom",
                List.of(List.of(key), List.of(other))).getFirst().get("kms:ReEncryptOnSameKey"));
        assertSame(contexts, IamConditionContextResolver.withSameResourceKeys(contexts, "kms:ReEncryptTo",
                List.of(List.of("*"), List.of(key))));
        assertSame(contexts, IamConditionContextResolver.withSameResourceKeys(contexts, "kms:ReEncryptTo",
                List.of(List.of(key))));
        assertSame(contexts, IamConditionContextResolver.withSameResourceKeys(contexts, "kms:Decrypt",
                List.of(List.of(key), List.of(key))));
    }

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        dynamoDbService = mock(DynamoDbService.class);
        NativeDynamoDbBackend dynamoDbBackend = new NativeDynamoDbBackend(null, null, null, dynamoDbService, null, null, mapper);
        dynamoDbFacadeInstance = mock(Instance.class);
        when(dynamoDbFacadeInstance.isResolvable()).thenReturn(true);
        when(dynamoDbFacadeInstance.get()).thenReturn(new DynamoDbFacade(dynamoDbBackend, dynamoDbBackend,
                new RegionResolver("us-east-1", "000000000000")));
        ec2Service = mock(Ec2Service.class);
        Instance<Ec2Service> ec2ServiceInstance = mock(Instance.class);
        when(ec2ServiceInstance.isResolvable()).thenReturn(true);
        when(ec2ServiceInstance.get()).thenReturn(ec2Service);
        s3Service = mock(S3Service.class);
        Instance<S3Service> s3ServiceInstance = mock(Instance.class);
        when(s3ServiceInstance.isResolvable()).thenReturn(true);
        when(s3ServiceInstance.get()).thenReturn(s3Service);
        iamService = mock(IamService.class);
        Instance<IamService> iamServiceInstance = mock(Instance.class);
        when(iamServiceInstance.isResolvable()).thenReturn(true);
        when(iamServiceInstance.get()).thenReturn(iamService);
        lambdaWebService = mock(LambdaWebService.class);
        Instance<LambdaWebService> lambdaWebServiceInstance = mock(Instance.class);
        when(lambdaWebServiceInstance.isResolvable()).thenReturn(true);
        when(lambdaWebServiceInstance.get()).thenReturn(lambdaWebService);
        requestContext = new RequestContext();
        requestContext.setAccountId("123456789012");
        requestContext.setRegion("us-east-1");
        config = mock(EmulatorConfig.class);
        when(config.defaultRegion()).thenReturn("us-east-1");
        serviceCatalog = mock(ResolvedServiceCatalog.class);
        ServiceDescriptor dynamo = new ServiceDescriptor("dynamodb", "dynamodb", true, true,
                null, null, 0L, null, ServiceProtocol.JSON, Set.of(ServiceProtocol.JSON),
                Set.of("DynamoDB_20111205."), Set.of("dynamodb"), Set.of(), Set.of(),
                Set.of("DynamoDB_20111205."));
        ServiceCatalog catalog = new ServiceCatalog(List.of(dynamo));
        when(serviceCatalog.matchTarget(any())).thenAnswer(call -> catalog.matchTarget(call.getArgument(0)));
        resolver = new IamConditionContextResolver(
                dynamoDbFacadeInstance, ec2ServiceInstance, s3ServiceInstance, iamServiceInstance,
                lambdaWebServiceInstance, spellings(new ShapeNamingSpelling()), mock(Instance.class),
                mock(Instance.class), requestContext, new RegionResolver("us-east-1", "123456789012"), config,
                null, serviceCatalog);
    }

    @Test
    void aWebFunctionEndpointRequestCarriesTheAuthTypeItNamesAndTheOneItHas() throws Exception {
        String function = "arn:aws:lambda:us-east-1:123456789012:web-function/app";
        WebFunctionEndpoint stored = new WebFunctionEndpoint();
        stored.authType = "ApplicationManaged";
        when(lambdaWebService.getEndpoint("us-east-1", function, "dev")).thenReturn(stored);
        when(lambdaWebService.getEndpoint("us-east-1", function, "gone"))
                .thenThrow(new AwsException("ResourceNotFoundException", "The endpoint gone does not exist.", 404));
        String request = "lambda:Request/WebFunctionAuthType";
        String resource = "lambda:Resource/WebFunctionAuthType";

        assertEquals(Map.of(request, List.of("IamAuth")), resolver.resolve("lambda", "lambda:CreateWebFunction",
                webRequest("PUT", "/2025-03-07/web-functions", "{\"endpointConfig\":{\"authType\":\"IamAuth\"}}")));
        assertEquals(Map.of(request, List.of("IamAuth")), resolver.resolve("lambda",
                "lambda:CreateWebFunctionEndpoint", webRequest("PUT", "/2025-03-07/web-functions/app/endpoints",
                        "{\"authType\":\"IamAuth\"}")));
        assertEquals(Map.of(request, List.of("IamAuth"), resource, List.of("ApplicationManaged")),
                resolver.resolve("lambda", "lambda:UpdateWebFunctionEndpoint",
                        webRequest("PATCH", "/2025-03-07/web-functions/app/endpoints/dev", "{\"authType\":\"IamAuth\"}")));
        assertEquals(Map.of(resource, List.of("ApplicationManaged")), resolver.resolve("lambda",
                "lambda:UpdateWebFunctionEndpoint", webRequest("PATCH", "/2025-03-07/web-functions/app/endpoints/dev",
                        "{\"description\":\"d\"}")), "an update without authType names none");
        // A function and an endpoint named by their ARNs, which a client sends encoded.
        String encoded = function.replace("/", "%2F");
        for (String[] action : new String[][] {{"lambda:GetWebFunctionEndpoint", "GET"},
                {"lambda:DeleteWebFunctionEndpoint", "DELETE"}}) {
            assertEquals(Map.of(resource, List.of("ApplicationManaged")), resolver.resolve("lambda", action[0],
                    webRequest(action[1], "/2025-03-07/web-functions/" + encoded + "/endpoints/" + encoded
                            + "%2Fendpoint%2Fdev", "")));
            assertNull(resolver.resolve("lambda", action[0],
                    webRequest(action[1], "/2025-03-07/web-functions/app/endpoints/gone", "")),
                    "a missing endpoint has none");
        }
        assertNull(resolver.resolve("lambda", "lambda:GetWebFunctionEndpoint",
                webRequest("GET", "/2025-03-07/web-functions/arn:bad/endpoints/dev", "")), "a malformed ARN has none");
        assertNull(resolver.resolve("lambda", "lambda:GetWebFunction",
                webRequest("GET", "/2025-03-07/web-functions/app", "")));
        assertNull(resolver.resolve("lambda", "lambda:ListWebFunctionEndpoints",
                webRequest("POST", "/2025-03-07/web-functions/app/list-endpoints", "{}")));
    }

    /**
     * A change batch carries the keys the generated table names for its action, read from the elements its members
     * name and spelled by the namespace's service for each member's shape; an element of the same name elsewhere is
     * not read.
     */
    @Test
    void aChangeBatchCarriesTheKeysItsMembersNameSpelledByShape() {
        String body = """
                <ChangeResourceRecordSetsRequest xmlns="https://route53.amazonaws.com/doc/2013-04-01/">
                  <ChangeBatch><Changes>
                    <Change><Action>UPSERT</Action><ResourceRecordSet><Name>Probe.Example.test</Name><Type>A</Type>
                      <GeoLocation><Name>elsewhere.example.test</Name></GeoLocation></ResourceRecordSet></Change>
                    <Change><Action>DELETE</Action><ResourceRecordSet><Name>second.example.test.</Name>
                      <Type>TXT</Type></ResourceRecordSet></Change>
                  </Changes></ChangeBatch>
                </ChangeResourceRecordSetsRequest>""";

        assertEquals(Map.of(
                "route53:ChangeResourceRecordSetsActions", List.of("ChangeAction:UPSERT", "ChangeAction:DELETE"),
                "route53:ChangeResourceRecordSetsRecordTypes", List.of("RRType:A", "RRType:TXT"),
                "route53:ChangeResourceRecordSetsNormalizedRecordNames",
                List.of("DNSName:Probe.Example.test", "DNSName:second.example.test.")),
                resolver.resolve("route53", "route53:ChangeResourceRecordSets", xmlRequest(body)));
        assertNull(resolver.resolve("route53", "route53:ChangeResourceRecordSets",
                xmlRequest("<ChangeResourceRecordSetsRequest><ChangeBatch><Changes>")), "a body that does not parse");
        assertNull(resolver.resolve("route53", "route53:ListResourceRecordSets", xmlRequest(body)));
    }

    @Test
    void aQueryRequestCarriesTheKeysItsMembersNameAsGiven() {
        assertEquals(Map.of("redshift:DbUser", List.of("analyst")), resolver.resolve("redshift",
                "redshift:GetClusterCredentials", formRequest("Action=GetClusterCredentials&DbUser=analyst")));
        assertNull(resolver.resolve("redshift", "redshift:GetClusterCredentials",
                formRequest("Action=GetClusterCredentials")));
    }

    @Test
    void aSmithyRpcV2CborRequestCarriesTheKeyItsMemberNamesInTheProtocolItArrivesIn() {
        String arn = "arn:aws:elasticache:us-east-1:000000000000:replicationgroup:orders";
        // A JSON or CBOR body, both read into the same tree.
        ContainerRequestContext body = mock(ContainerRequestContext.class);
        when(body.getProperty("floci.bufferedJsonBody")).thenReturn(json("{\"ResourceArn\":\"" + arn + "\"}"));

        assertEquals(Map.of("cloudwatch:ResourceArn", List.of(arn)),
                resolver.resolve("cloudwatch", "cloudwatch:GetResourceMetricsConfiguration", body));
        assertEquals(Map.of("cloudwatch:ResourceArn", List.of(arn)), resolver.resolve("cloudwatch",
                "cloudwatch:DeleteResourceMetricsConfiguration", formRequest("Action=DeleteResourceMetricsConfiguration"
                        + "&ResourceArn=" + URLEncoder.encode(arn, StandardCharsets.UTF_8))));
        assertNull(resolver.resolve("cloudwatch", "cloudwatch:CreateResourceMetricsConfiguration",
                formRequest("Action=CreateResourceMetricsConfiguration")), "no ResourceArn, no key");
    }

    @Test
    void anAssumeRoleRequestCarriesItsSessionNameAndExternalId() {
        assertEquals(Map.of("sts:RoleSessionName", List.of("alice"), "sts:ExternalId", List.of("partner-42")),
                resolver.resolve("sts", "sts:AssumeRole", formRequest(
                        "Action=AssumeRole&RoleArn=arn%3Aaws%3Aiam%3A%3A111111111111%3Arole%2Fr"
                                + "&RoleSessionName=alice&ExternalId=partner-42")));
        assertEquals(Map.of("sts:RoleSessionName", List.of("alice")), resolver.resolve("sts", "sts:AssumeRole",
                formRequest("Action=AssumeRole&RoleSessionName=alice")), "no ExternalId, no sts:ExternalId");
        assertNull(resolver.resolve("sts", "sts:GetCallerIdentity", formRequest("Action=GetCallerIdentity")));
    }

    @Test
    void aPatchStepReadsTheOperationsOnThePathItNamesOrUnderIt() throws Exception {
        JsonNode body = mapper.readTree("{\"patchOperations\":["
                + "{\"op\":\"replace\",\"path\":\"/policy\",\"value\":\"{}\"},"
                + "{\"op\":\"remove\",\"path\":\"/mutualTlsAuthentication/truststoreUri\"},"
                + "{\"op\":\"add\",\"path\":\"/policyStatus\"},"
                + "{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"d\"}]}");
        assertEquals(List.of("replace"),
                IamConditionContextResolver.bodyValues("patchOperations[path=/policy].op", body));
        assertEquals(List.of("remove"),
                IamConditionContextResolver.bodyValues("patchOperations[path=/mutualTlsAuthentication].op", body));
        assertEquals(List.of(),
                IamConditionContextResolver.bodyValues("patchOperations[path=/managementPolicy].op", body));
        assertEquals(List.of(), IamConditionContextResolver.bodyValues("patchOperations[path=/policy].op",
                mapper.readTree("{\"patchOperations\":{\"path\":\"/policy\",\"op\":\"add\"}}")));
    }

    /** A form request whose body can be read again, as a real request's restored stream can. */
    private static ContainerRequestContext formRequest(String body) {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        when(containerRequest.getMediaType())
                .thenReturn(MediaType.valueOf("application/x-www-form-urlencoded"));
        when(containerRequest.getEntityStream())
                .thenAnswer(invocation -> new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        return MockQueryRequests.postedToRoot(containerRequest);
    }

    /** An XML request whose body can be read again, as a real request's restored stream can. */
    private static ContainerRequestContext xmlRequest(String body) {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        when(containerRequest.getEntityStream())
                .thenAnswer(invocation -> new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        return containerRequest;
    }

    @SuppressWarnings("unchecked")
    private static Instance<RequestConditionSpelling> spellings(RequestConditionSpelling... spellings) {
        Instance<RequestConditionSpelling> instance = mock(Instance.class);
        when(instance.isUnsatisfied()).thenReturn(spellings.length == 0);
        when(instance.iterator()).thenAnswer(invocation -> List.of(spellings).iterator());
        return instance;
    }

    /** Spells each Route 53 member as its shape and value, so a test sees which shape each value was read with. */
    private static final class ShapeNamingSpelling implements RequestConditionSpelling {
        @Override
        public String namespace() {
            return "route53";
        }

        @Override
        public String spell(String shape, String value) {
            return shape + ":" + value;
        }
    }

    /** Reads a KMS document as one register, counting how often it is asked to. */
    private static final class CountingDocuments implements RequestConditionSpelling {
        private final List<String> read = new ArrayList<>();

        @Override
        public String namespace() {
            return "kms";
        }

        @Override
        public String spell(String shape, String value) {
            return value;
        }

        @Override
        public Optional<JsonNode> document(String shape, String text) {
            read.add(shape + ":" + text);
            return "signed".equals(text)
                    ? Optional.of(JacksonConfig.jsonMapper().readTree("{\"pcrs\":{\"0\":\"aa\",\"3\":\"bb\"}}"))
                    : Optional.of(MissingNode.getInstance());
        }
    }

    /** AgentCore's memory record requests, which Floci serves none of: each record written is read apart. */
    @Test
    void anAgentCoreMemoryRecordsNamespacesAndStrategyAreRead() throws Exception {
        String records = "/memories/mem-0123456789/memoryRecords";
        String create = "bedrock-agentcore:BatchCreateMemoryRecords";
        ContainerRequestContext created = webRequest("POST", records + "/batchCreate", """
                {"records":[{"namespaces":["/org/acme/"]},{"namespaces":["/org/globex/"]}]}""");
        Map<String, Object> properties = new HashMap<>();
        properties.put("floci.bufferedJsonBody", created.getProperty("floci.bufferedJsonBody"));
        doAnswer(call -> properties.put(call.getArgument(0), call.getArgument(1)))
                .when(created).setProperty(anyString(), any());
        when(created.getProperty(anyString())).thenAnswer(call -> properties.get(call.getArgument(0)));
        Map<String, List<String>> first = resolver.resolve("bedrock-agentcore", create, created);
        assertEquals(Map.of("bedrock-agentcore:namespace", List.of("/org/acme/")), first);
        assertEquals(List.of(Map.of("bedrock-agentcore:namespace", List.of("/org/globex/"))),
                resolver.entryContexts(create, created, first));

        assertEquals(Map.of("bedrock-agentcore:namespace", List.of("/org/acme/"),
                        "bedrock-agentcore:sourceNamespace", List.of("/org/globex/")),
                resolver.resolve("bedrock-agentcore", "bedrock-agentcore:BatchUpdateMemoryRecords",
                        webRequest("POST", records + "/batchUpdate", """
                                {"records":[{"memoryRecordId":"mem-1","namespaces":["/org/acme/"],
                                "sourceNamespaces":["/org/globex/"]}]}""")));
        assertEquals(Map.of("bedrock-agentcore:namespace", List.of("/org/acme/"),
                        "bedrock-agentcore:strategyId", List.of("summary-1")),
                resolver.resolve("bedrock-agentcore", "bedrock-agentcore:ListMemoryRecords",
                        webRequest("POST", records, """
                                {"namespace":"/org/acme/","memoryStrategyId":"summary-1"}""")));
        // A search gives its strategy in its criteria; one beside them, which the request has no such member for, is
        // no strategy it searches.
        assertEquals(Map.of("bedrock-agentcore:strategyId", List.of("summary-1")),
                resolver.resolve("bedrock-agentcore", "bedrock-agentcore:RetrieveMemoryRecords",
                        webRequest("POST", "/memories/mem-0123456789/retrieve", """
                                {"memoryStrategyId":"other","searchCriteria":{"memoryStrategyId":"summary-1"}}""")));
    }

    private ContainerRequestContext webRequest(String method, String path, String body) throws Exception {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        UriInfo uriInfo = mock(UriInfo.class);
        when(containerRequest.getUriInfo()).thenReturn(uriInfo);
        when(containerRequest.getMethod()).thenReturn(method);
        when(uriInfo.getPath()).thenReturn(URI.create(path).getPath());
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost:4566" + path));
        when(uriInfo.getBaseUri()).thenReturn(URI.create("http://localhost:4566/"));
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(containerRequest.getProperty("floci.bufferedJsonBody"))
                .thenReturn(body.isEmpty() ? null : mapper.readTree(body));
        return containerRequest;
    }

    private static ContainerRequestContext s3Request(String path, String body) {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        UriInfo uriInfo = mock(UriInfo.class);
        when(containerRequest.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getPath()).thenReturn(path);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(containerRequest.getEntityStream())
                .thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        return containerRequest;
    }

    private TableDefinition fgacTable() {
        TableDefinition table = new TableDefinition();
        table.setTableName("FgacTable");
        table.setKeySchema(List.of(new KeySchemaElement("PK", "HASH")));
        return table;
    }

    private JsonNode json(String raw) {
        try {
            return mapper.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void iamRoleTagsComeFromStoredStateRatherThanRequestTags() {
        IamRole role = new IamRole();
        role.setTags(Map.of("Owner", "team-a"));
        when(iamService.findRole("123456789012", "tagged")).thenReturn(Optional.of(role));
        Map<String, List<String>> context = resolver.resolve("iam", "iam:PutRolePolicy",
                formRequest("RoleName=tagged&Tags.member.1.Key=Owner&Tags.member.1.Value=other"));
        assertEquals(List.of("team-a"), context.get("aws:ResourceTag/Owner"));
        assertEquals(List.of("team-a"), context.get("iam:ResourceTag/Owner"));
        assertNull(context.get("aws:RequestTag/Owner"));
        assertNull(resolver.resolve("iam", "iam:PassRole", formRequest("RoleName=tagged")));
        assertNull(resolver.resolve("iam", "iam:GetUser", formRequest("UserName=missing&RoleName=tagged")));
        assertNull(resolver.resolve("iam", "iam:PutRolePolicy", formRequest("RoleName=missing")));
    }

    @Test
    void iamRoleTagsAreAccountScopedAndUseTheFirstBodyValue() {
        IamRole role = new IamRole();
        role.setTags(Map.of("Owner", "team-a"));
        when(iamService.findRole("123456789012", "tagged")).thenReturn(Optional.of(role));
        ContainerRequestContext request = formRequest("RoleName=missing&RoleName=tagged");
        UriInfo uri = mock(UriInfo.class);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.putSingle("RoleName", "tagged");
        when(request.getUriInfo()).thenReturn(uri);
        when(uri.getQueryParameters()).thenReturn(query);
        assertNull(resolver.resolve("iam", "iam:GetRole", request));
        requestContext.setAccountId("222222222222");
        assertNull(resolver.resolve("iam", "iam:GetRole", formRequest("RoleName=tagged")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"iam:GetUser", "iam:PutUserPolicy", "iam:TagUser", "iam:CreateAccessKey"})
    void iamUserTagsFollowTheGeneratedTargetAndRequestAccount(String action) {
        IamUser user = new IamUser();
        user.setTags(Map.of("Owner", "user-team"));
        IamRole role = new IamRole();
        role.setTags(Map.of("Owner", "role-team"));
        when(iamService.findUser("123456789012", "tagged")).thenReturn(Optional.of(user));
        when(iamService.findRole("123456789012", "decoy")).thenReturn(Optional.of(role));
        assertEquals(Map.of("aws:ResourceTag/Owner", List.of("user-team"),
                        "iam:ResourceTag/Owner", List.of("user-team")),
                resolver.resolve("iam", action, formRequest("UserName=tagged&RoleName=decoy")));
        assertNull(resolver.resolve("iam", action, formRequest("UserName=missing&RoleName=decoy")));
        assertNull(resolver.resolve("iam", action, formRequest("UserName=missing&UserName=tagged")));
        requestContext.setAccountId("222222222222");
        assertNull(resolver.resolve("iam", action, formRequest("UserName=tagged&RoleName=decoy")));
    }

    @Test
    void secondaryRoleAndCreationTargetsDoNotSupplyStoredResourceTags() {
        IamRole role = new IamRole();
        role.setTags(Map.of("Owner", "team-a"));
        when(iamService.findRole("123456789012", "tagged")).thenReturn(Optional.of(role));
        for (String action : List.of("iam:AddRoleToInstanceProfile", "iam:RemoveRoleFromInstanceProfile",
                "iam:CreateRole", "iam:PassRole")) {
            assertNull(resolver.resolve("iam", action, formRequest("RoleName=tagged&InstanceProfileName=profile")));
        }
        IamUser user = new IamUser();
        user.setTags(Map.of("Owner", "team-a"));
        when(iamService.findUser("123456789012", "tagged")).thenReturn(Optional.of(user));
        assertNull(resolver.resolve("iam", "iam:CreateUser", formRequest("UserName=tagged")));
    }

    @Test
    void iamPolicyContextKeepsEmptyValuesAndOmitsMissingValues() {
        assertNull(resolver.resolve("iam", "iam:AttachRolePolicy", formRequest("RoleName=role")));
        assertEquals(Map.of("iam:PolicyARN", List.of("")),
                resolver.resolve("iam", "iam:AttachRolePolicy", formRequest("PolicyArn=")));
        assertEquals(Map.of("iam:PolicyARN", List.of("")),
                resolver.resolve("iam", "iam:AttachRolePolicy", formRequest("PolicyArn")));
    }

    @Test
    void iamPolicyContextIsNotLeakedToOtherActions() {
        for (String action : List.of("iam:GetPolicy", "iam:DeletePolicy", "iam:PutRolePolicy",
                "iam:PutRolePermissionsBoundary")) {
            assertNull(resolver.resolve("iam", action, formRequest("PolicyArn=example")));
        }
    }

    @Test
    void iamPolicyContextDecodesOnceAndPreservesCase() {
        assertEquals(Map.of("iam:PolicyARN", List.of("arn:aws:iam::123456789012:policy/Team/A+B%2F")),
                resolver.resolve("iam", "iam:AttachGroupPolicy",
                        formRequest("PolicyArn=arn%3Aaws%3Aiam%3A%3A123456789012%3Apolicy%2FTeam%2FA%2BB%252F")));
    }

    @Test
    void iamPermissionsBoundaryComesFromTheBoundaryParameterOfEachActionThatTakesIt() {
        for (String action : List.of("iam:CreateRole", "iam:CreateUser", "iam:PutRolePermissionsBoundary",
                "iam:PutUserPermissionsBoundary")) {
            assertEquals(Map.of("iam:PermissionsBoundary", List.of("arn:aws:iam::123456789012:policy/Boundary")),
                    resolver.resolve("iam", action,
                            formRequest("PermissionsBoundary=arn%3Aaws%3Aiam%3A%3A123456789012%3Apolicy%2FBoundary")),
                    action);
            assertNull(resolver.resolve("iam", action, formRequest("RoleName=r&UserName=u")), action);
        }
        assertNull(resolver.resolve("iam", "iam:GetRole", formRequest("PermissionsBoundary=example")));
    }

    @Test
    void iamPermissionsBoundaryOfAnExistingRoleOrUserIsTheBoundaryStoredOnIt() {
        IamRole bounded = new IamRole();
        bounded.setPermissionsBoundaryArn("arn:aws:iam::123456789012:policy/Boundary");
        IamUser boundedUser = new IamUser();
        boundedUser.setPermissionsBoundaryArn("arn:aws:iam::123456789012:policy/UserBoundary");
        when(iamService.findRole("123456789012", "bounded")).thenReturn(Optional.of(bounded));
        when(iamService.findRole("123456789012", "open")).thenReturn(Optional.of(new IamRole()));
        when(iamService.findUser("123456789012", "bounded")).thenReturn(Optional.of(boundedUser));
        for (String action : List.of("iam:AttachRolePolicy", "iam:DeleteRole", "iam:DeleteRolePermissionsBoundary",
                "iam:DeleteRolePolicy", "iam:DetachRolePolicy", "iam:GetRole", "iam:PutRolePolicy",
                "iam:UpdateAssumeRolePolicy", "iam:UpdateRole", "iam:UpdateRoleDescription")) {
            assertEquals(List.of("arn:aws:iam::123456789012:policy/Boundary"),
                    resolver.resolve("iam", action, formRequest("RoleName=bounded")).get("iam:PermissionsBoundary"),
                    action);
            assertNull(resolver.resolve("iam", action, formRequest("RoleName=open")), action);
            assertNull(resolver.resolve("iam", action, formRequest("RoleName=missing")), action);
        }
        for (String action : List.of("iam:AttachUserPolicy", "iam:DeleteUserPermissionsBoundary",
                "iam:DeleteUserPolicy", "iam:DetachUserPolicy", "iam:PutUserPolicy")) {
            assertEquals(List.of("arn:aws:iam::123456789012:policy/UserBoundary"),
                    resolver.resolve("iam", action, formRequest("UserName=bounded")).get("iam:PermissionsBoundary"),
                    action);
            assertNull(resolver.resolve("iam", action, formRequest("UserName=missing")), action);
        }
    }

    @Test
    void iamPermissionsBoundaryOnAPutBoundaryIsTheRequestedOneAndAttachKeepsItsPolicyArn() {
        IamRole bounded = new IamRole();
        bounded.setPermissionsBoundaryArn("arn:aws:iam::123456789012:policy/Old");
        when(iamService.findRole("123456789012", "bounded")).thenReturn(Optional.of(bounded));
        assertEquals(Map.of("iam:PermissionsBoundary", List.of("arn:aws:iam::123456789012:policy/New")),
                resolver.resolve("iam", "iam:PutRolePermissionsBoundary", formRequest(
                        "RoleName=bounded&PermissionsBoundary=arn%3Aaws%3Aiam%3A%3A123456789012%3Apolicy%2FNew")));
        assertEquals(Map.of("iam:PolicyARN", List.of("arn:aws:iam::aws:policy/ReadOnlyAccess"),
                        "iam:PermissionsBoundary", List.of("arn:aws:iam::123456789012:policy/Old")),
                resolver.resolve("iam", "iam:AttachRolePolicy", formRequest(
                        "RoleName=bounded&PolicyArn=arn%3Aaws%3Aiam%3A%3Aaws%3Apolicy%2FReadOnlyAccess")));
    }

    @Test
    void iamAwsServiceNameComesFromCreateServiceLinkedRole() {
        assertEquals(Map.of("iam:AWSServiceName", List.of("replication.ecr.amazonaws.com")),
                resolver.resolve("iam", "iam:CreateServiceLinkedRole",
                        formRequest("AWSServiceName=replication.ecr.amazonaws.com")));
        assertNull(resolver.resolve("iam", "iam:CreateServiceLinkedRole", formRequest("Description=d")));
        assertNull(resolver.resolve("iam", "iam:DeleteServiceLinkedRole",
                formRequest("AWSServiceName=replication.ecr.amazonaws.com")));
    }

    /** A request a service makes to IAM carries the keys of its members as the form of one IAM receives does. */
    @Test
    void aServicesRequestToIamCarriesTheKeysOfItsMembers() {
        assertEquals(Map.of("iam:AWSServiceName", List.of("contributorinsights.dynamodb.amazonaws.com")),
                resolver.iamRequestConditions("iam:CreateServiceLinkedRole",
                        Map.of("AWSServiceName", "contributorinsights.dynamodb.amazonaws.com")));
        assertEquals(Map.of(), resolver.iamRequestConditions("iam:CreateServiceLinkedRole",
                Map.of("Description", "d")));
        assertEquals(Map.of(), resolver.iamRequestConditions("iam:DeleteServiceLinkedRole",
                Map.of("AWSServiceName", "contributorinsights.dynamodb.amazonaws.com")));
    }

    /**
     * The request a service makes to IAM to create a service-linked role as its caller holds the keys of its members,
     * the values of a call a service makes for its caller and the service creating it, which it is called via,
     * whichever check decides it.
     */
    @Test
    void aCreatedRolesRequestHoldsItsMembersKeysAndTheValuesOfAForwardedCall() {
        IamAuthorizedActions.CreatedRole created =
                IamAuthorizedActions.createdRoles("dynamodb:UpdateContributorInsights").getFirst();

        Map<String, List<String>> conditions = resolver.createdRoleConditions(created);

        assertEquals(List.of(created.principal()), conditions.get("iam:AWSServiceName"));
        IamGlobalConditionKeys.forwardedCallValues()
                .forEach((key, value) -> assertEquals(List.of(value), conditions.get(key), key));
        assertEquals(List.of("dynamodb.amazonaws.com"), conditions.get("aws:CalledVia"));
        assertEquals(List.of("dynamodb.amazonaws.com"), conditions.get("aws:CalledViaFirst"));
        assertEquals(List.of("dynamodb.amazonaws.com"), conditions.get("aws:CalledViaLast"));
    }

    @Test
    void iamNotificationChannelComesFromCreateDelegationRequest() {
        assertEquals(Map.of("iam:NotificationChannel", List.of("arn:aws:sns:us-east-1:123456789012:t")),
                resolver.resolve("iam", "iam:CreateDelegationRequest",
                        formRequest("NotificationChannel=arn%3Aaws%3Asns%3Aus-east-1%3A123456789012%3At")));
        assertNull(resolver.resolve("iam", "iam:CreateDelegationRequest", formRequest("Description=d")));
    }

    @Test
    void iamDelegationDurationAndTemplateArnComeFromCreateDelegationRequest() {
        assertEquals(Map.of("iam:DelegationDuration", List.of("43200"),
                        "iam:TemplateArn", List.of("arn:aws:iam::aws:template/partner/t")),
                resolver.resolve("iam", "iam:CreateDelegationRequest", formRequest(
                        "SessionDuration=43200&Permissions.PolicyTemplateArn=arn%3Aaws%3Aiam%3A%3Aaws%3Atemplate%2Fpartner%2Ft")));
    }

    @Test
    void iamServiceSpecificCredentialKeysComeFromCreateServiceSpecificCredential() {
        assertEquals(Map.of("iam:ServiceSpecificCredentialServiceName", List.of("bedrock.amazonaws.com"),
                        "iam:ServiceSpecificCredentialAgeDays", List.of("90")),
                resolver.resolve("iam", "iam:CreateServiceSpecificCredential",
                        formRequest("UserName=u&ServiceName=bedrock.amazonaws.com&CredentialAgeDays=90")));
        assertEquals(Map.of("iam:ServiceSpecificCredentialServiceName", List.of("codecommit.amazonaws.com")),
                resolver.resolve("iam", "iam:CreateServiceSpecificCredential",
                        formRequest("UserName=u&ServiceName=codecommit.amazonaws.com")));
        assertNull(resolver.resolve("iam", "iam:UpdateServiceSpecificCredential",
                formRequest("ServiceSpecificCredentialId=ACCA1234567890EXAMPLE&Status=Inactive")));
    }

    @Test
    void aCredentialAgeConditionMatchesTheNumericOperators() {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Action":"iam:CreateServiceSpecificCredential","Resource":"*","Condition":
                  {"NumericLessThanEquals":{"iam:ServiceSpecificCredentialAgeDays":"90"}}}]}""";

        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(List.of(policy),
                "iam:CreateServiceSpecificCredential", "*", resolver.resolve("iam",
                        "iam:CreateServiceSpecificCredential",
                        formRequest("ServiceName=bedrock.amazonaws.com&CredentialAgeDays=30"))));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(policy),
                "iam:CreateServiceSpecificCredential", "*", resolver.resolve("iam",
                        "iam:CreateServiceSpecificCredential",
                        formRequest("ServiceName=bedrock.amazonaws.com&CredentialAgeDays=365"))));
    }

    @Test
    void iamOrganizationsPolicyIdComesFromGenerateOrganizationsAccessReport() {
        assertEquals(Map.of("iam:OrganizationsPolicyId", List.of("p-12345678")),
                resolver.resolve("iam", "iam:GenerateOrganizationsAccessReport",
                        formRequest("EntityPath=o-a%2Fr-b&OrganizationsPolicyId=p-12345678")));
        assertNull(resolver.resolve("iam", "iam:GenerateOrganizationsAccessReport",
                formRequest("EntityPath=o-a%2Fr-b")));
    }

    @Test
    void aPermissionsBoundaryConditionAllowsOnlyACreateRoleThatSetsThatBoundary() {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"iam:CreateRole",
                  "Resource":"*","Condition":{"StringEquals":
                  {"iam:PermissionsBoundary":"arn:aws:iam::123456789012:policy/Boundary"}}}]}""";

        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(List.of(policy), "iam:CreateRole", "*",
                resolver.resolve("iam", "iam:CreateRole", formRequest(
                        "RoleName=r&PermissionsBoundary=arn%3Aaws%3Aiam%3A%3A123456789012%3Apolicy%2FBoundary"))));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(policy), "iam:CreateRole", "*",
                resolver.resolve("iam", "iam:CreateRole", formRequest(
                        "RoleName=r&PermissionsBoundary=arn%3Aaws%3Aiam%3A%3A123456789012%3Apolicy%2FOther"))));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(policy), "iam:CreateRole", "*",
                resolver.resolve("iam", "iam:CreateRole", formRequest("RoleName=r"))));
    }

    @Test
    void queryGetConditionsUseTheFirstDecodedUrlValue() {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("Action", "CreateTags");
        query.add("ResourceId.1", "i-target");
        query.add("Tag.1.Key", "Team");
        query.add("Tag.1.Value", "A+B%2F");
        query.add("Tag.1.Value", "ignored");
        when(ec2Service.resourceTags("us-east-1", "i-target")).thenReturn(List.of(new Tag("Owner", "alice")));
        // The tags it adds are the tag-on-create table's (TagOnCreateTest), which the filter adds to this context.
        Map<String, List<String>> conditions = resolver.resolve(
                "ec2", "ec2:CreateTags", queryRequest("ec2", query));
        assertFalse(conditions.containsKey("aws:RequestTag/Team"));
        assertEquals(List.of("alice"), conditions.get("aws:ResourceTag/Owner"));

        query.clear();
        query.add("Action", "AttachRolePolicy");
        query.add("PolicyArn", "arn:aws:iam::123456789012:policy/Team/A+B%2F");
        assertEquals(Map.of("iam:PolicyARN", List.of("arn:aws:iam::123456789012:policy/Team/A+B%2F")),
                resolver.resolve("iam", "iam:AttachRolePolicy", queryRequest("iam", query)));
    }

    @Test
    void aTagBatchLooksUpItsInterfacesOnceAndGivesEachTargetItsOwnKeys() {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("Action", "DeleteTags");
        query.add("ResourceId.1", "eni-1");
        query.add("ResourceId.2", "eni-2");
        query.add("ResourceId.3", "eni-3");
        ContainerRequestContext request = queryRequest("ec2", query);
        Map<String, Object> properties = new HashMap<>();
        properties.put(AwsProtocolClaimFilter.CLAIM_PROPERTY,
                request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY));
        when(request.getProperty(anyString())).thenAnswer(call -> properties.get(call.<String>getArgument(0)));
        doAnswer(call -> properties.put(call.getArgument(0), call.getArgument(1)))
                .when(request).setProperty(anyString(), any());
        when(ec2Service.heldResources(eq("us-east-1"), eq("network-interface"), anyCollection())).thenReturn(Map.of(
                "eni-1", networkInterface("eni-1", "vpc-a"), "eni-2", networkInterface("eni-2", "vpc-b"),
                "eni-3", networkInterface("eni-3", "vpc-a")));

        Map<String, List<String>> first = resolver.resolve("ec2", "ec2:DeleteTags", request);
        List<Map<String, List<String>>> rest = resolver.resolveRemainingTargets("ec2", "ec2:DeleteTags", request);

        assertEquals(List.of("arn:aws:ec2:us-east-1:123456789012:vpc/vpc-a"), first.get("ec2:Vpc"));
        assertEquals(List.of("arn:aws:ec2:us-east-1:123456789012:vpc/vpc-b"), rest.get(0).get("ec2:Vpc"));
        assertEquals(List.of("eni-3"), rest.get(1).get("ec2:NetworkInterfaceID"));
        verify(ec2Service, times(1)).heldResources(anyString(), anyString(), anyCollection());
        verify(ec2Service).heldResources("us-east-1", "network-interface", Set.of("eni-1", "eni-2", "eni-3"));
    }

    private static NetworkInterface networkInterface(String id, String vpcId) {
        NetworkInterface networkInterface = new NetworkInterface();
        networkInterface.setNetworkInterfaceId(id);
        networkInterface.setVpcId(vpcId);
        return networkInterface;
    }

    /**
     * The EC2 user guide's ec2:Attribute: the attribute a request names in its Attribute property, and each property's
     * value under ec2:Attribute/ its name, an object's Value for one holding only that. Where AWS's managed policies
     * compare ec2:Attribute to the names of an action's properties (AmazonRDSCustomServiceRolePolicy's InstanceType on
     * ModifyInstanceAttribute), it holds the name of each property of that kind the request sets as well: an
     * AttributeValue object's, so not the primitive Value, which sets the attribute the Attribute property names.
     */
    @Test
    void anAttributeKeyHoldsThePropertyTheRequestSets() {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("Action", "ModifyInstanceAttribute");
        query.add("InstanceId", "i-target");
        query.add("Attribute", "instanceType");
        query.add("Value", "t3.large");
        Map<String, List<String>> conditions = resolver.resolve("ec2", "ec2:ModifyInstanceAttribute",
                queryRequest("ec2", query));
        assertEquals(List.of("instanceType"), conditions.get("ec2:Attribute"));
        assertEquals(List.of("t3.large"), conditions.get("ec2:Attribute/Value"));
        assertFalse(conditions.containsKey("ec2:Attribute/InstanceType"));

        query.clear();
        query.add("Action", "ModifyInstanceAttribute");
        query.add("InstanceId", "i-target");
        query.add("InstanceType.Value", "t3.large");
        conditions = resolver.resolve("ec2", "ec2:ModifyInstanceAttribute", queryRequest("ec2", query));
        assertEquals(List.of("t3.large"), conditions.get("ec2:Attribute/InstanceType"));
        assertEquals(List.of("InstanceType"), conditions.get("ec2:Attribute"));
    }

    /**
     * AWS-SSM-RemediationAutomation-ExecutionRolePolicy allows ModifyVpcAttribute where ec2:Attribute is
     * EnableDnsSupport or EnableDnsHostnames, the properties of its request: the key holds the name of the one the
     * request sets, and nothing where it sets none.
     */
    @Test
    void aVpcAttributeChangesAttributeKeyIsThePropertyItSets() {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("Action", "ModifyVpcAttribute");
        query.add("VpcId", "vpc-target");
        query.add("EnableDnsSupport.Value", "true");
        Map<String, List<String>> conditions = resolver.resolve("ec2", "ec2:ModifyVpcAttribute",
                queryRequest("ec2", query));
        assertEquals(List.of("EnableDnsSupport"), conditions.get("ec2:Attribute"));
        assertEquals(List.of("true"), conditions.get("ec2:Attribute/EnableDnsSupport"));

        query.remove("EnableDnsSupport.Value");
        query.add("EnableNetworkAddressUsageMetrics.Value", "false");
        conditions = resolver.resolve("ec2", "ec2:ModifyVpcAttribute", queryRequest("ec2", query));
        assertEquals(List.of("EnableNetworkAddressUsageMetrics"), conditions.get("ec2:Attribute"));

        query.remove("EnableNetworkAddressUsageMetrics.Value");
        conditions = resolver.resolve("ec2", "ec2:ModifyVpcAttribute", queryRequest("ec2", query));
        assertFalse(conditions != null && conditions.containsKey("ec2:Attribute"));
    }

    /**
     * The EC2 user guide's example policy denies ModifyImageAttribute where ec2:Attribute is Description ("The
     * condition key denies all requests that attempt to modify an image's description"): a request setting the image's
     * Description.Value holds Description.
     */
    @Test
    void anImageDescriptionChangesAttributeKeyIsDescription() {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("Action", "ModifyImageAttribute");
        query.add("ImageId", "ami-target");
        query.add("Description.Value", "Production");
        Map<String, List<String>> conditions = resolver.resolve("ec2", "ec2:ModifyImageAttribute",
                queryRequest("ec2", query));
        assertEquals(List.of("Description"), conditions.get("ec2:Attribute"));
        assertEquals(List.of("Production"), conditions.get("ec2:Attribute/Description"));
    }

    /**
     * Each S3 key of how a request was signed or sent holds what AWS's pages say: "REST-QUERY-STRING is the
     * s3:authType value for query strings", the age of X-Amz-Date "only for presigned requests", the
     * x-amz-content-sha256 header of a Signature Version 4 or 4A request "that use[s] the Authorization header", the
     * algorithm where it is a signature version's value, and the TLS version, for an action that takes each.
     */
    @Test
    void theSigningKeysHoldHowTheRequestWasSignedAndSent() {
        Map<String, String> unsignedPayload = Map.of("x-amz-content-sha256", "UNSIGNED-PAYLOAD");
        Map<String, List<String>> presigned = new HashMap<>();
        IamConditionContextResolver.putConnectionKeys(presigned, new RequestConnection("10.0.0.1", true, Map.of(),
                null, new RequestSigning(RequestSigning.QUERY_STRING, "AWS4-HMAC-SHA256", Duration.ofSeconds(90),
                unsignedPayload), "1.3"), "s3:GetObject");
        assertEquals(List.of("REST-QUERY-STRING"), presigned.get("s3:authType"));
        assertEquals(List.of("90000"), presigned.get("s3:signatureAge"));
        assertEquals(List.of("AWS4-HMAC-SHA256"), presigned.get("s3:signatureversion"));
        assertEquals(List.of("1.3"), presigned.get("s3:TlsVersion"));
        assertFalse(presigned.containsKey("s3:x-amz-content-sha256"));

        Map<String, List<String>> header = new HashMap<>();
        IamConditionContextResolver.putConnectionKeys(header, new RequestConnection("10.0.0.1", false, Map.of(),
                null, new RequestSigning(RequestSigning.AUTHORIZATION_HEADER, "AWS4-HMAC-SHA256",
                Duration.ofSeconds(90), unsignedPayload), null), "s3:PutObject");
        assertEquals(List.of("REST-HEADER"), header.get("s3:authType"));
        assertEquals(List.of("UNSIGNED-PAYLOAD"), header.get("s3:x-amz-content-sha256"));
        assertFalse(header.containsKey("s3:signatureAge"));
        assertFalse(header.containsKey("s3:TlsVersion"));

        Map<String, List<String>> asymmetric = new HashMap<>();
        IamConditionContextResolver.putConnectionKeys(asymmetric, new RequestConnection("10.0.0.1", false, Map.of(),
                null, new RequestSigning(RequestSigning.AUTHORIZATION_HEADER, "AWS4-ECDSA-P256-SHA256", null,
                unsignedPayload), null), "s3:PutObject");
        assertEquals(List.of("REST-HEADER"), asymmetric.get("s3:authType"));
        assertFalse(asymmetric.containsKey("s3:signatureversion"));
        assertEquals(List.of("UNSIGNED-PAYLOAD"), asymmetric.get("s3:x-amz-content-sha256"));

        Map<String, List<String>> notTaken = new HashMap<>();
        IamConditionContextResolver.putConnectionKeys(notTaken, new RequestConnection("10.0.0.1", true, Map.of(),
                null, new RequestSigning(RequestSigning.QUERY_STRING, "AWS4-HMAC-SHA256", Duration.ofSeconds(90),
                Map.of()), "1.3"), "s3:PutAccessPointPublicAccessBlock");
        assertTrue(notTaken.keySet().stream().noneMatch(key -> key.startsWith("s3:")));

        Map<String, List<String>> form = IamConditionContextResolver.withSigningKeys(null,
                RequestSigning.postForm("AWS4-HMAC-SHA256", "20261221T115900Z", Instant.parse("2026-12-21T12:00:00Z")),
                List.of("s3:PutObject"));
        assertEquals(List.of("POST"), form.get("s3:authType"));
        assertEquals(List.of("60000"), form.get("s3:signatureAge"));
    }

    /**
     * The S3 key the S3 user guide equates with aws:ResourceAccount takes the owner given, for an action that takes
     * the key, and none when the owner is unknown, whatever the context already held.
     */
    @Test
    void anEquatedKeyTakesTheOwnerGivenAndNoneWhenItIsUnknown() {
        Map<String, List<String>> known = new HashMap<>();
        IamConditionContextResolver.putResourceAccountKeys(known, "111122223333", "s3:GetObject");
        assertEquals(List.of("111122223333"), known.get("s3:ResourceAccount"));

        Map<String, List<String>> unknown = new HashMap<>(Map.of("aws:resourceaccount", List.of("444455556666")));
        IamConditionContextResolver.putResourceAccountKeys(unknown, null, "s3:GetObject");
        assertFalse(unknown.containsKey("s3:ResourceAccount"));

        Map<String, List<String>> notTaken = new HashMap<>();
        IamConditionContextResolver.putResourceAccountKeys(notTaken, "111122223333",
                "s3:PutAccessPointPublicAccessBlock");
        assertFalse(notTaken.containsKey("s3:ResourceAccount"));
    }

    /**
     * A key the Service Reference lists in some of an action's resource rows is in the checks of those resources
     * alone: ModifyInstanceAttribute's ec2:Attribute keys, in its instance row, are in no check of a security group or
     * a volume it names, whatever their letter case. A resource of no type the table knows, or {@code *}, keeps them,
     * and so does every other key.
     */
    @Test
    void aKeyListedInOneResourceRowIsInTheChecksOfThatResourceAlone() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        Map<String, List<String>> context = Map.of("ec2:attribute", List.of("groupSet"),
                "ec2:Attribute/InstanceType", List.of("t3.large"), "aws:SourceIp", List.of("10.0.0.1"));
        assertSame(context, IamConditionContextResolver.withoutKeysOfOtherTypes(context,
                "ec2:ModifyInstanceAttribute", prefix + "instance/i-target"));
        for (String other : List.of("security-group/sg-other", "volume/vol-other")) {
            assertEquals(Map.of("aws:SourceIp", List.of("10.0.0.1")), IamConditionContextResolver
                    .withoutKeysOfOtherTypes(context, "ec2:ModifyInstanceAttribute", prefix + other), other);
        }
        for (String unknown : List.of("*", "arn:aws:s3:::bucket")) {
            assertSame(context, IamConditionContextResolver.withoutKeysOfOtherTypes(context,
                    "ec2:ModifyInstanceAttribute", unknown), unknown);
        }
        assertSame(context, IamConditionContextResolver.withoutKeysOfOtherTypes(context, "ec2:ModifyVpcAttribute",
                prefix + "security-group/sg-other"));
    }

    /**
     * A resource of a type the Service Reference gives the action no row for keeps the keys, the reference telling
     * none of them: PUT's rows name no Method, so a PutMethod's apiKeyRequired is in the check of the method it puts,
     * and in no check of a documentation part, a row of PUT that does not list it.
     */
    @Test
    void aResourceOfATypeTheActionHasNoRowForKeepsItsKeys() {
        String prefix = "arn:aws:apigateway:us-east-1::/restapis/a1b2c3d4e5/";
        Map<String, List<String>> context = Map.of("apigateway:Request/ApiKeyRequired", List.of("true"));
        assertSame(context, IamConditionContextResolver.withoutKeysOfOtherTypes(context, "apigateway:PUT",
                prefix + "resources/r1/methods/GET"));
        assertEquals(Map.of(), IamConditionContextResolver.withoutKeysOfOtherTypes(context, "apigateway:PUT",
                prefix + "documentation/parts/p1"));
        assertSame(context, IamConditionContextResolver.withoutKeysOfOtherTypes(context, "apigateway:PUT",
                prefix.substring(0, prefix.length() - 1)));
    }

    private static ContainerRequestContext queryRequest(String service, MultivaluedMap<String, String> query) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        UriInfo uri = mock(UriInfo.class);
        when(request.getMethod()).thenReturn("GET");
        when(request.getHeaderString("Authorization")).thenReturn(
                "AWS4-HMAC-SHA256 Credential=test/20261014/us-east-1/" + service + "/aws4_request");
        when(request.getUriInfo()).thenReturn(uri);
        when(uri.getPath()).thenReturn("/");
        when(uri.getQueryParameters()).thenReturn(query);
        when(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_QUERY, null, query.getFirst("Action"), null));
        return request;
    }

    @Test
    void resolvesS3ListBucketQueryConditionContext() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        UriInfo uriInfo = mock(UriInfo.class);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("prefix", "my_namespace/table/");
        query.add("delimiter", "/");
        query.add("max-keys", "100");

        when(containerRequest.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getQueryParameters()).thenReturn(query);
        when(containerRequest.getProperty(IamEnforcementFilter.RESOLVED_OPERATION_PROPERTY))
                .thenReturn("s3:ListObjectsV2");

        Map<String, List<String>> conditions =
                resolver.resolve("s3", "s3:ListBucket", containerRequest);

        assertEquals(List.of("my_namespace/table/"), conditions.get("s3:prefix"));
        assertEquals(List.of("/"), conditions.get("s3:delimiter"));
        assertEquals(List.of("100"), conditions.get("s3:max-keys"));
        when(containerRequest.getProperty(IamEnforcementFilter.RESOLVED_OPERATION_PROPERTY)).thenReturn(null);
        assertEquals(conditions, resolver.resolve("s3", "s3:ListBucket", "s3:ListObjectsV2", containerRequest));
    }

    /**
     * HeadBucket, which AWS authorizes as {@code s3:ListBucket}, carries none of a listing's keys, as the generated
     * table gives its request none: a query string a caller adds to it gives no key a value.
     */
    @Test
    void aHeadBucketCarriesNoneOfAListingsKeys() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        UriInfo uriInfo = mock(UriInfo.class);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("max-keys", "100");
        when(containerRequest.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getQueryParameters()).thenReturn(query);
        when(containerRequest.getProperty(IamEnforcementFilter.RESOLVED_OPERATION_PROPERTY))
                .thenReturn("s3:HeadBucket");

        Map<String, List<String>> conditions = resolver.resolve("s3", "s3:ListBucket", containerRequest);

        assertTrue(conditions == null || !conditions.containsKey("s3:max-keys"));
        Map<String, List<String>> named = resolver.resolve("s3", "s3:ListBucket", "s3:HeadBucket", containerRequest);
        assertTrue(named == null || !named.containsKey("s3:max-keys"));
    }

    @Test
    void resolveReturnsNullForUnsupportedServiceOrAction() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);

        assertNull(resolver.resolve("lambda", "lambda:InvokeFunction", containerRequest));
        // s3:DeleteObject is unsupported on purpose: real AWS gives it no object-tag keys, so a
        // delete conditioned on s3:ExistingObjectTag is denied.
        assertNull(resolver.resolve("s3", "s3:DeleteObject", containerRequest));
        // A supported object action with nothing to read tags from offers no keys either.
        assertNull(resolver.resolve("s3", "s3:GetObject", containerRequest));
    }

    /**
     * The tags an object creation or a PutObjectTagging sets are the tag-on-create table's (TagOnCreate), which the
     * filter adds to these keys, so the resolver gives none of them: a PutObject's keys are its creation operation's
     * alone.
     */
    @Test
    void requestObjectTagKeysAreLeftToTheTagOnCreateTable() {
        ContainerRequestContext request = s3Request("/bucket/object", "");
        when(request.getHeaderString("x-amz-tagging")).thenReturn("Team=one");
        assertEquals(Map.of("s3:ObjectCreationOperation", List.of("true")),
                resolver.resolve("s3", "s3:PutObject", request));
        ContainerRequestContext tagging = s3Request("/bucket/object",
                "<Tagging><TagSet><Tag><Key>Team</Key><Value>payments</Value></Tag></TagSet></Tagging>");
        when(tagging.getUriInfo().getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(s3Service.getObjectTagging("bucket", "object", null)).thenReturn(Map.of("Previous", "old"));
        assertEquals(Map.of("s3:ExistingObjectTag/Previous", List.of("old")),
                resolver.resolve("s3", "s3:PutObjectTagging", tagging));
    }

    /**
     * A part and a completion take the encryption keys their upload recorded for the action the table names, as the
     * request condition key table gives them from the measurement on AWS, and only a part naming an upload not held is
     * answered NoSuchUpload first; a part copy, which was not measured, takes none.
     */
    @Test
    void aPartAndACompletionTakeTheirUploadsEncryptionFromTheTableAndAPartCopyNone() {
        List<String> encryption = List.of("s3:x-amz-server-side-encryption",
                "s3:x-amz-server-side-encryption-aws-kms-key-id");
        assertEquals(encryption, IamConditionContextResolver.uploadKeys("s3:UploadPart", "s3:PutObject"));
        assertEquals(encryption, IamConditionContextResolver.uploadKeys("s3:CompleteMultipartUpload", "s3:PutObject"));
        // A completion's If-Match precondition is checked as s3:GetObject, which the Service Reference gives neither
        // key.
        assertEquals(List.of(), IamConditionContextResolver.uploadKeys("s3:CompleteMultipartUpload", "s3:GetObject"));
        assertEquals(List.of(), IamConditionContextResolver.uploadKeys("s3:UploadPartCopy", "s3:PutObject"));
        assertEquals(List.of(), IamConditionContextResolver.uploadKeys(null, "s3:PutObject"));
        // The keys are read as the request that created the upload, which named them, reads them.
        assertEquals("s3:CreateMultipartUpload", RequestConditionKeys.upload("s3:UploadPart"));
        assertEquals("s3:CreateMultipartUpload", RequestConditionKeys.upload("s3:CompleteMultipartUpload"));
        assertNull(RequestConditionKeys.upload("s3:UploadPartCopy"));
        assertEquals("NoSuchUpload", IamConditionContextResolver.uploadNotHeld("s3:UploadPart"));
        assertNull(IamConditionContextResolver.uploadNotHeld("s3:CompleteMultipartUpload"));
        assertNull(IamConditionContextResolver.uploadNotHeld(null));
    }

    /**
     * A part copy is checked as s3:PutObject, but its request sends none of the encryption headers the request
     * condition key table reads a creation's keys from, and the copy applies none of them to its part: sent anyway,
     * they offer no key, where the same headers on a PutObject offer theirs.
     */
    @Test
    void aPartCopyOffersNoKeyFromTheCreationHeadersItsRequestDoesNotSend() {
        ContainerRequestContext copy = s3Request("/bucket/object", "");
        copy.getUriInfo().getQueryParameters().putSingle("uploadId", "u1");
        copy.getUriInfo().getQueryParameters().putSingle("partNumber", "1");
        when(copy.getHeaderString("x-amz-copy-source")).thenReturn("/source/object");
        when(copy.getHeaderString("x-amz-server-side-encryption")).thenReturn("aws:kms");
        Map<String, List<String>> copied = resolver.resolve("s3", "s3:PutObject", "s3:UploadPartCopy", copy);
        assertFalse(copied != null && copied.containsKey("s3:x-amz-server-side-encryption"));

        ContainerRequestContext put = s3Request("/bucket/object", "");
        when(put.getHeaderString("x-amz-server-side-encryption")).thenReturn("aws:kms");
        Map<String, List<String>> created = resolver.resolve("s3", "s3:PutObject", "s3:PutObject", put);
        assertEquals(List.of("aws:kms"), created.get("s3:x-amz-server-side-encryption"));
    }

    @Test
    void emptyObjectTagRequestsDoNotExposeRequestedKeys() {
        assertEquals(Map.of("s3:ObjectCreationOperation", List.of("true")),
                resolver.resolve("s3", "s3:PutObject", s3Request("/bucket/object", "")));
        ContainerRequestContext empty = s3Request("/bucket/object", "<Tagging><TagSet/></Tagging>");
        when(empty.getUriInfo().getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(s3Service.getObjectTagging("bucket", "object", null)).thenReturn(Map.of("Previous", "old"));
        Map<String, List<String>> conditions = resolver.resolve("s3", "s3:PutObjectTagging", empty);
        assertEquals(List.of("old"), conditions.get("s3:ExistingObjectTag/Previous"));
        assertFalse(conditions.containsKey("s3:RequestObjectTagKeys"));
    }

    @Test
    void versionActionsCarryTheVersionTheyName() {
        ContainerRequestContext request = s3Request("/bucket/object", "");
        request.getUriInfo().getQueryParameters().putSingle("versionId", "v1");
        when(s3Service.getObjectTagging("bucket", "object", "v1")).thenReturn(Map.of("env", "a"));
        Map<String, List<String>> read = resolver.resolve("s3", "s3:GetObjectVersion", request);
        assertEquals(List.of("v1"), read.get("s3:versionid"));
        assertEquals(List.of("a"), read.get("s3:ExistingObjectTag/env"));
        // DeleteObjectVersion carries the id but, as DeleteObject, not the object's tags.
        assertEquals(Map.of("s3:versionid", List.of("v1")),
                resolver.resolve("s3", "s3:DeleteObjectVersion", request));
        // A base action never carries it.
        assertFalse(resolver.resolve("s3", "s3:GetObject", request).containsKey("s3:versionid"));
    }

    /**
     * A repeated {@code versionId}, which botocore models as one string, gives {@code s3:versionid} the first value
     * alone: the one S3's handler reads and acts on, so a policy cannot be matched on a value the request does not use.
     */
    @Test
    void aRepeatedVersionIdGivesTheVersionTheHandlerReads() {
        ContainerRequestContext request = s3Request("/bucket/object", "");
        request.getUriInfo().getQueryParameters().addAll("versionId", "blocked", "allowed");
        when(s3Service.getObjectTagging("bucket", "object", "blocked")).thenReturn(Map.of());
        assertEquals(List.of("blocked"), resolver.resolve("s3", "s3:GetObjectVersion", request).get("s3:versionid"));
    }

    @Test
    void versionTaggingActionsCarryTheVersionAndItsTags() {
        ContainerRequestContext request = s3Request("/bucket/object",
                "<Tagging><TagSet><Tag><Key>Team</Key><Value>payments</Value></Tag></TagSet></Tagging>");
        request.getUriInfo().getQueryParameters().putSingle("versionId", "v1");
        when(s3Service.getObjectTagging("bucket", "object", "v1")).thenReturn(Map.of("env", "a"));
        for (String action : List.of("s3:GetObjectVersionTagging", "s3:DeleteObjectVersionTagging")) {
            Map<String, List<String>> conditions = resolver.resolve("s3", action, request);
            assertEquals(List.of("v1"), conditions.get("s3:versionid"), action);
            assertEquals(List.of("a"), conditions.get("s3:ExistingObjectTag/env"), action);
        }
        Map<String, List<String>> put = resolver.resolve("s3", "s3:PutObjectVersionTagging", request);
        assertEquals(List.of("v1"), put.get("s3:versionid"));
        assertEquals(List.of("a"), put.get("s3:ExistingObjectTag/env"));
        // The tags it sets are the tag-on-create table's.
        assertFalse(put.containsKey("s3:RequestObjectTag/Team"));
    }

    @Test
    void annotationActionsCarryTheObjectsTags() {
        when(s3Service.getObjectTagging("bucket", "object", null)).thenReturn(Map.of("env", "a"));
        for (String action : List.of("s3:GetObjectAnnotation", "s3:ListObjectAnnotations",
                "s3:PutObjectAnnotation", "s3:DeleteObjectAnnotation")) {
            assertEquals(List.of("a"), resolver.resolve("s3", action, s3Request("/bucket/object", ""))
                    .get("s3:ExistingObjectTag/env"), action);
        }
    }

    /**
     * No AWS source says which header or body member of a request each Object Lock key holds, so none is read: an
     * object creation's Object Lock headers, a retention body and a legal hold body offer no Object Lock key.
     */
    @Test
    void theObjectLockKeysAreReadFromNoRequest() {
        ContainerRequestContext created = s3Request("/bucket/object", "");
        when(created.getHeaderString("x-amz-object-lock-mode")).thenReturn("GOVERNANCE");
        when(created.getHeaderString("x-amz-object-lock-retain-until-date")).thenReturn("2026-01-11T00:00:00Z");
        when(created.getHeaderString("x-amz-object-lock-legal-hold")).thenReturn("ON");
        ContainerRequestContext retention = s3Request("/bucket/object", "<Retention><Mode>GOVERNANCE</Mode>"
                + "<RetainUntilDate>2026-01-11T00:00:00Z</RetainUntilDate></Retention>");
        ContainerRequestContext legalHold = s3Request("/bucket/object", "<LegalHold><Status>OFF</Status></LegalHold>");
        Map<String, Map<String, List<String>>> offered = new LinkedHashMap<>();
        offered.put("s3:PutObject", resolver.resolve("s3", "s3:PutObject", created));
        offered.put("s3:PutObjectRetention", resolver.resolve("s3", "s3:PutObjectRetention", retention));
        offered.put("s3:PutObjectLegalHold", resolver.resolve("s3", "s3:PutObjectLegalHold", legalHold));
        offered.forEach((action, conditions) -> assertTrue(conditions == null
                || conditions.keySet().stream().noneMatch(key -> key.startsWith("s3:object-lock-")), action));
    }

    /**
     * A key holding an ARN whose member names its resource by a name holds the ARN of the resource the request names:
     * {@code secretsmanager:SecretId} the ARN Secrets Manager holds the secret under, the characters it adds to the
     * name included, or the name's ARN with them open where it holds none; in a request a service makes for a caller,
     * or a role makes, the caller's secret, found in the caller's account alone, whichever account the request
     * served or its target is in; {@code ecs:cluster} the ARN of the cluster of that name, RunTask's too, whose own
     * resources read nothing from its cluster, {@code ecs:task} that of the task in it, and a task set's
     * {@code ecs:service} the service's in the cluster its {@code cluster} gives by ARN. An ARN given is kept as it
     * is, and a blank name names nothing.
     */
    @Test
    void anArnKeyNamedByANameHoldsTheArnOfTheResourceItNames() throws Exception {
        String secret = "arn:aws:secretsmanager:us-east-1:123456789012:secret:db-AbCdEf";
        String callers = "arn:aws:secretsmanager:us-east-1:222222222222:secret:db-GhIjKl";
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "secretsmanager";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return "Secret".equals(type) && List.of("db").equals(names) ? Optional.of(secret) : Optional.empty();
            }

            @Override
            public Optional<String> findInAccount(String type, List<String> names, String account, String region) {
                return "Secret".equals(type) && List.of("db").equals(names) && "222222222222".equals(account)
                        ? Optional.of(callers) : Optional.empty();
            }
        });
        assertEquals(List.of(secret), reading.resolve("secretsmanager", "secretsmanager:GetSecretValue",
                webRequest("POST", "/", "{\"SecretId\":\"db\"}")).get("secretsmanager:SecretId"));
        assertEquals(List.of("arn:aws:secretsmanager:us-east-1:123456789012:secret:gone-??????"),
                reading.resolve("secretsmanager", "secretsmanager:GetSecretValue",
                        webRequest("POST", "/", "{\"SecretId\":\"gone\"}")).get("secretsmanager:SecretId"));
        assertEquals(List.of(secret), reading.resolve("secretsmanager", "secretsmanager:GetSecretValue",
                webRequest("POST", "/", "{\"SecretId\":\"" + secret + "\"}")).get("secretsmanager:SecretId"));
        Map<String, List<String>> blank = reading.resolve("secretsmanager", "secretsmanager:GetSecretValue",
                webRequest("POST", "/", "{\"SecretId\":\"\"}"));
        assertTrue(blank == null || !blank.containsKey("secretsmanager:SecretId"), String.valueOf(blank));
        JsonNode byName = mapper.readTree("{\"SecretId\":\"db\"}");
        assertEquals(List.of(callers), reading.jsonRequestConditions("secretsmanager:GetSecretValue", byName,
                "us-east-1", "222222222222").get("secretsmanager:SecretId"));
        IamAuthorizedActions.Forwarded use = new IamAuthorizedActions.Forwarded("secretsmanager:GetSecretValue",
                "Secret", null, null, false, null, null, null, null);
        assertEquals(List.of(callers), reading.forwardedConditions(use,
                "arn:aws:secretsmanager:us-east-1:333333333333:secret:target-MnOpQr", "us-east-1", "aws",
                "222222222222", byName).get("secretsmanager:SecretId"));
        String ecs = "arn:aws:ecs:us-east-1:123456789012:";
        assertEquals(List.of(ecs + "cluster/blue"), reading.resolve("ecs", "ecs:RunTask",
                webRequest("POST", "/", "{\"cluster\":\"blue\",\"taskDefinition\":\"web\"}")).get("ecs:cluster"));
        Map<String, List<String>> command = reading.resolve("ecs", "ecs:ExecuteCommand",
                webRequest("POST", "/", "{\"cluster\":\"blue\",\"task\":\"t-1\",\"command\":\"ls\"}"));
        assertEquals(List.of(ecs + "cluster/blue"), command.get("ecs:cluster"));
        assertEquals(List.of(ecs + "task/blue/t-1"), command.get("ecs:task"));
        Map<String, List<String>> taskSet = reading.resolve("ecs", "ecs:CreateTaskSet", webRequest("POST", "/",
                "{\"cluster\":\"" + ecs + "cluster/blue\",\"service\":\"api\",\"taskDefinition\":\"web\"}"));
        assertEquals(List.of(ecs + "cluster/blue"), taskSet.get("ecs:cluster"));
        assertEquals(List.of(ecs + "service/blue/api"), taskSet.get("ecs:service"));
    }

    /**
     * A restore or a read replica leaving a member out holds the key of what it takes from what it restores or
     * replicates, as botocore documents the member's default: a CreateDBInstanceReadReplica's
     * {@code rds:DatabaseClass} the class of the instance its SourceDBInstanceIdentifier names, a
     * RestoreDBInstanceFromDBSnapshot's {@code rds:DatabaseClass}, {@code rds:DatabaseEngine} and {@code rds:Piops}
     * what its DB snapshot's or Multi-AZ DB cluster snapshot's record holds, {@code 0}, the generated unset value, for
     * a snapshot whose record holds no value of its Provisioned IOPS, and a
     * RestoreDBInstanceToPointInTime's {@code rds:DatabaseClass} what the record of the automated backup it names
     * holds, or what the instance RDS finds of the resource ID it names recorded, the one its retained backup holds
     * where a live instance of its name holds its ARN now. A member the request gives is read as it is, one
     * holding a blank value gives none, a source the request names by its whole ARN in another Region is the one at
     * that ARN, and a source no record is held of gives nothing.
     */
    @Test
    void aRestoreOrAReplicaTakesTheKeysOfItsSourceWhereItGivesNone() {
        String instance = "arn:aws:rds:us-east-1:123456789012:db:source";
        String west = "arn:aws:rds:us-west-2:123456789012:db:source";
        String snapshot = "arn:aws:rds:us-east-1:123456789012:snapshot:nightly";
        String old = "arn:aws:rds:us-east-1:123456789012:snapshot:old";
        String backup = "arn:aws:rds:us-east-1:123456789012:auto-backup:ab-source";
        String clusterSnapshot = "arn:aws:rds:us-east-1:123456789012:cluster-snapshot:multi-snap";
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "rds";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Optional<String> findByMembers(String type, List<String> members, List<String> names,
                                                  String region) {
                return "db".equals(type) && (List.of("db-SOURCE").equals(names)
                        || List.of("db-RETAINED").equals(names)) ? Optional.of(instance) : Optional.empty();
            }

            @Override
            public Map<String, List<String>> foundRecordedValues(String arn, String type, List<String> members,
                                                                 List<String> names, String region,
                                                                 Collection<String> recorded) {
                // A deleted instance's ARN, held now by a live instance of its name, records what its backup holds.
                return List.of("db-RETAINED").equals(names) && instance.equals(arn) && "us-east-1".equals(region)
                        && List.of("SourceDbiResourceId").equals(members)
                        ? Map.of("DBInstanceClass", List.of("db.t3.large"))
                        : StoredResourceArns.super.foundRecordedValues(arn, type, members, names, region, recorded);
            }

            @Override
            public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
                if (instance.equals(arn) || backup.equals(arn)) {
                    return Map.of("DBInstanceClass", List.of("db.t3.micro"));
                }
                if (west.equals(arn)) {
                    return Map.of("DBInstanceClass", List.of("db.m5.large"));
                }
                if (old.equals(arn)) {
                    return Map.of("DBInstanceClass", List.of("db.t3.small"), "Iops", List.of());
                }
                if (clusterSnapshot.equals(arn)) {
                    return Map.of("DBInstanceClass", List.of("db.m6gd.large"), "Engine", List.of("postgres"));
                }
                return snapshot.equals(arn) ? Map.of("DBInstanceClass", List.of("db.t3.small"),
                        "Engine", List.of("postgres")) : Map.of();
            }
        });
        String replica = "Action=CreateDBInstanceReadReplica&Version=2014-10-31&DBInstanceIdentifier=replica";
        assertEquals(List.of("db.t3.micro"), reading.resolve("rds", "rds:CreateDBInstanceReadReplica",
                formRequest(replica + "&SourceDBInstanceIdentifier=source")).get("rds:DatabaseClass"));
        assertEquals(List.of("db.r5.large"), reading.resolve("rds", "rds:CreateDBInstanceReadReplica",
                formRequest(replica + "&SourceDBInstanceIdentifier=source&DBInstanceClass=db.r5.large"))
                .get("rds:DatabaseClass"));
        assertEquals(List.of("db.t3.micro"), reading.resolve("rds", "rds:CreateDBInstanceReadReplica",
                formRequest(replica + "&SourceDBInstanceIdentifier=source&DBInstanceClass=")).get("rds:DatabaseClass"));
        assertEquals(List.of("db.m5.large"), reading.resolve("rds", "rds:CreateDBInstanceReadReplica",
                formRequest(replica + "&SourceDBInstanceIdentifier=" + west)).get("rds:DatabaseClass"));
        Map<String, List<String>> gone = reading.resolve("rds", "rds:CreateDBInstanceReadReplica",
                formRequest(replica + "&SourceDBInstanceIdentifier=gone"));
        assertTrue(gone == null || !gone.containsKey("rds:DatabaseClass"), String.valueOf(gone));
        Map<String, List<String>> restored = reading.resolve("rds", "rds:RestoreDBInstanceFromDBSnapshot",
                formRequest("Action=RestoreDBInstanceFromDBSnapshot&Version=2014-10-31&DBInstanceIdentifier=back"
                        + "&DBSnapshotIdentifier=nightly"));
        assertEquals(List.of("db.t3.small"), restored.get("rds:DatabaseClass"));
        assertEquals(List.of("postgres"), restored.get("rds:DatabaseEngine"));
        assertEquals(List.of("0"), restored.get("rds:Piops"));
        Map<String, List<String>> unknown = reading.resolve("rds", "rds:RestoreDBInstanceFromDBSnapshot",
                formRequest("Action=RestoreDBInstanceFromDBSnapshot&Version=2014-10-31&DBInstanceIdentifier=back"
                        + "&DBSnapshotIdentifier=old"));
        assertEquals(List.of("db.t3.small"), unknown.get("rds:DatabaseClass"));
        assertEquals(List.of("0"), unknown.get("rds:Piops"));
        Map<String, List<String>> fromCluster = reading.resolve("rds", "rds:RestoreDBInstanceFromDBSnapshot",
                formRequest("Action=RestoreDBInstanceFromDBSnapshot&Version=2014-10-31&DBInstanceIdentifier=back"
                        + "&DBClusterSnapshotIdentifier=multi-snap"));
        assertEquals(List.of("db.m6gd.large"), fromCluster.get("rds:DatabaseClass"));
        assertEquals(List.of("postgres"), fromCluster.get("rds:DatabaseEngine"));
        assertEquals(List.of("0"), fromCluster.get("rds:Piops"));
        Map<String, List<String>> then = reading.resolve("rds", "rds:RestoreDBInstanceToPointInTime",
                formRequest("Action=RestoreDBInstanceToPointInTime&Version=2014-10-31&TargetDBInstanceIdentifier=then"
                        + "&UseLatestRestorableTime=true&SourceDBInstanceAutomatedBackupsArn=" + backup));
        assertEquals(List.of("db.t3.micro"), then.get("rds:DatabaseClass"));
        String byResourceId = "Action=RestoreDBInstanceToPointInTime&Version=2014-10-31"
                + "&TargetDBInstanceIdentifier=then&UseLatestRestorableTime=true&SourceDbiResourceId=";
        assertEquals(List.of("db.t3.micro"), reading.resolve("rds", "rds:RestoreDBInstanceToPointInTime",
                formRequest(byResourceId + "db-SOURCE")).get("rds:DatabaseClass"));
        assertEquals(List.of("db.t3.large"), reading.resolve("rds", "rds:RestoreDBInstanceToPointInTime",
                formRequest(byResourceId + "db-RETAINED")).get("rds:DatabaseClass"));
        Map<String, List<String>> unheld = reading.resolve("rds", "rds:RestoreDBInstanceToPointInTime",
                formRequest(byResourceId + "db-GONE"));
        assertTrue(unheld == null || !unheld.containsKey("rds:DatabaseClass"), String.valueOf(unheld));
    }

    /**
     * Where botocore documents no default for a member, a restore or a read replica leaving it out holds the key of
     * what AWS's emulator builds the resource from: a RestoreDBClusterFromSnapshot's {@code rds:Piops} and
     * {@code rds:DatabaseClass} the IOPS and the class of the cluster's instances its snapshot's record holds, and its
     * {@code rds:StorageSize}, which its request carries no member of, the snapshot's storage, whether it names a
     * Multi-AZ DB cluster snapshot or a DB snapshot by its ARN; a RestoreDBClusterToPointInTime's the source
     * cluster's; a read replica's {@code rds:Piops} and {@code rds:StorageSize} the source instance's; and a
     * RestoreDBInstanceFromDBSnapshot's {@code rds:StorageSize} and {@code rds:DatabaseName} the snapshot's, with
     * {@code rds:MultiAz} {@code false}, the emulator's literal. A member the request gives is read as it is. A
     * snapshot its service holds with none of those values, a DocumentDB cluster snapshot's, gives {@code rds:Piops}
     * {@code 0}, the generated unset value, and no storage or class; one it does not hold gives nothing.
     */
    @Test
    void aRestoreOrAReplicaTakesWhatTheEmulatorBuildsItFromWhereBotocoreGivesNoDefault() {
        String clusterSnapshot = "arn:aws:rds:us-east-1:123456789012:cluster-snapshot:multi-snap";
        String snapshot = "arn:aws:rds:us-east-1:123456789012:snapshot:nightly";
        String cluster = "arn:aws:rds:us-east-1:123456789012:cluster:multi";
        String instance = "arn:aws:rds:us-east-1:123456789012:db:source";
        String document = "arn:aws:rds:us-east-1:123456789012:cluster-snapshot:documents";
        Map<String, Map<String, List<String>>> records = Map.of(
                clusterSnapshot, Map.of("DBClusterInstanceClass", List.of("db.m6gd.large"),
                        "AllocatedStorage", List.of("100")),
                snapshot, Map.of("AllocatedStorage", List.of("120"), "Iops", List.of("1000"),
                        "DBName", List.of("orders")),
                cluster, Map.of("DBClusterInstanceClass", List.of("db.r6gd.large"), "AllocatedStorage", List.of("200"),
                        "Iops", List.of("3000")),
                instance, Map.of("AllocatedStorage", List.of("50"), "Iops", List.of("2000")));
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "rds";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
                return records.getOrDefault(arn, Map.of());
            }

            @Override
            public boolean held(String arn) {
                return records.containsKey(arn) || document.equals(arn);
            }
        });
        String restore = "Action=RestoreDBClusterFromSnapshot&Version=2014-10-31&DBClusterIdentifier=restored"
                + "&Engine=postgres&SnapshotIdentifier=";
        Map<String, List<String>> fromCluster = reading.resolve("rds", "rds:RestoreDBClusterFromSnapshot",
                formRequest(restore + "multi-snap"));
        assertEquals(List.of("100"), fromCluster.get("rds:StorageSize"));
        assertEquals(List.of("0"), fromCluster.get("rds:Piops"));
        assertEquals(List.of("db.m6gd.large"), fromCluster.get("rds:DatabaseClass"));
        Map<String, List<String>> fromInstance = reading.resolve("rds", "rds:RestoreDBClusterFromSnapshot",
                formRequest(restore + snapshot));
        assertEquals(List.of("120"), fromInstance.get("rds:StorageSize"));
        assertEquals(List.of("1000"), fromInstance.get("rds:Piops"));
        assertFalse(fromInstance.containsKey("rds:DatabaseClass"), String.valueOf(fromInstance));
        Map<String, List<String>> asked = reading.resolve("rds", "rds:RestoreDBClusterFromSnapshot",
                formRequest(restore + "multi-snap&Iops=1500&DBClusterInstanceClass=db.r6gd.xlarge"));
        assertEquals(List.of("1500"), asked.get("rds:Piops"));
        assertEquals(List.of("db.r6gd.xlarge"), asked.get("rds:DatabaseClass"));
        assertEquals(List.of("100"), asked.get("rds:StorageSize"));
        assertEquals(Map.of("rds:Piops", List.of("0")), reading.resolve("rds", "rds:RestoreDBClusterFromSnapshot",
                formRequest(restore + "documents")));
        assertNull(reading.resolve("rds", "rds:RestoreDBClusterFromSnapshot", formRequest(restore + "gone")));
        Map<String, List<String>> then = reading.resolve("rds", "rds:RestoreDBClusterToPointInTime",
                formRequest("Action=RestoreDBClusterToPointInTime&Version=2014-10-31&DBClusterIdentifier=then"
                        + "&UseLatestRestorableTime=true&SourceDBClusterIdentifier=multi"));
        assertEquals(List.of("200"), then.get("rds:StorageSize"));
        assertEquals(List.of("3000"), then.get("rds:Piops"));
        assertEquals(List.of("db.r6gd.large"), then.get("rds:DatabaseClass"));
        Map<String, List<String>> replica = reading.resolve("rds", "rds:CreateDBInstanceReadReplica",
                formRequest("Action=CreateDBInstanceReadReplica&Version=2014-10-31&DBInstanceIdentifier=replica"
                        + "&SourceDBInstanceIdentifier=source"));
        assertEquals(List.of("2000"), replica.get("rds:Piops"));
        assertEquals(List.of("50"), replica.get("rds:StorageSize"));
        assertEquals(List.of("false"), replica.get("rds:MultiAz"));
        String back = "Action=RestoreDBInstanceFromDBSnapshot&Version=2014-10-31&DBInstanceIdentifier=back"
                + "&DBSnapshotIdentifier=nightly";
        Map<String, List<String>> restored = reading.resolve("rds", "rds:RestoreDBInstanceFromDBSnapshot",
                formRequest(back));
        assertEquals(List.of("120"), restored.get("rds:StorageSize"));
        assertEquals(List.of("orders"), restored.get("rds:DatabaseName"));
        assertEquals(List.of("false"), restored.get("rds:MultiAz"));
        assertEquals(List.of("true"), reading.resolve("rds", "rds:RestoreDBInstanceFromDBSnapshot",
                formRequest(back + "&MultiAZ=true")).get("rds:MultiAz"));
    }

    /**
     * A key holding the ARN of a resource the request gives by its ID holds the ARN of the resource of that ID:
     * {@code emr-containers:JobTemplateArn}, "the job template arn present in the request", the ARN of the job
     * template StartJobRun's {@code jobTemplateId} gives, built from the ID without a stored lookup. A run started
     * from no template takes none.
     */
    @Test
    void anArnKeyWhoseResourceTheRequestGivesByItsIdHoldsTheArnOfThatResource() throws Exception {
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "emr-containers";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }
        });
        Map<String, List<String>> run = reading.resolve("emr-containers", "emr-containers:StartJobRun",
                webRequest("POST", "/virtualclusters/vc1/jobruns",
                        "{\"clientToken\":\"t\",\"jobTemplateId\":\"tmpl01\"}"));
        assertEquals(List.of("arn:aws:emr-containers:us-east-1:123456789012:/jobtemplates/tmpl01"),
                run.get("emr-containers:JobTemplateArn"));
        Map<String, List<String>> untemplated = reading.resolve("emr-containers", "emr-containers:StartJobRun",
                webRequest("POST", "/virtualclusters/vc1/jobruns", "{\"clientToken\":\"t\"}"));
        assertTrue(untemplated == null || !untemplated.containsKey("emr-containers:JobTemplateArn"),
                String.valueOf(untemplated));
    }

    /**
     * Elastic Beanstalk's {@code From} keys hold the ARN of the resource the member a vendored source names gives:
     * UpdateEnvironment's {@code elasticbeanstalk:FromApplicationVersion} the version its {@code VersionLabel} names
     * and {@code elasticbeanstalk:FromConfigurationTemplate} the template its {@code TemplateName} names, each in the
     * application its {@code ApplicationName} names or, where it names none, in the application of the environment
     * checked; CreateConfigurationTemplate's and CreateEnvironment's {@code elasticbeanstalk:FromSolutionStack} the
     * solution stack their {@code SolutionStackName} names.
     */
    @Test
    void anElasticBeanstalkRequestHoldsTheArnsOfTheVersionTemplateAndStackItNames() {
        IamConditionContextResolver reading = resolverReading(beanstalkHolding(Set.of()));
        String prefix = "arn:aws:elasticbeanstalk:us-east-1:123456789012:";
        String update = "elasticbeanstalk:UpdateEnvironment";
        Map<String, String> form = new LinkedHashMap<>(Map.of("Action", "UpdateEnvironment", "ApplicationName", "shop",
                "EnvironmentName", "prod", "VersionLabel", "v1", "TemplateName", "base"));
        Map<String, List<String>> named = reading.requestConditions(update, new SentRequest(null, form), "us-east-1",
                "123456789012");
        assertEquals(List.of(prefix + "applicationversion/shop/v1"),
                named.get("elasticbeanstalk:FromApplicationVersion"));
        assertEquals(List.of(prefix + "configurationtemplate/shop/base"),
                named.get("elasticbeanstalk:FromConfigurationTemplate"));
        form.remove("ApplicationName");
        Map<String, List<String>> unnamed = reading.requestConditions(update, new SentRequest(null, form),
                "us-east-1", "123456789012");
        String version = "elasticbeanstalk:FromApplicationVersion";
        Map<String, List<String>> checked = reading.withResourceContext(unnamed, update,
                prefix + "environment/shop/prod");
        assertEquals(List.of(prefix + "applicationversion/shop/v1"), checked.get(version));
        assertEquals(List.of(prefix + "configurationtemplate/shop/base"),
                checked.get("elasticbeanstalk:FromConfigurationTemplate"));
        assertEquals(unnamed.get(version),
                reading.withResourceContext(unnamed, update, prefix + "environment/*/prod").get(version));
        assertEquals(named.get(version),
                reading.withResourceContext(named, update, prefix + "environment/other/prod").get(version));
        // An environment of application team/shop is its environment prod, which Elastic Beanstalk holds, not
        // shop/prod of team; with neither held, the application is left open.
        String slashed = prefix + "environment/team/shop/prod";
        assertEquals(List.of(prefix + "applicationversion/team/shop/v1"),
                resolverReading(beanstalkHolding(Set.of("environment team/shop prod"))).withResourceContext(unnamed,
                        update, slashed).get(version));
        assertEquals(unnamed.get(version), reading.withResourceContext(unnamed, update, slashed).get(version));

        String stack = "64bit Amazon Linux 2023 v4.3.0 running Python 3.11";
        assertEquals(List.of("arn:aws:elasticbeanstalk:us-east-1::solutionstack/" + stack),
                reading.requestConditions("elasticbeanstalk:CreateConfigurationTemplate", new SentRequest(null,
                        Map.of("Action", "CreateConfigurationTemplate", "ApplicationName", "shop", "TemplateName", "t",
                                "SolutionStackName", stack)), "us-east-1", "123456789012")
                        .get("elasticbeanstalk:FromSolutionStack"));
        assertEquals(List.of("arn:aws:elasticbeanstalk:us-east-1::solutionstack/" + stack),
                reading.requestConditions("elasticbeanstalk:CreateEnvironment", new SentRequest(null,
                        Map.of("Action", "CreateEnvironment", "ApplicationName", "shop", "EnvironmentName", "prod",
                                "SolutionStackName", stack)), "us-east-1", "123456789012")
                        .get("elasticbeanstalk:FromSolutionStack"));
    }

    /**
     * SES's Mail Manager keys, which its developer guide pairs with what each restricts: a CreateIngressPoint request
     * holds the type it selects as {@code ses:MailManagerIngressPointType}, and the ARNs of the traffic policy and the
     * rule set it attaches by their IDs as {@code ses:MailManagerTrafficPolicyArn} and
     * {@code ses:MailManagerRuleSetArn}; an UpdateIngressPoint request holds those of what it supplies alone, as the
     * guide says a key is "included in the request context only when the corresponding value is supplied".
     */
    @Test
    void aMailManagerIngressPointRequestHoldsTheTypeItSelectsAndTheArnsOfWhatItAttaches() throws Exception {
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ses";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }
        });
        String prefix = "arn:aws:ses:us-east-1:123456789012:mailmanager-";

        assertEquals(Map.of("ses:MailManagerIngressPointType", List.of("OPEN"),
                        "ses:MailManagerRuleSetArn", List.of(prefix + "rule-set/rs-1"),
                        "ses:MailManagerTrafficPolicyArn", List.of(prefix + "traffic-policy/tp-1")),
                reading.resolve("ses", "ses:CreateIngressPoint", webRequest("POST",
                        "/service/MailManagerSvc/operation/CreateIngressPoint", "{\"IngressPointName\":\"in\","
                                + "\"Type\":\"OPEN\",\"RuleSetId\":\"rs-1\",\"TrafficPolicyId\":\"tp-1\"}")));
        assertEquals(Map.of("ses:MailManagerTrafficPolicyArn", List.of(prefix + "traffic-policy/tp-2")),
                reading.resolve("ses", "ses:UpdateIngressPoint", webRequest("POST",
                        "/service/MailManagerSvc/operation/UpdateIngressPoint",
                        "{\"IngressPointId\":\"inp-1\",\"TrafficPolicyId\":\"tp-2\"}")));
    }

    /**
     * A key holding the ARN of another service's resource the request names by its name holds the ARN that service
     * finds it by: {@code ecs:namespace} the ARN of the Cloud Map namespace of that name a Service Connect
     * configuration names, or ListServicesByNamespace lists the services of; in a request a service makes for a
     * caller, the caller's namespace, found in the caller's account alone. A namespace's ARN given is kept as it is,
     * and a name that matches none of the caller's namespaces gives none; a name starting with {@code arn:} that is no
     * whole ARN, or that is the ARN of another type, is a name, which CreateService joins the namespace of that name
     * by.
     */
    @Test
    void anArnKeyNamingAnotherServicesResourceByItsNameHoldsTheArnThatServiceFindsItBy() throws Exception {
        String namespace = "arn:aws:servicediscovery:us-east-1:123456789012:namespace/ns-blue";
        String callers = "arn:aws:servicediscovery:us-east-1:222222222222:namespace/ns-callers";
        String serviceArn = "arn:aws:servicediscovery:us-east-1:123456789012:service/srv-1";
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "servicediscovery";
            }

            // Cloud Map's own requests give a namespace's id, which is never looked up as a name.
            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Optional<String> findNamedByOtherService(String type, String name, String region) {
                return "namespace".equals(type) && "us-east-1".equals(region)
                        && List.of("blue", "arn:aws:servicediscovery", serviceArn).contains(name)
                        ? Optional.of(namespace) : Optional.empty();
            }

            @Override
            public Optional<String> findNamedByOtherServiceInAccount(String type, String name, String account,
                                                                    String region) {
                return "namespace".equals(type) && "blue".equals(name) && "222222222222".equals(account)
                        ? Optional.of(callers) : Optional.empty();
            }
        });
        assertEquals(List.of(namespace), reading.resolve("ecs", "ecs:ListServicesByNamespace",
                webRequest("POST", "/", "{\"namespace\":\"blue\"}")).get("ecs:namespace"));
        String other = "arn:aws:servicediscovery:us-east-1:123456789012:namespace/ns-other";
        assertEquals(List.of(other), reading.resolve("ecs", "ecs:ListServicesByNamespace",
                webRequest("POST", "/", "{\"namespace\":\"" + other + "\"}")).get("ecs:namespace"));
        Map<String, List<String>> gone = reading.resolve("ecs", "ecs:ListServicesByNamespace",
                webRequest("POST", "/", "{\"namespace\":\"gone\"}"));
        assertTrue(gone == null || !gone.containsKey("ecs:namespace"), String.valueOf(gone));
        String arnLike = "{\"serviceName\":\"api\",\"taskDefinition\":\"web\","
                + "\"serviceConnectConfiguration\":{\"enabled\":true,\"namespace\":\"arn:aws:servicediscovery\"}}";
        assertEquals(List.of(namespace), reading.resolve("ecs", "ecs:CreateService",
                webRequest("POST", "/", arnLike)).get("ecs:namespace"));
        assertEquals(List.of(namespace), reading.resolve("ecs", "ecs:CreateService",
                webRequest("POST", "/", arnLike.replace("\"arn:aws:servicediscovery\"", "\"" + serviceArn + "\"")))
                .get("ecs:namespace"));
        String service = "{\"serviceName\":\"api\",\"taskDefinition\":\"web\","
                + "\"serviceConnectConfiguration\":{\"enabled\":true,\"namespace\":\"blue\"}}";
        assertEquals(List.of(namespace), reading.resolve("ecs", "ecs:CreateService",
                webRequest("POST", "/", service)).get("ecs:namespace"));
        assertEquals(List.of(namespace), reading.resolve("ecs", "ecs:UpdateService",
                webRequest("POST", "/", service.replace("serviceName", "service"))).get("ecs:namespace"));
        assertEquals(List.of(callers), reading.jsonRequestConditions("ecs:CreateService", mapper.readTree(service),
                "us-east-1", "222222222222").get("ecs:namespace"));
    }

    /**
     * A key a service reads itself, which the table gives the request as the ARN of another service's resource, holds
     * that service's ARN as the table's own reading does: {@code s3:x-amz-server-side-encryption-aws-kms-key-id} the
     * ARN of the KMS key a write names by its ID, an alias or the alias's ARN, which KMS finds in the request's Region
     * and account, or in those given, where S3 reads the key: a write's bucket's Region, and a part's upload's
     * initiator's account. An ARN of a key is kept as it is. A name KMS finds no key by gives none, and the request's
     * other keys are kept.
     */
    @Test
    void aKeyAServiceReadsItselfHoldsTheArnOfTheResourceTheTableGivesIt() {
        String key = "arn:aws:kms:us-east-1:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        String theirs = "arn:aws:kms:us-east-1:222222222222:key/theirs";
        String european = "arn:aws:kms:eu-west-1:123456789012:key/european";
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "kms";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return findInAccount(type, names, "123456789012", region);
            }

            @Override
            public Optional<String> findInAccount(String type, List<String> names, String account, String region) {
                List<String> naming = List.of("1234abcd-12ab-34cd-56ef-1234567890ab", "alias/team",
                        "arn:aws:kms:us-east-1:123456789012:alias/team");
                if (!"key".equals(type)) {
                    return Optional.empty();
                }
                if (!"us-east-1".equals(region)) {
                    return "eu-west-1".equals(region) && "123456789012".equals(account)
                            && "alias/team".equals(names.getFirst()) ? Optional.of(european) : Optional.empty();
                }
                if ("222222222222".equals(account)) {
                    return "alias/team".equals(names.getFirst()) ? Optional.of(theirs) : Optional.empty();
                }
                return naming.contains(names.getFirst()) ? Optional.of(key) : Optional.empty();
            }
        });
        String sseKms = "s3:x-amz-server-side-encryption-aws-kms-key-id";
        for (String named : List.of("1234abcd-12ab-34cd-56ef-1234567890ab", "alias/team",
                "arn:aws:kms:us-east-1:123456789012:alias/team", key)) {
            assertEquals(Map.of("s3:x-amz-server-side-encryption", List.of("aws:kms"), sseKms, List.of(key)),
                    reading.withFoundResourceArns("s3:PutObject", Map.of("s3:x-amz-server-side-encryption",
                            List.of("aws:kms"), sseKms, List.of(named))), named);
        }
        String other = "arn:aws:kms:us-east-1:123456789012:key/other";
        assertEquals(Map.of(sseKms, List.of(other)),
                reading.withFoundResourceArns("s3:CopyObject", Map.of(sseKms, List.of(other))));
        assertEquals(Map.of("s3:x-amz-server-side-encryption", List.of("aws:kms")),
                reading.withFoundResourceArns("s3:CreateMultipartUpload", Map.of("s3:x-amz-server-side-encryption",
                        List.of("aws:kms"), sseKms, List.of("alias/gone"))));
        // A part reads its upload's key in the account of the upload's initiator, and a write in its bucket's Region.
        assertEquals(Map.of(sseKms, List.of(theirs)), reading.withFoundResourceArns("s3:PutObject",
                Map.of(sseKms, List.of("alias/team")), "222222222222", null));
        assertEquals(Map.of(sseKms, List.of(european)), reading.withFoundResourceArns("s3:PutObject",
                Map.of(sseKms, List.of("alias/team")), null, "eu-west-1"));
        assertEquals(Map.of(sseKms, List.of(european)), reading.withFoundResourceArns("s3:PutObject",
                Map.of(sseKms, List.of("alias/team")), "123456789012", "eu-west-1"));
        assertEquals(Map.of(sseKms, List.of(key)), reading.withFoundResourceArns("s3:PutObject",
                Map.of(sseKms, List.of("alias/team")), null, null));
        Map<String, List<String>> unread = Map.of(sseKms, List.of("alias/team"));
        assertSame(unread, reading.withFoundResourceArns("s3:GetObject", unread));
        assertNull(reading.withFoundResourceArns("s3:PutObject", null));
    }

    /**
     * The request condition key table decides which requests offer a creation's encryption keys, not the action a
     * request is checked as: a CopyObject's check of its source as {@code s3:GetObject} reads the KMS key its encryption
     * header names as its entry reads it, found where S3 reads it, in the bucket's Region, as its check as
     * {@code s3:PutObject} does. A GetObject sending the same headers, whose entry reads neither, offers neither key.
     */
    @Test
    @SuppressWarnings("unchecked")
    void theTableDecidesWhichRequestsOfferACreationsEncryptionKeysWhateverActionTheyAreCheckedAs() {
        String european = "arn:aws:kms:eu-west-1:123456789012:key/european";
        String eastern = "arn:aws:kms:us-east-1:123456789012:key/eastern";
        StoredResourceArns keys = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "kms";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return findInAccount(type, names, "123456789012", region);
            }

            @Override
            public Optional<String> findInAccount(String type, List<String> names, String account, String region) {
                if (!"key".equals(type) || !"alias/team".equals(names.getFirst())) {
                    return Optional.empty();
                }
                return "eu-west-1".equals(region) ? Optional.of(european) : Optional.of(eastern);
            }
        };
        Instance<StoredResourceArns> stored = mock(Instance.class);
        when(stored.iterator()).thenAnswer(invocation -> List.of(keys).iterator());
        Instance<S3Service> s3 = mock(Instance.class);
        when(s3.isResolvable()).thenReturn(true);
        when(s3.get()).thenReturn(s3Service);
        when(s3Service.findBucketRegion("bucket")).thenReturn(Optional.of("eu-west-1"));
        IamConditionContextResolver reading = new IamConditionContextResolver(mock(Instance.class),
                mock(Instance.class), s3, mock(Instance.class), mock(Instance.class), spellings(), stored,
                mock(Instance.class), requestContext, new RegionResolver("us-east-1", "123456789012"), config, null,
                serviceCatalog, Clock.systemUTC());
        String sseKms = "s3:x-amz-server-side-encryption-aws-kms-key-id";
        ContainerRequestContext copy = s3Request("/bucket/object", "");
        when(copy.getHeaderString("x-amz-copy-source")).thenReturn("/source/object");
        when(copy.getHeaderString("x-amz-server-side-encryption")).thenReturn("aws:kms");
        when(copy.getHeaderString(sseKms.substring("s3:".length()))).thenReturn("alias/team");

        assertEquals(List.of(european), reading.resolve("s3", "s3:PutObject", "s3:CopyObject", copy).get(sseKms));
        assertEquals(List.of(european), reading.resolve("s3", "s3:GetObject", "s3:CopyObject", copy).get(sseKms));

        ContainerRequestContext get = s3Request("/bucket/object", "");
        when(get.getHeaderString("x-amz-server-side-encryption")).thenReturn("aws:kms");
        when(get.getHeaderString(sseKms.substring("s3:".length()))).thenReturn("alias/team");
        Map<String, List<String>> read = reading.resolve("s3", "s3:GetObject", "s3:GetObject", get);
        assertTrue(read == null || !read.containsKey(sseKms), String.valueOf(read));
    }

    @Test
    void aBrowserPostsFieldsGiveTheKeysOfTheHeadersTheyAreAndACreationsOwnReadingTheResourceItNames() {
        String post = IamAuthorizedActions.postObjectFields();
        Map<String, String> fields = Map.of("x-amz-server-side-encryption", "aws:kms",
                "x-amz-server-side-encryption-aws-kms-key-id", "alias/team",
                "x-amz-website-redirect-location", "/moved.html", "policy", "ignored",
                "if-none-match", "*", "x-amz-acl", "public-read");
        Function<String, String> formFields = name -> IamAuthorizedActions.postObjectFormField(name)
                ? fields.get(name.toLowerCase(Locale.ROOT)) : null;

        Map<String, List<String>> all = IamConditionContextResolver.headerConditions(post, false, formFields);

        assertEquals(List.of("aws:kms"), all.get("s3:x-amz-server-side-encryption"));
        assertEquals(List.of("alias/team"), all.get("s3:x-amz-server-side-encryption-aws-kms-key-id"));
        assertEquals(List.of("/moved.html"), all.get("s3:x-amz-website-redirect-location"));
        // The POST Object page names no If-None-Match or x-amz-acl form field (its ACL field is acl).
        assertFalse(all.containsKey("s3:if-none-match"));
        assertFalse(all.containsKey("s3:x-amz-acl"));
        assertEquals(List.of("*"), IamConditionContextResolver.headerConditions(post, false,
                name -> fields.get(name.toLowerCase(Locale.ROOT))).get("s3:if-none-match"));
        assertEquals(Set.of("s3:x-amz-server-side-encryption-aws-kms-key-id"),
                IamConditionContextResolver.headerConditions(post, true, formFields).keySet());
        assertEquals(Map.of(), IamConditionContextResolver.headerConditions(post, false, name -> " "));
    }

    /**
     * Every resource the request condition key table gives a key holding an ARN reads as the request resources table
     * reads one, of the type it names, as the type of another service it names, which that service finds, or as a type
     * of the action's namespace and the place of the key's format holding its ID; none is of an action whose request is
     * read from a form or parameters alone.
     */
    @Test
    void everyResourceTheTableGivesAnArnKeyIsOneTheRequestResourcesTableReads() {
        int read = 0;
        int found = 0;
        int placed = 0;
        for (Map.Entry<String, JsonNode> action : RequestConditionKeys.section("arnKeyResources").properties()) {
            for (Map.Entry<String, JsonNode> key : action.getValue().properties()) {
                String type = JsonNodes.asText(key.getValue().path("type"));
                RequestResourceMembers.Resource resource = RequestConditionKeys.arnResource(action.getKey(),
                        key.getKey());
                if (key.getValue().has("place")) {
                    assertNull(resource);
                    String namespace = action.getKey().substring(0, action.getKey().indexOf(':'));
                    assertEquals(new RequestConditionKeys.PlacedResource(namespace, type,
                            JsonNodes.asText(key.getValue().path("place"))),
                            RequestConditionKeys.placedResource(action.getKey(), key.getKey()));
                    placed++;
                    continue;
                }
                if (key.getValue().has("namespace")) {
                    assertNull(resource);
                    assertEquals(new RequestConditionKeys.FoundResource(
                            JsonNodes.asText(key.getValue().path("namespace")), type),
                            RequestConditionKeys.foundResource(action.getKey(), key.getKey()));
                    found++;
                    continue;
                }
                assertNull(RequestConditionKeys.foundResource(action.getKey(), key.getKey()));
                assertNull(RequestConditionKeys.placedResource(action.getKey(), key.getKey()));
                assertEquals(List.of(type), resource.types());
                read++;
            }
        }
        assertEquals(57, read);
        assertEquals(7, found);
        assertEquals(4, placed);
        assertEquals(new RequestConditionKeys.FoundResource("kms", "key"), RequestConditionKeys.foundResource(
                "s3:CreateMultipartUpload", "s3:x-amz-server-side-encryption-aws-kms-key-id"));
        assertEquals(new RequestConditionKeys.FoundResource("kms", "key"), RequestConditionKeys.foundResource(
                "s3express:CreateSession", "s3express:x-amz-server-side-encryption-aws-kms-key-id"));
        assertNull(RequestConditionKeys.arnResource("ecs:RunTask", "ecs:task"));
        // The requests read from a Query form or a URL's parameters alone name none by a name: STS's trust forms,
        // EC2 Instance Connect's tunnels and Session Manager's channels.
        RequestConditionKeys.section("arnKeyResources").propertyStream().map(Map.Entry::getKey).forEach(action ->
                assertFalse(action.startsWith("sts:") || action.startsWith("ec2-instance-connect:")
                        || action.startsWith("ssmmessages:"), action));
    }

    /**
     * Every companion the authorized-actions table checks on a key's resource has that key placed in the operation's
     * request by the request condition key table; without it, the companion would never be checked.
     */
    @Test
    void everyCompanionCheckedOnAKeysResourceHasThatKeyPlaced() {
        JsonNode companions = VendoredResources.read("aws/iam-authorized-actions.json", "authorized actions",
                input -> JacksonConfig.jsonMapper().readTree(input)).path("companions");
        int keyed = 0;
        for (Map.Entry<String, JsonNode> namespace : companions.properties()) {
            for (String operation : namespace.getValue().propertyNames()) {
                String action = namespace.getKey() + ":" + operation;
                for (IamAuthorizedActions.Companion companion : IamAuthorizedActions.companions(action)) {
                    if (companion.keyResource() != null) {
                        assertNotNull(RequestConditionKeys.placedResource(action, companion.keyResource()),
                                action + " " + companion.keyResource());
                        keyed++;
                    }
                }
            }
        }
        assertTrue(keyed > 0);
    }


    /**
     * A check on the open ARN of a type the request makes is made once for each resource of it the service says the
     * request makes, with the generated keys that resource will hold in place of the context's own, the request's
     * other keys kept; two holding the same keys are checked once. A named resource, another account's open ARN, and
     * a type the request makes none of keep their contexts.
     */
    @Test
    void eachResourceARequestMakesIsCheckedOnTheKeysItWillHold() {
        Volume root = madeVolume(true);
        Volume data = madeVolume(false);
        NetworkInterface placed = new NetworkInterface();
        placed.setSubnetId("subnet-a");
        placed.setVpcId("vpc-a");
        placed.setAvailabilityZone("us-east-1a");
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ec2";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public PlannedResources.Plan planned(String operation, Map<String, String> request, String region) {
                return "ec2:RunInstances".equals(operation) && "ami-1".equals(request.get("ImageId"))
                        ? plan(root, data, madeVolume(false), placed) : PlannedResources.Plan.NONE;
            }
        });
        String own = "arn:aws:ec2:us-east-1:123456789012:";
        Map<String, String> form = Map.of("ImageId", "ami-1");
        List<Map<String, List<String>>> contexts = List.of(Map.of("ec2:Encrypted", List.of("stale"),
                "ec2:KmsKeyId", List.of("stale"), "aws:RequestTag/Team", List.of("payments")));

        List<Map<String, List<String>>> volumes = reading.withMadeResources("ec2:RunInstances",
                own + "volume/*", "us-east-1", "123456789012", form, contexts);
        assertEquals(2, volumes.size());
        assertEquals(List.of("true"), volumes.get(0).get("ec2:Encrypted"));
        assertEquals(List.of("false"), volumes.get(1).get("ec2:Encrypted"));
        for (Map<String, List<String>> volume : volumes) {
            assertEquals(List.of("us-east-1a"), volume.get("ec2:AvailabilityZone"));
            assertEquals(List.of("gp3"), volume.get("ec2:VolumeType"));
            assertEquals(List.of("payments"), volume.get("aws:RequestTag/Team"));
            assertFalse(volume.containsKey("ec2:VolumeID"));
            assertFalse(volume.containsKey("ec2:KmsKeyId"));
        }

        List<Map<String, List<String>>> interfaces = reading.withMadeResources("ec2:RunInstances",
                own + "network-interface/*", "us-east-1", "123456789012", form, contexts);
        assertEquals(1, interfaces.size());
        assertEquals(List.of(own + "subnet/subnet-a"), interfaces.getFirst().get("ec2:Subnet"));
        assertEquals(List.of(own + "vpc/vpc-a"), interfaces.getFirst().get("ec2:Vpc"));
        assertEquals(List.of("us-east-1a"), interfaces.getFirst().get("ec2:AvailabilityZone"));

        for (String kept : List.of(own + "volume/vol-1", "arn:aws:ec2:us-east-1:222222222222:volume/*",
                own + "instance/*")) {
            assertSame(contexts, reading.withMadeResources("ec2:RunInstances", kept, "us-east-1",
                    "123456789012", form, contexts), kept);
        }
        assertSame(contexts, reading.withMadeResources("ec2:RunInstances", own + "volume/*", "us-east-1",
                "123456789012", Map.of("ImageId", "ami-2"), contexts));
    }

    /**
     * A volume a request makes is checked on its size, IOPS and throughput, and on the snapshot it is made from as
     * that snapshot's ARN, each read from the member botocore gives it ({@code Size}, {@code Iops},
     * {@code Throughput}, {@code SnapshotId}). A volume made with none of IOPS, throughput or snapshot, as Describe
     * answers it, carries none of those keys.
     */
    @Test
    void aVolumeARequestMakesIsCheckedOnItsSizeIopsThroughputAndParentSnapshot() {
        Volume restored = madeVolume(false);
        restored.setVolumeType("io1");
        restored.setSize(100);
        restored.setIops(3000);
        restored.setSnapshotId("snap-1");
        Volume throughputOnly = madeVolume(false);
        throughputOnly.setSize(8);
        throughputOnly.setThroughput(125);
        Volume plain = madeVolume(false);
        plain.setVolumeType("gp2");
        plain.setSize(8);
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ec2";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public PlannedResources.Plan planned(String operation, Map<String, String> request, String region) {
                return plan(restored, throughputOnly, plain);
            }
        });
        List<Map<String, List<String>>> contexts = List.of(Map.of("ec2:VolumeSize", List.of("stale"),
                "ec2:VolumeIops", List.of("stale"), "ec2:ParentSnapshot", List.of("stale")));

        List<Map<String, List<String>>> volumes = reading.withMadeResources("ec2:RunInstances",
                "arn:aws:ec2:us-east-1:123456789012:volume/*", "us-east-1", "123456789012", Map.of(), contexts);
        assertEquals(3, volumes.size());
        assertEquals(List.of("100"), volumes.get(0).get("ec2:VolumeSize"));
        assertEquals(List.of("3000"), volumes.get(0).get("ec2:VolumeIops"));
        assertEquals(List.of("arn:aws:ec2:us-east-1::snapshot/snap-1"), volumes.get(0).get("ec2:ParentSnapshot"));
        assertFalse(volumes.get(0).containsKey("ec2:VolumeThroughput"));
        assertEquals(List.of("8"), volumes.get(1).get("ec2:VolumeSize"));
        assertEquals(List.of("125"), volumes.get(1).get("ec2:VolumeThroughput"));
        assertFalse(volumes.get(1).containsKey("ec2:VolumeIops"));
        assertFalse(volumes.get(1).containsKey("ec2:ParentSnapshot"));
        assertEquals(List.of("8"), volumes.get(2).get("ec2:VolumeSize"));
        for (String key : List.of("ec2:VolumeIops", "ec2:VolumeThroughput", "ec2:ParentSnapshot")) {
            assertFalse(volumes.get(2).containsKey(key), key);
        }
    }

    /** A gp3 volume in us-east-1a, encrypted or not, without the id it is given when made. */
    /**
     * Only the service of the action's own namespace is asked what a request makes, and only of a type the
     * request-resources table gives the action as one it makes or uses: an action making no volume, and another
     * service's action, keep their contexts whatever EC2 would answer.
     */
    @Test
    void whatARequestMakesIsAskedOfItsOwnServiceForATypeTheTableSaysItMakes() {
        Volume made = madeVolume(true);
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ec2";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public PlannedResources.Plan planned(String operation, Map<String, String> request, String region) {
                return plan(made);
            }
        });
        String volumes = "arn:aws:ec2:us-east-1:123456789012:volume/*";
        List<Map<String, List<String>>> contexts = List.of(Map.of());

        assertEquals(List.of("true"), reading.withMadeResources("ec2:CreateVolume", volumes, "us-east-1",
                "123456789012", Map.of(), contexts).getFirst().get("ec2:Encrypted"));
        assertSame(contexts, reading.withMadeResources("ec2:StopInstances", volumes, "us-east-1", "123456789012",
                Map.of(), contexts));
        assertSame(contexts, reading.withMadeResources("workspaces-instances:ModifyVolume", volumes, "us-east-1",
                "123456789012", Map.of(), contexts));
    }

    /**
     * A resource's record keys are read for the actions of a service the Service Reference lists them for, whatever
     * service the request is of: an EC2 volume's {@code ec2:VolumeType} for {@code ec2:ModifyVolume}, read from the
     * record EC2 holds for the caller, but not for {@code workspaces-instances:ModifyVolume}, whose service lists no
     * key of EC2's, nor for another account's volume, which the caller's EC2 holds no record of.
     */
    @Test
    void aRecordKeyIsReadForTheActionsOfAServiceListingIt() {
        when(ec2Service.heldResources("us-east-1", "volume", List.of("vol-1")))
                .thenReturn(Map.of("vol-1", madeVolume(false)));
        IamConditionContextResolver reading = resolverReading(new Ec2StoredResourceArns(ec2Service,
                new RegionResolver("us-east-1", "123456789012")));
        String volume = "arn:aws:ec2:us-east-1:123456789012:volume/vol-1";

        assertEquals(List.of("gp3"), reading.resourceKeys("ec2:ModifyVolume", volume).get("ec2:VolumeType"));
        Map<String, List<String>> other = reading.resourceKeys("workspaces-instances:ModifyVolume", volume);
        assertTrue(other == null || !other.containsKey("ec2:VolumeType"), String.valueOf(other));
        Map<String, List<String>> foreign = reading.resourceKeys("ec2:ModifyVolume",
                "arn:aws:ec2:us-east-1:222222222222:volume/vol-1");
        assertTrue(foreign == null || !foreign.containsKey("ec2:VolumeType"), String.valueOf(foreign));
    }

    private static Volume madeVolume(boolean encrypted) {
        Volume volume = new Volume();
        volume.setAvailabilityZone("us-east-1a");
        volume.setVolumeType("gp3");
        volume.setEncrypted(encrypted);
        return volume;
    }

    /** A resolver whose only finder of stored resources is {@code stored}. */
    private IamConditionContextResolver resolverReading(StoredResourceArns stored) {
        return resolverReading(stored, Clock.systemUTC());
    }

    /** A resolver whose only finder of stored resources is {@code stored}, its present time {@code clock}'s. */
    private IamConditionContextResolver resolverReading(StoredResourceArns stored, Clock clock) {
        return resolverReading(stored, clock, mock(Instance.class));
    }

    /** A resolver whose only finder of stored resources is {@code stored}, its tagging store {@code tagging}. */
    @SuppressWarnings("unchecked")
    private IamConditionContextResolver resolverReading(StoredResourceArns stored, TaggingStoreTags tagging) {
        Instance<TaggingStoreTags> store = mock(Instance.class);
        when(store.isResolvable()).thenReturn(true);
        when(store.get()).thenReturn(tagging);
        return resolverReading(stored, Clock.systemUTC(), store);
    }

    private IamConditionContextResolver resolverReading(StoredResourceArns stored, Clock clock,
                                                        Instance<TaggingStoreTags> taggingStore) {
        @SuppressWarnings("unchecked")
        Instance<StoredResourceArns> instance = mock(Instance.class);
        when(instance.iterator()).thenAnswer(invocation -> List.of(stored).iterator());
        return new IamConditionContextResolver(mock(Instance.class), mock(Instance.class), mock(Instance.class),
                mock(Instance.class), mock(Instance.class),
                spellings(), instance, taggingStore, requestContext, new RegionResolver("us-east-1", "123456789012"),
                config, null, serviceCatalog, clock);
    }

    /**
     * {@code kms:TrailingDaysWithoutKeyUsage} is read from the record of the key DisableKey and ScheduleKeyDeletion
     * act on, the whole days since its last use, rounded down; an action taking no such key reads none, and a key KMS
     * holds no record of gives none.
     */
    /** The zone and tenancy of an instance a request makes are read from the placement it will hold. */
    @Test
    void aMadeInstancesZoneAndTenancyAreReadFromItsPlacementAndItsMetadataKeysFromItsMetadataOptions() {
        // Qualified: this class imports CDI's Instance.
        io.floci.aws.services.ec2.model.Instance launched = new io.floci.aws.services.ec2.model.Instance();
        launched.setInstanceType("t3.micro");
        Placement placement = new Placement("us-east-1b");
        placement.setAvailabilityZoneId("use1-az2");
        placement.setTenancy("dedicated");
        launched.setPlacement(placement);
        LaunchTemplateData.MetadataOptions metadata = new LaunchTemplateData.MetadataOptions();
        metadata.setInstanceMetadataTags("enabled");
        metadata.setHttpTokens("required");
        launched.setMetadataOptions(metadata);
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ec2";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public PlannedResources.Plan planned(String operation, Map<String, String> request, String region) {
                return "ec2:CreateFleet".equals(operation) ? plan(launched) : PlannedResources.Plan.NONE;
            }
        });
        List<Map<String, List<String>>> instances = reading.withMadeResources("ec2:CreateFleet",
                "arn:aws:ec2:us-east-1:123456789012:instance/*", "us-east-1", "123456789012", Map.of(),
                List.of(Map.of()));
        assertEquals(1, instances.size());
        assertEquals(List.of("us-east-1b"), instances.getFirst().get("ec2:AvailabilityZone"));
        assertEquals(List.of("use1-az2"), instances.getFirst().get("ec2:AvailabilityZoneId"));
        assertEquals(List.of("dedicated"), instances.getFirst().get("ec2:Tenancy"));
        assertEquals(List.of("enabled"), instances.getFirst().get("ec2:InstanceMetadataTags"));
        assertEquals(List.of("required"), instances.getFirst().get("ec2:MetadataHttpTokens"));
        assertEquals(List.of("t3.micro"), instances.getFirst().get("ec2:InstanceType"));
    }

    /**
     * {@code elasticbeanstalk:InApplication} holds the ARN of the application an environment, an application version
     * or a configuration template lies in, read from the resource's ARN with no record of it, and none for an
     * application or an environment whose application the ARN leaves open. Where names holding a {@code /} let the ARN
     * split several ways, the application is the one Elastic Beanstalk holds the resource in or, for one not made yet,
     * the one of those it holds; none where it holds neither.
     */
    @Test
    void anElasticBeanstalkResourcesApplicationIsReadFromItsArn() {
        IamConditionContextResolver reading = resolverReading(beanstalkHolding(Set.of()));
        String prefix = "arn:aws:elasticbeanstalk:us-east-1:123456789012:";
        String update = "elasticbeanstalk:UpdateEnvironment";
        String deleteVersion = "elasticbeanstalk:DeleteApplicationVersion";
        assertEquals(Map.of("elasticbeanstalk:InApplication", List.of(prefix + "application/shop")),
                reading.resourceKeys(update, prefix + "environment/shop/prod"));
        assertEquals(Map.of("elasticbeanstalk:InApplication", List.of(prefix + "application/shop")),
                reading.resourceKeys(deleteVersion, prefix + "applicationversion/shop/v1"));
        assertNull(reading.resourceKeys("elasticbeanstalk:UpdateApplication", prefix + "application/shop"));
        assertNull(reading.resourceKeys(update, prefix + "environment/*/prod"));

        // Version c/d of application a/b, or a not made yet in a/b, never b/c/d of a or d of a/b/c.
        String version = prefix + "applicationversion/a/b/c/d";
        assertNull(reading.resourceKeys(deleteVersion, version));
        assertEquals(Map.of("elasticbeanstalk:InApplication", List.of(prefix + "application/a/b")),
                resolverReading(beanstalkHolding(Set.of("applicationversion a/b c/d", "application a",
                        "application a/b", "application a/b/c"))).resourceKeys(deleteVersion, version));
        assertEquals(Map.of("elasticbeanstalk:InApplication", List.of(prefix + "application/a/b")),
                resolverReading(beanstalkHolding(Set.of("application a/b")))
                        .resourceKeys("elasticbeanstalk:CreateApplicationVersion", version));
        assertNull(resolverReading(beanstalkHolding(Set.of("application a", "application a/b")))
                .resourceKeys("elasticbeanstalk:CreateApplicationVersion", version));
        assertEquals(Map.of("elasticbeanstalk:InApplication", List.of(prefix + "application/team/shop")),
                resolverReading(beanstalkHolding(Set.of("environment team/shop prod", "application team")))
                        .resourceKeys(update, prefix + "environment/team/shop/prod"));
    }

    /**
     * {@code sso:PrimaryRegion} holds the primary Region of the IAM Identity Center instance: of the instance a request
     * names, and of the one the ARN of an application, a permission set or a trusted token issuer names, as IAM
     * Identity Center holds it; none for a resource of an instance it does not hold. An application's own key is
     * still read from the application.
     */
    @Test
    void anIdentityCenterResourcesPrimaryRegionIsReadFromTheInstanceItsArnNames() {
        String instance = "arn:aws:sso:::instance/ssoins-1111111111111111";
        String application = "arn:aws:sso::123456789012:application/ssoins-1111111111111111/apl-2222222222222222";
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "sso";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Optional<Object> heldRecord(String arn) {
                if (instance.equals(arn)) {
                    return Optional.of(Map.of("PrimaryRegion", "eu-west-1"));
                }
                return application.equals(arn) ? Optional.of(Map.of("ApplicationAccount", "123456789012"))
                        : Optional.empty();
            }
        });
        List<String> region = List.of("eu-west-1");
        assertEquals(Map.of("sso:PrimaryRegion", region), reading.resourceKeys("sso:DescribeInstance", instance));
        assertEquals(Map.of("sso:PrimaryRegion", region, "sso:ApplicationAccount", List.of("123456789012")),
                reading.resourceKeys("sso:DescribeApplication", application));
        assertEquals(Map.of("sso:PrimaryRegion", region), reading.resourceKeys("sso:DescribePermissionSet",
                "arn:aws:sso:::permissionSet/ssoins-1111111111111111/ps-3333333333333333"));
        assertEquals(Map.of("sso:PrimaryRegion", region), reading.resourceKeys("sso:DescribeTrustedTokenIssuer",
                "arn:aws:sso::123456789012:trustedTokenIssuer/ssoins-1111111111111111/tti-4444"));
        assertNull(reading.resourceKeys("sso:DescribePermissionSet",
                "arn:aws:sso:::permissionSet/ssoins-9999999999999999/ps-3333333333333333"));
    }

    /**
     * An Elastic Beanstalk stored resource reader holding the resources {@code held} names, each as its type, its
     * application's name and the name of its own beside it (a version's label, an environment's name).
     */
    private static StoredResourceArns beanstalkHolding(Set<String> held) {
        return new StoredResourceArns() {
            @Override
            public String namespace() {
                return "elasticbeanstalk";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public boolean holds(String type, Map<String, String> values) {
                String own = Objects.requireNonNullElse(values.get("VersionLabel"),
                        Objects.requireNonNullElse(values.get("EnvironmentName"), ""));
                return "123456789012".equals(values.get("Account"))
                        && held.contains((type + " " + values.get("ApplicationName") + " " + own).strip());
            }
        };
    }

    @Test
    void aKmsKeysTrailingDaysWithoutUsageAreReadFromItsRecord() {
        String key = "arn:aws:kms:us-east-1:123456789012:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        Instant now = Instant.parse("2026-04-30T12:00:00Z");
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "kms";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Optional<String> recorded(String arn, String member) {
                return Optional.ofNullable(key.equals(arn) ? Map.of("KeyCreationDate", "2025-01-01T00:00:00Z",
                        "TrackingStartDate", "2025-06-01T00:00:00Z",
                        "KeyLastUsage.Timestamp", "2026-01-30T18:00:00Z").get(member) : null);
            }
        }, Clock.fixed(now, ZoneOffset.UTC));

        assertEquals(List.of("89"), reading.resourceKeys("kms:DisableKey", key)
                .get("kms:TrailingDaysWithoutKeyUsage"));
        assertEquals(List.of("89"), reading.resourceKeys("kms:ScheduleKeyDeletion", key)
                .get("kms:TrailingDaysWithoutKeyUsage"));
        assertNull(reading.resourceKeys("kms:EnableKey", key));
        assertNull(reading.resourceKeys("kms:DisableKey", key.replace("1234abcd", "99999999")));
    }

    @Test
    void ec2MainPortAccountlessImageReadsCallerTags() {
        when(ec2Service.heldTags("123456789012", "us-east-1", "image", "ami-0123456789"))
                .thenReturn(List.of(new Tag("Team", "payments")));
        Map<String, List<String>> context = ec2ResourceContext(resolver, "ec2:ModifyImageAttribute",
                "arn:aws:ec2:us-east-1::image/ami-0123456789", "us-east-1", "123456789012", Map.of());
        assertEquals(List.of("payments"), context.get("aws:ResourceTag/Team"));
    }

    @Test
    void ec2MainPortAccountlessImageRetainsGeneratedResourceKeys() {
        String image = "ami-0123456789";
        when(ec2Service.heldTags("123456789012", "us-east-1", "image", image))
                .thenReturn(List.of(new Tag("Team", "payments")));
        when(ec2Service.heldResources("us-east-1", "image", List.of(image))).thenReturn(Map.of(image,
                Map.of("ImageId", image, "OwnerId", "123456789012", "Public", false)));
        Map<String, List<String>> context = ec2ResourceContext(resolver, "ec2:ModifyImageAttribute",
                "arn:aws:ec2:us-east-1::image/" + image, "us-east-1", "123456789012",
                Map.of("ec2:Owner", List.of("stale"), "ec2:Public", List.of("true"),
                        "aws:ResourceTag/Team", List.of("stale")));
        assertEquals(List.of(image), context.get("ec2:ImageID"));
        assertEquals(List.of("123456789012"), context.get("ec2:Owner"));
        assertEquals(List.of("false"), context.get("ec2:Public"));
        assertEquals(List.of("payments"), context.get("aws:ResourceTag/Team"));
    }

    /**
     * {@code ec2:Owner}, which the Service Authorization Reference gives as "amazon, aws-marketplace, or an AWS account
     * ID", is an image's owner alias where it has one, as Amazon's catalog images do, and its owner's account where it
     * has none, as an image the caller registers.
     */
    @Test
    void anImagesOwnerKeyIsItsOwnerAliasElseItsOwnersAccount() {
        Image amazon = new Image();
        amazon.setImageId("ami-amazon");
        amazon.setOwnerId("137112412989");
        amazon.setImageOwnerAlias("amazon");
        Image own = new Image();
        own.setImageId("ami-own");
        own.setOwnerId("123456789012");
        own.setImageOwnerAlias(null);
        own.setPublic(false);
        for (Image image : List.of(amazon, own)) {
            when(ec2Service.heldResources("us-east-1", "image", List.of(image.getImageId())))
                    .thenReturn(Map.of(image.getImageId(), image));
        }

        Map<String, List<String>> fromAmazon = ec2ResourceContext(resolver, "ec2:RunInstances",
                "arn:aws:ec2:us-east-1::image/ami-amazon", "us-east-1", "123456789012", Map.of());
        Map<String, List<String>> fromOwn = ec2ResourceContext(resolver, "ec2:RunInstances",
                "arn:aws:ec2:us-east-1::image/ami-own", "us-east-1", "123456789012", Map.of());

        assertEquals(List.of("amazon"), fromAmazon.get("ec2:Owner"));
        assertEquals(List.of("true"), fromAmazon.get("ec2:Public"));
        assertEquals(List.of("ebs"), fromAmazon.get("ec2:RootDeviceType"));
        assertEquals(List.of("123456789012"), fromOwn.get("ec2:Owner"));
        assertEquals(List.of("false"), fromOwn.get("ec2:Public"));
    }

    /** A transit gateway attachment's {@code ec2:transitGatewayAttachmentId} is the id EC2 holds it under. */
    @Test
    void aTransitGatewayAttachmentsIdKeyIsItsAttachmentId() {
        TransitGatewayVpcAttachment attachment = new TransitGatewayVpcAttachment();
        attachment.setTransitGatewayAttachmentId("tgw-attach-0123456789abcdef0");
        String id = attachment.getTransitGatewayAttachmentId();
        when(ec2Service.heldResources("us-east-1", "transit-gateway-attachment", List.of(id)))
                .thenReturn(Map.of(id, attachment));

        Map<String, List<String>> context = ec2ResourceContext(resolver, "ec2:AcceptTransitGatewayVpcAttachment",
                "arn:aws:ec2:us-east-1:123456789012:transit-gateway-attachment/" + id,
                "us-east-1", "123456789012", Map.of());

        assertEquals(List.of(id), context.get("ec2:transitGatewayAttachmentId"));
    }

    /** A key pair's {@code ec2:KeyPairName} is the name EC2 holds it under. */
    @Test
    void aKeyPairsNameKeyIsItsKeyName() {
        KeyPair keyPair = new KeyPair();
        keyPair.setKeyName("held-key");
        keyPair.setKeyPairId("key-0123456789abcdef0");
        when(ec2Service.heldResources("us-east-1", "key-pair", List.of("held-key")))
                .thenReturn(Map.of("held-key", keyPair));

        Map<String, List<String>> context = ec2ResourceContext(resolver, "ec2:RunInstances",
                "arn:aws:ec2:us-east-1:123456789012:key-pair/held-key", "us-east-1", "123456789012", Map.of());

        assertEquals(List.of("held-key"), context.get("ec2:KeyPairName"));
    }

    /** An image's {@code ec2:ImageType} is the type DescribeImages reports for it, {@code machine}. */
    @Test
    void anImagesTypeKeyIsTheTypeDescribeImagesReports() {
        Image image = new Image();
        image.setImageId("ami-own");
        when(ec2Service.heldResources("us-east-1", "image", List.of("ami-own")))
                .thenReturn(Map.of("ami-own", image));

        Map<String, List<String>> context = ec2ResourceContext(resolver, "ec2:RunInstances",
                "arn:aws:ec2:us-east-1::image/ami-own", "us-east-1", "123456789012", Map.of());

        assertEquals(List.of("machine"), context.get("ec2:ImageType"));
    }

    @Test
    void ec2MainPortForeignArnCannotRetainCallerResourceTags() {
        when(ec2Service.heldTags("123456789012", "us-east-1", "vpc-endpoint", "vpce-0123456789"))
                .thenReturn(List.of(new Tag("OpenSearchManaged", "true")));
        Map<String, List<String>> context = ec2ResourceContext(resolver, "ec2:ModifyVpcEndpoint",
                "arn:aws:ec2:eu-west-1:111111111111:vpc-endpoint/vpce-0123456789", "us-east-1",
                "123456789012", Map.of());
        assertFalse(context.containsKey("aws:ResourceTag/OpenSearchManaged"));
    }

    @Test
    void ec2MainPortForeignArnReadsItsAccountAndRegion() {
        when(ec2Service.heldTags("111111111111", "eu-west-1", "vpc-endpoint", "vpce-0123456789"))
                .thenReturn(List.of(new Tag("OpenSearchManaged", "true")));
        Map<String, List<String>> context = ec2ResourceContext(resolver, "ec2:ModifyVpcEndpoint",
                "arn:aws:ec2:eu-west-1:111111111111:vpc-endpoint/vpce-0123456789", "us-east-1",
                "123456789012", Map.of("aws:ResourceTag/OpenSearchManaged", List.of("false")));
        assertEquals(List.of("true"), context.get("aws:ResourceTag/OpenSearchManaged"));
        verify(ec2Service).heldTags("111111111111", "eu-west-1", "vpc-endpoint", "vpce-0123456789");
        verify(ec2Service, never()).resourceTags(anyString(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"111111111111", "123456789012"})
    void ec2ArnReadsRealStoredTagsAcrossAccountsAndRegions(String targetAccount) {
        AccountAwareStorageBackend<List<Tag>> tags = AccountAwareStorageBackend.inMemory("123456789012");
        tags.putForAccount("123456789012", "us-east-1::vpce-0123456789", List.of(new Tag("Team", "caller-east")));
        tags.putForAccount("123456789012", "eu-west-1::vpce-0123456789", List.of(new Tag("Team", "caller-west")));
        tags.putForAccount("111111111111", "us-east-1::vpce-0123456789", List.of(new Tag("Team", "foreign-east")));
        tags.putForAccount("111111111111", "eu-west-1::vpce-0123456789", List.of(new Tag("Team", "foreign-west")));
        tags.putForAccount(targetAccount, "::vpce-0123456789", List.of(new Tag("Team", "empty-region")));
        IamConditionContextResolver stored = resolverWithStoredEc2Tags(tags);
        String prefix = targetAccount.equals("123456789012") ? "caller" : "foreign";
        for (String region : List.of("us-east-1", "eu-west-1", "")) {
            Map<String, List<String>> context = ec2ResourceContext(stored, "ec2:ModifyVpcEndpoint",
                    "arn:aws:ec2:" + region + ":" + targetAccount + ":vpc-endpoint/vpce-0123456789",
                    "us-east-1", "123456789012", Map.of("aws:ResourceTag/Team", List.of("stale")));
            assertEquals(List.of(prefix + (region.equals("eu-west-1") ? "-west" : "-east")),
                    context.get("aws:ResourceTag/Team"));
        }
        assertEquals(List.of(prefix + "-west"), stored.resourceTags(
                "arn:aws:ec2:eu-west-1:" + targetAccount + ":vpc-endpoint/vpce-0123456789").get("aws:ResourceTag/Team"));
    }

    @Test
    void anInstancesTagsAreReadUnderTheKeysOfTheActionsService() {
        AccountAwareStorageBackend<List<Tag>> tags = AccountAwareStorageBackend.inMemory("123456789012");
        tags.putForAccount("123456789012", "us-east-1::i-0123456789abcdef0", List.of(new Tag("Finance", "WebServer")));
        IamConditionContextResolver stored = resolverWithStoredEc2Tags(tags);
        String instance = "arn:aws:ec2:us-east-1:123456789012:instance/i-0123456789abcdef0";
        for (String action : List.of("ssm:SendCommand", "ssm:StartSession")) {
            assertEquals(Map.of("aws:ResourceTag/Finance", List.of("WebServer"),
                    "ssm:resourceTag/Finance", List.of("WebServer")), stored.resourceTags(action, instance), action);
        }
        for (String action : List.of("ec2:StopInstances", "ec2-instance-connect:SendSSHPublicKey")) {
            assertEquals(Map.of("aws:ResourceTag/Finance", List.of("WebServer"),
                    "ec2:ResourceTag/Finance", List.of("WebServer")), stored.resourceTags(action, instance), action);
        }
    }

    @Test
    void ec2UntaggedForeignArnDoesNotBorrowRealCallerTags() {
        AccountAwareStorageBackend<List<Tag>> tags = AccountAwareStorageBackend.inMemory("123456789012");
        tags.putForAccount("123456789012", "eu-west-1::vpce-0123456789", List.of(new Tag("Team", "caller-west")));
        tags.putForAccount("111111111111", "us-east-1::vpce-0123456789", List.of(new Tag("Team", "foreign-east")));
        Map<String, List<String>> context = ec2ResourceContext(resolverWithStoredEc2Tags(tags),
                "ec2:ModifyVpcEndpoint", "arn:aws:ec2:eu-west-1:111111111111:vpc-endpoint/vpce-0123456789",
                "us-east-1", "123456789012", Map.of());
        assertFalse(context.containsKey("aws:ResourceTag/Team"));
        assertEquals("caller-west", tags.getForAccount("123456789012",
                "eu-west-1::vpce-0123456789").orElseThrow().getFirst().getValue());
    }

    @SuppressWarnings("unchecked")
    private IamConditionContextResolver resolverWithStoredEc2Tags(AccountAwareStorageBackend<List<Tag>> tags) {
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(anyString(), anyString(), any())).thenAnswer(call ->
                call.getArgument(1).equals("ec2-tags.json") ? tags
                        : AccountAwareStorageBackend.inMemory("123456789012"));
        when(config.defaultAccountId()).thenReturn("123456789012");
        EmulatorConfig.ServicesConfig serviceConfig = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2Config = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.services()).thenReturn(serviceConfig);
        when(serviceConfig.ec2()).thenReturn(ec2Config);
        when(ec2Config.mock()).thenReturn(true);
        when(ec2Config.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.DOCUMENTATION);
        when(ec2Config.mockPublicAddress()).thenReturn(Optional.empty());
        Ec2Service service = new Ec2Service(config, mock(Ec2ContainerManager.class),
                mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class),
                new Ec2InstanceTypeCatalog(), storage);
        Instance<Ec2Service> services = mock(Instance.class);
        when(services.isResolvable()).thenReturn(true);
        when(services.get()).thenReturn(service);
        Instance<StoredResourceArns> readers = mock(Instance.class);
        when(readers.iterator()).thenAnswer(call -> List.<StoredResourceArns>of(new Ec2StoredResourceArns(service,
                new RegionResolver("us-east-1", "123456789012"))).iterator());
        return new IamConditionContextResolver(dynamoDbFacadeInstance, services, mock(Instance.class),
                mock(Instance.class), mock(Instance.class), spellings(new ShapeNamingSpelling()),
                readers, mock(Instance.class), requestContext, new RegionResolver("us-east-1", "123456789012"),
                config, null, serviceCatalog);
    }

    @Test
    void ec2MainPortOwnUntaggedArnHoldsNoTagOfAnotherResource() {
        when(ec2Service.heldTags("123456789012", "us-east-1", "vpc-endpoint", "vpce-other"))
                .thenReturn(List.of(new Tag("OpenSearchManaged", "true")));
        Map<String, List<String>> context = ec2ResourceContext(resolver, "ec2:ModifyVpcEndpoint",
                "arn:aws:ec2:us-east-1:123456789012:vpc-endpoint/vpce-0123456789", "us-east-1",
                "123456789012", Map.of());
        assertFalse(context.containsKey("aws:ResourceTag/OpenSearchManaged"));
    }

    @Test
    void ec2NameBasedForeignArnUsesSharedStoredTags() {
        when(ec2Service.heldTags("111111111111", "eu-west-1", "placement-group", "web"))
                .thenReturn(List.of(new Tag("Team", "foreign")));
        Map<String, List<String>> context = ec2ResourceContext(resolver, "ec2:ModifyInstancePlacement",
                "arn:aws:ec2:eu-west-1:111111111111:placement-group/web", "us-east-1", "123456789012", Map.of());
        assertEquals(List.of("foreign"), context.get("aws:ResourceTag/Team"));
    }

    @Test
    void ec2MainPortWildcardRetainsTheExistingContext() {
        Map<String, List<String>> original = Map.of("aws:ResourceTag/Team", List.of("payments"));
        assertSame(original, ec2ResourceContext(resolver, "ec2:ModifyVpcEndpoint",
                "arn:aws:ec2:us-east-1:123456789012:vpc-endpoint/*", "us-east-1", "123456789012", original));
    }

    @Test
    void aPeeringConnectionGivesEachVpcItJoinsAsAnArnInThatVpcsOwnRegionAndAccount() {
        VpcPeeringConnection crossAccount = peeringConnection("pcx-1", peeringSide("vpc-req", "123456789012",
                "us-east-1"), peeringSide("vpc-acc", "111111111111", "eu-west-1"));
        VpcPeeringConnection noAccepterRegion = peeringConnection("pcx-2", peeringSide("vpc-req", "123456789012",
                "us-east-1"), peeringSide("vpc-acc", "111111111111", null));
        when(ec2Service.heldResources("us-east-1", "vpc-peering-connection", List.of("pcx-1")))
                .thenReturn(Map.of("pcx-1", crossAccount));
        when(ec2Service.heldResources("us-east-1", "vpc-peering-connection", List.of("pcx-2")))
                .thenReturn(Map.of("pcx-2", noAccepterRegion));

        Map<String, List<String>> context = ec2ResourceContext(resolver, "ec2:AcceptVpcPeeringConnection",
                "arn:aws:ec2:us-east-1:123456789012:vpc-peering-connection/pcx-1", "us-east-1", "123456789012",
                Map.of());
        assertEquals(List.of("arn:aws:ec2:eu-west-1:111111111111:vpc/vpc-acc"), context.get("ec2:AccepterVpc"));
        assertEquals(List.of("arn:aws:ec2:us-east-1:123456789012:vpc/vpc-req"), context.get("ec2:RequesterVpc"));
        assertEquals(List.of("pcx-1"), context.get("ec2:VpcPeeringConnectionID"));

        // A side the connection holds without its Region leaves that side's key absent.
        Map<String, List<String>> partial = ec2ResourceContext(resolver, "ec2:DeleteVpcPeeringConnection",
                "arn:aws:ec2:us-east-1:123456789012:vpc-peering-connection/pcx-2", "us-east-1", "123456789012",
                Map.of());
        assertFalse(partial.containsKey("ec2:AccepterVpc"));
        assertEquals(List.of("arn:aws:ec2:us-east-1:123456789012:vpc/vpc-req"), partial.get("ec2:RequesterVpc"));
    }

    @Test
    void aPeeringCreateGivesTheConnectionItMakesTheVpcsItsRequestNames() {
        String made = "arn:aws:ec2:us-east-1:123456789012:vpc-peering-connection/*";
        IamConditionContextResolver reading = resolverReading(new Ec2StoredResourceArns(ec2Service,
                new RegionResolver("us-east-1", "123456789012")));
        Map<String, List<String>> context = reading.withMadeResourceKeys("ec2:CreateVpcPeeringConnection",
                made, "us-east-1", "123456789012", Map.of("VpcId", "vpc-req", "PeerVpcId", "vpc-acc",
                        "PeerOwnerId", "111111111111", "PeerRegion", "eu-west-1"),
                Map.of("aws:RequestTag/Team", List.of("payments")));
        assertEquals(List.of("arn:aws:ec2:eu-west-1:111111111111:vpc/vpc-acc"), context.get("ec2:AccepterVpc"));
        assertEquals(List.of("arn:aws:ec2:us-east-1:123456789012:vpc/vpc-req"), context.get("ec2:RequesterVpc"));
        assertEquals(List.of("payments"), context.get("aws:RequestTag/Team"));

        // A VPC EC2 holds is in the account holding it, as the connection records it, whatever account is claimed.
        when(ec2Service.heldAccount("eu-west-1", "vpc", "vpc-held")).thenReturn(Optional.of("222222222222"));
        assertEquals(List.of("arn:aws:ec2:eu-west-1:222222222222:vpc/vpc-held"), reading.withMadeResourceKeys(
                "ec2:CreateVpcPeeringConnection", made, "us-east-1", "123456789012", Map.of("VpcId", "vpc-req",
                        "PeerVpcId", "vpc-held", "PeerOwnerId", "123456789012", "PeerRegion", "eu-west-1"), Map.of())
                .get("ec2:AccepterVpc"));

        // Without PeerOwnerId and PeerRegion the accepter VPC is the caller's, in the request's Region and partition.
        Map<String, List<String>> own = reading.withMadeResourceKeys("ec2:CreateVpcPeeringConnection",
                "arn:aws-us-gov:ec2:us-gov-west-1:123456789012:vpc-peering-connection/*", "us-gov-west-1",
                "123456789012", Map.of("VpcId", "vpc-req", "PeerVpcId", "vpc-acc"), Map.of());
        assertEquals(List.of("arn:aws-us-gov:ec2:us-gov-west-1:123456789012:vpc/vpc-acc"), own.get("ec2:AccepterVpc"));

        // A request without the accepter's VPC names no accepter VPC, and a peer Region or account that would move
        // the ARN's other parts names none either.
        assertFalse(reading.withMadeResourceKeys("ec2:CreateVpcPeeringConnection", made, "us-east-1",
                "123456789012", Map.of("VpcId", "vpc-req"), Map.of()).containsKey("ec2:AccepterVpc"));
        assertFalse(reading.withMadeResourceKeys("ec2:CreateVpcPeeringConnection", made, "us-east-1",
                "123456789012", Map.of("VpcId", "vpc-req", "PeerVpcId", "vpc-acc",
                        "PeerRegion", "eu-west-1:111111111111:vpc/x"), Map.of()).containsKey("ec2:AccepterVpc"));
        assertFalse(reading.withMadeResourceKeys("ec2:CreateVpcPeeringConnection", made, "us-east-1",
                "123456789012", Map.of("VpcId", "vpc-req", "PeerVpcId", "vpc-acc",
                        "PeerOwnerId", "111111111111:vpc/x"), Map.of()).containsKey("ec2:AccepterVpc"));

        // The request's VPC, and another operation's connections, take no keys from the request.
        Map<String, String> form = Map.of("VpcId", "vpc-req", "PeerVpcId", "vpc-acc");
        assertFalse(reading.withMadeResourceKeys("ec2:CreateVpcPeeringConnection",
                "arn:aws:ec2:us-east-1:123456789012:vpc/vpc-req", "us-east-1", "123456789012", form, Map.of())
                .containsKey("ec2:AccepterVpc"));
        Map<String, List<String>> original = Map.of();
        assertSame(original, reading.withMadeResourceKeys("ec2:DescribeVpcPeeringConnections", made,
                "us-east-1", "123456789012", form, original));
    }

    private static VpcPeeringConnection peeringConnection(String id, VpcPeeringConnectionVpcInfo requester,
                                                          VpcPeeringConnectionVpcInfo accepter) {
        VpcPeeringConnection connection = new VpcPeeringConnection();
        connection.setVpcPeeringConnectionId(id);
        connection.setRequesterVpcInfo(requester);
        connection.setAccepterVpcInfo(accepter);
        return connection;
    }

    private static VpcPeeringConnectionVpcInfo peeringSide(String vpcId, String ownerId, String region) {
        VpcPeeringConnectionVpcInfo side = new VpcPeeringConnectionVpcInfo();
        side.setVpcId(vpcId);
        side.setOwnerId(ownerId);
        side.setRegion(region);
        return side;
    }

    /**
     * The context a check of {@code resource}, none of the action's targets, has: the structure keys a create's
     * request gives what it makes, then the resource's stored tags and its record's keys, read through EC2's stored
     * resources whatever service the action is of.
     */
    private Map<String, List<String>> ec2ResourceContext(IamConditionContextResolver reading, String action,
            String resource, String region, String account, Map<String, List<String>> context) {
        IamConditionContextResolver stored = reading == resolver
                ? resolverReading(new Ec2StoredResourceArns(ec2Service, new RegionResolver(region, account))) : reading;
        Map<String, List<String>> made = stored.withMadeResourceKeys(action, resource, region, account, Map.of(),
                context);
        return IamConditionContextResolver.withResourceTags(IamConditionContextResolver.withResourceTags(made,
                stored.resourceTags(resource)), stored.resourceKeys(action, resource));
    }

    @Test
    void otherServiceReadsEc2TagsThroughGeneratedSharedPath() {
        AccountAwareStorageBackend<List<Tag>> tags = AccountAwareStorageBackend.inMemory("123456789012");
        tags.putForAccount("111111111111", "eu-west-1::i-0123456789", List.of(new Tag("Team", "foreign")));
        IamConditionContextResolver reading = resolverWithStoredEc2Tags(tags);
        String arn = "arn:aws:ec2:eu-west-1:111111111111:instance/i-0123456789";
        Map<String, List<String>> context = ec2ResourceContext(reading, "ec2-instance-connect:SendSSHPublicKey",
                arn, "us-east-1", "123456789012", Map.of("aws:RequestTag/Team", List.of("requested")));
        assertEquals(List.of("foreign"), context.get("aws:ResourceTag/Team"));
        assertEquals(List.of("requested"), context.get("aws:RequestTag/Team"));
    }

    /**
     * A resource the request-resources table gives a tag parent has the parent's tags under its own, as API Gateway's
     * V1 resources have their REST API's, its own taking precedence; a V2 resource, which inherits none, has its own
     * alone.
     */
    @Test
    void anApiGatewayResourceHasItsRestApisTagsUnderItsOwn() {
        String restApi = "arn:aws:apigateway:us-east-1::/restapis/a1b2c3";
        String method = restApi + "/resources/r1/methods/GET";
        String api = "arn:aws:apigateway:us-east-1::/apis/h1";
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "apigateway";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Map<String, String> storedTags(String arn) {
                return restApi.equals(arn) ? Map.of("team", "blue", "owner", "api")
                        : method.equals(arn) ? Map.of("owner", "method")
                        : api.equals(arn) ? Map.of("team", "green") : Map.of();
            }
        });

        Map<String, List<String>> methodTags = reading.resourceTags(method);
        assertEquals(List.of("blue"), methodTags.get("aws:ResourceTag/team"));
        assertEquals(List.of("method"), methodTags.get("aws:ResourceTag/owner"));
        assertEquals(List.of("blue"), reading.resourceTags(restApi + "/resources").get("aws:ResourceTag/team"));
        assertEquals(List.of("green"), reading.resourceTags(api).get("aws:ResourceTag/team"));
        assertNull(reading.resourceTags(api + "/routes/r1"));
    }

    /**
     * An S3 object has its bucket's tags, the request-resources table giving it its bucket as its tag parent: what S3
     * holds on the bucket is what a condition on the object reads.
     */
    @Test
    void anS3ObjectHasItsBucketsTags() {
        String bucket = "arn:aws:s3:::blue-bucket";
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "s3";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Map<String, String> storedTags(String arn) {
                return bucket.equals(arn) ? Map.of("team", "blue") : Map.of();
            }
        });

        assertEquals(List.of("blue"), reading.resourceTags(bucket + "/reports/q1.csv").get("aws:ResourceTag/team"));
        assertEquals(List.of("blue"), reading.resourceTags(bucket).get("aws:ResourceTag/team"));
        assertNull(reading.resourceTags("arn:aws:s3:::red-bucket/reports/q1.csv"));
        // s3:BucketTag is the bucket's tags, on the bucket and on each of its objects.
        assertEquals(List.of("blue"), reading.resourceTags(bucket).get("s3:BucketTag/team"));
        assertEquals(List.of("blue"), reading.resourceTags(bucket + "/reports/q1.csv").get("s3:BucketTag/team"));
    }

    /**
     * An object through an access point has the access point's tags, as a service reading the tags it holds gives
     * them: under {@code aws:ResourceTag}, the table giving it the access point as its tag parent, and under
     * {@code s3:AccessPointTag}, a key the table names after the access point, and under no key of a bucket's.
     */
    @Test
    void anObjectThroughAnAccessPointHasTheAccessPointsTags() {
        String point = "arn:aws:s3:us-east-1:111122223333:accesspoint/blue";
        Map<String, List<String>> keys = IamConditionContextResolver.resourceTags(point + "/object/key.txt",
                arn -> point.equals(arn) ? Map.of("team", "blue") : Map.of());

        assertEquals(List.of("blue"), keys.get("aws:ResourceTag/team"));
        assertEquals(List.of("blue"), keys.get("s3:AccessPointTag/team"));
        assertNull(keys.get("s3:BucketTag/team"));
    }

    /**
     * A key named after the type a resource lies in reads that resource's tags while {@code aws:ResourceTag} reads its
     * own: an S3 Tables table's {@code s3tables:TableBucketTag} "acts on the tags applied to the table bucket that
     * contains that table".
     */
    @Test
    void aTablesTableBucketTagIsItsTableBucketsAndItsResourceTagItsOwn() {
        String tableBucket = "arn:aws:s3tables:us-east-1:123456789012:bucket/analytics";
        String table = tableBucket + "/table/t-1";
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "s3tables";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Map<String, String> storedTags(String arn) {
                return tableBucket.equals(arn) ? Map.of("team", "blue") : table.equals(arn) ? Map.of("team", "red")
                        : Map.of();
            }
        });

        Map<String, List<String>> tableKeys = reading.resourceTags(table);
        assertEquals(List.of("red"), tableKeys.get("aws:ResourceTag/team"));
        assertEquals(List.of("blue"), tableKeys.get("s3tables:TableBucketTag/team"));
        Map<String, List<String>> bucketKeys = reading.resourceTags(tableBucket);
        assertEquals(List.of("blue"), bucketKeys.get("aws:ResourceTag/team"));
        assertEquals(List.of("blue"), bucketKeys.get("s3tables:TableBucketTag/team"));
    }

    @Test
    void aRolesTagsAreNotReadForPassRole() {
        // The generated IAM condition-key table reads no resource tag for iam:PassRole: AWS warns that
        // ResourceTag conditions with it "do not have reliable results". sts:AssumeRole reads both keys.
        String role = "arn:aws:iam::123456789012:role/app";
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "iam";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Map<String, String> storedTags(String arn) {
                return role.equals(arn) ? Map.of("Project", "Alpha") : Map.of();
            }
        });

        assertNull(reading.resourceTags("iam:PassRole", role));
        Map<String, List<String>> assumed = reading.resourceTags("sts:AssumeRole", role);
        assertEquals(List.of("Alpha"), assumed.get("aws:ResourceTag/Project"));
        assertEquals(List.of("Alpha"), assumed.get("iam:ResourceTag/Project"));
    }

    @Test
    void resourceTagsAreTheGeneratedKeysOfTheArnsTypeValuedFromItsServicesStoredTags() {
        String secret = "arn:aws:secretsmanager:eu-west-1:123456789012:secret:app-AbCdEf";
        Map<String, String> held = new LinkedHashMap<>();
        held.put("Environment", "prod");
        held.put("environment", "dev");
        IamConditionContextResolver reading = resolverReading(new StoredResourceArns() {
            @Override
            public String namespace() {
                return "secretsmanager";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Map<String, String> storedTags(String arn) {
                return secret.equals(arn) ? held : Map.of();
            }
        });

        Map<String, List<String>> tags = reading.resourceTags(secret);
        // An action the IAM condition-key table reads every key for sees the same keys.
        assertEquals(tags, reading.resourceTags("secretsmanager:GetSecretValue", secret));
        assertEquals(2, tags.size());
        assertEquals(List.of("prod", "dev"), tags.get("aws:ResourceTag/Environment"));
        assertEquals(List.of("prod", "dev"), tags.get("secretsmanager:resourcetag/environment"));
        assertNull(reading.resourceTags(secret.replace("AbCdEf", "ZyXwVu")));
        assertNull(reading.resourceTags("*"));
        // Events' types have resource-tag keys too, but no finder of its stored resources is registered here.
        assertNull(reading.resourceTags("arn:aws:events:eu-west-1:123456789012:rule/nightly"));

        Map<String, List<String>> context = new LinkedHashMap<>();
        context.put("AWS:ResourceTag/environment", List.of("forged"));
        context.put("aws:RequestTag/Owner", List.of("me"));
        Map<String, List<String>> checked = IamConditionContextResolver.withResourceTags(context, tags);
        assertEquals(List.of("prod", "dev"), checked.get("aws:ResourceTag/Environment"));
        assertFalse(checked.containsKey("AWS:ResourceTag/environment"));
        assertEquals(List.of("me"), checked.get("aws:RequestTag/Owner"));
        assertSame(context, IamConditionContextResolver.withResourceTags(context, null));
    }

    /** A tagging store that keeps {@code tags} for {@code arn} in {@code region} of account 123456789012. */
    private static TaggingStoreTags taggingStoreKeeping(String region, String arn, Map<String, String> tags) {
        return (accountId, regionName, key) ->
                "123456789012".equals(accountId) && region.equals(regionName) && arn.equals(key) ? tags : Map.of();
    }

    /**
     * The policies must allow the write with the tags the service keeps and with the store's copy beside them, so a
     * copy that may be out of date grants nothing and a deny on it still refuses.
     */
    @Test
    void aTaggingApiWriteIsCheckedWithTheServicesOwnTagsAndWithTheTaggingStoresBesideThem() {
        List<Map<String, List<String>>> untagged = resolverReading(tagsOf("ec2", Map.of()),
                taggingStoreKeeping("us-east-1", INSTANCE, Map.of("team", "blue")))
                .withTaggingApiResourceContext(Map.of(), "ec2:DeleteTags", INSTANCE, "us-east-1", "123456789012");
        List<Map<String, List<String>>> tagged = resolverReading(
                tagsOf("ec2", Map.of(INSTANCE, Map.of("team", "red"))),
                taggingStoreKeeping("us-east-1", INSTANCE, Map.of("team", "stale", "stage", "test")))
                .withTaggingApiResourceContext(Map.of(), "ec2:DeleteTags", INSTANCE, "us-east-1", "123456789012");

        assertEquals(2, untagged.size());
        assertNull(untagged.getFirst().get("aws:ResourceTag/team"));
        assertEquals(List.of("blue"), untagged.getLast().get("aws:ResourceTag/team"));
        assertEquals(2, tagged.size());
        assertEquals(List.of("red"), tagged.getFirst().get("aws:ResourceTag/team"));
        assertNull(tagged.getFirst().get("aws:ResourceTag/stage"));
        assertEquals(List.of("red"), tagged.getLast().get("aws:ResourceTag/team"));
        assertEquals(List.of("test"), tagged.getLast().get("aws:ResourceTag/stage"));
    }

    @Test
    void aTagOfTheTaggingStoreTheServiceKeepsItselfAddsNoSecondCheck() {
        IamConditionContextResolver reading = resolverReading(tagsOf("ec2", Map.of(INSTANCE, Map.of("team", "red"))),
                taggingStoreKeeping("us-east-1", INSTANCE, Map.of("team", "stale")));

        assertEquals(List.of("red"), only(reading.withTaggingApiResourceContext(Map.of(), "ec2:DeleteTags", INSTANCE,
                "us-east-1", "123456789012")).get("aws:ResourceTag/team"));
    }

    @Test
    void aTagTheTaggingStoreKeepsInAnotherRegionIsNotTheResources() {
        IamConditionContextResolver reading = resolverReading(tagsOf("ec2", Map.of()),
                taggingStoreKeeping("eu-west-1", INSTANCE, Map.of("team", "blue")));

        assertNull(only(reading.withTaggingApiResourceContext(Map.of(), "ec2:DeleteTags", INSTANCE, "us-east-1",
                "123456789012")).get("aws:ResourceTag/team"));
    }

    @Test
    void aResourceOfAServiceWithNoFinderIsCheckedWithoutAndWithTheTaggingStoresTags() {
        List<Map<String, List<String>>> contexts = resolverReading(tagsOf("s3", Map.of()),
                taggingStoreKeeping("us-east-1", INSTANCE, Map.of("team", "blue")))
                .withTaggingApiResourceContext(Map.of(), "ec2:DeleteTags", INSTANCE, "us-east-1", "123456789012");

        assertEquals(2, contexts.size());
        assertNull(contexts.getFirst().get("aws:ResourceTag/team"));
        assertEquals(List.of("blue"), contexts.getLast().get("aws:ResourceTag/team"));
    }

    private static Map<String, List<String>> only(List<Map<String, List<String>>> contexts) {
        assertEquals(1, contexts.size());
        return contexts.getFirst();
    }

    /** A finder of {@code service}'s stored resources that reads their tags alone, as most services' finders do. */
    private static StoredResourceArns tagsOf(String service, Map<String, Map<String, String>> tags) {
        return new StoredResourceArns() {
            @Override
            public String namespace() {
                return service;
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Map<String, String> storedTags(String arn) {
                return tags.getOrDefault(arn, Map.of());
            }
        };
    }

    @Test
    void aTaggingStoreCopyIsNotReadWhereTheStoreIsNotThere() {
        IamConditionContextResolver reading = resolverReading(tagsOf("ec2", Map.of()));

        assertNull(only(reading.withTaggingApiResourceContext(Map.of(), "ec2:DeleteTags", INSTANCE, "us-east-1",
                "123456789012")).get("aws:ResourceTag/team"));
    }

    @Test
    void resolvesDynamoDbLeadingKeysForGetItem() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        when(containerRequest.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"TableName":"FgacTable","Key":{"PK":{"S":"USER_alice"}}}"""));
        when(dynamoDbService.findTable("FgacTable", "us-east-1")).thenReturn(Optional.of(fgacTable()));

        Map<String, List<String>> conditions =
                resolver.resolve("dynamodb", "dynamodb:GetItem", containerRequest);

        assertEquals(List.of("USER_alice"), conditions.get("dynamodb:LeadingKeys"));
        assertEquals(List.of("PK"), conditions.get("dynamodb:Attributes"));
        assertEquals(List.of("ALL_ATTRIBUTES"), conditions.get("dynamodb:Select"));
    }

    /** A statement request names no {@code TableName}: the partition it pins is read on the table it names. */
    @Test
    void resolvesDynamoDbLeadingKeysOnTheTableAStatementNames() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        when(containerRequest.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"TableName":"Other","Statement":"SELECT * FROM \\"FgacTable\\" WHERE PK = ?",
                 "Parameters":[{"S":"USER_alice"}]}"""));
        when(dynamoDbService.findTable("FgacTable", "us-east-1")).thenReturn(Optional.of(fgacTable()));

        Map<String, List<String>> conditions =
                resolver.resolve("dynamodb", "dynamodb:PartiQLSelect", containerRequest);

        assertEquals(List.of("USER_alice"), conditions.get("dynamodb:LeadingKeys"));
    }

    @Test
    void omitsLeadingKeysWhenTheTableIsUnknown() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        when(containerRequest.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"TableName":"MissingTable","Key":{"PK":{"S":"USER_alice"}}}"""));
        when(dynamoDbService.findTable(eq("MissingTable"), anyString()))
                .thenReturn(Optional.empty());

        Map<String, List<String>> conditions =
                resolver.resolve("dynamodb", "dynamodb:GetItem", containerRequest);

        assertFalse(conditions.containsKey("dynamodb:LeadingKeys"));
        // Attribute names do not depend on the key schema, so they are still populated.
        assertEquals(List.of("PK"), conditions.get("dynamodb:Attributes"));
    }

    @Test
    void carriesSelectForQuery() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        when(containerRequest.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"TableName":"FgacTable",
                 "KeyConditionExpression":"PK = :v",
                 "ExpressionAttributeValues":{":v":{"S":"USER_alice"}},
                 "Select":"COUNT"}"""));
        when(dynamoDbService.findTable("FgacTable", "us-east-1")).thenReturn(Optional.of(fgacTable()));

        Map<String, List<String>> conditions =
                resolver.resolve("dynamodb", "dynamodb:Query", containerRequest);

        assertEquals(List.of("USER_alice"), conditions.get("dynamodb:LeadingKeys"));
        assertEquals(List.of("COUNT"), conditions.get("dynamodb:Select"));
    }

    @Test
    void transactionGetContextUsesOnlySupportedMembersWithoutChangingTheRequest() {
        when(dynamoDbService.findTable("FgacTable", "us-east-1")).thenReturn(Optional.of(fgacTable()));
        for (String extra : List.of("\"AttributesToGet\":[\"ignored\"]", "\"Select\":\"SPECIFIC_ATTRIBUTES\"",
                "\"IndexName\":\"ignored\"")) {
            ContainerRequestContext request = mock(ContainerRequestContext.class);
            JsonNode body = json("{\"TransactItems\":[{\"Get\":{\"TableName\":\"FgacTable\","
                    + "\"Key\":{\"PK\":{\"S\":\"USER_alice\"}}," + extra + "}}]}");
            JsonNode original = body.deepCopy();
            when(request.getProperty("floci.bufferedJsonBody")).thenReturn(body);
            Map<String, List<String>> context = resolver.resolvePart("dynamodb", "dynamodb:GetItem",
                    "dynamodb:TransactGetItems", request, body.path("TransactItems").path(0).path("Get"), "us-east-1");
            assertEquals(List.of("ALL_ATTRIBUTES"), context.get("dynamodb:Select"));
            assertEquals(List.of("PK"), context.get("dynamodb:Attributes"));
            assertEquals(List.of("USER_alice"), context.get("dynamodb:LeadingKeys"));
            assertEquals(List.of("TransactGetItems"), context.get("dynamodb:EnclosingOperation"));
            assertEquals(original, body);
        }
    }

    @Test
    void singleItemWritesUseTheirReturnValuesAndExecutionDefault() {
        for (String action : List.of("PutItem", "UpdateItem", "DeleteItem")) {
            for (String value : List.of("NONE", "ALL_OLD", "UPDATED_OLD", "ALL_NEW", "UPDATED_NEW", "")) {
                ContainerRequestContext request = mock(ContainerRequestContext.class);
                when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json(
                        "{\"ReturnValues\":\"" + value + "\"}"));
                assertEquals(List.of(value), resolver.resolve("dynamodb", "dynamodb:" + action, request)
                        .get("dynamodb:ReturnValues"));
            }
            for (String body : List.of("{}", "{\"ReturnValues\":null}")) {
                ContainerRequestContext request = mock(ContainerRequestContext.class);
                when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json(body));
                assertEquals(List.of("NONE"), resolver.resolve("dynamodb", "dynamodb:" + action, request)
                        .get("dynamodb:ReturnValues"));
            }
        }
    }

    @Test
    void unrelatedActionsDoNotAcquireSpoofedReturnValues() {
        for (String action : List.of("GetItem", "Query", "Scan", "BatchGetItem", "BatchWriteItem",
                "TransactGetItems", "TransactWriteItems")) {
            ContainerRequestContext request = mock(ContainerRequestContext.class);
            when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("{\"ReturnValues\":\"ALL_OLD\"}"));
            Map<String, List<String>> context = resolver.resolve("dynamodb", "dynamodb:" + action, request);
            assertFalse(context != null && context.containsKey("dynamodb:ReturnValues"));
        }
    }

    /**
     * A single-item write is checked once, with the {@code dynamodb:ReturnValues} its {@code ReturnValues} names or
     * {@code NONE}: its {@code ReturnValuesOnConditionCheckFailure} gives the key no value, as AWS's emulator of
     * DynamoDB reads the request.
     */
    @Test
    void aSingleItemWriteIsCheckedOnceWithItsReturnValuesAlone() {
        when(dynamoDbService.findTable("FgacTable", "us-east-1")).thenReturn(Optional.of(fgacTable()));
        Map<String, String> cases = Map.of(
                "", "NONE",
                ",\"ReturnValues\":null,\"ReturnValuesOnConditionCheckFailure\":null", "NONE",
                ",\"ReturnValues\":\"NONE\",\"ReturnValuesOnConditionCheckFailure\":\"ALL_OLD\"", "NONE",
                ",\"ReturnValues\":\"ALL_OLD\",\"ReturnValuesOnConditionCheckFailure\":\"NONE\"", "ALL_OLD",
                ",\"ReturnValues\":\"UPDATED_NEW\",\"ReturnValuesOnConditionCheckFailure\":\"ALL_OLD\"", "UPDATED_NEW");
        for (Map.Entry<String, String> entry : cases.entrySet()) {
            ContainerRequestContext request = mock(ContainerRequestContext.class);
            when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json(
                    "{\"TableName\":\"FgacTable\",\"Key\":{\"PK\":{\"S\":\"USER_alice\"}}"
                            + entry.getKey() + "}"));
            Map<String, List<String>> primary = resolver.resolve("dynamodb", "dynamodb:UpdateItem", request);
            assertEquals(List.of(entry.getValue()), primary.get("dynamodb:ReturnValues"), entry.getKey());
            assertEquals(List.of("USER_alice"), primary.get("dynamodb:LeadingKeys"));
            assertEquals(List.of(), resolver.resolveRemainingTargets("dynamodb", "dynamodb:UpdateItem", request));
        }
    }

    /**
     * {@code dynamodb:ReturnConsumedCapacity} holds the {@code ReturnConsumedCapacity} an item operation names, as
     * given, and is absent where it names none; a batch's is its every table's, and a transaction's each of its items',
     * which returns {@code NONE} on a failed condition where it asks for nothing.
     */
    @Test
    void returnConsumedCapacityIsTheMemberAsGivenAndAbsentWithout() {
        for (String action : List.of("GetItem", "PutItem", "UpdateItem", "DeleteItem", "Query", "Scan")) {
            for (String value : List.of("TOTAL", "INDEXES", "NONE")) {
                ContainerRequestContext request = mock(ContainerRequestContext.class);
                when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json(
                        "{\"ReturnConsumedCapacity\":\"" + value + "\"}"));
                assertEquals(List.of(value), resolver.resolve("dynamodb", "dynamodb:" + action, request)
                        .get("dynamodb:ReturnConsumedCapacity"), action);
            }
            ContainerRequestContext request = mock(ContainerRequestContext.class);
            when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("{}"));
            Map<String, List<String>> context = resolver.resolve("dynamodb", "dynamodb:" + action, request);
            assertFalse(context != null && context.containsKey("dynamodb:ReturnConsumedCapacity"), action);
        }
        when(dynamoDbService.findTable("FgacTable", "us-east-1")).thenReturn(Optional.of(fgacTable()));
        JsonNode batch = json("{\"RequestItems\":{\"FgacTable\":{\"Keys\":[{\"PK\":{\"S\":\"USER_alice\"}}]}},"
                + "\"ReturnConsumedCapacity\":\"TOTAL\"}");
        assertEquals(List.of(List.of("TOTAL")), resolver.requestContexts("dynamodb:BatchGetItem",
                        SentRequest.json(batch), "arn:aws:dynamodb:us-east-1:000000000000:table/FgacTable", "us-east-1",
                        "000000000000").stream().map(context -> context.get("dynamodb:ReturnConsumedCapacity"))
                .toList());
        ContainerRequestContext transaction = mock(ContainerRequestContext.class);
        JsonNode body = json("{\"TransactItems\":[{\"Put\":{\"TableName\":\"FgacTable\","
                + "\"Item\":{\"PK\":{\"S\":\"USER_alice\"}}}}],\"ReturnConsumedCapacity\":\"TOTAL\"}");
        when(transaction.getProperty("floci.bufferedJsonBody")).thenReturn(body);
        Map<String, List<String>> part = resolver.resolvePart("dynamodb", "dynamodb:PutItem",
                "dynamodb:TransactWriteItems", transaction, body.path("TransactItems").path(0).path("Put"),
                "us-east-1");
        assertEquals(List.of("TOTAL"), part.get("dynamodb:ReturnConsumedCapacity"));
        assertEquals(List.of("NONE"), part.get("dynamodb:ReturnValues"));
    }

    /**
     * A JSON request sent as a role gives its check the set a direct request's does: a write's
     * {@code dynamodb:ReturnValues} from its {@code ReturnValues} alone, with the item's leading keys, its table found
     * in the Region given.
     */
    @Test
    void aJsonRequestGivesTheSetOfKeysOfItsReturnValues() {
        when(dynamoDbService.findTable("FgacTable", "us-east-1")).thenReturn(Optional.of(fgacTable()));
        JsonNode update = json("{\"TableName\":\"FgacTable\",\"Key\":{\"PK\":{\"S\":\"USER_alice\"}},"
                + "\"ReturnValues\":\"UPDATED_NEW\",\"ReturnValuesOnConditionCheckFailure\":\"ALL_OLD\"}");

        List<Map<String, List<String>>> contexts = resolver.requestContexts("dynamodb:UpdateItem",
                SentRequest.json(update), "arn:aws:dynamodb:us-east-1:000000000000:table/FgacTable", "us-east-1",
                "000000000000");

        assertEquals(List.of(List.of("UPDATED_NEW")),
                contexts.stream().map(context -> context.get("dynamodb:ReturnValues")).toList());
        contexts.forEach(context -> assertEquals(List.of("USER_alice"), context.get("dynamodb:LeadingKeys")));
    }

    /**
     * Each side of a ReEncrypt sent as a role is given the encryption context of its own side, as the request
     * condition key table reads it: {@code kms:ReEncryptFrom} the source's, {@code kms:ReEncryptTo} the destination's.
     */
    @Test
    void aJsonReEncryptGivesEachSideItsOwnEncryptionContext() {
        JsonNode reEncrypt = json("""
                {"CiphertextBlob":"AAAA","SourceEncryptionContext":{"classification":"public"},
                 "DestinationKeyId":"arn:aws:kms:us-east-1:000000000000:key/2222",
                 "DestinationEncryptionContext":{"classification":"restricted"}}""");

        assertEquals(List.of("public"), resolver.requestContexts("kms:ReEncryptFrom", SentRequest.json(reEncrypt),
                "*", "us-east-1", "000000000000").getFirst().get("kms:EncryptionContext:classification"));
        assertEquals(List.of("restricted"), resolver.requestContexts("kms:ReEncryptTo", SentRequest.json(reEncrypt),
                "*", "us-east-1", "000000000000").getFirst().get("kms:EncryptionContext:classification"));
    }

    /**
     * A request sent on a caller's behalf finds its table in the caller's account, whatever account the thread runs
     * as: a table of an account other than the default one gives the item's leading keys to the request and to a
     * transaction's item alike.
     */
    @Test
    void aJsonRequestFindsItsTableInTheCallersAccount() {
        DynamoDbTableAccess tables = mock(DynamoDbTableAccess.class);
        when(tables.findTable(new Scope("111111111111", "us-east-1"), "FgacTable"))
                .thenReturn(Optional.of(fgacTable()));
        when(dynamoDbFacadeInstance.get()).thenReturn(new DynamoDbFacade(mock(DynamoDbItemAccess.class), tables,
                new RegionResolver("us-east-1", "000000000000")));
        String item = "{\"TableName\":\"FgacTable\",\"Item\":{\"PK\":{\"S\":\"USER_alice\"}}}";

        assertEquals(List.of("USER_alice"), resolver.requestContexts("dynamodb:PutItem", SentRequest.json(json(item)),
                "arn:aws:dynamodb:us-east-1:111111111111:table/FgacTable", "us-east-1", "111111111111")
                .getFirst().get("dynamodb:LeadingKeys"));
        assertEquals(List.of("USER_alice"), resolver.jsonPartConditions("dynamodb:PutItem",
                "dynamodb:TransactWriteItems", json(item), json("{\"TransactItems\":[]}"), "us-east-1",
                "111111111111").get("dynamodb:LeadingKeys"));
    }

    /**
     * A PutEvents sent as a role gives each of its entries a set of its own, as a direct PutEvents' entries are each
     * checked: an entry's {@code events:source} and {@code events:detail-type} hold its values alone.
     */
    @Test
    void aJsonPutEventsGivesEachEntryItsOwnSource() {
        JsonNode putEvents = json("""
                {"Entries":[{"Source":"allowed.source","DetailType":"first","Detail":"{}"},
                            {"Source":"other.source","DetailType":"second","Detail":"{}"}]}""");

        List<Map<String, List<String>>> contexts = resolver.requestContexts("events:PutEvents",
                SentRequest.json(putEvents), "*", "us-east-1", "000000000000");

        assertEquals(List.of(List.of("allowed.source"), List.of("other.source")),
                contexts.stream().map(context -> context.get("events:source")).toList());
        assertEquals(List.of(List.of("first"), List.of("second")),
                contexts.stream().map(context -> context.get("events:detail-type")).toList());
    }

    /**
     * A direct publish is no forwarded event, {@code events:eventBusInvocation} {@code false}, and a raw event's
     * content type is read from its system metadata.
     */
    @Test
    void aDirectPublishIsNoForwardedEvent() {
        assertEquals(List.of("false"), resolver.requestContexts("events:PutEvents", SentRequest.json(json("""
                {"Entries":[{"Source":"s","DetailType":"d","Detail":"{}"}]}""")), "*", "us-east-1",
                "000000000000").getFirst().get("events:eventBusInvocation"));
        Map<String, List<String>> raw = resolver.requestContexts("events:PutRawEvents", SentRequest.json(json("""
                {"Entries":[{"Data":"e30=","SystemMetadata":{"ContentType":"application/json"}}]}""")), "*",
                "us-east-1", "000000000000").getFirst();
        assertEquals(List.of("false"), raw.get("events:eventBusInvocation"));
        assertEquals(List.of("application/json"), raw.get("events:SystemMetadata/ContentType"));
    }

    /**
     * A forwarded event is checked as the action the request condition key table gives: an AWS service or partner
     * event no subscriber transformed as PutEvents, any other as PutRawEvents, a subscriber transforming one whose
     * {@code Transformer.Type} is {@code WITH_METADATA} or {@code JSONATA}, and a namespace the table gives none for is
     * refused rather than checked as some action.
     */
    @Test
    void aForwardedEventIsCheckedAsTheActionTheTableGives() {
        assertEquals("events:PutEvents", IamConditionContextResolver.forwardedEventAction("events", true));
        assertEquals("events:PutRawEvents", IamConditionContextResolver.forwardedEventAction("events", false));
        assertThrows(IllegalStateException.class, () -> IamConditionContextResolver.forwardedEventAction("sqs", true));
        ObjectNode subscriber = JsonNodeFactory.instance.objectNode();
        assertFalse(IamConditionContextResolver.forwardedEventTransformed("events", subscriber));
        for (String type : List.of("RAW", "WITH_METADATA", "JSONATA")) {
            subscriber.putObject("Transformer").put("Type", type);
            assertEquals(!"RAW".equals(type), IamConditionContextResolver.forwardedEventTransformed("events",
                    subscriber), type);
        }
        assertThrows(IllegalStateException.class,
                () -> IamConditionContextResolver.forwardedEventTransformed("sqs", subscriber));
    }

    /**
     * A forwarded event is one, whichever action it is checked as, with the source and detail type of its PutEvents
     * form, and, checked as PutEvents, the content type of its raw form; a form it lacks, or whose member is absent,
     * gives nothing.
     */
    @Test
    void aForwardedEventTakesItsKeysFromTheRequestsItIsReadAs() {
        Map<String, SentRequest> forms = Map.of(
                "events:PutEvents", SentRequest.json(json("""
                        {"Entries":[{"Source":"aws.ssm","DetailType":"Parameter Store Change"}]}""")),
                "events:PutRawEvents", SentRequest.json(json("""
                        {"Entries":[{"Data":"e30=","SystemMetadata":{"ContentType":"application/json"}}]}""")));

        assertEquals(Map.of("events:eventBusInvocation", List.of("true"),
                "events:SystemMetadata/AwsSource", List.of("aws.ssm"),
                "events:SystemMetadata/AwsDetailType", List.of("Parameter Store Change")),
                resolver.forwardedEventConditions("events:PutRawEvents", forms, "us-east-1", "000000000000"));
        assertEquals(List.of("application/json"), resolver.forwardedEventConditions("events:PutEvents", forms,
                "us-east-1", "000000000000").get("events:SystemMetadata/ContentType"));
        assertEquals(Map.of("events:eventBusInvocation", List.of("true")), resolver.forwardedEventConditions(
                "events:PutRawEvents", Map.of("events:PutEvents", SentRequest.json(json("{\"Entries\":[{}]}"))),
                "us-east-1", "000000000000"));
        assertEquals(Map.of("events:eventBusInvocation", List.of("true")), resolver.forwardedEventConditions(
                "events:PutEvents", Map.of(), "us-east-1", "000000000000"));
        assertEquals(Map.of(), resolver.forwardedEventConditions("events:PutRule", forms, "us-east-1",
                "000000000000"));
    }

    /**
     * An event source's configuration gives {@code events:source} the AWS service it forwards, or the name of the
     * partner event source whose ARN it gives, and a value that is no partner event source's ARN gives nothing.
     */
    @Test
    void anEventSourceGivesTheSourceItForwardsByItsName() {
        String partner = "arn:aws:events:us-east-1::event-source/aws.partner/example.com/123/orders";
        for (String action : List.of("events:CreateEventSource", "events:UpdateEventSource")) {
            assertEquals(List.of("aws.s3"), eventSource(action, """
                    {"AwsServiceEventsConfiguration":{"AwsService":"aws.s3"}}"""));
            assertEquals(List.of("aws.partner/example.com/123/orders"), eventSource(action, """
                    {"PartnerEventsConfiguration":{"PartnerEventSourceArn":"%s"}}""".formatted(partner)));
            assertNull(eventSource(action, """
                    {"PartnerEventsConfiguration":{"PartnerEventSourceArn":"aws.partner/example.com/123/orders"}}"""));
            assertNull(eventSource(action, """
                    {"PartnerEventsConfiguration":{"PartnerEventSourceArn":"%s"}}""".formatted(
                    "arn:aws:events:us-east-1:000000000000:event-bus/orders")));
            assertNull(eventSource(action, """
                    {"WebhookEventsConfiguration":{"RoleArn":"arn:aws:iam::000000000000:role/r"}}"""));
        }
    }

    /** The {@code events:source} a request for {@code action} of the configuration gives; null when it gives none. */
    private List<String> eventSource(String action, String configuration) {
        return resolver.requestContexts(action, SentRequest.json(json("{\"Configuration\":" + configuration + "}")),
                "*", "us-east-1", "000000000000").getFirst().get("events:source");
    }

    /**
     * Every member the request condition key table reads a key's name from by an ARN gives the ARN of a type of the
     * action's namespace: the partner event source an EventBridge event source forwards.
     */
    @Test
    void everyArnNameTheTableGivesIsOfATypeOfItsNamespace() {
        int names = 0;
        for (Map.Entry<String, JsonNode> action : RequestConditionKeys.section("arnNames").properties()) {
            for (Map.Entry<String, JsonNode> key : action.getValue().properties()) {
                for (Map.Entry<String, JsonNode> member : key.getValue().properties()) {
                    assertEquals(JsonNodes.asText(member.getValue()),
                            RequestConditionKeys.arnName(action.getKey(), key.getKey(), member.getKey()));
                    names++;
                }
            }
        }
        assertEquals(2, names);
        assertNull(RequestConditionKeys.arnName("events:CreateEventSource", "events:source",
                "Configuration.AwsServiceEventsConfiguration.AwsService"));
    }

    /** A batch sent as a role gives the check of each table the keys of its own entries alone. */
    @Test
    void aJsonBatchGivesTheCheckOfATableItsOwnEntriesKeys() {
        when(dynamoDbService.findTable("FgacTable", "us-east-1")).thenReturn(Optional.of(fgacTable()));
        JsonNode batch = json("""
                {"RequestItems":{"FgacTable":[{"PutRequest":{"Item":{"PK":{"S":"USER_alice"}}}}],
                 "OtherTable":[{"PutRequest":{"Item":{"PK":{"S":"USER_bob"}}}}]}}""");

        List<Map<String, List<String>>> contexts = resolver.requestContexts("dynamodb:BatchWriteItem",
                SentRequest.json(batch), "arn:aws:dynamodb:us-east-1:000000000000:table/FgacTable", "us-east-1",
                "000000000000");

        assertEquals(1, contexts.size());
        assertEquals(List.of("USER_alice"), contexts.getFirst().get("dynamodb:LeadingKeys"));
    }

    /**
     * A 2011-12-05 request gives none of DynamoDB's keys, as no generated table reads its members, while the same body
     * under the 2012-08-10 target is read by the generated table: the members both versions name are not read across.
     */
    @Test
    void aLegacyQueryGivesNoKeysAndTheModernTargetIsReadByTheGeneratedTable() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"TableName":"FgacTable","HashKeyValue":{"S":"USER_bob"},
                 "RangeKeyCondition":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"private"}]},
                 "Count":true,"AttributesToGet":["secret"],
                 "KeyConditions":{"PK":{"ComparisonOperator":"EQ","AttributeValueList":[{"S":"USER_alice"}]}}}
                """));
        when(request.getMediaType()).thenReturn(MediaType.valueOf("application/x-amz-json-1.0"));
        when(request.getHeaderString("X-Amz-Target")).thenReturn("DynamoDB_20111205.Query");
        TableDefinition table = fgacTable();
        table.setKeySchema(List.of(new KeySchemaElement("PK", "HASH"), new KeySchemaElement("SK", "RANGE")));
        when(dynamoDbService.findTable("FgacTable", "us-east-1")).thenReturn(Optional.of(table));
        assertNull(resolver.resolve("dynamodb", "dynamodb:Query", request));
        when(request.getHeaderString("X-Amz-Target")).thenReturn("DynamoDB_20120810.Query");
        Map<String, List<String>> modern = resolver.resolve("dynamodb", "dynamodb:Query", request);
        assertEquals(List.of("USER_alice"), modern.get("dynamodb:LeadingKeys"));
        assertEquals(List.of("SPECIFIC_ATTRIBUTES"), modern.get("dynamodb:Select"));
    }

    /** Each table of a 2011-12-05 batch gives none of DynamoDB's keys either. */
    @Test
    void aLegacyBatchDeleteGivesNoKeys() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"RequestItems":{"FgacTable":[{"DeleteRequest":{"Key":{
                  "HashKeyElement":{"S":"USER_bob"},"RangeKeyElement":{"S":"private"}}}}]}}
                """));
        when(request.getMediaType()).thenReturn(MediaType.valueOf("application/x-amz-json-1.0"));
        when(request.getHeaderString("X-Amz-Target")).thenReturn("DynamoDB_20111205.BatchWriteItem");
        TableDefinition table = fgacTable();
        table.setKeySchema(List.of(new KeySchemaElement("PK", "HASH"), new KeySchemaElement("SK", "RANGE")));
        when(dynamoDbService.findTable("FgacTable", "us-east-1")).thenReturn(Optional.of(table));
        Map<String, List<String>> conditions = resolver.resolve("dynamodb", "dynamodb:BatchWriteItem", request);
        assertTrue(conditions == null || conditions.isEmpty(), String.valueOf(conditions));
    }

    @Test
    void returnsNullWhenNoBodyWasBuffered() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        when(containerRequest.getProperty("floci.bufferedJsonBody")).thenReturn(null);

        assertNull(resolver.resolve("dynamodb", "dynamodb:GetItem", containerRequest));
    }

    @Test
    void resolvesBatchGetItemAcrossEveryRequestedKey() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        when(containerRequest.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"RequestItems":{"FgacTable":{"Keys":[
                   {"PK":{"S":"USER_alice"}},{"PK":{"S":"USER_bob"}}]}}}"""));
        when(dynamoDbService.findTable("FgacTable", "us-east-1")).thenReturn(Optional.of(fgacTable()));

        Map<String, List<String>> conditions =
                resolver.resolve("dynamodb", "dynamodb:BatchGetItem", containerRequest);

        assertEquals(List.of("USER_alice", "USER_bob"), conditions.get("dynamodb:LeadingKeys"));
    }

    @Test
    void batchAliasesRetainIndependentSelections() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        String arn = "arn:aws:dynamodb:us-east-1:000000000000:table/FgacTable";
        when(request.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"RequestItems":{
                  "FgacTable":{"Keys":[{"PK":{"S":"USER_alice"}}],"ProjectionExpression":"PK"},
                  "%s":{"Keys":[{"PK":{"S":"USER_bob"}}]}}}
                """.formatted(arn)));
        when(dynamoDbService.findTable("FgacTable", "us-east-1")).thenReturn(Optional.of(fgacTable()));
        when(dynamoDbService.findTable(arn, "us-east-1")).thenReturn(Optional.of(fgacTable()));
        List<Map<String, List<String>>> contexts = resolver.dynamoDbBatchConditionContexts(
                "dynamodb:BatchGetItem", request, arn);
        assertEquals(2, contexts.size());
        assertEquals(List.of("SPECIFIC_ATTRIBUTES"), contexts.get(0).get("dynamodb:Select"));
        assertEquals(List.of("ALL_ATTRIBUTES"), contexts.get(1).get("dynamodb:Select"));
        assertEquals(List.of("USER_alice"), contexts.get(0).get("dynamodb:LeadingKeys"));
        assertEquals(List.of("USER_bob"), contexts.get(1).get("dynamodb:LeadingKeys"));
    }

    @Test
    void resolvesEachBatchTableWithItsOwnSchema() {
        ContainerRequestContext containerRequest = mock(ContainerRequestContext.class);
        when(containerRequest.getProperty("floci.bufferedJsonBody")).thenReturn(json("""
                {"RequestItems":{
                   "FgacTable":{"Keys":[{"PK":{"S":"USER_alice"}}]},
                   "OtherTable":{"Keys":[{"Tenant":{"S":"USER_bob"}}]}}}"""));

        TableDefinition other = new TableDefinition();
        other.setTableName("OtherTable");
        other.setKeySchema(List.of(new KeySchemaElement("Tenant", "HASH")));
        when(dynamoDbService.findTable("FgacTable", "us-east-1")).thenReturn(Optional.of(fgacTable()));
        when(dynamoDbService.findTable("OtherTable", "us-east-1")).thenReturn(Optional.of(other));
        Map<String, List<String>> conditions =
                resolver.resolve("dynamodb", "dynamodb:BatchGetItem", containerRequest);

        assertEquals(List.of("USER_alice", "USER_bob"), conditions.get("dynamodb:LeadingKeys"));
        assertEquals(List.of("USER_bob"), resolver.dynamoDbBatchConditionContext(
                "dynamodb:BatchGetItem", containerRequest,
                "arn:aws:dynamodb:us-east-1:000000000000:table/OtherTable").get("dynamodb:LeadingKeys"));
    }

    // ── aws:RequestTag and aws:ResourceTag ─────────────────────────────────────

    /**
     * A PutBucketTagging's body offers neither {@code aws:RequestTag} nor {@code aws:TagKeys}: the Service Reference
     * gives {@code s3:PutBucketTagging} neither, and the S3 user guide names TagResource and CreateBucket as the
     * operations whose tags {@code aws:RequestTag} restricts. The body is left for the controller unread.
     */
    @Test
    void putBucketTaggingOffersNoRequestTags() {
        ContainerRequestContext containerRequest = s3Request("/my-bucket", "<Tagging><TagSet>"
                + "<Tag><Key>Team</Key><Value>payments</Value></Tag>"
                + "<Tag><Key>Env</Key><Value>prod</Value></Tag>"
                + "</TagSet></Tagging>");

        Map<String, List<String>> conditions =
                resolver.resolve("s3", "s3:PutBucketTagging", containerRequest);

        assertTrue(conditions == null || conditions.keySet().stream()
                .noneMatch(key -> key.startsWith("aws:RequestTag/") || key.equals("aws:TagKeys")), "" + conditions);
        verify(containerRequest, never()).setEntityStream(any());
    }

    /**
     * A bucket action's request context holds none of the bucket's tags: they are its stored tags, which
     * {@link IamConditionContextResolver#resourceTags} reads, S3 giving them only once ABAC is enabled on the bucket.
     */
    @Test
    void bucketActionsLeaveTheBucketsTagsToItsStoredTags() {
        for (String action : List.of("s3:GetBucketTagging", "s3:DeleteBucket")) {
            assertNull(resolver.resolve("s3", action, s3Request("/my-bucket", "")), action);
        }
        // DeleteBucketTagging, which AWS checks as s3:PutBucketTagging.
        ContainerRequestContext deleteTagging = s3Request("/my-bucket", "");
        when(deleteTagging.getMethod()).thenReturn("DELETE");
        assertNull(resolver.resolve("s3", "s3:PutBucketTagging", deleteTagging));
        verify(s3Service, never()).getBucketTagging(anyString());
    }

    @Test
    void runInstancesNamesNoResourceItsRequestTagsBeingTheTagOnCreateTables() {
        assertNull(resolver.resolve("ec2", "ec2:RunInstances", formRequest("Action=RunInstances"
                + "&TagSpecification.1.ResourceType=instance"
                + "&TagSpecification.1.Tag.1.Key=Team&TagSpecification.1.Tag.1.Value=payments")));
    }

    @Test
    void createTagsResolvesTheResourcesCurrentTagsItsRequestedOnesBeingTheTagOnCreateTables() {
        when(ec2Service.resourceTags("us-east-1", "i-0123456789")).thenReturn(List.of(new Tag("Owner", "alice")));
        ContainerRequestContext containerRequest = formRequest(
                "Action=CreateTags&ResourceId.1=i-0123456789&Tag.1.Key=Env&Tag.1.Value=prod");

        Map<String, List<String>> conditions =
                resolver.resolve("ec2", "ec2:CreateTags", containerRequest);

        assertFalse(conditions.containsKey("aws:RequestTag/Env"));
        assertEquals(List.of("alice"), conditions.get("aws:ResourceTag/Owner"));
    }

    @Test
    void instanceActionsResolveResourceTagsFromTheFirstNamedInstance() {
        when(ec2Service.resourceTags("us-east-1", "i-0123456789")).thenReturn(List.of(new Tag("Team", "payments")));

        for (String action : List.of("ec2:StartInstances", "ec2:StopInstances", "ec2:TerminateInstances", "ec2:RebootInstances")) {
            Map<String, List<String>> conditions = resolver.resolve("ec2", action,
                    formRequest("Action=X&InstanceId.1=i-0123456789&InstanceId.2=i-9999999999"));
            assertEquals(List.of("payments"), conditions.get("aws:ResourceTag/Team"), action);
        }
        assertEquals(List.of("payments"),
                resolver.resolve("ec2", "ec2:DeleteTags",
                        formRequest("Action=DeleteTags&ResourceId.1=i-0123456789&Tag.1.Key=Team"))
                        .get("aws:ResourceTag/Team"));
    }

    @Test
    void describeInstancesHasNoResourceTagContextsEvenWhenInstancesAreNamed() {
        ContainerRequestContext request = formRequest("Action=DescribeInstances&InstanceId.1=i-first&InstanceId.2=i-second");
        assertNull(resolver.resolve("ec2", "ec2:DescribeInstances", request));
        assertEquals(List.of(), resolver.resolveRemainingTargets("ec2", "ec2:DescribeInstances", request));
        verify(ec2Service, never()).resourceTags(anyString(), anyString());
    }

    @Test
    void resourceTagsAreReadInTheRequestRegion() {
        requestContext.setRegion("eu-west-1");
        when(ec2Service.resourceTags("eu-west-1", "i-0123456789")).thenReturn(List.of(new Tag("Team", "payments")));
        when(ec2Service.resourceTags("us-east-1", "i-0123456789")).thenReturn(List.of(new Tag("Team", "other")));

        assertEquals(List.of("payments"), resolver.resolve("ec2", "ec2:TerminateInstances",
                formRequest("Action=TerminateInstances&InstanceId.1=i-0123456789")).get("aws:ResourceTag/Team"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ec2:StartInstances", "ec2:StopInstances", "ec2:RebootInstances", "ec2:TerminateInstances"})
    void instanceLifecycleContextsPreserveOrderEmptyTagsAndTheRequestRegion(String action) {
        requestContext.setRegion("eu-west-1");
        when(ec2Service.resourceTags("eu-west-1", "i-first")).thenReturn(List.of(new Tag("Env", "development")));
        when(ec2Service.resourceTags("eu-west-1", "i-second")).thenReturn(List.of(new Tag("Env", "production")));
        ContainerRequestContext request = formRequest("InstanceId.1=i-first&InstanceId.1=i-decoy"
                + "&InstanceId.2=i-second&InstanceId.3=i-untagged&InstanceId.4=i-first&InstanceId.6=i-gap"
                + "&ResourceId.1=i-decoy");
        Map<String, List<String>> first = Map.of("aws:ResourceTag/Env", List.of("development"),
                "ec2:ResourceTag/Env", List.of("development"));
        assertEquals(first, resolver.resolve("ec2", action, request));
        assertEquals(List.of(Map.of("aws:ResourceTag/Env", List.of("production"),
                        "ec2:ResourceTag/Env", List.of("production")), Map.of(), first),
                resolver.resolveRemainingTargets("ec2", action, request));
        assertNull(resolver.resolve("ec2", action, formRequest("ResourceId.1=i-first&InstanceId.2=i-second")));
        assertEquals(List.of(), resolver.resolveRemainingTargets("ec2", action,
                formRequest("ResourceId.1=i-first&InstanceId.2=i-second")));
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("Action", action.substring(4));
        query.add("InstanceId.1", "i-first");
        query.add("InstanceId.1", "i-decoy");
        query.add("InstanceId.2", "i-second");
        query.add("InstanceId.4", "i-gap");
        ContainerRequestContext get = queryRequest("ec2", query);
        assertEquals(first, resolver.resolve("ec2", action, get));
        assertEquals(List.of(Map.of("aws:ResourceTag/Env", List.of("production"),
                        "ec2:ResourceTag/Env", List.of("production"))),
                resolver.resolveRemainingTargets("ec2", action, get));
    }

    @Test
    void ec2ContextIsAbsentWhenNoResourceIsNamedOrTheActionIsNotCovered() {
        assertNull(resolver.resolve("ec2", "ec2:DescribeInstances", formRequest("Action=DescribeInstances")));
        assertNull(resolver.resolve("ec2", "ec2:DescribeVpcs", formRequest("Action=DescribeVpcs")));
        assertNull(resolver.resolve("ec2", "ec2:CreateTags",
                formRequest("Action=CreateTags&ResourceId.1=i-0123456789")));
    }

    @Test
    void formParametersAreBufferedOncePerRequest() {
        ContainerRequestContext containerRequest = formRequest("Action=TerminateInstances&InstanceId.1=i-1");
        when(ec2Service.resourceTags("us-east-1", "i-1")).thenReturn(List.of(new Tag("Team", "payments")));

        resolver.resolve("ec2", "ec2:TerminateInstances", containerRequest);

        verify(containerRequest).setEntityStream(any());
        verify(containerRequest).setProperty(eq("floci.bufferedFormBody"), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Value=%ZZ", "Value=%", "Value=%A", "%ZZ=value"})
    void malformedFormsNeverReturnOrCachePartialParameters(String malformed) {
        ContainerRequestContext request = formRequest("Action=StartInstances&InstanceId.1=i-first&" + malformed);
        for (int attempt = 0; attempt < 2; attempt++) {
            WebApplicationException error = assertThrows(WebApplicationException.class,
                    () -> IamConditionContextResolver.formParameters(request));
            assertEquals(404, error.getResponse().getStatus());
            assertEquals("application/xml", error.getResponse().getMediaType().toString());
            assertTrue(error.getResponse().getEntity().toString().contains("<Code>MalformedQueryString</Code>"));
        }
        verify(request, never()).setProperty(eq("floci.bufferedFormBody"), any());
    }

    // ── The resolved context drives the real evaluator ─────────────────────────

    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());

    @Test
    void resourceTagConditionAllowsATaggedInstanceAndDeniesAnUntaggedOne() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:TerminateInstances","Resource":"*",
                   "Condition":{"StringEquals":{"aws:ResourceTag/Team":"payments"}}}
                ]}""";
        String body = "Action=TerminateInstances&InstanceId.1=i-0123456789";

        when(ec2Service.resourceTags("us-east-1", "i-0123456789")).thenReturn(List.of(new Tag("Team", "payments")));
        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(List.of(policy),
                "ec2:TerminateInstances", "*",
                resolver.resolve("ec2", "ec2:TerminateInstances", formRequest(body))));

        when(ec2Service.resourceTags("us-east-1", "i-0123456789")).thenReturn(List.of(new Tag("Team", "engineering")));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(policy),
                "ec2:TerminateInstances", "*",
                resolver.resolve("ec2", "ec2:TerminateInstances", formRequest(body))));
    }

    @Test
    void requestTagConditionAllowsTheDemandedTagValueAndDeniesAnotherOne() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:CreateTags","Resource":"*",
                   "Condition":{"StringEquals":{"aws:RequestTag/CostCenter":"1234"}}}
                ]}""";

        ContainerRequestContext demanded = formRequest(
                "Action=CreateTags&ResourceId.1=i-1&Tag.1.Key=CostCenter&Tag.1.Value=1234");
        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(List.of(policy), "ec2:CreateTags", "*",
                withTableTags("ec2:CreateTags", demanded, resolver.resolve("ec2", "ec2:CreateTags", demanded))
                        .getFirst()));
        ContainerRequestContext other = formRequest(
                "Action=CreateTags&ResourceId.1=i-1&Tag.1.Key=CostCenter&Tag.1.Value=9999");
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(policy), "ec2:CreateTags", "*",
                withTableTags("ec2:CreateTags", other, resolver.resolve("ec2", "ec2:CreateTags", other))
                        .getFirst()));
    }

    /**
     * The contexts the enforcement filter checks {@code operation}'s own action with on one target: the resolver's
     * {@code context}, with the tags the request carries from the tag-on-create table, which gives EC2's tagging
     * operations theirs.
     */
    private static List<Map<String, List<String>>> withTableTags(String operation, ContainerRequestContext request,
                                                                Map<String, List<String>> context) {
        return IamConditionContextResolver.withRequestTags(context, TagOnCreate.of(operation, request)
                .filter(TagOnCreate.Tagging::requestTags).map(TagOnCreate::requestTagContexts).orElse(List.of()));
    }

    @Test
    void resourceTagConditionOnABucketFollowsItsOwnerTag() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:GetBucketTagging","Resource":"*",
                   "Condition":{"StringEquals":{"aws:ResourceTag/Owner":"alice"}}}
                ]}""";

        String bucket = "arn:aws:s3:::my-bucket";
        IamConditionContextResolver reading = resolverReading(new S3StoredResourceArns(s3Service));

        when(s3Service.storedTags(bucket)).thenReturn(Map.of("Owner", "alice"));
        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(List.of(policy), "s3:GetBucketTagging", bucket,
                bucketContext(reading, bucket)));

        when(s3Service.storedTags(bucket)).thenReturn(Map.of("Owner", "bob"));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(policy), "s3:GetBucketTagging", bucket,
                bucketContext(reading, bucket)));
    }

    /** The context of {@code s3:GetBucketTagging} on {@code bucket}: the request's, and the bucket's stored tags. */
    private Map<String, List<String>> bucketContext(IamConditionContextResolver reading, String bucket) {
        return IamConditionContextResolver.withResourceTags(
                resolver.resolve("s3", "s3:GetBucketTagging", s3Request("/my-bucket", "")),
                reading.resourceTags("s3:GetBucketTagging", bucket));
    }

    // ── Every target of a multi-resource request is evaluated ──────────────────

    @Test
    void remainingTargetsCarryEachLaterResourcesOwnTags() {
        when(ec2Service.resourceTags("us-east-1", "i-1")).thenReturn(List.of(new Tag("Team", "payments")));
        when(ec2Service.resourceTags("us-east-1", "i-2")).thenReturn(List.of(new Tag("Team", "engineering")));
        when(ec2Service.resourceTags("us-east-1", "i-3")).thenReturn(List.of());
        ContainerRequestContext containerRequest = formRequest(
                "Action=TerminateInstances&InstanceId.1=i-1&InstanceId.2=i-2&InstanceId.3=i-3");

        List<Map<String, List<String>>> remaining =
                resolver.resolveRemainingTargets("ec2", "ec2:TerminateInstances", containerRequest);

        assertEquals(2, remaining.size());
        assertEquals(List.of("engineering"), remaining.get(0).get("aws:ResourceTag/Team"));
        // An untagged target still gets its own, empty, context so a tag condition fails on it.
        assertEquals(Map.of(), remaining.get(1));
    }

    @Test
    void remainingTargetsOfCreateTagsTakeTheRequestedTagsPerResource() {
        when(ec2Service.resourceTags("us-east-1", "vpc-2")).thenReturn(List.of(new Tag("Owner", "bob")));
        ContainerRequestContext containerRequest = formRequest(
                "Action=CreateTags&ResourceId.1=vpc-1&ResourceId.2=vpc-2&Tag.1.Key=Env&Tag.1.Value=prod");

        List<Map<String, List<String>>> remaining =
                resolver.resolveRemainingTargets("ec2", "ec2:CreateTags", containerRequest);

        assertEquals(1, remaining.size());
        // A VPC's id, whose prefix botocore gives, names the VPC, which takes its type's ec2:ResourceTag too.
        assertEquals(Map.of("aws:ResourceTag/Owner", List.of("bob"), "ec2:ResourceTag/Owner", List.of("bob")),
                remaining.get(0));
        Map<String, List<String>> checked = withTableTags("ec2:CreateTags", containerRequest, remaining.get(0))
                .getFirst();
        assertEquals(List.of("prod"), checked.get("aws:RequestTag/Env"));
        assertEquals(List.of("bob"), checked.get("aws:ResourceTag/Owner"));
    }

    @Test
    void singleTargetRequestsAndOtherServicesHaveNoRemainingTargets() {
        assertEquals(List.of(), resolver.resolveRemainingTargets("ec2", "ec2:TerminateInstances",
                formRequest("Action=TerminateInstances&InstanceId.1=i-1")));
        assertEquals(List.of(), resolver.resolveRemainingTargets("ec2", "ec2:RunInstances",
                formRequest("Action=RunInstances&TagSpecification.1.ResourceType=instance")));
        assertEquals(List.of(), resolver.resolveRemainingTargets("s3", "s3:DeleteBucket",
                s3Request("/my-bucket", "")));
    }

    @Test
    void policyMustHoldForEveryTargetNotJustTheFirst() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:TerminateInstances","Resource":"*",
                   "Condition":{"StringEquals":{"aws:ResourceTag/Team":"payments"}}}
                ]}""";
        String body = "Action=TerminateInstances&InstanceId.1=i-1&InstanceId.2=i-2";
        when(ec2Service.resourceTags("us-east-1", "i-1")).thenReturn(List.of(new Tag("Team", "payments")));

        when(ec2Service.resourceTags("us-east-1", "i-2")).thenReturn(List.of(new Tag("Team", "engineering")));
        assertEquals(Decision.DENY, decisionForEveryTarget(policy, "ec2:TerminateInstances", formRequest(body)));

        when(ec2Service.resourceTags("us-east-1", "i-2")).thenReturn(List.of(new Tag("Team", "payments")));
        assertEquals(Decision.ALLOW, decisionForEveryTarget(policy, "ec2:TerminateInstances", formRequest(body)));
    }

    @Test
    void aRepeatedNumberedParameterKeepsItsFirstValueLikeTheHandlers() {
        when(ec2Service.resourceTags("us-east-1", "i-first")).thenReturn(List.of(new Tag("Team", "engineering")));
        when(ec2Service.resourceTags("us-east-1", "i-second")).thenReturn(List.of(new Tag("Team", "payments")));

        Map<String, List<String>> conditions = resolver.resolve("ec2", "ec2:TerminateInstances",
                formRequest("Action=TerminateInstances&InstanceId.1=i-first&InstanceId.1=i-second"));

        assertEquals(List.of("engineering"), conditions.get("aws:ResourceTag/Team"));
    }

    @Test
    void remainingTargetsStopAtTheFirstNumberingGapLikeTheHandlers() {
        when(ec2Service.resourceTags("us-east-1", "i-2")).thenReturn(List.of(new Tag("Team", "payments")));

        assertEquals(List.of(), resolver.resolveRemainingTargets("ec2", "ec2:TerminateInstances",
                formRequest("Action=TerminateInstances&InstanceId.2=i-2")));
        assertEquals(List.of(), resolver.resolveRemainingTargets("ec2", "ec2:TerminateInstances",
                formRequest("Action=TerminateInstances&InstanceId.1=i-1&InstanceId.3=i-3")));
    }

    @Test
    void aRepeatedKeyCannotSwapAnAllowedResourceInFrontOfTheDeniedOne() {
        String policy = """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ec2:TerminateInstances","Resource":"*",
                   "Condition":{"StringEquals":{"aws:ResourceTag/Team":"payments"}}}
                ]}""";
        when(ec2Service.resourceTags("us-east-1", "i-denied")).thenReturn(List.of(new Tag("Team", "engineering")));
        when(ec2Service.resourceTags("us-east-1", "i-allowed")).thenReturn(List.of(new Tag("Team", "payments")));

        // The handler terminates i-denied, the first value, so that is what must be authorized.
        assertEquals(Decision.DENY, decisionForEveryTarget(policy, "ec2:TerminateInstances",
                formRequest("Action=TerminateInstances&InstanceId.1=i-denied&InstanceId.1=i-allowed")));
    }

    @Test
    void globalKeysArePopulatedForEveryServiceAndAction() {
        Map<String, List<String>> conditions = IamConditionContextResolver.withGlobalContext(
                null, "arn:aws:lambda:eu-west-2:000000000000:function:task", "eu-west-2",
                "000000000000", "000000000000");

        assertEquals(List.of("000000000000"), conditions.get("aws:ResourceAccount"));
        assertEquals(List.of("000000000000"), conditions.get("aws:PrincipalAccount"));
        assertEquals(List.of("eu-west-2"), conditions.get("aws:RequestedRegion"));
        assertEquals(List.of("false"), conditions.get("aws:PrincipalIsAWSService"));
        assertFalse(conditions.containsKey("s3:ResourceAccount"));
    }

    @Test
    void anEc2ActionCarriesTheRegionItIsCalledInUnderTheKeyItsGuideEquatesWithTheGlobalOne() {
        // "All Amazon EC2 actions support the aws:RequestedRegion and ec2:Region condition keys."
        String instance = "arn:aws:ec2:eu-central-1:000000000000:instance/i-1";
        Map<String, List<String>> frankfurt = IamConditionContextResolver.withGlobalContext(
                null, instance, "eu-central-1", "000000000000", "000000000000", "ec2:TerminateInstances");
        Map<String, List<String>> london = IamConditionContextResolver.withGlobalContext(
                null, instance, "eu-west-2", "000000000000", "000000000000", "ec2:TerminateInstances");

        assertEquals(List.of("eu-central-1"), frankfurt.get("ec2:Region"));
        assertEquals(List.of("eu-west-2"), london.get("ec2:Region"));
        // The guide's example, with ec2:Region in place of aws:RequestedRegion.
        String policy = """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Action":"ec2:*","Resource":"*"},
                 {"Effect":"Deny","Action":"ec2:*","Resource":"*",
                  "Condition":{"StringNotEquals":{"ec2:Region":"eu-central-1"}}}]}""";
        assertEquals(Decision.ALLOW, evaluator.simulateCustomPolicy(List.of(policy), "ec2:TerminateInstances",
                instance, frankfurt));
        assertEquals(Decision.DENY, evaluator.simulateCustomPolicy(List.of(policy), "ec2:TerminateInstances",
                instance, london));
        // An action of another service does not take it, nor does a context built for no action or no Region.
        String function = "arn:aws:lambda:eu-west-2:000000000000:function:f";
        assertFalse(IamConditionContextResolver.withGlobalContext(null, function, "eu-west-2", "000000000000",
                "000000000000", "lambda:InvokeFunction").containsKey("ec2:Region"));
        assertFalse(IamConditionContextResolver.withGlobalContext(null, instance, "eu-west-2", "000000000000",
                "000000000000").containsKey("ec2:Region"));
        assertFalse(IamConditionContextResolver.withGlobalContext(null, instance, null, "000000000000",
                "000000000000", "ec2:TerminateInstances").containsKey("ec2:Region"));
    }

    @Test
    void resourceAccountComesFromTheResourceArnWhenItCarriesOne() {
        Map<String, List<String>> conditions = IamConditionContextResolver.withGlobalContext(
                Map.of("service:key", List.of("value")),
                "arn:aws:sqs:eu-west-2:111111111111:queue", "eu-west-2", "000000000000", "000000000000");

        assertEquals(List.of("111111111111"), conditions.get("aws:ResourceAccount"));
        assertEquals(List.of("value"), conditions.get("service:key"));
        assertFalse(conditions.containsKey("aws:SecureTransport"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:s3:::partner-bucket", "arn:aws:s3:::partner-bucket/report.csv",
            "arn:aws-cn:s3:::partner-bucket/report.csv", "arn:aws-us-gov:s3:::partner-bucket"})
    void resourceAccountIsTheBucketOwnerWhenAnS3ArnCarriesNoAccount(String resourceArn) {
        // S3 bucket and object ARNs have an empty account segment by design, so the owner has to
        // come from service state. Falling back to the caller would make a cross-account bucket
        // look like the caller's own.
        Map<String, List<String>> conditions = IamConditionContextResolver.withGlobalContext(
                null, resourceArn, "eu-west-2",
                "000000000000", "111111111111", "s3:GetObject");

        assertEquals(List.of("111111111111"), conditions.get("aws:ResourceAccount"));
        assertEquals(List.of("111111111111"), conditions.get("s3:ResourceAccount"));
        assertEquals(List.of("000000000000"), conditions.get("aws:PrincipalAccount"));
    }

    @Test
    void resourceAccountIsOmittedWhenNeitherTheArnNorServiceStateKnowsTheOwner() {
        Map<String, List<String>> conditions = IamConditionContextResolver.withGlobalContext(
                null, "arn:aws:s3:::orphan-bucket", "eu-west-2", "000000000000", null);

        assertFalse(conditions.containsKey("aws:ResourceAccount"),
                "guessing the owner would authorize cross-account access a Condition meant to refuse");
        assertFalse(conditions.containsKey("s3:ResourceAccount"));
        assertEquals(List.of("000000000000"), conditions.get("aws:PrincipalAccount"));
    }

    @Test
    void aServiceCallCarriesTheServiceAndItsSourceButNoIamPrincipal() {
        Map<String, List<String>> conditions = IamConditionContextResolver.serviceCallContext(
                "ses.amazonaws.com", "arn:aws:sns:eu-west-2:111122223333:events", "111122223333",
                "arn:aws:ses:eu-west-2:444455556666:configuration-set/my-set", "444455556666");

        // The time of the request is on a service call as on every request; the rest is exact.
        assertTrue(conditions.containsKey("aws:CurrentTime"));
        assertTrue(conditions.containsKey("aws:EpochTime"));
        Map<String, List<String>> rest = new HashMap<>(conditions);
        rest.remove("aws:CurrentTime");
        rest.remove("aws:EpochTime");
        assertEquals(Map.of(
                "aws:PrincipalIsAWSService", List.of("true"),
                "aws:ViaAWSService", List.of("false"),
                "aws:ViaAWSMCPService", List.of("false"),
                "aws:PrincipalServiceName", List.of("ses.amazonaws.com"),
                "aws:PrincipalServiceNamesList", List.of("ses.amazonaws.com"),
                "aws:SourceArn", List.of("arn:aws:ses:eu-west-2:444455556666:configuration-set/my-set"),
                "aws:SourceAccount", List.of("444455556666"),
                "aws:SourceOwner", List.of("444455556666"),
                "aws:ResourceAccount", List.of("111122223333"),
                "aws:RequestedRegion", List.of("eu-west-2")), rest);
    }

    @Test
    void onlyACallToATopicFromAServiceSnsListsCarriesSourceOwner() {
        Map<String, List<String>> fromS3 = IamConditionContextResolver.serviceCallContext(
                "s3.amazonaws.com", "arn:aws:sns:eu-west-2:111122223333:events", "111122223333",
                "arn:aws:s3:::bucket", "111122223333");
        Map<String, List<String>> toQueue = IamConditionContextResolver.serviceCallContext(
                "ses.amazonaws.com", "arn:aws:sqs:eu-west-2:111122223333:events", "111122223333",
                "arn:aws:ses:eu-west-2:111122223333:configuration-set/my-set", "111122223333");

        assertFalse(fromS3.containsKey("aws:SourceOwner"));
        assertEquals(List.of("111122223333"), fromS3.get("aws:SourceAccount"));
        assertFalse(toQueue.containsKey("aws:SourceOwner"));
    }

    @Test
    void aServicePublishingToATopicCarriesTheKeysTheSnsGuideGrantsItUnderInAnyPartition() {
        Map<String, List<String>> china = IamConditionContextResolver.serviceCallContext(
                "ses.amazonaws.com.cn", "arn:aws-cn:sns:cn-north-1:111122223333:events", "111122223333",
                null, "444455556666");
        Map<String, List<String>> noSource = IamConditionContextResolver.serviceCallContext(
                "ses.amazonaws.com", "arn:aws:sns:eu-west-2:111122223333:events", "111122223333", null, null);

        assertEquals(List.of("444455556666"), china.get("aws:SourceOwner"));
        assertFalse(noSource.containsKey("aws:SourceOwner"));
    }

    @Test
    void aServiceCallWithNoSourceLeavesTheSourceKeysOut() {
        Map<String, List<String>> conditions = IamConditionContextResolver.serviceCallContext(
                "ses.amazonaws.com", "arn:aws:s3:::bucket", "111122223333", null, null, "s3:PutObject");

        assertFalse(conditions.containsKey("aws:SourceArn"));
        assertFalse(conditions.containsKey("aws:SourceAccount"));
        assertEquals(List.of("111122223333"), conditions.get("aws:ResourceAccount"));
        assertEquals(List.of("111122223333"), conditions.get("s3:ResourceAccount"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"s3:AllowVendedLogDeliveryForResource", "s3:PutAccessPointPublicAccessBlock", "s3:UnknownAction", "sns:Publish"})
    void resourceAccountKeyIsAbsentForActionsNotListingIt(String action) {
        Map<String, List<String>> signed = IamConditionContextResolver.withGlobalContext(
                null, "arn:aws:s3:::bucket", "us-east-1", "222233334444", "111122223333", action);
        Map<String, List<String>> service = IamConditionContextResolver.serviceCallContext(
                "ses.amazonaws.com", "arn:aws:s3:::bucket", "111122223333", null, null, action);
        for (Map<String, List<String>> context : List.of(signed, service)) {
            assertEquals(List.of("111122223333"), context.get("aws:ResourceAccount"));
            assertFalse(context.containsKey("s3:ResourceAccount"));
        }
    }

    private Decision decisionForEveryTarget(String policy, String action, ContainerRequestContext request) {
        Decision first = evaluator.simulateCustomPolicy(List.of(policy), action, "*",
                resolver.resolve("ec2", action, request));
        if (first == Decision.DENY) {
            return first;
        }
        for (Map<String, List<String>> target : resolver.resolveRemainingTargets("ec2", action, request)) {
            if (evaluator.simulateCustomPolicy(List.of(policy), action, "*", target) == Decision.DENY) {
                return Decision.DENY;
            }
        }
        return Decision.ALLOW;
    }

    /** What a handler says a request makes: each of {@code records}, none defined by the request's own parameters. */
    private static PlannedResources.Plan plan(Object... records) {
        return new PlannedResources.Plan(Arrays.stream(records).map(made -> new PlannedResources.Made(made, false))
                .toList(), List.of(), List.of());
    }
}
