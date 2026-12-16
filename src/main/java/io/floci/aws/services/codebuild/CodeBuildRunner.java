package io.floci.aws.services.codebuild;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ContainerTeardown;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.FileTrees;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.core.common.docker.RunLabelledContainers;
import io.floci.aws.core.common.docker.StreamingDocker;
import io.floci.aws.services.codebuild.BuildspecParser.ParsedArtifacts;
import io.floci.aws.services.codebuild.BuildspecParser.ParsedBuildspec;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codebuild.model.BuildPhase;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcContainerLeases;
import io.floci.aws.services.ec2.VpcDependencyProvider;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssm.model.Parameter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

@ApplicationScoped
public class CodeBuildRunner implements ContainerTeardown, VpcDependencyProvider {

    /** The label naming the Floci process that created a build container, set by {@link #buildLabels}. */
    static final String RUN_LABEL = "io.floci.codebuild.run";

    private static final Logger LOG = Logger.getLogger(CodeBuildRunner.class);
    private static final int FAILURE_OUTPUT_CHARS = 512;

    private final DockerClient dockerClient;
    /** Carries a phase's output, a stream that stays open for as long as the phase runs. */
    private final DockerClient streamingDockerClient;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final S3Service s3Service;
    private final SsmService ssmService;
    private final SecretsManagerService secretsManagerService;
    private final EmulatorConfig config;
    private final ContainerDetector containerDetector;
    private final RegionResolver regionResolver;
    private final ContainerReachableEndpoint containerEndpoint;
    /** The VPC address each running build's container holds, given back once the container is gone. */
    private final VpcContainerLeases vpcLeases;
    /** This run's build containers, so a later run knows the ones a crash leaves for leftovers. */
    private final RunLabelledContainers runContainers;
    private final CodeBuildRoleCredentials roleCredentials;

    private final ConcurrentHashMap<String, String> runningContainers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicBoolean> stopFlags = new ConcurrentHashMap<>();

    @Inject
    public CodeBuildRunner(DockerClient dockerClient,
                           @StreamingDocker DockerClient streamingDockerClient,
                           ContainerBuilder containerBuilder,
                           ContainerLifecycleManager lifecycleManager,
                           ContainerLogStreamer logStreamer,
                           S3Service s3Service,
                           SsmService ssmService,
                           SecretsManagerService secretsManagerService,
                           EmulatorConfig config,
                           ContainerDetector containerDetector,
                           RegionResolver regionResolver,
                           ContainerReachableEndpoint containerEndpoint,
                           Ec2Service ec2Service,
                           CodeBuildRoleCredentials roleCredentials) {
        this.dockerClient = dockerClient;
        this.streamingDockerClient = streamingDockerClient;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.s3Service = s3Service;
        this.ssmService = ssmService;
        this.secretsManagerService = secretsManagerService;
        this.config = config;
        this.containerDetector = containerDetector;
        this.regionResolver = regionResolver;
        this.containerEndpoint = containerEndpoint;
        this.vpcLeases = new VpcContainerLeases(ec2Service, "CodeBuild build", () -> dockerClient);
        this.runContainers = new RunLabelledContainers(lifecycleManager, config, "codebuild", RUN_LABEL, LOG);
        this.roleCredentials = roleCredentials;
    }

    /**
     * Stops the containers of all in-flight builds on emulator shutdown; without this
     * they outlive the process as orphans. Build state is transient, so there is no
     * persisted status to update.
     */
    @Override
    public void stopManagedContainers() {
        for (Map.Entry<String, String> entry : new LinkedHashMap<>(runningContainers).entrySet()) {
            if (runningContainers.remove(entry.getKey(), entry.getValue())) {
                try {
                    lifecycleManager.stopAndRemove(entry.getValue(), null);
                    vpcLeases.releaseIfGone(entry.getValue());
                } catch (Exception e) {
                    LOG.warnv("Failed to stop CodeBuild container for build {0} on shutdown: {1}",
                            entry.getKey(), e.getMessage());
                }
            }
        }
    }

    public void startBuild(String region, Build build, Project project, String buildspecOverride) {
        String executionId = build.getArn();
        AtomicBoolean stopFlag = new AtomicBoolean(false);
        stopFlags.put(executionId, stopFlag);
        Thread.ofVirtual().start(() -> runBuild(region, build, project, buildspecOverride, stopFlag, executionId));
    }

    public void stopBuild(String executionId) {
        AtomicBoolean flag = stopFlags.get(executionId);
        if (flag != null) {
            flag.set(true);
        }
        String containerId = runningContainers.get(executionId);
        if (containerId != null) {
            try {
                dockerClient.stopContainerCmd(containerId).withTimeout(5).exec();
            } catch (Exception e) {
                LOG.debugv("Error stopping build container {0}: {1}", containerId, e.getMessage());
            }
        }
    }

