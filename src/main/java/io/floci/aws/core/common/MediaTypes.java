package io.floci.aws.core.common;

/**
 * Media types used in {@code @Produces} on Floci's own JAX-RS resources.
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
public final class MediaTypes {

    /**
     * JSON with an explicit charset. Quarkus 3 added {@code ;charset=UTF-8} to the {@code application/json} type a
     * resource declares; Quarkus 4 does not, so the resources name it to keep the header they always sent.
     */
    public static final String APPLICATION_JSON_UTF8 = "application/json;charset=UTF-8";

    private MediaTypes() {
    }
}
