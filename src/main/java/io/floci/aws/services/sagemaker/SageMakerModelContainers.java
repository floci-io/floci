package io.floci.aws.services.sagemaker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.ModelResource;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.RetryingTarCopier;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Shared container setup, model artifact unpacking and health check for SageMaker serving containers. */
final class SageMakerModelContainers {

    static final int PORT = 8080;
    static final int DEFAULT_FILE_MODE = 0644;
    static final Duration PING_TIMEOUT = Duration.ofSeconds(120);
    static final Duration PING_REQUEST_TIMEOUT = Duration.ofSeconds(2);
    private static final int PING_LOG_FREQUENCY = 15;

    private SageMakerModelContainers() {
    }

    static boolean isMultiContainer(ModelResource model) {
        return model.containers != null && model.containers.size() > 1;
    }

    static ContainerBuilder.Builder servingContainer(ContainerBuilder containerBuilder, EmulatorConfig config,
                                                     String image, String name, List<String> env,
                                                     Map<String, Object> primaryContainer,
                                                     Map<String, String> labels) {
        ContainerBuilder.Builder builder = containerBuilder.newContainer(image)
                .withName(name)
                .withEnv(env)
                .withDockerNetwork(config.services().sagemaker().dockerNetwork())
                .withHostDockerInternalOnLinux()
                .withEmbeddedDns()
                .withPortBinding(PORT, 0)
                .withLogRotation()
                .withLabels(labels);
        applyEntrypoint(builder, primaryContainer, "serve");
        return builder;
    }

    /**
     * The variables of a serving container: those Floci sets, which the model may replace, and {@code jobEnv}, which
     * only adds to them and replaces what the model set.
     */
    static List<String> servingEnvironment(EmulatorConfig config, ContainerDetector containerDetector,
                                           String region, Map<String, String> modelEnv,
                                           Map<String, String> jobEnv) {
        Map<String, String> merged = new LinkedHashMap<>();
        merged.put("SAGEMAKER_BIND_TO_PORT", Integer.toString(PORT));
        merged.put("SAGEMAKER_REGION", region);
        merged.put("AWS_REGION", region);
        merged.put("AWS_DEFAULT_REGION", region);
        merged.put("AWS_ACCESS_KEY_ID", "test");
        merged.put("AWS_SECRET_ACCESS_KEY", "test");
        merged.put("AWS_SESSION_TOKEN", "test");
        String endpoint = "http://" + resolveEndpointHostname(config, containerDetector) + ":" + config.port();
        merged.put("AWS_ENDPOINT_URL", endpoint);
        merged.put("FLOCI_ENDPOINT", endpoint);
        Map<String, String> added = new LinkedHashMap<>(jobEnv);
        added.keySet().removeAll(merged.keySet());
        putAll(merged, modelEnv);
        putAll(merged, added);
        return merged.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue())
                .toList();
    }

    private static void putAll(Map<String, String> target, Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return;
        }
        source.forEach((key, value) -> target.put(key, value == null ? "" : value));
    }

    private static String resolveEndpointHostname(EmulatorConfig config, ContainerDetector containerDetector) {
        return containerDetector.isRunningInContainer()
                ? config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX)
                : "host.docker.internal";
    }

    static void applyEntrypoint(ContainerBuilder.Builder builder, Map<String, Object> container, String defaultCommand) {
        Object entrypoint = container.get("ContainerEntrypoint");
        Object arguments = container.get("ContainerArguments");
        if (entrypoint instanceof List<?> list && !list.isEmpty()) {
            builder.withEntrypoint(list.stream().map(String::valueOf).toList());
            if (arguments instanceof List<?> args) {
                builder.withCmd(args.stream().map(String::valueOf).toList());
            }
        } else if (arguments instanceof List<?> args && !args.isEmpty()) {
            builder.withCmd(args.stream().map(String::valueOf).toList());
        } else {
            builder.withCmd(List.of(defaultCommand));
        }
    }

    static void copyModelData(S3Service s3Service, ContainerLifecycleManager lifecycleManager,
                              String accountId, String region, String containerId, String s3Uri,
                              long backoffMillis) throws Exception {
        S3Uri uri = S3Uri.parse(s3Uri);
        S3Object object = RequestScopes.callAsService(accountId, region,
                () -> s3Service.getObject(uri.bucket(), uri.key()));
        byte[] tarData = tarModelData(object.getData(), uri.key());
        RetryingTarCopier.copyStreamed(lifecycleManager.getDockerClient(), containerId, "/",
                "sagemaker-model-data", out -> out.write(tarData),
                RetryingTarCopier.DEFAULT_MAX_ATTEMPTS, backoffMillis);
    }

    private static byte[] tarModelData(byte[] data, String key) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(out)) {
            if (key.endsWith(".tar.gz") || key.endsWith(".tgz")) {
                try (TarArchiveInputStream in = new TarArchiveInputStream(
                        new GzipCompressorInputStream(new ByteArrayInputStream(data)))) {
                    TarArchiveEntry entry;
                    while ((entry = in.getNextEntry()) != null) {
                        if (!in.canReadEntryData(entry) || entry.isDirectory()) {
                            continue;
                        }
                        Path normalized = Path.of(entry.getName()).normalize();
                        if (normalized.isAbsolute() || normalized.startsWith("..")) {
                            continue;
                        }
                        addFile(tar, "opt/ml/model/" + normalized, in.readAllBytes());
                    }
                }
            } else {
                addFile(tar, "opt/ml/model/" + key.substring(key.lastIndexOf('/') + 1), data);
            }
        }
        return out.toByteArray();
    }

    static void addFile(TarArchiveOutputStream tar, String path, byte[] data) throws Exception {
        TarArchiveEntry entry = new TarArchiveEntry(path);
        entry.setSize(data.length);
        entry.setMode(DEFAULT_FILE_MODE);
        tar.putArchiveEntry(entry);
        tar.write(data);
        tar.closeArchiveEntry();
    }

    /** Waits until the container answers {@code /ping} with 200, or until {@code ended} completes. */
    static void waitForPing(HttpClient httpClient, String host, int port, Duration timeout, Duration pollInterval,
                            CompletableFuture<?> ended, Logger log, String label) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        HttpRequest ping = HttpRequest.newBuilder(URI.create("http://" + host + ":" + port + "/ping"))
                .timeout(PING_REQUEST_TIMEOUT).GET().build();
        int failures = 0;
        while (!ended.isDone()) {
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException("Container did not pass /ping health check");
            }
            try {
                if (httpClient.send(ping, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return;
                }
                failures++;
            } catch (ConnectException | HttpTimeoutException e) {
                failures++;
                if (failures % PING_LOG_FREQUENCY == 0) {
                    log.warnv("Still waiting for SageMaker {0} ping after {1} failures: {2}",
                            label, failures, e.getMessage());
                } else {
                    log.debugv("Waiting for SageMaker {0} ping: {1}", label, e.getMessage());
                }
            } catch (IOException e) {
                failures++;
                log.warnv("Waiting for SageMaker {0} ping failed: {1}", label, e.getMessage());
            }
            try {
                ended.get(pollInterval.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException | ExecutionException expected) {
                log.tracev("SageMaker {0} ping: {1}", label, expected.getMessage());
            }
        }
    }
}
