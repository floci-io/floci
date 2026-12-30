package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.model.Ulimit;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.LaunchType;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A container definition's {@code ulimits}, read where RegisterTaskDefinition keeps them, become
 * Docker's {@code --ulimit} options.
 */
class EcsUlimitsTest {

    @Test
    void eachUlimitBecomesADockerUlimitWithMinusOneAsUnlimited() {
        List<Ulimit> ulimits = apply(List.of(
                Map.of("name", "nofile", "softLimit", 65536, "hardLimit", 65536),
                Map.of("name", "memlock", "softLimit", -1, "hardLimit", -1)));

        assertEquals(List.of(new Ulimit("nofile", 65536L, 65536L), new Ulimit("memlock", -1L, -1L)), ulimits);
    }

    @Test
    void anEntryWithAnUnknownNameOrWithoutBothLimitsIsSkipped() {
        Map<String, Object> nullEntry = new HashMap<>();
        nullEntry.put("name", "nproc");
        nullEntry.put("softLimit", null);
        nullEntry.put("hardLimit", 10);
        List<Ulimit> ulimits = apply(List.of(
                Map.of("name", "openfiles", "softLimit", 1, "hardLimit", 1),
                Map.of("name", "core", "softLimit", 0),
                Map.of("softLimit", 1, "hardLimit", 1),
                Map.of("name", "stack", "softLimit", "8192", "hardLimit", 8192),
                nullEntry,
                Map.of("name", "core", "softLimit", 0, "hardLimit", 0)));

        assertEquals(List.of(new Ulimit("core", 0L, 0L)), ulimits);
    }

    @Test
    void anEntryWhoseSoftLimitIsAboveItsHardLimitIsSkipped() {
        List<Ulimit> ulimits = apply(List.of(
                Map.of("name", "nofile", "softLimit", 2048, "hardLimit", 1024),
                Map.of("name", "memlock", "softLimit", -1, "hardLimit", 1024),
                Map.of("name", "nproc", "softLimit", 512, "hardLimit", -1),
                Map.of("name", "stack", "softLimit", 8192, "hardLimit", 8192)));

        assertEquals(List.of(new Ulimit("nproc", 512L, -1L), new Ulimit("stack", 8192L, 8192L)), ulimits);
    }

    @Test
    void aFractionalOutOfRangeOrBelowMinusOneLimitIsSkipped() {
        List<Ulimit> ulimits = apply(List.of(
                Map.of("name", "nofile", "softLimit", 1.9, "hardLimit", 4),
                Map.of("name", "nofile", "softLimit", 1, "hardLimit", 3_000_000_000L),
                Map.of("name", "nofile", "softLimit", -2, "hardLimit", 4),
                Map.of("name", "nofile", "softLimit", 4.0, "hardLimit", 4)));

        assertEquals(List.of(new Ulimit("nofile", 4L, 4L)), ulimits);
    }

    @Test
    void aDefinitionWithoutUlimitsKeepsTheDaemonDefaults() {
        ContainerBuilder.Builder spec = new ContainerBuilder(null, null, null).newContainer("busybox:stable");

        EcsUlimits.apply(spec, new ContainerDefinition(), LaunchType.EC2);

        assertEquals(List.of(), spec.build().linuxOptions().ulimits());
    }

    private static List<Ulimit> apply(Object ulimits) {
        ContainerDefinition def = new ContainerDefinition();
        def.setUnparsed(Map.of("ulimits", ulimits));
        ContainerBuilder.Builder spec = new ContainerBuilder(null, null, null).newContainer("busybox:stable");
        EcsUlimits.apply(spec, def, LaunchType.EC2);
        return spec.build().linuxOptions().ulimits();
    }
}
