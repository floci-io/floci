package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackInstance;
import io.floci.aws.services.cloudformation.model.StackSetOperation;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.StackSetErrors.assertNotFound;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Focused coverage for how {@link StackSetService#deleteStackInstances} treats a failing underlying
 * {@code deleteStack}. A non-retained delete whose stack delete fails must report the operation as
 * FAILED and retain the instance record (AWS semantics) rather than swallowing the failure, dropping
 * the instance, and reporting a false SUCCEEDED.
 */
class StackSetServiceDeleteFailureTest {

    private static final String SET = "del-set";
    private static final String ACCOUNT = "222222222222";
    private static final String REGION = "us-east-1";

    private CloudFormationService cfnService;
    private StackSetService service;

    @BeforeEach
    void setUp() {
        cfnService = mock(CloudFormationService.class);
        // deployInstance drives the single-stack engine; stub it to a clean CREATE so the seeded
        // instance starts SUCCEEDED, isolating this test to the delete path.
        when(cfnService.executeChangeSet(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));
        Stack created = new Stack();
        created.setStackName("StackSet-" + SET + "-" + ACCOUNT);
        created.setStackId("stack-id");
        created.setStatus("CREATE_COMPLETE");
        when(cfnService.describeStacks(anyString(), anyString())).thenReturn(List.of(created));

        service = new StackSetService(cfnService, new InMemoryStorageFactory());
        service.createStackSet(SET, "{\"Resources\":{}}", null, null, null, null);
        service.createStackInstances(SET, List.of(ACCOUNT), List.of(REGION));
    }

    @Test
    void nonRetainedDeleteFailureReportsFailedAndRetainsInstance() {
        when(cfnService.deleteStack(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("boom")));

        StackSetOperation op = service.deleteStackInstances(SET, List.of(ACCOUNT), List.of(REGION), false);

        // The operation must surface the failure, not a hardcoded SUCCEEDED.
        assertEquals("FAILED", op.getStatus());
        // The instance record is retained (AWS does not detach an instance whose stack delete failed)
        // and marked INOPERABLE/FAILED.
        List<StackInstance> remaining = service.listStackInstances(SET, null, null);
        assertEquals(1, remaining.size(), "failed-delete instance must be retained");
        assertEquals("INOPERABLE", remaining.get(0).getStatus());
        assertEquals("FAILED", remaining.get(0).getDetailedStatus());
    }

    @Test
    void nonRetainedDeleteSuccessReportsSucceededAndRemovesInstance() {
        when(cfnService.deleteStack(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));

        StackSetOperation op = service.deleteStackInstances(SET, List.of(ACCOUNT), List.of(REGION), false);

        assertEquals("SUCCEEDED", op.getStatus());
        assertTrue(service.listStackInstances(SET, null, null).isEmpty(),
                "successful delete must remove the instance");
    }

    @Test
    void retainStacksRemovesInstanceWithoutDeletingStack() {
        StackSetOperation op = service.deleteStackInstances(SET, List.of(ACCOUNT), List.of(REGION), true);

        assertEquals("SUCCEEDED", op.getStatus());
        assertTrue(service.listStackInstances(SET, null, null).isEmpty(),
                "RetainStacks detaches the instance from the StackSet");
        // RetainStacks=true must never invoke the underlying stack delete.
        Mockito.verify(cfnService, Mockito.never())
                .deleteStack(anyString(), anyString(), anyString());
    }

    @Test
    void anInstanceDeleteRecordsNothingForAStackSetDeletedOnceItsLastInstanceWent() {
        when(cfnService.deleteStack(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));
        AtomicReference<StackSetService> hooked = new AtomicReference<>();
        AtomicBoolean stackSetDeleted = new AtomicBoolean();
        StackSetService racing = new StackSetService(cfnService, new InMemoryStorageFactory(() -> {
            if (hooked.get().listStackInstances(SET, null, null).isEmpty()
                    && stackSetDeleted.compareAndSet(false, true)) {
                hooked.get().deleteStackSet(SET);
            }
        }));
        hooked.set(racing);
        racing.createStackSet(SET, "{\"Resources\":{}}", null, null, null, null);
        racing.createStackInstances(SET, List.of(ACCOUNT), List.of(REGION));

        StackSetOperation op = racing.deleteStackInstances(SET, List.of(ACCOUNT), List.of(REGION), false);

        assertTrue(stackSetDeleted.get());
        assertEquals("SUCCEEDED", op.getStatus());
        racing.createStackSet(SET, "{\"Resources\":{}}", null, null, null, null);
        assertEquals(List.of(), racing.listStackSetOperations(SET));
    }

    @Test
    void anInstanceDeleteHoldsNoLockWhileItsStackIsDeleted() {
        // A backing stack holding an AWS::CloudFormation::StackSet resource is deleted on CloudFormation's executor,
        // whose provisioner calls back into this service; waiting for it under the service's lock never ends.
        ExecutorService stackDeletes = Executors.newSingleThreadExecutor();
        try {
            when(cfnService.deleteStack(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                    stackDeletes.submit(() -> service.deleteStackSetWithInstances("nested-set")));

            StackSetOperation op = assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> service.deleteStackInstances(SET, List.of(ACCOUNT), List.of(REGION), false));

            assertEquals("SUCCEEDED", op.getStatus());
            assertTrue(service.listStackInstances(SET, null, null).isEmpty());
        } finally {
            stackDeletes.shutdownNow();
        }
    }

    @Test
    void resourceDeleteFailureRetainsFailedInstanceAndStackSet() {
        when(cfnService.deleteStack(anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("Termination protection is enabled"));

        assertThrows(AwsException.class, () -> service.deleteStackSetWithInstances(SET));

        List<StackInstance> remaining = service.listStackInstances(SET, null, null);
        assertEquals(1, remaining.size());
        assertEquals("INOPERABLE", remaining.get(0).getStatus());
        assertEquals("FAILED", remaining.get(0).getDetailedStatus());
        assertEquals(SET, service.describeStackSet(SET).getStackSetName());
    }

    @Test
    void resourceDeleteRemovesInstancesAndToleratesRepeatedDelete() {
        when(cfnService.deleteStack(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));

        service.deleteStackSetWithInstances(SET);
        service.deleteStackSetWithInstances(SET);

        assertNotFound(() -> service.describeStackSet(SET), SET);
    }

    /** In-memory stores; {@code afterInstanceDelete} runs after each delete from the stack instance store. */
    private static final class InMemoryStorageFactory extends StorageFactory {
        private final Runnable afterInstanceDelete;

        private InMemoryStorageFactory() {
            this(() -> { });
        }

        private InMemoryStorageFactory(Runnable afterInstanceDelete) {
            super(null, null);
            this.afterInstanceDelete = afterInstanceDelete;
        }

        @Override
        public <V> AccountAwareStorageBackend<V> createRegional(String service, String file,
                TypeReference<Map<String, V>> type, WriteProfile profile, String defaultRegion) {
            return create(service, file, type);
        }

        @Override
        public <V> AccountAwareStorageBackend<V> create(String serviceName,
                                                     String fileName,
                                                     TypeReference<Map<String, V>> typeReference) {
            if (!"cloudformation-stackset-instances.json".equals(fileName)) {
                return AccountAwareStorageBackend.inMemory("000000000000");
            }
            return new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000") {
                @Override
                public void delete(String key) {
                    super.delete(key);
                    afterInstanceDelete.run();
                }
            };
        }
    }
}
