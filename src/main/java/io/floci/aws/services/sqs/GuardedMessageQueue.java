package io.floci.aws.services.sqs;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.sqs.model.Message;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Thread-safe wrapper around a per-queue message list. All operations acquire a
 * {@link ReentrantLock} so that compound read-modify-write sequences (e.g., claim
 * visible messages) are atomic with respect to each other.
 */
class GuardedMessageQueue {

    private final ReentrantLock lock = new ReentrantLock();
    private MessageList messages;
    private final StorageBackend<String, List<Message>> messageStore;
    private final String storageKey;
    private final String receiptHandleSecret;
    private final Clock clock;
    private final boolean detachedSnapshots;
    private final SqsQueueActivity activity = new SqsQueueActivity();
    private volatile boolean closed;

    @FunctionalInterface
    private interface Guard extends AutoCloseable {
        @Override
        void close(); // no checked exception
    }

    private Guard hold() {
        lock.lock();
        return lock::unlock;
    }

    GuardedMessageQueue(StorageBackend<String, List<Message>> messageStore, String storageKey) {
        this(new ArrayList<>(), messageStore, storageKey);
    }

    GuardedMessageQueue(List<Message> initial, StorageBackend<String, List<Message>> messageStore, String storageKey) {
        this(initial, messageStore, storageKey, ReceiptHandle.DEFAULT_SECRET, Clock.systemUTC());
    }

    GuardedMessageQueue(List<Message> initial, StorageBackend<String, List<Message>> messageStore, String storageKey,
                        String receiptHandleSecret, Clock clock) {
        this.detachedSnapshots = messageStore != null
                && !(messageStore instanceof InMemoryStorage<?, ?>
                || messageStore instanceof AccountAwareStorageBackend<?> aware && aware.isInMemory());
        this.messages = MessageList.copyOf(snapshot(initial));
        this.messageStore = messageStore;
        this.storageKey = storageKey;
        this.receiptHandleSecret = receiptHandleSecret;
        this.clock = clock;
    }

    record ClaimResult(List<Message> claimed, List<Message> dlqCandidates) {
    }

    void addMessage(Message message) {
        try (Guard _ = hold()) {
            commit(messages.plus(message));
        }
    }

    void addAll(List<Message> toAdd) {
        try (Guard _ = hold()) {
            commit(messages.plusAll(toAdd));
        }
    }

    ClaimResult claimVisibleMessages(int maxMessages, int effectiveTimeout,
                                     boolean fifo, int maxReceiveCount,
                                     String deadLetterTargetArn) {
        try (Guard _ = hold()) {
            List<Message> claimed = new ArrayList<>();
            List<Message> dlqCandidates = new ArrayList<>();

            Instant now = clock.instant();
            List<DeliveryState> previous = new ArrayList<>();
            try {
                if (fifo) {
                    claimFifo(now, maxMessages, effectiveTimeout, maxReceiveCount, deadLetterTargetArn,
                            claimed, dlqCandidates, previous);
                } else {
                    claimStandard(now, maxMessages, effectiveTimeout, maxReceiveCount, deadLetterTargetArn,
                            claimed, dlqCandidates, previous);
                }
                if (!dlqCandidates.isEmpty()) {
                    commit(messages.withoutAll(dlqCandidates::contains));
                } else if (!claimed.isEmpty()) {
                    persist(messages);
                }
            } catch (RuntimeException exception) {
                previous.forEach(DeliveryState::restore);
                throw exception;
            }
            return new ClaimResult(claimed, dlqCandidates);
        }
    }

    private record DeliveryState(Message message, int receiveCount, Instant firstReceiveTimestamp,
                                 String receiptHandle, Instant visibleAt) {
        DeliveryState(Message message) {
            this(message, message.getReceiveCount(), message.getFirstReceiveTimestamp(),
                    message.getReceiptHandle(), message.getVisibleAt());
        }

        void restore() {
            message.setReceiveCount(receiveCount);
            message.setFirstReceiveTimestamp(firstReceiveTimestamp);
            message.setReceiptHandle(receiptHandle);
            message.setVisibleAt(visibleAt);
        }
    }

