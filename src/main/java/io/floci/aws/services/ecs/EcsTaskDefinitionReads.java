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

    private record Selection(String arn, String familyRevision) {
    }

    private final Map<Key, Selection> revisions = new ConcurrentHashMap<>();

    Optional<String> resolve(String account, String region, String reference, Supplier<TaskDefinition> lookup) {
        Selection selection = revisions.computeIfAbsent(new Key(account, region, reference), ignored -> {
            TaskDefinition td = lookup.get();
            return td == null ? new Selection(null, null) : new Selection(td.getTaskDefinitionArn(), td.familyRevision());
        });
        return Optional.ofNullable(selection.arn());
    }

    /** Other operations check passed roles without a task resource lookup and keep their original reference. */
    String reference(String account, String region, String reference) {
        Selection selection = revisions.get(new Key(account, region, reference));
        return selection == null ? reference : selection.familyRevision();
    }
}
