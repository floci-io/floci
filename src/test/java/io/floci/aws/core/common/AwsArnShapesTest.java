package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AwsArnShapesTest {

    @ParameterizedTest
    @ValueSource(strings = {"aws", "aws-us-gov", "aws-cn", "aws-iso", "aws-iso-b", "aws-iso-e", "aws-iso-f", "aws-eusc"})
    void iamRolePathsWorkAcrossPartitions(String partition) {
        assertTrue(AwsArnShapes.isIamRole(AwsArnUtils.parse(
                "arn:" + partition + ":iam::000000000000:role/service-role/application")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:sts::000000000000:role/example",
            "arn:aws:iam:us-east-1:000000000000:role/example",
            "arn:aws:iam:::role/example",
            "arn:aws:iam::000000000000:user/example",
            "arn:aws:iam::000000000000:role/",
            "arn:aws:iam::000000000000:role/ ",
            "arn:aws:iam::000000000000:"
    })
    void rejectsNonRoleShapes(String value) {
        assertFalse(AwsArnShapes.isIamRole(AwsArnUtils.parse(value)));
    }

    @Test
    void accountAndPartitionPoliciesRemainWithCallers() {
        assertTrue(AwsArnShapes.isIamRole(AwsArnUtils.parse("arn:custom:iam::123:role/example")));
    }

    @ParameterizedTest
    @CsvSource({"1, false, true", "80, false, true", "81, false, false",
            "6, true, true", "80, true, true", "81, true, false"})
    void queueNameLimitIncludesFifoSuffix(int length, boolean fifo, boolean valid) {
        String name = "q".repeat(length - (fifo ? 5 : 0)) + (fifo ? ".fifo" : "");
        assertEquals(valid, AwsArnShapes.isSqsQueueName(name));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"queue/name", "queue:name", "queue name", "queue.name", ".fifo"})
    void rejectsInvalidQueueNames(String name) {
        assertFalse(AwsArnShapes.isSqsQueueName(name));
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws", "aws-us-gov", "aws-cn", "aws-iso", "aws-iso-b", "aws-iso-e", "aws-iso-f", "aws-eusc"})
    void iamUsersAndAccountRootsWorkAcrossPartitions(String partition) {
        assertTrue(AwsArnShapes.isIamUser(AwsArnUtils.parse("arn:" + partition + ":iam::000000000000:user/team/alice")));
        assertTrue(AwsArnShapes.isAccountRoot(AwsArnUtils.parse("arn:" + partition + ":iam::000000000000:root")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:sts::000000000000:federated-user/alice",
            "arn:aws:sts::000000000000:user/alice",
            "arn:aws:iam:us-east-1:000000000000:user/alice",
            "arn:aws:iam:::user/alice",
            "arn:aws:iam::000000000000:role/alice",
            "arn:aws:iam::000000000000:user/",
            "arn:aws:iam::000000000000:root"
    })
    void rejectsNonUserShapes(String value) {
        assertFalse(AwsArnShapes.isIamUser(AwsArnUtils.parse(value)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:sts::000000000000:root",
            "arn:aws:iam:us-east-1:000000000000:root",
            "arn:aws:iam:::root",
            "arn:aws:iam::000000000000:root/x",
            "arn:aws:iam::000000000000:user/root",
            "arn:aws:s3:::root"
    })
    void rejectsNonRootShapes(String value) {
        assertFalse(AwsArnShapes.isAccountRoot(AwsArnUtils.parse(value)));
    }

    @Test
    void roleNameDropsThePath() {
        assertEquals(Optional.of("application"), AwsArnShapes.roleName(
                AwsArnUtils.parse("arn:aws:iam::000000000000:role/service-role/application")));
        assertEquals(Optional.of("application"), AwsArnShapes.roleName(
                AwsArnUtils.parse("arn:aws-cn:iam::000000000000:role/application")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:iam::000000000000:user/application",
            "arn:aws:sts::000000000000:assumed-role/application/session",
            "arn:aws:iam:us-east-1:000000000000:role/application",
            "arn:aws:iam::000000000000:role/path/",
            "arn:aws:iam::000000000000:role/"
    })
    void roleNameIsEmptyForAnythingButARole(String value) {
        assertEquals(Optional.empty(), AwsArnShapes.roleName(AwsArnUtils.parse(value)));
    }

    @ParameterizedTest
    @CsvSource({
            "arn:aws:sts::000000000000:assumed-role/app/session,       arn:aws:iam::000000000000:role/app",
            "arn:aws-cn:sts::000000000000:assumed-role/app/session,    arn:aws-cn:iam::000000000000:role/app",
            "arn:aws-us-gov:sts::000000000000:assumed-role/app/a/b,    arn:aws-us-gov:iam::000000000000:role/app",
            "arn:aws:sts::000000000000:assumed-role/app,               arn:aws:iam::000000000000:role/app"})
    void anAssumedRoleSessionNamesItsRoleInItsOwnPartition(String sessionArn, String roleArn) {
        assertEquals(Optional.of(roleArn), AwsArnShapes.assumedRoleToRoleArn(sessionArn));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "arn:aws:iam::000000000000:role/app",
            "arn:aws:sts::000000000000:federated-user/alice",
            "arn:aws:iam::000000000000:assumed-role/app/session",
            "assumed-role/app/session"})
    void onlyAnStsAssumedRoleArnNamesARole(String value) {
        assertEquals(Optional.empty(), AwsArnShapes.assumedRoleToRoleArn(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws", "aws-cn", "aws-us-gov"})
    void roleSessionsAndFederatedUsersAreSessionPrincipalsAcrossPartitions(String partition) {
        assertTrue(AwsArnShapes.isSessionPrincipal(
                AwsArnUtils.parse("arn:" + partition + ":sts::000000000000:assumed-role/app/s1")));
        assertTrue(AwsArnShapes.isSessionPrincipal(
                AwsArnUtils.parse("arn:" + partition + ":sts::000000000000:federated-user/bob")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:iam::000000000000:user/alice",
            "arn:aws:iam::000000000000:role/app",
            "arn:aws:iam::000000000000:root",
            "arn:aws:sts:us-east-1:000000000000:assumed-role/app/s1",
            "arn:aws:sts:::assumed-role/app/s1",
            "arn:aws:sts::000000000000:assumed-role/app",
            "arn:aws:sts::000000000000:assumed-role/app/",
            "arn:aws:sts::000000000000:assumed-role//s1",
            "arn:aws:sts::000000000000:federated-user/",
            "arn:aws:sts::000000000000:root"
    })
    void anythingElseIsNoSessionPrincipal(String value) {
        assertFalse(AwsArnShapes.isSessionPrincipal(AwsArnUtils.parse(value)));
    }

    @Test
    void aValueThatIsNullOrNoArnIsNotAnAccountRoot() {
        assertTrue(AwsArnShapes.isAccountRoot("arn:aws-cn:iam::000000000000:root"));
        assertFalse(AwsArnShapes.isAccountRoot((String) null));
        assertFalse(AwsArnShapes.isAccountRoot("root"));
        assertFalse(AwsArnShapes.isAccountRoot("000000000000:root"));
        assertFalse(AwsArnShapes.isAccountRoot("arn:aws:sts::000000000000:root"));
    }
}
