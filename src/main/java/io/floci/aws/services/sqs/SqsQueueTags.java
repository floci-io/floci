package io.floci.aws.services.sqs;

import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.sqs.SqsService.InvalidParameterValueException;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The tags CreateQueue, TagQueue and UntagQueue refuse, in the words recorded from AWS.
 *
 * @see <a href="https://github.com/aws/aws-emulator-evaluation-suite/tree/8105249defdbe2bc58a38aabfe5ac240df3eb4e3/wire/sqs">
 *     the recordings of these operations</a>
 */
public final class SqsQueueTags {

    private static final String SYSTEM_PREFIX = "aws:";
    private static final int MAX_TAGS = 50;
    private static final int MAX_KEY_LENGTH = 128;
    private static final int MAX_VALUE_LENGTH = 256;

    private SqsQueueTags() {
    }

    /**
     * Refuses a system tag, a key or value that is too long, and more tags than a queue can have. A tag the queue
     * already holds with that value is not checked, so one stored before these limits can be sent again.
     *
     * @param held what the queue has, empty for a new one
     */
    static void checkAdded(String queueName, Map<String, String> held, Map<String, String> added) {
        Set<Map.Entry<String, String>> changes = new HashSet<>(added.entrySet());
        changes.removeAll(held.entrySet());
        for (Map.Entry<String, String> tag : changes) {
            checkNoSystemTag(tag.getKey());
            checkKeyLength(tag.getKey());
            if (tag.getValue() != null && tag.getValue().length() > MAX_VALUE_LENGTH) {
                throw new InvalidParameterValueException("Tag values must be between 0 and 256 characters in length.");
            }
        }
        Set<String> keys = new HashSet<>(held.keySet());
        keys.addAll(added.keySet());
        if (keys.size() > MAX_TAGS && keys.size() > held.size()) {
            throw new InvalidParameterValueException("Too many tags added for queue " + queueName + ".");
        }
    }

    /** Refuses {@code desired} as {@link #checkAdded} does once the queue's other tags are removed. */
    public static void checkReplacement(String queueName, Map<String, String> held, Map<String, String> desired) {
        Map<String, String> kept = new HashMap<>(held);
        kept.keySet().retainAll(desired.keySet());
        checkAdded(queueName, kept, desired);
    }

    /** Refuses a key no tag can have. One the queue holds can always be removed. */
    static void checkRemoved(Map<String, String> held, List<String> keys) {
        for (String key : keys) {
            if (!held.containsKey(key)) {
                checkKeyLength(key);
            }
        }
    }

    private static void checkNoSystemTag(String key) {
        if (key.startsWith(SYSTEM_PREFIX)) {
            throw new InvalidParameterValueException("Caller is an end user and not allowed to mutate system tags");
        }
        if (key.regionMatches(true, 0, SYSTEM_PREFIX, 0, SYSTEM_PREFIX.length())) {
            throw new InvalidParameterValueException("Invalid System Tag: " + XmlBuilder.cleaned(key)
                    + " must be prefixed with \"aws:\" in lowercase.");
        }
    }

    private static void checkKeyLength(String key) {
        if (key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            throw new InvalidParameterValueException("Tag keys must be between 1 and 128 characters in length.");
        }
    }
}
