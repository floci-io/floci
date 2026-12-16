package io.floci.aws.services.ecs.container;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.cloudmap.CloudMapService;
import io.floci.aws.services.cloudmap.model.Instance;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ecs.model.ServiceConnectAlias;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Service Connect proxy's listeners, hosts entries and targets, without Docker. */
class EcsServiceConnectProxyTest {

    private static final List<ServiceConnectAlias> ALIASES = List.of(
            new ServiceConnectAlias("orders.shop", 8080, "127.255.0.1", "srv-orders"),
            new ServiceConnectAlias("payments.shop", 80, "127.255.0.2", "srv-payments"));

    private final CloudMapService cloudMapService = mock(CloudMapService.class);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final SecurityGroupFirewallManager firewallManager = mock(SecurityGroupFirewallManager.class);
    private final EcsServiceConnectProxy proxy =
            new EcsServiceConnectProxy(lifecycleManager, cloudMapService, firewallManager);

    @Test
    void eachAliasResolvesToItsOwnAddressThroughTheHostsFile() {
        assertEquals(List.of("orders.shop:127.255.0.1", "payments.shop:127.255.0.2"),
                EcsServiceConnectProxy.hostEntries(List.of(
                        new ServiceConnectAlias("orders.shop", 80, "127.255.0.1", "srv-orders"),
                        new ServiceConnectAlias("payments.shop", 80, "127.255.0.2", "srv-payments"))));
    }

    @Test
    void theProxyListensOnAPortOfItsOwnOnEachAliasAddressAndWaitsUntilEachAnswers() {
        String script = EcsServiceConnectProxy.startScript(List.of(
                new ServiceConnectAlias("orders.shop", 80, "127.255.0.1", "srv-orders"),
                new ServiceConnectAlias("payments.shop", 80, "127.255.0.2", "srv-payments")), List.of(61000, 61001));

        assertEquals("set -e; mkdir -p /run/floci-service-connect; "
                + "printf '%s\\n' '#!/bin/sh' 'set -- $(shuf -n 1 \"$1\")' '[ -n \"$2\" ] || exit 0' "
                + "'exec socat - \"TCP:$1:$2,nodelay\"' > /run/floci-service-connect/connect; "
                + "chmod 755 /run/floci-service-connect/connect; "
                + ": > /run/floci-service-connect/0; setsid socat "
                + "'TCP-LISTEN:61000,bind=127.255.0.1,fork,reuseaddr,nodelay,backlog=4096' "
                + "'EXEC:/run/floci-service-connect/connect /run/floci-service-connect/0' </dev/null >/dev/null 2>&1 & "
                + "echo $! >> /run/floci-service-connect/listeners; "
                + ": > /run/floci-service-connect/1; setsid socat "
                + "'TCP-LISTEN:61001,bind=127.255.0.2,fork,reuseaddr,nodelay,backlog=4096' "
                + "'EXEC:/run/floci-service-connect/connect /run/floci-service-connect/1' </dev/null >/dev/null 2>&1 & "
                + "echo $! >> /run/floci-service-connect/listeners; "
                + "for try in $(seq 50); do up=1; "
                + "socat -u /dev/null 'TCP:127.255.0.1:61000,nodelay' 2>/dev/null || up=0; "
                + "socat -u /dev/null 'TCP:127.255.0.2:61001,nodelay' 2>/dev/null || up=0; "
                + "[ $up = 1 ] && exit 0; sleep 0.1; done; "
                + "echo 'a Service Connect listener did not start' >&2; exit 1", script);
    }

    @Test
    void theAliasPortsAreSentToTheListenersSoTheTasksOwnApplicationKeepsItsPort() {
        assertEquals("printf 'add table ip floci_service_connect\\n"
                + "add chain ip floci_service_connect output { type nat hook output priority -100; }\\n"
                + "add rule ip floci_service_connect output ip daddr 127.255.0.1 tcp dport 8080 "
                + "dnat to 127.255.0.1:61000\\n"
                + "add rule ip floci_service_connect output ip daddr 127.255.0.2 tcp dport 80 "
                + "dnat to 127.255.0.2:61001\\n' | nft -f -",
                EcsServiceConnectProxy.natScript(ALIASES, List.of(61000, 61001)));
    }