    private boolean tryClaim(Instant now, Message msg, int effectiveTimeout, int maxReceiveCount,
                             String deadLetterTargetArn, List<Message> claimed,
                             List<Message> dlqCandidates, List<DeliveryState> previous) {
        // maxReceiveCount limits the receives from this queue. The receive that moves the message is not counted.
        if (maxReceiveCount > 0 && deadLetterTargetArn != null
                && msg.getReceiveCount() - msg.getReceiveCountOnArrival() >= maxReceiveCount) {
            dlqCandidates.add(msg);
            return false;
        }

        previous.add(new DeliveryState(msg));
        msg.setReceiveCount(msg.getReceiveCount() + 1);
        if (msg.getFirstReceiveTimestamp() == null) {
            msg.setFirstReceiveTimestamp(now);
        }
        msg.setReceiptHandle(ReceiptHandle.issue(storageKey, msg.getMessageId(), receiptHandleSecret).encode());
        msg.setVisibleAt(now.plusSeconds(effectiveTimeout));
        claimed.add(msg);
        return true;
    }

    private void claimStandard(Instant now, int maxMessages, int effectiveTimeout,
                               int maxReceiveCount, String deadLetterTargetArn,
                               List<Message> claimed, List<Message> dlqCandidates, List<DeliveryState> previous) {
        for (Message msg : messages) {
            if (claimed.size() >= maxMessages) {
                break;
            }
            if (!msg.isVisible(now)) {
                continue;
            }
            tryClaim(now, msg, effectiveTimeout, maxReceiveCount, deadLetterTargetArn, claimed, dlqCandidates, previous);
        }
    }

    private void claimFifo(Instant now, int maxMessages, int effectiveTimeout,
                           int maxReceiveCount, String deadLetterTargetArn,
                           List<Message> claimed, List<Message> dlqCandidates, List<DeliveryState> previous) {
        // Cross-call group locking: a group that already has an in-flight
        // message from a previous ReceiveMessage call is blocked until that
        // message is deleted or its visibility expires. Within a single call
        // we may return multiple messages from the same group (preserving
        // insertion order), up to MaxNumberOfMessages. A not-visible message
        // that was never claimed — no receipt handle — is only waiting out its
        // DelaySeconds and must not lock its group.
        Set<String> groupsWithInFlight =
                messages.stream()
                        .filter(msg -> !msg.isVisible(now) && msg.getReceiptHandle() != null
                                && msg.getMessageGroupId() != null)
                        .map(Message::getMessageGroupId).collect(Collectors.toSet());

        for (Message msg : messages) {
            if (claimed.size() >= maxMessages) {
                break;
            }
            if (!msg.isVisible(now)) {
                continue;
            }

            String groupId = msg.getMessageGroupId();
            if (groupId != null && groupsWithInFlight.contains(groupId)) {
                continue;
            }

            tryClaim(now, msg, effectiveTimeout, maxReceiveCount, deadLetterTargetArn, claimed, dlqCandidates, previous);
        }
    }

    enum HandleResult { APPLIED, MESSAGE_GONE, HANDLE_EXPIRED, VISIBILITY_CHANGED }

    record Removal(HandleResult result, Message message) {
    }

    Removal removeByReceiptHandle(ReceiptHandle handle, boolean fifo) {
        try (Guard _ = hold()) {
            Message msg = findByMessageId(handle.messageId());
            HandleResult result = checkHandle(msg, handle, fifo, clock.instant());
            if (result != HandleResult.APPLIED) {
                return new Removal(result, null);
            }
            commit(messages.without(msg));
            return new Removal(HandleResult.APPLIED, msg);
        }
    }

    HandleResult changeVisibility(ReceiptHandle handle, int visibilityTimeout, boolean fifo) {
        return changeVisibility(handle, null, visibilityTimeout, fifo);
    }

