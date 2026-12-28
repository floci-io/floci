package io.floci.aws.core.common;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.ext.Provider;

import java.time.Instant;

/**
 * Sets the Date response header in RFC 822 format as expected by AWS SDKs.
 * Without this, Quarkus/Vert.x may send ISO 8601 format which the SDK cannot parse.
 */
@Provider
public class AwsDateHeaderFilter implements ContainerResponseFilter {

    private record DateHeader(long second, String text) { }

    // The pair is replaced as a whole so a reader never mixes seconds.
    private volatile DateHeader cached;

    @Override
    public void filter(ContainerRequestContext requestContext, ContainerResponseContext responseContext) {
        long now = System.currentTimeMillis() / 1000;
        DateHeader header = cached;
        if (header == null || header.second() != now) {
            header = new DateHeader(now, HttpDates.FORMAT.format(Instant.ofEpochSecond(now)));
            cached = header;
        }
        responseContext.getHeaders().putSingle("Date", header.text());
    }
}
