package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.TaggingApiActions;
import io.floci.aws.services.iam.IamAuthorizedActions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;

/**
 * The check of each resource a Resource Groups Tagging API write names: "In addition to the tag:TagResources
 * permission required by this operation, you must also have the tagging permission defined by the service that
 * created the resource". {@link IamEnforcementFilter} has checked the operation's own action on {@code *}, the only
 * resource the {@code tag} namespace takes; this checks, for each ARN, the action the authorized-actions table gives
 * the operation on each entry ({@link IamAuthorizedActions#perEntry}), chosen by the ARN's resource type from the
 * tagging API action table ({@link TaggingApiActions}): any one of the type's candidates, each with the request-tag
 * keys the Service Reference gives it and the resource's own, and every action the type also needs. A refusal is the
 * ARN's entry of {@code FailedResourcesMap}, as AWS's {@code FailureInfo} gives it for this missing permission
 * ("AccessDeniedException - This can mean that you need permission to call the tagging operations in the AWS service
 * that contains the resource"), with IAM's own sentence.
 *
 * <p>The table gives a type an action only where an AWS source says which action it is, so a resource of any other type
 * is checked for the operation's own action alone. Nothing is checked with IAM enforcement off, nor for a caller the
 * filter lets act unchecked ({@link IamEnforcementFilter#checksCaller}). The caller is the one the filter verified,
 * found by the request's credential.
 */
@ApplicationScoped
public class ResourceGroupsTaggingAuthorizer {

    private final IamEnforcementFilter filter;
    private final BiFunction<String, TaggingApiActions.Side, Optional<TaggingApiActions.Needed>> needed;

    @Inject
    public ResourceGroupsTaggingAuthorizer(IamEnforcementFilter filter) {
        this(filter, TaggingApiActions::needed);
    }

    ResourceGroupsTaggingAuthorizer(IamEnforcementFilter filter,
                                    BiFunction<String, TaggingApiActions.Side, Optional<TaggingApiActions.Needed>>
                                            needed) {
        this.filter = filter;
        this.needed = needed;
    }

    /** The check of each ARN a TagResources request signed by {@code authorization} names, writing {@code tags}. */
    ResourceGroupsTaggingService.ArnAuthorizer forTagging(String authorization, Map<String, String> tags) {
        return authorizer(authorization, tags, null);
    }

    /** The check of each ARN an UntagResources request signed by {@code authorization} names, removing {@code keys}. */
    ResourceGroupsTaggingService.ArnAuthorizer forUntagging(String authorization, List<String> keys) {
        return authorizer(authorization, null, keys);
    }

    /**
     * The sides to check are those of the operation {@link IamEnforcementFilter} matched the request to, which it
     * always has for a request it let reach here, so a request it matched to none is refused as a failure rather than
     * checked for nothing.
     */
    private ResourceGroupsTaggingService.ArnAuthorizer authorizer(String authorization, Map<String, String> tags,
                                                                  List<String> keys) {
        if (!filter.checksCaller(authorization)) {
            return ResourceGroupsTaggingService.ArnAuthorizer.NONE;
        }
        String operation = filter.servedOperation().orElseThrow(() -> new IllegalStateException(
                "The IAM enforcement filter matched the Resource Groups Tagging API write to no operation"));
        List<TaggingApiActions.Side> sides = IamAuthorizedActions.taggingSides(operation);
        return arn -> {
            for (TaggingApiActions.Side side : sides) {
                Optional<AwsException> refused = needed.apply(arn, side)
                        .flatMap(wanted -> refusal(authorization, wanted, tags, keys));
                if (refused.isPresent()) {
                    return refused;
                }
            }
            return Optional.empty();
        };
    }

    private Optional<AwsException> refusal(String authorization, TaggingApiActions.Needed needed,
                                           Map<String, String> tags, List<String> keys) {
        // Any one candidate will do, each decided with its own keys and the Denies that name it.
        Optional<IamEnforcementFilter.CallerRefusal> first = Optional.empty();
        boolean allowed = false;
        for (String candidate : needed.candidates()) {
            Optional<IamEnforcementFilter.CallerRefusal> refused = filter.entryRefusal(authorization, candidate,
                    needed.checkedOn(), needed.conditions(candidate, tags, keys));
            if (refused.isEmpty()) {
                allowed = true;
                break;
            }
            if (first.isEmpty()) {
                first = refused;
            }
        }
        if (!allowed) {
            return first.map(ResourceGroupsTaggingAuthorizer::accessDenied);
        }
        for (String also : needed.also()) {
            Optional<IamEnforcementFilter.CallerRefusal> refused = filter.entryRefusal(authorization, also,
                    needed.alsoOn(), needed.conditions(also, tags, keys));
            if (refused.isPresent()) {
                return refused.map(ResourceGroupsTaggingAuthorizer::accessDenied);
            }
        }
        return Optional.empty();
    }

    private static AwsException accessDenied(IamEnforcementFilter.CallerRefusal refusal) {
        return new AwsException("AccessDeniedException", refusal.message(), 403);
    }
}
