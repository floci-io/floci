package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.waiters.Waiter;
import software.amazon.awssdk.core.waiters.WaiterAcceptor;
import software.amazon.awssdk.services.amplifyuibuilder.AmplifyUiBuilderClient;
import software.amazon.awssdk.services.amplifyuibuilder.model.AmplifyUiBuilderException;
import software.amazon.awssdk.services.amplifyuibuilder.model.CodegenGenericDataField;
import software.amazon.awssdk.services.amplifyuibuilder.model.CodegenGenericDataModel;
import software.amazon.awssdk.services.amplifyuibuilder.model.CodegenJob;
import software.amazon.awssdk.services.amplifyuibuilder.model.CodegenJobStatus;
import software.amazon.awssdk.services.amplifyuibuilder.model.Component;
import software.amazon.awssdk.services.amplifyuibuilder.model.ComponentProperty;
import software.amazon.awssdk.services.amplifyuibuilder.model.Theme;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmplifyUiBuilderTest {

    private static final String ENVIRONMENT = "staging";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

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
    void codegenJobRendersAComponent() throws Exception {
        try (AmplifyUiBuilderClient client = TestFixtures.amplifyUiBuilderClient()) {
            Component header = client.createComponent(r -> r.appId(appId).environmentName(ENVIRONMENT)
                    .componentToCreate(c -> c.name("Header").componentType("Text")
                            .properties(Map.of("label", ComponentProperty.builder().value("Hello").build()))
                            .variants(List.of()).overrides(Map.of()).bindingProperties(Map.of()))).entity();
            try {
                String id = client.startCodegenJob(r -> r.appId(appId).environmentName(ENVIRONMENT)
                        .codegenJobToCreate(j -> j.renderConfig(c -> c.react(x -> x.script("jsx").module("es2020")
                                .target("es2020"))))).entity().id();
                CodegenJob job = finished(client, id);

                assertEquals(CodegenJobStatus.SUCCEEDED, job.status(), job.statusMessage());
                String manifest = download(job.asset().downloadUrl());
                assertTrue(manifest.contains("\"fileName\":\"Header.jsx\""), manifest);
                assertTrue(manifest.contains("\"fileName\":\"index.js\""), manifest);
            } finally {
                client.deleteComponent(r -> r.appId(appId).environmentName(ENVIRONMENT).id(header.id()));
            }
        }
    }

    @Test
    void codegenJobRendersTheFormsOfAModel() throws Exception {
        try (AmplifyUiBuilderClient client = TestFixtures.amplifyUiBuilderClient()) {
            CodegenGenericDataField title = CodegenGenericDataField.builder().dataType("String").dataTypeValue("String")
                    .required(true).readOnly(false).isArray(false).build();
            CodegenGenericDataModel post = CodegenGenericDataModel.builder().fields(Map.of("title", title))
                    .primaryKeys("id").build();
            String id = client.startCodegenJob(r -> r.appId(appId).environmentName(ENVIRONMENT)
                    .codegenJobToCreate(j -> j.autoGenerateForms(true)
                            .renderConfig(c -> c.react(x -> x.script("jsx").module("es2020").target("es2020")))
                            .genericDataSchema(s -> s.dataSourceType("DataStore").models(Map.of("Post", post))
                                    .enums(Map.of()).nonModels(Map.of())))).entity().id();
            CodegenJob job = finished(client, id);

            assertEquals(CodegenJobStatus.SUCCEEDED, job.status(), job.statusMessage());
            assertNull(job.statusMessage());
            String manifest = download(job.asset().downloadUrl());
            assertTrue(manifest.contains("\"fileName\":\"PostCreateForm.jsx\""), manifest);
            assertTrue(manifest.contains("\"fileName\":\"PostUpdateForm.jsx\""), manifest);
        }
    }

    private CodegenJob finished(AmplifyUiBuilderClient client, String id) {
        Waiter<CodegenJob> waiter = Waiter.builder(CodegenJob.class)
                .addAcceptor(WaiterAcceptor.successOnResponseAcceptor(
                        job -> job.status() != CodegenJobStatus.IN_PROGRESS))
                .addAcceptor(WaiterAcceptor.retryOnResponseAcceptor(job -> true))
                .overrideConfiguration(TestFixtures.waiterOverride(Duration.ofMinutes(5))).build();
        return waiter.run(() -> client.getCodegenJob(
                        r -> r.appId(appId).environmentName(ENVIRONMENT).id(id)).job())
                .matched().response().orElseThrow();
    }

    /** Over the endpoint's scheme: with TLS on Floci signs https URLs, and Java does not trust its certificate. */
    private static String download(String url) throws Exception {
        URI uri = URI.create(url.replaceFirst("^https?", TestFixtures.endpoint().getScheme()));
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(uri).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return response.body();
    }

    @Test
    void figmaTokens() {
        try (AmplifyUiBuilderClient client = TestFixtures.amplifyUiBuilderClient()) {
            String refreshToken = client.exchangeCodeForToken(r -> r.provider("figma")
                    .request(b -> b.code("abc").redirectUri("https://studio.example.com/figma"))).refreshToken();
            assertFalse(client.refreshToken(r -> r.provider("figma").refreshTokenBody(b -> b.token(refreshToken)))
                    .accessToken().isEmpty());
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
