package io.floci.aws.services.lambda.launcher.kubernetes;

import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodConditionBuilder;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.PodStatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsConfigSource;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.lambda.LambdaLayerFixtures;
import io.floci.aws.services.lambda.LambdaLayerService;
import io.floci.aws.services.lambda.launcher.ContainerHandle;
import io.floci.aws.services.lambda.launcher.ImageResolver;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import io.floci.aws.services.lambda.runtime.RuntimeApiServerFactory;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.ParallelLocks;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code client} (the fabric8 mock server injected by {@code @EnableKubernetesMockClient}) plays
 * two roles here: it is the fake HTTPS API server {@link #apiClient} talks to (over a trust-all
 * {@link HttpClient}, since the mock's cert is self-signed and per-run), and it is used directly
 * to seed pods and play the kubelet (setting phases) exactly as a real cluster would. Reading
 * pods back through it after {@link #apiClient} creates them works because both talk to the same
 * backing store; only the mock's transport is fabric8, never Floci's own code.
 */
@EnableKubernetesMockClient(crud = true)
@ResourceLock(ParallelLocks.TLS_CONFIG)
class KubernetesPodLauncherTest {
    KubernetesClient client;

    KubernetesMockServer mockServer;

    @TempDir
    Path tempDir;

    private KubernetesApiClient apiClient;
    private EmulatorConfig config;
    private EmulatorConfig.LambdaServiceConfig.KubernetesExecutor kubernetes;
    private final RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");
    private RuntimeApiServerFactory runtimeApiServerFactory;
    private RuntimeApiServer runtimeApiServer;
    private ImageResolver imageResolver;
    private KubernetesFlociAddressResolver addressResolver;
    private LaunchedContainerAwsEnv awsEnv;
    private LambdaLayerService layerService;
    private KubernetesPodLogStreamer logStreamer;
    private S3Service s3Service;
    private PreSignedUrlGenerator presignGenerator;
    private KubernetesPodLauncher launcher;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        kubernetes = mock(EmulatorConfig.LambdaServiceConfig.KubernetesExecutor.class);
        EmulatorConfig.TlsConfig tls = mock(EmulatorConfig.TlsConfig.class);
        lenient().when(config.services()).thenReturn(services);
        lenient().when(services.lambda()).thenReturn(lambda);
        lenient().when(lambda.kubernetes()).thenReturn(kubernetes);
        lenient().when(lambda.awsConfigPath()).thenReturn(Optional.empty());
        lenient().when(config.tls()).thenReturn(tls);
        lenient().when(tls.enabled()).thenReturn(false);
        lenient().when(config.defaultRegion()).thenReturn("us-east-1");
        lenient().when(kubernetes.namespace()).thenReturn("default");
        lenient().when(kubernetes.initImage()).thenReturn("busybox:1.36");
        lenient().when(kubernetes.labels()).thenReturn(Optional.empty());

        runtimeApiServerFactory = mock(RuntimeApiServerFactory.class);
        runtimeApiServer = mock(RuntimeApiServer.class);
        lenient().when(runtimeApiServerFactory.create()).thenReturn(runtimeApiServer);
        lenient().when(runtimeApiServer.getPort()).thenReturn(9200);
        lenient().when(runtimeApiServer.stop()).thenReturn(CompletableFuture.completedFuture(null));

        imageResolver = mock(ImageResolver.class);
        lenient().when(imageResolver.resolve("python3.12")).thenReturn("public.ecr.aws/lambda/python:3.12");

        addressResolver = mock(KubernetesFlociAddressResolver.class);
        lenient().when(addressResolver.resolve()).thenReturn("10.0.0.5");
        lenient().when(addressResolver.flociBaseUrl()).thenReturn("http://10.0.0.5:4566");
        lenient().when(addressResolver.downloadBaseUrl()).thenReturn("http://10.0.0.5:4566");

        awsEnv = mock(LaunchedContainerAwsEnv.class);
        lenient().when(awsEnv.sdkBaselineEnv(anyString(), any(), anyString()))
                .thenReturn(List.of("AWS_REGION=us-east-1"));

        layerService = mock(LambdaLayerService.class);
        logStreamer = mock(KubernetesPodLogStreamer.class);
        lenient().when(logStreamer.attachForAccount(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString())).thenReturn(() -> { });
        lenient().when(logStreamer.logStreamName(any(), anyString())).thenReturn("2026/07/25/[$LATEST]test");
        s3Service = mock(S3Service.class);
        presignGenerator = mock(PreSignedUrlGenerator.class);
        lenient().when(presignGenerator.generatePresignedUrl(anyString(), anyString(), anyString(),
                eq("GET"), eq(0), anyString(), anyString())).thenAnswer(invocation ->
                invocation.getArgument(0) + "/" + invocation.getArgument(1) + "/"
                        + invocation.getArgument(2) + "?X-Amz-Algorithm=AWS4-HMAC-SHA256");

        apiClient = new KubernetesApiClient(
                URI.create(client.getConfiguration().getMasterUrl()), trustAllHttpClient(), null);
        launcher = new KubernetesPodLauncher(apiClient, config, regionResolver, runtimeApiServerFactory, imageResolver,
                addressResolver, awsEnv, layerService, new LambdaPodSpecFactory(config),
                logStreamer, s3Service, presignGenerator, System::nanoTime);
    }

    @ParameterizedTest
    @ValueSource(strings = {"000000000000", "123456789012"})
    void backgroundColdStartDownloadsOnlyTheFunctionsOwnedLayer(String account) throws Exception {
        String defaultAccount = "000000000000";
        String owner = "123456789012";
        String region = "eu-west-1";
        LambdaLayerVersion defaultLayer = LambdaLayerFixtures.layer(defaultAccount, region, "shared", 1);
        LambdaLayerVersion ownerLayer = LambdaLayerFixtures.layer(owner, region, "shared", 1);
        LambdaLayerService layers = LambdaLayerFixtures.accountScopedService(
                defaultAccount, region, Map.of(defaultAccount, defaultLayer, owner, ownerLayer));
        KubernetesPodLauncher backgroundLauncher = new KubernetesPodLauncher(
                apiClient, config, regionResolver, runtimeApiServerFactory, imageResolver, addressResolver, awsEnv,
                layers, new LambdaPodSpecFactory(config), logStreamer, s3Service, presignGenerator,
                System::nanoTime);
        LambdaFunction fn = function();
        fn.setAccountId(account);
        fn.setFunctionArn("arn:aws:lambda:" + region + ":" + account + ":function:my-fn");
        fn.setLayers(List.of((defaultAccount.equals(account) ? defaultLayer : ownerLayer).getLayerVersionArn()));
        markPodPhaseInBackground("Running");

        ContainerHandle handle = CompletableFuture.supplyAsync(() -> backgroundLauncher.launch(fn))
                .get(10, TimeUnit.SECONDS);
        try {
            Pod pod = client.pods().inNamespace("default").withName(handle.getContainerId()).get();
            String initScript = pod.getSpec().getInitContainers().getFirst().getCommand().get(2);
            assertThat(initScript).contains("/awslambda-" + region + "-tasks/layers/"
                    + account + "/shared/1?X-Amz-Algorithm=AWS4-HMAC-SHA256")
                    .contains("unzip -oq /tmp/layer0.zip -d /opt");
            String otherAccount = defaultAccount.equals(account) ? owner : defaultAccount;
            assertThat(initScript).doesNotContain("/layers/" + otherAccount + "/");
            verify(presignGenerator).generatePresignedUrl(
                    eq("http://10.0.0.5:4566"), eq("awslambda-" + region + "-tasks"),
                    eq("layers/" + account + "/shared/1"), eq("GET"), eq(0), eq(region), eq(account));
        } finally {
            backgroundLauncher.stop(handle);
        }
        assertThat(client.pods().inNamespace("default").withName(handle.getContainerId()).get()).isNull();
    }

    /** The mock server's cert is self-signed and generated per run; trust it, not the JVM default. */
    private static HttpClient trustAllHttpClient() {
        try {
            X509TrustManager trustAll = new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] chain, String authType) { }
                public void checkServerTrusted(X509Certificate[] chain, String authType) { }
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            };
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{trustAll}, new SecureRandom());
            return HttpClient.newBuilder().sslContext(context).build();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private LambdaFunction function() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("my-fn");
        fn.setAccountId("000000000000");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:my-fn");
        fn.setRuntime("python3.12");
        fn.setHandler("index.handler");
        fn.setMemorySize(128);
        fn.setTimeout(3);
        return fn;
    }

    /**
     * Plays the kubelet for the launcher's pod: waits for it, writes {@code status}, and
     * completes once the mock server has accepted the write.
     */
    private CompletableFuture<Void> markPodInBackground(PodStatus status) {
        return CompletableFuture.runAsync(() -> {
            awaitFlociLambdaPod();
            Pod pod = flociLambdaPod();
            pod.setStatus(status);
            client.pods().inNamespace("default").resource(pod).updateStatus();
        });
    }

    private void markPodPhaseInBackground(String phase) {
        markPodInBackground(new PodStatusBuilder().withPhase(phase).build());
    }

    @ParameterizedTest
    @CsvSource({"$LATEST, $$LATEST", "1, 1", "7, 7"})
    void launchExposesTheExecutingVersionInThePodAndRuntimeApi(String version, String podValue) {
        markPodPhaseInBackground("Running");
        LambdaFunction fn = function();
        fn.setVersion(version);
        fn.setEnvironment(Map.of("AWS_LAMBDA_FUNCTION_VERSION", "user-override"));

        ContainerHandle handle = launcher.launch(fn);

        Pod pod = client.pods().inNamespace("default").withName(handle.getContainerId()).get();
        // The pod spec escapes dollars for kubelet expansion; the runtime receives literal $LATEST.
        assertThat(pod.getSpec().getContainers().getFirst().getEnv())
                .filteredOn(variable -> "AWS_LAMBDA_FUNCTION_VERSION".equals(variable.getName()))
                .extracting(EnvVar::getValue)
                .containsExactly(podValue);
        verify(runtimeApiServer).setFunctionMetadata("my-fn", version, "index.handler", "000000000000");
    }

    @Test
    void launchPassesTheLoggingConfigToTheRuntime() {
        markPodPhaseInBackground("Running");
        LambdaFunction fn = function();
        fn.setLogFormat("JSON");
        fn.setApplicationLogLevel("DEBUG");

        ContainerHandle handle = launcher.launch(fn);

        Pod pod = client.pods().inNamespace("default").withName(handle.getContainerId()).get();
        assertThat(pod.getSpec().getContainers().getFirst().getEnv())
                .filteredOn(variable -> "AWS_LAMBDA_LOG_FORMAT".equals(variable.getName())
                        || "AWS_LAMBDA_LOG_LEVEL".equals(variable.getName()))
                .extracting(EnvVar::getValue)
                .containsExactly("JSON", "DEBUG");
    }

    @Test
    void launchPassesTheFunctionsOwningAccountIntoTheBaselineAwsEnv() {
        // A pod-launched Lambda is subject to the same placeholder-credential bug as a
        // Docker-launched one: without the owning account it resolves to the emulator's
        // default account and reads the wrong partition.
        markPodPhaseInBackground("Running");
        LambdaFunction fn = function();
        fn.setAccountId("222222222222");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:222222222222:function:my-fn");

        launcher.launch(fn);

        verify(awsEnv).sdkBaselineEnv(eq("us-east-1"), eq(Optional.empty()),
                eq("http://10.0.0.5:4566"), eq(Optional.empty()), eq("222222222222"));
    }

    @Test
    void launchDoesNotLetAPartialUserCredentialEnvironmentSplitTheBaselineTuple() {
        // This launcher never has execution-role credentials, so every pod rides the
        // owner-account/placeholder baseline. If the function's own Environment config defines
        // only AWS_ACCESS_KEY_ID (no matching secret or session token), that partial value must
        // not override just the baseline's access key and leave its secret/token in place.
        markPodPhaseInBackground("Running");
        lenient().when(awsEnv.sdkBaselineEnv(anyString(), any(), anyString(), any(), anyString()))
                .thenReturn(List.of(
                        "AWS_ACCESS_KEY_ID=000000000000",
                        "AWS_SECRET_ACCESS_KEY=test",
                        "AWS_SESSION_TOKEN=test"));
        LambdaFunction fn = function();
        fn.setEnvironment(Map.of("AWS_ACCESS_KEY_ID", "user-partial-key"));

        launcher.launch(fn);

        Pod pod = flociLambdaPod();
        List<EnvVar> envVars = pod.getSpec().getContainers().getFirst().getEnv();
        assertThat(envVars).extracting(EnvVar::getName, EnvVar::getValue)
                .contains(tuple("AWS_ACCESS_KEY_ID", "000000000000"))
                .doesNotContain(tuple("AWS_ACCESS_KEY_ID", "user-partial-key"));
    }

    @Test
    void launchCreatesPodAndReturnsHandle() {
        markPodPhaseInBackground("Running");

        ContainerHandle handle = launcher.launch(function());

        assertThat(handle).isNotNull();
        assertThat(handle.getFunctionName()).isEqualTo("my-fn");
        assertThat(handle.getContainerId()).startsWith("floci-lambda-my-fn-");

        Pod pod = client.pods().inNamespace("default").withName(handle.getContainerId()).get();
        assertThat(pod).isNotNull();
        assertThat(pod.getMetadata().getLabels())
                .containsEntry("app.kubernetes.io/managed-by", "floci");
        assertThat(pod.getSpec().getInitContainers()).hasSize(1);
        assertThat(pod.getSpec().getContainers().getFirst().getEnv())
                .extracting(EnvVar::getName, EnvVar::getValue)
                .contains(tuple("AWS_LAMBDA_RUNTIME_API", "10.0.0.5:9200"));
        assertThat(pod.getSpec().getInitContainers().getFirst().getCommand().get(2))
                .contains("http://10.0.0.5:4566/awslambda-us-east-1-tasks/snapshots/000000000000/my-fn");
        verify(logStreamer).attachForAccount(
                eq("000000000000"), eq("default"), eq(handle.getContainerId()),
                eq("/aws/lambda/my-fn"), eq("2026/07/25/[$LATEST]test"),
                eq("us-east-1"), eq("lambda:my-fn"));
    }

    @Test
    void downloadUrlCarriesTheOwningAccountForNonDefaultAccounts() {
        LambdaFunction fn = function();
        fn.setAccountId("111122223333");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:111122223333:function:my-fn");
        markPodPhaseInBackground("Running");

        ContainerHandle handle = launcher.launch(fn);

        // The init container fetches without an Authorization header. The presigner
        // must register its temporary credential in the owning account.
        Pod pod = client.pods().inNamespace("default").withName(handle.getContainerId()).get();
        assertThat(pod.getSpec().getInitContainers().getFirst().getCommand().get(2))
                .contains("snapshots/111122223333/my-fn?X-Amz-Algorithm=AWS4-HMAC-SHA256");
        verify(presignGenerator).generatePresignedUrl(eq("http://10.0.0.5:4566"),
                eq("awslambda-us-east-1-tasks"), anyString(), eq("GET"), eq(0),
                eq("us-east-1"), eq("111122223333"));
    }

    @Test
    void launchFailureReleasesPortAndDeletesPod() {
        markPodPhaseInBackground("Failed");

        assertThatThrownBy(() -> launcher.launch(function()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("failed to start");

        verify(runtimeApiServer).stop();
        verify(runtimeApiServerFactory).release(runtimeApiServer);
        Awaitility.await().atMost(Duration.ofSeconds(5)).until(
                () -> client.pods().inNamespace("default").list().getItems().isEmpty());
    }

    @Test
    void launchFailureKeepsPortReservedWhenPodDeleteIsNotConfirmed() {
        // Once the pod is parked in Failed, every further Kubernetes API call fails, so
        // the cleanup delete can never confirm the pod is gone. The pod could still reach
        // Running later and poll AWS_LAMBDA_RUNTIME_API, so the port must stay reserved
        // instead of going back to the pool for another environment.
        KubernetesApiClient failingApiClient = spy(apiClient);
        doThrow(new RuntimeException("kube api down")).when(failingApiClient).deletePod(anyString(), anyString());
        KubernetesPodLauncher failingLauncher = new KubernetesPodLauncher(failingApiClient, config, regionResolver,
                runtimeApiServerFactory, imageResolver, addressResolver, awsEnv, layerService,
                new LambdaPodSpecFactory(config), logStreamer, s3Service, presignGenerator, System::nanoTime);
        markPodPhaseInBackground("Failed");

        assertThatThrownBy(() -> failingLauncher.launch(function()))
                .isInstanceOf(RuntimeException.class);

        verify(runtimeApiServer).stop();
        verify(runtimeApiServerFactory, never()).release(runtimeApiServer);
        assertThat(client.pods().inNamespace("default").list().getItems())
                .as("the unconfirmed pod is left for a later sweep")
                .isNotEmpty();
    }

    @Test
    void podThatExitsCleanlyIsTerminalNotATimeout() {
        // A runtime that exits before serving parks the pod in Succeeded; the launch
        // must fail fast instead of blocking for the full startup timeout.
        markPodPhaseInBackground("Succeeded");

        assertThatThrownBy(() -> launcher.launch(function()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("failed to start");
        verify(runtimeApiServerFactory).release(runtimeApiServer);
    }

    @Test
    void unschedulablePodFailsTheColdStartImmediately() {
        markUnschedulableInBackground(Instant.now());

        assertThatThrownBy(() -> launcher.launch(function()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Unschedulable");
        verify(runtimeApiServerFactory).release(runtimeApiServer);
    }

    @Test
    void unschedulablePodIsGivenTheGracePeriodWhileTheAutoscalerAddsANode() {
        // With the grace period on, the pod reported Unschedulable moments ago is not
        // terminal yet: the autoscaler needs it in that state to add a node, and the pod
        // reaches Running once the node joins.
        lenient().when(kubernetes.unschedulableGraceSeconds()).thenReturn(30);
        markUnschedulableThenRunningInBackground(Instant.now());

        ContainerHandle handle = launcher.launch(function());

        assertThat(handle.getContainerId()).startsWith("floci-lambda-");
    }

    @Test
    void unschedulablePodFailsOnceTheGracePeriodIsOut() {
        AtomicLong clock = new AtomicLong(System.nanoTime());
        launcher = new KubernetesPodLauncher(apiClient, config, regionResolver,
                runtimeApiServerFactory, imageResolver, addressResolver, awsEnv, layerService,
                new LambdaPodSpecFactory(config), logStreamer, s3Service, presignGenerator, clock::get);
        lenient().when(kubernetes.unschedulableGraceSeconds()).thenReturn(5);

        // Once the launcher has read the Unschedulable status twice (anchoring the grace, then
        // handling that read), advancing its clock past the configured seconds fails the cold
        // start without waiting it out.
        CompletableFuture.runAsync(() -> {
            markUnschedulableInBackground(Instant.now()).join();
            awaitLauncherPodRead();
            awaitLauncherPodRead();
            clock.addAndGet(Duration.ofSeconds(60).toNanos());
        });

        assertThatThrownBy(() -> launcher.launch(function()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Unschedulable");
        verify(runtimeApiServerFactory).release(runtimeApiServer);
    }

    @Test
    void aStalePodScheduledTransitionDoesNotExhaustTheGraceBeforeTheReasonFlipIsObserved() {
        // PodScheduled.lastTransitionTime records status transitions only, so a
        // SchedulingGated to Unschedulable flip keeps the gating's old timestamp; the grace
        // is measured from when the launcher first observes the reason instead, and a pod
        // reported Unschedulable with a ten minute old timestamp still reaches Running.
        lenient().when(kubernetes.unschedulableGraceSeconds()).thenReturn(30);
        markUnschedulableThenRunningInBackground(Instant.now().minusSeconds(600));

        ContainerHandle handle = launcher.launch(function());

        assertThat(handle.getContainerId()).startsWith("floci-lambda-");
    }

    /** The Unschedulable status Karpenter's cluster leaves, reported since {@code since}. */
    private static PodStatus unschedulableStatus(Instant since) {
        return new PodStatusBuilder()
                .withPhase("Pending")
                .withConditions(new PodConditionBuilder()
                        .withType("PodScheduled")
                        .withStatus("False")
                        .withReason("Unschedulable")
                        .withMessage("Insufficient memory")
                        .withLastTransitionTime(since.toString())
                        .build())
                .build();
    }

    private CompletableFuture<Void> markUnschedulableInBackground(Instant since) {
        return markPodInBackground(unschedulableStatus(since));
    }

    /**
     * Reports the pod Unschedulable since {@code since}, then Running once the launcher has
     * read that status: the mock server's request count rising past the write proves the
     * launcher's poll observed Unschedulable, so the grace is anchored before the node joins,
     * without a fixed sleep.
     */
    private void markUnschedulableThenRunningInBackground(Instant since) {
        CompletableFuture.runAsync(() -> {
            markUnschedulableInBackground(since).join();
            awaitLauncherPodRead();
            markPodInBackground(new PodStatusBuilder().withPhase("Running").build());
        });
    }

    private void awaitLauncherPodRead() {
        int readsAfterWrite = mockServer.getRequestCount();
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(
                () -> mockServer.getRequestCount() > readsAfterWrite);
    }

    /** The pod this launcher created for {@code my-fn}, by its managed name prefix. */
    private Pod flociLambdaPod() {
        return client.pods().inNamespace("default").list().getItems().stream()
                .filter(p -> p.getMetadata().getName().startsWith("floci-lambda-my-fn-"))
                .findFirst().orElseThrow();
    }

    private void awaitFlociLambdaPod() {
        Awaitility.await().atMost(Duration.ofSeconds(5)).until(
                () -> client.pods().inNamespace("default").list().getItems().stream()
                        .anyMatch(p -> p.getMetadata().getName().startsWith("floci-lambda-my-fn-")));
    }

    @Test
    void hotReloadIsRejectedBeforeAllocatingAnything() {
        LambdaFunction fn = function();
        fn.setHotReloadHostPath("/tmp/code");

        assertThatThrownBy(() -> launcher.launch(fn))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Hot reload");
        verify(runtimeApiServerFactory, never()).create();
    }

    @Test
    void missingCodeSnapshotFailsWithActionableMessage() {
        when(s3Service.headObject(anyString(), anyString()))
                .thenThrow(new AwsException("NoSuchKey", "not found", 404));

        assertThatThrownBy(() -> launcher.launch(function()))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Re-deploy the function code");
        verify(runtimeApiServerFactory).release(runtimeApiServer);
    }

    @Test
    void stopDeletesPodAndReleasesRuntimeApiPort() {
        Pod pod = new PodBuilder()
                .withNewMetadata().withName("floci-lambda-my-fn-abc12345").endMetadata()
                .build();
        client.pods().inNamespace("default").resource(pod).create();

        ContainerHandle handle = new ContainerHandle("floci-lambda-my-fn-abc12345", "my-fn",
                runtimeApiServer, ContainerState.WARM);
        launcher.stop(handle);

        assertThat(client.pods().inNamespace("default").withName("floci-lambda-my-fn-abc12345").get())
                .isNull();
        verify(runtimeApiServer).stop();
        verify(runtimeApiServerFactory).release(runtimeApiServer);
        assertThat(handle.getState()).isEqualTo(ContainerState.STOPPED);
    }

    @Test
    void isAliveReflectsPodPhase() {
        Pod running = new PodBuilder()
                .withNewMetadata().withName("pod-running").endMetadata()
                .withStatus(new PodStatusBuilder().withPhase("Running").build())
                .build();
        Pod pending = new PodBuilder()
                .withNewMetadata().withName("pod-pending").endMetadata()
                .withStatus(new PodStatusBuilder().withPhase("Pending").build())
                .build();
        client.pods().inNamespace("default").resource(running).create();
        client.pods().inNamespace("default").resource(pending).create();

        assertThat(launcher.isAlive(handleFor("pod-running"))).isTrue();
        assertThat(launcher.isAlive(handleFor("pod-pending"))).isFalse();
        assertThat(launcher.isAlive(handleFor("pod-absent"))).isFalse();
    }

    @Test
    void orphanSweepDeletesOnlyManagedPods() {
        Pod orphan = new PodBuilder()
                .withNewMetadata().withName("floci-lambda-old-fn-dead1234")
                .withLabels(Map.of(
                        "app.kubernetes.io/managed-by", "floci",
                        "floci.io/service", "lambda"))
                .endMetadata()
                .build();
        Pod unrelated = new PodBuilder()
                .withNewMetadata().withName("some-other-pod").endMetadata()
                .build();
        client.pods().inNamespace("default").resource(orphan).create();
        client.pods().inNamespace("default").resource(unrelated).create();

        // Fail the launch right after the sweep so the test doesn't need a running pod.
        when(imageResolver.resolve(anyString())).thenThrow(new RuntimeException("no image"));
        assertThatThrownBy(() -> launcher.launch(function()))
                .isInstanceOf(RuntimeException.class);

        Awaitility.await().atMost(Duration.ofSeconds(5)).until(
                () -> client.pods().inNamespace("default").withName("floci-lambda-old-fn-dead1234").get() == null);
        assertThat(client.pods().inNamespace("default").withName("some-other-pod").get()).isNotNull();
    }

    @Test
    void stopDeletesPodEvenWhenPortReleaseThrows() {
        Pod pod = new PodBuilder()
                .withNewMetadata().withName("floci-lambda-my-fn-abc12345").endMetadata()
                .build();
        client.pods().inNamespace("default").resource(pod).create();
        doThrow(new IllegalStateException("release failed"))
                .when(runtimeApiServerFactory).release(runtimeApiServer);
        AtomicBoolean streamClosed = new AtomicBoolean();
        ContainerHandle handle = new ContainerHandle("floci-lambda-my-fn-abc12345", "my-fn",
                runtimeApiServer, ContainerState.WARM);
        handle.setLogStream(() -> streamClosed.set(true));

        launcher.stop(handle);

        assertThat(client.pods().inNamespace("default").withName("floci-lambda-my-fn-abc12345").get())
                .isNull();
        assertThat(streamClosed).isTrue();
    }

    @Test
    void failedOrphanSweepIsRetriedWithoutKillingOwnPods() {
        Pod orphan = new PodBuilder()
                .withNewMetadata().withName("floci-lambda-old-fn-dead1234")
                .withLabels(Map.of(
                        "app.kubernetes.io/managed-by", "floci",
                        "floci.io/service", "lambda"))
                .endMetadata()
                .build();
        client.pods().inNamespace("default").resource(orphan).create();

        // First Kubernetes API access (the sweep's pod list) fails once.
        AtomicBoolean failedOnce = new AtomicBoolean();
        KubernetesApiClient flakyApiClient = spy(apiClient);
        doAnswer(invocation -> {
            if (failedOnce.compareAndSet(false, true)) {
                throw new RuntimeException("kube api down");
            }
            return invocation.callRealMethod();
        }).when(flakyApiClient).listPods(anyString(), anyMap());
        KubernetesPodLauncher retryingLauncher = new KubernetesPodLauncher(flakyApiClient, config, regionResolver,
                runtimeApiServerFactory, imageResolver, addressResolver, awsEnv, layerService,
                new LambdaPodSpecFactory(config), logStreamer, s3Service, presignGenerator, System::nanoTime);

        markPodPhaseInBackground("Running");
        ContainerHandle handle = retryingLauncher.launch(function());
        assertThat(client.pods().inNamespace("default").withName("floci-lambda-old-fn-dead1234").get())
                .as("orphan survives the failed sweep")
                .isNotNull();

        // The next launch retries the sweep. Fail it right after the sweep so the
        // test does not need a second running pod.
        when(imageResolver.resolve(anyString())).thenThrow(new RuntimeException("no image"));
        assertThatThrownBy(() -> retryingLauncher.launch(function()))
                .isInstanceOf(RuntimeException.class);

        Awaitility.await().atMost(Duration.ofSeconds(5)).until(
                () -> client.pods().inNamespace("default").withName("floci-lambda-old-fn-dead1234").get() == null);
        assertThat(client.pods().inNamespace("default").withName(handle.getContainerId()).get())
                .as("the retried sweep must not delete this process's own pod")
                .isNotNull();
    }

    private ContainerHandle handleFor(String podName) {
        return new ContainerHandle(podName, "my-fn", runtimeApiServer, ContainerState.WARM);
    }

    @Test
    void tlsOnPublishesTheCaBundleAsAConfigMapAndTheFunctionEnvWins() throws Exception {
        String bundlePem = enableTlsWithBundle();
        markPodPhaseInBackground("Running");
        LambdaFunction fn = function();
        fn.setEnvironment(Map.of("SSL_CERT_FILE", "/my/own.pem"));

        ContainerHandle handle = launcher.launch(fn);

        ConfigMap configMap = client.configMaps().inNamespace("default").withName(KubernetesPodLauncher.CA_CONFIG_MAP_NAME).get();
        assertThat(configMap.getData()).containsEntry(KubernetesPodLauncher.CA_CONFIG_MAP_KEY, bundlePem);
        List<EnvVar> env = client.pods().inNamespace("default").withName(handle.getContainerId()).get()
                .getSpec().getContainers().getFirst().getEnv();
        assertThat(env).extracting(EnvVar::getName, EnvVar::getValue).contains(
                tuple("SSL_CERT_FILE", "/my/own.pem"),
                tuple("CURL_CA_BUNDLE", "/etc/floci-ca-bundle.pem"),
                tuple("REQUESTS_CA_BUNDLE", "/etc/floci-ca-bundle.pem"),
                tuple("NODE_EXTRA_CA_CERTS", "/etc/floci-ca-bundle.pem"),
                tuple("AWS_CA_BUNDLE", "/etc/floci-ca-bundle.pem"));
        assertThat(env).extracting(EnvVar::getName).containsOnlyOnce("SSL_CERT_FILE");
    }

    /** TLS on with a bundle under {@link #tempDir}, the file the boot would have written; returns its PEM. */
    private String enableTlsWithBundle() throws Exception {
        System.setProperty("floci.tls.enabled", "false");
        new TlsConfigSource(); // forgets the static directory a TLS-on bootstrap in another test class left behind
        System.clearProperty("floci.tls.enabled");
        EmulatorConfig.TlsConfig tls = mock(EmulatorConfig.TlsConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        when(config.tls()).thenReturn(tls);
        when(tls.enabled()).thenReturn(true);
        when(config.storage()).thenReturn(storage);
        when(storage.persistentPath()).thenReturn(tempDir.toString());
        String bundlePem = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n";
        Files.writeString(Files.createDirectories(tempDir.resolve("tls")).resolve("floci-ca-bundle.pem"), bundlePem);
        return bundlePem;
    }
}
