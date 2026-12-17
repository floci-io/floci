package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.ListVolumesResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.NotModifiedException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.LogConfig;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.StatisticNetworksConfig;
import com.github.dockerjava.api.model.Statistics;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.DnsClientVpcSource;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReconciler;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.DockerStatsNetworks;
import io.floci.aws.core.common.docker.DockerStatsSamples;
import io.floci.aws.core.common.docker.LaunchImage;
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecs.model.AwsVpcConfiguration;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerDependency;
import io.floci.aws.services.ecs.model.ContainerOverride;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.EfsVolumeConfiguration;
import io.floci.aws.services.ecs.model.FirelensConfiguration;
import io.floci.aws.services.ecs.model.KeyValuePair;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.LogConfiguration;
import io.floci.aws.services.ecs.model.ManagedAgent;
import io.floci.aws.services.ecs.model.MountPoint;
import io.floci.aws.services.ecs.model.NetworkBinding;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.PortMapping;
import io.floci.aws.services.ecs.model.Secret;
import io.floci.aws.services.ecs.model.ServiceConnectAlias;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.TaskNetworkInterface;
import io.floci.aws.services.ecs.model.TaskOverride;
import io.floci.aws.services.ecs.model.Volume;
import io.floci.aws.services.ecs.model.VolumeFrom;
import io.floci.aws.services.efs.EfsService;
import io.floci.aws.services.efs.EfsVolumeMount;
import io.floci.aws.services.efs.model.AccessPointDescription;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssm.model.Parameter;
import io.floci.core.docker.LabelAliases;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Manages Docker container lifecycle for ECS tasks.
 * Starts one Docker container per ContainerDefinition in a task and attaches logs to CloudWatch.
 */
@ApplicationScoped
public class EcsContainerManager implements DnsClientVpcSource {

    private static final Logger LOG = Logger.getLogger(EcsContainerManager.class);

    private static final String ATTACHMENT_DELETED = "DELETED";
    private static final String PRIVILEGED_SWITCH = " floci.services.ecs.allow-privileged-containers"
            + " (FLOCI_SERVICES_ECS_ALLOW_PRIVILEGED_CONTAINERS) to be enabled.";
    /** The label naming the Floci process that created a container, set by {@link #ownerLabels()}. */
    public static final String RUN_LABEL = ContainerStorageHelper.ECS_RUN_LABEL;

