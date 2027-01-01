package io.floci.aws.services.elasticache.model;

import io.floci.aws.core.common.Strings;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The parameter group a modify moves a replication group to, with the engine and version the same request names, whose
 * family it has to be of: null for the replication group's own.
 */
@RegisterForReflection
public record ParameterGroupChange(String name, String engine, String engineVersion) {

    /** The change a request asks for; null when it names no parameter group. */
    public static ParameterGroupChange of(String name, String engine, String engineVersion) {
        return name == null || name.isBlank() ? null : new ParameterGroupChange(name, Strings.blankToNull(engine),
                Strings.blankToNull(engineVersion));
    }
}
