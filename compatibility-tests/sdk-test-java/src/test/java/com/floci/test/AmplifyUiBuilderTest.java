package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.amplifyuibuilder.AmplifyUiBuilderClient;
import software.amazon.awssdk.services.amplifyuibuilder.model.AmplifyUiBuilderException;
import software.amazon.awssdk.services.amplifyuibuilder.model.Component;
import software.amazon.awssdk.services.amplifyuibuilder.model.ComponentProperty;
import software.amazon.awssdk.services.amplifyuibuilder.model.Theme;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmplifyUiBuilderTest {

    private static final String ENVIRONMENT = "staging";

    private final String appId = "d" + UUID.randomUUID().toString().substring(0, 12).replace("-", "");

    @Test
    void componentLifecycle() {
        try (AmplifyUiBuilderClient client = TestFixtures.amplifyUiBuilderClient()) {
            Component created = client.createComponent(r -> r.appId(appId).environmentName(ENVIRONMENT)
                    .componentToCreate(c -> c.name("Header").componentType("Text")
                            .properties(Map.of("label", ComponentProperty.builder().value("before").build()))
                            .variants(List.of()).overrides(Map.of()).bindingProperties(Map.of())
                            .tags(Map.of("team", "web")))).entity();
            try {
                Component read = client.getComponent(r -> r.appId(appId).environmentName(ENVIRONMENT)
                        .id(created.id())).component();
                assertEquals("before", read.properties().get("label").value());
                assertEquals(Map.of("team", "web"), read.tags());
                assertEquals(created.createdAt(), read.createdAt());
                assertEquals(1, client.listComponentsPaginator(r -> r.appId(appId).environmentName(ENVIRONMENT))
                        .entities().stream().count());
                assertEquals("Header", client.exportComponents(r -> r.appId(appId).environmentName(ENVIRONMENT))
                        .entities().get(0).name());
                assertEquals("Footer", client.updateComponent(r -> r.appId(appId).environmentName(ENVIRONMENT)
                        .id(created.id()).updatedComponent(c -> c.name("Footer"))).entity().name());
            } finally {
                client.deleteComponent(r -> r.appId(appId).environmentName(ENVIRONMENT).id(created.id()));
            }
            AmplifyUiBuilderException gone = assertThrows(AmplifyUiBuilderException.class, () -> client.getComponent(
                    r -> r.appId(appId).environmentName(ENVIRONMENT).id(created.id())));
            assertEquals(404, gone.statusCode());
        }
    }

    @Test
    void themeAndMetadata() {
        try (AmplifyUiBuilderClient client = TestFixtures.amplifyUiBuilderClient()) {
            Theme theme = client.createTheme(r -> r.appId(appId).environmentName(ENVIRONMENT)
                    .themeToCreate(t -> t.name("Dark").values(v -> v.key("font").value(f -> f.value("Inter")))))
                    .entity();
            try {
                assertTrue(theme.values().get(0).value().children().isEmpty());
            } finally {
                client.deleteTheme(r -> r.appId(appId).environmentName(ENVIRONMENT).id(theme.id()));
            }

            client.putMetadataFlag(r -> r.appId(appId).environmentName(ENVIRONMENT).featureName("autoGenerateForms")
                    .body(b -> b.newValue("false")));
            assertEquals("false", client.getMetadata(r -> r.appId(appId).environmentName(ENVIRONMENT))
                    .features().get("autoGenerateForms"));
        }
    }
}
