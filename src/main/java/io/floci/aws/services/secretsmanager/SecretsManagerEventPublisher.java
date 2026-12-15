package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.Resettable;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.eventbridge.EventBridgeService;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Emits successful secret API writes, without copying credential-bearing request bodies. */
@ApplicationScoped
public class SecretsManagerEventPublisher implements Resettable {
    private static final Logger LOG = Logger.getLogger(SecretsManagerEventPublisher.class);
    private static final long RESET_DRAIN_TIMEOUT_SECONDS = 30;

    private final CloudTrailService cloudTrail;
    private final EventBridgeService eventBridge;
    private final AccountResolver accounts;
    private final ObjectMapper mapper;
    private final Executor deliveries;
    private final Object deliveryLock = new Object();
    private long generation;
    private int activeDeliveries;
    private boolean paused;
    private boolean stopped;

    @Inject
    public SecretsManagerEventPublisher(CloudTrailService cloudTrail, EventBridgeService eventBridge,
                                       AccountResolver accounts, ObjectMapper mapper) {
        this(cloudTrail, eventBridge, accounts, mapper, new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(256),
                Thread.ofPlatform().daemon().name("secret-event-publisher-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy()));
    }

    SecretsManagerEventPublisher(CloudTrailService cloudTrail, EventBridgeService eventBridge,
                                AccountResolver accounts, ObjectMapper mapper, Executor deliveries) {
        this.cloudTrail = cloudTrail;
        this.eventBridge = eventBridge;
        this.accounts = accounts;
        this.mapper = mapper;
        this.deliveries = deliveries;
    }

    @PreDestroy
    void shutdown() {
        synchronized (deliveryLock) {
            stopped = true;
            paused = true;
            discardPending();
        }
        if (deliveries instanceof ExecutorService executorService) {
            executorService.shutdownNow();
        }
    }

    @Override
    public void beforeReset() {
        synchronized (deliveryLock) {
            paused = true;
            discardPending();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(RESET_DRAIN_TIMEOUT_SECONDS);
            while (activeDeliveries > 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new IllegalStateException("Secrets Manager event deliveries did not drain before reset");
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(deliveryLock, remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while draining Secrets Manager events before reset", e);
                }
            }
        }
    }

    @Override
    public void clear() {
        synchronized (deliveryLock) {
            discardPending();
        }
    }

    @Override
    public void afterReset() {
        synchronized (deliveryLock) {
            if (!stopped) {
                paused = false;
            }
        }
    }

    private void discardPending() {
        generation++;
        if (deliveries instanceof ThreadPoolExecutor executor) {
            executor.getQueue().clear();
        }
    }

    public void secretWritten(String action, JsonNode request, JsonNode response, String region, String authorization) {
        synchronized (deliveryLock) {
            if (paused || stopped) {
                LOG.warnv("Dropped Secrets Manager {0} event while publisher is {1}",
                        action, stopped ? "stopped" : "resetting");
                return;
            }
            try {
                ObjectNode parameters = mapper.createObjectNode();
                copy(request, parameters, "SecretId", "secretId");
                copy(request, parameters, "ClientRequestToken", "clientRequestToken");
                copy(request, parameters, "VersionStages", "versionStages");
                copy(request, parameters, "KmsKeyId", "kmsKeyId");
                ObjectNode result = mapper.createObjectNode();
                copy(response, result, "ARN", "arn");
                copy(response, result, "Name", "name");
                copy(response, result, "VersionId", "versionId");
                cloudTrail.emitManagementEvent(new CloudTrailService.ManagementEventInput(
                        ServicePrincipals.of("secretsmanager"), action, region,
                        accounts.extractAccessKeyId(authorization), parameters, result)).ifPresent(record ->
                        queueEvent(action, record, JsonNodes.asText(result.path("arn"))));
            } catch (RuntimeException e) {
                // The API write is already committed. Notification failures must not turn it into a failed write.
                LOG.warnv(e, "Failed to publish Secrets Manager {0} event", action);
            }
        }
    }

    private void queueEvent(String action, ObjectNode record, String secretArn) {
        String accountId = JsonNodes.asText(record.path("recipientAccountId"));
        String region = JsonNodes.asText(record.path("awsRegion"));
        String detail = record.toString();
        long eventGeneration = generation;
        deliveries.execute(() -> {
            synchronized (deliveryLock) {
                if (paused || stopped || eventGeneration != generation) {
                    return;
                }
                activeDeliveries++;
            }
            try {
                RequestScopes.runAs(accountId, region, () -> eventBridge.publishServiceEvent(
                        "aws.secretsmanager", "AWS API Call via CloudTrail", detail, secretArn, region));
            } catch (RuntimeException e) {
                LOG.warnv(e, "Failed to deliver Secrets Manager {0} event", action);
            } finally {
                synchronized (deliveryLock) {
                    activeDeliveries--;
                    deliveryLock.notifyAll();
                }
            }
        });
    }

    private static void copy(JsonNode source, ObjectNode target, String from, String to) {
        JsonNode value = source.path(from);
        if (value.isString()) {
            target.put(to, JsonNodes.asText(value));
        } else if ("VersionStages".equals(from) && value.isArray()) {
            value.forEach(stage -> {
                if (stage.isString()) {
                    target.withArray(to).add(JsonNodes.asText(stage));
                }
            });
        }
    }
}
