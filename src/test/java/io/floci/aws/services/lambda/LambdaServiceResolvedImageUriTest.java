package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecr.EcrService.DescribeImagesResult;
import io.floci.aws.services.ecr.model.ImageDetail;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** Code.ResolvedImageUri pins an image function's repository to the digest its tag had at deployment. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaServiceResolvedImageUriTest {

    private static final String REGION = "us-east-1";
    private static final String REPO_URI = "000000000000.dkr.ecr.us-east-1.localhost:4566/app";
    private static final String DIGEST = "sha256:" + "ab".repeat(32);

    private LambdaService service;
    private EcrService ecr;
    private LambdaController controller;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        RegionResolver regionResolver = new RegionResolver(REGION, "000000000000");
        ecr = mock(EcrService.class);
        service = new LambdaService(new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>()),
                new WarmPool(), new CodeStore(Path.of("target/test-data/lambda-code")), new ZipExtractor(), null,
                regionResolver, storageFactory, null, ecr);
        controller = new LambdaController(service, regionResolver, new ObjectMapper(), null, null);
    }

    private void imageHasDigest(String digest) {
        ImageDetail detail = new ImageDetail();
        detail.setImageDigest(digest);
        when(ecr.describeImages(anyString(), any(), anyString(), anyString()))
                .thenReturn(new DescribeImagesResult(List.of(detail), List.of()));
    }

    private Map<String, Object> imageRequest(String uri) {
        return new HashMap<>(Map.of("FunctionName", "img-fn", "PackageType", "Image",
                "Role", "arn:aws:iam::000000000000:role/r", "Code", new HashMap<>(Map.of("ImageUri", uri))));
    }

    private JsonNode getFunctionCode() throws Exception {
        return getFunctionCode(null);
    }

    private JsonNode getFunctionCode(String qualifier) throws Exception {
        Response response = controller.getFunction(mock(HttpHeaders.class), mock(UriInfo.class), "img-fn", qualifier);
        return new ObjectMapper().valueToTree(response.getEntity()).get("Code");
    }

    @Test
    void createPinsTheRepositoryToTheTagsDigestAndKeepsImageUriAsGiven() throws Exception {
        imageHasDigest(DIGEST);
        service.createFunction(REGION, imageRequest(REPO_URI + ":v1"));

        JsonNode code = getFunctionCode();
        assertEquals(REPO_URI + ":v1", code.get("ImageUri").asText());
        assertEquals(REPO_URI + "@" + DIGEST, code.get("ResolvedImageUri").asText());
    }

    @Test
    void updateFunctionCodeRepinsToTheNewImagesDigest() throws Exception {
        imageHasDigest(DIGEST);
        service.createFunction(REGION, imageRequest(REPO_URI + ":v1"));
        String other = "sha256:" + "cd".repeat(32);
        imageHasDigest(other);
        service.updateFunctionCode(REGION, "img-fn", new HashMap<>(Map.of("ImageUri", REPO_URI + ":v2")));

        assertEquals(REPO_URI + "@" + other, getFunctionCode().get("ResolvedImageUri").asText());
    }

    @Test
    void publishedVersionKeepsItsPinnedDigestWhenTheFunctionIsLaterUpdated() throws Exception {
        imageHasDigest(DIGEST);
        Map<String, Object> request = imageRequest(REPO_URI + ":v1");
        request.put("Publish", true);
        service.createFunction(REGION, request);
        assertEquals(REPO_URI + "@" + DIGEST, getFunctionCode("1").get("ResolvedImageUri").asText());

        String other = "sha256:" + "cd".repeat(32);
        imageHasDigest(other);
        service.updateFunctionCode(REGION, "img-fn", new HashMap<>(Map.of("ImageUri", REPO_URI + ":v2")));

        assertEquals(REPO_URI + "@" + other, getFunctionCode().get("ResolvedImageUri").asText());
        assertEquals(REPO_URI + "@" + DIGEST, getFunctionCode("1").get("ResolvedImageUri").asText());
    }

    @Test
    void getFunctionReadsImageUriAndResolvedImageUriAsAConsistentPair() throws Exception {
        imageHasDigest(DIGEST);
        LambdaFunction fn = service.createFunction(REGION, imageRequest(REPO_URI + ":v1"));
        String newUri = REPO_URI + ":v2";
        String newDigest = REPO_URI + "@" + "sha256:" + "cd".repeat(32);

        CountDownLatch halfUpdated = new CountDownLatch(1);
        CountDownLatch releaseUpdater = new CountDownLatch(1);
        Thread updater = new Thread(() -> {
            synchronized (service.lockForImageUriPair(fn.getFunctionArn())) {
                fn.setImageUri(newUri);
                halfUpdated.countDown();
                try {
                    assertTrue(releaseUpdater.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                fn.setResolvedImageUri(newDigest);
            }
        });
        ExecutorService readers = Executors.newSingleThreadExecutor();
        try {
            updater.start();
            assertTrue(halfUpdated.await(5, TimeUnit.SECONDS));

            AtomicReference<Thread> readerThread = new AtomicReference<>();
            Future<JsonNode> read = readers.submit(() -> {
                readerThread.set(Thread.currentThread());
                return getFunctionCode();
            });
            awaitBlockedOrDone(readerThread, read);
            assertFalse(read.isDone(), "getFunction must wait for the in-flight ImageUri/ResolvedImageUri update "
                    + "rather than read the pair half-written");

            releaseUpdater.countDown();
            updater.join(5_000);
            JsonNode code = read.get(5, TimeUnit.SECONDS);
            assertEquals(newUri, code.get("ImageUri").asText());
            assertEquals(newDigest, code.get("ResolvedImageUri").asText());
        } finally {
            releaseUpdater.countDown();
            readers.shutdownNow();
        }
    }

    @Test
    void getFunctionDoesNotWaitForTheRestOfAnUpdateAfterThePairIsWritten() throws Exception {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        RegionResolver regionResolver = new RegionResolver(REGION, "000000000000");
        WarmPool warmPool = spy(new WarmPool());
        LambdaService localService = new LambdaService(new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>()),
                warmPool, new CodeStore(Path.of("target/test-data/lambda-code")), new ZipExtractor(), null,
                regionResolver, storageFactory, null, ecr);
        LambdaController localController = new LambdaController(localService, regionResolver, new ObjectMapper(), null, null);

        imageHasDigest(DIGEST);
        localService.createFunction(REGION, imageRequest(REPO_URI + ":v1"));
        String other = "sha256:" + "cd".repeat(32);
        imageHasDigest(other);

        CountDownLatch pairWritten = new CountDownLatch(1);
        CountDownLatch releaseDrain = new CountDownLatch(1);
        doAnswer(invocation -> {
            pairWritten.countDown();
            assertTrue(releaseDrain.await(30, TimeUnit.SECONDS));
            return invocation.callRealMethod();
        }).when(warmPool).drainEnvironment(any());

        ExecutorService updateWorker = Executors.newSingleThreadExecutor();
        ExecutorService readWorker = Executors.newSingleThreadExecutor();
        try {
            Future<?> update = updateWorker.submit(() ->
                    localService.updateFunctionCode(REGION, "img-fn", new HashMap<>(Map.of("ImageUri", REPO_URI + ":v2"))));
            assertTrue(pairWritten.await(5, TimeUnit.SECONDS));

            // drainEnvironment is still mid-call, parked on releaseDrain, with the update's outer
            // lockForConcurrencyOp still held. If getFunction took that lock it would block for the
            // same 30s; bounding the read's own wait to 1s proves it did not, directly rather than
            // via the drain's own timeout eventually firing.
            Future<JsonNode> read = readWorker.submit(() -> getFunctionCodeOf(localController));
            JsonNode code = read.get(1, TimeUnit.SECONDS);
            assertEquals(REPO_URI + ":v2", code.get("ImageUri").asText(),
                    "GetFunction must not wait behind warm-container drain once the ImageUri/ResolvedImageUri pair "
                            + "is already written");
            assertEquals(REPO_URI + "@" + other, code.get("ResolvedImageUri").asText());

            releaseDrain.countDown();
            update.get(5, TimeUnit.SECONDS);
        } finally {
            releaseDrain.countDown();
            updateWorker.shutdownNow();
            readWorker.shutdownNow();
        }
    }

    private static JsonNode getFunctionCodeOf(LambdaController localController) throws Exception {
        Response response = localController.getFunction(mock(HttpHeaders.class), mock(UriInfo.class), "img-fn", null);
        return new ObjectMapper().valueToTree(response.getEntity()).get("Code");
    }

    @Test
    void unreadableImageKeepsTheUriAsGiven() throws Exception {
        when(ecr.describeImages(anyString(), any(), anyString(), anyString()))
                .thenThrow(new AwsException("ServerException", "no docker", 500));
        LambdaFunction fn = service.createFunction(REGION, imageRequest(REPO_URI + ":v1"));

        assertNull(fn.getResolvedImageUri());
        assertEquals(REPO_URI + ":v1", getFunctionCode().get("ResolvedImageUri").asText());
    }
}
