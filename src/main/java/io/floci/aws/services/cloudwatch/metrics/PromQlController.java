package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.IamOperation;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ResteasyRequests;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

import java.io.InputStream;
import java.time.Instant;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * CloudWatch's Prometheus-compatible APIs, which "the CloudWatch monitoring host for the AWS Region" serves under
 * {@code /api/v1}, signed with Signature Version 4 "using monitoring as the service name": QueryMetrics
 * ({@code GET} and {@code POST /api/v1/query} and {@code /api/v1/query_range}), GetSeries ({@code GET} and
 * {@code POST /api/v1/series}) and GetLabels ({@code GET} and {@code POST /api/v1/labels}, and
 * {@code GET /api/v1/label/<label_name>/values}). Neither botocore nor the Service Reference models them, so each
 * route names the operation the user guide's PromQL permissions authorize it as.
 */
@Path("/api/v1")
public class PromQlController {

    /** The points a range query's series may have, as Prometheus's API allows. */
    private static final long MAX_POINTS = 11_000;

    private final PromQlDiscovery discovery;
    private final PromQlQueries queries;
    private final CurrentVertxRequest currentRequest;
    private final RequestContext requestContext;

    @Inject
    public PromQlController(PromQlDiscovery discovery, PromQlQueries queries, CurrentVertxRequest currentRequest,
                            RequestContext requestContext) {
        this.discovery = discovery;
        this.queries = queries;
        this.currentRequest = currentRequest;
        this.requestContext = requestContext;
    }

    @GET
    @Path("/query")
    @IamOperation(namespace = "cloudwatch", operation = "QueryMetrics")
    public Response query(@Context UriInfo uriInfo) {
        return answer(PromQlConcurrency.QUERIES, () -> PromQlParameters.of(uriInfo.getQueryParameters()), this::query);
    }

    @POST
    @Path("/query")
    @Consumes(MediaType.WILDCARD)
    @IamOperation(namespace = "cloudwatch", operation = "QueryMetrics")
    public Response queryForm(@Context UriInfo uriInfo, @Context HttpHeaders headers, InputStream body) {
        return answer(PromQlConcurrency.QUERIES, () -> form(uriInfo, headers, body), this::query);
    }

    @GET
    @Path("/query_range")
    @IamOperation(namespace = "cloudwatch", operation = "QueryMetrics")
    public Response queryRange(@Context UriInfo uriInfo) {
        return answer(PromQlConcurrency.QUERIES, () -> PromQlParameters.of(uriInfo.getQueryParameters()), this::range);
    }

    @POST
    @Path("/query_range")
    @Consumes(MediaType.WILDCARD)
    @IamOperation(namespace = "cloudwatch", operation = "QueryMetrics")
    public Response queryRangeForm(@Context UriInfo uriInfo, @Context HttpHeaders headers, InputStream body) {
        return answer(PromQlConcurrency.QUERIES, () -> form(uriInfo, headers, body), this::range);
    }

    @GET
    @Path("/series")
    @IamOperation(namespace = "cloudwatch", operation = "GetSeries")
    public Response series(@Context UriInfo uriInfo) {
        return answer(PromQlConcurrency.DISCOVERY, () -> PromQlParameters.of(uriInfo.getQueryParameters()),
                this::series);
    }

    @POST
    @Path("/series")
    @Consumes(MediaType.WILDCARD)
    @IamOperation(namespace = "cloudwatch", operation = "GetSeries")
    public Response seriesForm(@Context UriInfo uriInfo, @Context HttpHeaders headers, InputStream body) {
        return answer(PromQlConcurrency.DISCOVERY, () -> form(uriInfo, headers, body), this::series);
    }

    @GET
    @Path("/labels")
    @IamOperation(namespace = "cloudwatch", operation = "GetLabels")
    public Response labels(@Context UriInfo uriInfo) {
        return answer(PromQlConcurrency.DISCOVERY, () -> PromQlParameters.of(uriInfo.getQueryParameters()),
                this::labels);
    }

    @POST
    @Path("/labels")
    @Consumes(MediaType.WILDCARD)
    @IamOperation(namespace = "cloudwatch", operation = "GetLabels")
    public Response labelsForm(@Context UriInfo uriInfo, @Context HttpHeaders headers, InputStream body) {
        return answer(PromQlConcurrency.DISCOVERY, () -> form(uriInfo, headers, body), this::labels);
    }

    @GET
    @Path("/label/{name}/values")
    @IamOperation(namespace = "cloudwatch", operation = "GetLabels")
    public Response labelValues(@PathParam("name") String name, @Context UriInfo uriInfo) {
        return answer(PromQlConcurrency.DISCOVERY, () -> PromQlParameters.of(uriInfo.getQueryParameters()),
                parameters -> labelValues(name, parameters));
    }

