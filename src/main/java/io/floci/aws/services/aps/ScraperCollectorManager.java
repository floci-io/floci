package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EksTokens;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerReconciler;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcContainerLeases;
import io.floci.aws.services.ec2.VpcDependencyProvider;
import io.floci.aws.services.ecs.container.ContainerCredentialsEndpoint;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.core.docker.ContainerTeardown;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Runs each scraper's collector as a Prometheus agent container ({@code floci.services.aps.scraper-image}) inside its
 * EKS cluster's VPC, as AWS's agentless collector scrapes from network interfaces in the scraper's subnets: the
 * container joins the VPC's Docker network at an address leased from the scraper's first subnet that has one, and
 * reaches the API server at the node's VPC address, where the cluster's private endpoint answers.
 *
 * <p>The agent discovers and scrapes through the in-cluster configuration: {@code kubernetes.default.svc} names the
 * node, and the service account folder holds the cluster's CA and an EKS token of the scraper's source role, which a
 * tick renews well inside its 15 minutes; the agent reads the token per request. Its {@code remote_write}, put in
 * place of any the configuration has, sends what it collects to the workspace's remote write endpoint on Floci, signed
 * SigV4 as the scraper's writer role, from a session file a {@code credential_process} reads, renewed as
 * {@link EcsTaskRoleCredentials} rotates it. The sessions are minted as a CodeBuild build's are, and revoked with the
 * collector.
 *
 * <p>A scraper writing to a CloudWatch dataset runs a {@link CloudWatchCollector} instead, an OpenTelemetry collector
 * that discovers and scrapes the same way and exports OTLP to Floci's CloudWatch metrics endpoint. Its image has no
 * shell for a {@code credential_process}, so it reads the writer's session from the container credentials endpoint,
 * as a CodeBuild build does; on Docker's default bridge, where no container can reach that endpoint, the session is
 * handed as keys, and the collector restarts with the next one once {@link EcsTaskRoleCredentials} rotates it.
 *
 * <p>A collector is up once it loaded its configuration; one it refuses gives its error as the reason.
 */
@ApplicationScoped
public class ScraperCollectorManager implements ScraperCollectors, ContainerTeardown, VpcDependencyProvider {

    static final String COMPONENT = "aps-scraper";
    static final String API_SERVER_HOST = "kubernetes.default.svc";
    static final String SERVICE_ACCOUNT = "var/run/secrets/kubernetes.io/serviceaccount";
    static final String CONFIG_FILE = "etc/floci/scraper.yml";
    static final String AWS_CONFIG_FILE = "etc/floci/aws-config";
    static final String CREDENTIALS_FILE = "etc/floci/credentials.json";
    static final String LOADED = "Completed loading of configuration file";
    static final String LOAD_FAILED = "Error loading config";

    private static final Logger LOG = Logger.getLogger(ScraperCollectorManager.class);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    /** How long a started agent has to load its configuration. */
    private static final Duration LOAD_WAIT = Duration.ofSeconds(60);
    /** A token is renewed once it is this old, a third of the 15 minutes EKS accepts it for. */
    private static final Duration TOKEN_RENEWAL = Duration.ofSeconds(EksTokens.VALIDITY_SECONDS / 3);

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final EksService eks;
    private final Ec2Service ec2;
    private final ApsService aps;
    private final EcsTaskRoleCredentials sessions;
    private final ContainerCredentialsEndpoint endpoint;
    private final ContainerReachableEndpoint floci;
    private final ScraperLogShipper logShipper;
    private final VpcContainerLeases vpcLeases;
    /** Removes the collectors an earlier Floci left, warning once about a failure that repeats. */
    private final ContainerReconciler leftovers;
    private final Clock clock;
    /** The running collectors, by scraper ARN. */
    private final Map<String, Collector> running = new ConcurrentHashMap<>();
    /**
     * Collectors whose containers Docker did not confirm removed, by scraper ARN: they may still run, and keep their
     * VPC addresses until they are gone.
     */
    private final Map<String, Unremoved> unremoved = new ConcurrentHashMap<>();
    /**
     * Whether the collectors an earlier Floci left are known gone. Until they are, a stop of a scraper a collector may
     * run for also removes the scraper's container by its name, so a delete waits for one that outlived a crash.
     */
    private volatile boolean leftoversGone;
    /** Held to register a started collector, and by a teardown to bump {@link #generation} before it sweeps. */
    private final Object registration = new Object();
    /** Bumped by each teardown, a reset's or the shutdown's, so a collector that started across one is not kept. */
    private long generation;
    private volatile boolean shuttingDown;

