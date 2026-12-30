package io.floci.aws.services.elb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.elb.model.ClassicHealthCheck;
import io.floci.aws.services.elb.model.ClassicListener;
import io.floci.aws.services.elb.model.ClassicLoadBalancer;
import io.floci.aws.services.elb.model.ClassicPolicy;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ElbClassicServiceTest {

    private static final String REGION = "us-west-2";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "222222222222";

    @Mock
    Ec2Service ec2Service;

    @Mock
    ElbClassicHealthChecker healthChecker;

    private ElbClassicService service;

    @BeforeEach
    void setUp() {
        service = new ElbClassicService(ec2Service, healthChecker, null, null);
        lenient().when(ec2Service.describeSubnets(anyString(), anyList(), any()))
                .thenAnswer(invocation -> {
                    List<String> ids = invocation.getArgument(1);
                    return ids.stream().map(id -> {
                        Subnet subnet = new Subnet();
                        subnet.setSubnetId(id);
                        subnet.setVpcId("vpc-1");
                        subnet.setAvailabilityZone(REGION + id.substring(id.length() - 1));
                        return subnet;
                    }).toList();
                });
    }

    private static ClassicListener httpListener() {
        ClassicListener listener = new ClassicListener();
        listener.setProtocol("HTTP");
        listener.setLoadBalancerPort(80);
        listener.setInstanceProtocol("HTTP");
        listener.setInstancePort(8080);
        return listener;
    }

    private ClassicLoadBalancer create(String name) {
        return service.createLoadBalancer(REGION, name, List.of(httpListener()),
                List.of(), List.of("subnet-a"), List.of("sg-1"), null, Map.of());
    }

    /**
     * IAM's lookup reads the tags of the load balancer of that name only when it records the account asked for, as a
     * service without storage holds every account's load balancers in one map.
     */
    @Test
    void tagsInAccountReadOnlyTheLoadBalancerOfThatAccount() {
        ClassicLoadBalancer lb = service.createLoadBalancer(REGION, "tagged", List.of(httpListener()),
                List.of(), List.of("subnet-a"), List.of("sg-1"), null, Map.of("team", "data"));
        lb.setAccountId("111111111111");

        assertEquals(Map.of("team", "data"), service.tagsInAccount("111111111111", REGION, "tagged"));
        assertTrue(service.tagsInAccount("222222222222", REGION, "tagged").isEmpty());
        assertTrue(service.tagsInAccount("111111111111", REGION, "missing").isEmpty());
    }

    @Test
    void omittedInstanceProtocolMatchesExplicitDefaultOnListenerRetry() {
        ClassicListener listener = httpListener();
        listener.setInstanceProtocol(null);
        ClassicLoadBalancer lb = service.createLoadBalancer(REGION, "default-listener",
                List.of(listener), List.of(), List.of("subnet-a"), List.of(), null, Map.of());
        assertEquals("HTTP", lb.getListeners().getFirst().getInstanceProtocol());
        service.createLoadBalancerListeners(REGION, "default-listener", List.of(httpListener()));
        assertEquals(1, lb.getListeners().size());

        ClassicListener tcp = new ClassicListener();
        tcp.setProtocol("TCP");
        tcp.setLoadBalancerPort(443);
        tcp.setInstancePort(9090);
        service.createLoadBalancerListeners(REGION, "default-listener", List.of(tcp));
        assertEquals("TCP", lb.getListeners().getLast().getInstanceProtocol());
        ClassicListener explicit = new ClassicListener();
        explicit.setProtocol("TCP");
        explicit.setLoadBalancerPort(443);
        explicit.setInstancePort(9090);
        explicit.setInstanceProtocol("TCP");
        service.createLoadBalancerListeners(REGION, "default-listener", List.of(explicit));
        assertEquals(2, lb.getListeners().size());
    }

    @Test
    void createGivesADnsNameAndTheAwsDefaultHealthCheck() {
        ClassicLoadBalancer lb = create("my-elb");

        assertTrue(lb.getDnsName().startsWith("my-elb-"));
        assertEquals("internet-facing", lb.getScheme());
        assertEquals("vpc-1", lb.getVpcId());
        assertEquals(List.of(REGION + "a"), lb.getAvailabilityZones());
        // AWS's documented defaults for a load balancer that has never been configured.
        assertEquals("TCP:80", lb.getHealthCheck().getTarget());
        assertEquals(30, lb.getHealthCheck().getInterval());
        assertEquals(10, lb.getHealthCheck().getHealthyThreshold());
        verify(healthChecker).startMonitoring(lb);
    }

    @Test
    void createRejectsAMissingNameWithTheClassicParameterName() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createLoadBalancer(REGION, null, List.of(httpListener()),
                        List.of(), List.of(), List.of(), null, Map.of()));
        assertEquals("ValidationError", e.getErrorCode());
        assertTrue(e.getMessage().contains("LoadBalancerName"), e.getMessage());
    }

    @Test
    void createRejectsAListenerMissingARequiredMember() {
        ClassicListener incomplete = new ClassicListener();
        incomplete.setProtocol("HTTP");
        incomplete.setLoadBalancerPort(80);
        AwsException e = assertThrows(AwsException.class, () ->
                service.createLoadBalancer(REGION, "my-elb", List.of(incomplete),
                        List.of(), List.of(), List.of(), null, Map.of()));
        assertEquals("ValidationError", e.getErrorCode());
    }

    @Test
    void createRejectsAnEmptyListenerListNamingTheMissingMember() {
        AwsException e = assertThrows(AwsException.class, () ->
                service.createLoadBalancer(REGION, "my-elb", List.of(),
                        List.of(), List.of("subnet-a"), List.of("sg-1"), null, Map.of()));
        assertEquals("ValidationError", e.getErrorCode());
        assertTrue(e.getMessage().contains("listener"), e.getMessage());
    }

    /**
     * CreateLoadBalancer's Errors table documents InvalidConfigurationRequest at HTTP 409, not
     * 400 — a client that retries on 409 but fails hard on 400 depends on the difference.
     */
    @Test
    void subnetsSpanningTwoVpcsAreRejectedWithTheDocumentedStatus() {
        when(ec2Service.describeSubnets(anyString(), anyList(), any()))
                .thenAnswer(invocation -> {
                    List<String> ids = invocation.getArgument(1);
                    return ids.stream().map(id -> {
                        Subnet subnet = new Subnet();
                        subnet.setSubnetId(id);
                        subnet.setVpcId("vpc-" + id.charAt(id.length() - 1));
                        subnet.setAvailabilityZone(REGION + id.charAt(id.length() - 1));
                        return subnet;
                    }).toList();
                });

        AwsException e = assertThrows(AwsException.class, () ->
                service.createLoadBalancer(REGION, "my-elb", List.of(httpListener()),
                        List.of(), List.of("subnet-a", "subnet-b"), List.of("sg-1"), null, Map.of()));
        assertEquals("InvalidConfigurationRequest", e.getErrorCode());
        assertEquals(409, e.getHttpStatus());
    }

    @Test
    void createRejectsADuplicateName() {
        create("my-elb");
        AwsException e = assertThrows(AwsException.class, () -> create("my-elb"));
        assertEquals("DuplicateLoadBalancerName", e.getErrorCode());
    }

    /**
     * The name check and the write have to be one step. Checked before the write and nothing
     * else, two creates of one name both pass the check and both commit, and the caller of the
     * first is told it succeeded while holding a load balancer that was replaced.
     */
    @Test
    void twoConcurrentCreatesOfOneNameLeaveOnlyOneWinner() throws Exception {
        for (int attempt = 0; attempt < 8; attempt++) {
            String name = "concurrent-elb-" + attempt;
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch start = new CountDownLatch(1);
            try {
                List<Future<?>> creates = List.of(
                        pool.submit(() -> {
                            start.await();
                            // Zones rather than subnets, and no security group, so that nothing
                            // in here reaches a mock from two threads at once.
                            return service.createLoadBalancer(REGION, name,
                                    List.of(httpListener()), List.of(REGION + "a"), List.of(),
                                    List.of(), null, Map.of());
                        }),
                        pool.submit(() -> {
                            start.await();
                            return service.createLoadBalancer(REGION, name,
                                    List.of(httpListener()), List.of(REGION + "a"), List.of(),
                                    List.of(), null, Map.of());
                        }));
                start.countDown();
                pool.shutdown();
                assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "attempt did not finish");

                int won = 0;
                int refused = 0;
                for (Future<?> create : creates) {
                    try {
                        create.get();
                        won++;
                    } catch (ExecutionException e) {
                        assertTrue(e.getCause() instanceof AwsException aws
                                        && "DuplicateLoadBalancerName".equals(aws.getErrorCode()),
                                "the loser must be refused by name, got " + e.getCause());
                        refused++;
                    }
                }
                assertEquals(1, won, "exactly one create must succeed for attempt " + attempt);
                assertEquals(1, refused, "exactly one create must be refused for attempt " + attempt);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    /**
     * IAM's {@code DeleteServerCertificate} walks these listener lists while deciding whether the
     * certificate it is about to remove is still in use. It holds its own lock for that and not
     * this service's, by design, so listener writes run alongside the walk and the list has to
     * tolerate them: on a plain list the walk ends in ConcurrentModificationException, which no
     * mapper covers, and the delete answers an unmapped 500.
     */
    @Test
    void theCertificateScanSurvivesListenerWritesOnAnotherThread() throws Exception {
        create("scanned-elb");
        ClassicListener https = new ClassicListener();
        https.setProtocol("HTTPS");
        https.setLoadBalancerPort(443);
        https.setInstanceProtocol("HTTP");
        https.setInstancePort(80);
        https.setSslCertificateId("arn:aws:iam::000000000000:server-certificate/scanned");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        // Started together, the writer could finish before the scanner first ran. So the scanner
        // scans once before the writes start and then until they end, and the writer keeps writing
        // until it starts a create and delete pair after two scans have finished since its first
        // write. The second of those scans started after that write and finished before the last
        // pair, so one whole scan runs while the listeners are written, however the threads are
        // scheduled.
        CountDownLatch scannedOnce = new CountDownLatch(1);
        AtomicInteger scans = new AtomicInteger();
        AtomicBoolean writing = new AtomicBoolean(true);
        try {
            Future<?> scanner = pool.submit(() -> {
                try {
                    service.serverCertificateReferences();
                    scans.incrementAndGet();
                } finally {
                    // Released even when the first scan fails, so the failure comes out of this
                    // future rather than as a writer left waiting.
                    scannedOnce.countDown();
                }
                while (writing.get()) {
                    service.serverCertificateReferences();
                    scans.incrementAndGet();
                }
                return null;
            });
            Future<?> writer = pool.submit(() -> {
                try {
                    assertTrue(scannedOnce.await(30, TimeUnit.SECONDS), "the scan never started");
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                    int scansAtFirstWrite = -1;
                    int scansBeforePair;
                    int pairs = 0;
                    // A scanner that stopped on a failure scans no more, so the writes end after
                    // the usual 400 and the failure comes out of the scanner's future.
                    do {
                        assertTrue(System.nanoTime() < deadline, "the scanner made no progress for 20 s");
                        scansBeforePair = scans.get();
                        service.createLoadBalancerListeners(REGION, "scanned-elb", List.of(https));
                        if (pairs == 0) {
                            scansAtFirstWrite = scans.get();
                        }
                        service.deleteLoadBalancerListeners(REGION, "scanned-elb", List.of(443));
                        pairs++;
                    } while (pairs < 400 || (scansBeforePair < scansAtFirstWrite + 2 && !scanner.isDone()));
                } finally {
                    writing.set(false);
                }
                return null;
            });

            writer.get(30, TimeUnit.SECONDS);
            scanner.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void loadBalancersAreScopedByRegion() {
        create("my-elb");
        assertTrue(service.hasLoadBalancer(REGION, "my-elb"));
        assertTrue(service.describeLoadBalancers("eu-west-1", null).isEmpty());
    }

    @Test
    void createPopulatesTheSourceSecurityGroupFromTheFirstAttachedGroup() {
        SecurityGroup sourceGroup = new SecurityGroup();
        sourceGroup.setGroupId("sg-1");
        sourceGroup.setGroupName("elb-sg");
        sourceGroup.setOwnerId("333333333333");
        when(ec2Service.describeSecurityGroups(
                REGION, List.of("sg-1"), List.of(), Map.of())).thenReturn(List.of(sourceGroup));
        ClassicLoadBalancer created = create("my-elb");

        assertEquals("333333333333", created.getSourceSecurityGroupOwnerAlias());
        assertEquals("elb-sg", created.getSourceSecurityGroupName());
    }

    @Test
    void configureHealthCheckStoresAndRearmsTheChecker() {
        ClassicLoadBalancer lb = create("my-elb");
        ClassicHealthCheck hc = new ClassicHealthCheck();
        hc.setTarget("HTTP:8080/health");
        hc.setInterval(10);
        hc.setTimeout(3);
        hc.setHealthyThreshold(2);
        hc.setUnhealthyThreshold(2);

        service.configureHealthCheck(REGION, "my-elb", hc);

        assertEquals("HTTP:8080/health", lb.getHealthCheck().getTarget());
        verify(healthChecker).healthCheckChanged(lb);
    }

    @Test
    void configureHealthCheckEnforcesTheRangesTheModelDeclares() {
        create("my-elb");
        ClassicHealthCheck hc = new ClassicHealthCheck();
        hc.setTarget("HTTP:8080/");
        hc.setInterval(301);
        hc.setTimeout(3);
        hc.setHealthyThreshold(2);
        hc.setUnhealthyThreshold(2);

        AwsException e = assertThrows(AwsException.class,
                () -> service.configureHealthCheck(REGION, "my-elb", hc));
        assertEquals("ValidationError", e.getErrorCode());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void describeAllFinishesWithTheMembershipItStartedWith(boolean restored) {
        ClassicLoadBalancer lb = create("my-elb");
        List<String> initial = List.of("i-1", "i-2");
        if (restored) {
            lb.setInstanceIds(new ArrayList<>(initial));
        } else {
            service.registerInstances(REGION, "my-elb", initial);
        }
        when(healthChecker.getHealth(lb, "i-1")).thenAnswer(invocation -> {
            service.deregisterInstances(REGION, "my-elb", List.of("i-2"));
            service.registerInstances(REGION, "my-elb", List.of("i-3"));
            return ElbClassicHealthChecker.InstanceHealth.inService();
        });

        assertEquals(initial, List.copyOf(service.describeInstanceHealth(REGION, "my-elb", List.of()).keySet()));
        assertEquals(List.of("i-1", "i-3"), lb.getInstanceIds());
    }

    @Test
    void concurrentRegistrationsReturnEachInstanceOnce() throws Exception {
        ClassicLoadBalancer lb = create("my-elb");
        List<String> ids = IntStream.range(0, 256).mapToObj(i -> "i-" + i).toList();
        CyclicBarrier start = new CyclicBarrier(2);
        Callable<List<String>> register = () -> {
            start.await(10, TimeUnit.SECONDS);
            return service.registerInstances(REGION, "my-elb", ids);
        };

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<List<String>> first = pool.submit(register);
            Future<List<String>> second = pool.submit(register);
            assertEquals(ids, first.get(10, TimeUnit.SECONDS));
            assertEquals(ids, second.get(10, TimeUnit.SECONDS));
        }
        assertEquals(ids, lb.getInstanceIds());
    }

    @Test
    void registerAndDeregisterInstancesAreIdempotent() {
        ClassicLoadBalancer lb = create("my-elb");
        service.registerInstances(REGION, "my-elb", List.of("i-1"));
        assertEquals(List.of("i-1"), service.registerInstances(REGION, "my-elb", List.of("i-1")));
        assertEquals(List.of(), service.deregisterInstances(REGION, "my-elb", List.of("i-1")));
        verify(healthChecker).deregisterInstances(lb, List.of("i-1"));
    }

    @Test
    void healthOmitsTerminatedInstancesEvenWhenNamed() {
        ClassicLoadBalancer lb = create("my-elb");
        lb.setAccountId(DEFAULT_ACCOUNT);
        // CDI's Instance is also used by the storage fixture in this class.
        io.floci.aws.services.ec2.model.Instance terminated = new io.floci.aws.services.ec2.model.Instance();
        terminated.setState(InstanceState.terminated());
        when(ec2Service.findInstanceForAccount(DEFAULT_ACCOUNT, REGION, "i-terminated"))
                .thenReturn(Optional.of(terminated));
        service.registerInstances(REGION, "my-elb", List.of("i-terminated"));

        assertTrue(service.describeInstanceHealth(REGION, "my-elb", List.of()).isEmpty());
        service.deregisterInstances(REGION, "my-elb", List.of("i-terminated"));
        assertTrue(service.describeInstanceHealth(REGION, "my-elb", List.of("i-terminated")).isEmpty());
    }

    @Test
    void describeInstanceHealthRejectsAnUnknownInstance() {
        create("my-elb");
        AwsException e = assertThrows(AwsException.class,
                () -> service.describeInstanceHealth(REGION, "my-elb", List.of("i-unknown")));
        assertEquals("InvalidInstance", e.getErrorCode());
    }

    @Test
    void modifyAttributesLeavesUnsentMembersAtTheirDefaults() {
        create("my-elb");
        service.modifyLoadBalancerAttributes(REGION, "my-elb",
                new ElbClassicService.AttributeUpdate(true, null, null, null, null,
                        true, 300, null, Map.of()));

        ClassicLoadBalancer lb = service.requireLoadBalancer(REGION, "my-elb");
        assertTrue(lb.getAttributes().isCrossZoneLoadBalancingEnabled());
        assertTrue(lb.getAttributes().isConnectionDrainingEnabled());
        assertEquals(300, lb.getAttributes().getConnectionDrainingTimeout());
        assertEquals(60, lb.getAttributes().getIdleTimeout());
        assertNull(lb.getAttributes().getAccessLogS3BucketName());
    }

    @Test
    void deleteIsSilentForALoadBalancerThatDoesNotExist() {
        service.deleteLoadBalancer(REGION, "never-existed");
        assertThrows(AwsException.class, () -> service.requireLoadBalancer(REGION, "never-existed"));
    }

    @Test
    void addingAConflictingListenerOnAPortInUseIsRejected() {
        create("my-elb");
        ClassicListener conflicting = new ClassicListener();
        conflicting.setProtocol("TCP");
        conflicting.setLoadBalancerPort(80);
        conflicting.setInstancePort(9999);

        AwsException e = assertThrows(AwsException.class, () ->
                service.createLoadBalancerListeners(REGION, "my-elb", List.of(conflicting)));
        assertEquals("DuplicateListener", e.getErrorCode());
    }

    @Test
    void repeatingAnIdenticalListenerIsAccepted() {
        ClassicLoadBalancer lb = create("my-elb");
        service.createLoadBalancerListeners(REGION, "my-elb", List.of(httpListener()));
        assertEquals(1, lb.getListeners().size());
    }

    /** A balancer stored before the zone was looked up per region carries the old fixed zone. */
    @Test
    void aRestoredBalancerTakesTheHostedZoneOfItsRegion() {
        create("stored-elb").setCanonicalHostedZoneNameId("Z35SXDOTRQ7X7K");
        assertEquals("Z35SXDOTRQ7X7K",
                service.describeLoadBalancers(REGION, List.of("stored-elb")).getFirst().getCanonicalHostedZoneNameId());

        service.restorePersistedRuntime();

        assertEquals(AwsRegionFacts.classicElbHostedZoneId(REGION).orElseThrow(),
                service.describeLoadBalancers(REGION, List.of("stored-elb")).getFirst().getCanonicalHostedZoneNameId());
    }

    /**
     * Startup runs outside any request, where the storage-backed map sees only the default
     * account. Every other account's balancers have to come back too, as their own account's.
     */
    @Test
    void restoreBringsBackTheBalancersOfEveryAccount() {
        AccountAwareStorageBackend<Map<String, ClassicLoadBalancer>> storage =
                AccountAwareStorageBackend.inMemory(DEFAULT_ACCOUNT);
        StorageFactory factory = mock(StorageFactory.class);
        doReturn(storage).when(factory).create(eq("elb"), eq("elb-load-balancers.json"), any());
        ClassicLoadBalancer own = storedBalancer("web", List.of("i-own"));
        ClassicLoadBalancer foreign = storedBalancer("web", List.of("i-foreign"));
        // Read back from disk, a region map is whatever map the JSON reader built.
        storage.putForAccount(DEFAULT_ACCOUNT, REGION, new LinkedHashMap<>(Map.of("web", own)));
        storage.putForAccount(OTHER_ACCOUNT, REGION, new LinkedHashMap<>(Map.of("web", foreign)));

        service = new ElbClassicService(ec2Service, healthChecker, factory, null);
        service.initializeStorage();
        service.restorePersistedRuntime();

        verify(healthChecker).startMonitoring(own);
        verify(healthChecker).registerInstances(own, List.of("i-own"));
        verify(healthChecker).startMonitoring(foreign);
        verify(healthChecker).registerInstances(foreign, List.of("i-foreign"));
        String zone = AwsRegionFacts.classicElbHostedZoneId(REGION).orElseThrow();
        assertEquals(zone, own.getCanonicalHostedZoneNameId());
        assertEquals(zone, foreign.getCanonicalHostedZoneNameId());
        // A record stored before balancers carried their account takes it from where it is stored.
        assertEquals(DEFAULT_ACCOUNT, own.getAccountId());
        assertEquals(OTHER_ACCOUNT, foreign.getAccountId());
        assertInstanceOf(ConcurrentHashMap.class, storage.getForAccount(DEFAULT_ACCOUNT, REGION).orElseThrow());
        assertInstanceOf(ConcurrentHashMap.class, storage.getForAccount(OTHER_ACCOUNT, REGION).orElseThrow());
    }

    /**
     * The default account id is configurable and need not be 12 digits, while a scan of every
     * account recognizes only 12-digit prefixes. The default account's balancers must still keep
     * their keys and zone, and be restored once.
     */
    @Test
    void restoreKeepsTheKeysOfADefaultAccountWhoseIdIsNotTwelveDigits() {
        AccountAwareStorageBackend<Map<String, ClassicLoadBalancer>> storage =
                AccountAwareStorageBackend.inMemory("local");
        StorageFactory factory = mock(StorageFactory.class);
        doReturn(storage).when(factory).create(eq("elb"), eq("elb-load-balancers.json"), any());
        ClassicLoadBalancer own = storedBalancer("web", List.of("i-own"));
        ClassicLoadBalancer foreign = storedBalancer("web", List.of("i-foreign"));
        storage.putForAccount("local", REGION, new LinkedHashMap<>(Map.of("web", own)));
        storage.putForAccount(OTHER_ACCOUNT, REGION, new LinkedHashMap<>(Map.of("web", foreign)));

        service = new ElbClassicService(ec2Service, healthChecker, factory, null);
        service.initializeStorage();
        service.restorePersistedRuntime();

        assertEquals(Set.of(REGION), storage.keysForAccount("local"));
        assertEquals(Set.of(REGION), storage.keysForAccount(OTHER_ACCOUNT));
        verify(healthChecker, times(1)).startMonitoring(own);
        verify(healthChecker, times(1)).startMonitoring(foreign);
        assertEquals(AwsRegionFacts.classicElbHostedZoneId(REGION).orElseThrow(), own.getCanonicalHostedZoneNameId());
        assertEquals("local", own.getAccountId());
        assertInstanceOf(ConcurrentHashMap.class, storage.getForAccount("local", REGION).orElseThrow());
    }

    /**
     * The service is created on its first use, which can come inside another account's request, and
     * an account id need not be 12 digits: the default one is configurable, and AssumeRole takes the
     * account from the role ARN. Every region map still has to come back under its own key.
     */
    @Test
    void restoreReadsEachRegionMapUnderTheAccountOfItsKey() {
        RequestContext request = new RequestContext();
        request.setAccountId(OTHER_ACCOUNT);
        @SuppressWarnings("unchecked")
        Instance<RequestContext> requests = mock(Instance.class);
        // Lenient: the restore should not consult the request at all, but anything that does sees
        // another account's.
        lenient().when(requests.get()).thenReturn(request);
        AccountAwareStorageBackend<Map<String, ClassicLoadBalancer>> storage =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), requests, "local");
        StorageFactory factory = mock(StorageFactory.class);
        doReturn(storage).when(factory).create(eq("elb"), eq("elb-load-balancers.json"), any());
        Map<String, ClassicLoadBalancer> byAccount = new LinkedHashMap<>();
        for (String account : List.of("local", OTHER_ACCOUNT, "dev")) {
            ClassicLoadBalancer lb = storedBalancer("web", List.of("i-" + account));
            byAccount.put(account, lb);
            storage.putForAccount(account, REGION, new LinkedHashMap<>(Map.of("web", lb)));
        }

        service = new ElbClassicService(ec2Service, healthChecker, factory, null);
        service.initializeStorage();
        service.restorePersistedRuntime();

        String zone = AwsRegionFacts.classicElbHostedZoneId(REGION).orElseThrow();
        for (Map.Entry<String, ClassicLoadBalancer> entry : byAccount.entrySet()) {
            String account = entry.getKey();
            ClassicLoadBalancer lb = entry.getValue();
            assertEquals(Set.of(REGION), storage.keysForAccount(account), account);
            assertInstanceOf(ConcurrentHashMap.class, storage.getForAccount(account, REGION).orElseThrow(), account);
            assertSame(lb, storage.getForAccount(account, REGION).orElseThrow().get("web"), account);
            verify(healthChecker, times(1)).startMonitoring(lb);
            assertEquals(zone, lb.getCanonicalHostedZoneNameId(), account);
            assertEquals(account, lb.getAccountId());
        }
    }

    @Test
    void stickinessPoliciesAreStoredInTheOrderCreatedAndDescribedByType() {
        ClassicLoadBalancer lb = create("sticky");

        service.createLbCookieStickinessPolicy(REGION, "sticky", "duration", 60L);
        service.createAppCookieStickinessPolicy(REGION, "sticky", "app", "JSESSIONID");

        List<ClassicPolicy> described = service.describeLoadBalancerPolicies(REGION, "sticky", List.of());
        assertEquals(List.of("duration", "app"), described.stream().map(ClassicPolicy::getPolicyName).toList());
        assertEquals(ClassicPolicy.LB_COOKIE_STICKINESS, described.getFirst().getPolicyTypeName());
        assertEquals(Map.of("CookieExpirationPeriod", "60"), described.getFirst().describedAttributes());
        assertEquals(ClassicPolicy.APP_COOKIE_STICKINESS, described.getLast().getPolicyTypeName());
        assertEquals(Map.of("CookieName", "JSESSIONID"), described.getLast().describedAttributes());
        assertEquals(List.of("duration", "app"), List.copyOf(lb.getPolicies().keySet()));
    }

    /**
     * A duration-based policy created without a period keeps none, which is what
     * {@code DescribeLoadBalancers} reports, and describes the API's default of 0.
     */
    @Test
    void lbCookiePolicyWithoutAPeriodDescribesTheDefaultAndStoresNone() {
        ClassicLoadBalancer lb = create("sticky");

        service.createLbCookieStickinessPolicy(REGION, "sticky", "session", null);

        ClassicPolicy policy = lb.getPolicies().get("session");
        assertTrue(policy.getAttributes().isEmpty());
        assertEquals(Map.of("CookieExpirationPeriod", "0"), policy.describedAttributes());
    }

    @Test
    void describePoliciesFiltersByNameAndRefusesAnUnknownOne() {
        create("sticky");
        service.createLbCookieStickinessPolicy(REGION, "sticky", "duration", 60L);
        service.createAppCookieStickinessPolicy(REGION, "sticky", "app", "JSESSIONID");

        List<ClassicPolicy> described = service.describeLoadBalancerPolicies(REGION, "sticky", List.of("app"));
        assertEquals(List.of("app"), described.stream().map(ClassicPolicy::getPolicyName).toList());

        AwsException unknown = assertThrows(AwsException.class,
                () -> service.describeLoadBalancerPolicies(REGION, "sticky", List.of("app", "missing")));
        assertEquals("PolicyNotFound", unknown.getErrorCode());
        assertEquals(400, unknown.getHttpStatus());

        AwsException noLoadBalancer = assertThrows(AwsException.class,
                () -> service.describeLoadBalancerPolicies(REGION, "absent", List.of()));
        assertEquals("LoadBalancerNotFound", noLoadBalancer.getErrorCode());
    }

    @Test
    void describePoliciesWithoutALoadBalancerNameAnswersTheSamplePolicies() {
        create("sticky");
        service.createLbCookieStickinessPolicy(REGION, "sticky", "duration", 60L);

        List<ClassicPolicy> samples = service.describeLoadBalancerPolicies(REGION, null, List.of());
        assertEquals(List.of("ELBSample-ELBDefaultCipherPolicy", "ELBSample-OpenSSLDefaultCipherPolicy"),
                samples.stream().map(ClassicPolicy::getPolicyName).toList());
        for (ClassicPolicy sample : samples) {
            assertEquals(ClassicPolicy.SSL_NEGOTIATION, sample.getPolicyTypeName());
        }

        List<ClassicPolicy> named = service.describeLoadBalancerPolicies(REGION, null,
                List.of("ELBSample-OpenSSLDefaultCipherPolicy"));
        assertEquals(1, named.size());
        assertEquals("ELBSample-OpenSSLDefaultCipherPolicy", named.getFirst().getPolicyName());

        // A load balancer's own policy is no sample policy.
        AwsException unknown = assertThrows(AwsException.class,
                () -> service.describeLoadBalancerPolicies(REGION, null, List.of("duration")));
        assertEquals("PolicyNotFound", unknown.getErrorCode());
    }

    @Test
    void policyNamesAreUniqueAcrossTypesAndLimitedToLettersDigitsAndDashes() {
        create("sticky");
        service.createLbCookieStickinessPolicy(REGION, "sticky", "taken", 60L);

        AwsException duplicate = assertThrows(AwsException.class,
                () -> service.createAppCookieStickinessPolicy(REGION, "sticky", "taken", "JSESSIONID"));
        assertEquals("DuplicatePolicyName", duplicate.getErrorCode());
        assertEquals(400, duplicate.getHttpStatus());

        for (String invalid : new String[] {"with space", "under_score", "dot.ted", ""}) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> service.createLbCookieStickinessPolicy(REGION, "sticky", invalid, null), invalid);
            assertEquals("ValidationError", refused.getErrorCode(), invalid);
        }
        assertEquals("ValidationError", assertThrows(AwsException.class,
                () -> service.createLbCookieStickinessPolicy(REGION, "sticky", null, null)).getErrorCode());
        assertEquals("ValidationError", assertThrows(AwsException.class,
                () -> service.createLbCookieStickinessPolicy(REGION, "sticky", "negative", -1L)).getErrorCode());
        assertEquals("ValidationError", assertThrows(AwsException.class,
                () -> service.createAppCookieStickinessPolicy(REGION, "sticky", "no-cookie", null)).getErrorCode());
        assertEquals("LoadBalancerNotFound", assertThrows(AwsException.class,
                () -> service.createLbCookieStickinessPolicy(REGION, "absent", "duration", 60L)).getErrorCode());
        assertEquals(List.of("taken"), service.describeLoadBalancerPolicies(REGION, "sticky", List.of()).stream()
                .map(ClassicPolicy::getPolicyName).toList());
    }

    @Test
    void settingThePoliciesOfAListenerReplacesThemAndAnEmptyListDisablesAll() {
        ClassicLoadBalancer lb = create("sticky");
        service.createLbCookieStickinessPolicy(REGION, "sticky", "duration", 60L);
        service.createAppCookieStickinessPolicy(REGION, "sticky", "app", "JSESSIONID");
        ClassicListener listener = lb.getListeners().getFirst();

        service.setLoadBalancerPoliciesOfListener(REGION, "sticky", 80, List.of("duration"));
        assertEquals(List.of("duration"), listener.getPolicyNames());

        service.setLoadBalancerPoliciesOfListener(REGION, "sticky", 80, List.of("app"));
        assertEquals(List.of("app"), listener.getPolicyNames());

        service.setLoadBalancerPoliciesOfListener(REGION, "sticky", 80, List.of());
        assertTrue(listener.getPolicyNames().isEmpty());
    }

    @Test
    void settingPoliciesRefusesAnUnknownListenerAnUnknownPolicyAndATcpListener() {
        ClassicLoadBalancer lb = create("sticky");
        service.createLbCookieStickinessPolicy(REGION, "sticky", "duration", 60L);
        ClassicListener tcp = new ClassicListener();
        tcp.setProtocol("TCP");
        tcp.setLoadBalancerPort(9000);
        tcp.setInstancePort(9000);
        service.createLoadBalancerListeners(REGION, "sticky", List.of(tcp));

        AwsException noListener = assertThrows(AwsException.class,
                () -> service.setLoadBalancerPoliciesOfListener(REGION, "sticky", 81, List.of("duration")));
        assertEquals("ListenerNotFound", noListener.getErrorCode());
        assertEquals(400, noListener.getHttpStatus());

        AwsException noPolicy = assertThrows(AwsException.class,
                () -> service.setLoadBalancerPoliciesOfListener(REGION, "sticky", 80, List.of("duration", "missing")));
        assertEquals("PolicyNotFound", noPolicy.getErrorCode());
        assertEquals(400, noPolicy.getHttpStatus());

        AwsException tcpListener = assertThrows(AwsException.class,
                () -> service.setLoadBalancerPoliciesOfListener(REGION, "sticky", 9000, List.of("duration")));
        assertEquals("InvalidConfigurationRequest", tcpListener.getErrorCode());
        assertEquals(409, tcpListener.getHttpStatus());

        assertEquals("ValidationError", assertThrows(AwsException.class,
                () -> service.setLoadBalancerPoliciesOfListener(REGION, "sticky", null, List.of())).getErrorCode());
        // A refused call enables nothing.
        for (ClassicListener listener : lb.getListeners()) {
            assertTrue(listener.getPolicyNames().isEmpty());
        }
    }

    @Test
    void aPolicyAListenerHasEnabledCannotBeDeletedUntilItIsDisabled() {
        ClassicLoadBalancer lb = create("sticky");
        service.createLbCookieStickinessPolicy(REGION, "sticky", "duration", 60L);
        service.createAppCookieStickinessPolicy(REGION, "sticky", "app", "JSESSIONID");
        service.setLoadBalancerPoliciesOfListener(REGION, "sticky", 80, List.of("duration"));

        AwsException inUse = assertThrows(AwsException.class,
                () -> service.deleteLoadBalancerPolicy(REGION, "sticky", "duration"));
        assertEquals("InvalidConfigurationRequest", inUse.getErrorCode());
        assertEquals(409, inUse.getHttpStatus());
        assertTrue(lb.getPolicies().containsKey("duration"));

        // One no listener has enabled goes at once.
        service.deleteLoadBalancerPolicy(REGION, "sticky", "app");
        assertEquals(List.of("duration"), List.copyOf(lb.getPolicies().keySet()));

        service.setLoadBalancerPoliciesOfListener(REGION, "sticky", 80, List.of());
        service.deleteLoadBalancerPolicy(REGION, "sticky", "duration");
        assertTrue(lb.getPolicies().isEmpty());

        // The operation declares no error for a policy the load balancer does not have.
        service.deleteLoadBalancerPolicy(REGION, "sticky", "duration");
        assertEquals("LoadBalancerNotFound", assertThrows(AwsException.class,
                () -> service.deleteLoadBalancerPolicy(REGION, "absent", "duration")).getErrorCode());
    }

    /** Removing a listener takes the names of its policies with it, and the policies stay. */
    @Test
    void deletingAListenerFreesThePoliciesItHadEnabled() {
        ClassicLoadBalancer lb = create("sticky");
        service.createLbCookieStickinessPolicy(REGION, "sticky", "duration", 60L);
        service.setLoadBalancerPoliciesOfListener(REGION, "sticky", 80, List.of("duration"));

        service.deleteLoadBalancerListeners(REGION, "sticky", List.of(80));

        assertTrue(lb.getPolicies().containsKey("duration"));
        service.deleteLoadBalancerPolicy(REGION, "sticky", "duration");
        assertTrue(lb.getPolicies().isEmpty());
    }

    private static ClassicLoadBalancer storedBalancer(String name, List<String> instanceIds) {
        ClassicLoadBalancer lb = new ClassicLoadBalancer();
        lb.setLoadBalancerName(name);
        lb.setRegion(REGION);
        lb.setCanonicalHostedZoneNameId("Z35SXDOTRQ7X7K");
        lb.setInstanceIds(new ArrayList<>(instanceIds));
        return lb;
    }
}
