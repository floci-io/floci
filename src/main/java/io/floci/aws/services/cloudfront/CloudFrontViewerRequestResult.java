package io.floci.aws.services.cloudfront;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * What a function associated with the viewer-request event decided: CloudFront either carries on
 * with the request it returned, or answers the viewer with the response it generated.
 */
record CloudFrontViewerRequestResult(Request request, Generated response) {

    /** The request to route: its raw URI path and the viewer request with the function's edits. */
    record Request(String uri, CloudFrontOriginRequestBuilder.ViewerRequest viewer) {
    }

    /** A response the function generated, or the error CloudFront answers when the function failed. */
    record Generated(int status, Map<String, List<String>> headers, byte[] body) {
    }

    static CloudFrontViewerRequestResult forward(Request request) {
        return new CloudFrontViewerRequestResult(request, null);
    }

    static CloudFrontViewerRequestResult respond(Generated response) {
        return new CloudFrontViewerRequestResult(null, response);
    }

    static CloudFrontViewerRequestResult error(int status, String message) {
        return respond(new Generated(status, Map.of("Content-Type", List.of("text/plain")),
                message.getBytes(StandardCharsets.UTF_8)));
    }
}