    @Test
    void theListenersTakeNoPortTheTaskMaps() {
        when(firewallManager.runInNamespace(eq("helper"), anyString(), anyInt()))
                .thenReturn(new ContainerExec.Result(0, "", "", false));
        EcsServiceConnectProxy started = startedProxy();

        started.start("task", "helper", ALIASES, Set.of(8080, 61000));

        ArgumentCaptor<String> nat = ArgumentCaptor.forClass(String.class);
        verify(firewallManager).runInNamespace(eq("helper"), nat.capture(), anyInt());
        assertEquals(EcsServiceConnectProxy.natScript(ALIASES, List.of(61001, 61002)), nat.getValue());
        assertEquals(List.of(EcsServiceConnectProxy.startScript(ALIASES, List.of(61001, 61002))),
                listenerScripts(started, 2));
    }

    @Test
    void theListenersStartAndAnswerBeforeTheRulesAndTakeNoAliasPort() {
        List<ServiceConnectAlias> oneAddress = List.of(
                new ServiceConnectAlias("orders.shop", 8080, "127.255.0.1", "srv-orders"),
                new ServiceConnectAlias("orders.shop", 61000, "127.255.0.1", "srv-orders"));
        when(firewallManager.runInNamespace(eq("helper"), anyString(), anyInt()))
                .thenReturn(new ContainerExec.Result(0, "", "", false));
        EcsServiceConnectProxy started = startedProxy();

        started.start("task", "helper", oneAddress, Set.of());

        // 61000 is an alias port, which the rule sends to a listener: a listener there would be checked through it.
        InOrder order = inOrder(started, firewallManager);
        order.verify(started).exec(eq("helper"),
                eq(new String[]{"sh", "-c", EcsServiceConnectProxy.startScript(oneAddress, List.of(61001, 61002))}),
                any());
        order.verify(firewallManager).runInNamespace("helper",
                EcsServiceConnectProxy.natScript(oneAddress, List.of(61001, 61002)), 30);
    }

    @Test
    void natRulesThatTimedOutAreDeletedBeforeTheListenersTakeTheAliasPorts() {
        when(firewallManager.runInNamespace(eq("helper"), anyString(), anyInt()))
                .thenReturn(new ContainerExec.Result(-1, "", "", true));
        EcsServiceConnectProxy started = startedProxy();

        started.start("task", "helper", ALIASES, Set.of());

        InOrder order = inOrder(started, firewallManager);
        order.verify(firewallManager).runInNamespace("helper",
                EcsServiceConnectProxy.DELETE_NAT_SCRIPT, 30);
        // The timed-out rules may still exist, or appear later, so the first listeners keep running for them.
        order.verify(started).exec(eq("helper"),
                eq(new String[]{"sh", "-c", EcsServiceConnectProxy.startScript(ALIASES, List.of(8080, 80))}), any());
    }

    @Test
    void withoutNatRulesTheListenersTakeTheAliasPortsThemselvesInPlaceOfTheFirst() {
        when(firewallManager.runInNamespace(eq("helper"), anyString(), anyInt()))
                .thenReturn(new ContainerExec.Result(1, "", "Error: Could not process rule: No such file", false));
        EcsServiceConnectProxy started = startedProxy();

        started.start("task", "helper", ALIASES, Set.of());

        // nft -f failed as a whole, so no rule sends an alias port to the first listeners: they stop.
        assertEquals(EcsServiceConnectProxy.startScript(ALIASES, List.of(8080, 80), true),
                listenerScripts(started, 3).get(1));
        verify(firewallManager, never()).runInNamespace("helper", EcsServiceConnectProxy.DELETE_NAT_SCRIPT, 30);
    }


