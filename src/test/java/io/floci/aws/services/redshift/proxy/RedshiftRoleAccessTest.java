package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.PrincipalOrganization;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RedshiftRoleAccessTest {

    @Test
    void s3ResourcesInheritTheRoleArnPartition() {
        String roleArn = "arn:aws-cn:iam::111111111111:role/spectrum-role";

        assertEquals("arn:aws-cn:s3:::bucket", RedshiftRoleAccess.bucketArn(roleArn, "bucket"));
        assertEquals("arn:aws-cn:s3:::bucket/key", RedshiftRoleAccess.objectArn(roleArn, "bucket", "key"));
    }

    @Test
    void authorizeRoleActionThrowsWhenEnforcedPolicyDeniesTheAction() {
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(true);
        IamService iamService = iamMock();
        String roleArn = "arn:aws:iam::111111111111:role/spectrum-role";
        // An empty identity-policy list simulates a role with no attached grants, so
        // simulatePrincipalPolicy never finds an Allow for any action.
        when(iamService.resolvePrincipalContext(roleArn)).thenReturn(CallerContext.of(List.of()));

        S3CopySimulator.S3TransferException exception = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.authorizeRoleAction(s3, iamService, roleArn, "s3:GetObject",
                        "arn:aws:s3:::bucket/key"));

        assertThat(exception.sqlState(), equalTo("42501"));
        assertThat(exception.getMessage(), containsString("S3 access denied"));
    }

    private static final String ACCOUNT = "111111111111";
    private static final String ROLE_ARN = "arn:aws:iam::111111111111:role/spectrum-role";
    private static final String TRUST_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"redshift.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";
    private static final String EC2_TRUST_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";

    private static IamService iamServiceWithRole(String trustPolicy) {
        return iamServiceWithRole(trustPolicy, ROLE_ARN);
    }

    /** IAM holding {@code spectrum-role} under {@code heldArn}. */
    private static IamService iamServiceWithRole(String trustPolicy, String heldArn) {
        IamService iamService = iamMock();
        IamRole role = mock(IamRole.class);
        when(role.getArn()).thenReturn(heldArn);
        when(role.getAssumeRolePolicyDocument()).thenReturn(trustPolicy);
        when(iamService.findRole(ACCOUNT, "spectrum-role")).thenReturn(Optional.of(role));
        return iamService;
    }

    private static void assertRefused(String message, String iamRoleArn, IamService iamService,
                                      String clusterAccount, List<String> associated) {
        S3CopySimulator.S3TransferException exception = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.resolveRoleSession(iamRoleArn, iamService, clusterAccount, associated));
        assertThat(exception.sqlState(), equalTo("42501"));
        assertThat(exception.getMessage(), containsString(message));
    }

    @Test
    void resolveRoleSessionRefusesMalformedNonRoleAndCrossAccountArns() {
        IamService iamService = iamServiceWithRole(TRUST_POLICY);

        assertRefused("malformed ARN", "not-an-arn", iamService, ACCOUNT, List.of());
        assertRefused("not an IAM role ARN", "arn:aws:iam::111111111111:user/someone", iamService, ACCOUNT, List.of());
        assertRefused("cross-account", ROLE_ARN, iamService, "222222222222", List.of(ROLE_ARN));
    }

    @Test
    void resolveRoleSessionRefusesARoleTheClusterDoesNotHaveOrThatDoesNotExist() {
        assertRefused("not associated", ROLE_ARN, iamServiceWithRole(TRUST_POLICY), ACCOUNT, List.of());

        IamService missing = iamMock();
        when(missing.findRole(ACCOUNT, "spectrum-role")).thenReturn(Optional.empty());
        assertRefused("does not exist", ROLE_ARN, missing, ACCOUNT, List.of(ROLE_ARN));
    }

    @Test
    void resolveRoleSessionTakesTheRoleOnlyUnderTheArnIamHoldsItUnder() {
        String held = "arn:aws:iam::111111111111:role/app/spectrum-role";
        String otherPath = "arn:aws:iam::111111111111:role/sandbox/spectrum-role";
        IamService iamService = iamServiceWithRole(TRUST_POLICY, held);

        assertRefused("does not exist", otherPath, iamService, ACCOUNT, List.of(otherPath));
        assertRefused("does not exist", ROLE_ARN, iamService, ACCOUNT, List.of(ROLE_ARN));
        RedshiftRoleAccess.RoleSession session =
                RedshiftRoleAccess.resolveRoleSession(held, iamService, ACCOUNT, List.of(held));
        verify(iamService).registerSessionForAccount(eq(ACCOUNT), eq(session.accessKeyId()), anyString(),
                eq(session.sessionToken()), eq(held), any(Instant.class), isNull());
    }

    @Test
    void findRoleLooksUpTheRoleHonouringItsPath() {
        String held = "arn:aws:iam::111111111111:role/app/spectrum-role";
        String otherPath = "arn:aws:iam::111111111111:role/sandbox/spectrum-role";
        IamService iamService = iamServiceWithRole(TRUST_POLICY, held);

        assertTrue(RedshiftRoleAccess.findRole(held, iamService).isPresent());
        assertTrue(RedshiftRoleAccess.findRole(otherPath, iamService).isEmpty());
        assertTrue(RedshiftRoleAccess.findRole(ROLE_ARN, iamService).isEmpty());
        assertTrue(RedshiftRoleAccess.findRole("not-an-arn", iamService).isEmpty());
        assertTrue(RedshiftRoleAccess.findRole("arn:aws:iam::111111111111:user/someone", iamService).isEmpty());
        assertTrue(RedshiftRoleAccess.findRole(null, iamService).isEmpty());

        assertTrue(RedshiftRoleAccess.roleExists(held, iamService));
        assertFalse(RedshiftRoleAccess.roleExists(otherPath, iamService));
        assertFalse(RedshiftRoleAccess.roleExists(ROLE_ARN, iamService));
        assertFalse(RedshiftRoleAccess.roleExists("not-an-arn", iamService));
        assertFalse(RedshiftRoleAccess.roleExists(null, iamService));
    }

    @Test
    void resolveRoleSessionRefusesARoleWhoseTrustPolicyExcludesRedshift() {
        assertRefused("trust policy", ROLE_ARN, iamServiceWithRole(EC2_TRUST_POLICY), ACCOUNT, List.of(ROLE_ARN));
    }

    @Test
    void aTrustPolicyNamingDatabaseUsersTrustsThoseUsersAlone() {
        String trust = redshiftTrust("redshift.amazonaws.com", """
                {"StringEquals": {"sts:ExternalId": [
                  "arn:aws:redshift:us-west-2:%1$s:dbuser:my-cluster/user1",
                  "arn:aws:redshift:us-west-2:%1$s:dbuser:my-cluster/user2"]}}""".formatted(ACCOUNT));

        assertAssumed(trust, CLUSTER_ARN, "user2");
        assertNotTrusted(trust, CLUSTER_ARN, "user3");
        assertNotTrusted(trust, CLUSTER_ARN.replace("my-cluster", "other"), "user1");
        assertNotTrusted(trust, CLUSTER_ARN, null);
    }

    @Test
    void aTrustPolicyNamingRegionsTrustsClustersOfThoseRegionsAlone() {
        String trust = redshiftTrust("redshift.us-west-2.amazonaws.com", ANY);

        assertAssumed(trust, CLUSTER_ARN, "user1");
        assertNotTrusted(trust, CLUSTER_ARN.replace("us-west-2", "us-east-1"), "user1");
    }

    @Test
    void aTrustPolicyNamingRegionsTrustsWorkgroupsOfThoseRegionsAlone() {
        String trust = redshiftTrust("redshift.us-west-2.amazonaws.com", ANY);

        assertAssumed(trust, WORKGROUP_ARN, "admin");
        assertNotTrusted(trust, WORKGROUP_ARN.replace("us-west-2", "us-east-1"), "admin");
    }

    @Test
    void aTrustPolicyNamingTheClusterAsTheSourceTrustsThatClusterAlone() {
        String trust = redshiftTrust("redshift.amazonaws.com", """
                {"ArnLike": {"aws:SourceArn": "%s"}, "StringEquals": {"aws:SourceAccount": "%s"}}"""
                .formatted(CLUSTER_ARN, ACCOUNT));

        assertAssumed(trust, CLUSTER_ARN, "user1");
        assertNotTrusted(trust, CLUSTER_ARN + "-2", "user1");
    }

    @Test
    void aRoleForServerlessTrustsAWorkgroupAndNoCluster() {
        String trust = redshiftTrust("redshift-serverless.amazonaws.com", ANY);

        assertAssumed(trust, WORKGROUP_ARN, "admin");
        assertAssumed(redshiftTrust("redshift.amazonaws.com", ANY), WORKGROUP_ARN, "admin");
        assertNotTrusted(trust, CLUSTER_ARN, "admin");
    }

    private static final String CLUSTER_ARN = "arn:aws:redshift:us-west-2:" + ACCOUNT + ":cluster:my-cluster";
    private static final String ANY = """
            {"StringEquals": {"aws:SourceAccount": "%s"}}""".formatted(ACCOUNT);
    private static final String WORKGROUP_ARN = "arn:aws:redshift-serverless:us-west-2:" + ACCOUNT + ":workgroup/w-1";

    private static String redshiftTrust(String principal, String condition) {
        return """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"Service": "%s"},
                  "Action": "sts:AssumeRole", "Condition": %s}]}""".formatted(principal, condition);
    }

    private static RedshiftRoleAccess.RoleSession assume(String trust, String resourceArn, String user) {
        return RedshiftRoleAccess.resolveRoleSession(ROLE_ARN, iamServiceWithRole(trust),
                new RedshiftRoleCaller(ACCOUNT, List.of(ROLE_ARN), resourceArn, user));
    }

    private static void assertAssumed(String trust, String resourceArn, String user) {
        assertEquals(ROLE_ARN, assume(trust, resourceArn, user).terminalRoleArn());
    }

    private static void assertNotTrusted(String trust, String resourceArn, String user) {
        S3CopySimulator.S3TransferException refused = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> assume(trust, resourceArn, user));
        assertTrue(refused.getMessage().contains("trust policy"), refused.getMessage());
    }

    @Test
    void resolveRoleSessionMintsASessionThatExpiresAfterTheRequestedTtl() {
        IamService iamService = iamServiceWithRole(TRUST_POLICY);
        Instant before = Instant.now();

        RedshiftRoleAccess.RoleSession session = RedshiftRoleAccess.resolveRoleSession(
                ROLE_ARN, iamService, new RedshiftRoleCaller(ACCOUNT, List.of(ROLE_ARN)), RedshiftRoleAccess.STREAMING_ROLE_SESSION_TTL);

        ArgumentCaptor<Instant> expiry = ArgumentCaptor.forClass(Instant.class);
        verify(iamService).registerSessionForAccount(eq(ACCOUNT), eq(session.accessKeyId()), anyString(),
                eq(session.sessionToken()), eq(ROLE_ARN), expiry.capture(), isNull());
        assertThat(expiry.getValue().isAfter(before.plus(Duration.ofMinutes(29))), equalTo(true));
        assertThat(expiry.getValue().isBefore(before.plus(Duration.ofMinutes(31))), equalTo(true));
    }

    @Test
    void resolveRoleSessionIncludesSecretAccessKeyMatchingIamSession() {
        IamService iamService = iamServiceWithRole(TRUST_POLICY);

        RedshiftRoleAccess.RoleSession session = RedshiftRoleAccess.resolveRoleSession(
                ROLE_ARN, iamService, ACCOUNT, List.of(ROLE_ARN));

        assertNotNull(session.secretAccessKey());
        assertThat(session.secretAccessKey().length(), equalTo(40));
        verify(iamService).registerSessionForAccount(eq(ACCOUNT), eq(session.accessKeyId()),
                eq(session.secretAccessKey()), eq(session.sessionToken()), eq(ROLE_ARN), any(), isNull());
    }

    @Test
    void authorizeRoleActionTakesAGrantTheBucketOwnersPolicyMakesToTheRole() {
        // Within one account a bucket policy grants on its own, as the identity policies do; another account's bucket
        // policy does not, the role's own policies having to allow the call there.
        String roleArn = "arn:aws:iam::111111111111:role/spectrum-role";
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(true);
        when(s3.policyOfBucketOwnedBy("bucket", "111111111111")).thenReturn(Optional.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                 "Action":"s3:GetObject","Resource":"arn:aws:s3:::bucket/*"}]}""".formatted(roleArn)));
        IamService iamService = iamMock();
        when(iamService.resolvePrincipalContext(roleArn)).thenReturn(CallerContext.of(List.of()));

        RedshiftRoleAccess.authorizeRoleAction(s3, iamService, roleArn, "s3:GetObject", "arn:aws:s3:::bucket/key");
        assertThrows(S3CopySimulator.S3TransferException.class, () -> RedshiftRoleAccess.authorizeRoleAction(s3,
                iamService, roleArn, "s3:GetObject", "arn:aws:s3:::elsewhere/key"));
    }

    @Test
    void authorizeRoleActionEvaluatesTheBucketPolicyWithTheKeysS3Offers() {
        // A deny of any request outside the bucket owner's account, as data perimeters write it: the request names the
        // owner's account as S3 does, so the deny does not refuse a grant within it.
        String roleArn = "arn:aws:iam::111111111111:role/spectrum-role";
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(true);
        when(s3.policyOfBucketOwnedBy("bucket", "111111111111")).thenReturn(Optional.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                 "Action":"s3:GetObject","Resource":"arn:aws:s3:::bucket/*"},
                 {"Effect":"Deny","Principal":"*","Action":"s3:*","Resource":"arn:aws:s3:::bucket/*",
                  "Condition":{"StringNotEquals":{"aws:ResourceAccount":"111111111111"}}}]}""".formatted(roleArn)));
        IamService iamService = iamMock();
        when(iamService.resolvePrincipalContext(roleArn)).thenReturn(CallerContext.of(List.of()));

        assertThrows(S3CopySimulator.S3TransferException.class, () -> RedshiftRoleAccess.authorizeRoleAction(s3,
                iamService, roleArn, "s3:GetObject", "arn:aws:s3:::bucket/key"));
        when(s3.principalRequestContext("s3:GetObject", "arn:aws:s3:::bucket/key"))
                .thenReturn(Map.of("aws:ResourceAccount", List.of("111111111111")));
        RedshiftRoleAccess.authorizeRoleAction(s3, iamService, roleArn, "s3:GetObject", "arn:aws:s3:::bucket/key");
    }

    @Test
    void authorizeRoleActionAllowsWhatTheIdentityPolicyGrants() {
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(true);
        IamService iamService = iamMock();
        when(iamService.resolvePrincipalContext(ROLE_ARN)).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"}]}""")));

        RedshiftRoleAccess.authorizeRoleAction(s3, iamService, ROLE_ARN, "s3:GetObject", "arn:aws:s3:::bucket/key");
    }

    @Test
    void authorizeRoleListHonoursAnS3PrefixCondition() {
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(true);
        IamService iamService = iamMock();
        when(iamService.resolvePrincipalContext(ROLE_ARN)).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:ListBucket",
                 "Resource":"arn:aws:s3:::bucket","Condition":{"StringLike":{"s3:prefix":["events/*"]}}}]}""")));
        RedshiftRoleAccess.RoleSession session = new RedshiftRoleAccess.RoleSession("ASIAX", "secret", "token");

        RedshiftRoleAccess.authorizeRoleList(s3, iamService, session, ROLE_ARN, "bucket", "events/");
        S3CopySimulator.S3TransferException denied = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.authorizeRoleList(s3, iamService, session, ROLE_ARN, "bucket", "other/"));

        assertThat(denied.sqlState(), equalTo("42501"));
    }

    @Test
    void aMissingBucketIsNotReportedAsAccessDenied() {
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(false);
        IamService iamService = iamMock();
        RedshiftRoleAccess.RoleSession session = new RedshiftRoleAccess.RoleSession("ASIAX", "secret", "token");
        doThrow(new AwsException("NoSuchBucket", "The specified bucket does not exist", 404)).when(s3)
                .authorizeSignedListBucket("ASIAX", "token", "bucket", "");

        S3CopySimulator.S3TransferException missing = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.authorizeRoleList(s3, iamService, session, ROLE_ARN, "bucket", ""));

        assertThat(missing.sqlState(), equalTo("XX000"));
        assertThat(missing.getMessage(), containsString("does not exist"));
    }

    @Test
    void aBucketPolicyDenyIsReportedAsAccessDeniedForListAndRead() {
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(false);
        IamService iamService = iamMock();
        RedshiftRoleAccess.RoleSession session = new RedshiftRoleAccess.RoleSession("ASIAX", "secret", "token");
        doThrow(new AwsException("AccessDenied", "Access Denied", 403)).when(s3)
                .authorizeSignedListBucket("ASIAX", "token", "bucket", "");
        doThrow(new AwsException("AccessDenied", "Access Denied", 403)).when(s3)
                .authorizeSignedGetObject("ASIAX", "token", "bucket", "key");

        S3CopySimulator.S3TransferException list = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.authorizeRoleList(s3, iamService, session, ROLE_ARN, "bucket", ""));
        S3CopySimulator.S3TransferException read = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.authorizeRoleRead(s3, iamService, session, ROLE_ARN, "bucket", "key"));

        assertThat(list.sqlState(), equalTo("42501"));
        assertThat(read.sqlState(), equalTo("42501"));
        assertThat(read.getMessage(), containsString("s3://bucket/key"));
    }

    @Test
    void authorizeRoleActionSkipsCheckWhenEnforcementDisabled() {
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(false);
        IamService iamService = iamMock();

        RedshiftRoleAccess.authorizeRoleAction(s3, iamService, "arn:aws:iam::111111111111:role/x",
                "s3:GetObject", "arn:aws:s3:::bucket/key");

        // No exception, and resolvePrincipalContext is never consulted when enforcement is off.
        verifyNoInteractions(iamService);
    }

    @Test
    void authorizeRoleActionSuppliesPrincipalArnToOrganizationPolicies() {
        authorizeRoleWithOrganizationPolicy(ROLE_ARN);
    }

    @Test
    void authorizeRoleActionDeniesWhenPrincipalArnDoesNotMatchApprovedRoleInOrganizationPolicy() {
        String otherRole = "arn:aws:iam::111111111111:role/other-role";
        S3CopySimulator.S3TransferException exception = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> authorizeRoleWithOrganizationPolicy(otherRole));

        assertThat(exception.sqlState(), equalTo("42501"));
        assertThat(exception.getMessage(), containsString("S3 access denied"));
    }

    private void authorizeRoleWithOrganizationPolicy(String roleArn) {
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(true);
        IamService iamService = iamMock();
        when(iamService.resolvePrincipalContext(roleArn)).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"}]}""")));
        when(iamService.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of("""
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Action":"*","Resource":"*"},
                 {"Effect":"Deny","Action":"s3:GetObject","Resource":"*",
                  "Condition":{"ArnNotLike":{"aws:PrincipalArn":"%s"}}}]}""".formatted(ROLE_ARN))));

        RedshiftRoleAccess.authorizeRoleAction(s3, iamService, roleArn, "s3:GetObject", "arn:aws:s3:::bucket/key");
    }

    private static final String ACCOUNT_B = "222222222222";
    private static final String ACCOUNT_C = "333333333333";
    private static final String ROLE_B_ARN = "arn:aws:iam::222222222222:role/data/role-b";
    private static final String ROLE_C_ARN = "arn:aws:iam::333333333333:role/role-c";
    private static final String NO_IDENTITY_ALLOW = "no identity-based policy allows the sts:AssumeRole action";

    private static IamRole mockRole(String arn, String trustPolicy) {
        IamRole role = new IamRole();
        role.setArn(arn);
        role.setAssumeRolePolicyDocument(trustPolicy);
        return role;
    }

    private static String allowAssumePolicy(String resourceArn) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Action":"sts:AssumeRole","Resource":"%s"}]}""".formatted(resourceArn);
    }

    private static String trustPrincipalPolicy(String principal) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"AWS":"%s"},"Action":"sts:AssumeRole"}]}""".formatted(principal);
    }

    @Test
    void roleChainParseValidatesFormatPathsPartitionsAndMaxLength() {
        String single = "arn:aws-us-gov:iam::111111111111:role/app/team/r1";
        RedshiftRoleAccess.RoleChain parsedSingle = RedshiftRoleAccess.RoleChain.parse(single);
        assertEquals(1, parsedSingle.size());
        assertFalse(parsedSingle.isChained());
        assertEquals(single, parsedSingle.first());
        assertEquals(single, parsedSingle.terminal());

        String tenRoles = String.join(",",
                IntStream.rangeClosed(1, 10)
                        .mapToObj(i -> "arn:aws-cn:iam::111111111111:role/r" + i)
                        .toList());
        assertEquals(10, RedshiftRoleAccess.RoleChain.parse(tenRoles).size());

        String elevenRoles = tenRoles + ",arn:aws-cn:iam::111111111111:role/r11";
        assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.RoleChain.parse(elevenRoles));
        assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.RoleChain.parse(ROLE_ARN + ", " + ROLE_B_ARN));
        assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.RoleChain.parse(ROLE_ARN + ","));
        assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.RoleChain.parse(""));
        assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.RoleChain.parse(ROLE_ARN + ",arn:aws:iam::222222222222:user/u"));
    }

    @Test
    void resolveRoleSessionSupportsTwoAndThreeHopCrossAccountChains() {
        IamService iamService = iamMock();
        when(iamService.findRole(ACCOUNT, "spectrum-role"))
                .thenReturn(Optional.of(mockRole(ROLE_ARN, TRUST_POLICY)));
        when(iamService.findRole(ACCOUNT_B, "role-b"))
                .thenReturn(Optional.of(mockRole(ROLE_B_ARN, trustPrincipalPolicy(ROLE_ARN))));
        when(iamService.findRole(ACCOUNT_C, "role-c"))
                .thenReturn(Optional.of(mockRole(ROLE_C_ARN, trustPrincipalPolicy(ROLE_B_ARN))));
        when(iamService.resolvePrincipalContext(ROLE_ARN))
                .thenReturn(CallerContext.of(List.of(allowAssumePolicy(ROLE_B_ARN))));
        when(iamService.resolvePrincipalContext(ROLE_B_ARN))
                .thenReturn(CallerContext.of(List.of(allowAssumePolicy(ROLE_C_ARN))));

        String twoHop = ROLE_ARN + "," + ROLE_B_ARN;
        RedshiftRoleAccess.RoleSession s2 = RedshiftRoleAccess.resolveRoleSession(
                twoHop, iamService, ACCOUNT, List.of(ROLE_ARN));
        assertEquals(ROLE_B_ARN, s2.terminalRoleArn());
        verify(iamService).registerSessionForAccount(eq(ACCOUNT_B), eq(s2.accessKeyId()), anyString(),
                eq(s2.sessionToken()), eq(ROLE_B_ARN), any(Instant.class), isNull());

        String threeHop = ROLE_ARN + "," + ROLE_B_ARN + "," + ROLE_C_ARN;
        RedshiftRoleAccess.RoleSession s3 = RedshiftRoleAccess.resolveRoleSession(
                threeHop, iamService, ACCOUNT, List.of(ROLE_ARN));
        assertEquals(ROLE_C_ARN, s3.terminalRoleArn());
        verify(iamService).registerSessionForAccount(eq(ACCOUNT_C), eq(s3.accessKeyId()), anyString(),
                eq(s3.sessionToken()), eq(ROLE_C_ARN), any(Instant.class), isNull());

        RedshiftRoleAccess.releaseRoleSession(s3, threeHop, iamService);
        verify(iamService).unregisterSession(ACCOUNT_C, s3.accessKeyId());
    }

    @Test
    void resolveRoleSessionRejectsBrokenHopIdentityTrustPathPartitionAndScp() {
        IamService iamService = iamMock();
        when(iamService.findRole(ACCOUNT, "spectrum-role"))
                .thenReturn(Optional.of(mockRole(ROLE_ARN, TRUST_POLICY)));
        when(iamService.findRole(ACCOUNT_B, "role-b"))
                .thenReturn(Optional.of(mockRole(ROLE_B_ARN, trustPrincipalPolicy(ROLE_ARN))));
        when(iamService.resolvePrincipalContext(ROLE_ARN)).thenReturn(CallerContext.of(List.of()));

        String chain = ROLE_ARN + "," + ROLE_B_ARN;
        assertRefused(NO_IDENTITY_ALLOW, chain, iamService, ACCOUNT, List.of(ROLE_ARN));

        when(iamService.resolvePrincipalContext(ROLE_ARN))
                .thenReturn(CallerContext.of(List.of(allowAssumePolicy(ROLE_B_ARN))));
        when(iamService.findRole(ACCOUNT_B, "role-b"))
                .thenReturn(Optional.of(mockRole(ROLE_B_ARN, trustPrincipalPolicy(ROLE_C_ARN))));
        assertRefused("trust policy", chain, iamService, ACCOUNT, List.of(ROLE_ARN));

        // Explicit Deny in target trust policy wins even when an Allow matches.
        when(iamService.findRole(ACCOUNT_B, "role-b"))
                .thenReturn(Optional.of(mockRole(ROLE_B_ARN, """
                        {"Version":"2012-10-17","Statement":[
                        {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"sts:AssumeRole"},
                        {"Effect":"Deny","Principal":{"AWS":"%s"},"Action":"sts:AssumeRole"}]}"""
                        .formatted(ROLE_ARN, ROLE_ARN))));
        assertRefused("explicit deny in the role trust policy", chain, iamService, ACCOUNT, List.of(ROLE_ARN));

        // Wrong role path on hop 2 does not match the stored role.
        when(iamService.findRole(ACCOUNT_B, "role-b"))
                .thenReturn(Optional.of(mockRole(ROLE_B_ARN, trustPrincipalPolicy(ROLE_ARN))));
        assertRefused("not authorized to perform: sts:AssumeRole on resource",
                ROLE_ARN + ",arn:aws:iam::222222222222:role/other/role-b",
                iamService, ACCOUNT, List.of(ROLE_ARN));

        // Cross-partition hop is refused.
        assertRefused("across partitions", ROLE_ARN + ",arn:aws-us-gov:iam::222222222222:role/data/role-b",
                iamService, ACCOUNT, List.of(ROLE_ARN));

        // Source account SCP denying sts:AssumeRole blocks the hop.
        when(iamService.effectiveScpLevels(ACCOUNT)).thenReturn(List.of(List.of("""
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"*","Resource":"*"},
                {"Effect":"Deny","Action":"sts:AssumeRole","Resource":"%s"}]}""".formatted(ROLE_B_ARN))));
        assertRefused("explicit deny in a service control policy", chain, iamService, ACCOUNT, List.of(ROLE_ARN));
    }

    @Test
    void resolveRoleSessionDistinguishesDirectAndAccountTrustForSameAccountHop() {
        String roleA2 = "arn:aws:iam::111111111111:role/role-a2";
        IamService iamService = iamMock();
        when(iamService.findRole(ACCOUNT, "spectrum-role"))
                .thenReturn(Optional.of(mockRole(ROLE_ARN, TRUST_POLICY)));
        when(iamService.findRole(ACCOUNT, "role-a2"))
                .thenReturn(Optional.of(mockRole(roleA2, trustPrincipalPolicy(ROLE_ARN))));
        when(iamService.resolvePrincipalContext(ROLE_ARN)).thenReturn(CallerContext.of(List.of()));

        String chain = ROLE_ARN + "," + roleA2;
        assertEquals(roleA2, RedshiftRoleAccess.resolveRoleSession(chain, iamService, ACCOUNT, List.of(ROLE_ARN))
                .terminalRoleArn());

        when(iamService.findRole(ACCOUNT, "role-a2"))
                .thenReturn(Optional.of(mockRole(roleA2, trustPrincipalPolicy(ACCOUNT))));
        assertRefused(NO_IDENTITY_ALLOW, chain, iamService, ACCOUNT, List.of(ROLE_ARN));

        when(iamService.resolvePrincipalContext(ROLE_ARN))
                .thenReturn(CallerContext.of(List.of(allowAssumePolicy(roleA2))));
        assertEquals(roleA2, RedshiftRoleAccess.resolveRoleSession(chain, iamService, ACCOUNT, List.of(ROLE_ARN))
                .terminalRoleArn());
    }

    @Test
    void resolveRoleSessionPassesSourcePrincipalOrgIdToTrustPolicyAndRespectsRevocation() {
        IamService iamService = iamMock();
        when(iamService.findRole(ACCOUNT, "spectrum-role"))
                .thenReturn(Optional.of(mockRole(ROLE_ARN, TRUST_POLICY)));
        IamRole roleB = mockRole(ROLE_B_ARN, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"AWS":"%s"},"Action":"sts:AssumeRole",
                "Condition":{"StringEquals":{"aws:PrincipalOrgID":"o-123456"}}}]}""".formatted(ROLE_ARN));
        when(iamService.findRole(ACCOUNT_B, "role-b")).thenReturn(Optional.of(roleB));
        when(iamService.resolvePrincipalContext(ROLE_ARN))
                .thenReturn(CallerContext.of(List.of(allowAssumePolicy(ROLE_B_ARN))));
        when(iamService.organizationContextOf(ACCOUNT))
                .thenReturn(Optional.of(new PrincipalOrganization.OrganizationContext(
                        "o-123456", Map.of(), "o-123456/r-abc/")));

        String chain = ROLE_ARN + "," + ROLE_B_ARN;
        assertEquals(ROLE_B_ARN, RedshiftRoleAccess.resolveRoleSession(chain, iamService, ACCOUNT, List.of(ROLE_ARN))
                .terminalRoleArn());

        // Revoking the trust policy immediately blocks the next resolveRoleSession call.
        roleB.setAssumeRolePolicyDocument(trustPrincipalPolicy(ROLE_C_ARN));
        assertRefused("trust policy", chain, iamService, ACCOUNT, List.of(ROLE_ARN));
    }

    @Test
    void resolveRoleSessionAppliesTrustConditionsOnTheSourceRolesTags() {
        IamRole source = mockRole(ROLE_ARN, TRUST_POLICY);
        IamService iamService = iamMock();
        when(iamService.findRole(ACCOUNT, "spectrum-role")).thenReturn(Optional.of(source));
        when(iamService.findRole(ACCOUNT_B, "role-b")).thenReturn(Optional.of(mockRole(ROLE_B_ARN, """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"sts:AssumeRole",
                 "Condition":{"StringEquals":{"aws:PrincipalTag/team":"data"}}},
                {"Effect":"Deny","Principal":{"AWS":"*"},"Action":"sts:AssumeRole",
                 "Condition":{"StringEquals":{"aws:PrincipalTag/blocked":"true"}}}]}""".formatted(ROLE_ARN))));
        when(iamService.resolvePrincipalContext(ROLE_ARN))
                .thenReturn(CallerContext.of(List.of(allowAssumePolicy(ROLE_B_ARN))));
        String chain = ROLE_ARN + "," + ROLE_B_ARN;

        assertRefused("trust policy", chain, iamService, ACCOUNT, List.of(ROLE_ARN));

        source.setTags(Map.of("team", "data"));
        assertEquals(ROLE_B_ARN, RedshiftRoleAccess.resolveRoleSession(chain, iamService, ACCOUNT, List.of(ROLE_ARN))
                .terminalRoleArn());

        source.setTags(Map.of("team", "data", "blocked", "true"));
        assertRefused("trust policy", chain, iamService, ACCOUNT, List.of(ROLE_ARN));
    }

    @Test
    void resolveRoleSessionAppliesIdentityConditionsOnTheTargetRolesTagsAndAccount() {
        IamRole target = mockRole(ROLE_B_ARN, trustPrincipalPolicy(ROLE_ARN));
        IamService iamService = iamMock();
        when(iamService.findRole(ACCOUNT, "spectrum-role"))
                .thenReturn(Optional.of(mockRole(ROLE_ARN, TRUST_POLICY)));
        when(iamService.findRole(ACCOUNT_B, "role-b")).thenReturn(Optional.of(target));
        when(iamService.resolvePrincipalContext(ROLE_ARN)).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"sts:AssumeRole","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceAccount":"%s"}}},
                {"Effect":"Deny","Action":"sts:AssumeRole","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/sealed":"true"}}}]}""".formatted(ACCOUNT_B))));
        String chain = ROLE_ARN + "," + ROLE_B_ARN;

        assertEquals(ROLE_B_ARN, RedshiftRoleAccess.resolveRoleSession(chain, iamService, ACCOUNT, List.of(ROLE_ARN))
                .terminalRoleArn());

        target.setTags(Map.of("sealed", "true"));
        assertRefused("explicit deny in an identity-based policy", chain, iamService, ACCOUNT, List.of(ROLE_ARN));
    }

    @Test
    void roleChainParseRefusesArnsThatNameNoIamRole() {
        for (String notARole : List.of("arn:aws:iam:us-east-1:111111111111:role/r1", "arn:aws:iam:::role/r1",
                "arn:aws:iam::111111111111:role/")) {
            assertThrows(S3CopySimulator.S3TransferException.class,
                    () -> RedshiftRoleAccess.RoleChain.parse(ROLE_ARN + "," + notARole), notARole);
        }
    }

    @Test
    void aMissingBucketIsNotReportedAsAccessDeniedWhenAccessIsChecked() {
        AwsException noSuchBucket = new AwsException("NoSuchBucket", "The specified bucket does not exist", 404);
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(true);
        when(s3.getBucketOwnerAccountId("bucket")).thenThrow(noSuchBucket);
        doThrow(noSuchBucket).when(s3).authorizeSignedListBucket("ASIAX", "token", "bucket", "");
        doThrow(noSuchBucket).when(s3).authorizeSignedGetObject("ASIAX", "token", "bucket", "key");
        IamService iamService = iamMock();
        when(iamService.resolvePrincipalContext(ROLE_ARN)).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"}]}""")));
        RedshiftRoleAccess.RoleSession session = new RedshiftRoleAccess.RoleSession("ASIAX", "secret", "token");

        S3CopySimulator.S3TransferException list = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.authorizeRoleList(s3, iamService, session, ROLE_ARN, "bucket", ""));
        S3CopySimulator.S3TransferException read = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.authorizeRoleRead(s3, iamService, session, ROLE_ARN, "bucket", "key"));

        assertThat(list.sqlState(), equalTo("XX000"));
        assertThat(read.sqlState(), equalTo("XX000"));
        assertThat(read.getMessage(), containsString("does not exist"));
    }

    @Test
    void authorizeRoleActionLeavesAnotherAccountsBucketToS3ButNeedsTheRolesOwnPolicies() {
        // The bucket's policy and ACLs are S3's signed check to make, so only the role's own policies decide here.
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(true);
        when(s3.getBucketOwnerAccountId("shared-bucket")).thenReturn(ACCOUNT_C);
        when(s3.policyOfBucketOwnedBy("shared-bucket", ACCOUNT_C)).thenReturn(Optional.empty());
        String resourceArn = "arn:aws:s3:::shared-bucket/data.csv";
        String chain = ROLE_ARN + "," + ROLE_B_ARN;
        IamService iamService = iamMock();
        when(iamService.resolvePrincipalContext(ROLE_B_ARN)).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Action":"s3:GetObject","Resource":"arn:aws:s3:::shared-bucket/*"}]}""")));

        RedshiftRoleAccess.authorizeRoleAction(s3, iamService, chain, "s3:GetObject", resourceArn);

        when(iamService.resolvePrincipalContext(ROLE_B_ARN)).thenReturn(CallerContext.of(List.of()));
        assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.authorizeRoleAction(s3, iamService, chain, "s3:GetObject", resourceArn));
    }

    /** A mock of IAM deciding a role's trust by the document the role holds, as IAM does keeping no principal's id. */
    private static IamService iamMock() {
        IamService iam = mock(IamService.class);
        when(iam.decidedTrustPolicy(any()))
                .thenAnswer(call -> call.<IamRole>getArgument(0).getAssumeRolePolicyDocument());
        return iam;
    }
}
