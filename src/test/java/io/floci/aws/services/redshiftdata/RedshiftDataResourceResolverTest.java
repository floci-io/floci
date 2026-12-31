package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.redshift.RedshiftCredentialBroker;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RedshiftDataResourceResolverTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "acc";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RedshiftCredentialBroker broker = new RedshiftCredentialBroker();

    private static Cluster cluster() {
        Cluster c = new Cluster();
        c.setClusterIdentifier("wh");
        c.setMasterUsername("admin");
        c.setMasterPassword("Secret123");
        c.setContainerHost("127.0.0.1");
        c.setContainerPort(55432);
        return c;
    }

    private final RedshiftServerlessService serverless = mock(RedshiftServerlessService.class);

    private RedshiftDataResourceResolver resolver(RedshiftService redshift, SecretsManagerService secrets) {
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT);
        when(regionResolver.getDefaultRegion()).thenReturn(REGION);
        return new RedshiftDataResourceResolver(redshift, secrets, mapper, broker, regionResolver, serverless);
    }

    @Test
    void copyJobRunUsesTheProxyForSingleStatementsAndBatches() {
        Cluster target = cluster();
        target.setProxyPort(5439);
        RedshiftService redshift = mock(RedshiftService.class);
        when(redshift.describeClusters("wh")).thenReturn(List.of(target));
        ObjectNode request = mapper.createObjectNode().put("ClusterIdentifier", "wh")
                .put("DbUser", "admin").put("Database", "dev").put("Sql", "COPY JOB RUN ingest");
        RedshiftDataResourceResolver resolver = resolver(redshift, mock(SecretsManagerService.class));
        assertEquals(5439, resolver.resolve(request, REGION).port());
        request.remove("Sql");
        request.putArray("Sqls").add("SELECT 1").add("COPY JOB RUN ingest");
        assertEquals(5439, resolver.resolve(request, REGION).port());
    }

    @Test
    void resolvesClusterIdentifierAndMasterDbUser() {
        RedshiftService redshift = mock(RedshiftService.class);
        when(redshift.describeClusters("wh")).thenReturn(List.of(cluster()));

        ObjectNode req = mapper.createObjectNode();
        req.put("ClusterIdentifier", "wh");
        req.put("DbUser", "admin");
        req.put("Database", "dev");

        RedshiftDataResourceResolver.DatabaseTarget target =
                resolver(redshift, mock(SecretsManagerService.class)).resolve(req, REGION);

        assertEquals("127.0.0.1", target.host());
        assertEquals(55432, target.port());
        assertEquals("dev", target.database());
        assertEquals("admin", target.user());
        assertEquals("Secret123", target.password());
    }

    @Test
    void resolvesClusterProxyPortWhenSessionOrCopyRequested() {
        Cluster c = cluster();
        c.setProxyPort(5439);
        RedshiftService redshift = mock(RedshiftService.class);
        when(redshift.describeClusters("wh")).thenReturn(List.of(c));

        ObjectNode sessionReq = mapper.createObjectNode();
        sessionReq.put("ClusterIdentifier", "wh");
        sessionReq.put("DbUser", "admin");
        sessionReq.put("Database", "dev");
        sessionReq.put("SessionKeepAliveSeconds", 60);

        RedshiftDataResourceResolver.DatabaseTarget sessionTarget =
                resolver(redshift, mock(SecretsManagerService.class)).resolve(sessionReq, REGION);

        assertEquals("127.0.0.1", sessionTarget.host());
        assertEquals(5439, sessionTarget.port());

        ObjectNode copyReq = mapper.createObjectNode();
        copyReq.put("ClusterIdentifier", "wh");
        copyReq.put("DbUser", "admin");
        copyReq.put("Database", "dev");
        copyReq.put("Sql", "COPY tbl FROM 's3://bucket/key' IAM_ROLE 'arn:aws:iam::000000000000:role/Role'");

        RedshiftDataResourceResolver.DatabaseTarget copyTarget =
                resolver(redshift, mock(SecretsManagerService.class)).resolve(copyReq, REGION);

        assertEquals("127.0.0.1", copyTarget.host());
        assertEquals(5439, copyTarget.port());

        ObjectNode commentedCopy = mapper.createObjectNode();
        commentedCopy.put("ClusterIdentifier", "wh");
        commentedCopy.put("DbUser", "admin");
        commentedCopy.put("Database", "dev");
        commentedCopy.put("Sql", "/* leading comment */ COPY tbl FROM 's3://bucket/key' IAM_ROLE 'arn:aws:iam::000000000000:role/Role'");

        RedshiftDataResourceResolver.DatabaseTarget commentedTarget =
                resolver(redshift, mock(SecretsManagerService.class)).resolve(commentedCopy, REGION);

        assertEquals("127.0.0.1", commentedTarget.host());
        assertEquals(5439, commentedTarget.port());
    }

    @Test
    void resolvesClusterContainerPortWhenNoProxyNeeded() {
        Cluster c = cluster();
        c.setProxyPort(5439);
        RedshiftService redshift = mock(RedshiftService.class);
        when(redshift.describeClusters("wh")).thenReturn(List.of(c));

        ObjectNode req = mapper.createObjectNode();
        req.put("ClusterIdentifier", "wh");
        req.put("DbUser", "admin");
        req.put("Database", "dev");
        req.put("Sql", "SELECT 1");

        RedshiftDataResourceResolver.DatabaseTarget target =
                resolver(redshift, mock(SecretsManagerService.class)).resolve(req, REGION);

        assertEquals(c.getContainerHost(), target.host());
        assertEquals(c.getContainerPort(), target.port());
    }

    @Test
    void aProvisionedClusterArnCarriesTheCallersAccount() {
        RedshiftService redshift = mock(RedshiftService.class);
        when(redshift.describeClusters("wh")).thenReturn(List.of(cluster()));
        ObjectNode req = mapper.createObjectNode();
        req.put("ClusterIdentifier", "wh");
        req.put("DbUser", "admin");
        req.put("Database", "dev");

        RedshiftDataResourceResolver.DatabaseTarget target =
                resolver(redshift, mock(SecretsManagerService.class)).resolve(req, REGION);

        assertEquals("arn:aws:redshift:us-east-1:" + ACCOUNT + ":cluster:wh", target.arn());
    }

    @Test
    void dbUserTargetUsesTheRequestRegionForAuditDelivery() {
        RedshiftService redshift = mock(RedshiftService.class);
        when(redshift.describeClusters("wh")).thenReturn(List.of(cluster()));
        ObjectNode request = mapper.createObjectNode().put("ClusterIdentifier", "wh")
                .put("Database", "dev").put("DbUser", "admin");
        RedshiftDataResourceResolver.DatabaseTarget target =
                resolver(redshift, mock(SecretsManagerService.class)).resolve(request, "us-west-2");
        assertEquals("arn:aws:redshift:us-west-2:acc:cluster:wh", target.arn());
    }

    private static RedshiftServerlessService.WorkgroupTarget workgroupTarget() {
        return workgroupTarget("analytics");
    }

    private static RedshiftServerlessService.WorkgroupTarget workgroupTarget(String database) {
        return new RedshiftServerlessService.WorkgroupTarget(
                "arn:aws:redshift-serverless:us-east-1:" + ACCOUNT + ":workgroup/wg-id", "wg-1",
                "127.0.0.1", 55433, database, "root", "Secret123", "root",
                List.of("arn:aws:iam::" + ACCOUNT + ":role/Spectrum"));
    }

    @Test
    void resolvesAWorkgroupAsTheNamespaceAdminWhenNoSecretIsGiven() {
        when(serverless.getWorkgroupTarget("wg-1", REGION)).thenReturn(workgroupTarget());
        ObjectNode req = mapper.createObjectNode();
        req.put("WorkgroupName", "wg-1");
        req.put("Database", "analytics");

        RedshiftDataResourceResolver.DatabaseTarget target =
                resolver(mock(RedshiftService.class), mock(SecretsManagerService.class)).resolve(req, REGION);

        assertEquals("arn:aws:redshift-serverless:us-east-1:" + ACCOUNT + ":workgroup/wg-id", target.arn());
        assertEquals("127.0.0.1", target.host());
        assertEquals(55433, target.port());
        assertEquals("analytics", target.database());
        assertEquals("root", target.user());
        assertEquals("Secret123", target.password());
        assertEquals(ACCOUNT, target.spectrum().accountId());
        assertEquals(ACCOUNT + ":serverless_us-east-1_wg-1", target.spectrum().clusterKey());
        assertEquals("analytics", target.spectrum().databaseName());
        assertEquals(List.of("arn:aws:iam::" + ACCOUNT + ":role/Spectrum"), target.spectrum().iamRoleArns());
    }

    @Test
    void aWorkgroupWithASecretConnectsWithTheSecretsCredentials() {
        when(serverless.getWorkgroupTarget("wg-1", REGION)).thenReturn(workgroupTarget());
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        String secretArn = "arn:aws:secretsmanager:us-east-1:" + ACCOUNT + ":secret:wg-creds";
        SecretVersion version = new SecretVersion();
        version.setSecretString("{\"username\":\"root\",\"password\":\"Secret123\"}");
        when(secrets.getSecretValue(eq(secretArn), any(), any(), eq(REGION))).thenReturn(version);
        ObjectNode req = mapper.createObjectNode();
        req.put("WorkgroupName", "wg-1");
        req.put("Database", "dev");
        req.put("SecretArn", secretArn);

        RedshiftDataResourceResolver.DatabaseTarget target =
                resolver(mock(RedshiftService.class), secrets).resolve(req, REGION);

        assertEquals("dev", target.database());
        assertEquals("dev", target.spectrum().databaseName());
        assertEquals("root", target.user());
        assertEquals("Secret123", target.password());
        assertEquals(55433, target.port());
    }

    @Test
    void aWorkgroupWithARenamedAdminSecretConnectsWithTheBackendRole() {
        String secretArn = "arn:aws:secretsmanager:us-east-1:" + ACCOUNT + ":secret:redshift-serverless/ns-1";
        RedshiftServerlessService.WorkgroupTarget renamedTarget = new RedshiftServerlessService.WorkgroupTarget(
                "arn:aws:redshift-serverless:us-east-1:" + ACCOUNT + ":workgroup/wg-id", "wg-1",
                "127.0.0.1", 55433, "analytics", "root", "Secret123", "renamed_admin",
                List.of("arn:aws:iam::" + ACCOUNT + ":role/Spectrum"), secretArn);
        when(serverless.getWorkgroupTarget("wg-1", REGION)).thenReturn(renamedTarget);
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        SecretVersion version = new SecretVersion();
        version.setSecretString("{\"username\":\"renamed_admin\",\"password\":\"Secret123\"}");
        when(secrets.getSecretValue(eq(secretArn), any(), any(), eq(REGION))).thenReturn(version);
        ObjectNode req = mapper.createObjectNode();
        req.put("WorkgroupName", "wg-1");
        req.put("Database", "analytics");
        req.put("SecretArn", secretArn);

        RedshiftDataResourceResolver.DatabaseTarget target =
                resolver(mock(RedshiftService.class), secrets).resolve(req, REGION);

        assertEquals("root", target.user());
        assertEquals("Secret123", target.password());
        assertEquals(55433, target.port());
    }

    @Test
    void aWorkgroupResolvesAPartialManagedSecretArnToTheBackendRole() {
        String fullSecretArn = "arn:aws:secretsmanager:us-east-1:" + ACCOUNT
                + ":secret:redshift-serverless/ns-1-AbCdEf";
        String partialSecretArn = "arn:aws:secretsmanager:us-east-1:" + ACCOUNT
                + ":secret:redshift-serverless/ns-1";
        RedshiftServerlessService.WorkgroupTarget renamedTarget = new RedshiftServerlessService.WorkgroupTarget(
                "arn:aws:redshift-serverless:us-east-1:" + ACCOUNT + ":workgroup/wg-id", "wg-1",
                "127.0.0.1", 55433, "analytics", "root", "Secret123", "renamed_admin",
                List.of("arn:aws:iam::" + ACCOUNT + ":role/Spectrum"), fullSecretArn);
        when(serverless.getWorkgroupTarget("wg-1", REGION)).thenReturn(renamedTarget);
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        SecretVersion version = new SecretVersion();
        version.setSecretString("{\"username\":\"renamed_admin\",\"password\":\"Secret123\"}");
        when(secrets.getSecretValue(eq(partialSecretArn), any(), any(), eq(REGION))).thenReturn(version);
        Secret metadata = new Secret();
        metadata.setArn(fullSecretArn);
        when(secrets.describeSecret(partialSecretArn, REGION)).thenReturn(metadata);
        ObjectNode req = mapper.createObjectNode();
        req.put("WorkgroupName", "wg-1");
        req.put("Database", "analytics");
        req.put("SecretArn", partialSecretArn);

        RedshiftDataResourceResolver.DatabaseTarget target =
                resolver(mock(RedshiftService.class), secrets).resolve(req, REGION);

        assertEquals("root", target.user());
        assertEquals("Secret123", target.password());
    }

    @Test
    void aCallerOwnedSecretDoesNotRewriteUsernameEvenWhenMatchingAdminUsername() {
        String managedSecretArn = "arn:aws:secretsmanager:us-east-1:" + ACCOUNT + ":secret:redshift-serverless/ns-1";
        String callerSecretArn = "arn:aws:secretsmanager:us-east-1:" + ACCOUNT + ":secret:caller-secret";
        RedshiftServerlessService.WorkgroupTarget renamedTarget = new RedshiftServerlessService.WorkgroupTarget(
                "arn:aws:redshift-serverless:us-east-1:" + ACCOUNT + ":workgroup/wg-id", "wg-1",
                "127.0.0.1", 55433, "analytics", "root", "Secret123", "report_reader",
                List.of("arn:aws:iam::" + ACCOUNT + ":role/Spectrum"), managedSecretArn);
        when(serverless.getWorkgroupTarget("wg-1", REGION)).thenReturn(renamedTarget);
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        SecretVersion version = new SecretVersion();
        version.setSecretString("{\"username\":\"report_reader\",\"password\":\"ReaderPass123\"}");
        when(secrets.getSecretValue(eq(callerSecretArn), any(), any(), eq(REGION))).thenReturn(version);
        ObjectNode req = mapper.createObjectNode();
        req.put("WorkgroupName", "wg-1");
        req.put("Database", "analytics");
        req.put("SecretArn", callerSecretArn);

        RedshiftDataResourceResolver.DatabaseTarget target =
                resolver(mock(RedshiftService.class), secrets).resolve(req, REGION);

        assertEquals("report_reader", target.user());
        assertEquals("ReaderPass123", target.password());
        assertEquals(55433, target.port());
    }

    @Test
    void aWorkgroupRejectsAClusterIdentifier() {
        when(serverless.getWorkgroupTarget("wg-1", REGION)).thenReturn(workgroupTarget());
        RedshiftDataResourceResolver resolver = resolver(mock(RedshiftService.class), mock(SecretsManagerService.class));

        ObjectNode both = mapper.createObjectNode();
        both.put("WorkgroupName", "wg-1");
        both.put("ClusterIdentifier", "wh");
        both.put("Database", "analytics");
        assertEquals("ValidationException", assertThrows(AwsException.class, () -> resolver.resolve(both, REGION))
                .getErrorCode());
    }

    @Test
    void aWorkgroupRoutesUserCreatedDatabasesWithoutChangingItsIdentity() {
        when(serverless.getWorkgroupTarget("wg-1", REGION)).thenReturn(workgroupTarget());
        RedshiftDataResourceResolver resolver = resolver(mock(RedshiftService.class), mock(SecretsManagerService.class));

        ObjectNode request = mapper.createObjectNode().put("WorkgroupName", "wg-1").put("Database", "dev");
        RedshiftDataResourceResolver.DatabaseTarget target = resolver.resolve(request, REGION);
        assertEquals("dev", target.database());
        assertEquals("dev", target.spectrum().databaseName());
        assertEquals(workgroupTarget().arn(), target.arn());
        assertEquals("wg-1", target.workgroupName());
        assertEquals("root", target.user());
        assertEquals("IAMR:floci", target.dbIdentity().role());
        assertEquals(55433, target.port());
    }

    @Test
    void aWorkgroupStillRequiresADatabaseAndPropagatesAMissingWorkgroup() {
        when(serverless.getWorkgroupTarget("absent-wg", REGION))
                .thenThrow(new AwsException("ResourceNotFoundException", "no such workgroup", 404));
        RedshiftDataResourceResolver resolver = resolver(mock(RedshiftService.class), mock(SecretsManagerService.class));

        ObjectNode noDatabase = mapper.createObjectNode();
        noDatabase.put("WorkgroupName", "wg-1");
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> resolver.resolve(noDatabase, REGION)).getErrorCode());

        ObjectNode absent = mapper.createObjectNode();
        absent.put("WorkgroupName", "absent-wg");
        absent.put("Database", "dev");
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> resolver.resolve(absent, REGION)).getErrorCode());
    }

    @Test
    void rejectsNullCharacterInDatabaseBeforeLookingUpBackend() {
        RedshiftDataResourceResolver resolver = resolver(mock(RedshiftService.class), mock(SecretsManagerService.class));
        ObjectNode request = mapper.createObjectNode().put("WorkgroupName", "wg-1")
                .put("Database", "analytics\0user");
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> resolver.resolve(request, REGION)).getErrorCode());
        verifyNoInteractions(serverless);
    }

    @Test
    void acceptsTheExactInitialDatabaseNameEvenBeyondTheBackendByteLimit() {
        RedshiftDataResourceResolver resolver = resolver(mock(RedshiftService.class), mock(SecretsManagerService.class));
        for (int length : List.of(64, 127)) {
            String database = "a".repeat(length);
            when(serverless.getWorkgroupTarget("wg-1", REGION)).thenReturn(workgroupTarget(database));
            ObjectNode request = mapper.createObjectNode().put("WorkgroupName", "wg-1").put("Database", database);
            RedshiftDataResourceResolver.DatabaseTarget target = resolver.resolve(request, REGION);
            assertEquals(database, target.database());
            assertEquals(database, target.spectrum().databaseName());
            // A different overlong name with the same PostgreSQL prefix must still be rejected.
            request.put("Database", database.substring(0, length - 1) + "b");
            AwsException error = assertThrows(AwsException.class, () -> resolver.resolve(request, REGION));
            assertEquals("ValidationException", error.getErrorCode());
            assertEquals("Database cannot exceed 63 UTF-8 bytes.", error.getMessage());
        }
    }

    @Test
    void rejectsOverlongAlternateServerlessDatabase() {
        when(serverless.getWorkgroupTarget("wg-1", REGION)).thenReturn(workgroupTarget());
        RedshiftDataResourceResolver resolver = resolver(mock(RedshiftService.class), mock(SecretsManagerService.class));
        for (String database : List.of("a".repeat(64), "é".repeat(32))) {
            ObjectNode request = mapper.createObjectNode().put("WorkgroupName", "wg-1").put("Database", database);
            AwsException error = assertThrows(AwsException.class, () -> resolver.resolve(request, REGION));
            assertEquals("ValidationException", error.getErrorCode());
            assertEquals("Database cannot exceed 63 UTF-8 bytes.", error.getMessage());
        }
    }

    @Test
    void rejectsMalformedUtf16DatabaseBeforeLookingUpBackend() {
        when(serverless.getWorkgroupTarget("wg-1", REGION)).thenReturn(workgroupTarget());
        RedshiftDataResourceResolver resolver = resolver(mock(RedshiftService.class), mock(SecretsManagerService.class));
        for (String database : List.of("db\ud800", "db\udc00")) {
            ObjectNode request = mapper.createObjectNode().put("WorkgroupName", "wg-1").put("Database", database);
            assertEquals("ValidationException", assertThrows(AwsException.class,
                    () -> resolver.resolve(request, REGION)).getErrorCode());
        }
        verifyNoInteractions(serverless);
    }

    @Test
    void acceptsLiteralServerlessDatabaseNamesWithinTheBackendByteLimit() {
        when(serverless.getWorkgroupTarget("wg-1", REGION)).thenReturn(workgroupTarget());
        RedshiftDataResourceResolver resolver = resolver(mock(RedshiftService.class), mock(SecretsManagerService.class));
        for (String database : List.of(" ", "a".repeat(63), "é".repeat(31) + "a", "db\ud83d\ude00")) {
            ObjectNode request = mapper.createObjectNode().put("WorkgroupName", "wg-1").put("Database", database);
            assertEquals(database, resolver.resolve(request, REGION).database());
        }
    }

    @Test
    void rejectsUnknownCluster() {
        RedshiftService redshift = mock(RedshiftService.class);
        when(redshift.describeClusters("missing"))
                .thenThrow(new AwsException("ClusterNotFound", "Cluster missing not found", 404));
        ObjectNode req = mapper.createObjectNode();
        req.put("ClusterIdentifier", "missing");
        req.put("DbUser", "admin");
        req.put("Database", "dev");
        AwsException e = assertThrows(AwsException.class,
                () -> resolver(redshift, mock(SecretsManagerService.class)).resolve(req, REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void rejectsNonMasterDbUser() {
        RedshiftService redshift = mock(RedshiftService.class);
        when(redshift.describeClusters("wh")).thenReturn(List.of(cluster()));
        ObjectNode req = mapper.createObjectNode();
        req.put("ClusterIdentifier", "wh");
        req.put("DbUser", "analyst");
        req.put("Database", "dev");
        AwsException e = assertThrows(AwsException.class,
                () -> resolver(redshift, mock(SecretsManagerService.class)).resolve(req, REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void resolvesLiveMintedDbUserAsMaster() {
        RedshiftService redshift = mock(RedshiftService.class);
        when(redshift.describeClusters("wh")).thenReturn(List.of(cluster()));
        broker.issue(ACCOUNT, "wh", "analyst", List.of(), 900);

        ObjectNode req = mapper.createObjectNode();
        req.put("ClusterIdentifier", "wh");
        req.put("DbUser", "analyst");
        req.put("Database", "dev");

        RedshiftDataResourceResolver.DatabaseTarget target =
                resolver(redshift, mock(SecretsManagerService.class)).resolve(req, REGION);

        assertEquals("admin", target.user());
        assertEquals("analyst", target.auditUser());
        assertEquals("Secret123", target.password());
    }

    @Test
    void resolvesSecretArn() {
        RedshiftService redshift = mock(RedshiftService.class);
        when(redshift.describeClusters("wh")).thenReturn(List.of(cluster()));
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        SecretVersion secret = new SecretVersion();
        secret.setSecretString("{\"username\":\"svc\",\"password\":\"p4ss\"}");
        when(secrets.getSecretValue(eq("arn:aws:secretsmanager:us-east-1:000000000000:secret:wh-creds"), any(), any(), eq(REGION)))
                .thenReturn(secret);

        ObjectNode req = mapper.createObjectNode();
        req.put("SecretArn", "arn:aws:secretsmanager:us-east-1:000000000000:secret:wh-creds");
        req.put("ClusterIdentifier", "wh");
        req.put("Database", "dev");

        RedshiftDataResourceResolver.DatabaseTarget target = resolver(redshift, secrets).resolve(req, REGION);
        assertEquals("svc", target.user());
        assertEquals("p4ss", target.password());
    }

    @Test
    void rejectsCrossRegionSecretArn() {
        ObjectNode req = mapper.createObjectNode();
        req.put("SecretArn", "arn:aws:secretsmanager:eu-west-1:000000000000:secret:wh-creds");
        req.put("ClusterIdentifier", "wh");
        req.put("Database", "dev");
        AwsException e = assertThrows(AwsException.class,
                () -> resolver(mock(RedshiftService.class), mock(SecretsManagerService.class)).resolve(req, REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }

    @Test
    void rejectsClusterWithNoContainerRuntime() {
        Cluster c = cluster();
        c.setContainerHost("");
        c.setContainerPort(0);
        RedshiftService redshift = mock(RedshiftService.class);
        when(redshift.describeClusters("wh")).thenReturn(List.of(c));
        ObjectNode req = mapper.createObjectNode();
        req.put("ClusterIdentifier", "wh");
        req.put("DbUser", "admin");
        req.put("Database", "dev");
        AwsException e = assertThrows(AwsException.class,
                () -> resolver(redshift, mock(SecretsManagerService.class)).resolve(req, REGION));
        assertEquals("ValidationException", e.getErrorCode());
    }
}
