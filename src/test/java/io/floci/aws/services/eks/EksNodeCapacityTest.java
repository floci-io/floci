package io.floci.aws.services.eks;

import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogInstanceType;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogNetworkCard;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EksNodeCapacityTest {
    private static final long MIB = 1024L * 1024L;
    private final Ec2InstanceTypeCatalog catalog = new Ec2InstanceTypeCatalog();

    /**
     * A node reserves the host's size beyond its instance type's, less what nodeadm's CPU tiers take from the host's 8
     * cores beyond a c7a.large's 2 (90m against 70m), so it offers the 1930m a c7a.large does; nothing on a host
     * smaller than the type.
     */
    @Test
    void hostGapIsTheHostsSizeBeyondTheInstanceTypes() {
        CatalogInstanceType type = catalog.find("c7a.large").orElseThrow();
        EksNodeCapacity.Reserved reserved = EksNodeCapacity.hostGap(type, 24576 * MIB, 8);

        assertEquals(new EksNodeCapacity.Reserved(5980, 24576 - type.memoryMib), reserved);
        // What nodeadm leaves: the host's 8000m less this, less its tiers on 8 cores.
        assertEquals(EksNodeCapacity.allocatable(type).cpuMillis(), 8000 - reserved.cpuMilli() - 90);
        assertEquals(new EksNodeCapacity.Reserved(0, 0), EksNodeCapacity.hostGap(type, 2048 * MIB, 1));
    }

    /**
     * A node offers pods its type less the EKS AMI's kube reservation and eviction threshold: a c7a.large keeps 1930m
     * (6% of the first core, 1% of the second) and its memory less 11 MiB per pod plus 255 MiB and 100 MiB.
     */
    @Test
    void allocatableIsTheTypeLessTheKubeletsReservations() {
        CatalogInstanceType type = catalog.find("c7a.large").orElseThrow();
        int maxPods = type.networkCards.getFirst().maximumNetworkInterfaces
                * (type.ipv4AddressesPerInterface - 1) + 2;

        assertEquals(new EksNodeCapacity.Allocatable(1930, (type.memoryMib - (11L * maxPods + 255) - 100) * MIB),
                EksNodeCapacity.allocatable(type));
    }

    @Test
    void reservationsFollowTheAppliedLimitAndTheInstancePodDensity() {
        CatalogInstanceType type = catalog.find("m5.large").orElseThrow();
        long hostMib = 16384;
        EksNodeCapacity.Limits limits = EksNodeCapacity.calculate(type, hostMib * MIB, 8, 0, 0);
        long limitMib = limits.memoryBytes() / MIB;
        int maxPods = type.networkCards.getFirst().maximumNetworkInterfaces
                * (type.ipv4AddressesPerInterface - 1) + 2;

        assertEquals(type.memoryMib + Math.max(128, type.memoryMib / 10), limitMib);
        assertEquals(type.vcpu, limits.vcpus());
        assertEquals(255 + 11L * maxPods, limits.kubeMemoryMib());
        assertEquals(Math.max(128, limitMib / 10), limits.systemMemoryMib());
        assertEquals(hostMib - limitMib + 100, limits.evictionMemoryMib());
        assertEquals((8 - limits.vcpus()) * 1000, limits.systemCpuMilli());
        assertEquals(70, limits.kubeCpuMilli());

        List<String> args = new ArrayList<>();
        limits.addKubeletArgs(args);
        assertTrue(args.contains("--kubelet-arg=system-reserved=cpu=" + limits.systemCpuMilli()
                + "m,memory=" + limits.systemMemoryMib() + "Mi"));
        assertTrue(args.contains("--kubelet-arg=kube-reserved=cpu=" + limits.kubeCpuMilli()
                + "m,memory=" + limits.kubeMemoryMib() + "Mi"));
        assertTrue(args.contains("--kubelet-arg=eviction-hard=memory.available<"
                + limits.evictionMemoryMib() + "Mi,nodefs.available<10%,nodefs.inodesFree<5%"));
    }

    @Test
    void hostAndUserCeilingsBoundTheContainerAndReservations() {
        CatalogInstanceType type = catalog.find("m5.large").orElseThrow();
        EksNodeCapacity.Limits limits = EksNodeCapacity.calculate(type, 8192 * MIB, 4, 4096, 1);
        assertEquals(4096 * MIB, limits.memoryBytes());
        assertEquals(1, limits.vcpus());
        assertEquals(60, limits.kubeCpuMilli());
        assertEquals(3000, limits.systemCpuMilli());
        assertEquals(8192 - 4096 + 100, limits.evictionMemoryMib());
    }

    @Test
    void largeManagedNodeUsesThe250PodCapForMemoryReservation() {
        CatalogInstanceType type = new CatalogInstanceType();
        type.vcpu = 32;
        type.memoryMib = 131072;
        type.ipv4AddressesPerInterface = 50;
        CatalogNetworkCard card = new CatalogNetworkCard();
        card.networkCardIndex = 0;
        card.maximumNetworkInterfaces = 15;
        type.networkCards = List.of(card);

        EksNodeCapacity.Limits limits = EksNodeCapacity.calculate(type, 262144 * MIB, 64, 0, 0);
        assertEquals(255 + 11 * 250, limits.kubeMemoryMib());
    }

    @Test
    void tooSmallHostOrMissingHostInformationFallsBackToUnbounded() {
        CatalogInstanceType type = catalog.find("m5.large").orElseThrow();
        assertNull(EksNodeCapacity.calculate(type, 1024 * MIB, 2, 0, 0));
        assertNull(EksNodeCapacity.calculate(type, 0, 0, 0, 0));
        EksNodeCapacity.Limits capped = EksNodeCapacity.calculate(type, 8192 * MIB, 2, 512, 0);
        assertNotNull(capped);
        assertEquals(512 * MIB, capped.memoryBytes());
        assertTrue(capped.kubeMemoryMib() + capped.systemMemoryMib()
                + 100 < capped.memoryBytes() / MIB);
    }
}
