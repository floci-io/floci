package io.floci.aws.services.redshiftserverless;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.redshift.RedshiftIamDbUserResolver;
import io.floci.aws.services.redshift.TempCredential;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshiftserverless.model.Namespace;
import io.floci.aws.services.redshiftserverless.model.Workgroup;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.testing.RedshiftServerlessRuntimeMocks;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Covers the wire layer the service tests cannot reach: how values are shaped on the way out.
 * The timestamp case is a regression guard. {@code creationDate} was first emitted as
 * epoch seconds, the awsJson1.1 default, but {@code Namespace.creationDate} carries
 * {@code TimestampFormatTrait(ISO_8601)} (other members of this model vary; check each). The AWS CLI accepted the number because
 * botocore coerces it, so an integration test asserting only "not null" stayed green while
 * strict SDKs rejected the response.
 */
class RedshiftServerlessJsonHandlerTest {
    @Test
    void managedNamespaceReturnsItsSecretArn() throws Exception {
        JsonNode response = (JsonNode) handler.handle("CreateNamespace", mapper.readTree(
                "{\"namespaceName\":\"managed-admin\",\"manageAdminPassword\":true}"), REGION).getEntity();
        assertTrue(response.path("namespace").path("adminPasswordSecretArn").isString(), response.toString());
    }

