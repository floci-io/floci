package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/**
 * Steps for the external calls Redshift makes on behalf of a query: the batching {@link LambdaUdfInvoker} and
 * {@link RedshiftMlInvoker} share, and the role authorization of {@link LambdaUdfInvoker}.
 */
final class ExternalInvocationSupport {

    private static final String REDSHIFT_PRINCIPAL = ServicePrincipals.of("redshift");
    private static final String NOT_AUTHORIZED = "42501";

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

    static void requireAuthorized(ServiceRoleAuthorizer authorizer, EmulatorConfig config,
                                  String roleArn, String accountId, Supplier<Optional<String>> accessCheck) {
        Optional<String> refusal = authorizer.refusal(roleArn, accountId, REDSHIFT_PRINCIPAL, null, List.of());
        if (refusal.isPresent()) {
            throw new SpectrumSqlException(NOT_AUTHORIZED, refusal.get());
        }
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        refusal = accessCheck.get();
        if (refusal.isPresent()) {
            throw new SpectrumSqlException(NOT_AUTHORIZED, refusal.get());
        }
    }
}
