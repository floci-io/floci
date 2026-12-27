package io.floci.aws.services.ecr;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.GetLifecyclePolicyPreviewResponse;
import software.amazon.awssdk.services.ecr.model.InvalidParameterException;
import software.amazon.awssdk.services.ecr.model.LifecyclePolicyNotFoundException;
import software.amazon.awssdk.services.ecr.model.LifecyclePolicyPreviewNotFoundException;
import software.amazon.awssdk.services.ecr.model.LifecyclePolicyPreviewStatus;
import software.amazon.awssdk.services.ecr.model.RepositoryNotFoundException;
import software.amazon.awssdk.services.ecr.model.StartLifecyclePolicyPreviewResponse;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * StartLifecyclePolicyPreview and GetLifecyclePolicyPreview through the SDK, against the loopback registry of
 * {@link EcrImagePaginationFixture} holding no image, so no Docker is needed. What a preview lists is covered against a
 * registry holding images by {@link EcrLifecycleSweepTest}.
 */
@QuarkusTest
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcrLifecyclePolicyPreviewIntegrationTest {

    private static final String ACCOUNT = "741650100004";
    private static final Region REGION = Region.US_EAST_1;
    private static final String POLICY = "{\"rules\":[{\"rulePriority\":1,\"description\":\"Expire images older than "
            + "14 days\",\"selection\":{\"tagStatus\":\"untagged\",\"countType\":\"sinceImagePushed\","
            + "\"countUnit\":\"days\",\"countNumber\":14},\"action\":{\"type\":\"expire\"}}]}";

    @InjectMock
    EcrRegistryManager registryManager;
    @Inject
    StorageFactory storageFactory;
    @Inject
    ObjectMapper mapper;

    private EcrImagePaginationFixture fixture;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() throws IOException {
        fixture = new EcrImagePaginationFixture(registryManager, storageFactory, mapper, ACCOUNT, REGION,
                "lifecycle-preview");
    }

    @AfterEach
    void cleanUp() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void aPreviewStartsAndTheWaiterSeesItComplete() {
        String repository = fixture.repository();
        EcrClient client = fixture.client();
        StartLifecyclePolicyPreviewResponse started = client.startLifecyclePolicyPreview(
                request -> request.repositoryName(repository).lifecyclePolicyText(POLICY));

        assertEquals(repository, started.repositoryName());
        assertEquals(POLICY, started.lifecyclePolicyText());
        assertEquals(LifecyclePolicyPreviewStatus.IN_PROGRESS, started.status());

        GetLifecyclePolicyPreviewResponse preview = client.waiter().waitUntilLifecyclePolicyPreviewComplete(
                request -> request.repositoryName(repository)).matched().response().orElseThrow();
        assertEquals(LifecyclePolicyPreviewStatus.COMPLETE, preview.status());
        assertEquals(POLICY, preview.lifecyclePolicyText());
        assertTrue(preview.previewResults().isEmpty());
        assertEquals(0, preview.summary().expiringImageTotalCount());
        assertThrows(LifecyclePolicyNotFoundException.class, () -> client.getLifecyclePolicy(
                request -> request.repositoryName(repository)), "a preview leaves the repository without a policy");
    }

    @Test
    void aPreviewNeedsAPolicyAndARepository() {
        String repository = fixture.repository();
        EcrClient client = fixture.client();
        LifecyclePolicyPreviewNotFoundException none = assertThrows(LifecyclePolicyPreviewNotFoundException.class,
                () -> client.getLifecyclePolicyPreview(request -> request.repositoryName(repository)));
        assertEquals("Lifecycle policy preview does not exist for the repository with name '" + repository
                + "' in the registry with id '" + ACCOUNT + "'", none.awsErrorDetails().errorMessage());
        assertThrows(LifecyclePolicyNotFoundException.class, () -> client.startLifecyclePolicyPreview(
                request -> request.repositoryName(repository)));
        assertThrows(RepositoryNotFoundException.class, () -> client.startLifecyclePolicyPreview(
                request -> request.repositoryName(repository + "-missing").lifecyclePolicyText(POLICY)));
    }

    @Test
    void theModelsConstraintsAreChecked() {
        String repository = fixture.repository();
        EcrClient client = fixture.client();
        InvalidParameterException badToken = assertThrows(InvalidParameterException.class,
                () -> client.getLifecyclePolicyPreview(request -> request.repositoryName(repository)
                        .nextToken("not-a-token")), "a bad token is refused before the preview is looked up");
        assertEquals("Invalid parameter at 'NextToken' failed to satisfy constraint: 'Invalid next token provided'",
                badToken.awsErrorDetails().errorMessage());

        client.startLifecyclePolicyPreview(request -> request.repositoryName(repository).lifecyclePolicyText(POLICY));

        InvalidParameterException shortText = assertThrows(InvalidParameterException.class,
                () -> client.startLifecyclePolicyPreview(
                        request -> request.repositoryName(repository).lifecyclePolicyText("{\"rules\":[]}")));
        assertTrue(shortText.awsErrorDetails().errorMessage().contains("lifecyclePolicyText"),
                shortText.awsErrorDetails().errorMessage());
        InvalidParameterException page = assertThrows(InvalidParameterException.class,
                () -> client.getLifecyclePolicyPreview(request -> request.repositoryName(repository)
                        .maxResults(101)));
        assertTrue(page.awsErrorDetails().errorMessage().contains("maxResults"),
                page.awsErrorDetails().errorMessage());
        InvalidParameterException both = assertThrows(InvalidParameterException.class,
                () -> client.getLifecyclePolicyPreview(request -> request.repositoryName(repository)
                        .imageIds(id -> id.imageTag("latest")).maxResults(1)));
        assertEquals("Invalid parameter at 'MaxResults' failed to satisfy constraint: 'Cannot provide MaxResults if "
                + "providing ImageIds'", both.awsErrorDetails().errorMessage());
    }
}
