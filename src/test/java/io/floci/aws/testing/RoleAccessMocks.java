package io.floci.aws.testing;

import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** Stubs of a mocked {@link RoleResourceAccessAuthorizer}. */
public final class RoleAccessMocks {

    private RoleAccessMocks() {
    }

    /**
     * Has {@code roleAccess} answer {@link RoleResourceAccessAuthorizer#requestRefusalAs} with the first refusal the
     * caller's decision gives the checks the generated tables read for the request, each with the condition keys
     * {@code resourceContext} holds at the time of the call added, as the keys of the resource it is on. The requests
     * the operation has its service make on what those resources hold are not decided.
     */
    public static void decideRequestChecks(RoleResourceAccessAuthorizer roleAccess,
                                           Supplier<Map<String, List<String>>> resourceContext) {
        when(roleAccess.requestRefusalAs(anyString(), any(SentRequest.class), anyString(), anyString(), anyString(),
                any(), any())).thenAnswer(call -> {
                    RoleResourceAccessAuthorizer.CheckDecision decision = call.getArgument(5);
                    return RequestChecks.of(call.<String>getArgument(0), call.<SentRequest>getArgument(1),
                                    call.getArgument(2), call.getArgument(3), call.getArgument(4), null, null).stream()
                            .map(check -> decision.refusal(check, withKeys(check.context(), resourceContext.get())))
                            .flatMap(Optional::stream).findFirst();
                });
    }

    private static Map<String, List<String>> withKeys(Map<String, List<String>> context,
                                                      Map<String, List<String>> added) {
        if (added.isEmpty()) {
            return context;
        }
        Map<String, List<String>> merged = context == null ? new LinkedHashMap<>() : new LinkedHashMap<>(context);
        merged.putAll(added);
        return merged;
    }
}
