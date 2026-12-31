package io.floci.aws.core.common;

import io.floci.aws.services.s3.S3Controller;
import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.InstanceHandle;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The request ID of the request being served: minted once, the first time something asks, and held by the request,
 * so that its response headers, its body where the protocol carries one, and its CloudTrail record all name the same
 * request, as AWS's do ("requestID: The value that identifies the request. The service being called generates this
 * value."). Off a request, such as on a background worker, each call mints a new one.
 */
public final class AwsRequestIds {

    private static final String KEY = AwsRequestIds.class.getName();
    // The characters of the S3 request IDs AWS answers with: digits and uppercase letters but I, L, O and U.
    private static final String S3_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final int S3_LENGTH = 16;

    private AwsRequestIds() {
    }

    /** The request's ID, a UUID when this mints it, the shape the JSON and Query services answer with. */
    public static String current() {
        return held(currentRequest(), false);
    }

    /** The request's ID, 16 uppercase letters and digits when this mints it, the shape S3 answers with. */
    public static String s3() {
        return held(currentRequest(), true);
    }

    /**
     * A new request ID, a UUID, for a request of its own that is not the one being served, such as a KMS use another
     * service makes on the caller's behalf.
     */
    public static String mint() {
        return mint(false);
    }

    /**
     * The request's ID in the shape of the service its route goes to, {@link #s3()} on S3's and {@link #current()}
     * on the others', for a caller outside the service, such as a filter. The first to ask chooses the shape, so a
     * filter that answers before the service runs asks here.
     */
    public static String forRoute(Class<?> resourceClass) {
        return of(currentRequest(), resourceClass);
    }

    /** {@link #forRoute} for {@code request}, for a caller that holds it already. */
    public static String of(RoutingContext request, Class<?> resourceClass) {
        return held(request, S3Controller.class.equals(resourceClass));
    }

    private static String held(RoutingContext request, boolean s3) {
        if (request == null) {
            return mint(s3);
        }
        if (request.get(KEY) instanceof String id) {
            return id;
        }
        String id = mint(s3);
        request.put(KEY, id);
        return id;
    }

    // A request id is not a secret, so it does not need SecureRandom.
    private static String mint(boolean s3) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        if (s3) {
            char[] id = new char[S3_LENGTH];
            for (int i = 0; i < S3_LENGTH; i++) {
                id[i] = S3_ALPHABET.charAt(random.nextInt(S3_ALPHABET.length()));
            }
            return new String(id);
        }
        long high = (random.nextLong() & 0xFFFFFFFFFFFF0FFFL) | 0x0000000000004000L;
        long low = (random.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(high, low).toString();
    }

    /** The HTTP request being served, or null off one: a background worker, or a plain unit test. */
    private static RoutingContext currentRequest() {
        ArcContainer container = Arc.container();
        if (container == null || !container.isRunning() || !container.requestContext().isActive()) {
            return null;
        }
        // Not closed: closing the handle of a request-scoped bean destroys the request's instance.
        InstanceHandle<CurrentVertxRequest> handle = container.instance(CurrentVertxRequest.class);
        return handle.isAvailable() ? handle.get().getCurrent() : null;
    }
}
