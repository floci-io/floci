package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EcrRegistryWarmup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.ImageTagMutabilityExclusionFilter;
import software.amazon.awssdk.services.ecr.model.Repository;
import software.amazon.awssdk.services.ecr.model.RepositoryPolicyNotFoundException;
import software.amazon.awssdk.services.ecr.model.Tag;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationEcrRepositoryRollbackIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void malformedFilterListCannotClearProtection() {
        EcrRegistryWarmup.warm();
        String stack = "ecr-protected-" + UUID.randomUUID();
        String template = """
                {"Resources":{"Repo":{"Type":"AWS::ECR::Repository","Properties":{
                  "RepositoryName":"%s","ImageTagMutability":"%s","ImageTagMutabilityExclusionFilters":%s}}}}
                """;
        String filter = """
                {"ImageTagMutabilityExclusionFilterType":"WILDCARD","ImageTagMutabilityExclusionFilterValue":"release*"}
                """;
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             EcrClient ecr = AwsTestClients.create(EcrClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stack, template.formatted(stack, "MUTABLE_WITH_EXCLUSION", "[" + filter + "]"),
                    "CREATE_COMPLETE");
            try {
                CfnStackWaits.updateStack(cfn, stack, template.formatted(stack, "MUTABLE_WITH_EXCLUSION", filter),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertTrue(cfn.describeStackEvents(r -> r.stackName(stack)).stackEvents().stream()
                        .anyMatch(e -> "Repo".equals(e.logicalResourceId()) && "UPDATE_FAILED".equals(e.resourceStatusAsString())
                                && e.resourceStatusReason().contains("Property [ImageTagMutabilityExclusionFilters] "
                                        + "expected type: JSONArray, found: JSONObject")));
                assertFilter(ecr, stack, "MUTABLE_WITH_EXCLUSION", "release*");

                CfnStackWaits.updateStack(cfn, stack, template.formatted(stack, "MUTABLE", "{\"Ref\":\"AWS::NoValue\"}"),
                        "UPDATE_COMPLETE");
                Repository plain = ecr.describeRepositories(r -> r.repositoryNames(stack)).repositories().getFirst();
                assertEquals("MUTABLE", plain.imageTagMutabilityAsString());
                assertTrue(plain.imageTagMutabilityExclusionFilters().isEmpty());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void repositoryFiltersFollowStackUpdatesAndRollback() {
        EcrRegistryWarmup.warm();
        String stack = "ecr-filters-" + UUID.randomUUID();
        String template = """
                {"Resources":{"Repo":{"Type":"AWS::ECR::Repository","Properties":{
                  "RepositoryName":"%s","ImageTagMutability":"IMMUTABLE_WITH_EXCLUSION",
                  "ImageTagMutabilityExclusionFilters":[{"ImageTagMutabilityExclusionFilterType":"WILDCARD",
                    "ImageTagMutabilityExclusionFilterValue":"%s"}]}}%s}}
                """;
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             EcrClient ecr = AwsTestClients.create(EcrClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stack, template.formatted(stack, "dev.*", ""), "CREATE_COMPLETE");
            try {
                assertFilter(ecr, stack, "IMMUTABLE_WITH_EXCLUSION", "dev.*");
                CfnStackWaits.updateStack(cfn, stack, template.formatted(stack, "latest", ""), "UPDATE_COMPLETE");
                assertFilter(ecr, stack, "IMMUTABLE_WITH_EXCLUSION", "latest");
                CfnStackWaits.updateStack(cfn, stack, template.formatted(stack, "test*",
                        CfnStackWaits.failingResourceAfter("Repo")), "UPDATE_ROLLBACK_COMPLETE");
                assertTrue(cfn.describeStackEvents(r -> r.stackName(stack)).stackEvents().stream()
                        .anyMatch(e -> "Later".equals(e.logicalResourceId()) && "CREATE_FAILED".equals(e.resourceStatusAsString())));
                assertFilter(ecr, stack, "IMMUTABLE_WITH_EXCLUSION", "latest");
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    private static void assertFilter(EcrClient ecr, String name, String mode, String filter) {
        Repository repository = ecr.describeRepositories(r -> r.repositoryNames(name)).repositories().getFirst();
        assertEquals(mode, repository.imageTagMutabilityAsString());
        assertEquals(List.of(ImageTagMutabilityExclusionFilter.builder().filterType("WILDCARD").filter(filter).build()),
                repository.imageTagMutabilityExclusionFilters());
    }

    @Test
    void failedStackUpdateRestoresRepositorySettings() {
        EcrRegistryWarmup.warm();
        String stack = "ecr-rollback-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {"Resources": {
                  "Repo": {"Type": "AWS::ECR::Repository",
                    "Properties": {
                      "RepositoryName": "%s",
                      "Tags": [{"Key": "a", "Value": "%s"}, {"Key": "%s", "Value": "%s"}],
                      "ImageTagMutability": "%s",
                      "ImageScanningConfiguration": {"ScanOnPush": %s}
                    }
                  }%s
                }}
                """;
        try (CloudFormationClient cfn = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1);
             EcrClient ecr = AwsTestClients.create(EcrClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stack, template.formatted(stack, "1", "b", "2", "MUTABLE", false, ""),
                    "CREATE_COMPLETE");
            try {
                CfnStackWaits.updateStack(cfn, stack, template.formatted(stack, "9", "c", "3", "IMMUTABLE", true,
                        CfnStackWaits.failingResourceAfter("Repo")), "UPDATE_ROLLBACK_COMPLETE");
                assertTrue(cfn.describeStackEvents(r -> r.stackName(stack)).stackEvents().stream()
                        .anyMatch(e -> "Later".equals(e.logicalResourceId()) && "CREATE_FAILED".equals(e.resourceStatusAsString())),
                        "The dependent resource should fail after the repository update");
                Repository repository = ecr.describeRepositories(r -> r.repositoryNames(stack)).repositories().getFirst();
                assertEquals("MUTABLE", repository.imageTagMutabilityAsString());
                assertEquals(Boolean.FALSE, repository.imageScanningConfiguration().scanOnPush());
                assertEquals(Map.of("a", "1", "b", "2"), tags(ecr, repository));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void failedStackUpdateKeepsExclusionMutabilityAndRestoresTag() {
        EcrRegistryWarmup.warm();
        String stack = "ecr-rollback-excl-" + Long.toString(System.nanoTime(), 36);
        String template = """
                {"Resources": {
                  "Repo": {"Type": "AWS::ECR::Repository",
                    "Properties": {"RepositoryName": "%s", "Tags": [{"Key": "a", "Value": "%s"}],
                      "ImageTagMutability": "IMMUTABLE_WITH_EXCLUSION"}
                  }%s
                }}
                """;
        try (CloudFormationClient cfn = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1);
             EcrClient ecr = AwsTestClients.create(EcrClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stack, template.formatted(stack, "1", ""), "CREATE_COMPLETE");
            try {
                CfnStackWaits.updateStack(cfn, stack, template.formatted(stack, "9",
                        CfnStackWaits.failingResourceAfter("Repo")), "UPDATE_ROLLBACK_COMPLETE");
                Repository repository = ecr.describeRepositories(r -> r.repositoryNames(stack)).repositories().getFirst();
                assertEquals("IMMUTABLE_WITH_EXCLUSION", repository.imageTagMutabilityAsString());
                assertEquals(Map.of("a", "1"), tags(ecr, repository));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void failedStackUpdateRestoresLifecyclePolicyAndDropsAddedRepositoryPolicy() throws Exception {
        EcrRegistryWarmup.warm();
        String stack = "ecr-rollback-pol-" + Long.toString(System.nanoTime(), 36);
        String lifecycle = "{\"rules\":[{\"rulePriority\":1,\"description\":\"keep\",\"selection\":{\"tagStatus\":\"any\","
                + "\"countType\":\"imageCountMoreThan\",\"countNumber\":%d},\"action\":{\"type\":\"expire\"}}]}";
        String template = """
                {"Resources": {
                  "Repo": {"Type": "AWS::ECR::Repository",
                    "Properties": {
                      "RepositoryName": "%s",
                      "LifecyclePolicy": {"LifecyclePolicyText": "%s"}%s
                    }
                  }%s
                }}
                """;
        String repositoryPolicy = ",\"RepositoryPolicyText\": {\"Version\": \"2012-10-17\", \"Statement\": [{\"Sid\": \"Pull\","
                + " \"Effect\": \"Allow\", \"Principal\": {\"AWS\": \"arn:aws:iam::000000000000:root\"},"
                + " \"Action\": [\"ecr:BatchGetImage\"]}]}";
        String original = lifecycle.formatted(10);
        try (CloudFormationClient cfn = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1);
             EcrClient ecr = AwsTestClients.create(EcrClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stack, template.formatted(stack, original.replace("\"", "\\\""), "", ""),
                    "CREATE_COMPLETE");
            try {
                CfnStackWaits.updateStack(cfn, stack, template.formatted(stack,
                        lifecycle.formatted(3).replace("\"", "\\\""), repositoryPolicy,
                        CfnStackWaits.failingResourceAfter("Repo")), "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(MAPPER.readTree(original),
                        MAPPER.readTree(ecr.getLifecyclePolicy(r -> r.repositoryName(stack)).lifecyclePolicyText()));
                assertThrows(RepositoryPolicyNotFoundException.class,
                        () -> ecr.getRepositoryPolicy(r -> r.repositoryName(stack)));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    private static Map<String, String> tags(EcrClient ecr, Repository repository) {
        return ecr.listTagsForResource(r -> r.resourceArn(repository.repositoryArn()))
                .tags().stream().collect(Collectors.toMap(Tag::key, Tag::value));
    }
}
