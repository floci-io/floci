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
    }

    @Test
    void anInstanceGetsTheRoutesOfItsSubnetsTableThroughOtherInstances() {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));
        subnetTable.getRoutes().add(route("10.77.0.0/16", "i-app"));
        main.getRoutes().add(route("10.88.0.0/16", "i-router"));

        assertEquals(throughRouter, routes.routesOf(app));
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

    @Test
    void anInstanceThatIsNotRunningTakesNoRoutesThroughIt() {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));
        for (InstanceState state : List.of(InstanceState.pending(), InstanceState.stopping(), InstanceState.stopped(),
                InstanceState.shuttingDown(), InstanceState.terminated())) {
            router.setState(state);

            assertEquals(List.of(), routes.routesOf(app), state.getName());
        }
    }

    @Test
    void aNamespaceThatComesUpIsProgrammedEachTime() {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));

        routes.namespaceReady(app, false);
        routes.namespaceReady(app, false);

        verify(containers, times(2)).runInNetworkNamespace(eq(app), eq(Ec2InstanceRoutes.script(throughRouter)),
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

        verify(containers).runInNetworkNamespace(eq(app), eq(Ec2InstanceRoutes.script(List.of())), anyInt());
    }

    /** Stored stopped or terminated before the instances of its VPC hear of it. */
    @Test
    void anInstanceGoingAwayTakesTheRoutesThroughIt() throws Exception {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));
        routes.namespaceReady(app, false);

        router.setState(InstanceState.stopped());
        routes.namespaceGone(router);
        routes.awaitUpdates();

        verify(containers).runInNetworkNamespace(eq(app), eq(Ec2InstanceRoutes.script(List.of())), anyInt());
    }

    @Test
    void anInstanceComingUpAtANewAddressMovesTheRoutesThroughIt() throws Exception {
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));
        when(ec2.runningInstancesInVpc(ACCOUNT, REGION, VPC)).thenReturn(List.of(app, router));

        router.setContainerBridgeIp("10.0.1.77");
        routes.namespaceReady(router, false);
        routes.awaitUpdates();

        verify(containers).runInNetworkNamespace(eq(app), eq(Ec2InstanceRoutes.script(
                List.of(new VpcRoutes.Entry("10.99.0.0/16", "10.0.1.77", "i-router")))), anyInt());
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

        verify(containers).runInNetworkNamespace(eq(app), eq(Ec2InstanceRoutes.script(throughRouter)), anyInt());
    }

    /** Its namespace may hold Floci's routes from before Floci restarted, even with none due now. */
    @Test
    void aRestoredInstanceIsReconciledEvenWithNoRoutesDue() throws Exception {
        routes.restored(app);
        routes.awaitUpdates();

        verify(containers).runInNetworkNamespace(eq(app), eq(Ec2InstanceRoutes.script(List.of())), anyInt());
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

        verify(containers).runInNetworkNamespace(eq(app), eq(Ec2InstanceRoutes.script(throughRouter)), anyInt());
    }

    /** On AWS a route table never sees an instance's metadata or AWS requests; here they go to Floci's addresses. */
    @Test
    void aRouteCoveringAnAddressTheInstanceReachesFlociAtIsLeftOut() {
        when(containers.flociAddresses(app)).thenReturn(Set.of("10.0.1.200"));
        subnetTable.getRoutes().add(route("10.0.1.200/32", "i-router"));
        subnetTable.getRoutes().add(route("10.0.0.0/8", "i-router"));
        subnetTable.getRoutes().add(route("169.254.169.254/32", "i-router"));
        subnetTable.getRoutes().add(route("10.99.0.0/16", "i-router"));

        assertEquals(throughRouter, routes.routesOf(app));
    }

    /** A firewall helper's namespace outlives the workload: a route deleted meanwhile must still go. */
    @Test
    void aNamespaceThatMayHoldRoutesIsReconciledEvenWithNoneDue() {
        routes.namespaceReady(app, true);

        verify(containers).runInNetworkNamespace(eq(app), eq(Ec2InstanceRoutes.script(List.of())), anyInt());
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
        String script = Ec2InstanceRoutes.script(List.of(new VpcRoutes.Entry("10.99.0.0/16", "10.0.1.5", "i-router"),
                new VpcRoutes.Entry("192.0.2.7/32", "10.0.1.6", "i-other")));

        assertEquals("""
                status=0
                keep=' 10.99.0.0/16 192.0.2.7/32 192.0.2.7 '
                ip -4 route show proto 252 | while read -r destination rest; do
                  case "$keep" in *" $destination "*) ;; *) ip route del "$destination" proto 252 \
                || echo "could not delete $destination" >&2 ;; esac
                done
                case "$(ip -4 route show exact 10.99.0.0/16)" in
                  ''|*'proto 252'*) ip route replace 10.99.0.0/16 via 10.0.1.5 proto 252 \
                || { echo 'could not route 10.99.0.0/16 via 10.0.1.5' >&2; status=1; } ;;
                  *) echo 'kept the route to 10.99.0.0/16 that is not Floci'"'"'s' >&2 ;;
                esac
                case "$(ip -4 route show exact 192.0.2.7/32)" in
                  ''|*'proto 252'*) ip route replace 192.0.2.7/32 via 10.0.1.6 proto 252 \
                || { echo 'could not route 192.0.2.7/32 via 10.0.1.6' >&2; status=1; } ;;
                  *) echo 'kept the route to 192.0.2.7/32 that is not Floci'"'"'s' >&2 ;;
                esac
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
