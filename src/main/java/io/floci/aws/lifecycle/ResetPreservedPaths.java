package io.floci.aws.lifecycle;

import java.nio.file.Path;
import java.util.Set;

@FunctionalInterface
public interface ResetPreservedPaths {
    Set<Path> paths();
}
