package io.floci.aws.services.rekognition;

import io.floci.aws.core.common.AiMockConfigLoader;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.rekognition.model.CollectionUser;
import io.floci.aws.services.rekognition.model.FaceCollection;
import io.floci.aws.services.rekognition.model.FaceCollection.IndexedFace;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;

/** Collection metadata is real state; face detection and matching use deterministic mock data. */
@ApplicationScoped
public class RekognitionCollectionService implements Resettable {

    private static final String COLLECTION_PREFIX = "collection/";
    static final String MODEL_VERSION = "7.0";
    private static final String INVALID_PARAMETERS = "Request has invalid parameters";
    private static final int MAX_LISTED = 1000;
    private static final int MAX_USERS_LISTED = 500;
    private static final int MAX_FACES_PER_USER = 100;
    /** The most ListTagsForResource can answer, by its model. */
    private static final int MAX_TAGS = 200;
    private final StorageBackend<String, FaceCollection> collections;
    private final AccountAwareStorageBackend<Map<String, IndexedFace>> indexedFaces;
    private final AccountAwareStorageBackend<Map<String, CollectionUser>> users;
    private final IdempotentUserRequests userRequests = new IdempotentUserRequests();
    private final SignedMarkers markers = new SignedMarkers(255);
    private final ObjectMapper mapper;
    private final RegionResolver regionResolver;
    private final AiMockConfigLoader mocks;

    @Inject
    public RekognitionCollectionService(StorageFactory storageFactory, ObjectMapper mapper,
                                        RegionResolver regionResolver, AiMockConfigLoader mocks) {
        this.collections = storageFactory.create("rekognition", "rekognition-collections.json", new TypeReference<>() {});
        this.indexedFaces = storageFactory.createPartitioned("rekognition", "rekognition-faces.json",
                new TypeReference<Map<String, Map<String, IndexedFace>>>() {}, IndexedFace.class, 32);
        this.users = storageFactory.createPartitioned("rekognition", "rekognition-users.json",
                new TypeReference<Map<String, Map<String, CollectionUser>>>() {}, CollectionUser.class, 32);
        this.mapper = mapper;
        this.regionResolver = regionResolver;
        this.mocks = mocks;
    }

    public synchronized ObjectNode createCollection(JsonNode request, String region) {
        String id = JsonNodes.asText(request.path("CollectionId"));
        Map<String, String> tags = tags(request);
        String key = key(region, id);
        if (collections.get(key).isPresent()) {
            throw new AwsException("ResourceAlreadyExistsException", "Collection already exists: " + id, 400);
        }
        Instant now = Instant.now();
        FaceCollection collection = new FaceCollection(id,
                regionResolver.buildArn("rekognition", region, "collection/" + id), MODEL_VERSION,
                now.getEpochSecond() + now.getNano() / 1_000_000_000.0, tags);
        collections.put(key, collection);
        return mapper.createObjectNode().put("StatusCode", 200).put("CollectionArn", collection.arn())
                .put("FaceModelVersion", collection.modelVersion());
    }

    /**
     * The tags of the caller's collection the ARN names, in the ARN's Region; none for an ARN of another account,
     * partition or kind, or naming no collection this service holds. Read in place, no legacy entry moved.
     */
    public synchronized Map<String, String> storedTags(String arn) {
        return named(arn).map(FaceCollection::tags).<Map<String, String>>map(LinkedHashMap::new).orElse(Map.of());
    }

