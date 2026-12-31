package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import org.jboss.logging.Logger;

import java.util.Set;
import java.util.function.Supplier;

/** Look-ups shared by extracted provisioners. */
public final class CfnLookups {

    private static final Logger LOG = Logger.getLogger(CfnLookups.class);

    private CfnLookups() {
    }

    /**
     * What {@code lookup} returns, or null when it fails with one of {@code notFoundErrorCodes}.
     *
     * <p>As in {@link CfnDeletes#safeDelete}, the codes are explicit on purpose: any other failure
     * propagates, because a caller that took it for an absent resource would create a second one.
     *
     * @param description what is looked up, for the debug log (for example {@code "DB proxy"})
     * @param physicalId the resource looked up, for the debug log
     * @param lookup the describe call itself
     * @param notFoundErrorCodes AWS error codes meaning the resource does not exist
     */
    public static <T> T findOrNull(String description, String physicalId, Supplier<T> lookup,
                                   String... notFoundErrorCodes) {
        Set<String> notFound = Set.of(notFoundErrorCodes);
        try {
            return lookup.get();
        } catch (AwsException e) {
            if (!notFound.contains(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("{0} does not exist: {1}", description, physicalId);
            return null;
        }
    }
}
