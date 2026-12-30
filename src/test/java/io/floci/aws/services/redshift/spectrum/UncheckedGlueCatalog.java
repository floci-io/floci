package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.redshift.proxy.RedshiftRoleCaller;

import java.util.Map;
import java.util.Optional;

/** A catalog that checks no role, for tests of what Spectrum does once its role is let in. */
final class UncheckedGlueCatalog {

    private UncheckedGlueCatalog() {
    }

    static ExternalGlueCatalog of(GlueService glue) {
        return new ExternalGlueCatalog(glue, new ExternalGlueCatalog.Access() {
            @Override
            public Optional<String> chainRefusal(ExternalSchemaBinding binding, RedshiftRoleCaller caller) {
                return Optional.empty();
            }

            @Override
            public Optional<String> requestRefusal(ExternalSchemaBinding binding, String operation,
                                                   Map<String, ?> request) {
                return Optional.empty();
            }
        });
    }
}