    /**
     * Changes the message's visibility only while it is still {@code expectedVisibleAt}, so a change
     * made since (by a ChangeMessageVisibility call or another receive) is kept. A null
     * {@code expectedVisibleAt} changes it unconditionally.
     *
     * <p>The visibility is compared before the handle is checked: after another receive, a FIFO
     * queue would reject the caller's older handle as expired, but the outcome the caller asked
     * for, leaving a changed message alone, is the same.
     */
    HandleResult changeVisibility(ReceiptHandle handle, Instant expectedVisibleAt, int visibilityTimeout,
                                  boolean fifo) {
        try (Guard _ = hold()) {
            Message msg = findByMessageId(handle.messageId());
            if (msg != null && expectedVisibleAt != null && !expectedVisibleAt.equals(msg.getVisibleAt())) {
                return HandleResult.VISIBILITY_CHANGED;
            }
            Instant now = clock.instant();
            HandleResult result = checkHandle(msg, handle, fifo, now);
            if (result == HandleResult.APPLIED) {
                Instant previous = msg.getVisibleAt();
                msg.setVisibleAt(now.plusSeconds(visibilityTimeout));
                try {
                    persist(messages);
                } catch (RuntimeException exception) {
                    msg.setVisibleAt(previous);
                    throw exception;
                }
            }
            return result;
        }
    }

    private Message findByMessageId(String messageId) {
        for (Message msg : messages) {
            if (messageId.equals(msg.getMessageId())) {
                return msg;
            }
        }
        return null;
    }

    /**
     * On a standard queue an older handle of the message still works. On a FIFO queue only the
     * handle of the receive still in flight does.
     */
    private static HandleResult checkHandle(Message msg, ReceiptHandle handle, boolean fifo, Instant now) {
        if (msg == null) {
            return HandleResult.MESSAGE_GONE;
        }
        if (fifo && (!handle.encode().equals(msg.getReceiptHandle()) || msg.isVisible(now))) {
            return HandleResult.HANDLE_EXPIRED;
        }
        return HandleResult.APPLIED;
    }

    void removeExpired(Instant cutoff) {
        try (Guard _ = hold()) {
            MessageList candidate = messages.withoutAll(msg -> msg.isExpired(cutoff));
            if (candidate != messages) {
                commit(candidate);
            }
        }
    }

    void purge() {
        try (Guard _ = hold()) {
            commit(MessageList.EMPTY);
        }
    }

    List<Message> drainAll() {
        try (Guard _ = hold()) {
            List<Message> drained = new ArrayList<>(messages);
            commit(MessageList.EMPTY);
            return drained;
        }
    }

    /** Remove and return the head message if {@code eligible} accepts it; otherwise leave the
     *  queue untouched and return {@code null}. The check and the removal happen under one lock
     *  hold so nothing can slip in between. Used by the message-move-task worker so the source
     *  queue stays observably populated for the duration of a rate-limited move. */
    Message drainFirstIf(Predicate<Message> eligible) {
        try (Guard _ = hold()) {
            if (messages.isEmpty() || !eligible.test(messages.getFirst())) {
                return null;
            }
            Message head = messages.getFirst();
            commit(messages.withoutFirst());
            return head;
        }
    }

    /** Put a message that could not be delivered back at the head, preserving queue order. */
    void restoreFirst(Message message) {
        try (Guard _ = hold()) {
            commit(messages.withFirst(message));
        }
    }

    record MessageCounts(long visible, long inFlight, long delayed) {
    }

    /**
     * Splits the queue contents the way AWS SQS reports them in
     * GetQueueAttributes: visible (ApproximateNumberOfMessages), in flight
     * (ApproximateNumberOfMessagesNotVisible) and delayed
     * (ApproximateNumberOfMessagesDelayed). A message that is not visible and
     * was never claimed — no receipt handle — can only be waiting out its
     * DelaySeconds, so it counts as delayed rather than in flight.
     */
    MessageCounts messageCounts() {
        try (Guard _ = hold()) {
            return countMessages(clock.instant());
        }
    }

