package io.floci.aws.services.rum;

import io.floci.aws.config.EmulatorConfig;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Removes the RUM events past their retention, so that they go from a monitor that collects nothing more too. */
@ApplicationScoped
public class RumEventSweeper {

    private static final Logger LOG = Logger.getLogger(RumEventSweeper.class);
    private static final long SWEEP_INTERVAL_MINUTES = 60;

    private final RumDataService data;
    private final boolean enabled;
    private final ScheduledExecutorService scheduler;

    @Inject
    public RumEventSweeper(RumDataService data, EmulatorConfig config) {
        this.data = data;
        this.enabled = config.services().rum().enabled();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "rum-event-sweeper");
            thread.setDaemon(true);
            return thread;
        });
    }

    void onStart(@Observes StartupEvent ignored) {
        if (enabled) {
            scheduler.scheduleAtFixedRate(this::sweep, 0, SWEEP_INTERVAL_MINUTES, TimeUnit.MINUTES);
        }
    }

    void onStop(@Observes ShutdownEvent ignored) {
        scheduler.shutdownNow();
    }

    void sweep() {
        try {
            data.deleteExpiredEvents();
        } catch (RuntimeException e) {
            LOG.warnv(e, "RUM event sweep failed; retrying on the next run");
        }
    }
}
