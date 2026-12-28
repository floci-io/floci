package io.floci.aws.services.elasticbeanstalk.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** An application's {@code ResourceLifecycleConfig}: the rules its old versions are deleted by, and the role used. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ResourceLifecycle(String serviceRole, Rule maxCount, Rule maxAge) {

    /** {@code limit} is the {@code MaxCount} or the {@code MaxAgeInDays}; null when the request gave none. */
    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Rule(boolean enabled, Integer limit, boolean deleteSourceFromS3) {

        public boolean applies() {
            return enabled && limit != null;
        }
    }

    /** These settings with {@code changes} over them, each part {@code changes} leaves out kept. */
    public ResourceLifecycle with(ResourceLifecycle changes) {
        return new ResourceLifecycle(changes.serviceRole == null ? serviceRole : changes.serviceRole,
                changes.maxCount == null ? maxCount : changes.maxCount,
                changes.maxAge == null ? maxAge : changes.maxAge);
    }
}
