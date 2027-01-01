package io.floci.aws.services.sagemaker;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.ModelResource;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.Closeable;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A state reset runs the container teardown, which shuts the worker pool down, then
 * {@code clear()}, and {@code afterReset()} last, even when the wipe or a {@code clear()}
 * failed. Shutdown runs only the teardown.
 */
// One test serves /ping on a port it holds for the test's length.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SageMakerEndpointManagerTest {

    @Test
    void teardownStopsThePoolAndAfterResetRestoresIt() {
        SageMakerEndpointManager manager = manager();
        assertTrue(manager.acceptsWork());

        manager.stopManagedContainers();
        assertFalse(manager.acceptsWork());

        // A reset whose wipe threw skips clear(); afterReset() alone must bring the pool back.
        manager.afterReset();
        assertTrue(manager.acceptsWork());
        manager.afterReset();
        assertTrue(manager.acceptsWork());

        manager.stopManagedContainers();
    }

    @Test
    void endpointStartsSubmittedAfterAResetStillRun() throws InterruptedException {
        SageMakerEndpointManager manager = manager();
        manager.stopManagedContainers();
        manager.clear();
        manager.afterReset();

        SageMakerService service = mock(SageMakerService.class);
        CountDownLatch published = new CountDownLatch(1);
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "after-reset";
        endpoint.region = "us-east-1";
        // A latch rather than verify(timeout): finalizeEndpointStart is synchronized, and a timed
        // verify holds the mock's monitor while it polls, blocking the very call it waits for.
        doAnswer(invocation -> {
            published.countDown();
            return true;
        }).when(service).finalizeEndpointStart(endpoint);
        manager.startEndpointAsync(endpoint, service);

        // The mocked service has no model for the endpoint, so the start fails at once, and every
        // start that executes publishes its outcome: the publish proves the new pool ran the work.
        assertTrue(published.await(5, TimeUnit.SECONDS));
        manager.stopManagedContainers();
    }

    // Catches a pipeline silently serving predictions from just its first container.
    @Test
    void multiContainerEndpointFailsBeforeStartingTheFirstImage() throws InterruptedException {
        ContainerBuilder builder = mock(ContainerBuilder.class);
        SageMakerEndpointManager manager = new SageMakerEndpointManager(builder, mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                mock(ContainerDetector.class), mock(S3Service.class), SageMakerTestImages.registry());
        SageMakerService service = mock(SageMakerService.class);
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "pipeline";
        endpoint.region = "us-east-1";
        endpoint.accountId = "000000000000";
        ModelResource model = new ModelResource();
        model.primaryContainer.put("Image", "example/first:1");
        model.containers.add(model.primaryContainer);
        model.containers.add(Map.of("Image", "example/second:1"));
        when(service.modelForEndpoint(endpoint)).thenReturn(model);
        CountDownLatch published = new CountDownLatch(1);
        doAnswer(invocation -> {
            published.countDown();
            return true;
        }).when(service).finalizeEndpointStart(endpoint);

        try {
            manager.startEndpointAsync(endpoint, service);
            assertTrue(published.await(5, TimeUnit.SECONDS));
            assertEquals("Failed", endpoint.endpointStatus);
            assertEquals("Multi-container SageMaker endpoints are not supported", endpoint.failureReason);
            verify(builder, never()).newContainer(any());
        } finally {
            manager.stopManagedContainers();
        }
    }

    // Catches: an endpoint's container without its io.floci.service label, which leaves it outside
    // floci.docker.service-max-containers.sagemaker and its ResourceLimitExceeded error.
    @ParameterizedTest
    @CsvSource({"example/serve:1,example/serve:1", SageMakerTestImages.ECR_IMAGE + "," + SageMakerTestImages.LOCAL_IMAGE})
    void endpointUsesTheResolvedImageAndServiceLabel(String image, String expected) throws InterruptedException {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.create(any())).thenThrow(new IllegalStateException("stop after the spec"));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        SageMakerEndpointManager manager = new SageMakerEndpointManager(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class),
                config, mock(ContainerDetector.class), mock(S3Service.class), SageMakerTestImages.registry());
        SageMakerService service = mock(SageMakerService.class);
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "labelled";
        endpoint.region = "us-east-1";
        endpoint.accountId = "000000000000";
        ModelResource model = new ModelResource();
        model.primaryContainer.put("Image", image);
        when(service.modelForEndpoint(endpoint)).thenReturn(model);
        CountDownLatch published = new CountDownLatch(1);
        doAnswer(invocation -> {
            published.countDown();
            return true;
        }).when(service).finalizeEndpointStart(endpoint);

        manager.startEndpointAsync(endpoint, service);

        assertTrue(published.await(5, TimeUnit.SECONDS));
        verify(specBuilder).withLabels(argThat(labels -> "sagemaker".equals(labels.get("io.floci.service"))
                && "labelled".equals(labels.get("io.floci.resource-id"))));
        String name = SageMakerEndpointManager.containerName(config, "000000000000", "us-east-1", "labelled");
        verify(lifecycleManager).removeIfExists(name);
        verify(containerBuilder).newContainer(expected);
        verify(specBuilder).withName(name);
        manager.stopManagedContainers();
    }

    /** #5664: endpoints of one name in two accounts or Regions get containers of their own. */
    @Test
    void sameNamedEndpointsOfOtherAccountsOrRegionsGetContainersOfTheirOwn() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);

        Set<String> names = Set.of(
                SageMakerEndpointManager.containerName(config, "111111111111", "us-east-1", "ep"),
                SageMakerEndpointManager.containerName(config, "222222222222", "us-east-1", "ep"),
                SageMakerEndpointManager.containerName(config, "111111111111", "eu-west-1", "ep"));

        assertEquals(3, names.size());
    }

    /** Two endpoints of one name in two accounts are tracked apart: stopping one leaves the other's container. */
    @Test
    void stoppingOneOfTwoSameNamedEndpointsLeavesTheOthersContainer() throws Exception {
        HttpServer ping = pingServer();
        SageMakerEndpointManager manager = null;
        try {
            EndpointFixture fixture = fixture();
            ContainerLifecycleManager lifecycleManager = fixture.lifecycle();
            when(lifecycleManager.create(any())).thenReturn("container-of-111", "container-of-222");
            when(lifecycleManager.startCreated(anyString(), any())).thenAnswer(invocation -> new ContainerInfo(
                    invocation.getArgument(0), Map.of(8080, new EndpointInfo("127.0.0.1", ping.getAddress().getPort()))));
            ContainerLogStreamer logStreamer = fixture.streamer();
            Closeable firstLogs = mock(Closeable.class);
            Closeable secondLogs = mock(Closeable.class);
            when(logStreamer.attachPolledForAccount(anyString(), anyString(), anyString(), anyString(),
                    anyString(), anyString())).thenReturn(firstLogs, secondLogs);
            manager = fixture.manager();
            SageMakerService service = fixture.service();
            for (String account : List.of("111111111111", "222222222222")) {
                CountDownLatch published = new CountDownLatch(1);
                doAnswer(invocation -> {
                    published.countDown();
                    return true;
                }).when(service).finalizeEndpointStart(any());
                manager.startEndpointAsync(sharedNameEndpoint(account), service);
                assertTrue(published.await(5, TimeUnit.SECONDS));
            }

            manager.stopEndpoint(sharedNameEndpoint("111111111111"));

            verify(logStreamer).attachPolledForAccount("111111111111", "container-of-111",
                    "/aws/sagemaker/Endpoints/shared", "Blue/container-of-111", "us-east-1", "sagemaker:shared");
            verify(logStreamer).attachPolledForAccount("222222222222", "container-of-222",
                    "/aws/sagemaker/Endpoints/shared", "Blue/container-of-222", "us-east-1", "sagemaker:shared");
            verify(lifecycleManager).stopAndRemove("container-of-111", firstLogs);
            verify(lifecycleManager, never()).stopAndRemove(eq("container-of-222"), any());
            manager.stopManagedContainers();
            verify(lifecycleManager).stopAndRemove("container-of-222", secondLogs);
            verify(lifecycleManager, times(1)).stopAndRemove(eq("container-of-111"), any());
        } finally {
            if (manager != null) {
                manager.stopManagedContainers();
            }
            ping.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedOrSupersededStartDiscardsTheLogHandle(boolean failedPing) throws Exception {
        HttpServer ping = pingServer();
        EndpointFixture fixture = fixture();
        ContainerLifecycleManager lifecycle = fixture.lifecycle();
        when(lifecycle.create(any())).thenReturn("container");
        when(lifecycle.startCreated(anyString(), any())).thenReturn(new ContainerInfo("container", Map.of(
                8080, new EndpointInfo(failedPing ? "bad host" : "127.0.0.1", ping.getAddress().getPort()))));
        ContainerLogStreamer logStreamer = fixture.streamer();
        Closeable logs = mock(Closeable.class);
        when(logStreamer.attachPolledForAccount(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString())).thenReturn(logs);
        SageMakerEndpointManager manager = fixture.manager();
        try {
            SageMakerService service = fixture.service();
            when(service.finalizeEndpointStart(any())).thenReturn(failedPing);
            CountDownLatch discarded = new CountDownLatch(1);
            doAnswer(invocation -> {
                discarded.countDown();
                return null;
            }).when(lifecycle).stopAndRemove("container", logs);
            manager.startEndpointAsync(sharedNameEndpoint("111111111111"), service);
            assertTrue(discarded.await(5, TimeUnit.SECONDS));
            verify(logStreamer).attachPolledForAccount("111111111111", "container",
                    "/aws/sagemaker/Endpoints/shared", "Blue/container", "us-east-1", "sagemaker:shared");
            verify(lifecycle).stopAndRemove("container", logs);
        } finally {
            manager.stopManagedContainers();
            ping.stop(0);
        }
    }

    @Test
    void failedContainerStartDrainsAndClosesAttachedLogs() throws Exception {
        EndpointFixture fixture = fixture();
        ContainerLifecycleManager lifecycle = fixture.lifecycle();
        when(lifecycle.create(any())).thenReturn("container");
        when(lifecycle.startCreated(anyString(), any())).thenThrow(new IllegalStateException("endpoint inspection failed"));
        ContainerLogStreamer streamer = fixture.streamer();
        Closeable logs = mock(Closeable.class);
        when(streamer.attachPolledForAccount(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString())).thenReturn(logs);
        SageMakerEndpointManager manager = fixture.manager();
        try {
            SageMakerService service = fixture.service();
            CountDownLatch published = new CountDownLatch(1);
            doAnswer(invocation -> {
                published.countDown();
                return true;
            }).when(service).finalizeEndpointStart(any());
            manager.startEndpointAsync(sharedNameEndpoint("111111111111"), service);
            assertTrue(published.await(5, TimeUnit.SECONDS));
            verify(lifecycle).stopAndRemove("container", logs);
            verify(logs).close();
        } finally {
            manager.stopManagedContainers();
        }
    }

    @Test
    void resetPreventsAnOldStartFromAttachingLogs() throws Exception {
        EndpointFixture fixture = fixture();
        ContainerLifecycleManager lifecycle = fixture.lifecycle();
        CountDownLatch creating = new CountDownLatch(1);
        CompletableFuture<String> created = new CompletableFuture<>();
        CompletableFuture<Boolean> interruptedAtCreateReturn = new CompletableFuture<>();
        when(lifecycle.create(any())).thenAnswer(invocation -> {
            creating.countDown();
            String containerId = created.join();
            interruptedAtCreateReturn.complete(Thread.currentThread().isInterrupted());
            return containerId;
        });
        when(lifecycle.startCreated(anyString(), any())).thenReturn(new ContainerInfo("old", Map.of(
                8080, new EndpointInfo("bad host", 1))));
        ContainerLogStreamer streamer = fixture.streamer();
        SageMakerEndpointManager manager = fixture.manager();
        try {
            SageMakerService service = fixture.service();
            CountDownLatch published = new CountDownLatch(1);
            doAnswer(invocation -> {
                published.countDown();
                return true;
            }).when(service).finalizeEndpointStart(any());
            manager.startEndpointAsync(sharedNameEndpoint("111111111111"), service);
            assertTrue(creating.await(5, TimeUnit.SECONDS));
            manager.stopManagedContainers();
            manager.clear();
            manager.afterReset();
            created.complete("old");
            assertTrue(interruptedAtCreateReturn.get(5, TimeUnit.SECONDS),
                    "reset must interrupt the still-running start");
            assertTrue(published.await(5, TimeUnit.SECONDS));
            verify(streamer, never()).attachPolledForAccount(anyString(), anyString(), anyString(),
                    anyString(), anyString(), anyString());
            verify(lifecycle).stopAndRemove("old", null);
        } finally {
            created.complete("old");
            manager.stopManagedContainers();
        }
    }

    @Test
    void interruptDuringLogRegistrationStillRemovesTheCreatedContainer() throws Exception {
        EndpointFixture fixture = fixture();
        SageMakerEndpointManager manager = fixture.manager();
        ContainerLifecycleManager lifecycle = fixture.lifecycle();
        EndpointResource starting = sharedNameEndpoint("111111111111");
        EndpointResource previous = sharedNameEndpoint("111111111111");
        previous.containerId = "previous";
        CompletableFuture<Thread> creator = new CompletableFuture<>();
        CompletableFuture<String> created = new CompletableFuture<>();
        when(lifecycle.create(any())).thenAnswer(invocation -> {
            creator.complete(Thread.currentThread());
            return created.join();
        });
        CountDownLatch draining = new CountDownLatch(1);
        CompletableFuture<Void> releaseDrain = new CompletableFuture<>();
        doAnswer(invocation -> {
            draining.countDown();
            releaseDrain.join();
            return null;
        }).when(lifecycle).stopAndRemove("previous", null);
        doAnswer(invocation -> {
            // An interrupt waiting for the cleanup lock must not prevent the Docker attempt.
            assertFalse(Thread.currentThread().isInterrupted());
            return null;
        }).when(lifecycle).stopAndRemove("unregistered", null);
        CountDownLatch published = new CountDownLatch(1);
        doAnswer(invocation -> {
            published.countDown();
            return true;
        }).when(fixture.service()).finalizeEndpointStart(any());

        CompletableFuture<Void> stop = null;
        try {
            manager.startEndpointAsync(starting, fixture.service());
            Thread worker = creator.get(5, TimeUnit.SECONDS);
            stop = CompletableFuture.runAsync(() -> manager.stopEndpoint(previous));
            assertTrue(draining.await(5, TimeUnit.SECONDS));
            created.complete("unregistered");
            // Wait until the start actually waits behind the same endpoint's cleanup; no sleep or
            // interruption of the earlier Docker creation fixture is used.
            await().atMost(Duration.ofSeconds(5)).until(() -> waitingIn(worker, "registerLogs"));
            worker.interrupt();
            // The failed registration must wait for the same lock to discard its real container.
            await().atMost(Duration.ofSeconds(5)).until(() -> waitingIn(worker, "discardContainer"));
            worker.interrupt();
            releaseDrain.complete(null);
            assertTrue(published.await(5, TimeUnit.SECONDS));
            assertEquals("Failed", starting.endpointStatus);
            verify(fixture.streamer(), never()).attachPolledForAccount(anyString(), anyString(), anyString(),
                    anyString(), anyString(), anyString());
            verify(lifecycle, never()).startCreated(anyString(), any());
            verify(lifecycle, times(1)).stopAndRemove("unregistered", null);
        } finally {
            created.complete("unregistered");
            releaseDrain.complete(null);
            if (stop != null) {
                stop.get(5, TimeUnit.SECONDS);
            }
            manager.stopManagedContainers();
        }
    }

    private static boolean waitingIn(Thread worker, String method) {
        Thread.State state = worker.getState();
        return (state == Thread.State.WAITING || state == Thread.State.BLOCKED)
                && Arrays.stream(worker.getStackTrace()).anyMatch(frame ->
                        frame.getClassName().equals(SageMakerEndpointManager.class.getName())
                                && frame.getMethodName().equals(method));
    }

    @Test
    void concurrentStopsCannotRemoveTheContainerDuringTheFirstDrain() throws Exception {
        EndpointFixture fixture = fixture();
        ContainerLifecycleManager lifecycle = fixture.lifecycle();
        SageMakerEndpointManager manager = fixture.manager();
        EndpointResource endpoint = sharedNameEndpoint("111111111111");
        endpoint.containerId = "container";
        CountDownLatch draining = new CountDownLatch(1);
        CountDownLatch attempted = new CountDownLatch(1);
        CountDownLatch secondEntered = new CountDownLatch(1);
        CompletableFuture<Void> release = new CompletableFuture<>();
        doAnswer(invocation -> {
            draining.countDown();
            release.join();
            return null;
        }).doAnswer(invocation -> {
            secondEntered.countDown();
            return null;
        }).when(lifecycle).stopAndRemove("container", null);
        CompletableFuture<Void> first = CompletableFuture.runAsync(() -> manager.stopEndpoint(endpoint));
        CompletableFuture<Void> second = null;
        try {
            assertTrue(draining.await(5, TimeUnit.SECONDS));
            second = CompletableFuture.runAsync(() -> {
                attempted.countDown();
                manager.stopEndpoint(endpoint);
            });
            assertTrue(attempted.await(5, TimeUnit.SECONDS));
            assertFalse(secondEntered.await(250, TimeUnit.MILLISECONDS));
        } finally {
            release.complete(null);
            first.get(5, TimeUnit.SECONDS);
            if (second != null) {
                second.get(5, TimeUnit.SECONDS);
            }
            manager.stopManagedContainers();
        }
        assertTrue(secondEntered.await(5, TimeUnit.SECONDS));
    }

    @Test
    void slowCleanupDoesNotBlockAnotherEndpoint() throws Exception {
        EndpointFixture fixture = fixture();
        ContainerLifecycleManager lifecycle = fixture.lifecycle();
        SageMakerEndpointManager manager = fixture.manager();
        EndpointResource first = sharedNameEndpoint("111111111111");
        first.containerId = "first";
        EndpointResource second = sharedNameEndpoint("222222222222");
        second.containerId = "second";
        CountDownLatch draining = new CountDownLatch(1);
        CountDownLatch secondEntered = new CountDownLatch(1);
        CompletableFuture<Void> release = new CompletableFuture<>();
        doAnswer(invocation -> {
            draining.countDown();
            release.join();
            return null;
        }).when(lifecycle).stopAndRemove("first", null);
        doAnswer(invocation -> {
            secondEntered.countDown();
            return null;
        }).when(lifecycle).stopAndRemove("second", null);
        CompletableFuture<Void> firstStop = CompletableFuture.runAsync(() -> manager.stopEndpoint(first));
        CompletableFuture<Void> secondStop = null;
        try {
            assertTrue(draining.await(5, TimeUnit.SECONDS));
            secondStop = CompletableFuture.runAsync(() -> manager.stopEndpoint(second));
            assertTrue(secondEntered.await(2, TimeUnit.SECONDS), "unrelated endpoint cleanup was blocked");
            secondStop.get(5, TimeUnit.SECONDS);
        } finally {
            release.complete(null);
            firstStop.get(5, TimeUnit.SECONDS);
            if (secondStop != null) {
                secondStop.get(5, TimeUnit.SECONDS);
            }
            manager.stopManagedContainers();
        }
    }

    @Test
    void slowCleanupDoesNotBlockAnotherEndpointStart() throws Exception {
        EndpointFixture fixture = fixture();
        ContainerLifecycleManager lifecycle = fixture.lifecycle();
        SageMakerEndpointManager manager = fixture.manager();
        EndpointResource first = sharedNameEndpoint("111111111111");
        first.containerId = "slow";
        CountDownLatch draining = new CountDownLatch(1);
        CompletableFuture<Void> release = new CompletableFuture<>();
        CountDownLatch published = new CountDownLatch(1);
        doAnswer(invocation -> {
            draining.countDown();
            release.join();
            return null;
        }).when(lifecycle).stopAndRemove("slow", null);
        when(lifecycle.create(any())).thenThrow(new IllegalStateException("end of start fixture"));
        doAnswer(invocation -> {
            published.countDown();
            return true;
        }).when(fixture.service()).finalizeEndpointStart(any());
        CompletableFuture<Void> stop = CompletableFuture.runAsync(() -> manager.stopEndpoint(first));
        try {
            assertTrue(draining.await(5, TimeUnit.SECONDS));
            manager.startEndpointAsync(sharedNameEndpoint("222222222222"), fixture.service());
            assertTrue(published.await(2, TimeUnit.SECONDS), "unrelated endpoint start was blocked");
        } finally {
            release.complete(null);
            stop.get(5, TimeUnit.SECONDS);
            manager.stopManagedContainers();
        }
    }

    private record EndpointFixture(SageMakerEndpointManager manager, ContainerLifecycleManager lifecycle,
                                   ContainerLogStreamer streamer, SageMakerService service) {
    }

    private static EndpointFixture fixture() {
        ContainerBuilder builder = mock(ContainerBuilder.class);
        when(builder.newContainer(anyString())).thenReturn(mock(ContainerBuilder.Builder.class, RETURNS_SELF));
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        ContainerLogStreamer streamer = mock(ContainerLogStreamer.class);
        SageMakerEndpointManager manager = new SageMakerEndpointManager(builder, lifecycle, streamer,
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(ContainerDetector.class), mock(S3Service.class),
                SageMakerTestImages.registry());
        SageMakerService service = mock(SageMakerService.class);
        ModelResource model = new ModelResource();
        model.primaryContainer.put("Image", "example/serve:1");
        when(service.modelForEndpoint(any())).thenReturn(model);
        when(service.firstVariant(any())).thenReturn(Optional.of("Blue"));
        return new EndpointFixture(manager, lifecycle, streamer, service);
    }

    private static HttpServer pingServer() throws Exception {
        HttpServer ping = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        ping.createContext("/ping", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        ping.start();
        return ping;
    }

    /** The stored record of an endpoint named "shared" while it starts, before a container is recorded on it. */
    private static EndpointResource sharedNameEndpoint(String accountId) {
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "shared";
        endpoint.region = "us-east-1";
        endpoint.accountId = accountId;
        return endpoint;
    }

    /** A crash can leave a container no record names; stopping the endpoint removes it by the endpoint's name. */
    @Test
    void stoppingAnEndpointNoContainerIsRecordedForRemovesItsContainerByName() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        SageMakerEndpointManager manager = new SageMakerEndpointManager(mock(ContainerBuilder.class),
                lifecycleManager, mock(ContainerLogStreamer.class), config, mock(ContainerDetector.class), mock(S3Service.class),
                SageMakerTestImages.registry());
        EndpointResource endpoint = new EndpointResource();
        endpoint.endpointName = "leftover";
        endpoint.region = "us-east-1";
        endpoint.accountId = "111111111111";

        manager.stopEndpoint(endpoint);

        verify(lifecycleManager).removeIfExists(
                SageMakerEndpointManager.containerName(config, "111111111111", "us-east-1", "leftover"));
        verify(lifecycleManager, never()).stopAndRemove(any(), any());
    }

    private static SageMakerEndpointManager manager() {
        return new SageMakerEndpointManager(mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(ContainerDetector.class), mock(S3Service.class),
                SageMakerTestImages.registry());
    }
}
