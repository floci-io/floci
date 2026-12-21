package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.IpRange;
import io.floci.aws.services.ec2.model.NetworkAcl;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceAttachment;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Concurrent mutations of shared EC2 resources must not lose updates (issue #1464):
 * storage get() returns the live stored object, so unsynchronized list mutations under
 * parallel clients (Terraform applies 10-wide by default) dropped route table
 * associations, security group rules, network ACL entries, and tags. Each scenario
 * repeats over several trials so a regression surfaces reliably.
 */
class Ec2ServiceConcurrencyTest {

    private static final int TRIALS = 30;
    private static final int N = 24;
    private static final int THREADS = 8;

    private static Ec2Service newService() {
        return new Ec2Service(mockConfig(), mock(Ec2ContainerManager.class),
                mock(Ec2PortForwardManager.class),
                mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(),
                new InMemoryStorageFactory());
    }

    @Test
    void concurrentAssociateRouteTableKeepsEveryAssociation() throws Exception {
        for (int trial = 0; trial < TRIALS; trial++) {
            String region = "race-rtb-" + trial;
            Ec2Service service = newService();
            String vpcId = service.createVpc(region, "10.0.0.0/16", false).getVpcId();
            String rtbId = service.createRouteTable(region, vpcId).getRouteTableId();

            Set<String> returnedIds = runRace(i ->
                    service.associateRouteTable(region, rtbId, "subnet-" + i).getRouteTableAssociationId());

            RouteTable rt = service.describeRouteTables(region, List.of(rtbId), Map.of()).getFirst();
            assertEquals(N, rt.getAssociations().size(),
                    "trial " + trial + ": lost route table associations");
            Set<String> storedIds = rt.getAssociations().stream()
                    .map(a -> a.getRouteTableAssociationId())
                    .collect(Collectors.toSet());
            assertEquals(returnedIds, storedIds, "trial " + trial + ": returned ids must all be stored");
            assertTrue(rt.getAssociations().stream()
                            .allMatch(a -> "associated".equals(a.getAssociationState())),
                    "every association must report associated");
        }
    }

    @Test
    void concurrentAuthorizeIngressKeepsEveryRule() throws Exception {
        for (int trial = 0; trial < TRIALS; trial++) {
            String region = "race-sg-" + trial;
            Ec2Service service = newService();
            String vpcId = service.createVpc(region, "10.0.0.0/16", false).getVpcId();
            String groupId = service.createSecurityGroup(region, "sg-race", "d", vpcId).getGroupId();

            runRace(i -> {
                IpPermission perm = new IpPermission();
                perm.setIpProtocol("tcp");
                perm.setFromPort(1000 + i);
                perm.setToPort(1000 + i);
                IpRange range = new IpRange();
                range.setCidrIp("10.0." + i + ".0/24");
                perm.setIpRanges(List.of(range));
                return service.authorizeSecurityGroupIngress(region, groupId, List.of(perm))
                        .getFirst().getSecurityGroupRuleId();
            });

            SecurityGroup sg = service.describeSecurityGroups(region, List.of(groupId), List.of(), Map.of()).getFirst();
            assertEquals(N, sg.getIpPermissions().size(),
                    "trial " + trial + ": lost security group ingress permissions");
            long ingressRules = service.describeSecurityGroupRules(region, List.of(groupId), List.of()).stream()
                    .filter(r -> !r.isEgress())
                    .count();
            assertEquals(N, ingressRules, "trial " + trial + ": lost security group rule records");
        }
    }

    @Test
    void concurrentNetworkAclEntriesKeptWhileReadable() throws Exception {
        for (int trial = 0; trial < TRIALS; trial++) {
            String region = "race-nacl-" + trial;
            Ec2Service service = newService();
            String vpcId = service.createVpc(region, "10.0.0.0/16", false).getVpcId();
            String aclId = service.createNetworkAcl(region, vpcId).getNetworkAclId();
            int seeded = service.describeNetworkAcls(region, List.of(aclId), Map.of())
                    .getFirst().getEntries().size();

            Thread reader = new Thread(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    // Must never throw ConcurrentModificationException or see a corrupt list.
                    service.describeNetworkAcls(region, List.of(aclId), Map.of())
                            .getFirst().getEntries().forEach(e -> e.getRuleNumber());
                }
            });
            reader.start();
            try {
                runRace(i -> {
                    service.createNetworkAclEntry(region, aclId, 100 + i, "6", "allow", false,
                            "10.0." + i + ".0/24", null, null, null, 80, 80, false);
                    return "entry-" + i;
                });
            } finally {
                reader.interrupt();
                reader.join(TimeUnit.SECONDS.toMillis(5));
            }

            NetworkAcl acl = service.describeNetworkAcls(region, List.of(aclId), Map.of()).getFirst();
            assertEquals(seeded + N, acl.getEntries().size(),
                    "trial " + trial + ": lost network ACL entries");
        }
    }

    @Test
    void concurrentCreateTagsKeepsEveryTag() throws Exception {
        for (int trial = 0; trial < TRIALS; trial++) {
            String region = "race-tag-" + trial;
            Ec2Service service = newService();
            String vpcId = service.createVpc(region, "10.0.0.0/16", false).getVpcId();

            runRace(i -> {
                service.createTags(region, List.of(vpcId), List.of(new Tag("k" + i, "v" + i)));
                return "k" + i;
            });

            Map<String, List<String>> filters = Map.of("resource-id", List.of(vpcId));
            assertEquals(N, service.describeTags(region, filters).size(),
                    "trial " + trial + ": lost tags");
        }
    }

    @Test
    void concurrentReplaceNetworkAclAssociationMovesTheSubnetOnce() throws Exception {
        for (int trial = 0; trial < TRIALS; trial++) {
            String region = "race-aclassoc-" + trial;
            Ec2Service service = newService();
            String vpcId = service.createVpc(region, "10.0.0.0/16", false).getVpcId();
            String subnetId = service.createSubnet(region, vpcId, "10.0.1.0/24", null).getSubnetId();
            String targetAclId = service.createNetworkAcl(region, vpcId).getNetworkAclId();
            String associationId = service.describeNetworkAcls(region, List.of(), Map.of()).stream()
                    .flatMap(a -> a.getAssociations().stream())
                    .filter(a -> subnetId.equals(a.getSubnetId()))
                    .findFirst()
                    .orElseThrow()
                    .getNetworkAclAssociationId();

            AtomicInteger replaced = new AtomicInteger();
            AtomicInteger notFound = new AtomicInteger();
            runRaceAllowing(i -> {
                try {
                    service.replaceNetworkAclAssociation(region, associationId, targetAclId);
                    replaced.incrementAndGet();
                } catch (AwsException e) {
                    assertEquals("InvalidAssociationID.NotFound", e.getErrorCode());
                    notFound.incrementAndGet();
                }
            });

            assertEquals(1, replaced.get(), "trial " + trial + ": exactly one caller may claim the association");
            assertEquals(N - 1, notFound.get(), "trial " + trial + ": losers must see InvalidAssociationID.NotFound");

            NetworkAcl target = service.describeNetworkAcls(region, List.of(targetAclId), Map.of()).getFirst();
            assertEquals(1, target.getAssociations().size(),
                    "trial " + trial + ": subnet must be associated to the target ACL exactly once");
            assertEquals(subnetId, target.getAssociations().getFirst().getSubnetId());
            long subnetAssociations = service.describeNetworkAcls(region, List.of(), Map.of()).stream()
                    .flatMap(a -> a.getAssociations().stream())
                    .filter(a -> subnetId.equals(a.getSubnetId()))
                    .count();
            assertEquals(1, subnetAssociations, "trial " + trial + ": a subnet has exactly one NACL association");
        }
    }

    @Test
    void concurrentOverlappingCreateSubnetsRecordExactlyOne() throws Exception {
        for (int trial = 0; trial < TRIALS; trial++) {
            String region = "race-subnet-" + trial;
            Ec2Service service = newService();
            String vpcId = service.createVpc(region, "10.0.0.0/16", false).getVpcId();

            AtomicInteger created = new AtomicInteger();
            AtomicInteger conflicts = new AtomicInteger();
            runRaceAllowing(i -> {
                try {
                    service.createSubnet(region, vpcId, "10.0.1.0/24", null);
                    created.incrementAndGet();
                } catch (AwsException e) {
                    assertEquals("InvalidSubnet.Conflict", e.getErrorCode());
                    conflicts.incrementAndGet();
                }
            });

            assertEquals(1, created.get(), "trial " + trial + ": exactly one create may win the CIDR");
            assertEquals(N - 1, conflicts.get(), "trial " + trial + ": losers must see InvalidSubnet.Conflict");
            long stored = service.describeSubnets(region, List.of(), Map.of()).stream()
                    .filter(s -> vpcId.equals(s.getVpcId()))
                    .count();
            assertEquals(1, stored, "trial " + trial + ": one subnet stored at the CIDR");
        }
    }

    @Test
    void concurrentServiceHoldAndLaunchNeverBothClaimTheSameInterface() throws Exception {
        for (int trial = 0; trial < TRIALS; trial++) {
            String region = "race-eni-hold-" + trial;
            Ec2Service service = newService();
            String subnetId = service.describeSubnets(region, List.of(), Map.of()).getFirst().getSubnetId();
            String eniId = service.createNetworkInterface(region, subnetId, null,
                    null, List.of(), List.of(), List.of()).getNetworkInterfaceId();

            AtomicInteger holdsWon = new AtomicInteger();
            AtomicInteger launchesWon = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch start = new CountDownLatch(1);
            Future<?> hold = pool.submit(() -> {
                start.await();
                try {
                    service.holdNetworkInterfaceForService(region, eniId);
                    holdsWon.incrementAndGet();
                } catch (AwsException e) {
                    assertEquals("InvalidNetworkInterface.InUse", e.getErrorCode());
                }
                return null;
            });
            Future<?> launch = pool.submit(() -> {
                start.await();
                try {
                    service.runInstances(region, "ami-1234567890abcdef0", "t3.micro", 1, 1, null,
                            List.of(), null, null, List.of(), null, null, null, eniId, 0);
                    launchesWon.incrementAndGet();
                } catch (AwsException e) {
                    assertEquals("InvalidNetworkInterface.InUse", e.getErrorCode());
                }
                return null;
            });
            try {
                start.countDown();
                hold.get(30, TimeUnit.SECONDS);
                launch.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            }

            assertEquals(1, holdsWon.get() + launchesWon.get(),
                    "trial " + trial + ": exactly one of the service hold and the launch may claim the interface");
        }
    }

    /**
     * takeNetworkInterfaceForLaunch's lookup self-heals a stale attachment whose instance it
     * can't find (releaseIfHostIsGone), so an unlocked call let a second concurrent launch for
     * the same supplied interface see the first launch's just-written attachment as released,
     * before the first launch had stored its instance.
     */
    @Test
    void concurrentLaunchesNeverBothClaimTheSameSuppliedInterface() throws Exception {
        for (int trial = 0; trial < TRIALS; trial++) {
            String region = "race-eni-launch-" + trial;
            Ec2Service service = newService();
            String subnetId = service.describeSubnets(region, List.of(), Map.of()).getFirst().getSubnetId();
            String eniId = service.createNetworkInterface(region, subnetId, null,
                    null, List.of(), List.of(), List.of()).getNetworkInterfaceId();

            AtomicInteger launchesWon = new AtomicInteger();
            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch start = new CountDownLatch(1);
            IntFunction<Future<?>> launch = ignored -> pool.submit(() -> {
                start.await();
                try {
                    service.runInstances(region, "ami-1234567890abcdef0", "t3.micro", 1, 1, null,
                            List.of(), null, null, List.of(), null, null, null, eniId, 0);
                    launchesWon.incrementAndGet();
                } catch (AwsException e) {
                    assertEquals("InvalidNetworkInterface.InUse", e.getErrorCode());
                }
                return null;
            });
            Future<?> first = launch.apply(0);
            Future<?> second = launch.apply(1);
            try {
                start.countDown();
                first.get(30, TimeUnit.SECONDS);
                second.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            }

            assertEquals(1, launchesWon.get(),
                    "trial " + trial + ": exactly one concurrent launch may claim the supplied interface");
            NetworkInterface after = service.describeNetworkInterfaces(region, List.of(eniId), Map.of(), 0, null)
                    .networkInterfaces().getFirst();
            assertEquals("in-use", after.getStatus(),
                    "trial " + trial + ": the winning launch's attachment must not be cleared");
            assertNotNull(after.getAttachment(), "trial " + trial + ": the winner's attachment must survive");
        }
    }

    /**
     * DescribeNetworkInterfaces reconciles an attachment whose instance it can't find
     * (releaseIfHostIsGone). Unlocked, it cleared a launch's attachment written before the
     * instance was stored, freeing the interface for a second claim while the launch succeeded.
     */
    @Test
    void describeNeverClearsAnInterfaceAnInFlightLaunchHolds() throws Exception {
        for (int trial = 0; trial < TRIALS; trial++) {
            String region = "race-eni-describe-" + trial;
            Ec2Service service = newService();
            String subnetId = service.describeSubnets(region, List.of(), Map.of()).getFirst().getSubnetId();
            String eniId = service.createNetworkInterface(region, subnetId, null,
                    null, List.of(), List.of(), List.of()).getNetworkInterfaceId();

            ExecutorService pool = Executors.newFixedThreadPool(2);
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger launched = new AtomicInteger();
            Future<?> launch = pool.submit(() -> {
                start.await();
                service.runInstances(region, "ami-1234567890abcdef0", "t3.micro", 1, 1, null,
                        List.of(), null, null, List.of(), null, null, null, eniId, 0);
                launched.incrementAndGet();
                return null;
            });
            Future<?> describes = pool.submit(() -> {
                start.await();
                for (int i = 0; i < 200 && launched.get() == 0; i++) {
                    service.describeNetworkInterfaces(region, List.of(eniId), Map.of(), 0, null);
                }
                return null;
            });
            try {
                start.countDown();
                launch.get(30, TimeUnit.SECONDS);
                describes.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
            }

            NetworkInterface after = service.describeNetworkInterfaces(region, List.of(eniId), Map.of(), 0, null)
                    .networkInterfaces().getFirst();
            assertNotNull(after.getAttachment(),
                    "trial " + trial + ": a describe during the launch must not clear its attachment");
            assertEquals("in-use", after.getStatus());
        }
    }

    /**
     * DeleteNetworkInterface holds the private-IP lock when it reconciles an interface whose instance is gone, and
     * the reconciliation takes the topology lock; a launch takes them the other way round. Each call waits for the
     * other's lock unless every caller takes the topology lock first.
     */
    @Test
    void deletingAnInterfaceWhoseHostIsGoneNeverDeadlocksWithALaunch() throws Exception {
        String region = "race-eni-delete-gone";
        Ec2Service service = newService();
        String subnetId = service.describeSubnets(region, List.of(), Map.of()).getFirst().getSubnetId();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger deleting = new AtomicInteger(1);
        Future<?> deletes = pool.submit(() -> {
            start.await();
            for (int i = 0; i < 300; i++) {
                NetworkInterface eni = service.createNetworkInterface(region, subnetId, null,
                        null, List.of(), List.of(), List.of());
                NetworkInterfaceAttachment gone = new NetworkInterfaceAttachment();
                gone.setAttachmentId("eni-attach-gone" + i);
                gone.setInstanceId("i-0000000000000gone");
                gone.setStatus("attached");
                eni.setAttachment(gone);
                eni.setStatus("in-use");
                service.deleteNetworkInterface(region, eni.getNetworkInterfaceId());
            }
            deleting.set(0);
            return null;
        });
        Future<?> launches = pool.submit(() -> {
            start.await();
            while (deleting.get() == 1) {
                service.runInstances(region, "ami-1234567890abcdef0", "t3.micro", 1, 1, null,
                        List.of(), null, null, List.of(), null, null, null, null, 0);
            }
            return null;
        });
        try {
            start.countDown();
            deletes.get(30, TimeUnit.SECONDS);
            launches.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void concurrentCreateTagsNeverPassTheFiftyTagLimit() throws Exception {
        for (int trial = 0; trial < TRIALS; trial++) {
            String region = "race-tag-limit-" + trial;
            Ec2Service service = newService();
            String vpcId = service.createVpc(region, "10.0.0.0/16", false).getVpcId();
            List<Tag> fortyNine = new ArrayList<>();
            for (int i = 0; i < 49; i++) {
                fortyNine.add(new Tag("k" + i, "v"));
            }
            service.createTags(region, List.of(vpcId), fortyNine);
            AtomicInteger accepted = new AtomicInteger();

            runRaceAllowing(i -> {
                try {
                    service.createTags(region, List.of(vpcId), List.of(new Tag("race" + i, "v")));
                    accepted.incrementAndGet();
                } catch (AwsException e) {
                    assertEquals("TagLimitExceeded", e.getErrorCode());
                }
            });

            assertEquals(1, accepted.get(), "trial " + trial + ": only one writer takes the fiftieth tag");
            assertEquals(50, service.resourceTags(region, vpcId).size(), "trial " + trial + ": tags stored");
        }
    }

    /** Runs N concurrent invocations of the same op; the op absorbs its own expected failures. */
    private static void runRaceAllowing(IntConsumer op) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            int idx = i;
            futures.add(pool.submit(() -> {
                start.await();
                op.accept(idx);
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
    }

    /** Runs N indexed mutations across THREADS with a common start gate; returns their results. */
    private static Set<String> runRace(IntFunction<String> op) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < N; i++) {
            int idx = i;
            futures.add(pool.submit(() -> {
                start.await();
                return op.apply(idx);
            }));
        }
        start.countDown();
        Set<String> results = new HashSet<>();
        for (Future<String> f : futures) {
            results.add(f.get(30, TimeUnit.SECONDS));
        }
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        return results;
    }

    private static EmulatorConfig mockConfig() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.mock()).thenReturn(true);
        when(ec2.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        return config;
    }

    private static final class InMemoryStorageFactory extends StorageFactory {
        private InMemoryStorageFactory() {
            super(null, null);
        }

        @Override
        public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
            return AccountAwareStorageBackend.inMemory("000000000000");
        }
    }
}
