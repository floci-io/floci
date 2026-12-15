package io.floci.aws.lifecycle;

import java.util.List;

/**
 * Lines a service adds to the startup banner, so {@link EmulatorLifecycle} prints them without reading the service's
 * settings.
 *
 * <p>{@code EmulatorLifecycle.onStart} logs its own banner lines (title, endpoint, region, storage, TLS), then the
 * lines of every {@code BannerContributor} bean in ascending {@link #bannerOrder()}, by {@link
 * #bannerContributorName()} on a tie, and only then runs the first startup step. Each line is logged at INFO under
 * {@code EmulatorLifecycle}'s category, exactly as given, so a contributor lines its label up with the lifecycle's
 * own, as in {@code "IAM:       policy enforcement enabled"}.
 *
 * <p>The banner is read before anything is loaded, so {@link #bannerLines()} must depend on settings only. An
 * exception from any method of a contributor fails the startup, as a failure of the lifecycle's own banner does.
 */
public interface BannerContributor {

    /** What these lines report, such as {@code "IAM enforcement"}; it only breaks a tie between two orders. */
    String bannerContributorName();

    /** Where these lines go among the contributed ones, ascending; spaced by 10 to leave room for later ones. */
    int bannerOrder();

    /** The lines to log, in order; empty when there is nothing to report. */
    List<String> bannerLines();
}
