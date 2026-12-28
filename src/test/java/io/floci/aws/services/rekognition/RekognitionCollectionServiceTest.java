package io.floci.aws.services.rekognition;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AiMockConfigLoader;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.StorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RekognitionCollectionServiceTest {
    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String UNKNOWN_FACE = "00000000-0000-4000-8000-000000000000";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final AiMockConfigLoader mocks = mock(AiMockConfigLoader.class);
    private final RegionResolver resolver = new RegionResolver(REGION, ACCOUNT);
    private RekognitionCollectionService service;

    @BeforeEach
    void setUp() throws Exception {
        when(mocks.lookup("rekognition", "photos/face.jpg", "DetectFaces"))
                .thenReturn(Optional.of(mapper.readTree("""
                        {"FaceDetails":[
                          {"Confidence":99.5,"BoundingBox":{"Width":0.1,"Height":0.1,"Top":0.5,"Left":0.5}},
                          {"Confidence":99.9,"BoundingBox":{"Width":0.4,"Height":0.4,"Top":0.1,"Left":0.1}}
                        ]}
                        """)));
        service = new RekognitionCollectionService(storage("memory", Path.of("target/rekognition-unit")),
                mapper, resolver, mocks);
    }

    /**
     * The tags a collection was created with are what IAM reads by its ARN, as a copy; an ARN of another account,
     * Region or kind, or of a collection no longer held, has none.
     */
    @Test
    void storedTagsReadTheCollectionTheArnNames() {
        ObjectNode tagged = request();
        tagged.putObject("Tags").put("team", "blue");
        String arn = service.createCollection(tagged, REGION).path("CollectionArn").asString();

        Map<String, String> tags = service.storedTags(arn);
        assertEquals(Map.of("team", "blue"), tags);
        tags.put("team", "red");
        assertEquals(Map.of("team", "blue"), service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(arn.replace(ACCOUNT, "210987654321")));
        assertEquals(Map.of(), service.storedTags(arn.replace(REGION, "eu-west-1")));
        assertEquals(Map.of(), service.storedTags(arn.replace("arn:aws:", "arn:aws-cn:")));
        assertEquals(Map.of(), service.storedTags(arn.replace(":collection/", ":streamprocessor/")));
        assertEquals(Map.of(), service.storedTags("arn:aws:rekognition:us-east-1:" + ACCOUNT + ":collection/"));
        assertEquals(Map.of(), service.storedTags("tenant"));
        service.deleteCollection(request(), REGION);
        assertEquals(Map.of(), service.storedTags(arn));
    }

    @Test
    void collectionLifecycleAndRegionIsolation() {
        ObjectNode created = service.createCollection(request(), REGION);
        assertEquals("arn:aws:rekognition:us-east-1:" + ACCOUNT + ":collection/tenant", created.path("CollectionArn").asString());
        assertEquals(200, created.path("StatusCode").asInt());
        assertError("ResourceAlreadyExistsException", () -> service.createCollection(request(), REGION));
        ObjectNode described = service.describeCollection(request(), REGION);
        assertTrue(described.path("CreationTimestamp").asDouble() > 1_700_000_000);
        assertEquals(created.path("CollectionArn"), described.path("CollectionARN"));
        assertEquals(0, described.path("FaceCount").asInt());
        assertEquals(0, service.listCollections(mapper.createObjectNode(), "eu-west-1").path("CollectionIds").size());
        assertError("ResourceNotFoundException", () -> service.describeCollection(request(), "eu-west-1"));
        service.createCollection(request(), "eu-west-1");
        service.deleteCollection(request(), REGION);
        assertError("ResourceNotFoundException", () -> service.deleteCollection(request(), REGION));
        assertEquals(0, service.describeCollection(request(), "eu-west-1").path("FaceCount").asInt());
    }

    @Test
    void indexedRecordsAreStableAndSearchDoesNotMatchOtherPositions() {
        service.createCollection(request(), REGION);
        ObjectNode indexed = service.indexFaces(imageRequest().put("ExternalImageId", "first"), REGION, "photos/face.jpg");
        assertEquals(2, indexed.path("FaceRecords").size());
        assertEquals(0.4, indexed.at("/FaceRecords/0/Face/BoundingBox/Width").asDouble());
        String faceId = indexed.at("/FaceRecords/0/Face/FaceId").asString();
        ObjectNode repeated = service.indexFaces(imageRequest().put("ExternalImageId", "first"), REGION, "photos/face.jpg");
        assertEquals(indexed, repeated);
        service.indexFaces(imageRequest().put("ExternalImageId", "second"), REGION, "photos/face.jpg");
        assertEquals(4, service.describeCollection(request(), REGION).path("FaceCount").asInt());
        ObjectNode found = service.searchFaces(request().put("FaceId", faceId), REGION);
        assertEquals(1, found.path("FaceMatches").size());
        assertEquals("second", found.at("/FaceMatches/0/Face/ExternalImageId").asString());
        assertEquals(100.0, found.at("/FaceMatches/0/Similarity").asDouble());
        assertEquals(2, service.searchFacesByImage(imageRequest(), REGION, "photos/face.jpg").path("FaceMatches").size());
        ObjectNode deletes = request();
        String unknown = "00000000-0000-0000-0000-000000000000";
        deletes.putArray("FaceIds").add(faceId).add(unknown);
        ObjectNode deleted = service.deleteFaces(deletes, REGION);
        assertEquals(faceId, deleted.at("/DeletedFaces/0").asString());
        assertEquals(1, deleted.path("DeletedFaces").size());
        assertEquals(0, deleted.path("UnsuccessfulFaceDeletions").size());
        assertError("InvalidParameterException", () -> service.searchFaces(request().put("FaceId", faceId), REGION));
        service.deleteCollection(request(), REGION);
        service.createCollection(request(), REGION);
        assertEquals(0, service.listFaces(request(), REGION).path("Faces").size());
    }

    @Test
    void maxFacesReportsUnindexedFacesAndEmptyDetectionDoesNotInventFaces() {
        service.createCollection(request(), REGION);
        ObjectNode result = service.indexFaces(imageRequest().put("MaxFaces", 1), REGION, "photos/face.jpg");
        assertEquals(1, result.path("FaceRecords").size());
        assertEquals("EXCEEDS_MAX_FACES", result.at("/UnindexedFaces/0/Reasons/0").asString());
        ObjectNode empty = service.indexFaces(imageRequest(), REGION, null);
        assertEquals(0, empty.path("FaceRecords").size());
        assertError("InvalidParameterException", () -> service.searchFacesByImage(imageRequest(), REGION, null));
    }

    @Test
    void paginationIsCompleteScopedAndSupportsMaximumLengthNames() {
        for (int i = 0; i < 3; i++) {
            service.createCollection(request().put("CollectionId", "x".repeat(254) + i), REGION);
        }
        ObjectNode pageRequest = mapper.createObjectNode().put("MaxResults", 1);
        Set<String> ids = new HashSet<>();
        String token = null;
        do {
            if (token != null) {
                pageRequest.put("NextToken", token);
            }
            ObjectNode result = service.listCollections(pageRequest, REGION);
            assertEquals(result.path("CollectionIds").size(), result.path("FaceModelVersions").size());
            result.path("CollectionIds").forEach(id -> assertTrue(ids.add(id.asString())));
            token = result.path("NextToken").asString(null);
            if (token != null) {
                assertTrue(token.length() <= 255);
                String cursor = token;
                assertError("InvalidPaginationTokenException", () -> service.listCollections(
                        mapper.createObjectNode().put("NextToken", cursor), "eu-west-1"));
            }
        } while (token != null);
        assertEquals(3, ids.size());
        service.createCollection(request(), REGION);
        service.indexFaces(imageRequest(), REGION, "photos/face.jpg");
        ObjectNode first = service.listFaces(request().put("MaxResults", 1), REGION);
        ObjectNode second = service.listFaces(request().put("NextToken", first.path("NextToken").asString()), REGION);
        assertEquals(1, second.path("Faces").size());
        assertNotEquals(first.at("/Faces/0/FaceId"), second.at("/Faces/0/FaceId"));
        ObjectNode filtered = request();
        filtered.putArray("FaceIds").add(first.at("/Faces/0/FaceId").asString());
        assertEquals(1, service.listFaces(filtered, REGION).path("Faces").size());
        assertError("InvalidPaginationTokenException", () -> service.listFaces(
                filtered.put("NextToken", first.path("NextToken").asString()), REGION));
    }

    @Test
    void resetClearsCollections() {
        service.createCollection(request(), REGION);
        service.indexFaces(imageRequest(), REGION, "photos/face.jpg");
        service.clear();
        assertError("ResourceNotFoundException", () -> service.describeCollection(request(), REGION));
    }

    @Test
    void zeroSizedPagesPreserveTheCursorAndValidateTokens() {
        assertFalse(service.listCollections(request().put("MaxResults", 0), REGION).has("NextToken"));
        service.createCollection(request(), REGION);
        service.createCollection(request().put("CollectionId", "other"), REGION);
        ObjectNode empty = service.listCollections(request().put("MaxResults", 0), REGION);
        assertTrue(empty.path("CollectionIds").isEmpty());
        assertTrue(empty.hasNonNull("NextToken"));
        assertEquals(service.listCollections(request(), REGION).path("CollectionIds"),
                service.listCollections(request().put("NextToken", empty.path("NextToken").asString()), REGION)
                        .path("CollectionIds"));
        String token = service.listCollections(request().put("MaxResults", 1), REGION).path("NextToken").asString();
        ObjectNode paused = service.listCollections(request().put("MaxResults", 0).put("NextToken", token), REGION);
        assertEquals(token, paused.path("NextToken").asString());
        assertEquals(1, service.listCollections(request().put("NextToken", paused.path("NextToken").asString()), REGION)
                .path("CollectionIds").size());
        assertError("InvalidPaginationTokenException", () -> service.listCollections(
                request().put("MaxResults", 0).put("NextToken", "garbage"), REGION));
        assertError("InvalidPaginationTokenException", () -> service.listCollections(
                request().put("MaxResults", 0).put("NextToken", token), "eu-west-1"));

        assertFalse(service.listFaces(request().put("MaxResults", 0), REGION).has("NextToken"));
        service.indexFaces(imageRequest(), REGION, "photos/face.jpg");
        ObjectNode emptyFaces = service.listFaces(request().put("MaxResults", 0), REGION);
        assertTrue(emptyFaces.path("Faces").isEmpty());
        assertTrue(emptyFaces.hasNonNull("NextToken"));
        assertEquals(service.listFaces(request(), REGION).path("Faces"), service.listFaces(
                request().put("NextToken", emptyFaces.path("NextToken").asString()), REGION).path("Faces"));
        String faceToken = service.listFaces(request().put("MaxResults", 1), REGION).path("NextToken").asString();
        assertEquals(faceToken, service.listFaces(request().put("MaxResults", 0).put("NextToken", faceToken), REGION)
                .path("NextToken").asString());
        assertEquals(1, service.listFaces(request().put("NextToken", faceToken), REGION).path("Faces").size());
        assertError("InvalidPaginationTokenException", () -> service.listFaces(
                request().put("MaxResults", 0).put("NextToken", "garbage"), REGION));
        assertError("InvalidPaginationTokenException", () -> service.listFaces(
                request().put("CollectionId", "other").put("MaxResults", 0).put("NextToken", faceToken), REGION));
    }

    @Test
    void listsUseIdOrderAndResumeAfterDeletedIds() {
        List<String> expected = List.of("alpha", "bravo", "charlie", "delta", "echo", "foxtrot");
        for (String id : expected.reversed()) {
            service.createCollection(request().put("CollectionId", id), REGION);
        }
        List<String> actual = new ArrayList<>();
        service.listCollections(request(), REGION).path("CollectionIds").forEach(id -> actual.add(id.asString()));
        assertEquals(expected, actual);
        ObjectNode first = service.listCollections(request().put("MaxResults", 1), REGION);
        service.deleteCollection(request().put("CollectionId", "alpha"), REGION);
        service.createCollection(request().put("CollectionId", "aardvark"), REGION);
        assertEquals("bravo", service.listCollections(request().put("MaxResults", 1)
                .put("NextToken", first.path("NextToken").asString()), REGION).at("/CollectionIds/0").asString());

        service.createCollection(request(), REGION);
        for (int i = 0; i < 8; i++) {
            service.indexFaces(imageRequest().put("ExternalImageId", "photo-" + i), REGION, "photos/face.jpg");
        }
        List<String> faceIds = new ArrayList<>();
        String token = null;
        do {
            ObjectNode pageRequest = request().put("MaxResults", 1);
            if (token != null) {
                pageRequest.put("NextToken", token);
            }
            ObjectNode page = service.listFaces(pageRequest, REGION);
            faceIds.add(page.at("/Faces/0/FaceId").asString());
            token = page.path("NextToken").asString(null);
            ObjectNode deletion = request();
            deletion.putArray("FaceIds").add(faceIds.getLast());
            service.deleteFaces(deletion, REGION);
        } while (token != null);
        assertEquals(16, faceIds.size());
        assertEquals(faceIds.stream().sorted().toList(), faceIds);
    }

    @Test
    void faceWritesLeaveMetadataAndOtherCollectionsUntouched(@TempDir Path path) throws Exception {
        StorageFactory storage = storage("persistent", path);
        try {
            RekognitionCollectionService writer = new RekognitionCollectionService(storage, mapper, resolver, mocks);
            writer.createCollection(request(), REGION);
            writer.createCollection(request().put("CollectionId", "other"), REGION);
            writer.indexFaces(imageRequest().put("CollectionId", "other"), REGION, "photos/face.jpg");
            Map<Path, FileTime> untouched = markFiles(path);
            ObjectNode indexed = writer.indexFaces(imageRequest(), REGION, "photos/face.jpg");
            for (Map.Entry<Path, FileTime> file : untouched.entrySet()) {
                assertEquals(file.getValue(), Files.getLastModifiedTime(file.getKey()), file.getKey().toString());
            }
            assertTrue(Files.isDirectory(path.resolve("rekognition-faces")));
            assertFalse(mapper.readTree(path.resolve("rekognition-collections.json").toFile()).toString().contains("FaceId"));
            Map<Path, FileTime> unchanged = markFiles(path);
            assertEquals(indexed, writer.indexFaces(imageRequest(), REGION, "photos/face.jpg"));
            for (Map.Entry<Path, FileTime> file : unchanged.entrySet()) {
                assertEquals(file.getValue(), Files.getLastModifiedTime(file.getKey()), file.getKey().toString());
            }
            ObjectNode deletion = request();
            deletion.putArray("FaceIds").add(indexed.at("/FaceRecords/0/Face/FaceId").asString());
            writer.deleteFaces(deletion, REGION);
            for (Map.Entry<Path, FileTime> file : untouched.entrySet()) {
                assertEquals(file.getValue(), Files.getLastModifiedTime(file.getKey()), file.getKey().toString());
            }
            writer.deleteCollection(request(), REGION);
            writer.createCollection(request(), REGION);
            assertEquals(0, writer.listFaces(request(), REGION).path("Faces").size());
            assertEquals(2, writer.listFaces(request().put("CollectionId", "other"), REGION).path("Faces").size());
            writer.clear();
            writer.createCollection(request().put("CollectionId", "other"), REGION);
            assertEquals(0, writer.listFaces(request().put("CollectionId", "other"), REGION).path("Faces").size());
        } finally {
            storage.shutdownAll();
        }
    }

    private Map<Path, FileTime> markFiles(Path path) throws Exception {
        Map<Path, FileTime> result = new HashMap<>();
        try (Stream<Path> files = Files.walk(path)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Files.setLastModifiedTime(file, FileTime.fromMillis(1_000));
                result.put(file, Files.getLastModifiedTime(file));
            }
        }
        return result;
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void collectionAndFaceMetadataSurviveStorageRestart(String mode, @TempDir Path path) {
        StorageFactory storage = storage(mode, path);
        RekognitionCollectionService writer = new RekognitionCollectionService(storage, mapper, resolver, mocks);
        writer.createCollection(request(), REGION);
        ObjectNode indexed = writer.indexFaces(imageRequest(), REGION, "photos/face.jpg");
        String held = indexed.at("/FaceRecords/0/Face/FaceId").asString();
        writer.createUser(user("alice"), REGION);
        writer.createUser(user("bob"), REGION);
        writer.associateFaces(faces("alice", held), REGION);
        writer.deleteUser(user("bob"), REGION);
        storage.shutdownAll();
        StorageFactory restored = storage(mode, path);
        try {
            RekognitionCollectionService reader = new RekognitionCollectionService(restored, mapper, resolver, mocks);
            assertEquals(2, reader.describeCollection(request(), REGION).path("FaceCount").asInt());
            assertEquals("[{\"UserId\":\"alice\",\"UserStatus\":\"ACTIVE\"}]",
                    reader.listUsers(request(), REGION).path("Users").toString());
            assertEquals(held, reader.listFaces(user("alice"), REGION).at("/Faces/0/FaceId").asString());
            String faceId = indexed.at("/FaceRecords/0/Face/FaceId").asString();
            assertEquals(faceId, reader.searchFaces(request().put("FaceId", faceId), REGION).path("SearchedFaceId").asString());
            assertEquals(1, reader.searchFacesByImage(imageRequest(), REGION, "photos/face.jpg").path("FaceMatches").size());
        } finally {
            restored.shutdownAll();
        }
    }

    @Test
    void aMissingCollectionIsNamedAsEachOperationNamesIt() {
        for (Runnable call : List.<Runnable>of(() -> service.describeCollection(request(), REGION),
                () -> service.deleteCollection(request(), REGION))) {
            assertRefused("ResourceNotFoundException", "Collection:tenant not found!", call);
        }
        for (Runnable call : List.<Runnable>of(() -> service.listFaces(request(), REGION),
                () -> service.deleteFaces(faces(null, UNKNOWN_FACE), REGION),
                () -> service.createUser(user("alice"), REGION), () -> service.listUsers(request(), REGION))) {
            assertRefused("ResourceNotFoundException", "The collection id: tenant does not exist", call);
        }
    }

    @Test
    void aUserTokenRepeatsItsAnswerUntilTheUserIsCreatedOrDeletedAnew() {
        service.createCollection(request(), REGION);
        service.createUser(user("alice").put("ClientRequestToken", "one"), REGION);
        service.createUser(user("alice").put("ClientRequestToken", "one"), REGION);
        assertRefused("IdempotentParameterMismatchException", "Service Unavailable",
                () -> service.createUser(user("bob").put("ClientRequestToken", "one"), REGION));
        assertError("ConflictException", () -> service.createUser(user("alice"), REGION));
        assertEquals(1, service.listUsers(request(), REGION).path("Users").size());

        service.deleteUser(user("alice").put("ClientRequestToken", "two"), REGION);
        service.deleteUser(user("alice").put("ClientRequestToken", "two"), REGION);
        assertRefused("InvalidParameterException", "Request has invalid parameters",
                () -> service.deleteUser(user("alice"), REGION));
        service.createUser(user("alice").put("ClientRequestToken", "one"), REGION);
        assertEquals(1, service.describeCollection(request(), REGION).path("UserCount").asInt());

        service.deleteCollection(request(), REGION);
        service.createCollection(request(), REGION);
        service.createUser(user("bob").put("ClientRequestToken", "one"), REGION);
        assertEquals("bob", service.listUsers(request(), REGION).at("/Users/0/UserId").asString());
    }

    @Test
    void eachFaceIsAnsweredByWhoHoldsIt() {
        service.createCollection(request(), REGION);
        ObjectNode indexed = service.indexFaces(imageRequest(), REGION, "photos/face.jpg");
        String first = indexed.at("/FaceRecords/0/Face/FaceId").asString();
        String second = indexed.at("/FaceRecords/1/Face/FaceId").asString();
        service.createUser(user("alice"), REGION);
        service.createUser(user("bob"), REGION);

        ObjectNode unknown = service.associateFaces(faces("alice", UNKNOWN_FACE), REGION);
        assertEquals("[]", unknown.path("AssociatedFaces").toString());
        assertEquals("[{\"FaceId\":\"" + UNKNOWN_FACE + "\",\"Reasons\":[\"FACE_NOT_FOUND\"]}]",
                unknown.path("UnsuccessfulFaceAssociations").toString());
        assertEquals("CREATED", unknown.path("UserStatus").asString());

        ObjectNode request = faces("alice", first).put("ClientRequestToken", "token");
        ObjectNode associated = service.associateFaces(request, REGION);
        assertEquals("[{\"FaceId\":\"" + first + "\"}]", associated.path("AssociatedFaces").toString());
        assertEquals("ACTIVE", associated.path("UserStatus").asString());
        assertEquals(associated, service.associateFaces(request, REGION));
        ObjectNode again = service.associateFaces(faces("alice", first), REGION);
        assertEquals(0, again.path("AssociatedFaces").size() + again.path("UnsuccessfulFaceAssociations").size());

        String held = "[{\"FaceId\":\"" + first
                + "\",\"UserId\":\"alice\",\"Reasons\":[\"ASSOCIATED_TO_A_DIFFERENT_USER\"]}]";
        ObjectNode other = service.associateFaces(faces("bob", first, second), REGION);
        assertEquals("[{\"FaceId\":\"" + second + "\"}]", other.path("AssociatedFaces").toString());
        assertEquals(held, other.path("UnsuccessfulFaceAssociations").toString());
        ObjectNode freed = service.disassociateFaces(faces("bob", first, second, UNKNOWN_FACE), REGION);
        assertEquals("[{\"FaceId\":\"" + second + "\"}]", freed.path("DisassociatedFaces").toString());
        assertEquals(2, freed.path("UnsuccessfulFaceDisassociations").size());
        assertEquals("ACTIVE", freed.path("UserStatus").asString());
        assertEquals(0, service.disassociateFaces(faces("bob", second), REGION)
                .path("UnsuccessfulFaceDisassociations").size());

        ObjectNode deleted = service.deleteFaces(faces(null, first, second), REGION);
        assertEquals("[\"" + second + "\"]", deleted.path("DeletedFaces").toString());
        assertEquals("[{\"FaceId\":\"" + first
                        + "\",\"UserId\":\"alice\",\"Reasons\":[\"ASSOCIATED_TO_AN_EXISTING_USER\"]}]",
                deleted.path("UnsuccessfulFaceDeletions").toString());
        service.deleteUser(user("alice"), REGION);
        assertFalse(service.listFaces(request(), REGION).at("/Faces/0").has("UserId"));
        assertEquals(1, service.deleteFaces(faces(null, first), REGION).path("DeletedFaces").size());
        assertError("ResourceNotFoundException", () -> service.associateFaces(faces("alice", first), REGION));
        assertError("ResourceNotFoundException", () -> service.disassociateFaces(faces("alice", first), REGION));
    }

    @Test
    void aUserHoldsAHundredFacesAndARefusedRequestAddsNone() {
        service.createCollection(request(), REGION);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            service.indexFaces(imageRequest().put("ExternalImageId", "photo-" + i), REGION, "photos/face.jpg")
                    .path("FaceRecords").forEach(record -> ids.add(record.at("/Face/FaceId").asString()));
        }
        service.createUser(user("alice"), REGION);
        service.associateFaces(faces("alice", ids.subList(0, 99).toArray(String[]::new)), REGION);

        assertError("ServiceQuotaExceededException",
                () -> service.associateFaces(faces("alice", ids.get(99), ids.get(100)), REGION));
        assertEquals(99, service.listFaces(user("alice"), REGION).path("Faces").size());
        assertEquals(1, service.associateFaces(faces("alice", ids.get(99)), REGION).path("AssociatedFaces").size());
    }

    @Test
    void usersAreListedByPageInTheirOwnCollection() {
        service.createCollection(request(), REGION);
        service.createCollection(request().put("CollectionId", "other"), REGION);
        for (String id : List.of("carol", "alice", "bob")) {
            service.createUser(user(id), REGION);
        }
        ObjectNode first = service.listUsers(request().put("MaxResults", 2), REGION);
        assertEquals("alice", first.at("/Users/0/UserId").asString());
        assertEquals("bob", first.at("/Users/1/UserId").asString());
        String token = first.path("NextToken").asString();
        ObjectNode second = service.listUsers(request().put("NextToken", token), REGION);
        assertEquals("carol", second.at("/Users/0/UserId").asString());
        assertFalse(second.has("NextToken"));
        assertRefused("InvalidPaginationTokenException", "Invalid pagination token", () -> service.listUsers(
                request().put("CollectionId", "other").put("NextToken", token), REGION));
    }

    @Test
    void tagsAreAddedAndRemovedByTheCollectionsArn() {
        ObjectNode tagged = request();
        tagged.putObject("Tags").put("team", "blue");
        String arn = service.createCollection(tagged, REGION).path("CollectionArn").asString();

        ObjectNode added = mapper.createObjectNode().put("ResourceArn", arn);
        added.putObject("Tags").put("env", "test").put("team", "red");
        service.tagResource(added, REGION);
        ObjectNode removed = mapper.createObjectNode().put("ResourceArn", arn);
        removed.putArray("TagKeys").add("env");
        assertEquals("{\"env\":\"test\",\"team\":\"red\"}",
                service.listTagsForResource(removed, REGION).path("Tags").toString());
        service.untagResource(removed, REGION);
        assertEquals(Map.of("team", "red"), service.storedTags(arn));

        for (String missing : List.of(arn + "-2", arn.replace(ACCOUNT, "210987654321"),
                arn.replace(REGION, "eu-west-1"), arn.replace("collection/", "streamprocessor/"))) {
            assertError("ResourceNotFoundException", () -> service.tagResource(
                    added.deepCopy().put("ResourceArn", missing), REGION));
        }
        assertError("InvalidParameterException", () -> service.listTagsForResource(
                mapper.createObjectNode().put("ResourceArn", "arn:aws:sqs:us-east-1:123456789012:queue"), REGION));
        assertEquals(Map.of("team", "red"), service.storedTags(arn));
    }

    @Test
    void aCollectionTakesNoMoreTagsThanAListingHolds() {
        String arn = service.createCollection(request(), REGION).path("CollectionArn").asString();
        ObjectNode most = mapper.createObjectNode().put("ResourceArn", arn);
        ObjectNode tags = most.putObject("Tags");
        for (int i = 0; i < 200; i++) {
            tags.put("key-" + i, "value");
        }
        service.tagResource(most, REGION);
        ObjectNode more = mapper.createObjectNode().put("ResourceArn", arn);
        more.putObject("Tags").put("key-0", "changed").put("one-more", "value");

        assertError("ServiceQuotaExceededException", () -> service.tagResource(more, REGION));

        assertEquals(200, service.storedTags(arn).size());
        assertEquals("value", service.storedTags(arn).get("key-0"));
    }

    private ObjectNode user(String id) {
        return request().put("UserId", id);
    }

    private ObjectNode faces(String user, String... ids) {
        ObjectNode request = user == null ? request() : user(user);
        ArrayNode faces = request.putArray("FaceIds");
        List.of(ids).forEach(faces::add);
        return request;
    }

    private static void assertRefused(String code, String message, Runnable action) {
        AwsException error = assertThrows(AwsException.class, action::run);
        assertEquals(code, error.getErrorCode());
        assertEquals(message, error.getMessage());
    }

    private StorageFactory storage(String mode, Path path) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(path.toString());
        when(config.storage().wal().compactionIntervalMs()).thenReturn(60_000L);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode("rekognition")).thenReturn(mode);
        when(access.storageFlushInterval("rekognition")).thenReturn(60_000L);
        return new StorageFactory(config, access);
    }

    private ObjectNode request() {
        return mapper.createObjectNode().put("CollectionId", "tenant");
    }

    private ObjectNode imageRequest() {
        ObjectNode request = request();
        request.putObject("Image").putObject("S3Object").put("Bucket", "photos").put("Name", "face.jpg");
        return request;
    }

    private static void assertError(String code, Runnable action) {
        assertEquals(code, assertThrows(AwsException.class, action::run).getErrorCode());
    }
}