    /** The caller's collection whose own ARN is {@code arn}. */
    private Optional<FaceCollection> named(String arn) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException expected) {
            // Not an ARN: it names no Rekognition collection.
            return Optional.empty();
        }
        String account = regionResolver.getAccountId();
        String resource = parsed.resource();
        if (!"rekognition".equals(parsed.service()) || !account.equals(parsed.accountId())
                || parsed.region().isBlank() || !resource.startsWith(COLLECTION_PREFIX)
                || resource.length() == COLLECTION_PREFIX.length()) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(collections, account,
                        key(parsed.region(), resource.substring(COLLECTION_PREFIX.length())))
                .filter(collection -> arn.equals(collection.arn()));
    }

    public synchronized ObjectNode tagResource(JsonNode request, String region) {
        FaceCollection collection = requireTagged(request, region);
        Map<String, String> tags = new HashMap<>(collection.tags());
        tags.putAll(tags(request));
        if (tags.size() > MAX_TAGS) {
            throw new AwsException("ServiceQuotaExceededException",
                    "A collection can have at most " + MAX_TAGS + " tags.", 400);
        }
        collections.put(key(region, collection.id()), collection.withTags(Map.copyOf(tags)));
        return mapper.createObjectNode();
    }

    public synchronized ObjectNode untagResource(JsonNode request, String region) {
        FaceCollection collection = requireTagged(request, region);
        Map<String, String> tags = new HashMap<>(collection.tags());
        JsonNodes.asTexts(request.path("TagKeys")).forEach(tags::remove);
        collections.put(key(region, collection.id()), collection.withTags(Map.copyOf(tags)));
        return mapper.createObjectNode();
    }

    public synchronized ObjectNode listTagsForResource(JsonNode request, String region) {
        ObjectNode result = mapper.createObjectNode();
        ObjectNode tags = result.putObject("Tags");
        new TreeMap<>(requireTagged(request, region).tags()).forEach(tags::put);
        return result;
    }

    private FaceCollection requireTagged(JsonNode request, String region) {
        String arn = JsonNodes.asText(request.path("ResourceArn"));
        if (!AwsArnUtils.isArnFor(arn, "rekognition")) {
            throw invalid(INVALID_PARAMETERS);
        }
        return named(arn).filter(collection -> region.equals(AwsArnUtils.parse(arn).region())).orElseThrow(() ->
                new AwsException("ResourceNotFoundException", "Resource not found: " + arn, 400));
    }

    public synchronized ObjectNode describeCollection(JsonNode request, String region) {
        FaceCollection collection = requireNamedCollection(request, region);
        return mapper.createObjectNode().put("CollectionARN", collection.arn())
                .put("CreationTimestamp", collection.creationTimestamp())
                .put("FaceCount", faces(region, collection).size()).put("UserCount", users(region, collection).size())
                .put("FaceModelVersion", collection.modelVersion());
    }

    public synchronized ObjectNode deleteCollection(JsonNode request, String region) {
        FaceCollection collection = requireNamedCollection(request, region);
        indexedFaces.delete(key(region, collection.id()));
        users.delete(key(region, collection.id()));
        userRequests.forgetCollection(collection.arn());
        collections.delete(key(region, collection.id()));
        return mapper.createObjectNode().put("StatusCode", 200);
    }

    public synchronized ObjectNode listCollections(JsonNode request, String region) {
        List<FaceCollection> all = collections.scan(key -> key.startsWith(region + ":"));
        PaginatedResult<FaceCollection> page = page(all, FaceCollection::id, request, MAX_LISTED,
                "collections:" + regionResolver.getAccountId() + ":" + region);
        ObjectNode result = mapper.createObjectNode();
        ArrayNode ids = result.putArray("CollectionIds");
        ArrayNode versions = result.putArray("FaceModelVersions");
        page.items().forEach(collection -> {
            ids.add(collection.id());
            versions.add(collection.modelVersion());
        });
        putToken(result, page.nextToken());
        return result;
    }

    public synchronized ObjectNode indexFaces(JsonNode request, String region, String mockKey) {
        FaceCollection collection = requireCollection(request, region);
        String externalId = JsonNodes.asText(request.path("ExternalImageId"), null);
        int maxFaces = JsonNodes.asInt(request.path("MaxFaces"), 100);
        String imageKey = imageKey(request.get("Image"));
        List<ObjectNode> details = faceDetails(mockKey);
        details.sort(Comparator.comparingDouble(RekognitionCollectionService::area).reversed());
        String collectionKey = key(region, collection.id());
        Map<String, IndexedFace> faces = new HashMap<>(faces(region, collection));
        Map<FaceIdentity, IndexedFace> existing = new HashMap<>();
        faces.values().forEach(face -> existing.put(new FaceIdentity(face.imageKey(), face.position(),
                JsonNodes.asText(face.face().path("ExternalImageId"), null)), face));
        String imageId = faces.values().stream().filter(face -> face.imageKey().equals(imageKey))
                .map(face -> JsonNodes.asText(face.face().path("ImageId"))).findFirst().orElseGet(() -> UUID.randomUUID().toString());
        Map<String, IndexedFace> additions = new HashMap<>();
        ObjectNode result = mapper.createObjectNode().put("FaceModelVersion", collection.modelVersion());
        ArrayNode records = result.putArray("FaceRecords");
        ArrayNode unindexed = result.putArray("UnindexedFaces");
        for (int i = 0; i < details.size(); i++) {
            ObjectNode detail = details.get(i);
            if (i >= Math.min(maxFaces, 100)) {
                ObjectNode rejected = unindexed.addObject();
                rejected.set("FaceDetail", detail.deepCopy());
                rejected.putArray("Reasons").add("EXCEEDS_MAX_FACES");
                continue;
            }
            String position = position(detail);
            FaceIdentity identity = new FaceIdentity(imageKey, position, externalId);
            IndexedFace indexed = existing.get(identity);
            if (indexed == null) {
                ObjectNode face = mapper.createObjectNode().put("FaceId", UUID.randomUUID().toString())
                        .put("ImageId", imageId).put("Confidence", JsonNodes.asDouble(detail.path("Confidence"), 99.0))
                        .put("IndexFacesModelVersion", collection.modelVersion());
                face.set("BoundingBox", detail.path("BoundingBox").deepCopy());
                if (externalId != null) {
                    face.put("ExternalImageId", externalId);
                }
                indexed = new IndexedFace(imageKey, position, face, detail.deepCopy());
                String id = JsonNodes.asText(face.path("FaceId"));
                faces.put(id, indexed);
                additions.put(id, indexed);
                existing.put(identity, indexed);
            }
            ObjectNode record = records.addObject();
            record.set("Face", indexed.face().deepCopy());
            record.set("FaceDetail", indexed.detail().deepCopy());
        }
        putEntries(indexedFaces, collectionKey, faces, additions);
        return result;
    }

    public synchronized ObjectNode listFaces(JsonNode request, String region) {
        FaceCollection collection = requireCollection(request, region);
        List<String> ids = faceIds(request);
        String userId = JsonNodes.asText(request.path("UserId"), null);
        List<IndexedFace> faces = faces(region, collection).values().stream()
                .filter(face -> ids == null || ids.contains(JsonNodes.asText(face.face().path("FaceId"))))
                .filter(face -> userId == null || userId.equals(userOf(face))).toList();
        PaginatedResult<IndexedFace> page = page(faces, face -> JsonNodes.asText(face.face().path("FaceId")), request,
                MAX_LISTED, "faces:" + collection.arn() + ":" + Digests.sha256Hex(String.valueOf(ids) + ":" + userId));
        ObjectNode result = mapper.createObjectNode().put("FaceModelVersion", collection.modelVersion());
        ArrayNode entries = result.putArray("Faces");
        page.items().forEach(face -> entries.add(face.face().deepCopy()));
        putToken(result, page.nextToken());
        return result;
    }

    public synchronized ObjectNode deleteFaces(JsonNode request, String region) {
        FaceCollection collection = requireCollection(request, region);
        List<String> ids = faceIds(request);
        ObjectNode result = mapper.createObjectNode();
        ArrayNode deleted = result.putArray("DeletedFaces");
        ArrayNode unsuccessful = result.putArray("UnsuccessfulFaceDeletions");
        Map<String, IndexedFace> faces = faces(region, collection);
        Set<String> removed = new LinkedHashSet<>();
        for (String id : new LinkedHashSet<>(ids)) {
            IndexedFace face = faces.get(id);
            if (face == null) {
                // AWS leaves an unknown face out of both lists.
                continue;
            }
            String userId = userOf(face);
            if (userId == null) {
                removed.add(id);
                deleted.add(id);
            } else {
                unsuccessful.addObject().put("FaceId", id).put("UserId", userId)
                        .putArray("Reasons").add("ASSOCIATED_TO_AN_EXISTING_USER");
            }
        }
        removeEntries(indexedFaces, key(region, collection.id()), faces, removed);
        return result;
    }

    public synchronized ObjectNode createUser(JsonNode request, String region) {
        FaceCollection collection = requireCollection(request, region);
        ObjectNode repeated = userRequests.repeated(collection.arn(), "CreateUser", request);
        if (repeated != null) {
            return repeated;
        }
        String id = JsonNodes.asText(request.path("UserId"));
        Map<String, CollectionUser> held = users(region, collection);
        if (held.containsKey(id)) {
            throw new AwsException("ConflictException", "A User with the same Id already exists within the collection.",
                    400);
        }
        putEntries(users, key(region, collection.id()), held,
                Map.of(id, new CollectionUser(id, CollectionUser.CREATED)));
        userRequests.forgetUser(collection.arn(), id);
        return userRequests.remember(collection.arn(), "CreateUser", request, mapper.createObjectNode());
    }

    /** Deletes a user, once its faces are free again. */
    public synchronized ObjectNode deleteUser(JsonNode request, String region) {
        FaceCollection collection = requireCollection(request, region);
        ObjectNode repeated = userRequests.repeated(collection.arn(), "DeleteUser", request);
        if (repeated != null) {
            return repeated;
        }
        String id = JsonNodes.asText(request.path("UserId"));
        Map<String, CollectionUser> held = users(region, collection);
        if (!held.containsKey(id)) {
            // What AWS answers, although its reference has ResourceNotFoundException here.
            throw invalid(INVALID_PARAMETERS);
        }
        Map<String, IndexedFace> faces = faces(region, collection);
        Map<String, IndexedFace> freed = new HashMap<>();
        faces.forEach((faceId, face) -> {
            if (id.equals(userOf(face))) {
                freed.put(faceId, withUser(face, null));
            }
        });
        putEntries(indexedFaces, key(region, collection.id()), faces, freed);
        removeEntries(users, key(region, collection.id()), held, Set.of(id));
        userRequests.forgetUser(collection.arn(), id);
        return userRequests.remember(collection.arn(), "DeleteUser", request, mapper.createObjectNode());
    }

    public synchronized ObjectNode listUsers(JsonNode request, String region) {
        FaceCollection collection = requireCollection(request, region);
        PaginatedResult<CollectionUser> page = page(List.copyOf(users(region, collection).values()),
                CollectionUser::id, request, MAX_USERS_LISTED, "users:" + collection.arn());
        ObjectNode result = mapper.createObjectNode();
        ArrayNode entries = result.putArray("Users");
        page.items().forEach(user -> entries.addObject().put("UserId", user.id()).put("UserStatus", user.status()));
        putToken(result, page.nextToken());
        return result;
    }

    /**
     * Associates faces with a user. A face of this user is passed over, and one of another user or not in the
     * collection is reported. Faces are not compared, so any face meets {@code UserMatchThreshold}.
     */
    public synchronized ObjectNode associateFaces(JsonNode request, String region) {
        FaceCollection collection = requireCollection(request, region);
        ObjectNode repeated = userRequests.repeated(collection.arn(), "AssociateFaces", request);
        if (repeated != null) {
            return repeated;
        }
        CollectionUser user = requireUser(request, region, collection);
        Map<String, IndexedFace> faces = faces(region, collection);
        ObjectNode result = mapper.createObjectNode();
        ArrayNode associated = result.putArray("AssociatedFaces");
        ArrayNode unsuccessful = result.putArray("UnsuccessfulFaceAssociations");
        Map<String, IndexedFace> changed = new HashMap<>();
        for (String id : new LinkedHashSet<>(faceIds(request))) {
            IndexedFace face = faces.get(id);
            String holder = face == null ? null : userOf(face);
            if (face == null || holder != null && !holder.equals(user.id())) {
                addUnsuccessful(unsuccessful, id, holder);
            } else if (holder == null) {
                changed.put(id, withUser(face, user.id()));
                associated.addObject().put("FaceId", id);
            }
        }
        long held = faces.values().stream().filter(face -> user.id().equals(userOf(face))).count();
        if (!changed.isEmpty() && held + changed.size() > MAX_FACES_PER_USER) {
            throw new AwsException("ServiceQuotaExceededException", "A user can have at most " + MAX_FACES_PER_USER
                    + " associated faces.", 400);
        }
        CollectionUser updated = changed.isEmpty() ? user : new CollectionUser(user.id(), CollectionUser.ACTIVE);
        String collectionKey = key(region, collection.id());
        putEntries(indexedFaces, collectionKey, faces, changed);
        if (!updated.equals(user)) {
            putEntries(users, collectionKey, users(region, collection), Map.of(user.id(), updated));
        }
        result.put("UserStatus", updated.status());
        return userRequests.remember(collection.arn(), "AssociateFaces", request, result);
    }

    /** Frees faces of a user. A face of no user is passed over, and one of another user or unknown is reported. */
    public synchronized ObjectNode disassociateFaces(JsonNode request, String region) {
        FaceCollection collection = requireCollection(request, region);
        ObjectNode repeated = userRequests.repeated(collection.arn(), "DisassociateFaces", request);
        if (repeated != null) {
            return repeated;
        }
        CollectionUser user = requireUser(request, region, collection);
        Map<String, IndexedFace> faces = faces(region, collection);
        ObjectNode result = mapper.createObjectNode();
        ArrayNode disassociated = result.putArray("DisassociatedFaces");
        ArrayNode unsuccessful = result.putArray("UnsuccessfulFaceDisassociations");
        Map<String, IndexedFace> changed = new HashMap<>();
        for (String id : new LinkedHashSet<>(faceIds(request))) {
            IndexedFace face = faces.get(id);
            String holder = face == null ? null : userOf(face);
            if (user.id().equals(holder)) {
                changed.put(id, withUser(face, null));
                disassociated.addObject().put("FaceId", id);
            } else if (face == null || holder != null) {
                addUnsuccessful(unsuccessful, id, holder);
            }
        }
        putEntries(indexedFaces, key(region, collection.id()), faces, changed);
        result.put("UserStatus", user.status());
        return userRequests.remember(collection.arn(), "DisassociateFaces", request, result);
    }

    /** Reports a face that is of another user, {@code holder}, or in no collection when that is null. */
    private static void addUnsuccessful(ArrayNode unsuccessful, String faceId, String holder) {
        ObjectNode entry = unsuccessful.addObject().put("FaceId", faceId);
        if (holder != null) {
            entry.put("UserId", holder);
        }
        entry.putArray("Reasons").add(holder == null ? "FACE_NOT_FOUND" : "ASSOCIATED_TO_A_DIFFERENT_USER");
    }

    private static String userOf(IndexedFace face) {
        return JsonNodes.asText(face.face().path("UserId"), null);
    }

    private static IndexedFace withUser(IndexedFace face, String userId) {
        ObjectNode next = face.face().deepCopy();
        if (userId == null) {
            next.remove("UserId");
        } else {
            next.put("UserId", userId);
        }
        return new IndexedFace(face.imageKey(), face.position(), next, face.detail());
    }

    /** Writes the changed entries of a collection's map, alone where the backend can. */
    private static <E> void putEntries(AccountAwareStorageBackend<Map<String, E>> store, String collectionKey,
                                       Map<String, E> held, Map<String, E> changed) {
        if (store.writesEntries()) {
            changed.forEach((id, entry) -> store.putEntry(collectionKey, id, entry));
        } else if (!changed.isEmpty()) {
            Map<String, E> next = new HashMap<>(held);
            next.putAll(changed);
            store.put(collectionKey, Map.copyOf(next));
        }
    }

    private static <E> void removeEntries(AccountAwareStorageBackend<Map<String, E>> store, String collectionKey,
                                          Map<String, E> held, Set<String> removed) {
        if (store.writesEntries()) {
            removed.forEach(id -> store.removeEntry(collectionKey, id));
        } else if (!removed.isEmpty()) {
            Map<String, E> next = new HashMap<>(held);
            next.keySet().removeAll(removed);
            store.put(collectionKey, Map.copyOf(next));
        }
    }

    public synchronized ObjectNode searchFaces(JsonNode request, String region) {
        FaceCollection collection = requireCollection(request, region);
        String id = JsonNodes.asText(request.path("FaceId"));
        Map<String, IndexedFace> faces = faces(region, collection);
        IndexedFace source = faces.get(id);
        if (source == null) {
            throw invalid("faceId was not found in the collection.");
        }
        ObjectNode result = matches(collection, faces, source.imageKey(), source.position(), id, request);
        return result.put("SearchedFaceId", id);
    }

    public synchronized ObjectNode searchFacesByImage(JsonNode request, String region, String mockKey) {
        FaceCollection collection = requireCollection(request, region);
        ObjectNode detail = faceDetails(mockKey).stream().max(Comparator.comparingDouble(RekognitionCollectionService::area))
                .orElseThrow(() -> invalid("There are no faces in the image. Should be at least 1."));
        ObjectNode result = matches(collection, faces(region, collection), imageKey(request.get("Image")),
                position(detail), null, request);
        result.set("SearchedFaceBoundingBox", detail.path("BoundingBox").deepCopy());
        return result.put("SearchedFaceConfidence", JsonNodes.asDouble(detail.path("Confidence"), 99.0));
    }

    private ObjectNode matches(FaceCollection collection, Map<String, IndexedFace> faces, String imageKey,
                               String position, String excludedId, JsonNode request) {
        int limit = JsonNodes.asInt(request.path("MaxFaces"), 4096);
        ObjectNode result = mapper.createObjectNode().put("FaceModelVersion", collection.modelVersion());
        ArrayNode matches = result.putArray("FaceMatches");
        faces.values().stream().filter(face -> face.imageKey().equals(imageKey) && face.position().equals(position))
                .filter(face -> !JsonNodes.asText(face.face().path("FaceId")).equals(excludedId))
                .sorted(Comparator.comparing(face -> JsonNodes.asText(face.face().path("FaceId")))).limit(limit)
                .forEach(face -> {
                    ObjectNode match = matches.addObject().put("Similarity", 100.0);
                    match.set("Face", face.face().deepCopy());
                });
        return result;
    }

    private List<ObjectNode> faceDetails(String mockKey) {
        JsonNode details = mocks.lookup("rekognition", mockKey, "DetectFaces")
                .map(response -> response.path("FaceDetails")).orElse(mapper.createArrayNode());
        List<ObjectNode> result = new ArrayList<>();
        for (JsonNode detail : details) {
            if (detail instanceof ObjectNode object && object.path("BoundingBox").isObject()) {
                result.add(object.deepCopy());
            }
        }
        return result;
    }

    private static double area(JsonNode detail) {
        return JsonNodes.asDouble(detail.path("BoundingBox").path("Width"), 0.0) * JsonNodes.asDouble(detail.path("BoundingBox").path("Height"), 0.0);
    }

    private static String position(JsonNode detail) {
        JsonNode box = detail.path("BoundingBox");
        return JsonNodes.asDouble(box.path("Left"), 0.0) + ":" + JsonNodes.asDouble(box.path("Top"), 0.0) + ":"
                + JsonNodes.asDouble(box.path("Width"), 0.0) + ":" + JsonNodes.asDouble(box.path("Height"), 0.0);
    }

    private static String imageKey(JsonNode image) {
        if (image.hasNonNull("Bytes")) {
            return Digests.sha256Hex(Base64.getEncoder().encodeToString(Base64.getDecoder().decode(JsonNodes.asText(image.get("Bytes")))));
        }
        JsonNode s3 = image.path("S3Object");
        return Digests.sha256Hex(JsonNodes.asText(s3.path("Bucket")) + "\n" + JsonNodes.asText(s3.path("Name")) + "\n" + JsonNodes.asText(s3.path("Version")));
    }

    private <T> PaginatedResult<T> page(List<T> all, Function<T, String> cursor, JsonNode request, int defaultLimit,
                                        String scope) {
        int limit = JsonNodes.asInt(request.path("MaxResults"), defaultLimit);
        String token = JsonNodes.asText(request.path("NextToken"), null);
        PaginatedResult<T> page = Pagination.slice(all, cursor, Math.max(1, limit), token, markers, scope,
                ignored -> new AwsException("InvalidPaginationTokenException", "Invalid pagination token", 400));
        if (limit == 0) {
            String continuation = page.items().isEmpty() ? null : token == null ? markers.issue(scope, "") : token;
            return new PaginatedResult<>(List.of(), continuation);
        }
        return page;
    }

    private static void putToken(ObjectNode result, String token) {
        if (token != null) {
            result.put("NextToken", token);
        }
    }

    /** The collection a request about its faces or users names. */
    private FaceCollection requireCollection(JsonNode request, String region) {
        return requireCollection(request, region, "The collection id: %s does not exist");
    }

    /** The collection a request about the collection itself names, which AWS words its refusal for differently. */
    private FaceCollection requireNamedCollection(JsonNode request, String region) {
        return requireCollection(request, region, "Collection:%s not found!");
    }

    private FaceCollection requireCollection(JsonNode request, String region, String refusal) {
        String id = JsonNodes.asText(request.path("CollectionId"));
        return collections.get(key(region, id)).orElseThrow(() ->
                new AwsException("ResourceNotFoundException", refusal.formatted(id), 400));
    }

    private CollectionUser requireUser(JsonNode request, String region, FaceCollection collection) {
        String id = JsonNodes.asText(request.path("UserId"));
        CollectionUser user = users(region, collection).get(id);
        if (user == null) {
            throw new AwsException("ResourceNotFoundException", "The user id: " + id + " does not exist", 400);
        }
        return user;
    }

    private Map<String, CollectionUser> users(String region, FaceCollection collection) {
        return users.get(key(region, collection.id())).orElse(Map.of());
    }

    private Map<String, IndexedFace> faces(String region, FaceCollection collection) {
        return indexedFaces.get(key(region, collection.id())).orElse(Map.of());
    }

    private record FaceIdentity(String imageKey, String position, String externalId) {}

    private static String key(String region, String id) {
        return region + ":" + id;
    }

    private static List<String> faceIds(JsonNode request) {
        JsonNode ids = request.get("FaceIds");
        if (ids == null || ids.isNull()) {
            return null;
        }
        List<String> result = new ArrayList<>();
        ids.forEach(id -> result.add(JsonNodes.asText(id)));
        return result;
    }

    private static Map<String, String> tags(JsonNode request) {
        Map<String, String> result = new HashMap<>();
        request.path("Tags").properties().forEach(tag -> result.put(tag.getKey(), JsonNodes.asText(tag.getValue())));
        return Map.copyOf(result);
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }

    @Override
    public synchronized void clear() {
        userRequests.clear();
        users.clear();
        indexedFaces.clear();
        collections.clear();
    }
}
