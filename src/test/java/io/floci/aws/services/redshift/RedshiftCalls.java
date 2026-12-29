package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import static org.junit.jupiter.api.Assertions.assertThrows;

/** What the plain Redshift tests share when they call the Query handler or a service directly. */
final class RedshiftCalls {

    private RedshiftCalls() {
    }

    /** The parameters of a Query request that carries the one member {@code name}; more can be added. */
    static MultivaluedMap<String, String> params(String name, String value) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add(name, value);
        return params;
    }

    /** The XML of a handler's answer. */
    static String body(Response response) {
        return String.valueOf(response.getEntity());
    }

    /** The code of the fault {@code handler} refuses {@code action} with. */
    static String errorCode(RedshiftQueryHandler handler, String action, MultivaluedMap<String, String> params) {
        return errorCode(() -> handler.handle(action, params));
    }

    /** The code of the fault {@code call} fails with. */
    static String errorCode(Runnable call) {
        return assertThrows(AwsException.class, call::run).getErrorCode();
    }
}