    /** EC2 error codes the task ENI path can raise, none of which RunTask declares. */
    private static final Set<String> EC2_NETWORK_LOOKUP_FAILURES =
            Set.of("InvalidSubnetID.NotFound", "InvalidGroup.NotFound", "InvalidSecurityGroupID.NotFound");
    /** How long a container waits for a dependency that has to COMPLETE, SUCCEED or get HEALTHY. */
    private static final int DEPENDENCY_WAIT_SECONDS = 60;
    private static final long DEPENDENCY_POLL_MILLIS = 200;
    /**
     * The baseline credential variables that must not reach a container being given task-role
     * credentials: the SDK would prefer them over the credential endpoint.
     */
    private static final List<String> BASELINE_CREDENTIAL_KEYS =
            List.of("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "AWS_SESSION_TOKEN");
    /** How long a killed container gets to register as exited before its code is read. */
    private static final int KILL_SETTLE_SECONDS = 5;
    /** How long a stats sample gets before the task metadata endpoint answers without one. */
    private static final int STATS_SAMPLE_SECONDS = 5;
    /**
     * Docker writes {@code 0001-01-01T00:00:00Z} for an event that has not happened. Anything at
     * or before the Unix epoch is that zero value rather than a time a container reached.
     */
    private static final Instant DOCKER_ZERO_TIMESTAMP = Instant.EPOCH;
    /** The {@code FLUENT_HOST} the ECS agent gives an {@code awsvpc} task, whose containers share one namespace. */
    private static final String FLUENT_AWSVPC_HOST = "127.0.0.1";

    private final Map<String, Map<DnsOwner, ClientVpc>> dnsOrigins = new ConcurrentHashMap<>();

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final LaunchedContainerAwsEnv awsEnv;
    private final SsmService ssmService;
    private final SecretsManagerService secretsManagerService;
    private final S3Service s3Service;
    private final EcrRegistryManager ecrRegistryManager;
    private final HostVolumePolicy hostVolumePolicy;
    private final Ec2Service ec2Service;
    private final SecurityGroupFirewallManager firewallManager;
    private final EcsTaskRoleCredentials taskRoleCredentials;
    private final EcsCredentialsProxy credentialsProxy;
    private final EcsTaskLinkLocalAddresses linkLocalAddresses;
    private final EfsService efsService;
    private final EcsServiceConnectProxy serviceConnectProxy;
    // Stamped as RUN_LABEL on every container this process creates, so a sweep can tell its own apart.
    private final String runId = UUID.randomUUID().toString();
    private final ContainerReconciler containerReconciler;
    private volatile boolean leftoverTaskVolumeListFailureReported;
    private final Set<String> leftoverTaskVolumeRemovalFailuresReported = ConcurrentHashMap.newKeySet();
    /** Metadata ids of containers whose task is still launching: their lookups wait for the launch, not 404. */
    private final Set<String> launchingMetadataIds = ConcurrentHashMap.newKeySet();

    public EcsContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               EmulatorConfig config,
                               RegionResolver regionResolver,
                               LaunchedContainerAwsEnv awsEnv,
                               SsmService ssmService,
                               SecretsManagerService secretsManagerService,
                               S3Service s3Service,
                               EcrRegistryManager ecrRegistryManager,
                               HostVolumePolicy hostVolumePolicy,
                               Ec2Service ec2Service,
                               SecurityGroupFirewallManager firewallManager,
                               EcsTaskRoleCredentials taskRoleCredentials,
                               EcsCredentialsProxy credentialsProxy,
                               EcsTaskLinkLocalAddresses linkLocalAddresses,
                               EfsService efsService) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, config, regionResolver,
                awsEnv, ssmService, secretsManagerService, s3Service, ecrRegistryManager, hostVolumePolicy,
                ec2Service, firewallManager, taskRoleCredentials, credentialsProxy, linkLocalAddresses, efsService,
                null);
    }

    @Inject
    public EcsContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               EmulatorConfig config,
                               RegionResolver regionResolver,
                               LaunchedContainerAwsEnv awsEnv,
                               SsmService ssmService,
                               SecretsManagerService secretsManagerService,
                               S3Service s3Service,
                               EcrRegistryManager ecrRegistryManager,
                               HostVolumePolicy hostVolumePolicy,
                               Ec2Service ec2Service,
                               SecurityGroupFirewallManager firewallManager,
                               EcsTaskRoleCredentials taskRoleCredentials,
                               EcsCredentialsProxy credentialsProxy,
                               EcsTaskLinkLocalAddresses linkLocalAddresses,
                               EfsService efsService,
                               EcsServiceConnectProxy serviceConnectProxy) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.containerDetector = containerDetector;
        this.config = config;
        this.regionResolver = regionResolver;
        this.awsEnv = awsEnv;
        this.ssmService = ssmService;
        this.secretsManagerService = secretsManagerService;
        this.s3Service = s3Service;
        this.hostVolumePolicy = hostVolumePolicy;
        this.ecrRegistryManager = ecrRegistryManager;
        this.ec2Service = ec2Service;
        this.firewallManager = firewallManager;
        this.taskRoleCredentials = taskRoleCredentials;
        this.credentialsProxy = credentialsProxy;
        this.linkLocalAddresses = linkLocalAddresses;
        this.efsService = efsService;
        this.serviceConnectProxy = serviceConnectProxy;
        this.containerReconciler = new ContainerReconciler(lifecycleManager, LOG);
    }

    public EcsContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               EmulatorConfig config,
                               RegionResolver regionResolver,
                               LaunchedContainerAwsEnv awsEnv,
                               SsmService ssmService,
                               SecretsManagerService secretsManagerService,
                               S3Service s3Service,
                               EcrRegistryManager ecrRegistryManager,
                               HostVolumePolicy hostVolumePolicy,
                               Ec2Service ec2Service,
                               SecurityGroupFirewallManager firewallManager,
                               EcsTaskRoleCredentials taskRoleCredentials,
                               EcsCredentialsProxy credentialsProxy,
                               EcsTaskLinkLocalAddresses linkLocalAddresses) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, config, regionResolver,
                awsEnv, ssmService, secretsManagerService, s3Service, ecrRegistryManager, hostVolumePolicy,
                ec2Service, firewallManager, taskRoleCredentials, credentialsProxy, linkLocalAddresses, null);
    }

    public EcsContainerManager(ContainerBuilder containerBuilder,
                               ContainerLifecycleManager lifecycleManager,
                               ContainerLogStreamer logStreamer,
                               ContainerDetector containerDetector,
                               EmulatorConfig config,
                               RegionResolver regionResolver,
                               LaunchedContainerAwsEnv awsEnv,
                               SsmService ssmService,
                               SecretsManagerService secretsManagerService,
                               S3Service s3Service,
                               EcrRegistryManager ecrRegistryManager,
                               HostVolumePolicy hostVolumePolicy) {
        // The dependencies a caller can leave out: EC2 and the firewall for tasks that never use
        // an ENI or a security group, and the three credential collaborators for a Floci that
        // does not vend task-role credentials. Every call site that needs them uses the
        // constructor above; the code paths that touch them all check first.
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector, config, regionResolver,
                awsEnv, ssmService, secretsManagerService, s3Service, ecrRegistryManager, hostVolumePolicy,
                null, null, null, null, null);
    }

    /**
     * Starts Docker containers for all container definitions in a task.
     * Updates the task's container list in-place with runtime network bindings and docker IDs.
     */
    public EcsTaskHandle startTask(EcsTask task, TaskDefinition taskDef,
                                   List<ContainerOverride> containerOverrides, String region) {
        return startTask(task, taskDef, containerOverrides, region, RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    public EcsTaskHandle startTask(EcsTask task, TaskDefinition taskDef,
                                   List<ContainerOverride> containerOverrides, String region, ClientVpc hostVpc) {
        return startTask(task, taskDef, containerOverrides, region, RetryingTarCopier.DEFAULT_BACKOFF_MS, hostVpc);
    }

    EcsTaskHandle startTask(EcsTask task, TaskDefinition taskDef,
                            List<ContainerOverride> containerOverrides, String region, long firelensBackoffMillis) {
        return startTask(task, taskDef, containerOverrides, region, firelensBackoffMillis, null);
    }

    /**
     * Refuses a task definition whose containers run privileged or add a capability beyond the
     * unprivileged set, unless the operator has set {@code floci.services.ecs.allow-privileged-containers}.
     * RunTask and StartTask call it before any task exists, so the caller gets the error; the launch
     * calls it again before it starts a container.
     */
    public void refusePrivilegedUnlessAllowed(TaskDefinition taskDef) {
        if (config.services().ecs().allowPrivilegedContainers() || taskDef.getContainerDefinitions() == null) {
            return;
        }
        for (ContainerDefinition def : taskDef.getContainerDefinitions()) {
            if (Boolean.TRUE.equals(def.getPrivileged())) {
                throw new AwsException("ClientException", "Privileged containers require" + PRIVILEGED_SWITCH, 400);
            }
        }
        for (ContainerDefinition def : taskDef.getContainerDefinitions()) {
            List<String> capabilities = EcsLinuxParameters.privilegedCapabilities(def);
            if (!capabilities.isEmpty()) {
                throw new AwsException("ClientException", "Adding the Linux capabilities " + capabilities
                        + " to container " + def.getName() + " requires" + PRIVILEGED_SWITCH, 400);
            }
        }
    }

    private EcsTaskHandle startTask(EcsTask task, TaskDefinition taskDef,
                                   List<ContainerOverride> containerOverrides, String region, long firelensBackoffMillis,
                                   ClientVpc hostVpc) {
        Map<String, String> metadataIdsByContainer = new LinkedHashMap<>();
        try {
            return launchTask(task, taskDef, containerOverrides, region, firelensBackoffMillis, hostVpc,
                    metadataIdsByContainer);
        } finally {
            launchingMetadataIds.removeAll(metadataIdsByContainer.values());
        }
    }

    private EcsTaskHandle launchTask(EcsTask task, TaskDefinition taskDef,
                                   List<ContainerOverride> containerOverrides, String region, long firelensBackoffMillis,
                                   ClientVpc hostVpc, Map<String, String> metadataIdsByContainer) {
        refusePrivilegedUnlessAllowed(taskDef);
        String taskId = extractTaskId(task.getTaskArn());

        Map<String, String> containerIds = new LinkedHashMap<>();
        Map<String, Closeable> logStreamsByContainerId = new LinkedHashMap<>();
        List<Container> runtimeContainers = new ArrayList<>();
        ContainerDefinition firelensRouter = findFirelensRouter(taskDef.getContainerDefinitions());
        Map<String, Map<String, String>> firelensLogOptions =
                awsFirelensLogOptions(taskDef.getContainerDefinitions());
        if (!firelensLogOptions.isEmpty() && firelensRouter == null) {
            throw new AwsException("ClientException",
                    "awsfirelens log driver requires a firelensConfiguration container", 400);
        }
        List<String> firelensSecretEnv = addFirelensSecretOptions(
                firelensLogOptions, taskDef.getContainerDefinitions(), isFluentdRouter(firelensRouter), region);

        List<ContainerDefinition> launchOrder = orderForDependencies(
                launchOrder(taskDef.getContainerDefinitions(), firelensRouter), firelensRouter);
        refuseBridgeAppBeforeRouter(taskDef, launchOrder, firelensRouter);
        String platform = taskDef.getRuntimePlatform() != null
                ? taskDef.getRuntimePlatform().dockerPlatform()
                : null;

        // Task-level volumes consumed by per-container mountPoints: host volumes map their
        // name -> absolute host source path; efsVolumeConfiguration volumes map their
        // name -> EFS configuration (materialised below as a shared local Docker volume).
        Map<String, String> volumeSourcePaths = new LinkedHashMap<>();
        Map<String, EfsVolumeConfiguration> efsVolumes = new LinkedHashMap<>();
        Map<String, String> ephemeralVolumes = new LinkedHashMap<>();
        Set<String> taskVolumeNames = new LinkedHashSet<>();
        if (taskDef.getVolumes() != null) {
            for (Volume v : taskDef.getVolumes()) {
                if (v.name() == null) {
                    continue;
                }
                if (v.hostSourcePath() != null && !v.hostSourcePath().isBlank()) {
                    volumeSourcePaths.put(v.name(), v.hostSourcePath());
                } else if (v.efs() != null) {
                    efsVolumes.put(v.name(), v.efs());
                } else if (isEphemeralVolume(v)) {
                    ephemeralVolumes.put(v.name(), taskVolumeName(task, v));
                }
            }
        }

        Map<String, ContainerOverride> overridesByName = overridesByName(containerOverrides);
        // Resolved before any environment is built: whether the task gets role credentials decides
        // whether its containers may also carry Floci's baseline static credentials, which would
        // otherwise win over the role in the SDK credential chain.
        TaskRoleCredentialEndpoint taskRoleEndpoint = prepareTaskRoleCredentials(task, taskDef);
        Map<ContainerDefinition, List<String>> envVarsByContainer = new LinkedHashMap<>();
        // Resolved before any container is created, so a registry-startup failure can't leak one already started.
        Map<ContainerDefinition, String> imagesByContainer = new LinkedHashMap<>();
        Map<String, String> imageDigestsByContainer = new LinkedHashMap<>();
        // The task metadata id has to exist before the container does: its own environment carries
        // the URI, so it cannot be derived from the Docker id the daemon hands back afterwards.
        String firelensVolumeName = null;
        String firelensSocketAddress = null;
        String firelensConfig = null;
        String firelensExternalConfig = null;
        try {
            for (ContainerDefinition def : launchOrder) {
                String metadataId = UUID.randomUUID().toString().replace("-", "");
                metadataIdsByContainer.put(def.getName(), metadataId);
                launchingMetadataIds.add(metadataId);
                envVarsByContainer.put(def, buildEnvVars(def, overridesByName.get(def.getName()), region,
                        task.getLaunchType(), metadataId, taskRoleEndpoint.vending()));
                imagesByContainer.put(def,
                        containerBuilder.resolveImage(ecrRegistryManager.rewriteImageUri(def.getImage())));
            }
            if (firelensRouter != null) {
                envVarsByContainer.get(firelensRouter).addAll(firelensSecretEnv);
            }
            // Pulled for every container before any is created, as the ECS agent does, so a tag
            // moved in its registry since the last launch is what this task runs. Each container is
            // created from the image id its pull resolved to, so a concurrent launch that moves the
            // tag again cannot swap the image under this task's reported digest.
            for (ContainerDefinition def : launchOrder) {
                LaunchImage launchImage = lifecycleManager.resolveImageForLaunch(imagesByContainer.get(def),
                        config.services().ecs().imagePullBehavior(), platform);
                imagesByContainer.put(def, launchImage.imageId());
                if (launchImage.manifestDigest() != null) {
                    imageDigestsByContainer.put(def.getName(), launchImage.manifestDigest());
                }
            }

            if (firelensRouter != null) {
                firelensConfig = firelensConfig(task, taskDef, firelensRouter, firelensLogOptions);
                firelensExternalConfig = s3ExternalConfig(firelensRouter);
                firelensVolumeName = firelensVolumeName(config, task.getTaskArn());
                Map<String, String> labels = new LinkedHashMap<>(ownerLabels());
                labels.put(ContainerStorageHelper.SERVICE_LABEL, "ecs");
                lifecycleManager.ensureVolume(firelensVolumeName, labels);
                firelensSocketAddress = unixSocketAddress(firelensVolumeName);
            }
        } catch (RuntimeException e) {
            // Anything here can throw before a single container exists: an unresolvable secret,
            // a registry that will not start, a FireLens config that will not render. The
            // credentials are already issued by now and the caller only marks the task STOPPED,
            // so without this they would stay valid with nothing behind them until they expire.
            revokeTaskRoleCredentials(task.getTaskArn());
            releaseTaskLinkLocalAddresses(task.getTaskArn());
            if (firelensVolumeName != null) {
                EcsTaskHandle partial = new EcsTaskHandle(task.getTaskArn(), Map.of(), Map.of(),
                        firelensVolumeName, null, region);
                removeTaskVolumes(partial);
                if (partial.hasTaskVolumes()) {
                    throw new EcsTaskLaunchException(e, partial);
                }
            }
            throw e;
        }

        Map<String, Integer> stopTimeouts = new LinkedHashMap<>();
        for (ContainerDefinition def : taskDef.getContainerDefinitions()) {
            if (def.getStopTimeout() != null) {
                stopTimeouts.put(def.getName(), def.getStopTimeout());
            }
        }

        String fluentHost = null;
        String networkModeName = taskDef.getNetworkMode() != null
                ? taskDef.getNetworkMode().name()
                : NetworkMode.bridge.name();
        PreparedNetwork protectedNetwork = null;
        SecurityGroupFirewallManager.Namespace sharedNamespace = null;
        SecurityGroupFirewallManager.Namespace namespace = null;
        // The ENI a namespace helper is built around, which is how teardown finds the helper again.
        String namespaceEniId = null;
        // A bridge task's Service Connect proxy: its helper, its aliases' addresses and its listeners' ports.
        SecurityGroupFirewallManager.Namespace bridgeProxy = null;
        List<ServiceConnectAlias> bridgeAliases = List.of();
        List<Integer> bridgeListenerPorts = List.of();

        try {
            // Either helper is started inside the launch cleanup, with the ENI id set before it starts, so
            // a helper a failed start left behind is removed before the link-local address it holds is freed.
            if (protectsTaskNetwork(taskDef)) {
                namespaceEniId = task.getNetworkInterfaceId();
                protectedNetwork = prepareNetwork(task, taskDef, region, taskId, taskRoleEndpoint);
                namespaceEniId = protectedNetwork.eni().getNetworkInterfaceId();
                namespace = protectedNetwork.namespace();
            } else if (sharesTaskNetwork(task, taskDef)) {
                namespaceEniId = task.getNetworkInterfaceId();
                sharedNamespace = prepareSharedNetwork(task, taskDef, region, taskId, taskRoleEndpoint);
                namespace = sharedNamespace;
            }
            ClientVpc dnsVpc = taskDef.getNetworkMode() == NetworkMode.awsvpc
                    ? taskDnsVpc(task, region) : taskHostVpc(task, taskDef, region, hostVpc);
            if (namespace != null && dnsVpc != null) {
                DnsOwner namespaceOwner = new DnsOwner(task.getTaskArn(), namespace.helperId());
                registerDnsAddress(namespaceOwner, dnsVpc, namespace.transportAddress());
                registerDnsAddress(namespaceOwner, dnsVpc, namespace.transportIpv6Address());
                registerContainerDnsAddresses(task.getTaskArn(), dnsVpc, namespace.helperId());
            }
            if (namespace != null && routesServiceConnect(task) && !task.getServiceConnectAliases().isEmpty()) {
                // Listening before any container starts, as ECS's proxy is, so the task's first connection finds it.
                serviceConnectProxy.start(task.getTaskArn(), namespace.helperId(), task.getServiceConnectAliases(),
                        mappedPorts(taskDef));
            }
            if (namespace == null && routesBridgeServiceConnect(task, taskDef)) {
                // Its own helper on the task's network, as ECS gives the Service Connect container a pause container
                // of its own in a bridge task, listening before any container starts.
                bridgeAliases = EcsServiceConnectProxy.bridgeAliases(task.getServiceConnectAliases());
                bridgeProxy = firewallManager.createSharedNamespace("ecs", taskId, regionResolver.getAccountId(),
                        region, config.services().ecs().dockerNetwork(), Map.of(), Map.of(RUN_LABEL, runId),
                        hostPortBindAddress(), List.of(), List.of());
                bridgeListenerPorts = serviceConnectProxy.startBridge(task.getTaskArn(), bridgeProxy.helperId(),
                        bridgeProxy.transportAddress(), bridgeAliases);
            }
            if (firelensRouter != null && namespace != null) {
                // Known before the router starts, so a container started ahead of it gets it too.
                fluentHost = FLUENT_AWSVPC_HOST;
            }
            for (ContainerDefinition def : launchOrder) {
                awaitDependencies(def, containerIds);
                String containerName = taskContainerName(taskId, def.getName());

                // RunTask containerOverrides matched by container name: command replaces
                // the task-def command; environment is merged over the task-def environment.
                ContainerOverride override = overridesByName.get(def.getName());

                List<String> env = new ArrayList<>(envVarsByContainer.get(def));
                if (fluentHost != null && def != firelensRouter
                        && FirelensConfigGenerator.addsTcpForward(networkModeName)) {
                    env.add("FLUENT_HOST=" + fluentHost);
                    env.add("FLUENT_PORT=" + FirelensConfigGenerator.FORWARD_PORT);
                }
                // Every container in the task is pointed at the same relative URI, the way real
                // ECS vends one credential path per task rather than per container.
                if (taskRoleEndpoint.vending()) {
                    env.add("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI=" + taskRoleEndpoint.relativeUri());
                }

                // Build container spec
                ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(imagesByContainer.get(def))
                        .withName(containerName)
                        .withEnv(env)
                        .withDockerNetwork(config.services().ecs().dockerNetwork())
                        // Resolve Floci's endpoint from inside the task container the same way Lambda
                        // containers do: host.docker.internal on Linux, plus Floci's embedded DNS so the
                        // reachable AWS_ENDPOINT_URL hostname resolves to Floci instead of the container's
                        // own loopback.
                        .withHostDockerInternalOnLinux()
                        .withEmbeddedDns()
                        .withJavaTrustStore()
                        .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                                "ecs", taskId, regionResolver.getAccountId(), region))
                        .withLabels(ownerLabels());
                if (namespace != null) {
                    specBuilder.withNetworkMode("container:" + namespace.helperId());
                }
                if (protectedNetwork != null) {
                    specBuilder.withLabels(Map.of(ContainerStorageHelper.SECURITY_GROUP_WORKLOAD_LABEL, "true"));
                }
                // Each container of a bridge task has its own hosts file, as each ECS pause container does.
                for (ServiceConnectAlias alias : bridgeProxy == null ? List.<ServiceConnectAlias>of() : bridgeAliases) {
                    specBuilder.withExtraHost(alias.dnsName(), alias.address());
                }
                // Its own address in the credential endpoint's range, so this container has a
                // connected route to 169.254.170.2 at all. One per container, not per task: each
                // has its own network namespace and so its own routing table. A task sharing one
                // namespace, protected or not, has one address, which its helper holds.
                if (taskRoleEndpoint.vending() && namespace == null) {
                    specBuilder.withLinkLocalIp(
                            linkLocalAddresses.allocate(taskRoleEndpoint.network(), task.getTaskArn()));
                }

                boolean awsFirelens = isAwsFirelens(def);
                if (awsFirelens) {
                    specBuilder.withLogConfig(awsFirelensLogConfig(def, taskId, firelensSocketAddress));
                } else {
                    specBuilder.withLogRotation();
                }

                if (def == firelensRouter && firelensVolumeName != null) {
                    specBuilder.withNamedVolume(firelensVolumeName, "/var/run");
                }

                // Resource limits. A container-level memory is its own hard limit; without one the
                // container is capped at the task's memory, which is what a Fargate task gets
                // (the whole task shares one allocation). The task's cpu becomes a quota and a
                // container-level cpu becomes its share of that quota, as on ECS.
                if (def.getMemory() != null) {
                    specBuilder.withMemoryMb(def.getMemory());
                } else {
                    Integer taskMemoryMb = parseTaskMemoryMb(task.getMemory());
                    if (taskMemoryMb != null) {
                        specBuilder.withMemoryMb(taskMemoryMb);
                    }
                }
                Integer taskCpuUnits = parseTaskCpuUnits(task.getCpu());
                if (taskCpuUnits != null) {
                    specBuilder.withCpuUnits(taskCpuUnits);
                }
                if (def.getCpu() != null && def.getCpu() > 0) {
                    specBuilder.withCpuShares(def.getCpu());
                }
                if (def.getUser() != null) {
                    specBuilder.withUser(def.getUser());
                }
                if (def.getWorkingDirectory() != null) {
                    specBuilder.withWorkingDir(def.getWorkingDirectory());
                }
                specBuilder.withHealthCheck(EcsHealthCheck.toDocker(def.getHealthCheck()));
                if (Boolean.TRUE.equals(def.getReadonlyRootFilesystem())) {
                    specBuilder.withReadonlyRootfs();
                    taskVolumeNames.add(ContainerLifecycleManager.trustVolumeName(containerName));
                }
                if (Boolean.TRUE.equals(def.getPrivileged())) {
                    specBuilder.withPrivileged(true);
                }
                // Checked at registration too; again here, as for a host volume, for a definition
                // persisted before the policy covered devices.
                checkDeviceHostPaths(def);
                EcsLinuxParameters.apply(specBuilder, def,
                        def.getMemory() != null ? def.getMemory() : parseTaskMemoryMb(task.getMemory()));
                EcsUlimits.apply(specBuilder, def);

                // Stable publishing serves existing host clients; dynamic publishing lets
                // tasks sharing an awsvpc container port coexist on the Docker host.
                if (namespace == null && def.getPortMappings() != null) {
                    boolean awsvpc = taskDef.getNetworkMode() == NetworkMode.awsvpc;
                    boolean publishAwsvpcPorts = awsvpc && config.services().ecs().publishAwsvpcPortsToHost();
                    boolean publishToHost = !containerDetector.isRunningInContainer()
                            || publishAwsvpcPorts;
                    for (PortMapping pm : def.getPortMappings()) {
                        int hostPort = publishedHostPort(pm, taskDef.getNetworkMode(), publishAwsvpcPorts,
                                config.services().ecs().dynamicAwsvpcHostPorts());
                        if (awsvpc && publishToHost) {
                            specBuilder.withPortBinding(pm.containerPort(), hostPort, hostPortBindAddress());
                        } else if (hostPort > 0) {
                            specBuilder.withPortBinding(pm.containerPort(), hostPort);
                        } else if (publishToHost) {
                            specBuilder.withDynamicPort(pm.containerPort());
                        } else {
                            specBuilder.withExposedPort(pm.containerPort());
                        }
                    }
                }

                // Add command and entrypoint if specified. An override command (from
                // RunTask containerOverrides) takes precedence over the task-def command.
                List<String> effectiveCommand =
                        (override != null && override.getCommand() != null && !override.getCommand().isEmpty())
                                ? override.getCommand()
                                : def.getCommand();
                if (effectiveCommand != null && !effectiveCommand.isEmpty()) {
                    specBuilder.withCmd(effectiveCommand);
                }
                if (def.getEntryPoint() != null && !def.getEntryPoint().isEmpty()) {
                    specBuilder.withEntrypoint(def.getEntryPoint());
                }

                // Bind-mount task-level volumes referenced by this container's mountPoints.
                // The host source path resolves on the Docker daemon (sibling-container launch),
                // so it must be an absolute host path. Unresolved volume references are skipped.
                if (def.getMountPoints() != null) {
                    for (MountPoint mp : def.getMountPoints()) {
                        if (mp.containerPath() == null) {
                            continue;
                        }
                        String sourcePath = volumeSourcePaths.get(mp.sourceVolume());
                        EfsVolumeConfiguration efs = efsVolumes.get(mp.sourceVolume());
                        String ephemeralVolume = ephemeralVolumes.get(mp.sourceVolume());
                        if (sourcePath != null) {
                            // Host volume: bind-mount an absolute path on the Docker host. Re-validate
                            // here (not just at RegisterTaskDefinition time): this narrows the window
                            // between validation and mount for a symlink swapped in afterward, and
                            // also covers task definitions persisted before this policy existed. A
                            // rejection is not swallowed, it propagates out of startTask and is
                            // surfaced by EcsService as the task's stoppedReason.
                            hostVolumePolicy.validate(sourcePath);
                            if (Boolean.TRUE.equals(mp.readOnly())) {
                                specBuilder.withReadOnlyBind(sourcePath, mp.containerPath());
                            } else {
                                specBuilder.withBind(sourcePath, mp.containerPath());
                            }
                        } else if (efs != null) {
                            mountEfsVolume(specBuilder, efs, mp, region);
                        } else if (ephemeralVolume != null) {
                            if (taskVolumeNames.add(ephemeralVolume)) {
                                Map<String, String> labels = new LinkedHashMap<>(ownerLabels());
                                labels.put(ContainerStorageHelper.SERVICE_LABEL, "ecs");
                                lifecycleManager.ensureVolume(ephemeralVolume, labels);
                            }
                            specBuilder.withNamedVolume(ephemeralVolume, mp.containerPath(),
                                    Boolean.TRUE.equals(mp.readOnly()));
                        } else {
                            LOG.warnv("Skipping mountPoint with unresolved volume {0} on container {1}",
                                    mp.sourceVolume(), def.getName());
                        }
                    }
                }

                if (def.getVolumesFrom() != null) {
                    for (VolumeFrom volumeFrom : def.getVolumesFrom()) {
                        String sourceContainerId = containerIds.get(volumeFrom.sourceContainer());
                        if (sourceContainerId == null) {
                            throw new IllegalStateException("ECS volumesFrom source container "
                                    + volumeFrom.sourceContainer() + " has not started");
                        }
                        specBuilder.withVolumesFrom(sourceContainerId,
                                Boolean.TRUE.equals(volumeFrom.readOnly()));
                    }
                }

                ContainerSpec spec = specBuilder.build();

                String dockerId;
                if (def == firelensRouter) {
                    dockerId = lifecycleManager.create(spec, platform);
                    containerIds.put(def.getName(), dockerId);
                    copyFirelensConfig(dockerId, firelensConfig, isFluentdRouter(firelensRouter),
                            firelensExternalConfig, firelensBackoffMillis);
                    lifecycleManager.startCreated(dockerId, spec);
                    // The ECS agent's FLUENT_HOST for awsvpc, where every container shares the task's
                    // namespace; a router joined to a helper has no address of its own to inspect.
                    fluentHost = namespace != null ? FLUENT_AWSVPC_HOST : inspectContainerIp(dockerId);
                } else {
                    ContainerInfo info = lifecycleManager.createAndStartEphemeral(spec, platform);
                    dockerId = info.containerId();
                    containerIds.put(def.getName(), dockerId);
                }
                if (namespace == null && dnsVpc != null) {
                    registerContainerDnsAddresses(task.getTaskArn(), dnsVpc, dockerId);
                }
                if (bridgeProxy != null) {
                    redirectBridgeContainer(task.getTaskArn(), def.getName(), dockerId, bridgeProxy, bridgeAliases,
                            bridgeListenerPorts);
                }

                LOG.infov("Created ECS container {0} for task {1} container {2}", dockerId, taskId, def.getName());

                // Resolve network bindings for ECS-specific model
                List<NetworkBinding> networkBindings = resolveNetworkBindings(
                        namespace == null ? dockerId : namespace.helperId(), def);

                // Build ECS container model
                Container container = buildContainer(task.getTaskArn(), def, dockerId, networkBindings, region,
                        metadataIdsByContainer.get(def.getName()));
                container.setImageDigest(imageDigestsByContainer.get(def.getName()));
                runtimeContainers.add(container);
                publishBuiltContainers(task, runtimeContainers);

                // awsfirelens containers are shipped to Fluent Bit by Docker; don't also scrape json-file.
                // Only awslogs containers go to CloudWatch Logs; the others stay on the console.
                if (!awsFirelens) {
                    String logPrefix = "ecs:" + taskDef.getFamily() + ":" + def.getName();
                    AwsLogsDestination awsLogs = awsLogsDestination(def, taskId, dockerId, region);
                    // The lines are forwarded from Docker's log threads, which have no request context,
                    // so name the task's account explicitly, as the other container-backed services do.
                    Closeable logHandle = awsLogs == null
                            ? logStreamer.attachConsoleOnly(dockerId, logPrefix)
                            : logStreamer.attachForAccount(
                                    AwsArnUtils.accountOrDefault(task.getTaskArn(), regionResolver.getAccountId()),
                                    dockerId, awsLogs.group(), awsLogs.stream(), awsLogs.region(), logPrefix);
                    if (logHandle != null) {
                        logStreamsByContainerId.put(dockerId, logHandle);
                    }
                }
            }
            // Inside the launch cleanup: a failed attachment leaves containers and a helper to remove.
            if (task.getNetworkInterfaceId() != null && protectedNetwork == null) {
                joinTaskVpcNetwork(task, taskDef, containerIds,
                        sharedNamespace == null ? null : sharedNamespace.helperId(), region);
                if (dnsVpc != null) {
                    if (sharedNamespace != null) {
                        registerContainerDnsAddresses(task.getTaskArn(), dnsVpc, sharedNamespace.helperId());
                    } else {
                        for (String dockerId : containerIds.values()) {
                            registerContainerDnsAddresses(task.getTaskArn(), dnsVpc, dockerId);
                        }
                    }
                }
            }
        } catch (Exception e) {
            EcsTaskHandle partial = new EcsTaskHandle(task.getTaskArn(), containerIds, logStreamsByContainerId,
                    firelensVolumeName, namespaceEniId, region, stopTimeouts, taskVolumeNames);
            partial.recordServiceConnectHelper(routesBridgeServiceConnect(task, taskDef));
            cleanupStoppedTask(partial);
            if (protectedNetwork != null) {
                releaseTaskNetwork(task, region);
            }
            if (!partial.allContainersRemoved() || partial.hasTaskVolumes() || partial.hasOpenLogStreams()
                    || partial.isNamespaceHelperPending()) {
                throw new EcsTaskLaunchException(e, partial);
            }
            throw e;
        }

        Map<String, Container> runtimeContainersByName = new LinkedHashMap<>();
        for (Container container : runtimeContainers) {
            runtimeContainersByName.put(container.getName(), container);
        }
        List<Container> containersInDefinitionOrder = new ArrayList<>();
        for (ContainerDefinition definition : taskDef.getContainerDefinitions()) {
            Container container = runtimeContainersByName.get(definition.getName());
            if (container != null) {
                containersInDefinitionOrder.add(container);
            }
        }
        // An awsvpc task's containers share the task ENI, and each reports it.
        if (task.getNetworkInterfaceId() != null) {
            List<TaskNetworkInterface> taskInterfaces = List.of(new TaskNetworkInterface(
                    task.getAttachmentId(), task.getPrivateIpAddress(), null));
            containersInDefinitionOrder.forEach(container -> container.setNetworkInterfaces(taskInterfaces));
        }
        // ECS Exec is gated on the agent reporting RUNNING, which a client checks before it tries
        // to open a session.
        if (task.isEnableExecuteCommand()) {
            List<ManagedAgent> agents = List.of(ManagedAgent.executeCommandAgent(Instant.now()));
            containersInDefinitionOrder.forEach(container -> container.setManagedAgents(agents));
        }
        task.setContainers(containersInDefinitionOrder);

        EcsTaskHandle handle = new EcsTaskHandle(task.getTaskArn(), containerIds, logStreamsByContainerId,
                firelensVolumeName, namespaceEniId, region, stopTimeouts, taskVolumeNames);
        handle.recordServiceConnectHelper(bridgeProxy != null);
        return handle;
    }

    private String taskContainerName(String taskId, String name) {
        return ContainerStorageHelper.dockerName(config, "ecs-" + taskId + "-" + name);
    }

    private String taskVolumeName(EcsTask task, Volume volume) {
        return ContainerStorageHelper.dockerName(config,
                "ecs-task-volume-" + Digests.sha256Hex(task.getTaskArn() + "|" + volume.name()));
    }

    /** Reconstructs only task-owned volumes referenced by a container, without creating them. */
    public Set<String> taskVolumeNames(EcsTask task, TaskDefinition definition) {
        Set<String> referenced = new HashSet<>();
        Set<String> names = new LinkedHashSet<>();
        for (ContainerDefinition container : definition.getContainerDefinitions()) {
            if (Boolean.TRUE.equals(container.getReadonlyRootFilesystem())) {
                names.add(ContainerLifecycleManager.trustVolumeName(taskContainerName(extractTaskId(task.getTaskArn()),
                        container.getName())));
            }
            if (container.getMountPoints() != null) {
                container.getMountPoints().forEach(mount -> referenced.add(mount.sourceVolume()));
            }
        }
        if (definition.getVolumes() != null) {
            for (Volume volume : definition.getVolumes()) {
                if (referenced.contains(volume.name()) && isEphemeralVolume(volume)) {
                    names.add(taskVolumeName(task, volume));
                }
            }
        }
        return names;
    }

    private static boolean isEphemeralVolume(Volume volume) {
        Map<String, Object> properties = volume.unparsed();
        return (volume.hostSourcePath() == null || volume.hostSourcePath().isBlank()) && volume.efs() == null
                && (properties == null || (properties.get("efsVolumeConfiguration") == null
                && properties.get("dockerVolumeConfiguration") == null
                && properties.get("fsxWindowsFileServerVolumeConfiguration") == null
                && properties.get("s3filesVolumeConfiguration") == null
                && !Boolean.TRUE.equals(properties.get("configuredAtLaunch"))));
    }

    /** A task-level {@code memory} is MiB as a plain number, or a {@code "1GB"}-style string. */
    private static Integer parseTaskMemoryMb(String memory) {
        if (memory == null || memory.isBlank()) {
            return null;
        }
        String trimmed = memory.trim().toUpperCase();
        try {
            if (trimmed.endsWith("GB")) {
                return (int) Math.round(Double.parseDouble(trimmed.substring(0, trimmed.length() - 2).trim()) * 1024);
            }
            return Integer.parseInt(trimmed.replaceAll("(?i)mib|mb", "").trim());
        } catch (NumberFormatException e) {
            LOG.debugv("Ignoring unparseable task memory {0}", memory);
            return null;
        }
    }

    /** A task-level {@code cpu} is CPU units as a plain number, or a {@code "0.5vCPU"}-style string. */
    private static Integer parseTaskCpuUnits(String cpu) {
        if (cpu == null || cpu.isBlank()) {
            return null;
        }
        String trimmed = cpu.trim().toUpperCase();
        try {
            if (trimmed.endsWith("VCPU")) {
                return (int) Math.round(
                        Double.parseDouble(trimmed.substring(0, trimmed.length() - 4).trim()) * 1024);
            }
            return Integer.parseInt(trimmed);
        } catch (NumberFormatException e) {
            LOG.debugv("Ignoring unparseable task cpu {0}", cpu);
            return null;
        }
    }

    /**
     * Holds a container's start until the containers it declared a {@code dependsOn} on have
     * reached the state it asked for. {@code START} is satisfied by the launch order alone;
     * {@code COMPLETE} and {@code SUCCESS} wait for the dependency to exit (and {@code SUCCESS}
     * additionally requires it to have exited cleanly); {@code HEALTHY} waits for its health check
     * to pass.
     *
     * <p>The wait is bounded by the dependent container's {@code startTimeout}, defaulting to
     * {@value #DEPENDENCY_WAIT_SECONDS} seconds rather than AWS's longer agent default, because
     * the service scheduler starts a service's tasks on its own thread, which a long wait holds up.
     * A dependency that does not get there in time fails the task.
     */
    private void awaitDependencies(ContainerDefinition definition, Map<String, String> startedContainerIds) {
        if (definition.getDependsOn() == null || definition.getDependsOn().isEmpty()) {
            return;
        }
        long timeoutSeconds = definition.getStartTimeout() != null
                ? definition.getStartTimeout() : DEPENDENCY_WAIT_SECONDS;
        for (ContainerDependency dependency : definition.getDependsOn()) {
            String condition = dependency.condition();
            if (ContainerDependency.START.equals(condition)) {
                continue;
            }
            String dockerId = startedContainerIds.get(dependency.containerName());
            if (dockerId == null) {
                continue;
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
            while (!dependencySatisfied(dockerId, condition)) {
                if (System.nanoTime() > deadline) {
                    throw new AwsException("ClientException",
                            "Container '" + definition.getName() + "' did not start because container '"
                                    + dependency.containerName() + "' did not reach " + condition
                                    + " within " + timeoutSeconds + " seconds.", 400);
                }
                try {
                    TimeUnit.MILLISECONDS.sleep(DEPENDENCY_POLL_MILLIS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting for ECS container dependency "
                            + dependency.containerName(), e);
                }
            }
        }
    }

    private boolean dependencySatisfied(String dockerId, String condition) {
        if (ContainerDependency.HEALTHY.equals(condition)) {
            return "healthy".equals(inspectHealthStatus(dockerId));
        }
        Integer exitCode = getExitCodeIfStopped(dockerId);
        if (exitCode == null) {
            return false;
        }
        if (ContainerDependency.SUCCESS.equals(condition) && exitCode != 0) {
            throw new AwsException("ClientException",
                    "A dependency container exited with code " + exitCode
                            + ", so the containers depending on its SUCCESS were not started.", 400);
        }
        return true;
    }

    /**
     * A container's health in ECS's vocabulary: {@code HEALTHY} or {@code UNHEALTHY} once its
     * health check has reported, {@code UNKNOWN} while it is still starting or when the container
     * declares no health check at all.
     */
    public String ecsHealthStatus(String dockerId) {
        String status = inspectHealthStatus(dockerId);
        if (status == null) {
            return "UNKNOWN";
        }
        return switch (status) {
            case "healthy" -> "HEALTHY";
            case "unhealthy" -> "UNHEALTHY";
            default -> "UNKNOWN";
        };
    }

    /** The Docker health status of a container, or null when it declares no health check. */
    private String inspectHealthStatus(String dockerId) {
        try {
            InspectContainerResponse inspect = lifecycleManager.getDockerClient()
                    .inspectContainerCmd(dockerId).exec();
            return inspect.getState() != null && inspect.getState().getHealth() != null
                    ? inspect.getState().getHealth().getStatus() : null;
        } catch (Exception e) {
            LOG.debugv("Could not read the health of container {0}: {1}", dockerId, e.getMessage());
            return null;
        }
    }

    /**
     * A container's Docker stats as the task metadata endpoint reports them: the latest sample,
     * plus the network byte rates. The rates are null when they cannot be derived, and Docker
     * never reports them itself: they are a delta the ECS agent takes across two samples.
     */
    public record ContainerStats(Statistics statistics, Double rxBytesPerSecond, Double txBytesPerSecond) {}

    /**
     * Reads a container's stats from the daemon. Empty when there is nothing to read: the
     * container has no Docker id, it has already gone, or the daemon is unreachable.
     *
     * <p>The stats stream is read rather than a single {@code stream=false} document, because the
     * network rates are a delta between consecutive samples. Docker sends the first sample at once
     * and the next on its collection tick a second later, which is the same second AWS documents a
     * container as having to run before its stats are available.
     */
    public Optional<ContainerStats> sampleContainerStats(String dockerId) {
        if (dockerId == null || dockerId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(sampleContainerStats(List.of(dockerId)).get(dockerId));
    }

    /**
     * Reads several containers' stats in one pass, keyed by Docker id, the containers ticking alongside each other
     * ({@link DockerStatsSamples}). A container the daemon has nothing to say about is absent from the map rather than
     * present with an empty sample. That matters on {@code /task/stats}, which is the path a sidecar polls: sampling
     * the containers one after another would cost a tick each.
     */
    public Map<String, ContainerStats> sampleContainerStats(List<String> dockerIds) {
        Map<String, ContainerStats> sampled = new LinkedHashMap<>();
        if (dockerIds == null || dockerIds.isEmpty()) {
            return sampled;
        }
        DockerStatsSamples.consecutive(lifecycleManager.getDockerClient(), dockerIds, STATS_SAMPLE_SECONDS)
                .forEach((dockerId, samples) -> containerStats(samples)
                        .ifPresent(stats -> sampled.put(dockerId, stats)));
        return sampled;
    }

    /** The latest sample, with rates when two samples a measurable interval apart arrived. */
    private static Optional<ContainerStats> containerStats(List<Statistics> samples) {
        if (samples.isEmpty()) {
            return Optional.empty();
        }
        Statistics latest = samples.getLast();
        if (samples.size() < 2) {
            return Optional.of(new ContainerStats(latest, null, null));
        }
        Statistics earlier = samples.getFirst();
        double seconds = DockerStatsNetworks.secondsBetween(earlier.getRead(), latest.getRead());
        Long rxDelta = DockerStatsNetworks.delta(earlier, latest, StatisticNetworksConfig::getRxBytes);
        Long txDelta = DockerStatsNetworks.delta(earlier, latest, StatisticNetworksConfig::getTxBytes);
        if (seconds <= 0 || rxDelta == null || txDelta == null) {
            return Optional.of(new ContainerStats(latest, null, null));
        }
        return Optional.of(new ContainerStats(latest, rxDelta / seconds, txDelta / seconds));
    }

    private List<ContainerDefinition> orderForDependencies(List<ContainerDefinition> definitions,
                                                          ContainerDefinition firelensRouter) {
        Map<String, ContainerDefinition> definitionsByName = new LinkedHashMap<>();
        for (ContainerDefinition definition : definitions) {
            definitionsByName.put(definition.getName(), definition);
        }

        List<ContainerDefinition> ordered = new ArrayList<>();
        Set<ContainerDefinition> visiting = new HashSet<>();
        Set<ContainerDefinition> visited = new HashSet<>();
        for (ContainerDefinition definition : definitions) {
            addAfterDependencies(definition, definitionsByName, firelensRouter, visiting, visited, ordered);
        }
        return ordered;
    }

    private void addAfterDependencies(ContainerDefinition definition,
                                      Map<String, ContainerDefinition> definitionsByName,
                                      ContainerDefinition firelensRouter,
                                      Set<ContainerDefinition> visiting,
                                      Set<ContainerDefinition> visited,
                                      List<ContainerDefinition> ordered) {
        if (visited.contains(definition)) {
            return;
        }
        if (!visiting.add(definition)) {
            throw new IllegalArgumentException("ECS container dependencies contain a cycle at container "
                    + definition.getName());
        }
        if (waitsForRouter(definition, firelensRouter)) {
            addAfterDependencies(firelensRouter, definitionsByName, firelensRouter, visiting, visited, ordered);
        }
        if (definition.getVolumesFrom() != null) {
            for (VolumeFrom volumeFrom : definition.getVolumesFrom()) {
                ContainerDefinition source = definitionsByName.get(volumeFrom.sourceContainer());
                if (source == null) {
                    throw new IllegalArgumentException("ECS volumesFrom references unknown source container "
                            + volumeFrom.sourceContainer());
                }
                addAfterDependencies(source, definitionsByName, firelensRouter, visiting, visited, ordered);
            }
        }
        if (definition.getDependsOn() != null) {
            for (ContainerDependency dependency : definition.getDependsOn()) {
                ContainerDefinition source = definitionsByName.get(dependency.containerName());
                if (source == null) {
                    throw new IllegalArgumentException("ECS dependsOn references unknown container "
                            + dependency.containerName());
                }
                addAfterDependencies(source, definitionsByName, firelensRouter, visiting, visited, ordered);
            }
        }
        visiting.remove(definition);
        visited.add(definition);
        ordered.add(definition);
    }

    /**
     * In bridge mode the ECS agent gives an {@code awsfirelens} container the router's bridge address as
     * {@code FLUENT_HOST} when it creates it, so one ordered ahead of the router fails the task.
     */
    private static void refuseBridgeAppBeforeRouter(TaskDefinition taskDef, List<ContainerDefinition> launchOrder,
                                                    ContainerDefinition firelensRouter) {
        NetworkMode mode = taskDef.getNetworkMode() != null ? taskDef.getNetworkMode() : NetworkMode.bridge;
        if (firelensRouter == null || mode != NetworkMode.bridge) {
            return;
        }
        for (ContainerDefinition definition : launchOrder) {
            if (definition == firelensRouter) {
                return;
            }
            if (isAwsFirelens(definition)) {
                throw new AwsException("ClientException", "Container '" + definition.getName()
                        + "' uses the awsfirelens log driver and starts before the FireLens container: "
                        + "unable to get BridgeIP for task in bridge mode", 400);
            }
        }
    }

    /**
     * Whether an {@code awsfirelens} container starts after the log router, as the ECS agent orders them: only while
     * the router declares no {@code dependsOn} of its own, which could otherwise close a cycle, and never the router
     * itself when it logs through {@code awsfirelens} too. Its log driver connects asynchronously, so a container
     * started first reaches the router once it is up; what one that exits before then logged is lost, as on AWS.
     */
    private static boolean waitsForRouter(ContainerDefinition definition, ContainerDefinition firelensRouter) {
        return definition != firelensRouter && isAwsFirelens(definition)
                && (firelensRouter.getDependsOn() == null || firelensRouter.getDependsOn().isEmpty());
    }

    /**
     * Gives an {@code awsvpc} task the elastic network interface AWS gives it: its own ENI in the
     * requested subnet, with a private address of its own and the task's security groups.
     *
     * <p>Called for every {@code awsvpc} task, in Docker and in mock mode alike, because the ENI is
     * control-plane state that DescribeTasks reports (a client waits on
     * {@code attachments[].details[?name=='privateIPv4Address']} to find the task) rather than a
     * property of the containers. Security-group enforcement, which additionally puts the task's
     * containers in a protected network namespace, stays opt-in on top of it.
     *
     * <p>A subnet or security group that does not exist fails the task, reported as the
     * {@code InvalidParameterException} RunTask declares rather than the EC2 code
     * {@link Ec2Service#createNetworkInterface} raises.
     */
    public void attachTaskNetwork(EcsTask task, TaskDefinition definition, String region) {
        if (definition.getNetworkMode() != NetworkMode.awsvpc || ec2Service == null) {
            return;
        }
        AwsVpcConfiguration awsvpc = task.getNetworkConfiguration() == null ? null
                : task.getNetworkConfiguration().getAwsvpcConfiguration();
        if (awsvpc == null || awsvpc.getSubnets() == null || awsvpc.getSubnets().isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "Network Configuration must be provided when networkMode 'awsvpc' is specified.", 400);
        }
        String subnetId = awsvpc.getSubnets().getFirst();
        NetworkInterface eni;
        try {
            eni = ec2Service.createNetworkInterface(region, subnetId,
                    "ECS task " + task.getTaskArn(), null, List.of(), awsvpc.getSecurityGroups(), List.of());
        } catch (AwsException e) {
            throw asEcsNetworkRejection(e);
        }
        // A running task holds its interface, so EC2 must report it "in-use" rather than
        // "available" as a fresh one starts out, and must refuse to delete it under the task.
        ec2Service.holdNetworkInterfaceForService(region, eni.getNetworkInterfaceId());
        task.setNetworkInterfaceId(eni.getNetworkInterfaceId());
        task.setPrivateIpAddress(eni.getPrivateIpAddress());
        task.setMacAddress(eni.getMacAddress());
        task.setPrivateDnsName(eni.getPrivateDnsName());
        task.setAttachmentId("eni-attach-" + eni.getNetworkInterfaceId());
        ec2Service.describeSubnets(region, List.of(subnetId), Map.of()).stream()
                .findFirst()
                .ifPresent(subnet -> task.setAvailabilityZone(subnet.getAvailabilityZone()));
    }

    @Override
    public Optional<ClientVpc> vpcForClient(String clientAddress) {
        if (clientAddress == null) {
            return Optional.empty();
        }
        Map<DnsOwner, ClientVpc> owners = dnsOrigins.get(clientAddress);
        if (owners == null) {
            return Optional.empty();
        }
        Set<ClientVpc> vpcs = Set.copyOf(owners.values());
        return vpcs.size() == 1 ? Optional.of(vpcs.iterator().next()) : Optional.empty();
    }

    public Optional<ClientVpc> vpcForInstance(String accountId, String region, String instanceId) {
        if (ec2Service == null || instanceId == null || instanceId.isBlank()) {
            return Optional.empty();
        }
        return ec2Service.findInstanceForAccount(accountId, region, instanceId)
                .filter(instance -> instance.getState() != null && "running".equals(instance.getState().getName())
                        && accountId.equals(instance.getOwnerId()) && region.equals(instance.getRegion())
                        && instance.getVpcId() != null && !instance.getVpcId().isBlank())
                .map(instance -> new ClientVpc(accountId, region, instance.getVpcId()));
    }

    private ClientVpc taskHostVpc(EcsTask task, TaskDefinition definition, String region, ClientVpc hostVpc) {
        if (definition.getNetworkMode() == NetworkMode.none || hostVpc == null
                || !region.equals(hostVpc.region()) || hostVpc.vpcId() == null || hostVpc.vpcId().isBlank()
                || !AwsArnUtils.accountOrDefault(task.getTaskArn(), regionResolver.getAccountId())
                        .equals(hostVpc.accountId())) {
            return null;
        }
        return hostVpc;
    }

    private ClientVpc taskDnsVpc(EcsTask task, String region) {
        String vpcId = taskVpcId(task, region);
        if (vpcId == null || vpcId.isBlank()) {
            return null;
        }
        return new ClientVpc(AwsArnUtils.accountOrDefault(task.getTaskArn(), regionResolver.getAccountId()),
                region, vpcId);
    }

    private void registerContainerDnsAddresses(String taskArn, ClientVpc vpc, String dockerId) {
        try {
            InspectContainerResponse inspect = lifecycleManager.getDockerClient().inspectContainerCmd(dockerId).exec();
            if (inspect.getNetworkSettings() == null || inspect.getNetworkSettings().getNetworks() == null) {
                return;
            }
            for (ContainerNetwork network : inspect.getNetworkSettings().getNetworks().values()) {
                registerDnsAddress(new DnsOwner(taskArn, dockerId), vpc, network.getIpAddress());
                registerDnsAddress(new DnsOwner(taskArn, dockerId), vpc, network.getGlobalIPv6Address());
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not register DNS addresses of ECS container {0}: {1}", dockerId, e.getMessage());
        }
    }

    private void registerDnsAddress(DnsOwner owner, ClientVpc vpc, String address) {
        if (address != null && !address.isBlank()) {
            dnsOrigins.compute(address, (key, previous) -> {
                Map<DnsOwner, ClientVpc> owners = new LinkedHashMap<>(previous == null ? Map.of() : previous);
                owners.put(owner, vpc);
                return Map.copyOf(owners);
            });
        }
    }

    private record DnsOwner(String taskArn, String containerId) {}

    private void unregisterContainerDns(String taskArn, String containerId) {
        for (String address : dnsOrigins.keySet()) {
            dnsOrigins.computeIfPresent(address, (key, previous) -> {
                Map<DnsOwner, ClientVpc> owners = new LinkedHashMap<>(previous);
                owners.remove(new DnsOwner(taskArn, containerId));
                return owners.isEmpty() ? null : Map.copyOf(owners);
            });
        }
    }

    /**
     * The VPC an awsvpc task's interface was created in, read from its subnet, or {@code null}
     * for a task without one or whose subnet is gone.
     */
    public String taskVpcId(EcsTask task, String region) {
        if (task.getNetworkInterfaceId() == null || ec2Service == null) {
            return null;
        }
        AwsVpcConfiguration awsvpc = task.getNetworkConfiguration() == null ? null
                : task.getNetworkConfiguration().getAwsvpcConfiguration();
        if (awsvpc == null || awsvpc.getSubnets() == null || awsvpc.getSubnets().isEmpty()) {
            return null;
        }
        try {
            return ec2Service.describeSubnets(region, List.of(awsvpc.getSubnets().getFirst()), Map.of()).stream()
                    .findFirst()
                    .map(subnet -> subnet.getVpcId())
                    .orElse(null);
        } catch (AwsException e) {
            LOG.debugv("Could not look up the VPC of ECS task {0}: {1}", task.getTaskArn(), e.getMessage());
            return null;
        }
    }

    /**
     * Puts the task ENI address on an awsvpc task's VPC Docker network, so the address DescribeTasks
     * reports answers. AWS gives the whole task that one address. A task sharing one namespace gives
     * it to the helper holding that namespace, so every container answers at it; otherwise it goes to
     * the first container that maps a port, else to the first container. Without Docker-backed VPC
     * networks, or for an ENI address outside the subnet's planned range, the containers keep only
     * the network they were created on. Removing the holder disconnects it, before
     * {@link #releaseTaskNetwork} returns the address.
     */
    private void joinTaskVpcNetwork(EcsTask task, TaskDefinition taskDef, Map<String, String> containerIds,
                                    String namespaceHelperId, String region) {
        String vpcId = taskVpcId(task, region);
        if (vpcId == null) {
            return;
        }
        String holderId = namespaceHelperId;
        if (holderId == null) {
            List<ContainerDefinition> definitions = taskDef.getContainerDefinitions();
            ContainerDefinition holder = definitions.stream()
                    .filter(def -> def.getPortMappings() != null && !def.getPortMappings().isEmpty())
                    .findFirst()
                    .orElse(definitions.getFirst());
            holderId = containerIds.get(holder.getName());
        }
        ec2Service.attachContainerToVpc(AwsArnUtils.accountOrDefault(task.getTaskArn(), regionResolver.getAccountId()),
                region, vpcId, task.getNetworkConfiguration().getAwsvpcConfiguration().getSubnets().getFirst(),
                holderId, task.getPrivateIpAddress());
    }

    /**
     * Restates an EC2 lookup failure as the error RunTask declares. A caller naming a subnet or a
     * security group that is not there asked for something the task cannot have, and
     * {@code InvalidSubnetID.NotFound} is not in RunTask's error list, so an SDK sees it as an
     * unmodelled failure rather than the InvalidParameterException AWS returns. Anything else the
     * ENI path raises is already an ECS-shaped error and travels unchanged.
     */
    private static AwsException asEcsNetworkRejection(AwsException e) {
        if (!EC2_NETWORK_LOOKUP_FAILURES.contains(e.getErrorCode())) {
            return e;
        }
        return new AwsException("InvalidParameterException", e.getMessage(), 400);
    }

    /**
     * Releases a stopped task's ENI. The interface id stays on the task, with its attachment
     * reported as {@code DELETED}, because AWS keeps describing a stopped task's attachment.
     * Idempotent: the status is flipped first, so a second teardown path does nothing.
     */
    public void releaseTaskNetwork(EcsTask task, String region) {
        // A failed stop/removal can leave a workload or its namespace alive even after model teardown.
        if (dnsOrigins.values().stream().anyMatch(owners -> owners.keySet().stream()
                .anyMatch(owner -> owner.taskArn().equals(task.getTaskArn())))) {
            return;
        }
        String eniId = task.getNetworkInterfaceId();
        if (eniId == null || ec2Service == null || ATTACHMENT_DELETED.equals(task.getAttachmentStatus())) {
            return;
        }
        task.setAttachmentStatus(ATTACHMENT_DELETED);
        if (firewallManager != null) {
            firewallManager.unregister(eniId);
        }
        try {
            // EC2 refuses to delete an interface that is in use, and attachTaskNetwork marked
            // this one as held by the task, so the hold goes before the interface does.
            ec2Service.releaseNetworkInterfaceFromService(region, eniId);
            ec2Service.deleteNetworkInterface(region, eniId);
        } catch (RuntimeException e) {
            LOG.debugv("Could not delete the ENI {0} of task {1}: {2}",
                    eniId, task.getTaskArn(), e.getMessage());
        }
    }

    /**
     * Removes the ECS containers a previous run of this Floci left on the daemon: task containers
     * and the security-group helpers whose network namespace they share. Task state is memory-only,
     * so no container carrying this deployment's owner label and another run's {@link #RUN_LABEL}
     * belongs to a task this process knows. A graceful shutdown already stops them; this
     * covers a run that ended without one (SIGKILL, OOM, a stop timeout that expired mid-drain),
     * whose containers would otherwise keep serving beside the replacements the service scheduler
     * starts. Containers created before the owner label existed carry none and are left alone.
     * Leaving out the ones this process created is what makes a retry safe once tasks run. The run
     * label decides that rather than the creation time, which Docker reports to the second and from
     * a clock that can drift from this process's.
     *
     * Each distinct failure, a failed listing or a container that would not go, is logged as a
     * WARN the first time and at DEBUG on every retry that repeats it, so an unreachable Docker
     * daemon does not log on every launch attempt while a new failure is still reported.
     *
     * @return whether every leftover is gone: false when Docker could not list or remove one
     */
    public boolean removeLeftoverContainers() {
        return removeLeftoverContainers(runId);
    }

    /** The labels that tie a container to this deployment and to this process's run of it. */
    private Map<String, String> ownerLabels() {
        return Map.of(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                RUN_LABEL, runId);
    }

    /** {@link #removeLeftoverContainers()} keeping only the containers of run {@code currentRunId}. */
    public boolean removeLeftoverContainers(String currentRunId) {
        return containerReconciler.reconcile(
                Map.of(ContainerStorageHelper.SERVICE_LABEL, "ecs",
                        ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)),
                container -> !currentRunId.equals(ContainerStorageHelper.CONTAINER_LABEL_ALIASES
                        .labelValue(container.getLabels(), RUN_LABEL)));
    }

    public void retryTrustSeedCleanup() {
        lifecycleManager.retryTrustSeedCleanup();
    }

    /** Removes previous-run task volumes independently of the container launch gate. */
    public boolean removeLeftoverTaskVolumes() {
        return removeLeftoverTaskVolumes(runId);
    }

    /** {@link #removeLeftoverTaskVolumes()} keeping volumes of {@code currentRunId}. */
    public boolean removeLeftoverTaskVolumes(String currentRunId) {
        String owner = ContainerStorageHelper.ownerIdentity(config);
        LabelAliases aliases = ContainerStorageHelper.CONTAINER_LABEL_ALIASES;
        try {
            List<InspectVolumeResponse> volumes = aliases.listByLabels(
                    Map.of(ContainerStorageHelper.SERVICE_LABEL, "ecs", ContainerStorageHelper.OWNER_LABEL, owner),
                    filter -> {
                        ListVolumesResponse response = lifecycleManager.getDockerClient().listVolumesCmd()
                                .withFilter("label", filter.entrySet().stream()
                                        .map(entry -> entry.getKey() + "=" + entry.getValue()).toList()).exec();
                        if (response == null || response.getVolumes() == null) {
                            throw new IllegalStateException("Docker returned no volume inventory");
                        }
                        return response.getVolumes();
                    }, InspectVolumeResponse::getName);
            leftoverTaskVolumeListFailureReported = false;
            boolean allRemoved = true;
            for (InspectVolumeResponse volume : volumes) {
                Map<String, String> labels = volume.getLabels();
                String previousRun = aliases.labelValue(labels, RUN_LABEL);
                if (!aliases.consistent(volume.getName(), labels)
                        || !aliases.matches(labels, ContainerStorageHelper.SERVICE_LABEL, "ecs")
                        || !aliases.matches(labels, ContainerStorageHelper.OWNER_LABEL, owner)
                        || previousRun == null || currentRunId.equals(previousRun)) {
                    continue;
                }
                try {
                    lifecycleManager.removeVolumeStrict(volume.getName());
                    leftoverTaskVolumeRemovalFailuresReported.remove(volume.getName());
                } catch (RuntimeException e) {
                    allRemoved = false;
                    Logger.Level level = leftoverTaskVolumeRemovalFailuresReported.add(volume.getName())
                            ? Logger.Level.WARN : Logger.Level.DEBUG;
                    LOG.logv(level, "Could not remove ECS task volume {0} left by a previous run: {1}",
                            volume.getName(), e.getMessage());
                }
            }
            if (allRemoved) {
                leftoverTaskVolumeRemovalFailuresReported.clear();
            }
            return allRemoved;
        } catch (RuntimeException e) {
            LOG.logv(leftoverTaskVolumeListFailureReported ? Logger.Level.DEBUG : Logger.Level.WARN,
                    "Could not list ECS task volumes from a previous run: {0}", e.getMessage());
            leftoverTaskVolumeListFailureReported = true;
            return false;
        }
    }

    /** The ENI {@link #attachTaskNetwork} allocated for this task, or null if it is already gone. */
    private NetworkInterface existingTaskEni(EcsTask task, String region) {
        if (task.getNetworkInterfaceId() == null) {
            return null;
        }
        try {
            return ec2Service.describeNetworkInterfaces(region, List.of(task.getNetworkInterfaceId()),
                            Map.of(), 0, null)
                    .networkInterfaces().stream().findFirst().orElse(null);
        } catch (RuntimeException e) {
            LOG.debugv("Could not resolve the ENI {0} of task {1}, allocating a new one: {2}",
                    task.getNetworkInterfaceId(), task.getTaskArn(), e.getMessage());
            return null;
        }
    }

    /** Whether this task's containers share a security-group protected namespace: awsvpc under enforcement. */
    private boolean protectsTaskNetwork(TaskDefinition definition) {
        return definition.getNetworkMode() == NetworkMode.awsvpc && firewallManager != null && firewallManager.enabled();
    }

    /**
     * Builds an awsvpc task's protected namespace around its ENI. The helper holds the task's one link-local
     * address when it gets role credentials: every container shares the helper's namespace, and the helper's
     * ruleset always lets 169.254.170.2:80 through, as AWS security groups never filter that endpoint.
     */
    private PreparedNetwork prepareNetwork(EcsTask task, TaskDefinition definition, String region, String taskId,
                                           TaskRoleCredentialEndpoint taskRoleEndpoint) {
        AwsVpcConfiguration awsvpc = task.getNetworkConfiguration() == null ? null
                : task.getNetworkConfiguration().getAwsvpcConfiguration();
        if (awsvpc == null || awsvpc.getSubnets() == null || awsvpc.getSubnets().isEmpty()) {
            throw new AwsException("ClientException", "awsvpc tasks require a subnet", 400);
        }
        // attachTaskNetwork already allocated the task ENI; the namespace is built around it.
        NetworkInterface eni = existingTaskEni(task, region);
        if (eni == null) {
            eni = ec2Service.createNetworkInterface(region, awsvpc.getSubnets().getFirst(),
                    "ECS task " + task.getTaskArn(), null, List.of(), awsvpc.getSecurityGroups(), List.of());
            ec2Service.holdNetworkInterfaceForService(region, eni.getNetworkInterfaceId());
        }
        String eniId = eni.getNetworkInterfaceId();
        SecurityGroupFirewallManager.Namespace namespace = null;
        try {
            Map<Integer, Integer> bindings = namespacePortBindings(
                    definition,
                    containerDetector.isRunningInContainer(),
                    config.services().ecs().publishAwsvpcPortsToHost(),
                    config.services().ecs().dynamicAwsvpcHostPorts());
            List<String> linkLocalIps = taskRoleEndpoint.vending()
                    ? List.of(linkLocalAddresses.allocate(taskRoleEndpoint.network(), task.getTaskArn()))
                    : List.of();
            namespace = firewallManager.createNamespace("ecs", taskId, regionResolver.getAccountId(),
                    region, config.services().ecs().dockerNetwork(), bindings, Map.of(RUN_LABEL, runId),
                    hostPortBindAddress(), linkLocalIps, serviceConnectHostEntries(task));
            List<String> groupIds = eni.getGroups().stream().map(g -> g.getGroupId()).toList();
            List<SecurityGroup> groups = ec2Service.describeSecurityGroups(region, groupIds, List.of(), Map.of());
            if (groups.size() != groupIds.size()) {
                throw new IllegalStateException("An ECS task security group could not be resolved");
            }
            Map<String, List<String>> prefixLists = new LinkedHashMap<>();
            for (SecurityGroup group : groups) {
                Stream.concat(group.getIpPermissions().stream(),
                                group.getIpPermissionsEgress().stream())
                        .flatMap(permission -> permission.getPrefixListIds().stream())
                        .map(reference -> reference.getPrefixListId())
                        .distinct()
                        .forEach(id -> prefixLists.put(id, ec2Service.getManagedPrefixListEntries(region, id, null)
                                .stream().map(PrefixListEntry::getCidr).toList()));
            }
            firewallManager.register(new SecurityGroupNftCompiler.Endpoint(regionResolver.getAccountId(),
                    region, eni.getVpcId(), eniId, eni.getPrivateIpAddress(), eni.getIpv6Addresses(),
                    namespace.transportAddress(), namespace.transportIpv6Address(), Set.copyOf(groupIds), groups),
                    namespace.helperId(), prefixLists);
            task.setNetworkInterfaceId(eniId);
            task.setPrivateIpAddress(eni.getPrivateIpAddress());
            return new PreparedNetwork(eni, namespace);
        } catch (Exception e) {
            if (namespace != null) {
                lifecycleManager.removeIfExists(namespace.helperId());
            }
            ec2Service.releaseNetworkInterfaceFromService(region, eniId);
            ec2Service.deleteNetworkInterface(region, eniId);
            throw e;
        }
    }

    /** Every {@code containerPort}, port of a {@code containerPortRange} and {@code hostPort} the task maps. */
    static Set<Integer> mappedPorts(TaskDefinition definition) {
        Set<Integer> ports = new HashSet<>();
        for (ContainerDefinition container : definition.getContainerDefinitions()) {
            if (container.getPortMappings() == null) {
                continue;
            }
            for (PortMapping mapping : container.getPortMappings()) {
                if (mapping.containerPort() > 0) {
                    ports.add(mapping.containerPort());
                }
                ports.addAll(portRange(mapping.containerPortRange()));
                if (mapping.hostPort() > 0) {
                    ports.add(mapping.hostPort());
                }
            }
        }
        return ports;
    }

    /** The ports of a {@code containerPortRange}, {@code "<first>-<last>"}; none when it is absent or malformed. */
    static List<Integer> portRange(String range) {
        if (range == null) {
            return List.of();
        }
        String[] bounds = range.trim().split("-", -1);
        try {
            int first = Integer.parseInt(bounds[0].trim());
            int last = bounds.length == 2 ? Integer.parseInt(bounds[1].trim()) : first;
            if (bounds.length > 2 || first < 1 || last > 65535 || first > last) {
                return List.of();
            }
            List<Integer> ports = new ArrayList<>(last - first + 1);
            for (int port = first; port <= last; port++) {
                ports.add(port);
            }
            return ports;
        } catch (NumberFormatException e) {
            return List.of();
        }
    }

    private String hostPortBindAddress() {
        String address = config.services().ecs().hostPortBindAddress();
        return address == null || address.isBlank() ? "127.0.0.1" : address;
    }

    /**
     * Whether awsvpc tasks' containers share one namespace without security-group enforcement, which
     * gives a task its own protected one instead.
     */
    private boolean sharedTaskNetworkOn() {
        return config.services().ecs().sharedTaskNetwork() && firewallManager != null && !firewallManager.enabled();
    }

    /**
     * Whether this task's containers share one namespace: an awsvpc task, built around its ENI as a
     * protected namespace is, so a task without one keeps a namespace per container.
     */
    private boolean sharesTaskNetwork(EcsTask task, TaskDefinition definition) {
        return definition.getNetworkMode() == NetworkMode.awsvpc && task.getNetworkInterfaceId() != null
                && (sharedTaskNetworkOn()
                || (routesServiceConnect(task) && firewallManager != null && !firewallManager.enabled()));
    }

    /**
     * Whether the task is one of a service with Service Connect, whose proxy needs the task's one namespace: its
     * containers share one on Fargate, so here too, whatever {@code shared-task-network} says.
     */
    private boolean routesServiceConnect(EcsTask task) {
        return task.getServiceConnectAliases() != null && serviceConnectProxy != null;
    }

    /**
     * Whether the task is a {@code bridge} one of a service with Service Connect, whose aliases its proxy's own helper
     * answers, as ECS runs Service Connect in bridge tasks on EC2. A task without an alias has nothing to answer.
     */
    private boolean routesBridgeServiceConnect(EcsTask task, TaskDefinition definition) {
        NetworkMode mode = definition.getNetworkMode() != null ? definition.getNetworkMode() : NetworkMode.bridge;
        return mode == NetworkMode.bridge && routesServiceConnect(task) && !task.getServiceConnectAliases().isEmpty()
                && firewallManager != null;
    }

    /** The hosts file entries that resolve the task's Service Connect aliases to its proxy; none without them. */
    private List<String> serviceConnectHostEntries(EcsTask task) {
        return routesServiceConnect(task)
                ? EcsServiceConnectProxy.hostEntries(task.getServiceConnectAliases()) : List.of();
    }

    /**
     * Rewrites the targets of the task's Service Connect aliases whose endpoint is one of {@code cloudMapServiceIds},
     * in the helper holding its namespace. A task without aliases, or whose proxy hasn't started or whose helper is
     * going, is left alone.
     */
    public void refreshServiceConnectTargets(EcsTask task, Collection<String> cloudMapServiceIds) {
        if (!routesServiceConnect(task) || task.getServiceConnectAliases().isEmpty() || firewallManager == null
                || task.getServiceConnectAliases().stream()
                        .noneMatch(alias -> cloudMapServiceIds.contains(alias.cloudMapServiceId()))) {
            return;
        }
        String taskId = extractTaskId(task.getTaskArn());
        // A bridge task's proxy is in a shared helper, whatever the enforcement: no ENI is built around it.
        String helper = firewallManager.enabled() && task.getNetworkInterfaceId() != null
                ? firewallManager.protectedNamespaceName(taskId) : firewallManager.sharedNamespaceName(taskId);
        try {
            serviceConnectProxy.refresh(task.getTaskArn(), helper, task.getServiceConnectAliases());
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not update the Service Connect targets of ECS task {0}", task.getTaskArn());
        }
    }

    /**
     * Starts the helper holding an awsvpc task's one network namespace. The helper holds what the task
     * has once rather than per container, as the ECS agent's pause container does: the published ports
     * and the link-local address the credential endpoint is reached from.
     */
    private SecurityGroupFirewallManager.Namespace prepareSharedNetwork(EcsTask task, TaskDefinition definition,
                                                                        String region, String taskId,
                                                                        TaskRoleCredentialEndpoint taskRoleEndpoint) {
        Map<Integer, Integer> bindings = namespacePortBindings(
                definition,
                containerDetector.isRunningInContainer(),
                config.services().ecs().publishAwsvpcPortsToHost(),
                config.services().ecs().dynamicAwsvpcHostPorts());
        List<String> linkLocalIps = taskRoleEndpoint.vending()
                ? List.of(linkLocalAddresses.allocate(taskRoleEndpoint.network(), task.getTaskArn()))
                : List.of();
        return firewallManager.createSharedNamespace("ecs", taskId, regionResolver.getAccountId(), region,
                config.services().ecs().dockerNetwork(), bindings, Map.of(RUN_LABEL, runId), hostPortBindAddress(),
                linkLocalIps, serviceConnectHostEntries(task));
    }

    /** Removes a bridge task's Service Connect helper, which holds no ENI, ports or link-local address. */
    private void removeServiceConnectHelper(EcsTaskHandle handle) {
        try {
            firewallManager.removeSharedNamespaceStrict(extractTaskId(handle.getTaskArn()));
            handle.recordNamespaceHelperPending(false);
        } catch (RuntimeException e) {
            handle.recordNamespaceHelperPending(true);
            throw e;
        }
    }

    /**
     * Removes the helper holding a task's one namespace, protected or shared, once its containers are
     * gone. Throws when Docker keeps it: the helper still holds the task's host ports and link-local
     * address, which must not be handed on while it does. The handle then says the helper is pending, so
     * the task's cleanup is retried. A shared helper is also taken off the VPC network, so the ENI address
     * it holds there is free when the ENI is released.
     */
    private void removeNamespaceHelper(EcsTaskHandle handle) {
        if (serviceConnectProxy != null) {
            // Before the helper goes, so no refresh of its proxy's targets runs into a removed helper.
            serviceConnectProxy.forget(handle.getTaskArn());
        }
        if (firewallManager == null) {
            return;
        }
        if (handle.getNetworkInterfaceId() == null) {
            if (handle.hasServiceConnectHelper()) {
                removeServiceConnectHelper(handle);
            }
            return;
        }
        boolean shared = sharedTaskNetworkOn();
        // A Service Connect task holds a shared helper whatever the setting says, so without enforcement one is
        // removed by its name too, when there is one.
        boolean mayHoldShared = shared || !firewallManager.enabled();
        String taskId = extractTaskId(handle.getTaskArn());
        try {
            if (shared) {
                firewallManager.removeSharedNamespaceStrict(taskId);
            } else {
                // The registered helper first, keeping its identity if Docker fails, then by its name one whose
                // ENI was never registered or was already forgotten.
                firewallManager.removeNamespaceStrict(handle.getNetworkInterfaceId());
                if (firewallManager.enabled()) {
                    firewallManager.removeProtectedNamespaceStrict(taskId);
                } else {
                    firewallManager.removeSharedNamespaceStrict(taskId);
                }
            }
            for (Map<DnsOwner, ClientVpc> owners : dnsOrigins.values()) {
                for (DnsOwner owner : owners.keySet()) {
                    if (owner.taskArn().equals(handle.getTaskArn())) {
                        unregisterContainerDns(owner.taskArn(), owner.containerId());
                    }
                }
            }
            handle.recordNamespaceHelperPending(false);
        } catch (RuntimeException e) {
            handle.recordNamespaceHelperPending(true);
            if (mayHoldShared) {
                detachFromTaskVpc(handle, firewallManager.sharedNamespaceName(taskId));
            }
            throw e;
        }
    }

    /** Best effort: a failure is logged, and the retried removal disconnects the helper anyway. */
    private void detachFromTaskVpc(EcsTaskHandle handle, String containerName) {
        if (ec2Service == null) {
            return;
        }
        try {
            ec2Service.describeNetworkInterfaces(handle.getRegion(), List.of(handle.getNetworkInterfaceId()),
                            Map.of(), 0, null)
                    .networkInterfaces().stream().findFirst()
                    .ifPresent(eni -> ec2Service.detachContainerFromVpc(
                            AwsArnUtils.accountOrDefault(handle.getTaskArn(), regionResolver.getAccountId()),
                            handle.getRegion(), eni.getVpcId(), containerName));
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not take the network namespace helper of ECS task {0} off its VPC network",
                    handle.getTaskArn());
        }
    }

    static Map<Integer, Integer> namespacePortBindings(
            TaskDefinition definition, boolean runningInContainer, boolean publishAwsvpcPortsToHost,
            boolean dynamicAwsvpcHostPorts) {
        Map<Integer, Integer> bindings = new LinkedHashMap<>();
        if (runningInContainer && !publishAwsvpcPortsToHost) {
            return bindings;
        }
        for (ContainerDefinition container : definition.getContainerDefinitions()) {
            if (container.getPortMappings() == null) {
                continue;
            }
            for (PortMapping port : container.getPortMappings()) {
                bindings.put(port.containerPort(), publishedHostPort(port, NetworkMode.awsvpc,
                        publishAwsvpcPortsToHost, dynamicAwsvpcHostPorts));
            }
        }
        return bindings;
    }

    /** Host port to publish for a mapping; zero means no fixed host-port reservation. */
    public static int publishedHostPort(PortMapping port, NetworkMode networkMode,
                                        boolean publishAwsvpcPortsToHost, boolean dynamicAwsvpcHostPorts) {
        if (networkMode != NetworkMode.awsvpc) {
            return Math.max(0, port.hostPort());
        }
        if (!publishAwsvpcPortsToHost || dynamicAwsvpcHostPorts) {
            return 0;
        }
        return port.hostPort() > 0 ? port.hostPort() : port.containerPort();
    }

    private record PreparedNetwork(NetworkInterface eni, SecurityGroupFirewallManager.Namespace namespace) {}

    /**
     * Stops and removes all Docker containers for a task.
     */
    public void stopTask(EcsTaskHandle handle) {
        stopTaskAndCollectExitCodes(handle);
    }

    /**
     * Closes log streams and removes already-stopped containers without re-inspecting exit codes.
     * Use this from the reconciler when exit codes have already been collected.
     */
    public void cleanupStoppedTask(EcsTaskHandle handle) {
        if (handle == null) {
            return;
        }
        boolean allRemoved = true;
        for (Map.Entry<String, String> entry : handle.getContainerIds().entrySet()) {
            // A container that survived removal still holds its link-local address, which must not
            // go to the next task.
            if (lifecycleManager.stopAndConfirmRemoved(entry.getValue(), null, 5, true,
                    () -> unregisterContainerDns(handle.getTaskArn(), entry.getValue()))) {
                handle.recordContainerRemoved(entry.getKey());
                unregisterContainerDns(handle.getTaskArn(), entry.getValue());
            } else {
                if (getExitCodeIfStopped(entry.getValue()) != null) {
                    unregisterContainerDns(handle.getTaskArn(), entry.getValue());
                }
                allRemoved = false;
            }
        }
        new ArrayList<>(handle.getLogStreamsByContainerId().keySet())
                .forEach(dockerId -> finalizeLogStream(handle, dockerId));
        revokeTaskRoleCredentials(handle.getTaskArn());
        if (allRemoved) {
            removeTaskVolumes(handle);
            try {
                removeNamespaceHelper(handle);
                cleanupProtectedNetwork(handle);
            } catch (RuntimeException e) {
                // The handle now says the helper is pending, so the caller keeps it and the removal is
                // retried; its address stays reserved until then, the cheaper mistake.
                LOG.warnv(e, "Could not remove the network namespace helper of ECS task {0}", handle.getTaskArn());
                return;
            }
            releaseTaskLinkLocalAddresses(handle.getTaskArn());
        }
    }

    /**
     * Stops all containers, captures their exit codes, then removes them.
     * Stop happens before inspect so the exit code reflects the actual stop
     * signal (e.g. 137 for SIGKILL), not a stale pre-stop value.
     */
    public Map<String, Integer> stopTaskAndCollectExitCodes(EcsTaskHandle handle) {
        Map<String, Integer> exitCodes = new LinkedHashMap<>();
        if (handle == null) {
            return exitCodes;
        }

        // Phase 1: stop all containers (no-op for those already exited), each given the grace
        // period its container definition asked for.
        Set<String> terminatedContainerIds = new HashSet<>();
        for (Map.Entry<String, String> entry : handle.getContainerIds().entrySet()) {
            if (handle.isContainerRemoved(entry.getKey())) {
                continue;
            }
            String dockerId = entry.getValue();
            try {
                lifecycleManager.getDockerClient().stopContainerCmd(dockerId)
                        .withTimeout(handle.stopTimeoutFor(entry.getKey())).exec();
                terminatedContainerIds.add(dockerId);
            } catch (NotFoundException | NotModifiedException ignored) {
                terminatedContainerIds.add(dockerId);
            } catch (Exception e) {
                LOG.warnv("Error stopping ECS container {0}: {1}", dockerId, e.getMessage());
            }
            boolean stopConfirmed = terminatedContainerIds.contains(dockerId);
            if (stopConfirmed) {
                unregisterContainerDns(handle.getTaskArn(), dockerId);
            }
            killIfStillRunning(dockerId);
            if (!stopConfirmed && getExitCodeIfStopped(dockerId) != null) {
                unregisterContainerDns(handle.getTaskArn(), dockerId);
            }
        }

        // Phase 2: inspect exit codes, then remove.
        for (Map.Entry<String, String> entry : handle.getContainerIds().entrySet()) {
            String name = entry.getKey();
            if (handle.isContainerRemoved(name)) {
                exitCodes.put(name, handle.getRecordedExitCode(name));
                continue;
            }
            String dockerId = entry.getValue();
            Integer exitCode = handle.getRecordedExitCode(name);
            if (exitCode == null) {
                exitCode = getExitCodeIfStopped(dockerId);
                handle.recordExitCode(name, exitCode);
            }
            exitCodes.put(name, exitCode);
            // Read before the removal below, which is the last moment the daemon still knows it.
            handle.recordFinishedAt(name, getFinishedAtIfStopped(dockerId));
            try {
                RemoveContainerCmd remove = lifecycleManager.getDockerClient()
                        .removeContainerCmd(dockerId).withForce(true);
                remove.withRemoveVolumes(true);
                remove.exec();
                terminatedContainerIds.add(dockerId);
                handle.recordContainerRemoved(name);
                unregisterContainerDns(handle.getTaskArn(), dockerId);
            } catch (NotFoundException ignored) {
                terminatedContainerIds.add(dockerId);
                handle.recordContainerRemoved(name);
                unregisterContainerDns(handle.getTaskArn(), dockerId);
            } catch (Exception e) {
                LOG.warnv("Error removing ECS container {0}: {1}", dockerId, e.getMessage());
                exitCodes.put(name, null);
            }
        }
        // A force removal terminates Docker's follow-log transport even when the preceding stop failed.
        // Preserve handles for any container that still may be running after both operations failed.
        terminatedContainerIds.forEach(dockerId -> finalizeLogStream(handle, dockerId));
        try {
            if (handle.allContainersRemoved()) {
                // Confirm the helper released its host ports and link-local address before unregister
                // forgets its identity.
                removeNamespaceHelper(handle);
                cleanupProtectedNetwork(handle);
                removeTaskVolumes(handle);
                // Only now: a container that survived a failed removal still holds its address.
                releaseTaskLinkLocalAddresses(handle.getTaskArn());
            }
        } finally {
            // A failed container or helper removal must not keep the stopping task's credentials usable.
            revokeTaskRoleCredentials(handle.getTaskArn());
        }
        return exitCodes;
    }

    /**
     * Makes sure a container really is stopped before its exit code is read.
     *
     * <p>A container that ignores SIGTERM only dies when its {@code stopTimeout} elapses, and the
     * Docker client can give up on the stop request before the daemon gets there. Either way the
     * container would still be running when the exit code is collected, and the task would report
     * no exit code at all, so it is killed here.
     */
    private void killIfStillRunning(String dockerId) {
        if (getExitCodeIfStopped(dockerId) != null) {
            return;
        }
        try {
            lifecycleManager.getDockerClient().killContainerCmd(dockerId).exec();
        } catch (NotFoundException ignored) {
            return; // already gone, and its exit code is whatever the earlier inspect saw
        } catch (Exception e) {
            LOG.warnv("Error killing ECS container {0}: {1}", dockerId, e.getMessage());
            return;
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(KILL_SETTLE_SECONDS);
        while (System.nanoTime() < deadline && getExitCodeIfStopped(dockerId) == null) {
            try {
                TimeUnit.MILLISECONDS.sleep(DEPENDENCY_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void removeTaskVolumes(EcsTaskHandle handle) {
        for (String volumeName : handle.getTaskVolumeNames()) {
            if (lifecycleManager.removeVolume(volumeName)) {
                handle.recordTaskVolumeRemoved(volumeName);
            }
        }
    }

    private static ContainerDefinition findFirelensRouter(List<ContainerDefinition> defs) {
        if (defs == null) {
            return null;
        }
        ContainerDefinition router = null;
        for (ContainerDefinition def : defs) {
            FirelensConfiguration firelens = def.getFirelensConfiguration();
            if (firelens == null) {
                continue;
            }
            if (!"fluentbit".equalsIgnoreCase(firelens.type()) && !"fluentd".equalsIgnoreCase(firelens.type())) {
                throw new AwsException("ClientException",
                        "FireLens configuration type must be fluentbit or fluentd.", 400);
            }
            if (router != null) {
                throw new AwsException("ClientException",
                        "A task definition can have only one FireLens log router.", 400);
            }
            if (def.getPortMappings() != null && def.getPortMappings().stream()
                    .anyMatch(port -> port.containerPort() == 24224)) {
                throw new AwsException("ClientException",
                        "FireLens port 24224 must not be exposed.", 400);
            }
            router = def;
        }
        return router;
    }

    private static boolean isFluentdRouter(ContainerDefinition router) {
        return router != null
                && router.getFirelensConfiguration() != null
                && "fluentd".equalsIgnoreCase(router.getFirelensConfiguration().type());
    }

    private static Map<String, Map<String, String>> awsFirelensLogOptions(List<ContainerDefinition> defs) {
        LinkedHashMap<String, Map<String, String>> options = new LinkedHashMap<>();
        if (defs == null) {
            return options;
        }
        for (ContainerDefinition def : defs) {
            if (!isAwsFirelens(def)) {
                continue;
            }
            LogConfiguration log = def.getLogConfiguration();
            options.put(def.getName(), log.options() != null ? log.options() : Map.of());
        }
        return options;
    }

    /**
     * Hands each awsfirelens container's {@code secretOptions} to the router the way the ECS agent does: the
     * value, resolved from Secrets Manager or SSM, is an environment variable of the router named
     * {@code <option>_<container index>}, and the output option beside the container's {@code options}
     * only references it. The value never becomes config text, so it cannot add directives to the config.
     *
     * @return the router's environment entries, one per secret option
     */
    private List<String> addFirelensSecretOptions(
            Map<String, Map<String, String>> logOptions, List<ContainerDefinition> defs, boolean fluentd,
            String region) {
        List<String> routerEnv = new ArrayList<>();
        for (int index = 0; index < defs.size(); index++) {
            ContainerDefinition def = defs.get(index);
            if (!isAwsFirelens(def)) {
                continue;
            }
            List<Secret> secretOptions = def.getLogConfiguration().secretOptions();
            if (secretOptions == null || secretOptions.isEmpty()) {
                continue;
            }
            Map<String, String> options = new LinkedHashMap<>(logOptions.get(def.getName()));
            for (Secret secretOption : secretOptions) {
                String variable = secretOption.name() + "_" + index;
                routerEnv.add(variable + "=" + resolveSecretValue(secretOption.valueFrom(), region));
                options.put(secretOption.name(),
                        fluentd ? "\"#{ENV['" + variable + "']}\"" : "${" + variable + "}");
            }
            logOptions.put(def.getName(), options);
        }
        return routerEnv;
    }

    private static boolean isAwsFirelens(ContainerDefinition def) {
        LogConfiguration log = def.getLogConfiguration();
        return log != null && "awsfirelens".equals(log.logDriver());
    }

    private record AwsLogsDestination(String group, String stream, String region) {}

    /**
     * Where a container's output goes in CloudWatch Logs. Only the {@code awslogs} driver sends it
     * there, to its {@code awslogs-group}. The stream is {@code prefix/container-name/task-id}, or the
     * Docker container ID when {@code awslogs-stream-prefix} is not set, as on AWS. Returns null when
     * nothing must be sent.
     */
    private static AwsLogsDestination awsLogsDestination(
            ContainerDefinition def, String taskId, String dockerId, String taskRegion) {
        LogConfiguration log = def.getLogConfiguration();
        if (log == null || !"awslogs".equals(log.logDriver())) {
            return null;
        }
        Map<String, String> options = log.options() == null ? Map.of() : log.options();
        String group = options.get("awslogs-group");
        if (group == null || group.isBlank()) {
            LOG.warnv("ECS task {0} container {1} uses awslogs without awslogs-group; its logs are not sent to CloudWatch Logs",
                    taskId, def.getName());
            return null;
        }
        String prefix = options.get("awslogs-stream-prefix");
        String stream = prefix == null || prefix.isBlank()
                ? dockerId
                : prefix + "/" + def.getName() + "/" + taskId;
        String region = options.get("awslogs-region");
        return new AwsLogsDestination(group, stream, region == null || region.isBlank() ? taskRegion : region);
    }

    private static List<ContainerDefinition> launchOrder(
            List<ContainerDefinition> defs, ContainerDefinition firelensRouter) {
        if (firelensRouter == null) {
            return defs;
        }
        List<ContainerDefinition> ordered = new ArrayList<>();
        ordered.add(firelensRouter);
        for (ContainerDefinition def : defs) {
            if (def != firelensRouter) {
                ordered.add(def);
            }
        }
        return ordered;
    }

    private FirelensConfigGenerator.Context firelensContext(
            EcsTask task, TaskDefinition taskDef, ContainerDefinition router,
            Map<String, Map<String, String>> logOptions) {
        FirelensConfiguration firelens = router.getFirelensConfiguration();
        Map<String, String> options = firelens.options() != null ? firelens.options() : Map.of();
        boolean metadata = !"false".equalsIgnoreCase(options.get("enable-ecs-log-metadata"));
        String external = null;
        String externalType = options.get("config-file-type");
        if ("file".equals(externalType)) {
            external = options.get("config-file-value");
        } else if ("s3".equals(externalType)) {
            // The agent downloads the object to this fixed path and @INCLUDEs it; Floci
            // writes it there directly with the generated config.
            external = isFluentdRouter(router)
                    ? "/fluentd/etc/external.conf"
                    : "/fluent-bit/etc/external.conf";
        }
        int memoryMb = 0;
        if (router.getMemoryReservation() != null) {
            memoryMb = router.getMemoryReservation();
        } else if (router.getMemory() != null) {
            memoryMb = router.getMemory();
        }
        String cluster = extractTaskId(task.getClusterArn());
        String familyRevision = taskDef.getFamily() + ":" + taskDef.getRevision();
        String networkMode = taskDef.getNetworkMode() != null
                ? taskDef.getNetworkMode().name()
                : NetworkMode.bridge.name();
        return new FirelensConfigGenerator.Context(
                networkMode, metadata, cluster, task.getTaskArn(), familyRevision,
                memoryMb, external, awsEnv.flociEndpoint(), logOptions);
    }

    private String firelensConfig(
            EcsTask task, TaskDefinition taskDef, ContainerDefinition router,
            Map<String, Map<String, String>> logOptions) {
        FirelensConfigGenerator.Context ctx = firelensContext(task, taskDef, router, logOptions);
        return isFluentdRouter(router)
                ? FirelensConfigGenerator.fluentdConfig(ctx)
                : FirelensConfigGenerator.fluentBitConfig(ctx);
    }

    static String firelensVolumeName(EmulatorConfig config, String taskArn) {
        // Keep the host Unix socket path bounded without shortening the ownership labels.
        String identity = ContainerStorageHelper.ownerIdentity(config) + "\n" + taskArn;
        return ContainerStorageHelper.dockerName(null,
                "ecs-firelens-" + Digests.sha256Hex(identity).substring(0, 32));
    }

    private String unixSocketAddress(String volumeName) {
        try {
            String mountpoint = lifecycleManager.getDockerClient()
                    .inspectVolumeCmd(volumeName).exec().getMountpoint();
            if (mountpoint == null || mountpoint.isBlank()) {
                throw new AwsException("ClientException",
                        "FireLens socket volume has no mountpoint: " + volumeName, 500);
            }
            String path = mountpoint.endsWith("/")
                    ? mountpoint + "fluent.sock"
                    : mountpoint + "/fluent.sock";
            if (path.getBytes(StandardCharsets.UTF_8).length > 107) {
                throw new AwsException("ClientException",
                        "FireLens socket path exceeds the Linux Unix socket limit of 107 bytes: " + path, 500);
            }
            return "unix://" + path;
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("ClientException",
                    "unable to resolve FireLens socket path: " + e.getMessage(), 500);
        }
    }

    private LogConfig awsFirelensLogConfig(ContainerDefinition def, String taskId, String socketAddress) {
        LinkedHashMap<String, String> opts = new LinkedHashMap<>();
        opts.put("fluentd-address", socketAddress);
        opts.put("fluentd-async", "true");
        opts.put("fluentd-sub-second-precision", "true");
        opts.put("tag", def.getName() + "-firelens-" + taskId);
        Map<String, String> logOptions = def.getLogConfiguration().options();
        if (logOptions != null && logOptions.get("log-driver-buffer-limit") != null) {
            opts.put("fluentd-buffer-limit", logOptions.get("log-driver-buffer-limit"));
        }
        return new LogConfig(LogConfig.LoggingType.FLUENTD, opts);
    }

    /**
     * Reads a {@code config-file-type=s3} external config from Floci's S3, before any container is
     * created, so a missing object stops the task without leaking a started router.
     *
     * <p>Wording is the ECS agent's, and the error code is ResourceInitializationError so that
     * EcsService passes the message through verbatim as the task's stoppedReason rather than
     * wrapping it in its generic start-failure prefix.
     */
    private String s3ExternalConfig(ContainerDefinition router) {
        FirelensConfiguration firelens = router.getFirelensConfiguration();
        Map<String, String> options = firelens.options() != null ? firelens.options() : Map.of();
        if (!"s3".equals(options.get("config-file-type"))) {
            return null;
        }
        String value = options.get("config-file-value");
        // Registration already rejected a value that is not an S3 object ARN; this covers task
        // definitions stored before that check existed.
        AwsArnUtils.S3ObjectRef ref = AwsArnUtils.parseS3ObjectArn(value);
        if (ref == null) {
            throw firelensS3Failure("unable to parse s3 arn: " + value, 400);
        }
        try {
            S3Object object = s3Service.getObject(ref.bucket(), ref.key());
            return new String(object.getData(), StandardCharsets.UTF_8);
        } catch (AwsException e) {
            throw firelensS3Failure("unable to download s3 config " + ref.key()
                    + " from bucket " + ref.bucket() + ": " + e.getMessage(), e.getHttpStatus());
        }
    }

    /**
     * A task-resource failure that never reaches a client: EcsService catches it and uses the
     * message as the task's stoppedReason, keying off the ResourceInitializationError code to
     * skip its generic "Failed to start:" prefix. The prefix on the message itself is the agent's.
     */
    private static AwsException firelensS3Failure(String detail, int httpStatus) {
        return new AwsException("ResourceInitializationError",
                "Unable to download firelens s3 config file: " + detail, httpStatus);
    }

    private void copyFirelensConfig(
            String containerId, String configText, boolean fluentd, String externalConfig, long backoffMillis) {
        byte[] content = configText.getBytes(StandardCharsets.UTF_8);
        String fileName = fluentd ? "fluent.conf" : "fluent-bit.conf";
        String remotePath = fluentd ? "/fluentd/etc" : "/fluent-bit/etc";
        ByteArrayOutputStream archive = new ByteArrayOutputStream(content.length + 1024);
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(archive)) {
            putTarEntry(tar, fileName, content);
            if (externalConfig != null) {
                putTarEntry(tar, "external.conf", externalConfig.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            throw new AwsException("ClientException",
                    "unable to write FireLens config: " + e.getMessage(), 500);
        }
        byte[] tarBytes = archive.toByteArray();
        RetryingTarCopier.copyArchive(lifecycleManager.getDockerClient(), containerId,
                remotePath, "firelens-config", tarBytes, RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, backoffMillis);
    }

    private static void putTarEntry(TarArchiveOutputStream tar, String name, byte[] content) throws IOException {
        TarArchiveEntry entry = new TarArchiveEntry(name);
        entry.setSize(content.length);
        tar.putArchiveEntry(entry);
        tar.write(content);
        tar.closeArchiveEntry();
    }

    /**
     * Sends a started container of a {@code bridge} task to the task's Service Connect proxy, with the state and
     * address of one inspect, so the two agree. A one-shot container, such as an init container, that is done by then
     * has no address and opens no more connections: it needs no rule.
     */
    private void redirectBridgeContainer(String taskArn, String containerName, String dockerId,
                                         SecurityGroupFirewallManager.Namespace proxy,
                                         List<ServiceConnectAlias> aliases, List<Integer> listenerPorts) {
        String address = null;
        try {
            InspectContainerResponse inspect = lifecycleManager.getDockerClient().inspectContainerCmd(dockerId).exec();
            InspectContainerResponse.ContainerState state = inspect.getState();
            if (state != null && Boolean.FALSE.equals(state.getRunning())) {
                LOG.debugv("Container {0} of ECS task {1} exited before its Service Connect rule was added; it "
                        + "needs none", containerName, taskArn);
                return;
            }
            address = containerIp(inspect);
        } catch (RuntimeException e) {
            LOG.debugv("Could not inspect container {0} of ECS task {1}: {2}", containerName, taskArn,
                    e.getMessage());
        }
        serviceConnectProxy.redirectBridge(taskArn, proxy.helperId(), dockerId, address, aliases,
                proxy.transportAddress(), listenerPorts);
    }

    private String inspectContainerIp(String dockerId) {
        try {
            String address = containerIp(lifecycleManager.getDockerClient().inspectContainerCmd(dockerId).exec());
            if (address != null) {
                return address;
            }
        } catch (Exception e) {
            LOG.warnv("Could not resolve FireLens container IP for {0}: {1}", dockerId, e.getMessage());
        }
        return "127.0.0.1";
    }

    /** The container's address: on the configured network first, then any other but Docker's own, then any. */
    private String containerIp(InspectContainerResponse inspect) {
        Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();
        String configured = config.services().ecs().dockerNetwork().orElse(null);
        if (configured != null && networks.get(configured) != null
                && isUsableIp(networks.get(configured).getIpAddress())) {
            return networks.get(configured).getIpAddress();
        }
        for (Map.Entry<String, ContainerNetwork> entry : networks.entrySet()) {
            if (!isDefaultDockerNetwork(entry.getKey())
                    && isUsableIp(entry.getValue().getIpAddress())) {
                return entry.getValue().getIpAddress();
            }
        }
        for (ContainerNetwork net : networks.values()) {
            if (isUsableIp(net.getIpAddress())) {
                return net.getIpAddress();
            }
        }
        return null;
    }

    /**
     * Issues the task's role credentials and makes sure the endpoint that serves them is up,
     * before any of its containers start.
     *
     * <p>Empty when the task asks for no role, when the feature is off, or when the role cannot be
     * resolved. A security-group protected task is served too: its helper joins the network the
     * proxy holds its address on and takes the task's link-local address (see
     * {@link #prepareNetwork}). A proxy that cannot be established at all throws, since credentials
     * whose endpoint is unreachable would fail later and further from the cause.
     */
    private TaskRoleCredentialEndpoint prepareTaskRoleCredentials(EcsTask task, TaskDefinition taskDef) {
        String taskRoleArn = taskRoleArn(task, taskDef);
        if (taskRoleArn == null || taskRoleArn.isBlank()) {
            return TaskRoleCredentialEndpoint.none();
        }
        if (taskRoleCredentials == null || credentialsProxy == null
                || !config.services().ecs().taskRoleCredentials().enabled()) {
            LOG.debugv("Task {0} asks for role {1}, but ECS task-role credentials are disabled",
                    task.getTaskArn(), taskRoleArn);
            return TaskRoleCredentialEndpoint.none();
        }
        Optional<String> network = containerBuilder.resolveDockerNetwork(config.services().ecs().dockerNetwork());
        if (network.isEmpty()) {
            LOG.warnv("Task {0} asks for role {1}, but no Docker network is configured for ECS tasks, so "
                    + "the credential endpoint has nowhere to listen", task.getTaskArn(), taskRoleArn);
            return TaskRoleCredentialEndpoint.none();
        }
        Optional<String> relativeUri = taskRoleCredentials.issue(
                task.getTaskArn(), taskRoleArn, regionResolver.getAccountId(), Instant.now());
        if (relativeUri.isEmpty()) {
            LOG.warnv("Task {0} asks for role {1}, which could not be resolved; its containers start "
                    + "without AWS_CONTAINER_CREDENTIALS_RELATIVE_URI", task.getTaskArn(), taskRoleArn);
            return TaskRoleCredentialEndpoint.none();
        }
        try {
            credentialsProxy.ensureProxyOn(network.get());
        } catch (RuntimeException e) {
            // The session is already registered at this point but the task will never start, and
            // the launch-failure cleanup below only covers what happens after this method
            // returns. Without this the credentials would stay valid with no task behind them.
            revokeTaskRoleCredentials(task.getTaskArn());
            releaseTaskLinkLocalAddresses(task.getTaskArn());
            throw e;
        }
        return new TaskRoleCredentialEndpoint(relativeUri.get(), network.get());
    }

    /** The role RunTask's {@code overrides.taskRoleArn} names, else the task definition's. */
    private static String taskRoleArn(EcsTask task, TaskDefinition taskDef) {
        TaskOverride overrides = task.getOverrides();
        if (overrides != null && overrides.getTaskRoleArn() != null && !overrides.getTaskRoleArn().isBlank()) {
            return overrides.getTaskRoleArn();
        }
        return taskDef.getTaskRoleArn();
    }

    /**
     * Invalidates a task's credentials. Safe whenever the task is going away, and deliberately
     * not conditional on cleanup having succeeded: a stopping task keeping usable credentials is
     * worse than one whose containers are slow to disappear.
     */
    private void revokeTaskRoleCredentials(String taskArn) {
        if (taskRoleCredentials != null) {
            taskRoleCredentials.revoke(taskArn);
        }
    }

    /**
     * Returns a task's addresses to the pool. Unlike the credentials above, this is only safe
     * once its containers are actually gone: a container that outlived a failed removal still
     * holds its address on the network, and handing the same one to the next task would make
     * which container answers depend on ARP. An address left reserved is the cheaper mistake,
     * the range is a /16 and a restart clears it.
     */
    private void releaseTaskLinkLocalAddresses(String taskArn) {
        if (linkLocalAddresses != null) {
            linkLocalAddresses.releaseAll(taskArn);
        }
    }

    /**
     * What a task's containers need to reach the credential endpoint: the relative URI to publish
     * to them, and the network to give each of them, or the helper of a task sharing one namespace,
     * an address on. Both are set or neither is,
     * which {@link #vending()} answers. Absence is a null rather than an {@code Optional} field,
     * which this codebase does not use.
     */
    private record TaskRoleCredentialEndpoint(String relativeUri, String network) {
        static TaskRoleCredentialEndpoint none() {
            return new TaskRoleCredentialEndpoint(null, null);
        }

        /** Whether this task gets credentials at all: both fields are set, or neither is. */
        boolean vending() {
            return relativeUri != null;
        }
    }

    /**
     * Tears down the firewall registration of a protected task. The ENI itself outlives this:
     * it belongs to the task, not to its containers, and {@link #releaseTaskNetwork} frees it when
     * the task reaches STOPPED.
     */
    private void cleanupProtectedNetwork(EcsTaskHandle handle) {
        if (firewallManager != null && handle.getNetworkInterfaceId() != null) {
            firewallManager.unregister(handle.getNetworkInterfaceId());
        }
    }

    private void finalizeLogStream(EcsTaskHandle handle, String dockerId) {
        Closeable logStream = handle.removeLogStream(dockerId);
        if (logStream != null) {
            lifecycleManager.closeLogStreamAfterContainerStop(logStream);
        }
    }

    /**
     * Returns the exit code of a container that has already stopped, or {@code null}
     * if the container is still running or its state cannot be determined.
     * A missing container (externally removed) is treated as a clean exit (code 0).
     */
    public Integer getExitCodeIfStopped(String dockerId) {
        try {
            InspectContainerResponse inspect = lifecycleManager.getDockerClient().inspectContainerCmd(dockerId).exec();
            if (Boolean.TRUE.equals(inspect.getState().getRunning())) {
                return null;
            }
            Long code = inspect.getState().getExitCodeLong();
            return code != null ? code.intValue() : null;
        } catch (NotFoundException e) {
            return 0;
        } catch (Exception e) {
            LOG.debugv("Could not inspect container {0}: {1}", dockerId, e.getMessage());
            return null;
        }
    }

    private List<String> buildEnvVars(ContainerDefinition def, ContainerOverride override, String region,
                                      LaunchType launchType, String metadataId, boolean vendingTaskRoleCredentials) {
        // AWS SDK baseline (endpoint + region + credentials) first so the task can reach the
        // emulator, then the task-def environment, then task-def secrets, then the override
        // environment. Later entries win on key conflict, so an explicit task-def value or
        // secret is never clobbered by the baseline.
        Map<String, String> envMap = new LinkedHashMap<>();
        for (String kv : awsEnv.sdkBaselineEnv(region, Optional.empty())) {
            int eq = kv.indexOf('=');
            if (eq > 0) {
                envMap.put(kv.substring(0, eq), kv.substring(eq + 1));
            }
        }
        if (launchType == LaunchType.FARGATE || launchType == LaunchType.EC2) {
            envMap.put("AWS_EXECUTION_ENV", "AWS_ECS_" + launchType.name());
        } else if (launchType == null) {
            LOG.debugv("Skipping the AWS_EXECUTION_ENV default for container {0} because its task has no launch type",
                    def.getName());
        }
        if (vendingTaskRoleCredentials) {
            // The SDK credential chain reads the environment before the container-credentials
            // endpoint (botocore resolves env_provider ahead of container_provider), so leaving
            // the baseline keys in place would silently shadow the task role with Floci's own
            // credentials and the role would never be used. Real ECS does not put these in a
            // task container either. Removed before the task's own environment is applied, so a
            // task that deliberately sets its own credentials still keeps them.
            BASELINE_CREDENTIAL_KEYS.forEach(envMap::remove);
        }
        // The task metadata endpoint, which an application, the ECS SDK integrations and the
        // aws-for-fluent-bit init process all read from this variable.
        String flociEndpoint = awsEnv.flociEndpoint();
        if (metadataId != null && flociEndpoint != null) {
            envMap.put("ECS_CONTAINER_METADATA_URI_V4", flociEndpoint + "/v4/" + metadataId);
        }
        if (def.getEnvironment() != null) {
            for (KeyValuePair kv : def.getEnvironment()) {
                envMap.put(kv.name(), kv.value());
            }
        }
        if (def.getSecrets() != null) {
            for (Secret secret : def.getSecrets()) {
                envMap.put(secret.name(), resolveSecretValue(secret.valueFrom(), region));
            }
        }
        if (override != null && override.getEnvironment() != null) {
            for (KeyValuePair kv : override.getEnvironment()) {
                envMap.put(kv.name(), kv.value());
            }
        }
        List<String> envVars = new ArrayList<>();
        for (Map.Entry<String, String> entry : envMap.entrySet()) {
            envVars.add(entry.getKey() + "=" + entry.getValue());
        }
        return envVars;
    }

    private Map<String, ContainerOverride> overridesByName(List<ContainerOverride> containerOverrides) {
        Map<String, ContainerOverride> overrides = new LinkedHashMap<>();
        if (containerOverrides == null) {
            return overrides;
        }
        for (ContainerOverride override : containerOverrides) {
            if (override.getName() != null) {
                overrides.put(override.getName(), override);
            }
        }
        return overrides;
    }

    private String resolveSecretValue(String valueFrom, String region) {
        // A full ARN carries its own region; use it so cross-region references resolve
        // against the right store instead of the task's region. Bare SSM names fall back
        // to the task region.
        String secretRegion = arnRegion(valueFrom, region);
        String value;
        String jsonKey = null;
        try {
            if (AwsArnUtils.isArnFor(valueFrom, "secretsmanager")) {
                // The valueFrom may carry the ECS selector suffix
                // (:json-key:version-stage:version-id); the parser strips it so the base ARN
                // reaches SecretsManagerService intact, keeping its partial-ARN fallback working.
                SecretsManagerSelector selector = SecretsManagerSelector.parse(valueFrom);
                jsonKey = selector.jsonKey();
                SecretVersion secret = secretsManagerService.getSecretValue(selector.secretId(),
                        selector.versionId(), selector.versionStage(), secretRegion);
                value = secret == null ? null : secret.getSecretString();
            } else {
                Parameter parameter = ssmService.getParameter(valueFrom, secretRegion);
                value = parameter == null ? null : parameter.getValue();
            }
        } catch (AwsException e) {
            throw resourceInitializationError(valueFrom, e.getMessage(), e.getHttpStatus());
        }
        if (value == null) {
            // A Secrets Manager secret stored as SecretBinary (no SecretString) has no string
            // value to inject as an env var. Real AWS fails the task launch rather than starting
            // the container with a missing value, so surface the same ResourceInitializationError
            // instead of emitting a literal "NAME=null". Checked before JSON extraction: the real
            // agent nil-derefs on this input, so failing cleanly is a deliberate improvement.
            throw resourceInitializationError(valueFrom, "secret value is not a string", 400);
        }
        if (jsonKey != null) {
            try {
                value = SecretsManagerSelector.extractJsonKey(value, jsonKey);
            } catch (AwsException e) {
                throw resourceInitializationError(valueFrom, e.getMessage(), e.getHttpStatus());
            }
        }
        return value;
    }

    // The error code is ResourceInitializationError, not the underlying store's code: this
    // exception never reaches a client (it is caught in EcsService and rendered as the task's
    // stoppedReason), and EcsService keys off this code to pass the reason through as AWS's
    // exact wording rather than wrapping it in the generic "Failed to start:" prefix.
    private AwsException resourceInitializationError(String valueFrom, String detail, int httpStatus) {
        return new AwsException("ResourceInitializationError",
                "ResourceInitializationError: unable to pull secrets or registry auth: "
                        + valueFrom + ": " + detail,
                httpStatus);
    }

    /** The region embedded in an ARN {@code valueFrom} (4th segment), or {@code taskRegion} for a bare name. */
    private String arnRegion(String valueFrom, String taskRegion) {
        if (AwsArnUtils.looksLikeArn(valueFrom)) {
            String[] parts = valueFrom.split(":", 5);
            if (parts.length >= 4 && !parts[3].isBlank()) {
                return parts[3];
            }
        }
        return taskRegion;
    }

    /**
     * Resolves the host address at which a running task container is reachable from the
     * Floci process — used to register the container as an ELBv2 target.
     * <p>
     * Native mode: the container's port is published to a host port, reachable at
     * {@code 127.0.0.1}. Floci-in-Docker mode: the container is reached by its IP on the
     * shared Docker network. Returns {@code 127.0.0.1} as a safe fallback.
     */
    public String resolveContainerHost(Container container) {
        if (!containerDetector.isRunningInContainer()) {
            return "127.0.0.1";
        }
        return dockerNetworkAddress(container).orElse("127.0.0.1");
    }

    /**
     * The address another task container reaches this one at: its IP on the Docker network it
     * joined, whether Floci itself runs natively or in Docker. A task in a security-group
     * protected namespace has no network of its own, so the namespace holder's address is the one
     * it answers on.
     *
     * <p>This is deliberately not the task ENI address. One task container holds that address on
     * the VPC's Docker network, when VPC networks are enabled, but peers outside that VPC reach the
     * task on the network its container was created on, so that address is the one returned.
     *
     * @return the address, or empty when the container has not started or Docker cannot say
     */
    public Optional<String> resolvePeerAddress(Container container) {
        if (container == null || container.getDockerId() == null || container.getDockerId().isBlank()) {
            return Optional.empty();
        }
        return dockerNetworkAddress(container);
    }

    private Optional<String> dockerNetworkAddress(Container container) {
        String dockerId = container.getDockerId();
        if (dockerId == null || dockerId.isBlank()) {
            return Optional.empty();
        }
        try {
            InspectContainerResponse inspect = lifecycleManager.getDockerClient().inspectContainerCmd(dockerId).exec();
            String networkMode = inspect.getHostConfig() == null ? null : inspect.getHostConfig().getNetworkMode();
            if (networkMode != null && networkMode.startsWith("container:")) {
                inspect = lifecycleManager.getDockerClient()
                        .inspectContainerCmd(networkMode.substring("container:".length())).exec();
            }
            Map<String, ContainerNetwork> networks = inspect.getNetworkSettings().getNetworks();

            // A container can be on multiple networks; getNetworks() is unordered.
            // Pick an IP that the Floci/ELBv2 process can actually route to:
            // 1. the network ECS containers join: the configured one, or the one Floci runs on;
            // 2. otherwise the network the container was created on, rather than the VPC
            //    network an awsvpc task also joins at its ENI address;
            // 3. otherwise any user-defined network in preference to the default bridge;
            // 4. otherwise the first non-blank IP.
            String configured = containerBuilder.resolveDockerNetwork(config.services().ecs().dockerNetwork())
                    .orElse(null);
            if (configured != null && !configured.isBlank()) {
                ContainerNetwork net = networks.get(configured);
                if (net != null && isUsableIp(net.getIpAddress())) {
                    return Optional.of(net.getIpAddress());
                }
            }
            String ownNetwork = inspect.getHostConfig() == null ? null : inspect.getHostConfig().getNetworkMode();
            ContainerNetwork own = ownNetwork == null ? null
                    : networks.get("default".equals(ownNetwork) ? "bridge" : ownNetwork);
            if (own != null && isUsableIp(own.getIpAddress())) {
                return Optional.of(own.getIpAddress());
            }
            for (Map.Entry<String, ContainerNetwork> entry : networks.entrySet()) {
                if (!isDefaultDockerNetwork(entry.getKey())
                        && isUsableIp(entry.getValue().getIpAddress())) {
                    return Optional.of(entry.getValue().getIpAddress());
                }
            }
            for (ContainerNetwork net : networks.values()) {
                if (isUsableIp(net.getIpAddress())) {
                    return Optional.of(net.getIpAddress());
                }
            }
        } catch (Exception e) {
            LOG.warnv("Could not resolve container IP for {0}: {1}", dockerId, e.getMessage());
        }
        return Optional.empty();
    }

    private static boolean isUsableIp(String ip) {
        return ip != null && !ip.isBlank();
    }

    private static boolean isDefaultDockerNetwork(String name) {
        return "bridge".equals(name) || "host".equals(name) || "none".equals(name);
    }

    private List<NetworkBinding> resolveNetworkBindings(String dockerId, ContainerDefinition def) {
        List<NetworkBinding> bindings = new ArrayList<>();
        if (def.getPortMappings() == null || def.getPortMappings().isEmpty()) {
            return bindings;
        }

        DockerClient dockerClient = lifecycleManager.getDockerClient();
        InspectContainerResponse inspect = dockerClient.inspectContainerCmd(dockerId).exec();
        Map<ExposedPort, Ports.Binding[]> portBindingsMap = inspect.getNetworkSettings().getPorts().getBindings();

        for (PortMapping pm : def.getPortMappings()) {
            ExposedPort ep = ExposedPort.tcp(pm.containerPort());
            Ports.Binding[] binding = portBindingsMap.get(ep);
            int hostPort = pm.containerPort();
            String bindIp = "0.0.0.0";

            if (binding != null && binding.length > 0) {
                hostPort = Integer.parseInt(binding[0].getHostPortSpec());
                if (binding[0].getHostIp() != null && !binding[0].getHostIp().isBlank()) {
                    bindIp = binding[0].getHostIp();
                }
            }

            bindings.add(new NetworkBinding(bindIp, pm.containerPort(), hostPort, pm.protocol()));
        }
        return bindings;
    }

    public boolean isLaunching(String metadataId) {
        return launchingMetadataIds.contains(metadataId);
    }

    /**
     * Swaps each container built so far into the task's list by name, keeping the placeholders of the
     * rest, so a container a later one's dependsOn waits for can read its metadata while the launch
     * waits, and the task still lists every container of its definition.
     */
    static void publishBuiltContainers(EcsTask task, List<Container> built) {
        Map<String, Container> byName = new LinkedHashMap<>();
        if (task.getContainers() != null) {
            task.getContainers().forEach(container -> byName.put(container.getName(), container));
        }
        for (Container container : built) {
            Container placeholder = byName.get(container.getName());
            if (placeholder != null) {
                if (container.getNetworkInterfaces() == null) {
                    container.setNetworkInterfaces(placeholder.getNetworkInterfaces());
                }
                if (container.getManagedAgents() == null) {
                    container.setManagedAgents(placeholder.getManagedAgents());
                }
            }
            byName.put(container.getName(), container);
        }
        task.setContainers(new ArrayList<>(byName.values()));
    }

    private Container buildContainer(String taskArn, ContainerDefinition def, String dockerId,
                                     List<NetworkBinding> networkBindings, String region,
                                     String metadataId) {
        Container container = new Container();
        container.setTaskArn(taskArn);
        container.setName(def.getName());
        container.setImage(def.getImage());
        container.setLastStatus("RUNNING");
        container.setNetworkBindings(networkBindings);
        container.setDockerId(dockerId);
        container.setRuntimeId(dockerId);
        container.setMetadataId(metadataId);
        container.setHealthStatus(def.getHealthCheck() != null ? "UNKNOWN" : null);
        if (def.getCpu() != null) {
            container.setCpu(String.valueOf(def.getCpu()));
        }
        if (def.getMemory() != null) {
            container.setMemory(String.valueOf(def.getMemory()));
        }
        if (def.getMemoryReservation() != null) {
            container.setMemoryReservation(String.valueOf(def.getMemoryReservation()));
        }
        container.setContainerArn(regionResolver.buildArn("ecs", region,
                "container/" + extractTaskId(taskArn) + "/" + def.getName()));
        applyLaunchTimestamps(container, dockerId);
        return container;
    }

    /**
     * Stamps the container with Docker's own create and start times. A task's containers start one
     * at a time, holding for each other's {@code dependsOn} conditions, so these are the container's
     * and not the task's.
     */
    private void applyLaunchTimestamps(Container container, String dockerId) {
        InspectContainerResponse inspect = inspectOrNull(dockerId);
        if (inspect == null) {
            return;
        }
        container.setCreatedAt(dockerTimestamp(inspect.getCreated()));
        if (inspect.getState() != null) {
            container.setStartedAt(dockerTimestamp(inspect.getState().getStartedAt()));
        }
    }

    /**
     * When a container that has already stopped finished. Read before the container is removed,
     * since the daemon forgets it afterwards.
     */
    public Instant getFinishedAtIfStopped(String dockerId) {
        InspectContainerResponse inspect = inspectOrNull(dockerId);
        if (inspect == null || inspect.getState() == null
                || Boolean.TRUE.equals(inspect.getState().getRunning())) {
            return null;
        }
        return dockerTimestamp(inspect.getState().getFinishedAt());
    }

    private InspectContainerResponse inspectOrNull(String dockerId) {
        try {
            return lifecycleManager.getDockerClient().inspectContainerCmd(dockerId).exec();
        } catch (Exception e) {
            LOG.debugv("Could not inspect container {0}: {1}", dockerId, e.getMessage());
            return null;
        }
    }

    /** A Docker RFC 3339 timestamp, or null for its zero value, which means "never happened". */
    private static Instant dockerTimestamp(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            Instant instant = Instant.parse(value);
            return instant.isAfter(DOCKER_ZERO_TIMESTAMP) ? instant : null;
        } catch (DateTimeParseException e) {
            LOG.debugv("Docker reported an unreadable timestamp {0}: {1}", value, e.getMessage());
            return null;
        }
    }

    private static String extractTaskId(String arn) {
        if (arn == null) {
            return "";
        }
        int slash = arn.lastIndexOf('/');
        return slash >= 0 ? arn.substring(slash + 1) : arn;
    }

    /**
     * Materialises an EFS-configured task volume as a shared local Docker named volume scoped to
     * both the file system and the mount's effective root (see {@link #efsVolumeToken}), then
     * initialises the volume root's POSIX ownership to emulate the EFS access point's
     * RootDirectory.CreationInfo and PosixUser. Missing access point metadata falls back to
     * {@code floci.storage.efs}. Identity is emulated by changing the container's user and groups.
     */
    private void mountEfsVolume(ContainerBuilder.Builder specBuilder, EfsVolumeConfiguration efs, MountPoint mp,
                                String region) {
        String efsVolumeName = efsVolumeName(efs.fileSystemId(), efs.accessPointId(), efs.rootDirectory());
        EfsVolumeMount.attach(specBuilder, lifecycleManager, config.storage().efs(), resolveEfsAccessPoint(efs, region),
                efsVolumeName, mp.containerPath(), Boolean.TRUE.equals(mp.readOnly()));
    }

    private AccessPointDescription resolveEfsAccessPoint(EfsVolumeConfiguration efs, String region) {
        if (efs.accessPointId() == null || efs.accessPointId().isBlank()) {
            return null;
        }
        List<AccessPointDescription> accessPoints = efsService != null
                ? efsService.describeAccessPoints(region, null, efs.accessPointId()) : List.of();
        if (accessPoints.isEmpty()) {
            LOG.warnv("EFS access point {0} metadata unavailable in region {1}; using floci.storage.efs fallback",
                    efs.accessPointId(), region);
            return null;
        }
        AccessPointDescription accessPoint = accessPoints.getFirst();
        if (!efs.fileSystemId().equals(accessPoint.getFileSystemId())) {
            throw new AwsException("ClientException",
                    "EFS access point " + efs.accessPointId() + " does not belong to file system " + efs.fileSystemId(),
                    400);
        }
        return accessPoint;
    }

    /**
     * Name of the local Docker named volume backing an EFS-configured task volume, scoped to
     * both the file system and the mount's effective root so two mounts of the same file system
     * with a different {@code rootDirectory}/{@code accessPointId} land on isolated volumes
     * while identical configurations keep sharing one, matching how AWS scopes an EFS mount to
     * a subpath. When {@code accessPointId} is set, it determines the effective root: on real
     * AWS an access point's own root directory takes precedence over any {@code rootDirectory}
     * on the volume.
     */
    static String efsVolumeToken(String fileSystemId, String accessPointId, String rootDirectory) {
        if (accessPointId != null && !accessPointId.isBlank()) {
            return "efs-" + fileSystemId + "-" + Digests.sha256Hex("accessPoint:" + accessPointId);
        }
        String normalizedRoot = normalizeRootDirectory(rootDirectory);
        if ("/".equals(normalizedRoot)) {
            return "efs-" + fileSystemId;
        }
        return "efs-" + fileSystemId + "-" + Digests.sha256Hex(normalizedRoot);
    }

    /**
     * The volume name for {@link #efsVolumeToken}. EFS volumes hold user data but carry no
     * persisted-name record, so probe: one created before the {@code floci-aws-} migration keeps
     * its legacy name, and its data, forever. Only when no legacy volume exists is the current
     * name used. The probe stays indefinitely; it is what makes upgrades across several versions
     * safe.
     */
    private String efsVolumeName(String fileSystemId, String accessPointId, String rootDirectory) {
        String token = efsVolumeToken(fileSystemId, accessPointId, rootDirectory);
        String legacyName = ContainerStorageHelper.legacyDockerName(config, token);
        if (lifecycleManager.volumeExists(legacyName)) {
            return legacyName;
        }
        return ContainerStorageHelper.dockerName(config, token);
    }

    /**
     * Canonicalises a {@code rootDirectory} path so syntactically different but equivalent
     * paths (missing/blank, a missing leading slash, repeated slashes, a trailing slash) resolve
     * to the same effective root instead of silently splitting shared storage across local
     * volumes that AWS would treat as identical.
     */
    private static String normalizeRootDirectory(String rootDirectory) {
        if (rootDirectory == null || rootDirectory.isBlank()) {
            return "/";
        }
        String collapsed = rootDirectory.trim().replaceAll("/+", "/");
        if (collapsed.length() > 1 && collapsed.endsWith("/")) {
            collapsed = collapsed.substring(0, collapsed.length() - 1);
        }
        return collapsed.startsWith("/") ? collapsed : "/" + collapsed;
    }

    /**
     * Refuses a device whose host path {@link HostVolumePolicy} does not allow, as it refuses a host
     * volume: by default, unless {@code floci.services.ecs.host-volume-roots} holds it or
     * {@code floci.services.ecs.allow-unsafe-host-volumes} is set. A device hands the container the
     * host's hardware directly, so it is no less exposed than a bind mount.
     */
    public void checkDeviceHostPaths(ContainerDefinition def) {
        for (String hostPath : EcsLinuxParameters.deviceHostPaths(def)) {
            hostVolumePolicy.validate(hostPath, HostVolumePolicy.DEVICE_HOST_PATH);
        }
    }
}
