package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elbv2.ElbV2HealthChecker;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.ScopedStorageBackend;
import io.floci.core.storage.WalStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AutoScalingTargetCleanupStorageTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String FIRST = "first-target-group";
    private static final String SECOND = "second-target-group";
    private static final TypeReference<Map<String, Map<String, TargetGroup>>> TARGETS = new TypeReference<>() {};

    @TempDir Path directory;
    private StorageFactory factory;

    @Test
    void failedSecondTargetWriteRetainsDurableOwnershipAndRetriesWithoutRemovingForeignTargets() throws Exception {
        factory = StorageFactories.open(directory, "wal", ACCOUNT);
        AccountAwareStorageBackend<Map<String, TargetGroup>> targets = targetStore();
        Map<String, TargetGroup> groups = new LinkedHashMap<>();
        groups.put(FIRST, targetGroup(FIRST));
        groups.put(SECOND, targetGroup(SECOND));
        targets.put(REGION, groups);
        AutoScalingService scaling = scalingService();
        AutoScalingGroup group = new AutoScalingGroup();
        group.setRegion(REGION);
        group.setAutoScalingGroupName("cleanup-group");
        group.setDesiredCapacity(0);
        group.setTargetGroupARNs(List.of(FIRST, SECOND));
        AsgInstance instance = new AsgInstance();
        instance.setInstanceId("i-owned");
        instance.setLifecycleState("InService");
        group.getInstances().add(instance);
        scaling.groups.put(REGION + "::cleanup-group", group);
        ElbV2Service elb = spy(elbService());
        doAnswer(invocation -> {
            failNextTargetWrite(targets);
            return invocation.callRealMethod();
        }).when(elb).deregisterTargets(eq(REGION), eq(SECOND), anyList());
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(scaling, mock(Ec2Service.class), elb);

        assertThrows(UncheckedIOException.class, () -> reconciler.reconcile(group));

        // Close WAL writers without snapshot compaction, then replay only what the disk accepted.
        closeWithoutCompaction();
        factory = StorageFactories.open(directory, "wal", ACCOUNT);
        assertEquals(List.of("i-foreign"), targetIds(FIRST));
        assertEquals(List.of("i-owned", "i-foreign"), targetIds(SECOND));
        scaling = scalingService();
        AutoScalingGroup restored = scaling.requireGroup(REGION, "cleanup-group");
        assertEquals(List.of("i-owned"), restored.getInstances().stream().map(AsgInstance::getInstanceId).toList());
        AutoScalingReconcilers.create(scaling, mock(Ec2Service.class), elbService()).reconcile(restored);
        factory.shutdownAll();
        factory = StorageFactories.open(directory, "wal", ACCOUNT);

        assertTrue(scalingService().requireGroup(REGION, "cleanup-group").getInstances().isEmpty());
        assertEquals(List.of("i-foreign"), targetIds(FIRST));
        assertEquals(List.of("i-foreign"), targetIds(SECOND));
    }

    private AutoScalingService scalingService() {
        AutoScalingService service = new AutoScalingService();
        service.regionResolver = new RegionResolver(REGION, ACCOUNT);
        service.storageFactory = factory;
        service.initializeStorage();
        return service;
    }

    private ElbV2Service elbService() throws Exception {
        ElbV2Service service = new ElbV2Service();
        field(ElbV2Service.class, "storageFactory").set(service, factory);
        field(ElbV2Service.class, "healthChecker").set(service, mock(ElbV2HealthChecker.class));
        Method initialize = ElbV2Service.class.getDeclaredMethod("initializeStorage");
        initialize.setAccessible(true);
        initialize.invoke(service);
        return service;
    }

    private AccountAwareStorageBackend<Map<String, TargetGroup>> targetStore() {
        return factory.create("elbv2", "elbv2-target-groups.json", TARGETS);
    }

    private List<String> targetIds(String arn) {
        return targetStore().get(REGION).orElseThrow().get(arn).getTargets().stream()
                .map(TargetDescription::getId).toList();
    }

    private static TargetGroup targetGroup(String arn) {
        TargetGroup group = new TargetGroup();
        group.setTargetGroupArn(arn);
        group.setTargetType("instance");
        group.setPort(80);
        List<TargetDescription> targets = new ArrayList<>();
        for (String id : List.of("i-owned", "i-foreign")) {
            TargetDescription target = new TargetDescription();
            target.setId(id);
            target.setPort(80);
            targets.add(target);
        }
        group.setTargets(targets);
        return group;
    }

    private static void failNextTargetWrite(AccountAwareStorageBackend<?> store) throws Exception {
        Object wal = field(ScopedStorageBackend.class, "delegate").get(store);
        Field writer = field(WalStorage.class, "walWriter");
        ((DataOutputStream) writer.get(wal)).close();
        writer.set(wal, new DataOutputStream(OutputStream.nullOutputStream()) {
            @Override
            public void flush() throws IOException {
                throw new IOException("target WAL flush failed");
            }
        });
    }

    private void closeWithoutCompaction() throws Exception {
        Object base = field(StorageFactory.class, "base").get(factory);
        // Qualified: floci-core's factory has the simple name of the AWS StorageFactory this file imports.
        List<?> stores = (List<?>) field(io.floci.core.storage.StorageFactory.class, "walBackends").get(base);
        for (Object store : stores) {
            ((WalStorage<?, ?>) store).shutdown();
        }
        // A crashed process leaves no lock behind: the OS drops it with the process.
        factory.releaseDataDirectory();
        factory = null;
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @AfterEach
    void closeStorage() {
        if (factory != null) {
            factory.shutdownAll();
        }
    }
}
