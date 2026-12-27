package io.floci.aws.services.controltower;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The operations each account ran in each Region, in memory: an account reads its own alone. An account and Region
 * keep their newest {@value #MAX_OPERATIONS_PER_SCOPE}, so a long-lived emulator does not grow without bound.
 */
final class OperationLedgers<T> {

    private static final int MAX_OPERATIONS_PER_SCOPE = 250;

    private final Map<String, LinkedHashMap<String, T>> scopes = new HashMap<>();

    synchronized void record(String accountId, String region, String operationIdentifier, T operation) {
        LinkedHashMap<String, T> operations =
                scopes.computeIfAbsent(scope(accountId, region), key -> new LinkedHashMap<>());
        operations.put(operationIdentifier, operation);
        Iterator<String> oldest = operations.keySet().iterator();
        while (operations.size() > MAX_OPERATIONS_PER_SCOPE) {
            oldest.next();
            oldest.remove();
        }
    }

    /** The operation, or {@code null}. A read makes no scope, or any caller could grow the map one account at a time. */
    synchronized T find(String accountId, String region, String operationIdentifier) {
        return operations(accountId, region).get(operationIdentifier);
    }

    synchronized List<T> newestFirst(String accountId, String region) {
        List<T> operations = new ArrayList<>(operations(accountId, region).values());
        Collections.reverse(operations);
        return operations;
    }

    private Map<String, T> operations(String accountId, String region) {
        LinkedHashMap<String, T> operations = scopes.get(scope(accountId, region));
        return operations == null ? Map.of() : operations;
    }

    private static String scope(String accountId, String region) {
        return accountId + "::" + region;
    }
}
