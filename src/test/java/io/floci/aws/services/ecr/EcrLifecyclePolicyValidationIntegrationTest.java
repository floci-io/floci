package io.floci.aws.services.ecr;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.DeleteLifecyclePolicyResponse;
import software.amazon.awssdk.services.ecr.model.InvalidParameterException;
import software.amazon.awssdk.services.ecr.model.LifecyclePolicyNotFoundException;
import software.amazon.awssdk.services.ecr.model.RepositoryNotFoundException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;

import static io.floci.aws.testing.CfnStackWaits.awaitStackDeleted;
import static io.floci.aws.testing.CfnStackWaits.awaitStatus;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@QuarkusTest
class EcrLifecyclePolicyValidationIntegrationTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String RULE = """
            {"rulePriority":1,"selection":{"tagStatus":"any","countType":"imageCountMoreThan",
            "countNumber":2},"action":{"type":"expire"}}
            """;
    private static final String VALID_POLICY = "{\"rules\":[" + RULE + "]}";
    private static final String DISTINCT_PRIORITIES = "{\"rules\":["
            + RULE.replace("\"tagStatus\":\"any\"", "\"tagStatus\":\"untagged\"") + ","
            + RULE.replace("\"rulePriority\":1", "\"rulePriority\":2") + "]}";

    @InjectMock
    EcrRegistryManager registry;

    @BeforeEach
    void keepRepositoryMetadataIndependentOfDocker() {
        when(registry.getRepositoryUri(anyString(), anyString(), anyString()))
                .thenReturn("registry.invalid/lifecycle-validation");
    }

    @Test
    void emptyCloudFormationUpdatePreservesPolicyAndOmittedPolicyStillRemovesIt() {
        String repository = "lifecycle-validation/" + UUID.randomUUID();
        String stack = "lifecycle-validation-" + UUID.randomUUID();
        try (EcrClient client = AwsTestClients.create(EcrClient.builder(), "test", Region.US_EAST_1);
             CloudFormationClient cfn = AwsTestClients.create(
                     CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            ObjectNode template = JSON.createObjectNode();
            ObjectNode properties = template.putObject("Resources").putObject("Repo")
                    .put("Type", "AWS::ECR::Repository").putObject("Properties");
            properties.put("RepositoryName", repository);
            properties.putObject("LifecyclePolicy").put("LifecyclePolicyText", VALID_POLICY);
            cfn.createStack(request -> request.stackName(stack).templateBody(template.toString()));
            try {
                awaitStatus(cfn, stack, "CREATE_COMPLETE");
                String before = client.getLifecyclePolicy(request -> request.repositoryName(repository))
                        .lifecyclePolicyText();
                properties.putObject("LifecyclePolicy").put("LifecyclePolicyText", "");
                cfn.updateStack(request -> request.stackName(stack).templateBody(template.toString()));
                awaitStatus(cfn, stack, "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(before, client.getLifecyclePolicy(request -> request.repositoryName(repository))
                        .lifecyclePolicyText());
                properties.remove("LifecyclePolicy");
                cfn.updateStack(request -> request.stackName(stack).templateBody(template.toString()));
                awaitStatus(cfn, stack, "UPDATE_COMPLETE");
                assertThrows(LifecyclePolicyNotFoundException.class,
                        () -> client.getLifecyclePolicy(request -> request.repositoryName(repository)));
            } finally {
                cfn.deleteStack(request -> request.stackName(stack));
                awaitStackDeleted(stack);
                assertThrows(RepositoryNotFoundException.class,
                        () -> client.describeRepositories(request -> request.repositoryNames(repository)));
            }
        }
    }

    static Stream<Object[]> invalidPolicies() {
        return Stream.of(Region.US_EAST_1, Region.US_WEST_2).flatMap(region -> Stream.of(
                new Object[]{region, "{\"rules\":[]}"},
                new Object[]{region, "{\"rules\":[" + RULE + "," + RULE + "]}"},
                new Object[]{region, "[]"},
                new Object[]{region, "{\"rules\":["},
                new Object[]{region, policyWithPriority("")},
                new Object[]{region, policyWithPriority("\"rulePriority\":\"1\",")},
                new Object[]{region, policyWithPriority("\"rulePriority\":1.0,")},
                new Object[]{region, policyWithPriority("\"rulePriority\":0,")},
                new Object[]{region, policyWithPriority("\"rulePriority\":-1,")},
                new Object[]{region, policyWithPriority("\"rulePriority\":null,")},
                new Object[]{region, policyWithPriority("\"rulePriority\":2147483648,")},
                new Object[]{region, "{\"rules\":[" + RULE.replace("\"countNumber\":2", "\"countNumber\":0") + "]}"},
                new Object[]{region, "{\"rules\":[" + RULE.replace("\"any\"", "\"tagged\"") + "]}"},
                new Object[]{region, "{\"rules\":[" + RULE + ","
                        + RULE.replace("\"rulePriority\":1", "\"rulePriority\":2")
                        .replace("\"tagStatus\":\"any\"", "\"tagStatus\":\"untagged\"") + "]}"}));
    }

    private static String policyWithPriority(String property) {
        return "{\"rules\":[" + RULE.replace("\"rulePriority\":1,", property) + "]}";
    }

    static Stream<Region> regions() {
        return Stream.of(Region.US_EAST_1, Region.US_WEST_2);
    }

    @ParameterizedTest
    @MethodSource("regions")
    void invalidDocumentIsRejectedBeforeLookingUpTheRepository(Region region) {
        String repository = "lifecycle-validation/" + UUID.randomUUID();
        try (EcrClient client = AwsTestClients.create(EcrClient.builder(), "test", region)) {
            assertThrows(InvalidParameterException.class,
                    () -> client.putLifecyclePolicy(r -> r.repositoryName(repository)
                            .lifecyclePolicyText("{\"rules\":[]}" + " ".repeat(100))));
            assertThrows(RepositoryNotFoundException.class,
                    () -> client.putLifecyclePolicy(r -> r.repositoryName(repository)
                            .lifecyclePolicyText(VALID_POLICY)));
        }
    }

    /** ECR answers with a time stamp before the sweep first applies the policy, and deleting it echoes it. */
    @Test
    void getAndDeleteSayWhenThePolicyWasLastApplied() {
        String repository = "lifecycle-validation/" + UUID.randomUUID();
        try (EcrClient client = AwsTestClients.create(EcrClient.builder(), "test", Region.US_EAST_1)) {
            client.createRepository(r -> r.repositoryName(repository));
            try {
                client.putLifecyclePolicy(r -> r.repositoryName(repository).lifecyclePolicyText(VALID_POLICY));

                assertEquals(Instant.EPOCH, client.getLifecyclePolicy(r -> r.repositoryName(repository))
                        .lastEvaluatedAt());
                DeleteLifecyclePolicyResponse deleted = client.deleteLifecyclePolicy(
                        r -> r.repositoryName(repository));
                assertEquals(VALID_POLICY, deleted.lifecyclePolicyText());
                assertEquals(Instant.EPOCH, deleted.lastEvaluatedAt());
            } finally {
                client.deleteRepository(r -> r.repositoryName(repository));
            }
        }
    }

    /** ECR's validator ends its text with a newline, which the message keeps inside the closing quote. */
    @Test
    void aRefusedDocumentCarriesEcrsMessage() {
        String repository = "lifecycle-validation/" + UUID.randomUUID();
        try (EcrClient client = AwsTestClients.create(EcrClient.builder(), "test", Region.US_EAST_1)) {
            InvalidParameterException zeroCount = assertThrows(InvalidParameterException.class,
                    () -> client.putLifecyclePolicy(r -> r.repositoryName(repository).lifecyclePolicyText(
                            "{\"rules\":[" + RULE.replace("\"countNumber\":2", "\"countNumber\":0") + "]}")));
            InvalidParameterException malformed = assertThrows(InvalidParameterException.class,
                    () -> client.putLifecyclePolicy(r -> r.repositoryName(repository)
                            .lifecyclePolicyText("{1:2}" + " ".repeat(100))));
            InvalidParameterException tooShort = assertThrows(InvalidParameterException.class,
                    () -> client.putLifecyclePolicy(r -> r.repositoryName(repository)
                            .lifecyclePolicyText("{\"rules\":[]}")));

            assertEquals("Invalid parameter at 'LifecyclePolicyText' failed to satisfy constraint: 'Lifecycle policy "
                    + "validation failure: numeric instance is lower than the required minimum (minimum: 1, found: 0)"
                    + "\n'", zeroCount.awsErrorDetails().errorMessage());
            assertEquals("Invalid parameter at 'LifecyclePolicyText' failed to satisfy constraint: 'Lifecycle policy "
                    + "parsing failure: Could not map policyString into LifecyclePolicy.'",
                    malformed.awsErrorDetails().errorMessage());
            assertEquals("Invalid parameter at 'lifecyclePolicyText' failed to satisfy constraint: 'Member must have "
                    + "length greater than or equal to 100'", tooShort.awsErrorDetails().errorMessage());
        }
    }

    @ParameterizedTest
    @MethodSource("invalidPolicies")
    void rejectedPolicyPreservesThePreviouslyAcceptedDocument(Region region, String invalidPolicy) {
        String repository = "lifecycle-validation/" + UUID.randomUUID();
        try (EcrClient client = AwsTestClients.create(EcrClient.builder(), "test", region)) {
            client.createRepository(r -> r.repositoryName(repository));
            try {
                assertEquals(VALID_POLICY, client.putLifecyclePolicy(r -> r.repositoryName(repository)
                        .lifecyclePolicyText(VALID_POLICY)).lifecyclePolicyText());
                assertEquals(DISTINCT_PRIORITIES, client.putLifecyclePolicy(r -> r.repositoryName(repository)
                        .lifecyclePolicyText(DISTINCT_PRIORITIES)).lifecyclePolicyText());
                String padded = invalidPolicy + " ".repeat(Math.max(0, 100 - invalidPolicy.length()));
                assertAll(
                        () -> assertThrows(InvalidParameterException.class,
                                () -> client.putLifecyclePolicy(r -> r.repositoryName(repository)
                                        .lifecyclePolicyText(padded))),
                        () -> assertEquals(DISTINCT_PRIORITIES, client.getLifecyclePolicy(
                                r -> r.repositoryName(repository)).lifecyclePolicyText()));
            } finally {
                client.deleteRepository(r -> r.repositoryName(repository));
                assertThrows(RepositoryNotFoundException.class,
                        () -> client.describeRepositories(r -> r.repositoryNames(repository)));
            }
        }
    }
}
