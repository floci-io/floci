package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eventbridgev2.model.RetainedEventV2;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

final class RetainedEvents {

    private record Indexed(String sequenceNumber, Instant ingestionTime) {
    }

    private final AccountAwareStorageBackend<RetainedEventV2> store;
    private final Map<String, Deque<Indexed>> indexes = new HashMap<>();

    RetainedEvents(AccountAwareStorageBackend<RetainedEventV2> store) {
        this.store = store;
    }

    synchronized void add(String busArn, RetainedEventV2 event) {
        Deque<Indexed> index = indexOf(busArn);
        store.put(key(busArn, event.getSequenceNumber()), event);
        index.addLast(new Indexed(event.getSequenceNumber(), event.getIngestionTime()));
    }

    synchronized void expire(String busArn, Instant cutoff) {
        Deque<Indexed> index = indexOf(busArn);
        while (!index.isEmpty() && index.peekFirst().ingestionTime().isBefore(cutoff)) {
            store.delete(key(busArn, index.pollFirst().sequenceNumber()));
        }
    }

    synchronized List<RetainedEventV2> range(String busArn, Instant start, Instant end) {
        List<RetainedEventV2> found = new ArrayList<>();
        Iterator<Indexed> entries = indexOf(busArn).iterator();
        while (entries.hasNext()) {
            Indexed entry = entries.next();
            if (start != null && entry.ingestionTime().isBefore(start)
                    || end != null && !entry.ingestionTime().isBefore(end)) {
                continue;
            }
            store.get(key(busArn, entry.sequenceNumber())).ifPresent(found::add);
        }
        return found;
    }

    synchronized List<RetainedEventV2> from(String busArn, String sequenceNumber) {
        List<RetainedEventV2> found = new ArrayList<>();
        for (Indexed entry : indexOf(busArn)) {
            if (entry.sequenceNumber().compareTo(sequenceNumber) >= 0) {
                store.get(key(busArn, entry.sequenceNumber())).ifPresent(found::add);
            }
        }
        return found;
    }

    synchronized void forget(String busArn) {
        Deque<Indexed> index = indexOf(busArn);
        index.forEach(entry -> store.delete(key(busArn, entry.sequenceNumber())));
        indexes.remove(busArn);
    }

    synchronized void clear() {
        store.clear();
        indexes.clear();
    }

    private Deque<Indexed> indexOf(String busArn) {
        Deque<Indexed> loaded = indexes.get(busArn);
        if (loaded != null) {
            return loaded;
        }
        String prefix = prefix(busArn);
        Deque<Indexed> index = new ArrayDeque<>();
        for (RetainedEventV2 event : store.scan(key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(RetainedEventV2::getSequenceNumber)).toList()) {
            index.addLast(new Indexed(event.getSequenceNumber(), event.getIngestionTime()));
        }
        indexes.put(busArn, index);
        return index;
    }

    private static String prefix(String busArn) {
        return busArn + "::";
    }

    private static String key(String busArn, String sequenceNumber) {
        return prefix(busArn) + sequenceNumber;
    }
}
