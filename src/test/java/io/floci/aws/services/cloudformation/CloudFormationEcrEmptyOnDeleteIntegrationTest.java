package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EcrImages;
import io.floci.aws.testing.EcrRegistryWarmup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.ImageIdentifier;
import software.amazon.awssdk.services.ecr.model.RepositoryNotFoundException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationEcrEmptyOnDeleteIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {"Repo": {"Type": "AWS::ECR::Repository",
              "Properties": {"RepositoryName": "%s"%s}}}}
            """;

    @Test
    void aRepositoryThatHoldsAnImageFailsTheStackDeleteUnlessEmptyOnDelete() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for the registry data plane");
        EcrRegistryWarmup.warm();
        String name = "ecr-eod-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             EcrClient ecr = AwsTestClients.create(EcrClient.builder(), "test", Region.US_EAST_1)) {
            String stackId = CfnStackWaits.createStack(cfn, name, TEMPLATE.formatted(name, ""), "CREATE_COMPLETE")
                    .stackId();
            try {
                EcrImages.push(ecr, name, "v1");

                cfn.deleteStack(request -> request.stackName(name));
                CfnStackWaits.awaitStatus(cfn, stackId, "DELETE_FAILED");
                StackEvent failed = cfn.describeStackEvents(request -> request.stackName(name)).stackEvents().stream()
                        .filter(event -> "DELETE_FAILED".equals(event.resourceStatusAsString())
                                && "Repo".equals(event.logicalResourceId()))
                        .findFirst().orElseThrow();
                assertTrue(failed.resourceStatusReason().contains("still contains images"), failed.resourceStatusReason());
                assertEquals(1, ecr.listImages(request -> request.repositoryName(name)).imageIds().size(),
                        "the failed delete leaves the image in place");

                ecr.batchDeleteImage(request -> request.repositoryName(name)
                        .imageIds(ImageIdentifier.builder().imageTag("v1").build()));
                CfnStackWaits.deleteStack(cfn, stackId);
                assertThrows(RepositoryNotFoundException.class,
                        () -> ecr.describeRepositories(request -> request.repositoryNames(name)));
            } finally {
                CfnStackWaits.deleteStack(cfn, stackId);
            }
        }
    }

    @Test
    void emptyOnDeleteDeletesTheRepositoryWithItsImages() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker is required for the registry data plane");
        EcrRegistryWarmup.warm();
        String name = "ecr-eod-true-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             EcrClient ecr = AwsTestClients.create(EcrClient.builder(), "test", Region.US_EAST_1)) {
            String stackId = CfnStackWaits.createStack(cfn, name,
                    TEMPLATE.formatted(name, ", \"EmptyOnDelete\": true"), "CREATE_COMPLETE").stackId();
            try {
                EcrImages.push(ecr, name, "v1");
            } finally {
                CfnStackWaits.deleteStack(cfn, stackId);
            }
            assertThrows(RepositoryNotFoundException.class,
                    () -> ecr.describeRepositories(request -> request.repositoryNames(name)));
        }
    }
}
