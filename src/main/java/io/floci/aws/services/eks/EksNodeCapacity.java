package io.floci.aws.services.eks;

import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogInstanceType;

import java.util.List;

/** The one calculation shared by the Docker limit and the kubelet's node budget. */
final class EksNodeCapacity {
    private static final long MIB = 1024L * 1024L;
    /** The EKS AMI's {@code memory.available} hard eviction threshold. */
    private static final long EVICTION_MIB = 100;

    private EksNodeCapacity() {}

    record Limits(long memoryBytes, int vcpus, long systemMemoryMib, long kubeMemoryMib,
                  long evictionMemoryMib, int systemCpuMilli, int kubeCpuMilli,
                  boolean reducedReservations, boolean kubeletArgsEnabled) {
        void addKubeletArgs(List<String> args) {
            if (!kubeletArgsEnabled) {
                return;
            }
            args.add("--kubelet-arg=system-reserved=cpu=" + systemCpuMilli + "m,memory="
                    + systemMemoryMib + "Mi");
            args.add("--kubelet-arg=kube-reserved=cpu=" + kubeCpuMilli + "m,memory="
                    + kubeMemoryMib + "Mi");
            args.add("--kubelet-arg=eviction-hard=memory.available<" + evictionMemoryMib
                    + "Mi,nodefs.available<10%,nodefs.inodesFree<5%");
        }
    }

    /** CPU (millicores) and memory (MiB) a kubelet reserves for the system. */
    record Reserved(int cpuMilli, long memoryMib) {
    }

    /**
     * What a kubelet on a node of {@code type} reserves so it offers what the type does ({@link #allocatable}): a
     * guest shares the Docker host's kernel, so its kubelet sees the host's CPUs and memory as its capacity, and the
     * difference to the type is the system's. nodeadm takes its CPU tiers from the cores it sees, the host's, so the
     * CPU reserved leaves out what those tiers take beyond the type's own. A host smaller than the type reserves
     * nothing.
     */
    static Reserved hostGap(CatalogInstanceType type, long hostMemoryBytes, int hostCpus) {
        int beyondTiers = cpuReservationMilli(hostCpus) - cpuReservationMilli(type.vcpu);
        return new Reserved(Math.max(0, (hostCpus - type.vcpu) * 1000 - beyondTiers),
                Math.max(0, hostMemoryBytes / MIB - type.memoryMib));
    }

    /** A node's CPU (millicores) and memory (bytes) for pods. */
    record Allocatable(long cpuMillis, long memoryBytes) {
    }

    /**
     * What a node of {@code type} offers pods, as nodeadm leaves it and Karpenter counts it when it picks a type: the
     * type's CPU less the EKS AMI's kube reservation tiers, and its memory less 11 MiB per pod plus 255 MiB and the
     * 100 MiB {@code memory.available} eviction threshold.
     */
    static Allocatable allocatable(CatalogInstanceType type) {
        long memoryMib = type.memoryMib - kubeMemoryMib(type) - EVICTION_MIB;
        return new Allocatable(Math.max(0, type.vcpu * 1000L - cpuReservationMilli(type.vcpu)),
                Math.max(0, memoryMib) * MIB);
    }

    /** The EKS AMI's kube reservation of memory for a node of {@code type}: 11 MiB per pod plus 255 MiB. */
    private static long kubeMemoryMib(CatalogInstanceType type) {
        return 11L * maxPods(type) + 255;
    }

    /** The pods a node of {@code type} runs, as the EKS AMI's max-pods: from its interfaces and addresses. */
    private static int maxPods(CatalogInstanceType type) {
        int interfaces = type.networkCards == null ? 0 : type.networkCards.stream()
                .filter(card -> card.networkCardIndex != null && card.networkCardIndex == 0
                        && card.maximumNetworkInterfaces != null)
                .mapToInt(card -> card.maximumNetworkInterfaces)
                .findFirst().orElse(0);
        int addresses = type.ipv4AddressesPerInterface == null ? 0 : type.ipv4AddressesPerInterface;
        int podCap = type.vcpu > 30 ? 250 : 110;
        return interfaces > 0 && addresses > 0 ? Math.min(podCap, interfaces * (addresses - 1) + 2) : podCap;
    }

