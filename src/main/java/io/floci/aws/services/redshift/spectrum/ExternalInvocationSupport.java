package io.floci.aws.services.redshift.spectrum;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.ToLongFunction;

/**
 * The batching of the external calls Redshift makes on behalf of a query, which {@link LambdaUdfInvoker} and
 * {@link RedshiftMlInvoker} share.
 */
final class ExternalInvocationSupport {

    private ExternalInvocationSupport() {
    }

    /** Splits encoded rows into the batches the limits allow; a row over the size limit goes alone. */
    static <T> List<List<T>> batches(List<List<String>> rows, Function<List<String>, T> encode,
                                     ToLongFunction<T> byteSize, int maxRows, long maxBytes,
                                     long framingBytes, long separatorBytes) {
        List<List<T>> batches = new ArrayList<>();
        List<T> batch = new ArrayList<>();
        long bytes = framingBytes;
        for (List<String> row : rows) {
            T item = encode.apply(row);
            long size = byteSize.applyAsLong(item);
            long added = batch.isEmpty() ? size : separatorBytes + size;
            if (!batch.isEmpty() && (batch.size() >= maxRows || bytes + added > maxBytes)) {
                batches.add(batch);
                batch = new ArrayList<>();
                bytes = framingBytes;
                added = size;
            }
            bytes += added;
            batch.add(item);
        }
        if (!batch.isEmpty()) {
            batches.add(batch);
        }
        return batches;
    }
}
