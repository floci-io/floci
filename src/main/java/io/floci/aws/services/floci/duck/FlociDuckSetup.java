package io.floci.aws.services.floci.duck;

import java.util.List;

/**
 * What floci-duck runs before a request's statement.
 *
 * @param sql   statements of Floci's own, run before the request is locked down: they may load extensions, attach
 *              catalogs and change settings
 * @param views view definitions, one {@code CREATE VIEW} or {@code CREATE OR REPLACE VIEW} statement each, run in order
 *              after the lockdown and {@code sql}: what a view reads as it binds goes through the same limits as the
 *              statement itself
 */
public record FlociDuckSetup(String sql, List<String> views) {

    public FlociDuckSetup {
        views = List.copyOf(views);
    }

    /** A setup that defines no views. */
    public static FlociDuckSetup of(String sql) {
        return new FlociDuckSetup(sql, List.of());
    }

    /** This setup with {@code before} run ahead of its statements and {@code after} once they ran, before the views. */
    public FlociDuckSetup around(String before, String after) {
        return new FlociDuckSetup(before + sql + after, views);
    }
}
