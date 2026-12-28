package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplicationVersion;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkEnvironment;
import io.floci.aws.services.elasticbeanstalk.model.ResourceLifecycle;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VersionLifecyclePolicyTest {

    private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
    private static final String ROLE = "arn:aws:iam::000000000000:role/eb";

    @Test
    void theOldestVersionsOverTheCountGo() {
        assertEquals(Map.of("v30", true, "v20", true), expired(
                new ResourceLifecycle(ROLE, new ResourceLifecycle.Rule(true, 1, true), null), List.of(), 10, 30, 20));
    }

    @Test
    void versionsOlderThanTheAgeGo() {
        assertEquals(Map.of("v30", false), expired(
                new ResourceLifecycle(ROLE, null, new ResourceLifecycle.Rule(true, 20, false)), List.of(), 10, 20, 30));
    }

    @Test
    void aDisabledRuleOrOneWithoutALimitDeletesNothing() {
        assertEquals(Map.of(), expired(new ResourceLifecycle(ROLE, new ResourceLifecycle.Rule(false, 1, true),
                new ResourceLifecycle.Rule(true, null, true)), List.of(), 10, 20, 30));
    }

    @Test
    void aVersionInUseOrUsedInTheLastTenWeeksStays() {
        ResourceLifecycle one = new ResourceLifecycle(ROLE, new ResourceLifecycle.Rule(true, 1, false), null);
        assertEquals(Map.of("v40", false), expired(one, List.of(environment("v30", "Ready", 200),
                environment("v20", "Terminated", 69), environment("v40", "Terminated", 71)), 10, 20, 30, 40));
    }

    @Test
    void atMostAHundredGoAtOnce() {
        ResourceLifecycle one = new ResourceLifecycle(ROLE, new ResourceLifecycle.Rule(true, 1, false), null);
        assertEquals(100, expired(one, List.of(), IntStream.rangeClosed(1, 150).toArray()).size());
    }

    /** The labels deleted of versions made {@code ages} days ago, each {@code v} and its age. */
    private static Map<String, Boolean> expired(ResourceLifecycle lifecycle, List<BeanstalkEnvironment> environments,
                                                int... ages) {
        List<BeanstalkApplicationVersion> versions = IntStream.of(ages).mapToObj(age -> {
            BeanstalkApplicationVersion version = new BeanstalkApplicationVersion();
            version.setVersionLabel("v" + age);
            version.setDateCreated(NOW.minus(Duration.ofDays(age)));
            return version;
        }).toList();
        Map<String, Boolean> labels = new LinkedHashMap<>();
        VersionLifecyclePolicy.expired(lifecycle, versions, environments, NOW)
                .forEach((version, withSource) -> labels.put(version.getVersionLabel(), withSource));
        return labels;
    }

    private static BeanstalkEnvironment environment(String versionLabel, String status, int updatedDaysAgo) {
        BeanstalkEnvironment environment = new BeanstalkEnvironment();
        environment.setVersionLabel(versionLabel);
        environment.setStatus(status);
        environment.setDateUpdated(NOW.minus(Duration.ofDays(updatedDaysAgo)));
        return environment;
    }
}
