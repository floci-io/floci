package io.floci.aws.lifecycle;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.BannerContributor;
import io.floci.core.lifecycle.HttpStartedHook;
import io.floci.core.lifecycle.InitLifecycleState;
import io.floci.core.lifecycle.InitializationHooksRunner;
import io.floci.core.lifecycle.LifecycleSequence;
import io.floci.core.lifecycle.LifecycleStep;
import io.floci.core.lifecycle.ShutdownHook;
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

import java.util.List;
import java.util.Optional;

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

    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;
    private final LifecycleSequence sequence;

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
        this.serviceRegistry = serviceRegistry;
        this.config = config;
        this.sequence = new LifecycleSequence(LOG, storageFactory, persistentPathValidator, initializationHooksRunner,
                initLifecycleState, containerTeardowns, bannerContributors, startupHooks, httpStartedHooks,
                shutdownHooks, this::logReady);
    }

    void onStart(@Observes StartupEvent ignored) {
        LOG.infof("=== AWS Local Emulator %s Starting ===", appVersion.orElse(""));
        LOG.infof("Endpoint:  http://0.0.0.0:%d", config.port());
        LOG.infof("Region:    %s  Account: %s", config.defaultRegion(), config.defaultAccountId());
        LOG.infov("Storage:   {0}  Path: {1}", config.storage().mode(), config.storage().persistentPath());
        LOG.infov("TLS:       {0}", config.tls().enabled() ? "enabled (HTTPS + HTTP dual mode)" : "disabled (HTTP only)");
        sequence.start(List.of(new LifecycleStep(StartupOrder.BOOT + 30, "enabled services",
                serviceRegistry::logEnabledServices)));
    }

    void onHttpStart(@ObservesAsync HttpServerStart event) {
        // Compare against quarkus.http.port, not floci.port: it can be overridden alone, and
        // under TLS it is the internal backend while TlsProxyServer serves floci.port. A
        // hardcoded 4566 here made start/ready hooks never run on a non-default port (#2437).
        if (event.config().getTcpPort() != httpPort) {
            return;
        }
        sequence.httpStarted();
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
        sequence.beginShutdown();
    }

    void onStop(@Observes ShutdownEvent ignored) {
        sequence.stop();
        LOG.info("=== AWS Local Emulator Stopped ===");
    }
}
