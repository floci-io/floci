package io.floci.aws.services.s3;

import io.floci.aws.core.common.ResteasyRequests;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;

import java.util.Locale;

/** The query parameters of one request, read from UriInfo once. */
final class S3QueryParams {

    private final MultivaluedMap<String, String> decoded;
    private final String rawQuery;

    S3QueryParams(UriInfo uriInfo) {
        this.decoded = ResteasyRequests.queryParameters(uriInfo);
        this.rawQuery = ResteasyRequests.rawQuery(uriInfo);
    }

    MultivaluedMap<String, String> decoded() {
        return decoded;
    }

    boolean has(String name) {
        return decoded.containsKey(name) || S3RequestParser.hasQueryParamInString(rawQuery, name);
    }

    String first(String name) {
        return decoded.getFirst(name);
    }

    /**
     * Whether a request on a bucket's own path is CreateBucket: a PUT whose query names no sub-resource, as every
     * other bucket PUT's does. The SDKs' {@code x-id} names none, nor do the {@code X-Amz-*} parameters of a
     * presigned URL: those of its signature, and the headers the presigner moved into the query.
     */
    static boolean createsBucket(String method, MultivaluedMap<String, String> query) {
        return "PUT".equals(method) && query.keySet().stream()
                .allMatch(name -> "x-id".equals(name) || name.toLowerCase(Locale.ROOT).startsWith("x-amz-"));
    }
}
