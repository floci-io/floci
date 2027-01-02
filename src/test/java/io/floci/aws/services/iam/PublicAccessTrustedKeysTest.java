package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.PublicAccessTrustedKeys.BlockPublicAccessSetting;
import io.floci.aws.services.iam.PublicAccessTrustedKeys.TrustedKey;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The trusted condition keys of each service, as the vendored table generated from the block public access pages and
 * what AWS was measured to accept gives them.
 */
class PublicAccessTrustedKeysTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void s3TrustsTheKeysItsPageAndTheIamUserGuideName() {
        assertEquals(Set.of("aws:PrincipalArn", "aws:PrincipalAccount", "aws:PrincipalOrgID", "aws:SourceArn",
                "aws:SourceVpc", "aws:SourceVpce", "aws:SourceOwner", "aws:SourceAccount", "aws:userid", "aws:SourceIp",
                "s3:DataAccessPointArn", "s3:DataAccessPointAccount"), PublicAccessTrustedKeys.of("s3").keySet());
    }

    @Test
    void aKeyCarriesTheDataTypeAwsGivesIt() {
        Map<String, TrustedKey> lambda = PublicAccessTrustedKeys.of("lambda");
        assertTrue(lambda.get("lambda:SourceFunctionArn").holdsArn());
        assertTrue(lambda.get("aws:PrincipalIsAWSService").holdsBoolean());
        assertFalse(lambda.get("aws:PrincipalAccount").holdsArn());
        assertTrue(PublicAccessTrustedKeys.of("dsql").get("aws:SourceIp").holdsIpAddress());
        assertEquals("", PublicAccessTrustedKeys.of("s3").get("aws:SourceOwner").type());
    }

    @Test
    void onlyTheKeysAPageOrAMeasurementAllowsMayHoldAWildcardWithAFixedAccount() {
        Map<String, TrustedKey> s3 = PublicAccessTrustedKeys.of("s3");
        assertTrue(s3.get("s3:DataAccessPointArn").fixedAccount());
        assertTrue(s3.get("aws:PrincipalArn").fixedAccount());
        assertFalse(s3.get("aws:SourceArn").fixedAccount());
    }

    @Test
    void dsqlTrustsWhatItWasMeasuredToAcceptBeyondItsPage() {
        Map<String, TrustedKey> dsql = PublicAccessTrustedKeys.ofAnyCase("dsql");
        assertEquals(20, dsql.size());
        assertTrue(dsql.containsKey("aws:sourcevpcarn"));
        assertTrue(dsql.containsKey("aws:vpceorgpaths"));
        assertFalse(dsql.containsKey("aws:sourceowner"));
    }

    @Test
    void anS3AccessPointPolicyReadsAKeyNamingASetOfAccessPointsWithoutItsFixedAccountAllowance() {
        Map<String, TrustedKey> accessPoint = PublicAccessTrustedKeys.ofAccessPointPolicyAnyCase("s3");
        assertEquals(PublicAccessTrustedKeys.ofAnyCase("s3").keySet(), accessPoint.keySet());
        assertFalse(accessPoint.get("s3:dataaccesspointarn").fixedAccount());
        assertTrue(accessPoint.get("s3:dataaccesspointarn").holdsArn());
        assertTrue(accessPoint.get("aws:principalarn").fixedAccount());
        assertEquals(Set.of("VPC"), PublicAccessTrustedKeys.accessPointPoliciesOf("s3").nonPublicNetworkOrigins());
    }

    @Test
    void aServiceWhosePageListsNoAccessPointExceptionReadsAnAccessPointPolicyAsItsOthers() {
        assertEquals(Set.of(), PublicAccessTrustedKeys.accessPointPoliciesOf("lambda").nonPublicNetworkOrigins());
        assertEquals(PublicAccessTrustedKeys.ofAnyCase("lambda"),
                PublicAccessTrustedKeys.ofAccessPointPolicyAnyCase("lambda"));
    }

    @Test
    void anAccessPointPolicyKeyTheServiceDoesNotTrustIsABuildDefect() {
        assertThrows(IllegalStateException.class, () -> new PublicAccessTrustedKeys(MAPPER.readTree("""
                {"services":{"s3":{"aws:SourceArn":{}}},
                 "accessPointPolicies":{"s3":{"publicSetKeys":["s3:DataAccessPointArn"]}}}""")));
    }

    /**
     * The calls each S3 setting refuses, from botocore's documentation of the settings, the user guide's settings table
     * and AWS's emulator, each with the ways it is refused, and the predefined groups making an ACL public.
     */
    @Test
    void s3sSettingsRefuseTheCallsItsSourcesName() {
        Map<String, BlockPublicAccessSetting> settings = new LinkedHashMap<>();
        PublicAccessTrustedKeys.blockPublicAccessOf("s3").forEach(setting -> settings.put(setting.name(), setting));

        assertEquals(Set.of("BlockPublicAcls", "BlockPublicPolicy"), settings.keySet());
        BlockPublicAccessSetting acls = settings.get("BlockPublicAcls");
        assertTrue(acls.passthrough());
        assertEquals(Set.of("CopyObject", "CreateBucket", "CreateMultipartUpload", "PutBucketAcl", "PutObject",
                "PutObjectAcl"), acls.refuses().keySet());
        assertTrue(acls.refusesIn("PutObject", PublicAccessTrustedKeys.ON_THE_RESOURCE));
        assertEquals(Map.of("CreateMultipartUpload",
                "public ACLs are prevented by the BlockPublicAcls setting in S3 Block Public Access."), acls.messages());
        BlockPublicAccessSetting policy = settings.get("BlockPublicPolicy");
        assertEquals(Map.of(), policy.messages());
        assertFalse(policy.passthrough());
        assertTrue(policy.refusesIn("PutAccessPointPolicy", "for all of the bucket's same-account access points"));
        assertFalse(policy.refusesIn("PutBucketPolicy", "for all of the bucket's same-account access points"));
        assertEquals(Set.of("GetBucketAcl", "GetObjectAcl"),
                PublicAccessTrustedKeys.effectivePermissionsOf("s3").get("IgnorePublicAcls"));
        assertEquals(Set.of("http://acs.amazonaws.com/groups/global/AllUsers",
                "http://acs.amazonaws.com/groups/global/AuthenticatedUsers"),
                PublicAccessTrustedKeys.publicAclGranteesOf("s3"));
    }

    @Test
    void aCallTheTableSaysIsRefusedInNoWayIsABuildDefect() {
        assertThrows(IllegalStateException.class, () -> new PublicAccessTrustedKeys(MAPPER.readTree("""
                {"services":{"s3":{"aws:SourceArn":{}}},
                 "blockPublicAccess":{"s3":{"settings":{"BlockPublicPolicy":{"passthrough":false,
                   "refuses":{"PutBucketPolicy":[]}}}}}}""")));
    }

    @Test
    void aMessageForACallTheSettingDoesNotRefuseIsABuildDefect() {
        String table = """
                {"services":{"s3":{"aws:SourceArn":{}}},
                 "blockPublicAccess":{"s3":{"settings":{"BlockPublicAcls":{"passthrough":false,
                   "refuses":{"PutObject":[{}]},"messages":{"%s":"public ACLs are prevented"}}}}}}""";
        assertDoesNotThrow(() -> new PublicAccessTrustedKeys(MAPPER.readTree(table.formatted("PutObject"))));
        assertThrows(IllegalStateException.class,
                () -> new PublicAccessTrustedKeys(MAPPER.readTree(table.formatted("CopyObject"))));
    }

    @Test
    void aServiceTheTableDoesNotListIsABuildDefect() {
        assertThrows(IllegalStateException.class, () -> PublicAccessTrustedKeys.of("sqs"));
    }

    @Test
    void aTableWithoutServicesOrKeysIsABuildDefect() {
        assertThrows(IllegalStateException.class, () -> new PublicAccessTrustedKeys(MAPPER.readTree("{}")));
        assertThrows(IllegalStateException.class,
                () -> new PublicAccessTrustedKeys(MAPPER.readTree("{\"services\":{\"s3\":{}}}")));
    }
}