    @Test
    void aNatRunWithAnUnknownOutcomeKeepsTheFirstListeners() {
        // No status (-1), or killed after the kernel may have taken the batch (137, 143).
        for (int status : new int[]{-1, 137, 143}) {
            reset(firewallManager);
            when(firewallManager.runInNamespace(eq("helper"), anyString(), anyInt()))
                    .thenReturn(new ContainerExec.Result(status, "", "", false));
            EcsServiceConnectProxy started = startedProxy();

            started.start("task", "helper", ALIASES, Set.of());

            assertEquals(EcsServiceConnectProxy.startScript(ALIASES, List.of(8080, 80)),
                    listenerScripts(started, 3).get(1), "exit status " + status);
            verify(firewallManager).runInNamespace("helper", EcsServiceConnectProxy.DELETE_NAT_SCRIPT, 30);
        }
    }

    @Test
    void stoppingTheFirstListenersKillsTheProcessesTheStartRecorded() {
        String mkdir = "set -e; mkdir -p /run/floci-service-connect; ";
        String plain = EcsServiceConnectProxy.startScript(ALIASES, List.of(8080, 80));

        assertEquals(mkdir
                + "if [ -f /run/floci-service-connect/listeners ]; then kill $(cat /run/floci-service-connect/listeners) "
                + "2>/dev/null || true; rm -f /run/floci-service-connect/listeners; fi; "
                + plain.substring(mkdir.length()),
                EcsServiceConnectProxy.startScript(ALIASES, List.of(8080, 80), true));
    }

    @Test
    void theListenersTakePortsBelowTheFirstWhenTheTaskMapsThoseAbove() {
        Set<Integer> mapped = new HashSet<>(EcsContainerManager.portRange("61000-65535"));

        assertEquals(List.of(15000, 15001), EcsServiceConnectProxy.listenerPorts(ALIASES, mapped));
    }

    @Test
    void aNamespaceTheNatRulesCantReachFallsBackToo() {
        when(firewallManager.runInNamespace(eq("helper"), anyString(), anyInt()))
                .thenThrow(new IllegalStateException("helper image missing"));
        EcsServiceConnectProxy started = startedProxy();

        started.start("task", "helper", ALIASES, Set.of());

        assertEquals(EcsServiceConnectProxy.startScript(ALIASES, List.of(8080, 80)), listenerScripts(started, 3).get(1));
    }

    private EcsServiceConnectProxy startedProxy() {
        when(cloudMapService.listInstances(anyString())).thenReturn(List.of());
        EcsServiceConnectProxy started = spy(proxy);
        doNothing().when(started).exec(anyString(), any(), any());
        return started;
    }

    /** The listener scripts of the {@code execs} execs {@code started} ran, the last being the targets' write. */
    private static List<String> listenerScripts(EcsServiceConnectProxy started, int execs) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<String[]> cmd = ArgumentCaptor.forClass(String[].class);
        verify(started, times(execs)).exec(eq("helper"), cmd.capture(), env.capture());
        List<String[]> listeners = cmd.getAllValues().subList(0, execs - 1);
        listeners.forEach(c -> assertTrue(c.length == 3 && "sh".equals(c[0]), "the listeners start through sh -c"));
        return listeners.stream().map(c -> c[2]).toList();
    }

    @Test
    void aTargetIsEachInstanceWithAnIpv4AddressAndAPort() {
        when(cloudMapService.listInstances("srv-orders")).thenReturn(List.of(
                instance("172.31.0.5", "80"),
                // On the Docker host's loopback, as a bridge task is when Floci runs on the host: no task reaches it.
                instance("127.0.0.1", "49153"),
                instance("not-an-address", "80"),
                instance("172.31.0.6", "0"),
                instance("172.31.0.7", null),
                instance("172.31.0.8 1.2.3.4", "80")));

        assertEquals(List.of("172.31.0.5 80"), proxy.targets("srv-orders"));
    }

    @Test
    void anEndpointThatIsGoneHasNoTargets() {
        when(cloudMapService.listInstances("srv-gone"))
                .thenThrow(new AwsException("ServiceNotFound", "Service not found: srv-gone", 404));

        assertEquals(List.of(), proxy.targets("srv-gone"));
    }

    private static Instance instance(String address, String port) {
        Map<String, String> attributes = new HashMap<>();
        attributes.put("AWS_INSTANCE_IPV4", address);
        if (port != null) {
            attributes.put("AWS_INSTANCE_PORT", port);
        }
        Instance instance = new Instance();
        instance.setAttributes(attributes);
        return instance;
    }
}
