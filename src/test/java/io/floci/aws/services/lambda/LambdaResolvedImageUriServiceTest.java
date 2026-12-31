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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Code.ResolvedImageUri pins an image function's repository to the digest its tag had at deployment. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaResolvedImageUriServiceTest {

    private static final String REGION = "us-east-1";
    private static final String REPO_URI = "000000000000.dkr.ecr.us-east-1.localhost:4566/app";
    private static final String DIGEST = "sha256:" + "ab".repeat(32);

    private static final String OTHER_DIGEST = "sha256:" + "cd".repeat(32);

    private LambdaService service;
    private EcrService ecr;
    private LambdaController controller;

    @BeforeEach
    void setUp() {
        ecr = mock(EcrService.class);
        when(ecr.ownImageDigest(anyString(), anyString())).thenCallRealMethod();
        service = newService(new WarmPool());
        controller = newController(service);
    }

    private LambdaService newService(WarmPool warmPool) {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory("000000000000"));
        return new LambdaService(new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>()),
                warmPool, new CodeStore(Path.of("target/test-data/lambda-code")), new ZipExtractor(), null,
                new RegionResolver(REGION, "000000000000"), storageFactory, null, ecr);
    }

    private static LambdaController newController(LambdaService lambda) {
        return new LambdaController(lambda, new RegionResolver(REGION, "000000000000"), new ObjectMapper(), null,
                null);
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
        return getFunctionCode(controller, null);
    }

    private JsonNode getFunctionCode(String qualifier) throws Exception {
        return getFunctionCode(controller, qualifier);
    }

    private static JsonNode getFunctionCode(LambdaController from, String qualifier) throws Exception {
        Response response = from.getFunction(mock(HttpHeaders.class), mock(UriInfo.class), "img-fn", qualifier);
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
        imageHasDigest(OTHER_DIGEST);
        service.updateFunctionCode(REGION, "img-fn", new HashMap<>(Map.of("ImageUri", REPO_URI + ":v2")));

        assertEquals(REPO_URI + "@" + OTHER_DIGEST, getFunctionCode().get("ResolvedImageUri").asText());
    }

    @Test
    void publishedVersionKeepsItsPinnedDigestWhenTheFunctionIsLaterUpdated() throws Exception {
        imageHasDigest(DIGEST);
        Map<String, Object> request = imageRequest(REPO_URI + ":v1");
        request.put("Publish", true);
        service.createFunction(REGION, request);
        assertEquals(REPO_URI + "@" + DIGEST, getFunctionCode("1").get("ResolvedImageUri").asText());

        imageHasDigest(OTHER_DIGEST);
        service.updateFunctionCode(REGION, "img-fn", new HashMap<>(Map.of("ImageUri", REPO_URI + ":v2")));

        assertEquals(REPO_URI + "@" + OTHER_DIGEST, getFunctionCode().get("ResolvedImageUri").asText());
        assertEquals(REPO_URI + "@" + DIGEST, getFunctionCode("1").get("ResolvedImageUri").asText());
    }

    @Test
    void getFunctionReadsImageUriAndResolvedImageUriAsAConsistentPair() throws Exception {
        imageHasDigest(DIGEST);
        LambdaFunction fn = service.createFunction(REGION, imageRequest(REPO_URI + ":v1"));
        String newUri = REPO_URI + ":v2";
        String newDigest = REPO_URI + "@" + OTHER_DIGEST;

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
        WarmPool warmPool = spy(new WarmPool());
        LambdaService localService = newService(warmPool);
        LambdaController localController = newController(localService);

        imageHasDigest(DIGEST);
        localService.createFunction(REGION, imageRequest(REPO_URI + ":v1"));
        imageHasDigest(OTHER_DIGEST);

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
            Future<JsonNode> read = readWorker.submit(() -> getFunctionCode(localController, null));
            JsonNode code = read.get(1, TimeUnit.SECONDS);
            assertEquals(REPO_URI + ":v2", code.get("ImageUri").asText(),
                    "GetFunction must not wait behind warm-container drain once the ImageUri/ResolvedImageUri pair "
                            + "is already written");
            assertEquals(REPO_URI + "@" + OTHER_DIGEST, code.get("ResolvedImageUri").asText());

            releaseDrain.countDown();
            update.get(5, TimeUnit.SECONDS);
        } finally {
            releaseDrain.countDown();
            updateWorker.shutdownNow();
            readWorker.shutdownNow();
        }
    }

    @Test
    void unreadableImageKeepsTheUriAsGiven() throws Exception {
        when(ecr.describeImages(anyString(), any(), anyString(), anyString()))
                .thenThrow(new AwsException("ServerException", "no docker", 500));
        LambdaFunction fn = service.createFunction(REGION, imageRequest(REPO_URI + ":v1"));

        assertNull(fn.getResolvedImageUri());
        assertEquals(REPO_URI + ":v1", getFunctionCode().get("ResolvedImageUri").asText());
    }

    @Test
    void anUnexpectedEcrAnswerFailsTheDeployAsEmrServerlessDoes() {
        when(ecr.describeImages(anyString(), any(), anyString(), anyString()))
                .thenThrow(new AwsException("InvalidParameterException", "bad", 400));

        AwsException e = assertThrows(AwsException.class,
                () -> service.createFunction(REGION, imageRequest(REPO_URI + ":v1")));
        assertEquals("ServiceException", e.getErrorCode());
    }

    @Test
    void aTagAndDigestUriResolvesToTheBareRepositoryAtTheDigest() throws Exception {
        service.createFunction(REGION, imageRequest(REPO_URI + ":v1@" + DIGEST));

        assertEquals(REPO_URI + "@" + DIGEST, getFunctionCode().get("ResolvedImageUri").asText());
    }

    @Test
    void anotherAccountsRegistryIsNotRead() throws Exception {
        imageHasDigest(DIGEST);
        String foreign = "111111111111.dkr.ecr.us-east-1.localhost:4566/app:v1";
        LambdaFunction fn = service.createFunction(REGION, imageRequest(foreign));

        assertNull(fn.getResolvedImageUri());
        verify(ecr, never()).describeImages(any(), any(), any(), any());
    }

    @Test
    void aDryRunUpdateResolvesNoDigest() throws Exception {
        imageHasDigest(DIGEST);
        service.createFunction(REGION, imageRequest(REPO_URI + ":v1"));
        clearInvocations(ecr);

        service.updateFunctionCode(REGION, "img-fn", new HashMap<>(Map.of("ImageUri", REPO_URI + ":v2", "DryRun", true)));

        // The image is still validated, but no digest is resolved for a dry run.
        verify(ecr, never()).ownImageDigest(any(), any());
        assertEquals(REPO_URI + "@" + DIGEST, getFunctionCode().get("ResolvedImageUri").asText());
    }
}
