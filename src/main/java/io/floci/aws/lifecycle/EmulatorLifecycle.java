package io.floci.aws.lifecycle;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.BannerContributor;
import io.floci.core.lifecycle.HttpStartedHook;
import io.floci.core.lifecycle.InitLifecycleState;
import io.floci.core.lifecycle.InitializationHook;
import io.floci.core.lifecycle.InitializationHooksRunner;
import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.ShutdownOrder;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import io.floci.core.storage.PersistentPathValidator;
import io.floci.core.storage.StorageFactory;
import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.vertx.http.HttpServerStart;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

@ApplicationScoped
public class EmulatorLifecycle {

    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);

    @ConfigProperty(name = "quarkus.application.version", defaultValue = "")
    Optional<String> appVersion = Optional.empty();

    /**
     * Bound to the LOCALSTACK_PARITY environment variable through the standard
     * MicroProfile Config env-var mapping. Same gate as docker/entrypoint.sh:
     * parity behavior is enabled unless the value is exactly "false".
     */
    @ConfigProperty(name = "localstack.parity", defaultValue = "true")
    String localstackParity = "true";

    /** The port Quarkus HTTP listens on; under TLS, TlsConfigSource pins it to the internal backend. */
    @ConfigProperty(name = "quarkus.http.port")
    int httpPort = 4566;

    private final StorageFactory storageFactory;
    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;
    private final InitializationHooksRunner initializationHooksRunner;
    private final InitLifecycleState initLifecycleState;
    private final Instance<ContainerTeardown> containerTeardowns;
    private final Instance<BannerContributor> bannerContributors;
    private final Instance<StartupHook> startupHooks;
    private final Instance<HttpStartedHook> httpStartedHooks;
    private final Instance<ShutdownHook> shutdownHooks;
    private final PersistentPathValidator persistentPathValidator;

    @Inject
    public EmulatorLifecycle(StorageFactory storageFactory, ServiceRegistry serviceRegistry,
                             EmulatorConfig config,
                             InitializationHooksRunner initializationHooksRunner,
                             InitLifecycleState initLifecycleState,
                             Instance<ContainerTeardown> containerTeardowns,
                             Instance<BannerContributor> bannerContributors,
                             Instance<StartupHook> startupHooks,
                             Instance<HttpStartedHook> httpStartedHooks,
                             Instance<ShutdownHook> shutdownHooks,
                             PersistentPathValidator persistentPathValidator) {
        this.storageFactory = storageFactory;
        this.serviceRegistry = serviceRegistry;
        this.config = config;
        this.initializationHooksRunner = initializationHooksRunner;
        this.initLifecycleState = initLifecycleState;
        this.containerTeardowns = containerTeardowns;
        this.bannerContributors = bannerContributors;
        this.startupHooks = startupHooks;
        this.httpStartedHooks = httpStartedHooks;
        this.shutdownHooks = shutdownHooks;
        this.persistentPathValidator = persistentPathValidator;
    }

    void onStart(@Observes StartupEvent ignored) {
        LOG.infof("=== AWS Local Emulator %s Starting ===", appVersion.orElse(""));
        LOG.infof("Endpoint:  http://0.0.0.0:%d", config.port());
        LOG.infof("Region:    %s  Account: %s", config.defaultRegion(), config.defaultAccountId());
        LOG.infov("Storage:   {0}  Path: {1}", config.storage().mode(), config.storage().persistentPath());
        LOG.infov("TLS:       {0}", config.tls().enabled() ? "enabled (HTTPS + HTTP dual mode)" : "disabled (HTTP only)");
        for (String line : contributedBannerLines()) {
            LOG.info(line);
        }

        for (StartupStep step : startupSteps()) {
            step.action().run();
        }
    }

    /**
     * The banner lines the {@link BannerContributor} beans add, in the order {@link #onStart} logs them after its
     * own: by {@link BannerContributor#bannerOrder()}, then by name.
     */
    List<String> contributedBannerLines() {
        List<BannerContributor> contributors = new ArrayList<>();
        for (BannerContributor contributor : bannerContributors) {
            contributors.add(contributor);
        }
        contributors.sort(Comparator.comparingInt(BannerContributor::bannerOrder)
                .thenComparing(BannerContributor::bannerContributorName));
        List<String> lines = new ArrayList<>();
        for (BannerContributor contributor : contributors) {
            lines.addAll(contributor.bannerLines());
        }
        return lines;
    }

    /**
     * Every startup step in the order {@link #onStart} runs them: this class's own steps merged with the
     * {@link StartupHook} beans, sorted by {@link StartupOrder} value.
     *
     * <p>A step's failure fails the startup, as it always has; the steps that must not stop the emulator, such as
     * a restore that fails in the background, catch and log their own failures. A hook bean that cannot be created
     * fails the startup too, since the service behind it would have failed the same way when its step ran.
     */
    List<StartupStep> startupSteps() {
        List<StartupStep> steps = new ArrayList<>();
        // BOOT hooks run before service initialization — scripts cannot use AWS APIs yet.
        steps.add(new StartupStep(StartupOrder.BOOT + 10, "BOOT hooks", () -> {
            try {
                initializationHooksRunner.run(InitializationHook.BOOT);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Boot hook execution interrupted", e);
            } catch (IOException e) {
                throw new IllegalStateException("Boot hook execution failed", e);
            }
            initLifecycleState.markBootCompleted();
        }));
        steps.add(new StartupStep(StartupOrder.BOOT + 20, "persistent path validation",
                persistentPathValidator::validateAtBoot));
        steps.add(new StartupStep(StartupOrder.BOOT + 30, "enabled services", serviceRegistry::logEnabledServices));
        steps.add(new StartupStep(StartupOrder.STORAGE_LOAD, "storage load", storageFactory::loadAll));
        steps.add(new StartupStep(StartupOrder.READY, "readiness", () -> {
            boolean hasStart = initializationHooksRunner.hasHooks(InitializationHook.START);
            boolean hasReady = initializationHooksRunner.hasHooks(InitializationHook.READY);
            if (!hasStart && !hasReady) {
                initLifecycleState.markStartCompleted();
                initLifecycleState.markReadyCompleted();
                logReady();
            }
        }));

        for (StartupHook hook : startupHooks) {
            steps.add(new StartupStep(hook.startupOrder(), hook.startupHookName(), hook::onStartup));
        }
        steps.sort(Comparator.comparingInt(StartupStep::order).thenComparing(StartupStep::name));
        return steps;
    }

    /** One startup step: where it runs, the name it is known by, and what it does. */
    record StartupStep(int order, String name, Runnable action) {
    }

    void onHttpStart(@ObservesAsync HttpServerStart event) {
        // Compare against quarkus.http.port, not floci.port: it can be overridden alone, and
        // under TLS it is the internal backend while TlsProxyServer serves floci.port. A
        // hardcoded 4566 here made start/ready hooks never run on a non-default port (#2437).
        if (event.config().getTcpPort() != httpPort) {
            return;
        }
        boolean hasStart = initializationHooksRunner.hasHooks(InitializationHook.START);
        boolean hasReady = initializationHooksRunner.hasHooks(InitializationHook.READY);
        if (!hasStart && !hasReady) {
            runHttpStartedHooks();
            return;
        }
        try {
            if (hasStart) {
                initializationHooksRunner.run(InitializationHook.START);
            }
            initLifecycleState.markStartCompleted();
            if (hasReady) {
                initializationHooksRunner.run(InitializationHook.READY);
            }
            initLifecycleState.markReadyCompleted();
            logReady();
            runHttpStartedHooks();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.error("Startup hook execution interrupted — shutting down", e);
            Quarkus.asyncExit();
        } catch (Exception e) {
            LOG.error("Startup hook execution failed — shutting down", e);
            Quarkus.asyncExit();
        }
    }

    /**
     * Runs every {@link HttpStartedHook} once the HTTP server listens, after the start and ready init hooks. Each
     * runs in isolation: a failure is logged and the remaining hooks still run, and none of them shuts the emulator
     * down, so the caller's handling of a failing init hook never sees one.
     */
    private void runHttpStartedHooks() {
        for (HttpStartedStep step : httpStartedSteps()) {
            try {
                step.action().run();
            } catch (RuntimeException e) {
                LOG.errorv(e, "Post-start step failed for {0}; the emulator keeps running", step.name());
            }
        }
    }

    /**
     * The {@link HttpStartedHook} beans in the order {@link #onHttpStart} runs them: by {@link
     * HttpStartedHook#httpStartedOrder()}, then by name. A hook whose order or name cannot be read, such as one whose
     * bean cannot be created, is logged and skipped.
     */
    List<HttpStartedStep> httpStartedSteps() {
        List<HttpStartedStep> steps = new ArrayList<>();
        for (HttpStartedHook hook : httpStartedHooks) {
            try {
                steps.add(new HttpStartedStep(hook.httpStartedOrder(), hook.httpStartedHookName(),
                        hook::onHttpStarted));
            } catch (RuntimeException e) {
                LOG.errorv(e, "Post-start step failed for {0}; the emulator keeps running",
                        hook.getClass().getSimpleName());
            }
        }
        steps.sort(Comparator.comparingInt(HttpStartedStep::order).thenComparing(HttpStartedStep::name));
        return steps;
    }

    /** One step run once the HTTP server listens: where it runs, the name its failure is logged under, its work. */
    record HttpStartedStep(int order, String name, Runnable action) {
    }

    /**
     * LocalStack prints a line ending in "Ready." when its gateway is up, and
     * ecosystem tooling keys on it — Testcontainers' LocalStackContainer default
     * wait strategy polls the log for the regex {@code .*Ready\.} and times out
     * against Floci's banner alone. Emit the parity line alongside the banner so
     * such tooling works out of the box.
     */
    private void logReady() {
        LOG.info("=== AWS Local Emulator Ready ===");
        if (!"false".equals(localstackParity)) {
            LOG.info("Ready.");
        }
    }

    void onPreShutdown(@Observes ShutdownDelayInitiatedEvent ignored) {
        LOG.info("=== AWS Local Emulator Shutting Down ===");
        initLifecycleState.markShutdownStarted();

        // Log-and-continue for every failure mode. Resource cleanup in onStop() must still run,
        // and cleanup routines (proxy/container/storage shutdown) must not see an interrupted
        // thread, so we intentionally do NOT restore the interrupt flag here.
        try {
            initializationHooksRunner.run(InitializationHook.STOP);
        } catch (InterruptedException e) {
            LOG.error("Shutdown hook execution interrupted", e);
        } catch (IOException e) {
            LOG.error("Shutdown hook execution failed", e);
        } catch (RuntimeException e) {
            LOG.error("Shutdown hook script failed", e);
        }
    }

    void onStop(@Observes ShutdownEvent ignored) {
        for (ShutdownStep step : shutdownSteps()) {
            runCleanup(step.name(), step.action());
        }
        LOG.info("=== AWS Local Emulator Stopped ===");
    }

    /**
     * Every shutdown step in the order {@link #onStop} runs them: this class's own steps merged with the
     * {@link ShutdownHook} beans, sorted by {@link ShutdownOrder} value.
     *
     * <p>Persisted state is flushed to disk FIRST, before the slow proxy and container teardown. Stopping Docker
     * sidecars (RDS, ElastiCache and the like) can block long enough to exhaust the SIGTERM grace window and trigger
     * SIGKILL; if the flush ran last it would be skipped and in-memory (hybrid) data would be lost on an otherwise
     * graceful shutdown. The storage shutdown still runs at the end to stop the flush schedulers and capture any
     * shutdown-time writes. The stream consumers' hooks stop them before the flush, so it holds their final
     * checkpoints, and the backends' hooks stop them just before the storage shutdown.
     */
    List<ShutdownStep> shutdownSteps() {
        AtomicReference<List<ContainerTeardown>> prepared = new AtomicReference<>(List.of());
        List<ShutdownStep> steps = new ArrayList<>();
        steps.add(new ShutdownStep(ShutdownOrder.STORAGE_FLUSH, "storage flush", storageFactory::flushAll));
        steps.add(new ShutdownStep(ShutdownOrder.CONTAINER_TEARDOWN_PREPARE, "container teardown preparation", () -> {
            ContainerTeardowns.beginShutdown(containerTeardowns, LOG);
            prepared.set(ContainerTeardowns.prepareAll(containerTeardowns, LOG));
        }));
        // Centralized teardown for process-bound containers (Lambda warm pool, ECS tasks,
        // EC2 instances, in-flight build/job containers). Runs before the storage shutdown so any
        // state written while stopping is captured by the final flush.
        steps.add(new ShutdownStep(ShutdownOrder.CONTAINER_TEARDOWN, "container teardown",
                () -> ContainerTeardowns.stopPrepared(prepared.get(), LOG)));
        steps.add(new ShutdownStep(ShutdownOrder.STORAGE_SHUTDOWN, "storage shutdown", storageFactory::shutdownAll));

        for (ShutdownHook hook : shutdownHooks) {
            // Read once here: the order and name of a bean that cannot be created are unknown, so it is skipped.
            try {
                steps.add(new ShutdownStep(hook.shutdownOrder(), hook.shutdownHookName(), hook::onShutdown));
            } catch (RuntimeException e) {
                LOG.warnv(e, "Shutdown cleanup failed for {0}; continuing with the remaining steps",
                        hook.getClass().getSimpleName());
            }
        }
        steps.sort(Comparator.comparingInt(ShutdownStep::order).thenComparing(ShutdownStep::name));
        return steps;
    }

    /** One shutdown step: where it runs, the name its failure is logged under, and what it does. */
    record ShutdownStep(int order, String name, Runnable action) {
    }

    private void runCleanup(String resource, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Shutdown cleanup failed for {0}; continuing with the remaining steps", resource);
        }
    }
}
