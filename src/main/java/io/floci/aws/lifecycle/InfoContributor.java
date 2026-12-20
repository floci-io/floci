package io.floci.aws.lifecycle;

import java.util.Map;

/**
 * Adds a service's own fields to the {@code /_floci/info} manifest, so the control plane reports them
 * without depending on the service. Each contributor is a CDI bean; the controller calls every one.
 *
 * <p>The manifest is an ordered JSON object, and CDI hands beans over in no fixed order, so a
 * contributor names the {@link Section} its fields belong to, and the controller calls the
 * contributors of one section, sorted by class name, at the point where that section is written.
 */
public interface InfoContributor {

    /** Where in the manifest a contributor's fields go. */
    enum Section {
        /** After the identity keys ({@code version}, {@code edition}, {@code original_edition}). */
        IDENTITY,
        /** After every field the controller writes itself, at the end of the manifest. */
        TRAILING
    }

    /** The section this contributor's fields belong to. */
    Section section();

    /** Puts this contributor's fields into the manifest body, in the order they should appear. */
    void contribute(Map<String, Object> body);
}