    private void runBuild(String region, Build build, Project project,
                          String buildspecOverride, AtomicBoolean stopFlag, String executionId) {
        String buildId = build.getId();
        Path workspace = null;
        String containerId = null;
        Closeable logHandle = null;

        try {
            // SUBMITTED
            beginPhase(build, "SUBMITTED");
            completePhase(build, "SUBMITTED", "SUCCEEDED");

            if (stopFlag.get()) { finishStopped(build); return; }

            // QUEUED
            beginPhase(build, "QUEUED");
            completePhase(build, "QUEUED", "SUCCEEDED");

            if (stopFlag.get()) { finishStopped(build); return; }

            // PROVISIONING: the build's own session of its project's service role, before
            // anything of its buildspec runs.
            beginPhase(build, "PROVISIONING");
            build.setCurrentPhase("PROVISIONING");
            workspace = Files.createTempDirectory("floci-codebuild-");
            Optional<String> network = containerBuilder.resolveDockerNetwork(config.services().codebuild().dockerNetwork());
            CodeBuildRoleCredentials.BuildCredentials credentials;
            try {
                credentials = roleCredentials.provision(executionId, buildId, project.getServiceRole(),
                        accountOf(project), network);
            } catch (CodeBuildRoleCredentials.RoleNotFoundException e) {
                completePhaseWithError(build, "PROVISIONING", "FAILED", "CLIENT_ERROR", e.getMessage());
                finishFailed(build);
                return;
            } catch (RuntimeException e) {
                completePhaseWithError(build, "PROVISIONING", "FAILED", "FAULT_ERROR", e.getMessage());
                throw e;
            }
            completePhase(build, "PROVISIONING", "SUCCEEDED");

            if (stopFlag.get()) { finishStopped(build); return; }

            // DOWNLOAD_SOURCE
            beginPhase(build, "DOWNLOAD_SOURCE");
            build.setCurrentPhase("DOWNLOAD_SOURCE");

            String buildspecContent;
            try {
                buildspecContent = resolveAndAcquireSource(region, build, project, buildspecOverride, workspace);
            } catch (AwsException e) {
                completePhaseWithError(build, "DOWNLOAD_SOURCE", "FAILED", e.getMessage());
                finishFailed(build);
                return;
            }

            ParsedBuildspec buildspec;
            try {
                buildspec = BuildspecParser.parse(buildspecContent);
            } catch (AwsException e) {
                completePhaseWithError(build, "DOWNLOAD_SOURCE", "FAILED", e.getMessage());
                finishFailed(build);
                return;
            }

            completePhase(build, "DOWNLOAD_SOURCE", "SUCCEEDED");

            if (stopFlag.get()) { finishStopped(build); return; }

            String logGroup = "/aws/codebuild/" + project.getName();
            String logStream = logStreamer.generateLogStreamName(buildId.replace(":", "/"));
            // The build runs on a thread of its own after StartBuild returned, where no request names an account, so
            // its log group and stream are put in the project's account explicitly rather than the default one.
            String accountId = accountOf(project);

            String image = build.getEnvironment() != null && build.getEnvironment().getImage() != null
                    ? build.getEnvironment().getImage()
                    : project.getEnvironment().getImage();

            // The build's environment was fixed and checked at StartBuild; the project may have changed since.
            boolean privileged = build.getEnvironment() != null
                    && Boolean.TRUE.equals(build.getEnvironment().getPrivilegedMode());

            Map<String, Object> logsMap = new HashMap<>();
            logsMap.put("groupName", logGroup);
            logsMap.put("streamName", logStream);
            logsMap.put("cloudWatchLogsArn", AwsArnUtils.Arn.of("logs", region, accountId, "log-group:" + logGroup + ":log-stream:" + logStream).toString());
            build.setLogs(logsMap);

            List<String> envList = buildEnvList(region, build, project, buildspec, logStream, credentials.env());

            // Keep the container alive so each phase can be run with docker exec.
            // No bind mount needed — source and artifacts are transferred with docker cp.
            ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                    .withCmd(List.of("sh", "-c", "tail -f /dev/null"))
                    .withEnv(envList)
                    .withDockerNetwork(config.services().codebuild().dockerNetwork())
                    .withEmbeddedDns()
                    .withHostDockerInternalOnLinux()
                    .withPrivileged(privileged)
                    .withLogRotation()
                    .withLabels(buildLabels(buildId, region));
            // Its own address in 169.254.0.0/16, without which the container has no route to the
            // credentials endpoint's 169.254.170.2.
            if (credentials.linkLocalAddress() != null) {
                specBuilder.withLinkLocalIp(credentials.linkLocalAddress());
            }
            ContainerSpec spec = specBuilder.build();

            // Build state does not outlive the process, so a crash's build containers have nothing left to finish.
            runContainers.removeLeftovers();
            ContainerLifecycleManager.ContainerInfo info = lifecycleManager.createAndStart(spec);
            containerId = info.containerId();
            runningContainers.put(executionId, containerId);
            joinVpcNetwork(region, build, containerId);

            logHandle = logStreamer.attachForAccount(accountId, containerId, logGroup, logStream, region,
                    "codebuild:" + buildId);
            // The container's own log is its idle main process; the buildspec commands run as execs, whose output
            // reaches the build's stream only through a callback of their own, one per phase.
            Supplier<ResultCallback.Adapter<Frame>> phaseLog =
                    () -> logStreamer.execLineCallbackForAccount(accountId, logGroup, logStream, region,
                            "codebuild:" + buildId);

            String containerSrcDir = "/codebuild/output/src/src";
            int timeoutMinutes = build.getTimeoutInMinutes() != null ? build.getTimeoutInMinutes() : 60;
            boolean buildFailed = false;

            // createAndStart returns as soon as the container's entrypoint process is
            // running, which can be before any startup command would finish. Create the
            // working directory with an explicit, awaited exec (run from "/", which always
            // exists) so the source copy, the phase execs that chdir into it, and the final
            // artifact copy can never race against container startup.
            PhaseResult workDirResult = runPhase(containerId, "/", envList,
                    List.of("mkdir -p " + containerSrcDir), timeoutMinutes, stopFlag, null);
            if (workDirResult.stopped()) { finishStopped(build); return; }
            if (workDirResult.failed()) {
                throw new IllegalStateException("Could not create build working directory "
                        + containerSrcDir + ": " + workDirResult.errorMessage());
            }

            // Copy downloaded source files into the container (no-op for NO_SOURCE builds)
            try {
                copySourceToContainer(containerId, workspace, containerSrcDir);
            } catch (RuntimeException e) {
                if (stopFlag.get()) { finishStopped(build); return; }
                completePhaseWithError(build, "DOWNLOAD_SOURCE", "FAILED", e.getMessage());
                throw e;
            }

            // INSTALL
            if (stopFlag.get()) { finishStopped(build); return; }
            beginPhase(build, "INSTALL");
            build.setCurrentPhase("INSTALL");
            PhaseResult installResult = runPhase(containerId, containerSrcDir, envList,
                    buildspec.installCommands(), timeoutMinutes, stopFlag, phaseLog.get());
            if (installResult.stopped()) { finishStopped(build); return; }
            if (installResult.failed()) {
                completePhaseWithError(build, "INSTALL", "FAILED", installResult.errorMessage());
                buildFailed = true;
            } else {
                completePhase(build, "INSTALL", "SUCCEEDED");
            }

            // PRE_BUILD
            if (!buildFailed) {
                if (stopFlag.get()) { finishStopped(build); return; }
                beginPhase(build, "PRE_BUILD");
                build.setCurrentPhase("PRE_BUILD");
                PhaseResult preBuildResult = runPhase(containerId, containerSrcDir, envList,
                        buildspec.preBuildCommands(), timeoutMinutes, stopFlag, phaseLog.get());
                if (preBuildResult.stopped()) { finishStopped(build); return; }
                if (preBuildResult.failed()) {
                    completePhaseWithError(build, "PRE_BUILD", "FAILED", preBuildResult.errorMessage());
                    buildFailed = true;
                } else {
                    completePhase(build, "PRE_BUILD", "SUCCEEDED");
                }
            } else {
                skipPhase(build, "PRE_BUILD");
            }

            // BUILD
            if (!buildFailed) {
                if (stopFlag.get()) { finishStopped(build); return; }
                beginPhase(build, "BUILD");
                build.setCurrentPhase("BUILD");
                PhaseResult buildResult = runPhase(containerId, containerSrcDir, envList,
                        buildspec.buildCommands(), timeoutMinutes, stopFlag, phaseLog.get());
                if (buildResult.stopped()) { finishStopped(build); return; }
                if (buildResult.failed()) {
                    completePhaseWithError(build, "BUILD", "FAILED", buildResult.errorMessage());
                    buildFailed = true;
                } else {
                    completePhase(build, "BUILD", "SUCCEEDED");
                }
            } else {
                skipPhase(build, "BUILD");
            }

            // POST_BUILD — always runs unless container was killed
            if (stopFlag.get()) { finishStopped(build); return; }
            beginPhase(build, "POST_BUILD");
            build.setCurrentPhase("POST_BUILD");
            PhaseResult postBuildResult = runPhase(containerId, containerSrcDir, envList,
                    buildspec.postBuildCommands(), timeoutMinutes, stopFlag, phaseLog.get());
            if (postBuildResult.stopped()) { finishStopped(build); return; }
            if (postBuildResult.failed()) {
                completePhaseWithError(build, "POST_BUILD", "FAILED", postBuildResult.errorMessage());
                buildFailed = true;
            } else {
                completePhase(build, "POST_BUILD", "SUCCEEDED");
            }

            // UPLOAD_ARTIFACTS
            if (uploadArtifactsPhase(region, build, project, buildspec.artifacts(), containerId, containerSrcDir,
                    workspace)) {
                buildFailed = true;
            }

            // FINALIZING
            beginPhase(build, "FINALIZING");
            build.setCurrentPhase("FINALIZING");
            completePhase(build, "FINALIZING", "SUCCEEDED");

            // COMPLETED
            beginPhase(build, "COMPLETED");
            build.setCurrentPhase("COMPLETED");
            completePhase(build, "COMPLETED", buildFailed ? "FAILED" : "SUCCEEDED");

            build.setEndTime(EpochSeconds.fromMillis(System.currentTimeMillis()));
            build.setBuildComplete(true);
            build.setBuildStatus(buildFailed ? "FAILED" : "SUCCEEDED");

        } catch (Exception e) {
            LOG.error("Unexpected error in build " + build.getId(), e);
            build.setEndTime(EpochSeconds.fromMillis(System.currentTimeMillis()));
            build.setBuildComplete(true);
            build.setBuildStatus("FAULT");
            build.setCurrentPhase("COMPLETED");
            if (build.getPhases() == null) {
                build.setPhases(new ArrayList<>());
            }
            boolean hasCompleted = build.getPhases().stream()
                    .anyMatch(p -> "COMPLETED".equals(p.getPhaseType()));
            if (!hasCompleted) {
                BuildPhase completedPhase = new BuildPhase();
                completedPhase.setPhaseType("COMPLETED");
                completedPhase.setPhaseStatus("FAILED");
                completedPhase.setStartTime(EpochSeconds.fromMillis(System.currentTimeMillis()));
                completedPhase.setEndTime(EpochSeconds.fromMillis(System.currentTimeMillis()));
                completedPhase.setDurationInSeconds(0L);
                if (e.getMessage() != null) {
                    completedPhase.setContexts(List.of(Map.of(
                            "statusCode", "FAULT_ERROR",
                            "message", e.getMessage()
                    )));
                }
                build.getPhases().add(completedPhase);
            }
        } finally {
            stopFlags.remove(executionId);
            // However the build ended, its session ends with it.
            roleCredentials.revoke(executionId);
            boolean containerGone = true;
            if (containerId != null && runningContainers.remove(executionId, containerId)) {
                containerGone = lifecycleManager.stopAndConfirmRemoved(containerId, logHandle, 5, false);
                // A failed removal leaves the log stream open for a retry, and a build has none.
                if (!containerGone && logHandle != null) {
                    try { logHandle.close(); } catch (Exception ignored) {}
                }
            } else if (logHandle != null) {
                try { logHandle.close(); } catch (Exception ignored) {}
            }
            // Whoever removed the container, shutdown included, its address goes back once Docker confirms it gone.
            if (containerId != null) {
                vpcLeases.releaseIfGone(containerId);
            }
            // The address goes back to its network's pool only once no container holds it, as an
            // ECS task's does; a container that survived removal keeps it reserved.
            if (containerGone) {
                roleCredentials.releaseAddress(executionId);
            }
            if (workspace != null) {
                deleteDirectory(workspace);
            }
        }
    }

