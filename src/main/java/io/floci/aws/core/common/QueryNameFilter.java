package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.auth.SigV4SignedRequest;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.vertx.core.MultiMap;
import io.vertx.core.http.QueryParamDecoderConfig;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.Provider;
import org.jboss.resteasy.reactive.common.util.UnmodifiableMultivaluedMap;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;
import org.jboss.resteasy.reactive.server.jaxrs.UriInfoImpl;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lets a request's operation and the filters before it read the same query parameters, by their exact names. The names
 * in <a href="https://smithy.io/2.0/spec/http-bindings.html#httpquery-trait">AWS's models</a> are case-sensitive, so
 * one that differs from a known name only in case is a parameter the operation doesn't know. Vert.x, which fills a
 * {@link QueryParam} argument, compares names without regard to case, and the map of
 * {@link UriInfo#getQueryParameters()} is built from its names, so it joins two that differ only in case. A request
 * with more parameters than the server decodes is refused where access is checked and gets them all where it isn't.
 */
@Provider
@Priority(2) // after RequestLogBodyFilter (1), ahead of every filter that reads the query of a matched request
public class QueryNameFilter implements ContainerRequestFilter {

    /** The server decodes no more parameters of a request and leaves out the others. */
    private static final int DECODED_PARAMETERS = QueryParamDecoderConfig.DEFAULT_MAX_SIZE;

    @Context
    ResourceInfo resourceInfo;

    // Qualified inline, since the JAX-RS annotation of this name is imported. Read on a request, as JAX-RS providers
    // are instantiated before runtime config mappings exist.
    private final jakarta.inject.Provider<EmulatorConfig> config;
    private final CallerErrorResponses errors;
    private final ProtocolClaimer claimer;
    private final Map<Method, Set<String>> declaredNames = new ConcurrentHashMap<>();

    @Inject
    public QueryNameFilter(jakarta.inject.Provider<EmulatorConfig> config, CallerErrorResponses errors,
                           ProtocolClaimer claimer) {
        this.config = config;
        this.errors = errors;
        this.claimer = claimer;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        ResteasyReactiveRequestContext request = ResteasyRequests.of(ctx);
        RoutingContext routing = request == null ? null : request.unwrap(RoutingContext.class);
        if (routing == null || routing.queryParams().isEmpty()) {
            return;
        }
        boolean cut = readAll(request, routing);
        // The map keeps every name as it was sent, since a signature covers those no operation knows too.
        MultivaluedMap<String, String> sent = sentNames(routing.queryParams());
        if (cut || sent.size() != ignoringCase(sent.keySet()).size()) {
            request.setUriInfo(new SentUriInfo(request, sent));
        } else {
            request.getUriInfo().getQueryParameters();
        }
        if (cut && accessIsChecked()) {
            AwsRouteClaimFilter.claim(ctx, resourceInfo, claimer);
            ctx.abortWith(errors.of(ctx, 414, CallerErrorResponses.INVALID_REQUEST,
                    "The request has more than " + DECODED_PARAMETERS + " query parameters."));
            return;
        }
        Method operation = resourceInfo.getResourceMethod();
        Set<String> declared = operation == null ? SigV4SignedRequest.SIGNING_PARAMETERS
                : declaredNames.computeIfAbsent(operation, QueryNameFilter::declaredBy);
        dropOtherSpellings(routing.queryParams(), declared);
        dropOtherSpellings(routing.request().params(), declared);
    }

    private boolean accessIsChecked() {
        EmulatorConfig.ServicesConfig services = config.get().services();
        return services.iam().enforcementEnabled() || services.s3().enforceAuth();
    }

    /**
     * Gives the request the parameters the server left out, and returns whether there are any. A filter that rewrites
     * the request's URI has it decoded anew, so they are left out again after it.
     */
    static boolean readAll(ResteasyReactiveRequestContext request, RoutingContext routing) {
        int read = routing.queryParams().entries().size();
        if (read != DECODED_PARAMETERS) {
            // More than the server decodes are there only when an earlier call has read them all.
            return read > DECODED_PARAMETERS;
        }
        Map<String, List<String>> all = decodeAll(request.getUriInfo().getRequestUri().getRawQuery());
        if (all.values().stream().mapToInt(List::size).sum() <= DECODED_PARAMETERS) {
            return false;
        }
        routing.queryParams().clear();
        all.forEach(routing.queryParams()::add);
        routing.request().params().clear();
        all.forEach(routing.request().params()::add);
        return true;
    }

    /** Splits at {@code ;} too, as {@code application.yml} has the server do and as a rewritten URI is decoded. */
    private static Map<String, List<String>> decodeAll(String query) {
        return new QueryStringDecoder(query, StandardCharsets.UTF_8, false, Integer.MAX_VALUE).parameters();
    }

    private static MultivaluedMap<String, String> sentNames(MultiMap query) {
        MultivaluedMap<String, String> sent = new MultivaluedHashMap<>();
        for (Map.Entry<String, String> parameter : query.entries()) {
            sent.add(parameter.getKey(), parameter.getValue());
        }
        return sent;
    }

    private static Set<String> ignoringCase(Set<String> names) {
        Set<String> joined = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        joined.addAll(names);
        return joined;
    }

    /** Drops each parameter whose name differs from a declared one only in case. */
    private static void dropOtherSpellings(MultiMap query, Set<String> declared) {
        Set<String> known = ignoringCase(declared);
        List<Map.Entry<String, String>> sent = new ArrayList<>(query.entries());
        Set<String> dropped = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, String> parameter : sent) {
            if (!declared.contains(parameter.getKey()) && known.contains(parameter.getKey())) {
                dropped.add(parameter.getKey());
            }
        }
        // Removing a name removes its other spellings too, so the declared one is put back.
        dropped.forEach(query::remove);
        for (Map.Entry<String, String> parameter : sent) {
            if (dropped.contains(parameter.getKey()) && declared.contains(parameter.getKey())) {
                query.add(parameter.getKey(), parameter.getValue());
            }
        }
    }

    /** The query parameters an operation takes, with those of a presigned URL, which {@link RequestSigning} reads. */
    private static Set<String> declaredBy(Method operation) {
        Set<String> names = new HashSet<>(SigV4SignedRequest.SIGNING_PARAMETERS);
        for (Parameter parameter : operation.getParameters()) {
            QueryParam query = parameter.getAnnotation(QueryParam.class);
            if (query != null) {
                names.add(query.value());
            }
            if (parameter.isAnnotationPresent(BeanParam.class)) {
                addFieldNames(parameter.getType(), names);
            }
        }
        return Set.copyOf(names);
    }

    private static void addFieldNames(Class<?> bean, Set<String> names) {
        for (Class<?> type = bean; type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                QueryParam query = field.getAnnotation(QueryParam.class);
                if (query != null) {
                    names.add(query.value());
                }
            }
        }
    }

    /** The request's URI with the query parameters as they were sent, two names that differ only in case kept apart. */
    private static final class SentUriInfo extends UriInfoImpl {

        private final MultivaluedMap<String, String> sent;

        private SentUriInfo(ResteasyReactiveRequestContext request, MultivaluedMap<String, String> sent) {
            super(request);
            this.sent = new UnmodifiableMultivaluedMap<>(sent);
        }

        @Override
        public MultivaluedMap<String, String> getQueryParameters(boolean decode) {
            return decode ? sent : super.getQueryParameters(false);
        }
    }
}
