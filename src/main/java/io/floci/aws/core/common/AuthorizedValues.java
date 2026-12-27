package io.floci.aws.core.common;

import java.util.List;

/**
 * The values an operation takes one or more of ({@link RequestResources#oneOf}), and those of them the caller's
 * policies allow, never none: the Airflow roles of an Amazon MWAA environment, for a login to it.
 */
public record AuthorizedValues(List<String> allowed, List<String> all) {
}
