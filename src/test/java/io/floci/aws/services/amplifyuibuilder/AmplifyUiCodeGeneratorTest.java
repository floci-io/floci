package io.floci.aws.services.amplifyuibuilder;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.amplifyuibuilder.model.CodegenJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class AmplifyUiCodeGeneratorTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int AT_ONCE = 4;

    private final CountDownLatch started = new CountDownLatch(AT_ONCE);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger containers = new AtomicInteger();
    private final AmplifyUiCodeGenerator generator = new AmplifyUiCodeGenerator(mock(DockerClient.class),
            mock(DockerClient.class), mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
            mock(EmulatorConfig.class)) {
        @Override
        JsonNode renderInContainer(CodegenJob job, JsonNode input, Running rendering) throws IOException {
            containers.incrementAndGet();
            started.countDown();
            try {
                assertTrue(release.await(30, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            return input;
        }
    };

    @Test
    @Timeout(60)
    void aFifthJobWaitsAndNeedsNoContainerOnceItIsStopped() throws Exception {
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> rendering = new ArrayList<>();
            for (int number = 0; number < AT_ONCE; number++) {
                CodegenJob job = job("job-" + number, "000000000000");
                rendering.add(workers.submit(() -> generator.render(job, MAPPER.createObjectNode())));
            }
            assertTrue(started.await(30, TimeUnit.SECONDS));
            Future<?> waiting = workers.submit(
                    () -> generator.render(job("waiting", "111111111111"), MAPPER.createObjectNode()));
            while (!generator.isRunning("waiting")) {
                Thread.onSpinWait();
            }

            generator.purgeAccount("111111111111");
            release.countDown();

            IOException stopped = assertInstanceOf(IOException.class,
                    assertThrows(ExecutionException.class, waiting::get).getCause());
            assertEquals("The code generation was stopped.", stopped.getMessage());
            for (Future<?> job : rendering) {
                assertEquals(MAPPER.createObjectNode(), job.get());
            }
        }
        assertEquals(AT_ONCE, containers.get());
    }

    private static CodegenJob job(String id, String account) {
        return new CodegenJob(account, "us-east-1", "d1a2b3c4d5e6f7", "staging", id, 1, MAPPER.createObjectNode(),
                Map.of(), CodegenJob.IN_PROGRESS, null, null, null, "now", "now");
    }
}