    @Inject
    public ScraperCollectorManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                   EmulatorConfig config, RegionResolver regionResolver, EksService eks,
                                   Ec2Service ec2, ApsService aps, EcsTaskRoleCredentials sessions,
                                   ContainerCredentialsEndpoint endpoint, ContainerReachableEndpoint floci,
                                   ScraperLogShipper logShipper) {
        this(containerBuilder, lifecycleManager, config, regionResolver, eks, ec2, aps, sessions, endpoint, floci,
                logShipper, Clock.systemUTC());
    }

    /** {@link #ScraperCollectorManager} on {@code clock}, for tests that renew a collector's session. */
    ScraperCollectorManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                            EmulatorConfig config, RegionResolver regionResolver, EksService eks, Ec2Service ec2,
                            ApsService aps, EcsTaskRoleCredentials sessions, ContainerCredentialsEndpoint endpoint,
                            ContainerReachableEndpoint floci, ScraperLogShipper logShipper, Clock clock) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
        this.regionResolver = regionResolver;
        this.eks = eks;
        this.ec2 = ec2;
        this.aps = aps;
        this.sessions = sessions;
        this.endpoint = endpoint;
        this.floci = floci;
        this.logShipper = logShipper;
        this.vpcLeases = new VpcContainerLeases(ec2, "AMP scraper", lifecycleManager::getDockerClient);
        this.leftovers = new ContainerReconciler(lifecycleManager, LOG);
        this.clock = clock;
    }

    @Override
    public Optional<String> start(String accountId, String region, Scraper scraper) {
        Collector previous = running.remove(scraper.getArn());
        if (previous != null) {
            discard(previous);
        }
        long admitted;
        synchronized (registration) {
            if (shuttingDown) {
                throw new Stopped();
            }
            admitted = generation;
        }
        JsonNode eksSource = JSON.readTree(scraper.getSource()).path("eksConfiguration");
        String clusterArn = eksSource.path("clusterArn").asString();
        Cluster cluster = cluster(accountId, region, clusterArn).orElse(null);
        if (cluster == null) {
            return Optional.of("The Amazon EKS cluster " + clusterArn + " does not exist.");
        }
        List<String> subnetIds = strings(eksSource.path("subnetIds"));
        Optional<String> missing = missingNetwork(accountId, region, subnetIds,
                strings(eksSource.path("securityGroupIds")));
        if (missing.isPresent()) {
            return missing;
        }
        JsonNode destination = JSON.readTree(scraper.getDestination());
        String datasetArn = destination.path("cloudWatchConfiguration").path("datasetArn").asString(null);
        boolean cloudWatch = datasetArn != null;
        String workspaceArn = destination.path("ampConfiguration").path("workspaceArn").asString();
        JsonNode roles = scraper.getRoleConfiguration() == null
                ? JSON.createObjectNode() : JSON.readTree(scraper.getRoleConfiguration());
        String targetRoleArn = roles.path("targetRoleArn").asString(null);
        String sourceRoleArn = roles.path("sourceRoleArn").asString(null);
        Optional<String> foreign = cloudWatch
                ? otherAccount(accountId, "dataset", datasetArn, targetRoleArn, sourceRoleArn)
                : otherAccount(accountId, "workspace", workspaceArn, targetRoleArn, sourceRoleArn);
        if (foreign.isPresent()) {
            return foreign;
        }
        if (cloudWatch) {
            Optional<String> missingDataset = CloudWatchCollector.missingDataset(datasetArn);
            if (missingDataset.isPresent()) {
                return missingDataset;
            }
        } else if (!aps.workspaceExists(workspaceArn)) {
            return Optional.of("The workspace " + workspaceArn + " does not exist.");
        }
        if (cluster.getContainerId() == null) {
            // EKS's metadata-only mode runs no API server: there is nothing to scrape.
            LOG.infov("AMP scraper {0} runs no collector: EKS cluster {1} runs no API server",
                    scraper.getScraperId(), cluster.getName());
            return Optional.empty();
        }
        String nodeAddress = cluster.getNodePrivateIp();
        if (nodeAddress == null || nodeAddress.isBlank()) {
            return Optional.of("The Amazon EKS cluster " + cluster.getName() + " has no address in its VPC for the"
                    + " collector to reach it at.");
        }
        Optional<String> configuration = cloudWatch
                ? CloudWatchCollector.configuration(scraper, datasetArn, accountId, region, floci.baseUrl())
                : configuration(scraper, workspaceArn);
        if (configuration.isEmpty()) {
            return Optional.of("The scrape configuration is not a YAML mapping.");
        }

        Role writer = role(scraper, targetRoleArn, "writer");
        Role source = role(scraper, sourceRoleArn, "source");
        Instant now = clock.instant();
        Optional<SessionCredential> writerSession = writer.current(sessions, accountId, now);
        if (writerSession.isEmpty()) {
            return Optional.of("The role " + writer.roleArn() + " does not exist.");
        }
        Optional<SessionCredential> sourceSession = source.current(sessions, accountId, now);
        if (sourceSession.isEmpty()) {
            writer.revoke(sessions);
            return Optional.of("The role " + source.roleArn() + " does not exist.");
        }

        Collector collector = new Collector(accountId, region, scraper.getScraperId(), scraper.getArn(), cluster,
                writer, source, cloudWatch);
        try {
            return launch(collector, scraper, cluster, subnetIds, configuration.get(), writerSession.get(),
                    sourceSession.get(), now, admitted);
        } catch (NoAddress e) {
            // Docker removed the container already; no subnet gave it an address.
            discard(collector);
            return Optional.of(e.getMessage());
        } catch (RuntimeException e) {
            discard(collector);
            throw e;
        }
    }

    private Optional<String> launch(Collector collector, Scraper scraper, Cluster cluster, List<String> subnetIds,
                                    String configuration, SessionCredential writerSession,
                                    SessionCredential sourceSession, Instant now, long admitted) {
        String token = token(cluster, collector.region, sourceSession, now);
        byte[] caCertificate = Base64.getDecoder().decode(cluster.getCertificateAuthority().getData());
        String containerName = containerName(scraper.getScraperId());
        removeEarlier(scraper.getArn(), containerName);
        ContainerBuilder.Builder spec = containerBuilder.newContainer(collector.cloudWatch
                        ? config.services().aps().cloudwatchCollectorImage() : config.services().aps().scraperImage())
                .withName(containerName)
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("aps", scraper.getScraperId(),
                        collector.accountId, collector.region))
                .withLabels(Map.of(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT,
                        ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                .withEnv("KUBERNETES_SERVICE_HOST", API_SERVER_HOST)
                .withEnv("KUBERNETES_SERVICE_PORT", "443")
                // Go reads every folder SSL_CERT_DIR names, so the cluster's CA is trusted beside the system's: the
                // configuration's https jobs name no CA of their own.
                .withEnv("SSL_CERT_DIR", "/etc/ssl/certs:/" + SERVICE_ACCOUNT)
                .withExtraHost(API_SERVER_HOST, cluster.getNodePrivateIp())
                .withDockerNetwork(config.docker().network())
                // It names Floci by the Docker host when Floci serves no embedded DNS.
                .withHostDockerInternalOnLinux()
                .withEmbeddedDns()
                .withLogRotation();
        if (collector.cloudWatch) {
            // At debug level, which its configuration sets, it logs each failed scrape, which AMP's vended logs carry.
            spec.withCmd(List.of("--config=/" + CloudWatchCollector.CONFIG_FILE));
            handWriterSession(collector, spec, writerSession, now);
        } else {
            // At debug level the agent logs each failed scrape, which AMP's vended logs carry.
            spec.withCmd(List.of("--agent", "--config.file=/" + CONFIG_FILE, "--log.format=json",
                            "--log.level=debug"))
                    .withEnv("AWS_CONFIG_FILE", "/" + AWS_CONFIG_FILE);
        }
        String configFile = collector.cloudWatch ? CloudWatchCollector.CONFIG_FILE : CONFIG_FILE;
        AtomicReference<String> joinedSubnet = new AtomicReference<>();
        lifecycleManager.createAndStart(spec.build(), id -> {
            copy(id, configFile, configuration.getBytes(StandardCharsets.UTF_8));
            copy(id, SERVICE_ACCOUNT + "/ca.crt", caCertificate);
            copy(id, SERVICE_ACCOUNT + "/token", token.getBytes(StandardCharsets.UTF_8));
            if (!collector.cloudWatch) {
                copy(id, CREDENTIALS_FILE, credentialsFile(writerSession));
                copy(id, AWS_CONFIG_FILE, ("[default]\ncredential_process = cat /" + CREDENTIALS_FILE + "\n")
                        .getBytes(StandardCharsets.UTF_8));
            }
            joinedSubnet.set(join(collector, cluster, subnetIds, id, scraper));
            if (joinedSubnet.get() == null) {
                throw new NoAddress(subnetIds);
            }
            collector.containerId = id;
        });
        collector.tokenMintedAt = now;
        collector.writerKeyId = writerSession.getAccessKeyId();
        CompletableFuture<Optional<String>> loaded = new CompletableFuture<>();
        collector.logFollow = followLog(collector, loaded);
        Optional<String> failure = awaitLoaded(collector, loaded);
        if (failure.isPresent()) {
            discard(collector);
            return failure;
        }
        boolean registered;
        synchronized (registration) {
            registered = !shuttingDown && generation == admitted;
            if (registered) {
                running.put(collector.scraperArn, collector);
            }
        }
        if (!registered) {
            // A teardown swept the collectors while this one started, so it goes as they did.
            discard(collector);
            throw new Stopped();
        }
        scraper.setCollectorSubnetId(joinedSubnet.get());
        scraper.setCollectorAddress(vpcLeases.lease(collector.containerId).map(VpcContainerLeases.Lease::address)
                .orElse(null));
        LOG.infov("AMP scraper {0} collects from EKS cluster {1}", collector.scraperId, cluster.getName());
        return Optional.empty();
    }

    /**
     * Hands a CloudWatch collector the writer's session: the container credentials endpoint's path, with the address
     * on the collector's network that reaches it, or, where the endpoint cannot be served, the session as keys.
     */
    private void handWriterSession(Collector collector, ContainerBuilder.Builder spec, SessionCredential writerSession,
                                   Instant now) {
        Optional<String> path = collector.writer.issue(sessions, collector.accountId, now);
        if (path.isPresent()) {
            try {
                Optional<String> address = endpoint.serve(
                        containerBuilder.resolveDockerNetwork(config.docker().network()), collector.endpointOwner);
                if (address.isPresent()) {
                    spec.withEnv(ContainerCredentialsEndpoint.RELATIVE_URI, path.get()).withLinkLocalIp(address.get());
                    return;
                }
            } catch (IllegalStateException e) {
                LOG.warnv("AMP scraper {0}: the container credentials endpoint cannot be served ({1}), so its "
                        + "collector is handed its session as keys", collector.scraperId, e.getMessage());
            }
        }
        ContainerCredentialsEndpoint.asKeys(writerSession).forEach(spec::withEnv);
        collector.keysHanded = true;
    }

    /**
     * Joins the VPC network at an address of the first of {@code subnetIds} that has one, as AWS needs "at least one
     * IP address available in each subnet", taking back the address the scraper's collector had when its subnet still
     * holds it, as a restarted collector keeps its network interface; the subnet joined, or null when none has an
     * address.
     */
    private String join(Collector collector, Cluster cluster, List<String> subnetIds, String containerId,
                        Scraper scraper) {
        String vpcId = cluster.getResourcesVpcConfig() == null ? null : cluster.getResourcesVpcConfig().getVpcId();
        List<String> ordered = new ArrayList<>(subnetIds);
        if (ordered.remove(scraper.getCollectorSubnetId())) {
            ordered.addFirst(scraper.getCollectorSubnetId());
        }
        for (String subnetId : ordered) {
            String preferred = subnetId.equals(scraper.getCollectorSubnetId()) ? scraper.getCollectorAddress() : null;
            if (vpcLeases.join(collector.accountId, collector.region, vpcId, subnetId, containerId,
                    scraper.getScraperId(), preferred).isPresent()) {
                return subnetId;
            }
        }
        return null;
    }

    private Closeable followLog(Collector collector, CompletableFuture<Optional<String>> loaded) {
        Consumer<String> watch = collector.cloudWatch
                ? CloudWatchCollector.loadWatch(loaded) : line -> watchLoad(line, loaded);
        try {
            return logShipper.follow(collector.accountId, collector.region, collector.scraperId,
                    collector.containerId, watch);
        } catch (RuntimeException e) {
            loaded.complete(Optional.of("The collector's log could not be read: " + e.getMessage()));
            return null;
        }
    }

    /** Settles {@code loaded} from the agent's line that says its configuration loaded, or why it did not. */
    static void watchLoad(String line, CompletableFuture<Optional<String>> loaded) {
        if (loaded.isDone()) {
            return;
        }
        JsonNode entry;
        try {
            entry = JSON.readTree(line);
        } catch (JacksonException expected) {
            // Not one of the agent's JSON lines.
            return;
        }
        String message = entry.path("msg").asString("");
        if (message.equals(LOADED)) {
            loaded.complete(Optional.empty());
        } else if (message.startsWith(LOAD_FAILED)) {
            String error = entry.path("err").asString(message);
            loaded.complete(Optional.of("The scrape configuration is not valid: " + error));
        }
    }

    private Optional<String> awaitLoaded(Collector collector, CompletableFuture<Optional<String>> loaded) {
        try {
            return loaded.get(LOAD_WAIT.toSeconds(), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return Optional.of(lifecycleManager.probeContainer(collector.containerId) == ContainerLiveness.NOT_RUNNING
                    ? "The collector stopped before it loaded its configuration."
                    : "The collector did not load its configuration within " + LOAD_WAIT.toSeconds() + " seconds.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.of("The collector's start was interrupted.");
        } catch (ExecutionException e) {
            return Optional.of("The collector did not start: " + e.getCause().getMessage());
        }
    }

    @Override
    public void stop(String accountId, String region, Scraper scraper) {
        Collector collector = running.remove(scraper.getArn());
        if (collector != null) {
            discard(collector);
        }
        if (!leftoversGone && mayRunACollector(accountId, region, scraper)) {
            // An earlier Floci may have left the scraper's collector running under its name: throws while Docker
            // cannot confirm it gone, so the scraper waits.
            lifecycleManager.removeIfExistsStrict(containerName(scraper.getScraperId()));
        }
        Unremoved left = unremoved.get(scraper.getArn());
        if (left != null) {
            // Throws while Docker still cannot remove it, so the scraper waits for it.
            remove(scraper.getArn(), left);
        }
    }

    /**
     * Removes a collector Docker did not remove before, throwing while it still cannot, then gives its address back.
     */
    private void remove(String scraperArn, Unremoved left) {
        lifecycleManager.stopAndRemoveStrict(left.containerId(), left.logFollow());
        unremoved.remove(scraperArn, left);
        vpcLeases.releaseIfGone(left.containerId());
        endpoint.release(left.endpointOwner());
    }

    /**
     * Removes the scraper's earlier collector by its name, throwing while Docker cannot confirm it gone; one Docker did
     * not confirm removed before went with it, so what it still held is given back here, before this scraper's next
     * collector can be kept in its place. Package-private for tests.
     */
    void removeEarlier(String scraperArn, String containerName) {
        lifecycleManager.removeIfExistsStrict(containerName);
        Unremoved left = unremoved.get(scraperArn);
        if (left != null) {
            remove(scraperArn, left);
        }
    }

    /**
     * Registers a collector of {@code scraper} running in {@code containerId}, acting as the scraper's own role with a
     * session issued now; package-private for tests that renew one.
     *
     * @param keysHanded whether a CloudWatch collector was handed its session as keys
     */
    void keepRunning(String accountId, String region, Scraper scraper, Cluster cluster, String containerId,
                     boolean cloudWatch, boolean keysHanded) {
        Collector collector = new Collector(accountId, region, scraper.getScraperId(), scraper.getArn(), cluster,
                role(scraper, null, "writer"), role(scraper, null, "source"), cloudWatch);
        Instant now = clock.instant();
        collector.containerId = containerId;
        collector.keysHanded = keysHanded;
        collector.tokenMintedAt = now;
        collector.writerKeyId = collector.writer.current(sessions, accountId, now)
                .map(SessionCredential::getAccessKeyId).orElse(null);
        running.put(scraper.getArn(), collector);
    }

    /**
     * Keeps a collector Docker did not confirm removed for a later pass to remove; package-private for tests that seed
     * one.
     */
    void keepUnremoved(String scraperArn, String scraperId, String containerId, Closeable logFollow,
                       String endpointOwner) {
        unremoved.put(scraperArn, new Unremoved(scraperId, containerId, logFollow, endpointOwner));
    }

    /**
     * Whether a collector may run for the scraper: it stored the subnet of the one it ran, or its cluster runs an API
     * server, so one may have been starting when an earlier Floci stopped. The scraper of a cluster without one, as in
     * EKS's metadata-only mode and so without Docker, never runs a collector.
     */
    private boolean mayRunACollector(String accountId, String region, Scraper scraper) {
        if (scraper.getCollectorSubnetId() != null) {
            return true;
        }
        if (scraper.getSource() == null) {
            return false;
        }
        String clusterArn = JSON.readTree(scraper.getSource()).path("eksConfiguration").path("clusterArn").asString();
        return cluster(accountId, region, clusterArn).map(cluster -> cluster.getContainerId() != null).orElse(false);
    }

    @Override
    public void removeLeftovers() {
        if (!unremoved.isEmpty() && lifecycleManager.isDockerReachable()) {
            // Whether or not their scrapers remain: a reset wipes them, and no delete stops these again.
            for (Map.Entry<String, Unremoved> left : unremoved.entrySet()) {
                try {
                    remove(left.getKey(), left.getValue());
                } catch (RuntimeException e) {
                    LOG.debugv(e, "The collector of AMP scraper {0} is still not removed", left.getValue().scraperId());
                }
            }
        }
        if (leftoversGone) {
            return;
        }
        if (!lifecycleManager.isDockerReachable()) {
            // Tried again next time: a daemon that comes back may still run an earlier Floci's collectors.
            return;
        }
        // This deployment's collectors only: another Floci on the same Docker daemon keeps its own.
        leftoversGone = leftovers.reconcile(
                Map.of(ContainerStorageHelper.SERVICE_LABEL, "aps",
                        ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)),
                container -> container.getLabels() != null
                        && COMPONENT.equals(container.getLabels().get(ContainerStorageHelper.COMPONENT_LABEL))
                        && running.values().stream().noneMatch(collector -> container.getId().equals(
                                collector.containerId)));
    }

    /**
     * Removes the collector's container, gives its addresses back and revokes its sessions. A container Docker did not
     * confirm removed is kept in {@link #unremoved}, for {@link #stop} to remove before the scraper is deleted, and for
     * {@link #removeLeftovers} to remove on a later pass in any case; it keeps its link-local address until then, so no
     * other container takes one it may still answer at.
     */
    private void discard(Collector collector) {
        boolean gone = true;
        if (collector.containerId != null) {
            gone = lifecycleManager.stopAndConfirmRemoved(collector.containerId, collector.logFollow, 5, false);
            if (!gone) {
                keepUnremoved(collector.scraperArn, collector.scraperId, collector.containerId, collector.logFollow,
                        collector.endpointOwner);
            }
            vpcLeases.releaseIfGone(collector.containerId);
        } else if (collector.logFollow != null) {
            close(collector.logFollow);
        }
        if (gone) {
            endpoint.release(collector.endpointOwner);
        }
        collector.writer.revoke(sessions);
        collector.source.revoke(sessions);
    }

    @Override
    public boolean runs(String scraperArn) {
        Collector collector = running.get(scraperArn);
        return collector != null
                && lifecycleManager.probeContainer(collector.containerId) != ContainerLiveness.NOT_RUNNING;
    }

    @Override
    public void refresh() {
        Instant now = clock.instant();
        for (Collector collector : running.values()) {
            RequestScopes.runAs(collector.accountId, collector.region, () -> {
                try {
                    renew(collector, now);
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Could not renew the sessions of AMP scraper {0}", collector.scraperId);
                }
            });
        }
    }

    /**
     * Copies in the writer's session once {@link EcsTaskRoleCredentials} rotated it, and a new cluster token once the
     * one the collector has is {@link #TOKEN_RENEWAL} old. A session of a role deleted since is not renewed, so the
     * collector's requests fail as AWS's would. A CloudWatch collector reads its session from the container
     * credentials endpoint, which rotates it; one handed keys is stopped once they rotate, which keys carry no expiry
     * its SDK could renew on, and the reconcile that called this starts it again with the new session.
     */
    private void renew(Collector collector, Instant now) {
        if (!collector.cloudWatch || collector.keysHanded) {
            Optional<SessionCredential> writerSession = collector.writer.current(sessions, collector.accountId, now);
            if (writerSession.isPresent() && !writerSession.get().getAccessKeyId().equals(collector.writerKeyId)) {
                if (collector.cloudWatch) {
                    if (running.remove(collector.scraperArn, collector)) {
                        LOG.infov("Restarting the collector of AMP scraper {0} with its role's next session",
                                collector.scraperId);
                        discard(collector);
                    }
                    return;
                }
                copy(collector.containerId, CREDENTIALS_FILE, credentialsFile(writerSession.get()));
                collector.writerKeyId = writerSession.get().getAccessKeyId();
            }
        }
        if (Duration.between(collector.tokenMintedAt, now).compareTo(TOKEN_RENEWAL) < 0) {
            return;
        }
        Optional<SessionCredential> sourceSession = collector.source.current(sessions, collector.accountId, now);
        if (sourceSession.isPresent()) {
            copy(collector.containerId, SERVICE_ACCOUNT + "/token",
                    token(collector.cluster, collector.region, sourceSession.get(), now)
                            .getBytes(StandardCharsets.UTF_8));
            collector.tokenMintedAt = now;
        }
    }

    @Override
    public void beginShutdown() {
        shuttingDown = true;
    }

    @Override
    public void stopManagedContainers() {
        synchronized (registration) {
            generation++;
        }
        for (String arn : List.copyOf(running.keySet())) {
            Collector collector = running.remove(arn);
            if (collector != null) {
                LOG.infov("Stopping the collector of AMP scraper {0}", collector.scraperId);
                discard(collector);
            }
        }
    }

    /** A collector's address is in its subnet, so DeleteSubnet refuses the subnet while the collector runs. */
    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        return vpcLeases.holdsSubnet(regionResolver.getAccountId(), region, subnetId);
    }

    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return vpcLeases.holdsVpc(regionResolver.getAccountId(), region, vpcId);
    }

    // ── Helpers ──

    /** The cluster {@code clusterArn} names, when it is the scraper's account's in the scraper's Region. */
    private Optional<Cluster> cluster(String accountId, String region, String clusterArn) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(clusterArn);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!arn.accountId().equals(accountId) || !arn.region().equals(region)
                || !"cluster".equals(arn.resourceType())) {
            return Optional.empty();
        }
        return eks.findAuthenticationCluster(accountId, region, arn.resourceId())
                .filter(cluster -> clusterArn.equals(cluster.getArn()));
    }

    /**
     * Why the subnets or security groups the scraper names cannot hold its collector: one of them does not exist (the
     * user guide's "Required AWS resources don't exist").
     */
    private Optional<String> missingNetwork(String accountId, String region, List<String> subnetIds,
                                            List<String> securityGroupIds) {
        return RequestScopes.callAs(accountId, region, () -> {
            Set<String> subnets = new HashSet<>();
            try {
                ec2.describeSubnets(region, subnetIds, Map.of()).forEach(subnet -> subnets.add(subnet.getSubnetId()));
            } catch (AwsException e) {
                return Optional.of(e.getMessage());
            }
            for (String subnetId : subnetIds) {
                if (!subnets.contains(subnetId)) {
                    return Optional.of("The subnet " + subnetId + " does not exist.");
                }
            }
            if (securityGroupIds.isEmpty()) {
                return Optional.<String>empty();
            }
            Set<String> groups = new HashSet<>();
            try {
                ec2.describeSecurityGroups(region, securityGroupIds, List.of(), Map.of())
                        .forEach(group -> groups.add(group.getGroupId()));
            } catch (AwsException e) {
                return Optional.of(e.getMessage());
            }
            for (String groupId : securityGroupIds) {
                if (!groups.contains(groupId)) {
                    return Optional.of("The security group " + groupId + " does not exist.");
                }
            }
            return Optional.<String>empty();
        });
    }

    /**
     * The scraper's configuration with Floci's {@code remote_write} in place of any it has: the workspace's remote
     * write endpoint, signed SigV4 in the workspace's Region. Empty when the configuration is no YAML mapping.
     */
    static Optional<String> configuration(Scraper scraper, String workspaceArn, String flociBaseUrl) {
        Node root;
        try {
            root = CortexYaml.compose(Base64.getDecoder().decode(scraper.getConfigurationBlob()));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!(root instanceof MappingNode mapping)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn workspace = AwsArnUtils.parse(workspaceArn);
        String url = flociBaseUrl + "/workspaces/" + workspace.resourceId() + "/api/v1/remote_write";
        MappingNode remoteWrite = (MappingNode) CortexYaml.compose("remote_write:\n  - url: " + url
                + "\n    sigv4:\n      region: " + workspace.region() + "\n");
        List<NodeTuple> members = new ArrayList<>();
        for (NodeTuple member : mapping.getValue()) {
            if (!isRemoteWrite(member)) {
                members.add(member);
            }
        }
        members.add(CortexYaml.tuple(remoteWrite, "remote_write"));
        mapping.setValue(members);
        return Optional.of(CortexYaml.serialize(mapping));
    }

    private Optional<String> configuration(Scraper scraper, String workspaceArn) {
        return configuration(scraper, workspaceArn, floci.baseUrl());
    }

    /**
     * Why a collector of {@code accountId} cannot act on its destination, the {@code kind} named
     * {@code destinationArn}, or the roles: one of them is another account's. AWS runs such a scraper when the other
     * account's role trusts it; Floci does not read trust policies for it yet, so it runs no collector across
     * accounts. Empty when all of them are the account's.
     */
    static Optional<String> otherAccount(String accountId, String kind, String destinationArn, String... roleArns) {
        if (!accountId.equals(accountOf(destinationArn))) {
            return Optional.of("The " + kind + " " + destinationArn + " is not in account " + accountId
                    + ": Floci does not run cross-account scrapers yet.");
        }
        for (String roleArn : roleArns) {
            if (roleArn != null && !accountId.equals(accountOf(roleArn))) {
                return Optional.of("The role " + roleArn + " is not in account " + accountId
                        + ": Floci does not run cross-account scrapers yet.");
            }
        }
        return Optional.empty();
    }

    private static String accountOf(String arn) {
        try {
            return AwsArnUtils.parse(arn).accountId();
        } catch (IllegalArgumentException | NullPointerException e) {
            return null;
        }
    }

    private static boolean isRemoteWrite(NodeTuple member) {
        return member.getKeyNode() instanceof ScalarNode key
                && "remote_write".equals(key.getValue());
    }

    /**
     * The role a collector acts as: {@code roleArn}, from the scraper's role configuration, or the scraper's own
     * service-linked role when it gives none.
     */
    private static Role role(Scraper scraper, String roleArn, String use) {
        String arn = roleArn == null ? scraper.getRoleArn() : roleArn;
        return new Role(scraper.getArn() + "#" + use + "#" + arn, arn, scraper.getScraperId());
    }

    private static String token(Cluster cluster, String region, SessionCredential session, Instant now) {
        return EksTokens.mint(cluster.getName(), region, session.getAccessKeyId(), session.getSecretAccessKey(),
                session.getSessionToken(), now);
    }

    /** The session as the JSON a {@code credential_process} prints, which the agent's AWS SDK reads. */
    static byte[] credentialsFile(SessionCredential session) {
        ObjectNode file = JSON.createObjectNode();
        file.put("Version", 1);
        file.put("AccessKeyId", session.getAccessKeyId());
        file.put("SecretAccessKey", session.getSecretAccessKey());
        file.put("SessionToken", session.getSessionToken());
        file.put("Expiration", session.getExpiration().toString());
        return JSON.writeValueAsBytes(file);
    }

    private void copy(String containerId, String path, byte[] content) {
        RetryingTarCopier.copyBytes(lifecycleManager.getDockerClient(), containerId, "/", path, content, 0444);
    }

    private String containerName(String scraperId) {
        return ContainerStorageHelper.dockerName(config, COMPONENT + "-" + scraperId);
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(value.asString()));
        return values;
    }

    private static void close(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException e) {
            LOG.debugv(e, "Could not close the follow of a collector's log");
        }
    }

    /**
     * A role a collector acts as, with the workload its session is issued under: one per scraper and use, so the
     * writer's and the source's sessions rotate and end on their own. The session is named after the scraper.
     */
    private record Role(String workload, String roleArn, String sessionName) {

        /**
         * The role's current session, a new one when there is none or it nears its end; empty for no such role of
         * {@code accountId}, the scraper's account, as an ECS task's role is one of the task's account.
         */
        Optional<SessionCredential> current(EcsTaskRoleCredentials sessions, String accountId, Instant now) {
            return issue(sessions, accountId, now).flatMap(path -> sessions.resolveByPath(path, now));
        }

        /** The container credentials endpoint's path to the role's session, the same across its rotations. */
        Optional<String> issue(EcsTaskRoleCredentials sessions, String accountId, Instant now) {
            return sessions.issue(workload, roleArn, accountId, sessionName, now);
        }

        void revoke(EcsTaskRoleCredentials sessions) {
            sessions.revoke(workload);
        }
    }

    /** A collector Floci started, and what it renews. */
    private static final class Collector {
        final String accountId;
        final String region;
        final String scraperId;
        final String scraperArn;
        final Cluster cluster;
        final Role writer;
        final Role source;
        /** Whether it writes to a CloudWatch dataset, as a {@link CloudWatchCollector}. */
        final boolean cloudWatch;
        /** What its link-local address on the container credentials endpoint's network is held under. */
        final String endpointOwner;
        volatile String containerId;
        volatile Closeable logFollow;
        volatile Instant tokenMintedAt;
        volatile String writerKeyId;
        /** Whether a CloudWatch collector was handed its session as keys, the endpoint being out of its reach. */
        volatile boolean keysHanded;

        Collector(String accountId, String region, String scraperId, String scraperArn, Cluster cluster, Role writer,
                  Role source, boolean cloudWatch) {
            this.accountId = accountId;
            this.region = region;
            this.scraperId = scraperId;
            this.scraperArn = scraperArn;
            this.cluster = cluster;
            this.writer = writer;
            this.source = source;
            this.cloudWatch = cloudWatch;
            this.endpointOwner = scraperArn + "#collector#" + UUID.randomUUID();
        }
    }

    /** A collector's container Docker did not confirm removed, what to close once it is, and its address's holder. */
    private record Unremoved(String scraperId, String containerId, Closeable logFollow, String endpointOwner) {
    }

    /** No subnet of the scraper had an address to give the collector. */
    private static final class NoAddress extends IllegalStateException {
        NoAddress(List<String> subnetIds) {
            super("Insufficient IP address space: no subnet of " + subnetIds + " has an IP address available.");
        }
    }
}
