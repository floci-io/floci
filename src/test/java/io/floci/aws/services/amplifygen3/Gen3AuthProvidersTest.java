package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.cognito.CognitoService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Gen3AuthProvidersTest {

    private static final String POOL = "{\"socialProviders\":{\"cognito\":{\"clientId\":\"a\",\"clientSecret\":"
            + "\"${env:SECRET}\",\"domain\":\"auth.example.com\",\"region\":\"us-east-1\",\"userPoolId\":\"p\"}}}";

    private final ObjectMapper mapper = new ObjectMapper();
    private final CognitoService cognito = mock(CognitoService.class);
    private final ContainerReachableEndpoint floci = mock(ContainerReachableEndpoint.class);
    private final ObjectNode options = mapper.createObjectNode();
    private final ObjectNode plugins = mapper.createObjectNode();

    @Test
    void aProviderHasTheValueOfItsSecret() {
        add("{\"socialProviders\":{\"google\":{\"clientId\":\"a\",\"clientSecret\":\"${env:SECRET}\"}},"
                + "\"plugins\":{\"genericOAuth\":{\"providers\":[{\"providerId\":\"sso\",\"clientId\":\"b\","
                + "\"clientSecret\":\"${env:SECRET}\",\"discoveryUrl\":\"https://a.test/config\"}]}}}");

        assertEquals("s", options.at("/socialProviders/google/clientSecret").stringValue());
        assertEquals("s", plugins.at("/genericOAuth/config/0/clientSecret").stringValue());
        assertEquals("sso", plugins.at("/genericOAuth/config/0/providerId").stringValue());
    }

    @Test
    void aUserPoolOfFlociIsAskedWhereItIs() {
        when(cognito.getAuthorizationEndpoint("p")).thenReturn("https://floci.test/cognito-idp/oauth2/authorize");
        when(floci.baseUrl()).thenReturn("http://floci.internal");
        add(POOL);

        assertFalse(options.path("socialProviders").has("cognito"));
        JsonNode pool = plugins.at("/genericOAuth/config/0");
        assertEquals("cognito", pool.path("providerId").stringValue());
        assertEquals("s", pool.path("clientSecret").stringValue());
        assertEquals("https://floci.test/cognito-idp/oauth2/authorize", pool.path("authorizationUrl").stringValue());
        assertEquals("http://floci.internal/cognito-idp/oauth2/token", pool.path("tokenUrl").stringValue());
    }

    @Test
    void anotherUserPoolIsAskedOnAws() {
        when(cognito.describeUserPool("p")).thenThrow(new AwsException("ResourceNotFoundException", "none", 400));
        add(POOL);

        assertEquals("auth.example.com", options.at("/socialProviders/cognito/domain").stringValue());
        assertFalse(plugins.has("genericOAuth"));
    }

    @Test
    void aFaultOfTheUserPoolsIsNoPoolOnAws() {
        when(cognito.describeUserPool("p")).thenThrow(new AwsException("InternalErrorException", "fault", 500));

        assertThrows(AwsException.class, () -> add(POOL));
    }

    @Test
    void aProviderNamedAsAUserPoolComesBeforeIt() {
        ObjectNode settings = mapper.readTree(POOL).asObject();
        settings.putObject("plugins").putObject("genericOAuth").putArray("providers").addObject()
                .put("providerId", "cognito").put("clientId", "other");
        add(settings.toString());

        assertEquals("other", plugins.at("/genericOAuth/config/0/clientId").stringValue());
        assertEquals(2, plugins.at("/genericOAuth/config").size());
    }

    private void add(String settings) {
        new Gen3AuthProviders(cognito, floci).add(mapper.readTree(settings), Map.of("SECRET", "s"), options, plugins);
    }
}
