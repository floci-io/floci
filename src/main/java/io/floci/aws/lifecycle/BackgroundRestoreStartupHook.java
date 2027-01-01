package io.floci.aws.lifecycle;

import io.floci.core.lifecycle.StartupHook;
import org.jboss.logging.Logger;

import java.util.concurrent.CompletableFuture;

/**
 * A {@link StartupHook} that restores a service's persisted runtime in the background, such as the containers of
 * the brokers, clusters or domains read back from disk.
 *
 * <p>When {@link #serviceEnabled()}, {@link #onStartup()} starts {@link #restorePersistedRuntime()} and returns
 * without waiting. A failure the future reports is logged and never stops the emulator starting; one thrown before
 * the future exists fails the startup, as any hook's does. Failures are logged under {@link EmulatorLifecycle}'s
 * category, where these restores have always logged, at error level with the stack trace unless the hook overrides
 * {@link #logRestoreFailure(Throwable)}.
 *
 * <p>A subclass is a bean of its own rather than the service, so the lifecycle reading its order does not create the
 * service ahead of the storage load: the service is created by the call {@link #restorePersistedRuntime()} makes.
 */
public abstract class BackgroundRestoreStartupHook implements StartupHook {

    /** The logger restore failures go to; for a subclass that overrides {@link #logRestoreFailure(Throwable)}. */
    protected static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

    /** Whether the service is enabled; a disabled service restores nothing. */
    protected abstract boolean serviceEnabled();

    /** Starts the restore and returns the future that completes, or fails, once it is done. */
    protected abstract CompletableFuture<Void> restorePersistedRuntime();

    /** The message a failed restore is logged with. */
    protected abstract String restoreFailureMessage();

    /** Logs a failed restore; by default at error level with {@link #restoreFailureMessage()} and the stack trace. */
    protected void logRestoreFailure(Throwable failure) {
        LOG.error(restoreFailureMessage(), failure);
    }

    @Override
    public final void onStartup() {
        if (serviceEnabled()) {
            restorePersistedRuntime().exceptionally(failure -> {
                logRestoreFailure(failure);
                return null;
            });
        }
    }
}
