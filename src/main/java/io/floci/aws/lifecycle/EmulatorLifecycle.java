package io.floci.aws.lifecycle;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ContainerTeardown;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.core.storage.PersistentPathValidator;
import io.floci.aws.core.storage.base.StorageFactory;
import io.floci.aws.lifecycle.inithook.InitializationHook;
import io.floci.aws.lifecycle.inithook.InitializationHooksRunner;
import io.floci.aws.services.appsync.graphql.SchemaCreationWorker;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.dynamodb.DynamoDbRuntime;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentialsServer;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.lambda.DynamoDbStreamsEventSourcePoller;
import io.floci.aws.services.lambda.KinesisEventSourcePoller;
import io.floci.aws.services.lambda.SqsEventSourcePoller;
import io.floci.aws.services.lambda.durable.DurableExecutionService;
import io.floci.aws.services.pipes.PipesService;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.integration.RdsIntegrationLoader;
import io.floci.aws.services.rds.integration.RdsIntegrationReplicator;
import io.floci.aws.services.redshift.RedshiftDynamoDbZeroEtlConsumer;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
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
import java.util.concurrent.CompletableFuture;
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
    private final IamService iamService;
    private final RdsService rdsService;
    private final InitializationHooksRunner initializationHooksRunner;
    private final SqsEventSourcePoller sqsPoller;
    private final KinesisEventSourcePoller kinesisPoller;
    private final DynamoDbStreamsEventSourcePoller dynamodbStreamsPoller;
    private final PipesService pipesService;
    private final Ec2MetadataServer ec2MetadataServer;
    private final EcsTaskRoleCredentialsServer ecsTaskRoleCredentialsServer;
    private final InitLifecycleState initLifecycleState;
    private final SchemaCreationWorker schemaCreationWorker;
    private final StepFunctionsService stepFunctionsService;
    private final DurableExecutionService durableExecutionService;
    private final Instance<ContainerTeardown> containerTeardowns;
    private final Instance<StartupHook> startupHooks;
    private final Instance<ShutdownHook> shutdownHooks;
    private final PersistentPathValidator persistentPathValidator;
    private final EksService eksService;
    private final CloudWatchMetricsService cloudWatchMetricsService;
    private final DynamoDbRuntime dynamoDbRuntime;
    private final RedshiftDynamoDbZeroEtlConsumer redshiftZeroEtlConsumer;
    private final RdsIntegrationLoader rdsIntegrationLoader;
    private final RdsIntegrationReplicator rdsIntegrationReplicator;
    // Set on the boot thread, read by the async HttpServerStart observer.
    private volatile CompletableFuture<Void> metadataServerStarted = CompletableFuture.completedFuture(null);

    @Inject
    public EmulatorLifecycle(StorageFactory storageFactory, ServiceRegistry serviceRegistry,
                             EmulatorConfig config,
                             IamService iamService,
                             RdsService rdsService,
                             InitializationHooksRunner initializationHooksRunner,
                             SqsEventSourcePoller sqsPoller,
                             KinesisEventSourcePoller kinesisPoller,
                             DynamoDbStreamsEventSourcePoller dynamodbStreamsPoller,
                             PipesService pipesService,
                             Ec2MetadataServer ec2MetadataServer,
                             EcsTaskRoleCredentialsServer ecsTaskRoleCredentialsServer,
                             InitLifecycleState initLifecycleState,
                             SchemaCreationWorker schemaCreationWorker,
                             StepFunctionsService stepFunctionsService,
                             DurableExecutionService durableExecutionService,
                             Instance<ContainerTeardown> containerTeardowns,
                             Instance<StartupHook> startupHooks,
                             Instance<ShutdownHook> shutdownHooks,
                             PersistentPathValidator persistentPathValidator,
                             DynamoDbRuntime dynamoDbRuntime,
                             RedshiftDynamoDbZeroEtlConsumer redshiftZeroEtlConsumer,
                             EksService eksService,
                             CloudWatchMetricsService cloudWatchMetricsService,
                             RdsIntegrationLoader rdsIntegrationLoader,
                             RdsIntegrationReplicator rdsIntegrationReplicator) {
        this.storageFactory = storageFactory;
        this.serviceRegistry = serviceRegistry;
        this.config = config;
        this.iamService = iamService;
        this.rdsService = rdsService;
        this.initializationHooksRunner = initializationHooksRunner;
        this.sqsPoller = sqsPoller;
        this.kinesisPoller = kinesisPoller;
        this.dynamodbStreamsPoller = dynamodbStreamsPoller;
        this.pipesService = pipesService;
        this.ec2MetadataServer = ec2MetadataServer;
        this.ecsTaskRoleCredentialsServer = ecsTaskRoleCredentialsServer;
        this.initLifecycleState = initLifecycleState;
        this.schemaCreationWorker = schemaCreationWorker;
        this.stepFunctionsService = stepFunctionsService;
        this.durableExecutionService = durableExecutionService;
        this.containerTeardowns = containerTeardowns;
        this.startupHooks = startupHooks;
        this.shutdownHooks = shutdownHooks;
        this.persistentPathValidator = persistentPathValidator;
        this.eksService = eksService;
        this.cloudWatchMetricsService = cloudWatchMetricsService;
        this.dynamoDbRuntime = dynamoDbRuntime;
        this.redshiftZeroEtlConsumer = redshiftZeroEtlConsumer;
        this.rdsIntegrationLoader = rdsIntegrationLoader;
        this.rdsIntegrationReplicator = rdsIntegrationReplicator;
    }

    void onStart(@Observes StartupEvent ignored) {
        LOG.infof("=== AWS Local Emulator %s Starting ===", appVersion.orElse(""));
        LOG.infof("Endpoint:  http://0.0.0.0:%d", config.port());
        LOG.infof("Region:    %s  Account: %s", config.defaultRegion(), config.defaultAccountId());
        LOG.infov("Storage:   {0}  Path: {1}", config.storage().mode(), config.storage().persistentPath());
        LOG.infov("TLS:       {0}", config.tls().enabled() ? "enabled (HTTPS + HTTP dual mode)" : "disabled (HTTP only)");
        // Surfaced in the banner because a mistyped flag name (issue #3931) silently leaves
        // enforcement off, and nothing else in the logs reveals that policies are not evaluated.
        LOG.infov("IAM:       {0}", config.services().iam().enforcementEnabled()
                ? "policy enforcement enabled"
                : "policy enforcement disabled (set FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED=true to enforce)");

        for (StartupStep step : startupSteps()) {
            step.action().run();
        }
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
        steps.add(new StartupStep(StartupOrder.STATE_RECOVERY + 10, "CloudWatch metric key index",
                cloudWatchMetricsService::buildMetricKeyIndex));
        steps.add(new StartupStep(StartupOrder.STATE_RECOVERY + 20, "IAM orphaned sessions", () -> {
            int sweptSessions = iamService.sweepOrphanedLambdaExecutionRoleSessions();
            if (sweptSessions > 0) {
                LOG.infov("Removed {0} orphaned Lambda execution-role session(s)", sweptSessions);
            }
            int sweptEc2Sessions = iamService.sweepOrphanedEc2InstanceSessions();
            if (sweptEc2Sessions > 0) {
                LOG.infov("Removed {0} orphaned EC2 instance session(s)", sweptEc2Sessions);
            }
            int sweptEcsTaskRoleSessions = iamService.sweepOrphanedEcsTaskRoleSessions();
            if (sweptEcsTaskRoleSessions > 0) {
                LOG.infov("Removed {0} orphaned ECS task-role session(s)", sweptEcsTaskRoleSessions);
            }
        }));
        steps.add(new StartupStep(StartupOrder.STATE_RECOVERY + 30, "AppSync schemas", () -> {
            schemaCreationWorker.recoverOrphans();
            schemaCreationWorker.rehydrateSchemas();
        }));
        steps.add(new StartupStep(StartupOrder.STATE_RECOVERY + 40, "Step Functions abandoned executions",
                stepFunctionsService::abortAbandonedExecutions));
        steps.add(new StartupStep(StartupOrder.STATE_RECOVERY + 50, "Lambda durable executions", () -> {
            if (config.services().lambda().enabled()) {
                durableExecutionService.recoverAfterRestart();
            }
        }));
        // The selected DynamoDB backend is ready before any persisted stream consumer reads it.
        steps.add(new StartupStep(StartupOrder.BACKENDS, "DynamoDB backend", dynamoDbRuntime::start));
        steps.add(new StartupStep(StartupOrder.STREAM_CONSUMERS + 10, "SQS pollers", sqsPoller::startPersistedPollers));
        steps.add(new StartupStep(StartupOrder.STREAM_CONSUMERS + 20, "Kinesis pollers",
                kinesisPoller::startPersistedPollers));
        steps.add(new StartupStep(StartupOrder.STREAM_CONSUMERS + 30, "DynamoDB Streams pollers",
                dynamodbStreamsPoller::startPersistedPollers));
        steps.add(new StartupStep(StartupOrder.STREAM_CONSUMERS + 40, "Pipes pollers",
                pipesService::startPersistedPollers));
        steps.add(new StartupStep(StartupOrder.STREAM_CONSUMERS + 50, "Redshift zero-ETL consumer",
                redshiftZeroEtlConsumer::startPersistedIntegrations));
        steps.add(new StartupStep(StartupOrder.RUNTIME_RESTORE + 10, "RDS runtime",
                rdsService::restorePersistedRuntime));
        steps.add(new StartupStep(StartupOrder.RUNTIME_RESTORE + 20, "RDS integration loads",
                rdsIntegrationLoader::resumeInterruptedLoads));
        steps.add(new StartupStep(StartupOrder.RUNTIME_RESTORE + 30, "RDS integration replication",
                rdsIntegrationReplicator::resumeReplication));
        steps.add(new StartupStep(StartupOrder.SERVERS + 10, "EC2 metadata server", () -> {
            if (isMetadataServerNeeded()) {
                metadataServerStarted = ec2MetadataServer.start().exceptionally(ex -> {
                    LOG.warnv("EC2 IMDS server failed to start: {0}", ex.getMessage());
                    return null;
                });
            }
        }));
        steps.add(new StartupStep(StartupOrder.SERVERS + 20, "ECS task-role credentials server", () -> {
            if (config.services().ecs().taskRoleCredentials().enabled()) {
                ecsTaskRoleCredentialsServer.start().exceptionally(ex -> {
                    LOG.warnv("ECS task-role credentials server failed to start: {0}", ex.getMessage());
                    return null;
                });
            }
        }));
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
            restoreEksClusters();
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
            restoreEksClusters();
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
     * Creating EksService restarts persisted clusters; without this call that waited for the first EKS request.
     * It runs once Floci's HTTP port and IMDS server listen, because a recreated cluster's Pod Identity and IMDS
     * relays probe them before they route pod traffic there, and after the start and ready hooks, which it
     * could otherwise hold up for as long as the clusters take to start.
     */
    private void restoreEksClusters() {
        if (!config.services().eks().enabled() || config.services().eks().mock()) {
            return;
        }
        try {
            metadataServerStarted.join();
            eksService.restorePersistedRuntime();
        } catch (RuntimeException e) {
            // EKS requests retry the bean's creation, as before; the rest of the emulator still starts.
            LOG.error("Failed to restore persisted EKS clusters at startup", e);
        }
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
     * shutdown-time writes. Stream consumers stop before the flush, so it holds their final checkpoints.
     */
    List<ShutdownStep> shutdownSteps() {
        AtomicReference<List<ContainerTeardown>> prepared = new AtomicReference<>(List.of());
        List<ShutdownStep> steps = new ArrayList<>();
        steps.add(new ShutdownStep(ShutdownOrder.STREAM_CONSUMERS + 10, "DynamoDB Streams poller",
                dynamodbStreamsPoller::shutdown));
        steps.add(new ShutdownStep(ShutdownOrder.STREAM_CONSUMERS + 20, "Kinesis poller", kinesisPoller::shutdown));
        steps.add(new ShutdownStep(ShutdownOrder.STREAM_CONSUMERS + 30, "Redshift zero-ETL consumer",
                redshiftZeroEtlConsumer::shutdown));
        steps.add(new ShutdownStep(ShutdownOrder.STORAGE_FLUSH, "storage flush", storageFactory::flushAll));
        steps.add(new ShutdownStep(ShutdownOrder.CONTAINER_TEARDOWN_PREPARE, "container teardown preparation", () -> {
            ContainerTeardowns.beginShutdown(containerTeardowns, LOG);
            prepared.set(ContainerTeardowns.prepareAll(containerTeardowns, LOG));
        }));
        steps.add(new ShutdownStep(ShutdownOrder.SERVERS + 10, "RDS instance starts", rdsService::shutdownInstanceStarts));
        steps.add(new ShutdownStep(ShutdownOrder.SERVERS + 20, "EC2 metadata server", () -> {
            if (isMetadataServerNeeded()) {
                ec2MetadataServer.stop();
            }
        }));
        steps.add(new ShutdownStep(ShutdownOrder.SERVERS + 30, "ECS task-role credentials server", () -> {
            // A CodeBuild build starts it on its need whether or not ECS's setting is on.
            if (config.services().ecs().taskRoleCredentials().enabled() || ecsTaskRoleCredentialsServer.isRunning()) {
                ecsTaskRoleCredentialsServer.stop();
            }
        }));
        // Centralized teardown for process-bound containers (Lambda warm pool, ECS tasks,
        // EC2 instances, in-flight build/job containers). Runs before the storage shutdown so any
        // state written while stopping is captured by the final flush.
        steps.add(new ShutdownStep(ShutdownOrder.CONTAINER_TEARDOWN, "container teardown",
                () -> ContainerTeardowns.stopPrepared(prepared.get(), LOG)));
        steps.add(new ShutdownStep(ShutdownOrder.BACKENDS + 10, "DynamoDB backend", dynamoDbRuntime::stop));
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

    private boolean isMetadataServerNeeded() {
        if (config == null || config.services() == null) {
            return false;
        }
        EmulatorConfig.Ec2ServiceConfig ec2 = config.services().ec2();
        if (ec2 != null && ec2.enabled() && !ec2.mock()) {
            return true;
        }
        EmulatorConfig.EksServiceConfig eks = config.services().eks();
        if (eks != null && eks.enabled() && !eks.mock() && eks.imds()) {
            return true;
        }
        // An EMR cluster's containers in the docker runner mode read their nodes' metadata through it.
        EmulatorConfig.EmrServiceConfig emr = config.services().emr();
        return emr != null && emr.enabled() && "docker".equalsIgnoreCase(emr.runnerMode());
    }
}
