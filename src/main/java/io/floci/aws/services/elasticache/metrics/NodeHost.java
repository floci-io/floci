package io.floci.aws.services.elasticache.metrics;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What the operating system reports of a node, as the kernel writes it in three files read in one go: the server
 * process's {@code /proc/<pid>/stat}, and the host's {@code /proc/meminfo} and {@code /proc/net/dev}, as the node's
 * container sees them. Memory is the Docker host's, which {@code /proc/meminfo} gives whole, and the network is the
 * node's own interfaces, which {@code /proc/net/dev} gives for the container's network namespace.
 *
 * <p>Each value is the kernel's own: the process's major page faults, the memory available without swapping, which
 * counts the caches the kernel can free, the swap in use, and the bytes and packets each way on every interface but
 * the loopback.
 */
record NodeHost(long majorFaults, long availableBytes, long swapUsedBytes, long receivedBytes, long receivedPackets,
                long transmittedBytes, long transmittedPackets) {

    /** {@code majflt}, the 12th field of {@code /proc/<pid>/stat}, is the 10th after the command's closing paren. */
    private static final int MAJOR_FAULTS_AFTER_COMMAND = 9;
    private static final String NETWORK_HEADER = "Inter-|";
    private static final String LOOPBACK = "lo";
    private static final long BYTES_PER_KIB = 1024;

    /** The files {@link #parse} reads, in the order it reads them, for the server process {@code processId}. */
    static List<String> files(long processId) {
        return List.of("/proc/" + processId + "/stat", "/proc/meminfo", "/proc/net/dev");
    }

    /**
     * The values in {@code output}, the three {@link #files} one after the other: the process's one line, then the
     * memory's lines, then the network's two header lines and a line per interface.
     *
     * @throws IllegalArgumentException when a file is missing or holds a value that is not a number
     */
    static NodeHost parse(String output) {
        List<String> lines = output.lines().toList();
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("no process status");
        }
        String status = lines.getFirst();
        int command = status.lastIndexOf(')');
        String[] fields = command < 0 ? new String[0] : status.substring(command + 1).trim().split("\\s+");
        if (fields.length <= MAJOR_FAULTS_AFTER_COMMAND) {
            throw new IllegalArgumentException("no major page faults in " + status);
        }
        long majorFaults = number(fields[MAJOR_FAULTS_AFTER_COMMAND]);

        Map<String, Long> memory = new HashMap<>();
        int line = 1;
        for (; line < lines.size() && !lines.get(line).startsWith(NETWORK_HEADER); line++) {
            String[] entry = lines.get(line).split(":", 2);
            if (entry.length == 2) {
                memory.put(entry[0].trim(), number(entry[1].trim().split("\\s+")[0]));
            }
        }
        if (line == lines.size()) {
            throw new IllegalArgumentException("no network interfaces");
        }
        long[] totals = new long[4];
        for (line += 2; line < lines.size(); line++) {
            String[] entry = lines.get(line).split(":", 2);
            if (entry.length < 2 || LOOPBACK.equals(entry[0].trim())) {
                continue;
            }
            String[] counters = entry[1].trim().split("\\s+");
            if (counters.length < 10) {
                throw new IllegalArgumentException("too few counters for interface " + entry[0].trim());
            }
            totals[0] += number(counters[0]);
            totals[1] += number(counters[1]);
            totals[2] += number(counters[8]);
            totals[3] += number(counters[9]);
        }
        return new NodeHost(majorFaults, kib(memory, "MemAvailable"),
                kib(memory, "SwapTotal") - kib(memory, "SwapFree"), totals[0], totals[1], totals[2], totals[3]);
    }

    private static long kib(Map<String, Long> memory, String field) {
        Long value = memory.get(field);
        if (value == null) {
            throw new IllegalArgumentException("no " + field + " in /proc/meminfo");
        }
        return value * BYTES_PER_KIB;
    }

    private static long number(String text) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("not a number: " + text, e);
        }
    }
}
