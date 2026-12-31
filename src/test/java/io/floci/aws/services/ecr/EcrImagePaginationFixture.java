package io.floci.aws.services.ecr;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecr.registry.RegistryHttpClient;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.DescribeImagesResponse;
import software.amazon.awssdk.services.ecr.model.ImageStatusFilter;
import software.amazon.awssdk.services.ecr.model.ListImagesResponse;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * Loopback Docker Registry v2 fixture shared by ECR image pagination integration tests.
 */
final class EcrImagePaginationFixture implements AutoCloseable {

    private static final String MANIFEST_MEDIA_TYPE = "application/vnd.docker.distribution.manifest.v2+json";
    private static final byte[] MANIFEST_BODY = ("{\"schemaVersion\":2,\"mediaType\":\"" + MANIFEST_MEDIA_TYPE
            + "\",\"config\":{\"size\":10},\"layers\":[{\"size\":20}]}").getBytes(StandardCharsets.UTF_8);

    private final StorageFactory storageFactory;
    private final ObjectMapper mapper;
    private final String account;
    private final Region region;
    private final String repositoryPrefix;
    private final Map<String, String> images = new ConcurrentHashMap<>();
    private final List<SeededRepository> repositories = new ArrayList<>();
    private final AtomicInteger manifestHeads = new AtomicInteger();
    private final AtomicInteger manifestGets = new AtomicInteger();
    private final HttpServer registry;
    private final EcrClient client;
    private final String repository;

    EcrImagePaginationFixture(EcrRegistryManager registryManager, StorageFactory storageFactory,
                              ObjectMapper mapper, String account, Region region,
                              String repositoryPrefix) throws IOException {
        this.storageFactory = storageFactory;
        this.mapper = mapper;
        this.account = account;
        this.region = region;
        this.repositoryPrefix = repositoryPrefix;
        this.registry = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.registry.createContext("/v2/", this::registryRequest);
        this.registry.start();
        when(registryManager.tryEnsureStarted()).thenReturn(true);
        when(registryManager.httpClient()).thenReturn(RegistryHttpClient.withoutCredential(
                "http://127.0.0.1:" + registry.getAddress().getPort()));
        when(registryManager.internalRepoName(anyString(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0) + "/" + call.getArgument(1) + "/" + call.getArgument(2));
        when(registryManager.getRepositoryUri(anyString(), anyString(), anyString()))
                .thenAnswer(call -> "localhost:4566/" + call.getArgument(2));
        this.client = client(region);
        this.repository = createRepository(client, region);
    }

    EcrClient client() {
        return client;
    }

    EcrClient client(Region region) {
        return EcrClient.builder().endpointOverride(URI.create("http://localhost:" + RestAssured.port))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).region(region)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test")))
                .build();
    }

    String repository() {
        return repository;
    }

    String createRepository(EcrClient api, Region region) {
        String name = repositoryPrefix + "-" + UUID.randomUUID();
        api.createRepository(request -> request.repositoryName(name));
        trackRepository(region, name);
        return name;
    }

    void trackRepository(Region region, String name) {
        repositories.add(new SeededRepository(region, name));
    }

    Map<String, String> images() {
        return images;
    }

    int manifestHeads() {
        return manifestHeads.get();
    }

    int manifestGets() {
        return manifestGets.get();
    }

    void seed(int count, String sharedDigest) {
        IntStream.range(0, count).forEach(index -> images.put("tag-%03d".formatted(index), sharedDigest));
    }

    void seedDistinct(int count) {
        IntStream.range(0, count).forEach(index -> images.put("tag-%03d".formatted(index),
                "sha256:%064x".formatted(index + 1)));
    }

    /**
     * The {@code digest/tag} of every image a tag and image status filter pair leaves, sorted, so a test can
     * compare a listing with an expected set without depending on the registry's tag order. A filter field
     * left null stays out of the request, which keeps an omitted filter from reading as an empty one.
     */
    List<String> listed(TagStatus tagStatus, ImageStatusFilter imageStatus) {
        return client().listImages(request -> {
            request.repositoryName(repository());
            if (tagStatus != null || imageStatus != null) {
                request.filter(filter -> filter.tagStatus(tagStatus).imageStatus(imageStatus));
            }
        }).imageIds().stream().map(image -> image.imageDigest() + "/" + image.imageTag()).sorted().toList();
    }

    /** The tags in listing order, which is what a page or a token is judged against. */
    List<String> tags(ListImagesResponse response) {
        return response.imageIds().stream().map(image -> image.imageTag()).toList();
    }

    /** The first tag of each described image, the shape these fixtures seed every image with. */
    List<String> tags(DescribeImagesResponse response) {
        return response.imageDetails().stream().map(detail -> detail.imageTags().get(0)).toList();
    }

    /**
     * One unsigned request, for the page and filter fields the SDK builders refuse to send. The account and
     * region come from the fixture, so a request carries the same identity as the client under test.
     */
    Response raw(String action, String body) {
        return given().header("X-Amz-Target", "AmazonEC2ContainerRegistry_V20150921." + action)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account + "/20261025/"
                        + region.id() + "/ecr/aws4_request")
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .post("/");
    }

    @Override
    public void close() {
        AccountAwareStorageBackend<Repository> store = storageFactory.create("ecr", "repositories.json",
                new TypeReference<Map<String, Repository>>() {});
        repositories.forEach(repo -> store.deleteForAccount(account,
                repo.region().id() + "::" + account + "::" + repo.name()));
        client.close();
        registry.stop(0);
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
                manifestHeads.incrementAndGet();
                String digest = images.get(reference);
                if (digest != null) {
                    exchange.getResponseHeaders().set("Docker-Content-Digest", digest);
                }
                exchange.sendResponseHeaders(digest != null ? 200 : 404, -1);
            }
        }
    }

    private record SeededRepository(Region region, String name) {}
}
