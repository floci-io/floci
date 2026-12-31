package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.autoscaling.model.InstanceLaunchRequest;
import io.floci.aws.services.autoscaling.model.InstanceLaunchResult;
import io.floci.core.storage.StorageBackedMap;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** LaunchInstances: one launch per client token, whose repeats get the first answer for eight hours. */
@ApplicationScoped
class AutoScalingInstanceLauncher {

    /** "Client tokens have an 8-hour lifetime from the initial request", in the Auto Scaling user guide. */
    private static final Duration CLIENT_TOKEN_LIFETIME = Duration.ofHours(8);

    private final AutoScalingService service;
    private final AutoScalingReconciler reconciler;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final Map<String, InstanceLaunchResult> results;
    private final Set<String> inProgress = ConcurrentHashMap.newKeySet();

    @Inject
    AutoScalingInstanceLauncher(AutoScalingService service, AutoScalingReconciler reconciler,
                                RegionResolver regionResolver, StorageFactory storageFactory, Clock clock) {
        this.service = service;
        this.reconciler = reconciler;
        this.regionResolver = regionResolver;
        this.clock = clock;
        this.results = new StorageBackedMap<>(storageFactory.create("autoscaling",
                "autoscaling-launch-requests.json", new TypeReference<Map<String, InstanceLaunchResult>>() {}));
    }

    InstanceLaunchResult launch(String region, String clientToken, InstanceLaunchRequest request) {
        String key = region + "::" + clientToken;
        String launchKey = regionResolver.getAccountId() + "::" + key;
        if (!inProgress.add(launchKey)) {
            throw new AwsException("IdempotentCallInProgress",
                    "Another request with the same client token is in progress.", 500);
        }
        try {
            Instant now = clock.instant();
            results.entrySet().stream()
                    .filter(entry -> !now.isBefore(entry.getValue().requestedAt().plus(CLIENT_TOKEN_LIFETIME)))
                    .map(Map.Entry::getKey).toList().forEach(results::remove);
            InstanceLaunchResult earlier = results.get(key);
            if (earlier != null && !earlier.request().equals(request)) {
                throw new AwsException("IdempotentParameterMismatch", "Different request parameters found in the last "
                        + "request used with the provided token name", 400);
            }
            if (earlier != null && earlier.answered()) {
                return earlier;
            }
            String asgName = request.autoScalingGroupName();
            service.requireGroup(region, asgName, AutoScalingService.launchedGroupNotFound(asgName));
            // Kept before anything is launched, so a repeat after an interruption finds what EC2 accepted.
            InstanceLaunchResult started = earlier != null ? earlier : InstanceLaunchResult.started(request, now);
            InstanceLaunchResult result = reconciler.launchRequested(region, request, started.requestedAt(),
                    index -> launchToken(key, started.requestedAt(), index), () -> results.put(key, started));
            results.put(key, result);
            return result;
        } finally {
            inProgress.remove(launchKey);
        }
    }

    // The EC2 client token of one instance of the request, the same on every attempt at it.
    private static String launchToken(String key, Instant requestedAt, int index) {
        return UUID.nameUUIDFromBytes((key + "::" + requestedAt.toEpochMilli() + "::" + index)
                .getBytes(StandardCharsets.UTF_8)).toString();
    }
}