    /**
     * Puts a build whose project has a {@code vpcConfig} on its VPC's Docker network, at an address leased from its
     * first subnet, before any phase runs: CodeBuild runs such a build with a network interface in one of the
     * project's subnets, so it reaches what the VPC holds (a database, a cache) by private address. The configuration
     * is the one StartBuild took from the project, so a later UpdateProject does not move a build already started.
     * The build runs outside the StartBuild request, so the account comes from its ARN.
     */
    private void joinVpcNetwork(String region, Build build, String containerId) {
        Map<String, Object> vpcConfig = build.getVpcConfig();
        Object subnets = vpcConfig == null ? null : vpcConfig.get("subnets");
        if (subnets instanceof List<?> subnetIds && !subnetIds.isEmpty()
                && subnetIds.getFirst() instanceof String subnetId) {
            String vpcId = vpcConfig.get("vpcId") instanceof String id ? id : null;
            vpcLeases.join(AwsArnUtils.parse(build.getArn()).accountId(), region, vpcId, subnetId, containerId,
                    build.getId());
        }
    }

    /** A build container's labels: its resource identity, and the deployment and run that created it. */
    private Map<String, String> buildLabels(String buildId, String region) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.resourceIdentityLabels(
                "codebuild", buildId, regionResolver.getAccountId(), region));
        labels.putAll(runContainers.labels());
        return labels;
    }

    /**
     * A running build's network interface is in its subnet, so DeleteSubnet refuses it until the build ends, as on
     * AWS; a project's {@code vpcConfig} alone holds no interface.
     */
    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        return vpcLeases.holdsSubnet(regionResolver.getAccountId(), region, subnetId);
    }

    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return vpcLeases.holdsVpc(regionResolver.getAccountId(), region, vpcId);
    }

    private String resolveAndAcquireSource(String region, Build build, Project project,
                                           String buildspecOverride, Path workspace) throws IOException {
        String sourceType = project.getSource() != null ? project.getSource().getType() : "NO_SOURCE";

        if ("S3".equals(sourceType) && project.getSource().getLocation() != null) {
            String location = project.getSource().getLocation();
            int slash = location.indexOf('/');
            if (slash > 0) {
                String bucket = location.substring(0, slash);
                String key = location.substring(slash + 1);
                try {
                    S3Object obj = s3Service.getObject(bucket, key);
                    if (obj != null && obj.getData() != null) {
                        extractZip(obj.getData(), workspace);
                    }
                } catch (Exception e) {
                    LOG.warnv("Could not acquire S3 source {0}: {1}", location, e.getMessage());
                }
            }
        }

        if (buildspecOverride != null && !buildspecOverride.isBlank()) {
            return buildspecOverride;
        }
        if (project.getSource() != null && project.getSource().getBuildspec() != null
                && !project.getSource().getBuildspec().isBlank()) {
            return project.getSource().getBuildspec();
        }
        Path yml = workspace.resolve("buildspec.yml");
        if (Files.exists(yml)) {
            return Files.readString(yml);
        }
        Path yaml = workspace.resolve("buildspec.yaml");
        if (Files.exists(yaml)) {
            return Files.readString(yaml);
        }
        throw new AwsException("InvalidInputException", "No buildspec found in source or request", 400);
    }

    /** The account the project is in, which its role is looked up and its session minted in. */
    private String accountOf(Project project) {
        try {
            return AwsArnUtils.parse(project.getArn()).accountId();
        } catch (IllegalArgumentException e) {
            LOG.warnv("Project {0} has no parsable ARN ({1}), so its service role is looked up in the default "
                    + "account {2}", project.getName(), project.getArn(), regionResolver.getAccountId());
            return regionResolver.getAccountId();
        }
    }

    private List<String> buildEnvList(String region, Build build, Project project,
                                      ParsedBuildspec buildspec, String logStream,
                                      Map<String, String> credentials) {
        Map<String, String> env = new LinkedHashMap<>();

        env.put("CODEBUILD_BUILD_ID", build.getId());
        env.put("CODEBUILD_BUILD_ARN", build.getArn());
        env.put("CODEBUILD_BUILD_NUMBER", String.valueOf(build.getBuildNumber()));
        env.put("CODEBUILD_BUILD_IMAGE", build.getEnvironment() != null && build.getEnvironment().getImage() != null
                ? build.getEnvironment().getImage() : project.getEnvironment().getImage());
        env.put("CODEBUILD_INITIATOR", "user");
        env.put("CODEBUILD_SRC_DIR", "/codebuild/output/src/src");
        env.put("CODEBUILD_LOG_PATH", logStream);
        env.put("AWS_DEFAULT_REGION", region);
        env.put("AWS_REGION", region);
        env.put("AWS_ENDPOINT_URL", resolveEndpointUrl());
        // The project's role, ahead of everything a project, its buildspec or the build's start
        // sets, which still reaches the build as CodeBuild's own variables do.
        env.putAll(credentials);

        env.putAll(buildspec.envVariables());

        for (Map.Entry<String, String> e : buildspec.parameterStoreVars().entrySet()) {
            try {
                Parameter p = ssmService.getParameter(e.getValue(), region);
                env.put(e.getKey(), p.getValue());
            } catch (Exception ex) {
                LOG.debugv("Could not resolve SSM parameter {0}: {1}", e.getValue(), ex.getMessage());
            }
        }

        for (Map.Entry<String, String> e : buildspec.secretsManagerVars().entrySet()) {
            try {
                SecretVersion sv = secretsManagerService.getSecretValue(e.getValue(), null, null, region);
                env.put(e.getKey(), sv.getSecretString() != null ? sv.getSecretString() : "");
            } catch (Exception ex) {
                LOG.debugv("Could not resolve secret {0}: {1}", e.getValue(), ex.getMessage());
            }
        }

        if (project.getEnvironment() != null && project.getEnvironment().getEnvironmentVariables() != null) {
            for (Map<String, String> v : project.getEnvironment().getEnvironmentVariables()) {
                String name = v.get("name");
                String value = v.get("value");
                if (name != null) { env.put(name, value != null ? value : ""); }
            }
        }

        if (build.getEnvironment() != null && build.getEnvironment().getEnvironmentVariables() != null) {
            for (Map<String, String> v : build.getEnvironment().getEnvironmentVariables()) {
                String name = v.get("name");
                String value = v.get("value");
                if (name != null) { env.put(name, value != null ? value : ""); }
            }
        }

        List<String> result = new ArrayList<>();
        env.forEach((k, v) -> result.add(k + "=" + (v != null ? v : "")));
        return result;
    }

    String resolveEndpointUrl() {
        if (containerDetector.isRunningInContainer()) {
            String suffix = config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX);
            return "http://" + suffix + ":" + containerEndpoint.port();
        } else {
            return "http://host.docker.internal:" + containerEndpoint.port();
        }
    }

    // Copies files from the local workspace into the container's working directory.
    // Skips silently when the workspace is empty (e.g. NO_SOURCE builds).
    void copySourceToContainer(String containerId, Path sourceDir, String remotePath) {
        copySourceToContainer(containerId, sourceDir, remotePath, RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    void copySourceToContainer(String containerId, Path sourceDir, String remotePath, long backoffMillis) {
        if (!Files.exists(sourceDir)) return;
        try (Stream<Path> ls = Files.list(sourceDir)) {
            if (ls.findAny().isEmpty()) return;
        } catch (IOException e) {
            throw new IllegalStateException("Could not inspect CodeBuild source directory " + sourceDir, e);
        }

        RetryingTarCopier.copyStreamed(dockerClient, containerId, remotePath,
                "codebuild-source", out -> createTarFromDir(sourceDir, out),
                RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, backoffMillis);
    }

    // Pulls the container's working directory back into the local workspace so
    // uploadArtifacts can read the build outputs. Docker cp adds the last path
    // component as a top-level directory in the tar; we strip it on extraction.
    private void copyArtifactsFromContainer(String containerId, String containerPath, Path destDir)
            throws IOException {
        try (InputStream tarStream = dockerClient.copyArchiveFromContainerCmd(containerId, containerPath).exec();
             TarArchiveInputStream tar = new TarArchiveInputStream(tarStream)) {

            String stripPrefix = null;
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                if (!tar.canReadEntryData(entry)) continue;

                String name = entry.getName();

                if (stripPrefix == null) {
                    if (entry.isDirectory()) {
                        stripPrefix = name.endsWith("/") ? name : name + "/";
                        continue;
                    } else {
                        stripPrefix = "";
                    }
                }

                if (!stripPrefix.isEmpty() && name.startsWith(stripPrefix)) {
                    name = name.substring(stripPrefix.length());
                }
                if (name.isEmpty()) continue;

                Path target = destDir.resolve(name).normalize();
                if (!target.startsWith(destDir)) continue; // path traversal

                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.write(target, tar.readAllBytes());
                }
            }
        } catch (Exception e) {
            LOG.warnv("Could not copy artifacts from container {0}: {1}", containerId, e.getMessage());
        }
    }

    private void createTarFromDir(Path dir, OutputStream out) throws IOException {
        try (TarArchiveOutputStream tar = newTarStream(out);
             Stream<Path> stream = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) stream::iterator) {
                if (path.equals(dir)) continue;
                String entryName = dir.relativize(path).toString();
                if (Files.isDirectory(path)) {
                    TarArchiveEntry entry = new TarArchiveEntry(entryName + "/");
                    tar.putArchiveEntry(entry);
                    tar.closeArchiveEntry();
                } else {
                    TarArchiveEntry entry = new TarArchiveEntry(entryName);
                    entry.setSize(Files.size(path));
                    entry.setMode(0644);
                    tar.putArchiveEntry(entry);
                    try (InputStream fis = Files.newInputStream(path)) {
                        fis.transferTo(tar);
                    }
                    tar.closeArchiveEntry();
                }
            }
        }
    }

    private static TarArchiveOutputStream newTarStream(OutputStream out) {
        TarArchiveOutputStream tar = new TarArchiveOutputStream(out);
        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU);
        tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_STAR);
        return tar;
    }

    /**
     * Runs a phase's commands as one exec. Its output goes to {@code phaseLog}, which is completed once whatever way
     * the phase ends so it sends on a last line without a newline, and its tail to the failure message. A null
     * {@code phaseLog} is for Floci's own commands, whose output is no part of the build log.
     */
    PhaseResult runPhase(String containerId, String workDir, List<String> env, List<String> commands,
                         int timeoutMinutes, AtomicBoolean stopFlag, ResultCallback.Adapter<Frame> phaseLog) {
        try {
            return runPhaseCommands(containerId, workDir, env, commands, timeoutMinutes, stopFlag, phaseLog);
        } finally {
            if (phaseLog != null) {
                phaseLog.onComplete();
            }
        }
    }

    private PhaseResult runPhaseCommands(String containerId, String workDir, List<String> env, List<String> commands,
                                         int timeoutMinutes, AtomicBoolean stopFlag,
                                         ResultCallback.Adapter<Frame> phaseLog) {
        if (commands.isEmpty()) {
            return PhaseResult.ofSuccess();
        }
        if (stopFlag.get()) {
            return PhaseResult.ofStopped();
        }

        String script = String.join("\n", commands);
        String[] cmd = {"sh", "-e", "-c", script};

        Closeable phaseOutput = null;
        try {
            String execId = dockerClient.execCreateCmd(containerId)
                    .withCmd(cmd)
                    .withWorkingDir(workDir)
                    .withEnv(env)
                    .withAttachStdout(true)
                    .withAttachStderr(true)
                    .exec()
                    .getId();

            CountDownLatch latch = new CountDownLatch(1);
            OutputTail outputCapture = new OutputTail();

            phaseOutput = streamingDockerClient.execStartCmd(execId).exec(new ResultCallback.Adapter<Frame>() {
                @Override
                public void onNext(Frame frame) {
                    if (frame.getPayload() != null) {
                        outputCapture.write(frame.getPayload());
                        if (phaseLog != null) {
                            phaseLog.onNext(frame);
                        }
                    }
                }
                @Override
                public void onComplete() { latch.countDown(); }
                @Override
                public void onError(Throwable t) { latch.countDown(); }
            });

            boolean completed = latch.await(timeoutMinutes, TimeUnit.MINUTES);
            if (!completed) {
                // Its output would otherwise hold a streaming connection for as long as the command runs on.
                closePhaseOutput(phaseOutput);
                return PhaseResult.ofFailure("Phase timed out after " + timeoutMinutes + " minutes");
            }
            if (stopFlag.get()) {
                return PhaseResult.ofStopped();
            }

            Long exitCode = dockerClient.inspectExecCmd(execId).exec().getExitCodeLong();
            if (exitCode != null && exitCode != 0) {
                String output = outputCapture.asString().stripTrailing();
                String msg = "Exit code " + exitCode;
                if (!output.isBlank()) {
                    msg += ": " + output.substring(Math.max(0, output.length() - FAILURE_OUTPUT_CHARS));
                }
                return PhaseResult.ofFailure(msg);
            }
            return PhaseResult.ofSuccess();

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            closePhaseOutput(phaseOutput);
            return PhaseResult.ofStopped();
        } catch (Exception e) {
            if (stopFlag.get()) {
                return PhaseResult.ofStopped();
            }
            return PhaseResult.ofFailure(e.getMessage());
        }
    }

    private static void closePhaseOutput(Closeable phaseOutput) {
        if (phaseOutput == null) {
            return;
        }
        try {
            phaseOutput.close();
        } catch (IOException e) {
            LOG.debugv(e, "Could not close a CodeBuild phase's output stream");
        }
    }

    /**
     * Runs the UPLOAD_ARTIFACTS phase: pulls the container's working directory into the local workspace, then
     * uploads the files the buildspec names. This works regardless of whether Floci itself runs in a container.
     * Returns whether the phase failed the build: an artifact path outside the source directory does, while any
     * other failure only marks the phase.
     */
    boolean uploadArtifactsPhase(String region, Build build, Project project, ParsedArtifacts artifacts,
                                 String containerId, String containerSrcDir, Path workspace) {
        beginPhase(build, "UPLOAD_ARTIFACTS");
        build.setCurrentPhase("UPLOAD_ARTIFACTS");
        try {
            copyArtifactsFromContainer(containerId, containerSrcDir, workspace);
            uploadArtifacts(region, build, project, artifacts, workspace);
            completePhase(build, "UPLOAD_ARTIFACTS", "SUCCEEDED");
            return false;
        } catch (InvalidArtifactPathException e) {
            LOG.warnv("Artifact upload refused for build {0}: {1}", build.getId(), e.getMessage());
            completePhaseWithError(build, "UPLOAD_ARTIFACTS", "FAILED", "CLIENT_ERROR", e.getMessage());
            return true;
        } catch (Exception e) {
            LOG.warnv("Artifact upload failed for build {0}: {1}", build.getId(), e.getMessage());
            completePhaseWithError(build, "UPLOAD_ARTIFACTS", "FAILED", e.getMessage());
            return false;
        }
    }

    void uploadArtifacts(String region, Build build, Project project,
                         ParsedArtifacts artifacts, Path workspace) throws IOException {
        String type = artifacts.type();
        if ("NO_ARTIFACTS".equals(type) && project.getArtifacts() != null) {
            type = project.getArtifacts().getType();
        }
        if (type == null || "NO_ARTIFACTS".equals(type) || "CODEPIPELINE".equals(type)) {
            return;
        }
        if (!"S3".equals(type)) {
            return;
        }

        String packaging = artifacts.packaging();
        if ("ZIP".equals(packaging) && project.getArtifacts() != null
                && project.getArtifacts().getPackaging() != null) {
            packaging = project.getArtifacts().getPackaging();
        }

        String location = project.getArtifacts() != null ? project.getArtifacts().getLocation() : null;
        if (location == null || location.isBlank()) {
            return;
        }

        List<String> filePatterns = artifacts.files();
        if (filePatterns.isEmpty()) {
            return;
        }

        // The buildspec reference has base-directory relative to the original build location, and files relative
        // to it or the base directory, so neither may reach a file of Floci's own outside the copied source.
        Path root = workspace.toRealPath();
        Path baseDir = artifacts.baseDirectory() != null
                ? resolveArtifactPath(root, root, artifacts.baseDirectory())
                : root;

        List<Path> matchedFiles = collectFiles(root, baseDir, artifacts.baseDirectory(), filePatterns);
        if (matchedFiles.isEmpty()) {
            LOG.warnv("No artifact files matched patterns {0} in base directory {1} for build {2}",
                    filePatterns, artifacts.baseDirectory(), build.getId());
            return;
        }

        int slash = location.indexOf('/');
        String bucket = slash > 0 ? location.substring(0, slash) : location;
        String prefix = slash > 0 ? location.substring(slash + 1) : "";
        String artifactName = artifacts.name() != null ? artifacts.name()
                : project.getName() + "-" + build.getBuildNumber();

        boolean isNone = "NONE".equalsIgnoreCase(packaging);
        if (isNone) {
            for (Path file : matchedFiles) {
                String relative = artifacts.discardPaths()
                        ? file.getFileName().toString()
                        : baseDir.relativize(file).toString();
                String key = prefix.isBlank() ? relative : prefix + "/" + relative;
                byte[] data = Files.readAllBytes(file);
                String contentType = guessContentType(file.getFileName().toString());
                s3Service.putObject(bucket, key, data, contentType, Map.of());
            }
        } else {
            String key = prefix.isBlank() ? artifactName + ".zip" : prefix + "/" + artifactName + ".zip";
            byte[] zipBytes = zipFiles(baseDir, matchedFiles, artifacts.discardPaths());
            s3Service.putObject(bucket, key, zipBytes, "application/zip", Map.of());
        }
    }

    private List<Path> collectFiles(Path root, Path baseDir, String baseDirectory, List<String> patterns)
            throws IOException {
        // Every entry is checked before anything is looked up, so one naming a path outside the source fails
        // whether or not the base directory exists or anything matches.
        for (String pattern : patterns) {
            if (isGlob(pattern)) {
                requireGlobInsideSource(root, baseDir, pattern);
            } else {
                resolveArtifactPath(root, baseDir, pattern);
            }
        }
        List<Path> result = new ArrayList<>();
        if (!Files.exists(baseDir)) {
            LOG.warnv("Artifact base directory does not exist: {0}", baseDirectory);
            return result;
        }
        requireInsideSource(root, baseDir, baseDirectory);
        for (String pattern : patterns) {
            if ("**/*".equals(pattern) || "**".equals(pattern)) {
                try (Stream<Path> stream = Files.walk(baseDir)) {
                    stream.filter(Files::isRegularFile).forEach(result::add);
                }
            } else if (!isGlob(pattern)) {
                // Plain filename: resolve directly instead of using PathMatcher.
                Path direct = resolveArtifactPath(root, baseDir, pattern);
                if (Files.isRegularFile(direct)) {
                    result.add(direct);
                } else {
                    LOG.warnv("Artifact file not found: {0}", pattern);
                }
            } else {
                PathMatcher matcher = baseDir.getFileSystem().getPathMatcher("glob:" + pattern);
                try (Stream<Path> stream = Files.walk(baseDir)) {
                    stream.filter(Files::isRegularFile)
                            .filter(p -> matcher.matches(baseDir.relativize(p)))
                            .forEach(result::add);
                }
            }
        }
        // A walk does not descend into a linked directory, but a matched file can itself be a link.
        for (Path file : result) {
            requireInsideSource(root, file, baseDir.relativize(file).toString());
        }
        return result;
    }

    /**
     * Resolves a buildspec artifact path against {@code base}. An absolute path, or one that normalizes to
     * somewhere outside {@code root}, the copied source directory, is refused.
     */
    static Path resolveArtifactPath(Path root, Path base, String entry) {
        Path path;
        try {
            path = root.getFileSystem().getPath(entry);
        } catch (InvalidPathException e) {
            throw new InvalidArtifactPathException("Artifact path " + entry + " is not a valid path");
        }
        Path resolved = base.resolve(path).normalize();
        if (path.isAbsolute() || !resolved.startsWith(root)) {
            throw outsideSource(entry);
        }
        return resolved;
    }

    private static boolean isGlob(String pattern) {
        return pattern.contains("*") || pattern.contains("?") || pattern.contains("{") || pattern.contains("[");
    }

    /**
     * Refuses a glob that is absolute or climbs out of {@code root}. A glob is matched against paths relative to
     * {@code base}, so such a glob could only ever match nothing, and the build would succeed without the
     * artifacts it names. A {@code **} segment can stand for no directory at all, so it counts for none.
     */
    static void requireGlobInsideSource(Path root, Path base, String pattern) {
        if (pattern.startsWith("/")) {
            throw outsideSource(pattern);
        }
        int depth = base.equals(root) ? 0 : root.relativize(base).getNameCount();
        for (String segment : pattern.split("/")) {
            if ("..".equals(segment)) {
                depth--;
                if (depth < 0) {
                    throw outsideSource(pattern);
                }
            } else if (!segment.isEmpty() && !".".equals(segment) && !segment.contains("**")) {
                depth++;
            }
        }
    }

    /** Refuses a path whose real location, links followed, is outside {@code root}. */
    private static void requireInsideSource(Path root, Path path, String entry) throws IOException {
        if (!path.toRealPath().startsWith(root)) {
            throw outsideSource(entry);
        }
    }

    private static InvalidArtifactPathException outsideSource(String entry) {
        return new InvalidArtifactPathException("Artifact path " + entry + " is outside the build's source directory");
    }

    /** A buildspec artifact path that cannot be read from the build's source directory: the caller's error. */
    static final class InvalidArtifactPathException extends RuntimeException {
        InvalidArtifactPathException(String message) {
            super(message);
        }
    }

    private byte[] zipFiles(Path baseDir, List<Path> files, boolean discardPaths) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            for (Path file : files) {
                String entryName = discardPaths ? file.getFileName().toString()
                        : baseDir.relativize(file).toString();
                zos.putNextEntry(new ZipEntry(entryName));
                zos.write(Files.readAllBytes(file));
                zos.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    private void extractZip(byte[] data, Path dest) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                Path target = dest.resolve(entry.getName()).normalize();
                if (!target.startsWith(dest)) {
                    continue; // zip slip protection
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.write(target, zis.readAllBytes());
                }
                zis.closeEntry();
            }
        }
    }

    private void beginPhase(Build build, String phaseType) {
        BuildPhase phase = new BuildPhase();
        phase.setPhaseType(phaseType);
        phase.setPhaseStatus("IN_PROGRESS");
        phase.setStartTime(EpochSeconds.fromMillis(System.currentTimeMillis()));
        build.getPhases().add(phase);
        build.setCurrentPhase(phaseType);
    }

    private void completePhase(Build build, String phaseType, String status) {
        findPhase(build, phaseType).ifPresent(p -> {
            double end = EpochSeconds.fromMillis(System.currentTimeMillis());
            p.setPhaseStatus(status);
            p.setEndTime(end);
            p.setDurationInSeconds(Math.round(end - p.getStartTime()));
        });
    }

    private void completePhaseWithError(Build build, String phaseType, String status, String message) {
        completePhaseWithError(build, phaseType, status, "COMMAND_EXECUTION_ERROR", message);
    }

    private void completePhaseWithError(Build build, String phaseType, String status, String statusCode,
                                        String message) {
        findPhase(build, phaseType).ifPresent(p -> {
            double end = EpochSeconds.fromMillis(System.currentTimeMillis());
            p.setPhaseStatus(status);
            p.setEndTime(end);
            p.setDurationInSeconds(Math.round(end - p.getStartTime()));
            if (message != null) {
                String truncated = message.substring(0, Math.min(message.length(), 1024));
                p.setContexts(List.of(Map.of("statusCode", statusCode, "message", truncated)));
            }
        });
    }

    private void skipPhase(Build build, String phaseType) {
        BuildPhase phase = new BuildPhase();
        phase.setPhaseType(phaseType);
        phase.setPhaseStatus("SUCCEEDED");
        double now = EpochSeconds.fromMillis(System.currentTimeMillis());
        phase.setStartTime(now);
        phase.setEndTime(now);
        phase.setDurationInSeconds(0L);
        build.getPhases().add(phase);
    }

    private void finishStopped(Build build) {
        build.setEndTime(EpochSeconds.fromMillis(System.currentTimeMillis()));
        build.setBuildComplete(true);
        build.setBuildStatus("STOPPED");
        build.setCurrentPhase("COMPLETED");
    }

    private void finishFailed(Build build) {
        build.setEndTime(EpochSeconds.fromMillis(System.currentTimeMillis()));
        build.setBuildComplete(true);
        build.setBuildStatus("FAILED");
        build.setCurrentPhase("COMPLETED");
    }

    private Optional<BuildPhase> findPhase(Build build, String phaseType) {
        return build.getPhases().stream()
                .filter(p -> phaseType.equals(p.getPhaseType()))
                .findFirst();
    }

    private void deleteDirectory(Path path) {
        try {
            FileTrees.delete(path);
        } catch (IOException e) {
            LOG.debugv("Could not delete workspace {0}: {1}", path, e.getMessage());
        }
    }

    private static String guessContentType(String filename) {
        if (filename.endsWith(".json")) { return "application/json"; }
        if (filename.endsWith(".xml")) { return "application/xml"; }
        if (filename.endsWith(".html")) { return "text/html"; }
        return "text/plain";
    }

    /**
     * The last bytes a phase printed. Only the tail reaches the failure message, so a phase that
     * prints gigabytes of logs does not hold them all in the heap. Trailing whitespace is held
     * apart until more output follows it, so a long run of blank lines cannot push the last
     * error out of the tail before the message strips it. The tail keeps eight bytes for every
     * character of the message, so it always decodes to more than {@link #FAILURE_OUTPUT_CHARS}
     * characters and a character cut in half at its start never reaches the message.
     */
    private static final class OutputTail {
        private final ByteTail content = new ByteTail(FAILURE_OUTPUT_CHARS * 8);
        private final ByteTail trailingWhitespace = new ByteTail(FAILURE_OUTPUT_CHARS * 8);

        synchronized void write(byte[] bytes) {
            int contentEnd = bytes.length;
            while (contentEnd > 0 && Character.isWhitespace(bytes[contentEnd - 1])) {
                contentEnd--;
            }
            if (contentEnd > 0) {
                content.append(trailingWhitespace.buffer, 0, trailingWhitespace.length);
                trailingWhitespace.length = 0;
                content.append(bytes, 0, contentEnd);
            }
            trailingWhitespace.append(bytes, contentEnd, bytes.length - contentEnd);
        }

        synchronized String asString() {
            return new String(content.buffer, 0, content.length, StandardCharsets.UTF_8);
        }
    }

    private static final class ByteTail {
        private final byte[] buffer;
        private int length;

        ByteTail(int capacity) {
            buffer = new byte[capacity];
        }

        void append(byte[] bytes, int offset, int count) {
            if (count >= buffer.length) {
                System.arraycopy(bytes, offset + count - buffer.length, buffer, 0, buffer.length);
                length = buffer.length;
                return;
            }
            int overflow = length + count - buffer.length;
            if (overflow > 0) {
                System.arraycopy(buffer, overflow, buffer, 0, length - overflow);
                length -= overflow;
            }
            System.arraycopy(bytes, offset, buffer, length, count);
            length += count;
        }
    }

    private enum PhaseStatus { SUCCEEDED, FAILED, STOPPED }

    record PhaseResult(PhaseStatus status, String errorMessage) {
        boolean succeeded() { return status == PhaseStatus.SUCCEEDED; }
        boolean failed() { return status == PhaseStatus.FAILED; }
        boolean stopped() { return status == PhaseStatus.STOPPED; }
        static PhaseResult ofSuccess() { return new PhaseResult(PhaseStatus.SUCCEEDED, null); }
        static PhaseResult ofFailure(String msg) { return new PhaseResult(PhaseStatus.FAILED, msg); }
        static PhaseResult ofStopped() { return new PhaseResult(PhaseStatus.STOPPED, null); }
    }
}
