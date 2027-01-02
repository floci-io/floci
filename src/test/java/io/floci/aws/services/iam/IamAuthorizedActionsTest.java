package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.TaggingApiActions;
import io.floci.aws.services.iam.IamAuthorizedActions.BrokerCheck;
import io.floci.aws.services.iam.IamAuthorizedActions.Companion;
import io.floci.aws.services.iam.IamAuthorizedActions.IntegrationGrant;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IamAuthorizedActionsTest {

    /**
     * A Secrets Manager batch read needs {@code secretsmanager:GetSecretValue} on each secret it reads ("you must have
     * secretsmanager:GetSecretValue for each secret"), and an operation the file gives none needs none.
     */
    @Test
    void aBatchReadNeedsGetSecretValueOnEachSecret() {
        assertEquals(List.of(new IamAuthorizedActions.PerEntry("secretsmanager:GetSecretValue", "Secret")),
                IamAuthorizedActions.perEntry("secretsmanager:BatchGetSecretValue"));
        assertEquals(List.of(), IamAuthorizedActions.perEntry("secretsmanager:GetSecretValue"));
    }

    /**
     * The S3 user guide's ACL overview gives the default ACL as the owner's full control, each canned ACL's grants as
     * its table does ("The AllUsers group ... gets READ access", "Bucket owner gets READ access. If you specify this
     * canned ACL when creating a bucket, Amazon S3 ignores it."), and the All Users group, not the Authenticated Users
     * group, as admitting unsigned requests.
     */
    @Test
    void cannedAclsAndPredefinedGroupsAreAsTheAclOverviewGivesThem() {
        String allUsers = "http://acs.amazonaws.com/groups/global/AllUsers";
        assertEquals(List.of(new IamAuthorizedActions.AclGrant("owner", "", List.of("FULL_CONTROL"))),
                IamAuthorizedActions.defaultAclGrants());
        assertEquals(List.of(new IamAuthorizedActions.AclGrant("owner", "", List.of("FULL_CONTROL")),
                        new IamAuthorizedActions.AclGrant("group", allUsers, List.of("READ"))),
                IamAuthorizedActions.cannedAcl("public-read").orElseThrow().grants());
        IamAuthorizedActions.CannedAcl bucketOwnerRead = IamAuthorizedActions.cannedAcl("bucket-owner-read")
                .orElseThrow();
        assertTrue(bucketOwnerRead.grants().get(1).toBucketOwner());
        assertEquals(Set.of("bucket"), bucketOwnerRead.ignoredCreating());
        assertEquals(Set.of(), IamAuthorizedActions.cannedAcl("public-read").orElseThrow().ignoredCreating());
        assertEquals(Optional.empty(), IamAuthorizedActions.cannedAcl("public-write"));
        assertEquals(Optional.empty(), IamAuthorizedActions.cannedAcl(null));
        assertTrue(IamAuthorizedActions.aclGroupAdmitsUnsigned(allUsers));
        assertFalse(IamAuthorizedActions.aclGroupAdmitsUnsigned(
                "http://acs.amazonaws.com/groups/global/AuthenticatedUsers"));
        assertFalse(IamAuthorizedActions.aclGroupAdmitsUnsigned(null));
        assertTrue(IamAuthorizedActions.aclPermissionCovers("FULL_CONTROL", "READ"));
        assertTrue(IamAuthorizedActions.aclPermissionCovers("READ", "READ"));
        assertFalse(IamAuthorizedActions.aclPermissionCovers("READ", "FULL_CONTROL"));
        assertFalse(IamAuthorizedActions.aclPermissionCovers("READ", "WRITE"));
    }

    /**
     * The S3 user guide's Object Ownership page lists Bucket owner enforced under "ACLs disabled", says such a bucket
     * accepts "the bucket-owner-full-control canned ACL or equivalent forms of this ACL expressed in XML", and gives
     * the bucket owner the new objects other accounts write with that canned ACL where Bucket owner preferred is set.
     */
    @Test
    void eachObjectOwnershipSettingIsAsTheObjectOwnershipPageSays() {
        assertEquals(Optional.of(new IamAuthorizedActions.ObjectOwnershipSetting(true, "bucket-owner-full-control",
                null)), IamAuthorizedActions.objectOwnership("BucketOwnerEnforced"));
        assertEquals(Optional.of(new IamAuthorizedActions.ObjectOwnershipSetting(false, null,
                "bucket-owner-full-control")), IamAuthorizedActions.objectOwnership("BucketOwnerPreferred"));
        assertEquals(Optional.of(new IamAuthorizedActions.ObjectOwnershipSetting(false, null, null)),
                IamAuthorizedActions.objectOwnership("ObjectWriter"));
        assertEquals(Optional.empty(), IamAuthorizedActions.objectOwnership("bucketownerenforced"));
        assertEquals(Optional.empty(), IamAuthorizedActions.objectOwnership(null));
        Set<String> canned = Set.of("private", "bucket-owner-full-control");
        for (String broken : List.of("{\"aclsDisabled\": true}", "{\"aclsDisabled\": false, \"accepts\": \"private\"}",
                "{\"aclsDisabled\": \"yes\", \"accepts\": \"private\"}",
                "{\"aclsDisabled\": true, \"accepts\": \"owner-only\"}",
                "{\"aclsDisabled\": false, \"ownedByBucketOwnerWith\": \"owner-only\"}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.readObjectOwnership(
                    JacksonConfig.jsonMapper().readTree("{\"BucketOwnerEnforced\": " + broken + "}"), canned), broken);
        }
        for (String withoutAclsDisabled : List.of("{}", "{\"ObjectWriter\": {\"aclsDisabled\": false}}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.readObjectOwnership(
                    JacksonConfig.jsonMapper().readTree(withoutAclsDisabled), canned), withoutAclsDisabled);
        }
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.readObjectOwnership(
                JacksonConfig.jsonMapper().readTree("{}").path("objectOwnership"), canned));
    }

    /**
     * Each Resource Groups Tagging API write needs, on each resource it names, the tagging permission of the service
     * that owns it ("you must also have the tagging permission defined by the service that created the resource"),
     * an action the entry's resource type chooses from a side of the tagging API action table, read with the members
     * of its request that botocore's model gives the resources and the tags or tag keys in.
     */
    @Test
    void eachTaggingApiWriteNeedsTheOwningServicesActionChosenByEachEntrysType() {
        assertEquals(List.of(IamAuthorizedActions.PerEntry.byResourceType(new IamAuthorizedActions.TaggingWrite(
                TaggingApiActions.Side.TAG, "ResourceARNList", "Tags", null))),
                IamAuthorizedActions.perEntry("tag:TagResources"));
        assertEquals(List.of(IamAuthorizedActions.PerEntry.byResourceType(new IamAuthorizedActions.TaggingWrite(
                TaggingApiActions.Side.UNTAG, "ResourceARNList", null, "TagKeys"))),
                IamAuthorizedActions.perEntry("tag:UntagResources"));
        assertEquals(List.of(), IamAuthorizedActions.perEntry("tag:GetResources"));
    }

    /** The handler and the role path read a tagging write's sides of the tagging API action table from one place. */
    @Test
    void eachTaggingApiWriteChecksTheSideItsPerEntryRowNames() {
        assertEquals(List.of(TaggingApiActions.Side.TAG), IamAuthorizedActions.taggingSides("tag:TagResources"));
        assertEquals(List.of(TaggingApiActions.Side.UNTAG), IamAuthorizedActions.taggingSides("tag:UntagResources"));
        assertEquals(List.of(), IamAuthorizedActions.taggingSides("tag:GetResources"));
    }

    /**
     * A per-entry action chosen from no side of the tagging API action table, with an action beside it, or without the
     * members the check reads, fails.
     */
    @ParameterizedTest
    @ValueSource(strings = {"{\"byResourceType\": \"both\", \"resources\": \"Arns\", \"tags\": \"Tags\"}",
            "{\"byResourceType\": \"tag\", \"resources\": \"Arns\", \"action\": \"tag:TagResources\"}",
            "{\"byResourceType\": \"tag\"}", "{\"byResourceType\": \"tag\", \"resources\": \"Arns\"}",
            "{\"byResourceType\": \"tag\", \"tags\": \"Tags\", \"tagKeys\": \"Keys\"}",
            "{\"byResourceType\": \"tag\", \"resources\": \"Arns\", \"tags\": \"Tags\", \"tagKeys\": \"Keys\"}"})
    void aMalformedPerEntryChoiceByResourceTypeIsRefused(String entry) {
        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, ";
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base
                + "\"perEntry\": {\"tag\": {\"TagResources\": [" + entry + "]}}}")));
    }

    @Test
    void batchOperationsAreAuthorizedAsTheirSingleItemAction() {
        assertEquals("sqs:SendMessage", IamAuthorizedActions.actionFor("sqs", "SendMessageBatch"));
        assertEquals("sqs:DeleteMessage", IamAuthorizedActions.actionFor("sqs", "DeleteMessageBatch"));
        assertEquals("sqs:ChangeMessageVisibility",
                IamAuthorizedActions.actionFor("sqs", "ChangeMessageVisibilityBatch"));
        assertEquals("sns:Publish", IamAuthorizedActions.actionFor("sns", "PublishBatch"));
    }

    @Test
    void budgetsOperationsAreAuthorizedAsModifyBudgetOrViewBudget() {
        assertEquals("budgets:ModifyBudget", IamAuthorizedActions.actionFor("budgets", "CreateBudget"));
        assertEquals("budgets:ModifyBudget", IamAuthorizedActions.actionFor("budgets", "UpdateSubscriber"));
        assertEquals("budgets:ViewBudget", IamAuthorizedActions.actionFor("budgets", "DescribeBudgets"));
        // A budget action is authorized by an action of its own.
        assertEquals("budgets:CreateBudgetAction", IamAuthorizedActions.actionFor("budgets", "CreateBudgetAction"));
    }

    /**
     * CloudWatch's PromQL operations are authorized as the user guide's PromQL permissions say, a query also needing
     * {@code cloudwatch:ListMetrics} on every request: "To execute PromQL queries, you need both
     * cloudwatch:GetMetricData and cloudwatch:ListMetrics permissions".
     */
    @Test
    void promQlOperationsAreAuthorizedAsTheUserGuidesPermissionsSay() {
        assertEquals("cloudwatch:ListMetrics", IamAuthorizedActions.actionFor("cloudwatch", "GetSeries"));
        assertEquals("cloudwatch:ListMetrics", IamAuthorizedActions.actionFor("cloudwatch", "GetLabels"));
        assertEquals("cloudwatch:GetMetricData", IamAuthorizedActions.actionFor("cloudwatch", "QueryMetrics"));
        assertEquals(List.of(IamAuthorizedActions.Companion.onEveryRequest("cloudwatch:ListMetrics", List.of())),
                IamAuthorizedActions.companions("cloudwatch:QueryMetrics"));
        assertEquals(List.of(), IamAuthorizedActions.companions("cloudwatch:GetSeries"));
    }

    /**
     * A delivery source needs the {@code AllowVendedLogDeliveryForResource} action of the service whose resource its
     * {@code resourceArn} names, on that resource: S3's on a bucket ("Access Denied on PutDeliverySource – The caller
     * needs the logs:PutDeliverySource and s3:AllowVendedLogDeliveryForResource permission").
     */
    @Test
    void aDeliverySourceNeedsTheVendingServicesActionOnTheResourceItNames() {
        IamAuthorizedActions.Companion bucket = IamAuthorizedActions.companions("logs:PutDeliverySource").stream()
                .filter(companion -> companion.action().equals("s3:AllowVendedLogDeliveryForResource"))
                .findFirst().orElseThrow();
        assertEquals(List.of("resourceArn"), bucket.on());
        assertEquals(List.of("bucket"), bucket.types());
        assertTrue(IamAuthorizedActions.companions("logs:PutDeliverySource").stream()
                .allMatch(companion -> companion.action().endsWith(":AllowVendedLogDeliveryForResource")
                        && companion.on().equals(List.of("resourceArn"))));
    }

    @Test
    void aCompanionEveryRequestNeedsNamesNoSourceOfAValue() throws IOException {
        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, ";
        IamAuthorizedActions.Table parsed = IamAuthorizedActions.parse(json("{" + base + "\"companions\": "
                + "{\"cloudwatch\": {\"QueryMetrics\": [{\"action\": \"cloudwatch:ListMetrics\", "
                + "\"always\": true}]}}}"));
        assertTrue(parsed.companions().get("cloudwatch:QueryMetrics").getFirst().always());
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base + "\"companions\": "
                + "{\"cloudwatch\": {\"QueryMetrics\": [{\"action\": \"cloudwatch:ListMetrics\", \"always\": true, "
                + "\"member\": \"Query\"}]}}}")));
    }

    /**
     * CodeArtifact's GetAuthorizationToken needs sts:GetServiceBearerToken, as its user guide says ("Both the
     * sts:GetServiceBearerToken and the codeartifact:GetAuthorizationToken permissions are required to call the
     * CodeArtifact GetAuthorizationToken API"), checked on * with the service's name and the request's duration.
     */
    @Test
    void getAuthorizationTokenNeedsTheBearerTokenActionOnAnyResourceWithItsKeys() {
        assertEquals(List.of(IamAuthorizedActions.Companion.onEveryRequestAnywhere("sts:GetServiceBearerToken", Map.of(
                        "sts:AWSServiceName", new IamAuthorizedActions.CompanionKey(null, "codeartifact.amazonaws.com"),
                        "sts:DurationSeconds", new IamAuthorizedActions.CompanionKey("?duration", null)))),
                IamAuthorizedActions.companions("codeartifact:GetAuthorizationToken"));
    }

    /**
     * The Bedrock user guide's trusted access programs say "For organization scope, [...] The caller needs permission
     * for organizations:DescribeOrganization": every request of an organization operation whose API page says it
     * "requires operation permission and management-account or Bedrock-specific delegated-administrator authority"
     * needs it, and an organization's data retention storage needs it for the programs whose caller permissions give
     * it, those of the model providers its URI's {@code {modelProvider}} names.
     */
    @Test
    void bedrocksOrganizationScopeNeedsDescribeOrganizationOnAnyResource() {
        assertEquals(List.of(IamAuthorizedActions.Companion.onEveryRequestAnywhere(
                        "organizations:DescribeOrganization", Map.of())),
                IamAuthorizedActions.companions("bedrock:StartTrustedAccessProgramOrganizationApplication"));
        IamAuthorizedActions.Companion storage = IamAuthorizedActions.companions(
                "bedrock:PutOrganizationDataRetentionStorage").getFirst();
        assertEquals("organizations:DescribeOrganization", storage.action());
        assertEquals("/modelProvider", storage.member());
        assertEquals(List.of("anthropic", "openai"), storage.values());
        assertTrue(storage.anyResource());
        assertTrue(storage.readsPath());
        assertFalse(storage.always());
    }

    /**
     * The OpenAI program's caller permissions give a project's data retention storage "bedrock:UpdateProject, and
     * bedrock:GetProject on the project ARN"; the Anthropic program's give it its own actions only.
     */
    @Test
    void anOpenAiProjectsStorageNeedsUpdatingAndGettingItsProject() {
        List<IamAuthorizedActions.Companion> needed = IamAuthorizedActions.companions(
                "bedrock:PutProjectDataRetentionStorage");
        assertEquals(List.of("bedrock:UpdateProject", "bedrock:GetProject"),
                needed.stream().map(IamAuthorizedActions.Companion::action).toList());
        for (IamAuthorizedActions.Companion companion : needed) {
            assertEquals("/modelProvider", companion.member());
            assertEquals(List.of("openai"), companion.values());
            assertEquals(List.of("project"), companion.types());
            assertFalse(companion.anyResource());
        }
    }

    /**
     * The Bedrock user guide's reranking permissions say a Rerank needs "both the bedrock:Rerank and
     * bedrock:InvokeModel actions", the latter "optionally scoped to the reranking models", which the API reference
     * names in the request ("The ARN of the reranker model."): it is checked on the model the request names there.
     */
    @Test
    void aRerankNeedsInvokeModelOnTheRerankerModelItNames() {
        IamAuthorizedActions.Companion invoke = IamAuthorizedActions.companions("bedrock:Rerank").getFirst();
        assertEquals("bedrock:InvokeModel", invoke.action());
        assertEquals("rerankingConfiguration.bedrockRerankingConfiguration.modelConfiguration.modelArn",
                invoke.member());
        assertEquals(List.of(invoke.member()), invoke.on());
        assertTrue(invoke.types().contains("foundation-model"), String.valueOf(invoke.types()));
        assertTrue(invoke.readsPath());
    }

    /**
     * The Bedrock user guide gives "bedrock:RenderPrompt – Required to invoke a prompt from Prompt management", which
     * the API reference's modelId takes the ARN of ("If you use a prompt created through Prompt management, specify the
     * ARN of the prompt version."): a Converse is checked for it on the prompt the label of its URI names.
     */
    @Test
    void aConverseNeedsRenderPromptOnThePromptItsModelIdNames() {
        IamAuthorizedActions.Companion render = IamAuthorizedActions.companions("bedrock:Converse").stream()
                .filter(companion -> companion.action().equals("bedrock:RenderPrompt")).findFirst().orElseThrow();
        assertEquals("/modelId", render.member());
        assertEquals(List.of("/modelId"), render.on());
        assertEquals(List.of("prompt", "prompt-version"), render.types());
        assertTrue(render.readsPath());
    }

    /**
     * The Bedrock user guide's prerequisites require bedrock:ApplyGuardrail and bedrock:GetGuardrail during model
     * invocation: each needed on the guardrail {@code bedrock:GuardrailIdentifier} holds the ARN of.
     */
    @Test
    void aModelInvocationNeedsApplyAndGetGuardrailOnTheGuardrailItsKeyHolds() {
        for (String operation : List.of("bedrock:Converse", "bedrock:ConverseStream", "bedrock:InvokeModel",
                "bedrock:InvokeModelWithResponseStream")) {
            for (String action : List.of("bedrock:ApplyGuardrail", "bedrock:GetGuardrail")) {
                IamAuthorizedActions.Companion companion = only(operation, action);
                assertEquals("bedrock:GuardrailIdentifier", companion.keyResource());
                assertNull(companion.member());
                assertFalse(companion.always());
            }
        }
    }

    @Test
    void aCompanionCheckedOnAKeysResourceNamesAKeyOfItsNamespaceAndNothingElse() throws IOException {
        String base = "{\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"companions\": {\"bedrock\": {\"Converse\": [";
        IamAuthorizedActions.Companion parsed = IamAuthorizedActions.parse(json(base + "{\"action\": "
                + "\"bedrock:ApplyGuardrail\", \"keyResource\": \"bedrock:GuardrailIdentifier\", "
                + "\"callerPolicyWhenChained\": false}]}}}")).companions().get("bedrock:Converse").getFirst();
        assertEquals("bedrock:GuardrailIdentifier", parsed.keyResource());
        for (String companion : List.of(
                "{\"action\": \"bedrock:ApplyGuardrail\", \"keyResource\": \"kms:EncryptionContextKeys\", "
                        + "\"callerPolicyWhenChained\": false}",
                "{\"action\": \"bedrock:ApplyGuardrail\", \"keyResource\": \"bedrock:GuardrailIdentifier\", "
                        + "\"member\": \"a\", \"callerPolicyWhenChained\": false}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(base + companion + "]}}}")),
                    companion);
        }
    }

    @Test
    void apiGatewaysControlsAreReadFromTheRequestTheDefinitionItImportsAndTheRecordsItActsOn() {
        IamAuthorizedActions.Companion patch = only("apigateway:UpdateRestApi", "apigateway:UpdateRestApiPolicy");
        assertEquals("patchOperations[path=/policy].op", patch.member());
        assertTrue(patch.readsPath());
        assertTrue(only("apigateway:ImportRestApi", "apigateway:UpdateRestApiPolicy").readsDefinition());
        assertEquals(List.of("add"), only("apigateway:UpdateDomainName", "apigateway:AddCertificateToDomain").values());
        IamAuthorizedActions.Companion removal = only("apigateway:DeleteDomainName",
                "apigateway:RemoveCertificateFromDomain");
        assertEquals("mutualTlsAuthentication", removal.held());
        assertNull(removal.member());
        assertEquals(List.of("PortalProduct"), only("apigateway:PublishPortal", "apigateway:GetPortalProduct").types());
        assertEquals(List.of(List.of("/resource_arn"), List.of("/resource-arn")),
                IamAuthorizedActions.companions("apigateway:TagResource").stream()
                        .map(IamAuthorizedActions.Companion::on).toList());
    }

    @Test
    void aCompanionARecordCallsForNamesNothingOfTheRequestAndAnyTypesItHolds() throws IOException {
        String base = "{\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"companions\": {\"apigateway\": {\"PublishPortal\": [";
        IamAuthorizedActions.Companion parsed = IamAuthorizedActions.parse(json(base + "{\"action\": "
                + "\"apigateway:GetPortalProduct\", \"held\": \"includedPortalProductArns\", "
                + "\"types\": [\"PortalProduct\"]}]}}}")).companions().get("apigateway:PublishPortal").getFirst();
        assertEquals("includedPortalProductArns", parsed.held());
        assertEquals(List.of("PortalProduct"), parsed.types());
        assertFalse(parsed.readsDefinition());
        IamAuthorizedActions.Companion flagged = IamAuthorizedActions.parse(json(base + "{\"action\": "
                + "\"apigateway:GetPortalProduct\", \"held\": \"a.b\", \"member\": \"c\", \"values\": [\"true\"], "
                + "\"types\": [\"PortalProduct\"]}]}}}")).companions().get("apigateway:PublishPortal").getFirst();
        assertEquals("c", flagged.member());
        assertEquals(List.of("true"), flagged.values());
        assertFalse(flagged.readsPath());
        // A member given any value, as a ModifyDBClusterGroup's EngineVersion is.
        IamAuthorizedActions.Companion given = IamAuthorizedActions.parse(json(base + "{\"action\": "
                + "\"apigateway:GetPortalProduct\", \"held\": \"a.b\", \"member\": \"c\", "
                + "\"types\": [\"PortalProduct\"]}]}}}")).companions().get("apigateway:PublishPortal").getFirst();
        assertEquals("c", given.member());
        assertEquals(List.of(), given.values());
        // Checked on * where the record holds a resource of the types, as a blue/green deployment's Source.
        IamAuthorizedActions.Companion anywhere = IamAuthorizedActions.parse(json(base + "{\"action\": "
                + "\"apigateway:GetPortalProduct\", \"held\": \"a\", \"types\": [\"PortalProduct\"], "
                + "\"anyResource\": true, \"keys\": {}}]}}}")).companions().get("apigateway:PublishPortal")
                .getFirst();
        assertTrue(anywhere.anyResource());
        assertEquals("a", anywhere.held());
        assertEquals(List.of("PortalProduct"), anywhere.types());
        for (String companion : List.of(
                // Beside a member but a flag of the request's own on what the record holds of a type, a key, every
                // request or any resource; with no types; or holding nothing; checked on * with a member, or held in
                // a list's entries.
                "{\"action\": \"apigateway:GetPortalProduct\", \"held\": \"a\", \"anyResource\": true, "
                        + "\"member\": \"c\", \"types\": [\"PortalProduct\"]}",
                "{\"action\": \"apigateway:GetPortalProduct\", \"held\": \"a.b\", \"anyResource\": true, "
                        + "\"types\": [\"PortalProduct\"]}",
                "{\"action\": \"apigateway:GetPortalProduct\", \"held\": \"a\", \"member\": \"a\"}",
                "{\"action\": \"apigateway:GetPortalProduct\", \"held\": \"a\", \"member\": \"a\", "
                        + "\"values\": [\"true\"]}",
                "{\"action\": \"apigateway:GetPortalProduct\", \"held\": \"a\", \"member\": \"a.b\", "
                        + "\"values\": [\"true\"], \"types\": [\"PortalProduct\"]}",
                "{\"action\": \"apigateway:GetPortalProduct\", \"held\": \"a\", \"values\": [\"true\"], "
                        + "\"types\": [\"PortalProduct\"]}",
                "{\"action\": \"apigateway:GetPortalProduct\", \"held\": \"a\", \"key\": \"aws:A\"}",
                "{\"action\": \"apigateway:GetPortalProduct\", \"held\": \"a\", \"always\": true}",
                "{\"action\": \"apigateway:GetPortalProduct\", \"held\": \"a\", \"anyResource\": true}",
                "{\"action\": \"apigateway:GetPortalProduct\", \"held\": \"a\", \"types\": []}",
                "{\"action\": \"apigateway:GetPortalProduct\", \"held\": \"\"}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(base + companion + "]}}}")),
                    companion);
        }
    }

    /** The one companion of the operation that needs the action. */
    private static IamAuthorizedActions.Companion only(String operation, String action) {
        List<IamAuthorizedActions.Companion> found = IamAuthorizedActions.companions(operation).stream()
                .filter(companion -> companion.action().equals(action)).toList();
        assertEquals(1, found.size(), operation + " " + action);
        return found.getFirst();
    }

    @Test
    void aCompanionCheckedOnWhatMembersNameNamesThemAndTheirTypes() throws IOException {
        String base = "{\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"companions\": {\"bedrock\": {\"Rerank\": [";
        IamAuthorizedActions.Companion parsed = IamAuthorizedActions.parse(json(base + "{\"action\": "
                + "\"bedrock:InvokeModel\", \"member\": \"a.*.b\", \"on\": [\"a.*.b\", \"c\"], "
                + "\"types\": [\"foundation-model\"]}]}}}")).companions().get("bedrock:Rerank").getFirst();
        assertEquals(List.of("a.*.b", "c"), parsed.on());
        assertEquals(List.of("foundation-model"), parsed.types());
        IamAuthorizedActions.Companion labelled = IamAuthorizedActions.parse(json(base + "{\"action\": "
                + "\"bedrock:RenderPrompt\", \"member\": \"/modelId\", \"on\": [\"/modelId\"], "
                + "\"types\": [\"prompt\"]}]}}}")).companions().get("bedrock:Rerank").getFirst();
        assertEquals(List.of("/modelId"), labelled.on());
        // Another namespace's action, on what the request names of that namespace's types.
        IamAuthorizedActions.Companion elsewhere = IamAuthorizedActions.parse(json(base + "{\"action\": "
                + "\"secretsmanager:GetSecretValue\", \"member\": \"secretArn\", \"on\": [\"secretArn\"], "
                + "\"types\": [\"Secret\"]}]}}}")).companions().get("bedrock:Rerank").getFirst();
        assertEquals("secretsmanager:GetSecretValue", elsewhere.action());
        for (String companion : List.of(
                // Another namespace's action of a type it does not give, or on no member's value.
                "{\"action\": \"secretsmanager:GetSecretValue\", \"member\": \"a\", \"on\": [\"a\"], "
                        + "\"types\": [\"foundation-model\"]}",
                "{\"action\": \"secretsmanager:GetSecretValue\", \"member\": \"a\", \"types\": [\"Secret\"]}",
                // No types, a slash that is no label of the URI, a header, or no member.
                "{\"action\": \"bedrock:InvokeModel\", \"member\": \"a.b\", \"on\": [\"a.b\"]}",
                "{\"action\": \"bedrock:InvokeModel\", \"member\": \"a.b\", \"on\": [\"/a.b\"], "
                        + "\"types\": [\"foundation-model\"]}",
                "{\"action\": \"bedrock:InvokeModel\", \"member\": \"a.b\", \"on\": [\"/\"], "
                        + "\"types\": [\"foundation-model\"]}",
                "{\"action\": \"bedrock:InvokeModel\", \"member\": \"a\", \"header\": \"x-a\", \"on\": [\"a\"], "
                        + "\"types\": [\"foundation-model\"]}",
                "{\"action\": \"bedrock:InvokeModel\", \"key\": \"aws:A\", \"on\": [\"a\"], "
                        + "\"types\": [\"foundation-model\"]}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(base + companion + "]}}}")),
                    companion);
        }
    }

    /**
     * An SES CreateEmailIdentity replicating a parent identity's DKIM signing key needs
     * ses:ReplicateEmailIdentityDkimSigningKey on the parent identity, in the Region its
     * {@code DomainSigningAttributesOrigin} names, as the developer guide's DEED page says, with ses:ReplicaRegion the
     * Region the request is sent to; a value naming no Region names none, and a companion of this kind naming no path,
     * Regions, types or keys, or a key read from a Region not set to true, is refused.
     */
    @Test
    void aReplicaIdentityNeedsTheReplicationOnItsParentInTheRegionItsOriginNames() throws IOException {
        IamAuthorizedActions.Companion deed = IamAuthorizedActions.companions("ses:CreateEmailIdentity").stream()
                .filter(companion -> !companion.regions().isEmpty()).findFirst().orElseThrow();
        assertEquals("ses:ReplicateEmailIdentityDkimSigningKey", deed.action());
        assertEquals("DkimSigningAttributes.DomainSigningAttributesOrigin", deed.member());
        assertEquals(List.of("identity"), deed.types());
        assertEquals(Map.of("ses:ReplicaRegion", new IamAuthorizedActions.CompanionKey(null, null, true)), deed.keys());
        assertEquals(List.of("us-east-1", "eu-west-1"),
                deed.regionsNamed(List.of("AWS_SES_US_EAST_1", "EXTERNAL", "AWS_SES", "AWS_SES_EU_WEST_1",
                        "AWS_SES_US_EAST_1")));
        assertEquals(List.of("us-east-1"), new IamAuthorizedActions.CompanionKey(null, null, true)
                .valuesFor(member -> List.of("ignored"), "us-east-1"));

        String base = "{\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"companions\": {\"ses\": {\"CreateEmailIdentity\": [";
        String keys = "\"keys\": {\"ses:ReplicaRegion\": {\"region\": true}}";
        IamAuthorizedActions.Companion parsed = IamAuthorizedActions.parse(json(base + "{\"action\": \"ses:A\", "
                + "\"member\": \"a.b\", \"regions\": {\"X\": \"us-west-2\"}, \"types\": [\"identity\"], " + keys
                + ", \"callerPolicyWhenChained\": false}]}}}"))
                .companions().get("ses:CreateEmailIdentity").getFirst();
        assertEquals(Map.of("X", "us-west-2"), parsed.regions());
        assertEquals(List.of("X"), parsed.values());
        for (String companion : List.of(
                "{\"action\": \"ses:A\", \"member\": \"b\", \"regions\": {\"X\": \"us-west-2\"}, "
                        + "\"types\": [\"identity\"], " + keys + "}",
                "{\"action\": \"ses:A\", \"member\": \"a.b\", \"regions\": {}, \"types\": [\"identity\"], "
                        + keys + "}",
                "{\"action\": \"ses:A\", \"member\": \"a.b\", \"regions\": {\"X\": \"\"}, "
                        + "\"types\": [\"identity\"], " + keys + "}",
                "{\"action\": \"ses:A\", \"member\": \"a.b\", \"regions\": {\"X\": \"us-west-2\"}, " + keys + "}",
                "{\"action\": \"ses:A\", \"member\": \"a.b\", \"regions\": {\"X\": \"us-west-2\"}, "
                        + "\"types\": [\"identity\"]}",
                "{\"action\": \"ses:A\", \"member\": \"a.b\", \"regions\": {\"X\": \"us-west-2\"}, "
                        + "\"types\": [\"identity\"], \"values\": [\"X\"], " + keys + "}",
                "{\"action\": \"ses:A\", \"member\": \"a.b\", \"regions\": {\"X\": \"us-west-2\"}, "
                        + "\"types\": [\"identity\"], \"keys\": {\"ses:ReplicaRegion\": {\"region\": false}}}",
                "{\"action\": \"ses:A\", \"member\": \"a.b\", \"regions\": {\"X\": \"us-west-2\"}, "
                        + "\"types\": [\"identity\"], \"keys\": {\"ses:ReplicaRegion\": {\"region\": true, "
                        + "\"value\": \"a\"}}}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(base + companion + "]}}}")),
                    companion);
        }
    }

    /**
     * A DynamoDB UpdateTable adding a replica needs, in the Region of each replica it adds, the action botocore says
     * that request invokes there, dynamodb:CreateTableReplica, and those the global tables security page lists beside
     * it; one updating a replica needs dynamodb:UpdateTable in the replica's Region. Each value that is not blank is
     * the Region itself, one no Region table lists included, and a companion of this kind also giving Regions, or
     * naming no path or types, is refused.
     */
    @Test
    void aReplicaUpdateNeedsItsActionsInTheReplicasRegion() throws IOException {
        List<IamAuthorizedActions.Companion> placed = IamAuthorizedActions.companions("dynamodb:UpdateTable").stream()
                .filter(IamAuthorizedActions.Companion::checkedInRegions).toList();
        assertEquals(List.of("dynamodb:CreateTableReplica", "dynamodb:CreateTable", "dynamodb:Query", "dynamodb:Scan",
                "dynamodb:UpdateItem", "dynamodb:PutItem", "dynamodb:GetItem", "dynamodb:DeleteItem",
                "dynamodb:BatchWriteItem", "dynamodb:UpdateTable"),
                placed.stream().map(IamAuthorizedActions.Companion::action).toList());
        for (IamAuthorizedActions.Companion companion : placed) {
            assertEquals(companion.action().equals("dynamodb:UpdateTable") ? "ReplicaUpdates.*.Update.RegionName"
                    : "ReplicaUpdates.*.Create.RegionName", companion.member());
            assertTrue(companion.namesRegion());
            assertEquals(Map.of(), companion.regions());
            assertEquals(List.of(), companion.values());
            assertEquals(List.of("table"), companion.types());
            assertEquals(Map.of(), companion.keys());
            assertEquals(List.of("eu-west-1", "us-fake-1", "US-EAST-2"),
                    companion.regionsNamed(List.of("eu-west-1", "us-fake-1", " ", "US-EAST-2", "eu-west-1")));
        }

        String base = "{\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"companions\": {\"dynamodb\": {\"UpdateTable\": [";
        IamAuthorizedActions.Companion parsed = IamAuthorizedActions.parse(json(base + "{\"action\": \"dynamodb:A\", "
                + "\"member\": \"a.b\", \"namesRegion\": true, \"types\": [\"table\"], \"keys\": {}, "
                + "\"callerPolicyWhenChained\": false}]}}}")).companions().get("dynamodb:UpdateTable").getFirst();
        assertTrue(parsed.checkedInRegions());
        assertEquals(List.of("anywhere-1"), parsed.regionsNamed(List.of("anywhere-1")));
        for (String companion : List.of(
                "{\"action\": \"dynamodb:A\", \"member\": \"a.b\", \"namesRegion\": true, "
                        + "\"regions\": {\"X\": \"us-west-2\"}, \"types\": [\"table\"], \"keys\": {}}",
                "{\"action\": \"dynamodb:A\", \"member\": \"a.b\", \"namesRegion\": true, \"regions\": {}, "
                        + "\"types\": [\"table\"], \"keys\": {}}",
                "{\"action\": \"dynamodb:A\", \"member\": \"b\", \"namesRegion\": true, \"types\": [\"table\"], "
                        + "\"keys\": {}}",
                "{\"action\": \"dynamodb:A\", \"member\": \"a.b\", \"namesRegion\": true, \"keys\": {}}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(base + companion + "]}}}")),
                    companion);
        }
    }

    @Test
    void onlyACompanionEveryRequestOrAPathToAMemberCallsForIsCheckedOnAnyResourceAndEachKeyHasOneSource()
            throws IOException {
        String base = "{\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"companions\": {\"codeartifact\": {\"GetAuthorizationToken\": [";
        IamAuthorizedActions.Companion parsed = IamAuthorizedActions.parse(json(base + "{\"action\": "
                + "\"sts:GetServiceBearerToken\", \"always\": true, \"anyResource\": true, \"keys\": "
                + "{\"sts:DurationSeconds\": {\"member\": \"?duration\"}}}]}}}"))
                .companions().get("codeartifact:GetAuthorizationToken").getFirst();
        assertTrue(parsed.anyResource());
        assertEquals(Map.of("sts:DurationSeconds", new IamAuthorizedActions.CompanionKey("?duration", null)),
                parsed.keys());
        for (String companion : List.of(
                // Another namespace's action, not on any resource, or keys for a companion checked where it is.
                "{\"action\": \"sts:GetServiceBearerToken\", \"always\": true}",
                "{\"action\": \"codeartifact:ReadFromRepository\", \"always\": true, \"keys\": {}}",
                // On any resource or with keys, though not every request needs it, or a member on its own any value
                // of which calls for it.
                "{\"action\": \"codeartifact:ReadFromRepository\", \"member\": \"domain\", \"anyResource\": true}",
                "{\"action\": \"codeartifact:ReadFromRepository\", \"member\": \"domain\", \"anyResource\": true, "
                        + "\"keys\": {}}",
                "{\"action\": \"codeartifact:ReadFromRepository\", \"member\": \"domain\", \"keys\": {}}",
                // No keys, a key with two sources or none, a blank one, or no action.
                "{\"action\": \"sts:GetServiceBearerToken\", \"always\": true, \"anyResource\": true}",
                "{\"action\": \"sts:GetServiceBearerToken\", \"always\": true, \"anyResource\": true, \"keys\": "
                        + "{\"sts:DurationSeconds\": {\"member\": \"?duration\", \"value\": \"1\"}}}",
                "{\"action\": \"sts:GetServiceBearerToken\", \"always\": true, \"anyResource\": true, \"keys\": "
                        + "{\"sts:DurationSeconds\": {}}}",
                "{\"action\": \"sts:GetServiceBearerToken\", \"always\": true, \"anyResource\": true, \"keys\": "
                        + "{\"sts:DurationSeconds\": {\"value\": \" \"}}}",
                "{\"action\": \"sts:GetServiceBearerToken\", \"always\": true, \"anyResource\": true, \"keys\": "
                        + "{\":DurationSeconds\": {\"member\": \"?duration\"}}}",
                "{\"action\": \"sts:GetServiceBearerToken\", \"always\": true, \"anyResource\": true, \"keys\": "
                        + "{\"sts:\": {\"member\": \"?duration\"}}}",
                "{\"action\": \"GetServiceBearerToken\", \"always\": true, \"anyResource\": true, \"keys\": {}}",
                // A path to a member, though with no keys, a header, types, or a blank value.
                "{\"action\": \"sts:GetServiceBearerToken\", \"member\": \"/domain\", \"anyResource\": true}",
                "{\"action\": \"sts:GetServiceBearerToken\", \"member\": \"/domain\", \"header\": \"x-a\", "
                        + "\"anyResource\": true, \"keys\": {}}",
                "{\"action\": \"sts:GetServiceBearerToken\", \"member\": \"a.b\", \"types\": [\"a\"], "
                        + "\"anyResource\": true, \"keys\": {}}",
                "{\"action\": \"sts:GetServiceBearerToken\", \"member\": \"/domain\", \"values\": [\"\"], "
                        + "\"anyResource\": true, \"keys\": {}}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(base + companion + "]}}}")),
                    companion);
        }
        IamAuthorizedActions.Companion byPath = IamAuthorizedActions.parse(json(base + "{\"action\": "
                + "\"sts:GetServiceBearerToken\", \"member\": \"/domain\", \"values\": [\"a\"], "
                + "\"anyResource\": true, \"keys\": {}}]}}}"))
                .companions().get("codeartifact:GetAuthorizationToken").getFirst();
        assertTrue(byPath.anyResource());
        assertFalse(byPath.always());
        assertEquals(List.of("a"), byPath.values());
        // A flag a member on its own sets: Step Functions' TestState setting revealSecrets needs states:RevealSecrets.
        IamAuthorizedActions.Companion flag = IamAuthorizedActions.parse(json(base + "{\"action\": "
                + "\"states:RevealSecrets\", \"member\": \"revealSecrets\", \"values\": [\"true\"], "
                + "\"anyResource\": true, \"keys\": {}}]}}}"))
                .companions().get("codeartifact:GetAuthorizationToken").getFirst();
        assertTrue(flag.anyResource());
        assertFalse(flag.readsPath());
        assertTrue(flag.setTo(List.of("true")));
        assertTrue(flag.setTo(List.of("TRUE")));
        // A handler parsing the flag with Boolean.parseBoolean reads one padded with blanks as false.
        assertFalse(flag.setTo(List.of(" true ")));
        assertFalse(flag.setTo(List.of("false")));
        assertFalse(flag.setTo(List.of()));
    }

    @Test
    void anOperationTheFileDoesNotNameKeepsItsOwnName() {
        assertEquals("sqs:SendMessage", IamAuthorizedActions.actionFor("sqs", "SendMessage"));
    }

    /**
     * TransactGetItems takes the action the Service Reference authorizes it as, dynamodb:GetItem; its items are each
     * checked as that action on their own table by the operation's own name (RequestResources#checkedByParts).
     */
    @Test
    void transactGetItemsIsAuthorizedAsTheReferenceGivesIt() {
        assertEquals("dynamodb:GetItem", IamAuthorizedActions.actionFor("dynamodb", "TransactGetItems"));
    }

    @Test
    void entriesAreKeyedByNamespaceAndOperation() throws IOException {
        IamAuthorizedActions.Table parsed = IamAuthorizedActions.parse(json("""
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {"es": ["ListDomainNames"], "dsql": []},
                 "authorizedByMethod": {"apigateway": ["GetStage", "TagResource"]}}
                """));
        assertEquals(Map.of("sqs:SendMessageBatch", "sqs:SendMessage"), parsed.actions());
        assertEquals(Set.of("es:listdomainnames"), parsed.withoutResourceTypes());
        assertEquals(Set.of("apigateway:GetStage", "apigateway:TagResource"), parsed.byMethod());
    }

    @Test
    void theActionsOfAModelsRequestsAVersionChoiceAndSpellingsAreKeyedByOperation() throws IOException {
        IamAuthorizedActions.Table parsed = IamAuthorizedActions.parse(json("""
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "authorizedByModel": {"s3": {"s3control": {"GetPublicAccessBlock": "s3:GetAccountPublicAccessBlock"}}},
                 "versioned": {"s3": {"GetObject": {"parameter": "versionId", "without": "s3:GetObject",
                                                    "with": "s3:GetObjectVersion"},
                                      "GetObjectAttributes": {"parameter": "versionId", "without": "s3:GetObject",
                                                              "with": "s3:GetObjectVersion",
                                                              "alsoWith": ["s3:GetObjectVersionAttributes"],
                                                              "alsoWithout": ["s3:GetObjectAttributes"]}}},
                 "spellings": {"memorydb": {"CreateACL": "memorydb:CreateAcl"}}}
                """));
        assertEquals(Map.of("s3:GetPublicAccessBlock@s3control", "s3:GetAccountPublicAccessBlock"), parsed.byModel());
        assertEquals(Map.of("s3:GetObject", new IamAuthorizedActions.Versioned("versionId", "s3:GetObject",
                        "s3:GetObjectVersion", List.of(), List.of()),
                "s3:GetObjectAttributes", new IamAuthorizedActions.Versioned("versionId", "s3:GetObject",
                        "s3:GetObjectVersion", List.of("s3:GetObjectAttributes"),
                        List.of("s3:GetObjectVersionAttributes"))), parsed.versioned());
        assertEquals(Map.of("memorydb:CreateACL", "memorydb:CreateAcl"), parsed.spellings());
    }

    /**
     * The Application Load Balancers guide: "This policy grants permissions to the log delivery service", and "here
     * are the IDs of the Elastic Load Balancing accounts to specify in Principal in the legacy policy. Note that
     * Regions that are not in this list do not support the legacy policy."
     */
    @Test
    void theFileGivesWhatABucketPolicyGrantsElasticLoadBalancingForAccessLogs() {
        IamAuthorizedActions.LoadBalancerLogDelivery delivery = IamAuthorizedActions.loadBalancerLogDelivery();
        assertEquals("logdelivery.elasticloadbalancing.amazonaws.com", delivery.service());
        assertEquals("s3:PutObject", delivery.action());
        assertEquals(Optional.of("127311923021"), delivery.legacyAccount("us-east-1"));
        assertEquals(Optional.of("048591011584"), delivery.legacyAccount("us-gov-west-1"));
        assertEquals(Optional.empty(), delivery.legacyAccount("ap-southeast-5"));
    }

    /**
     * What a vector bucket's server access logs need, as the S3 User Guide gives it: "On the destination bucket, you
     * need s3:ListBucket, s3:GetBucketLocation, s3:GetEncryptionConfiguration, and
     * s3:GetBucketObjectLockConfiguration", and a policy "that grants s3:PutObject to the logging service principal".
     */
    @Test
    void theFileGivesWhatAVectorBucketsServerAccessLogsNeed() {
        assertEquals(List.of("s3:ListBucket", "s3:GetBucketLocation", "s3:GetEncryptionConfiguration",
                        "s3:GetBucketObjectLockConfiguration"),
                IamAuthorizedActions.callerRequests("s3vectors", "PutVectorBucketLogging").stream()
                        .map(IamAuthorizedActions.RunRequest::action).toList());
        assertEquals(new IamAuthorizedActions.ServiceDelivery("logging.s3.amazonaws.com", "s3:PutObject"),
                IamAuthorizedActions.vectorBucketLogDelivery());
    }

    /**
     * The Amazon Cognito developer guide: "If your User pool Region matches at least one value in Amazon SES Region,
     * configure your sending authorization policy with the global service principal", and "If your Region is marked
     * as Alternate Region, configure your sending authorization policies with the Regional service principal"; its
     * footnote's "configure EmailConfiguration with a SourceArn parameter in the format
     * arn:${Partition}:ses:*:${Account}:identity/${IdentityName}".
     */
    @Test
    void theFileGivesWhatTheSesIdentityAUserPoolSendsFromMustAllowCognito() {
        IamAuthorizedActions.CognitoSesSenders senders = IamAuthorizedActions.cognitoSesSenders();
        assertEquals(List.of("EmailSendingAccount", "COGNITO_DEFAULT", "EmailConfiguration", "SourceArn"),
                List.of(senders.member(), senders.value(), senders.configuration(), senders.sourceArn()));
        assertEquals(Optional.of(new IamAuthorizedActions.CognitoSesSender("email.cognito-idp",
                List.of("ses:SendEmail", "ses:SendRawEmail"), List.of("us-east-1", "us-west-2", "eu-west-1"), null)),
                senders.sender("us-east-1"));
        assertEquals(Optional.of(new IamAuthorizedActions.CognitoSesSender("cognito-idp.me-central-1",
                List.of("ses:SendEmail", "ses:SendRawEmail"), List.of("eu-central-1", "eu-west-2"), "*")),
                senders.sender("me-central-1"));
        assertEquals(Optional.empty(), senders.sender("cn-north-1"));
        assertEquals(Optional.empty(), senders.sender(null));
        // With its own SES configuration, a user pool in an alternate Region uses an identity in the first one listed.
        assertEquals("DEVELOPER", senders.otherValue());
        assertEquals(List.of("eu-central-1"), senders.otherRegions().get("me-central-1").ses());
        assertFalse(senders.otherRegions().containsKey("us-east-1"));
    }

    @Test
    void cognitoSendersWithoutWhatTheIdentityMustAllowAreRefused() {
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(
                json("""
                        {"authorizedActions": {"sqs": {"A": "sqs:B"}}, "actionsWithoutResourceTypes": {},
                         "authorizedByMethod": {}, "cognitoSesSenders": {"member": "EmailSendingAccount",
                         "value": "COGNITO_DEFAULT", "configuration": "EmailConfiguration", "sourceArn": "SourceArn",
                         "regions": {"us-east-1": {"principal": "email.cognito-idp", "actions": ["SendEmail"],
                                                   "ses": ["us-east-1"]}},
                         "other": {"value": "DEVELOPER", "regions": {}}}}
                        """)));
        assertTrue(refused.getMessage().contains("Amazon Cognito sender of us-east-1"), refused.getMessage());
    }

    /**
     * The actions botocore documents as needing no permission: GetCallerIdentity's "No permissions are required to
     * perform this operation" and GetSessionToken's "No permissions are required for users to perform this operation".
     */
    @Test
    void theFileGivesTheActionsBotocoreDocumentsAsNeedingNoPermission() {
        assertTrue(IamAuthorizedActions.needsNoPermission("sts:GetCallerIdentity"));
        assertTrue(IamAuthorizedActions.needsNoPermission("sts:GetSessionToken"));
        assertFalse(IamAuthorizedActions.needsNoPermission("sts:GetFederationToken"));
        assertFalse(IamAuthorizedActions.needsNoPermission("sts:AssumeRole"));
        assertFalse(IamAuthorizedActions.needsNoPermission(null));
    }

    /**
     * The actions botocore documents an operation as needing beside its own on what a member of its request names:
     * RotateSecret's "You also need lambda:InvokeFunction permissions on the rotation function", which its
     * RotationLambdaARN names.
     */
    @Test
    void theFileGivesTheActionsBotocoreDocumentsAsNeededOnWhatAMemberNames() {
        assertEquals(List.of("lambda:InvokeFunction"),
                IamAuthorizedActions.neededOn("secretsmanager", "RotateSecret", "RotationLambdaARN"));
        assertEquals(List.of(), IamAuthorizedActions.neededOn("secretsmanager", "RotateSecret", "SecretId"));
        assertEquals(List.of(), IamAuthorizedActions.neededOn("secretsmanager", "CancelRotateSecret", "SecretId"));
    }

    /**
     * A browser POST upload is checked as what the S3 ACL overview maps the access the POST Object page says it needs
     * to: "To add an object to a bucket, you must have WRITE access on the bucket", WRITE on a bucket being
     * s3:PutObject.
     */
    @Test
    void theFileGivesTheActionsABrowserPostIsCheckedAs() {
        assertEquals(List.of("s3:PutObject"), IamAuthorizedActions.postObject());
    }

    /**
     * The ACL overview's WRITE grant on a bucket creates new objects, and allows "the bucket and object owners of
     * existing objects" their deletions, the action the DeleteObject page says every deletion needs; no version
     * deletion.
     */
    @Test
    void theFileGivesTheDeletionAWriteGrantAllowsOnlyTheOwnersOfAnObject() {
        assertEquals(Set.of("s3:PutObject"), IamAuthorizedActions.aclNewObjectsOnly());
        assertTrue(IamAuthorizedActions.aclAdmitsOwnersOnly("s3:DeleteObject"));
        assertFalse(IamAuthorizedActions.aclAdmitsOwnersOnly("s3:DeleteObjectVersion"));
        assertFalse(IamAuthorizedActions.aclAdmitsOwnersOnly("s3:PutObject"));
    }

    /**
     * The file gives the actions a grant on an object admits for some permission: reading the object and its ACL, and
     * writing its ACL; no deletion, which only a grant on the bucket admits.
     */
    @Test
    void theFileGivesTheActionsAGrantOnAnObjectAdmits() {
        assertTrue(IamAuthorizedActions.aclObjectGrantAdmits("s3:GetObject"));
        assertTrue(IamAuthorizedActions.aclObjectGrantAdmits("s3:GetObjectVersionAcl"));
        assertTrue(IamAuthorizedActions.aclObjectGrantAdmits("s3:PutObjectAcl"));
        assertFalse(IamAuthorizedActions.aclObjectGrantAdmits("s3:DeleteObject"));
        assertFalse(IamAuthorizedActions.aclObjectGrantAdmits("s3:PutObject"));
    }

    @Test
    void theFileGivesTheFormFieldABrowserPostGivesTheObjectsTagsIn() {
        assertEquals("tagging", IamAuthorizedActions.postObjectTaggingField());
    }

    @Test
    void theFileGivesTheRequestHeaderTheFormFieldOfTheObjectsTagsStandsFor() {
        assertEquals("x-amz-tagging", IamAuthorizedActions.postObjectTaggingHeader());
    }

    /**
     * A browser POST upload is served as the operation whose request headers the POST Object page says its form fields
     * are, so the KMS use S3 makes for a PutObject is checked for it too.
     */
    @Test
    void theFileGivesTheOperationABrowserPostIsServedAs() {
        assertEquals("s3:PutObject", IamAuthorizedActions.postObjectFields());
        assertEquals("kms:GenerateDataKey",
                IamAuthorizedActions.forwarded(IamAuthorizedActions.postObjectFields()).get(0).action());
    }

    /**
     * The actions a resource's policy must allow a delivering service, as its guide gives the statement: SES's and
     * IAM's topic policies allowing them to publish, SNS's queue policy allowing it to send and Lambda's function
     * policy allowing SNS to invoke.
     */
    @Test
    void theFileGivesTheActionsAResourcePolicyAllowsADeliveringService() {
        assertEquals(List.of("sqs:SendMessage"), IamAuthorizedActions.grantedTo("s3", "sqs"));
        assertEquals(List.of("sns:Publish"), IamAuthorizedActions.grantedTo("s3", "sns"));
        assertEquals(List.of("lambda:InvokeFunction"), IamAuthorizedActions.grantedTo("s3", "lambda"));
        assertEquals(List.of("sns:Publish"), IamAuthorizedActions.grantedTo("ses", "sns"));
        assertEquals(List.of("sns:Publish"), IamAuthorizedActions.grantedTo("iam", "sns"));
        assertEquals(List.of("sqs:SendMessage"), IamAuthorizedActions.grantedTo("sns", "sqs"));
        assertEquals(List.of("lambda:InvokeFunction"), IamAuthorizedActions.grantedTo("sns", "lambda"));
        assertEquals(List.of(), IamAuthorizedActions.grantedTo("iam", "sqs"));
        assertEquals(List.of(), IamAuthorizedActions.grantedTo("sqs", "sns"));
    }

    /**
     * What a receipt rule's actions need a resource's policy to allow SES, as the page botocore's documentation of
     * each action links gives it, the actions every statement of the page on that namespace has.
     */
    @Test
    void theFileGivesWhatAShapeOfARequestNeedsAResourcePolicyToAllowTheService() {
        assertEquals(List.of("s3:PutObject"), IamAuthorizedActions.grantedFor("ses", "S3Action", "s3"));
        assertEquals(List.of("kms:GenerateDataKey"), IamAuthorizedActions.grantedFor("ses", "S3Action", "kms"));
        assertEquals(List.of("lambda:InvokeFunction"), IamAuthorizedActions.grantedFor("ses", "LambdaAction", "lambda"));
        assertEquals(List.of("sns:Publish"), IamAuthorizedActions.grantedFor("ses", "SNSAction", "sns"));
        assertEquals(List.of(), IamAuthorizedActions.grantedFor("ses", "S3Action", "sqs"));
        assertEquals(List.of(), IamAuthorizedActions.grantedFor("ses", "BounceAction", "s3"));
    }

    /**
     * What an operation needs a resource's policy to allow the service, as the guide's procedure ending in it gives the
     * statements: SES's import steps let it read the object for the account the import runs in as {@code aws:Referer},
     * and decrypt the object's key.
     */
    @Test
    void theFileGivesWhatAnOperationNeedsAResourcePolicyToAllowTheService() {
        IamAuthorizedActions.OperationGrant object =
                IamAuthorizedActions.grantedForOperation("ses", "CreateImportJob", "s3");
        assertEquals(List.of("s3:GetObject"), object.actions());
        assertEquals(Map.of("aws:Referer", List.of("111122223333")), object.requestKeys("111122223333"));

        IamAuthorizedActions.OperationGrant key =
                IamAuthorizedActions.grantedForOperation("ses", "CreateImportJob", "kms");
        assertEquals(List.of("kms:Decrypt"), key.actions());
        assertEquals(Map.of(), key.requestKeys("111122223333"));

        assertEquals(List.of(), IamAuthorizedActions.grantedForOperation("ses", "CreateImportJob", "sns").actions());
        assertEquals(List.of(), IamAuthorizedActions.grantedForOperation("ses", "SendEmail", "s3").actions());
    }

    /** What the key of an encrypted topic must allow SES, as the SES page the SNS guide's table links gives it. */
    @Test
    void theFileGivesWhatTheKeyOfAnEncryptedTopicMustAllowAPublishingService() {
        assertEquals(List.of("kms:GenerateDataKey", "kms:Decrypt"), IamAuthorizedActions.topicKeyGrantedTo("ses"));
        assertEquals(List.of(), IamAuthorizedActions.topicKeyGrantedTo("sqs"));
    }

    /** The principal AMP calls another Region as from af-south-1, as its alert manager page's table lists it. */
    @Test
    void theFileGivesTheRequestsAmpMakesToKmsAsItselfWithTheWorkspacesArnAsItsEncryptionContext() {
        String workspace = "arn:aws:aps:eu-west-1:111122223333:workspace/ws-1";
        List<IamAuthorizedActions.ServiceKeyUse> uses = IamAuthorizedActions.serviceKeyUses("aps");
        assertEquals(List.of("kms:GenerateDataKey", "kms:Decrypt"),
                uses.stream().map(IamAuthorizedActions.ServiceKeyUse::action).toList());
        for (IamAuthorizedActions.ServiceKeyUse use : uses) {
            assertEquals("key", use.type());
            assertEquals("workspace", use.of());
            assertEquals(workspace, use.requestFor(workspace).path("EncryptionContext").path("aws:aps:arn").asString());
        }
        assertEquals(List.of(), IamAuthorizedActions.serviceKeyUses("ses"));
    }

    @Test
    void theFileGivesTheRegionalServicePrincipalAGuidesTableListsForAnOptInRegion() {
        assertEquals(Optional.of("af-south-1.aps.amazonaws.com"),
                IamAuthorizedActions.regionalServicePrincipal("aps", "af-south-1"));
        assertEquals(Optional.empty(), IamAuthorizedActions.regionalServicePrincipal("aps", "us-east-1"));
        assertEquals(Optional.empty(), IamAuthorizedActions.regionalServicePrincipal("ses", "af-south-1"));
    }

    @Test
    void theFileGivesRedshiftsAuditLoggingActionsAndItsPrincipalInAnOptInRegion() {
        assertEquals(List.of("s3:GetBucketAcl", "s3:PutObject"), IamAuthorizedActions.grantedTo("redshift", "s3"));
        assertEquals(Optional.of("redshift.af-south-1.amazonaws.com"),
                IamAuthorizedActions.optInServicePrincipal("redshift", "s3", "af-south-1"));
        assertEquals(Optional.empty(), IamAuthorizedActions.optInServicePrincipal("redshift", "s3", "us-east-1"));
        assertEquals(Optional.empty(), IamAuthorizedActions.optInServicePrincipal("redshift", "kms", "af-south-1"));
        assertTrue(IamAuthorizedActions.optInServicePrincipals("redshift", "s3")
                .contains("redshift.af-south-1.amazonaws.com"));
        assertEquals(Set.of(), IamAuthorizedActions.optInServicePrincipals("redshift", "kms"));
    }

    /**
     * What a role SES assumes needs on a resource, by what its trust names SES assuming it for and the resource's type,
     * as the SES guide gives the role's policy.
     */
    @Test
    void theFileGivesWhatARoleAServiceAssumesForASourceNeedsOnAResourceOfEachType() {
        String set = "arn:aws:ses:us-east-1:111122223333:configuration-set/events";
        String stream = "arn:aws:firehose:us-east-1:111122223333:deliverystream/ses-events";
        assertEquals(List.of("firehose:PutRecordBatch"), IamAuthorizedActions.roleGrantedOn("ses", set, stream));
        // Mail Manager's rule action roles are trusted for a rule set, not a configuration set: theirs stay theirs.
        assertEquals(List.of(), IamAuthorizedActions.roleGrantedOn("ses", set, "arn:aws:s3:::inbox"));
        assertEquals(List.of("s3:ListBucket"), IamAuthorizedActions.roleGrantedOn("ses",
                "arn:aws:ses:us-east-1:111122223333:mailmanager-rule-set/rs-1", "arn:aws:s3:::inbox"));
        // The bucket's format describes an object's ARN too, so it is of no one type the guide gives the role.
        assertEquals(List.of(), IamAuthorizedActions.roleGrantedOn("ses",
                "arn:aws:ses:us-east-1:111122223333:mailmanager-rule-set/rs-1", "arn:aws:s3:::inbox/mail/1"));
        assertEquals(List.of(), IamAuthorizedActions.roleGrantedOn("ses", set,
                "arn:aws:firehose:us-east-1:111122223333:deliverystream/"));
        assertEquals(List.of(), IamAuthorizedActions.roleGrantedOn("ses",
                "arn:aws:ses:us-east-1:111122223333:identity/a@example.com", stream));
        assertEquals(List.of(), IamAuthorizedActions.roleGrantedOn("ses", "not-an-arn", stream));
    }

    /**
     * The action the S3 API reference says tells a read of a missing object apart: "If you have the s3:ListBucket
     * permission on the bucket, Amazon S3 returns an HTTP status code 404 Not Found error."
     */
    @Test
    void theFileGivesTheActionTellingAMissingObjectApartForEachReadOfOne() {
        assertEquals(Optional.of("s3:ListBucket"), IamAuthorizedActions.missingObject("s3", "GetObject"));
        assertEquals(Optional.of("s3:ListBucket"), IamAuthorizedActions.missingObject("s3", "HeadObject"));
        assertEquals(Optional.empty(), IamAuthorizedActions.missingObject("s3", "PutObject"));
    }

    /**
     * A read granted as an action, by a guide naming no operation, is told apart as every operation authorized as the
     * action is: GetObject, HeadObject and SelectObjectContent, all s3:GetObject, by s3:ListBucket. An action no
     * operation of a missing object is authorized as has none.
     */
    @Test
    void aReadGrantedAsAnActionTellsAMissingObjectApartAsTheOperationsAuthorizedAsItDo() {
        assertEquals(Optional.of("s3:ListBucket"), IamAuthorizedActions.missingObjectOf("s3:GetObject"));
        assertEquals(Optional.empty(), IamAuthorizedActions.missingObjectOf("s3:PutObject"));
        assertEquals(Optional.empty(), IamAuthorizedActions.missingObjectOf("sqs:ReceiveMessage"));
    }

    /**
     * The read a copy needs on its source, as the S3 user guide's table gives it: "Required if you want to copy an
     * object from the source bucket without specifying versionId in the request", and the version's counterpart.
     */
    @Test
    void theFileGivesTheReadACopyNeedsOnItsSource() {
        for (String operation : List.of("CopyObject", "UploadPartCopy")) {
            IamAuthorizedActions.CopySource source = IamAuthorizedActions.copySource("s3", operation).orElseThrow();
            assertEquals("s3:GetObject", source.forVersion(null));
            assertEquals("s3:GetObjectVersion", source.forVersion("3HL4kqtJlcpXroDTDmJ"));
        }
        assertEquals(Optional.empty(), IamAuthorizedActions.copySource("s3", "PutObject"));
    }

    /**
     * The operations botocore's S3 model says only an identity in the bucket owner's account may call, the 405 Method
     * Not Allowed a caller outside it holding the permission gets, and the owner's root calling them past its bucket
     * policy.
     */
    @Test
    void theFileGivesTheOperationsOnlyTheBucketOwnersAccountMayCall() {
        for (String operation : List.of("GetBucketPolicy", "PutBucketPolicy", "DeleteBucketPolicy")) {
            assertEquals(Optional.of(new IamAuthorizedActions.OwnerAccount(operation, 405, "MethodNotAllowed", true)),
                    IamAuthorizedActions.ownerAccountOnly("s3:" + operation));
        }
        assertEquals(Optional.empty(), IamAuthorizedActions.ownerAccountOnly("s3:GetBucketTagging"));
    }

    /** The operations botocore's S3 model says refuse every anonymous request. */
    @Test
    void theFileGivesTheOperationsRefusingEveryAnonymousRequest() {
        assertTrue(IamAuthorizedActions.anonymousRefused("s3", "SelectObjectContent"));
        assertTrue(IamAuthorizedActions.anonymousRefused("s3", "CreateBucket"));
        assertFalse(IamAuthorizedActions.anonymousRefused("s3", "GetObject"));
    }

    /**
     * The key the S3 user guide says a write naming none is encrypted with, as its alias in the uploading account. A
     * namespace the file gives none, or a blank one, is a defect of the file rather than a write left unchecked.
     */
    @Test
    void theFileGivesTheKeyAWriteNamingNoneIsEncryptedWith() {
        assertEquals("alias/aws/s3", IamAuthorizedActions.defaultKmsKey("s3"));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.defaultKmsKey("dynamodb"));
        IllegalStateException blank = assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(
                json("""
                        {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                         "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}, "defaultKmsKey": {"s3": " "}}
                        """)));
        assertTrue(blank.getMessage().contains("defaultKmsKey.s3"), blank.getMessage());
    }

    /**
     * The headers setting what each action the user guide marks conditionally required for an object creation
     * governs: PutObjectAcl's page sets an ACL "explicitly with the x-amz-grant-read, ... headers" as well as with
     * {@code x-amz-acl}, and PutObjectRetention's and PutObjectLegalHold's bodies carry what the creation's Object Lock
     * headers set.
     */
    @Test
    void theFileGivesTheHeadersSettingWhatEachConditionallyRequiredActionOfACreationGoverns() {
        Map<String, List<String>> setting = new HashMap<>();
        IamAuthorizedActions.settingHeaders("s3:PutObject")
                .forEach(each -> setting.put(each.action(), each.headers()));
        assertTrue(setting.get("s3:PutObjectAcl").contains("x-amz-grant-read"));
        assertFalse(setting.get("s3:PutObjectAcl").contains("x-amz-acl"));
        assertTrue(setting.get("s3:PutObjectRetention").contains("x-amz-object-lock-mode"));
        assertTrue(setting.get("s3:PutObjectRetention").contains("x-amz-object-lock-retain-until-date"));
        assertEquals(List.of("x-amz-object-lock-legal-hold"), setting.get("s3:PutObjectLegalHold"));
        assertEquals(List.of(), IamAuthorizedActions.settingHeaders("s3:GetObject"));
    }

    /**
     * The call each EventBridge V2 target gets and the dead-letter queue's action, as the EventBridge user guide gives
     * them: "EventBridge calls SendMessageBatch", "One Invoke carries the whole batch", "sqs:SendMessage on the
     * dead-letter queue in OnFailureConfiguration.Arn".
     */
    @Test
    void theFileGivesTheCallOfEachSubscriberTargetAndWhatTheDeadLetterQueueNeeds() {
        IamAuthorizedActions.SubscriberDelivery delivery = IamAuthorizedActions.subscriberDelivery();
        assertEquals(Optional.of("sqs:SendMessageBatch"), delivery.call("sqs"));
        assertEquals(Optional.of("sns:PublishBatch"), delivery.call("sns"));
        assertEquals(Optional.of("lambda:Invoke"), delivery.call("lambda"));
        assertEquals(Optional.empty(), delivery.call("events"));
        assertEquals("sqs:SendMessage", delivery.deadLetter());
        // "The role needs events:PutEvents on the destination bus for events that carry a PutEvents envelope, and
        // events:PutRawEvents for events published with PutRawEvents."
        assertEquals("events:PutEvents", delivery.busEnvelope());
        assertEquals("events:PutRawEvents", delivery.busPublished());
    }

    /**
     * The targets an EventBridge rule reaches through their resource-based policy, as the EventBridge user guide's page
     * on those policies gives them, and the principal the policies grant; any other target needs the role in its
     * RoleArn ("Specify an IAM execution role ... by setting the RoleARN parameter in PutTargets").
     */
    @Test
    void theFileGivesTheTargetsARuleReachesThroughTheirResourceBasedPolicy() {
        IamAuthorizedActions.RuleTargets targets = IamAuthorizedActions.ruleTargets();
        assertEquals("events.amazonaws.com", targets.principal());
        assertEquals(List.of("lambda:InvokeFunction"), targets.resourcePolicies().get("lambda"));
        assertEquals(List.of("sqs:SendMessage"), targets.resourcePolicies().get("sqs"));
        for (String service : List.of("lambda", "sns", "sqs", "logs", "execute-api")) {
            assertFalse(targets.needRole(service), service);
        }
        for (String service : List.of("kinesis", "states", "events", "ecs", "batch", "firehose", "appsync")) {
            assertTrue(targets.needRole(service), service);
        }
        assertTrue(targets.needRole(null));
        assertEquals("FAILED_TO_ASSUME_ROLE", targets.roleNotAssumed());
    }

    /**
     * The governance bypass the S3 user guide's rows and botocore's requests give: "Required if you want to delete an
     * object that's protected by governance mode for Object Lock retention."
     */
    @Test
    void theFileGivesTheGovernanceBypassOfEachOperationThatOverridesGovernanceMode() {
        IamAuthorizedActions.GovernanceBypass bypass = new IamAuthorizedActions.GovernanceBypass(
                "s3:BypassGovernanceRetention", "x-amz-bypass-governance-retention");
        assertEquals(Optional.of(bypass), IamAuthorizedActions.governanceBypass("s3:DeleteObject"));
        assertEquals(Optional.of(bypass), IamAuthorizedActions.governanceBypass("s3", "PutObjectRetention"));
        assertEquals(Optional.empty(), IamAuthorizedActions.governanceBypass("s3:GetObject"));
    }

    /**
     * Parameter Store's read of a parameter referencing a Secrets Manager secret, from the Systems Manager user guide
     * and the Amazon ECS developer guide.
     */
    @Test
    void theFileGivesWhatAReadOfAParameterReferencingASecretNeedsOnIt() {
        IamAuthorizedActions.Reference reference = new IamAuthorizedActions.Reference("secretsmanager:GetSecretValue",
                "Secret", "/aws/reference/secretsmanager/");
        assertEquals(Optional.of(reference), IamAuthorizedActions.reference("ssm:GetParameter"));
        assertEquals(Optional.of(reference), IamAuthorizedActions.reference("ssm:GetParameters"));
        assertEquals(Optional.empty(), IamAuthorizedActions.reference("ssm:PutParameter"));
    }

    /**
     * GetObjectAttributes' API reference: "If you pass a version ID in your request, you need both the
     * s3:GetObjectVersion and s3:GetObjectVersionAttributes permissions. If you do not pass a version ID in your
     * request, you need the s3:GetObject and s3:GetObjectAttributes permissions."
     */
    @Test
    void theFileGivesWhatEachVersionChoiceOfGetObjectAttributesNeedsBesideItsAction() {
        MultivaluedMap<String, String> versioned = new MultivaluedHashMap<>();
        versioned.add("versionId", "3");
        assertEquals(List.of("s3:GetObjectVersionAttributes"),
                IamAuthorizedActions.versionedAlso("s3:GetObjectAttributes", versioned));
        assertEquals(List.of("s3:GetObjectAttributes"),
                IamAuthorizedActions.versionedAlso("s3:GetObjectAttributes", new MultivaluedHashMap<>()));
        assertEquals(List.of(), IamAuthorizedActions.versionedAlso("s3:GetObject", versioned));
        assertTrue(IamAuthorizedActions.isVersionedAction("s3:GetObjectVersionAttributes"));
    }

    /**
     * The file reads a web identity token's claims as the IAM User Guide's Default mapping gives them, and its
     * audience from {@code azp} before {@code aud}: "AWS STS will use the value in the azp claim as the aud claim".
     */
    @Test
    void theFileGivesTheDefaultMappingOfAWebIdentityTokensClaims() {
        IamAuthorizedActions.WebIdentityClaims claims = IamAuthorizedActions.webIdentityClaims();
        assertEquals(List.of(new IamAuthorizedActions.ClaimKey("amr", "amr", null, true),
                new IamAuthorizedActions.ClaimKey("aud", "azp", "aud", true),
                new IamAuthorizedActions.ClaimKey("email", "email", null, false),
                new IamAuthorizedActions.ClaimKey("oaud", "aud", null, false),
                new IamAuthorizedActions.ClaimKey("sub", "sub", null, true)), claims.keys());
        assertEquals(List.of("azp", "aud"), claims.audience());
    }

    @Test
    void theFileGivesTheKeysARoleTrustingASharedProviderEvaluates() {
        assertEquals(List.of("cognito-identity.amazonaws.com:aud"),
                IamAuthorizedActions.sharedOidcProviderKeys("cognito-identity.amazonaws.com"));
        assertEquals(List.of("token.actions.githubusercontent.com:sub",
                "token.actions.githubusercontent.com:job_workflow_ref"),
                IamAuthorizedActions.sharedOidcProviderKeys("token.actions.githubusercontent.com"));
        assertEquals(List.of(), IamAuthorizedActions.sharedOidcProviderKeys("oidc.example.com"));
        for (String keys : List.of("[]", "[\"aud\"]", "[\":aud\"]")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{\"authorizedActions\": "
                    + "{\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                    + "\"authorizedByMethod\": {}, \"sharedOidcProviders\": {\"a.example\": " + keys + "}}")), keys);
        }
    }

    @Test
    void theFileGivesTheSessionPoliciesOfAnIdentityPoolsGuests() {
        IamAuthorizedActions.GuestSessionPolicy policy = IamAuthorizedActions.guestSessionPolicy();
        assertTrue(policy.defaultRegions().contains("\"textract:AnalyzeDocument\""), policy.defaultRegions());
        assertFalse(policy.otherRegions().contains("\"textract:AnalyzeDocument\""), policy.otherRegions());
        assertTrue(AwsManagedPolicies.POLICIES.stream().anyMatch(each -> each.name().equals(policy.managedPolicy())),
                policy.managedPolicy());
        for (String given : List.of("{}", "{\"defaultRegions\": {\"Statement\": []}, \"managedPolicy\": \"P\"}",
                "{\"defaultRegions\": {\"Statement\": []}, \"otherRegions\": {\"Statement\": []}}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{\"authorizedActions\": "
                    + "{\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                    + "\"authorizedByMethod\": {}, \"guestSessionPolicy\": " + given + "}")), given);
        }
    }

    @Test
    void theFileGivesTheSessionIamRolesAnywhereOpensAsItsGuideDoes() throws IOException {
        IamAuthorizedActions.RoleSession session = IamAuthorizedActions.roleSession("rolesanywhere.amazonaws.com")
                .orElseThrow();
        assertEquals("sts:AssumeRole", session.assume().action());
        assertEquals("AssumeRole", session.assume().operation());
        assertEquals(Map.of("roleSessionName", "RoleSessionName", "durationSeconds", "DurationSeconds"),
                session.assume().members());
        assertEquals(List.of("sts:AssumeRole", "sts:SetSourceIdentity", "sts:TagSession"), session.trustActions());
        assertEquals("sts:SourceIdentity", session.sourceIdentity().key());
        assertEquals(256, session.sourceIdentity().refusedAbove());
        assertEquals(List.of("CN=", "ID=", ""), session.sourceIdentity().rules().stream()
                .map(IamAuthorizedActions.SourceIdentityRule::prefix).toList());
        assertEquals(new IamAuthorizedActions.SerialNumberWriting(16, "0", 2),
                session.sourceIdentity().rules().get(1).serialNumber());
        assertEquals(Set.of("x509Subject", "x509Issuer", "x509SAN"), session.fields().keySet());
        assertTrue(session.fields().get("x509SAN").first());
        assertEquals("aws:PrincipalTag/", session.principalTags().prefix());
        assertEquals(List.of("DNS", "URI", "Name"), session.principalTags().sanTypes().stream()
                .map(IamAuthorizedActions.SanType::code).toList());
        assertEquals("aws:OriginIdentity/Subject", session.trustedIdentity().keys().get("subject"));
        assertEquals("SHA-384", session.trustedIdentity().issuerDigest());
        assertEquals("x509Subject/CN", session.trustedIdentity().defaultSource());
        assertTrue(IamAuthorizedActions.roleSession("sts.amazonaws.com").isEmpty());

        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"roleSessions\": {\"p\": ";
        for (String given : List.of("{}", "{\"assume\": {\"action\": \"sts:AssumeRole\", \"members\": {\"a\": \"A\"}}, "
                + "\"trustActions\": [\"sts:TagSession\"]}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base + given + "}}")),
                    given);
        }
    }

    @Test
    void aTokenAndAnAssertionPassSessionTagsByTheOneCarrierTheFileGivesEachKind() {
        assertEquals(IamAuthorizedActions.sessionTags("sts:AssumeRoleWithWebIdentity"),
                IamAuthorizedActions.tokenSessionTags());
        assertEquals(IamAuthorizedActions.sessionTags("sts:AssumeRoleWithSAML"),
                IamAuthorizedActions.assertionSessionTags());
        assertEquals("https://aws.amazon.com/tags",
                IamAuthorizedActions.tokenSessionTags().orElseThrow().carrier());
    }

    @Test
    void theFileGivesTheRequestAnIdentityPoolAssumesARoleWithAsCognitosGuideDoes() throws IOException {
        IamAuthorizedActions.IdentitySession session = IamAuthorizedActions
                .identitySession("cognito-identity.amazonaws.com").orElseThrow();
        assertEquals("sts:AssumeRoleWithWebIdentity", session.action());
        assertEquals("AssumeRoleWithWebIdentity", session.assumeOperation());
        assertEquals("GetCredentialsForIdentity", session.operation());
        assertEquals("RoleArn", session.role());
        assertEquals("WebIdentityToken", session.token());
        assertEquals(new IamAuthorizedActions.SessionName("RoleSessionName", "CognitoIdentityCredentials"),
                session.sessionName());
        assertEquals("Policy", session.inlinePolicy());
        assertEquals(new IamAuthorizedActions.ManagedPolicies("PolicyArns", "arn"), session.managedPolicies());
        assertTrue(IamAuthorizedActions.identitySession("rolesanywhere.amazonaws.com").isEmpty());

        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"identitySessions\": {\"p\": ";
        for (String given : List.of("{}", "{\"action\": \"AssumeRoleWithWebIdentity\", \"operation\": \"O\"}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base + given + "}}")),
                    given);
        }
    }

    @Test
    void theFileGivesTheActionsAClustersPolicyMayNotDenyItsCallerAllOfAsTheDsqlGuideDoes() throws IOException {
        assertEquals(new IamAuthorizedActions.PolicyLockout(
                        List.of("dsql:PutClusterPolicy", "dsql:DeleteClusterPolicy"), "bypassPolicyLockoutSafetyCheck"),
                IamAuthorizedActions.policyLockout("dsql").orElseThrow());
        assertTrue(IamAuthorizedActions.policyLockout("sqs").isEmpty());

        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"policyLockouts\": {\"dsql\": ";
        for (String given : List.of("{}", "{\"actions\": [\"dsql:A\"], \"bypass\": \"b\"}",
                "{\"actions\": [\"dsql:A\", \"sqs:B\"], \"bypass\": \"b\"}",
                "{\"actions\": [\"dsql:A\", \"dsql:B\"]}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base + given + "}}")),
                    given);
        }
    }

    @Test
    void theFileGivesTheActionAutoScalingsServiceLinkedRolePublishesNotificationsWith() throws IOException {
        assertEquals(new IamAuthorizedActions.ServiceRoleNotification("AWSServiceRoleForAutoScaling", "sns:Publish"),
                IamAuthorizedActions.serviceRoleNotification("autoscaling.amazonaws.com").orElseThrow());
        assertTrue(IamAuthorizedActions.serviceRoleNotification("sqs.amazonaws.com").isEmpty());

        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"serviceRoleNotifications\": {\"p\": ";
        for (String given : List.of("{}", "{\"role\": \"R\"}", "{\"role\": \"R\", \"action\": \"sns:*\"}",
                "{\"action\": \"sns:Publish\"}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base + given + "}}")),
                    given);
        }
    }

    @Test
    void theFileGivesTheActionAGetStackOutputRoleMustBeAllowedAsTheTemplateReferenceDoes() throws IOException {
        assertEquals("cloudformation:DescribeStacks", IamAuthorizedActions.getStackOutputRoleAction());

        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"getStackOutputRole\": ";
        assertNull(IamAuthorizedActions.parse(json("{" + base + "{}}")).getStackOutputRole());
        for (String given : List.of("{\"action\": \"DescribeStacks\"}", "{\"action\": \"cloudformation:*\"}",
                "{\"action\": \"cloudformation:DescribeStacks\", \"other\": \"x\"}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base + given + "}")),
                    given);
        }
    }

    @Test
    void theFileGivesTheActionLambdaReadsAWebFunctionsCodeAsAndItsVersionedForm() throws IOException {
        String read = IamAuthorizedActions.codePackageRead("lambda.amazonaws.com").orElseThrow();
        assertEquals("s3:GetObject", read);
        assertEquals("s3:GetObjectVersion", IamAuthorizedActions.versionedAction(read));
        assertTrue(IamAuthorizedActions.codePackageRead("sqs.amazonaws.com").isEmpty());

        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"codePackageReads\": {\"p\": ";
        for (String given : List.of("{}", "{\"action\": \"s3:*\"}", "{\"action\": \"GetObject\"}",
                "{\"action\": \"s3:GetObject\", \"other\": \"x\"}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base + given + "}}")),
                    given);
        }
    }

    @Test
    void theFileGivesTheActionAServicePublishesAnEventNotificationToATopicAs() throws IOException {
        assertEquals(Optional.of("sns:Publish"), IamAuthorizedActions.topicPublishAction("redshift"));
        assertEquals(Optional.of("sns:Publish"), IamAuthorizedActions.topicPublishAction("rds"));
        assertTrue(IamAuthorizedActions.topicPublishAction("sqs").isEmpty());

        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"topicPublishActions\": {\"redshift\": ";
        for (String given : List.of("\"Publish\"", "\"sns:*\"", "[\"sns:Publish\"]")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base + given + "}}")),
                    given);
        }
    }

    @Test
    void theFileGivesThePathOfTheUriAnIntegrationInvokesALambdaFunctionBy() throws IOException {
        IamAuthorizedActions.InvokePath invoke = IamAuthorizedActions.integrationInvokePath("lambda").orElseThrow();
        assertEquals("/2015-03-31/functions/arn:aws:lambda:us-east-1:000000000000:function:f/invocations",
                invoke.pathOf("arn:aws:lambda:us-east-1:000000000000:function:f"));
        assertTrue(IamAuthorizedActions.integrationInvokePath("sqs").isEmpty());

        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"integrationInvokePaths\": {\"lambda\": ";
        for (String given : List.of("{\"requestUri\": \"/functions/{F}/invocations\"}",
                "{\"requestUri\": \"/functions/x/invocations\", \"label\": \"F\"}",
                "{\"requestUri\": \"functions/{F}/invocations\", \"label\": \"F\"}",
                "{\"requestUri\": \"/{F}/functions/{F}\", \"label\": \"F\"}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base + given + "}}")),
                    given);
        }
    }

    @Test
    void theFileGivesTheActionsAppSyncsDataSourceRoleNeedsByTheServiceOfTheResource() throws IOException {
        assertEquals(Optional.of("lambda:InvokeFunction"),
                IamAuthorizedActions.dataSourceRoleAction("appsync", "lambda"));
        assertEquals(Optional.of("rds-data:ExecuteStatement"),
                IamAuthorizedActions.dataSourceRoleAction("appsync", "rds"));
        assertEquals(Optional.of("secretsmanager:GetSecretValue"),
                IamAuthorizedActions.dataSourceRoleAction("appsync", "secretsmanager"));
        assertTrue(IamAuthorizedActions.dataSourceRoleAction("appsync", "s3").isEmpty());
        assertTrue(IamAuthorizedActions.dataSourceRoleAction("sqs", "lambda").isEmpty());

        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"dataSourceRoleActions\": {\"appsync\": ";
        for (String given : List.of("[{\"action\": \"s3:*\", \"arnService\": \"s3\"}]",
                "[{\"action\": \"lambda:InvokeFunction\"}]",
                "[{\"action\": \"lambda:A\", \"arnService\": \"lambda\"}, "
                        + "{\"action\": \"lambda:B\", \"arnService\": \"lambda\"}]")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base + given + "}}")),
                    given);
        }
    }

    @Test
    void aMalformedWebIdentityClaimMappingIsRefused() throws IOException {
        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, ";
        assertEquals(new IamAuthorizedActions.WebIdentityClaims(List.of(), List.of()),
                IamAuthorizedActions.parse(json("{" + base.substring(0, base.length() - 2) + "}")).webIdentityClaims());
        for (String claims : List.of("{\"default\": [], \"audience\": [\"azp\", \"aud\"]}",
                "{\"default\": [{\"key\": \"sub\", \"claim\": \"sub\"}], \"audience\": [\"aud\"]}",
                "{\"default\": [{\"key\": \"sub\", \"claim\": \"sub\"}], \"audience\": [\"aud\", \"aud\"]}",
                "{\"default\": [{\"key\": \"sub\"}], \"audience\": [\"azp\", \"aud\"]}",
                "{\"default\": [{\"key\": \"Sub\", \"claim\": \"sub\"}], \"audience\": [\"azp\", \"aud\"]}",
                "{\"default\": [{\"key\": \"sub\", \"claim\": \"sub\"}, {\"key\": \"sub\", \"claim\": \"aud\"}], "
                        + "\"audience\": [\"azp\", \"aud\"]}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base
                    + "\"webIdentityClaims\": " + claims + "}")), claims);
        }
        // One key reads the audience claims in their order: the one holding the audience the token was accepted for.
        String reader = "{\"key\": \"aud\", \"claim\": \"azp\", \"otherwise\": \"aud\"}";
        String sub = "{\"key\": \"sub\", \"claim\": \"sub\"}, ";
        assertEquals(2, IamAuthorizedActions.parse(json("{" + base + "\"webIdentityClaims\": {\"default\": [" + sub
                + reader + "], \"audience\": [\"azp\", \"aud\"]}}")).webIdentityClaims().keys().size());
        for (String rows : List.of(sub + "{\"key\": \"aud\", \"claim\": \"aud\"}",
                sub + "{\"key\": \"aud\", \"claim\": \"aud\", \"otherwise\": \"azp\"}",
                reader + ", " + reader.replace("\"key\": \"aud\"", "\"key\": \"oaud\""))) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base
                    + "\"webIdentityClaims\": {\"default\": [" + rows + "], \"audience\": [\"azp\", \"aud\"]}}")), rows);
        }
    }

    /**
     * The file gives the claims the AWS STS API reference names, limits and authorizes a web identity session with,
     * beside RoleSessionName, DurationSeconds and RoleArn, with the codes STS refuses a request with, and the key the
     * roles claim sets with the values the IAM User Guide gives it.
     */
    @Test
    void theFileGivesTheClaimsNamingLimitingAndAuthorizingAWebIdentitySession() {
        IamAuthorizedActions.WebIdentitySession session = IamAuthorizedActions.webIdentitySession();
        assertEquals(new IamAuthorizedActions.SessionNameClaim("https://aws.amazon.com/role_session_name",
                "RoleSessionName", "ValidationError", "InvalidIdentityToken"), session.name());
        assertEquals(new IamAuthorizedActions.SessionDurationClaim("https://aws.amazon.com/session_duration",
                "DurationSeconds", 900, 43200, "InvalidIdentityToken"), session.duration());
        assertEquals(new IamAuthorizedActions.SessionRoleClaim("https://aws.amazon.com/roles", "RoleArn",
                "InvalidIdentityToken", "sts:RoleAuthorizedByIdp", "true", "false", ";"), session.role());
    }

    @Test
    void aMalformedWebIdentitySessionIsRefused() throws IOException {
        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, ";
        String name = "\"name\": {\"claim\": \"https://aws.amazon.com/role_session_name\", \"member\": "
                + "\"RoleSessionName\", \"refused\": \"ValidationError\", \"invalid\": \"InvalidIdentityToken\"}";
        String duration = "\"duration\": {\"claim\": \"https://aws.amazon.com/session_duration\", \"member\": "
                + "\"DurationSeconds\", \"least\": 900, \"most\": 43200, \"invalid\": \"InvalidIdentityToken\"}";
        String role = "\"role\": {\"claim\": \"https://aws.amazon.com/roles\", \"member\": \"RoleArn\", "
                + "\"invalid\": \"InvalidIdentityToken\", \"key\": \"sts:RoleAuthorizedByIdp\", \"authorized\": "
                + "\"true\", \"unclaimed\": \"false\", \"delimiter\": \";\"}";
        assertNull(IamAuthorizedActions.parse(json("{" + base.substring(0, base.length() - 2) + "}"))
                .webIdentitySession());
        assertNull(IamAuthorizedActions.parse(json("{" + base + "\"webIdentitySession\": {}}"))
                .webIdentitySession());
        IamAuthorizedActions.WebIdentitySession parsed = IamAuthorizedActions.parse(json("{" + base
                + "\"webIdentitySession\": {" + name + ", " + duration + ", " + role + "}}")).webIdentitySession();
        assertEquals(43200, parsed.duration().most());
        assertEquals(";", parsed.role().delimiter());
        for (String session : List.of("{" + name + ", " + duration + "}", "{" + duration + ", " + role + "}",
                "{" + name.replace("https://aws.amazon.com/", "") + ", " + duration + ", " + role + "}",
                "{" + name.replace("\"ValidationError\"", "\"\"") + ", " + duration + ", " + role + "}",
                "{" + name + ", " + duration.replace("\"least\": 900", "\"least\": 43200") + ", " + role + "}",
                "{" + name + ", " + duration.replace("\"least\": 900", "\"least\": \"900\"") + ", " + role + "}",
                "{" + name + ", " + duration.replace("\"least\": 900", "\"least\": 0") + ", " + role + "}",
                "{" + name + ", " + duration + ", "
                        + role.replace("\"sts:RoleAuthorizedByIdp\"", "\"RoleAuthorizedByIdp\"") + "}",
                "{" + name + ", " + duration + ", " + role.replace("\"false\"", "\"true\"") + "}",
                "{" + name + ", " + duration + ", " + role.replace("\"false\"", "\"no\"") + "}",
                "{" + name + ", " + duration + ", " + role.replace("\";\"", "\"x\"") + "}",
                "{" + name + ", " + duration + ", " + role.replace("\";\"", "\";;\"") + "}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base
                    + "\"webIdentitySession\": " + session + "}")), session);
        }
    }

    @Test
    void aMalformedModelVersionOrSpellingEntryIsRefused() {
        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, ";
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base
                + "\"authorizedByModel\": {\"s3\": {\"s3control\": {\"GetPublicAccessBlock\": \"sqs:SendMessage\"}}}}")));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base
                + "\"versioned\": {\"s3\": {\"GetObject\": {\"without\": \"s3:GetObject\", \"with\": \"s3:X\"}}}}")));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base
                + "\"spellings\": {\"memorydb\": {\"CreateACL\": \"memorydb:CreateCluster\"}}}")));
    }

    /**
     * A request of a route's model and query is checked as the action the file gives that model's requests, or the
     * one its query chooses: S3 Control's account-level GetPublicAccessBlock and S3's bucket-level one, a GetObject
     * naming a version, and S3's GetBucketLifecycleConfiguration, the action the reference gives its namesake client.
     */
    @Test
    void aRouteOfAModelOrARequestNamingAVersionIsCheckedAsTheActionTheFileGivesIt() {
        MultivaluedMap<String, String> none = new MultivaluedHashMap<>();
        MultivaluedMap<String, String> version = new MultivaluedHashMap<>();
        version.add("versionId", "null");
        assertEquals("s3:GetAccountPublicAccessBlock",
                IamAuthorizedActions.actionFor("s3", "GetPublicAccessBlock", "GET", "s3control", none));
        assertEquals("s3:GetBucketPublicAccessBlock",
                IamAuthorizedActions.actionFor("s3", "GetPublicAccessBlock", "GET", "s3", none));
        assertEquals("s3:GetObject", IamAuthorizedActions.actionFor("s3", "GetObject", "GET", "s3", none));
        assertEquals("s3:GetObjectVersion", IamAuthorizedActions.actionFor("s3", "GetObject", "GET", "s3", version));
        assertEquals("s3:GetObjectVersionAnnotation",
                IamAuthorizedActions.actionFor("s3", "GetObjectAnnotation", "GET", "s3", version));
        assertEquals("s3:GetLifecycleConfiguration",
                IamAuthorizedActions.actionFor("s3", "GetBucketLifecycleConfiguration", "GET", "s3", none));
        assertEquals("s3:ListBucket", IamAuthorizedActions.actionFor("s3", "ListObjectsV2", "GET", "s3", none));
        assertEquals("s3:PutObject", IamAuthorizedActions.actionFor("s3", "CopyObject", "PUT", "s3", none));
        // A model the file gives nothing for keeps the answer the operation gets otherwise.
        assertEquals("apigateway:PUT", IamAuthorizedActions.actionFor("apigateway", "TagResource", "PUT", null, none));
    }

    /**
     * The S3 API reference's CreateBucket permissions name the headers and values that need an action beside
     * s3:CreateBucket ("if you set x-amz-bucket-object-lock-enabled to true"), and a request sets one only with a
     * value it names, whatever its letter case; one naming no values is set by any.
     */
    @Test
    void anS3CompanionIsSetByItsHeaderToAValueItNames() {
        List<IamAuthorizedActions.Companion> companions = IamAuthorizedActions.companions("s3:CreateBucket");
        IamAuthorizedActions.Companion lock = companions.stream()
                .filter(companion -> companion.action().equals("s3:PutBucketObjectLockConfiguration"))
                .findFirst().orElseThrow();
        assertEquals("x-amz-bucket-object-lock-enabled", lock.header());
        assertEquals(List.of("true"), lock.values());
        assertTrue(lock.setIn(Map.of("x-amz-bucket-object-lock-enabled", "TRUE")::get));
        assertFalse(lock.setIn(Map.of("x-amz-bucket-object-lock-enabled", "false")::get));
        assertFalse(lock.setIn(Map.<String, String>of()::get));
        IamAuthorizedActions.Companion acl = companions.stream()
                .filter(companion -> companion.action().equals("s3:PutBucketAcl")).findFirst().orElseThrow();
        assertFalse(acl.setIn(Map.of("x-amz-acl", "private")::get));
        assertTrue(acl.setIn(Map.of("x-amz-acl", "public-read")::get));
        IamAuthorizedActions.Companion ownership = companions.stream()
                .filter(companion -> companion.action().equals("s3:PutBucketOwnershipControls")).findFirst()
                .orElseThrow();
        assertTrue(ownership.setIn(Map.of("x-amz-object-ownership", "ObjectWriter")::get));
        assertFalse(ownership.setIn(Map.of("x-amz-object-ownership", " ")::get));
        assertTrue(IamAuthorizedActions.companions("s3:PutObject").stream()
                .anyMatch(companion -> companion.action().equals("s3:PutObjectAcl")
                        && companion.setIn(Map.of("x-amz-acl", "bucket-owner-read")::get)));
    }

    @Test
    void theOperationsOfANamespaceMakingRequestsAsTheCallerAreThoseTheFileGivesThem() {
        assertEquals(List.of("airflow:CreateEnvironment"), IamAuthorizedActions.forwardingOperations("airflow"));
        assertTrue(IamAuthorizedActions.forwardingOperations("sqs").isEmpty());
    }

    /**
     * A CopyObject's annotation actions are needed for what it carries over from its source, the one on the source
     * object as well, under the COPY directive a copy naming none is under, and under no other.
     */
    @Test
    void aKeyUseThroughS3SendsTheArnOfWhatItEncryptsAsItsEncryptionContext() {
        // The S3 user guide: "If you use SSE-KMS without enabling an S3 Bucket Key, the object ARN is used as the
        // encryption context", in the EncryptionContext of KMS's request.
        IamAuthorizedActions.Forwarded decrypt = IamAuthorizedActions.forwarded("s3:GetObject").get(0);
        assertEquals("kms:Decrypt", decrypt.action());
        assertEquals(new IamAuthorizedActions.ForwardedContext("EncryptionContext", "aws:s3:arn", "object", "bucket",
                true), decrypt.context());
        // "If you use SSE-KMS and enable an S3 Bucket Key, the bucket ARN is used as the encryption context."
        assertEquals("bucket", decrypt.context().arn(true));
        assertEquals("object", decrypt.context().arn(false));
    }

    /**
     * A call on a table's items has DynamoDB use the customer managed key the table's description names as the caller,
     * through DynamoDB's endpoint, with the table's name and account as the encryption context, as AWS's emulator of
     * DynamoDB decides it, and so does an update of its Contributor Insights, as the developer guide says it needs
     * {@code kms:Decrypt}; a call on the table itself does not.
     */
    @Test
    void aCallOnATablesItemsUsesTheCustomerManagedKeyItsDescriptionNames() {
        for (String operation : List.of("dynamodb:GetItem", "dynamodb:Query", "dynamodb:TransactWriteItems",
                "dynamodb:BatchGetItem", "dynamodb:ExecuteStatement", "dynamodb:StartBulkPutItems",
                "dynamodb:UpdateContributorInsights")) {
            List<IamAuthorizedActions.HeldUse> uses = IamAuthorizedActions.heldUses(operation);
            assertEquals(1, uses.size(), operation);
            IamAuthorizedActions.HeldUse decrypt = uses.get(0);
            assertEquals("kms:Decrypt", decrypt.use().action());
            assertEquals("key", decrypt.use().type());
            assertEquals("kms:ViaService", decrypt.use().viaService());
            assertEquals("dynamodb", decrypt.use().endpoint());
            assertNull(decrypt.use().context());
            assertEquals("table", decrypt.of());
            assertEquals("SSEDescription.KMSMasterKeyArn", decrypt.held());
            assertEquals("KeyManager", decrypt.managerMember());
            assertEquals("CUSTOMER", decrypt.manager());
            assertEquals("{\"EncryptionContext\":{\"aws:dynamodb:tableName\":\"orders\","
                    + "\"aws:dynamodb:subscriberId\":\"111122223333\"}}", decrypt.request(RequestResources.within(
                    "arn:aws:dynamodb:us-east-1:111122223333:table/orders", "table").orElseThrow()).toString());
            assertEquals(Map.of(), decrypt.refusals());
        }
        assertEquals(List.of(), IamAuthorizedActions.heldUses("dynamodb:DescribeTable"));
        assertEquals(List.of(), IamAuthorizedActions.heldUses("dynamodb:DescribeContributorInsights"));
        assertEquals(List.of(), IamAuthorizedActions.heldUses("dynamodb:UpdateTable"));
    }

    /**
     * The Kinesis guide: "Your Kinesis stream producers must have the kms:GenerateDataKey permission", its consumers
     * {@code kms:Decrypt}, on the key the stream's description names, with the stream's ARN as the encryption context.
     * A consumer's {@code DescribeStream}, which botocore gives no AWS KMS error, asks nothing.
     */
    @Test
    void aReadOrWriteOfAnEncryptedStreamUsesTheKeyItsDescriptionNames() {
        String stream = "arn:aws:kinesis:us-east-1:111122223333:stream/orders";
        Map<String, String> needed = Map.of("PutRecord", "kms:GenerateDataKey", "PutRecords", "kms:GenerateDataKey",
                "GetRecords", "kms:Decrypt", "SubscribeToShard", "kms:Decrypt", "ReceiveQueueRecords", "kms:Decrypt",
                "ReceiveDeadLetterQueueRecords", "kms:Decrypt");
        needed.forEach((operation, action) -> {
            List<IamAuthorizedActions.HeldUse> uses = IamAuthorizedActions.heldUses("kinesis:" + operation);
            assertEquals(1, uses.size(), operation);
            IamAuthorizedActions.HeldUse use = uses.getFirst();
            assertEquals(action, use.use().action(), operation);
            assertEquals("kinesis", use.use().endpoint());
            assertEquals("stream", use.of());
            assertEquals("KeyId", use.held());
            assertEquals("CUSTOMER", use.manager());
            assertEquals("KMSAccessDeniedException", use.refusals().get("AccessDeniedException"));
            assertEquals("KMSDisabledException", use.refusals().get("DisabledException"));
            for (String resource : List.of(stream, stream + "/consumer/reader:1")) {
                assertEquals("{\"EncryptionContext\":{\"aws:kinesis:arn\":\"" + stream + "\"}}",
                        use.request(RequestResources.within(resource, "stream").orElseThrow()).toString());
            }
        });
        assertEquals(List.of(), IamAuthorizedActions.heldUses("kinesis:DescribeStream"));
        assertEquals(List.of(), IamAuthorizedActions.heldUses("kinesis:GetShardIterator"));
    }

    /**
     * The DynamoDB developer guide's example policies allow creating the Contributor Insights role beside
     * UpdateContributorInsights and the Kinesis Data Streams role beside EnableKinesisStreamingDestination; each role
     * is the one IAM's table of service-linked roles names for its principal, made "When you enable" the feature: an
     * update of Contributor Insights that enables it, any enable of Kinesis streaming.
     */
    @Test
    void anUpdateOfContributorInsightsAndAnEnableOfKinesisStreamingCreateTheirServicesRoles() {
        for (String operation : List.of("dynamodb:UpdateContributorInsights",
                "dynamodb:EnableKinesisStreamingDestination")) {
            List<IamAuthorizedActions.CreatedRole> roles = IamAuthorizedActions.createdRoles(operation);
            assertEquals(1, roles.size(), operation);
            IamAuthorizedActions.CreatedRole role = roles.getFirst();
            assertEquals("iam:CreateServiceLinkedRole", role.action());
            assertEquals("role", role.type());
            assertEquals(Map.of("AWSServiceName", role.principal()), role.request());
            assertEquals(Optional.of(role.role()), ServiceLinkedRoles.roleName(role.principal()), operation);
            assertEquals("dynamodb", role.endpoint(), operation);
        }
        assertEquals("contributorinsights.dynamodb.amazonaws.com",
                IamAuthorizedActions.createdRoles("dynamodb:UpdateContributorInsights").getFirst().principal());
        assertEquals(Map.of("ContributorInsightsAction", "ENABLE"),
                IamAuthorizedActions.createdRoles("dynamodb:UpdateContributorInsights").getFirst().when());
        assertEquals(Map.of(),
                IamAuthorizedActions.createdRoles("dynamodb:EnableKinesisStreamingDestination").getFirst().when());
        assertEquals("kinesisreplication.dynamodb.amazonaws.com",
                IamAuthorizedActions.createdRoles("dynamodb:EnableKinesisStreamingDestination").getFirst()
                        .principal());
        assertEquals(List.of(), IamAuthorizedActions.createdRoles("dynamodb:DisableKinesisStreamingDestination"));
        assertEquals(List.of(), IamAuthorizedActions.createdRoles("dynamodb:DescribeContributorInsights"));
        assertNull(IamAuthorizedActions.createdRoles("dynamodb:UpdateContributorInsights").getFirst().member());
    }

    /**
     * A stack's AWS::DynamoDB::Table declaring KinesisStreamSpecification puts into force what
     * EnableKinesisStreamingDestination does, as AWS was recorded doing it, so the role that operation creates is one
     * a stack's table creates too; a property or type the table records nothing for gives none.
     */
    @Test
    void aStackTableDeclaringKinesisStreamingPutsIntoForceWhatItsEnableDoes() {
        String operation = IamAuthorizedActions.stackPropertyAction("AWS::DynamoDB::Table",
                "KinesisStreamSpecification");
        assertEquals("dynamodb:EnableKinesisStreamingDestination", operation);
        assertEquals("kinesisreplication.dynamodb.amazonaws.com",
                IamAuthorizedActions.createdRoles(operation).getFirst().principal());
        assertNull(IamAuthorizedActions.stackPropertyAction("AWS::DynamoDB::Table", "StreamSpecification"));
        assertNull(IamAuthorizedActions.stackPropertyAction("AWS::DynamoDB::GlobalTable",
                "KinesisStreamSpecification"));
    }

    /**
     * A stackProperties section, or a type's entry in it, that is no map, a type with no property, or a property
     * giving no action, is a defect of the file rather than a type it records nothing for.
     */
    @Test
    void aMalformedStackPropertiesSectionFailsToLoad() {
        String base = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}, "stackProperties": %s}""";
        for (String section : List.of("[]", "{\"AWS::DynamoDB::Table\": {}}",
                "{\"AWS::DynamoDB::Table\": \"dynamodb:EnableKinesisStreamingDestination\"}",
                "{\"AWS::DynamoDB::Table\": {\"KinesisStreamSpecification\": \"EnableKinesisStreaming\"}}")) {
            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.parse(json(base.formatted(section))), section);
            assertTrue(refused.getMessage().contains("stackProperties"), refused.getMessage());
        }
    }

    /**
     * The developer guide's global tables page: "Global tables require cross-Region replication, which DynamoDB manages
     * through the AWSServiceRoleForDynamoDBReplication service-linked role (SLR). The following permission allows
     * DynamoDB to create this role automatically when you create a global table for the first time", beside the
     * permissions "in the Regions for the replicas to be added", a request botocore says a replica to be added
     * invokes; the role's principal is the one its ARN on the same page names, as the table of service-linked roles
     * gives it.
     */
    @Test
    void anUpdateOfATableAddingAReplicaCreatesTheReplicationRole() {
        List<IamAuthorizedActions.CreatedRole> roles = IamAuthorizedActions.createdRoles("dynamodb:UpdateTable");

        assertEquals(1, roles.size());
        IamAuthorizedActions.CreatedRole role = roles.getFirst();
        assertEquals("iam:CreateServiceLinkedRole", role.action());
        assertEquals("role", role.type());
        assertEquals("replication.dynamodb.amazonaws.com", role.principal());
        assertEquals(Optional.of("AWSServiceRoleForDynamoDBReplication"),
                ServiceLinkedRoles.roleName(role.principal()));
        assertEquals("AWSServiceRoleForDynamoDBReplication", role.role());
        assertEquals(Map.of("AWSServiceName", role.principal()), role.request());
        assertEquals(Map.of(), role.when());
        assertEquals("ReplicaUpdates.*.Create.RegionName", role.member());
        assertEquals("dynamodb", role.endpoint());
    }

    /**
     * The Step Functions guide's two tables: what each operation needs on a state machine's key and an activity's, in
     * their order, with the encryption context the page gives each and the option that needs no KMS permission.
     */
    @Test
    void aStepFunctionsOperationNeedsTheKeyActionsOfTheGuidesTables() {
        List<IamAuthorizedActions.Forwarded> create = IamAuthorizedActions.forwarded("states:CreateStateMachine");
        assertEquals(List.of("kms:DescribeKey", "kms:GenerateDataKey"),
                create.stream().map(IamAuthorizedActions.Forwarded::action).toList());
        assertNull(create.get(0).context());
        assertEquals(new IamAuthorizedActions.ForwardedContext("EncryptionContext", "aws:states:stateMachineArn",
                "resource", null, false), create.get(1).context());
        assertEquals("aws:states:activityArn",
                IamAuthorizedActions.forwarded("states:GetActivityTask").get(0).context().key());
        assertEquals(List.of(), IamAuthorizedActions.forwarded("states:DeleteStateMachine"));

        IamAuthorizedActions.Forwarded describe = IamAuthorizedActions.forwarded("states:DescribeExecution").get(0);
        assertFalse(describe.madeFor(includedData("METADATA_ONLY")));
        assertTrue(describe.madeFor(includedData("ALL_DATA")));
        assertTrue(describe.madeFor(JsonNodeFactory.instance.objectNode()));
        assertTrue(IamAuthorizedActions.forwarded("states:GetExecutionHistory").get(0)
                .madeFor(includedData("METADATA_ONLY")));
    }

    /**
     * The AWS KMS developer guide's page on Parameter Store: each read taking {@code WithDecryption} has Parameter
     * Store ask for {@code kms:Decrypt} as the caller, "When you use WithDecryption", with the parameter's ARN as the
     * encryption context. The member is read as the handler reads a boolean, so no spelling it takes as true skips the
     * check.
     */
    @ParameterizedTest
    @ValueSource(strings = {"GetParameter", "GetParameters", "GetParametersByPath", "GetParameterHistory"})
    void aParameterStoreReadNeedsKmsDecryptOnlyWhenItDecrypts(String operation) {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded("ssm:" + operation);
        assertEquals(1, uses.size());
        IamAuthorizedActions.Forwarded decrypt = uses.get(0);
        assertEquals("kms:Decrypt", decrypt.action());
        assertEquals("kms:ViaService", decrypt.viaService());
        assertEquals("ssm", decrypt.endpoint());
        assertEquals(new IamAuthorizedActions.ForwardedContext("EncryptionContext", "PARAMETER_ARN", "resource", null,
                false), decrypt.context());
        JsonNodeFactory nodes = JsonNodeFactory.instance;
        assertTrue(decrypt.madeFor(nodes.objectNode().put("WithDecryption", true)));
        assertTrue(decrypt.madeFor(nodes.objectNode().put("WithDecryption", "true")));
        assertTrue(decrypt.madeFor(nodes.objectNode().put("WithDecryption", "TRUE")));
        // A number names no boolean: Parameter Store's request check refuses it before the read is made.
        assertFalse(decrypt.madeFor(nodes.objectNode().put("WithDecryption", 1)));
        assertFalse(decrypt.madeFor(nodes.objectNode().put("WithDecryption", false)));
        assertFalse(decrypt.madeFor(nodes.objectNode()));
    }

    /**
     * The same page: "To encrypt a standard SecureString parameter value, the user needs kms:Encrypt permission. To
     * encrypt an advanced SecureString parameter value, the user needs kms:GenerateDataKey permission", each for the
     * tier the parameter PutParameter writes is left in, whatever tier its request asks for.
     */
    @Test
    void aParameterStoreWriteNeedsTheActionOfTheTierItLeavesTheParameterIn() {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded("ssm:PutParameter");
        assertEquals(List.of("kms:Encrypt", "kms:GenerateDataKey"),
                uses.stream().map(IamAuthorizedActions.Forwarded::action).toList());
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("Tier", "Intelligent-Tiering");
        assertEquals(List.of("kms:GenerateDataKey"), uses.stream()
                .filter(use -> use.madeFor(request, member -> "Tier".equals(member) ? "Advanced" : null))
                .map(IamAuthorizedActions.Forwarded::action).toList());
        assertEquals(List.of("kms:Encrypt"), uses.stream()
                .filter(use -> use.madeFor(request, member -> "Tier".equals(member) ? "Standard" : null))
                .map(IamAuthorizedActions.Forwarded::action).toList());
        for (IamAuthorizedActions.Forwarded use : uses) {
            assertEquals("kms:ViaService", use.viaService());
            assertEquals(new IamAuthorizedActions.ForwardedContext("EncryptionContext", "PARAMETER_ARN", "resource",
                    null, false), use.context());
        }
    }

    /**
     * A workspace naming a customer managed key has AMP make, as the caller, the requests the AMP user guide's
     * encryption at rest page gives, in its key policy's order: DescribeKey, then the CreateGrant giving AMP's endpoint
     * in the Region the key's operations, with the members its CloudTrail event gives, and nothing for another
     * operation.
     */
    @Test
    void aWorkspaceWithACustomerManagedKeyHasAmpMakeTheGuidesKmsRequestsAsTheCaller() {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded("aps:CreateWorkspace");
        assertEquals(List.of("kms:DescribeKey", "kms:CreateGrant"),
                uses.stream().map(IamAuthorizedActions.Forwarded::action).toList());
        for (IamAuthorizedActions.Forwarded use : uses) {
            assertEquals("key", use.type());
            assertEquals("kms:ViaService", use.viaService());
            assertEquals("aps", use.endpoint());
        }
        assertNull(uses.get(0).request());
        ObjectNode grant = JsonNodeFactory.instance.objectNode().put("RetiringPrincipal", "${ServicePrincipal}")
                .put("GranteePrincipal", "${ServicePrincipal}");
        grant.putArray("Operations").add("GenerateDataKey").add("Decrypt").add("DescribeKey");
        assertEquals(grant, uses.get(1).request());
        // Sent by AMP, whose principal fills each place the table writes it, the table's own request unchanged.
        ObjectNode sent = grant.deepCopy().put("RetiringPrincipal", "aps.eu-west-1.amazonaws.com")
                .put("GranteePrincipal", "aps.eu-west-1.amazonaws.com");
        assertEquals(sent, uses.get(1).requestSentBy("aps.eu-west-1.amazonaws.com", null));
        assertEquals(grant, uses.get(1).request());
        assertNull(uses.get(0).requestSentBy("aps.eu-west-1.amazonaws.com", null));
        assertEquals(List.of(), IamAuthorizedActions.forwarded("aps:UpdateWorkspaceAlias"));
    }

    /** A grant Amazon MWAA attaches to an environment's key is named after the environment its creation names. */
    @Test
    void aForwardedRequestTakesTheMembersOfTheOperationsOwnRequestItNames() {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded("airflow:CreateEnvironment");
        assertEquals(List.of("kms:DescribeKey", "kms:CreateGrant", "kms:CreateGrant", "kms:CreateGrant",
                "kms:CreateGrant"), uses.stream().map(IamAuthorizedActions.Forwarded::action).toList());

        JsonNode sent = uses.get(1).requestSentBy("airflow.eu-west-1.amazonaws.com",
                JsonNodeFactory.instance.objectNode().put("Name", "etl$1"));

        assertEquals("mwaa-grant-for-env-mgmt-role-etl$1", sent.path("Name").asString());
        assertEquals("airflow.eu-west-1.amazonaws.com", sent.path("GranteePrincipal").asString());
    }

    /**
     * A table selecting a customer managed key has DynamoDB make, as the caller, DescribeKey and then the CreateGrant
     * the DynamoDB developer guide's event gives, each read from the member of the operation's own request naming the
     * key: the grant for DynamoDB in the Region, constrained to the table's encryption context, whose pairs the table
     * writes as the variables of the table's ARN.
     */
    @Test
    void aTableSelectingACustomerManagedKeyHasDynamoDbMakeTheGuidesKmsRequestsAsTheCaller() {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded("dynamodb:CreateTable");
        assertEquals(List.of("kms:DescribeKey", "kms:CreateGrant"),
                uses.stream().map(IamAuthorizedActions.Forwarded::action).toList());
        for (IamAuthorizedActions.Forwarded use : uses) {
            assertEquals("SSESpecification.KMSMasterKeyId", use.named().member());
            assertEquals("kms:ViaService", use.viaService());
            assertEquals("dynamodb", use.endpoint());
        }
        assertEquals("TableCreationParameters.SSESpecification.KMSMasterKeyId",
                IamAuthorizedActions.forwarded("dynamodb:ImportTable").get(0).named().member());
        assertEquals("SSESpecificationOverride.KMSMasterKeyId",
                IamAuthorizedActions.forwarded("dynamodb:RestoreTableFromBackup").get(0).named().member());

        JsonNode subset = uses.get(1).request().path("Constraints").path("EncryptionContextSubset");
        assertEquals("${TableName}", subset.path("aws:dynamodb:tableName").asString());
        assertEquals("${Account}", subset.path("aws:dynamodb:subscriberId").asString());

        JsonNode sent = uses.get(1).requestSentBy("dynamodb.eu-west-1.amazonaws.com", null);

        assertEquals("dynamodb.eu-west-1.amazonaws.com", sent.path("GranteePrincipal").asString());
        assertEquals("dynamodb.eu-west-1.amazonaws.com", sent.path("RetiringPrincipal").asString());
        assertEquals(List.of("DescribeKey", "GenerateDataKey", "Decrypt", "Encrypt", "ReEncryptFrom", "ReEncryptTo",
                "RetireGrant"), sent.path("Operations").valueStream().map(JsonNode::asString).toList());
        // Sent with no request of its own, a variable the principal does not fill is left empty.
        assertEquals("", sent.path("Constraints").path("EncryptionContextSubset").path("aws:dynamodb:tableName")
                .asString());
        assertNull(IamAuthorizedActions.forwarded("aps:CreateWorkspace").get(0).named());
        assertEquals(List.of(), IamAuthorizedActions.forwarded("dynamodb:DescribeTable"));
    }

    /**
     * DynamoDB makes DescribeKey as the caller on a customer managed key alone, and the CreateGrant on the AWS managed
     * key too, which a table takes where its {@code SSESpecification} is {@code Enabled} and names no key: "the default
     * DynamoDB key alias/aws/dynamodb", as botocore's model says.
     */
    @Test
    void aTableTakingTheAwsManagedKeyWithoutNamingItHasDynamoDbMakeTheGrantOnIt() {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded("dynamodb:CreateTable");
        IamAuthorizedActions.ForwardedNamed describe = uses.get(0).named();
        IamAuthorizedActions.ForwardedNamed grant = uses.get(1).named();
        assertEquals("KeyManager", describe.managerMember());
        assertEquals("CUSTOMER", describe.manager());
        assertNull(describe.unnamed());
        assertNull(grant.manager());
        assertEquals(new IamAuthorizedActions.ForwardedUnnamed("SSESpecification.Enabled", "alias/aws/dynamodb"),
                grant.unnamed());
        assertEquals("TableCreationParameters.SSESpecification.Enabled",
                IamAuthorizedActions.forwarded("dynamodb:ImportTable").get(1).named().unnamed().when());

        assertTrue(describe.madeOn(member -> Optional.of("CUSTOMER")));
        assertFalse(describe.madeOn(member -> Optional.of("AWS")));
        assertFalse(describe.madeOn(member -> Optional.empty()));
        assertTrue(grant.madeOn(member -> Optional.of("AWS")));

        assertEquals("alias/aws/dynamodb", grant.in(request("{\"SSESpecification\":{\"Enabled\":true}}")));
        // As the handler reads Enabled: a string "true" counts, a JSON null key is no key.
        assertEquals("alias/aws/dynamodb", grant.in(request(
                "{\"SSESpecification\":{\"Enabled\":\"true\",\"KMSMasterKeyId\":null}}")));
        assertEquals("alias/my-key", grant.in(request(
                "{\"SSESpecification\":{\"Enabled\":true,\"KMSMasterKeyId\":\"alias/my-key\"}}")));
        assertNull(grant.in(request("{\"SSESpecification\":{\"Enabled\":false}}")));
        assertNull(grant.in(request("{\"SSESpecification\":{\"SSEType\":\"KMS\"}}")));
        assertNull(grant.in(request("{}")));
        assertNull(describe.in(request("{\"SSESpecification\":{\"Enabled\":true}}")));
    }

    private static JsonNode request(String text) {
        return JacksonConfig.jsonMapper().readTree(text);
    }

    /** Step Functions names each kind of execution and task as the guide does, so each has to be in the table. */
    @ParameterizedTest
    @CsvSource({
            "Standard,kms:Decrypt kms:GenerateDataKey,aws:states:stateMachineArn",
            "Asynchronous Express,kms:Decrypt kms:GenerateDataKey,aws:states:stateMachineArn",
            "Synchronous Express,kms:Decrypt,aws:states:stateMachineArn",
            "Activity Task,kms:GenerateDataKey kms:Decrypt,aws:states:activityArn"
    })
    void anExecutionRoleNeedsTheKeyActionsOfTheGuidesSentences(String kind, String actions, String contextKey) {
        assertEquals(Arrays.stream(actions.split(" ")).map(action -> new IamAuthorizedActions.RoleAction(action, "key",
                new IamAuthorizedActions.ForwardedContext("EncryptionContext", contextKey, "resource", null, false)))
                .toList(), IamAuthorizedActions.executionRole("states", kind));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"action\": \"states:StartExecution\", \"type\": \"key\"}", "{\"action\": \"kms:Decrypt\"}",
            "{\"action\": \"kms:\", \"type\": \"key\"}",
            "{\"action\": \"kms:Decrypt\", \"type\": \"key\", \"context\": {\"member\": \"EncryptionContext\"}}"
    })
    void anExecutionRolesActionThatIsNotAnotherServicesIsRefused(String use) {
        InputStream file = json("""
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "executionRole": {"states": {"Standard": [%s]}}}
                """.formatted(use));

        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(file));
    }

    private static JsonNode includedData(String value) {
        return JsonNodeFactory.instance.objectNode().put("includedData", value);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"unless\": {\"member\": \"includedData\"}", "\"unless\": {\"value\": \"METADATA_ONLY\"}",
            "\"unless\": \"METADATA_ONLY\"",
            "\"context\": {\"member\": \"EncryptionContext\", \"key\": \"aws:x\", \"arn\": \"object\"}",
            "\"context\": {\"member\": \"EncryptionContext\", \"key\": \"aws:x\", \"arn\": \"resource\", "
                    + "\"bucketKeyArn\": \"bucket\"}",
            "\"request\": {}", "\"request\": \"GranteePrincipal\"", "\"request\": [\"Decrypt\"]"
    })
    void aForwardedRequestWithHalfAnOptionOrContextIsRefused(String part) {
        InputStream file = json("""
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "forwarded": {"states": {"DescribeExecution": [{"action": "kms:Decrypt", "type": "key",
                   "viaService": "kms:ViaService", "endpoint": "states", %s}]}}}
                """.formatted(part));

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.parse(file));

        assertTrue(refused.getMessage().contains("forwarded request"), refused.getMessage());
    }

    @Test
    void aTableCreatesCompanionsUseTheResourceScopeInTheGeneratedData() {
        List<IamAuthorizedActions.Companion> companions = IamAuthorizedActions.companions("s3tables:CreateTable");
        assertEquals(List.of(List.of("Table"), List.of(), List.of()), companions.stream()
                .map(IamAuthorizedActions.Companion::types).toList());
    }

    @Test
    void aCopysAnnotationActionsAreCopiedUnderTheDirectivesDefault() {
        List<IamAuthorizedActions.Companion> copied = IamAuthorizedActions.companions("s3:CopyObject").stream()
                .filter(IamAuthorizedActions.Companion::copied).toList();
        assertEquals(List.of("s3:GetObjectAnnotation", "s3:PutObjectAnnotation"),
                copied.stream().map(IamAuthorizedActions.Companion::action).toList());
        assertEquals(List.of(true, false), copied.stream().map(IamAuthorizedActions.Companion::source).toList());
        for (IamAuthorizedActions.Companion companion : copied) {
            assertEquals(List.of("accesspointobject", "object"), companion.types());
            assertEquals("COPY", companion.defaultValue());
            assertTrue(companion.setIn(Map.<String, String>of()::get));
            assertTrue(companion.setIn(Map.of("x-amz-object-annotation-directive", "copy")::get));
            assertFalse(companion.setIn(Map.of("x-amz-object-annotation-directive", "EXCLUDE")::get));
        }
        assertFalse(IamAuthorizedActions.companions("s3:CreateBucket").stream()
                .anyMatch(companion -> companion.copied() || companion.defaultValue() != null));
    }

    /**
     * HeadObject's Object Lock headers are returned only with the action its API reference names, each read from the
     * header botocore returns its member in; the conditionally required actions are the user guide's, and the
     * version counterparts the generated version choices.
     */
    @Test
    void s3sResponseGatesConditionalActionsAndVersionCounterpartsAreTheTables() {
        assertTrue(IamAuthorizedActions.returnedOnlyIf("s3:HeadObject").contains(
                new IamAuthorizedActions.ReturnedOnlyIf("ObjectLockMode", "s3:GetObjectRetention",
                        "x-amz-object-lock-mode")));
        assertTrue(IamAuthorizedActions.returnedOnlyIf("s3:GetObject").contains(
                new IamAuthorizedActions.ReturnedOnlyIf("ObjectLockLegalHoldStatus", "s3:GetObjectLegalHold",
                        "x-amz-object-lock-legal-hold")));
        assertTrue(IamAuthorizedActions.conditionallyRequired("s3:DeleteObject")
                .contains("s3:BypassGovernanceRetention"));
        assertFalse(IamAuthorizedActions.conditionallyRequired("s3:DeleteObjectTagging")
                .contains("s3:BypassGovernanceRetention"));
        assertEquals("s3:GetObjectVersion", IamAuthorizedActions.versionedAction("s3:GetObject"));
        assertEquals("s3:PutObjectRetention", IamAuthorizedActions.versionedAction("s3:PutObjectRetention"));
        assertTrue(IamAuthorizedActions.isVersionedAction("s3:DeleteObjectVersionTagging"));
        assertFalse(IamAuthorizedActions.isVersionedAction("s3:DeleteObjectTagging"));
    }

    /**
     * A conditional request needs the action the S3 user guide names for reading the object it compares against beside
     * its own: a write carrying If-Match in its header needs s3:GetObject, a delete too unless the value is *, and a
     * DeleteObjects entry carrying an ETag in its element the same. If-None-Match needs nothing more. Each carries
     * what botocore says its operation's request requires: CompleteMultipartUpload its uploadId, CopyObject its
     * x-amz-copy-source.
     */
    @Test
    void aConditionalRequestNeedsTheReadTheS3UserGuideNamesForIt() {
        assertEquals(List.of(new IamAuthorizedActions.Precondition("s3:GetObject", "IfMatch", "If-Match", null,
                List.of(), List.of(), List.of())), IamAuthorizedActions.preconditions("s3:PutObject"));
        assertEquals(List.of(new IamAuthorizedActions.Precondition("s3:GetObject", "IfMatch", "If-Match", null,
                List.of(), List.of(), List.of("x-amz-copy-source"))),
                IamAuthorizedActions.preconditions("s3:CopyObject"));
        assertEquals(List.of(new IamAuthorizedActions.Precondition("s3:GetObject", "IfMatch", "If-Match", null,
                List.of(), List.of("uploadId"), List.of())),
                IamAuthorizedActions.preconditions("s3:CompleteMultipartUpload"));
        assertEquals(List.of(new IamAuthorizedActions.Precondition("s3:GetObject", "IfMatch", "If-Match", null,
                List.of("*"), List.of(), List.of())), IamAuthorizedActions.preconditions("s3:DeleteObject"));
        assertEquals(List.of(new IamAuthorizedActions.Precondition("s3:GetObject", "ETag", null, "Delete.Objects",
                List.of("*"), List.of(), List.of())), IamAuthorizedActions.preconditions("s3:DeleteObjects"));
        assertEquals(List.of(), IamAuthorizedActions.preconditions("s3:UploadPart"));
        assertEquals(List.of(), IamAuthorizedActions.preconditions("s3:CreateMultipartUpload"));
        Map<String, String> ifNoneMatch = Map.of("If-None-Match", "*", "x-amz-copy-source", "/bucket/key");
        for (String operation : List.of("s3:PutObject", "s3:CopyObject", "s3:CompleteMultipartUpload")) {
            assertEquals(List.of(), IamAuthorizedActions.headerPreconditionActions(operation, ifNoneMatch::get,
                    Set.of("uploadId")::contains), operation);
        }
    }

    /**
     * A request needs the read only when it is its operation's, carrying what botocore says that operation's request
     * requires: a POST naming no upload completes none, and a PUT whose x-amz-copy-source is empty copies nothing. An
     * ETag carried in each entry of a body is not read from a header.
     */
    @Test
    void aPreconditionIsReadOnlyOnARequestThatIsItsOperations() {
        Map<String, String> ifMatch = Map.of("If-Match", "\"abc\"");
        assertEquals(List.of("s3:GetObject"), IamAuthorizedActions.headerPreconditionActions(
                "s3:CompleteMultipartUpload", ifMatch::get, Set.of("uploadId")::contains));
        assertEquals(List.of(), IamAuthorizedActions.headerPreconditionActions(
                "s3:CompleteMultipartUpload", ifMatch::get, Set.of()::contains));
        Map<String, String> copy = Map.of("If-Match", "\"abc\"", "x-amz-copy-source", "/bucket/key");
        assertEquals(List.of("s3:GetObject"),
                IamAuthorizedActions.headerPreconditionActions("s3:CopyObject", copy::get, Set.of()::contains));
        Map<String, String> emptyCopy = Map.of("If-Match", "\"abc\"", "x-amz-copy-source", "");
        assertEquals(List.of(), IamAuthorizedActions.headerPreconditionActions("s3:CopyObject", emptyCopy::get,
                Set.of()::contains));
        assertEquals(List.of("s3:GetObject"),
                IamAuthorizedActions.headerPreconditionActions("s3:PutObject", ifMatch::get, Set.of()::contains));
        assertEquals(List.of(), IamAuthorizedActions.headerPreconditionActions("s3:DeleteObject",
                Map.of("If-Match", "*")::get, Set.of()::contains));
        assertEquals(List.of(), IamAuthorizedActions.headerPreconditionActions("s3:DeleteObjects",
                Map.of("ETag", "\"abc\"")::get, Set.of()::contains));
    }

    /**
     * A precondition is set by any value but one its row exempts, read without surrounding whitespace or quotes as S3
     * reads an entity tag it compares: a space S3 keeps, such as an em space, leaves the value an entity tag.
     */
    @ParameterizedTest
    @CsvSource(value = {"\"abc\",true", "abc,true", "'',true", "*,false", "\"*\",false", "' * ',false",
            "' \"*\" ',false", "\"*,true", "'\u2003*\u2003',true", "NULL,false"}, nullValues = "NULL")
    void aPreconditionIsSetByAnyValueButOneItsRowExempts(String value, boolean set) {
        assertEquals(set, new IamAuthorizedActions.Precondition("s3:GetObject", "IfMatch", "If-Match", null,
                List.of("*"), List.of(), List.of()).setBy(value));
    }

    /**
     * Each DeleteObjects entry is s3:DeleteObject, or s3:DeleteObjectVersion where it names a VersionId, as the S3 user
     * guide's version choice says; a Secrets Manager batch read's entries have no such choice.
     */
    @Test
    void aDeleteObjectsEntryIsCheckedByWhetherItNamesAVersion() {
        IamAuthorizedActions.PerEntry deletion = IamAuthorizedActions.perEntry("s3:DeleteObjects").getFirst();
        assertEquals(new IamAuthorizedActions.PerEntry("s3:DeleteObject", "object", "VersionId",
                "s3:DeleteObjectVersion"), deletion);
        assertEquals("s3:DeleteObject", deletion.actionFor(false));
        assertEquals("s3:DeleteObjectVersion", deletion.actionFor(true));
        assertEquals("secretsmanager:GetSecretValue",
                IamAuthorizedActions.perEntry("secretsmanager:BatchGetSecretValue").getFirst().actionFor(true));
    }

    /** A precondition carried in no member, or in both a header and a body's entries or neither, is refused. */
    @ParameterizedTest
    @ValueSource(strings = {
            "{\"action\": \"s3:GetObject\", \"header\": \"If-Match\"}",
            "{\"action\": \"s3:GetObject\", \"member\": \"IfMatch\"}",
            "{\"action\": \"s3:GetObject\", \"member\": \"IfMatch\", \"header\": \"If-Match\", \"entries\": \"D.O\"}",
            "{\"action\": \"sqs:SendMessage\", \"member\": \"IfMatch\", \"header\": \"If-Match\"}",
    })
    void aMalformedPreconditionIsRefused(String precondition) {
        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, ";
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base
                + "\"preconditions\": {\"s3\": {\"PutObject\": [" + precondition + "]}}}")));
    }

    /** A per-entry version choice naming no member, or an action of another namespace, is refused. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"with\": \"s3:DeleteObjectVersion\"}",
            "{\"member\": \"VersionId\", \"with\": \"sqs:SendMessage\"}"})
    void aMalformedPerEntryVersionChoiceIsRefused(String versioned) {
        String base = "\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, ";
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{" + base
                + "\"perEntry\": {\"s3\": {\"DeleteObjects\": [{\"action\": \"s3:DeleteObject\", \"type\": \"object\", "
                + "\"versioned\": " + versioned + "}]}}}")));
    }

    /** An action the reference spells otherwise than its operation, in case alone, is named with its spelling. */
    @Test
    void anActionIsNamedAsTheReferenceSpellsIt() {
        assertEquals("memorydb:CreateAcl", IamAuthorizedActions.actionFor("memorydb", "CreateACL"));
        assertEquals("s3:PutBucketCORS", IamAuthorizedActions.actionFor("s3", "PutBucketCors", "PUT"));
        assertEquals("sqs:SendMessage", IamAuthorizedActions.actionFor("sqs", "SendMessageBatch"));
    }

    /**
     * A request on the route of an operation the file authorizes by method is checked as the action its method
     * names: API Gateway's {@code TagResource} is a PUT in v1 and a POST in v2. An operation the file renames keeps
     * that action, and one it names nowhere its own name, whatever the method.
     */
    @Test
    void anOperationAuthorizedByMethodIsTheActionItsRequestsMethodNames() {
        assertEquals("apigateway:PUT", IamAuthorizedActions.actionFor("apigateway", "TagResource", "PUT"));
        assertEquals("apigateway:POST", IamAuthorizedActions.actionFor("apigateway", "TagResource", "post"));
        assertEquals("apigateway:DELETE", IamAuthorizedActions.actionFor("apigateway", "DeleteStage", "DELETE"));
        assertEquals("apigateway:GET", IamAuthorizedActions.actionFor("apigateway", "GetRestApis", "GET"));
        assertEquals("apigateway:RejectAccessAssociation",
                IamAuthorizedActions.actionFor("apigateway", "RejectDomainNameAccessAssociation", "POST"));
        assertEquals("apigateway:CreateRoutingRule",
                IamAuthorizedActions.actionFor("apigateway", "CreateRoutingRule", "POST"));
        assertEquals("lambda:InvokeFunction", IamAuthorizedActions.actionFor("lambda", "Invoke", "POST"));
        // An operation named in a request rather than reached by its route keeps the two-argument answer.
        assertEquals("apigateway:TagResource", IamAuthorizedActions.actionFor("apigateway", "TagResource"));
    }

    @Test
    void aFileWithoutTheOperationsAuthorizedByMethodIsRefused() {
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("""
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}}
                """)));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("""
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {"apigateway": "TagResource"}}
                """)));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("""
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {"apigateway": [""]}}
                """)));
    }

    /**
     * The actions of a routed REST scope that AWS authorizes on no resource type are known, matched as IAM matches
     * action names; one acting on a resource, or of a scope whose routes are not read, is not one of them.
     */
    @Test
    void anActionOfNoResourceTypeIsKnownWhateverTheCaseOfItsName() {
        assertTrue(IamAuthorizedActions.actsOnNoResourceType("es:ListDomainNames"));
        assertTrue(IamAuthorizedActions.actsOnNoResourceType("ES:listdomainnames"));
        assertTrue(IamAuthorizedActions.actsOnNoResourceType("es:CreateVpcEndpoint"));
        assertTrue(IamAuthorizedActions.actsOnNoResourceType("access-analyzer:ValidatePolicy"));
        assertFalse(IamAuthorizedActions.actsOnNoResourceType("es:DescribeDomain"));
        assertFalse(IamAuthorizedActions.actsOnNoResourceType("access-analyzer:CreateAnalyzer"));
        assertFalse(IamAuthorizedActions.actsOnNoResourceType("sqs:ListQueues"));
        assertFalse(IamAuthorizedActions.actsOnNoResourceType(null));
    }

    @Test
    void aFileWithoutTheActionsOfNoResourceTypeIsRefused() {
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("""
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}}}
                """)));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("""
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {"es": "ListDomainNames"}}
                """)));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("""
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {"es": [""]}}
                """)));
    }

    @Test
    void anActionOfAnotherNameInAnotherNamespaceIsRefused() {
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("""
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sns:Publish"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}}
                """)));
    }

    /**
     * The Service Reference lists the IoT Jobs data plane's StartCommandExecution under {@code iotjobsdata},
     * authorized as {@code iot:StartCommandExecution}: the operation keeps its name, under another namespace.
     */
    @Test
    void theOperationsOwnNameUnderAnotherNamespaceIsTheOperationAuthorizedThere() throws IOException {
        IamAuthorizedActions.Table parsed = IamAuthorizedActions.parse(json("""
                {"authorizedActions": {"iotjobsdata": {"StartCommandExecution": "iot:StartCommandExecution"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}}
                """));
        assertEquals(Map.of("iotjobsdata:StartCommandExecution", "iot:StartCommandExecution"), parsed.actions());
        assertEquals("iot:StartCommandExecution", IamAuthorizedActions.actionFor("iotjobsdata", "StartCommandExecution"));
        assertEquals("aws-catalog:GetCatalogDiscovery", IamAuthorizedActions.actionFor("glue", "GetCatalogDiscovery"));
    }

    @Test
    void anOperationAuthorizedAsItsOwnNameUnderAnotherNamespaceIsAuthorizedUnderThatOne() {
        assertEquals("iot", IamAuthorizedActions.authorizingNamespace("iotjobsdata", "StartCommandExecution",
                "iot:StartCommandExecution"));
        assertEquals("iotjobsdata", IamAuthorizedActions.authorizingNamespace("iotjobsdata", "DescribeJobExecution",
                "iotjobsdata:DescribeJobExecution"));
        // Another name is the action authorizing the operation, under the namespace serving it.
        assertEquals("sqs", IamAuthorizedActions.authorizingNamespace("sqs", "SendMessageBatch", "sqs:SendMessage"));
        assertEquals("sqs", IamAuthorizedActions.authorizingNamespace("sqs", "SendMessage", null));
        // Without an action, the one the vendored file gives the operation.
        assertEquals("iot", IamAuthorizedActions.authorizingNamespace("iotjobsdata", "StartCommandExecution"));
        assertEquals("iotjobsdata", IamAuthorizedActions.authorizingNamespace("iotjobsdata", "DescribeJobExecution"));
    }

    /** An invocation of a function URL as the file gives it, for a fixture that has to carry one. */
    private static final String URL_INVOCATION = """
            "functionUrlInvocation": {"actions": [
              {"action": "lambda:InvokeFunctionUrl", "keys": {"lambda:FunctionUrlAuthType": {"member": "AuthType"}}},
              {"action": "lambda:InvokeFunction", "keys": {"lambda:InvokedViaFunctionUrl": {"value": "true"}}}]}""";

    /** A WebSocket route's ARN format as the file gives it. */
    private static final String WEB_SOCKET_ROUTE =
            "arn:${Partition}:execute-api:${Region}:${Account}:${ApiId}/${StageName}/${RouteKey}";
    /** The ARN format of REST APIs a call to the {@code @connections} API is checked on, as the file gives it. */
    private static final String REST_FORMAT =
            "arn:${Partition}:execute-api:${Region}:${Account}:${ApiId}/${Stage}/${Method}/${ApiSpecificResourcePath}";
    /** The action controlling the {@code @connections} API and its ARN format, as the file gives them. */
    private static final String CONNECTIONS = "\"connections\": {\"action\": \"execute-api:ManageConnections\", "
            + "\"resource\": \"" + REST_FORMAT + "\"}";
    /**
     * The action calling an API under IAM authorization needs, with the ARN format of a WebSocket route it is checked
     * on, the action a Lambda authorizer's policy is checked for and the {@code @connections} API's action and format,
     * as the file gives them, for a fixture that needs one.
     */
    private static final String API_INVOCATION = "\"executeApiInvocation\": {\"action\": \"execute-api:Invoke\", "
            + "\"webSocketRoute\": \"" + WEB_SOCKET_ROUTE + "\", " + CONNECTIONS
            + ", \"authorizerPolicy\": \"execute-api:Invoke\"}";

    /** What a mapping's execution role needs on its OnFailure destination as the file gives it. */
    private static final String DESTINATION_ROLE = """
            "onFailureDestinationRoleActions": {"s3": [
                {"action": "s3:PutObject", "arnFormats": ["arn:${Partition}:s3:::${BucketName}/${ObjectName}"]},
                {"action": "s3:ListBucket", "arnFormats": ["arn:${Partition}:s3:::${BucketName}"]}]}""";

    /** What {@link #DESTINATION_ROLE} is read as. */
    private static final List<IamAuthorizedActions.DestinationAction> BUCKET_WRITES = List.of(
            new IamAuthorizedActions.DestinationAction("s3:PutObject",
                    List.of("arn:${Partition}:s3:::${BucketName}/${ObjectName}")),
            new IamAuthorizedActions.DestinationAction("s3:ListBucket",
                    List.of("arn:${Partition}:s3:::${BucketName}")));

    /** What a mapping's execution role needs on its queue as the file gives it. */
    private static final String QUEUE_ROLE = """
            "eventSourceMappingRoleActions": {"sqs": ["sqs:ReceiveMessage", "sqs:DeleteMessage",
                                                      "sqs:GetQueueAttributes"]}""";

    /** What a mapping's execution role needs as the file gives it, for a fixture that needs it. */
    private static final String MAPPING_ROLE = QUEUE_ROLE + "," + DESTINATION_ROLE;

    /** The action an IAM authentication token needs as the file gives it, for a fixture that has to carry one. */
    private static final String AUTH_TOKENS = """
            "authTokens": {"elasticache": {"action": "elasticache:Connect",
                                           "contextKeys": {"replicationgroup": ["aws:SourceIp"]}}}""";

    /** What a call made with a bearer token needs as the file gives it, for a fixture that has to carry one. */
    private static final String BEARER_TOKENS = """
            "bearerTokens": {"bedrock": {"action": "bedrock:CallWithBearerToken",
                                         "conditionKey": "bedrock:BearerTokenType",
                                         "shortTerm": "SHORT_TERM", "longTerm": "LONG_TERM"}}""";

    /** What a package manager's reads are checked for as the file gives it, for a fixture that has to carry one. */
    private static final String PACKAGE_READ = """
            "read": [{"action": "codeartifact:ReadFromRepository", "resourceType": "repository"}]""";
    private static final String PACKAGE_PUBLISH = """
            "publish": [{"action": "codeartifact:PublishPackageVersion", "resourceType": "package"}]""";
    private static final String PACKAGE_FORMAT_PUBLISH = """
            "formatPublish": {
              "maven": [{"action": "codeartifact:PutPackageMetadata", "resourceType": "package"}],
              "nuget": [{"action": "codeartifact:ReadFromRepository", "resourceType": "repository"}]}""";
    private static final String PACKAGE_TAG_CHANGE = """
            "tagChange": {"npm": [{"action": "codeartifact:PutPackageMetadata", "resourceType": "package"}]}""";
    private static final String PACKAGE_ENDPOINTS = "\"packageEndpoints\": {\"codeartifact\": {" + PACKAGE_READ + ", "
            + PACKAGE_PUBLISH + ", " + PACKAGE_FORMAT_PUBLISH + ", " + PACKAGE_TAG_CHANGE + "}}";

    /** What a Step Functions task needs as the file gives it, for a fixture that has to carry it. */
    private static final String STEP_FUNCTIONS_TASKS = """
            "stepFunctionsTasks": {
              "calls": {"elasticmapreduce:modifyInstanceFleetByName": ["elasticmapreduce:ListInstanceFleets",
                                                                       "elasticmapreduce:ModifyInstanceFleet"]},
              "direct": {"lambda:function": ["lambda:Invoke"]},
              "http": {"resource": "http:invoke", "checks": [
                {"action": "states:InvokeHTTPEndpoint", "type": "statemachine",
                 "keys": {"states:HTTPEndpoint": "ApiEndpoint"}},
                {"action": "events:RetrieveConnectionCredentials", "type": "connection"}]},
              "assumedRole": {"action": "sts:AssumeRole",
                              "keys": {"sts:ExternalId": {"namespace": "states", "type": "statemachine"}}},
              "sync": {"sagemaker:CreateTrainingJob": {"poll": ["sagemaker:DescribeTrainingJob"],
                                                       "cancel": ["sagemaker:StopTrainingJob"], "events": []}},
              "distributedMap": {"running": [{"action": "states:StartExecution", "type": "statemachine"}]}}""";

    /** What a scraper's managed Kafka exporter needs and the clusters refusing its actions, as the file gives them. */
    private static final String SCRAPER_EXPORTER = """
            "exporterGrants": {"kafkaConfiguration": [
              {"action": "kafka-cluster:Connect", "type": "cluster", "member": "clusterArn",
               "arnFormat": "arn:${Partition}:kafka:${Region}:${Account}:cluster/${ClusterName}/${ClusterUuid}"},
              {"action": "kafka-cluster:DescribeTopic", "type": "topic", "member": "topicFilter", "name": "TopicName",
               "arnFormat": "%s"}]},
            "credentialOperations": {"redshift-data": {"ExecuteStatement": [
                {"members": ["ClusterIdentifier"], "operation": "redshift:GetClusterCredentialsWithIAM"}]}},
            "clusterPolicyRefusals": {"kafka": [
                {"shape": "ClusterType", "value": "SERVERLESS", "namespace": "kafka-cluster"}]}""".formatted(
            "arn:${Partition}:kafka:${Region}:${Account}:topic/${ClusterName}/${ClusterUuid}/${TopicName}");

    /** A request a service makes to AWS KMS as itself, for a fixture that has to carry one. */
    private static final String SERVICE_KEY_USES = """
            "serviceKeyUses": {"aps": [{"action": "kms:Decrypt", "type": "key", "of": "workspace",
                "request": {"EncryptionContext": {"aws:aps:arn": "${Arn}"}}}]}""";

    /** A request a service makes as the caller, for a fixture that has to carry one. */
    private static final String RUN_GET = "{\"action\": \"s3:GetObject\", \"arnFormats\": [\"arn:aws:s3:::b/k\"], "
            + "\"endpoint\": \"dynamodb\"}";

    /** What a service checks again of its caller while an operation runs, for a fixture that has to carry it. */
    private static final String RUN_CHECKS = """
            "callerRunChecks": {"dynamodb": {"StartBulkPutItems": [
                {"held": "kms", "failureCode": "KmsAccessDeniedException"}]}},
            "resourcePolicyActions": {"bedrock": {"guardrail": ["bedrock:ApplyGuardrail"]}},
            "brokerActions": {"iot": {"CONNECT": {"action": "iot:Connect", "resource": "client/${ClientId}"},
                "PUBLISH": {"action": "iot:Publish", "resource": "topic/${TopicName}"},
                "RETAIN": {"action": "iot:RetainPublish", "resource": "topic/${TopicName}"},
                "SUBSCRIBE": {"action": "iot:Subscribe", "resource": "topicfilter/${TopicFilter}"},
                "delivery": {"action": "iot:Receive", "resource": "topic/${TopicName}"}}},
            "graphqlInvocation": {"action": "appsync:GraphQL"},
            "clientActions": {"lambda": {"webFunctionEndpoint": "lambda:InvokeWebFunctionEndpoint"}}""";

    /** What a service asks of others as an operation's caller, for a fixture that has to carry it. */
    private static final String CALLER_REQUESTS = """
            "callerRequests": {"dynamodb": {"ImportTable": {"s3": [
                {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}}""";

    /** What a property of a CloudFormation resource type puts into force, for a fixture that has to carry it. */
    private static final String STACK_PROPERTIES = """
            "stackProperties": {"AWS::DynamoDB::Table": {
                "KinesisStreamSpecification": "dynamodb:EnableKinesisStreamingDestination"}}""";

    /** The principal a service calls another Region as from an opt-in one, for a fixture that has to carry one. */
    private static final String REGIONAL_PRINCIPALS = """
            "regionalServicePrincipals": {"aps": {"af-south-1": "af-south-1.aps.amazonaws.com"}},
            "optInServicePrincipals": {"redshift": {"s3": {"af-south-1": "redshift.af-south-1.amazonaws.com"}}},
            "guideRoleGrants": {"redshift": [{"page": "https://docs/kinesis", "grants": {"kinesis": [{"type": "stream",
                "arnFormats": ["arn:${Partition}:kinesis:${Region}:${Account}:stream/${StreamName}"],
                "actions": ["kinesis:GetRecords"]}]}}]},
            "integrationGrants": {"dsql": [{"actions": ["dsql:DbConnectAdmin"], "user": "admin"}]},
            "secretReaders": {"dms": [{"page": "https://docs/dms", "grants": {"secretsmanager": [{"type": "Secret",
                "arnFormats": ["arn:${Partition}:secretsmanager:${Region}:${Account}:secret:${SecretId}"],
                "actions": ["secretsmanager:GetSecretValue"]}]}}]},
            "scheduledActionTargets": {"redshift-serverless": {"principal": "scheduler.redshift.amazonaws.com",
                "targets": {"createSnapshot": "CreateSnapshot"}}},
            "sharingPolicyActions": {"redshift-serverless": ["redshift-serverless:RestoreFromSnapshot"]},
            "resourceGrants": {"quicksight": [{"type": "dashboard",
                "arnFormats": ["arn:${Partition}:quicksight:${Region}:${Account}:dashboard/${ResourceId}"],
                "actions": ["quicksight:DescribeDashboard"]}]}""";

    @Test
    void theVendoredFileMustGiveTheNamesClientsSignUnderThatAreNoNamespace() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},"""
                + RUN_CHECKS
                + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES + "," + URL_INVOCATION
                + "," + API_INVOCATION + "," + MAPPING_ROLE + "," + AUTH_TOKENS + "," + BEARER_TOKENS + ","
                + PACKAGE_ENDPOINTS
                + "," + STEP_FUNCTIONS_TASKS
                + "," + SCRAPER_EXPORTER + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES;
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(actions + "}")));
        assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.vendored(json(actions + ", \"scopeNamespaces\": {}}")));
        assertEquals(Map.of("iotdata", "iot"), IamAuthorizedActions.vendored(
                json(actions + ", \"scopeNamespaces\": {\"iotdata\": \"iot\"}}")).scopeNamespaces());
    }

    @Test
    void theVendoredFileMustGiveWhatInvokingAFunctionUrlNeeds() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + RUN_CHECKS + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES
                + "," + API_INVOCATION + "," + MAPPING_ROLE + "," + AUTH_TOKENS
                + "," + BEARER_TOKENS + "," + PACKAGE_ENDPOINTS + "," + STEP_FUNCTIONS_TASKS
                + "," + SCRAPER_EXPORTER + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES;
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(actions + "}")));
        assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.vendored(json(actions + ", \"functionUrlInvocation\": {}}")));
        assertEquals(List.of(
                new IamAuthorizedActions.UrlInvocationAction("lambda:InvokeFunctionUrl",
                        Map.of("lambda:FunctionUrlAuthType", new IamAuthorizedActions.UrlKey("AuthType", null))),
                new IamAuthorizedActions.UrlInvocationAction("lambda:InvokeFunction",
                        Map.of("lambda:InvokedViaFunctionUrl", new IamAuthorizedActions.UrlKey(null, "true")))),
                IamAuthorizedActions.vendored(json(actions + "," + URL_INVOCATION + "}")).functionUrlInvocation());
    }

    @Test
    void theVendoredFileMustGiveWhatCallingAnApiUnderIamAuthorizationNeeds() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + RUN_CHECKS + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES
                + "," + URL_INVOCATION + "," + MAPPING_ROLE + ","
                + AUTH_TOKENS + "," + BEARER_TOKENS + "," + PACKAGE_ENDPOINTS + "," + STEP_FUNCTIONS_TASKS
                + "," + SCRAPER_EXPORTER + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES;
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(actions + "}")));
        assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.vendored(json(actions + ", \"executeApiInvocation\": {}}")));
        assertEquals(new IamAuthorizedActions.ExecuteApiInvocation("execute-api:Invoke", WEB_SOCKET_ROUTE,
                        "execute-api:Invoke",
                        new IamAuthorizedActions.ConnectionsAccess("execute-api:ManageConnections", REST_FORMAT)),
                IamAuthorizedActions.vendored(json(actions + "," + API_INVOCATION + "}")).executeApiInvocation());
    }

    @Test
    void anApiInvocationIsOneActionWithTheArnFormatOfAWebSocketRouteAndAnAuthorizersActionInItsNamespace()
            throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}, "executeApiInvocation": %s}""";
        String authorizer = ", " + CONNECTIONS + ", \"authorizerPolicy\": \"execute-api:Invoke\"}";
        String route = ", \"webSocketRoute\": \"" + WEB_SOCKET_ROUTE + "\"" + authorizer;
        String invoke = "{\"action\": \"execute-api:Invoke\", \"webSocketRoute\": \"" + WEB_SOCKET_ROUTE + "\", "
                + CONNECTIONS;
        String authorized = "{\"action\": \"execute-api:Invoke\", \"webSocketRoute\": \"" + WEB_SOCKET_ROUTE + "\", "
                + "\"authorizerPolicy\": \"execute-api:Invoke\"";
        for (String malformed : List.of("{\"action\": \"Invoke\"" + route, "{\"action\": \"execute-api:\"" + route,
                "{\"action\": \"execute-api:Invoke\", \"keys\": {}" + route,
                "{\"actions\": [\"execute-api:Invoke\"]" + route, "[\"execute-api:Invoke\"]",
                "{\"action\": \"execute-api:Invoke\"" + authorizer,
                "{\"action\": \"execute-api:Invoke\", \"webSocketRoute\": \""
                        + WEB_SOCKET_ROUTE.replace("execute-api", "apigateway") + "\"" + authorizer,
                "{\"action\": \"execute-api:Invoke\", \"webSocketRoute\": \""
                        + WEB_SOCKET_ROUTE.replace("${Partition}", "aws") + "\"" + authorizer,
                "{\"action\": \"execute-api:Invoke\", \"webSocketRoute\": \""
                        + WEB_SOCKET_ROUTE.replace("${RouteKey}", "{route-key}") + "\"" + authorizer,
                "{\"action\": \"execute-api:Invoke\", \"webSocketRoute\": [\"" + WEB_SOCKET_ROUTE + "\"]" + authorizer,
                // The action of a Lambda authorizer's policy: missing, no action, or of another namespace.
                invoke + "}", invoke + ", \"authorizerPolicy\": \"Invoke\"}",
                invoke + ", \"authorizerPolicy\": \"apigateway:Invoke\"}",
                invoke + ", \"authorizerPolicy\": [\"execute-api:Invoke\"]}",
                // The @connections API's action and format: missing, of another namespace, or not both.
                authorized + "}",
                authorized + ", \"connections\": {\"action\": \"apigateway:ManageConnections\", \"resource\": \""
                        + REST_FORMAT + "\"}}",
                authorized + ", \"connections\": {\"action\": \"execute-api:ManageConnections\", \"resource\": \""
                        + REST_FORMAT.replace("execute-api", "apigateway") + "\"}}",
                authorized + ", \"connections\": {\"action\": \"execute-api:ManageConnections\"}}",
                authorized + ", \"connections\": [\"execute-api:ManageConnections\", \"" + REST_FORMAT + "\"]}")) {
            assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.parse(json(actions.formatted(malformed))), malformed);
        }
        assertNull(IamAuthorizedActions.parse(json(actions.formatted("{}"))).executeApiInvocation());
    }

    /** The developer guide's action for invoking an API, which its permissions model says a caller's policies hold. */
    @Test
    void theShippedFileChecksACallUnderIamAuthorizationForInvoke() {
        assertEquals("execute-api:Invoke", IamAuthorizedActions.executeApiInvocation());
    }

    /** The developer guide's ARN format of a WebSocket route, in the Service Reference's form. */
    @Test
    void theShippedFileGivesAWebSocketRouteTheGuidesArnFormat() {
        assertEquals(WEB_SOCKET_ROUTE, IamAuthorizedActions.executeApiWebSocketRoute());
    }

    /** The developer guide's action of a Lambda authorizer's returned policy: its statement's verb, {@code invoke}. */
    @Test
    void theShippedFileChecksALambdaAuthorizersPolicyForInvoke() {
        assertEquals("execute-api:Invoke", IamAuthorizedActions.executeApiAuthorizerPolicy());
    }

    /** The developer guide's action controlling the {@code @connections} API, on the reference's REST format. */
    @Test
    void theShippedFileChecksTheConnectionsApiForManageConnectionsOnTheRestFormat() {
        assertEquals(new IamAuthorizedActions.ConnectionsAccess("execute-api:ManageConnections", REST_FORMAT),
                IamAuthorizedActions.executeApiConnections());
    }

    @Test
    void theVendoredFileMustGiveWhatAMappingsExecutionRoleNeeds() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + RUN_CHECKS + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES
                + "," + URL_INVOCATION + "," + API_INVOCATION + ","
                + AUTH_TOKENS + "," + BEARER_TOKENS + "," + PACKAGE_ENDPOINTS + "," + STEP_FUNCTIONS_TASKS
                + "," + SCRAPER_EXPORTER + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES;
        for (String incomplete : List.of(DESTINATION_ROLE, DESTINATION_ROLE + ", \"eventSourceMappingRoleActions\": {}",
                QUEUE_ROLE, QUEUE_ROLE + ", \"onFailureDestinationRoleActions\": {}")) {
            assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.vendored(json(actions + "," + incomplete + "}")), incomplete);
        }
        IamAuthorizedActions.Table table = IamAuthorizedActions.vendored(json(actions + "," + MAPPING_ROLE + "}"));
        assertEquals(Map.of("sqs", List.of("sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:GetQueueAttributes")),
                table.eventSourceMappingRoleActions());
        assertEquals(Map.of("s3", BUCKET_WRITES), table.onFailureDestinationRoleActions());
    }

    @Test
    void aRedshiftChainIsTheOneItsGuidesAllow() {
        assertEquals(new IamAuthorizedActions.RoleChain("sts:AssumeRole", 10, true, true),
                IamAuthorizedActions.roleChain("redshift"));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.roleChain("sqs"));
    }

    @Test
    void aMalformedRoleChainIsRefused() throws IOException {
        String base = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}, "roleChains": {"redshift": """;
        String chain = "{\"action\": \"sts:AssumeRole\", \"maximum\": 10, \"attachedInAccount\": true, "
                + "\"assumedInPartition\": true}";
        assertEquals(10, IamAuthorizedActions.parse(json(base + chain + "}}")).roleChains().get("redshift").maximum());
        for (String broken : List.of("\"sts:AssumeRole\"", chain.replace("sts:", ""), chain.replace("10", "0"),
                chain.replace("10", "\"10\""), chain.replace("\"attachedInAccount\": true", "\"other\": true"),
                chain.replace("\"assumedInPartition\": true", "\"assumedInPartition\": \"yes\""))) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(base + broken + "}}")),
                    broken);
        }
    }

    // Catches: a table without what a scraper's managed exporter needs loaded, which would let every exporter read
    // whatever its filters select, or every serverless cluster keep a policy with kafka-cluster actions.
    @Test
    void theVendoredFileMustGiveWhatAScrapersExporterNeeds() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + RUN_CHECKS + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES
                + "," + URL_INVOCATION + "," + API_INVOCATION + ","
                + MAPPING_ROLE + "," + AUTH_TOKENS + "," + BEARER_TOKENS + "," + PACKAGE_ENDPOINTS + ","
                + STEP_FUNCTIONS_TASKS + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES;
        String grants = SCRAPER_EXPORTER.substring(0, SCRAPER_EXPORTER.indexOf(",\n\"clusterPolicyRefusals\""));
        String refusals = SCRAPER_EXPORTER.substring(SCRAPER_EXPORTER.indexOf("\"clusterPolicyRefusals\""));
        for (String incomplete : List.of(grants, refusals, grants + ", \"clusterPolicyRefusals\": {}",
                refusals + ", \"exporterGrants\": {}")) {
            assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.vendored(json(actions + "," + incomplete + "}")), incomplete);
        }
        IamAuthorizedActions.Table table = IamAuthorizedActions.vendored(json(actions + "," + SCRAPER_EXPORTER + "}"));
        assertEquals(2, table.exporterGrants().get("kafkaConfiguration").size());
        assertEquals(List.of(new IamAuthorizedActions.ClusterPolicyRefusal("ClusterType", "SERVERLESS",
                "kafka-cluster")), table.clusterPolicyRefusals().get("kafka"));
    }

    /**
     * The vendored file gives what a resource's policy may allow and what a broker checks, as the Bedrock and IoT
     * guides and botocore's Signer model do, and a file without either, or with a broker's check missing or on no
     * resource of one variable, is not loaded.
     */
    @Test
    void aResourcesPolicyActionsAndABrokersChecksAreRequiredWhole() {
        assertEquals(List.of("bedrock:ApplyGuardrail", "bedrock:GetGuardrail"),
                IamAuthorizedActions.resourcePolicyActions("bedrock", "guardrail"));
        assertEquals(List.of("bedrock:ApplyGuardrail"),
                IamAuthorizedActions.resourcePolicyActions("bedrock", "guardrail-profile"));
        assertEquals(List.of("signer:StartSigningJob", "signer:SignPayload", "signer:GetSigningProfile",
                "signer:RevokeSignature"), IamAuthorizedActions.resourcePolicyActions("signer", "signing-profile"));
        assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.resourcePolicyActions("signer", "signing-job"));
        IamAuthorizedActions.BrokerAction retained = IamAuthorizedActions.brokerAction("iot", BrokerCheck.RETAIN);
        assertEquals("iot:RetainPublish", retained.action());
        assertEquals("topic/a/b", retained.on("a/b"));
        assertEquals("topicfilter/a/#", IamAuthorizedActions.brokerAction("iot", BrokerCheck.SUBSCRIBE).on("a/#"));
        assertEquals("appsync:GraphQL", IamAuthorizedActions.graphqlAction());
        assertEquals("lambda:InvokeWebFunctionEndpoint",
                IamAuthorizedActions.clientAction("lambda", "webFunctionEndpoint"));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.clientAction("lambda", "function"));

        for (String broken : List.of("\"resourcePolicyActions\": {\"bedrock\": {\"guardrail\": []}}",
                "\"resourcePolicyActions\": {\"bedrock\": {\"guardrail\": [\"s3:GetObject\"]}}",
                "\"graphqlInvocation\": {\"action\": \"GraphQL\"}}",
                "\"clientActions\": {\"lambda\": {\"webFunctionEndpoint\": \"s3:GetObject\"}}}",
                "\"brokerActions\": {\"iot\": {\"CONNECT\": {\"action\": \"iot:Connect\", "
                        + "\"resource\": \"client/${ClientId}\"}}}",
                RUN_CHECKS.substring(RUN_CHECKS.indexOf("\"brokerActions\"")).replace("client/${ClientId}", "*"))) {
            assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.parse(json("{" + broken + "}")), broken);
        }
    }

    // Catches: a table without the Regional service principals loaded, which would decide AMP's alert manager in an
    // opt-in Region as aps.amazonaws.com on a topic in another Region.
    @Test
    void theVendoredFileMustGiveTheRegionalServicePrincipals() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + RUN_CHECKS + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES
                + "," + URL_INVOCATION + "," + API_INVOCATION + ","
                + MAPPING_ROLE + "," + AUTH_TOKENS + "," + BEARER_TOKENS + "," + PACKAGE_ENDPOINTS + ","
                + STEP_FUNCTIONS_TASKS + "," + SCRAPER_EXPORTER;
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(actions + "}")));
        assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.vendored(json(actions + ", \"regionalServicePrincipals\": {}}")));
        assertEquals(Map.of("aps", Map.of("af-south-1", "af-south-1.aps.amazonaws.com")), IamAuthorizedActions.vendored(
                json(actions + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES + "}")).regionalServicePrincipals());
    }

    @Test
    void theVendoredFileMustGiveTheOptInServicePrincipals() throws IOException {
        String complete = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + RUN_CHECKS + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES
                + "," + URL_INVOCATION + "," + API_INVOCATION + ","
                + MAPPING_ROLE + "," + AUTH_TOKENS + "," + BEARER_TOKENS + "," + PACKAGE_ENDPOINTS + ","
                + STEP_FUNCTIONS_TASKS + "," + SCRAPER_EXPORTER
                + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES + "}";
        assertEquals(Map.of("redshift", Map.of("s3", Map.of("af-south-1", "redshift.af-south-1.amazonaws.com"))),
                IamAuthorizedActions.vendored(json(complete)).optInServicePrincipals());
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(
                json(complete.replace("optInServicePrincipals", "optInServicePrincipalsGone"))));
        assertEquals(List.of("kinesis:GetRecords"), IamAuthorizedActions.vendored(json(complete)).guideRoleGrants()
                .get("redshift").getFirst().grants().get("kinesis").getFirst().actions());
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(
                json(complete.replace("guideRoleGrants", "guideRoleGrantsGone"))));
        assertEquals(new IntegrationGrant(List.of("dsql:DbConnectAdmin"), false, "admin", false), IamAuthorizedActions
                .vendored(json(complete)).integrationGrants().get("dsql").getFirst());
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(
                json(complete.replace("integrationGrants", "integrationGrantsGone"))));
        assertEquals(List.of("secretsmanager:GetSecretValue"), IamAuthorizedActions.vendored(json(complete))
                .secretReaders().get("dms").getFirst().grants().get("secretsmanager").getFirst().actions());
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(
                json(complete.replace("secretReaders", "secretReadersGone"))));
        assertEquals("CreateSnapshot", IamAuthorizedActions.vendored(json(complete)).scheduledActionTargets()
                .get("redshift-serverless").operation());
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(
                json(complete.replace("scheduledActionTargets", "scheduledActionTargetsGone"))));
        assertEquals(List.of("redshift-serverless:RestoreFromSnapshot"), IamAuthorizedActions.vendored(json(complete))
                .sharingPolicyActions().get("redshift-serverless"));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(
                json(complete.replace("sharingPolicyActions", "sharingPolicyActionsGone"))));
        assertEquals(List.of("quicksight:DescribeDashboard"), IamAuthorizedActions.vendored(json(complete))
                .resourceGrants().get("quicksight").getFirst().actions());
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(
                json(complete.replace("resourceGrants", "resourceGrantsGone"))));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(
                json(complete.replace("[\"quicksight:DescribeDashboard\"]", "[\"glue:GetTable\"]"))));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(
                json(complete.replace("[\"redshift-serverless:RestoreFromSnapshot\"]", "[\"redshift:Restore\"]"))));
        for (String broken : List.of(complete.replace("\"CreateSnapshot\"", "\"DeleteSnapshot\""),
                complete.replace("\"scheduler.redshift.amazonaws.com\"", "\"scheduler\""))) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(broken)));
        }
        String reader = complete.substring(complete.indexOf("{\"page\": \"https://docs/dms\""),
                complete.indexOf("]}}]}", complete.indexOf("https://docs/dms")) + 3);
        String twoReaders = complete.replace(reader, reader + ", " + reader.replace("docs/dms", "docs/other"));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(twoReaders)));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(
                json(complete.replace("[\"dsql:DbConnectAdmin\"]", "[\"s3:GetObject\"]"))));
        String grants = "\"grants\": {\"kinesis\"";
        String anywhere = "\"anywhere\": {\"kinesis\": [\"kinesis:ListStreams\"]}, ";
        assertEquals(Map.of("kinesis", List.of("kinesis:ListStreams")), IamAuthorizedActions.vendored(
                json(complete.replace(grants, anywhere + grants))).guideRoleGrants().get("redshift").getFirst()
                .anywhere());
        for (String broken : List.of(complete.replace(grants, anywhere.replace("\"kinesis:ListStreams\"", "") + grants),
                complete.replace(grants, anywhere.replace("kinesis:List", "s3:List") + grants),
                complete.replace("https://docs/kinesis", ""),
                complete.replace("\"page\": \"https://docs/kinesis\", \"grants\"",
                        "\"page\": \"https://docs/kinesis\", \"grants\": {}, \"other\""))) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(broken)));
        }
    }

    @Test
    void aRoleRedshiftReadsAStreamOrATopicWithNeedsWhatItsGuideGivesIt() {
        String stream = "arn:aws-cn:kinesis:cn-north-1:000000000000:stream/events";
        assertEquals(List.of(new Permission("kinesis:DescribeStreamSummary", stream),
                new Permission("kinesis:GetShardIterator", stream), new Permission("kinesis:GetRecords", stream),
                new Permission("kinesis:ListShards", stream), new Permission("kinesis:DescribeStream", stream),
                new Permission("kinesis:ListStreams", "*")),
                IamAuthorizedActions.guideRolePermissions("redshift", "kinesis", List.of(stream)));
        String cluster = "arn:aws:kafka:us-east-1:000000000000:cluster/orders/abc-123";
        String topic = "arn:aws:kafka:us-east-1:000000000000:topic/orders/abc-123/orders";
        String group = "arn:aws:kafka:us-east-1:000000000000:group/orders/abc-123/g";
        assertEquals(List.of(new Permission("kafka-cluster:Connect", cluster),
                new Permission("kafka-cluster:ReadData", topic), new Permission("kafka-cluster:DescribeTopic", topic),
                new Permission("kafka-cluster:AlterGroup", group),
                new Permission("kafka-cluster:DescribeGroup", group)),
                IamAuthorizedActions.guideRolePermissions("redshift", "kafka-cluster",
                        List.of(cluster, topic, group)));
    }

    /**
     * A service reading a secret needs what its guide gives the role or caller it reads the secret as: the AWS DMS user
     * guide secretsmanager:GetSecretValue on the secret (and kms:Decrypt on its key, on another service's resource),
     * the Amazon Redshift database developer guide the list and read actions of a federated query's role, and the
     * Amazon Redshift management guide secretsmanager:GetSecretValue for a caller of the Data API.
     */
    @Test
    void aServiceReadingASecretNeedsWhatItsGuideGivesTheRoleOrCallerItReadsTheSecretAs() {
        String secret = "arn:aws-cn:secretsmanager:cn-north-1:000000000000:secret:db-AbCdEf";
        assertEquals(List.of(new Permission("secretsmanager:GetSecretValue", secret)),
                IamAuthorizedActions.secretReaderPermissions("dms", secret));
        assertEquals(List.of(new Permission("secretsmanager:GetSecretValue", secret)),
                IamAuthorizedActions.secretReaderPermissions("redshift-data", secret));
        assertEquals(List.of(new Permission("secretsmanager:GetResourcePolicy", secret),
                new Permission("secretsmanager:GetSecretValue", secret),
                new Permission("secretsmanager:DescribeSecret", secret),
                new Permission("secretsmanager:ListSecretVersionIds", secret),
                new Permission("secretsmanager:GetRandomPassword", "*"),
                new Permission("secretsmanager:ListSecrets", "*")),
                IamAuthorizedActions.secretReaderPermissions("redshift", secret));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.secretReaderPermissions("glue", secret));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.secretReaderPermissions("dms",
                "arn:aws:ssm:us-east-1:000000000000:parameter/db"));
    }

    /**
     * A scheduled action runs the operation its target member names as the role it names, which the scheduler botocore
     * documents assumes: "This IAM role must allow the Amazon Redshift scheduler (Principal
     * scheduler.redshift.amazonaws.com) to assume permissions on your behalf."
     */
    @Test
    void aScheduledActionRunsTheOperationOfItsTargetAsTheRoleTheSchedulerBotocoreDocumentsAssumes() {
        IamAuthorizedActions.ScheduledActionTarget redshift = IamAuthorizedActions.scheduledActionTarget("redshift");
        assertEquals("scheduler.redshift.amazonaws.com", redshift.principal());
        assertEquals("PauseCluster", redshift.operation("PauseCluster"));
        assertEquals("ResumeCluster", redshift.operation("ResumeCluster"));
        assertThrows(IllegalStateException.class, redshift::operation);
        assertThrows(IllegalStateException.class, () -> redshift.operation("DeleteCluster"));
        IamAuthorizedActions.ScheduledActionTarget serverless =
                IamAuthorizedActions.scheduledActionTarget("redshift-serverless");
        assertEquals("scheduler.redshift.amazonaws.com", serverless.principal());
        assertEquals("CreateSnapshot", serverless.operation());
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.scheduledActionTarget("glue"));
    }

    /**
     * A resource policy shares a snapshot by what botocore's example of a share allows: "the following policy grants a
     * user authorization to restore a snapshot".
     */
    @Test
    void aPolicySharesAResourceByTheActionBotocoresExampleOfAShareAllows() {
        assertEquals("redshift-serverless:RestoreFromSnapshot",
                IamAuthorizedActions.sharingPolicyAction("redshift-serverless"));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.sharingPolicyAction("glue"));
    }

    /**
     * A dashboard's own permissions grant a user what the Amazon Quick Sight developer guide's example of
     * UpdateDashboardPermissions does: quicksight:DescribeDashboard, QueryDashboard and ListDashboardVersions.
     */
    @Test
    void aResourcesOwnPermissionsGrantWhatTheGuidesExampleOfGrantingThemGives() {
        assertEquals(List.of("quicksight:DescribeDashboard", "quicksight:QueryDashboard",
                        "quicksight:ListDashboardVersions"),
                IamAuthorizedActions.resourceGrantActions("arn:aws:quicksight:us-east-1:000000000000:dashboard/one"));
        for (String ungranted : List.of("arn:aws:quicksight:us-east-1:000000000000:user/default/reader",
                "arn:aws:glue:us-east-1:000000000000:table/db/one")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.resourceGrantActions(ungranted));
        }
    }

    @Test
    void aResourceNoRoleOfTheGuideIsForIsRefusedRatherThanLeftUnchecked() {
        for (List<String> resources : List.of(List.<String>of(), List.of("arn:aws:sqs:us-east-1:000000000000:q"))) {
            assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.guideRolePermissions("redshift", "kinesis", resources));
        }
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.guideRolePermissions("ses", "kinesis",
                List.of("arn:aws:kinesis:us-east-1:000000000000:stream/events")));
    }

    @Test
    void theVendoredFileMustGiveTheRequestsAServiceMakesToKmsAsItself() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + RUN_CHECKS + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES
                + "," + URL_INVOCATION + "," + API_INVOCATION + ","
                + MAPPING_ROLE + "," + AUTH_TOKENS + "," + BEARER_TOKENS + "," + PACKAGE_ENDPOINTS + ","
                + STEP_FUNCTIONS_TASKS + "," + SCRAPER_EXPORTER + "," + REGIONAL_PRINCIPALS;
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(actions + "}")));
        assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.vendored(json(actions + ", \"serviceKeyUses\": {}}")));
        for (String malformed : List.of(
                "{\"action\": \"Decrypt\", \"type\": \"key\", \"of\": \"workspace\", "
                        + "\"request\": {\"EncryptionContext\": {\"aws:aps:arn\": \"${Arn}\"}}}",
                "{\"action\": \"kms:Decrypt\", \"type\": \"\", \"of\": \"workspace\", "
                        + "\"request\": {\"EncryptionContext\": {\"aws:aps:arn\": \"${Arn}\"}}}",
                "{\"action\": \"kms:Decrypt\", \"type\": \"key\", \"of\": \"\", "
                        + "\"request\": {\"EncryptionContext\": {\"aws:aps:arn\": \"${Arn}\"}}}",
                "{\"action\": \"kms:Decrypt\", \"type\": \"key\", \"of\": \"workspace\", "
                        + "\"request\": {\"EncryptionAlgorithm\": \"SYMMETRIC_DEFAULT\"}}",
                // The ARN's placeholder in a member's name, which is never filled, and beside another placeholder.
                "{\"action\": \"kms:Decrypt\", \"type\": \"key\", \"of\": \"workspace\", "
                        + "\"request\": {\"EncryptionContext\": {\"${Arn}\": \"x\"}}}",
                "{\"action\": \"kms:Decrypt\", \"type\": \"key\", \"of\": \"workspace\", "
                        + "\"request\": {\"EncryptionContext\": {\"k\": \"${Arn}\", \"j\": \"${Region}\"}}}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(
                    json(actions + ", \"serviceKeyUses\": {\"aps\": [" + malformed + "]}}")), malformed);
        }
        // A service with no request would leave every one of its resources undecided.
        assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.vendored(json(actions + ", \"serviceKeyUses\": {\"aps\": []}}")));
        List<IamAuthorizedActions.ServiceKeyUse> uses = IamAuthorizedActions.vendored(
                json(actions + "," + SERVICE_KEY_USES + "}")).serviceKeyUses().get("aps");
        assertEquals(List.of("kms:Decrypt"), uses.stream().map(IamAuthorizedActions.ServiceKeyUse::action).toList());
        assertEquals("arn:aws:aps:us-east-1:111122223333:workspace/ws-1", uses.get(0)
                .requestFor("arn:aws:aps:us-east-1:111122223333:workspace/ws-1")
                .path("EncryptionContext").path("aws:aps:arn").asString());
    }

    @Test
    void aMappingsExecutionRoleNeedsActionsOfItsOwnNamespaceEachOnce() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}, "eventSourceMappingRoleActions": %s}""";
        for (String malformed : List.of("[\"sqs:ReceiveMessage\"]", "{\"sqs\": []}",
                "{\"sqs\": \"sqs:ReceiveMessage\"}", "{\"sqs\": [\"sns:Publish\"]}", "{\"sqs\": [\"sqs:\"]}",
                "{\"sqs\": [\"sqs:ReceiveMessage\", \"sqs:ReceiveMessage\"]}")) {
            assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.parse(json(actions.formatted(malformed))), malformed);
        }
        assertEquals(Map.of(),
                IamAuthorizedActions.parse(json(actions.formatted("{}"))).eventSourceMappingRoleActions());
    }

    @Test
    void anOnFailureDestinationNeedsActionsOfItsOwnNamespaceEachOnceWithItsTypes() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}, "onFailureDestinationRoleActions": %s}""";
        String put = "{\"action\": \"s3:PutObject\", \"arnFormats\": [\"arn:aws:s3:::b/k\"]}";
        for (String malformed : List.of("[" + put + "]", "{\"s3\": []}", "{\"s3\": [\"s3:PutObject\"]}",
                "{\"sqs\": [" + put + "]}", "{\"s3\": [" + put + ", " + put + "]}",
                "{\"s3\": [{\"action\": \"s3:PutObject\"}]}",
                "{\"s3\": [{\"action\": \"s3:PutObject\", \"arnFormats\": []}]}")) {
            assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.parse(json(actions.formatted(malformed))), malformed);
        }
        assertEquals(Map.of(),
                IamAuthorizedActions.parse(json(actions.formatted("{}"))).onFailureDestinationRoleActions());
    }

    /** The Lambda guide's list: "For an S3 destination: s3:PutObject and s3:ListBucket". */
    @Test
    void theShippedFileGivesWhatEachOnFailureDestinationNeeds() {
        List<IamAuthorizedActions.DestinationAction> s3 = IamAuthorizedActions.onFailureDestinationRoleActions("s3");
        assertEquals(List.of("s3:PutObject", "s3:ListBucket"),
                s3.stream().map(IamAuthorizedActions.DestinationAction::action).toList());
        assertTrue(s3.getFirst().describes("arn:aws:s3:::failures/aws/lambda/record"));
        assertFalse(s3.getFirst().describes("arn:aws:s3:::failures"));
        assertTrue(s3.getLast().describes("arn:aws:s3:::failures"));
        assertFalse(s3.getLast().describes("arn:aws:s3:::failures/aws/lambda/record"));
        assertEquals(List.of(new IamAuthorizedActions.DestinationAction("sqs:SendMessage",
                        List.of("arn:${Partition}:sqs:${Region}:${Account}:${QueueName}"))),
                IamAuthorizedActions.onFailureDestinationRoleActions("sqs"));
        assertEquals(List.of(), IamAuthorizedActions.onFailureDestinationRoleActions("events"));
    }

    @Test
    void theVendoredFileMustGiveTheRequestsAnOperationsServiceMakesAsItsCaller() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "scopeNamespaces": {"iotdata": "iot"},""" + URL_INVOCATION + "," + API_INVOCATION + ","
                + MAPPING_ROLE + "," + AUTH_TOKENS + "," + BEARER_TOKENS + "," + PACKAGE_ENDPOINTS + ","
                + STEP_FUNCTIONS_TASKS + "," + SCRAPER_EXPORTER + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES
                + "," + RUN_CHECKS + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES;
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(actions + "}")));
        assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.vendored(json(actions + ", \"callerRunRequests\": {}}")));
        String requests = "{\"dynamodb\": {\"StartBulkPutItems\": {\"InputS3Configuration\": [" + RUN_GET + "]}}}";
        assertEquals(Map.of("dynamodb", Map.of("StartBulkPutItems", Map.of("InputS3Configuration", List.of(
                        new IamAuthorizedActions.RunRequest("s3:GetObject", List.of("arn:aws:s3:::b/k"),
                                "dynamodb"))))),
                IamAuthorizedActions.vendored(json(actions + ", \"callerRunRequests\": " + requests + "}"))
                        .callerRunRequests());
    }

    @Test
    void aRequestAServiceMakesAsTheCallerIsAnActionOfAnotherNamespaceOnceWithItsTypes() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}, "callerRunRequests": %s}""";
        for (String malformed : List.of("[]", "{\"dynamodb\": []}", "{\"dynamodb\": {}}",
                "{\"dynamodb\": {\"StartBulkPutItems\": {}}}",
                "{\"dynamodb\": {\"StartBulkPutItems\": {\"InputS3Configuration\": " + RUN_GET + "}}}",
                runRequests(""), runRequests(RUN_GET + ", " + RUN_GET),
                runRequests("{\"action\": \"dynamodb:BulkPutItems\", \"arnFormats\": [\"arn:aws:s3:::b/k\"]}"),
                runRequests("{\"action\": \"GetObject\", \"arnFormats\": [\"arn:aws:s3:::b/k\"]}"),
                runRequests("{\"action\": \"s3:GetObject\"}"),
                runRequests("{\"action\": \"s3:GetObject\", \"arnFormats\": []}"),
                runRequests("{\"action\": \"s3:GetObject\", \"arnFormats\": [\"arn:aws:s3:::b/k\"]}"))) {
            assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.parse(json(actions.formatted(malformed))), malformed);
        }
        assertEquals(Map.of(), IamAuthorizedActions.parse(json(actions.formatted("{}"))).callerRunRequests());
    }

    /**
     * The bulk put items page's lists: "s3:ListBucket on the bucket and s3:GetObject on the input prefix", and
     * "s3:PutObject and s3:AbortMultipartUpload on the output prefix".
     */
    @Test
    void theShippedFileGivesWhatABulkPutItemsOperationReadsAndWritesAsItsCaller() {
        List<IamAuthorizedActions.RunRequest> input =
                IamAuthorizedActions.callerRunRequests("dynamodb", "StartBulkPutItems", "InputS3Configuration");
        assertEquals(List.of("s3:ListBucket", "s3:GetObject"),
                input.stream().map(IamAuthorizedActions.RunRequest::action).toList());
        assertTrue(input.getFirst().describes("arn:aws:s3:::input"));
        assertFalse(input.getFirst().describes("arn:aws:s3:::input/in/part-1.json"));
        assertTrue(input.getLast().describes("arn:aws:s3:::input/in/part-1.json"));
        assertFalse(input.getLast().describes("arn:aws:s3:::input"));
        List<IamAuthorizedActions.RunRequest> output =
                IamAuthorizedActions.callerRunRequests("dynamodb", "StartBulkPutItems", "OutputS3Configuration");
        assertEquals(List.of("s3:PutObject", "s3:AbortMultipartUpload"),
                output.stream().map(IamAuthorizedActions.RunRequest::action).toList());
        assertTrue(output.stream().allMatch(request -> request.describes("arn:aws:s3:::output/out/manifest.json")));
        assertTrue(output.stream().noneMatch(request -> request.describes("arn:aws:s3:::output")));
        assertEquals(List.of(), IamAuthorizedActions.callerRunRequests("dynamodb", "ImportTable", "S3BucketSource"));
    }

    @Test
    void theVendoredFileMustGiveTheRequestsAnOperationsServiceMakesToOthersAsItsCaller() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + URL_INVOCATION + "," + API_INVOCATION + ","
                + MAPPING_ROLE + "," + AUTH_TOKENS + "," + BEARER_TOKENS + "," + PACKAGE_ENDPOINTS + ","
                + STEP_FUNCTIONS_TASKS + "," + SCRAPER_EXPORTER + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES
                + "," + RUN_CHECKS + "," + STACK_PROPERTIES;
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(actions + "}")));
        assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.vendored(json(actions + ", \"callerRequests\": {}}")));
        String requests = "{\"dynamodb\": {\"ImportTable\": {\"s3\": [" + RUN_GET + "], \"logs\": ["
                + "{\"action\": \"logs:DescribeLogGroups\", \"arnFormats\": [], \"endpoint\": \"dynamodb\"}]}}}";
        assertEquals(Map.of("dynamodb", Map.of("ImportTable", List.of(
                        new IamAuthorizedActions.RunRequest("s3:GetObject", List.of("arn:aws:s3:::b/k"), "dynamodb"),
                        new IamAuthorizedActions.RunRequest("logs:DescribeLogGroups", List.of(), "dynamodb")))),
                IamAuthorizedActions.vendored(json(actions + ", \"callerRequests\": " + requests + "}"))
                        .callerRequests());
    }

    // Catches: a table without what a stack's properties put into force loaded, which would enable a stack's Kinesis
    // streaming destination with no service-linked role made, as a type the file records nothing for.
    @Test
    void theVendoredFileMustGiveWhatAStackPropertyPutsIntoForce() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + URL_INVOCATION + "," + API_INVOCATION + ","
                + MAPPING_ROLE + "," + AUTH_TOKENS + "," + BEARER_TOKENS + "," + PACKAGE_ENDPOINTS + ","
                + STEP_FUNCTIONS_TASKS + "," + SCRAPER_EXPORTER + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES
                + "," + RUN_CHECKS + "," + CALLER_REQUESTS;
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(actions + "}")));
        assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.vendored(json(actions + ", \"stackProperties\": {}}")));
        assertEquals(Map.of("AWS::DynamoDB::Table", Map.of("KinesisStreamSpecification",
                        "dynamodb:EnableKinesisStreamingDestination")),
                IamAuthorizedActions.vendored(json(actions + "," + STACK_PROPERTIES + "}")).stackProperties());
    }

    @Test
    void aRequestAServiceMakesOfAnotherAsTheCallerIsAnActionOfTheNamespaceItIsListedUnderOnce() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}, "callerRequests": %s}""";
        for (String malformed : List.of("[]", "{\"dynamodb\": []}", "{\"dynamodb\": {}}",
                "{\"dynamodb\": {\"ImportTable\": {}}}", "{\"dynamodb\": {\"ImportTable\": []}}",
                "{\"dynamodb\": {\"ImportTable\": {\"s3\": " + RUN_GET + "}}}",
                callerRequests("s3", ""), callerRequests("s3", RUN_GET + ", " + RUN_GET),
                callerRequests("dynamodb", "{\"action\": \"dynamodb:Scan\", \"arnFormats\": []}"),
                callerRequests("s3", "{\"action\": \"logs:CreateLogGroup\", \"arnFormats\": []}"),
                callerRequests("s3", "{\"action\": \"GetObject\", \"arnFormats\": [\"arn:aws:s3:::b/k\"]}"),
                callerRequests("s3", "{\"action\": \"s3:GetObject\"}"),
                callerRequests("s3", "{\"action\": \"s3:GetObject\", \"arnFormats\": [\"arn:aws:s3:::b/k\"]}"))) {
            assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.parse(json(actions.formatted(malformed))), malformed);
        }
        assertEquals(Map.of(), IamAuthorizedActions.parse(json(actions.formatted("{}"))).callerRequests());
    }

    private static String callerRequests(String space, String entries) {
        return "{\"dynamodb\": {\"ImportTable\": {\"" + space + "\": [" + entries + "]}}}";
    }

    /**
     * The import page's policy of a caller starting one: "s3:GetObject" and "s3:ListBucket" on the bucket and its
     * objects, and the CloudWatch Logs actions; the export page's "s3:AbortMultipartUpload, s3:PutObject, and
     * s3:PutObjectAcl".
     */
    @Test
    void theShippedFileGivesWhatAnImportReadsAndAnExportWritesAsItsCaller() {
        List<IamAuthorizedActions.RunRequest> importing =
                IamAuthorizedActions.callerRequests("dynamodb", "ImportTable");
        assertEquals(List.of("s3:GetObject", "s3:ListBucket"), importing.stream()
                .map(IamAuthorizedActions.RunRequest::action).filter(action -> action.startsWith("s3:")).toList());
        assertEquals(List.of("s3:GetObject"), importing.stream()
                .filter(request -> request.describes("arn:aws:s3:::source/in/part-1.json"))
                .map(IamAuthorizedActions.RunRequest::action).toList());
        assertEquals(List.of("s3:ListBucket"), importing.stream()
                .filter(request -> request.describes("arn:aws:s3:::source"))
                .map(IamAuthorizedActions.RunRequest::action).toList());
        IamAuthorizedActions.RunRequest describing = importing.stream()
                .filter(request -> request.action().equals("logs:DescribeLogGroups")).findFirst().orElseThrow();
        assertEquals(List.of(), describing.arnFormats());
        assertFalse(describing.describes("arn:aws:logs:us-east-1:111122223333:log-group:/aws-dynamodb/imports"));
        List<IamAuthorizedActions.RunRequest> exporting =
                IamAuthorizedActions.callerRequests("dynamodb", "ExportTableToPointInTime");
        assertEquals(List.of("s3:AbortMultipartUpload", "s3:PutObject", "s3:PutObjectAcl"),
                exporting.stream().map(IamAuthorizedActions.RunRequest::action).toList());
        assertTrue(exporting.stream().allMatch(request -> request.describes("arn:aws:s3:::target/AWSDynamoDB/x")));
        assertTrue(exporting.stream().noneMatch(request -> request.describes("arn:aws:s3:::target")));
        assertEquals(List.of(), IamAuthorizedActions.callerRequests("dynamodb", "DescribeImport"));
    }

    @Test
    void theVendoredFileMustGiveWhatAnOperationsServiceChecksAgainOfItsCaller() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + URL_INVOCATION + "," + API_INVOCATION + ","
                + MAPPING_ROLE + "," + AUTH_TOKENS + "," + BEARER_TOKENS + "," + PACKAGE_ENDPOINTS + ","
                + STEP_FUNCTIONS_TASKS + "," + SCRAPER_EXPORTER + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES
                + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES;
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(actions + "}")));
        assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.vendored(json(actions + ", \"callerRunChecks\": {}}")));
        assertEquals(Map.of("dynamodb", Map.of("StartBulkPutItems", List.of(
                        new IamAuthorizedActions.RunCheck(null, List.of(), "kms", "KmsAccessDeniedException",
                                List.of())))),
                IamAuthorizedActions.vendored(json(actions + "," + RUN_CHECKS + "}")).callerRunChecks());
    }

    @Test
    void aCheckAServiceMakesAgainIsAnActionOfItsOwnOrAnotherNamespacesHeldRequestsWithACodeOfItsOwn()
            throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}, "callerRunChecks": %s}""";
        String table = "\"arnFormats\": [\"arn:${Partition}:dynamodb:${Region}:${Account}:table/${TableName}\"]";
        String own = "{\"action\": \"dynamodb:BulkPutItems\", " + table
                + ", \"failureCode\": \"DynamoDBAccessDeniedException\"}";
        for (String malformed : List.of("[]", "{\"dynamodb\": []}", "{\"dynamodb\": {}}",
                runChecks(""), runChecks(own + ", " + own),
                runChecks("{\"action\": \"s3:GetObject\", " + table + ", \"failureCode\": \"S3Exception\"}"),
                runChecks("{\"action\": \"dynamodb:BulkPutItems\", "
                        + "\"failureCode\": \"DynamoDBAccessDeniedException\"}"),
                runChecks("{\"action\": \"dynamodb:BulkPutItems\", " + table + ", \"failureCode\": \"\"}"),
                runChecks("{\"action\": \"dynamodb:BulkPutItems\", " + table + ", \"failureCode\": \"no access\"}"),
                runChecks("{\"held\": \"dynamodb\", \"failureCode\": \"KmsAccessDeniedException\"}"),
                runChecks("{\"held\": \"kms\", " + table + ", \"failureCode\": \"KmsAccessDeniedException\"}"),
                runChecks("{\"held\": \"kms\", \"action\": \"kms:Decrypt\", "
                        + "\"failureCode\": \"KmsAccessDeniedException\"}"),
                runChecks(heldThrough("[]")), runChecks(heldThrough("null")), runChecks(heldThrough("\"s3\"")),
                runChecks(heldThrough("[\"s3\", \"s3\"]")), runChecks(heldThrough("[\"S3\"]")),
                runChecks(heldThrough("[\"kms\"]")), runChecks(heldThrough("[\"dynamodb\"]")),
                runChecks("{\"action\": \"dynamodb:BulkPutItems\", " + table
                        + ", \"failureCode\": \"DynamoDBAccessDeniedException\", \"through\": [\"s3\"]}"))) {
            assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.parse(json(actions.formatted(malformed))), malformed);
        }
        assertEquals(Map.of(), IamAuthorizedActions.parse(json(actions.formatted("{}"))).callerRunChecks());
        assertEquals("S3AccessDenied", IamAuthorizedActions.parse(json(actions.formatted(runChecks(
                "{\"held\": \"s3\", \"failureCode\": \"S3AccessDenied\"}")))).callerRunChecks()
                .get("dynamodb").get("StartBulkPutItems").getFirst().failureCode());
        assertEquals(List.of("s3"), IamAuthorizedActions.parse(json(actions.formatted(runChecks(
                heldThrough("[\"s3\"]"))))).callerRunChecks().get("dynamodb").get("StartBulkPutItems")
                .getFirst().through());
    }

    /** A check of the held requests to AWS KMS, failing through the namespaces {@code through} (JSON). */
    private static String heldThrough(String through) {
        return "{\"held\": \"kms\", \"failureCode\": \"KmsAccessDeniedException\", \"through\": " + through + "}";
    }

    /**
     * The bulk put items page: "If the caller loses dynamodb:BulkPutItems on the table, or AWS KMS access to the
     * table's customer managed key, the operation ends FAILED with DynamoDBAccessDeniedException or
     * KmsAccessDeniedException."
     */
    @Test
    void theShippedFileGivesWhatABulkPutItemsOperationChecksAgainOfItsCaller() {
        List<IamAuthorizedActions.RunCheck> checks =
                IamAuthorizedActions.callerRunChecks("dynamodb", "StartBulkPutItems");
        assertEquals(List.of("DynamoDBAccessDeniedException", "KmsAccessDeniedException"),
                checks.stream().map(IamAuthorizedActions.RunCheck::failureCode).toList());
        assertEquals("dynamodb:BulkPutItems", checks.getFirst().action());
        assertTrue(checks.getFirst().describes("arn:aws:dynamodb:us-east-1:111122223333:table/MyTable"));
        assertFalse(checks.getFirst().describes("arn:aws:dynamodb:us-east-1:111122223333:table/MyTable/index/i"));
        assertFalse(checks.getLast().describes("arn:aws:dynamodb:us-east-1:111122223333:table/MyTable"));
        List<IamAuthorizedActions.HeldUse> held = IamAuthorizedActions.heldUses("dynamodb:StartBulkPutItems");
        assertTrue(held.stream().anyMatch(checks.getLast()::asksAgain));
        assertTrue(held.stream().noneMatch(checks.getFirst()::asksAgain));
        assertEquals(List.of(), IamAuthorizedActions.callerRunChecks("dynamodb", "ImportTable"));
    }

    /**
     * The running page's table of failure codes: "KmsAccessDeniedException, ... | DynamoDB could not use an AWS KMS key
     * for the table or the Amazon S3 objects during the operation". The code a lost key fails with is also the one of a
     * refused request S3 makes to AWS KMS as the caller for the operation's reads and writes, and of nothing else.
     */
    @Test
    void theShippedFileFailsAKeyRequestS3MakesForABulkOperationWithTheCodeOfItsTablesKey() {
        List<IamAuthorizedActions.RunCheck> checks =
                IamAuthorizedActions.callerRunChecks("dynamodb", "StartBulkPutItems");
        IamAuthorizedActions.RunCheck key = checks.getLast();
        assertEquals(List.of("s3"), key.through());
        assertEquals(List.of(), checks.getFirst().through());
        IamAuthorizedActions.Forwarded decrypt = IamAuthorizedActions.forwarded("s3:GetObject").getFirst();
        IamAuthorizedActions.Forwarded generate = IamAuthorizedActions.forwarded("s3:PutObject").getFirst();
        assertTrue(key.failsThrough("s3:GetObject", decrypt));
        assertTrue(key.failsThrough("s3:PutObject", generate));
        assertFalse(checks.getFirst().failsThrough("s3:GetObject", decrypt));
        assertFalse(key.failsThrough("sqs:SendMessage", decrypt));
    }

    /** The section giving StartBulkPutItems the checks {@code entries}. */
    private static String runChecks(String entries) {
        return "{\"dynamodb\": {\"StartBulkPutItems\": [" + entries + "]}}";
    }

    /** The section giving StartBulkPutItems's {@code InputS3Configuration} the requests {@code entries}. */
    private static String runRequests(String entries) {
        return "{\"dynamodb\": {\"StartBulkPutItems\": {\"InputS3Configuration\": [" + entries + "]}}}";
    }

    /** The reads of a queue Lambda checks a mapping's execution role for, in the order it names the first missing. */
    @Test
    void theShippedFileChecksASqsMappingsRoleForItsQueueReadsInLambdasOrder() {
        assertEquals(List.of("sqs:ReceiveMessage", "sqs:DeleteMessage", "sqs:GetQueueAttributes"),
                IamAuthorizedActions.eventSourceMappingRoleActions("sqs"));
        assertEquals(List.of(), IamAuthorizedActions.eventSourceMappingRoleActions("kinesis"));
    }

    @Test
    void theVendoredFileMustGiveWhatAnAuthTokenNeeds() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + RUN_CHECKS + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES
                + "," + URL_INVOCATION + "," + API_INVOCATION + ","
                + MAPPING_ROLE + "," + BEARER_TOKENS + "," + PACKAGE_ENDPOINTS + "," + STEP_FUNCTIONS_TASKS
                + "," + SCRAPER_EXPORTER + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES;
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(actions + "}")));
        assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.vendored(json(actions + ", \"authTokens\": {}}")));
        assertEquals(Map.of("elasticache", new IamAuthorizedActions.AuthToken("elasticache:Connect", Map.of(),
                        Map.of("replicationgroup", List.of("aws:SourceIp")))),
                IamAuthorizedActions.vendored(json(actions + "," + AUTH_TOKENS + "}")).authTokens());
    }

    @Test
    void theVendoredFileMustGiveWhatABearerTokenNeeds() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + RUN_CHECKS + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES
                + "," + URL_INVOCATION + "," + API_INVOCATION + ","
                + MAPPING_ROLE + "," + AUTH_TOKENS + "," + PACKAGE_ENDPOINTS + "," + STEP_FUNCTIONS_TASKS
                + "," + SCRAPER_EXPORTER + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES;
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(actions + "}")));
        assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.vendored(json(actions + ", \"bearerTokens\": {}}")));
        assertEquals(Map.of("bedrock", new IamAuthorizedActions.BearerToken("bedrock:CallWithBearerToken",
                        "bedrock:BearerTokenType", "SHORT_TERM", "LONG_TERM")),
                IamAuthorizedActions.vendored(json(actions + "," + BEARER_TOKENS + "}")).bearerTokens());
    }

    @Test
    void theVendoredFileMustGiveWhatAPackageManagersRequestsAreCheckedFor() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + RUN_CHECKS + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES
                + "," + URL_INVOCATION + "," + API_INVOCATION + ","
                + MAPPING_ROLE + "," + AUTH_TOKENS + "," + BEARER_TOKENS + "," + STEP_FUNCTIONS_TASKS
                + "," + SCRAPER_EXPORTER + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES;
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(actions + "}")));
        assertThrows(IllegalStateException.class,
                () -> IamAuthorizedActions.vendored(json(actions + ", \"packageEndpoints\": {}}")));
        IamAuthorizedActions.PackageEndpointCheck read = new IamAuthorizedActions.PackageEndpointCheck(
                "codeartifact:ReadFromRepository", "repository");
        IamAuthorizedActions.PackageEndpointCheck metadata = new IamAuthorizedActions.PackageEndpointCheck(
                "codeartifact:PutPackageMetadata", "package");
        assertEquals(Map.of("codeartifact", new IamAuthorizedActions.PackageEndpoints(List.of(read),
                        List.of(new IamAuthorizedActions.PackageEndpointCheck("codeartifact:PublishPackageVersion",
                                "package")),
                        Map.of("maven", List.of(metadata), "nuget", List.of(read)), Map.of("npm", List.of(metadata)))),
                IamAuthorizedActions.vendored(json(actions + "," + PACKAGE_ENDPOINTS + "}")).packageEndpoints());
    }

    @Test
    void theVendoredFileMustGiveWhatAStepFunctionsTaskNeeds() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + RUN_CHECKS + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES
                + "," + URL_INVOCATION + "," + API_INVOCATION + ","
                + MAPPING_ROLE + "," + AUTH_TOKENS + "," + BEARER_TOKENS + "," + PACKAGE_ENDPOINTS + ","
                + SCRAPER_EXPORTER + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES;
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(json(actions + "}")));
        for (String malformed : List.of("{}", STEP_FUNCTIONS_TASKS.substring(STEP_FUNCTIONS_TASKS.indexOf('{'))
                        .replace("\"elasticmapreduce:ListInstanceFleets\"", "\"emr-serverless:ListJobRuns\""),
                STEP_FUNCTIONS_TASKS.substring(STEP_FUNCTIONS_TASKS.indexOf('{'))
                        .replace("[\"lambda:Invoke\"]", "[\"sqs:SendMessage\"]"),
                STEP_FUNCTIONS_TASKS.substring(STEP_FUNCTIONS_TASKS.indexOf('{'))
                        .replace("\"type\": \"connection\"", "\"type\": \"\""),
                STEP_FUNCTIONS_TASKS.substring(STEP_FUNCTIONS_TASKS.indexOf('{'))
                        .replace("\"namespace\": \"states\", ", ""),
                STEP_FUNCTIONS_TASKS.substring(STEP_FUNCTIONS_TASKS.indexOf('{'))
                        .replace("\"action\": \"states:StartExecution\"", "\"action\": \"StartExecution\""),
                STEP_FUNCTIONS_TASKS.substring(STEP_FUNCTIONS_TASKS.indexOf('{'))
                        .replace("\"running\"", "\"redriving\""),
                STEP_FUNCTIONS_TASKS.substring(STEP_FUNCTIONS_TASKS.indexOf('{'))
                        .replace("\"sagemaker:StopTrainingJob\"", "\"StopTrainingJob\""),
                STEP_FUNCTIONS_TASKS.substring(STEP_FUNCTIONS_TASKS.indexOf('{')).replace("\"sync\"", "\"async\""),
                STEP_FUNCTIONS_TASKS.substring(STEP_FUNCTIONS_TASKS.indexOf('{'), STEP_FUNCTIONS_TASKS.indexOf(
                        ",\n  \"distributedMap\"")) + "}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.vendored(
                    json(actions + ", \"stepFunctionsTasks\": " + malformed + "}")), malformed);
        }
        assertEquals(new IamAuthorizedActions.StepFunctionsTasks(
                        Map.of("elasticmapreduce:modifyInstanceFleetByName",
                                List.of("elasticmapreduce:ListInstanceFleets", "elasticmapreduce:ModifyInstanceFleet")),
                        Map.of("lambda:function", List.of("lambda:Invoke")),
                        List.of(new IamAuthorizedActions.TaskCheck("states:InvokeHTTPEndpoint", "statemachine",
                                        Map.of("states:HTTPEndpoint", "ApiEndpoint")),
                                new IamAuthorizedActions.TaskCheck("events:RetrieveConnectionCredentials", "connection",
                                        Map.of())),
                        "sts:AssumeRole",
                        Map.of("sts:ExternalId", new IamAuthorizedActions.ArnOfType("states", "statemachine")),
                        Map.of("running", List.of(new IamAuthorizedActions.TaskCheck("states:StartExecution",
                                "statemachine", Map.of()))),
                        Map.of("sagemaker:CreateTrainingJob", List.of("sagemaker:StopTrainingJob"))),
                IamAuthorizedActions.vendored(json(actions + "," + STEP_FUNCTIONS_TASKS + "}")).stepFunctionsTasks());
    }

    /**
     * The calls of an optimized integration's API, the checks of an HTTP Task and the keys of a task's assumed role
     * are the Step Functions guide's, as the file gives them.
     */
    @Test
    void aStepFunctionsTaskNeedsWhatTheGuideSays() {
        assertEquals(List.of("elasticmapreduce:ListInstanceFleets", "elasticmapreduce:ModifyInstanceFleet"),
                IamAuthorizedActions.stepFunctionsCalls("elasticmapreduce", "modifyInstanceFleetByName"));
        assertEquals(List.of("emr-serverless:StartJobRun"),
                IamAuthorizedActions.stepFunctionsCalls("emr-serverless", "startJobRun"));
        assertEquals(List.of(), IamAuthorizedActions.stepFunctionsCalls("elasticmapreduce", "describeCluster"));
        assertEquals(List.of("states:InvokeHTTPEndpoint", "events:RetrieveConnectionCredentials",
                        "secretsmanager:GetSecretValue", "secretsmanager:DescribeSecret"),
                IamAuthorizedActions.stepFunctionsHttpChecks().stream().map(IamAuthorizedActions.TaskCheck::action)
                        .toList());
        assertEquals(Map.of("states:HTTPEndpoint", "ApiEndpoint", "states:HTTPMethod", "Method"),
                IamAuthorizedActions.stepFunctionsHttpChecks().getFirst().keys());
        assertEquals("sts:AssumeRole", IamAuthorizedActions.stepFunctionsAssumeRoleAction());
        assertEquals(Map.of("sts:ExternalId", new IamAuthorizedActions.ArnOfType("states", "statemachine")),
                IamAuthorizedActions.stepFunctionsAssumeRoleKeys());
        assertEquals(List.of(new IamAuthorizedActions.TaskCheck("states:StartExecution", "statemachine", Map.of()),
                        new IamAuthorizedActions.TaskCheck("states:DescribeExecution", "execution", Map.of())),
                IamAuthorizedActions.stepFunctionsDistributedMap("running"));
        assertEquals(List.of(), IamAuthorizedActions.stepFunctionsDistributedMap("reading"));
        assertEquals(IamAuthorizedActions.stepFunctionsDistributedMap("running"),
                IamAuthorizedActions.stepFunctionsDistributedMapRun());
    }

    /**
     * The call Floci makes to cancel a {@code .sync} task's job is the one the guide's policy for that task grants to
     * cancel it, as the generated table gives it. A {@code createCluster.sync} cancels nothing: "Step Functions does not
     * terminate an Amazon EMR cluster automatically if execution is stopped."
     */
    @ParameterizedTest
    @CsvSource({"ecs:RunTask,ecs:StopTask", "states:StartExecution,states:StopExecution",
            "elasticmapreduce:AddJobFlowSteps,elasticmapreduce:CancelSteps",
            "emr-serverless:StartJobRun,emr-serverless:CancelJobRun",
            "emr-serverless:CreateApplication,emr-serverless:DeleteApplication",
            "emr-serverless:StartApplication,emr-serverless:StopApplication",
            "sagemaker:CreateTrainingJob,sagemaker:StopTrainingJob"})
    void theCallFlociCancelsASyncJobWithIsTheOneTheGuideGrantsForIt(String own, String cancel) {
        assertEquals(List.of(cancel), IamAuthorizedActions.stepFunctionsCancels(own));
    }

    /**
     * A web ACL is put on a resource with an action of the resource's own service, or where the AWS WAF developer
     * guide has an old and a new permission setting, with that of either.
     */
    @Test
    void aWebAclNeedsAnActionOfTheServiceOfItsResource() {
        List<Companion> companions = IamAuthorizedActions.companions("wafv2:AssociateWebACL");
        Companion balancer = companions.stream().filter(companion -> companion.action()
                .equals("elasticloadbalancing:CreateWebACLAssociation")).findFirst().orElseThrow();
        assertEquals(List.of("elasticloadbalancing:SetWebAcl"), balancer.or());
        assertEquals(List.of("ResourceArn"), balancer.on());
        assertEquals(List.of(List.of("amplifygen3-app"), List.of("amplify-app")), companions.stream()
                .filter(companion -> companion.action().equals("wafv2:PutPermissionPolicy"))
                .peek(companion -> assertEquals(List.of("WebACLArn"), companion.on()))
                .map(Companion::memberTypes).toList());
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("""
                {"authorizedActions": {"sqs": {"A": "sqs:B"}}, "actionsWithoutResourceTypes": {},
                 "authorizedByMethod": {}, "companions": {"wafv2": {"AssociateWebACL": [{
                 "action": "wafv2:PutPermissionPolicy", "member": "ResourceArn", "memberTypes": ["unknown"],
                 "on": ["WebACLArn"], "types": ["webacl"]}]}}}""")));
    }

    /** What an Amplify app's role needs for the environment that is its source, and its session for an integration. */
    @Test
    void anAmplifyAppReachesItsBranchesAndWhatItsIntegrationsAreOf() {
        String environment = "arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/preview";
        assertEquals(List.of(List.of("amplifygen3:Connect"), List.of("signin:CreateOAuth2Token")),
                IamAuthorizedActions.roleGrantsFor("amplifygen3", environment).stream()
                        .map(IamAuthorizedActions.RoleGrant::actions).toList());
        assertEquals(List.of(), IamAuthorizedActions.roleGrantsFor("amplifygen3", "arn:aws:s3:::files"));
        assertEquals(List.of(new IntegrationGrant(List.of("s3:GetObject", "s3:PutObject", "s3:DeleteObject",
                "s3:ListBucket"), false, null, false)), IamAuthorizedActions.integrationGrants("s3"));
        assertEquals(List.of(), IamAuthorizedActions.integrationGrants("sqs"));
    }

    /** A Data API request reads the secret it names as its caller, as the Aurora user guide says. */
    @Test
    void aDataApiRequestNeedsReadingTheSecretItNames() {
        for (String operation : List.of("BatchExecuteStatement", "BeginTransaction", "CommitTransaction",
                "ExecuteStatement", "RollbackTransaction")) {
            List<IamAuthorizedActions.Companion> companions = IamAuthorizedActions.companions("rds-data:" + operation);
            assertEquals(1, companions.size(), operation);
            assertEquals("secretsmanager:GetSecretValue", companions.getFirst().action());
            assertEquals(List.of("secretArn"), companions.getFirst().on());
            assertEquals(List.of("Secret"), companions.getFirst().types());
        }
    }

    /**
     * A subscription filter's OTLP endpoint is authenticated with a secret its caller must be able to read: "You must
     * have secretsmanager:GetSecretValue permission on the secret and kms:Decrypt permission on its key".
     */
    @Test
    void anOtlpDestinationNeedsReadingItsSecretAndDecryptingWithItsKey() {
        Map<String, List<String>> paths = Map.of(
                "PutSubscriptionFilter", List.of("otlpDestination.authentication.apiKey.secretArn",
                        "otlpDestination.authentication.bearerToken.secretArn",
                        "otlpDestination.authentication.httpBasic.secretArn"),
                "PutAccountPolicy", List.of("policyDocument#OtlpDestination.Authentication.ApiKey.SecretArn",
                        "policyDocument#OtlpDestination.Authentication.BearerToken.SecretArn",
                        "policyDocument#OtlpDestination.Authentication.HttpBasic.SecretArn"));
        paths.forEach((operation, named) -> {
            List<IamAuthorizedActions.Companion> companions = IamAuthorizedActions.companions("logs:" + operation).stream()
                    .filter(companion -> !companion.on().isEmpty()).toList();
            assertEquals(named, companions.stream().flatMap(companion -> companion.on().stream()).toList());
            for (IamAuthorizedActions.Companion companion : companions) {
                assertEquals("secretsmanager:GetSecretValue", companion.action());
                assertTrue(companion.readsPath());
                assertEquals("KmsKeyId", companion.forwarded().held());
                assertEquals("kms:Decrypt", companion.forwarded().use().action());
                assertEquals("secretsmanager", companion.forwarded().use().endpoint());
                assertEquals("SecretARN", companion.forwarded().use().context().key());
            }
        });
    }

    /**
     * botocore's documentation of the account policy operations needs an action for each type of policy: "To create a
     * data protection policy, you must have the logs:PutDataProtectionPolicy and logs:PutAccountPolicy permissions."
     */
    @Test
    void anAccountPolicyNeedsTheActionOfItsType() {
        Map<String, Map<String, String>> needed = Map.of(
                "PutAccountPolicy", Map.of("DATA_PROTECTION_POLICY", "logs:PutDataProtectionPolicy",
                        "SUBSCRIPTION_FILTER_POLICY", "logs:PutSubscriptionFilter",
                        "FIELD_INDEX_POLICY", "logs:PutIndexPolicy",
                        "TRANSFORMER_POLICY", "logs:PutTransformer",
                        "METRIC_EXTRACTION_POLICY", "logs:PutMetricExtractionPolicy",
                        "RETENTION_POLICY", "logs:PutRetentionPolicy"),
                "DescribeAccountPolicies", Map.of("DATA_PROTECTION_POLICY", "logs:GetDataProtectionPolicy",
                        "SUBSCRIPTION_FILTER_POLICY", "logs:DescribeSubscriptionFilters",
                        "FIELD_INDEX_POLICY", "logs:DescribeIndexPolicies",
                        "TRANSFORMER_POLICY", "logs:GetTransformer"),
                "DeleteAccountPolicy", Map.of("DATA_PROTECTION_POLICY", "logs:DeleteDataProtectionPolicy",
                        "SUBSCRIPTION_FILTER_POLICY", "logs:DeleteSubscriptionFilter",
                        "FIELD_INDEX_POLICY", "logs:DeleteIndexPolicy",
                        "TRANSFORMER_POLICY", "logs:DeleteTransformer",
                        "RETENTION_POLICY", "logs:DeleteRetentionPolicy"));
        needed.forEach((operation, byType) -> assertEquals(byType,
                IamAuthorizedActions.companions("logs:" + operation).stream()
                        .filter(companion -> "policyType".equals(companion.member()))
                        .collect(Collectors.toMap(companion -> companion.values().getFirst(),
                                IamAuthorizedActions.Companion::action))));
    }

    @Test
    void aCompanionsForwardedRequestIsAnotherServicesOnWhatARecordHolds() {
        String base = "{\"authorizedActions\": {\"sqs\": {\"A\": \"sqs:B\"}}, \"actionsWithoutResourceTypes\": {}, "
                + "\"authorizedByMethod\": {}, \"companions\": {\"logs\": {\"PutSubscriptionFilter\": [{\"action\": "
                + "\"secretsmanager:GetSecretValue\", \"member\": \"a.b\", \"on\": [\"a.b\"], \"types\": [\"Secret\"], "
                + "\"forwarded\": %s}]}}}";
        for (String forwarded : List.of(
                // No member of the record, an action of the same service, no type, or no endpoint.
                "{\"action\": \"kms:Decrypt\", \"type\": \"key\", \"endpoint\": \"secretsmanager\"}",
                "{\"action\": \"secretsmanager:DescribeSecret\", \"type\": \"Secret\", \"endpoint\": "
                        + "\"secretsmanager\", \"held\": \"KmsKeyId\"}",
                "{\"action\": \"kms:Decrypt\", \"endpoint\": \"secretsmanager\", \"held\": \"KmsKeyId\"}",
                "{\"action\": \"kms:Decrypt\", \"type\": \"key\", \"held\": \"KmsKeyId\"}")) {
            assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.parse(json(base.formatted(forwarded))), forwarded);
        }
    }

    @Test
    void aPackageManagersRequestNeedsActionsOfItsOwnNamespaceOnAResourceType() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "callerRunRequests": {"dynamodb": {"StartBulkPutItems": {"InputS3Configuration": [
                     {"action": "s3:GetObject", "arnFormats": ["arn:aws:s3:::b/k"], "endpoint": "dynamodb"}]}}},
                 "scopeNamespaces": {"iotdata": "iot"},""" + RUN_CHECKS + "," + CALLER_REQUESTS + "," + STACK_PROPERTIES
                + "," + URL_INVOCATION + "," + API_INVOCATION + ","
                + MAPPING_ROLE + "," + AUTH_TOKENS + "," + BEARER_TOKENS + "," + STEP_FUNCTIONS_TASKS + ","
                + SCRAPER_EXPORTER + "," + REGIONAL_PRINCIPALS + "," + SERVICE_KEY_USES
                + ", \"packageEndpoints\": {\"codeartifact\": {%s, %s, %s, %s}}}";
        assertEquals(1, IamAuthorizedActions.vendored(json(actions.formatted(PACKAGE_READ, PACKAGE_PUBLISH,
                PACKAGE_FORMAT_PUBLISH, PACKAGE_TAG_CHANGE))).packageEndpoints().size());
        List<String> documents = new ArrayList<>();
        for (String malformed : List.of("\"read\": []", "\"read\": {}",
                "\"read\": [{\"action\": \"s3:GetObject\", \"resourceType\": \"repository\"}]",
                "\"read\": [{\"action\": \"codeartifact:\", \"resourceType\": \"repository\"}]",
                "\"read\": [{\"action\": \"codeartifact:ReadFromRepository\"}]",
                "\"read\": [\"codeartifact:ReadFromRepository\"]")) {
            documents.add(actions.formatted(malformed, PACKAGE_PUBLISH, PACKAGE_FORMAT_PUBLISH, PACKAGE_TAG_CHANGE));
        }
        for (String malformed : List.of("\"publish\": []", "\"other\": []",
                "\"publish\": [{\"action\": \"codeartifact:PublishPackageVersion\", \"resourceType\": \"\"}]")) {
            documents.add(actions.formatted(PACKAGE_READ, malformed, PACKAGE_FORMAT_PUBLISH, PACKAGE_TAG_CHANGE));
        }
        for (String malformed : List.of("\"formatPublish\": []", "\"other\": {}", "\"formatPublish\": {\"maven\": []}",
                "\"formatPublish\": {\"maven\": [{\"action\": \"s3:PutObject\", \"resourceType\": \"package\"}]}")) {
            documents.add(actions.formatted(PACKAGE_READ, PACKAGE_PUBLISH, malformed, PACKAGE_TAG_CHANGE));
            documents.add(actions.formatted(PACKAGE_READ, PACKAGE_PUBLISH, PACKAGE_FORMAT_PUBLISH,
                    malformed.replace("formatPublish", "tagChange")));
        }
        for (String document : documents) {
            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.vendored(json(document)), document);
            assertTrue(refused.getMessage().contains(" packageEndpoints.codeartifact."), refused.getMessage());
        }
    }

    /**
     * The checks the generated file gives a package manager's requests to a CodeArtifact repository, from the user
     * guide: a read, a publish and the permissions a Maven or NuGet publish needs beside it, and an npm tag's change.
     */
    @Test
    void theGeneratedFileChecksAPackageManagersRequestsToARepository() {
        IamAuthorizedActions.PackageEndpointCheck read = new IamAuthorizedActions.PackageEndpointCheck(
                "codeartifact:ReadFromRepository", "repository");
        IamAuthorizedActions.PackageEndpointCheck publish = new IamAuthorizedActions.PackageEndpointCheck(
                "codeartifact:PublishPackageVersion", "package");
        IamAuthorizedActions.PackageEndpointCheck metadata = new IamAuthorizedActions.PackageEndpointCheck(
                "codeartifact:PutPackageMetadata", "package");
        assertEquals(List.of(read), IamAuthorizedActions.packageEndpointReads("codeartifact"));
        assertEquals(List.of(publish, metadata),
                IamAuthorizedActions.packageEndpointPublishes("codeartifact", "maven"));
        assertEquals(List.of(publish, read), IamAuthorizedActions.packageEndpointPublishes("codeartifact", "nuget"));
        assertEquals(List.of(publish), IamAuthorizedActions.packageEndpointPublishes("codeartifact", "pypi"));
        assertEquals(List.of(metadata), IamAuthorizedActions.packageEndpointTagChanges("codeartifact", "npm"));
        assertEquals(List.of(), IamAuthorizedActions.packageEndpointTagChanges("codeartifact", "maven"));
        assertEquals(List.of(), IamAuthorizedActions.packageEndpointReads("s3"));
        assertEquals(List.of(), IamAuthorizedActions.packageEndpointPublishes(null, "npm"));
        assertEquals(List.of(), IamAuthorizedActions.packageEndpointTagChanges(null, "npm"));
    }

    @Test
    void aBearerTokenNeedsAnActionAndConditionKeyOfItsOwnNamespaceAndTwoKinds() {
        String actions = """
                {"authorizedActions": {}, "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "bearerTokens": {"bedrock": {"action": "%s", "conditionKey": "%s",
                                              "shortTerm": "%s", "longTerm": "LONG_TERM"}}}""";
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(actions.formatted(
                "iam:CallWithBearerToken", "bedrock:BearerTokenType", "SHORT_TERM"))));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(actions.formatted(
                "bedrock:CallWithBearerToken", "bedrock:", "SHORT_TERM"))));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(actions.formatted(
                "bedrock:CallWithBearerToken", "bedrock:BearerTokenType", "LONG_TERM"))));
    }

    @Test
    void anAuthTokenNeedsAnActionOfItsOwnNamespace() {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}, "authTokens": {"memorydb": %s}}""";
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(actions.formatted(
                "{\"action\": \"elasticache:Connect\"}"))));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(actions.formatted(
                "{\"action\": \"memorydb:\"}"))));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(actions.formatted(
                "\"memorydb:Connect\""))));
    }

    @Test
    void anAuthTokensConditionKeysAreGlobalKeysListedByResourceType() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "authTokens": {"memorydb": {"action": "memorydb:Connect", "contextKeys": %s}}}""";
        for (String malformed : List.of("[]", "{\"cluster\": []}", "{\"cluster\": \"aws:SourceIp\"}",
                "{\"cluster\": [\"memorydb:Key\"]}", "{\"cluster\": [\"aws:\"]}")) {
            assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.parse(json(actions.formatted(malformed))), malformed);
        }
        assertEquals(Map.of("cluster", List.of("aws:SourceIp")), IamAuthorizedActions.parse(json(actions.formatted(
                "{\"cluster\": [\"aws:SourceIp\"]}"))).authTokens().get("memorydb").contextKeys());
        assertEquals(Map.of(), IamAuthorizedActions.parse(json(actions.formatted("{}"))).authTokens()
                .get("memorydb").contextKeys());
    }

    @Test
    void anAuthTokensRoleNamesAnotherActionOfItsOwnNamespace() throws IOException {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "authTokens": {"dsql": {"action": "dsql:DbConnect", "roles": %s}}}""";
        for (String malformed : List.of("[]", "{\"admin\": \"rds-db:connect\"}", "{\"admin\": \"dsql:\"}",
                "{\"admin\": \"dsql:DbConnect\"}", "{\"\": \"dsql:DbConnectAdmin\"}")) {
            assertThrows(IllegalStateException.class,
                    () -> IamAuthorizedActions.parse(json(actions.formatted(malformed))), malformed);
        }
        assertEquals(Map.of("admin", "dsql:DbConnectAdmin"), IamAuthorizedActions.parse(json(actions.formatted(
                "{\"admin\": \"dsql:DbConnectAdmin\"}"))).authTokens().get("dsql").roles());
    }

    /**
     * Each guide's action: "to grant the elasticache:Connect action", "to grant the memorydb:Connect action", "Specify
     * rds-db:connect to allow connections to the DB instance", and for Aurora DSQL "Use dsql:DbConnectAdmin if you're
     * using the admin role" and "Use dsql:DbConnect if you're using a custom database role".
     */
    @Test
    void theShippedFileGivesTheActionEachGuideNamesForATokenConnection() {
        assertEquals("elasticache:Connect", IamAuthorizedActions.authTokenAction("elasticache"));
        assertEquals("memorydb:Connect", IamAuthorizedActions.authTokenAction("memorydb"));
        assertEquals("rds-db:connect", IamAuthorizedActions.authTokenAction("rds-db", "jane_doe"));
        assertEquals("dsql:DbConnectAdmin", IamAuthorizedActions.authTokenAction("dsql", "admin"));
        assertEquals("dsql:DbConnect", IamAuthorizedActions.authTokenAction("dsql", "app_role"));
        assertEquals("dsql:DbConnect", IamAuthorizedActions.authTokenAction("dsql"));
        assertEquals(Set.of("dsql:DbConnect", "dsql:DbConnectAdmin"), IamAuthorizedActions.authTokenActions("dsql"));
        assertEquals(Set.of("rds-db:connect"), IamAuthorizedActions.authTokenActions("rds-db"));
        assertEquals(Set.of(), IamAuthorizedActions.authTokenActions("sqs"));
        assertNull(IamAuthorizedActions.authTokenAction("sqs"));
        assertNull(IamAuthorizedActions.authTokenAction(null));
    }

    /**
     * "When using IAM authentication with replication groups, aws:SourceIp and aws:ResourceTag/%s (from associated
     * replication groups and users) are supported"; the serverless cache's sentence lists no aws:SourceIp, Aurora
     * DSQL's resource-based policy guide does ("Use condition keys like aws:SourceVpc and aws:SourceIp to control
     * network access"), and the MemoryDB and RDS guides list no keys.
     */
    @Test
    void theShippedFileGivesTheConditionKeysEachGuideListsForATokenConnection() {
        List<String> group = IamAuthorizedActions.authTokenContextKeys("elasticache", "replicationgroup");
        List<String> serverless = IamAuthorizedActions.authTokenContextKeys("elasticache", "serverlesscache");
        assertTrue(group.contains("aws:SourceIp"));
        assertTrue(serverless.contains("aws:SourceVpc"));
        assertFalse(serverless.contains("aws:SourceIp"));
        assertEquals(List.of(), IamAuthorizedActions.authTokenContextKeys("elasticache", "user"));
        assertEquals(List.of(), IamAuthorizedActions.authTokenContextKeys("memorydb", "cluster"));
        assertTrue(IamAuthorizedActions.authTokenContextKeys("dsql", "Cluster").contains("aws:SourceIp"));
        assertEquals(List.of(), IamAuthorizedActions.authTokenContextKeys("rds-db", "db-user"));
        assertEquals(List.of(), IamAuthorizedActions.authTokenContextKeys("sqs", "queue"));
        assertEquals(List.of(), IamAuthorizedActions.authTokenContextKeys("elasticache", null));
    }

    @Test
    void aFunctionUrlKeyTakesItsValueFromOneMemberOrIsOneValue() {
        String actions = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "functionUrlInvocation": {"actions": [{"action": "%s", "keys": {"lambda:FunctionUrlAuthType": %s}}]}}""";
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(actions.formatted(
                "lambda:InvokeFunctionUrl", "{\"member\": \"AuthType\", \"value\": \"NONE\"}"))));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(actions.formatted(
                "lambda:InvokeFunctionUrl", "{}"))));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(actions.formatted(
                "iam:PassRole", "{\"member\": \"AuthType\"}"))));
    }

    @Test
    void theShippedFileGivesBothActionsAFunctionUrlInvocationNeedsWithTheKeysItCarries() {
        assertEquals(List.of("lambda:InvokeFunctionUrl", "lambda:InvokeFunction"),
                IamAuthorizedActions.functionUrlInvocation().stream()
                        .map(IamAuthorizedActions.UrlInvocationAction::action).toList());
        assertEquals(Map.of("lambda:FunctionArn", new IamAuthorizedActions.UrlKey("FunctionArn", null),
                        "lambda:FunctionUrlAuthType", new IamAuthorizedActions.UrlKey("AuthType", null)),
                IamAuthorizedActions.functionUrlInvocation().getFirst().keys());
        assertEquals(Map.of("lambda:InvokedViaFunctionUrl", new IamAuthorizedActions.UrlKey(null, "true")),
                IamAuthorizedActions.functionUrlInvocation().get(1).keys());
    }

    @Test
    void aSigningNameThatIsNoNamespaceIsReadUnderTheNamespaceTheFileGivesIt() throws IOException {
        IamAuthorizedActions.Table parsed = IamAuthorizedActions.parse(json("""
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "scopeNamespaces": {"iotdata": "iot", "monitoring": "cloudwatch"}}
                """));
        assertEquals(Map.of("iotdata", "iot", "monitoring", "cloudwatch"), parsed.scopeNamespaces());
        assertEquals("iot", IamAuthorizedActions.namespaceOf("iotdata"));
        assertEquals("iotjobsdata", IamAuthorizedActions.namespaceOf("iot-jobs-data"));
        assertEquals("s3express", IamAuthorizedActions.namespaceOf("s3express"));
        assertNull(IamAuthorizedActions.namespaceOf(null));
    }

    @Test
    void aMalformedScopeTableIsRefused() {
        String base = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}, "scopeNamespaces": """;
        for (String scopes : List.of("[]", "{\"iotdata\": 1}", "{\"iotdata\": \"\"}", "{\"iot\": \"iot\"}")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(base + scopes + "}")),
                    scopes);
        }
    }

    @Test
    void aNamespaceWithNoActionNameIsRefused() {
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("""
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:"}}}
                """)));
    }

    @Test
    void aFileWithoutEntriesIsRefused() {
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("{}")));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json("""
                {"authorizedActions": {"sqs": ["SendMessageBatch"]}}
                """)));
    }

    // Catches: the managed Kafka exporter's actions, or the clusters refusing kafka-cluster actions in their policy,
    // missing from the vendored table, or another action than Connect decided on the cluster the configuration names.
    @Test
    void theKafkaExportersActionsAreTheGuidesOnItsClusterTopicsAndGroups() {
        List<IamAuthorizedActions.ExporterGrant> grants = IamAuthorizedActions.exporterGrants("kafkaConfiguration");

        assertEquals(List.of("kafka-cluster:Connect", "kafka-cluster:DescribeTopic", "kafka-cluster:DescribeGroup"),
                grants.stream().map(IamAuthorizedActions.ExporterGrant::action).toList());
        assertEquals(List.of("clusterArn", "topicFilter", "consumerGroupFilter"),
                grants.stream().map(IamAuthorizedActions.ExporterGrant::member).toList());
        assertEquals(List.of(true, false, false),
                grants.stream().map(IamAuthorizedActions.ExporterGrant::onNamed).toList());
        assertEquals(List.of(), IamAuthorizedActions.exporterGrants("openSearchConfiguration"));
        assertEquals(List.of(new IamAuthorizedActions.ClusterPolicyRefusal("ClusterType", "SERVERLESS",
                "kafka-cluster")), IamAuthorizedActions.clusterPolicyRefusals("kafka"));
        assertEquals(List.of(), IamAuthorizedActions.clusterPolicyRefusals("kafka-cluster"));
    }

    // Catches: a topic or group decided without its cluster's policy, or an ARN of another kind taken for one.
    @Test
    void aTopicOrAGroupOfAClusterBelongsToTheCluster() {
        String cluster = "arn:aws:kafka:us-west-2:111122223333:cluster/my-cluster/abcd-1";

        assertEquals(Optional.of(cluster), IamAuthorizedActions.exporterNamedResource(
                "arn:aws:kafka:us-west-2:111122223333:topic/my-cluster/abcd-1/orders"));
        assertEquals(Optional.of(cluster), IamAuthorizedActions.exporterNamedResource(
                "arn:aws:kafka:us-west-2:111122223333:group/my-cluster/abcd-1/payments-g1"));
        assertEquals(Optional.of("arn:aws-cn:kafka:cn-north-1:111122223333:cluster/c/1"),
                IamAuthorizedActions.exporterNamedResource("arn:aws-cn:kafka:cn-north-1:111122223333:topic/c/1/t"));
        for (String arn : List.of(cluster, "arn:aws:kafka:us-west-2:111122223333:configuration/settings/1",
                "arn:aws:kafka:us-west-2:111122223333:transactional-id/my-cluster/abcd-1/t1", "not-an-arn")) {
            assertEquals(Optional.empty(), IamAuthorizedActions.exporterNamedResource(arn), arn);
        }
    }

    @Test
    void aMalformedExporterSectionIsRefused() throws IOException {
        String base = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}, "exporterGrants": {"kafkaConfiguration": [
                """;
        String connect = "{\"action\": \"kafka-cluster:Connect\", \"type\": \"cluster\", \"arnFormat\": \"c\","
                + " \"member\": \"clusterArn\"}";
        String topics = "{\"action\": \"kafka-cluster:DescribeTopic\", \"type\": \"topic\", \"arnFormat\": \"t\","
                + " \"member\": \"topicFilter\", \"name\": \"TopicName\"}";
        assertEquals(2, IamAuthorizedActions.parse(json(base + connect + ", " + topics + "]}}"))
                .exporterGrants().get("kafkaConfiguration").size());
        for (String grants : List.of(topics, connect + ", " + connect, connect.replace("kafka-cluster:", ""),
                topics.replace("\"TopicName\"", "\"\""), connect.replace("\"c\"", "\"\""))) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(base + grants + "]}}")),
                    grants);
        }
    }

    @Test
    void aMalformedClusterPolicyRefusalIsRefused() {
        String base = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}, "clusterPolicyRefusals": {"kafka": """;
        for (String refusals : List.of("[]", "[{\"shape\": \"ClusterType\", \"value\": \"\", \"namespace\": \"x\"}]",
                "[{\"shape\": \"ClusterType\", \"value\": \"SERVERLESS\", \"namespace\": \"kafka\"}]")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(base + refusals + "}}")),
                    refusals);
        }
    }

    @Test
    void aMalformedCredentialOperationIsRefused() {
        String base = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {},
                 "credentialOperations": {"redshift-data": {"ExecuteStatement": """;
        for (String choices : List.of("[]", "[{\"members\": [], \"operation\": \"redshift:GetClusterCredentials\"}]",
                "[{\"members\": [\"DbUser\"], \"operation\": \"\"}]")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(base + choices + "}}}")),
                    choices);
        }
    }

    /** botocore: "When connecting to a cluster as a database user, specify" the most members of its choices. */
    @Test
    void aCallNeedsTheCredentialsOfTheChoiceNamingTheMostOfItsMembers() {
        assertEquals(Optional.of("redshift:GetClusterCredentials"), IamAuthorizedActions.credentialOperation(
                "redshift-data", "ExecuteStatement", Set.of("ClusterIdentifier", "DbUser", "Database")::contains));
        assertEquals(Optional.of("redshift:GetClusterCredentialsWithIAM"), IamAuthorizedActions.credentialOperation(
                "redshift-data", "ExecuteStatement", Set.of("ClusterIdentifier", "Database")::contains));
        assertEquals(Optional.of("redshift-serverless:GetCredentials"), IamAuthorizedActions.credentialOperation(
                "redshift-data", "ListTables", Set.of("WorkgroupName")::contains));
        assertEquals(Optional.empty(), IamAuthorizedActions.credentialOperation(
                "redshift-data", "ExecuteStatement", Set.of("SessionId")::contains));
        assertEquals(Optional.empty(), IamAuthorizedActions.credentialOperation(
                "redshift-data", "CancelStatement", Set.of("ClusterIdentifier")::contains));
    }

    @Test
    void readingASchemaNeedsWhatTheUserGuidesPoliciesGive() {
        assertEquals(List.of(new IamAuthorizedActions.RegistryRead("glue:GetSchemaVersion",
                List.of("registry", "schema"), Map.of())), IamAuthorizedActions.schemaRegistryReads("Glue"));
        Map<String, List<String>> viaService = Map.of("aws:ViaAWSService", List.of("true"));
        assertEquals(List.of(
                new IamAuthorizedActions.RegistryRead("events:RetrieveConnectionCredentials", List.of("connection"),
                        Map.of()),
                new IamAuthorizedActions.RegistryRead("secretsmanager:GetSecretValue", List.of("Secret"), viaService),
                new IamAuthorizedActions.RegistryRead("secretsmanager:DescribeSecret", List.of("Secret"), viaService)),
                IamAuthorizedActions.schemaRegistryReads("Confluent"));
        assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.schemaRegistryReads("Apicurio"));
    }

    @Test
    void aMalformedSchemaRegistryReadIsRefused() {
        String base = """
                {"authorizedActions": {"sqs": {"SendMessageBatch": "sqs:SendMessage"}},
                 "actionsWithoutResourceTypes": {}, "authorizedByMethod": {}, "schemaRegistryReads": {"Glue": """;
        for (String reads : List.of("[]", "[{\"action\": \"GetSchemaVersion\", \"types\": [\"schema\"]}]",
                "[{\"action\": \"glue:GetSchemaVersion\", \"types\": []}]",
                "[{\"action\": \"glue:GetSchemaVersion\", \"types\": [\"schema\"], \"keys\": {\"a:b\": \"\"}}]")) {
            assertThrows(IllegalStateException.class, () -> IamAuthorizedActions.parse(json(base + reads + "}}")),
                    reads);
        }
    }

    private static InputStream json(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
