package io.floci.aws.services.ecr;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecr.registry.RegistryHttpClient;
import io.restassured.RestAssured;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecr.EcrClient;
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
        this.repositoryPrefix = repositoryPrefix;
        this.registry = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.registry.createContext("/v2/", this::registryRequest);
        this.registry.start();
        when(registryManager.tryEnsureStarted()).thenReturn(true);
        when(registryManager.httpClient()).thenReturn(new RegistryHttpClient(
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
