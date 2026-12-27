package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.CpuStatsConfig;
import com.github.dockerjava.api.model.MemoryStatsConfig;
import com.github.dockerjava.api.model.Statistics;
import com.github.dockerjava.api.model.StatsConfig;

/** The CPU and memory a container uses, from its Docker stats. */
public final class DockerStatsUsage {

    private DockerStatsUsage() {
    }

    /**
     * The vCPUs a container used from one sample to the next, as docker stats counts them: its CPU time over the
     * machine's, times the machine's CPUs online. Null where the samples do not carry them.
     */
    public static Double vcpusUsed(Statistics earlier, Statistics latest) {
        return used(earlier, latest, true);
    }

    /** The share of the machine's CPU time a container used from one sample to the next, in percent, or null. */
    public static Double cpuPercent(Statistics earlier, Statistics latest) {
        Double share = used(earlier, latest, false);
        return share == null ? null : share * 100;
    }

    private static Double used(Statistics earlier, Statistics latest, boolean perCpu) {
        CpuStatsConfig before = earlier.getCpuStats();
        CpuStatsConfig after = latest.getCpuStats();
        if (before == null || after == null || before.getCpuUsage() == null || after.getCpuUsage() == null) {
            return null;
        }
        Long used = before.getCpuUsage().getTotalUsage();
        Long usedAfter = after.getCpuUsage().getTotalUsage();
        Long machine = before.getSystemCpuUsage();
        Long machineAfter = after.getSystemCpuUsage();
        long online = after.getOnlineCpus() != null && after.getOnlineCpus() > 0 ? after.getOnlineCpus()
                : after.getCpuUsage().getPercpuUsage() == null ? 0 : after.getCpuUsage().getPercpuUsage().size();
        if (used == null || usedAfter == null || machine == null || machineAfter == null || machineAfter <= machine
                || perCpu && online == 0) {
            return null;
        }
        return (double) Math.max(0, usedAfter - used) / (machineAfter - machine) * (perCpu ? online : 1);
    }

    /**
     * A container's memory in use, in bytes, as docker stats shows it: its usage less its inactive page cache, which
     * cgroup v1 counts as total_inactive_file and v2 as inactive_file.
     */
    public static long memoryInUse(MemoryStatsConfig memory) {
        long usage = memory.getUsage();
        StatsConfig stats = memory.getStats();
        if (stats != null) {
            Long inactive = stats.getTotalInactiveFile() != null ? stats.getTotalInactiveFile()
                    : stats.getInactiveFile();
            if (inactive != null && inactive < usage) {
                return usage - inactive;
            }
        }
        return usage;
    }
}
