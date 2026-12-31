package io.floci.aws.core.common;

import java.util.UUID;

/**
 * Wording for errors that reach a protocol catch-all, and for those a service relays from another. A
 * message-less exception (a NullPointerException on the native image, where helpful NPE messages are
 * absent) used to render as "Unexpected error: null", which told the caller nothing (issue #3356).
 */
public final class AwsErrorMessages {

    private AwsErrorMessages() {}

    public static String describe(Throwable e) {
        String message = e.getMessage();
        return message != null && !message.isBlank() ? message : e.getClass().getSimpleName();
    }

    /**
     * {@code message}, which {@code service} answered a request another service sent it with, as that service relays
     * it: followed by the AWS SDK for Java 2.x's description of the call ("(Service: Kms, Status Code: 400, Request
     * ID: ...) (SDK Attempt Count: 1)").
     */
    public static String relayed(String message, String service, int status) {
        return message + " (Service: " + service + ", Status Code: " + status + ", Request ID: " + UUID.randomUUID()
                + ") (SDK Attempt Count: 1)";
    }

    /**
     * As {@link #relayed}, with the AWS SDK for Java 1.x's description of the call: "(Service: AmazonDataCatalog;
     * Status Code: 400; Error Code: InvalidInputException; Request ID: ...; Proxy: null)".
     */
    public static String relayedBySdkV1(String message, String service, int status, String errorCode) {
        return message + " (Service: " + service + "; Status Code: " + status + "; Error Code: " + errorCode
                + "; Request ID: " + UUID.randomUUID() + "; Proxy: null)";
    }
}
