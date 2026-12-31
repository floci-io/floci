package io.floci.aws.services.aps;

import com.github.dockerjava.api.exception.NotFoundException;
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
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcContainerLeases;
import io.floci.aws.services.ec2.VpcDependencyProvider;
import io.floci.aws.services.ecs.container.ContainerCredentialsEndpoint;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleAssumptionAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.msk.MskService;
import io.floci.aws.services.msk.RedpandaManager;
import io.floci.aws.services.msk.model.MskCluster;
import io.floci.aws.services.opensearch.OpenSearchService;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.RetryingTarCopier;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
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
 * collector. Each session after a collector's first is minted only while its roles still let it act as them, decided
 * as at its start ({@link #roleRefusal}): a trust changed while it runs refuses its next sessions, and the ones it has
 * keep working until they end.
 *
 * <p>A scraper writing to a CloudWatch dataset runs a {@link CloudWatchCollector} instead, an OpenTelemetry collector
 * that discovers and scrapes the same way and exports OTLP to Floci's CloudWatch metrics endpoint. Its image has no
 * shell for a {@code credential_process}, so it reads the writer's session from the container credentials endpoint,
 * as a CodeBuild build does; on Docker's default bridge, where no container can reach that endpoint, the session is
 * handed as keys, and the collector restarts with the next one once {@link EcsTaskRoleCredentials} rotates it.
 *
 * <p>A scraper of a VPC source, "VPC-based sources that support DNS-based service discovery" in the model's words,
 * runs the same collector in a subnet of the VPC, without the in-cluster parts: its configuration names what it scrapes.
 * A scraper with a {@link ManagedExporter} also runs it in the collector's network namespace, which the
 * configuration's job of its name scrapes: a {@link KafkaExporter} against the MSK cluster's broker, or an
 * {@link OpenSearchExporter} against the node of the OpenSearch domain resolved when the scraper was created or last
 * updated.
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
    /** What a scraper's managed exporter is named after its collector with. */
    static final String EXPORTER_SUFFIX = "-exporter";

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
    private final MskService msk;
    private final RedpandaManager redpanda;
    private final OpenSearchService openSearch;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleAssumptionAuthorizer roleAssumptions;
    private final RoleResourceAccessAuthorizer roleAccess;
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
                                   ScraperLogShipper logShipper, MskService msk, RedpandaManager redpanda,
                                   OpenSearchService openSearch, ServiceRoleAuthorizer serviceRoles,
                                   RoleAssumptionAuthorizer roleAssumptions, RoleResourceAccessAuthorizer roleAccess) {
        this(containerBuilder, lifecycleManager, config, regionResolver, eks, ec2, aps, sessions, endpoint, floci,
                logShipper, msk, redpanda, openSearch, serviceRoles, roleAssumptions, roleAccess, Clock.systemUTC());
    }

    /** {@link #ScraperCollectorManager} on {@code clock}, for tests that renew a collector's session. */
    ScraperCollectorManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                            EmulatorConfig config, RegionResolver regionResolver, EksService eks, Ec2Service ec2,
                            ApsService aps, EcsTaskRoleCredentials sessions, ContainerCredentialsEndpoint endpoint,
                            ContainerReachableEndpoint floci, ScraperLogShipper logShipper, MskService msk,
                            RedpandaManager redpanda, OpenSearchService openSearch, ServiceRoleAuthorizer serviceRoles,
                            RoleAssumptionAuthorizer roleAssumptions, RoleResourceAccessAuthorizer roleAccess,
                            Clock clock) {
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
        this.msk = msk;
        this.redpanda = redpanda;
        this.openSearch = openSearch;
        this.serviceRoles = serviceRoles;
        this.roleAssumptions = roleAssumptions;
        this.roleAccess = roleAccess;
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
        JsonNode scraperSource = JSON.readTree(scraper.getSource());
        JsonNode network = scraperSource.path("eksConfiguration");
        Cluster cluster = null;
        if (network.isObject()) {
            String clusterArn = network.path("clusterArn").asString();
            Optional<String> elsewhere = ScraperLimits.otherRegion("Amazon EKS cluster", clusterArn, region);
            if (elsewhere.isPresent()) {
                return elsewhere;
            }
            cluster = cluster(eks, accountId, region, clusterArn).orElse(null);
            if (cluster == null) {
                return Optional.of("The Amazon EKS cluster " + clusterArn + " does not exist.");
            }
        } else {
            network = scraperSource.path("vpcConfiguration");
        }
        List<String> subnetIds = strings(network.path("subnetIds"));
        Optional<String> missing = missingNetwork(accountId, region, subnetIds,
                strings(network.path("securityGroupIds")));
        if (missing.isPresent()) {
            return missing;
        }
        JsonNode destination = JSON.readTree(scraper.getDestination());
        String datasetArn = destination.path("cloudWatchConfiguration").path("datasetArn").asString(null);
        boolean cloudWatch = datasetArn != null;
        String workspaceArn = destination.path("ampConfiguration").path("workspaceArn").asString();
        String targetRoleArn = configuredRole(scraper, "targetRoleArn");
        Role writer = role(scraper, targetRoleArn, "writer");
        Role source = role(scraper, configuredRole(scraper, "sourceRoleArn"), "source");
        Optional<String> foreign = crossAccountRefusal(accountId, cloudWatch ? "dataset" : "workspace",
                cloudWatch ? datasetArn : workspaceArn, writer.roleArn(), source.roleArn());
        if (foreign.isPresent()) {
            return foreign;
        }
        if (cloudWatch) {
            Optional<String> missingDataset = CloudWatchCollector.missingDataset(datasetArn);
            if (missingDataset.isPresent()) {
                return missingDataset;
            }
        } else {
            Optional<String> elsewhere = ScraperLimits.otherRegion("workspace", workspaceArn, region);
            if (elsewhere.isPresent()) {
                return elsewhere;
            }
            Optional<PrometheusWorkspace> workspace = aps.workspaceAt(workspaceArn);
            if (workspace.isEmpty()) {
                return Optional.of("The workspace " + workspaceArn + " does not exist.");
            }
            Optional<String> encrypted = customerKeyRefusal(workspace.get().getKmsKeyArn(),
                    configuredRole(scraper, "sourceRoleArn"), targetRoleArn);
            if (encrypted.isPresent()) {
                return encrypted;
            }
        }
        if (cluster != null && cluster.getContainerId() == null) {
            // EKS's metadata-only mode runs no API server: there is nothing to scrape.
            LOG.infov("AMP scraper {0} runs no collector: EKS cluster {1} runs no API server",
                    scraper.getScraperId(), cluster.getName());
            return Optional.empty();
        }
        if (cluster != null && (cluster.getNodePrivateIp() == null || cluster.getNodePrivateIp().isBlank())) {
            return Optional.of("The Amazon EKS cluster " + cluster.getName() + " has no address in its VPC for the"
                    + " collector to reach it at.");
        }
        ManagedExporter exporter = ManagedExporter.of(scraper.getExporters());
        if (exporter != null && exporter.kind() == ManagedExporter.Kind.OPENSEARCH) {
            Optional<String> unmet = resolveDomain(accountId, scraper, exporter);
            if (unmet.isPresent()) {
                return unmet;
            }
        }
        Optional<ExporterRun> run = exporter == null ? Optional.empty() : exporterRun(accountId, region,
                scraper.getRoleArn(), exporter, scraper.getOpenSearchDomainCreatedAt(), null);
        Map<String, String> kept = run.map(ExporterRun::kept).orElse(Map.of());
        // Minted anew at each start, for this start's configuration and exporter alone.
        ExporterTls tls = run.isPresent() && exporter.kind().answersOverTls()
                ? ExporterTls.mint(exporter.kind()) : null;
        Optional<String> configuration = cloudWatch
                ? CloudWatchCollector.configuration(scraper, datasetArn, accountId, region, floci.baseUrl(), exporter,
                        kept, tls)
                : configuration(scraper, workspaceArn, floci.baseUrl(), exporter, kept, tls);
        if (configuration.isEmpty()) {
            return Optional.of("The scrape configuration is not a YAML mapping.");
        }

        Optional<String> refused = roleRefusal(accountId, region, scraper, source.roleArn(), targetRoleArn);
        if (refused.isPresent()) {
            return refused;
        }
        Instant now = clock.instant();
        BooleanSupplier renewable = renewable(accountId, region, scraper, source.roleArn(), targetRoleArn);
        Optional<SessionCredential> writerSession = writer.current(sessions, renewable, now);
        if (writerSession.isEmpty()) {
            return Optional.of("The role " + writer.roleArn() + " does not exist.");
        }
        Optional<SessionCredential> sourceSession = source.current(sessions, renewable, now);
        if (sourceSession.isEmpty()) {
            writer.revoke(sessions);
            return Optional.of("The role " + source.roleArn() + " does not exist.");
        }

        Collector collector = new Collector(accountId, region, scraper.getScraperId(), scraper.getArn(), cluster,
                writer, source, renewable, cloudWatch, exporter, scraper.getOpenSearchDomainCreatedAt(),
                scraper.getRoleArn());
        collector.exporterTls = tls;
        try {
            return launch(collector, scraper, subnetIds, configuration.get(), writerSession.get(),
                    sourceSession.get(), now, admitted, run.orElse(null));
        } catch (NoAddress e) {
            // Docker removed the container already; no subnet gave it an address.
            discard(collector);
            return Optional.of(e.getMessage());
        } catch (RuntimeException e) {
            discard(collector);
            throw e;
        }
    }

    /** Starts the collector, and its managed exporter as {@code run} gives it, or none while that is null. */
    private Optional<String> launch(Collector collector, Scraper scraper, List<String> subnetIds, String configuration,
                                    SessionCredential writerSession, SessionCredential sourceSession, Instant now,
                                    long admitted, ExporterRun run) {
        Cluster cluster = collector.cluster;
        String token = cluster == null ? null : token(cluster, collector.region, sourceSession, now);
        byte[] caCertificate = cluster == null
                ? null : Base64.getDecoder().decode(cluster.getCertificateAuthority().getData());
        String containerName = containerName(scraper.getScraperId());
        removeEarlier(scraper.getArn(), containerName);
        ContainerBuilder.Builder spec = containerBuilder.newContainer(collector.cloudWatch
                        ? config.services().aps().cloudwatchCollectorImage() : config.services().aps().scraperImage())
                .withName(containerName)
                .withLabels(labels(collector))
                .withDockerNetwork(config.docker().network())
                // It names Floci by the Docker host when Floci serves no embedded DNS.
                .withHostDockerInternalOnLinux()
                .withEmbeddedDns()
                .withLogRotation();
        if (cluster != null) {
            spec.withEnv("KUBERNETES_SERVICE_HOST", API_SERVER_HOST)
                    .withEnv("KUBERNETES_SERVICE_PORT", "443")
                    // Go reads every folder SSL_CERT_DIR names, so the cluster's CA is trusted beside the system's:
                    // the configuration's https jobs name no CA of their own.
                    .withEnv("SSL_CERT_DIR", "/etc/ssl/certs:/" + SERVICE_ACCOUNT)
                    .withExtraHost(API_SERVER_HOST, cluster.getNodePrivateIp());
        }
        if (run != null && run.broker() != null && !resolvesContainerNames(
                containerBuilder.resolveDockerNetwork(config.docker().network()).orElse(null))) {
            // Docker's default bridge resolves no container names, so the exporter, which shares this container's
            // hosts file with its network namespace, finds the broker's advertised name here.
            spec.withExtraHost(run.broker().name(), run.broker().address());
        }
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
            if (cluster != null) {
                copy(id, SERVICE_ACCOUNT + "/ca.crt", caCertificate);
                copy(id, SERVICE_ACCOUNT + "/token", token.getBytes(StandardCharsets.UTF_8));
            }
            if (!collector.cloudWatch) {
                copy(id, CREDENTIALS_FILE, credentialsFile(writerSession));
                copy(id, AWS_CONFIG_FILE, ("[default]\ncredential_process = cat /" + CREDENTIALS_FILE + "\n")
                        .getBytes(StandardCharsets.UTF_8));
            }
            joinedSubnet.set(join(collector, cluster == null || cluster.getResourcesVpcConfig() == null
                    ? null : cluster.getResourcesVpcConfig().getVpcId(), subnetIds, id, scraper));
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
        if (run != null) {
            try {
                collector.exporterContainerId = startExporter(collector, run);
                collector.exporterRun = run;
            } catch (RuntimeException e) {
                discard(collector);
                return Optional.of("The " + collector.exporter.kind().title() + " exporter did not start: "
                        + e.getMessage());
            }
        } else if (collector.exporter != null) {
            LOG.infov("AMP scraper {0} starts its {1} exporter once what it collects from runs and lets it read",
                    collector.scraperId, collector.exporter.kind().title());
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
        if (cluster != null) {
            LOG.infov("AMP scraper {0} collects from EKS cluster {1}", collector.scraperId, cluster.getName());
        } else {
            LOG.infov("AMP scraper {0} collects in subnet {1}", collector.scraperId, joinedSubnet.get());
        }
        return Optional.empty();
    }

    /**
     * The labels of the collector's containers, its own and its exporter's: the scraper's identity, and the component
     * and owner a sweep of leftovers selects them by.
     */
    private Map<String, String> labels(Collector collector) {
        Map<String, String> labels = new HashMap<>(ContainerStorageHelper.resourceIdentityLabels("aps",
                collector.scraperId, collector.accountId, collector.region));
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, COMPONENT);
        labels.put(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        return labels;
    }

    /**
     * Whether Docker resolves container names on {@code network}, null for Docker's default: only on a user-defined
     * one, not on its default bridge, named {@code bridge} or not. Package-private for tests.
     */
    static boolean resolvesContainerNames(String network) {
        return ContainerSpec.acceptsLinkLocalIps(network);
    }

    /**
     * Resolves the scraper's OpenSearch domain, as AWS does "when you create the scraper", once per create or update:
     * the domain created when it records is the one its exporter collects from until the next update, so one created
     * again under its name meanwhile is not. The reason it cannot be collected from, or empty. Package-private for
     * tests.
     */
    Optional<String> resolveDomain(String accountId, Scraper scraper, ManagedExporter exporter) {
        String domainArn = exporter.configuration().path("domainArn").asString();
        Optional<String> foreign = otherAccount(accountId, "OpenSearch Service domain", domainArn);
        if (foreign.isPresent() || scraper.getOpenSearchDomainCreatedAt() != null) {
            return foreign;
        }
        Domain domain = openSearch.findDomainForAccount(accountId, domainArn).filter(d -> !d.isDeleted())
                .orElse(null);
        Optional<String> unmet = OpenSearchExporter.unmetPrerequisite(domainArn, domain);
        if (unmet.isEmpty()) {
            scraper.setOpenSearchDomainCreatedAt(domain.getCreatedAt());
        }
        return unmet;
    }

    /**
     * {@link #exporterRun(String, String, String, ManagedExporter, Instant, ExporterRun)} for the collector's scraper,
     * its exporter's run as it is while the broker cannot list.
     */
    private Optional<ExporterRun> exporterRun(Collector collector) {
        return exporterRun(collector.accountId, collector.region, collector.serviceRoleArn, collector.exporter,
                collector.openSearchDomainCreatedAt, collector.exporterRun);
    }

    /**
     * How a scraper's exporter runs against what it collects from as that runs now: the broker of the scraper's Kafka
     * cluster, as far as the cluster's policy lets the scraper's service-linked role, {@code serviceRoleArn}, read it
     * ({@link #kafkaAccess}), or the node of the OpenSearch domain the scraper resolved, created at
     * {@code openSearchDomainCreatedAt}. Empty while there is none to reach or the policy lets it read nothing. While
     * the broker cannot list what the policy is decided on, the run stays {@code current}, the one running against that
     * broker, or none, so a listing that fails once does not stop an exporter that runs.
     */
    private Optional<ExporterRun> exporterRun(String accountId, String region, String serviceRoleArn,
                                              ManagedExporter exporter, Instant openSearchDomainCreatedAt,
                                              ExporterRun current) {
        JsonNode configuration = exporter.configuration();
        return switch (exporter.kind()) {
            case KAFKA -> msk.getClusterForAccount(accountId, configuration.path("clusterArn").asString())
                    .flatMap(cluster -> redpanda.siblingBroker(cluster).flatMap(broker -> {
                        try {
                            return kafkaAccess(region, serviceRoleArn, exporter, cluster).map(access ->
                                    new ExporterRun(config.services().aps().kafkaExporterImage(),
                                            KafkaExporter.command(broker.bootstrap(), access), broker,
                                            keptByLabel(access)));
                        } catch (KafkaExporter.Unlisted e) {
                            LOG.debugv("AMP keeps the managed Kafka exporter of MSK cluster {0} as it runs: {1}",
                                    cluster.getClusterName(), e.getMessage());
                            return Optional.ofNullable(current).filter(run -> broker.equals(run.broker()));
                        }
                    }));
            case OPENSEARCH -> openSearch.findDomainForAccount(accountId, configuration.path("domainArn").asString())
                    .filter(domain -> !domain.isDeleted() && domain.getCreatedAt() != null
                            && domain.getCreatedAt().equals(openSearchDomainCreatedAt))
                    .flatMap(this::nodeAddress)
                    .map(address -> new ExporterRun(config.services().aps().opensearchExporterImage(),
                            OpenSearchExporter.command(address), null, Map.of()));
        };
    }

    /**
     * What the managed Kafka exporter may read of {@code cluster}, as the AMP user guide says: the cluster's policy has
     * to allow the scraper's service-linked role, {@code serviceRoleArn}, the actions it lists
     * ({@link IamAuthorizedActions#exporterGrants}), "even if the scraper uses roleConfiguration to send metrics to a
     * workspace in another account", each decided as a service acting as that role is
     * ({@link RoleResourceAccessAuthorizer#resourceRefusal}), with what its broker lists
     * ({@link KafkaExporter#access}). Without IAM enforcement nothing is decided and the configuration's filters stand.
     */
    private Optional<KafkaExporter.Access> kafkaAccess(String region, String serviceRoleArn, ManagedExporter exporter,
                                                       MskCluster cluster) {
        List<IamAuthorizedActions.ExporterGrant> grants = IamAuthorizedActions.exporterGrants(exporter.kind().member());
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.of(KafkaExporter.unchecked(grants, exporter.configuration()));
        }
        return KafkaExporter.access(grants, cluster.getClusterArn(), exporter.configuration(),
                KafkaExporter.listing(redpanda, cluster),
                (action, arn) -> roleAccess.resourceRefusal(serviceRoleArn, action, arn, region).isEmpty());
    }

    /**
     * The resources {@code access} allows, by label, each label's names as a relabel regex matching exactly them once
     * Prometheus anchors it ({@link KafkaExporter#anyOf}); empty when nothing was decided.
     */
    static Map<String, String> keptByLabel(KafkaExporter.Access access) {
        Map<String, String> kept = new LinkedHashMap<>();
        access.keptByLabel().forEach((label, names) -> kept.put(label, KafkaExporter.anyOf(new TreeSet<>(names))));
        return kept;
    }

    /** The address of the domain's node on Floci's network; empty while it runs no container. */
    private Optional<String> nodeAddress(Domain domain) {
        if (domain.getContainerId() == null) {
            return Optional.empty();
        }
        String address;
        try {
            address = lifecycleManager.resolveContainerNetworkIp(domain.getContainerId(),
                    containerBuilder.resolveDockerNetwork(config.docker().network()).orElse(null));
        } catch (NotFoundException expected) {
            // Its container was removed, as by a Docker reset: no node runs until the domain starts one again.
            return Optional.empty();
        }
        return address == null || address.isBlank() ? Optional.empty() : Optional.of(address);
    }

    /**
     * Starts the scraper's exporter in the collector's network namespace, where the configuration's job of its name
     * finds it at its target and from where it reaches what it collects from, holding the certificates it answers that
     * job alone with where it has them ({@link ExporterTls}); the ID of its container.
     */
    private String startExporter(Collector collector, ExporterRun run) {
        ContainerSpec spec = containerBuilder.newContainer(run.image())
                .withName(exporterName(collector.scraperId))
                .withLabels(labels(collector))
                .withNetworkMode("container:" + collector.containerId)
                .withCmd(run.command())
                .withLogRotation()
                .build();
        ExporterTls tls = collector.exporterTls;
        if (tls == null) {
            return lifecycleManager.createAndStart(spec).containerId();
        }
        return lifecycleManager.createAndStart(spec, id -> {
            copy(id, ExporterTls.AUTHORITY_FILE, tls.authorityPem().getBytes(StandardCharsets.UTF_8));
            copy(id, ExporterTls.CERTIFICATE_FILE, tls.serverCertificatePem().getBytes(StandardCharsets.UTF_8));
            copy(id, ExporterTls.KEY_FILE, tls.serverKeyPem().getBytes(StandardCharsets.UTF_8));
        }).containerId();
    }

    /**
     * Hands a CloudWatch collector the writer's session: the container credentials endpoint's path, with the address
     * on the collector's network that reaches it, or, where the endpoint cannot be served, the session as keys.
     */
    private void handWriterSession(Collector collector, ContainerBuilder.Builder spec, SessionCredential writerSession,
                                   Instant now) {
        Optional<String> path = collector.writer.issue(sessions, collector.renewable, now);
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
    private String join(Collector collector, String vpcId, List<String> subnetIds, String containerId,
                        Scraper scraper) {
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
            // An earlier Floci may have left the scraper's collector running under its name, its exporter beside it:
            // throws while Docker cannot confirm them gone, so the scraper waits.
            lifecycleManager.removeIfExistsStrict(exporterName(scraper.getScraperId()));
            lifecycleManager.removeIfExistsStrict(containerName(scraper.getScraperId()));
        }
        Unremoved left = unremoved.get(scraper.getArn());
        if (left != null) {
            // Throws while Docker still cannot remove it, so the scraper waits for it.
            remove(scraper.getArn(), left);
        }
    }

    /**
     * Removes a collector Docker did not remove before, its exporter first, throwing while it still cannot, then gives
     * its address back.
     */
    private void remove(String scraperArn, Unremoved left) {
        if (left.exporterContainerId() != null) {
            lifecycleManager.stopAndRemoveStrict(left.exporterContainerId(), null);
        }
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
        lifecycleManager.removeIfExistsStrict(containerName + EXPORTER_SUFFIX);
        lifecycleManager.removeIfExistsStrict(containerName);
        Unremoved left = unremoved.get(scraperArn);
        if (left != null) {
            remove(scraperArn, left);
        }
    }

    /**
     * Registers a collector of {@code scraper} running in {@code containerId}, acting as the roles its role
     * configuration names, or the scraper's own role, with sessions issued now; package-private for tests that renew
     * one.
     *
     * @param keysHanded whether a CloudWatch collector was handed its session as keys
     */
    void keepRunning(String accountId, String region, Scraper scraper, Cluster cluster, String containerId,
                     boolean cloudWatch, boolean keysHanded) {
        keepRunning(accountId, region, scraper, cluster, containerId, cloudWatch, keysHanded, null, null);
    }

    /**
     * {@link #keepRunning} with the scraper's managed exporter in {@code exporterContainerId}, run as {@code run}, or
     * running none while that is null.
     */
    void keepRunning(String accountId, String region, Scraper scraper, Cluster cluster, String containerId,
                     boolean cloudWatch, boolean keysHanded, String exporterContainerId, ExporterRun run) {
        String targetRoleArn = configuredRole(scraper, "targetRoleArn");
        Role source = role(scraper, configuredRole(scraper, "sourceRoleArn"), "source");
        Collector collector = new Collector(accountId, region, scraper.getScraperId(), scraper.getArn(), cluster,
                role(scraper, targetRoleArn, "writer"), source,
                renewable(accountId, region, scraper, source.roleArn(), targetRoleArn), cloudWatch,
                ManagedExporter.of(scraper.getExporters()), scraper.getOpenSearchDomainCreatedAt(),
                scraper.getRoleArn());
        Instant now = clock.instant();
        collector.containerId = containerId;
        collector.exporterContainerId = exporterContainerId;
        collector.exporterRun = run;
        collector.keysHanded = keysHanded;
        collector.tokenMintedAt = now;
        collector.writerKeyId = collector.writer.current(sessions, collector.renewable, now)
                .map(SessionCredential::getAccessKeyId).orElse(null);
        running.put(scraper.getArn(), collector);
    }

    /**
     * Keeps a collector Docker did not confirm removed for a later pass to remove; package-private for tests that seed
     * one.
     */
    void keepUnremoved(String scraperArn, String scraperId, String containerId, Closeable logFollow,
                       String endpointOwner) {
        keepUnremoved(scraperArn, scraperId, containerId, logFollow, endpointOwner, null);
    }

    /** {@link #keepUnremoved(String, String, String, Closeable, String)} with the collector's Kafka exporter. */
    void keepUnremoved(String scraperArn, String scraperId, String containerId, Closeable logFollow,
                       String endpointOwner, String exporterContainerId) {
        unremoved.put(scraperArn, new Unremoved(scraperId, containerId, logFollow, endpointOwner,
                exporterContainerId));
    }

    /**
     * Whether a collector may run for the scraper: it stored the subnet of the one it ran, or its cluster runs an API
     * server, or it is of a VPC source and Docker answers, so one may have been starting when an earlier Floci stopped.
     * The scraper of a cluster without one, as in EKS's metadata-only mode and so without Docker, never runs a
     * collector.
     */
    private boolean mayRunACollector(String accountId, String region, Scraper scraper) {
        if (scraper.getCollectorSubnetId() != null) {
            return true;
        }
        if (scraper.getSource() == null) {
            return false;
        }
        JsonNode eksSource = JSON.readTree(scraper.getSource()).path("eksConfiguration");
        if (!eksSource.isObject()) {
            // A VPC source needs no cluster for its collector, only Docker.
            return lifecycleManager.isDockerReachable();
        }
        String clusterArn = eksSource.path("clusterArn").asString();
        return cluster(eks, accountId, region, clusterArn).map(cluster -> cluster.getContainerId() != null)
                .orElse(false);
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
                                collector.containerId) || container.getId().equals(collector.exporterContainerId)));
    }

    /**
     * Removes the collector's container, gives its addresses back and revokes its sessions. A container Docker did not
     * confirm removed is kept in {@link #unremoved}, for {@link #stop} to remove before the scraper is deleted, and for
     * {@link #removeLeftovers} to remove on a later pass in any case; it keeps its link-local address until then, so no
     * other container takes one it may still answer at. Its Kafka exporter goes first, as it holds the collector's
     * network namespace, and those addresses with it, while it runs; the collector stays until it is gone.
     */
    private void discard(Collector collector) {
        boolean exporterGone = collector.exporterContainerId == null
                || lifecycleManager.stopAndConfirmRemoved(collector.exporterContainerId, null, 5, false);
        boolean gone = exporterGone;
        if (collector.containerId != null) {
            gone = exporterGone
                    && lifecycleManager.stopAndConfirmRemoved(collector.containerId, collector.logFollow, 5, false);
            if (!gone) {
                keepUnremoved(collector.scraperArn, collector.scraperId, collector.containerId, collector.logFollow,
                        collector.endpointOwner, exporterGone ? null : collector.exporterContainerId);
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
     * its SDK could renew on, and the reconcile that called this starts it again with the new session. A collector
     * whose exporter stopped, or reads what it collects from where that no longer runs, at another address or none,
     * or other than its policy now lets it read, or that waits for it and finds it, is stopped too, to start again
     * against it as it runs now.
     */
    private void renew(Collector collector, Instant now) {
        if (collector.exporter != null) {
            Optional<ExporterRun> run = exporterRun(collector);
            boolean stale = collector.exporterContainerId == null ? run.isPresent()
                    : !run.equals(Optional.ofNullable(collector.exporterRun))
                            || lifecycleManager.probeContainer(collector.exporterContainerId)
                                    == ContainerLiveness.NOT_RUNNING;
            if (stale) {
                if (running.remove(collector.scraperArn, collector)) {
                    LOG.infov("Restarting the collector of AMP scraper {0} with its {1} exporter against what it "
                            + "collects from as that runs now", collector.scraperId, collector.exporter.kind().title());
                    discard(collector);
                }
                return;
            }
        }
        if (!collector.cloudWatch || collector.keysHanded) {
            Optional<SessionCredential> writerSession = collector.writer.current(sessions, collector.renewable, now);
            if (writerSession.isPresent() && !writerSession.get().getAccessKeyId().equals(collector.writerKeyId)) {
                if (collector.cloudWatch) {
                    if (running.remove(collector.scraperArn, collector)) {
                        LOG.infov("Restarting the collector of AMP scraper {0} with its role''s next session",
                                collector.scraperId);
                        discard(collector);
                    }
                    return;
                }
                copy(collector.containerId, CREDENTIALS_FILE, credentialsFile(writerSession.get()));
                collector.writerKeyId = writerSession.get().getAccessKeyId();
            }
        }
        if (collector.cluster == null || Duration.between(collector.tokenMintedAt, now).compareTo(TOKEN_RENEWAL) < 0) {
            return;
        }
        Optional<SessionCredential> sourceSession = collector.source.current(sessions, collector.renewable, now);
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

    /** The cluster of {@code eks} that {@code clusterArn} names, when it is {@code accountId}'s in {@code region}. */
    static Optional<Cluster> cluster(EksService eks, String accountId, String region, String clusterArn) {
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
     * write endpoint, signed SigV4 in the workspace's Region, and, for a scraper with a managed exporter, the
     * exporter's job {@link ManagedExporter#pointJob pointed} at it, every response held to the user guide's size
     * ({@link ScraperLimits#limitResponses}). Empty when the configuration is no YAML mapping.
     */
    static Optional<String> configuration(Scraper scraper, String workspaceArn, String flociBaseUrl,
                                          ManagedExporter exporter) {
        return configuration(scraper, workspaceArn, flociBaseUrl, exporter, Map.of(), null);
    }

    /**
     * As {@link #configuration(Scraper, String, String, ManagedExporter)}, the exporter's job keeping only the metrics
     * naming what {@code kept} holds and reaching the exporter with {@code tls}, or none
     * ({@link ManagedExporter#pointJob(MappingNode, Map, ExporterTls)}).
     */
    static Optional<String> configuration(Scraper scraper, String workspaceArn, String flociBaseUrl,
                                          ManagedExporter exporter, Map<String, String> kept, ExporterTls tls) {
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
        if (exporter != null) {
            exporter.pointJob(mapping, kept, tls);
        }
        ScraperLimits.limitResponses(mapping);
        return Optional.of(CortexYaml.serialize(mapping));
    }

    /**
     * Why a scraper of {@code accountId} cannot write to its destination, the {@code kind} named
     * {@code destinationArn}, as the roles it writes and scrapes as, {@code writerRoleArn} and {@code sourceRoleArn}:
     * its role configuration's target and source roles, or its own service-linked role for one it does not name. The
     * user guide's cross-account setup has the source role in the scraper's account and the target role in the
     * destination's. A source role of another account is not one a scraper can be given: IAM's guide has a role passed
     * only "to a service that shares the same AWS account". A destination of another account than the role writing to
     * it would be written to across accounts, which Floci's data plane does not do yet. Empty when both hold.
     */
    static Optional<String> crossAccountRefusal(String accountId, String kind, String destinationArn,
                                                String writerRoleArn, String sourceRoleArn) {
        if (sourceRoleArn != null && !accountId.equals(accountOf(sourceRoleArn))) {
            return Optional.of("The role " + sourceRoleArn + " is not in account " + accountId
                    + ": a role can only be passed to a service of its own account.");
        }
        String writerAccount = writerRoleArn == null ? accountId : accountOf(writerRoleArn);
        if (writerAccount == null || !writerAccount.equals(accountOf(destinationArn))) {
            return Optional.of("The " + kind + " " + destinationArn + " is not in the account of the role "
                    + writerRoleArn + " the scraper writes as: Floci does not write to another account's " + kind
                    + " yet.");
        }
        return Optional.empty();
    }

    /**
     * Why a scraper cannot write to its workspace, created with the customer managed key {@code kmsKeyArn}, as the
     * roles its role configuration names, {@code sourceRoleArn} and {@code targetRoleArn}: the AMP user guide's
     * encryption page says "Workspaces created with customer managed keys cannot use AWS managed collectors for
     * ingestion", and its Amazon EKS page has a scraper for such a workspace created with "the --role-configuration
     * with both the source and target set to the same account". AWS does not say how it refuses another, so the
     * scraper fails with this reason, as for a workspace that does not exist; it names neither ARN, to stay whole
     * within a status reason's 256 characters. Empty for a workspace without such a key, or both roles named in one
     * account.
     */
    static Optional<String> customerKeyRefusal(String kmsKeyArn, String sourceRoleArn, String targetRoleArn) {
        Optional<String> sourceAccount = partitionedAccountOf(sourceRoleArn);
        boolean oneAccount = sourceAccount.isPresent() && sourceAccount.equals(partitionedAccountOf(targetRoleArn));
        if (kmsKeyArn == null || oneAccount) {
            return Optional.empty();
        }
        return Optional.of("Workspaces created with customer managed keys cannot use AWS managed collectors for"
                + " ingestion: give the scraper a role configuration with both the source and target set to the same"
                + " account.");
    }

    /**
     * Why the scraper cannot collect from the {@code kind} named {@code arn}: it is not in {@code accountId}, the
     * scraper's. The user guide's cross-account setups keep what a scraper collects from in its own account, with only
     * the workspace in another.
     */
    static Optional<String> otherAccount(String accountId, String kind, String arn) {
        if (!accountId.equals(accountOf(arn))) {
            return Optional.of("The " + kind + " " + arn + " is not in account " + accountId
                    + ": Floci collects only from the scraper's own account.");
        }
        return Optional.empty();
    }

    // The partition and account an ARN names, as one account ID is a different account in each partition.
    private static Optional<String> partitionedAccountOf(String arn) {
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            return Optional.of(parsed.partition() + ":" + parsed.accountId());
        } catch (IllegalArgumentException | NullPointerException ignored) {
            // No role named, or not an ARN: no account to be one with the other role's.
            return Optional.empty();
        }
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
     * Why the scraper may not act as its roles, as AMP takes them: the role it scrapes as, {@code sourceRoleArn}, has
     * to trust AMP's scraper principal for the scraper ({@link ServiceRoleAuthorizer}), and the role it writes as, when
     * its role configuration names one, has to let the role it scrapes as assume it with the request a scraper makes
     * for it ({@link IamAuthorizedActions#requestFor}), its trust and the scraping role's own policies deciding as
     * for any role a service has assume another ({@link RoleAssumptionAuthorizer}). Empty when IAM is not enforced,
     * or when both hold.
     */
    Optional<String> roleRefusal(String accountId, String region, Scraper scraper, String sourceRoleArn,
                                 String targetRoleArn) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        Optional<String> untrusted = serviceRoles.refusal(sourceRoleArn, accountId, ApsScraperService.SCRAPER_SERVICE,
                scraper.getArn(), List.of());
        if (untrusted.isPresent() || targetRoleArn == null) {
            return untrusted;
        }
        Optional<IamAuthorizedActions.ResourceRequest> request = IamAuthorizedActions.requestFor(scraper.getArn());
        if (request.isEmpty()) {
            return Optional.of("The role " + targetRoleArn + " cannot be assumed: no AWS guide gives the request a"
                    + " scraper makes for it.");
        }
        Map<String, List<String>> keys = new LinkedHashMap<>();
        request.get().keys().keySet().forEach(key -> keys.put(key, List.of(scraper.getArn())));
        return roleAssumptions.refusal(sourceRoleArn, request.get().action(), targetRoleArn, region, keys);
    }

    /**
     * Whether a collector of {@code scraper} may be issued its roles' next sessions, asked as each session after its
     * first is due: as the scraper takes a role again for each session, and the IAM user guide has a role's users
     * "reauthenticate and request new credentials" while "Temporary security credentials are valid until they
     * expire", the next one is decided as {@link #roleRefusal} decides a start, on the trusts as they are then.
     */
    private BooleanSupplier renewable(String accountId, String region, Scraper scraper, String sourceRoleArn,
                                      String targetRoleArn) {
        return () -> RequestScopes.callAs(accountId, region, () -> {
            Optional<String> refused = roleRefusal(accountId, region, scraper, sourceRoleArn, targetRoleArn);
            // Asked again at each refresh while refused, so not logged at info.
            refused.ifPresent(reason -> LOG.debugv("AMP scraper {0} is not issued its roles'' next sessions: {1}",
                    scraper.getScraperId(), reason));
            return refused.isEmpty();
        });
    }

    /** The role the scraper's role configuration names as {@code member}, or null for none. */
    static String configuredRole(Scraper scraper, String member) {
        return scraper.getRoleConfiguration() == null ? null
                : JSON.readTree(scraper.getRoleConfiguration()).path(member).asString(null);
    }

    /**
     * The role a collector acts as: {@code roleArn}, from the scraper's role configuration, or the scraper's own
     * service-linked role when it gives none. Package-private for tests that take its sessions.
     */
    static Role role(Scraper scraper, String roleArn, String use) {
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

    private String exporterName(String scraperId) {
        return containerName(scraperId) + EXPORTER_SUFFIX;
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
    record Role(String workload, String roleArn, String sessionName) {

        /**
         * The role's current session, a new one when there is none or it nears its end and {@code renewable} holds;
         * empty for no such role, or once its session ended unrenewed. The session is one of the role's own account,
         * which for the target role of a cross-account scraper is its destination's, not the scraper's.
         */
        Optional<SessionCredential> current(EcsTaskRoleCredentials sessions, BooleanSupplier renewable, Instant now) {
            return issue(sessions, renewable, now).flatMap(path -> sessions.resolveByPath(path, now));
        }

        /**
         * The container credentials endpoint's path to the role's session, the same across its rotations, each of which
         * the endpoint mints only while {@code renewable} holds.
         */
        Optional<String> issue(EcsTaskRoleCredentials sessions, BooleanSupplier renewable, Instant now) {
            return sessions.issue(workload, roleArn, accountOf(roleArn), sessionName, renewable, now);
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
        /** Whether its roles' next sessions may be issued ({@link #renewable}). */
        final BooleanSupplier renewable;
        /** Whether it writes to a CloudWatch dataset, as a {@link CloudWatchCollector}. */
        final boolean cloudWatch;
        /** The scraper's managed exporter, or null when it has none. */
        final ManagedExporter exporter;
        /** When the OpenSearch domain its exporter collects from was created, as the scraper resolved it. */
        final Instant openSearchDomainCreatedAt;
        /** What its link-local address on the container credentials endpoint's network is held under. */
        final String endpointOwner;
        /** The scraper's service-linked role, which its managed exporter reads what it collects from as. */
        final String serviceRoleArn;
        volatile String containerId;
        volatile Closeable logFollow;
        volatile Instant tokenMintedAt;
        volatile String writerKeyId;
        /** Whether a CloudWatch collector was handed its session as keys, the endpoint being out of its reach. */
        volatile boolean keysHanded;
        /** Its exporter's container, or null while it runs none. */
        volatile String exporterContainerId;
        /** How its exporter runs, or null while it runs none. */
        volatile ExporterRun exporterRun;
        /** The certificates its exporter answers its job alone with, or null while it runs none that does. */
        volatile ExporterTls exporterTls;

        Collector(String accountId, String region, String scraperId, String scraperArn, Cluster cluster, Role writer,
                  Role source, BooleanSupplier renewable, boolean cloudWatch, ManagedExporter exporter,
                  Instant openSearchDomainCreatedAt, String serviceRoleArn) {
            this.accountId = accountId;
            this.region = region;
            this.scraperId = scraperId;
            this.scraperArn = scraperArn;
            this.cluster = cluster;
            this.writer = writer;
            this.source = source;
            this.renewable = renewable;
            this.cloudWatch = cloudWatch;
            this.exporter = exporter;
            this.openSearchDomainCreatedAt = openSearchDomainCreatedAt;
            this.endpointOwner = scraperArn + "#collector#" + UUID.randomUUID();
            this.serviceRoleArn = serviceRoleArn;
        }
    }

    /**
     * How a collector's managed exporter runs: its image and arguments, the Kafka broker it reads, which the collector
     * names in its hosts file where Docker resolves no container names, or null, and the metrics the collector keeps,
     * by the label naming what the resource's policy allows and a regex of those values, which its configuration is
     * written with; none when nothing was decided. Equal while what it collects from runs where it did and the policy
     * lets it read the same.
     */
    record ExporterRun(String image, List<String> command, RedpandaManager.SiblingBroker broker,
                       Map<String, String> kept) {
    }

    /**
     * A collector's container Docker did not confirm removed, what to close once it is, its address's holder, and its
     * exporter's container when Docker did not confirm that one removed either.
     */
    private record Unremoved(String scraperId, String containerId, Closeable logFollow, String endpointOwner,
                             String exporterContainerId) {
    }

    /** No subnet of the scraper had an address to give the collector. */
    private static final class NoAddress extends IllegalStateException {
        NoAddress(List<String> subnetIds) {
            super("Insufficient IP address space: no subnet of " + subnetIds + " has an IP address available.");
        }
    }
}
