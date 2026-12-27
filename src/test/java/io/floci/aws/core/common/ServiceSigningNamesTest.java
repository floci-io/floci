package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/**
 * With signature validation on, a request signed under a name its service does not list is refused, so a service
 * whose list lacks the name its clients sign with would refuse every one of them.
 */
class ServiceSigningNamesTest {

    private static final Path SDK_MODELS = Path.of("src/main/aws-sdk-models");

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final ResolvedServiceCatalog catalog =
            new ResolvedServiceCatalog(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));

    @ParameterizedTest
    @CsvSource({"apigatewayv2, apigateway", "bedrock, bedrock", "bedrock-agentcore, bedrock-agentcore",
            "elb, elasticloadbalancing", "eventsv2, events"})
    void aServiceThatRegistersNoScopeIsSignedUnderTheNameAnotherOneHolds(String service, String signingName) {
        assertEquals(Set.of(signingName), signingNames(service));
    }

    @Test
    void anEndpointPrefixIsSignedUnderItsPublishedName() {
        assertEquals(Set.of("appconfig", "appconfigdata"), signingNames("appconfigdata"));
        // The data plane has a signing name of its own, so the control plane's is not one of its names.
        assertEquals(Set.of("iotdata"), signingNames("iotdata"));
        // The Jobs data plane has one too, and the control plane's controllers serve it.
        assertEquals(Set.of("iot", "iot-jobs-data", "execute-api"), signingNames("iot"));
    }

    @Test
    void everyServiceIsSignedUnderANameTheCatalogKnows() {
        List<String> unknown = catalog.all().stream()
                .filter(service -> catalog.signingNames(service).stream()
                        .noneMatch(name -> catalog.byCredentialScope(name).isPresent()))
                .map(ServiceDescriptor::externalKey)
                .toList();

        assertEquals(List.of(), unknown);
    }

    @Test
    void everyVendoredSdkModelIsSignedUnderANameOfTheServiceItsTargetReaches() throws IOException {
        List<Path> models;
        try (Stream<Path> files = Files.list(SDK_MODELS)) {
            models = files.filter(file -> file.toString().endsWith(".json")).toList();
        }
        List<String> refused = new ArrayList<>();
        int compared = 0;
        for (Path model : models) {
            JsonNode metadata = mapper.readTree(model.toFile()).path("metadata");
            Optional<ServiceDescriptor> service = catalog.byTarget(metadata.path("targetPrefix").asString("") + ".");
            if (service.isEmpty()) {
                continue;
            }
            compared++;
            String signingName = metadata.path("signingName").asString(metadata.path("endpointPrefix").asString(""));
            if (!catalog.signingNames(service.get()).contains(signingName)) {
                refused.add(model.getFileName() + " signs " + signingName);
            }
        }

        assertTrue(compared > 50, "only " + compared + " models reach a service");
        assertEquals(List.of(), refused);
    }

    private Set<String> signingNames(String service) {
        return catalog.signingNames(catalog.byExternalKey(service).orElseThrow());
    }
}
