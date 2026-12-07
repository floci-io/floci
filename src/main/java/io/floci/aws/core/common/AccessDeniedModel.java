package io.floci.aws.core.common;

import jakarta.ws.rs.core.Response;

/**
 * An endpoint's own error model for a request IAM refuses, for an endpoint whose clients read errors in a model other
 * than the AWS protocol's, as an Apache Iceberg REST catalog client does. A controller names it with
 * {@link AccessDeniedIn}.
 */
public interface AccessDeniedModel {

    /** The response refusing the request, carrying {@code message}, the AWS deny message. */
    Response accessDenied(String message);
}
