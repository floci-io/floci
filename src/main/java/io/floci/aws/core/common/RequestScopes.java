package io.floci.aws.core.common;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.ManagedContext;

import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * Runs work that happens outside an HTTP request, such as a background worker, as a given account
 * and, optionally, in a given region.
 */
public final class RequestScopes {

    private RequestScopes() {}

    /** The active request scope's {@code reads}: none outside one, or outside an API request if {@code apiRequest}. */
    public static <T> Optional<T> inScope(Class<T> reads, boolean apiRequest) {
        ArcContainer container = Arc.container();
        if (container == null || !container.isRunning() || !container.requestContext().isActive()
                || apiRequest && !container.instance(RequestContext.class).get().isApiRequest()) {
            return Optional.empty();
        }
        return Optional.of(container.instance(reads).get());
    }

    /**
     * Account-aware storage and S3 read the account from the request context, so a worker on
     * a fresh thread would otherwise fall back to the default account.
     */
    public static void runAs(String accountId, Runnable body) {
        runAs(accountId, null, body);
    }

    /**
     * {@link #runAs(String, Runnable)} that also sets the region, and the region's partition, so
     * {@link RegionResolver#getRegion()}, {@link RegionResolver#getPartition()} and region-keyed
     * lookups inside {@code body} see the resource's region instead of the default one.
     */
    public static void runAs(String accountId, String region, Runnable body) {
        callAs(accountId, region, () -> {
            body.run();
            return null;
        });
    }

    public static <T> T callAs(String accountId, Supplier<T> body) {
        return callAs(accountId, null, body);
    }

    public static <T> T callAs(String accountId, String region, Supplier<T> body) {
        try {
            return callAsChecked(accountId, region, body::get);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            // A Supplier cannot throw a checked exception, so this is unreachable in practice.
            throw new IllegalStateException(e);
        }
    }

    /**
     * Runs {@code body} the way an AWS service calls another on a customer's behalf, such as an EventBridge rule
     * delivering to its target: as {@code accountId} and in {@code region}, and with none of the credentials of
     * the request that set it off, so nothing in {@code body} takes the sender of an event for the identity the
     * call runs as. The credentials are restored afterwards when the request scope was already active.
     */
    public static <T> T callAsService(String accountId, String region, Supplier<T> body) {
        return callAs(accountId, region, () -> {
            ArcContainer container = Arc.container();
            if (container == null || !container.isRunning() || !container.requestContext().isActive()) {
                return body.get();
            }
            RequestContext ctx = container.instance(RequestContext.class).get();
            String accessKeyId = ctx.getAccessKeyId();
            String sessionToken = ctx.getSessionToken();
            ctx.setAccessKeyId(null);
            ctx.setSessionToken(null);
            try {
                return body.get();
            } finally {
                ctx.setAccessKeyId(accessKeyId);
                ctx.setSessionToken(sessionToken);
            }
        });
    }

    /**
     * {@link #callAs} with the credentials of the request that set the work off, for a check of what its caller may do
     * made after the request was answered. Whatever the scope held is restored afterwards.
     */
    public static <T> T callAsCaller(String accountId, String region, String accessKeyId, String sessionToken,
                              Supplier<T> body) {
        return callAs(accountId, region, () -> {
            ArcContainer container = Arc.container();
            if (container == null || !container.isRunning() || !container.requestContext().isActive()) {
                return body.get();
            }
            RequestContext ctx = container.instance(RequestContext.class).get();
            String previousAccessKeyId = ctx.getAccessKeyId();
            String previousSessionToken = ctx.getSessionToken();
            ctx.setAccessKeyId(accessKeyId);
            ctx.setSessionToken(sessionToken);
            try {
                return body.get();
            } finally {
                ctx.setAccessKeyId(previousAccessKeyId);
                ctx.setSessionToken(previousSessionToken);
            }
        });
    }

    public static <T> T callAsChecked(String accountId, Callable<T> body) throws Exception {
        return callAsChecked(accountId, null, body);
    }

    /**
     * {@link #callAs} for a body that throws checked exceptions, which propagate unchanged. Sets the
     * account when {@code accountId} is non-null and the region and its partition when
     * {@code region} is non-null; a region outside every published partition leaves the partition
     * unset, so {@link RegionResolver#getPartition()} falls back to the deployment's, as it does for
     * a request. The body is no API request ({@link RequestContext#isApiRequest}). Runs the body
     * directly when Arc is not running, or when both are null and no request scope is active;
     * restores the previous values when the request scope was already active, and terminates the
     * scope it activated.
     */
    public static <T> T callAsChecked(String accountId, String region, Callable<T> body) throws Exception {
        ArcContainer container = Arc.container();
        if (container == null || !container.isRunning()) {
            return body.call();
        }
        ManagedContext requestContext = container.requestContext();
        boolean alreadyActive = requestContext.isActive();
        if (accountId == null && region == null && !alreadyActive) {
            return body.call();
        }
        if (!alreadyActive) {
            requestContext.activate();
        }
        RequestContext ctx = container.instance(RequestContext.class).get();
        String previousAccountId = alreadyActive ? ctx.getAccountId() : null;
        String previousRegion = alreadyActive ? ctx.getRegion() : null;
        String previousPartition = alreadyActive ? ctx.getPartition() : null;
        boolean previousApiRequest = ctx.isApiRequest();
        ctx.setApiRequest(false);
        try {
            if (accountId != null) {
                ctx.setAccountId(accountId);
            }
            if (region != null) {
                ctx.setRegion(region);
                ctx.setPartition(AwsPartitions.forRegion(region).map(AwsPartition::id).orElse(null));
            }
            return body.call();
        } finally {
            if (!alreadyActive) {
                requestContext.terminate();
            } else {
                ctx.setAccountId(previousAccountId);
                ctx.setRegion(previousRegion);
                ctx.setPartition(previousPartition);
                ctx.setApiRequest(previousApiRequest);
            }
        }
    }
}
