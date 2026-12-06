package io.floci.aws.services.ecr;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecr.registry.RegistryHttpClient;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.DescribeImagesResponse;
import software.amazon.awssdk.services.ecr.model.ImageDetail;
import software.amazon.awssdk.services.ecr.model.InvalidParameterException;
import software.amazon.awssdk.services.ecr.model.TagStatus;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@QuarkusTest
class EcrDescribeImagesPaginationIntegrationTest {

    private static final String ACCOUNT = "741650100002";
    private static final Region REGION = Region.EU_CENTRAL_1;
    private static final String MANIFEST_MEDIA_TYPE = "application/vnd.docker.distribution.manifest.v2+json";
    private static final byte[] MANIFEST_BODY = ("{\"schemaVersion\":2,\"mediaType\":\"" + MANIFEST_MEDIA_TYPE
            + "\",\"config\":{\"size\":10},\"layers\":[{\"size\":20}]}").getBytes(StandardCharsets.UTF_8);

    @InjectMock
    EcrRegistryManager registryManager;
    @Inject
    StorageFactory storageFactory;
    @Inject
    ObjectMapper mapper;

    private final Map<String, String> images = new ConcurrentHashMap<>();
    private final List<SeededRepository> repositories = new ArrayList<>();
    private final AtomicInteger manifestGets = new AtomicInteger();
    private HttpServer registry;
    private EcrClient client;
    private String repository;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() throws IOException {
        registry = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        registry.createContext("/v2/", this::registryRequest);
        registry.start();
        when(registryManager.tryEnsureStarted()).thenReturn(true);
        when(registryManager.httpClient()).thenReturn(new RegistryHttpClient(
                "http://127.0.0.1:" + registry.getAddress().getPort()));
        when(registryManager.internalRepoName(anyString(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0) + "/" + call.getArgument(1) + "/" + call.getArgument(2));
        when(registryManager.getRepositoryUri(anyString(), anyString(), anyString()))
                .thenAnswer(call -> "localhost:4566/" + call.getArgument(2));
        client = client(REGION);
        repository = createRepository(client, REGION);
    }

    @AfterEach
    void cleanUp() {
        AccountAwareStorageBackend<Repository> store = storageFactory.create("ecr", "repositories.json",
                new TypeReference<Map<String, Repository>>() {});
        repositories.forEach(repo -> store.deleteForAccount(ACCOUNT,
                repo.region().id() + "::" + ACCOUNT + "::" + repo.name()));
        if (client != null) {
            client.close();
        }
        if (registry != null) {
            registry.stop(0);
        }
    }

    @Test
    void sdkPagesImageDetailsWithMaxResultsAndPaginator() {
        seed(3);
        DescribeImagesResponse first = client.describeImages(request -> request
                .repositoryName(repository).maxResults(1));
        assertEquals(List.of("tag-000"), tags(first));
        assertNotNull(first.nextToken());

        DescribeImagesResponse second = client.describeImages(request -> request
                .repositoryName(repository).registryId(ACCOUNT).maxResults(1).nextToken(first.nextToken()));
        assertEquals(List.of("tag-001"), tags(second));
        assertNotNull(second.nextToken());

        DescribeImagesResponse last = client.describeImages(request -> request
                .repositoryName(repository).maxResults(1).nextToken(second.nextToken()));
        assertEquals(List.of("tag-002"), tags(last));
        assertNull(last.nextToken());

        List<String> paginated = client.describeImagesPaginator(request -> request
                .repositoryName(repository).maxResults(2)).imageDetails().stream()
                .map(detail -> detail.imageTags().get(0)).toList();
        assertEquals(List.of("tag-000", "tag-001", "tag-002"), paginated);
    }

    @Test
    void sdkUsesTheHundredItemDefaultAndAcceptsTheThousandItemMaximum() {
        seed(101);
        DescribeImagesResponse first = client.describeImages(request -> request.repositoryName(repository));
        assertEquals(100, first.imageDetails().size());
        assertNotNull(first.nextToken());

        DescribeImagesResponse last = client.describeImages(request -> request
                .repositoryName(repository).nextToken(first.nextToken()));
        assertEquals(1, last.imageDetails().size());
        assertNull(last.nextToken());

        DescribeImagesResponse all = client.describeImages(request -> request
                .repositoryName(repository).maxResults(1000));
        assertEquals(101, all.imageDetails().size());
        assertNull(all.nextToken());
    }

    @Test
    void sdkFetchesOnlyTheManifestsOnEachReturnedPage() {
        seed(3);
        DescribeImagesResponse first = client.describeImages(request -> request
                .repositoryName(repository).maxResults(1));
        assertEquals(1, manifestGets.get());
        assertNotNull(first.nextToken());

        DescribeImagesResponse second = client.describeImages(request -> request
                .repositoryName(repository).maxResults(1).nextToken(first.nextToken()));
        assertEquals(List.of("tag-001"), tags(second));
        assertEquals(2, manifestGets.get());
    }

    @Test
    void sdkRejectsExplicitImageIdsCombinedWithPaginationAndPreservesExplicitLookup() {
        seed(3);
        DescribeImagesResponse explicit = client.describeImages(request -> request
                .repositoryName(repository).imageIds(id -> id.imageTag("tag-001")));
        assertEquals(List.of("tag-001"), tags(explicit));
        assertNull(explicit.nextToken());

        String token = client.describeImages(request -> request
                .repositoryName(repository).maxResults(1)).nextToken();
        assertNotNull(token);

        assertEquals(400, assertThrows(InvalidParameterException.class, () -> client.describeImages(request -> request
                .repositoryName(repository).imageIds(id -> id.imageTag("tag-000")).maxResults(1))).statusCode());
        assertEquals(400, assertThrows(InvalidParameterException.class, () -> client.describeImages(request -> request
                .repositoryName(repository).imageIds(id -> id.imageTag("tag-000")).nextToken(token))).statusCode());
        assertEquals(400, assertThrows(InvalidParameterException.class, () -> client.describeImages(request -> request
                .repositoryName(repository).imageIds(id -> id.imageTag("tag-000"))
                .maxResults(1).nextToken(token))).statusCode());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 1001})
    void sdkRejectsInvalidPageSizes(int maxResults) {
        assertEquals(400, assertThrows(InvalidParameterException.class,
                () -> client.describeImages(request -> request.repositoryName(repository).maxResults(maxResults)))
                .statusCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not-a-token", "%%%%"})
    void sdkRejectsMalformedAndEmptyTokensWithoutFetchingManifests(String token) {
        seed(3);
        assertEquals(400, assertThrows(InvalidParameterException.class,
                () -> client.describeImages(request -> request.repositoryName(repository).nextToken(token)))
                .statusCode());
        assertEquals(0, manifestGets.get());
    }

    @Test
    void sdkRejectsTokensFromAnotherRepositoryRegionFilterOrAction() {
        seed(2);
        String token = client.describeImages(request -> request
                .repositoryName(repository).maxResults(1)).nextToken();
        assertNotNull(token);

        String otherRepository = createRepository(client, REGION);
        assertEquals(400, assertThrows(InvalidParameterException.class,
                () -> client.describeImages(request -> request.repositoryName(otherRepository).nextToken(token)))
                .statusCode());

        assertEquals(400, assertThrows(InvalidParameterException.class,
                () -> client.describeImages(request -> request.repositoryName(repository)
                        .filter(filter -> filter.tagStatus(TagStatus.TAGGED)).nextToken(token)))
                .statusCode());

        String listImagesToken = client.listImages(request -> request
                .repositoryName(repository).maxResults(1)).nextToken();
        assertNotNull(listImagesToken);
        assertEquals(400, assertThrows(InvalidParameterException.class,
                () -> client.describeImages(request -> request.repositoryName(repository).nextToken(listImagesToken)))
                .statusCode());

        try (EcrClient otherRegion = client(Region.EU_WEST_1)) {
            otherRegion.createRepository(request -> request.repositoryName(repository));
            repositories.add(new SeededRepository(Region.EU_WEST_1, repository));
            assertEquals(400, assertThrows(InvalidParameterException.class,
                    () -> otherRegion.describeImages(request -> request.repositoryName(repository).nextToken(token)))
                    .statusCode());
        }
    }

    @Test
    void sdkResumesAfterADeletedTagWithoutSkippingTheNextTag() {
        seed(3);
        DescribeImagesResponse first = client.describeImages(request -> request
                .repositoryName(repository).maxResults(1));
        assertEquals(List.of("tag-000"), tags(first));
        assertNotNull(first.nextToken());

        images.remove("tag-000");

        DescribeImagesResponse last = client.describeImages(request -> request
                .repositoryName(repository).maxResults(2).nextToken(first.nextToken()));
        assertEquals(List.of("tag-001", "tag-002"), tags(last));
        assertNull(last.nextToken());
    }

    @Test
    void sdkReturnsAnEmptyPageWithoutAToken() {
        DescribeImagesResponse response = client.describeImages(request -> request.repositoryName(repository));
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
                .body("{\"repositoryName\":\"" + repository + "\",\"registryId\":\"" + ACCOUNT + "\"," + field + "}")
                .post("/").then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
    }

    private String createRepository(EcrClient api, Region region) {
        String name = "describe-page-" + UUID.randomUUID();
        api.createRepository(request -> request.repositoryName(name));
        repositories.add(new SeededRepository(region, name));
        return name;
    }

    private void seed(int count) {
        IntStream.range(0, count).forEach(index -> images.put("tag-%03d".formatted(index),
                "sha256:%064x".formatted(index + 1)));
    }

    private void registryRequest(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            String reference = path.substring(path.lastIndexOf('/') + 1);
            if ("GET".equals(exchange.getRequestMethod())) {
                if (path.contains("/manifests/")) {
                    manifestGets.incrementAndGet();
                    String digest = images.get(reference);
                    if (digest == null) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    exchange.getResponseHeaders().set("Docker-Content-Digest", digest);
                    exchange.getResponseHeaders().set("Content-Type", MANIFEST_MEDIA_TYPE);
                    exchange.sendResponseHeaders(200, MANIFEST_BODY.length);
                    exchange.getResponseBody().write(MANIFEST_BODY);
                    return;
                }
                Map<String, Object> body = path.endsWith("/tags/list")
                        ? Map.of("tags", images.keySet().stream().filter(key -> !key.startsWith("sha256:"))
                                .sorted(Comparator.reverseOrder()).toList())
                        : Map.of("repositories", List.of());
                byte[] bytes = mapper.writeValueAsBytes(body);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } else {
                String digest = images.get(reference);
                if (digest != null) {
                    exchange.getResponseHeaders().set("Docker-Content-Digest", digest);
                }
                exchange.sendResponseHeaders(digest != null ? 200 : 404, -1);
            }
        }
    }

    private static List<String> tags(DescribeImagesResponse response) {
        return response.imageDetails().stream()
                .map(ImageDetail::imageTags)
                .map(list -> list.get(0))
                .toList();
    }

    private static EcrClient client(Region region) {
        return EcrClient.builder().endpointOverride(URI.create("http://localhost:" + RestAssured.port))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).region(region)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCOUNT, "test")))
                .build();
    }

    private record SeededRepository(Region region, String name) {}
}
