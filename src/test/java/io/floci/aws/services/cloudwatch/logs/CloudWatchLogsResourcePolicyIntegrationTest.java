package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.CloudWatchLogsException;
import software.amazon.awssdk.services.cloudwatchlogs.model.InvalidParameterException;
import software.amazon.awssdk.services.cloudwatchlogs.model.OperationAbortedException;
import software.amazon.awssdk.services.cloudwatchlogs.model.PolicyScope;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResourceNotFoundException;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResourcePolicy;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudWatchLogsResourcePolicyIntegrationTest {

    private static final String DOCUMENT = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    @Test
    void deleteResourcePolicyRemovesOnlyTheNamedPolicy() {
        String keep = "keep-" + UUID.randomUUID();
        String drop = "drop-" + UUID.randomUUID();
        try (CloudWatchLogsClient logs = client()) {
            logs.putResourcePolicy(request -> request.policyName(keep).policyDocument(DOCUMENT));
            logs.putResourcePolicy(request -> request.policyName(drop).policyDocument(DOCUMENT));

            logs.deleteResourcePolicy(request -> request.policyName(drop));

            List<String> names = logs.describeResourcePolicies(request -> { }).resourcePolicies().stream()
                    .map(ResourcePolicy::policyName).toList();
            assertTrue(names.contains(keep));
            assertFalse(names.contains(drop));

            logs.deleteResourcePolicy(request -> request.policyName(keep));
        }
    }

    @Test
    void deleteResourcePolicyOnAnUnknownNameIsResourceNotFound() {
        try (CloudWatchLogsClient logs = client()) {
            String name = "absent-" + UUID.randomUUID();
            ResourceNotFoundException e = assertThrows(ResourceNotFoundException.class,
                    () -> logs.deleteResourcePolicy(request -> request.policyName(name)));
            assertEquals("Policy with name [" + name + "] does not exist.", e.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void deleteResourcePolicyWithoutAPolicyNameIsInvalid() {
        try (CloudWatchLogsClient logs = client()) {
            assertThrows(InvalidParameterException.class, () -> logs.deleteResourcePolicy(request -> { }));
        }
    }

    @Test
    void resourceScopedDeleteRejectsAStaleRevisionAndAcceptsTheCurrentOne() {
        String arn = newGroupArn();
        try (CloudWatchLogsClient logs = client()) {
            logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT));
            String oldRevision = resourcePolicyFor(logs, arn).revisionId();
            logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT)
                    .expectedRevisionId(oldRevision));
            String newRevision = resourcePolicyFor(logs, arn).revisionId();
            assertNotEquals(oldRevision, newRevision);

            OperationAbortedException stale = assertThrows(OperationAbortedException.class,
                    () -> logs.deleteResourcePolicy(request -> request.resourceArn(arn)
                            .expectedRevisionId(oldRevision)));
            assertEquals("A conflicting operation is currently in progress against this resource. "
                    + "Please try again.", stale.awsErrorDetails().errorMessage());
            assertNotNull(resourcePolicyFor(logs, arn));

            logs.deleteResourcePolicy(request -> request.resourceArn(arn).expectedRevisionId(newRevision));
            assertNull(resourcePolicyFor(logs, arn));
        }
    }

    @Test
    void resourceScopedPoliciesStayOutOfTheAccountScopedListing() {
        String arn = newGroupArn();
        try (CloudWatchLogsClient logs = client()) {
            logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT));
            assertTrue(logs.describeResourcePolicies(request -> { }).resourcePolicies().stream()
                    .noneMatch(p -> arn.equals(p.resourceArn())));
            logs.deleteResourcePolicy(request -> request.resourceArn(arn)
                    .expectedRevisionId(resourcePolicyFor(logs, arn).revisionId()));
        }
    }

    @Test
    void deleteResourcePolicyRejectsMismatchedArguments() {
        String arn = newGroupArn();
        try (CloudWatchLogsClient logs = client()) {
            assertThrows(InvalidParameterException.class, () -> logs.deleteResourcePolicy(
                    request -> request.policyName("p").expectedRevisionId("r")));
            logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT));
            assertThrows(InvalidParameterException.class,
                    () -> logs.deleteResourcePolicy(request -> request.resourceArn(arn)));
            logs.deleteResourcePolicy(request -> request.resourceArn(arn)
                    .expectedRevisionId(resourcePolicyFor(logs, arn).revisionId()));
        }
    }

    @Test
    void aScopedPutReturnsTheRevisionAtTheTopLevelToo() {
        String arn = newGroupArn();
        try (CloudWatchLogsClient logs = client()) {
            String top = logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT))
                    .revisionId();
            assertEquals(resourcePolicyFor(logs, arn).revisionId(), top);
            logs.deleteResourcePolicy(request -> request.resourceArn(arn).expectedRevisionId(top));
        }
    }

    @Test
    void aNeverIssuedExpectedRevisionIsInvalidOnPutAndDeleteButASupersededOneIsAborted() {
        String arn = newGroupArn();
        try (CloudWatchLogsClient logs = client()) {
            logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT));
            String oldRevision = resourcePolicyFor(logs, arn).revisionId();
            String current = oldRevision;
            logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT)
                    .expectedRevisionId(current));
            String newRevision = resourcePolicyFor(logs, arn).revisionId();

            InvalidParameterException put = assertThrows(InvalidParameterException.class,
                    () -> logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT)
                            .expectedRevisionId(oldRevision + "-never-issued")));
            assertEquals("Invalid ExpectedRevisionId", put.awsErrorDetails().errorMessage());
            InvalidParameterException delete = assertThrows(InvalidParameterException.class,
                    () -> logs.deleteResourcePolicy(request -> request.resourceArn(arn)
                            .expectedRevisionId(oldRevision + "-never-issued")));
            assertEquals("Invalid ExpectedRevisionId", delete.awsErrorDetails().errorMessage());

            assertThrows(OperationAbortedException.class,
                    () -> logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT)
                            .expectedRevisionId(oldRevision)));
            assertEquals(newRevision, resourcePolicyFor(logs, arn).revisionId());

            logs.deleteResourcePolicy(request -> request.resourceArn(arn).expectedRevisionId(newRevision));
        }
    }

    @Test
    void describeResourcePoliciesFiltersByResourceArnAndValidatesThePolicyScope() {
        String arn = newGroupArn();
        String other = newGroupArn();
        try (CloudWatchLogsClient logs = client()) {
            logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT));
            logs.putResourcePolicy(request -> request.resourceArn(other).policyDocument(DOCUMENT));

            List<ResourcePolicy> only = logs.describeResourcePolicies(request -> request
                    .resourceArn(arn).policyScope(PolicyScope.RESOURCE)).resourcePolicies();
            assertEquals(1, only.size());
            assertEquals(arn, only.get(0).resourceArn());
            assertTrue(logs.describeResourcePolicies(request -> request.resourceArn(arn + "-none")
                    .policyScope(PolicyScope.RESOURCE)).resourcePolicies().isEmpty());

            CloudWatchLogsException noScope = assertThrows(CloudWatchLogsException.class,
                    () -> logs.describeResourcePolicies(request -> request.resourceArn(arn)));
            assertEquals("InvalidParameterException", noScope.awsErrorDetails().errorCode());
            assertEquals("Cannot provide ResourceArn for PolicyScope ACCOUNT",
                    noScope.awsErrorDetails().errorMessage());

            CloudWatchLogsException bogus = assertThrows(CloudWatchLogsException.class,
                    () -> logs.describeResourcePolicies(request -> request.policyScope("BOGUS")));
            assertEquals("InvalidParameterException", bogus.awsErrorDetails().errorCode());
            assertEquals("1 validation error detected: Value at 'policyScope' failed to satisfy constraint: "
                    + "Member must satisfy enum value set: [ACCOUNT, RESOURCE]",
                    bogus.awsErrorDetails().errorMessage());

            logs.deleteResourcePolicy(request -> request.resourceArn(arn)
                    .expectedRevisionId(resourcePolicyFor(logs, arn).revisionId()));
            logs.deleteResourcePolicy(request -> request.resourceArn(other)
                    .expectedRevisionId(resourcePolicyFor(logs, other).revisionId()));
        }
    }

    @Test
    void aScopedPutNeedsTheCurrentRevisionToUpdateAndRefusesOneOnFirstCreate() {
        String arn = newGroupArn();
        try (CloudWatchLogsClient logs = client()) {
            InvalidParameterException first = assertThrows(InvalidParameterException.class,
                    () -> logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT)
                            .expectedRevisionId("r")));
            assertEquals("expectedRevisionId must be omitted when creating the resource policy for a "
                    + "resource for the first time", first.awsErrorDetails().errorMessage());
            assertNull(resourcePolicyFor(logs, arn));

            String revision = logs.putResourcePolicy(request -> request.resourceArn(arn)
                    .policyDocument(DOCUMENT)).revisionId();
            InvalidParameterException missing = assertThrows(InvalidParameterException.class,
                    () -> logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT)));
            assertEquals("expectedRevisionId is required when resourceArn names a resource that already "
                    + "has a resource policy", missing.awsErrorDetails().errorMessage());
            assertEquals(revision, resourcePolicyFor(logs, arn).revisionId());
            logs.deleteResourcePolicy(request -> request.resourceArn(arn).expectedRevisionId(revision));
        }
    }

    @Test
    void putResourcePolicyRejectsBothANameAndAnArn() {
        try (CloudWatchLogsClient logs = client()) {
            InvalidParameterException e = assertThrows(InvalidParameterException.class,
                    () -> logs.putResourcePolicy(request -> request.policyName("p").policyDocument(DOCUMENT)
                            .resourceArn("arn:aws:logs:us-east-1:000000000000:log-group:x")));
            assertEquals("Both policy name and resource arn cannot be specified",
                    e.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void scopedDeleteOfAnUnknownArnIsResourceNotFound() {
        try (CloudWatchLogsClient logs = client()) {
            assertThrows(ResourceNotFoundException.class, () -> logs.deleteResourcePolicy(
                    request -> request.resourceArn("arn:aws:logs:us-east-1:000000000000:log-group:none-"
                            + UUID.randomUUID()).expectedRevisionId("r")));
        }
    }

    private static String newGroupArn() {
        String name = "rp-" + UUID.randomUUID();
        try (CloudWatchLogsClient logs = client()) {
            logs.createLogGroup(request -> request.logGroupName(name));
        }
        return "arn:aws:logs:us-east-1:000000000000:log-group:" + name;
    }

    @Test
    void aScopedPutForAMissingLogGroupIsResourceNotFound() {
        try (CloudWatchLogsClient logs = client()) {
            ResourceNotFoundException e = assertThrows(ResourceNotFoundException.class,
                    () -> logs.putResourcePolicy(request -> request.policyDocument(DOCUMENT).resourceArn(
                            "arn:aws:logs:us-east-1:000000000000:log-group:none-" + UUID.randomUUID())));
            assertEquals("The specified log group does not exist.", e.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void deletingALogGroupDropsItsScopedPolicySoARecreatedGroupStartsClean() {
        String arn = newGroupArn();
        String name = arn.substring(arn.indexOf("log-group:") + "log-group:".length());
        try (CloudWatchLogsClient logs = client()) {
            logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT));
            logs.deleteLogGroup(request -> request.logGroupName(name));
            assertNull(resourcePolicyFor(logs, arn));
            logs.createLogGroup(request -> request.logGroupName(name));
            assertNotNull(logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT))
                    .revisionId());
            assertEquals(PolicyScope.RESOURCE, resourcePolicyFor(logs, arn).policyScope());
        }
    }

    @Test
    void anAccountPolicyNamedLikeAScopedKeyNeitherOverwritesNorDeletesTheScopedPolicy() {
        String arn = newGroupArn();
        try (CloudWatchLogsClient logs = client()) {
            String revision = logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT))
                    .revisionId();
            String lookalike = ":" + arn;
            logs.putResourcePolicy(request -> request.policyName(lookalike).policyDocument("{\"Statement\":[]}"));
            assertEquals(revision, resourcePolicyFor(logs, arn).revisionId());
            logs.deleteResourcePolicy(request -> request.policyName(lookalike));
            assertNotNull(resourcePolicyFor(logs, arn));
        }
    }

    @Test
    void aScopedPutRefusesAForeignAccountRegionOrBareNameForALocalGroup() {
        String arn = newGroupArn();
        String name = arn.substring(arn.indexOf("log-group:") + "log-group:".length());
        try (CloudWatchLogsClient logs = client()) {
            logs.putResourcePolicy(request -> request.resourceArn(arn).policyDocument(DOCUMENT));
            for (String other : List.of(arn.replace(":000000000000:", ":111111111111:"),
                    arn.replace(":us-east-1:", ":eu-west-1:"), name)) {
                assertThrows(CloudWatchLogsException.class, () -> logs.putResourcePolicy(
                        request -> request.resourceArn(other).policyDocument(DOCUMENT)), other);
            }
            assertEquals(1, logs.describeResourcePolicies(request -> request.policyScope(PolicyScope.RESOURCE)
                    .resourceArn(arn)).resourcePolicies().size());
        }
    }

    @Test
    void anAccountPolicyReportsAccountScope() {
        String name = "acct-" + UUID.randomUUID();
        try (CloudWatchLogsClient logs = client()) {
            logs.putResourcePolicy(request -> request.policyName(name).policyDocument(DOCUMENT));
            assertEquals(PolicyScope.ACCOUNT, logs.describeResourcePolicies(request -> { }).resourcePolicies()
                    .stream().filter(p -> name.equals(p.policyName())).findFirst().orElseThrow().policyScope());
            logs.deleteResourcePolicy(request -> request.policyName(name));
        }
    }

    private static ResourcePolicy resourcePolicyFor(CloudWatchLogsClient logs, String arn) {
        return logs.describeResourcePolicies(request -> request.policyScope(PolicyScope.RESOURCE))
                .resourcePolicies().stream().filter(p -> arn.equals(p.resourceArn())).findFirst().orElse(null);
    }

    private static CloudWatchLogsClient client() {
        return AwsTestClients.create(CloudWatchLogsClient.builder(), "test", Region.US_EAST_1);
    }
}
