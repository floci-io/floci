package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.StatsCmd;
import com.github.dockerjava.api.model.Statistics;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Docker stats sampled from several containers in one pass, two consecutive samples of each: Docker sends the first at
 * once and the next on its collection tick a second later, so what moves between them can be read as a rate.
 *
 * <p>Every stream is opened before any of them is waited on, and the waits share one deadline. Docker's stats stream
 * is asynchronous, so the containers tick alongside each other and the pass costs about the single collection tick one
 * container costs, however many containers it samples; sampling them one after another would cost a tick each.
 */
public final class DockerStatsSamples {

    private static final Logger LOG = Logger.getLogger(DockerStatsSamples.class);

    private DockerStatsSamples() {
    }

    /**
     * The first two samples of each container's stats, by the id or name it was given as, the waits for them sharing
     * {@code seconds}: fewer where the second did not come in time, or the stream ended first, as when the container
     * stops. A container the daemon will not open a stream for, or that sent nothing, is left out rather than present
     * with no sample.
     */
    public static Map<String, List<Statistics>> consecutive(DockerClient docker, List<String> containers,
                                                            int seconds) {
        Map<String, List<Statistics>> sampled = new LinkedHashMap<>();
        if (containers == null || containers.isEmpty()) {
            return sampled;
        }
        Map<String, OpenStatsStream> streams = openStatsStreams(docker, containers);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            for (Map.Entry<String, OpenStatsStream> stream : streams.entrySet()) {
                awaitPair(stream.getKey(), stream.getValue().samples(), deadline, seconds);
                List<Statistics> collected = stream.getValue().samples().collected();
                if (!collected.isEmpty()) {
                    sampled.put(stream.getKey(), collected);
                }
            }
        } finally {
            for (OpenStatsStream stream : streams.values()) {
                closeQuietly(stream.samples());
                closeQuietly(stream.command());
            }
        }
        return sampled;
    }

    /** A stats stream the daemon is already filling, and the command that has to be closed with it. */
    private record OpenStatsStream(StatsCmd command, ConsecutiveStatsSamples samples) {}

    /** Starts every container's stats stream, skipping the ones the daemon will not open. */
    private static Map<String, OpenStatsStream> openStatsStreams(DockerClient docker, List<String> containers) {
        Map<String, OpenStatsStream> streams = new LinkedHashMap<>();
        for (String container : containers) {
            if (container == null || container.isBlank() || streams.containsKey(container)) {
                continue;
            }
            StatsCmd command = null;
            try {
                command = docker.statsCmd(container);
                ConsecutiveStatsSamples samples = new ConsecutiveStatsSamples();
                command.exec(samples);
                streams.put(container, new OpenStatsStream(command, samples));
            } catch (RuntimeException e) {
                closeQuietly(command);
                LOG.debugv("Could not sample stats for container {0}: {1}", container, e.getMessage());
            }
        }
        return streams;
    }

    /** Waits for one stream's pair of samples, never past the deadline the whole pass shares. */
    private static void awaitPair(String container, ConsecutiveStatsSamples samples, long deadlineNanos,
                                  int seconds) {
        long remaining = deadlineNanos - System.nanoTime();
        try {
            if (remaining <= 0 || !samples.awaitPair(remaining, TimeUnit.NANOSECONDS)) {
                LOG.debugv("Docker sent fewer than two stats samples for container {0} within {1}s", container,
                        seconds);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.debugv("Interrupted while sampling stats for container {0}", container);
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException | RuntimeException e) {
            LOG.debugv("Could not close a Docker stats stream: {0}", e.getMessage());
        }
    }

    /** Docker's stats stream never ends on its own; this takes the first two samples and stops. */
    private static final class ConsecutiveStatsSamples extends ResultCallback.Adapter<Statistics> {

        private static final int WANTED = 2;

        private final CountDownLatch enough = new CountDownLatch(WANTED);
        private final List<Statistics> collected = new CopyOnWriteArrayList<>();

        @Override
        public void onNext(Statistics statistics) {
            if (collected.size() < WANTED) {
                collected.add(statistics);
                enough.countDown();
            }
        }

        @Override
        public void onError(Throwable throwable) {
            releaseWaiter();
            super.onError(throwable);
        }

        @Override
        public void onComplete() {
            releaseWaiter();
            super.onComplete();
        }

        /** A stream that ends or fails early must not hold the caller until the timeout. */
        private void releaseWaiter() {
            while (enough.getCount() > 0) {
                enough.countDown();
            }
        }

        boolean awaitPair(long timeout, TimeUnit unit) throws InterruptedException {
            return enough.await(timeout, unit);
        }

        List<Statistics> collected() {
            return List.copyOf(collected);
        }
    }
}