    private MessageCounts countMessages(Instant now) {
        long visible = 0;
        long inFlight = 0;
        long delayed = 0;
        for (Message m : messages) {
            if (m.isVisible(now)) {
                visible++;
            } else if (m.getReceiptHandle() == null) {
                delayed++;
            } else {
                inFlight++;
            }
        }
        return new MessageCounts(visible, inFlight, delayed);
    }

    record Gauges(MessageCounts counts, long ageOfOldestMessageSeconds, long groupsWithInflightMessages) {
        boolean isEmpty() {
            return counts.visible() + counts.inFlight() + counts.delayed() == 0;
        }
    }

    /**
     * The queue contents AWS/SQS reports each minute. The age is that of the oldest message by the
     * time its retention started, so a message moved to a FIFO dead-letter queue or by a move task
     * counts from the move.
     */
    Gauges gauges(Instant now) {
        try (Guard _ = hold()) {
            Instant visibleBy = clock.instant();
            Instant oldest = null;
            Set<String> groupsInFlight = new HashSet<>();
            for (Message m : messages) {
                if (!m.isVisible(visibleBy) && m.getReceiptHandle() != null && m.getMessageGroupId() != null) {
                    groupsInFlight.add(m.getMessageGroupId());
                }
                // ponytail: AWS also leaves out a standard-queue message received 3+ times in this queue.
                Instant enqueued = m.getRetentionStartTimestamp() != null
                        ? m.getRetentionStartTimestamp() : m.getSentTimestamp();
                if (enqueued != null && (oldest == null || enqueued.isBefore(oldest))) {
                    oldest = enqueued;
                }
            }
            long age = oldest == null ? 0 : Math.max(0, Duration.between(oldest, now).toSeconds());
            return new Gauges(countMessages(visibleBy), age, groupsInFlight.size());
        }
    }

    SqsQueueActivity activity() {
        return activity;
    }

    List<Message> peekAll() {
        try (Guard _ = hold()) {
            return new ArrayList<>(messages);
        }
    }

    boolean isEmpty() {
        try (Guard _ = hold()) {
            return messages.isEmpty();
        }
    }

    Message findByDeduplicationId(String dedupId) {
        return findByDeduplicationId(dedupId, null);
    }

    Message findByDeduplicationId(String dedupId, String messageGroupId) {
        try (Guard _ = hold()) {
            return messages.stream()
                    .filter(msg -> dedupId.equals(msg.getMessageDeduplicationId()))
                    .filter(msg -> messageGroupId == null
                            || messageGroupId.equals(msg.getMessageGroupId()))
                    .findFirst().orElse(null);
        }
    }

    void close() {
        closed = true;
    }

    private void commit(MessageList candidate) {
        persist(candidate);
        messages = candidate;
    }

    private List<Message> snapshot(List<Message> source) {
        if (!detachedSnapshots) {
            return source;
        }
        return source.stream().map(Message::copy).collect(Collectors.toCollection(ArrayList::new));
    }

    private void persist(List<Message> candidate) {
        if (closed || messageStore == null || storageKey == null) {
            return;
        }
        List<Message> snapshot = snapshot(candidate);
        if (messageStore instanceof AccountAwareStorageBackend<List<Message>> aware) {
            String accountId = extractAccountFromStorageKey(storageKey);
            if (accountId != null) {
                aware.putForAccount(accountId, storageKey, snapshot);
                return;
            }
        }
        messageStore.put(storageKey, snapshot);
    }

    /**
     * Extracts the 12-digit account ID from a storage key of the form
     * {@code region::/accountId/queueName}.
     */
    private static String extractAccountFromStorageKey(String storageKey) {
        if (storageKey == null) {
            return null;
        }
        // storageKey format: "us-east-1::/000000000001/my-queue"
        int separator = storageKey.indexOf("::");
        if (separator < 0) {
            return null;
        }
        String path = storageKey.substring(separator + 2); // "/000000000001/my-queue"
        String trimmed = path.startsWith("/") ? path.substring(1) : path;
        int slash = trimmed.indexOf('/');
        String candidate = slash > 0 ? trimmed.substring(0, slash) : trimmed;
        return candidate.matches("\\d{12}") ? candidate : null;
    }
}
