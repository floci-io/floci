package io.floci.aws.services.ecs;

import io.floci.aws.services.ecs.model.TaskDefinition;
import io.quarkus.arc.Unremovable;
import jakarta.enterprise.context.RequestScoped;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** IAM, PassRole and the launch share a revision or a miss. The launch still checks the revision's current status. */
@RequestScoped
@Unremovable
public class EcsTaskDefinitionReads {

    private record Key(String account, String region, String reference) {
    }

    private final Map<Key, Optional<String>> revisions = new ConcurrentHashMap<>();

    String revision(String account, String region, String reference, Supplier<TaskDefinition> lookup) {
        return revisions.computeIfAbsent(new Key(account, region, reference), ignored ->
                Optional.ofNullable(lookup.get()).map(TaskDefinition::getTaskDefinitionArn)).orElse(null);
    }
}
