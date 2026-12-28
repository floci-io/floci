package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplicationVersion;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkEnvironment;
import io.floci.aws.services.elasticbeanstalk.model.ResourceLifecycle;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Which versions of an application its lifecycle settings delete when a new one is created.
 * https://docs.aws.amazon.com/elasticbeanstalk/latest/dg/applications-lifecycle.html
 */
final class VersionLifecyclePolicy {

    private static final int MAX_DELETED = 100;
    /** A version stays this long after the termination of an environment it was deployed to. */
    private static final Duration KEPT_AFTER_TERMINATION = Duration.ofDays(70);

    private VersionLifecyclePolicy() {
    }

    /**
     * The versions to delete, the oldest first, each with whether its source bundle goes too.
     *
     * @param older        the application's versions without the one just created, which no rule counts
     * @param environments the application's environments, terminated ones included
     */
    static Map<BeanstalkApplicationVersion, Boolean> expired(ResourceLifecycle lifecycle,
                                                             Collection<BeanstalkApplicationVersion> older,
                                                             Collection<BeanstalkEnvironment> environments,
                                                             Instant now) {
        List<BeanstalkApplicationVersion> oldestFirst = older.stream()
                .sorted(Comparator.comparing(BeanstalkApplicationVersion::getDateCreated)).toList();
        Set<String> inUse = environments.stream()
                .filter(environment -> !"Terminated".equals(environment.getStatus())
                        || environment.getDateUpdated().isAfter(now.minus(KEPT_AFTER_TERMINATION)))
                .map(BeanstalkEnvironment::getVersionLabel)
                .filter(label -> label != null)
                .collect(Collectors.toSet());
        Map<BeanstalkApplicationVersion, Boolean> expired = new LinkedHashMap<>();
        for (int index = 0; index < oldestFirst.size() && expired.size() < MAX_DELETED; index++) {
            BeanstalkApplicationVersion version = oldestFirst.get(index);
            boolean tooMany = applies(lifecycle.maxCount())
                    && oldestFirst.size() - index > lifecycle.maxCount().limit();
            boolean tooOld = applies(lifecycle.maxAge()) && version.getDateCreated()
                    .isBefore(now.minus(Duration.ofDays(lifecycle.maxAge().limit())));
            if ((tooMany || tooOld) && !inUse.contains(version.getVersionLabel())) {
                expired.put(version, tooMany && lifecycle.maxCount().deleteSourceFromS3()
                        || tooOld && lifecycle.maxAge().deleteSourceFromS3());
            }
        }
        return expired;
    }

    private static boolean applies(ResourceLifecycle.Rule rule) {
        return rule != null && rule.applies();
    }
}
