package io.floci.aws.services.cognito;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cognito.model.CognitoUser;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Answers;
import org.mockito.invocation.Invocation;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;

class CognitoClientMetadataTest {

    /** What a handler asks of the service before the operation itself: neither takes the request's metadata. */
    private static final Set<String> CHECKS_BEFORE = Set.of("refuseBlockedUserContext", "requireSecretHash");

    @ParameterizedTest
    @MethodSource("metadataRequests")
    void handlersPassClientMetadataToTheService(String action, String body, Map<String, String> expected)
            throws Exception {
        CognitoService service = mock(CognitoService.class, invocation -> {
            if (invocation.getMethod().getReturnType() == CognitoUser.class) {
                return new CognitoUser();
            }
            return Answers.RETURNS_DEFAULTS.answer(invocation);
        });
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        CognitoJsonHandler handler = new CognitoJsonHandler(service, mapper);

        handler.handle(action, mapper.readTree(body), "us-east-1");

        List<Invocation> invocations = mockingDetails(service).getInvocations().stream()
                .filter(invocation -> !CHECKS_BEFORE.contains(invocation.getMethod().getName()))
                .toList();
        assertEquals(1, invocations.size());
        Object[] arguments = invocations.getFirst().getArguments();
        assertEquals(expected, arguments[arguments.length - 1]);
    }

    private static Stream<Arguments> metadataRequests() {
        String[] actions = {"AdminCreateUser", "InitiateAuth", "AdminInitiateAuth", "RespondToAuthChallenge",
                "AdminRespondToAuthChallenge", "GetTokensFromRefreshToken", "ConfirmSignUp", "AdminConfirmSignUp", "ConfirmForgotPassword",
                "AdminResetUserPassword"};
        return Arrays.stream(actions).flatMap(action -> Stream.of(
                Arguments.of(action, "{}", Map.of()),
                Arguments.of(action, "{\"ClientMetadata\":null}", Map.of()),
                Arguments.of(action, "{\"ClientMetadata\":{}}", Map.of()),
                Arguments.of(action, "{\"ClientMetadata\":[]}", Map.of()),
                Arguments.of(action, "{\"ClientMetadata\":\"ignored\"}", Map.of()),
                Arguments.of(action, "{\"ClientMetadata\":{\"source\":\"cli\",\"attempt\":2,\"enabled\":true}}",
                        Map.of("source", "cli", "attempt", "2", "enabled", "true"))));
    }
}
