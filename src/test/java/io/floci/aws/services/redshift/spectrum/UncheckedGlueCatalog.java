package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.services.glue.GlueService;

import java.util.Optional;

/** A catalog that checks no role, for tests of what Spectrum does once its role is let in. */
final class UncheckedGlueCatalog {

    private UncheckedGlueCatalog() {
    }

    static ExternalGlueCatalog of(GlueService glue) {
        return new ExternalGlueCatalog(glue, (binding, caller) -> Optional.empty());
    }
}
