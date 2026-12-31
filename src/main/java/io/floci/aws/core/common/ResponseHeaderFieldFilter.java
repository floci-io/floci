package io.floci.aws.core.common;

import jakarta.annotation.Priority;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Leaves out of every response a header that would not stay one header line, whichever code set it.
 *
 * <p>Several services copy values that a caller, a function or a stored object can shape into
 * response headers: Lambda proxy and function URL results, S3's {@code response-*} overrides and
 * user metadata, CloudFront serving that metadata. A CR or LF in one, or any other control
 * character but horizontal tab, would let the caller add header lines of its own. Vert.x refuses
 * most of them by never answering the request, and sends a line break followed by a space as a
 * folded header line, which RFC 9110 forbids a sender to generate. Without the header, the
 * response goes out as it would have otherwise.
 *
 * <p>Response filters run in reverse priority order, so at {@code AUTHENTICATION + 1} this one
 * runs after every filter that sets a header and just before {@link RequestLogFilter}, which then
 * records the headers that are sent.
 */
@Provider
@Priority(Priorities.AUTHENTICATION + 1)
public class ResponseHeaderFieldFilter implements ContainerResponseFilter {

    private static final Logger LOG = Logger.getLogger(ResponseHeaderFieldFilter.class);

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        Iterator<Map.Entry<String, List<Object>>> headers = response.getHeaders().entrySet().iterator();
        while (headers.hasNext()) {
            Map.Entry<String, List<Object>> header = headers.next();
            String name = header.getKey();
            if (!HttpHeaderFields.isValidName(name)) {
                LOG.warnv("Leaving a response header whose name is not a valid header name out of {0} {1}",
                        request.getMethod(), request.getUriInfo().getRequestUri().getRawPath());
                headers.remove();
                continue;
            }
            // The value list may belong to the filter that set it (GlobalCorsFilter hands over List.of),
            // so it is replaced rather than changed in place, and only when a value has to go.
            List<Object> values = header.getValue();
            if (values == null || values.stream().allMatch(ResponseHeaderFieldFilter::isSendable)) {
                continue;
            }
            LOG.warnv("Leaving response header {0} out of {1} {2}: its value holds a control character",
                    name, request.getMethod(), request.getUriInfo().getRequestUri().getRawPath());
            List<Object> sendable = values.stream()
                    .filter(ResponseHeaderFieldFilter::isSendable)
                    .collect(Collectors.toCollection(ArrayList::new));
            if (sendable.isEmpty()) {
                headers.remove();
            } else {
                header.setValue(sendable);
            }
        }
    }

    private static boolean isSendable(Object value) {
        return value == null || HttpHeaderFields.isValidValue(String.valueOf(value));
    }
}
