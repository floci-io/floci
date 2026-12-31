package io.floci.aws.core.common;

import java.util.Locale;

/** The content type of a gRPC call: {@code application/grpc}, alone or with a message format, as in {@code +proto}. */
public final class GrpcContentType {

    public static final String VALUE = "application/grpc";

    private GrpcContentType() {
    }

    /** Whether {@code contentType} is gRPC's own. gRPC-Web's, {@code application/grpc-web}, is another protocol's. */
    public static boolean matches(String contentType) {
        if (contentType == null) {
            return false;
        }
        String type = contentType.toLowerCase(Locale.ROOT);
        return type.equals(VALUE) || type.startsWith(VALUE + "+") || type.startsWith(VALUE + ";");
    }
}
