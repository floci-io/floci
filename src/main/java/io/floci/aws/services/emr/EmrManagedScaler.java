package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Evaluates every running or waiting cluster with a ManagedScalingPolicy once a minute, and resizes its core and task
 * nodes for its load ({@link EmrManagedScaling}): "Amazon EMR continuously evaluates cluster metrics to make scaling
 * decisions", and "publishes high-resolution metrics with data at a one-minute granularity when managed scaling is
 * enabled". Floci's reading: an evaluation each minute. Where a cluster's nodes run YARN, its ResourceManager is asked
 * what it has of the cluster, without holding the service, and a cluster whose node does not answer is not resized
 * that minute.
 */
@ApplicationScoped
public class EmrManagedScaler {

    private static final Logger LOG = Logger.getLogger(EmrManagedScaler.class);
    private static final long EVERY_SECONDS = 60;

    private final EmrService emrService;
    private final Function<String, Optional<Integer>> vcpus;
    private final boolean enabled;
    private ScheduledExecutorService ticks;

    @Inject
    public EmrManagedScaler(EmrService emrService, Ec2InstanceTypeCatalog instanceTypes, EmulatorConfig config) {
        this(emrService, instanceTypes::defaultVcpus,
                config.services().emr().enabled() && config.services().emr().managedScalingEnabled());
    }

    /** {@code vcpus} counts an instance type's vCPUs, for a policy whose unit is the vCPU. */
    EmrManagedScaler(EmrService emrService, Function<String, Optional<Integer>> vcpus, boolean enabled) {
        this.emrService = emrService;
        this.vcpus = vcpus;
        this.enabled = enabled;
    }

    void onStart(@Observes StartupEvent ignored) {
        if (enabled) {
            ticks = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("emr-managed-scaling").factory());
            ticks.scheduleWithFixedDelay(this::evaluate, EVERY_SECONDS, EVERY_SECONDS, TimeUnit.SECONDS);
        }
    }

    // An evaluation not yet started is dropped, before EmulatorLifecycle shuts down storage.
    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        if (ticks != null) {
            ticks.shutdownNow();
            try {
                if (!ticks.awaitTermination(5, TimeUnit.SECONDS)) {
                    LOG.warnv("EMR managed scaling did not finish its evaluation within 5 seconds");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOG.warnv(e, "Interrupted while stopping EMR managed scaling");
            }
        }
    }

    /** Evaluates every cluster managed scaling resizes, once, each apart: one that fails leaves the others. */
    void evaluate() {
        List<EmrService.ScalingTarget> targets;
        try {
            targets = emrService.scalingTargets();
        } catch (RuntimeException e) {
            LOG.warnv(e, "EMR managed scaling could not list the clusters it resizes; it evaluates none this minute");
            return;
        }
        for (EmrService.ScalingTarget target : targets) {
            try {
                emrService.scaleManaged(target, emrService.yarnDemand(target), vcpus);
            } catch (RuntimeException e) {
                LOG.warnv(e, "EMR managed scaling could not evaluate cluster {0} of account {1}; it is not resized "
                        + "this minute", target.clusterId(), target.accountId());
            }
        }
    }
}
