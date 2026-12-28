package io.floci.aws.services.rekognition;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RekognitionJsonHandlerTest {
    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private final RekognitionService detection = mock(RekognitionService.class);
    private final RekognitionImageValidator images = mock(RekognitionImageValidator.class);
    private final RekognitionCollectionService collections = mock(RekognitionCollectionService.class);
    private final RekognitionJsonHandler handler = new RekognitionJsonHandler(detection, images, collections);

    @ParameterizedTest
    @ValueSource(strings = {"CreateCollection", "DeleteCollection", "DescribeCollection", "ListCollections",
            "IndexFaces", "ListFaces", "DeleteFaces", "SearchFaces", "SearchFacesByImage", "DetectLabels",
            "DetectFaces", "DetectText", "CompareFaces", "DetectModerationLabels", "CreateUser", "DeleteUser", "ListUsers",
            "AssociateFaces", "DisassociateFaces", "TagResource", "UntagResource", "ListTagsForResource"})
    void everyServedActionValidatesBeforeDispatch(String action) throws Exception {
        AwsException error = assertThrows(AwsException.class,
                () -> handler.handle(action, MAPPER.readTree("[]"), REGION));
        assertEquals("SerializationException", error.getErrorCode());
        verifyNoInteractions(detection, images, collections);
    }

    @ParameterizedTest
    @MethodSource("invalidRequests")
    void modeledConstraintsAreCheckedBeforeImageReadsOrWrites(String action, String body, String code) throws Exception {
        JsonNode request = MAPPER.readTree(body);
        AwsException error = assertThrows(AwsException.class, () -> handler.handle(action, request, REGION));
        assertEquals(code, error.getErrorCode());
        verifyNoInteractions(detection, images, collections);
    }

    static Stream<Arguments> invalidRequests() {
        String image = "\"Image\":{\"Bytes\":\"\"}";
        return Stream.of(
                Arguments.of("CreateCollection", "{\"CollectionId\":\"bad/id\"}", "ValidationException"),
                Arguments.of("CreateCollection", "{\"CollectionId\":123}", "SerializationException"),
                Arguments.of("CreateCollection", "{\"CollectionId\":\"tenant\",\"Tags\":{\"aws:owner\":\"team\"}}", "ValidationException"),
                Arguments.of("CreateCollection", "{\"CollectionId\":\"tenant\",\"Tags\":{\"owner\":\"invalid!\"}}", "ValidationException"),
                Arguments.of("IndexFaces", "{\"CollectionId\":\"tenant\"," + image + ",\"MaxFaces\":0}", "ValidationException"),
                Arguments.of("IndexFaces", "{\"CollectionId\":\"tenant\"," + image + ",\"QualityFilter\":\"BAD\"}", "ValidationException"),
                Arguments.of("IndexFaces", "{\"CollectionId\":\"tenant\"," + image + ",\"DetectionAttributes\":[\"UNKNOWN\"]}", "ValidationException"),
                Arguments.of("ListFaces", "{\"CollectionId\":\"tenant\",\"MaxResults\":1.2}", "SerializationException"),
                Arguments.of("DeleteFaces", "{\"CollectionId\":\"tenant\"}", "ValidationException"),
                Arguments.of("SearchFacesByImage", "{\"CollectionId\":\"tenant\"," + image + ",\"FaceMatchThreshold\":101}", "ValidationException"),
                Arguments.of("DetectLabels", "{" + image + ",\"MinConfidence\":101}", "ValidationException"),
                Arguments.of("DetectFaces", "{" + image + ",\"Attributes\":[\"UNKNOWN\"]}", "ValidationException"),
                Arguments.of("CompareFaces", "{\"SourceImage\":{\"Bytes\":\"\"},\"TargetImage\":{\"Bytes\":\"\"},\"SimilarityThreshold\":-0.1}", "ValidationException"));
    }

    /** The wording AWS was recorded answering with. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"CollectionId":"tenant","MaxResults":4097} | Value '4097' at 'maxResults' failed to satisfy constraint: \
            Member must have value less than or equal to 4096
            {"CollectionId":"tenant/faces"} | Value 'tenant/faces' at 'collectionId' failed to satisfy constraint: \
            Member must satisfy regular expression pattern: [a-zA-Z0-9_.\\-]+
            {"CollectionId":"tenant","FaceIds":["not-a-face-id"]} | Value '[not-a-face-id]' at 'faceIds' failed to \
            satisfy constraint: Member must satisfy constraint: [Member must satisfy regular expression pattern: \
            [0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}]
            """, quoteCharacter = '`')
    void aViolationIsWordedAsAwsWordsIt(String body, String violation) throws Exception {
        JsonNode request = MAPPER.readTree(body);
        AwsException error = assertThrows(AwsException.class, () -> handler.handle("ListFaces", request, REGION));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: " + violation, error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"UnknownAction", "CreateProject"})
    void unservedActionsReturnUnknownOperationBeforeCheckingTheirModeledInput(String action) throws Exception {
        try (Response response = handler.handle(action, MAPPER.readTree("[]"), REGION)) {
            assertEquals(400, response.getStatus());
            assertEquals("UnknownOperationException", ((AwsErrorResponse) response.getEntity()).type());
        }
        verifyNoInteractions(detection, images, collections);
    }

    @Test
    void validRequestsReachTheirOperation() throws Exception {
        JsonNode request = MAPPER.readTree("{\"CollectionId\":\"tenant\"}");
        when(collections.createCollection(request, REGION)).thenReturn(MAPPER.createObjectNode().put("StatusCode", 200));
        try (Response response = handler.handle("CreateCollection", request, REGION)) {
            assertEquals(200, response.getStatus());
        }
        verify(collections).createCollection(request, REGION);
        verifyNoInteractions(detection, images);
    }
}
