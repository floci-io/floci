package io.floci.aws.services.redshift;

/** How the Redshift services read an optional string member of a request. */
final class RedshiftParameters {

    private RedshiftParameters() {
    }

    /** Whether a request carries {@code value}: a member left out and one sent blank are both not given. */
    static boolean given(String value) {
        return value != null && !value.isBlank();
    }
}
