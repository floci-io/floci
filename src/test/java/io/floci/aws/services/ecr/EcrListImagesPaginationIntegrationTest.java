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
import software.amazon.awssdk.services.ecr.model.ImageDetail;
import software.amazon.awssdk.services.ecr.model.InvalidParameterException;
import software.amazon.awssdk.services.ecr.model.ListImagesResponse;
import software.amazon.awssdk.services.ecr.model.TagStatus;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class EcrListImagesPaginationIntegrationTest {

    private static final String ACCOUNT = "741650100001";
    private static final Region REGION = Region.EU_CENTRAL_1;
    private static final String DIGEST = "sha256:" + "a".repeat(64);
    private static final String UNTAGGED_DIGEST = "sha256:" + "b".repeat(64);

    @InjectMock
    EcrRegistryManager registryManager;
    @Inject
    StorageFactory storageFactory;
    @Inject
    ObjectMapper mapper;
    @Inject
    EcrService ecrService;

    private EcrImagePaginationFixture fixture;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() throws IOException {
        fixture = new EcrImagePaginationFixture(registryManager, storageFactory, mapper, ACCOUNT, REGION, "page");
    }

    @AfterEach
    void cleanUp() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @Test
    void sdkPagesDistinctTagsEvenWhenTheyShareTheSameDigest() {
        fixture.seed(3, DIGEST);
        ListImagesResponse first = fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1));
        assertEquals(List.of("tag-000"), tags(first));
        assertNotNull(first.nextToken());
        ListImagesResponse second = fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()).registryId(ACCOUNT)
                .maxResults(1).nextToken(first.nextToken()));
        assertEquals(List.of("tag-001"), tags(second));
        assertNotNull(second.nextToken());
        ListImagesResponse last = fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1).nextToken(second.nextToken()));
        assertEquals(List.of("tag-002"), tags(last));
        assertNull(last.nextToken());
        assertEquals(List.of("tag-000", "tag-001", "tag-002"), fixture.client().listImagesPaginator(request -> request
                .repositoryName(fixture.repository()).maxResults(2)).imageIds().stream()
                .map(image -> image.imageTag()).toList());
        assertTrue(first.imageIds().stream().allMatch(image -> DIGEST.equals(image.imageDigest())));
    }

    @Test
    void sdkUsesTheHundredItemDefaultAndAcceptsTheThousandItemMaximum() {
        fixture.seed(101, DIGEST);
        ListImagesResponse first = fixture.client().listImages(request -> request.repositoryName(fixture.repository()));
        assertEquals(100, first.imageIds().size());
        assertNotNull(first.nextToken());
        ListImagesResponse last = fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()).nextToken(first.nextToken()));
        assertEquals(1, last.imageIds().size());
        assertNull(last.nextToken());
        assertEquals(101, fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1000)).imageIds().size());
    }

    @Test
    void sdkFetchesOnlyTheDigestsOnEachReturnedPage() {
        fixture.seed(3, DIGEST);
        ListImagesResponse first = fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1));
        assertEquals(1, fixture.manifestHeads());
        assertNotNull(first.nextToken());
        ListImagesResponse second = fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1).nextToken(first.nextToken()));
        assertEquals(List.of("tag-001"), tags(second));
        assertEquals(2, fixture.manifestHeads());
    }

    @Test
    void sdkRejectsInvalidTokensWithoutFetchingDigests() {
        fixture.seed(3, DIGEST);
        assertThrows(InvalidParameterException.class,
                () -> fixture.client().listImages(request -> request
                        .repositoryName(fixture.repository()).nextToken("%%%%")));
        assertEquals(0, fixture.manifestHeads());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1001})
    void sdkRejectsInvalidPageSizes(int maxResults) {
        assertEquals(400, assertThrows(InvalidParameterException.class,
                () -> fixture.client().listImages(request -> request
                        .repositoryName(fixture.repository()).maxResults(maxResults))).statusCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-token", "%%%%"})
    void sdkRejectsMalformedTokens(String token) {
        assertEquals(400, assertThrows(InvalidParameterException.class,
                () -> fixture.client().listImages(request -> request
                        .repositoryName(fixture.repository()).nextToken(token))).statusCode());
    }

    @Test
    void sdkRejectsTokensFromAnotherRepositoryOrRegion() {
        fixture.seed(2, DIGEST);
        String token = fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1)).nextToken();
        assertNotNull(token);
        String otherRepository = fixture.createRepository(fixture.client(), REGION);
        assertEquals(400, assertThrows(InvalidParameterException.class,
                () -> fixture.client().listImages(request -> request
                        .repositoryName(otherRepository).nextToken(token))).statusCode());
        try (EcrClient otherRegion = fixture.client(Region.EU_WEST_1)) {
            otherRegion.createRepository(request -> request.repositoryName(fixture.repository()));
            fixture.trackRepository(Region.EU_WEST_1, fixture.repository());
            assertEquals(400, assertThrows(InvalidParameterException.class,
                    () -> otherRegion.listImages(request -> request
                            .repositoryName(fixture.repository()).nextToken(token))).statusCode());
        }
    }

    @Test
    void sdkResumesAfterADeletedTagWithoutSkippingTheNextTag() {
        fixture.seed(3, DIGEST);
        ListImagesResponse first = fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1));
        assertEquals(List.of("tag-000"), tags(first));
        assertNotNull(first.nextToken());
        fixture.images().remove("tag-000");
        ListImagesResponse last = fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()).maxResults(2).nextToken(first.nextToken()));
        assertEquals(List.of("tag-001", "tag-002"), tags(last));
        assertNull(last.nextToken());
    }

    @Test
    void sdkListsAnUntaggedImageByDigestAndFiltersByTagStatus() {
        fixture.seed(1, DIGEST);
        fixture.images().put(UNTAGGED_DIGEST, UNTAGGED_DIGEST);
        ecrService.recordImagePush(ACCOUNT, REGION.id(), fixture.repository(), DIGEST, Instant.now());
        ecrService.recordImagePush(ACCOUNT, REGION.id(), fixture.repository(), UNTAGGED_DIGEST, Instant.now());
        assertEquals(List.of(DIGEST + "/tag-000", UNTAGGED_DIGEST + "/null"), listed(null));
        assertEquals(List.of(DIGEST + "/tag-000", UNTAGGED_DIGEST + "/null"), listed(TagStatus.ANY));
        assertEquals(List.of(DIGEST + "/tag-000"), listed(TagStatus.TAGGED));
        assertEquals(List.of(UNTAGGED_DIGEST + "/null"), listed(TagStatus.UNTAGGED));
        List<ImageDetail> details = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository())
                .filter(filter -> filter.tagStatus(TagStatus.UNTAGGED))).imageDetails();
        assertEquals(1, details.size());
        assertEquals(UNTAGGED_DIGEST, details.get(0).imageDigest());
        assertTrue(details.get(0).imageTags().isEmpty());
    }

    @Test
    void sdkReturnsAnEmptyPageWithoutAToken() {
        ListImagesResponse response = fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()));
        assertTrue(response.imageIds().isEmpty());
        assertNull(response.nextToken());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"maxResults\":4294967297", "\"maxResults\":1.5", "\"maxResults\":\"1\"",
            "\"nextToken\":{}", "\"nextToken\":[]"})
    void httpRejectsMalformedPaginationFields(String field) {
        given().header("X-Amz-Target", "AmazonEC2ContainerRegistry_V20150921.ListImages")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20261025/" + REGION.id() + "/ecr/aws4_request")
                .contentType("application/x-amz-json-1.1")
                .body("{\"repositoryName\":\"" + fixture.repository() + "\",\"registryId\":\""
                        + ACCOUNT + "\"," + field + "}")
                .post("/").then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
    }

    private List<String> listed(TagStatus status) {
        return fixture.client().listImages(request -> {
            request.repositoryName(fixture.repository());
            if (status != null) {
                request.filter(filter -> filter.tagStatus(status));
            }
        }).imageIds().stream()
                .map(image -> image.imageDigest() + "/" + image.imageTag()).sorted().toList();
    }

    private static List<String> tags(ListImagesResponse response) {
        return response.imageIds().stream().map(image -> image.imageTag()).toList();
    }
}