    private Response labelValues(String name, PromQlParameters parameters) {
        PromQlDiscovery.Discovered<String> found = discovery.labelValues(name, parameters.selectors(false, false),
                parameters.time(PromQlParameters.START, false), parameters.time(PromQlParameters.END, false),
                parameters.limit(PromQlDiscovery.MAX_RESULTS));
        return PromQlResponses.success(found.data(), found.warnings());
    }

    private Response query(PromQlParameters parameters) {
        Long time = parameters.time(PromQlParameters.TIME, false);
        Integer limit = parameters.limit(PromQlQueries.MAX_SERIES);
        return written(queries.instant(parameters.first(PromQlParameters.QUERY),
                time != null ? time : Instant.now().toEpochMilli(), limit));
    }

    /**
     * A range query, its parameters checked in the order and with the messages of Prometheus's API, then against the
     * guide's 30-day range.
     */
    private Response range(PromQlParameters parameters) {
        long start = parameters.requiredTime(PromQlParameters.START);
        long end = parameters.requiredTime(PromQlParameters.END);
        if (end < start) {
            throw PromQlException.badData("invalid parameter \"end\": end timestamp must not be before start time");
        }
        long step = parameters.step();
        // "For safety, limit the number of returned points per timeseries", as Prometheus limits them.
        if (PromQlEngine.minus(end, start) / step > MAX_POINTS) {
            throw PromQlException.badData("exceeded maximum resolution of 11,000 points per timeseries. Try "
                    + "decreasing the query resolution (?step=XX)");
        }
        PromQlScan.checkRange(start, end);
        Integer limit = parameters.limit(PromQlQueries.MAX_SERIES);
        return written(queries.range(parameters.first(PromQlParameters.QUERY), start, end, step, limit));
    }

    /** A query's result, as a response that gives back the result's memory charge once written. */
    private Response written(PromQlQueries.Result result) {
        // The writer gives the result's memory charge back once written; the request's end does, should the client go
        // before it is. Through the routing context, never the response's own end handler, which another may replace.
        RoutingContext context = currentRequest.getCurrent();
        if (context != null) {
            context.addEndHandler(ended -> result.close());
            deadline(context, PromQlScan.Limits.GUIDE.executionTimeout().toMillis());
        }
        return PromQlResponses.query(result);
    }

    /**
     * Resets a response not written within {@code millis}, the guide's execution timeout, so a client that stops
     * reading cannot keep its result's memory counted: the reset ends the request, whose end handlers give it back.
     */
    static void deadline(RoutingContext context, long millis) {
        long timer = context.vertx().setTimer(millis, fired -> {
            if (!context.response().ended() && !context.response().closed()) {
                context.response().reset();
            }
        });
        context.addEndHandler(ended -> context.vertx().cancelTimer(timer));
    }

    private Response series(PromQlParameters parameters) {
        PromQlDiscovery.Discovered<?> found = discovery.series(parameters.selectors(true, true),
                parameters.time(PromQlParameters.START, true), parameters.time(PromQlParameters.END, true),
                parameters.limit(PromQlDiscovery.MAX_RESULTS));
        return PromQlResponses.success(found.data(), found.warnings());
    }

    private Response labels(PromQlParameters parameters) {
        PromQlDiscovery.Discovered<String> found = discovery.labels(parameters.selectors(false, false),
                parameters.time(PromQlParameters.START, false), parameters.time(PromQlParameters.END, false),
                parameters.limit(PromQlDiscovery.MAX_RESULTS));
        return PromQlResponses.success(found.data(), found.warnings());
    }

    private static PromQlParameters form(UriInfo uriInfo, HttpHeaders headers, InputStream body) {
        return PromQlParameters.of(uriInfo.getQueryParameters(), ResteasyRequests.mediaType(headers), body);
    }

    /**
     * An operation's answer, run in a place of the caller's account under the guide's {@code concurrency} limit for
     * its kind, held while the request is read, parsed and evaluated.
     */
    private Response answer(PromQlConcurrency concurrency, Supplier<PromQlParameters> parameters,
                            Function<PromQlParameters, Response> operation) {
        try (PromQlConcurrency.Slot running = concurrency.enter(requestContext.getAccountId())) {
            PromQlParameters given = parameters.get();
            // What parsing the request's expressions builds counts while the operation runs, before it is built.
            try (PromQlScan.Charge parsing = PromQlScan.reserve(PromQlScan.Limits.GUIDE,
                    PromQlScan.PARSED_BYTES_PER_CHARACTER * given.characters())) {
                return operation.apply(given);
            }
        } catch (PromQlException e) {
            return PromQlResponses.error(e);
        }
    }
}