    @Test
    void restoreFromSnapshotEnablesManagedCredentialsWhenRequested() {
        body(handler.handle("CreateNamespace", parse(
                "{\"namespaceName\":\"restore-managed-ns\",\"adminUsername\":\"admin\","
                        + "\"adminUserPassword\":\"Initial123\"}"), REGION));
        body(handler.handle("CreateSnapshot", parse(
                "{\"snapshotName\":\"restore-managed-snap\",\"namespaceName\":\"restore-managed-ns\"}"), REGION));
        body(handler.handle("CreateWorkgroup", parse(
                "{\"workgroupName\":\"restore-managed-wg\",\"namespaceName\":\"restore-managed-ns\"}"), REGION));

        JsonNode restored = body(handler.handle("RestoreFromSnapshot", parse(
                "{\"namespaceName\":\"restore-managed-ns\",\"workgroupName\":\"restore-managed-wg\","
                        + "\"snapshotName\":\"restore-managed-snap\",\"manageAdminPassword\":true,"
                        + "\"adminPasswordSecretKmsKeyId\":\"arn:aws:kms:us-east-1:123456789012:key/managed\"}"),
                REGION));

        assertTrue(restored.path("namespace").path("adminPasswordSecretArn").isString(), restored.toString());
        assertEquals("arn:aws:kms:us-east-1:123456789012:key/managed",
                restored.path("namespace").path("adminPasswordSecretKmsKeyId").stringValue());
    }

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "123456789012";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private RedshiftServerlessJsonHandler handler;
    private RedshiftIamDbUserResolver iamDbUserResolver;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        AccountAwareStorageBackend<Namespace> store = AccountAwareStorageBackend.inMemory(ACCOUNT_ID);
        when(storageFactory.create(eq("redshiftserverless"), eq("redshiftserverless-namespaces.json"),
                any(TypeReference.class))).thenReturn((AccountAwareStorageBackend) store);

        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.buildArn(eq("redshift-serverless"), any(String.class), any(String.class)))
                .thenAnswer(invocation -> "arn:aws:redshift-serverless:"
                        + invocation.getArgument(1, String.class) + ":" + ACCOUNT_ID + ":"
                        + invocation.getArgument(2, String.class));
        AccountAwareStorageBackend<Workgroup> workgroupStore = AccountAwareStorageBackend.inMemory(ACCOUNT_ID);
        when(storageFactory.create(eq("redshiftserverless"), eq("redshiftserverless-workgroups.json"),
                any(TypeReference.class))).thenReturn((AccountAwareStorageBackend) workgroupStore);
        RedshiftServerlessEndpoints endpoints = mock(RedshiftServerlessEndpoints.class);
        when(endpoints.allocate()).thenReturn(new Endpoint("localhost", 7100));
        RedshiftServerlessRuntime runtime = mock(RedshiftServerlessRuntime.class);
        RedshiftServerlessRuntimeMocks.startWithoutDocker(runtime);
        when(runtime.issueCredential(any(), any(), any(), any(), anyInt())).thenAnswer(invocation ->
                new TempCredential(invocation.getArgument(3), "tempPassword1",
                        Instant.ofEpochSecond(1_800_000_000L), List.of()));
        iamDbUserResolver = mock(RedshiftIamDbUserResolver.class);
        when(iamDbUserResolver.resolveDbUser("AUTH")).thenReturn("IAM:alice");
        EmulatorConfig config = mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(storageFactory.create(eq("redshiftserverless"), eq("redshiftserverless-snapshots.json"),
                any(TypeReference.class))).thenReturn((AccountAwareStorageBackend)
                AccountAwareStorageBackend.inMemory(ACCOUNT_ID));
        when(config.storage().persistentPath()).thenReturn(System.getProperty("java.io.tmpdir"));
        when(storageFactory.create(eq("redshiftserverless"), eq("redshiftserverless-usagelimits.json"),
                any(TypeReference.class))).thenReturn((AccountAwareStorageBackend)
                AccountAwareStorageBackend.inMemory(ACCOUNT_ID));
        stubAdministrationStores(storageFactory);
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        Secret secret = new Secret();
        secret.setArn("arn:aws:secretsmanager:us-east-1:" + ACCOUNT_ID + ":secret:managed-admin-abcdef");
        when(secrets.createSecret(any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(secret);
        RedshiftServerlessService service = new RedshiftServerlessService(storageFactory, regionResolver,
                endpoints, runtime, config, new RedshiftServerlessAdminSecrets(secrets, mapper), false);
        AcmService acmService = mock(AcmService.class);
        RedshiftServerlessCustomDomainService customDomains =
                new RedshiftServerlessCustomDomainService(storageFactory, service, acmService);
        handler = new RedshiftServerlessJsonHandler(service, mapper, iamDbUserResolver,
                new RedshiftServerlessUsageLimitService(storageFactory, regionResolver, service),
                new RedshiftServerlessAdminJsonHandler(mapper,
                        new RedshiftServerlessResourcePolicyService(storageFactory, service, mapper),
                        new RedshiftServerlessEndpointAccessService(storageFactory, regionResolver, service),
                        customDomains,
                        new RedshiftServerlessSnapshotCopyService(storageFactory, regionResolver, service),
                        new RedshiftServerlessScheduledActionService(storageFactory, service,
                                mock(RedshiftServerlessScheduledActionAuthorizer.class), regionResolver)),
                customDomains, mock(RedshiftServerlessSharedSnapshots.class),
                mock(RedshiftServerlessTableRestoreService.class));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void stubAdministrationStores(StorageFactory storageFactory) {
        for (String file : List.of("resourcepolicies", "endpointaccess", "customdomains", "snapshotcopyconfigurations", "scheduledactions")) {
            when(storageFactory.create(eq("redshiftserverless"), eq("redshiftserverless-" + file + ".json"),
                    any(TypeReference.class))).thenReturn((AccountAwareStorageBackend)
                    AccountAwareStorageBackend.inMemory(ACCOUNT_ID));
        }
    }

    @Test
    void usageLimitShapeFollowsTheApiModel() {
        create("limit-ns");
        String workgroupArn = body(handler.handle("CreateWorkgroup",
                parse("{\"workgroupName\":\"limit-wg\",\"namespaceName\":\"limit-ns\"}"), REGION))
                .get("workgroup").get("workgroupArn").stringValue();

        JsonNode created = body(handler.handle("CreateUsageLimit", parse("{\"resourceArn\":\"" + workgroupArn
                + "\",\"usageType\":\"serverless-compute\",\"amount\":60}"), REGION)).get("usageLimit");

        assertTrue(created.get("amount").isIntegralNumber());
        assertEquals(60, created.get("amount").longValue());
        assertEquals("monthly", created.get("period").stringValue());
        assertEquals("log", created.get("breachAction").stringValue());
        assertEquals(workgroupArn, created.get("resourceArn").stringValue());
        assertTrue(created.get("usageLimitArn").stringValue().contains(":usagelimit/"));
        assertEquals(7, created.size());

        String id = created.get("usageLimitId").stringValue();
        JsonNode updated = body(handler.handle("UpdateUsageLimit",
                parse("{\"usageLimitId\":\"" + id + "\",\"amount\":90,\"breachAction\":\"deactivate\"}"), REGION))
                .get("usageLimit");
        assertEquals(90, updated.get("amount").longValue());
        assertEquals("deactivate", updated.get("breachAction").stringValue());

        JsonNode listed = body(handler.handle("ListUsageLimits",
                parse("{\"resourceArn\":\"" + workgroupArn + "\"}"), REGION));
        assertEquals(1, listed.get("usageLimits").size());
        assertFalse(listed.has("nextToken"));

        assertEquals(id, body(handler.handle("DeleteUsageLimit", parse("{\"usageLimitId\":\"" + id + "\"}"),
                REGION)).get("usageLimit").get("usageLimitId").stringValue());
        assertEquals(400, handler.handle("GetUsageLimit", parse("{\"usageLimitId\":\"" + id + "\"}"),
                REGION).getStatus());
    }

    @Test
    void usageLimitMembersOfTheWrongTypeAreRejectedNotIgnored() {
        create("typed-ns");
        String workgroupArn = body(handler.handle("CreateWorkgroup",
                parse("{\"workgroupName\":\"typed-wg\",\"namespaceName\":\"typed-ns\"}"), REGION))
                .get("workgroup").get("workgroupArn").stringValue();
        String base = "\"resourceArn\":\"" + workgroupArn + "\",\"usageType\":\"serverless-compute\",\"amount\":5";
        assertEquals(400, handler.handle("CreateUsageLimit", parse("{" + base + ",\"period\":3}"), REGION).getStatus());
        assertEquals(400, handler.handle("CreateUsageLimit", parse("{" + base + ",\"breachAction\":true}"),
                REGION).getStatus());
        assertEquals(400, handler.handle("CreateUsageLimit", parse(
                "{\"resourceArn\":7,\"usageType\":\"serverless-compute\",\"amount\":5}"), REGION).getStatus());
        // Nothing was stored by the rejected creates.
        assertEquals(0, body(handler.handle("ListUsageLimits", parse("{}"), REGION)).get("usageLimits").size());

        String id = body(handler.handle("CreateUsageLimit", parse("{" + base + "}"), REGION))
                .get("usageLimit").get("usageLimitId").stringValue();
        assertEquals(400, handler.handle("UpdateUsageLimit",
                parse("{\"usageLimitId\":\"" + id + "\",\"breachAction\":1}"), REGION).getStatus());
        assertEquals(400, handler.handle("ListUsageLimits", parse("{\"resourceArn\":7}"), REGION).getStatus());
        assertEquals(400, handler.handle("ListUsageLimits", parse("{\"usageType\":7}"), REGION).getStatus());
        assertEquals(400, handler.handle("ListUsageLimits", parse("{\"nextToken\":7}"), REGION).getStatus());
        assertEquals(400, handler.handle("GetUsageLimit", parse("{\"usageLimitId\":7}"), REGION).getStatus());
        assertEquals("log", body(handler.handle("GetUsageLimit", parse("{\"usageLimitId\":\"" + id + "\"}"),
                REGION)).get("usageLimit").get("breachAction").stringValue());
    }

    @Test
    void maxResultsMustBeAnIntegerThatFitsAnInt() {
        assertEquals(400, handler.handle("ListUsageLimits", parse("{\"maxResults\":1.5}"), REGION).getStatus());
        assertEquals(400, handler.handle("ListUsageLimits", parse("{\"maxResults\":3000000000}"), REGION).getStatus());
        assertEquals(400, handler.handle("ListUsageLimits", parse("{\"maxResults\":\"1\"}"), REGION).getStatus());
        assertEquals(200, handler.handle("ListUsageLimits", parse("{\"maxResults\":1}"), REGION).getStatus());
    }

    @Test
    void usageLimitAmountMustBeAnInteger() {
        assertEquals(400, handler.handle("CreateUsageLimit", parse(
                "{\"resourceArn\":\"arn\",\"usageType\":\"serverless-compute\",\"amount\":\"60\"}"),
                REGION).getStatus());
        assertEquals(400, handler.handle("CreateUsageLimit", parse(
                "{\"resourceArn\":\"arn\",\"usageType\":\"serverless-compute\",\"amount\":1.5}"),
                REGION).getStatus());
        assertEquals(400, handler.handle("CreateUsageLimit", parse(
                "{\"resourceArn\":\"arn\",\"usageType\":\"serverless-compute\",\"amount\":18446744073709551621}"),
                REGION).getStatus());
    }

    @Test
    void workgroupTimestampIsAnIso8601StringAndTheShapeFollowsTheApiModel() {
        create("shape-ns");

        JsonNode workgroup = body(handler.handle("CreateWorkgroup", parse("""
                {"workgroupName":"shape-wg","namespaceName":"shape-ns","baseCapacity":32,"maxCapacity":64,
                 "configParameters":[{"parameterKey":"datestyle","parameterValue":"ISO, MDY"}],
                 "securityGroupIds":["sg-1"],"subnetIds":["subnet-1"],
                 "pricePerformanceTarget":{"status":"ENABLED","level":50},
                 "tags":[{"key":"env","value":"dev"}]}
                """), REGION)).get("workgroup");

        assertTrue(workgroup.get("creationDate").isString());
        assertTrue(workgroup.get("creationDate").stringValue()
                .matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"));
        assertEquals("shape-wg", workgroup.get("workgroupName").stringValue());
        assertEquals("shape-ns", workgroup.get("namespaceName").stringValue());
        assertEquals("AVAILABLE", workgroup.get("status").stringValue());
        assertEquals(32, workgroup.get("baseCapacity").intValue());
        assertEquals(64, workgroup.get("maxCapacity").intValue());
        assertEquals(5439, workgroup.get("port").intValue());
        assertEquals("localhost", workgroup.get("endpoint").get("address").stringValue());
        assertEquals(7100, workgroup.get("endpoint").get("port").intValue());
        assertEquals("datestyle", workgroup.get("configParameters").get(0).get("parameterKey").stringValue());
        assertEquals("sg-1", workgroup.get("securityGroupIds").get(0).stringValue());
        assertEquals(50, workgroup.get("pricePerformanceTarget").get("level").intValue());
        assertEquals("ENABLED", workgroup.get("pricePerformanceTarget").get("status").stringValue());
        assertTrue(workgroup.get("workgroupArn").stringValue().contains(":workgroup/"));
        assertFalse(workgroup.has("pendingTrackName"));
        assertFalse(workgroup.has("workgroupVersion"));
    }

    @Test
    void getCredentialsReturnsEpochSecondNumbersAndTheCallersDatabaseUser() {
        create("cred-shape-ns");
        body(handler.handle("CreateWorkgroup",
                parse("{\"workgroupName\":\"cred-shape-wg\",\"namespaceName\":\"cred-shape-ns\"}"), REGION));

        JsonNode credentials = body(handler.handle("GetCredentials",
                parse("{\"workgroupName\":\"cred-shape-wg\",\"dbName\":\"dev\",\"durationSeconds\":1800}"),
                REGION, "AUTH"));

        assertEquals("IAM:alice", credentials.get("dbUser").stringValue());
        assertEquals("tempPassword1", credentials.get("dbPassword").stringValue());
        assertTrue(credentials.get("expiration").isNumber(),
                "expiration has no timestamp trait, so it is epoch seconds as a JSON number");
        assertEquals(1_800_000_000L, credentials.get("expiration").longValue());
        assertEquals(1_800_000_000L, credentials.get("nextRefreshTime").longValue());
    }

    @Test
    void getCredentialsAcceptsACustomDomainNameInPlaceOfWorkgroupName() {
        create("cred-dom-ns");
        body(handler.handle("CreateWorkgroup",
                parse("{\"workgroupName\":\"cred-dom-wg\",\"namespaceName\":\"cred-dom-ns\"}"), REGION));
        body(handler.handle("CreateCustomDomainAssociation",
                parse("{\"workgroupName\":\"cred-dom-wg\",\"customDomainName\":\"db.example.com\","
                        + "\"customDomainCertificateArn\":\"arn:aws:acm:us-east-1:123456789012:certificate/11111111-2222-3333-4444-555555555555\"}"),
                REGION));

        JsonNode credentials = body(handler.handle("GetCredentials",
                parse("{\"customDomainName\":\"db.example.com\",\"dbName\":\"dev\",\"durationSeconds\":1800}"),
                REGION, "AUTH"));

        assertEquals("IAM:alice", credentials.get("dbUser").stringValue());
        assertEquals("tempPassword1", credentials.get("dbPassword").stringValue());
        assertEquals(1_800_000_000L, credentials.get("expiration").longValue());
    }

    @Test
    void getCredentialsRejectsInvalidParametersAndUnknownTargets() {
        create("cred-err-ns");
        body(handler.handle("CreateWorkgroup",
                parse("{\"workgroupName\":\"cred-err-wg\",\"namespaceName\":\"cred-err-ns\"}"), REGION));

        Response tooShort = handler.handle("GetCredentials",
                parse("{\"workgroupName\":\"cred-err-wg\",\"durationSeconds\":60}"), REGION, "AUTH");
        assertEquals(400, tooShort.getStatus());
        assertEquals("ValidationException", errorType(tooShort));

        Response wrongType = handler.handle("GetCredentials",
                parse("{\"workgroupName\":\"cred-err-wg\",\"durationSeconds\":\"900\"}"), REGION, "AUTH");
        assertEquals(400, wrongType.getStatus());

        Response missingWorkgroup = handler.handle("GetCredentials",
                parse("{\"workgroupName\":\"absent-wg\"}"), REGION, "AUTH");
        assertEquals(400, missingWorkgroup.getStatus());
        assertEquals("ResourceNotFoundException", errorType(missingWorkgroup));

        Response missingDomain = handler.handle("GetCredentials",
                parse("{\"customDomainName\":\"absent.example.com\"}"), REGION, "AUTH");
        assertEquals(400, missingDomain.getStatus());
        assertEquals("ResourceNotFoundException", errorType(missingDomain));

        Response both = handler.handle("GetCredentials",
                parse("{\"workgroupName\":\"cred-err-wg\",\"customDomainName\":\"wg.example.com\"}"), REGION, "AUTH");
        assertEquals(400, both.getStatus());
        assertEquals("ValidationException", errorType(both));

        Response neither = handler.handle("GetCredentials", parse("{}"), REGION, "AUTH");
        assertEquals(400, neither.getStatus());
        assertEquals("ValidationException", errorType(neither));

        Response badDomain = handler.handle("GetCredentials",
                parse("{\"customDomainName\":\"-bad\"}"), REGION, "AUTH");
        assertEquals(400, badDomain.getStatus());
        assertEquals("ValidationException", errorType(badDomain));
    }

    @Test
    void theAdminPasswordIsAcceptedOnCreateAndUpdateAndNeverReturned() {
        JsonNode created = body(handler.handle("CreateNamespace",
                parse("{\"namespaceName\":\"pw-shape-ns\",\"adminUsername\":\"root\",\"adminUserPassword\":\"Secret123\"}"),
                REGION)).get("namespace");
        assertFalse(created.has("adminUserPassword"));

        JsonNode updated = body(handler.handle("UpdateNamespace",
                parse("{\"namespaceName\":\"pw-shape-ns\",\"adminUserPassword\":\"Changed123\"}"), REGION))
                .get("namespace");
        assertFalse(updated.has("adminUserPassword"));
    }

    @Test
    void listWorkgroupsReturnsTheWorkgroupsMember() {
        create("list-shape-ns");
        body(handler.handle("CreateWorkgroup",
                parse("{\"workgroupName\":\"list-shape-wg\",\"namespaceName\":\"list-shape-ns\"}"), REGION));

        JsonNode listed = body(handler.handle("ListWorkgroups", mapper.createObjectNode(), REGION));

        assertEquals("list-shape-wg", listed.get("workgroups").get(0).get("workgroupName").stringValue());
        assertFalse(listed.has("nextToken"));
    }

    @Test
    void listWorkgroupsFiltersByOwnerAccount() {
        create("list-owner-ns");
        body(handler.handle("CreateWorkgroup",
                parse("{\"workgroupName\":\"list-owner-wg\",\"namespaceName\":\"list-owner-ns\"}"), REGION));

        JsonNode foreign = body(handler.handle("ListWorkgroups",
                parse("{\"ownerAccount\":\"999999999999\"}"), REGION));
        assertEquals(0, foreign.path("workgroups").size());
        assertFalse(foreign.has("nextToken"));

        JsonNode owned = body(handler.handle("ListWorkgroups",
                parse("{\"ownerAccount\":\"" + ACCOUNT_ID + "\"}"), REGION));
        assertEquals("list-owner-wg", owned.path("workgroups").get(0).path("workgroupName").stringValue());
    }

    @Test
    void wrongTypedWorkgroupMembersAreRejected() {
        create("typed-ns");
        for (String member : new String[] {
                "\"baseCapacity\":\"32\"", "\"baseCapacity\":3.5", "\"port\":\"5439\"",
                "\"publiclyAccessible\":\"true\"", "\"enhancedVpcRouting\":1",
                "\"configParameters\":\"datestyle\"", "\"configParameters\":[\"datestyle\"]",
                "\"pricePerformanceTarget\":\"ENABLED\"", "\"securityGroupIds\":\"sg-1\"",
                "\"subnetIds\":[7]", "\"tags\":\"env=dev\""}) {
            Response response = handler.handle("CreateWorkgroup", parse(
                    "{\"workgroupName\":\"typed-wg\",\"namespaceName\":\"typed-ns\"," + member + "}"), REGION);

            assertEquals(400, response.getStatus(), member + " must be rejected");
            assertEquals("ValidationException", errorType(response), member);
        }
    }

    @Test
    void updateWorkgroupKeepsOmittedMembersAndReportsAPendingTrack() {
        create("upd-shape-ns");
        body(handler.handle("CreateWorkgroup",
                parse("{\"workgroupName\":\"upd-shape-wg\",\"namespaceName\":\"upd-shape-ns\",\"baseCapacity\":32}"),
                REGION));

        JsonNode updated = body(handler.handle("UpdateWorkgroup",
                parse("{\"workgroupName\":\"upd-shape-wg\",\"trackName\":\"trailing\"}"), REGION)).get("workgroup");

        assertEquals(32, updated.get("baseCapacity").intValue());
        assertEquals("current", updated.get("trackName").stringValue());
        assertEquals("trailing", updated.get("pendingTrackName").stringValue());
    }

    @Test
    void deleteWorkgroupReturnsTheDeletedWorkgroupInTheDeletingState() {
        create("del-shape-ns");
        body(handler.handle("CreateWorkgroup",
                parse("{\"workgroupName\":\"del-shape-wg\",\"namespaceName\":\"del-shape-ns\"}"), REGION));

        JsonNode deleted = body(handler.handle("DeleteWorkgroup",
                request("workgroupName", "del-shape-wg"), REGION)).get("workgroup");

        assertEquals("DELETING", deleted.get("status").stringValue());
        Response missing = handler.handle("GetWorkgroup", request("workgroupName", "del-shape-wg"), REGION);
        assertEquals(400, missing.getStatus());
        assertEquals("ResourceNotFoundException", errorType(missing));
    }

    @Test
    void creationDateIsAnIso8601StringNotEpochSeconds() {
        JsonNode namespace = body(create("timestamp-ns")).get("namespace");

        JsonNode creationDate = namespace.get("creationDate");
        assertTrue(creationDate.isString(),
                "creationDate must be a JSON string; a number is what strict SDKs reject");
        assertTrue(creationDate.stringValue().matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"),
                "unexpected creationDate shape: " + creationDate.stringValue());
        // Parsed by the same ISO-8601 reader an SDK uses, so a well-formed string carrying a
        // wrong offset or a stale clock cannot pass on shape alone.
        Instant parsed = Instant.parse(creationDate.stringValue());
        assertTrue(Duration.between(parsed, Instant.now()).abs().toMinutes() < 5,
                "creationDate is not close to now, check the zone offset: " + creationDate.stringValue());
    }

    @Test
    void creationDateSurvivesAReadBackThroughGetNamespace() {
        create("reread-ns");
        JsonNode fetched = body(handler.handle("GetNamespace", request("namespaceName", "reread-ns"), REGION));
        assertTrue(fetched.get("namespace").get("creationDate").isString());
    }

    @Test
    void listNamespacesEmitsNextTokenOnlyWhenAPageRemains() {
        create("page-one-ns");
        create("page-two-ns");

        ObjectNode paged = request("maxResults", null);
        paged.put("maxResults", 1);
        JsonNode firstPage = body(handler.handle("ListNamespaces", paged, REGION));
        assertEquals(1, firstPage.get("namespaces").size());
        assertTrue(firstPage.hasNonNull("nextToken"), "a remaining page must advertise nextToken");

        ObjectNode second = mapper.createObjectNode();
        second.put("maxResults", 1);
        second.put("nextToken", firstPage.get("nextToken").stringValue());
        JsonNode lastPage = body(handler.handle("ListNamespaces", second, REGION));
        assertEquals(1, lastPage.get("namespaces").size());
        assertFalse(lastPage.has("nextToken"), "the final page must not advertise nextToken");
    }

    @Test
    void aStringMaxResultsIsAValidationExceptionEvenWhenItLooksLikeANumber() {
        // "12" is the case that actually pins the type guard. A non-numeric string such as
        // "twelve" coerces to 0 through asInt() and is rejected downstream by the pagination
        // bound anyway, so it cannot tell a present guard from an absent one.
        for (String malformed : new String[] {"twelve", "12"}) {
            ObjectNode bad = mapper.createObjectNode();
            bad.put("maxResults", malformed);

            Response response = handler.handle("ListNamespaces", bad, REGION);

            assertEquals(400, response.getStatus(), "maxResults=\"" + malformed + "\" must be rejected");
            assertEquals("ValidationException", errorType(response),
                    "maxResults=\"" + malformed + "\" must be a ValidationException");
        }
    }

    @Test
    void anUnknownActionIsReportedAsUnknownOperation() {
        Response response = handler.handle("NoSuchOperation", mapper.createObjectNode(), REGION);

        assertEquals(400, response.getStatus());
        assertEquals("UnknownOperationException", errorType(response));
    }

    @Test
    void aModeledActionWithoutAnImplementationIsStillAnUnknownOperation() {
        Response response = handler.handle("ConvertRecoveryPointToSnapshot", mapper.createObjectNode(), REGION);

        assertEquals(400, response.getStatus());
        assertEquals("UnknownOperationException", errorType(response));
    }

    @Test
    void aRequestBreakingTheModelConstraintsIsRejectedWithoutChangingState() {
        Response badEnum = handler.handle("CreateNamespace",
                parse("{\"namespaceName\":\"state-ns\",\"logExports\":[\"nope\"]}"), REGION);
        Response missingNamespace = handler.handle("CreateWorkgroup", parse("{\"workgroupName\":\"state-wg\"}"), REGION);
        Response missingName = handler.handle("GetWorkgroup", parse("{}"), REGION);

        assertEquals("ValidationException", errorType(badEnum));
        assertEquals("ValidationException", errorType(missingNamespace));
        assertEquals("ValidationException", errorType(missingName));
        assertEquals("ResourceNotFoundException", errorType(
                handler.handle("GetNamespace", parse("{\"namespaceName\":\"state-ns\"}"), REGION)));
        assertEquals(0, body(handler.handle("ListWorkgroups", parse("{}"), REGION)).get("workgroups").size());
    }

    @Test
    void aNonStringPageTokenIsRejectedInsteadOfRestartingTheListing() {
        for (String action : new String[] {"ListNamespaces", "ListWorkgroups", "ListSnapshots", "ListUsageLimits"}) {
            Response response = handler.handle(action, parse("{\"nextToken\":12345678}"), REGION);

            assertEquals("ValidationException", errorType(response), action);
        }
    }

    @Test
    void aTagWithANonStringKeyOrValueIsRejectedInsteadOfCoerced() {
        String arn = body(handler.handle("CreateNamespace", parse("{\"namespaceName\":\"tag-ns\"}"), REGION))
                .get("namespace").get("namespaceArn").stringValue();

        for (String tag : new String[] {"{\"key\":123,\"value\":\"v\"}", "{\"key\":\"k\",\"value\":false}"}) {
            Response response = handler.handle("TagResource",
                    parse("{\"resourceArn\":\"" + arn + "\",\"tags\":[" + tag + "]}"), REGION);

            assertEquals("ValidationException", errorType(response), tag);
        }
        assertEquals(0, body(handler.handle("ListTagsForResource", parse("{\"resourceArn\":\"" + arn + "\"}"), REGION))
                .get("tags").size());
    }

    @Test
    void aPresentCollectionMemberOfTheWrongTypeIsRejectedPerMember() {
        create("wrong-type-ns");

        for (String member : new String[] {"iamRoles", "logExports"}) {
            for (String malformed : new String[] {"\"a-string\"", "7", "{\"k\":\"v\"}", "true"}) {
                ObjectNode request = (ObjectNode) parse(
                        "{\"namespaceName\":\"wrong-type-ns\"," + quoted(member) + ":" + malformed + "}");

                Response response = handler.handle("UpdateNamespace", request, REGION);

                assertEquals(400, response.getStatus(),
                        member + "=" + malformed + " must not be accepted");
                assertEquals("ValidationException", errorType(response),
                        member + "=" + malformed + " must be a ValidationException");
            }
        }
    }

    @Test
    void aWrongTypedCollectionIsNotSilentlyTreatedAsOmitted() {
        ObjectNode created = (ObjectNode) parse("{\"namespaceName\":\"not-omitted-ns\","
                + "\"adminUsername\":\"admin\",\"iamRoles\":[\"arn:aws:iam::000000000000:role/one\"]}");
        body(handler.handle("CreateNamespace", created, REGION));

        Response response = handler.handle("UpdateNamespace",
                (ObjectNode) parse("{\"namespaceName\":\"not-omitted-ns\",\"iamRoles\":\"role/one\"}"), REGION);

        assertEquals(400, response.getStatus(),
                "a malformed iamRoles must fail the request, not quietly keep the stored roles");
        JsonNode unchanged = body(handler.handle("GetNamespace",
                request("namespaceName", "not-omitted-ns"), REGION)).get("namespace");
        assertEquals(1, unchanged.get("iamRoles").size(), "the rejected update must not have applied");
    }

    @Test
    void nonStringElementsInACollectionAreRejected() {
        create("bad-element-ns");

        Response response = handler.handle("UpdateNamespace",
                (ObjectNode) parse("{\"namespaceName\":\"bad-element-ns\",\"iamRoles\":[7]}"), REGION);

        assertEquals(400, response.getStatus());
        assertEquals("ValidationException", errorType(response));
    }

    @Test
    void aWrongTypedTagsOrTagKeysMemberIsRejected() {
        JsonNode namespace = body(create("tag-type-ns")).get("namespace");
        String arn = namespace.get("namespaceArn").stringValue();

        Response tagged = handler.handle("TagResource",
                (ObjectNode) parse("{\"resourceArn\":" + quoted(arn) + ",\"tags\":\"env=dev\"}"), REGION);
        assertEquals(400, tagged.getStatus());
        assertEquals("ValidationException", errorType(tagged));

        Response untagged = handler.handle("UntagResource",
                (ObjectNode) parse("{\"resourceArn\":" + quoted(arn) + ",\"tagKeys\":\"env\"}"), REGION);
        assertEquals(400, untagged.getStatus());
        assertEquals("ValidationException", errorType(untagged));
    }

    private JsonNode parse(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException("bad test fixture: " + json, e);
        }
    }

    private static String quoted(String value) {
        return '"' + value + '"';
    }

    private Response create(String namespaceName) {
        ObjectNode request = request("namespaceName", namespaceName);
        request.put("adminUsername", "admin");
        return handler.handle("CreateNamespace", request, REGION);
    }

    private ObjectNode request(String field, String value) {
        ObjectNode request = mapper.createObjectNode();
        if (value != null) {
            request.put(field, value);
        }
        return request;
    }

    @Test
    void indefiniteSnapshotRetentionIsReturnedOnCreateGetAndList() {
        create("retention-handler-ns");
        for (String name : List.of("default-retention", "explicit-retention", "finite-retention")) {
            ObjectNode createRequest = request("snapshotName", name);
            createRequest.put("namespaceName", "retention-handler-ns");
            if ("explicit-retention".equals(name)) {
                createRequest.put("retentionPeriod", -1);
            } else if ("finite-retention".equals(name)) {
                createRequest.put("retentionPeriod", 30);
            }
            int expected = "finite-retention".equals(name) ? 30 : -1;
            JsonNode created = body(handler.handle("CreateSnapshot", createRequest, REGION)).get("snapshot");
            assertEquals(expected, created.path("snapshotRetentionPeriod").asInt());
            JsonNode fetched = body(handler.handle("GetSnapshot", request("snapshotName", name), REGION))
                    .get("snapshot");
            assertEquals(expected, fetched.path("snapshotRetentionPeriod").asInt());
            assertEquals(expected == -1, fetched.path("snapshotRemainingDays").isMissingNode());
        }

        JsonNode listed = body(handler.handle("ListSnapshots", request("namespaceName", "retention-handler-ns"),
                REGION)).get("snapshots");
        assertEquals(3, listed.size());
        for (JsonNode snapshot : listed) {
            int expected = "finite-retention".equals(snapshot.path("snapshotName").asString()) ? 30 : -1;
            assertEquals(expected, snapshot.path("snapshotRetentionPeriod").asInt());
        }
    }

    @Test
    void updateSnapshotReturnsTheUpdatedSnapshotAndRejectsABadRetention() {
        create("upd-handler-ns");
        body(handler.handle("CreateSnapshot",
                parse("{\"snapshotName\":\"upd-handler\",\"namespaceName\":\"upd-handler-ns\",\"retentionPeriod\":7}"),
                REGION));

        JsonNode updated = body(handler.handle("UpdateSnapshot",
                parse("{\"snapshotName\":\"upd-handler\",\"retentionPeriod\":45}"), REGION)).get("snapshot");
        assertEquals("upd-handler", updated.get("snapshotName").stringValue());
        assertEquals(45, updated.get("snapshotRetentionPeriod").intValue());
        assertEquals(45, updated.get("snapshotRemainingDays").intValue());

        JsonNode indefinite = body(handler.handle("UpdateSnapshot",
                parse("{\"snapshotName\":\"upd-handler\",\"retentionPeriod\":-1}"), REGION)).get("snapshot");
        assertEquals(-1, indefinite.path("snapshotRetentionPeriod").asInt());
        assertTrue(indefinite.path("snapshotRemainingDays").isMissingNode());

        assertEquals(400, handler.handle("UpdateSnapshot",
                parse("{\"snapshotName\":\"upd-handler\",\"retentionPeriod\":0}"), REGION).getStatus());
        assertEquals(400, handler.handle("UpdateSnapshot",
                parse("{\"snapshotName\":\"missing-snap\",\"retentionPeriod\":5}"), REGION).getStatus());
    }

    private JsonNode body(Response response) {
        assertEquals(200, response.getStatus(), "expected a successful response, got " + response.getEntity());
        return mapper.valueToTree(response.getEntity());
    }

    private String errorType(Response response) {
        return mapper.valueToTree(response.getEntity()).path("__type").asString(null);
    }
}
