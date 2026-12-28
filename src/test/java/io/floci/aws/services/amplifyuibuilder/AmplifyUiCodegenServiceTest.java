package io.floci.aws.services.amplifyuibuilder;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplifyuibuilder.AmplifyUiBuilderService.Kind;
import io.floci.aws.services.amplifyuibuilder.model.CodegenJob;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AmplifyUiCodegenServiceTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String APP = "d1a2b3c4d5e6f7";
    private static final String ENVIRONMENT = "staging";
    private static final String BUCKET = "floci-000000000000-us-east-1-amplify";
    private static final String REACT = "\"renderConfig\":{\"react\":{\"script\":\"jsx\"}}";

    private final MutableClock clock = new MutableClock();
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final AmplifyUiBuilderService uiBuilder = new AmplifyUiBuilderService(
            AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT), regions, clock);
    private final AccountAwareStorageBackend<CodegenJob> jobs = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AmplifyUiCodeGenerator generator = mock(AmplifyUiCodeGenerator.class);
    private final AmplifyJobStore files = mock(AmplifyJobStore.class);
    private final S3Service s3 = mock(S3Service.class);
    private final PreSignedUrlGenerator urls = mock(PreSignedUrlGenerator.class);
    private final Queue<Runnable> workers = new ArrayDeque<>();
    private AmplifyUiCodegenService service;

    @BeforeEach
    void setUp() {
        when(files.ensureBucket(ACCOUNT, REGION)).thenReturn(BUCKET);
        when(urls.generatePresignedUrl(anyString(), anyString(), anyString(), anyString(), anyInt(), anyString()))
                .thenAnswer(call -> "https://" + call.getArgument(1) + "/" + call.getArgument(2));
        service = service();
    }

    @Test
    void aJobRendersWhatTheEnvironmentHasAndListsItsFiles() throws IOException {
        uiBuilder.create(Kind.THEME, APP, ENVIRONMENT, json("{\"name\":\"Dark\",\"values\":[]}"), REGION);
        uiBuilder.create(Kind.THEME, APP, "other", json("{\"name\":\"Light\",\"values\":[]}"), REGION);
        rendered("""
                {"output":[{"schemaName":"Dark","fileName":"Dark.js","content":"dark"},
                           {"schemaName":"Bad","fileName":"Bad.jsx","error":"no"}],
                 "dependencies":[{"name":"aws-amplify","supportedVersion":"^6.0.0","isSemVer":true}]}""");

        JsonNode started = start("{%s,\"tags\":{\"team\":\"web\"}}".formatted(REACT));

        assertEquals("in_progress", started.path("status").stringValue());
        assertEquals("jsx", started.at("/renderConfig/react/script").stringValue());
        assertEquals(json("{\"team\":\"web\"}"), started.path("tags"));
        assertFalse(started.has("asset"));

        workers.remove().run();

        ArgumentCaptor<JsonNode> input = ArgumentCaptor.captor();
        verify(generator).render(any(), input.capture());
        assertEquals(1, input.getValue().path("themes").size());
        assertEquals("Dark", input.getValue().at("/themes/0/name").stringValue());
        assertTrue(input.getValue().path("forms").isEmpty());

        JsonNode done = get(started);
        assertEquals("succeeded", done.path("status").stringValue());
        assertEquals(json("{\"codegenErrors\":[{\"schemaName\":\"Bad\",\"error\":\"no\"}]}"),
                json(done.path("statusMessage").stringValue()));
        assertEquals("aws-amplify", done.at("/dependencies/0/name").stringValue());
        String folder = "codegen/" + id(started) + "/";
        assertEquals("https://" + BUCKET + "/" + folder + "manifest.json",
                done.at("/asset/downloadUrl").stringValue());
        assertEquals("dark", new String(stored(folder + "0"), StandardCharsets.UTF_8));
        assertEquals(json("""
                {"Output":[{"schemaName":"Dark","fileName":"Dark.js","downloadUrl":"https://%s/%s0"},
                           {"schemaName":"Bad","fileName":"Bad.jsx","error":"no"}]}""".formatted(BUCKET, folder)),
                MAPPER.readTree(stored(folder + "manifest.json")));
    }

    @Test
    void aJobWhoseGeneratorFailsSaysWhy() throws IOException {
        when(generator.render(any(), any())).thenThrow(new IOException("no Docker"));

        JsonNode started = start("{%s}".formatted(REACT));
        workers.remove().run();

        JsonNode done = get(started);
        assertEquals("failed", done.path("status").stringValue());
        assertEquals("no Docker", done.path("statusMessage").stringValue());
        assertFalse(done.has("asset"));
    }

    @Test
    void aJobDeletedWhileItRunsLeavesNothing() throws IOException {
        rendered("{\"output\":[],\"dependencies\":[]}");
        JsonNode started = start("{%s}".formatted(REACT));

        service.clear();
        workers.remove().run();

        refused(404, "The item specified was not found", () -> get(started));
        verify(s3, never()).putObject(anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void aJobDeletedWhileItsFilesAreStoredLeavesNoneOfThem() throws IOException {
        rendered("""
                {"output":[{"schemaName":"Dark","fileName":"Dark.js","content":"dark"}],"dependencies":[]}""");
        String folder = "codegen/" + id(start("{%s}".formatted(REACT))) + "/";
        when(s3.putObject(anyString(), eq(folder + "manifest.json"), any(), anyString(), any()))
                .thenAnswer(call -> {
                    service.clear();
                    return null;
                });

        workers.remove().run();

        verify(s3).deleteObject(BUCKET, folder + "0");
        verify(s3).deleteObject(BUCKET, folder + "manifest.json");
    }

    @Test
    void aJobWhoseFilesCannotBeStoredFailsAndLeavesNoneOfThem() throws IOException {
        rendered("""
                {"output":[{"schemaName":"Dark","fileName":"Dark.js","content":"dark"}],"dependencies":[]}""");
        JsonNode started = start("{%s}".formatted(REACT));
        String folder = "codegen/" + id(started) + "/";
        when(s3.putObject(anyString(), eq(folder + "manifest.json"), any(), anyString(), any()))
                .thenThrow(new IllegalStateException("disk full"));

        workers.remove().run();

        assertEquals("failed", get(started).path("status").stringValue());
        verify(s3).deleteObject(BUCKET, folder + "0");
    }

    @Test
    void aRestartFailsTheJobItInterrupted() {
        JsonNode started = start("{%s}".formatted(REACT));

        service = service();

        assertEquals("failed", get(started).path("status").stringValue());
    }

    @Test
    void jobsAreListedPerEnvironmentInPages() {
        String first = id(start("{%s}".formatted(REACT)));
        String second = id(start("{%s}".formatted(REACT)));

        JsonNode page = service.list(APP, ENVIRONMENT, 1, null, REGION);
        assertEquals(first, page.at("/entities/0/id").stringValue());
        assertFalse(page.at("/entities/0").has("status"));
        JsonNode rest = service.list(APP, ENVIRONMENT, 1, page.path("nextToken").stringValue(), REGION);
        assertEquals(second, rest.at("/entities/0/id").stringValue());
        assertFalse(rest.has("nextToken"));
        assertTrue(service.list(APP, "other", null, null, REGION).path("entities").isEmpty());
        refused(400, "The item requests does not belong to that app or environment",
                () -> service.get(APP, "other", first, REGION));
    }

    /** The document AWS answered, which names the whole job and gives the member in the message. */
    @Test
    void aReservedTagKeyIsRefusedInAnyCaseAndStartsNoJob() {
        AwsException refused = assertThrows(AwsException.class,
                () -> start("{%s,\"tags\":{\"AWS:team\":\"web\"}}".formatted(REACT)));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertTrue(service.list(APP, ENVIRONMENT, null, null, REGION).path("entities").isEmpty());
        assertTrue(workers.isEmpty());
    }

    @Test
    void aDataSourceOtherThanDataStoreIsRefused() {
        JsonNode sent = json("""
                {%s,"genericDataSchema":{"dataSourceType":"Relational","models":{},"enums":{},"nonModels":{}}}"""
                .formatted(REACT));

        AwsException refusal = assertThrows(AwsException.class,
                () -> service.start(APP, ENVIRONMENT, sent, REGION));

        JsonNode expected = MAPPER.valueToTree(Map.of("message", "One or more request parameters were not valid",
                "fields", Map.of("codegenJobToCreate", Map.of("value", sent, "message",
                        "Could not match the intersection against every type. Issues: "
                                + "[{\"codegenJobToCreate.genericDataSchema.dataSourceType\":"
                                + "{\"message\":\"should be one of the following; ['DataStore']\","
                                + "\"value\":\"Relational\"}}]"))));
        assertEquals(expected, refusal.getExtendedData().get("errors"));
        assertEquals("", refusal.getMessage());
        assertTrue(service.list(APP, ENVIRONMENT, null, null, REGION).path("entities").isEmpty());
    }

    private AmplifyUiCodegenService service() {
        return new AmplifyUiCodegenService(uiBuilder, jobs, generator, files, s3, urls, regions, clock, workers::add,
                "http://floci.test");
    }

    private void rendered(String result) throws IOException {
        when(generator.render(any(), any())).thenReturn(json(result));
    }

    private byte[] stored(String key) {
        ArgumentCaptor<byte[]> content = ArgumentCaptor.captor();
        verify(s3).putObject(eq(BUCKET), eq(key), content.capture(), anyString(), any());
        return content.getValue();
    }

    private JsonNode start(String body) {
        return service.start(APP, ENVIRONMENT, json(body), REGION);
    }

    private JsonNode get(JsonNode job) {
        return service.get(APP, ENVIRONMENT, id(job), REGION);
    }

    private static String id(JsonNode job) {
        return job.path("id").stringValue();
    }

    private static void refused(int status, String message, Executable call) {
        AwsException refusal = assertThrows(AwsException.class, call);
        assertEquals(status, refusal.getHttpStatus());
        assertEquals(message, refusal.getMessage());
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
