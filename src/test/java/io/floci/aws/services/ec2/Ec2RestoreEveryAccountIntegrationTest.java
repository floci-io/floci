package io.floci.aws.services.ec2;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.PublishedPortFamily;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.ContainerBackedEc2Profile;
import io.floci.aws.testing.IpPermissions;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Startup restore runs from {@code @PostConstruct}, on a thread with no request, where account-aware
 * storage resolves to the default account. These tests run it the same way, on a bare thread, for
 * an instance owned by another account. {@link ContainerBackedEc2Profile} runs EC2 container-backed,
 * and security groups are enforced by test default, so restore resolves the instance's groups.
 */
@QuarkusTest
@TestProfile(ContainerBackedEc2Profile.class)
class Ec2RestoreEveryAccountIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OTHER_ACCOUNT = "111122223333";

    @Inject
    Ec2Service service;

    /**
     * Stubbed in full before it is installed, never after. Once installed, the update thread of EC2's instance routes
     * calls it to program each restored instance, and Mockito holds a {@code doAnswer(..).when(mock)} on the mock
     * until the next call on it from any thread: a call from that thread in between takes the stub, and this
     * thread's stubbing stays unfinished, failing the next test that calls a mock on this thread.
     */
    Ec2ContainerManager containerManager;

    @InjectMock
    Ec2PortForwardManager portForwardManager;

    @InjectMock
    AmiImageResolver amiImageResolver;

    private final AtomicReference<Consumer<Instance>> persister = new AtomicReference<>();
    /** What {@code stopForShutdown} does with the instance it stops; nothing unless a test sets it. */
    private final AtomicReference<Consumer<Instance>> onStopForShutdown = new AtomicReference<>(stopped -> { });

    @BeforeEach
    void stubCollaborators() {
        when(amiImageResolver.resolveImage(any())).thenReturn(ResolvedAmiImage.minimal("floci/base:latest"));
        containerManager = mock(Ec2ContainerManager.class);
        when(containerManager.restoreMetadataRegistration(any())).thenReturn(true);
        doAnswer(invocation -> {
            onStopForShutdown.get().accept(invocation.getArgument(0));
            return null;
        }).when(containerManager).stopForShutdown(any());
        QuarkusMock.installMockForType(containerManager, Ec2ContainerManager.class);
        doAnswer(invocation -> {
            persister.set(invocation.getArgument(0));
            return null;
        }).when(portForwardManager).setPersister(any());
    }

    @Test
    void restoreKeepsAnotherAccountsInstanceRunningWhenItsSecurityGroupsAreEnforced() throws Throwable {
        Instance instance = runningInstanceOf(OTHER_ACCOUNT);

        restoreOutsideAnyRequest();

        verify(containerManager).restoreMetadataRegistration(argThat(restored -> isSame(restored, instance)));
        verify(containerManager, never()).stopForShutdown(argThat(stopped -> isSame(stopped, instance)));
        assertEquals("running", RequestScopes.callAs(OTHER_ACCOUNT,
                () -> describe(instance.getInstanceId()).getFirst().getState().getName()));
    }

    @Test
    void portForwardWritesDuringRestoreStayInTheInstancesOwnAccount() throws Throwable {
        Instance instance = runningInstanceOf(OTHER_ACCOUNT);
        doAnswer(invocation -> {
            Instance restored = invocation.getArgument(0);
            if (isSame(restored, instance)) {
                restored.getPublishedPorts().put(8080, 30080);
                persister.get().accept(restored);
            }
            return null;
        }).when(portForwardManager).restore(any());

        restoreOutsideAnyRequest();

        verify(portForwardManager).restore(argThat(restored -> isSame(restored, instance)));
        assertEquals(List.of(instance.getInstanceId()), RequestScopes.callAs(OTHER_ACCOUNT,
                () -> describe(instance.getInstanceId()).stream().map(Instance::getInstanceId).toList()));
        assertFalse(RequestScopes.callAs("000000000000", () -> describe(null).stream()
                .anyMatch(listed -> listed.getInstanceId().equals(instance.getInstanceId()))));
    }

    // Catches: a restart bringing back a forward the instance's current rules would not publish, one kept from a run
    // with enforcement off or from rules changed while Floci was down, and never publishing one they open.
    @Test
    void restoreBringsForwardsToTheInstancesCurrentRules() throws Throwable {
        Instance instance = runningInstanceOf(OTHER_ACCOUNT);
        String group = instance.getSecurityGroups().getFirst().getGroupId();
        RequestScopes.callAs(OTHER_ACCOUNT, () -> service.authorizeSecurityGroupIngress(REGION, group,
                List.of(IpPermissions.tcp(80, "0.0.0.0/0"), IpPermissions.tcp(8080, "10.0.0.0/8"))));
        clearInvocations(portForwardManager);

        restoreOutsideAnyRequest();

        verify(portForwardManager).reconcile(argThat(restored -> isSame(restored, instance)),
                eq(new Ec2PortForwardManager.DesiredPorts(Map.of(80, PublishedPortFamily.IPV4))));
    }

    @Test
    void shutdownWritesAnotherAccountsInstanceOnlyToItsOwnAccount() throws Throwable {
        Instance instance = runningInstanceOf(OTHER_ACCOUNT);
        restoreOutsideAnyRequest();
        // Stopping a container unpublishes its forwards, and the port-forward manager persists that.
        onStopForShutdown.set(stopped -> {
            if (isSame(stopped, instance)) {
                stopped.getPublishedPorts().clear();
                persister.get().accept(stopped);
            }
        });

        runOutsideAnyRequest(service::stopManagedContainers);

        verify(containerManager).stopForShutdown(argThat(stopped -> isSame(stopped, instance)));
        assertEquals("stopped", RequestScopes.callAs(OTHER_ACCOUNT,
                () -> describe(instance.getInstanceId()).getFirst().getState().getName()));
        assertFalse(RequestScopes.callAs("000000000000", () -> describe(null).stream()
                .anyMatch(listed -> listed.getInstanceId().equals(instance.getInstanceId()))));
    }

    @Test
    void portForwardWritesFromAThreadWithNoRequestStayInTheInstancesOwnAccount() throws Throwable {
        // Ec2ContainerManager stops containers on its own executor, and unpublishing a forward there
        // persists the instance with no request, and so no account, in scope.
        Instance instance = runningInstanceOf(OTHER_ACCOUNT);
        restoreOutsideAnyRequest();

        assertNotNull(persister.get(), "the service registered no port-forward persister");
        runOutsideAnyRequest(() -> persister.get().accept(instance));

        assertEquals(List.of(instance.getInstanceId()), RequestScopes.callAs(OTHER_ACCOUNT,
                () -> describe(instance.getInstanceId()).stream().map(Instance::getInstanceId).toList()));
        assertFalse(RequestScopes.callAs("000000000000", () -> describe(null).stream()
                .anyMatch(listed -> listed.getInstanceId().equals(instance.getInstanceId()))));
    }

    private Instance runningInstanceOf(String accountId) {
        return RequestScopes.callAs(accountId, () -> {
            Instance launched = service.runInstances(REGION, "ami-amazonlinux2023", "t3.micro", 1, 1,
                    null, List.of(), null, null, List.of(), null, null).getInstances().getFirst();
            launched.setDockerContainerId("container-" + launched.getInstanceId());
            launched.setState(InstanceState.running());
            return launched;
        });
    }

    private void restoreOutsideAnyRequest() throws Throwable {
        runOutsideAnyRequest(service::restoreMetadataRegistrations);
    }

    /**
     * Runs work on a fresh thread, so no request (and no account) is in scope, and rethrows what
     * it threw: an exception on another thread would otherwise end only that thread.
     */
    private static void runOutsideAnyRequest(Runnable work) throws Throwable {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                work.run();
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        thread.start();
        thread.join();
        if (failure.get() != null) {
            throw failure.get();
        }
    }

    private List<Instance> describe(String instanceId) {
        return service.describeInstances(REGION, instanceId == null ? List.of() : List.of(instanceId), Map.of())
                .stream().map(Reservation::getInstances).flatMap(List::stream).toList();
    }

    private static boolean isSame(Instance candidate, Instance instance) {
        return candidate != null && instance.getInstanceId().equals(candidate.getInstanceId());
    }
}
