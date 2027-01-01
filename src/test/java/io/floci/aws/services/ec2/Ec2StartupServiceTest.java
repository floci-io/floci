package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.ElbV2StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class Ec2StartupServiceTest {

    private final Ec2Service service = mock(Ec2Service.class);
    private final Ec2StartupHook hook = new Ec2StartupHook(service);

    /**
     * The first ELBv2 health check of an instance target calls the service under a deadline that interrupts it. The
     * instances are restored by then, after the storage load, so that deadline cannot cancel their restore.
     */
    @Test
    void theInstancesAreRestoredAfterTheStorageLoadAndBeforeTheLoadBalancersHealthChecks() {
        ElbV2StartupHook loadBalancers = new ElbV2StartupHook(mock(EmulatorConfig.class), mock(ElbV2Service.class));

        assertTrue(hook.startupOrder() > StartupOrder.STORAGE_LOAD, "the stored instances must be loaded");
        assertTrue(hook.startupOrder() < loadBalancers.startupOrder(), "the health checks must find them restored");
        verifyNoInteractions(service);
    }

    @Test
    void startupSeedsThroughTheSameEntryPointAsReset() {
        hook.onStartup();

        verify(service).seedDefaultRegionIfEnabled();
    }
}
