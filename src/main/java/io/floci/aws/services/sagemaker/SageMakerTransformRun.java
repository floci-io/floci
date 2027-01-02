package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.sagemaker.SageMakerTransformBatches.BatchReader;
import io.floci.aws.services.sagemaker.model.SageMakerTransformJob;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Sends the input objects of a transform job to its container and stores what it answers. One thread reads the
 * objects in turn and a batch is only read once it may be sent, so no more of them are in memory than
 * {@code MaxConcurrentTransforms}.
 */
final class SageMakerTransformRun {

    private static final Logger LOG = Logger.getLogger(SageMakerTransformRun.class);

    private static final int MAX_ERROR_BODY_LENGTH = 200;
    /** Before a request that did not get through is sent again. Long enough to hear that the container has exited. */
    private static final long RETRY_DELAY_MILLIS = 500;
    private static final String DEFAULT_CONTENT_TYPE = "application/octet-stream";

    private final SageMakerTransformJob job;
    private final S3Uri input;
    private final S3Uri output;
    private final SageMakerTransformSettings settings;
    private final URI invocations;
    private final CompletableFuture<?> ended;
    private final S3Service s3Service;
    private final HttpClient httpClient;
    private final Semaphore permits;
    private final List<String> failures = new CopyOnWriteArrayList<>();
    /** The objects whose answers are still kept. */
    private final Set<Transform> unfinished = ConcurrentHashMap.newKeySet();

    /**
     * @param ended completes when the run has to end early, because of a stop or because the container has exited
     */
    SageMakerTransformRun(SageMakerTransformJob job, S3Uri input, S3Uri output, SageMakerTransformSettings settings,
                          URI invocations, CompletableFuture<?> ended, S3Service s3Service, HttpClient httpClient) {
        this.job = job;
        this.input = input;
        this.output = output;
        this.settings = settings;
        this.invocations = invocations;
        this.ended = ended;
        this.s3Service = s3Service;
        this.httpClient = httpClient;
        this.permits = new Semaphore(settings.maxConcurrentTransforms());
    }

    /** An input object on its way, until the last of its batches is answered. */
    private static final class Transform {
        private final String key;
        private final SageMakerTransformAnswers answers;
        /** The batches without an answer, and one more while the object is being read. */
        private final AtomicInteger open = new AtomicInteger(1);
        private final AtomicReference<String> error = new AtomicReference<>();
        private volatile String contentType;
        private int batches;

        private Transform(String key, SageMakerTransformAnswers answers) {
            this.key = key;
            this.answers = answers;
        }
    }

