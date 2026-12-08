package io.floci.aws.services.ecr;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.DescribeImagesResponse;
import software.amazon.awssdk.services.ecr.model.ImageDetail;
import software.amazon.awssdk.services.ecr.model.InvalidParameterException;
import software.amazon.awssdk.services.ecr.model.TagStatus;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class EcrDescribeImagesPaginationIntegrationTest {

    private static final String ACCOUNT = "741650100002";
    private static final Region REGION = Region.EU_CENTRAL_1;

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
        fixture = new EcrImagePaginationFixture(registryManager, storageFactory, mapper,
                ACCOUNT, REGION, "describe-page");
    }

    @AfterEach
    void cleanUp() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void sdkPagesImageDetailsWithMaxResultsAndPaginator() {
        fixture.seedDistinct(3);
        DescribeImagesResponse first = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1));
        assertEquals(List.of("tag-000"), tags(first));
        assertNotNull(first.nextToken());

        DescribeImagesResponse second = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()).registryId(ACCOUNT).maxResults(1).nextToken(first.nextToken()));
        assertEquals(List.of("tag-001"), tags(second));
        assertNotNull(second.nextToken());

        DescribeImagesResponse last = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1).nextToken(second.nextToken()));
        assertEquals(List.of("tag-002"), tags(last));
        assertNull(last.nextToken());

        List<String> paginated = fixture.client().describeImagesPaginator(request -> request
                .repositoryName(fixture.repository()).maxResults(2)).imageDetails().stream()
                .map(detail -> detail.imageTags().get(0)).toList();
        assertEquals(List.of("tag-000", "tag-001", "tag-002"), paginated);
    }

    @Test
    void sdkUsesTheHundredItemDefaultAndAcceptsTheThousandItemMaximum() {
        fixture.seedDistinct(101);
        DescribeImagesResponse first = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()));
        assertEquals(100, first.imageDetails().size());
        assertNotNull(first.nextToken());

        DescribeImagesResponse last = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()).nextToken(first.nextToken()));
        assertEquals(1, last.imageDetails().size());
        assertNull(last.nextToken());

        DescribeImagesResponse all = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1000));
        assertEquals(101, all.imageDetails().size());
        assertNull(all.nextToken());
    }

    @Test
    void sdkFetchesOnlyTheManifestsOnEachReturnedPage() {
        fixture.seedDistinct(3);
        DescribeImagesResponse first = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1));
        assertEquals(1, fixture.manifestGets());
        assertNotNull(first.nextToken());

        DescribeImagesResponse second = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1).nextToken(first.nextToken()));
        assertEquals(List.of("tag-001"), tags(second));
        assertEquals(2, fixture.manifestGets());
    }

    @Test
    void sdkRejectsExplicitImageIdsCombinedWithPaginationAndPreservesExplicitLookup() {
        fixture.seedDistinct(3);
        DescribeImagesResponse explicit = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()).imageIds(id -> id.imageTag("tag-001")));
        assertEquals(List.of("tag-001"), tags(explicit));
        assertNull(explicit.nextToken());

        String token = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1)).nextToken();
        assertNotNull(token);

        assertEquals(400, assertThrows(InvalidParameterException.class, () -> fixture.client().describeImages(
                request -> request.repositoryName(fixture.repository())
                        .imageIds(id -> id.imageTag("tag-000")).maxResults(1))).statusCode());
        assertEquals(400, assertThrows(InvalidParameterException.class, () -> fixture.client().describeImages(
                request -> request.repositoryName(fixture.repository())
                        .imageIds(id -> id.imageTag("tag-000")).nextToken(token))).statusCode());
        assertEquals(400, assertThrows(InvalidParameterException.class, () -> fixture.client().describeImages(
                request -> request.repositoryName(fixture.repository())
                        .imageIds(id -> id.imageTag("tag-000")).maxResults(1).nextToken(token))).statusCode());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1001})
    void sdkRejectsInvalidPageSizes(int maxResults) {
        assertEquals(400, assertThrows(InvalidParameterException.class,
                () -> fixture.client().describeImages(request -> request
                        .repositoryName(fixture.repository()).maxResults(maxResults))).statusCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not-a-token", "%%%%"})
    void sdkRejectsMalformedAndEmptyTokensWithoutFetchingManifests(String token) {
        fixture.seedDistinct(3);
        assertEquals(400, assertThrows(InvalidParameterException.class,
                () -> fixture.client().describeImages(request -> request
                        .repositoryName(fixture.repository()).nextToken(token))).statusCode());
        assertEquals(0, fixture.manifestGets());
    }

    @Test
    void sdkRejectsTokensFromAnotherRepositoryRegionFilterOrAction() {
        fixture.seedDistinct(2);
        String token = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1)).nextToken();
        assertNotNull(token);

        String otherRepository = fixture.createRepository(fixture.client(), REGION);
        assertEquals(400, assertThrows(InvalidParameterException.class,
                () -> fixture.client().describeImages(request -> request
                        .repositoryName(otherRepository).nextToken(token))).statusCode());

        assertEquals(400, assertThrows(InvalidParameterException.class,
                () -> fixture.client().describeImages(request -> request.repositoryName(fixture.repository())
                        .filter(filter -> filter.tagStatus(TagStatus.TAGGED)).nextToken(token))).statusCode());

        String listImagesToken = fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1)).nextToken();
        assertNotNull(listImagesToken);
        assertEquals(400, assertThrows(InvalidParameterException.class,
                () -> fixture.client().describeImages(request -> request
                        .repositoryName(fixture.repository()).nextToken(listImagesToken))).statusCode());

        try (EcrClient otherRegion = fixture.client(Region.EU_WEST_1)) {
            otherRegion.createRepository(request -> request.repositoryName(fixture.repository()));
            fixture.trackRepository(Region.EU_WEST_1, fixture.repository());
            assertEquals(400, assertThrows(InvalidParameterException.class,
                    () -> otherRegion.describeImages(request -> request
                            .repositoryName(fixture.repository()).nextToken(token))).statusCode());
        }
    }

    @Test
    void sdkResumesAfterADeletedTagWithoutSkippingTheNextTag() {
        fixture.seedDistinct(3);
        DescribeImagesResponse first = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1));
        assertEquals(List.of("tag-000"), tags(first));
        assertNotNull(first.nextToken());

        fixture.images().remove("tag-000");

        DescribeImagesResponse last = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()).maxResults(2).nextToken(first.nextToken()));
        assertEquals(List.of("tag-001", "tag-002"), tags(last));
        assertNull(last.nextToken());
    }

    @Test
    void sdkReturnsAnEmptyPageWithoutAToken() {
        DescribeImagesResponse response = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()));
        assertTrue(response.imageDetails().isEmpty());
        assertNull(response.nextToken());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"maxResults\":4294967297", "\"maxResults\":1.5", "\"maxResults\":\"1\"",
            "\"nextToken\":{}", "\"nextToken\":[]"})
    void httpRejectsMalformedPaginationFields(String field) {
        given().header("X-Amz-Target", "AmazonEC2ContainerRegistry_V20150921.DescribeImages")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20261206/" + REGION.id() + "/ecr/aws4_request")
                .contentType("application/x-amz-json-1.1")
                .body("{\"repositoryName\":\"" + fixture.repository() + "\",\"registryId\":\""
                        + ACCOUNT + "\"," + field + "}")
                .post("/").then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
    }

    private static List<String> tags(DescribeImagesResponse response) {
        return response.imageDetails().stream()
                .map(ImageDetail::imageTags)
                .map(list -> list.get(0))
                .toList();
    }
}
