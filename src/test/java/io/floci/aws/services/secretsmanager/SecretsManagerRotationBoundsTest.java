package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rotations used to run on an unbounded thread pool, one thread per rotation that could not
 * reuse an idle one. They now share a fixed pool.
 */
class SecretsManagerRotationBoundsTest {

    private static final String REGION = "us-east-1";
    private static final String LAMBDA_ARN = "arn:aws:lambda:us-east-1:000000000000:function:rotate";

    @Test
    void rotationThreadCountDoesNotScaleWithConcurrentRotations() throws Exception {
        LambdaService mockLambda = Mockito.mock(LambdaService.class);
        int poolSize = SecretsManagerService.ROTATION_EXECUTOR_POOL_SIZE;
        int secretCount = poolSize + 1;
        Set<Thread> rotationWorkers = ConcurrentHashMap.newKeySet();
        CountDownLatch poolOccupied = new CountDownLatch(poolSize);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch invocationsReturned = new CountDownLatch(secretCount);

        Mockito.when(mockLambda.invoke(Mockito.anyString(), Mockito.anyString(),
                        Mockito.any(byte[].class), Mockito.any()))
                .thenAnswer(invocation -> {
                    rotationWorkers.add(Thread.currentThread());
                    poolOccupied.countDown();
                    release.await();
                    InvokeResult ok = new InvokeResult();
                    ok.setStatusCode(200);
                    invocationsReturned.countDown();
                    return ok;
                });

        SecretsManagerService svc = new SecretsManagerService(new InMemoryStorage<String, Secret>(), 30,
                new RegionResolver(REGION, "000000000000"), mockLambda, JacksonConfig.jsonMapper());
        try {
            for (int i = 0; i < secretCount; i++) {
                String name = "thread-bound-" + i;
                svc.createSecret(name, "v1", null, null, null, null, REGION);
                // A configuration check makes one testSecret call per submission on the rotation pool.
                svc.rotateSecret(name, null, LAMBDA_ARN, null, false, REGION);
            }
            assertTrue(poolOccupied.await(10, TimeUnit.SECONDS), "Rotation workers did not fill the pool");
        } finally {
            release.countDown();
            svc.shutdown();
        }

        assertTrue(invocationsReturned.await(10, TimeUnit.SECONDS), "Some rotation calls never ran");
        assertEquals(poolSize, rotationWorkers.size(), "The extra rotation must reuse a worker");
    }
}
