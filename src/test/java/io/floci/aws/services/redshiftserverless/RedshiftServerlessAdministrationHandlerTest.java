package io.floci.aws.services.redshiftserverless;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.redshift.RedshiftIamDbUserResolver;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.testing.RedshiftServerlessRuntimeMocks;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Covers the metadata-only Redshift Serverless actions through the handler, so both the stored
 * behavior and the response shape the SDKs deserialize are checked.
 */
class RedshiftServerlessAdministrationHandlerTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "123456789012";
    private static final String CERTIFICATE_ARN =
            "arn:aws:acm:us-east-1:123456789012:certificate/11111111-2222-3333-4444-555555555555";
    private static final String REPLACEMENT_CERTIFICATE_ARN =
            "arn:aws:acm:us-east-1:123456789012:certificate/99999999-2222-3333-4444-555555555555";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private RedshiftServerlessJsonHandler handler;
    private RedshiftServerlessService serverlessService;
    private Certificate testCert;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        for (String file : List.of("namespaces", "workgroups", "snapshots", "usagelimits", "resourcepolicies",
                "endpointaccess", "customdomains", "snapshotcopyconfigurations", "scheduledactions")) {
            when(storageFactory.create(eq("redshiftserverless"), eq("redshiftserverless-" + file + ".json"),
                any(TypeReference.class))).thenReturn((AccountAwareStorageBackend)
                AccountAwareStorageBackend.inMemory(ACCOUNT_ID));
        }
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        when(regionResolver.buildArn(eq("redshift-serverless"), any(String.class), any(String.class)))
                .thenAnswer(invocation -> "arn:aws:redshift-serverless:"
                        + invocation.getArgument(1, String.class) + ":" + ACCOUNT_ID + ":"
                        + invocation.getArgument(2, String.class));
        when(regionResolver.buildArn(eq("redshift-serverless"), any(String.class), any(String.class),
                any(String.class)))
                .thenAnswer(invocation -> "arn:aws:redshift-serverless:"
                        + invocation.getArgument(1, String.class) + ":" + invocation.getArgument(2, String.class)
                        + ":" + invocation.getArgument(3, String.class));
        RedshiftServerlessEndpoints endpoints = mock(RedshiftServerlessEndpoints.class);
        when(endpoints.allocate()).thenReturn(new Endpoint("localhost", 7100));
        RedshiftServerlessRuntime runtime = mock(RedshiftServerlessRuntime.class);
        RedshiftServerlessRuntimeMocks.startWithoutDocker(runtime);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(System.getProperty("java.io.tmpdir"));
        serverlessService =
                new RedshiftServerlessService(storageFactory, regionResolver, endpoints, runtime, config);

        AcmService acmService = mock(AcmService.class);
        testCert = new Certificate();
        testCert.setArn(CERTIFICATE_ARN);
        testCert.setNotAfter(Instant.parse("2028-06-15T12:00:00Z"));
        when(acmService.describeCertificate(eq(CERTIFICATE_ARN), any())).thenReturn(testCert);
        Certificate replacementCert = new Certificate();
        replacementCert.setArn(REPLACEMENT_CERTIFICATE_ARN);
        replacementCert.setNotAfter(Instant.parse("2029-01-01T00:00:00Z"));
        when(acmService.describeCertificate(eq(REPLACEMENT_CERTIFICATE_ARN), any())).thenReturn(replacementCert);

        RedshiftServerlessCustomDomainService customDomains =
                new RedshiftServerlessCustomDomainService(storageFactory, serverlessService, acmService);
        handler = new RedshiftServerlessJsonHandler(serverlessService, mapper, mock(RedshiftIamDbUserResolver.class),
                new RedshiftServerlessUsageLimitService(storageFactory, regionResolver, serverlessService),
                new RedshiftServerlessAdminJsonHandler(mapper,
                        new RedshiftServerlessResourcePolicyService(storageFactory, serverlessService, mapper),
                        new RedshiftServerlessEndpointAccessService(storageFactory, regionResolver, serverlessService),
                        customDomains,
                        new RedshiftServerlessSnapshotCopyService(storageFactory, regionResolver, serverlessService),
                        new RedshiftServerlessScheduledActionService(storageFactory, serverlessService,
                                mock(RedshiftServerlessScheduledActionAuthorizer.class), regionResolver)),
                customDomains, mock(RedshiftServerlessSharedSnapshots.class),
                mock(RedshiftServerlessTableRestoreService.class));
    }

    @Test
    void resourcePolicyIsStoredPerSnapshotAndDroppedWithIt() {
        String snapshotArn = snapshot("policy-ns", "policy-snap");
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

        JsonNode put = ok("PutResourcePolicy", "{\"resourceArn\":\"" + snapshotArn + "\",\"policy\":"
                + mapper.valueToTree(policy) + "}").get("resourcePolicy");
        assertEquals(snapshotArn, put.get("resourceArn").stringValue());
        assertEquals(policy, put.get("policy").stringValue());
        assertEquals(policy, ok("GetResourcePolicy", "{\"resourceArn\":\"" + snapshotArn + "\"}")
                .get("resourcePolicy").get("policy").stringValue());

        assertEquals("ValidationException", errorType("PutResourcePolicy",
                "{\"resourceArn\":\"" + snapshotArn + "\",\"policy\":\"not json\"}"));
        assertEquals("ValidationException", errorType("PutResourcePolicy",
                "{\"resourceArn\":\"" + snapshotArn + "\",\"policy\":\"{}\\ngarbage\"}"));
        assertEquals("ValidationException", errorType("PutResourcePolicy",
                "{\"resourceArn\":\"" + snapshotArn + "\",\"policy\":\"{}{}\"}"));
        assertEquals("ResourceNotFoundException", errorType("PutResourcePolicy",
                "{\"resourceArn\":\"arn:aws:redshift-serverless:us-east-1:" + ACCOUNT_ID
                        + ":snapshot/missing\",\"policy\":" + mapper.valueToTree(policy) + "}"));
        assertEquals("ValidationException", errorType("PutResourcePolicy",
                "{\"resourceArn\":\"arn:aws:redshift-serverless:us-east-1:999999999999:snapshot/x\",\"policy\":"
                        + mapper.valueToTree(policy) + "}"));
        assertEquals("resourceArn does not identify a snapshot in this account and Region.",
                errorMessage("PutResourcePolicy",
                        "{\"resourceArn\":\"arn:aws:redshift-serverless:us-east-1:999999999999:snapshot/x\",\"policy\":"
                                + mapper.valueToTree(policy) + "}"));
        assertEquals("ValidationException", errorType("PutResourcePolicy",
                "{\"policy\":" + mapper.valueToTree(policy) + "}"));
        assertEquals("ValidationException", errorType("PutResourcePolicy",
                "{\"resourceArn\":\"" + snapshotArn + "\"}"));
        assertEquals("ValidationException", errorType("GetResourcePolicy",
                "{\"resourceArn\":\"arn:aws:redshift-serverless:us-east-1:999999999999:snapshot/x\"}"));
        assertEquals("resourceArn does not identify a snapshot in this account and Region.",
                errorMessage("GetResourcePolicy",
                        "{\"resourceArn\":\"arn:aws:redshift-serverless:us-east-1:999999999999:snapshot/x\"}"));
        assertEquals("ValidationException", errorType("DeleteResourcePolicy",
                "{\"resourceArn\":\"arn:aws:redshift-serverless:us-east-1:999999999999:snapshot/x\"}"));
        assertEquals("resourceArn does not identify a snapshot in this account and Region.",
                errorMessage("DeleteResourcePolicy",
                        "{\"resourceArn\":\"arn:aws:redshift-serverless:us-east-1:999999999999:snapshot/x\"}"));
        assertEquals("ValidationException", errorType("GetResourcePolicy",
                "{\"resourceArn\":\"arn:aws:redshift-serverless:us-east-1:" + ACCOUNT_ID + ":workgroup/x\"}"));
        assertEquals("resourceArn does not identify a snapshot in this account and Region.",
                errorMessage("GetResourcePolicy",
                        "{\"resourceArn\":\"arn:aws:redshift-serverless:us-east-1:" + ACCOUNT_ID + ":workgroup/x\"}"));
        assertEquals("ValidationException", errorType("DeleteResourcePolicy",
                "{\"resourceArn\":\"arn:aws:redshift-serverless:us-east-1:" + ACCOUNT_ID + ":workgroup/x\"}"));
        assertEquals("resourceArn does not identify a snapshot in this account and Region.",
                errorMessage("DeleteResourcePolicy",
                        "{\"resourceArn\":\"arn:aws:redshift-serverless:us-east-1:" + ACCOUNT_ID + ":workgroup/x\"}"));
        assertEquals("ValidationException", errorType("GetResourcePolicy", "{}"));
        assertEquals("ValidationException", errorType("DeleteResourcePolicy", "{}"));

        assertEquals(0, ok("DeleteResourcePolicy", "{\"resourceArn\":\"" + snapshotArn + "\"}").size());
        assertEquals("ResourceNotFoundException",
                errorType("GetResourcePolicy", "{\"resourceArn\":\"" + snapshotArn + "\"}"));

        ok("PutResourcePolicy", "{\"resourceArn\":\"" + snapshotArn + "\",\"policy\":"
                + mapper.valueToTree(policy) + "}");
        ok("DeleteSnapshot", "{\"snapshotName\":\"policy-snap\"}");
        assertEquals("ResourceNotFoundException",
                errorType("GetResourcePolicy", "{\"resourceArn\":\"" + snapshotArn + "\"}"));
    }

    @Test
    void endpointAccessFollowsTheApiModelAndTheWorkgroupLifecycle() {
        workgroup("ep-ns", "ep-wg");

        JsonNode created = ok("CreateEndpointAccess", "{\"endpointName\":\"ep-one\",\"workgroupName\":\"ep-wg\","
                + "\"subnetIds\":[\"subnet-a\",\"subnet-b\"],\"vpcSecurityGroupIds\":[\"sg-1\"]}").get("endpoint");
        assertEquals("ep-one", created.get("endpointName").stringValue());
        assertEquals("ep-wg", created.get("workgroupName").stringValue());
        assertEquals("ACTIVE", created.get("endpointStatus").stringValue());
        assertEquals("localhost", created.get("address").stringValue());
        assertEquals(7100, created.get("port").intValue());
        assertTrue(created.get("endpointCreateTime").stringValue().matches("\\d{4}-\\d{2}-\\d{2}T.*Z"));
        assertTrue(created.get("endpointArn").stringValue().contains(":managedvpcendpoint/"));
        assertEquals(2, created.get("subnetIds").size());
        assertEquals(2, created.get("vpcEndpoint").get("networkInterfaces").size());
        assertEquals("subnet-a", created.get("vpcEndpoint").get("networkInterfaces").get(0).get("subnetId").stringValue());
        assertEquals("sg-1", created.get("vpcSecurityGroups").get(0).get("vpcSecurityGroupId").stringValue());
        assertEquals("active", created.get("vpcSecurityGroups").get(0).get("status").stringValue());

        assertEquals("ConflictException", errorType("CreateEndpointAccess",
                "{\"endpointName\":\"ep-one\",\"workgroupName\":\"ep-wg\",\"subnetIds\":[\"subnet-a\"],"
                        + "\"vpcSecurityGroupIds\":[\"sg-1\"]}"));
        assertEquals("ValidationException", errorType("CreateEndpointAccess",
                "{\"endpointName\":\"ep-two\",\"workgroupName\":\"ep-wg\"}"));
        assertEquals("ValidationException", errorType("CreateEndpointAccess",
                "{\"endpointName\":\"ep-two\",\"workgroupName\":\"ep-wg\",\"subnetIds\":[]}"));
        assertEquals("ValidationException", errorType("CreateEndpointAccess",
                "{\"endpointName\":\"ep-two\",\"workgroupName\":\"ep-wg\",\"subnetIds\":null}"));
        assertEquals("ValidationException", errorType("CreateEndpointAccess",
                "{\"endpointName\":\"ep-two\",\"workgroupName\":\"\",\"subnetIds\":[\"subnet-a\"]}"));
        assertEquals("ResourceNotFoundException", errorType("CreateEndpointAccess",
                "{\"endpointName\":\"ep-two\",\"workgroupName\":\"nope\",\"subnetIds\":[\"subnet-a\"],"
                        + "\"vpcSecurityGroupIds\":[\"sg-1\"]}"));

        JsonNode noSgUpdate = ok("UpdateEndpointAccess",
                "{\"endpointName\":\"ep-one\"}").get("endpoint");
        assertEquals(1, noSgUpdate.get("vpcSecurityGroups").size());
        assertEquals("sg-1", noSgUpdate.get("vpcSecurityGroups").get(0).get("vpcSecurityGroupId").stringValue());

        JsonNode nullSgUpdate = ok("UpdateEndpointAccess",
                "{\"endpointName\":\"ep-one\",\"vpcSecurityGroupIds\":null}").get("endpoint");
        assertEquals(1, nullSgUpdate.get("vpcSecurityGroups").size());
        assertEquals("sg-1", nullSgUpdate.get("vpcSecurityGroups").get(0).get("vpcSecurityGroupId").stringValue());

        JsonNode updated = ok("UpdateEndpointAccess",
                "{\"endpointName\":\"ep-one\",\"vpcSecurityGroupIds\":[\"sg-2\",\"sg-3\"]}").get("endpoint");
        assertEquals(2, updated.get("vpcSecurityGroups").size());
        assertEquals(1, ok("ListEndpointAccess", "{\"workgroupName\":\"ep-wg\"}").get("endpoints").size());
        assertEquals(0, ok("ListEndpointAccess", "{\"workgroupName\":\"other\"}").get("endpoints").size());
        assertEquals(0, ok("ListEndpointAccess", "{\"vpcId\":\"vpc-1\"}").get("endpoints").size());
        assertEquals("ValidationException", errorType("ListEndpointAccess", "{\"maxResults\":0}"));
        assertEquals("ValidationException", errorType("ListEndpointAccess", "{\"maxResults\":101}"));
        assertEquals("ValidationException", errorType("ListEndpointAccess", "{\"nextToken\":\"bad-token\"}"));
        JsonNode trackTokenPage = ok("ListTracks", "{\"maxResults\":1}");
        assertEquals("ValidationException", errorType("ListEndpointAccess",
                "{\"nextToken\":\"" + trackTokenPage.get("nextToken").stringValue() + "\"}"));

        assertEquals("DELETING", ok("DeleteEndpointAccess", "{\"endpointName\":\"ep-one\"}")
                .get("endpoint").get("endpointStatus").stringValue());
        assertEquals("ResourceNotFoundException", errorType("GetEndpointAccess", "{\"endpointName\":\"ep-one\"}"));

        ok("CreateEndpointAccess", "{\"endpointName\":\"ep-gone\",\"workgroupName\":\"ep-wg\","
                + "\"subnetIds\":[\"subnet-a\"],\"vpcSecurityGroupIds\":[\"sg-1\"]}");
        serverlessService.findWorkgroup("ep-wg", REGION).orElseThrow()
                .setEndpoint(new Endpoint("192.168.1.10", 8200));
        JsonNode refreshed = ok("GetEndpointAccess", "{\"endpointName\":\"ep-gone\"}").get("endpoint");
        assertEquals("192.168.1.10", refreshed.get("address").stringValue());
        assertEquals(8200, refreshed.get("port").intValue());
        JsonNode refreshedList = ok("ListEndpointAccess", "{\"workgroupName\":\"ep-wg\"}").get("endpoints");
        assertEquals("192.168.1.10", refreshedList.get(0).get("address").stringValue());
        assertEquals(8200, refreshedList.get(0).get("port").intValue());

        ok("DeleteWorkgroup", "{\"workgroupName\":\"ep-wg\"}");
        assertEquals("ResourceNotFoundException", errorType("GetEndpointAccess", "{\"endpointName\":\"ep-gone\"}"));
    }

    @Test
    void endpointSecurityGroupsAreOptional() {
        workgroup("optional-ns", "optional-wg");
        JsonNode omitted = ok("CreateEndpointAccess",
                "{\"endpointName\":\"optional\",\"workgroupName\":\"optional-wg\",\"subnetIds\":[\"subnet-a\"]}")
                .get("endpoint");
        assertEquals(0, omitted.get("vpcSecurityGroups").size());
        JsonNode empty = ok("CreateEndpointAccess",
                "{\"endpointName\":\"empty\",\"workgroupName\":\"optional-wg\",\"subnetIds\":[\"subnet-a\"],"
                        + "\"vpcSecurityGroupIds\":[]}").get("endpoint");
        assertEquals(0, empty.get("vpcSecurityGroups").size());
    }

    @Test
    void endpointNamesFollowAwsConstraints() {
        workgroup("names-ns", "names-wg");
        for (String name : List.of("", "1endpoint", "-endpoint", "end--point", "endpoint-", "end_point",
                "a".repeat(31))) {
            assertEquals("ValidationException", errorType("CreateEndpointAccess",
                    "{\"endpointName\":\"" + name + "\",\"workgroupName\":\"names-wg\","
                            + "\"subnetIds\":[\"subnet-a\"],\"vpcSecurityGroupIds\":[\"sg-1\"]}"), name);
        }
        for (String name : List.of("A", "Endpoint-123", "a".repeat(30))) {
            assertEquals(name, ok("CreateEndpointAccess",
                    "{\"endpointName\":\"" + name + "\",\"workgroupName\":\"names-wg\","
                            + "\"subnetIds\":[\"subnet-a\"],\"vpcSecurityGroupIds\":[\"sg-1\"]}")
                    .get("endpoint").get("endpointName").stringValue());
        }
    }

    @Test
    void endpointAccessPagingWalksPagesAndRefusesForeignTokens() {
        workgroup("page-ns", "page-wg");
        for (String name : List.of("ep-alpha", "ep-beta", "ep-gamma")) {
            ok("CreateEndpointAccess", "{\"endpointName\":\"" + name + "\",\"workgroupName\":\"page-wg\","
                    + "\"subnetIds\":[\"subnet-a\"]}");
        }

        JsonNode firstPage = ok("ListEndpointAccess", "{\"workgroupName\":\"page-wg\",\"maxResults\":2}");
        assertEquals(2, firstPage.get("endpoints").size());
        assertEquals("ep-alpha", firstPage.get("endpoints").get(0).get("endpointName").stringValue());
        assertEquals("ep-beta", firstPage.get("endpoints").get(1).get("endpointName").stringValue());
        assertTrue(firstPage.has("nextToken"));

        String token = firstPage.get("nextToken").stringValue();
        JsonNode secondPage = ok("ListEndpointAccess", "{\"workgroupName\":\"page-wg\",\"nextToken\":\"" + token + "\"}");
        assertEquals(1, secondPage.get("endpoints").size());
        assertEquals("ep-gamma", secondPage.get("endpoints").get(0).get("endpointName").stringValue());
        assertFalse(secondPage.has("nextToken"));
    }

    @Test
    void customDomainAssociationIsKeyedByWorkgroupAndDomain() {
        workgroup("domain-ns", "domain-wg");

        JsonNode wgBefore = ok("GetWorkgroup", "{\"workgroupName\":\"domain-wg\"}").get("workgroup");
        assertFalse(wgBefore.has("customDomainName"));
        assertFalse(wgBefore.has("customDomainCertificateArn"));
        assertFalse(wgBefore.has("customDomainCertificateExpiryTime"));

        String request = "{\"workgroupName\":\"domain-wg\",\"customDomainName\":\"db.example.com\","
                + "\"customDomainCertificateArn\":\"" + CERTIFICATE_ARN + "\"}";

        JsonNode created = ok("CreateCustomDomainAssociation", request);
        assertEquals("db.example.com", created.get("customDomainName").stringValue());
        assertEquals("domain-wg", created.get("workgroupName").stringValue());
        assertEquals(CERTIFICATE_ARN, created.get("customDomainCertificateArn").stringValue());
        assertEquals("2028-06-15T12:00:00.000Z", created.get("customDomainCertificateExpiryTime").stringValue());

        JsonNode wgWithDomain = ok("GetWorkgroup", "{\"workgroupName\":\"domain-wg\"}").get("workgroup");
        assertEquals("db.example.com", wgWithDomain.get("customDomainName").stringValue());
        assertEquals(CERTIFICATE_ARN, wgWithDomain.get("customDomainCertificateArn").stringValue());
        assertEquals("2028-06-15T12:00:00.000Z", wgWithDomain.get("customDomainCertificateExpiryTime").stringValue());

        JsonNode listWg = ok("ListWorkgroups", "{}").get("workgroups");
        boolean foundInList = false;
        for (JsonNode wg : listWg) {
            if ("domain-wg".equals(wg.get("workgroupName").stringValue())) {
                assertEquals("db.example.com", wg.get("customDomainName").stringValue());
                assertEquals(CERTIFICATE_ARN, wg.get("customDomainCertificateArn").stringValue());
                assertEquals("2028-06-15T12:00:00.000Z", wg.get("customDomainCertificateExpiryTime").stringValue());
                foundInList = true;
            }
        }
        assertTrue(foundInList);

        testCert.setNotAfter(Instant.parse("2030-01-01T00:00:00Z"));
        JsonNode renewed = ok("GetCustomDomainAssociation",
                "{\"workgroupName\":\"domain-wg\",\"customDomainName\":\"db.example.com\"}");
        assertEquals("2030-01-01T00:00:00.000Z", renewed.get("customDomainCertificateExpiryTime").stringValue());
        testCert.setNotAfter(Instant.parse("2028-06-15T12:00:00Z"));

        assertEquals("ConflictException", errorType("CreateCustomDomainAssociation", request));
        assertEquals("ConflictException", errorType("CreateCustomDomainAssociation",
                "{\"workgroupName\":\"domain-wg\",\"customDomainName\":\"other.example.com\","
                        + "\"customDomainCertificateArn\":\"" + CERTIFICATE_ARN + "\"}"));
        assertTrue(errorMessage("CreateCustomDomainAssociation",
                "{\"workgroupName\":\"domain-wg\",\"customDomainName\":\"other.example.com\","
                        + "\"customDomainCertificateArn\":\"" + CERTIFICATE_ARN + "\"}")
                .contains("already has a custom domain"));

        assertEquals("ValidationException", errorType("CreateCustomDomainAssociation",
                "{\"workgroupName\":\"domain-wg\",\"customDomainName\":\"-bad\","
                        + "\"customDomainCertificateArn\":\"" + CERTIFICATE_ARN + "\"}"));
        assertEquals("ValidationException", errorType("CreateCustomDomainAssociation",
                "{\"workgroupName\":\"domain-wg\",\"customDomainName\":\"third.example.com\","
                        + "\"customDomainCertificateArn\":\"not-an-arn\"}"));
        assertEquals("ResourceNotFoundException", errorType("CreateCustomDomainAssociation",
                "{\"workgroupName\":\"nope\",\"customDomainName\":\"x.example.com\","
                        + "\"customDomainCertificateArn\":\"" + CERTIFICATE_ARN + "\"}"));

        String replacement = REPLACEMENT_CERTIFICATE_ARN;
        JsonNode updated = ok("UpdateCustomDomainAssociation", "{\"workgroupName\":\"domain-wg\","
                + "\"customDomainName\":\"db.example.com\",\"customDomainCertificateArn\":\"" + replacement + "\"}");
        assertEquals(replacement, updated.get("customDomainCertificateArn").stringValue());
        assertEquals("2029-01-01T00:00:00.000Z", updated.get("customDomainCertificateExpiryTime").stringValue());

        JsonNode got = ok("GetCustomDomainAssociation",
                "{\"workgroupName\":\"domain-wg\",\"customDomainName\":\"db.example.com\"}");
        assertEquals(replacement, got.get("customDomainCertificateArn").stringValue());
        assertEquals("2029-01-01T00:00:00.000Z", got.get("customDomainCertificateExpiryTime").stringValue());

        JsonNode wgUpdated = ok("GetWorkgroup", "{\"workgroupName\":\"domain-wg\"}").get("workgroup");
        assertEquals("db.example.com", wgUpdated.get("customDomainName").stringValue());
        assertEquals(replacement, wgUpdated.get("customDomainCertificateArn").stringValue());
        assertEquals("2029-01-01T00:00:00.000Z", wgUpdated.get("customDomainCertificateExpiryTime").stringValue());

        JsonNode associationsList = ok("ListCustomDomainAssociations", "{\"customDomainName\":\"db.example.com\"}")
                .get("associations");
        assertEquals(1, associationsList.size());
        assertEquals("2029-01-01T00:00:00.000Z", associationsList.get(0).get("customDomainCertificateExpiryTime").stringValue());
        assertEquals(0, ok("ListCustomDomainAssociations", "{\"customDomainName\":\"x.example.com\"}")
                .get("associations").size());
        assertEquals("ValidationException", errorType("UpdateCustomDomainAssociation",
                "{\"workgroupName\":\"domain-wg\",\"customDomainName\":\"db.example.com\"}"));
        assertEquals("ValidationException", errorType("ListCustomDomainAssociations", "{\"maxResults\":0}"));
        assertEquals("ValidationException", errorType("ListCustomDomainAssociations", "{\"maxResults\":101}"));
        assertEquals("InvalidPaginationException", errorType("ListCustomDomainAssociations", "{\"nextToken\":\"bad-token\"}"));
        JsonNode trackToken = ok("ListTracks", "{\"maxResults\":1}");
        assertEquals("InvalidPaginationException", errorType("ListCustomDomainAssociations",
                "{\"nextToken\":\"" + trackToken.get("nextToken").stringValue() + "\"}"));

        assertEquals(0, ok("DeleteCustomDomainAssociation",
                "{\"workgroupName\":\"domain-wg\",\"customDomainName\":\"db.example.com\"}").size());
        assertEquals("ResourceNotFoundException", errorType("GetCustomDomainAssociation",
                "{\"workgroupName\":\"domain-wg\",\"customDomainName\":\"db.example.com\"}"));

        JsonNode wgAfterDelete = ok("GetWorkgroup", "{\"workgroupName\":\"domain-wg\"}").get("workgroup");
        assertFalse(wgAfterDelete.has("customDomainName"));
        assertFalse(wgAfterDelete.has("customDomainCertificateArn"));
        assertFalse(wgAfterDelete.has("customDomainCertificateExpiryTime"));
    }

    @Test
    void customDomainNameCannotBeClaimedByMultipleWorkgroups() {
        workgroup("domain-ns-a", "domain-wg-a");
        workgroup("domain-ns-b", "domain-wg-b");
        ok("CreateCustomDomainAssociation", "{\"workgroupName\":\"domain-wg-a\",\"customDomainName\":\"shared.example.com\","
                + "\"customDomainCertificateArn\":\"" + CERTIFICATE_ARN + "\"}");

        assertEquals("ConflictException", errorType("CreateCustomDomainAssociation",
                "{\"workgroupName\":\"domain-wg-b\",\"customDomainName\":\"shared.example.com\","
                        + "\"customDomainCertificateArn\":\"" + CERTIFICATE_ARN + "\"}"));
        assertTrue(errorMessage("CreateCustomDomainAssociation",
                "{\"workgroupName\":\"domain-wg-b\",\"customDomainName\":\"shared.example.com\","
                        + "\"customDomainCertificateArn\":\"" + CERTIFICATE_ARN + "\"}")
                .contains("domain-wg-a"));
    }

    @Test
    void customDomainOperationsValidateInputs() {
        workgroup("val-ns", "val-wg");
        assertEquals("ValidationException", errorType("GetCustomDomainAssociation",
                "{\"workgroupName\":\"\",\"customDomainName\":\"db.example.com\"}"));
        assertEquals("ValidationException", errorType("GetCustomDomainAssociation",
                "{\"workgroupName\":\"val-wg\",\"customDomainName\":\"\"}"));
        assertEquals("ValidationException", errorType("GetCustomDomainAssociation",
                "{\"workgroupName\":\"val-wg\"}"));
        assertEquals("ValidationException", errorType("GetCustomDomainAssociation",
                "{\"customDomainName\":\"db.example.com\"}"));

        assertEquals("ValidationException", errorType("DeleteCustomDomainAssociation",
                "{\"workgroupName\":\"\",\"customDomainName\":\"db.example.com\"}"));
        assertEquals("ValidationException", errorType("DeleteCustomDomainAssociation",
                "{\"workgroupName\":\"val-wg\",\"customDomainName\":\"\"}"));
        assertEquals("ValidationException", errorType("DeleteCustomDomainAssociation",
                "{\"workgroupName\":\"val-wg\"}"));
        assertEquals("ValidationException", errorType("DeleteCustomDomainAssociation",
                "{\"customDomainName\":\"db.example.com\"}"));

        assertEquals("ValidationException", errorType("UpdateCustomDomainAssociation",
                "{\"workgroupName\":\"\",\"customDomainName\":\"db.example.com\",\"customDomainCertificateArn\":\""
                        + CERTIFICATE_ARN + "\"}"));
        assertEquals("ValidationException", errorType("UpdateCustomDomainAssociation",
                "{\"workgroupName\":\"val-wg\",\"customDomainName\":\"\",\"customDomainCertificateArn\":\""
                        + CERTIFICATE_ARN + "\"}"));
        assertEquals("ValidationException", errorType("UpdateCustomDomainAssociation",
                "{\"workgroupName\":\"val-wg\",\"customDomainName\":\"db.example.com\"}"));
        assertEquals("ValidationException", errorType("UpdateCustomDomainAssociation",
                "{\"workgroupName\":\"val-wg\",\"customDomainName\":\"db.example.com\",\"customDomainCertificateArn\":\"\"}"));
        assertEquals("ValidationException", errorType("UpdateCustomDomainAssociation",
                "{\"workgroupName\":\"val-wg\",\"customDomainName\":\"-bad\",\"customDomainCertificateArn\":\""
                        + CERTIFICATE_ARN + "\"}"));
        assertEquals("ValidationException", errorType("UpdateCustomDomainAssociation",
                "{\"workgroupName\":\"val-wg\",\"customDomainName\":\"db.example.com\",\"customDomainCertificateArn\":\"not-an-arn\"}"));

        for (String badDomain : List.of("", "-bad.com", "bad-.com", "bad_domain.com", "a".repeat(254) + ".com")) {
            assertEquals("ValidationException", errorType("CreateCustomDomainAssociation",
                    "{\"workgroupName\":\"val-wg\",\"customDomainName\":\"" + badDomain
                            + "\",\"customDomainCertificateArn\":\"" + CERTIFICATE_ARN + "\"}"), badDomain);
        }
        for (String badArn : List.of("", "short", "arn:aws:s3:::mybucket", "arn:aws:acm:bad")) {
            assertEquals("ValidationException", errorType("CreateCustomDomainAssociation",
                    "{\"workgroupName\":\"val-wg\",\"customDomainName\":\"db.example.com\","
                            + "\"customDomainCertificateArn\":\"" + badArn + "\"}"), badArn);
        }
    }

    @Test
    void snapshotCopyConfigurationHasOneDestinationPerNamespace() {
        namespace("copy-ns");

        JsonNode created = ok("CreateSnapshotCopyConfiguration", "{\"namespaceName\":\"copy-ns\","
                + "\"destinationRegion\":\"us-west-2\",\"snapshotRetentionPeriod\":14,"
                + "\"destinationKmsKeyId\":\"key-1\"}").get("snapshotCopyConfiguration");
        String id = created.get("snapshotCopyConfigurationId").stringValue();
        assertEquals("copy-ns", created.get("namespaceName").stringValue());
        assertEquals("us-west-2", created.get("destinationRegion").stringValue());
        assertEquals("key-1", created.get("destinationKmsKeyId").stringValue());
        assertEquals(14, created.get("snapshotRetentionPeriod").intValue());
        assertTrue(created.get("snapshotCopyConfigurationArn").stringValue().contains(":snapshotcopyconfiguration/"));

        assertEquals("ConflictException", errorType("CreateSnapshotCopyConfiguration",
                "{\"namespaceName\":\"copy-ns\",\"destinationRegion\":\"us-west-2\"}"));
        assertEquals("ConflictException", errorType("CreateSnapshotCopyConfiguration",
                "{\"namespaceName\":\"copy-ns\",\"destinationRegion\":\"eu-west-1\"}"));
        assertEquals("ValidationException", errorType("CreateSnapshotCopyConfiguration",
                "{\"namespaceName\":\"copy-ns\",\"destinationRegion\":\"us-east-1\"}"));
        assertEquals("ValidationException", errorType("CreateSnapshotCopyConfiguration",
                "{\"namespaceName\":\"copy-ns\",\"destinationRegion\":\"US-WEST-2\"}"));
        assertEquals("ValidationException", errorType("CreateSnapshotCopyConfiguration",
                "{\"namespaceName\":\"copy-ns\",\"destinationRegion\":\"invalid_region!\"}"));
        assertEquals("ResourceNotFoundException", errorType("CreateSnapshotCopyConfiguration",
                "{\"namespaceName\":\"nope-ns\",\"destinationRegion\":\"us-west-2\"}"));

        assertEquals(30, ok("UpdateSnapshotCopyConfiguration", "{\"snapshotCopyConfigurationId\":\"" + id
                + "\",\"snapshotRetentionPeriod\":30}").get("snapshotCopyConfiguration")
                .get("snapshotRetentionPeriod").intValue());
        assertEquals("ValidationException", errorType("UpdateSnapshotCopyConfiguration",
                "{\"snapshotCopyConfigurationId\":\"" + id + "\",\"snapshotRetentionPeriod\":0}"));
        assertEquals(1, ok("ListSnapshotCopyConfigurations", "{\"namespaceName\":\"copy-ns\"}")
                .get("snapshotCopyConfigurations").size());

        assertEquals(id, ok("DeleteSnapshotCopyConfiguration", "{\"snapshotCopyConfigurationId\":\"" + id + "\"}")
                .get("snapshotCopyConfiguration").get("snapshotCopyConfigurationId").stringValue());
        assertEquals(0, ok("ListSnapshotCopyConfigurations", "{}").get("snapshotCopyConfigurations").size());
        assertEquals("eu-west-1", ok("CreateSnapshotCopyConfiguration",
                "{\"namespaceName\":\"copy-ns\",\"destinationRegion\":\"eu-west-1\"}")
                .get("snapshotCopyConfiguration").get("destinationRegion").stringValue());
    }

    @Test
    void snapshotCopyPagingWalksPagesAndValidatesInputs() {
        for (String name : List.of("page-copy-a", "page-copy-b", "page-copy-c")) {
            namespace(name);
            ok("CreateSnapshotCopyConfiguration", "{\"namespaceName\":\"" + name
                    + "\",\"destinationRegion\":\"us-west-2\"}");
        }

        JsonNode firstPage = ok("ListSnapshotCopyConfigurations", "{\"maxResults\":2}");
        assertEquals(2, firstPage.get("snapshotCopyConfigurations").size());
        assertTrue(firstPage.has("nextToken"));

        String token = firstPage.get("nextToken").stringValue();
        JsonNode secondPage = ok("ListSnapshotCopyConfigurations", "{\"nextToken\":\"" + token + "\"}");
        assertEquals(1, secondPage.get("snapshotCopyConfigurations").size());
        assertFalse(secondPage.has("nextToken"));

        assertEquals("ValidationException", errorType("ListSnapshotCopyConfigurations", "{\"maxResults\":0}"));
        assertEquals("ValidationException", errorType("ListSnapshotCopyConfigurations", "{\"maxResults\":101}"));
        assertEquals("InvalidPaginationException",
                errorType("ListSnapshotCopyConfigurations", "{\"nextToken\":\"bad-token\"}"));
    }

    @Test
    void scheduledActionIsStoredWithItsNextCronInvocation() {
        namespace("sched-ns");
        long future = Instant.now().plusSeconds(3600).getEpochSecond();
        String target = "\"targetAction\":{\"createSnapshot\":{\"namespaceName\":\"sched-ns\","
                + "\"snapshotNamePrefix\":\"nightly\",\"retentionPeriod\":7,"
                + "\"tags\":[{\"key\":\"env\",\"value\":\"dev\"}]}}";

        JsonNode created = ok("CreateScheduledAction", "{\"scheduledActionName\":\"nightly-snap\","
                + "\"namespaceName\":\"sched-ns\",\"roleArn\":\"arn:aws:iam::" + ACCOUNT_ID + ":role/r\","
                + "\"schedule\":{\"cron\":\"cron(0 3 * * ? *)\"}," + target + ","
                + "\"scheduledActionDescription\":\"nightly\"}").get("scheduledAction");
        assertEquals("ACTIVE", created.get("state").stringValue());
        assertEquals("cron(0 3 * * ? *)", created.get("schedule").get("cron").stringValue());
        assertEquals("nightly", created.get("targetAction").get("createSnapshot").get("snapshotNamePrefix").stringValue());
        assertEquals(7, created.get("targetAction").get("createSnapshot").get("retentionPeriod").intValue());
        assertEquals("env", created.get("targetAction").get("createSnapshot").get("tags").get(0).get("key").stringValue());
        assertEquals("nightly", created.get("scheduledActionDescription").stringValue());
        assertEquals(1, created.get("nextInvocations").size());
        assertTrue(created.get("nextInvocations").get(0).isNumber());
        assertTrue(created.get("scheduledActionUuid").stringValue().length() > 8);

        assertEquals("ConflictException", errorType("CreateScheduledAction", "{\"scheduledActionName\":\"nightly-snap\","
                + "\"namespaceName\":\"sched-ns\",\"roleArn\":\"r\",\"schedule\":{\"cron\":\"cron(0 3 * * ? *)\"},"
                + target + "}"));
        assertEquals("ValidationException", errorType("CreateScheduledAction", "{\"scheduledActionName\":\"both-sched\","
                + "\"namespaceName\":\"sched-ns\",\"roleArn\":\"r\",\"schedule\":{\"cron\":\"x\",\"at\":" + future
                + "}," + target + "}"));
        assertEquals("ValidationException", errorType("CreateScheduledAction", "{\"scheduledActionName\":\"Bad_Name\","
                + "\"namespaceName\":\"sched-ns\",\"roleArn\":\"r\",\"schedule\":{\"cron\":\"x\"}," + target + "}"));
        assertEquals("ResourceNotFoundException", errorType("CreateScheduledAction",
                "{\"scheduledActionName\":\"no-ns-sched\",\"namespaceName\":\"nope-ns\",\"roleArn\":\"r\","
                        + "\"schedule\":{\"cron\":\"x\"}," + target + "}"));

        JsonNode oneOff = ok("UpdateScheduledAction", "{\"scheduledActionName\":\"nightly-snap\","
                + "\"enabled\":false,\"schedule\":{\"at\":" + future + "}}").get("scheduledAction");
        assertEquals("DISABLED", oneOff.get("state").stringValue());
        assertEquals(0, oneOff.get("nextInvocations").size());
        assertEquals(future, oneOff.get("schedule").get("at").longValue());
        assertTrue(oneOff.get("schedule").get("at").isNumber());
        assertEquals("sched-ns", oneOff.get("namespaceName").stringValue());

        JsonNode activeOneOff = ok("UpdateScheduledAction", "{\"scheduledActionName\":\"nightly-snap\","
                + "\"enabled\":true}").get("scheduledAction");
        assertEquals("ACTIVE", activeOneOff.get("state").stringValue());
        assertEquals(1, activeOneOff.get("nextInvocations").size());

        JsonNode afterEnd = ok("UpdateScheduledAction", "{\"scheduledActionName\":\"nightly-snap\","
                + "\"endTime\":" + (future - 100) + "}").get("scheduledAction");
        assertEquals(0, afterEnd.get("nextInvocations").size());

        JsonNode beforeStart = ok("UpdateScheduledAction", "{\"scheduledActionName\":\"nightly-snap\","
                + "\"endTime\":" + (future + 1000) + ",\"startTime\":" + (future + 100) + "}").get("scheduledAction");
        assertEquals(0, beforeStart.get("nextInvocations").size());
        assertEquals(future + 1000, beforeStart.get("endTime").longValue());
        assertEquals(future + 100, beforeStart.get("startTime").longValue());

        JsonNode inWindow = ok("UpdateScheduledAction", "{\"scheduledActionName\":\"nightly-snap\","
                + "\"startTime\":" + (future - 100) + "}").get("scheduledAction");
        assertEquals(1, inWindow.get("nextInvocations").size());

        assertEquals("ValidationException",
                errorType("ListScheduledActions", "{\"maxResults\":0}"));
        assertEquals("ValidationException",
                errorType("ListScheduledActions", "{\"maxResults\":101}"));
        assertEquals("InvalidPaginationException",
                errorType("ListScheduledActions", "{\"nextToken\":\"bad-token\"}"));

        JsonNode listed = ok("ListScheduledActions", "{\"namespaceName\":\"sched-ns\"}").get("scheduledActions");
        assertEquals(1, listed.size());
        assertEquals("nightly-snap", listed.get(0).get("scheduledActionName").stringValue());
        assertEquals("nightly-snap", ok("DeleteScheduledAction", "{\"scheduledActionName\":\"nightly-snap\"}")
                .get("scheduledAction").get("scheduledActionName").stringValue());
        assertEquals("ResourceNotFoundException",
                errorType("GetScheduledAction", "{\"scheduledActionName\":\"nightly-snap\"}"));
    }

    @Test
    void tracksAreTheTwoAwsReleaseTracks() {
        JsonNode track = ok("GetTrack", "{\"trackName\":\"trailing\"}").get("track");
        assertEquals("trailing", track.get("trackName").stringValue());
        assertEquals(0, track.get("updateTargets").size());
        assertEquals("ResourceNotFoundException", errorType("GetTrack", "{\"trackName\":\"nightly\"}"));
        assertEquals("ValidationException", errorType("GetTrack", "{\"trackName\":\"not valid!\"}"));

        assertEquals("ResourceNotFoundException", errorType("GetTrack", "{\"trackName\":\"preview\"}"));
        assertEquals(2, ok("ListTracks", "{}").get("tracks").size());
        JsonNode page = ok("ListTracks", "{\"maxResults\":1}");
        assertEquals("current", page.get("tracks").get(0).get("trackName").stringValue());
        String next = page.get("nextToken").stringValue();
        JsonNode rest = ok("ListTracks", "{\"nextToken\":\"" + next + "\"}");
        assertEquals(1, rest.get("tracks").size());
        assertEquals("trailing", rest.get("tracks").get(0).get("trackName").stringValue());
        assertFalse(rest.has("nextToken"));
        assertEquals("ValidationException", errorType("ListTracks", "{\"maxResults\":\"x\"}"));
        assertEquals("ValidationException", errorType("ListTracks", "{\"maxResults\":0}"));
        assertEquals("ValidationException", errorType("ListTracks", "{\"maxResults\":101}"));
        assertEquals("ValidationException", errorType("ListTracks", "{\"nextToken\":\"bad-token\"}"));
    }

    @Test
    void managedWorkgroupsAndReservationsAreEmptyBecauseFlociModelsNone() {
        assertEquals(0, ok("ListManagedWorkgroups", "{}").get("managedWorkgroups").size());
        assertEquals("ValidationException", errorType("ListManagedWorkgroups", "{\"sourceArn\":\"nope\"}"));
        assertEquals(0, ok("ListManagedWorkgroups", "{\"sourceArn\":\"arn:aws:glue:us-east-1:123456789012:"
                + "database/db\"}").get("managedWorkgroups").size());
        assertEquals("ValidationException", errorType("ListManagedWorkgroups", "{\"maxResults\":0}"));
        assertEquals("ValidationException", errorType("ListManagedWorkgroups", "{\"maxResults\":101}"));

        assertEquals(0, ok("ListReservations", "{}").get("reservationsList").size());
        assertEquals("ValidationException", errorType("ListReservations", "{\"maxResults\":0}"));
        assertEquals("ValidationException", errorType("ListReservations", "{\"maxResults\":101}"));

        assertEquals(0, ok("ListReservationOfferings", "{}").get("reservationOfferingsList").size());
        assertEquals("ValidationException", errorType("ListReservationOfferings", "{\"maxResults\":0}"));
        assertEquals("ValidationException", errorType("ListReservationOfferings", "{\"maxResults\":101}"));

        assertEquals("ValidationException",
                errorType("ListManagedWorkgroups", "{\"nextToken\":\"bad-token\"}"));
        assertEquals("ValidationException",
                errorType("ListReservations", "{\"nextToken\":\"bad-token\"}"));
        assertEquals("ValidationException",
                errorType("ListReservationOfferings", "{\"nextToken\":\"bad-token\"}"));

        assertEquals("ResourceNotFoundException", errorType("GetReservation", "{\"reservationId\":\"r-1\"}"));
        assertEquals("ValidationException", errorType("GetReservation", "{}"));
        assertEquals("ValidationException", errorType("GetReservation", "{\"reservationId\":\"\"}"));
        assertEquals("ResourceNotFoundException", errorType("GetReservationOffering", "{\"offeringId\":\"o-1\"}"));
        assertEquals("ValidationException", errorType("GetReservationOffering", "{}"));
        assertEquals("ValidationException", errorType("GetReservationOffering", "{\"offeringId\":\"\"}"));
        assertEquals("ResourceNotFoundException",
                errorType("CreateReservation", "{\"capacity\":128,\"offeringId\":\"o-1\"}"));
        assertEquals("ValidationException", errorType("CreateReservation", "{\"offeringId\":\"o-1\"}"));
        assertEquals("ValidationException",
                errorType("CreateReservation", "{\"capacity\":\"nope\",\"offeringId\":\"o-1\"}"));
        assertEquals("ValidationException",
                errorType("CreateReservation", "{\"capacity\":128,\"offeringId\":\"o-1\",\"clientToken\":123}"));
    }

    @Test
    void aWorkgroupRecreatedUnderTheSameNameDoesNotInheritEndpointsOrDomains() {
        workgroup("recreate-wg-ns", "recreate-wg");
        ok("CreateEndpointAccess", "{\"endpointName\":\"old-ep\",\"workgroupName\":\"recreate-wg\","
                + "\"subnetIds\":[\"subnet-a\"],\"vpcSecurityGroupIds\":[\"sg-1\"]}");
        ok("CreateCustomDomainAssociation", "{\"workgroupName\":\"recreate-wg\",\"customDomainName\":\"old.example.com\","
                + "\"customDomainCertificateArn\":\"" + CERTIFICATE_ARN + "\"}");

        ok("DeleteWorkgroup", "{\"workgroupName\":\"recreate-wg\"}");
        ok("CreateWorkgroup", "{\"workgroupName\":\"recreate-wg\",\"namespaceName\":\"recreate-wg-ns\"}");

        assertEquals("ResourceNotFoundException", errorType("GetEndpointAccess", "{\"endpointName\":\"old-ep\"}"));
        assertEquals("ResourceNotFoundException", errorType("GetCustomDomainAssociation",
                "{\"workgroupName\":\"recreate-wg\",\"customDomainName\":\"old.example.com\"}"));
        assertEquals(0, ok("ListEndpointAccess", "{\"workgroupName\":\"recreate-wg\"}").get("endpoints").size());
        ok("CreateEndpointAccess", "{\"endpointName\":\"old-ep\",\"workgroupName\":\"recreate-wg\","
                + "\"subnetIds\":[\"subnet-a\"],\"vpcSecurityGroupIds\":[\"sg-1\"]}");
        ok("CreateCustomDomainAssociation", "{\"workgroupName\":\"recreate-wg\",\"customDomainName\":\"old.example.com\","
                + "\"customDomainCertificateArn\":\"" + CERTIFICATE_ARN + "\"}");
    }

    @Test
    void aNamespaceRecreatedUnderTheSameNameDoesNotInheritCopyConfigurations() {
        namespace("recreate-ns");
        ok("CreateSnapshotCopyConfiguration", "{\"namespaceName\":\"recreate-ns\",\"destinationRegion\":\"us-west-2\"}");

        ok("DeleteNamespace", "{\"namespaceName\":\"recreate-ns\"}");
        namespace("recreate-ns");

        assertEquals(0, ok("ListSnapshotCopyConfigurations", "{\"namespaceName\":\"recreate-ns\"}")
                .get("snapshotCopyConfigurations").size());
        ok("CreateSnapshotCopyConfiguration", "{\"namespaceName\":\"recreate-ns\",\"destinationRegion\":\"us-west-2\"}");
    }

    @Test
    void aNamespaceRecreatedUnderTheSameNameDoesNotInheritActions() {
        namespace("recreate-ns");
        ok("CreateScheduledAction", "{\"scheduledActionName\":\"old-action\",\"namespaceName\":\"recreate-ns\","
                + "\"roleArn\":\"r\",\"schedule\":{\"cron\":\"0 3 * * ? *\"},\"targetAction\":{\"createSnapshot\":"
                + "{\"namespaceName\":\"recreate-ns\",\"snapshotNamePrefix\":\"p\"}}}");

        ok("DeleteNamespace", "{\"namespaceName\":\"recreate-ns\"}");
        namespace("recreate-ns");

        assertEquals("ResourceNotFoundException", errorType("GetScheduledAction",
                "{\"scheduledActionName\":\"old-action\"}"));
        ok("CreateScheduledAction", "{\"scheduledActionName\":\"old-action\",\"namespaceName\":\"recreate-ns\","
                + "\"roleArn\":\"r\",\"schedule\":{\"cron\":\"0 3 * * ? *\"},\"targetAction\":{\"createSnapshot\":"
                + "{\"namespaceName\":\"recreate-ns\",\"snapshotNamePrefix\":\"p\"}}}");
    }

    @Test
    void deleteNamespaceTakesTheFinalSnapshotItNames() {
        namespace("final-ns");

        JsonNode deleted = ok("DeleteNamespace", "{\"namespaceName\":\"final-ns\","
                + "\"finalSnapshotName\":\"final-snap\",\"finalSnapshotRetentionPeriod\":7}").get("namespace");

        assertEquals("DELETING", deleted.get("status").stringValue());
        assertEquals("ResourceNotFoundException", errorType("GetNamespace", "{\"namespaceName\":\"final-ns\"}"));
        JsonNode snapshot = ok("GetSnapshot", "{\"snapshotName\":\"final-snap\"}").get("snapshot");
        assertEquals("AVAILABLE", snapshot.get("status").stringValue());
        assertEquals("final-ns", snapshot.get("namespaceName").stringValue());
        assertEquals(deleted.get("namespaceArn").stringValue(), snapshot.get("namespaceArn").stringValue());
        assertEquals(7, snapshot.get("snapshotRetentionPeriod").intValue());
        assertEquals(1, ok("ListSnapshots", "{\"namespaceName\":\"final-ns\"}").get("snapshots").size());
    }

    @Test
    void theFinalSnapshotRestoresIntoAnotherNamespace() {
        ok("CreateNamespace", "{\"namespaceName\":\"final-src-ns\",\"adminUsername\":\"sourceadmin\","
                + "\"adminUserPassword\":\"Password123!\"}");
        ok("DeleteNamespace", "{\"namespaceName\":\"final-src-ns\",\"finalSnapshotName\":\"final-snap\"}");
        workgroup("final-dst-ns", "final-dst-wg");

        JsonNode restored = ok("RestoreFromSnapshot", "{\"namespaceName\":\"final-dst-ns\","
                + "\"workgroupName\":\"final-dst-wg\",\"snapshotName\":\"final-snap\"}");

        assertEquals("final-snap", restored.get("snapshotName").stringValue());
        assertEquals("final-dst-ns", restored.get("namespace").get("namespaceName").stringValue());
        assertEquals("sourceadmin", restored.get("namespace").get("adminUsername").stringValue());
    }

    @Test
    void deleteNamespaceRefusesAFinalSnapshotItCannotTakeAndKeepsTheNamespace() {
        snapshot("final-refused-ns", "taken-snap");

        assertEquals("ConflictException", errorType("DeleteNamespace",
                "{\"namespaceName\":\"final-refused-ns\",\"finalSnapshotName\":\"taken-snap\"}"));
        for (String name : List.of("", "ab", "UPPER", "has/slash")) {
            String request = "{\"namespaceName\":\"final-refused-ns\",\"finalSnapshotName\":\"" + name + "\"}";
            assertEquals("ValidationException", errorType("DeleteNamespace", request));
            assertTrue(errorMessage("DeleteNamespace", request).startsWith("finalSnapshotName "), name);
        }
        for (int retention : new int[] {0, 3654, -2}) {
            String request = "{\"namespaceName\":\"final-refused-ns\",\"finalSnapshotName\":\"final-snap\","
                    + "\"finalSnapshotRetentionPeriod\":" + retention + "}";
            assertEquals("ValidationException", errorType("DeleteNamespace", request));
            assertEquals("finalSnapshotRetentionPeriod must be -1 (indefinite) or between 1 and 3653.",
                    errorMessage("DeleteNamespace", request));
        }

        ok("GetNamespace", "{\"namespaceName\":\"final-refused-ns\"}");
        assertEquals(1, ok("ListSnapshots", "{}").get("snapshots").size());
    }

    @Test
    void deleteNamespaceWithAWorkgroupTakesNoFinalSnapshot() {
        workgroup("final-busy-ns", "final-busy-wg");

        assertEquals("ConflictException", errorType("DeleteNamespace",
                "{\"namespaceName\":\"final-busy-ns\",\"finalSnapshotName\":\"final-snap\"}"));

        ok("GetNamespace", "{\"namespaceName\":\"final-busy-ns\"}");
        assertEquals(0, ok("ListSnapshots", "{}").get("snapshots").size());
    }

    @Test
    void deleteNamespaceWithOnlyARetentionPeriodTakesNoSnapshot() {
        namespace("retention-only-ns");

        ok("DeleteNamespace", "{\"namespaceName\":\"retention-only-ns\",\"finalSnapshotRetentionPeriod\":7}");

        assertEquals("ResourceNotFoundException",
                errorType("GetNamespace", "{\"namespaceName\":\"retention-only-ns\"}"));
        assertEquals(0, ok("ListSnapshots", "{}").get("snapshots").size());
    }

    @Test
    void aSnapshotRecreatedUnderTheSameNameDoesNotInheritItsPolicy() {
        String arn = snapshot("recreate-snap-ns", "recreate-snap");
        ok("PutResourcePolicy", "{\"resourceArn\":\"" + arn + "\",\"policy\":\"{}\"}");

        ok("DeleteSnapshot", "{\"snapshotName\":\"recreate-snap\"}");
        ok("CreateSnapshot", "{\"snapshotName\":\"recreate-snap\",\"namespaceName\":\"recreate-snap-ns\"}");

        assertEquals("ResourceNotFoundException", errorType("GetResourcePolicy", "{\"resourceArn\":\"" + arn + "\"}"));
    }

    @Test
    void scheduledActionUpdateRejectsAPartialTargetAndATagWithoutAKey() {
        namespace("partial-ns");
        String create = "{\"scheduledActionName\":\"partial-action\",\"namespaceName\":\"partial-ns\",\"roleArn\":\"r\","
                + "\"schedule\":{\"cron\":\"0 3 * * ? *\"},\"targetAction\":{\"createSnapshot\":"
                + "{\"namespaceName\":\"partial-ns\",\"snapshotNamePrefix\":\"p\"";
        ok("CreateScheduledAction", create + "}}}");

        assertEquals("ValidationException", errorType("UpdateScheduledAction",
                "{\"scheduledActionName\":\"partial-action\",\"targetAction\":{\"createSnapshot\":"
                        + "{\"retentionPeriod\":5}}}"));
        assertEquals("ValidationException", errorType("UpdateScheduledAction",
                "{\"scheduledActionName\":\"partial-action\",\"targetAction\":{}}"));
        assertEquals("ValidationException", errorType("UpdateScheduledAction",
                "{\"scheduledActionName\":\"partial-action\",\"schedule\":{}}"));
        JsonNode unchanged = ok("UpdateScheduledAction",
                "{\"scheduledActionName\":\"partial-action\",\"enabled\":false}").get("scheduledAction");
        assertEquals("0 3 * * ? *", unchanged.get("schedule").get("cron").stringValue());
        assertEquals("DISABLED", unchanged.get("state").stringValue());

        assertEquals("ValidationException", errorType("CreateScheduledAction",
                "{\"scheduledActionName\":\"empty-target\",\"namespaceName\":\"partial-ns\",\"roleArn\":\"r\","
                        + "\"schedule\":{\"cron\":\"0 3 * * ? *\"},\"targetAction\":{}}"));
        assertEquals("ValidationException", errorType("CreateScheduledAction",
                create.replace("partial-action", "tag-action") + ",\"tags\":[{\"value\":\"v\"}]}}}"));
        assertEquals("ValidationException", errorType("CreateScheduledAction",
                create.replace("partial-action", "tag-noval") + ",\"tags\":[{\"key\":\"k\"}]}}}"));
        assertEquals("ValidationException", errorType("CreateScheduledAction",
                create.replace("partial-action", "tag-numval") + ",\"tags\":[{\"key\":\"k\",\"value\":123}]}}}"));
        assertEquals("ValidationException", errorType("CreateScheduledAction",
                create.replace("partial-action", "tag-boolval") + ",\"tags\":[{\"key\":\"k\",\"value\":true}]}}}"));
        assertEquals("ResourceNotFoundException", errorType("GetScheduledAction",
                "{\"scheduledActionName\":\"tag-noval\"}"));
        assertEquals("ResourceNotFoundException", errorType("GetScheduledAction",
                "{\"scheduledActionName\":\"tag-numval\"}"));
        assertEquals("ResourceNotFoundException", errorType("GetScheduledAction",
                "{\"scheduledActionName\":\"tag-boolval\"}"));
    }

    @Test
    void anUnknownActionIsStillRejected() {
        assertEquals("UnknownOperationException", errorType("NoSuchOperation", "{}"));
    }

    private void namespace(String name) {
        ok("CreateNamespace", "{\"namespaceName\":\"" + name + "\",\"adminUsername\":\"admin\"}");
    }

    private void workgroup(String namespaceName, String workgroupName) {
        namespace(namespaceName);
        ok("CreateWorkgroup", "{\"workgroupName\":\"" + workgroupName + "\",\"namespaceName\":\""
                + namespaceName + "\"}");
    }

    private String snapshot(String namespaceName, String snapshotName) {
        namespace(namespaceName);
        return ok("CreateSnapshot", "{\"snapshotName\":\"" + snapshotName + "\",\"namespaceName\":\""
                + namespaceName + "\"}").get("snapshot").get("snapshotArn").stringValue();
    }

    private JsonNode ok(String action, String json) {
        Response response = invoke(action, json);
        assertEquals(200, response.getStatus(), action + " failed: " + response.getEntity());
        return mapper.valueToTree(response.getEntity());
    }

    private String errorType(String action, String json) {
        Response response = invoke(action, json);
        assertEquals(400, response.getStatus(), action + " should be rejected: " + response.getEntity());
        return mapper.valueToTree(response.getEntity()).path("__type").asString(null);
    }

    private String errorMessage(String action, String json) {
        Response response = invoke(action, json);
        assertEquals(400, response.getStatus(), action + " should be rejected: " + response.getEntity());
        return mapper.valueToTree(response.getEntity()).path("message").asString(null);
    }

    private Response invoke(String action, String json) {
        try {
            return handler.handle(action, mapper.readTree(json), REGION);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
