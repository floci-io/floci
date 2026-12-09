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
import software.amazon.awssdk.services.ecr.model.DescribeImagesResponse;
import software.amazon.awssdk.services.ecr.model.ImageDetail;
import software.amazon.awssdk.services.ecr.model.ImageStatus;
import software.amazon.awssdk.services.ecr.model.ImageStatusFilter;
import software.amazon.awssdk.services.ecr.model.InvalidParameterException;
import software.amazon.awssdk.services.ecr.model.ListImagesResponse;
import software.amazon.awssdk.services.ecr.model.TagStatus;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class EcrImageStatusFilterIntegrationTest {

    private static final String ACCOUNT = "741650100003";
    private static final Region REGION = Region.EU_WEST_2;
    private static final String DIGEST = "sha256:" + "c".repeat(64);
    private static final String UNTAGGED_DIGEST = "sha256:" + "d".repeat(64);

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
        fixture = new EcrImagePaginationFixture(registryManager, storageFactory, mapper,
                ACCOUNT, REGION, "status");
    }

    @AfterEach
    void cleanUp() {
        if (fixture != null) {
            fixture.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "ANY"})
    void sdkListsEveryImageUnderTheStatusesAnImageCanHave(String status) {
        fixture.seed(2, DIGEST);
        ListImagesResponse response = fixture.client().listImages(request -> request
                .repositoryName(fixture.repository())
                .filter(filter -> filter.imageStatus(ImageStatusFilter.fromValue(status))));
        assertEquals(List.of("tag-000", "tag-001"), tags(response));
        assertNull(response.nextToken());
    }

    /**
     * Floci keeps every image in standard storage, so the archived statuses match nothing. Reading them
     * as the whole repository hands a sweep for archived images the active ones instead.
     */
    @ParameterizedTest
    @ValueSource(strings = {"ARCHIVED", "ACTIVATING"})
    void sdkListsNothingForTheStatusesNoImageCanHave(String status) {
        fixture.seed(2, DIGEST);
        ListImagesResponse response = fixture.client().listImages(request -> request
                .repositoryName(fixture.repository())
                .filter(filter -> filter.imageStatus(ImageStatusFilter.fromValue(status))));
        assertTrue(response.imageIds().isEmpty());
        assertNull(response.nextToken());
        assertEquals(0, fixture.manifestHeads());
    }

    @Test
    void sdkDescribesNothingForTheStatusesNoImageCanHave() {
        fixture.seedDistinct(2);
        DescribeImagesResponse archived = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository())
                .filter(filter -> filter.imageStatus(ImageStatusFilter.ARCHIVED)));
        assertTrue(archived.imageDetails().isEmpty());
        assertNull(archived.nextToken());
        assertEquals(0, fixture.manifestGets());
    }

    @Test
    void theStatusFilterNarrowsTogetherWithTheTagFilter() {
        fixture.seed(1, DIGEST);
        fixture.images().put(UNTAGGED_DIGEST, UNTAGGED_DIGEST);
        ecrService.recordImagePush(ACCOUNT, REGION.id(), fixture.repository(), DIGEST, Instant.now());
        ecrService.recordImagePush(ACCOUNT, REGION.id(), fixture.repository(), UNTAGGED_DIGEST, Instant.now());
        assertEquals(List.of(DIGEST + "/tag-000"), listed(TagStatus.TAGGED, ImageStatusFilter.ACTIVE));
        assertEquals(List.of(DIGEST + "/tag-000", UNTAGGED_DIGEST + "/null"),
                listed(TagStatus.ANY, ImageStatusFilter.ANY));
        assertTrue(listed(TagStatus.TAGGED, ImageStatusFilter.ARCHIVED).isEmpty());
        assertTrue(listed(TagStatus.ANY, ImageStatusFilter.ARCHIVED).isEmpty());
        assertEquals(List.of(UNTAGGED_DIGEST + "/null"), listed(TagStatus.UNTAGGED, ImageStatusFilter.ANY));
    }

    /** The status is part of the response the filter reads, so a described image reports it. */
    @Test
    void sdkReportsEachDescribedImageAsActive() {
        fixture.seedDistinct(2);
        List<ImageDetail> details = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository())).imageDetails();
        assertEquals(2, details.size());
        assertEquals(List.of(ImageStatus.ACTIVE, ImageStatus.ACTIVE),
                details.stream().map(ImageDetail::imageStatus).toList());
    }

    /** A token names a position in one status-filtered listing, so another status cannot read it back. */
    @Test
    void tokensCarryTheStatusFilterThatMintedThem() {
        fixture.seed(3, DIGEST);
        String token = fixture.client().listImages(request -> request.repositoryName(fixture.repository())
                .maxResults(1).filter(filter -> filter.imageStatus(ImageStatusFilter.ACTIVE))).nextToken();
        assertNotNull(token);
        assertEquals(List.of("tag-001"), tags(fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1).nextToken(token))));
        assertEquals(List.of("tag-001"), tags(fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1).nextToken(token)
                .filter(filter -> filter.imageStatus(ImageStatusFilter.ANY)))));
        assertThrows(InvalidParameterException.class, () -> fixture.client().listImages(request -> request
                .repositoryName(fixture.repository()).maxResults(1).nextToken(token)
                .filter(filter -> filter.imageStatus(ImageStatusFilter.ARCHIVED))));
    }

    /** Explicit ids skip the filters, as `tagStatus` already does, so a status cannot hide a named image. */
    @Test
    void explicitImageIdsAreDescribedWhateverTheStatusFilterAsks() {
        fixture.seed(1, DIGEST);
        DescribeImagesResponse response = fixture.client().describeImages(request -> request
                .repositoryName(fixture.repository()).imageIds(id -> id.imageTag("tag-000"))
                .filter(filter -> filter.imageStatus(ImageStatusFilter.ARCHIVED)));
        assertEquals(List.of(DIGEST), response.imageDetails().stream()
                .map(ImageDetail::imageDigest).toList());
    }

    @ParameterizedTest
    @ValueSource(strings = {"BOGUE", "archived", ""})
    void httpRejectsAnImageStatusOutsideTheModel(String status) {
        fixture.seed(1, DIGEST);
        given().header("X-Amz-Target", "AmazonEC2ContainerRegistry_V20150921.ListImages")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20261025/" + REGION.id() + "/ecr/aws4_request")
                .contentType("application/x-amz-json-1.1")
                .body("{\"repositoryName\":\"" + fixture.repository() + "\","
                        + "\"filter\":{\"imageStatus\":\"" + status + "\"}}")
                .post("/").then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
    }

    @Test
    void httpKeepsARepositoryWideListForAnEmptyFilter() {
        fixture.seed(2, DIGEST);
        given().header("X-Amz-Target", "AmazonEC2ContainerRegistry_V20150921.ListImages")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20261025/" + REGION.id() + "/ecr/aws4_request")
                .contentType("application/x-amz-json-1.1")
                .body("{\"repositoryName\":\"" + fixture.repository() + "\",\"filter\":{}}")
                .post("/").then().statusCode(200)
                .body("imageIds.imageTag", contains("tag-000", "tag-001"));
    }

    private List<String> listed(TagStatus tagStatus, ImageStatusFilter imageStatus) {
        return fixture.client().listImages(request -> request.repositoryName(fixture.repository())
                .filter(filter -> filter.tagStatus(tagStatus).imageStatus(imageStatus))).imageIds().stream()
                .map(image -> image.imageDigest() + "/" + image.imageTag()).sorted().toList();
    }

    private static List<String> tags(ListImagesResponse response) {
        return response.imageIds().stream().map(image -> image.imageTag()).toList();
    }
}
