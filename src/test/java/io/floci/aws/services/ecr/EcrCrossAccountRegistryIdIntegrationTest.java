package io.floci.aws.services.ecr;

import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.ImageTagMutability;
import software.amazon.awssdk.services.ecr.model.Repository;
import software.amazon.awssdk.services.ecr.model.RepositoryNotFoundException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class EcrCrossAccountRegistryIdIntegrationTest {

    private static final String OWNER = "741676060011";
    private static final String CALLER = "741676060012";
    private static final String NAME = "cross-account-registry-id";
    private static final Region REGION = Region.US_EAST_1;

    @InjectMock
    EcrRegistryManager registryManager;

    @Test
    void aCallNamingAnotherAccountsRegistryReadsAndChangesThatAccountsRepository() {
        try (EcrClient owner = AwsTestClients.create(EcrClient.builder(), OWNER, REGION);
             EcrClient caller = AwsTestClients.create(EcrClient.builder(), CALLER, REGION)) {
            owner.createRepository(request -> request.repositoryName(NAME));
            try {
                List<Repository> found = caller.describeRepositories(request -> request.registryId(OWNER)
                        .repositoryNames(NAME)).repositories();
                assertEquals(1, found.size());
                assertEquals(OWNER, found.get(0).registryId());
                assertTrue(caller.describeRepositories(request -> request.registryId(OWNER)).repositories()
                        .stream().anyMatch(repository -> NAME.equals(repository.repositoryName())));

                caller.putImageTagMutability(request -> request.registryId(OWNER).repositoryName(NAME)
                        .imageTagMutability(ImageTagMutability.IMMUTABLE));

                assertEquals(ImageTagMutability.IMMUTABLE, owner.describeRepositories(request ->
                        request.repositoryNames(NAME)).repositories().get(0).imageTagMutability());
                assertThrows(RepositoryNotFoundException.class, () -> caller.describeRepositories(request ->
                        request.repositoryNames(NAME)));
                assertTrue(caller.describeRepositories().repositories().stream()
                        .noneMatch(repository -> NAME.equals(repository.repositoryName())));
            } finally {
                owner.deleteRepository(request -> request.repositoryName(NAME));
            }
        }
    }

    @Test
    void aCallNamingAnotherAccountsRegistryDeletesThatAccountsRepository() {
        String name = NAME + "-delete";
        try (EcrClient owner = AwsTestClients.create(EcrClient.builder(), OWNER, REGION);
             EcrClient caller = AwsTestClients.create(EcrClient.builder(), CALLER, REGION)) {
            owner.createRepository(request -> request.repositoryName(name));
            caller.deleteRepository(request -> request.registryId(OWNER).repositoryName(name));
            assertThrows(RepositoryNotFoundException.class, () -> owner.describeRepositories(request ->
                    request.repositoryNames(name)));
        }
    }
}
