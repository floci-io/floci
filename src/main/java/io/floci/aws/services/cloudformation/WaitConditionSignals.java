package io.floci.aws.services.cloudformation;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.model.WaitConditionHandle;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * The signals sent to each {@code AWS::CloudFormation::WaitConditionHandle}, and the wait conditions waiting on them.
 *
 * <p>On AWS a handle is a presigned Amazon S3 URL, and its wait condition "checks the URL for the required number of
 * success signals or for a failure signal" (CloudFormation Template Reference, WaitConditionHandle). Floci serves the
 * URL itself, at {@code /_floci/cfn-waitcondition/<token>} under an unguessable token, so a signal needs no credentials, as
 * on AWS. A handle keeps every signal it receives from the moment it exists: one sent before its wait condition starts
 * counts, and a handle a later stack update reuses still holds the signals of the earlier operation, which is why AWS
 * asks for a new handle each time ("If you reuse a wait condition handle, the wait condition might evaluate old
 * signals from a previous create or update stack command", WaitConditionHandle, Template Reference). The handles are
 * stored beside the stacks, so a URL a stack holds goes on receiving signals after a restart.
 */
@ApplicationScoped
public class WaitConditionSignals {

    private static final Logger LOG = Logger.getLogger(WaitConditionSignals.class);

    /** The path the handle URLs are served under, after Floci's base URL. */
    public static final String PATH = "/_floci/cfn-waitcondition/";

    /** Told when a wait starts holding the thread that called {@link #await}, and when it lets the thread go. */
    public interface WaitListener {

        void waitStarted();

        void waitEnded();
    }

    private static final WaitListener NO_LISTENER = new WaitListener() {
        @Override
        public void waitStarted() {
            // nothing to tell
        }

        @Override
        public void waitEnded() {
            // nothing to tell
        }
    };

    // The handles by the token their URL carries, each in the account of the stack that holds it.
    private final AccountAwareStorageBackend<WaitConditionHandle> store;
    private final ConcurrentHashMap<String, Handle> handles = new ConcurrentHashMap<>();
    // The handles each stack's wait conditions are waiting on, so a cancellation can wake them.
    private final ConcurrentHashMap<String, Set<Handle>> waitingByStack = new ConcurrentHashMap<>();
    private final Set<String> cancelledStacks = ConcurrentHashMap.newKeySet();
    // The stack each nested stack's execution runs inside, while it runs. A nested stack runs on the thread of the
    // stack that holds it, so a cancellation of that stack ends the waits of the stacks nested in it too.
    private final ConcurrentHashMap<String, String> parentStacks = new ConcurrentHashMap<>();
    private volatile WaitListener waitListener = NO_LISTENER;

    @Inject
    public WaitConditionSignals(StorageFactory storageFactory) {
        this(storageFactory.create("cloudformation", "cloudformation-wait-condition-handles.json",
                new TypeReference<Map<String, WaitConditionHandle>>() {}));
    }

    /** Handles kept in memory only, for a service built outside the container. */
    public WaitConditionSignals() {
        this(AccountAwareStorageBackend.inMemory("000000000000"));
    }

    WaitConditionSignals(AccountAwareStorageBackend<WaitConditionHandle> store) {
        this.store = store;
    }

    /** Reads the stored handles back, with the signals they had received. */
    @PostConstruct
    void loadPersistedHandles() {
        for (AccountAwareStorageBackend.AccountEntry<WaitConditionHandle> entry
                : store.scanAllAccountEntries(key -> true)) {
            WaitConditionHandle stored = entry.value();
            Handle handle = new Handle(entry.accountId(), stored.getId());
            for (WaitConditionHandle.Signal signal : stored.getSignals()) {
                handle.signals.putIfAbsent(signal.getUniqueId(), signal);
            }
            handles.put(entry.key(), handle);
        }
        if (!handles.isEmpty()) {
            LOG.infov("Loaded {0} CloudFormation wait condition handle(s) from storage", handles.size());
        }
    }

    /** Sets what is told when a wait starts and stops holding its thread. */
    public void setWaitListener(WaitListener listener) {
        this.waitListener = listener == null ? NO_LISTENER : listener;
    }

    /** How a wait ended. {@code data} is the counted signals' UniqueId to Data, in the order they arrived. */
    public record Outcome(Result result, String reason, Map<String, String> data) {

        public enum Result { SUCCESS, FAILURE, TIMEOUT, CANCELLED }
    }

    // A handle's identity and its signals by UniqueId, in arrival order. A UniqueId already present is a
    // retransmission, which AWS ignores (User Guide, "Wait condition signal syntax"), so the first signal with it
    // stands.
    private static final class Handle {
        private final String accountId;
        private final String id;
        private final Map<String, WaitConditionHandle.Signal> signals = new LinkedHashMap<>();

        private Handle(String accountId, String id) {
            this.accountId = accountId;
            this.id = id;
        }

        // A copy for the store, which may write it after the monitor is released. Caller holds the monitor.
        private WaitConditionHandle stored() {
            return new WaitConditionHandle(id, List.copyOf(signals.values()));
        }
    }

    /**
     * Opens a handle and returns the token its URL carries. {@code id} is the handle's identity, the stack's ARN and
     * the handle's logical id, which a wait condition on the handle takes as its own physical id; {@code accountId}
     * is the account of the stack.
     */
    public String createHandle(String accountId, String id) {
        String token = UUID.randomUUID().toString();
        Handle handle = new Handle(accountId, id);
        synchronized (handle) {
            handles.put(token, handle);
            store.putForAccount(accountId, token, handle.stored());
        }
        return token;
    }

    /** The identity {@link #createHandle} gave the handle {@code token} names, or empty for a token Floci does not know. */
    public Optional<String> handleId(String token) {
        Handle handle = token == null ? null : handles.get(token);
        return handle == null ? Optional.empty() : Optional.of(handle.id);
    }

    /** Forgets the handle {@code token} names, with its signals. */
    public void removeHandle(String token) {
        Handle handle = token == null ? null : handles.remove(token);
        if (handle != null) {
            // Under the monitor a signal writes the handle under, so a signal that raced the removal cannot store the
            // handle again after this delete.
            synchronized (handle) {
                store.deleteForAccount(handle.accountId, token);
            }
        }
    }

    /** The token in a handle URL, or empty for a value that is not one. */
    public static Optional<String> tokenOf(String handleUrl) {
        if (handleUrl == null) {
            return Optional.empty();
        }
        int at = handleUrl.lastIndexOf(PATH);
        if (at < 0) {
            return Optional.empty();
        }
        String token = handleUrl.substring(at + PATH.length());
        int end = indexOfAny(token, '?', '#', '/');
        token = end < 0 ? token : token.substring(0, end);
        return token.isEmpty() ? Optional.empty() : Optional.of(token);
    }

    private static int indexOfAny(String value, char... chars) {
        for (int i = 0; i < value.length(); i++) {
            for (char c : chars) {
                if (value.charAt(i) == c) {
                    return i;
                }
            }
        }
        return -1;
    }

    /**
     * Records a signal PUT to the handle {@code token} names and wakes its wait condition. A signal to no handle, or
     * one that is not the documented JSON with a Status of SUCCESS or FAILURE and a UniqueId, counts for nothing: the
     * UniqueId "identifies the signal to CloudFormation" (User Guide, "Wait condition signal syntax"), and a signal
     * without one is no signal the wait condition can count, or name in a failure.
     */
    public void signal(String token, JsonNode body) {
        Handle handle = token == null ? null : handles.get(token);
        if (handle == null) {
            // The token is a capability: it stays out of the log, even when no handle holds it.
            LOG.debug("Received a wait condition signal for an unknown handle");
            return;
        }
        String status = body == null ? null : text(body.get("Status"));
        if (!"SUCCESS".equals(status) && !"FAILURE".equals(status)) {
            LOG.warnv("Ignoring a wait condition signal whose Status is {0}, not SUCCESS or FAILURE", status);
            return;
        }
        String uniqueId = text(body.get("UniqueId"));
        if (uniqueId == null || uniqueId.isBlank()) {
            // The handle's token lets its holder signal the wait condition, so it stays out of the log.
            LOG.warn("Ignoring a wait condition signal without a UniqueId");
            return;
        }
        String reason = text(body.get("Reason"));
        WaitConditionHandle.Signal signal = new WaitConditionHandle.Signal(status, uniqueId, text(body.get("Data")),
                reason == null ? "" : reason);
        synchronized (handle) {
            if (handle.signals.putIfAbsent(uniqueId, signal) == null && handles.get(token) == handle) {
                store.putForAccount(handle.accountId, token, handle.stored());
            }
            handle.notifyAll();
        }
    }

    private static String text(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        return node.isString() ? node.asString() : node.toString();
    }

    /**
     * Waits until the handle {@code token} names holds {@code count} success signals, a failure signal, or
     * {@code timeout} passes, whichever comes first, reading the signals in the order they arrived. A handle Floci
     * does not know receives no signal, so the wait runs out. {@link #cancel} ends the wait early, for the stack
     * whose id is {@code stackId} or a stack it is nested in. The {@link WaitListener} is told while the wait holds
     * the thread.
     */
    public Outcome await(String token, int count, Duration timeout, String stackId) {
        Handle known = token == null ? null : handles.get(token);
        Handle handle = known != null ? known : new Handle(null, null);
        List<String> lineage = lineage(stackId);
        // Registered before the first check of cancelledStacks, so a cancel either finds this wait to wake or is
        // seen by that check.
        for (String id : lineage) {
            waitingByStack.computeIfAbsent(id, key -> ConcurrentHashMap.newKeySet()).add(handle);
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            synchronized (handle) {
                Outcome outcome = settled(handle, count, lineage, deadline);
                if (outcome != null) {
                    return outcome;
                }
            }
            return awaitHoldingTheThread(handle, count, lineage, deadline);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return cancelled();
        } finally {
            for (String id : lineage) {
                waitingByStack.computeIfPresent(id, (key, waiting) -> {
                    waiting.remove(handle);
                    return waiting.isEmpty() ? null : waiting;
                });
            }
        }
    }

    // The wait that blocks, with the listener told around it, outside the handle's monitor.
    private Outcome awaitHoldingTheThread(Handle handle, int count, List<String> lineage, long deadline)
            throws InterruptedException {
        WaitListener listener = waitListener;
        listener.waitStarted();
        try {
            synchronized (handle) {
                while (true) {
                    Outcome outcome = settled(handle, count, lineage, deadline);
                    if (outcome != null) {
                        return outcome;
                    }
                    TimeUnit.NANOSECONDS.timedWait(handle, deadline - System.nanoTime());
                }
            }
        } finally {
            listener.waitEnded();
        }
    }

    // How the wait ends now, or null while it goes on. Caller holds the handle's monitor.
    private Outcome settled(Handle handle, int count, List<String> lineage, long deadline) {
        Outcome outcome = evaluate(handle, count);
        if (outcome != null) {
            return outcome;
        }
        if (lineage.stream().anyMatch(cancelledStacks::contains)) {
            return cancelled();
        }
        if (deadline - System.nanoTime() <= 0) {
            return new Outcome(Outcome.Result.TIMEOUT, "WaitCondition timed out. Received "
                    + successes(handle) + " conditions when expecting " + count, Map.of());
        }
        return null;
    }

    // The stack and the stacks it is nested in, nearest first.
    private List<String> lineage(String stackId) {
        List<String> lineage = new ArrayList<>();
        for (String id = stackId; id != null && !lineage.contains(id); id = parentStacks.get(id)) {
            lineage.add(id);
        }
        return lineage;
    }

    private static Outcome cancelled() {
        return new Outcome(Outcome.Result.CANCELLED, "Resource creation cancelled", Map.of());
    }

    // The outcome the signals so far settle, or null while they settle none. Caller holds the handle's monitor.
    private static Outcome evaluate(Handle handle, int count) {
        Map<String, String> data = new LinkedHashMap<>();
        for (WaitConditionHandle.Signal signal : handle.signals.values()) {
            if ("FAILURE".equals(signal.getStatus())) {
                return new Outcome(Outcome.Result.FAILURE, "WaitCondition received failed message: '"
                        + signal.getReason() + "' for uniqueId: " + signal.getUniqueId(), Map.of());
            }
            data.put(signal.getUniqueId(), signal.getData());
            if (data.size() >= count) {
                return new Outcome(Outcome.Result.SUCCESS, null, data);
            }
        }
        return null;
    }

    private static long successes(Handle handle) {
        return handle.signals.values().stream().filter(signal -> "SUCCESS".equals(signal.getStatus())).count();
    }

    /**
     * Ends the waits of the stack whose id is {@code stackId}, and of the stacks nested in it, the running ones and
     * any they start later, as {@link Outcome.Result#CANCELLED}, until {@link #clearCancellation} is called for it.
     */
    public void cancel(String stackId) {
        cancelledStacks.add(stackId);
        Set<Handle> waiting = waitingByStack.get(stackId);
        if (waiting == null) {
            return;
        }
        for (Handle handle : new ArrayList<>(waiting)) {
            synchronized (handle) {
                handle.notifyAll();
            }
        }
    }

    /** Lets the stack whose id is {@code stackId} wait again, once the operation {@link #cancel} stopped has ended. */
    public void clearCancellation(String stackId) {
        cancelledStacks.remove(stackId);
    }

    /**
     * Records that the execution of the nested stack {@code stackId} runs inside that of {@code parentStackId}, until
     * {@link #nestedStackEnded}, so a {@link #cancel} of the parent reaches its waits.
     */
    public void nestedStackStarted(String stackId, String parentStackId) {
        parentStacks.put(stackId, parentStackId);
    }

    /** Ends what {@link #nestedStackStarted} recorded for {@code stackId}. */
    public void nestedStackEnded(String stackId) {
        parentStacks.remove(stackId);
    }
}