    /**
     * Returns what went wrong, an entry for each object that has no output. A bad object does not keep the others
     * from being processed. Once {@link #ended} is complete the result says nothing.
     */
    List<String> transform() throws InterruptedException, IOException {
        List<S3Object> objects = inAccount(
                () -> s3Service.listObjects(input.bucket(), input.key(), null, Integer.MAX_VALUE));
        Set<String> outputKeys = new HashSet<>();
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            ended.whenComplete((ignored, error) -> workers.shutdownNow());
            for (S3Object object : objects) {
                if (object.getKey().endsWith("/") || ended.isDone()) {
                    continue;
                }
                if (outputKeys.add(outputKey(object.getKey()))) {
                    Transform transform = new Transform(object.getKey(), SageMakerTransformAnswers.open());
                    unfinished.add(transform);
                    read(transform, workers);
                } else {
                    failed(object.getKey(), "Another input object has the same output, " + outputKey(object.getKey()));
                }
            }
        } catch (RejectedExecutionException e) {
            LOG.debugv("Transform job {0} ended while it was reading its input", job.transformJobName);
        } finally {
            List.copyOf(unfinished).forEach(this::discardAnswers);
        }
        return failures;
    }

    private void read(Transform object, ExecutorService workers) throws InterruptedException {
        try (InputStream body = open(object)) {
            if (settings.streamsObjects()) {
                if (body.read() >= 0) {
                    permits.acquire();
                    submit(object, null, workers);
                }
            } else {
                BatchReader batches = SageMakerTransformBatches.reader(
                        body, settings.splitMode(), settings.strategy(), settings.maxPayloadBytes());
                for (byte[] batch = next(object, batches); batch != null; batch = next(object, batches)) {
                    submit(object, batch, workers);
                }
            }
        } catch (RejectedExecutionException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            object.error.compareAndSet(null, messageOf(e));
        }
        finishPart(object);
    }

    private InputStream open(Transform object) throws IOException {
        InputStream body = inAccount(() -> s3Service.openObject(input.bucket(), object.key, null)).body();
        if (!settings.gzip()) {
            return body;
        }
        try {
            return new GzipCompressorInputStream(body, true);
        } catch (IOException e) {
            body.close();
            throw e;
        }
    }

    /** @param batch the request body, or null to send the object as it is read */
    private void submit(Transform object, byte[] batch, ExecutorService workers) {
        int position = object.batches++;
        object.open.incrementAndGet();
        workers.execute(() -> send(object, position, batch));
    }

    /** The next batch of {@code object}, with the permit to send it, or null when there is none to send. */
    private byte[] next(Transform object, BatchReader batches) throws IOException, InterruptedException {
        permits.acquire();
        byte[] batch = null;
        try {
            batch = object.error.get() == null && !ended.isDone() ? batches.nextBatch() : null;
            return batch;
        } finally {
            if (batch == null) {
                permits.release();
            }
        }
    }

    private void send(Transform object, int position, byte[] batch) {
        try {
            if (object.error.get() == null) {
                HttpResponse<byte[]> answer = invoke(object, batch);
                object.answers.add(position, answer.body());
                answer.headers().firstValue("Content-Type").ifPresent(type -> object.contentType = type);
            }
        } catch (IOException | RuntimeException e) {
            object.error.compareAndSet(null, messageOf(e));
        } catch (InterruptedException e) {
            object.error.compareAndSet(null, "The transform job ended");
        } finally {
            finishPart(object);
            permits.release();
        }
    }

    /** Sends one batch, again after an answer that is no 2xx, a timeout or a lost connection while retries are left. */
    private HttpResponse<byte[]> invoke(Transform object, byte[] batch) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(invocations);
        if (settings.contentType() != null && !settings.contentType().isBlank()) {
            request.header("Content-Type", settings.contentType());
        }
        if (settings.accept() != null && !settings.accept().isBlank()) {
            request.header("Accept", settings.accept());
        }
        for (int retries = settings.maxRetries(); ; retries--) {
            String error;
            boolean unreachable = false;
            try (InputStream streamed = batch == null ? open(object) : InputStream.nullInputStream()) {
                request.POST(batch == null ? HttpRequest.BodyPublishers.ofInputStream(() -> streamed)
                        : HttpRequest.BodyPublishers.ofByteArray(batch));
                CompletableFuture<HttpResponse<byte[]>> sent =
                        httpClient.sendAsync(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                try {
                    HttpResponse<byte[]> answer = sent.get(settings.timeout().toMillis(), TimeUnit.MILLISECONDS);
                    if (answer.statusCode() / 100 == 2) {
                        return answer;
                    }
                    error = refusal(answer);
                } catch (TimeoutException e) {
                    error = "The container did not answer within " + settings.timeout().toSeconds() + " seconds";
                } catch (ExecutionException e) {
                    error = "The request to the container failed: " + messageOf(e.getCause());
                    unreachable = true;
                } finally {
                    sent.cancel(true);
                }
            }
            if (retries == 0 || unreachable && endsWithinTheRetryDelay()) {
                throw new IOException(error);
            }
        }
    }

    private boolean endsWithinTheRetryDelay() throws InterruptedException {
        try {
            ended.get(RETRY_DELAY_MILLIS, TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException e) {
            return false;
        } catch (ExecutionException e) {
            return true;
        }
    }

    private static String refusal(HttpResponse<byte[]> answer) {
        String body = new String(answer.body(), StandardCharsets.UTF_8).strip();
        return "The container answered with status " + answer.statusCode() + (body.isEmpty() ? ""
                : ": " + body.substring(0, body.offsetByCodePoints(0,
                        Math.min(body.codePointCount(0, body.length()), MAX_ERROR_BODY_LENGTH))));
    }

    /** A batch of the object is answered, or the object is read. After the last of them its output is stored. */
    private void finishPart(Transform object) {
        if (object.open.decrementAndGet() > 0 || ended.isDone()) {
            return;
        }
        if (object.error.get() == null) {
            try {
                store(object);
            } catch (RuntimeException e) {
                object.error.set(messageOf(e));
            }
        }
        if (object.error.get() != null) {
            failed(object.key, object.error.get());
        }
        discardAnswers(object);
    }

    private void failed(String key, String error) {
        LOG.warnv("Transform job {0} has no output for s3://{1}/{2}: {3}",
                job.transformJobName, input.bucket(), key, error);
        failures.add("s3://" + input.bucket() + "/" + key + ": " + error);
    }

    private void discardAnswers(Transform object) {
        unfinished.remove(object);
        try {
            object.answers.close();
        } catch (IOException e) {
            LOG.debugv("Could not remove the kept answers for {0}: {1}", object.key, e.getMessage());
        }
    }

    private void store(Transform object) {
        String contentType = settings.accept() != null && !settings.accept().isBlank() ? settings.accept()
                : object.contentType != null ? object.contentType : DEFAULT_CONTENT_TYPE;
        inAccount(() -> s3Service.putObjectFromStream(output.bucket(), outputKey(object.key),
                object.answers.inOrder(object.batches, settings.assembleMode()), contentType, Map.of()));
    }

    /**
     * Below the output path as the object is below the input prefix, with {@code .out} at the end. A prefix that is
     * no folder of the object is taken up to its last slash, so {@code data/in} keeps {@code in2/} of
     * {@code data/in2/a.csv}.
     */
    private String outputKey(String inputKey) {
        String folder = output.key().isEmpty() || output.key().endsWith("/") ? output.key() : output.key() + "/";
        String prefix = inputKey.startsWith(input.key() + "/") ? input.key() + "/" : input.key();
        return folder + inputKey.substring(prefix.lastIndexOf('/') + 1) + ".out";
    }

    private <T> T inAccount(Supplier<T> call) {
        return RequestScopes.callAsService(job.accountId, job.region, call::get);
    }

    static String messageOf(Throwable error) {
        return error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName() : error.getMessage();
    }
}
