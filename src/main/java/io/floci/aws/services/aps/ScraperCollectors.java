package io.floci.aws.services.aps;

import io.floci.aws.services.aps.model.Scraper;

import java.util.Optional;

/**
 * Runs the scrapers' collectors: {@link ScraperCollectorManager} with Docker, a fake in the service's tests. Every call
 * comes from the scraper service's one lifecycle thread.
 */
interface ScraperCollectors {

    /**
     * Starts the collector of {@code scraper} of {@code accountId} in {@code region}, in place of one it runs, and keeps
     * the collector's subnet and address on {@code scraper}.
     *
     * @return empty once it runs, or once there is nothing for it to run against, a source cluster without an API server
     *         as in EKS's metadata-only mode; else why it cannot run, which leaves no collector running
     * @throws Stopped when a reset or the shutdown stopped the collectors while this one started, which leaves none
     *         running and the scraper's status for the next start to settle
     */
    Optional<String> start(String accountId, String region, Scraper scraper);

    /**
     * Stops the scraper's collector and gives back its address; nothing when it runs none.
     *
     * @throws RuntimeException when Docker did not remove the collector's container, which may still run, so the
     *                          scraper is not deleted before it is gone
     */
    void stop(String accountId, String region, Scraper scraper);

    /** Whether a collector of the scraper whose ARN is {@code scraperArn} runs. */
    boolean runs(String scraperArn);

    /**
     * Gives every running collector a new session and cluster token when the ones it has near their end, and stops a
     * collector that can take a new session only by a restart, which then runs none until it is started again.
     */
    void refresh();

    /**
     * Removes the collectors Docker did not remove before, whether or not their scrapers remain, and gives their
     * addresses back. Then removes the collectors an earlier Floci left running, which only a crash does, since a
     * stopping Floci stops its collectors: they hold VPC addresses Docker knows of and EC2, whose leases are in memory,
     * does not; once those are gone, there is nothing more to sweep. What Docker cannot remove yet, or a daemon that
     * does not answer, is tried again on the next call. Until the leftovers are gone {@link #stop} of a scraper that
     * ran a collector, or whose cluster runs an API server, also removes the scraper's collector by its name, so a
     * scraper is not deleted while one an earlier Floci left, even mid-start, may run.
     */
    void removeLeftovers();

    /** A start a reset or the shutdown stopped: no collector runs, and nothing about the scraper is settled. */
    final class Stopped extends RuntimeException {
        Stopped() {
            super("Floci stopped its collectors while this one started.");
        }
    }
}
