package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.cloudformation.provisioners.UpdateCleanupResult;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterParameterGroup;
import io.floci.aws.services.rds.model.DbClusterSnapshot;
import io.floci.aws.services.rds.model.DbEndpoint;
import io.floci.aws.services.rds.model.DbInstance;
import io.floci.aws.services.rds.model.DbInstanceSettings;
import io.floci.aws.services.rds.model.DbParameterGroup;
import io.floci.aws.services.rds.model.DbProxy;
import io.floci.aws.services.rds.model.DbProxyAuth;
import io.floci.aws.services.rds.model.DbProxyTargetGroup;
import io.floci.aws.services.rds.model.DbRoleAssociation;
import io.floci.aws.services.rds.model.DbSubnetGroup;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssm.model.Parameter;
import io.floci.aws.services.ssm.model.ParameterHistory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Verifies CloudFormation provisions RDS resources by delegating to {@link RdsService} (mocked, so
 * no containers start) and maps CFN properties to the right create-method arguments, with
 * Ref/GetAtt set from the returned resource.
 */
class RdsCfnProvisionerTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private RdsService rdsService;
    private SecretsManagerService secretsManagerService;
    private SsmService ssmService;
    private CfnResourceDispatcher provisioner;
    private Function<String, String> importResolver;
    private Map<String, Boolean> conditions;
    private Map<String, String> parameters;

    @BeforeEach
    void setUp() {
        rdsService = mock(RdsService.class);
        when(rdsService.instanceCertificate(any())).thenReturn(
                new RdsService.InstanceCertificate("rds-ca-rsa2048-g1", Instant.parse("2061-05-25T23:34:57Z")));
        secretsManagerService = mock(SecretsManagerService.class);
        ssmService = mock(SsmService.class);
        importResolver = name -> null;
        conditions = Map.of();
        parameters = Map.of();
        provisioner = CfnProvisionerFixture.builder()
                .ssm(ssmService)
                .secretsManager(secretsManagerService)
                .objectMapper(mapper)
                .rds(rdsService)
                .build();
    }

    private CloudFormationTemplateEngine engine() {
        return engine(parameters);
    }

    private CloudFormationTemplateEngine engine(Map<String, String> parameterValues) {
        return new CloudFormationTemplateEngine("000000000000", "us-east-1", "my-stack",
                "stack/id", parameterValues, Map.of(), Map.of(), conditions, Map.of(), mapper,
                importResolver);
    }

    private JsonNode props(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private StackResource provision(String logicalId, String type, String json) {
        return provision(logicalId, type, json, "us-east-1");
    }

    private StackResource provision(String logicalId, String type, String json, String region) {
        return provisioner.provision(logicalId, type, props(json), engine(),
                region, "000000000000", "my-stack");
    }

    private StackResource provisionExisting(String logicalId, String type, String json,
                                            String region, String physicalId,
                                            Map<String, String> attributes) {
        return provisioner.provision(logicalId, type, props(json), engine(),
                region, "000000000000", "my-stack", physicalId, attributes);
    }

    /**
     * Simulates an UpdateStack re-invocation: {@code provision()} is called again for the same
     * resource with the physical id it was already assigned, exactly as CloudFormationService does
     * on every update regardless of whether the resource's properties actually changed.
     */
    private StackResource provisionUpdate(String logicalId, String type, String json, String existingPhysicalId) {
        return provisioner.provision(logicalId, type, props(json), engine(),
                "us-east-1", "000000000000", "my-stack", existingPhysicalId, Map.of());
    }

    /** Any {@code createDbInstance} call returns {@code instance}. */
    private void stubCreateDbInstance(DbInstance instance) {
        stubCreateDbInstance(invocation -> instance);
    }

    private void stubCreateDbInstance(Answer<DbInstance> answer) {
        when(rdsService.createDbInstance(any(), any(), any(), any(), any(), any(), any(),
                anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(),
                any(), anyMap(), anyList(), nullable(String.class), nullable(String.class),
                anyBoolean(), any(DbInstanceSettings.class))).thenAnswer(answer);
    }

    /** Any {@code createDbInstance} call returns an instance named {@code id}, which this returns. */
    private DbInstance stubCreatedInstance(String id) {
        DbInstance created = dbInstance(id);
        stubCreateDbInstance(created);
        return created;
    }

    /** RdsService has an instance named {@code id} on file and hands it back from an in-place modify. */
    private DbInstance stubInstanceOnFile(String id) {
        DbInstance onFile = dbInstance(id);
        when(rdsService.getDbInstance(id, "us-east-1")).thenReturn(onFile);
        when(rdsService.modifyDbInstance(eq(id), any(), any(), any(), any(), any(), any(), any(),
                any(DbInstanceSettings.class))).thenReturn(onFile);
        return onFile;
    }

    /** A DB instance named {@code id}; stubbed with doReturn so it can be built inside an Answer. */
    private static DbInstance dbInstance(String id) {
        DbInstance instance = mock(DbInstance.class);
        doReturn(id).when(instance).getDbInstanceIdentifier();
        return instance;
    }

    @Test
    void provisionsDbInstanceWithMappedArgsAndEndpointAttributes() {
        DbInstance instance = stubCreatedInstance("mydb");
        when(instance.getEndpoint()).thenReturn(new DbEndpoint("mydb.local", 5432));
        when(instance.getDbInstanceArn()).thenReturn("arn:aws:rds:us-east-1:000000000000:db:mydb");
        when(instance.getDbiResourceId()).thenReturn("db-ABCDEFGHIJKLMNOP");

        StackResource r = provision("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","EngineVersion":"16",
                 "MasterUsername":"admin","MasterUserPassword":"secret","DBName":"appdb",
                 "AllocatedStorage":50,"DBInstanceClass":"db.t3.small"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertEquals("mydb", r.getPhysicalId());
        assertEquals("mydb.local", r.getAttributes().get("Endpoint.Address"));
        assertEquals("5432", r.getAttributes().get("Endpoint.Port"));
        assertEquals("arn:aws:rds:us-east-1:000000000000:db:mydb", r.getAttributes().get("DBInstanceArn"));
        // The schema declares DbiResourceId readOnly and RdsService already assigns one, so it is
        // a real GetAtt key rather than a recorded gap.
        assertEquals("db-ABCDEFGHIJKLMNOP", r.getAttributes().get("DbiResourceId"));
        // CFN properties mapped to the create-method arguments; absent optionals are null.
        verify(rdsService).createDbInstance("mydb", "postgres", "16", "admin", "secret",
                "appdb", "db.t3.small", 50, false, null, null, null,
                null, false, false, null, Map.of(), List.of(), null, "us-east-1", true,
                DbInstanceSettings.defaults());
    }

    @Test
    void aDbInstanceTakesItsCaCertificateAndExposesItsDetails() {
        DbInstance instance = stubCreatedInstance("mydb");
        when(rdsService.instanceCertificate(instance)).thenReturn(
                new RdsService.InstanceCertificate("rds-ca-ecc384-g1", Instant.parse("2121-05-25T23:41:55Z")));

        StackResource r = provision("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret","CACertificateIdentifier":"rds-ca-ecc384-g1"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertEquals("rds-ca-ecc384-g1", r.getAttributes().get("CertificateDetails.CAIdentifier"));
        assertEquals("2121-05-25T23:41:55Z", r.getAttributes().get("CertificateDetails.ValidTill"));
        verify(rdsService).createDbInstance("mydb", "postgres", null, "admin", "secret",
                null, "db.t3.micro", 20, false, null, null, null,
                null, false, false, null, Map.of(), List.of(), null, "us-east-1", true,
                DbInstanceSettings.defaults().withCaCertificateIdentifier("rds-ca-ecc384-g1"));
    }

    @Test
    void deletesANewDbInstanceWhoseAssociatedRolesAreRefused() {
        DbInstance instance = stubCreatedInstance("mydb");
        when(rdsService.addRoleToDbInstance("us-east-1", "mydb", "arn:aws:iam::000000000000:role/a", "s3Import"))
                .thenReturn(instance);
        when(rdsService.addRoleToDbInstance("us-east-1", "mydb", "arn:aws:iam::000000000000:role/b", "s3Import"))
                .thenThrow(new AwsException("InvalidParameterValue", "s3Import is not supported here", 400));

        StackResource r = provision("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret","AssociatedRoles":[
                   {"RoleArn":"arn:aws:iam::000000000000:role/a","FeatureName":"s3Import"},
                   {"RoleArn":"arn:aws:iam::000000000000:role/b","FeatureName":"s3Import"}]}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("s3Import is not supported here"), r.getStatusReason());
        verify(rdsService).deleteDbInstance("mydb", "us-east-1");
    }

    @Test
    void provisionsDbInstanceInStackRegion() {
        stubCreatedInstance("mydb");

        provision("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret"}
                """, "us-west-2");

        verify(rdsService).createDbInstance("mydb", "postgres", null, "admin", "secret",
                null, "db.t3.micro", 20, false, null, null, null,
                null, false, false, null, Map.of(), List.of(), null, "us-west-2", true,
                DbInstanceSettings.defaults());
    }

    @Test
    void provisionsDbClusterWithReaderEndpoint() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(cluster.getEndpoint()).thenReturn(new DbEndpoint("mycluster.local", 5432));
        when(cluster.getReaderEndpoint()).thenReturn(new DbEndpoint("mycluster-ro.local", 5432));
        when(cluster.getDbClusterArn()).thenReturn("arn:aws:rds:us-east-1:000000000000:cluster:mycluster");
        when(cluster.getDbClusterResourceId()).thenReturn("cluster-ABCDEFGHIJKLMNOP");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","EngineVersion":"16.3",
                 "MasterUsername":"admin","MasterUserPassword":"secret","DatabaseName":"appdb"}
                """);

        assertEquals("mycluster", r.getPhysicalId());
        assertEquals("mycluster.local", r.getAttributes().get("Endpoint.Address"));
        assertEquals("mycluster-ro.local", r.getAttributes().get("ReadEndpoint.Address"));
        assertEquals("5432", r.getAttributes().get("Endpoint.Port"));
        assertEquals("arn:aws:rds:us-east-1:000000000000:cluster:mycluster",
                r.getAttributes().get("DBClusterArn"));
        // Same as DbiResourceId on the instance: declared readOnly and already assigned by the
        // service, so it belongs in the attributes rather than in the gaps file.
        assertEquals("cluster-ABCDEFGHIJKLMNOP", r.getAttributes().get("DBClusterResourceId"));
        verify(rdsService).createDbCluster("mycluster", "aurora-postgresql", "16.3",
                "admin", "secret", "appdb", false, null, null, null, false, "us-east-1",
                null, null, null, false, null, null, false, null, false);
    }

    @Test
    void dbClusterPassesTemplateGroupsProtectionAndWindowsToTheRequestSettings() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "VpcSecurityGroupIds":["sg-a","sg-b"],"DeletionProtection":true,
                 "PreferredBackupWindow":"03:00-04:00","PreferredMaintenanceWindow":"Mon:05:00-Mon:06:00"}
                """);
        verify(rdsService).setDbClusterRequestSettings("mycluster", "us-east-1", List.of("sg-a", "sg-b"),
                "03:00-04:00", "Mon:05:00-Mon:06:00");
    }

    @Test
    void dbClusterWithoutTemplateGroupsLeavesGroupsToTheServiceDefault() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql"}
                """);
        verify(rdsService).setDbClusterRequestSettings(eq("mycluster"), eq("us-east-1"), isNull(),
                nullable(String.class), nullable(String.class));
    }

    @Test
    void dbClusterEnableHttpEndpointIsAppliedOnCreateAndUpdate() {
        createDbClusterEchoesRequestedId();
        DbCluster enabled = mock(DbCluster.class);
        when(enabled.getDbClusterIdentifier()).thenReturn("dataapi");
        when(enabled.isHttpEndpointEnabled()).thenReturn(true);
        when(rdsService.setHttpEndpoint("us-east-1", "dataapi", true)).thenReturn(enabled);

        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"dataapi","Engine":"aurora-postgresql","EnableHttpEndpoint":true}
                """);
        assertEquals("CREATE_COMPLETE", r.getStatus());
        verify(rdsService).setHttpEndpoint("us-east-1", "dataapi", true);

        // An update that leaves the property out turns the endpoint off again.
        when(rdsService.getDbCluster("dataapi", "us-east-1")).thenReturn(enabled);
        when(rdsService.modifyDbCluster(eq("dataapi"), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(enabled);
        DbCluster disabled = mock(DbCluster.class);
        when(disabled.getDbClusterIdentifier()).thenReturn("dataapi");
        when(rdsService.setHttpEndpoint("us-east-1", "dataapi", false)).thenReturn(disabled);
        provisionExisting("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"dataapi","Engine":"aurora-postgresql"}
                """, "us-east-1", "dataapi", Map.of("DBClusterIdentifier", "dataapi"));
        verify(rdsService).setHttpEndpoint("us-east-1", "dataapi", false);
    }

    @Test
    void aMalformedEnableHttpEndpointFailsInsteadOfTurningTheEndpointOff() {
        DbCluster enabled = mock(DbCluster.class);
        when(enabled.getDbClusterIdentifier()).thenReturn("dataapi");
        when(enabled.isHttpEndpointEnabled()).thenReturn(true);
        when(rdsService.getDbCluster("dataapi", "us-east-1")).thenReturn(enabled);
        when(rdsService.modifyDbCluster(eq("dataapi"), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(enabled);

        StackResource r = provisionExisting("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"dataapi","Engine":"aurora-postgresql","EnableHttpEndpoint":"yes"}
                """, "us-east-1", "dataapi", Map.of("DBClusterIdentifier", "dataapi"));

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("EnableHttpEndpoint must be true or false"), r.getStatusReason());
        verify(rdsService, never()).setHttpEndpoint(any(), any(), anyBoolean());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void anUpdateWindowOverlappingTheStoredOneFailsBeforeTheClusterIsModified() {
        DbCluster existing = mock(DbCluster.class);
        when(existing.getDbClusterIdentifier()).thenReturn("mycluster");
        when(existing.getPreferredMaintenanceWindow()).thenReturn("mon:05:00-mon:06:00");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(existing);
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(existing);

        StackResource r = provisionExisting("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","MasterUserPassword":"changed",
                 "PreferredBackupWindow":"05:00-06:00"}
                """, "us-east-1", "mycluster", Map.of("DBClusterIdentifier", "mycluster"));

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("must not overlap"), r.getStatusReason());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(rdsService, never()).setDbClusterRequestSettings(any(), any(), any(), any(), any());
    }

    @Test
    void dbClusterEnableHttpEndpointOnANonAuroraEngineFailsBeforeCreating() {
        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"dataapi","Engine":"postgres","EnableHttpEndpoint":true}
                """);
        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("Aurora"), r.getStatusReason());
        verify(rdsService, never()).createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
    }

    @Test
    void provisionsDbClusterInStackRegion() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql"}
                """, "us-west-2");

        verify(rdsService).createDbCluster("mycluster", "aurora-postgresql", null,
                null, null, null, false, null, null, null, false, "us-west-2",
                null, null, null, false, null, null, false, null, false);
    }

    @Test
    void provisionsDbClusterInTheSubnetGroupTheTemplateNames() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "DBSubnetGroupName":"app-subnets"}
                """);

        verify(rdsService).createDbCluster("mycluster", "aurora-postgresql", null,
                null, null, null, false, null, "app-subnets", null, false, "us-east-1",
                null, null, null, false, null, null, false, null, false);
    }

    @Test
    void dbClusterAvailabilityZonesReachTheService() {
        List<String> zones = List.of("us-east-1b", "us-east-1a");
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.requireClusterAvailabilityZones("us-east-1", "app-subnets", null, zones)).thenReturn(zones);
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);
        when(rdsService.setClusterAvailabilityZones("us-east-1", "mycluster", zones)).thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "DBSubnetGroupName":"app-subnets","AvailabilityZones":["us-east-1b","us-east-1a"]}
                """);

        verify(rdsService).createDbCluster("mycluster", "aurora-postgresql", null,
                null, null, null, false, null, "app-subnets", "us-east-1b", false, "us-east-1",
                null, null, null, false, null, null, false, null, false);
        verify(rdsService).setClusterAvailabilityZones("us-east-1", "mycluster", zones);
    }

    @Test
    void dbClusterWithoutAvailabilityZonesKeepsTheServiceDefault() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql"}
                """);

        verify(rdsService, never()).setClusterAvailabilityZones(any(), any(), any());
    }

    @Test
    void provisionsDbClusterWithServerlessV2Scaling() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "ServerlessV2ScalingConfiguration":{
                   "MinCapacity":0,"MaxCapacity":16,"SecondsUntilAutoPause":600}}
                """);

        verify(rdsService).createDbCluster("mycluster", "aurora-postgresql", null,
                null, null, null, false, null, null, null, false, "us-east-1",
                0.0, 16.0, 600, false, null, null, false, null, false);
    }

    @Test
    void provisionsDbClusterWithEngineModeAndStorageEncrypted() {
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "EngineMode":"serverless","StorageEncrypted":true}
                """);

        verify(rdsService).createDbCluster("mycluster", "aurora-postgresql", null,
                null, null, null, false, null, null, null, false, "us-east-1",
                null, null, null, false, null, "serverless", true, null, false);
    }

    @Test
    void rejectsNonNumericServerlessV2Capacity() {
        // A non-numeric capacity is invalid input, not an absent value: the stack fails rather than
        // silently dropping the scaling configuration.
        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "ServerlessV2ScalingConfiguration":{"MinCapacity":"abc","MaxCapacity":16}}
                """);
        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("MinCapacity"), r.getStatusReason());
    }

    @Test
    void rejectsNonIntegerServerlessV2AutoPauseInterval() {
        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "ServerlessV2ScalingConfiguration":{
                   "MinCapacity":0,"MaxCapacity":16,"SecondsUntilAutoPause":"300.5"}}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("SecondsUntilAutoPause"), r.getStatusReason());
    }

    @Test
    void resolvesSecretsManagerDynamicReferencesInDbClusterCredentials() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn(
                "{\"username\":\"resolved-user\",\"password\":\"resolved-secret\"}");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(cluster.getEndpoint()).thenReturn(new DbEndpoint("mycluster.local", 5432));
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","EngineVersion":"16.3",
                 "MasterUsername":"{{resolve:secretsmanager:my-secret:SecretString:username}}",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret:SecretString:password}}",
                 "DatabaseName":"appdb"}
                """, "us-west-2");

        verify(rdsService).createDbCluster(eq("mycluster"), eq("aurora-postgresql"), eq("16.3"),
                eq("resolved-user"), eq("resolved-secret"), eq("appdb"), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
        verify(secretsManagerService, times(2))
                .getSecretValue("my-secret", null, null, "us-west-2");
    }

    @Test
    void resolvesSecretsManagerDynamicReferencesInDbInstanceCredentials() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn(
                "{\"username\":\"resolved-user\",\"password\":\"resolved-secret\"}");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        stubCreatedInstance("mydb");

        provision("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres",
                 "MasterUsername":"{{resolve:secretsmanager:my-secret:SecretString:username}}",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret:SecretString:password}}"}
                """, "us-west-2");

        verify(rdsService).createDbInstance(
                eq("mydb"), eq("postgres"), any(), eq("resolved-user"), eq("resolved-secret"),
                any(), any(), anyInt(), anyBoolean(), any(), any(), any(), any(),
                anyBoolean(), anyBoolean(), any(), anyMap(), anyList(), nullable(String.class), eq("us-west-2"),
                anyBoolean(), any(DbInstanceSettings.class));
        verify(secretsManagerService, times(2))
                .getSecretValue("my-secret", null, null, "us-west-2");
    }

    @Test
    void resolvesSecretsManagerWholeSecretShorthand() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn("resolved-secret");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret::::}}"}
                """);

        verify(rdsService).createDbCluster(
                eq("mycluster"), eq("aurora-postgresql"), any(), eq("admin"),
                eq("resolved-secret"), any(), anyBoolean(), any(), any(), any(),
                anyBoolean(), eq("us-east-1"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
        verify(secretsManagerService)
                .getSecretValue("my-secret", null, null, "us-east-1");
    }

    @Test
    void resolvesSecretsManagerArnWholeSecretShorthandInArnRegion() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn("resolved-secret");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        String secretArn =
                "arn:aws:secretsmanager:us-west-2:000000000000:secret:MySecret";
        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:%s::::}}"}
                """.formatted(secretArn));

        verify(rdsService).createDbCluster(
                eq("mycluster"), eq("aurora-postgresql"), any(), eq("admin"),
                eq("resolved-secret"), any(), anyBoolean(), any(), any(), any(),
                anyBoolean(), eq("us-east-1"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
        verify(secretsManagerService)
                .getSecretValue(secretArn, null, null, "us-west-2");
    }

    @Test
    void resolvesWholeSecretArnWhoseNameIsSecretString() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn("resolved-secret");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        String secretArn =
                "arn:aws:secretsmanager:us-west-2:000000000000:secret:SecretString";
        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:%s}}"}
                """.formatted(secretArn));

        verify(rdsService).createDbCluster(
                eq("mycluster"), eq("aurora-postgresql"), any(), eq("admin"),
                eq("resolved-secret"), any(), anyBoolean(), any(), any(), any(),
                anyBoolean(), eq("us-east-1"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
        verify(secretsManagerService)
                .getSecretValue(secretArn, null, null, "us-west-2");
    }

    @Test
    void resolvesJsonKeyFromArnWhoseNameStartsWithSecretString() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn("{\"password\":\"resolved-secret\"}");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        String secretArn =
                "arn:aws:secretsmanager:us-west-2:000000000000:secret:SecretStringName";
        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:%s:SecretString:password}}"}
                """.formatted(secretArn));

        verify(rdsService).createDbCluster(
                eq("mycluster"), eq("aurora-postgresql"), any(), eq("admin"),
                eq("resolved-secret"), any(), anyBoolean(), any(), any(), any(),
                anyBoolean(), eq("us-east-1"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
        verify(secretsManagerService)
                .getSecretValue(secretArn, null, null, "us-west-2");
    }

    @Test
    void binaryOnlySecretFailsBeforeRdsProvisioning() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn(null);
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "secret my-secret has no SecretString value to resolve"));
        verifyNoInteractions(rdsService);
    }

    @Test
    void missingSecretJsonKeyFailsBeforeRdsProvisioning() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn("{\"username\":\"admin\"}");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret:SecretString:password}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "JSON key 'password' not found in secret my-secret"));
        verifyNoInteractions(rdsService);
    }

    @Test
    void extraSecretsManagerSuffixFailsWithoutReadingSecretOrCreatingDatabase() {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret:SecretString:password:::extra}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "Invalid Secrets Manager dynamic reference"));
        verifyNoInteractions(secretsManagerService, rdsService);
    }

    @Test
    void unsupportedSecretsManagerSecretStringTypeFailsBeforeSecretLookup() {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret:SecretBinary:password}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "Invalid Secrets Manager dynamic reference"));
        verifyNoInteractions(secretsManagerService, rdsService);
    }

    @Test
    void resolvesSsmDynamicReferenceInMasterPassword() {
        Parameter param = mock(Parameter.class);
        when(param.getValue()).thenReturn("resolved-ssm");
        when(param.getType()).thenReturn("String");
        when(ssmService.getParameter(eq("/db/password"), any())).thenReturn(param);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(cluster.getEndpoint()).thenReturn(new DbEndpoint("mycluster.local", 5432));
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","EngineVersion":"16.3",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password}}",
                 "DatabaseName":"appdb"}
                """);

        // The {{resolve:ssm:<name>}} dynamic reference is substituted with the parameter value.
        verify(rdsService).createDbCluster(eq("mycluster"), eq("aurora-postgresql"), eq("16.3"),
                eq("admin"), eq("resolved-ssm"), eq("appdb"), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
    }

    @Test
    void resolvesPlaintextSsmDynamicReferenceInMasterUsername() {
        Parameter param = new Parameter("/db/username", "resolved-user", "String");
        when(ssmService.getParameter("/db/username", "us-east-1")).thenReturn(param);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"{{resolve:ssm:/db/username}}",
                 "MasterUserPassword":"secret"}
                """);

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        verify(rdsService).createDbCluster(eq("mycluster"), eq("aurora-postgresql"), any(),
                eq("resolved-user"), eq("secret"), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), eq("us-east-1"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
    }

    @Test
    void resolvesStringListSsmDynamicReference() {
        Parameter param = new Parameter("/db/password-list", "first,second", "StringList");
        when(ssmService.getParameter("/db/password-list", "us-east-1")).thenReturn(param);

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password-list}}"}
                """);

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        verify(rdsService).createDbCluster(eq("mycluster"), eq("aurora-postgresql"), any(),
                eq("admin"), eq("first,second"), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), eq("us-east-1"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
    }

    @Test
    void resolvesSecureSsmDynamicReferenceInMasterPassword() {
        Parameter param = new Parameter("/db/password", "resolved-secure", "SecureString");
        when(ssmService.getParameter("/db/password", "us-east-1")).thenReturn(param);

        stubCreatedInstance("mydb");

        StackResource resource = provision("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm-secure:/db/password}}"}
                """);

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        verify(rdsService).createDbInstance(
                eq("mydb"), eq("postgres"), any(), eq("admin"), eq("resolved-secure"),
                any(), any(), anyInt(), anyBoolean(), any(), any(), any(), any(),
                anyBoolean(), anyBoolean(), any(), anyMap(), anyList(), nullable(String.class), eq("us-east-1"),
                anyBoolean(), any(DbInstanceSettings.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS::RDS::DBInstance", "AWS::RDS::DBCluster"})
    void rejectsSecureSsmDynamicReferenceInMasterUsername(String resourceType) {
        StackResource resource = provision("Database", resourceType, """
                {"Engine":"postgres",
                 "MasterUsername":"{{resolve:ssm-secure:/db/username}}",
                 "MasterUserPassword":"secret"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "ssm-secure dynamic references are supported only for MasterUserPassword"));
        verifyNoInteractions(ssmService, rdsService);
    }

    @Test
    void rejectsSecureStringParameterForPlaintextSsmDynamicReference() {
        Parameter param = new Parameter("/db/password", "resolved-secure", "SecureString");
        when(ssmService.getParameter("/db/password", "us-east-1")).thenReturn(param);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "must be type String or StringList for an ssm dynamic reference"));
        verifyNoInteractions(rdsService);
    }

    @Test
    void rejectsPlaintextParameterForSecureSsmDynamicReference() {
        Parameter param = new Parameter("/db/password", "resolved-plain", "String");
        when(ssmService.getParameter("/db/password", "us-east-1")).thenReturn(param);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm-secure:/db/password}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "must be type SecureString for an ssm-secure dynamic reference"));
        verifyNoInteractions(rdsService);
    }

    @Test
    void resolvesPinnedSsmVersionInStackRegion() {
        ParameterHistory versionOne = new ParameterHistory();
        versionOne.setVersion(1);
        versionOne.setValue("first-password");
        versionOne.setType("String");
        ParameterHistory versionTwo = new ParameterHistory();
        versionTwo.setVersion(2);
        versionTwo.setValue("latest-password");
        versionTwo.setType("String");
        when(ssmService.getParameterHistory("/db/password", "us-west-2"))
                .thenReturn(List.of(versionOne, versionTwo));

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password:1}}"}
                """, "us-west-2");

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        verify(rdsService).createDbCluster(eq("mycluster"), eq("aurora-postgresql"), any(),
                eq("admin"), eq("first-password"), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), eq("us-west-2"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
        verify(ssmService, never()).getParameter(any(), any());
    }

    @Test
    void resolvesPinnedSecureSsmVersionInStackRegion() {
        ParameterHistory versionOne = new ParameterHistory();
        versionOne.setVersion(1);
        versionOne.setValue("first-password");
        versionOne.setType("SecureString");
        when(ssmService.getParameterHistory("/db/password", "us-west-2"))
                .thenReturn(List.of(versionOne));

        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenReturn(cluster);

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm-secure:/db/password:1}}"}
                """, "us-west-2");

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        verify(rdsService).createDbCluster(eq("mycluster"), eq("aurora-postgresql"), any(),
                eq("admin"), eq("first-password"), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), eq("us-west-2"),
                any(), any(), any(), anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
        verify(ssmService, never()).getParameter(any(), any());
    }

    @Test
    void rejectsMismatchedPinnedSsmParameterType() {
        ParameterHistory versionOne = new ParameterHistory();
        versionOne.setVersion(1);
        versionOne.setValue("first-password");
        versionOne.setType("SecureString");
        when(ssmService.getParameterHistory("/db/password", "us-east-1"))
                .thenReturn(List.of(versionOne));

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password:1}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "must be type String or StringList for an ssm dynamic reference"));
        verifyNoInteractions(rdsService);
    }

    @Test
    void missingPinnedSsmVersionFailsResourceWithoutUsingLatestValue() {
        ParameterHistory versionOne = new ParameterHistory();
        versionOne.setVersion(1);
        versionOne.setValue("first-password");
        versionOne.setType("String");
        when(ssmService.getParameterHistory("/db/password", "us-east-1"))
                .thenReturn(List.of(versionOne));

        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password:99}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("Parameter version 99 not found"));
        verify(ssmService, never()).getParameter(any(), any());
        verifyNoInteractions(rdsService);
    }

    @ParameterizedTest(name = "malformed SSM version suffix [{0}]")
    @ValueSource(strings = {
            "", "+1", " ", " 1", "1 ", "-1", "not-a-version", "1:2"
    })
    void malformedPinnedSsmVersionFailsWithValidationError(String version) {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password:%s}}"}
                """.formatted(version));

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "Invalid SSM dynamic reference"));
        verifyNoInteractions(ssmService, rdsService);
    }

    @ParameterizedTest(name = "invalid numeric SSM version suffix [{0}]")
    @ValueSource(strings = {"0", "9223372036854775808"})
    void invalidNumericPinnedSsmVersionFailsWithValidationError(String version) {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password:%s}}"}
                """.formatted(version));

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "SSM parameter version must be a positive integer"));
        verifyNoInteractions(ssmService, rdsService);
    }

    @ParameterizedTest(name = "invalid SSM parameter name [{0}]")
    @ValueSource(strings = {"", "invalid name", "/db/password+extra", "/db/password?extra", "/db/password:label"})
    void invalidSsmParameterNameFailsBeforeParameterLookup(String parameterName) {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:%s}}"}
                """.formatted(parameterName));

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "Invalid SSM dynamic reference"));
        verifyNoInteractions(ssmService, rdsService);
    }

    @Test
    void unclosedSsmDynamicReferenceFailsBeforeParameterLookup() {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:ssm:/db/password"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "Invalid SSM dynamic reference"));
        verifyNoInteractions(ssmService, rdsService);
    }

    @Test
    void unclosedSecretsManagerDynamicReferenceFailsBeforeSecretLookup() {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "Invalid Secrets Manager dynamic reference"));
        verifyNoInteractions(secretsManagerService, rdsService);
    }

    @Test
    void secretsManagerStageAndVersionIdTogetherFailResource() {
        StackResource resource = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin",
                 "MasterUserPassword":"{{resolve:secretsmanager:my-secret:SecretString:password:AWSCURRENT:version-id}}"}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("cannot both be specified"));
        verifyNoInteractions(secretsManagerService, rdsService);
    }

    private static final String SNAPSHOT_ARN =
            AwsArnUtils.Arn.of("rds", "us-east-1", "000000000000", "cluster-snapshot:snap1").toString();

    private DbClusterSnapshot snapshotWithArn() {
        DbClusterSnapshot snapshot = new DbClusterSnapshot();
        snapshot.setDbClusterSnapshotArn(SNAPSHOT_ARN);
        return snapshot;
    }

    @Test
    void provisionsClusterSnapshotWithTagsAndExposesTheArn() {
        when(rdsService.createDbClusterSnapshot(any(), any(), anyMap(), any())).thenReturn(snapshotWithArn());

        StackResource r = provision("Snap", "AWS::RDS::ClusterSnapshot", """
                {"DBClusterIdentifier":"c1","DBClusterSnapshotIdentifier":"snap1",
                 "Tags":[{"Key":"k","Value":"v"}]}
                """);

        assertEquals(SNAPSHOT_ARN, r.getPhysicalId());
        assertEquals(SNAPSHOT_ARN, r.getAttributes().get("DBClusterSnapshotArn"));
        verify(rdsService).createDbClusterSnapshot("snap1", "c1", Map.of("k", "v"), "us-east-1");
    }

    @Test
    void clusterSnapshotRerunOnUpdateKeepsTheSnapshot() {
        StackResource r = provisionExisting("Snap", "AWS::RDS::ClusterSnapshot", """
                {"DBClusterIdentifier":"c1","DBClusterSnapshotIdentifier":"snap1"}
                """, "us-east-1", SNAPSHOT_ARN, Map.of("DBClusterSnapshotArn", SNAPSHOT_ARN));

        assertEquals(SNAPSHOT_ARN, r.getPhysicalId());
        verify(rdsService, never()).createDbClusterSnapshot(any(), any(), anyMap(), any());
    }

    @Test
    void deletesClusterSnapshotByTheIdentifierInItsArn() {
        provisioner.delete("AWS::RDS::ClusterSnapshot", SNAPSHOT_ARN, "us-east-1");

        verify(rdsService).deleteDbClusterSnapshot("snap1", "us-east-1");
    }

    @Test
    void deletesAStubbedClusterSnapshotByItsWholePhysicalId() {
        provisioner.delete("AWS::RDS::ClusterSnapshot", "Snap-0123abcd", "us-east-1");

        verify(rdsService).deleteDbClusterSnapshot("Snap-0123abcd", "us-east-1");
    }

    @Test
    void deleteToleratesAnAlreadyGoneClusterSnapshot() {
        doThrow(new AwsException("DBClusterSnapshotNotFoundFault", "DBClusterSnapshot not found: snap1", 404))
                .when(rdsService).deleteDbClusterSnapshot("snap1", "us-east-1");

        assertDoesNotThrow(() -> provisioner.delete("AWS::RDS::ClusterSnapshot", SNAPSHOT_ARN, "us-east-1"));
    }

    @Test
    void provisionsDbSubnetGroupWithResolvedSubnetIds() {
        DbSubnetGroup group = mock(DbSubnetGroup.class);
        when(group.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(group.getDbSubnetGroupArn()).thenReturn("arn:aws:rds:us-east-1:000000000000:subgrp:my-subnet-group");
        when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any())).thenReturn(group);

        StackResource r = provision("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-subnet-group","DBSubnetGroupDescription":"db subnets",
                 "SubnetIds":["subnet-a","subnet-b"]}
                """);

        assertEquals("my-subnet-group", r.getPhysicalId());
        assertEquals("my-subnet-group", r.getAttributes().get("DBSubnetGroupName"));
        assertEquals("arn:aws:rds:us-east-1:000000000000:subgrp:my-subnet-group",
                r.getAttributes().get("DBSubnetGroupArn"));
        verify(rdsService).createDbSubnetGroup("my-subnet-group", "db subnets",
                List.of("subnet-a", "subnet-b"), "us-east-1");
    }

    @Test
    void provisionsDbSubnetGroupInStackRegion() {
        DbSubnetGroup group = mock(DbSubnetGroup.class);
        when(group.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any())).thenReturn(group);

        provision("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-subnet-group","SubnetIds":["subnet-a"]}
                """, "us-west-2");

        verify(rdsService).createDbSubnetGroup("my-subnet-group", "Managed by CloudFormation",
                List.of("subnet-a"), "us-west-2");
    }

    @Test
    void renamedDbSubnetGroupDeletesItsPredecessorInTheStackRegion() {
        DbSubnetGroup group = mock(DbSubnetGroup.class);
        when(group.getDbSubnetGroupName()).thenReturn("new-subnets");
        when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any())).thenReturn(group);

        StackResource r = provisionExisting("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"new-subnets","SubnetIds":["subnet-a"]}
                """, "eu-west-1", "old-subnets", Map.of());

        assertEquals("new-subnets", r.getPhysicalId());
        verify(rdsService).createDbSubnetGroup("new-subnets", "Managed by CloudFormation",
                List.of("subnet-a"), "eu-west-1");
        verify(rdsService).deleteDbSubnetGroup("old-subnets", "eu-west-1");
        verify(rdsService, never()).deleteDbSubnetGroup("old-subnets", "us-east-1");
        verify(rdsService, never()).deleteDbSubnetGroup("old-subnets");
    }

    /**
     * Repro for issue #2937: a CDK cross-stack VPC exposes its subnet ids as one comma-joined
     * export, so the consuming stack passes {@code SubnetIds} as a list-valued intrinsic
     * ({@code Fn::Split} over {@code Fn::ImportValue}) rather than a literal JSON array. The
     * provisioner must still forward the two real subnet ids.
     */
    @Test
    void provisionsDbSubnetGroupFromCrossStackSplitImport() {
        importResolver = name -> "VpcPrivateSubnetIds".equals(name) ? "subnet-a,subnet-b" : null;
        DbSubnetGroup group = mock(DbSubnetGroup.class);
        when(group.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any())).thenReturn(group);

        provision("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-subnet-group",
                 "SubnetIds":{"Fn::Split":[",",{"Fn::ImportValue":"VpcPrivateSubnetIds"}]}}
                """);

        verify(rdsService).createDbSubnetGroup("my-subnet-group", "Managed by CloudFormation",
                List.of("subnet-a", "subnet-b"), "us-east-1");
    }

    /**
     * Repro for issue #2937: when {@code SubnetIds} is a literal array whose {@code Fn::Select}
     * index runs past the imported list, the element resolves to "" and must be dropped rather
     * than forwarded as a phantom id that {@code describeSubnets} then reports as non-existent.
     */
    @Test
    void provisionsDbSubnetGroupDropsBlankResolvedSubnetIds() {
        importResolver = name -> "VpcPrivateSubnetIds".equals(name) ? "subnet-a,subnet-b" : null;
        DbSubnetGroup group = mock(DbSubnetGroup.class);
        when(group.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any())).thenReturn(group);

        provision("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-subnet-group","SubnetIds":[
                   {"Fn::Select":[0,{"Fn::Split":[",",{"Fn::ImportValue":"VpcPrivateSubnetIds"}]}]},
                   {"Fn::Select":[5,{"Fn::Split":[",",{"Fn::ImportValue":"VpcPrivateSubnetIds"}]}]}]}
                """);

        verify(rdsService).createDbSubnetGroup("my-subnet-group", "Managed by CloudFormation",
                List.of("subnet-a"), "us-east-1");
    }

    /**
     * Repro for issue #2937: an array element that is itself a list-valued intrinsic
     * ({@code Fn::Split}) collapses to one comma-joined string under scalar resolution, which
     * {@code describeSubnets} then cannot match — surfacing as "subnets do not exist".
     */
    @Test
    void provisionsDbSubnetGroupExpandsSplitElementInsideArray() {
        importResolver = name -> "VpcPrivateSubnetIds".equals(name) ? "subnet-a,subnet-b" : null;
        DbSubnetGroup group = mock(DbSubnetGroup.class);
        when(group.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any())).thenReturn(group);

        provision("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-subnet-group","SubnetIds":[
                   {"Fn::Split":[",",{"Fn::ImportValue":"VpcPrivateSubnetIds"}]}]}
                """);

        verify(rdsService).createDbSubnetGroup("my-subnet-group", "Managed by CloudFormation",
                List.of("subnet-a", "subnet-b"), "us-east-1");
    }

    @Test
    void provisionsDbSubnetGroupExpandsFnIfInsideArray() {
        importResolver = name -> "VpcPrivateSubnetIds".equals(name) ? "subnet-a,subnet-b" : null;
        conditions = Map.of("UseVpcSubnets", true);
        DbSubnetGroup group = mock(DbSubnetGroup.class);
        when(group.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any())).thenReturn(group);

        provision("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-subnet-group","SubnetIds":[
                   {"Fn::If":["UseVpcSubnets",{"Fn::Split":[",",{"Fn::ImportValue":"VpcPrivateSubnetIds"}]},"subnet-default"]}]}
                """);

        verify(rdsService).createDbSubnetGroup("my-subnet-group", "Managed by CloudFormation",
                List.of("subnet-a", "subnet-b"), "us-east-1");
    }

    @Test
    void provisionsDbParameterGroup() {
        DbParameterGroup group = mock(DbParameterGroup.class);
        when(group.getDbParameterGroupName()).thenReturn("my-pg");
        when(group.getDbParameterGroupArn()).thenReturn("arn:aws:rds:us-east-1:000000000000:pg:my-pg");
        when(rdsService.createDbParameterGroup(any(), any(), any(), any())).thenReturn(group);

        StackResource r = provision("Pg", "AWS::RDS::DBParameterGroup", """
                {"DBParameterGroupName":"my-pg","Family":"postgres16","Description":"params"}
                """);

        assertEquals("my-pg", r.getPhysicalId());
        assertEquals("my-pg", r.getAttributes().get("DBParameterGroupName"));
        assertEquals("arn:aws:rds:us-east-1:000000000000:pg:my-pg", r.getAttributes().get("DBParameterGroupArn"));
        verify(rdsService).createDbParameterGroup(
                "my-pg", "postgres16", "params", "us-east-1");
    }

    @Test
    void provisionsDbProxyWithDefaultAuthSchemeEndpointAndArnAttributes() {
        DbProxy proxy = mock(DbProxy.class);
        when(proxy.getDbProxyName()).thenReturn("app-proxy");
        // RDS Proxy endpoint is a bare hostname (clients connect on the engine's default port).
        when(proxy.getEndpoint()).thenReturn("host.docker.internal");
        when(proxy.getDbProxyArn()).thenReturn("arn:aws:rds:us-east-1:000000000000:db-proxy:prx-abc");
        when(proxy.getVpcId()).thenReturn("vpc-default");
        when(rdsService.createDbProxy(any(), any(), anyBoolean(), anyBoolean(), any(), any(),
                anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(), any(), any()))
                .thenReturn(proxy);

        StackResource r = provision("Proxy", "AWS::RDS::DBProxy", """
                {"DBProxyName":"app-proxy","EngineFamily":"POSTGRESQL","RequireTLS":true,
                 "DebugLogging":true,"IdleClientTimeout":120,"DefaultAuthScheme":"IAM_AUTH",
                 "EndpointNetworkType":"DUAL","TargetConnectionNetworkType":"IPV6",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "VpcSubnetIds":["subnet-a","subnet-b"],
                 "Tags":[{"Key":"owner","Value":"platform"}]}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertEquals("app-proxy", r.getPhysicalId());
        // GetAtt "Endpoint" is the (bare-host) proxy endpoint, passed through from the model.
        assertEquals("host.docker.internal", r.getAttributes().get("Endpoint"));
        assertEquals("arn:aws:rds:us-east-1:000000000000:db-proxy:prx-abc", r.getAttributes().get("DBProxyArn"));
        assertEquals("vpc-default", r.getAttributes().get("VpcId"));
        verify(rdsService).createDbProxy(eq("app-proxy"), eq("POSTGRESQL"), eq(true), eq(true),
                eq("IAM_AUTH"), eq("arn:aws:iam::000000000000:role/proxy"),
                eq(List.of("subnet-a", "subnet-b")), eq(List.of()), eq(List.of()),
                eq(120), eq(true), eq(Map.of("owner", "platform")), eq("us-east-1"),
                eq("DUAL"), eq("IPV6"));
    }

    @Test
    void rejectsExplicitlyBlankDbProxyDefaultAuthSchemeBeforeMutation() {
        StackResource resource = provision("Proxy", "AWS::RDS::DBProxy", """
                {"DBProxyName":"app-proxy","EngineFamily":"POSTGRESQL",
                 "DefaultAuthScheme":"   ",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "VpcSubnetIds":["subnet-a","subnet-b"],
                 "Auth":[{"AuthScheme":"SECRETS",
                           "SecretArn":"arn:aws:secretsmanager:us-east-1:000000000000:secret:db-AbCdEf",
                           "IAMAuth":"DISABLED"}]}
                """);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(
                "DefaultAuthScheme must be NONE or IAM_AUTH"));
        verify(rdsService, never()).createDbProxy(
                any(), any(), anyBoolean(), anyBoolean(), any(), any(),
                anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(), any(), any());
    }

    @Test
    void preservesDbProxyAuthUserNameAndDerivesSqlServerEnabledIamAuth() {
        DbProxy proxy = mock(DbProxy.class);
        when(proxy.getDbProxyName()).thenReturn("sqlserver-proxy");
        when(rdsService.createDbProxy(
                any(), any(), anyBoolean(), anyBoolean(), any(), any(),
                anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(), any(), any()))
                .thenReturn(proxy);

        StackResource resource = provision("Proxy", "AWS::RDS::DBProxy", """
                {"DBProxyName":"sqlserver-proxy","EngineFamily":"SQLSERVER",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "VpcSubnetIds":["subnet-a","subnet-b"],
                 "Auth":[{"AuthScheme":"SECRETS",
                           "SecretArn":"arn:aws:secretsmanager:us-east-1:000000000000:secret:db-AbCdEf",
                           "IAMAuth":"ENABLED","UserName":"database-user",
                           "ClientPasswordAuthType":"SQL_SERVER_AUTHENTICATION"}]}
                """);

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<DbProxyAuth>> authCaptor = ArgumentCaptor.forClass(List.class);
        verify(rdsService).createDbProxy(
                eq("sqlserver-proxy"), eq("SQLSERVER"), eq(false), eq(true), eq("NONE"),
                eq("arn:aws:iam::000000000000:role/proxy"),
                eq(List.of("subnet-a", "subnet-b")), eq(List.of()), authCaptor.capture(),
                eq(1800), eq(false), eq(Map.of()), eq("us-east-1"), isNull(), isNull());
        assertEquals("database-user", authCaptor.getValue().getFirst().getUserName());
        assertEquals("ENABLED", authCaptor.getValue().getFirst().getIamAuth());
    }

    @Test
    void rejectsInvalidDbProxyNetworkTypeValueBeforeMutation() {
        StackResource invalidTarget = provision("Proxy", "AWS::RDS::DBProxy", """
                {"DBProxyName":"app-proxy","EngineFamily":"POSTGRESQL",
                 "DefaultAuthScheme":"IAM_AUTH","TargetConnectionNetworkType":"DUAL",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "VpcSubnetIds":["subnet-a","subnet-b"]}
                """);

        assertEquals("CREATE_FAILED", invalidTarget.getStatus());
        assertTrue(invalidTarget.getStatusReason().contains("TargetConnectionNetworkType must be"));
        verify(rdsService, never()).createDbProxy(any(), any(), anyBoolean(), anyBoolean(),
                any(), any(), anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(),
                any(), any());
    }

    @Test
    void mutableDbProxyUpdatePreservesPhysicalIdentity() {
        String proxyArn = "arn:aws:rds:us-west-2:000000000000:db-proxy:prx-abc";
        DbProxy existing = mock(DbProxy.class);
        when(existing.getDbProxyName()).thenReturn("app-proxy");
        when(existing.getEngineFamily()).thenReturn("POSTGRESQL");
        when(existing.getVpcSubnetIds()).thenReturn(List.of("subnet-a", "subnet-b"));
        when(rdsService.getDbProxy("app-proxy", "us-west-2")).thenReturn(existing);

        DbProxy updated = mock(DbProxy.class);
        when(updated.getDbProxyName()).thenReturn("app-proxy");
        when(updated.getEndpoint()).thenReturn("updated.proxy.local");
        when(updated.getDbProxyArn()).thenReturn(proxyArn);
        when(rdsService.modifyDbProxy(eq("app-proxy"), eq("NONE"), anyList(), eq(true),
                eq(90), eq(true), eq("arn:aws:iam::000000000000:role/proxy"),
                eq(List.of("sg-updated")), eq(Map.of("owner", "platform")), eq("us-west-2")))
                .thenReturn(updated);

        StackResource resource = provisionExisting("Proxy", "AWS::RDS::DBProxy", """
                {"DBProxyName":"app-proxy","EngineFamily":"POSTGRESQL","RequireTLS":true,
                 "DebugLogging":true,"IdleClientTimeout":90,"DefaultAuthScheme":"NONE",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "VpcSubnetIds":["subnet-a","subnet-b"],
                 "VpcSecurityGroupIds":["sg-updated"],
                 "Tags":[{"Key":"owner","Value":"platform"}],
                 "Auth":[{"AuthScheme":"SECRETS","SecretArn":"arn:aws:secretsmanager:us-west-2:000000000000:secret:db-AbCdEf","IAMAuth":"DISABLED"}]}
                """, "us-west-2", "app-proxy",
                Map.of("Endpoint", "old.proxy.local", "DBProxyArn", proxyArn));

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals("app-proxy", resource.getPhysicalId());
        assertEquals("updated.proxy.local", resource.getAttributes().get("Endpoint"));
        assertEquals(proxyArn, resource.getAttributes().get("DBProxyArn"));
        verify(rdsService).getDbProxy("app-proxy", "us-west-2");
        verify(rdsService).modifyDbProxy(eq("app-proxy"), eq("NONE"), anyList(), eq(true),
                eq(90), eq(true), eq("arn:aws:iam::000000000000:role/proxy"),
                eq(List.of("sg-updated")), eq(Map.of("owner", "platform")), eq("us-west-2"));
        verify(rdsService, never()).createDbProxy(any(), any(), anyBoolean(), anyBoolean(),
                any(), any(), anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(),
                any(), any());
    }

    @Test
    void replacementOnlyDbProxyChangeFailsBeforeMutation() {
        DbProxy existing = mock(DbProxy.class);
        when(existing.getDbProxyName()).thenReturn("app-proxy");
        when(existing.getEngineFamily()).thenReturn("POSTGRESQL");
        when(existing.getVpcSubnetIds()).thenReturn(List.of("subnet-a", "subnet-b"));
        when(rdsService.getDbProxy("app-proxy", "us-east-1")).thenReturn(existing);

        StackResource resource = provisionExisting("Proxy", "AWS::RDS::DBProxy", """
                {"DBProxyName":"app-proxy","EngineFamily":"MYSQL","DefaultAuthScheme":"IAM_AUTH",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "VpcSubnetIds":["subnet-a","subnet-b"]}
                """, "us-east-1", "app-proxy", Map.of());

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("requires CloudFormation replacement"));
        verify(rdsService, never()).modifyDbProxy(any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any());
        verify(rdsService, never()).createDbProxy(any(), any(), anyBoolean(), anyBoolean(),
                any(), any(), anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(),
                any(), any());
    }

    @Test
    void changingDbProxyNetworkTypeFailsBeforeMutationSinceModifyDbProxyHasNoSuchParameter() {
        DbProxy existing = mock(DbProxy.class);
        when(existing.getDbProxyName()).thenReturn("app-proxy");
        when(existing.getEngineFamily()).thenReturn("POSTGRESQL");
        when(existing.getVpcSubnetIds()).thenReturn(List.of("subnet-a", "subnet-b"));
        when(existing.getEndpointNetworkType()).thenReturn("IPV4");
        when(existing.getTargetConnectionNetworkType()).thenReturn("IPV4");
        when(rdsService.getDbProxy("app-proxy", "us-east-1")).thenReturn(existing);

        StackResource resource = provisionExisting("Proxy", "AWS::RDS::DBProxy", """
                {"DBProxyName":"app-proxy","EngineFamily":"POSTGRESQL","DefaultAuthScheme":"NONE",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "VpcSubnetIds":["subnet-a","subnet-b"],"EndpointNetworkType":"DUAL"}
                """, "us-east-1", "app-proxy", Map.of());

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains("requires CloudFormation replacement"));
        verify(rdsService, never()).modifyDbProxy(any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any());
    }

    @Test
    void reconcilesCompleteTargetGroupPoolConfigurationInStackRegion() {
        String targetGroupArn =
                "arn:aws:rds:us-west-2:000000000000:target-group:prx-tg-abc";
        DbProxyTargetGroup existing = mock(DbProxyTargetGroup.class);
        when(existing.getDbProxyName()).thenReturn("app-proxy");
        when(existing.getTargetGroupName()).thenReturn("default");
        when(rdsService.getDbProxyTargetGroupByArn(targetGroupArn, "us-west-2"))
                .thenReturn(existing);

        DbProxy proxy = mock(DbProxy.class);
        when(proxy.getEngineFamily()).thenReturn("MYSQL");
        when(rdsService.getDbProxy("app-proxy", "us-west-2")).thenReturn(proxy);

        DbProxyTargetGroup reconciled = mock(DbProxyTargetGroup.class);
        when(reconciled.getDbProxyName()).thenReturn("app-proxy");
        when(reconciled.getTargetGroupArn()).thenReturn(targetGroupArn);
        when(rdsService.reconcileDbProxyTargetGroup("app-proxy", "default",
                List.of("mycluster"), List.of(), 90, 40, 17,
                "SET sql_mode='STRICT_ALL_TABLES'", List.of("EXCLUDE_VARIABLE_SETS"),
                "us-west-2")).thenReturn(reconciled);

        StackResource resource = provisionExisting("Tg", "AWS::RDS::DBProxyTargetGroup", """
                {"DBProxyName":"app-proxy","TargetGroupName":"default",
                 "DBClusterIdentifiers":["mycluster"],
                 "ConnectionPoolConfigurationInfo":{
                   "MaxConnectionsPercent":90,
                   "MaxIdleConnectionsPercent":40,
                   "ConnectionBorrowTimeout":17,
                   "InitQuery":"SET sql_mode='STRICT_ALL_TABLES'",
                   "SessionPinningFilters":["EXCLUDE_VARIABLE_SETS"]}}
                """, "us-west-2", targetGroupArn,
                Map.of("TargetGroupArn", targetGroupArn, "DBProxyName", "app-proxy"));

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals(targetGroupArn, resource.getPhysicalId());
        assertEquals(targetGroupArn, resource.getAttributes().get("TargetGroupArn"));
        assertEquals("app-proxy", resource.getAttributes().get("DBProxyName"));
        verify(rdsService).getDbProxyTargetGroupByArn(targetGroupArn, "us-west-2");
        verify(rdsService).reconcileDbProxyTargetGroup("app-proxy", "default",
                List.of("mycluster"), List.of(), 90, 40, 17,
                "SET sql_mode='STRICT_ALL_TABLES'", List.of("EXCLUDE_VARIABLE_SETS"),
                "us-west-2");
    }

    @Test
    void updateStackReconcilesExistingDbSubnetGroupInsteadOfRecreating() {
        // Regression for lex00/floci#16: CloudFormationService re-invokes provision() for every
        // resource on every UpdateStack regardless of whether its properties changed, so a fixed-name
        // DBSubnetGroup already on file used to hit createDbSubnetGroup again and throw
        // DBSubnetGroupAlreadyExists, rolling back an otherwise no-op update.
        DbSubnetGroup existing = mock(DbSubnetGroup.class);
        when(rdsService.getDbSubnetGroup("my-subnet-group", "us-east-1")).thenReturn(existing);
        DbSubnetGroup reconciled = mock(DbSubnetGroup.class);
        when(reconciled.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(rdsService.modifyDbSubnetGroup(eq("my-subnet-group"), anyList(), eq("us-east-1")))
                .thenReturn(reconciled);

        StackResource r = provisionUpdate("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-subnet-group","DBSubnetGroupDescription":"db subnets",
                 "SubnetIds":["subnet-a","subnet-b"]}
                """, "my-subnet-group");

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertEquals("my-subnet-group", r.getPhysicalId());
        verify(rdsService, never()).createDbSubnetGroup(any(), any(), anyList(), any());
        verify(rdsService).modifyDbSubnetGroup("my-subnet-group", List.of("subnet-a", "subnet-b"), "us-east-1");
    }

    @Test
    void updateStackReconcilesAMixedCaseDbSubnetGroupNameAgainstItsLowerCasePhysicalId() {
        // RDS stores the name in lower case, so the prior physical id is "my-subnet-group" while the
        // template keeps naming the group "My-Subnet-Group".
        when(rdsService.getDbSubnetGroup("my-subnet-group", "us-east-1")).thenReturn(mock(DbSubnetGroup.class));
        DbSubnetGroup reconciled = mock(DbSubnetGroup.class);
        when(reconciled.getDbSubnetGroupName()).thenReturn("my-subnet-group");
        when(rdsService.modifyDbSubnetGroup(eq("my-subnet-group"), anyList(), eq("us-east-1")))
                .thenReturn(reconciled);

        StackResource r = provisionUpdate("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"My-Subnet-Group","DBSubnetGroupDescription":"db subnets",
                 "SubnetIds":["subnet-a","subnet-b"]}
                """, "my-subnet-group");

        assertEquals("my-subnet-group", r.getPhysicalId());
        verify(rdsService, never()).createDbSubnetGroup(any(), any(), anyList(), any());
        verify(rdsService).modifyDbSubnetGroup("my-subnet-group", List.of("subnet-a", "subnet-b"), "us-east-1");
    }

    @Test
    void updateStackReconcilesADbSubnetGroupWhoseStoredPhysicalIdKeepsTheCaseAnOlderBuildWrote() {
        when(rdsService.getDbSubnetGroup("cfnmixed", "us-east-1")).thenReturn(mock(DbSubnetGroup.class));
        DbSubnetGroup reconciled = mock(DbSubnetGroup.class);
        when(reconciled.getDbSubnetGroupName()).thenReturn("cfnmixed");
        when(rdsService.modifyDbSubnetGroup(eq("cfnmixed"), anyList(), eq("us-east-1"))).thenReturn(reconciled);

        StackResource r = provisionUpdate("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupDescription":"db subnets","SubnetIds":["subnet-a","subnet-b"]}
                """, "CfnMixed");

        assertEquals("cfnmixed", r.getPhysicalId());
        verify(rdsService, never()).createDbSubnetGroup(any(), any(), anyList(), any());
        verify(rdsService, never()).deleteDbSubnetGroup(any(), any());
    }

    @Test
    void aDbClusterParameterGroupWithoutParametersIsRefused() {
        StackResource r = provision("Cpg", "AWS::RDS::DBClusterParameterGroup", """
                {"DBClusterParameterGroupName":"my-cpg","Family":"aurora-postgresql16","Description":"params"}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertEquals("Model validation failed (#: required key [Parameters] not found)", r.getStatusReason());
        verify(rdsService, never()).createDbClusterParameterGroup(any(), any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DBParameterGroup | Description | {\"Family\":\"postgres16\"}",
            "DBParameterGroup | Family | {\"Description\":\"params\"}",
            "DBClusterParameterGroup | Description | {\"Family\":\"aurora-postgresql16\",\"Parameters\":{}}",
            "DBClusterParameterGroup | Family | {\"Description\":\"params\",\"Parameters\":{}}"})
    void aParameterGroupWithoutARequiredPropertyIsRefused(String type, String property, String properties) {
        StackResource r = provision("Pg", "AWS::RDS::" + type, properties);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertEquals("Model validation failed (#: required key [" + property + "] not found)", r.getStatusReason());
        verifyNoInteractions(rdsService);
    }

    @Test
    void parametersThatAreNoMapAreRefusedBeforeTheGroupIsCreated() {
        StackResource r = provision("Pg", "AWS::RDS::DBParameterGroup", """
                {"DBParameterGroupName":"my-pg","Family":"postgres16","Description":"params",
                 "Parameters":["max_connections"]}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService, never()).createDbParameterGroup(any(), any(), any(), any());
    }

    @Test
    void aNewParameterGroupWhoseParametersAreRefusedIsDeletedAndTheRenamedOneKept() {
        when(rdsService.createDbParameterGroup(any(), any(), any(), any())).thenReturn(
                new DbParameterGroup("new-pg", "postgres16", "params"));
        when(rdsService.modifyDbParameterGroup(any(), any(), any(), any()))
                .thenThrow(new AwsException("InvalidParameterValue", "refused", 400));

        StackResource r = provisionExisting("Pg", "AWS::RDS::DBParameterGroup", """
                {"DBParameterGroupName":"new-pg","Family":"postgres16","Description":"params",
                 "Parameters":{"max_connections":"300"}}
                """, "us-east-1", "old-pg", Map.of());

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService).deleteDbParameterGroup("new-pg", "us-east-1");
        verify(rdsService, never()).deleteDbParameterGroup("old-pg", "us-east-1");
    }

    @Test
    void aFailedParameterUpdatePutsBackTheParametersItReset() {
        when(rdsService.modifyDbParameterGroup("my-pg", Map.of("max_connections", "300"), null, "us-east-1"))
                .thenThrow(new AwsException("InvalidParameterValue", "refused", 400));

        StackResource r = replaceWorkMemWithMaxConnections();

        InOrder calls = inOrder(rdsService);
        calls.verify(rdsService).resetDbParameterGroup("my-pg", false, List.of("work_mem"), "us-east-1");
        calls.verify(rdsService).modifyDbParameterGroup("my-pg", Map.of("work_mem", "4096"), null, "us-east-1");
        assertFalse(r.getAttributes().containsKey("__FlociDbParameterGroupSnapshot"));
    }

    @Test
    void anUpdateThatDropsMoreThanTwentyParametersResetsThemInBatchesOfTwenty() {
        DbParameterGroup group = new DbParameterGroup("my-pg", "postgres16", "params");
        StringBuilder recorded = new StringBuilder("{");
        for (int i = 0; i < 45; i++) {
            group.getParameters().put("p" + i, "v");
            recorded.append(i == 0 ? "" : ",").append("\"p").append(i).append("\":\"v\"");
        }
        recorded.append("}");
        when(rdsService.getDbParameterGroup("my-pg", "us-east-1")).thenReturn(group);

        provisionExisting("Pg", "AWS::RDS::DBParameterGroup", """
                {"DBParameterGroupName":"my-pg","Family":"postgres16","Description":"params",
                 "Parameters":{"work_mem":"4096"}}
                """, "us-east-1", "my-pg", Map.of("__FlociDbParameterGroupParameters", recorded.toString()));

        ArgumentCaptor<List<String>> batches = ArgumentCaptor.forClass(List.class);
        verify(rdsService, times(3)).resetDbParameterGroup(eq("my-pg"), eq(false), batches.capture(), eq("us-east-1"));
        assertEquals(List.of(20, 20, 5), batches.getAllValues().stream().map(List::size).toList());
    }

    @Test
    void aParameterRestoreThatFailedIsRetriedWhenTheRollbackIsContinued() {
        when(rdsService.modifyDbParameterGroup(any(), any(), any(), any()))
                .thenThrow(new AwsException("InternalFailure", "write failed", 500));
        StackResource attempted = replaceWorkMemWithMaxConnections();
        StackResource previous = new StackResource();
        previous.setLogicalId("Pg");
        previous.setResourceType("AWS::RDS::DBParameterGroup");
        previous.setPhysicalId("my-pg");
        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);
        clearInvocations(rdsService);
        doReturn(null).when(rdsService).modifyDbParameterGroup(any(), any(), any(), any());

        assertTrue(provisioner.rollbackUpdate(previous));

        verify(rdsService).modifyDbParameterGroup("my-pg", Map.of("work_mem", "4096"), null, "us-east-1");
        assertFalse(previous.getAttributes().containsKey("__FlociDbParameterGroupSnapshot"));
    }

    @Test
    void aFailedTagUpdatePutsBackTheTagsAndTheSubnetsOfAKeptGroup() {
        String arn = "arn:aws:rds:us-east-1:000000000000:subgrp:my-sg";
        DbSubnetGroup group = new DbSubnetGroup("my-sg", "subnets", "vpc-1", List.of("subnet-a"), Map.of());
        group.setDbSubnetGroupArn(arn);
        when(rdsService.getDbSubnetGroup("my-sg", "us-east-1")).thenReturn(group);
        when(rdsService.modifyDbSubnetGroup(any(), anyList(), any())).thenReturn(group);
        when(rdsService.listTagsForResource(arn, "us-east-1")).thenReturn(Map.of("team", "a"));
        doThrow(new AwsException("InternalFailure", "write failed", 500))
                .when(rdsService).addTagsToResource(arn, Map.of("cost", "42"), "us-east-1");

        StackResource r = provisionExisting("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-sg","SubnetIds":["subnet-a","subnet-b"],"Tags":[{"Key":"cost","Value":"42"}]}
                """, "us-east-1", "my-sg", Map.of("__FlociDbGroupTagKeys", "[\"team\"]"));

        assertEquals("CREATE_FAILED", r.getStatus());
        InOrder calls = inOrder(rdsService);
        calls.verify(rdsService).modifyDbSubnetGroup("my-sg", List.of("subnet-a", "subnet-b"), "us-east-1");
        calls.verify(rdsService).removeTagsFromResource(arn, List.of("team"), "us-east-1");
        calls.verify(rdsService).modifyDbSubnetGroup("my-sg", List.of("subnet-a"), "us-east-1");
        calls.verify(rdsService).addTagsToResource(arn, Map.of("team", "a"), "us-east-1");
        assertFalse(r.getAttributes().containsKey("__FlociDbGroupTagsSnapshot"));
        assertFalse(r.getAttributes().containsKey("__FlociDbSubnetGroupSnapshot"));
    }

    @Test
    void aRollbackPutsBackTheSubnetsOfAKeptGroup() {
        DbSubnetGroup group = new DbSubnetGroup("my-sg", "subnets", "vpc-1", List.of("subnet-a"), Map.of());
        when(rdsService.getDbSubnetGroup("my-sg", "us-east-1")).thenReturn(group);
        when(rdsService.modifyDbSubnetGroup(any(), anyList(), any())).thenReturn(group);
        StackResource r = provisionExisting("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-sg","SubnetIds":["subnet-a","subnet-b"]}
                """, "us-east-1", "my-sg", Map.of());
        clearInvocations(rdsService);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).modifyDbSubnetGroup("my-sg", List.of("subnet-a"), "us-east-1");
        assertFalse(r.getAttributes().containsKey("__FlociDbSubnetGroupSnapshot"));
    }

    @Test
    void aTagRestoreThatFailedIsRetriedWhenTheRollbackIsContinued() {
        String arn = "arn:aws:rds:us-east-1:000000000000:subgrp:my-sg";
        DbSubnetGroup group = new DbSubnetGroup("my-sg", "subnets", "vpc-1", List.of("subnet-a"), Map.of());
        group.setDbSubnetGroupArn(arn);
        when(rdsService.getDbSubnetGroup("my-sg", "us-east-1")).thenReturn(group);
        when(rdsService.modifyDbSubnetGroup(any(), anyList(), any())).thenReturn(group);
        when(rdsService.listTagsForResource(arn, "us-east-1")).thenReturn(Map.of("team", "a"));
        doThrow(new AwsException("InternalFailure", "write failed", 500))
                .when(rdsService).addTagsToResource(any(), any(), any());
        StackResource attempted = provisionExisting("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"my-sg","SubnetIds":["subnet-a"],"Tags":[{"Key":"team","Value":"b"}]}
                """, "us-east-1", "my-sg", Map.of("__FlociDbGroupTagKeys", "[\"team\"]"));
        StackResource previous = new StackResource();
        previous.setLogicalId("Sg");
        previous.setResourceType("AWS::RDS::DBSubnetGroup");
        previous.setPhysicalId("my-sg");
        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);
        clearInvocations(rdsService);
        doNothing().when(rdsService).addTagsToResource(any(), any(), any());

        assertTrue(provisioner.rollbackUpdate(previous));

        verify(rdsService).addTagsToResource(arn, Map.of("team", "a"), "us-east-1");
        assertFalse(previous.getAttributes().containsKey("__FlociDbGroupTagsSnapshot"));
    }

    @Test
    void aFailedTagUpdatePutsBackTheParametersOfAKeptGroup() {
        doThrow(new AwsException("InternalFailure", "write failed", 500))
                .when(rdsService).listTagsForResource(any(), any());

        replaceWorkMemWithMaxConnections();

        InOrder calls = inOrder(rdsService);
        calls.verify(rdsService).modifyDbParameterGroup("my-pg", Map.of("max_connections", "300"), null, "us-east-1");
        calls.verify(rdsService).modifyDbParameterGroup("my-pg", Map.of("work_mem", "4096"), null, "us-east-1");
    }

    @Test
    void aNewSubnetGroupWhoseTagsFailIsDeletedAndTheRenamedOneKept() {
        when(rdsService.createDbSubnetGroup(any(), any(), anyList(), any())).thenReturn(
                new DbSubnetGroup("new-sg", "subnets", "vpc-1", List.of("subnet-a"), Map.of()));
        doThrow(new AwsException("InternalFailure", "write failed", 500))
                .when(rdsService).addTagsToResource(any(), any(), any());

        StackResource r = provisionExisting("Sg", "AWS::RDS::DBSubnetGroup", """
                {"DBSubnetGroupName":"new-sg","SubnetIds":["subnet-a"],"Tags":[{"Key":"team","Value":"a"}]}
                """, "us-east-1", "old-sg", Map.of());

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService).deleteDbSubnetGroup("new-sg", "us-east-1");
        verify(rdsService, never()).deleteDbSubnetGroup("old-sg", "us-east-1");
    }

    /** An update, expected to fail, from {@code work_mem=4096} to {@code max_connections=300}. */
    private StackResource replaceWorkMemWithMaxConnections() {
        DbParameterGroup group = new DbParameterGroup("my-pg", "postgres16", "params");
        group.getParameters().put("work_mem", "4096");
        when(rdsService.getDbParameterGroup("my-pg", "us-east-1")).thenReturn(group);
        StackResource r = provisionExisting("Pg", "AWS::RDS::DBParameterGroup", """
                {"DBParameterGroupName":"my-pg","Family":"postgres16","Description":"params",
                 "Parameters":{"max_connections":"300"}}
                """, "us-east-1", "my-pg", Map.of("__FlociDbParameterGroupParameters", "{\"work_mem\":\"4096\"}"));
        assertEquals("CREATE_FAILED", r.getStatus());
        return r;
    }

    @Test
    void updateStackNoOpsExistingDbParameterGroupInsteadOfRecreating() {
        // DBParameterGroupName/Family/Description are all immutable on real AWS, so an unchanged
        // re-apply must no-op rather than hit createDbParameterGroup's DBParameterGroupAlreadyExists.
        DbParameterGroup existing = mock(DbParameterGroup.class);
        when(existing.getDbParameterGroupName()).thenReturn("my-pg");
        when(rdsService.getDbParameterGroup("my-pg", "us-east-1")).thenReturn(existing);

        StackResource r = provisionUpdate("Pg", "AWS::RDS::DBParameterGroup", """
                {"DBParameterGroupName":"my-pg","Family":"postgres16","Description":"params"}
                """, "my-pg");

        assertEquals("my-pg", r.getPhysicalId());
        assertEquals("my-pg", r.getAttributes().get("DBParameterGroupName"));
        verify(rdsService, never()).createDbParameterGroup(any(), any(), any(), any());
    }

    @Test
    void updateStackNoOpsExistingDbClusterParameterGroupInsteadOfRecreating() {
        DbClusterParameterGroup existing = mock(DbClusterParameterGroup.class);
        when(existing.getDbClusterParameterGroupName()).thenReturn("my-cpg");
        when(rdsService.getDbClusterParameterGroup("my-cpg", "us-east-1")).thenReturn(existing);

        StackResource r = provisionUpdate("Cpg", "AWS::RDS::DBClusterParameterGroup", """
                {"DBClusterParameterGroupName":"my-cpg","Family":"aurora-postgresql16","Description":"params",
                 "Parameters":{}}
                """, "my-cpg");

        assertEquals("my-cpg", r.getPhysicalId());
        assertEquals("my-cpg", r.getAttributes().get("DBClusterParameterGroupName"));
        verify(rdsService, never()).createDbClusterParameterGroup(any(), any(), any(), any());
    }

    @Test
    void updateStackReconcilesExistingDbInstanceInsteadOfRecreating() {
        stubInstanceOnFile("mydb");

        StackResource r = provisionUpdate("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret"}
                """, "mydb");

        assertEquals("mydb", r.getPhysicalId());
        verify(rdsService, never()).createDbInstance(any(), any(), any(), any(), any(), any(), any(),
                anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(),
                any(), anyMap(), anyList(), nullable(String.class), nullable(String.class),
                anyBoolean(), any(DbInstanceSettings.class));
        verify(rdsService).modifyDbInstance("mydb", "secret", false, null, null, null, "us-east-1", null,
                DbInstanceSettings.unchanged());
    }

    /** An update in a stack outside the default Region finds and changes its own resources, never us-east-1's. */
    @Test
    void anUpdateInAnotherRegionModifiesTheInstanceAndClusterOfThatRegion() {
        DbInstance instance = dbInstance("mydb");
        when(rdsService.getDbInstance("mydb", "eu-west-1")).thenReturn(instance);
        when(rdsService.modifyDbInstance(eq("mydb"), any(), any(), any(), any(), any(), eq("eu-west-1"), any(),
                any(DbInstanceSettings.class))).thenReturn(instance);
        DbCluster cluster = mock(DbCluster.class);
        when(cluster.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.getDbCluster("mycluster", "eu-west-1")).thenReturn(cluster);
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(cluster);

        provisionExisting("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret"}
                """, "eu-west-1", "mydb", Map.of());
        provisionExisting("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","MasterUserPassword":"changed"}
                """, "eu-west-1", "mycluster", Map.of("DBClusterIdentifier", "mycluster"));

        verify(rdsService).modifyDbInstance("mydb", "secret", false, null, null, null, "eu-west-1", null,
                DbInstanceSettings.unchanged());
        verify(rdsService).modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), eq("eu-west-1"));
        verify(rdsService, never()).getDbInstance(any());
        verify(rdsService, never()).getDbCluster(any());
        verify(rdsService, never()).createDbInstance(any(), any(), any(), any(), any(), any(), any(),
                anyInt(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), anyBoolean(),
                any(), anyMap(), anyList(), nullable(String.class), nullable(String.class),
                anyBoolean(), any(DbInstanceSettings.class));
    }

    @Test
    void updateStackChangesAnExistingDbInstancesCaCertificate() {
        stubInstanceOnFile("mydb");

        provisionUpdate("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret","CACertificateIdentifier":"rds-ca-rsa4096-g1"}
                """, "mydb");

        verify(rdsService).modifyDbInstance("mydb", "secret", false, null, null, null, "us-east-1", null,
                DbInstanceSettings.unchanged().withCaCertificateIdentifier("rds-ca-rsa4096-g1"));
    }

    @Test
    void updateStackReconcilesExistingDbClusterInsteadOfRecreating() {
        DbCluster existing = mock(DbCluster.class);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(existing);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), anyBoolean(),
                any(), any(), any(), any(), any(), eq("us-east-1"))).thenReturn(reconciled);

        StackResource r = provisionUpdate("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUsername":"admin","MasterUserPassword":"secret"}
                """, "mycluster");

        assertEquals("mycluster", r.getPhysicalId());
        verify(rdsService, never()).createDbCluster(any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
        verify(rdsService).modifyDbCluster("mycluster", "secret", false,
                null, null, null, null, null, "us-east-1");
    }

    private void updateClusterVerifyingSecretArguments(String extraProps, Boolean managed, String kmsKeyId) {
        DbCluster existing = mock(DbCluster.class);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(existing);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), anyBoolean(),
                any(), any(), any(), any(), any(), eq("us-east-1"))).thenReturn(reconciled);

        provisionUpdate("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql"%s}
                """.formatted(extraProps), "mycluster");

        verify(rdsService).modifyDbCluster("mycluster", null, false, null, null, null, managed, kmsKeyId,
                "us-east-1");
    }

    @Test
    void updateStackPassesTheMasterUserSecretKeyAndTheManagedFlagThePropertiesSet() {
        updateClusterVerifyingSecretArguments(
                ",\"ManageMasterUserPassword\":true,\"MasterUserSecret\":{\"KmsKeyId\":\"key-1\"}",
                true, "key-1");
    }

    @Test
    void updateStackResolvesAnIntrinsicMasterUserSecretBeforeReadingItsKey() {
        conditions = Map.of("Yes", true);
        updateClusterVerifyingSecretArguments(
                ",\"ManageMasterUserPassword\":true,\"MasterUserSecret\":"
                        + "{\"Fn::If\":[\"Yes\",{\"KmsKeyId\":\"key-1\"},{\"Ref\":\"AWS::NoValue\"}]}",
                true, "key-1");
    }

    @Test
    void updateStackSendsNoSecretKeyWhenMasterUserSecretResolvesToNoValue() {
        conditions = Map.of("No", false);
        updateClusterVerifyingSecretArguments(
                ",\"ManageMasterUserPassword\":true,\"MasterUserSecret\":"
                        + "{\"Fn::If\":[\"No\",{\"KmsKeyId\":\"key-1\"},{\"Ref\":\"AWS::NoValue\"}]}",
                true, null);
    }

    @Test
    void updateStackSendsNoSecretKeyWhenMasterUserSecretOmitsIt() {
        updateClusterVerifyingSecretArguments(",\"ManageMasterUserPassword\":true,\"MasterUserSecret\":{}",
                true, null);
    }

    @Test
    void updateStackSendsNoSecretArgumentsWhenTheStackNeverDeclaredThem() {
        updateClusterVerifyingSecretArguments("", null, null);
    }

    private void updateClusterWithPriorManage(String previous, String desired, Boolean expected) {
        DbCluster existing = mock(DbCluster.class);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(existing);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), anyBoolean(),
                any(), any(), any(), any(), any(), eq("us-east-1"))).thenReturn(reconciled);
        String base = "\"DBClusterIdentifier\":\"mycluster\",\"Engine\":\"aurora-postgresql\"";

        provisioner.provision("Cluster", "AWS::RDS::DBCluster",
                props("{" + base + (desired == null ? "" : ",\"ManageMasterUserPassword\":" + desired) + "}"),
                engine(), "us-east-1", "000000000000", "my-stack", "mycluster", Map.of(), event -> { },
                props("{" + base + (previous == null ? "" : ",\"ManageMasterUserPassword\":" + previous) + "}"));

        verify(rdsService).modifyDbCluster("mycluster", null, false, null, null, null, expected, null,
                "us-east-1");
    }

    @Test
    void updateStackTurnsManagementOffWhenThePreviousTemplateSetItAndThisOneOmitsIt() {
        updateClusterWithPriorManage("true", null, Boolean.FALSE);
    }

    @Test
    void updateStackLeavesManagementAloneWhenThePreviousTemplateSetItFalseAndThisOneOmitsIt() {
        updateClusterWithPriorManage("false", null, null);
    }

    @Test
    void updateStackLeavesManagementAloneWhenBothTemplatesSetItFalse() {
        updateClusterWithPriorManage("false", "false", null);
    }

    @Test
    void updateStackReadsAPreviousNoValueAsAbsent() {
        conditions = Map.of("Off", false);
        updateClusterWithPriorManage("{\"Fn::If\":[\"Off\",true,{\"Ref\":\"AWS::NoValue\"}]}", "false",
                Boolean.FALSE);
    }

    @Test
    void createRefusesANonBooleanManagedPasswordFlag() {
        StackResource r = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","ManageMasterUserPassword":"yes"}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("ManageMasterUserPassword must be a boolean"), r.getStatusReason());
        verify(rdsService, never()).createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean());
    }

    @Test
    void updateStackRefusesANonBooleanPreviousManagedPasswordFlag() {
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(mock(DbCluster.class));
        String base = "\"DBClusterIdentifier\":\"mycluster\",\"Engine\":\"aurora-postgresql\"";

        StackResource r = provisioner.provision("Cluster", "AWS::RDS::DBCluster", props("{" + base + "}"),
                engine(), "us-east-1", "000000000000", "my-stack", "mycluster", Map.of(), event -> { },
                props("{" + base + ",\"ManageMasterUserPassword\":\"yes\"}"));

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("ManageMasterUserPassword must be a boolean"), r.getStatusReason());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void updateStackTurnsManagementOffWhenItIsNewlySetFalse() {
        updateClusterWithPriorManage(null, "false", Boolean.FALSE);
    }

    private static final String PRIOR_CLUSTER = "my-stack-cluster-0123456789ab";

    /** RdsService hands back a cluster named after whatever id the provisioner asked to create. */
    private void createDbClusterEchoesRequestedId() {
        Answer<DbCluster> echo = invocation -> {
            DbCluster created = mock(DbCluster.class);
            doReturn(invocation.getArgument(0)).when(created).getDbClusterIdentifier();
            return created;
        };
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean())).thenAnswer(echo);
    }

    /** The unnamed cluster a previous CreateStack left on file under a generated physical id. */
    private DbCluster priorUnnamedCluster(String engineMode, boolean storageEncrypted) {
        DbCluster existing = mock(DbCluster.class);
        when(existing.getEngineMode()).thenReturn(engineMode);
        when(existing.isStorageEncrypted()).thenReturn(storageEncrypted);
        when(rdsService.getDbCluster(PRIOR_CLUSTER, "us-east-1")).thenReturn(existing);
        return existing;
    }

    private StackResource updateUnnamedCluster(String json) {
        return provisionExisting("Cluster", "AWS::RDS::DBCluster", json, "us-east-1", PRIOR_CLUSTER,
                Map.of("DBClusterIdentifier", PRIOR_CLUSTER, "Endpoint.Address", "prior.rds.local"));
    }

    @Test
    void updateStackReplacesDbClusterWhenEngineModeChangesAndDeletesThePriorOneOnlyAfterCommit() {
        // EngineMode is a createOnlyProperty of AWS::RDS::DBCluster. CloudFormation replacement
        // creates the new cluster under a distinct physical id while the prior cluster stays
        // untouched, and removes the prior one only in the post-commit cleanup.
        priorUnnamedCluster("provisioned", false);
        createDbClusterEchoesRequestedId();

        StackResource r = updateUnnamedCluster("""
                {"Engine":"aurora-postgresql","MasterUsername":"admin","MasterUserPassword":"secret",
                 "EngineMode":"serverless"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus());
        String replacement = r.getPhysicalId();
        assertNotEquals(PRIOR_CLUSTER, replacement);
        assertTrue(replacement.startsWith("my-stack-cluster-"), replacement);
        assertEquals(replacement, r.getAttributes().get("DBClusterIdentifier"));
        verify(rdsService).createDbCluster(replacement, "aurora-postgresql", null,
                "admin", "secret", null, false, null, null, null, false, "us-east-1",
                null, null, null, false, null, "serverless", false, null, false);
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(rdsService, never()).deleteDbCluster(any(), any());

        // The engine announces and runs the cleanup after the stack update has committed.
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(PRIOR_CLUSTER, provisioner.updateCleanupPhysicalId(r));
        UpdateCleanupResult cleanup = provisioner.completeUpdate(r);
        assertTrue(cleanup.applicable());
        assertTrue(cleanup.complete());
        InOrder inOrder = inOrder(rdsService);
        inOrder.verify(rdsService).createDbCluster(eq(replacement), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
        inOrder.verify(rdsService).deleteDbCluster(PRIOR_CLUSTER, "us-east-1");
        verify(rdsService, never()).deleteDbCluster(replacement, "us-east-1");
        provisioner.clearUpdate(r);
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void updateStackReplacesDbClusterWhenStorageEncryptedChanges() {
        priorUnnamedCluster("provisioned", false);
        createDbClusterEchoesRequestedId();

        StackResource r = updateUnnamedCluster("""
                {"Engine":"aurora-postgresql","StorageEncrypted":true}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus());
        String replacement = r.getPhysicalId();
        assertNotEquals(PRIOR_CLUSTER, replacement);
        verify(rdsService).createDbCluster(replacement, "aurora-postgresql", null,
                null, null, null, false, null, null, null, false, "us-east-1",
                null, null, null, false, null, null, true, null, false);
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(PRIOR_CLUSTER, provisioner.updateCleanupPhysicalId(r));
        verify(rdsService, never()).deleteDbCluster(any(), any());
    }

    /** A CreateStack of a cluster naming {@code zones}, whose createOnly record then carries them. */
    private StackResource createUnnamedClusterInZones(String zones) {
        when(rdsService.requireClusterAvailabilityZones(any(), any(), any(), any()))
                .thenAnswer(invocation -> invocation.getArgument(3));
        when(rdsService.setClusterAvailabilityZones(any(), any(), any())).thenAnswer(invocation -> {
            DbCluster updated = mock(DbCluster.class);
            doReturn(invocation.getArgument(1)).when(updated).getDbClusterIdentifier();
            return updated;
        });
        StackResource created = createUnnamedCluster(
                "{\"Engine\":\"aurora-postgresql\",\"AvailabilityZones\":" + zones + "}");
        assertTrue(created.getAttributes().get(CREATE_ONLY_ATTR).contains("\"AvailabilityZones\""));
        return created;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "[\"us-east-1c\"]",
            "[\"us-east-1b\",\"us-east-1a\"]",
            "[]"
    })
    void updateStackReplacesDbClusterWhenAvailabilityZonesChange(String zones) {
        // AvailabilityZones is conditionally createOnly and its schema keeps the list's order, so a
        // change set reports a new zone, a reordered list and an emptied list alike as a replacement.
        StackResource created = createUnnamedClusterInZones("[\"us-east-1a\",\"us-east-1b\"]");
        String prior = created.getPhysicalId();

        StackResource r = updateCluster(created,
                "{\"Engine\":\"aurora-postgresql\",\"AvailabilityZones\":" + zones + "}");

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertNotEquals(prior, r.getPhysicalId());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(prior, provisioner.updateCleanupPhysicalId(r));
    }

    @Test
    void updateStackKeepsDbClusterWhenAvailabilityZonesAreUnchanged() {
        StackResource created = createUnnamedClusterInZones("[\"us-east-1b\",\"us-east-1a\"]");

        StackResource r = updateCluster(created, """
                {"Engine":"aurora-postgresql","AvailabilityZones":["us-east-1b","us-east-1a"],
                 "MasterUserPassword":"rotated"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertEquals(created.getPhysicalId(), r.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void updateStackReplacesDbClusterWhenAvailabilityZonesAreLeftOut() {
        StackResource created = createUnnamedClusterInZones("[\"us-east-1a\"]");

        StackResource r = updateCluster(created, """
                {"Engine":"aurora-postgresql"}
                """);

        assertNotEquals(created.getPhysicalId(), r.getPhysicalId());
    }

    @Test
    void updateStackReplacesDbClusterWhenAnEmptyListReplacesNone() {
        // A change set tells an empty list from none, so the record does too.
        StackResource created = createUnnamedCluster("""
                {"Engine":"aurora-postgresql"}
                """);
        when(rdsService.requireClusterAvailabilityZones(any(), any(), any(), any()))
                .thenAnswer(invocation -> invocation.getArgument(3));

        StackResource r = updateCluster(created, """
                {"Engine":"aurora-postgresql","AvailabilityZones":[]}
                """);

        assertNotEquals(created.getPhysicalId(), r.getPhysicalId());
    }

    /**
     * An update of {@code committed} to {@code json} whose createOnly record is {@code record}, or
     * none when it is null, and whose previous template declared {@code priorJson}.
     */
    private StackResource updateClusterFromPriorTemplate(StackResource committed, String record,
                                                         String priorJson, String json) {
        Map<String, String> attributes = new HashMap<>(committed.getAttributes());
        if (record == null) {
            attributes.remove(CREATE_ONLY_ATTR);
        } else {
            attributes.put(CREATE_ONLY_ATTR, record);
        }
        when(rdsService.requireClusterAvailabilityZones(any(), any(), any(), any()))
                .thenAnswer(invocation -> invocation.getArgument(3));
        when(rdsService.setClusterAvailabilityZones(any(), any(), any())).thenAnswer(invocation -> {
            DbCluster updated = mock(DbCluster.class);
            doReturn(invocation.getArgument(1)).when(updated).getDbClusterIdentifier();
            return updated;
        });
        return provisioner.provision("Cluster", "AWS::RDS::DBCluster", props(json), engine(), "us-east-1",
                "000000000000", "my-stack", committed.getPhysicalId(), attributes, event -> { },
                props(priorJson), null, null, engine(), null);
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void updateStackReadsTheZonesOfARecordThatPredatesThemFromThePriorTemplate(boolean hasRecord) {
        // A record written before the zones were kept, or no record at all, says nothing about
        // them, so the previous template's list is what the update is compared with.
        StackResource created = createUnnamedCluster("""
                {"Engine":"aurora-postgresql","DBSubnetGroupName":"private-subnets"}
                """);
        String record = created.getAttributes().get(CREATE_ONLY_ATTR);
        String withoutZones = record.replace(",\"AvailabilityZones\":\"\"", "");
        assertNotEquals(record, withoutZones);
        String legacy = hasRecord ? withoutZones : null;
        String prior = """
                {"Engine":"aurora-postgresql","DBSubnetGroupName":"private-subnets",
                 "AvailabilityZones":["us-east-1a"]}
                """;

        StackResource kept = updateClusterFromPriorTemplate(created, legacy, prior, prior);
        assertEquals(created.getPhysicalId(), kept.getPhysicalId(), kept.getStatusReason());

        StackResource replaced = updateClusterFromPriorTemplate(created, legacy, prior, """
                {"Engine":"aurora-postgresql","DBSubnetGroupName":"private-subnets",
                 "AvailabilityZones":["us-east-1b"]}
                """);
        assertNotEquals(created.getPhysicalId(), replaced.getPhysicalId(), replaced.getStatusReason());
    }

    @Test
    void failedDbClusterReplacementLeavesThePriorClusterIntact() {
        // The replacement is created before anything is removed, so a create that fails leaves
        // the prior cluster standing and the resource still naming it; the engine then restores
        // the committed resource and nothing is owed to the cleanup.
        priorUnnamedCluster("provisioned", false);
        when(rdsService.createDbCluster(any(), any(), any(), any(), any(), any(), anyBoolean(), any(),
                any(), any(), anyBoolean(), any(), any(), any(), any(), anyBoolean(), any(), any(),
                anyBoolean(), any(), anyBoolean()))
                .thenThrow(new AwsException("InvalidParameterCombination",
                        "The engine mode serverless is not supported for aurora-postgresql 16.3.", 400));

        StackResource r = updateUnnamedCluster("""
                {"Engine":"aurora-postgresql","EngineVersion":"16.3","EngineMode":"serverless"}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("engine mode serverless is not supported"));
        assertEquals(PRIOR_CLUSTER, r.getPhysicalId(), "the resource still names the prior cluster");
        assertEquals(PRIOR_CLUSTER, r.getAttributes().get("DBClusterIdentifier"));
        verify(rdsService, never()).deleteDbCluster(any(), any());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertFalse(provisioner.hasReplacementUpdate(r), "nothing is owed to the cleanup");
        assertFalse(provisioner.rollbackUpdate(r), "there is no replacement to undo");
    }

    @Test
    void rolledBackDbClusterReplacementPutsTheRolesRecordBack() {
        // The replacement records its template's roles; rolling it back to the prior cluster must
        // bring back the prior record too, or the next update removes roles by the wrong list.
        priorUnnamedCluster("provisioned", false);
        createDbClusterEchoesRequestedId();
        when(rdsService.addRolesToNewDbCluster(any(), any(), anyList())).thenAnswer(invocation -> {
            DbCluster withRoles = mock(DbCluster.class);
            doReturn(invocation.getArgument(1)).when(withRoles).getDbClusterIdentifier();
            return withRoles;
        });
        String priorRecord = "[{\"RoleArn\":\"arn:aws:iam::000000000000:role/prior\"}]";
        StackResource r = provisionExisting("Cluster", "AWS::RDS::DBCluster", """
                {"Engine":"aurora-postgresql","EngineMode":"serverless",
                 "AssociatedRoles":[{"RoleArn":"arn:aws:iam::000000000000:role/replacement"}]}
                """, "us-east-1", PRIOR_CLUSTER,
                Map.of("DBClusterIdentifier", PRIOR_CLUSTER, "__FlociAssociatedRoles", priorRecord));
        assertNotEquals(PRIOR_CLUSTER, r.getPhysicalId());
        assertTrue(r.getAttributes().get("__FlociAssociatedRoles").contains("role/replacement"));

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(priorRecord, r.getAttributes().get("__FlociAssociatedRoles"));
    }

    @Test
    void failedDbInstanceRoleUpdateUndoesItsOwnChanges() {
        // The update removes the declared s3Import role, adds a Lambda role, then the next add is
        // refused: the Lambda role comes off again and the s3Import role goes back on.
        String old = "arn:aws:iam::000000000000:role/old";
        String lambda = "arn:aws:iam::000000000000:role/lambda";
        String refused = "arn:aws:iam::000000000000:role/refused";
        DbInstance before = stubInstanceOnFile("mydb");
        when(before.getAssociatedRoles()).thenReturn(List.of(new DbRoleAssociation(old, "s3Import")));
        DbInstance withoutOld = dbInstance("mydb");
        DbInstance withLambda = dbInstance("mydb");
        when(withLambda.getAssociatedRoles()).thenReturn(List.of(new DbRoleAssociation(lambda, "Lambda")));
        when(rdsService.removeRoleFromDbInstance("us-east-1", "mydb", old, "s3Import")).thenReturn(withoutOld);
        when(rdsService.addRoleToDbInstance("us-east-1", "mydb", lambda, "Lambda")).thenReturn(withLambda);
        when(rdsService.addRoleToDbInstance("us-east-1", "mydb", refused, "s3Export"))
                .thenThrow(new AwsException("InvalidDBInstanceState", "not available", 400));

        StackResource r = provisionExisting("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret","VPCSecurityGroups":["sg-new"],"AssociatedRoles":[
                   {"RoleArn":"arn:aws:iam::000000000000:role/lambda","FeatureName":"Lambda"},
                   {"RoleArn":"arn:aws:iam::000000000000:role/refused","FeatureName":"s3Export"}]}
                """, "us-east-1", "mydb", Map.of("DBInstanceIdentifier", "mydb",
                "__FlociAssociatedRoles", "[{\"RoleArn\":\"" + old + "\",\"FeatureName\":\"s3Import\"}]"));

        assertEquals("CREATE_FAILED", r.getStatus());
        InOrder undo = inOrder(rdsService);
        undo.verify(rdsService).removeRoleFromDbInstance("us-east-1", "mydb", lambda, "Lambda");
        undo.verify(rdsService).addRoleToDbInstance("us-east-1", "mydb", old, "s3Import");
        verify(rdsService, never()).deleteDbInstance(any(), any());
        // The groups change last, so the engine, which restores this resource without calling
        // rollbackUpdate, is right that the instance still has the groups it had.
        verify(rdsService, never()).setDbInstanceVpcSecurityGroups(any(), any(), any());
    }

    @Test
    void renamedDbInstanceKeepsItsPredecessorWhenTheNewRolesAreRefused() {
        // The roles go on before the renamed instance's predecessor is deleted, so a refused list
        // costs only the new instance.
        stubCreatedInstance("newdb");
        when(rdsService.addRoleToDbInstance(any(), eq("newdb"), any(), any()))
                .thenThrow(new AwsException("InvalidParameterValue", "feature not supported", 400));

        StackResource r = provisionExisting("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"newdb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret",
                 "AssociatedRoles":[{"RoleArn":"arn:aws:iam::000000000000:role/a","FeatureName":"s3Import"}]}
                """, "us-east-1", "olddb", Map.of("DBInstanceIdentifier", "olddb"));

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService).deleteDbInstance("newdb", "us-east-1");
        verify(rdsService, never()).deleteDbInstance("olddb");
        verify(rdsService, never()).deleteDbInstance("olddb", "us-east-1");
    }

    @Test
    void renamedDbInstanceDeletesItsPredecessorInTheStackRegion() {
        stubCreatedInstance("newdb");

        StackResource r = provisionExisting("Db", "AWS::RDS::DBInstance", """
                {"DBInstanceIdentifier":"newdb","Engine":"postgres","MasterUsername":"admin",
                 "MasterUserPassword":"secret"}
                """, "eu-west-1", "olddb", Map.of("DBInstanceIdentifier", "olddb"));

        assertEquals("newdb", r.getPhysicalId());
        verify(rdsService).deleteDbInstance("olddb", "eu-west-1");
        verify(rdsService, never()).deleteDbInstance("olddb", "us-east-1");
        verify(rdsService, never()).deleteDbInstance("olddb");
    }

    @Test
    void failedLaterUpdateRollsBackDbClusterReplacementToThePriorCluster() {
        // A later resource failing the stack update rolls the replacement back: the resource names
        // the prior cluster again, with the attributes it had, and only the replacement is deleted.
        priorUnnamedCluster("provisioned", false);
        createDbClusterEchoesRequestedId();
        StackResource r = updateUnnamedCluster("""
                {"Engine":"aurora-postgresql","EngineMode":"serverless"}
                """);
        String replacement = r.getPhysicalId();
        assertNotEquals(PRIOR_CLUSTER, replacement);

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(PRIOR_CLUSTER, r.getPhysicalId());
        assertEquals(PRIOR_CLUSTER, r.getAttributes().get("DBClusterIdentifier"));
        assertEquals("prior.rds.local", r.getAttributes().get("Endpoint.Address"));
        verify(rdsService).deleteDbCluster(replacement, "us-east-1");
        verify(rdsService, never()).deleteDbCluster(PRIOR_CLUSTER, "us-east-1");
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void dbClusterCleanupKeepsThePriorClusterOwedWhileInstancesAreStillAttached() {
        // RDS refuses to delete a cluster with members. The replacement stands regardless; the
        // prior cluster stays owed a delete for the engine's retries, the next committed update
        // or the stack delete, instead of the replacement being blocked on it.
        priorUnnamedCluster("provisioned", false);
        createDbClusterEchoesRequestedId();
        doThrow(new AwsException("InvalidDBClusterStateFault",
                "DB cluster " + PRIOR_CLUSTER + " still has DB instances.", 400))
                .when(rdsService).deleteDbCluster(PRIOR_CLUSTER, "us-east-1");

        StackResource r = updateUnnamedCluster("""
                {"Engine":"aurora-postgresql","EngineMode":"serverless"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertNotEquals(PRIOR_CLUSTER, r.getPhysicalId());
        UpdateCleanupResult cleanup = provisioner.completeUpdate(r);
        assertTrue(cleanup.applicable());
        assertFalse(cleanup.complete());
        assertEquals(PRIOR_CLUSTER, cleanup.previousPhysicalId());
        assertEquals(1, cleanup.attempts());
        assertTrue(cleanup.failureReason().contains("still has DB instances"));
        assertEquals(PRIOR_CLUSTER, provisioner.updateCleanupPhysicalId(r), "still owed");
    }

    @Test
    void replacementCleanupTreatsAnAlreadyGoneClusterOrInstanceAsDeleted() {
        doThrow(new AwsException("DBClusterNotFoundFault", "DB cluster gone not found.", 404))
                .when(rdsService).deleteDbCluster("gone", "us-east-1");
        doThrow(new AwsException("DBInstanceNotFound", "DB instance gone not found.", 404))
                .when(rdsService).deleteDbInstance("gone", "us-east-1");

        assertDoesNotThrow(() -> provisioner.delete("AWS::RDS::DBCluster", "gone", "us-east-1"));
        assertDoesNotThrow(() -> provisioner.delete("AWS::RDS::DBInstance", "gone", "us-east-1"));
        verify(rdsService).deleteDbCluster("gone", "us-east-1");
        verify(rdsService).deleteDbInstance("gone", "us-east-1");
    }

    @Test
    void customNamedDbClusterRefusesCreateOnlyPropertyChangeAndKeepsTheCluster() {
        // A cluster the template names explicitly has no distinct physical id to move to, which is
        // the update CloudFormation refuses for a custom-named resource.
        DbCluster existing = mock(DbCluster.class);
        when(existing.getEngineMode()).thenReturn("provisioned");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(existing);

        StackResource r = provisionUpdate("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "EngineMode":"serverless"}
                """, "mycluster");

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains(
                "custom-named resource requires replacing. Rename mycluster and update the stack again."));
        assertEquals("mycluster", r.getPhysicalId());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(rdsService, never()).createDbCluster(any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
    }

    @Test
    void renamedDbClusterIsCreatedFirstAndThePriorOneDeletedOnlyAfterCommit() {
        // DBClusterIdentifier is createOnly too: a rename is the same replacement lifecycle, not an
        // eager delete of the prior cluster right after the create.
        createDbClusterEchoesRequestedId();

        StackResource r = provisionUpdate("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"renamed","Engine":"aurora-postgresql"}
                """, "mycluster");

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertEquals("renamed", r.getPhysicalId());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals("mycluster", provisioner.updateCleanupPhysicalId(r));
        provisioner.completeUpdate(r);
        verify(rdsService).deleteDbCluster("mycluster", "us-east-1");
    }

    @Test
    void updateStackKeepsExistingDbClusterWhenCreateOnlyPropertiesUnchanged() {
        DbCluster existing = mock(DbCluster.class);
        when(existing.getEngineMode()).thenReturn("serverless");
        when(existing.isStorageEncrypted()).thenReturn(true);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(existing);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), anyBoolean(),
                any(), any(), any(), any(), any(), eq("us-east-1"))).thenReturn(reconciled);

        StackResource r = provisionUpdate("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "MasterUserPassword":"rotated",
                 "EngineMode":"serverless","StorageEncrypted":true}
                """, "mycluster");

        assertEquals("CREATE_COMPLETE", r.getStatus());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        verify(rdsService, never()).createDbCluster(any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
        verify(rdsService).modifyDbCluster("mycluster", "rotated", false,
                null, null, null, null, null, "us-east-1");
    }

    @Test
    void updateStackTreatsMissingEngineModeAsProvisionedInsteadOfReplacing() {
        // A cluster persisted before EngineMode was tracked reports no mode; a template that names
        // the RDS default explicitly describes the same cluster and must not replace it.
        DbCluster existing = mock(DbCluster.class);
        when(existing.getEngineMode()).thenReturn(null);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(existing);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), anyBoolean(),
                any(), any(), any(), any(), any(), eq("us-east-1"))).thenReturn(reconciled);

        StackResource r = provisionUpdate("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql",
                 "EngineMode":"provisioned","StorageEncrypted":false}
                """, "mycluster");

        assertEquals("CREATE_COMPLETE", r.getStatus());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        verify(rdsService).modifyDbCluster("mycluster", null, false, null, null, null, null, null, "us-east-1");
    }

    // ── the remaining createOnlyProperties of AWS::RDS::DBCluster ──

    private static final String CREATE_ONLY_ATTR = "__FlociDbClusterCreateOnly";
    private static final String CREATE_ONLY_PRIOR_ATTR = "__FlociDbClusterCreateOnlyPrior";

    /**
     * A CreateStack of the template, leaving the cluster on file under a generated physical id
     * and the resource carrying the createOnly record the next update compares against.
     */
    private StackResource createUnnamedCluster(String json) {
        createDbClusterEchoesRequestedId();
        StackResource created = provision("Cluster", "AWS::RDS::DBCluster", json);
        assertEquals("CREATE_COMPLETE", created.getStatus(), created.getStatusReason());
        DbCluster existing = mock(DbCluster.class);
        when(rdsService.getDbCluster(any(), any())).thenReturn(existing);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn(created.getPhysicalId());
        when(rdsService.modifyDbCluster(eq(created.getPhysicalId()), any(), anyBoolean(),
                any(), any(), any(), any(), any(), eq("us-east-1"))).thenReturn(reconciled);
        return created;
    }

    private StackResource updateCluster(StackResource committed, String json) {
        return provisionExisting("Cluster", "AWS::RDS::DBCluster", json, "us-east-1",
                committed.getPhysicalId(), committed.getAttributes());
    }

    /** A template with {@code Engine} and one more property, quoted unless it is a boolean. */
    private static String clusterTemplate(String property, String value) {
        String literal = "true".equals(value) || "false".equals(value) ? value : "\"" + value + "\"";
        return "{\"Engine\":\"aurora-postgresql\",\"" + property + "\":" + literal + "}";
    }

    @Test
    void updateStackReplacesDbClusterWhenDatabaseNameChanges() {
        // DatabaseName is createOnly and the cluster on file records it, so the change is read
        // from the cluster like EngineMode and StorageEncrypted.
        DbCluster existing = priorUnnamedCluster("provisioned", false);
        when(existing.getDatabaseName()).thenReturn("appdb");
        createDbClusterEchoesRequestedId();

        StackResource r = updateUnnamedCluster("""
                {"Engine":"aurora-postgresql","DatabaseName":"reports"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus());
        String replacement = r.getPhysicalId();
        assertNotEquals(PRIOR_CLUSTER, replacement);
        verify(rdsService).createDbCluster(replacement, "aurora-postgresql", null, null, null,
                "reports", false, null, null, null, false, "us-east-1",
                null, null, null, false, null, null, false, null, false);
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        assertEquals(PRIOR_CLUSTER, provisioner.updateCleanupPhysicalId(r));
    }

    @ParameterizedTest
    @CsvSource({
            "KmsKeyId, alias/aws/rds, arn:aws:kms:us-east-1:000000000000:key/11111111-2222-3333-4444-555555555555",
            "DBSubnetGroupName, private-subnets, public-subnets",
            "DBSystemId, rdsCustomOracle, rdsCustomOracle2",
            "PubliclyAccessible, false, true",
            "ClusterScalabilityType, standard, limitless",
            "SnapshotIdentifier, nightly-1, nightly-2",
            "SourceDBClusterIdentifier, source-a, source-b",
            "SourceDbClusterResourceId, cluster-AAAA, cluster-BBBB",
            "SourceRegion, us-west-2, eu-west-1",
            "RestoreType, full-copy, copy-on-write",
            "RestoreToTime, 2026-01-01T00:00:00Z, 2026-02-01T00:00:00Z",
            "UseLatestRestorableTime, false, true"
    })
    void updateStackReplacesDbClusterWhenARecordedCreateOnlyPropertyChanges(
            String property, String before, String after) {
        // Nothing on the cluster on file records these, so the change is read against what the
        // template said when the cluster was created: the same replacement lifecycle as EngineMode,
        // with the prior cluster owed a delete only after the update commits.
        StackResource created = createUnnamedCluster(clusterTemplate(property, before));
        String prior = created.getPhysicalId();
        assertTrue(created.getAttributes().get(CREATE_ONLY_ATTR).contains("\"" + property + "\""));
        assertFalse(created.getAttributes().containsKey(CREATE_ONLY_PRIOR_ATTR),
                "a create has no record to roll back to");

        StackResource r = updateCluster(created, clusterTemplate(property, after));

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertNotEquals(prior, r.getPhysicalId());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        assertTrue(r.getAttributes().get(CREATE_ONLY_ATTR).contains(after));
        assertEquals(prior, provisioner.updateCleanupPhysicalId(r));
        UpdateCleanupResult cleanup = provisioner.completeUpdate(r);
        assertTrue(cleanup.complete());
        verify(rdsService).deleteDbCluster(prior, "us-east-1");
        assertFalse(r.getAttributes().containsKey(CREATE_ONLY_PRIOR_ATTR),
                "the committed update drops the record it replaced");
    }

    @Test
    void updateStackKeepsDbClusterWhenRecordedCreateOnlyPropertiesUnchanged() {
        // The same values, a boolean with a fixed default omitted instead of written as false, and
        // a changed mutable property describe the same cluster: it is modified in place and the
        // record stands.
        StackResource created = createUnnamedCluster("""
                {"Engine":"aurora-postgresql","KmsKeyId":"alias/aws/rds","UseLatestRestorableTime":false,
                 "DBSubnetGroupName":"private-subnets","MasterUserPassword":"secret"}
                """);
        String record = created.getAttributes().get(CREATE_ONLY_ATTR);

        StackResource r = updateCluster(created, """
                {"Engine":"aurora-postgresql","KmsKeyId":"alias/aws/rds",
                 "DBSubnetGroupName":"private-subnets","MasterUserPassword":"rotated"}
                """);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertEquals(created.getPhysicalId(), r.getPhysicalId());
        verify(rdsService).modifyDbCluster(created.getPhysicalId(), "rotated", false,
                null, null, null, null, null, "us-east-1");
        verify(rdsService, times(1)).createDbCluster(any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
        assertEquals(record, r.getAttributes().get(CREATE_ONLY_ATTR));
        assertFalse(r.getAttributes().containsKey(CREATE_ONLY_PRIOR_ATTR));
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void updateStackReplacesDbClusterWhenPubliclyAccessibleIsSpelledOutAfterBeingOmitted(String value) {
        // PubliclyAccessible has no fixed default: AWS makes an omitted one true or false depending
        // on the subnet group, so a cluster created without it may well be public, and a template
        // that later writes either value is a change CloudFormation replaces on. Absent stays
        // absent in the record rather than being read as false.
        StackResource created = createUnnamedCluster("""
                {"Engine":"aurora-postgresql","DBSubnetGroupName":"private-subnets"}
                """);
        String prior = created.getPhysicalId();
        assertFalse(created.getAttributes().get(CREATE_ONLY_ATTR).contains("PubliclyAccessible"));

        StackResource r = updateCluster(created, """
                {"Engine":"aurora-postgresql","DBSubnetGroupName":"private-subnets",
                 "PubliclyAccessible":%s}
                """.formatted(value));

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        assertNotEquals(prior, r.getPhysicalId());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(prior, provisioner.updateCleanupPhysicalId(r));
        assertTrue(r.getAttributes().get(CREATE_ONLY_ATTR).contains("\"PubliclyAccessible\":\"" + value + "\""));

        // And the other way round: dropping it again is a change too.
        provisioner.completeUpdate(r);
        StackResource dropped = updateCluster(r, """
                {"Engine":"aurora-postgresql","DBSubnetGroupName":"private-subnets"}
                """);
        assertEquals("CREATE_COMPLETE", dropped.getStatus(), dropped.getStatusReason());
        assertNotEquals(r.getPhysicalId(), dropped.getPhysicalId());
    }

    @Test
    void updateStackRecordsCreateOnlyPropertiesOfAClusterProvisionedBeforeTheyWereTracked() {
        // A resource from before the record existed says nothing about what its cluster was
        // created with, so the first update keeps the cluster and records the template; the update
        // after that is compared against the record.
        priorUnnamedCluster("provisioned", false);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn(PRIOR_CLUSTER);
        when(rdsService.modifyDbCluster(eq(PRIOR_CLUSTER), any(), anyBoolean(),
                any(), any(), any(), any(), any(), eq("us-east-1"))).thenReturn(reconciled);

        StackResource first = updateUnnamedCluster("""
                {"Engine":"aurora-postgresql","KmsKeyId":"alias/aws/rds"}
                """);

        assertEquals("CREATE_COMPLETE", first.getStatus(), first.getStatusReason());
        assertEquals(PRIOR_CLUSTER, first.getPhysicalId());
        verify(rdsService).modifyDbCluster(PRIOR_CLUSTER, null, false, null, null, null, null, null, "us-east-1");
        assertTrue(first.getAttributes().get(CREATE_ONLY_ATTR).contains("alias/aws/rds"));
        assertEquals("", first.getAttributes().get(CREATE_ONLY_PRIOR_ATTR),
                "a rollback of this update drops the record again");
        provisioner.clearUpdate(first);
        assertFalse(first.getAttributes().containsKey(CREATE_ONLY_PRIOR_ATTR));

        createDbClusterEchoesRequestedId();
        StackResource second = updateCluster(first, """
                {"Engine":"aurora-postgresql","KmsKeyId":"alias/other"}
                """);

        assertEquals("CREATE_COMPLETE", second.getStatus(), second.getStatusReason());
        assertNotEquals(PRIOR_CLUSTER, second.getPhysicalId());
        assertEquals(PRIOR_CLUSTER, provisioner.updateCleanupPhysicalId(second));
    }

    @Test
    void failedLaterUpdateRollsBackTheCreateOnlyRecordWithTheDbCluster() {
        // The record follows the cluster: rolled back to the prior cluster, the resource compares
        // the next template against what that cluster was created with, not the replacement.
        StackResource created = createUnnamedCluster(clusterTemplate("KmsKeyId", "alias/aws/rds"));
        String prior = created.getPhysicalId();
        String priorRecord = created.getAttributes().get(CREATE_ONLY_ATTR);
        StackResource r = updateCluster(created, clusterTemplate("KmsKeyId", "alias/other"));
        String replacement = r.getPhysicalId();
        assertNotEquals(prior, replacement);
        assertEquals(priorRecord, r.getAttributes().get(CREATE_ONLY_PRIOR_ATTR));

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(prior, r.getPhysicalId());
        assertEquals(priorRecord, r.getAttributes().get(CREATE_ONLY_ATTR));
        assertFalse(r.getAttributes().containsKey(CREATE_ONLY_PRIOR_ATTR));
        verify(rdsService).deleteDbCluster(replacement, "us-east-1");
        verify(rdsService, never()).deleteDbCluster(prior, "us-east-1");

        StackResource again = updateCluster(r, clusterTemplate("KmsKeyId", "alias/aws/rds"));

        assertEquals("CREATE_COMPLETE", again.getStatus(), again.getStatusReason());
        assertEquals(prior, again.getPhysicalId(), "the rolled-back template describes the prior cluster");
        verify(rdsService).modifyDbCluster(prior, null, false, null, null, null, null, null, "us-east-1");
        verify(rdsService, times(2)).createDbCluster(any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), any(), anyBoolean(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), any(), anyBoolean());
    }

    @Test
    void customNamedDbClusterRefusesRecordedCreateOnlyPropertyChange() {
        createDbClusterEchoesRequestedId();
        StackResource created = provision("Cluster", "AWS::RDS::DBCluster", """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","KmsKeyId":"alias/aws/rds"}
                """);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(mock(DbCluster.class));

        StackResource r = updateCluster(created, """
                {"DBClusterIdentifier":"mycluster","Engine":"aurora-postgresql","KmsKeyId":"alias/other"}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains(
                "custom-named resource requires replacing. Rename mycluster and update the stack again."));
        assertEquals("mycluster", r.getPhysicalId());
        verify(rdsService, never()).deleteDbCluster(any(), any());
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    // ── VPCSecurityGroups and StorageEncrypted of AWS::RDS::DBInstance ──

    private static final String ENCRYPTION_ATTR = "__FlociDbInstanceStorageEncrypted";
    private static final String IN_PLACE_ATTR = "__FlociDbInstancePriorInPlaceUpdate";
    private static final String PLAIN = "{\"Engine\":\"postgres\"}";
    private static final String SG_FIRST = "{\"Engine\":\"postgres\",\"VPCSecurityGroups\":[\"sg-first\"]}";
    private static final String SG_SECOND = "{\"Engine\":\"postgres\",\"VPCSecurityGroups\":[\"sg-second\"]}";
    private static final String MOVED_TO_SG_SECOND =
            "{\"Engine\":\"postgres\",\"DBSubnetGroupName\":\"app-subnets\",\"VPCSecurityGroups\":[\"sg-second\"]}";
    private static final String ENCRYPTED = "{\"Engine\":\"postgres\",\"StorageEncrypted\":true}";
    private static final String MEMBER = "{\"DBClusterIdentifier\":\"cluster\"";
    private static final String MEMBER_ON_PARAMETER = MEMBER + ",\"VPCSecurityGroups\":[{\"Ref\":\"Value\"}]}";
    private static final String ENCRYPTED_BY_PARAMETER =
            "{\"Engine\":\"postgres\",\"StorageEncrypted\":{\"Ref\":\"Value\"}}";

    /** What one {@code createDbInstance} call asked for, of what these tests read. */
    private record CreateRequest(String id, List<String> groups, DbInstanceSettings settings) { }

    /**
     * A DB instance a CreateStack of {@code template} left on file as {@code onFile}, and every
     * {@code createDbInstance} call made since, that one first.
     */
    private record Created(StackResource resource, String id, String template, DbInstance onFile,
                           List<CreateRequest> requests) {

        /** This instance as an UpdateStack to {@code json} left it, {@code updated}, still under the created id. */
        Created updatedBy(StackResource updated, String json) {
            return new Created(updated, id, json, onFile, requests);
        }
    }

    /**
     * A CreateStack of the unnamed instance {@code json}. RdsService then has it on file with
     * {@code groupsOnFile}, and modifies it in place without changing anything else.
     */
    private Created createInstance(String json, String... groupsOnFile) {
        List<CreateRequest> requests = new ArrayList<>();
        stubCreateDbInstance(invocation -> {
            requests.add(new CreateRequest(invocation.getArgument(0), invocation.getArgument(17),
                    invocation.getArgument(21)));
            return dbInstance(invocation.getArgument(0));
        });
        StackResource created = provision("Db", "AWS::RDS::DBInstance", json);
        assertEquals("CREATE_COMPLETE", created.getStatus(), created.getStatusReason());
        DbInstance onFile = stubInstanceOnFile(created.getPhysicalId());
        when(onFile.getVpcSecurityGroupIds()).thenReturn(List.of(groupsOnFile));
        return new Created(created, created.getPhysicalId(), json, onFile, requests);
    }

    /** An UpdateStack from the template the instance was created with to {@code json}. */
    private StackResource updateInstance(Created created, String json) {
        return updateInstance(created, json, engine());
    }

    /**
     * As {@link #updateInstance(Created, String)}, with {@code json} resolved by {@code current}; the
     * previous template still resolves with {@link #engine()}, as the stack was deployed.
     */
    private StackResource updateInstance(Created created, String json, CloudFormationTemplateEngine current) {
        return provisioner.provision("Db", "AWS::RDS::DBInstance", props(json), current, "us-east-1",
                "000000000000", "my-stack", created.id(), created.resource().getAttributes(), event -> { },
                props(created.template()), null, null, engine(), null);
    }

    /**
     * An instance created from {@code template} with the stack parameter {@code Value} at
     * {@code before}, then updated to {@code updated} with it at {@code after}; the previous template
     * still resolves with {@code before}. The result is the updated resource under the created id.
     */
    private Created updateThroughParameter(String template, String updated, String before, String after,
                                           String... groupsOnFile) {
        return updateThroughParameter(template, updated, before, after, created -> { }, groupsOnFile);
    }

    /** As above, with {@code beforeUpdate} given the created instance first. */
    private Created updateThroughParameter(String template, String updated, String before, String after,
                                           Consumer<Created> beforeUpdate, String... groupsOnFile) {
        parameters = Map.of("Value", before);
        Created created = createInstance(template, groupsOnFile);
        beforeUpdate.accept(created);
        return created.updatedBy(updateInstance(created, updated, engine(Map.of("Value", after))), updated);
    }

    /** An instance created on {@code sg-first}, then updated to {@code json}; it is kept, under the same id. */
    private StackResource updateFromFirstGroup(String json) {
        return updateFromFirstGroup(json, created -> { });
    }

    /** As {@link #updateFromFirstGroup(String)}, with {@code beforeUpdate} given the created instance first. */
    private StackResource updateFromFirstGroup(String json, Consumer<Created> beforeUpdate) {
        Created created = createInstance(SG_FIRST, "sg-first");
        beforeUpdate.accept(created);
        return updateInstance(created, json);
    }

    /** An instance created encrypted, then replaced by an update that drops StorageEncrypted. */
    private Created replaceEncryptedInstance() {
        Created created = createInstance(ENCRYPTED);
        StackResource replaced = updateInstance(created, PLAIN);
        assertNotEquals(created.id(), replaced.getPhysicalId());
        return created.updatedBy(replaced, PLAIN);
    }

    /** Makes {@code groupIds} the default groups of whatever VPC an update leaves the instance in. */
    private void vpcDefaultGroups(List<String> groupIds) {
        when(rdsService.defaultVpcSecurityGroupIds(eq("us-east-1"), any(), any())).thenReturn(groupIds);
    }

    /** Asserts the update neither modified the instance nor changed its VPC security groups. */
    private void assertInstanceUntouched() {
        assertEquals(0, modifyCalls());
        verify(rdsService, never()).setDbInstanceVpcSecurityGroups(any(), any(), any());
    }

    /** How many times the provisioner asked RdsService to modify an instance, whatever the arguments. */
    private long modifyCalls() {
        return Mockito.mockingDetails(rdsService).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("modifyDbInstance"))
                .count();
    }

    @Test
    void aDbInstanceIsCreatedWithItsVpcSecurityGroupsAndStorageEncrypted() {
        Created created = createInstance("""
                {"Engine":"postgres","VPCSecurityGroups":["sg-first","sg-second"],"StorageEncrypted":true}
                """);

        assertEquals(List.of(new CreateRequest(created.id(), List.of("sg-first", "sg-second"),
                new DbInstanceSettings(true, null, null, null, null, null))), created.requests());
        assertEquals("true", created.resource().getAttributes().get(ENCRYPTION_ATTR));
    }

    @Test
    void aMalformedStorageEncryptedFailsInsteadOfLeavingTheInstanceUnencrypted() {
        stubCreateDbInstance(mock(DbInstance.class));

        StackResource r = provision("Db", "AWS::RDS::DBInstance", """
                {"Engine":"postgres","StorageEncrypted":"yes"}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("StorageEncrypted must be true or false"), r.getStatusReason());
    }

    /** Every group the instance had comes back, however many, and an instance that had none gets none. */
    @ParameterizedTest
    @ValueSource(strings = {"sg-first", "sg-first,sg-other", ""})
    void anUpdateMovesTheInstanceToTheNewGroupsLastAndARollbackPutsTheOldOnesBack(String groupsOnFile) {
        String[] before = groupsOnFile.isEmpty() ? new String[0] : groupsOnFile.split(",");
        StackResource r = updateInstance(createInstance(PLAIN, before), SG_SECOND);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        InOrder order = inOrder(rdsService);
        order.verify(rdsService).requireVpcSecurityGroupsFit("us-east-1", r.getPhysicalId(), null, List.of("sg-second"));
        order.verify(rdsService).modifyDbInstance(eq(r.getPhysicalId()), any(), any(), any(), any(), any(), any(),
                any(), any(DbInstanceSettings.class));
        order.verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-second"));

        assertTrue(provisioner.rollbackUpdate(r), "the groups were all the update changed");

        verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of(before));
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
    }

    /**
     * A cluster record of an update that kept the cluster, saved with the roles that update itself
     * added and removed (not a before-snapshot to diff against).
     */
    private StackResource clusterAfterUpdate(String rolesAdded, String rolesRemoved) {
        StackResource r = new StackResource();
        r.setLogicalId("Cluster");
        r.setResourceType("AWS::RDS::DBCluster");
        r.setPhysicalId("cluster");
        r.getAttributes().put(IN_PLACE_ATTR, "{\"region\":\"us-east-1\",\"cluster\":true,"
                + "\"otherChanges\":false,\"httpEndpoint\":false,\"vpcSecurityGroups\":[],"
                + "\"min\":null,\"max\":null,\"autoPause\":null,\"rolesAdded\":" + rolesAdded
                + ",\"rolesRemoved\":" + rolesRemoved + "}");
        when(rdsService.getDbCluster("cluster", "us-east-1")).thenReturn(new DbCluster());
        return r;
    }

    @Test
    void aRoleTheRollbackCannotPutBackFailsItAndKeepsTheRecordForARetry() {
        // the update removed arn:role/a; the rollback restores it
        StackResource r = clusterAfterUpdate("[]", "[{\"RoleArn\":\"arn:role/a\"}]");
        when(rdsService.addRoleToDbCluster("us-east-1", "cluster", "arn:role/a", null))
                .thenThrow(new AwsException("InvalidDBClusterStateFault", "not available", 400));

        assertFalse(provisioner.rollbackUpdate(r));
        assertTrue(r.getAttributes().containsKey(IN_PLACE_ATTR), "a retry has the record to work from");

        doReturn(null).when(rdsService).addRoleToDbCluster("us-east-1", "cluster", "arn:role/a", null);
        assertTrue(provisioner.rollbackUpdate(r));
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
    }

    @Test
    void aRoleAssociatedOutsideTheUpdateIsLeftAloneOnRollback() {
        // the update added arn:role/a; a third party also associated arn:role/outside, which this
        // update never touched and the rollback must not remove
        StackResource r = clusterAfterUpdate("[{\"RoleArn\":\"arn:role/a\"}]", "[]");
        DbCluster withBoth = new DbCluster();
        withBoth.setAssociatedRoles(List.of(new DbRoleAssociation("arn:role/a", null),
                new DbRoleAssociation("arn:role/outside", null)));
        when(rdsService.getDbCluster("cluster", "us-east-1")).thenReturn(withBoth);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).removeRoleFromDbCluster("us-east-1", "cluster", "arn:role/a", null);
        verify(rdsService, never()).removeRoleFromDbCluster("us-east-1", "cluster", "arn:role/outside", null);
    }

    /**
     * An UpdateStack of cluster {@code mycluster} from {@code previous} to {@code current}, the cluster
     * on file being {@code onFile} at the update; the update's own call is not what these tests read.
     */
    private StackResource updateClusterInPlace(DbCluster onFile, String previous, String current) {
        return updateClusterInPlace(onFile, previous, current, null);
    }

    private StackResource updateClusterInPlace(DbCluster onFile, String previous, String current,
                                               String secretArnAfter) {
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(onFile);
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(reconciled.getMasterUserSecretArn()).thenReturn(secretArnAfter);
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), anyBoolean(), any(), any(), any(), any(), any(), any()))
                .thenReturn(reconciled);
        StackResource r = provisioner.provision("Cluster", "AWS::RDS::DBCluster", props(current), engine(),
                "us-east-1", "000000000000", "my-stack", "mycluster", Map.of(), event -> { },
                props(previous), null, null, engine(), null);
        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        return r;
    }

    @Test
    void aRollbackPutsBackWhatThePreviousTemplateDeclaredNotWhatAnOperatorChangedOutsideTheStack() {
        DbCluster drifted = mock(DbCluster.class);
        when(drifted.getMasterPassword()).thenReturn("operator-changed");
        when(drifted.isDeletionProtection()).thenReturn(true);
        StackResource r = updateClusterInPlace(drifted,
                "{\"DBClusterIdentifier\":\"mycluster\",\"Engine\":\"aurora-postgresql\","
                        + "\"MasterUserPassword\":\"declared\",\"DeletionProtection\":false}",
                "{\"DBClusterIdentifier\":\"mycluster\",\"Engine\":\"aurora-postgresql\","
                        + "\"MasterUserPassword\":\"rotated\",\"DeletionProtection\":false}");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(new DbCluster());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).modifyDbCluster(eq("mycluster"), eq("declared"), isNull(), any(), any(), any(),
                eq("us-east-1"));
        verify(rdsService).setDeletionProtection("us-east-1", "mycluster", false);
    }

    @Test
    void aRollbackWhoseRestoredBackupWindowOverlapsTheMaintenanceWindowTheUpdateSetPutsThatBackToo() {
        DbCluster before = mock(DbCluster.class);
        when(before.getPreferredBackupWindow()).thenReturn("03:00-04:00");
        when(before.getPreferredMaintenanceWindow()).thenReturn("mon:05:00-mon:06:00");
        StackResource r = updateClusterInPlace(before,
                "{\"DBClusterIdentifier\":\"mycluster\",\"Engine\":\"aurora-postgresql\","
                        + "\"PreferredBackupWindow\":\"03:00-04:00\"}",
                "{\"DBClusterIdentifier\":\"mycluster\",\"Engine\":\"aurora-postgresql\","
                        + "\"PreferredBackupWindow\":\"05:00-06:00\","
                        + "\"PreferredMaintenanceWindow\":\"mon:03:00-mon:04:00\"}");
        DbCluster after = new DbCluster();
        after.setPreferredBackupWindow("05:00-06:00");
        after.setPreferredMaintenanceWindow("mon:03:00-mon:04:00");
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(after);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).setDbClusterRequestSettings("mycluster", "us-east-1", List.of(),
                "03:00-04:00", "mon:05:00-mon:06:00");
    }

    private static final String CLUSTER_BASE = "\"DBClusterIdentifier\":\"mycluster\",\"Engine\":\"aurora-postgresql\"";

    @Test
    void aRollbackPutsBackTheDataApiTheUpdatedTemplateLeftOutNotWhatTheClusterHadDriftedTo() {
        DbCluster drifted = mock(DbCluster.class);
        when(drifted.isHttpEndpointEnabled()).thenReturn(true);
        DbCluster enabledNow = mock(DbCluster.class);
        when(enabledNow.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.setHttpEndpoint("us-east-1", "mycluster", true)).thenReturn(enabledNow);
        StackResource r = updateClusterInPlace(drifted, "{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + ",\"EnableHttpEndpoint\":true}");
        DbCluster enabled = new DbCluster();
        enabled.setHttpEndpointEnabled(true);
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(enabled);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(rdsService).setHttpEndpoint("us-east-1", "mycluster", false);
    }

    @Test
    void aRollbackOfAnUpdateThatTurnedPasswordManagementOnIsNotCompleteBecauseTheSecretStays() {
        StackResource r = updateClusterInPlace(mock(DbCluster.class), "{" + CLUSTER_BASE + "}",
                "{" + CLUSTER_BASE + ",\"ManageMasterUserPassword\":true}", "arn:secret");
        DbCluster live = new DbCluster();
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(live);

        assertFalse(provisioner.rollbackUpdate(r), "management has no rollback here");
    }

    @Test
    void aRollbackOfAnUpdateOfAnAlreadyManagedClusterStillCompletes() {
        DbCluster managed = mock(DbCluster.class);
        when(managed.getMasterUserSecretArn()).thenReturn("arn:secret");
        String template = "{" + CLUSTER_BASE + ",\"ManageMasterUserPassword\":true}";
        StackResource r = updateClusterInPlace(managed, template,
                "{" + CLUSTER_BASE + ",\"ManageMasterUserPassword\":true,\"PreferredBackupWindow\":\"03:00-04:00\"}",
                "arn:secret");
        DbCluster live = new DbCluster();
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(live);

        assertTrue(provisioner.rollbackUpdate(r), "management did not change");
    }

    @Test
    void aPasswordSecretThatLostItsKeyDoesNotBlockAnUpdateToANewPassword() {
        SecretVersion version = mock(SecretVersion.class);
        when(version.getSecretString()).thenReturn("{\"other\":\"x\"}");
        when(secretsManagerService.getSecretValue(any(), any(), any(), any())).thenReturn(version);

        updateClusterInPlace(mock(DbCluster.class),
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"{{resolve:secretsmanager:old:SecretString:password}}\"}",
                "{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"rotated\"}");

        verify(rdsService).modifyDbCluster(eq("mycluster"), eq("rotated"), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void anUpdateThatFailsOnARoleAttachedByHandPutsTheSettingsBackAtOnce() {
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(mock(DbCluster.class));
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), anyBoolean(), any(), any(), any(), any(), any(), any()))
                .thenReturn(reconciled);
        when(rdsService.addRoleToDbCluster("us-east-1", "mycluster", "arn:role/a", null))
                .thenThrow(new AwsException("DBClusterRoleAlreadyExists", "attached", 400));

        StackResource r = provisioner.provision("Cluster", "AWS::RDS::DBCluster",
                props("{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"rotated\","
                        + "\"AssociatedRoles\":[{\"RoleArn\":\"arn:role/a\"}]}"),
                engine(), "us-east-1", "000000000000", "my-stack", "mycluster", Map.of(), event -> { },
                props("{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"declared\"}"), null, null, engine(),
                null);

        assertEquals("CREATE_FAILED", r.getStatus());
        verify(rdsService).modifyDbCluster(eq("mycluster"), eq("declared"), any(), any(), any(), any(), any());
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aFailedUpdateWhoseOwnRestoreFailsLeavesTheRecordForContinueUpdateRollback() {
        when(rdsService.getDbCluster("mycluster", "us-east-1")).thenReturn(mock(DbCluster.class));
        DbCluster reconciled = mock(DbCluster.class);
        when(reconciled.getDbClusterIdentifier()).thenReturn("mycluster");
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(reconciled);
        when(rdsService.modifyDbCluster(eq("mycluster"), any(), any(), any(), any(), any(), any()))
                .thenThrow(new AwsException("InvalidDBClusterStateFault", "busy", 400));
        when(rdsService.addRoleToDbCluster("us-east-1", "mycluster", "arn:role/a", null))
                .thenThrow(new AwsException("DBClusterRoleAlreadyExists", "attached", 400));

        StackResource attempted = provisioner.provision("Cluster", "AWS::RDS::DBCluster",
                props("{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"rotated\","
                        + "\"AssociatedRoles\":[{\"RoleArn\":\"arn:role/a\"}]}"),
                engine(), "us-east-1", "000000000000", "my-stack", "mycluster", Map.of(), event -> { },
                props("{" + CLUSTER_BASE + ",\"MasterUserPassword\":\"declared\"}"), null, null, engine(),
                null);

        assertTrue(attempted.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        StackResource previous = new StackResource();
        previous.setResourceType("AWS::RDS::DBCluster");
        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);
        assertEquals(attempted.getAttributes().get(IN_PLACE_ATTR), previous.getAttributes().get(IN_PLACE_ATTR));
        assertTrue(previous.getAttributes().get(IN_PLACE_ATTR).contains("\"declared\""));
    }

    @Test
    void aClusterRecordFromBeforeItsSettingsWereKeptRestoresOnlyTheGroups() {
        StackResource r = new StackResource();
        r.setLogicalId("Cluster");
        r.setResourceType("AWS::RDS::DBCluster");
        r.setPhysicalId("cluster");
        r.getAttributes().put(IN_PLACE_ATTR, "{\"region\":\"us-east-1\",\"cluster\":true,"
                + "\"otherChanges\":true,\"vpcSecurityGroups\":[\"sg-1\"]}");

        assertFalse(provisioner.rollbackUpdate(r), "the settings that record never held stay changed");

        verify(rdsService).setDbClusterRequestSettings("cluster", "us-east-1", List.of("sg-1"), null, null);
        verify(rdsService, never()).modifyDbCluster(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(rdsService, never()).setHttpEndpoint(any(), any(), anyBoolean());
    }

    @Test
    void droppedGroupsPutTheInstanceOnItsVpcsDefaultGroupAndARollbackPutsThemBack() {
        vpcDefaultGroups(List.of("sg-default"));

        StackResource r = updateFromFirstGroup(PLAIN);

        verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-default"));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-first"));
    }

    @Test
    void droppedGroupsTakeTheDefaultGroupOfTheVpcTheUpdateMovesTheInstanceTo() {
        when(rdsService.defaultVpcSecurityGroupIds(eq("us-east-1"), any(), eq("app-subnets")))
                .thenReturn(List.of("sg-app-default"));

        StackResource r = updateFromFirstGroup("{\"Engine\":\"postgres\",\"DBSubnetGroupName\":\"app-subnets\"}");

        verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-app-default"));
    }

    @Test
    void anUpdateWhoseGroupsDoNotFitTheVpcItLeavesTheInstanceInFailsBeforeAnythingChanges() {
        doThrow(new AwsException("InvalidParameterCombination",
                "The DB instance and EC2 security group are in different VPCs.", 400))
                .when(rdsService).requireVpcSecurityGroupsFit(eq("us-east-1"), any(), eq("app-subnets"),
                        eq(List.of("sg-second")));

        StackResource r = updateFromFirstGroup(MOVED_TO_SG_SECOND);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("different VPCs"), r.getStatusReason());
        assertInstanceUntouched();
    }

    @Test
    void aRollbackLeavesTheGroupsOfAnInstanceTheUpdateMovedToAnotherVpc() {
        // A rollback does not move the instance back, and the old VPC's groups cannot go on it there.
        StackResource r = updateFromFirstGroup(MOVED_TO_SG_SECOND, created -> {
            when(created.onFile().getVpcId()).thenReturn("vpc-default", "vpc-app");
            when(created.onFile().getDbSubnetGroupName()).thenReturn("default", "app-subnets");
        });

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-second"));
        assertFalse(provisioner.rollbackUpdate(r), "the move to another VPC has no rollback here");
        verify(rdsService, never()).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-first"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        PLAIN + " | " + PLAIN + " | sg-default",
        MEMBER + ",\"VPCSecurityGroups\":[\"sg-first\"]} | " + MEMBER + "} | sg-default",
        SG_FIRST + " | " + PLAIN + " |"
    })
    void theGroupsStayWhenTheTemplateNeverDeclaredThemAMemberDropsThemOrTheVpcHasNoDefault(
            String template, String updated, String defaultGroup) {
        // AWS's handler gives the VPC's default group only to a standalone instance whose previous
        // template declared groups, and only when there is such a group; a member's are its cluster's.
        vpcDefaultGroups(defaultGroup == null ? List.of() : List.of(defaultGroup));
        Created created = createInstance(template, "sg-manual");

        StackResource r = updateInstance(created, updated);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService, never()).setDbInstanceVpcSecurityGroups(any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        MEMBER + ",\"VPCSecurityGroups\":[\"sg-first\"]} | " + MEMBER + ",\"VPCSecurityGroups\":[\"sg-second\"]} | sg-first",
        MEMBER + "} | " + MEMBER + ",\"VPCSecurityGroups\":[\"sg-cluster\"]} | sg-first",
        MEMBER_ON_PARAMETER + " | " + MEMBER_ON_PARAMETER + " | sg-second"
    })
    void aClusterMemberWhoseTemplateChangesItsGroupsFailsBeforeAnythingChanges(String template, String updated,
                                                                              String groupNow) {
        // AWS's handler sends the change to ModifyDBInstance, and RDS refuses it for a member, even one
        // that names the groups the member already has, or changes them only through a parameter.
        StackResource r = updateThroughParameter(template, updated, "sg-first", groupNow, "sg-cluster").resource();

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("Modify vpc security group for the DB Cluster"), r.getStatusReason());
        assertInstanceUntouched();
    }

    @Test
    void aClusterMemberWhoseTemplateKeepsItsGroupsIsGivenThemAndNotRefused() {
        // A member a stack created before Floci applied VPCSecurityGroups has none of them on file, but
        // its template did not change them, so AWS's handler would send RDS nothing to refuse.
        String template = MEMBER + ",\"VPCSecurityGroups\":[\"sg-first\"]}";
        StackResource r = updateInstance(createInstance(template), template);

        assertEquals("CREATE_COMPLETE", r.getStatus(), r.getStatusReason());
        verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-first"));
    }

    @Test
    void aRollbackOfAnUpdateThatAlsoChangedOtherSettingsPutsTheGroupsBackButIsNotComplete() {
        // The instance reports IAM authentication off when the update starts and on once modified.
        StackResource r = updateFromFirstGroup("""
                {"Engine":"postgres","VPCSecurityGroups":["sg-second"],"EnableIAMDatabaseAuthentication":true}
                """, created -> when(created.onFile().isIamDatabaseAuthenticationEnabled()).thenReturn(false, true));

        assertFalse(provisioner.rollbackUpdate(r), "IAM authentication has no rollback here");
        verify(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-first"));
    }

    @Test
    void aRollbackThatFindsTheInstanceGoneFailsAndKeepsWhatItOwes() {
        StackResource r = updateFromFirstGroup(SG_SECOND);
        doThrow(new AwsException("DBInstanceNotFound", "DB instance not found.", 404))
                .when(rdsService).setDbInstanceVpcSecurityGroups("us-east-1", r.getPhysicalId(), List.of("sg-first"));

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("DBInstanceNotFound", failure.getErrorCode());
        assertTrue(r.getAttributes().containsKey(IN_PLACE_ATTR), "a retried rollback tries again");
    }

    @Test
    void aCommittedInPlaceUpdateDropsWhatARollbackWouldHavePutBack() {
        // An in-place update owes no cleanup, so the engine calls completeUpdate and not clearUpdate;
        // a record left here would be put back by the rollback of the next update.
        StackResource r = updateFromFirstGroup(SG_SECOND);
        assertTrue(r.getAttributes().containsKey("__FlociAssociatedRolesPrior"));

        assertFalse(provisioner.completeUpdate(r).applicable());

        assertFalse(r.getAttributes().containsKey("__FlociAssociatedRolesPrior"));
        assertFalse(r.getAttributes().containsKey(ENCRYPTION_ATTR + "Prior"));
        assertFalse(r.getAttributes().containsKey(IN_PLACE_ATTR));
    }

    @Test
    void aRollbackPutsBackTheRolesRecordTheUpdateFoundAndNotOneAnOlderFlociLeftBehind() {
        // Before completeUpdate dropped it, a committed in-place update left the roles record it
        // overwrote on the resource, and a stack can still carry one from then. The update found one
        // record, writes another, and the rollback has to put back the one it found.
        String found = "[{\"RoleArn\":\"arn:aws:iam::000000000000:role/declared\"}]";
        StackResource r = updateFromFirstGroup(SG_SECOND, created -> created.resource().getAttributes().putAll(Map.of(
                "__FlociAssociatedRoles", found,
                "__FlociAssociatedRolesPrior", "[{\"RoleArn\":\"arn:aws:iam::000000000000:role/old\"}]")));
        assertEquals("[]", r.getAttributes().get("__FlociAssociatedRoles"));

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(found, r.getAttributes().get("__FlociAssociatedRoles"));
    }

    @Test
    void aStorageEncryptedChangeCreatesTheReplacementAndDeletesTheOldInstanceOnlyOnCommit() {
        // Dropping StorageEncrypted: true is the change to an unencrypted instance, which AWS can
        // only make by creating another one.
        Created replaced = replaceEncryptedInstance();

        String replacement = replaced.resource().getPhysicalId();
        assertEquals(new CreateRequest(replacement, List.of(), DbInstanceSettings.defaults()),
                replaced.requests().get(1));
        assertInstanceUntouched();
        verify(rdsService, never()).deleteDbInstance(any(), any());
        verify(rdsService, never()).deleteDbInstance(any());
        assertEquals(replaced.id(), provisioner.updateCleanupPhysicalId(replaced.resource()));

        assertTrue(provisioner.completeUpdate(replaced.resource()).complete());

        verify(rdsService).deleteDbInstance(replaced.id(), "us-east-1");
        assertEquals("false", replaced.resource().getAttributes().get(ENCRYPTION_ATTR));
    }

    @Test
    void aRolledBackReplacementIsDeletedAndTheRecordFollowsTheOldInstanceBack() {
        Created replaced = replaceEncryptedInstance();
        String replacement = replaced.resource().getPhysicalId();

        assertTrue(provisioner.rollbackUpdate(replaced.resource()));

        assertEquals(replaced.id(), replaced.resource().getPhysicalId());
        verify(rdsService).deleteDbInstance(replacement, "us-east-1");
        verify(rdsService, never()).deleteDbInstance(replaced.id(), "us-east-1");
        assertEquals("true", replaced.resource().getAttributes().get(ENCRYPTION_ATTR));
    }

    @Test
    void aReplacementWhoseDeleteFailsStillLeavesTheRecordWithTheOldInstance() {
        // The resource names the old instance again before the delete is tried, so a rollback the
        // stack later skips, rather than retries, must not leave the replacement's record behind.
        Created replaced = replaceEncryptedInstance();
        doThrow(new AwsException("InvalidDBInstanceState", "DB instance is busy.", 400))
                .when(rdsService).deleteDbInstance(replaced.resource().getPhysicalId(), "us-east-1");

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(replaced.resource()));

        assertEquals(replaced.id(), replaced.resource().getPhysicalId());
        assertEquals("true", replaced.resource().getAttributes().get(ENCRYPTION_ATTR));
    }

    @Test
    void aCustomNamedInstanceRefusesAStorageEncryptedChange() {
        Created created = createInstance("{\"DBInstanceIdentifier\":\"mydb\",\"Engine\":\"postgres\"}");

        StackResource r = updateInstance(created, """
                {"DBInstanceIdentifier":"mydb","Engine":"postgres","StorageEncrypted":true}
                """);

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains(
                "custom-named resource requires replacing. Rename mydb and update the stack again."));
        assertEquals(1, created.requests().size());
        assertEquals(0, modifyCalls());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        ENCRYPTED + " | " + ENCRYPTED + " | true | false",
        ENCRYPTED + " | " + PLAIN + " | true | true",
        ENCRYPTED_BY_PARAMETER + " | " + ENCRYPTED_BY_PARAMETER + " | false | true"
    })
    void anInstanceFromBeforeStorageEncryptedWasRecordedIsComparedWithThePreviousTemplate(
            String template, String updated, String encryptedNow, boolean replaced) {
        // Its template said true, but nothing records that, so the update reads the previous template,
        // resolved with the parameters it was deployed with: keeping true keeps the instance, dropping
        // it, or turning the parameter it reads to false, replaces the instance.
        Created result = updateThroughParameter(template, updated, "true", encryptedNow,
                created -> created.resource().getAttributes().remove(ENCRYPTION_ATTR));

        assertEquals(replaced, !result.id().equals(result.resource().getPhysicalId()));
        assertEquals(String.valueOf(!replaced), result.resource().getAttributes().get(ENCRYPTION_ATTR));
    }

    @Test
    void deleteDelegatesToRdsServiceForEachRdsType() {
        // Stack deletion tears down RDS resources via the physical id set at provision time.
        provisioner.delete("AWS::RDS::DBInstance", "mydb", "us-east-1");
        verify(rdsService).deleteDbInstance("mydb", "us-east-1");

        provisioner.delete("AWS::RDS::DBCluster", "mycluster", "us-east-1");
        verify(rdsService).deleteDbCluster("mycluster", "us-east-1");

        provisioner.delete("AWS::RDS::DBSubnetGroup", "my-subnet-group", "us-east-1");
        verify(rdsService).deleteDbSubnetGroup("my-subnet-group", "us-east-1");

        provisioner.delete("AWS::RDS::DBParameterGroup", "my-pg", "us-east-1");
        verify(rdsService).deleteDbParameterGroup("my-pg", "us-east-1");

        provisioner.delete("AWS::RDS::DBClusterParameterGroup", "my-cpg", "us-east-1");
        verify(rdsService).deleteDbClusterParameterGroup("my-cpg", "us-east-1");

        provisioner.delete("AWS::RDS::DBProxy", "app-proxy", "us-east-1");
        verify(rdsService).deleteDbProxy("app-proxy", "us-east-1");

        provisioner.delete("AWS::RDS::DBProxyTargetGroup",
                "arn:aws:rds:us-east-1:000000000000:target-group:prx-tg-abc", "us-east-1");
        verify(rdsService).clearDbProxyTargetGroupByArn(
                "arn:aws:rds:us-east-1:000000000000:target-group:prx-tg-abc", "us-east-1");
    }

    @Test
    void targetGroupDeleteIsIdempotentWhenProxyDeletionAlreadyRemovedIt() {
        String targetGroupArn =
                "arn:aws:rds:us-east-1:000000000000:target-group:prx-tg-already-gone";
        Mockito.doThrow(new AwsException("DBProxyTargetGroupNotFoundFault",
                "target group not found", 404))
                .when(rdsService).clearDbProxyTargetGroupByArn(targetGroupArn, "us-east-1");

        assertDoesNotThrow(() -> provisioner.delete(
                "AWS::RDS::DBProxyTargetGroup", targetGroupArn, "us-east-1"));
        verify(rdsService).clearDbProxyTargetGroupByArn(targetGroupArn, "us-east-1");
    }

    @Test
    void provisionsDbProxyFromCrossStackSplitSubnetImport() {
        importResolver = name -> "VpcSubnets".equals(name) ? "subnet-a,subnet-b" : null;
        DbProxy proxy = mock(DbProxy.class);
        when(proxy.getDbProxyName()).thenReturn("my-proxy");
        when(proxy.getDbProxyArn()).thenReturn("arn:aws:rds:us-east-1:000000000000:db-proxy:my-proxy");
        when(rdsService.createDbProxy(any(), any(), anyBoolean(), anyBoolean(), any(), any(),
                anyList(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(), any(), any()))
                .thenReturn(proxy);

        provision("Proxy", "AWS::RDS::DBProxy", """
                {"DBProxyName":"my-proxy","EngineFamily":"POSTGRESQL",
                 "RoleArn":"arn:aws:iam::000000000000:role/proxy",
                 "Auth":[{"AuthScheme":"SECRETS","SecretArn":"arn:aws:secretsmanager:us-east-1:000000000000:secret:db"}],
                 "VpcSubnetIds":{"Fn::Split":[",",{"Fn::ImportValue":"VpcSubnets"}]}}
                """);

        ArgumentCaptor<List<String>> subnets = ArgumentCaptor.forClass(List.class);
        verify(rdsService).createDbProxy(eq("my-proxy"), eq("POSTGRESQL"), anyBoolean(), anyBoolean(),
                any(), any(), subnets.capture(), anyList(), anyList(), anyInt(), anyBoolean(), anyMap(), any(),
                isNull(), isNull());
        assertEquals(List.of("subnet-a", "subnet-b"), subnets.getValue());
    }
}