    static Limits explicitCeilingWithoutHostInfo(int maxMemoryMib, int vcpus) {
        return new Limits((long) Math.max(0, maxMemoryMib) * MIB, vcpus,
                0, 0, 0, 0, 0, false, false);
    }

    /**
     * Docker's host totals are also what kubelet sees in this nested setup. Its eviction threshold
     * includes the host-to-cgroup gap; otherwise the cgroup can OOM before kubelet sees pressure.
     * The EKS AMI kube reservation is 11 MiB per pod plus 255 MiB, and its CPU tiers are 6%,
     * 1%, 0.5%, then 0.25% of successive cores. The additional system memory is Floci's
     * container headroom, not an EKS AMI default.
     */
    static Limits calculate(CatalogInstanceType type, long hostMemoryBytes, int hostCpus,
                            int maxMemoryMib, int maxVcpus) {
        if (hostMemoryBytes <= 0 || hostCpus <= 0 || maxMemoryMib < 0 || maxVcpus < 0) {
            return null;
        }
        long hostMib = hostMemoryBytes / MIB;
        long requestedMib = type.memoryMib + Math.max(128L, type.memoryMib / 10L);
        long hostLimitMib = Math.min(requestedMib, hostMib * 4 / 5);
        long memoryMib = hostLimitMib;
        if (maxMemoryMib > 0) {
            memoryMib = Math.min(memoryMib, maxMemoryMib);
        }
        int vcpus = Math.min(type.vcpu, hostCpus);
        if (maxVcpus > 0) {
            vcpus = Math.min(vcpus, maxVcpus);
        }
        if (vcpus <= 0) {
            return null;
        }

        long kubeMemoryMib = kubeMemoryMib(type);
        long systemMemoryMib = Math.max(128, memoryMib / 10);
        long evictionBufferMib = Math.min(EVICTION_MIB, memoryMib / 4);
        // Only an undersized host with no explicit ceiling falls back to the old unbounded mode.
        // An operator's ceiling must remain a hard bound, even if it leaves few resources for pods.
        if (maxMemoryMib == 0 && memoryMib < kubeMemoryMib + systemMemoryMib + evictionBufferMib + 256) {
            return null;
        }
        if (memoryMib <= 0) {
            return null;
        }
        boolean reducedReservations = maxMemoryMib > 0
                && memoryMib < kubeMemoryMib + systemMemoryMib + evictionBufferMib + 256;
        if (reducedReservations) {
            long reservableMib = Math.max(0, memoryMib - evictionBufferMib - 1);
            kubeMemoryMib = Math.min(kubeMemoryMib, reservableMib / 2);
            systemMemoryMib = Math.min(systemMemoryMib, reservableMib - kubeMemoryMib);
        }
        int kubeCpuMilli = cpuReservationMilli(vcpus);
        int systemCpuMilli = (hostCpus - vcpus) * 1000;
        long evictionMemoryMib = hostMib - memoryMib + evictionBufferMib;
        return new Limits(memoryMib * MIB, vcpus, systemMemoryMib, kubeMemoryMib,
                evictionMemoryMib, systemCpuMilli, kubeCpuMilli, reducedReservations, true);
    }

    private static int cpuReservationMilli(int vcpus) {
        int first = Math.min(vcpus, 1) * 60;
        int second = Math.min(Math.max(vcpus - 1, 0), 1) * 10;
        int third = Math.min(Math.max(vcpus - 2, 0), 2) * 5;
        int rest = Math.max(vcpus - 4, 0) * 25 / 10;
        return first + second + third + rest;
    }
}
