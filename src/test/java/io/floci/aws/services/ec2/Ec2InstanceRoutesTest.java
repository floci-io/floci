package io.floci.aws.services.ec2;

import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceAttachment;
import io.floci.aws.services.ec2.model.NetworkInterfaceListResult;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.ec2.net.VpcRoutes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Ec2InstanceRoutesTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "eu-central-1";
    private static final String VPC = "vpc-1";

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
    private final AtomicBoolean enabled = new AtomicBoolean(true);
    private final Ec2InstanceRoutes routes = new Ec2InstanceRoutes(ec2, containers, enabled::get);

    private final Instance router = instance("i-router", "subnet-a", "10.0.1.5");
    private final Instance app = instance("i-app", "subnet-a", "10.0.1.9");
    /** The subnet's own table; a subnet without one would take {@link #main}. */
    private final RouteTable subnetTable = table("rtb-a", false, "subnet-a");
    private final RouteTable main = table("rtb-main", true, null);
    private static final List<String> FLOCI_HOSTS = List.of("floci.test", "10.0.9.9");
    private final List<VpcRoutes.Entry> throughRouter = List.of(new VpcRoutes.Entry("10.99.0.0/16", "10.0.1.5",
            "i-router"));

    @BeforeEach
    void setUp() {
        when(ec2.findInstanceById(eq(ACCOUNT), anyString())).thenAnswer(call -> switch ((String) call.getArgument(1)) {
            case "i-router" -> router;
            case "i-app" -> app;
            default -> null;
        });
        when(ec2.describeRouteTables(eq(ACCOUNT), eq(REGION), anyList(), anyMap()))
                .thenAnswer(call -> List.of(subnetTable, main));
        when(ec2.runningInstancesInVpc(ACCOUNT, REGION, VPC)).thenReturn(List.of(app));
        when(containers.runInNetworkNamespace(any(), anyString(), anyInt()))
                .thenReturn(Optional.of(new ContainerExec.Result(0, "", "", false)));
        when(containers.flociHosts(any())).thenReturn(FLOCI_HOSTS);
    }

    @Test
    void anInstanceGetsTheRoutesOfItsSubnetsTableThroughOtherInstances() {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));
        subnetTable.getRoutes().add(route("10.77.0.0/16", "i-app"));
        main.getRoutes().add(route("10.88.0.0/16", "i-router"));

        assertEquals(throughRouter, routes.routesOf(app));
    }

    /**
     * The routes a running instance's namespace holds from Floci, as a caller asks for them: those its last program
     * that succeeded reported it set, not those its table gives it. None before the first program, after one that
     * failed, or for a route the program kept as the guest's own; nothing while Floci programs none or the instance
     * doesn't run.
     */
    @Test
    void theProgrammedRoutesOfAnInstanceAreTheOnesItsLastProgramReportedItSet() {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));

        assertEquals(Optional.of(List.of()), routes.programmedRoutesOf(app));
        programReporting(new ContainerExec.Result(0, "set the route to 10.99.0.0/16", "", false));
        assertEquals(Optional.of(throughRouter), routes.programmedRoutesOf(app));
        programReporting(new ContainerExec.Result(0, "kept the route to 10.99.0.0/16: it isn't Floci's", "", false));
        assertEquals(Optional.of(List.of()), routes.programmedRoutesOf(app));
        programReporting(new ContainerExec.Result(0, "set the route to 10.99.0.0/16", "", false));
        programReporting(new ContainerExec.Result(1, "set the route to 10.99.0.0/16", "RTNETLINK answers: error",
                false));
        assertEquals(Optional.of(List.of()), routes.programmedRoutesOf(app));
        programReporting(new ContainerExec.Result(0, "set the route to 10.99.0.0/16", "", false));
        programReporting(new ContainerExec.Result(0, "set the route to 10.99.0.0/16", "", true));
        assertEquals(Optional.of(List.of()), routes.programmedRoutesOf(app));

        programReporting(new ContainerExec.Result(0, "set the route to 10.99.0.0/16", "", false));
        enabled.set(false);
        assertEquals(Optional.empty(), routes.programmedRoutesOf(app));
        enabled.set(true);
        app.setState(InstanceState.stopped());
        assertEquals(Optional.empty(), routes.programmedRoutesOf(app));
    }

    /** A reboot or a stop takes the namespace that held the routes; the next one holds none until it is programmed. */
    @Test
    void aRebootOrAStopForgetsTheRoutesTheNamespaceHeld() {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));
        programReporting(new ContainerExec.Result(0, "set the route to 10.99.0.0/16", "", false));

        routes.namespaceRestarting(app);

        assertEquals(Optional.of(List.of()), routes.programmedRoutesOf(app));

        programReporting(new ContainerExec.Result(0, "set the route to 10.99.0.0/16", "", false));
        app.setState(InstanceState.stopped());
        routes.namespaceGone(app);
        app.setState(InstanceState.running());

        assertEquals(Optional.of(List.of()), routes.programmedRoutesOf(app));
    }

    /**
     * A program whose run the reboot overtakes (its script finished in the namespace that then went, its result back
     * after the reboot was told) counts for none: the namespace it set routes in is gone.
     */
    @Test
    void aProgramOvertakenByARebootCountsForNone() {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));
        when(containers.runInNetworkNamespace(eq(app), anyString(), anyInt())).thenAnswer(call -> {
            routes.namespaceRestarting(app);
            return Optional.of(new ContainerExec.Result(0, "set the route to 10.99.0.0/16", "", false));
        });

        routes.namespaceReady(app, false);

        assertEquals(Optional.of(List.of()), routes.programmedRoutesOf(app));
        programReporting(new ContainerExec.Result(0, "set the route to 10.99.0.0/16", "", false));
        assertEquals(Optional.of(throughRouter), routes.programmedRoutesOf(app), "programmed in the new namespace");
    }

    /** Programs {@link #app}'s namespace, its run answering {@code result}. */
    private void programReporting(ContainerExec.Result result) {
        when(containers.runInNetworkNamespace(eq(app), anyString(), anyInt())).thenReturn(Optional.of(result));
        routes.namespaceReady(app, false);
    }

    /** Over IP-in-IP to the router of the connection on the instance's VPC network, while it has one. */
    @Test
    void aRouteToAPeeringConnectionGoesThroughItsRouterAndIsABlackholeWithoutOne() {
        Route toPeer = new Route();
        toPeer.setDestinationCidrBlock("10.98.0.0/16");
        toPeer.setVpcPeeringConnectionId("pcx-1");
        subnetTable.getRoutes().add(toPeer);
        when(ec2.vpcPeeringRouterAddress("pcx-1", ACCOUNT, REGION, VPC)).thenReturn(Optional.of("10.0.0.3"));

        assertEquals(List.of(new VpcRoutes.Entry("10.98.0.0/16", "10.0.0.3", null, true)), routes.routesOf(app));

        when(ec2.vpcPeeringRouterAddress("pcx-1", ACCOUNT, REGION, VPC)).thenReturn(Optional.empty());

        assertEquals(List.of(new VpcRoutes.Entry("10.98.0.0/16", null, null)), routes.routesOf(app));
    }

    /** Its firewall would check the tunnel's packets as the router's, so the traffic is dropped, not lost unexplained. */
    @Test
    void aRouteToAPeeringConnectionIsABlackholeUnderSecurityGroupEnforcement() {
        Route toPeer = new Route();
        toPeer.setDestinationCidrBlock("10.98.0.0/16");
        toPeer.setVpcPeeringConnectionId("pcx-1");
        subnetTable.getRoutes().add(toPeer);
        when(ec2.vpcPeeringRouterAddress("pcx-1", ACCOUNT, REGION, VPC)).thenReturn(Optional.of("10.0.0.3"));
        when(ec2.isSecurityGroupEnforcementEnabled()).thenReturn(true);

        assertEquals(List.of(new VpcRoutes.Entry("10.98.0.0/16", null, null)), routes.routesOf(app));
    }

    @Test
    void anInstanceOfASubnetWithoutItsOwnTableGetsTheMainTablesRoutes() {
        Instance other = instance("i-other", "subnet-b", "10.0.2.4");
        main.getRoutes().add(route("10.88.0.0/16", "i-router"));

        assertEquals(List.of(new VpcRoutes.Entry("10.88.0.0/16", "10.0.1.5", "i-router")), routes.routesOf(other));
    }

    @Test
    void aRouteThroughAnInterfaceOfTheInstanceItselfIsLeftOut() {
        NetworkInterface secondary = new NetworkInterface();
        secondary.setNetworkInterfaceId("eni-secondary");
        secondary.setPrivateIpAddress("10.0.1.50");
        NetworkInterfaceAttachment attachment = new NetworkInterfaceAttachment();
        attachment.setInstanceId("i-app");
        attachment.setStatus("attached");
        secondary.setAttachment(attachment);
        when(ec2.describeNetworkInterfaces(eq(ACCOUNT), eq(REGION), eq(List.of("eni-secondary")), anyMap()))
                .thenReturn(new NetworkInterfaceListResult(List.of(secondary), null));
        Route throughItself = new Route();
        throughItself.setDestinationCidrBlock("10.66.0.0/16");
        throughItself.setNetworkInterfaceId("eni-secondary");
        subnetTable.getRoutes().add(throughItself);

        assertEquals(List.of(), routes.routesOf(app));
    }

    /** As AWS does: the traffic is dropped, not sent around a stopped firewall or NAT instance by another route. */
    @Test
    void aRouteThroughAnInstanceThatIsNotRunningIsABlackhole() {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));
        for (InstanceState state : List.of(InstanceState.pending(), InstanceState.stopping(), InstanceState.stopped(),
                InstanceState.shuttingDown(), InstanceState.terminated())) {
            router.setState(state);

            assertEquals(List.of(new VpcRoutes.Entry("10.99.0.0/16", null, "i-router")), routes.routesOf(app),
                    state.getName());
        }
    }

    @Test
    void aRouteToADetachedInterfaceOrAGoneTargetIsABlackhole() {
        NetworkInterface detached = new NetworkInterface();
        detached.setNetworkInterfaceId("eni-detached");
        detached.setPrivateIpAddress("10.0.1.70");
        when(ec2.describeNetworkInterfaces(eq(ACCOUNT), eq(REGION), eq(List.of("eni-detached")), anyMap()))
                .thenReturn(new NetworkInterfaceListResult(List.of(detached), null));
        Route toDetached = new Route();
        toDetached.setDestinationCidrBlock("10.98.0.0/16");
        toDetached.setNetworkInterfaceId("eni-detached");
        subnetTable.getRoutes().add(toDetached);
        subnetTable.getRoutes().add(route("10.97.0.0/16", "i-gone"));

        assertEquals(List.of(new VpcRoutes.Entry("10.98.0.0/16", null, null),
                new VpcRoutes.Entry("10.97.0.0/16", null, "i-gone")), routes.routesOf(app));
    }

    @Test
    void aNamespaceThatComesUpIsProgrammedEachTime() {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));

        routes.namespaceReady(app, false);
        routes.namespaceReady(app, false);

        verify(containers, times(2)).runInNetworkNamespace(eq(app), eq(VpcRoutes.script(throughRouter, FLOCI_HOSTS)),
                anyInt());
    }

    /** A VPC that has never had a programmable route: its instances hold none of Floci's routes. */
    @Test
    void nothingRunsForAnInstanceOfAVpcThatHasNeverHadRoutes() throws Exception {
        routes.namespaceReady(app, false);
        routes.onRouteTableUpdated(REGION, subnetTable);
        routes.awaitUpdates();

        verify(containers, never()).runInNetworkNamespace(any(), anyString(), anyInt());
    }

    @Test
    void aRouteRemovedFromTheTableIsRemovedFromTheInstance() throws Exception {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));
        routes.namespaceReady(app, false);

        subnetTable.getRoutes().removeIf(route -> "i-router".equals(route.getInstanceId()));
        routes.onRouteTableUpdated(REGION, subnetTable);
        routes.awaitUpdates();

        verify(containers).runInNetworkNamespace(eq(app), eq(VpcRoutes.script(List.of(), FLOCI_HOSTS)), anyInt());
    }

    /** Stored stopped or terminated before the instances of its VPC hear of it. */
    @Test
    void anInstanceGoingAwayTakesTheRoutesThroughIt() throws Exception {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));
        routes.namespaceReady(app, false);

        router.setState(InstanceState.stopped());
        routes.namespaceGone(router);
        routes.awaitUpdates();

        verify(containers).runInNetworkNamespace(eq(app), eq(VpcRoutes.script(
                List.of(new VpcRoutes.Entry("10.99.0.0/16", null, "i-router")), FLOCI_HOSTS)), anyInt());
    }

    @Test
    void anInstanceComingUpAtANewAddressMovesTheRoutesThroughIt() throws Exception {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));
        when(ec2.runningInstancesInVpc(ACCOUNT, REGION, VPC)).thenReturn(List.of(app, router));

        router.setContainerBridgeIp("10.0.1.77");
        routes.namespaceReady(router, false);
        routes.awaitUpdates();

        verify(containers).runInNetworkNamespace(eq(app), eq(VpcRoutes.script(
                List.of(new VpcRoutes.Entry("10.99.0.0/16", "10.0.1.77", "i-router")), FLOCI_HOSTS)), anyInt());
    }

    @Test
    void anInstanceThatIsNotRunningIsNotProgrammed() throws Exception {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));
        app.setState(InstanceState.stopping());

        routes.namespaceReady(app, false);
        routes.restored(app);
        routes.awaitUpdates();

        verify(containers, never()).runInNetworkNamespace(any(), anyString(), anyInt());
    }

    @Test
    void aRestoredInstanceIsProgrammed() throws Exception {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));

        routes.restored(app);
        routes.awaitUpdates();

        verify(containers).runInNetworkNamespace(eq(app), eq(VpcRoutes.script(throughRouter, FLOCI_HOSTS)), anyInt());
    }

    /** Its namespace may hold Floci's routes from before Floci restarted, even with none due now. */
    @Test
    void aRestoredInstanceIsReconciledEvenWithNoRoutesDue() throws Exception {
        routes.restored(app);
        routes.awaitUpdates();

        verify(containers).runInNetworkNamespace(eq(app), eq(VpcRoutes.script(List.of(), FLOCI_HOSTS)), anyInt());
    }

    /** A restore reconciles the instance once; its VPC, without routes, still runs nothing for later events. */
    @Test
    void aRestoreDoesNotMakeAVpcWithoutRoutesRunForEveryEvent() throws Exception {
        routes.restored(app);
        routes.awaitUpdates();

        routes.onRouteTableUpdated(REGION, subnetTable);
        routes.awaitUpdates();

        verify(containers, times(1)).runInNetworkNamespace(any(), anyString(), anyInt());
    }

    /** As an interface a route goes to is attached or detached. */
    @Test
    void aChangedTargetReprogramsTheVpc() throws Exception {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));

        routes.vpcChanged(ACCOUNT, REGION, VPC);
        routes.awaitUpdates();

        verify(containers).runInNetworkNamespace(eq(app), eq(VpcRoutes.script(throughRouter, FLOCI_HOSTS)), anyInt());
    }

    /** Where the instance reaches its metadata; routes covering Floci's own addresses are left out by the script. */
    @Test
    void aLinkLocalRouteIsLeftOut() {
        subnetTable.getRoutes().add(route("169.254.169.254/32", "i-router"));
        subnetTable.getRoutes().add(route("169.254.0.0/16", "i-router"));
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));

        assertEquals(throughRouter, routes.routesOf(app));
    }

    /** A host name the script can't quote is as unresolvable: the script fails closed, keeping blackholes. */
    @Test
    void aFlociHostThatIsNotAHostNameFailsTheScriptClosed() {
        assertEquals("""
                status=0
                floci=''
                echo 'an address of Floci is not a host name: none programmed, blackholes kept' >&2
                ip -4 route show proto 252 | while read -r type destination rest; do [ "$type" = blackhole ] || ip \
                route del "$type" proto 252; done
                exit 3
                """, VpcRoutes.script(List.of(
                new VpcRoutes.Entry("10.99.0.0/16", "10.0.1.5", "i-router"),
                new VpcRoutes.Entry("10.95.0.0/16", null, "i-stopped")), List.of("floci.test; reboot")));
    }

    /** A firewall helper's namespace outlives the workload: a route deleted meanwhile must still go. */
    @Test
    void aNamespaceThatMayHoldRoutesIsReconciledEvenWithNoneDue() {
        routes.namespaceReady(app, true);

        verify(containers).runInNetworkNamespace(eq(app), eq(VpcRoutes.script(List.of(), FLOCI_HOSTS)), anyInt());
    }

    /** Only the primary interface's address is assigned in Docker. */
    @Test
    void aRouteToASecondaryInterfaceGoesThroughItsInstancesAddress() {
        when(ec2.isVpcNetworkEnabled()).thenReturn(true);
        NetworkInterface secondary = new NetworkInterface();
        secondary.setNetworkInterfaceId("eni-router-1");
        secondary.setPrivateIpAddress("10.0.1.60");
        NetworkInterfaceAttachment attachment = new NetworkInterfaceAttachment();
        attachment.setInstanceId("i-router");
        attachment.setStatus("attached");
        attachment.setDeviceIndex(1);
        secondary.setAttachment(attachment);
        when(ec2.describeNetworkInterfaces(eq(ACCOUNT), eq(REGION), eq(List.of("eni-router-1")), anyMap()))
                .thenReturn(new NetworkInterfaceListResult(List.of(secondary), null));
        Route toInterface = new Route();
        toInterface.setDestinationCidrBlock("10.99.0.0/16");
        toInterface.setNetworkInterfaceId("eni-router-1");
        subnetTable.getRoutes().add(toInterface);

        assertEquals(throughRouter, routes.routesOf(app));
    }

    @Test
    void nothingIsProgrammedWhenRouteProgrammingIsOff() throws Exception {
        enabled.set(false);
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));

        routes.namespaceReady(app, false);
        routes.onRouteTableUpdated(REGION, subnetTable);
        routes.awaitUpdates();

        verify(ec2, never()).runningInstancesInVpc(anyString(), anyString(), anyString());
        verify(containers, never()).runInNetworkNamespace(any(), anyString(), anyInt());
    }

    @Test
    void theScriptDeletesFlocisOtherRoutesAndSetsEachOfItsOwn() {
        String script = VpcRoutes.script(List.of(new VpcRoutes.Entry("10.99.0.0/16", "10.0.1.5", "i-router"),
                new VpcRoutes.Entry("192.0.2.7/32", null, "i-other"),
                new VpcRoutes.Entry("10.98.0.0/16", "10.0.0.3", null, true)), FLOCI_HOSTS);

        assertEquals("""
                status=0
                floci=''
                addresses=$(getent ahostsv4 'floci.test' | awk '{print $1}' | sort -u)
                if [ -z "$addresses" ]; then
                  echo 'could not resolve floci.test, where the namespace reaches Floci: none programmed, blackholes kept' \
                >&2
                  ip -4 route show proto 252 | while read -r type destination rest; do [ "$type" = blackhole ] || \
                ip route del "$type" proto 252; done
                  exit 3
                fi
                floci="$floci $addresses"
                addresses=$(getent ahostsv4 '10.0.9.9' | awk '{print $1}' | sort -u)
                if [ -z "$addresses" ]; then
                  echo 'could not resolve 10.0.9.9, where the namespace reaches Floci: none programmed, blackholes kept' \
                >&2
                  ip -4 route show proto 252 | while read -r type destination rest; do [ "$type" = blackhole ] || \
                ip route del "$type" proto 252; done
                  exit 3
                fi
                floci="$floci $addresses"
                floci="$floci $(ip -4 route show default | awk '{print $3}')"
                covers() {
                  echo $floci | awk -v cidr="$1" 'function n(a, p) { split(a, p, "."); return ((p[1] * 256 + p[2]) \
                * 256 + p[3]) * 256 + p[4] }
                    { split(cidr, c, "/"); base = n(c[1]); size = 2 ^ (32 - c[2]); for (i = 1; i <= NF; i++) { x = \
                n($i); if (x >= base && x < base + size) found = 1 } }
                    END { exit !found }'
                }
                tunnel() {
                  src=$(ip -4 route get "$1" | sed -n 's/.* src \\([0-9.]*\\).*/\\1/p')
                  [ -n "$src" ] || return 1
                  case "$(ip -d link show "$2" 2>/dev/null)" in
                    *"remote $1 local $src "*) ;;
                    *) ip link del "$2" 2>/dev/null; ip link add "$2" type ipip local "$src" remote "$1" || return \
                1 ;;
                  esac
                  ip addr replace "$src/32" dev "$2" && ip link set "$2" up && tunnels="$tunnels $2 "
                }
                keep=' '
                tunnels=' '
                if covers 10.99.0.0/16; then
                  echo 'left out the route to 10.99.0.0/16: it covers an address the namespace reaches Floci at' >&2
                else
                  keep="${keep}10.99.0.0/16 "
                fi
                if covers 192.0.2.7/32; then
                  echo 'left out the route to 192.0.2.7/32: it covers an address the namespace reaches Floci at' >&2
                else
                  keep="${keep}192.0.2.7/32 192.0.2.7 "
                fi
                if covers 10.98.0.0/16; then
                  echo 'left out the route to 10.98.0.0/16: it covers an address the namespace reaches Floci at' >&2
                else
                  keep="${keep}10.98.0.0/16 "
                fi
                ip -4 route show proto 252 | while read -r type destination rest; do
                  [ "$type" = blackhole ] || { destination=$type; type=; }
                  case "$keep" in *" $destination "*) ;; *) ip route del $type "$destination" proto 252 || echo \
                "could not delete $destination" >&2 ;; esac
                done
                case "$keep" in *" 10.99.0.0/16 "*)
                  case "$(ip -4 route show exact 10.99.0.0/16)" in
                    ''|*'proto 252'*) ip route replace 10.99.0.0/16 via 10.0.1.5 proto 252 && echo 'set the route \
                to 10.99.0.0/16' || { echo 'could not route 10.99.0.0/16 via 10.0.1.5' >&2; status=1; } ;;
                    *) echo 'kept the route to 10.99.0.0/16 that is not Floci'"'"'s' >&2 ;;
                  esac ;;
                esac
                case "$keep" in *" 192.0.2.7/32 "*)
                  case "$(ip -4 route show exact 192.0.2.7/32)" in
                    ''|*'proto 252'*) ip route replace blackhole 192.0.2.7/32 proto 252 && echo 'set the route to \
                192.0.2.7/32' || { echo 'could not route 192.0.2.7/32 blackhole' >&2; status=1; } ;;
                    *) echo 'kept the route to 192.0.2.7/32 that is not Floci'"'"'s' >&2 ;;
                  esac ;;
                esac
                case "$keep" in *" 10.98.0.0/16 "*)
                  case "$(ip -4 route show exact 10.98.0.0/16)" in
                    ''|*'proto 252'*) tunnel 10.0.0.3 flp0a000003 && ip route replace 10.98.0.0/16 dev flp0a000003 \
                src "$src" proto 252 && echo 'set the route to 10.98.0.0/16' || { echo 'could not route 10.98.0.0/16 \
                through the peering router 10.0.0.3' >&2; status=1; } ;;
                    *) echo 'kept the route to 10.98.0.0/16 that is not Floci'"'"'s' >&2 ;;
                  esac ;;
                esac
                for device in $(ip -o link show type ipip | sed -n 's/^[0-9]*: \\(flp[0-9a-f]*\\)[@:].*/\\1/p'); do
                  case "$tunnels" in *" $device "*) ;; *) ip link del "$device" ;; esac
                done
                exit $status
                """, script);
    }

    private static Instance instance(String id, String subnet, String address) {
        Instance instance = new Instance();
        instance.setInstanceId(id);
        instance.setOwnerId(ACCOUNT);
        instance.setRegion(REGION);
        instance.setVpcId(VPC);
        instance.setSubnetId(subnet);
        instance.setContainerBridgeIp(address);
        instance.setState(InstanceState.running());
        return instance;
    }

    private static RouteTable table(String id, boolean main, String subnet) {
        RouteTable table = new RouteTable();
        table.setRouteTableId(id);
        table.setVpcId(VPC);
        table.setOwnerId(ACCOUNT);
        table.setRegion(REGION);
        table.setRoutes(new ArrayList<>(List.of(new Route("10.0.0.0/16", "local", "CreateRouteTable"))));
        RouteTableAssociation association = new RouteTableAssociation();
        association.setRouteTableId(id);
        association.setMain(main);
        association.setSubnetId(subnet);
        table.setAssociations(new ArrayList<>(List.of(association)));
        return table;
    }

    private static Route route(String destination, String instanceId) {
        Route route = new Route();
        route.setDestinationCidrBlock(destination);
        route.setInstanceId(instanceId);
        return route;
    }
}
