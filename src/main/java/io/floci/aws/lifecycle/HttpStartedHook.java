package io.floci.aws.lifecycle;

/**
 * Work a service runs once the emulator's HTTP server listens and the start and ready init hooks have run, so
 * {@link EmulatorLifecycle} runs it without depending on the service.
 *
 * <p>{@code EmulatorLifecycle.onHttpStart} runs every {@code HttpStartedHook} bean in ascending {@link
 * #httpStartedOrder()}, then by {@link #httpStartedHookName()} on a tie, once the HTTP server on
 * {@code quarkus.http.port} has started: after the START and READY init hooks and the ready banner when there are
 * such hooks, and straight away when there are none, since the ready banner was then logged at the end of the
 * startup. It runs on the async observer's thread, so a hook may wait there for something else to come up without
 * holding up the start and ready hooks or the boot thread.
 *
 * <p>A hook handles its own failures. An exception that leaves {@link #onHttpStarted()} is logged and the
 * remaining hooks still run; it never shuts the emulator down, unlike a failing start or ready init hook. A hook
 * whose order or name cannot be read, such as one whose bean cannot be created, is logged and skipped.
 */
public interface HttpStartedHook {

    /** What this hook does, such as {@code "EKS clusters"}; it names the hook in the log when it fails. */
    String httpStartedHookName();

    /** Where this hook runs among the others, ascending; spaced by 10 to leave room for later ones. */
    int httpStartedOrder();

    /** Runs the work. Called once, after the HTTP server started, on the async {@code HttpServerStart} observer. */
    void onHttpStarted();
}
