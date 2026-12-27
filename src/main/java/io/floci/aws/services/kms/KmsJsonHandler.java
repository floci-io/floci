package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRequestIds;
import io.floci.aws.core.common.ElapsedConditionKeys;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonBooleanCoercion;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ParameterWindows;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.VendoredPatterns;
import io.floci.aws.services.kms.model.KmsAlias;
import io.floci.aws.services.kms.model.KmsCustomKeyStore;
import io.floci.aws.services.kms.model.KmsGrant;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeySpec;
import io.floci.aws.services.kms.model.KmsKeyUsage;
import io.floci.aws.services.kms.model.KmsMessageType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static io.floci.aws.core.common.ReservedTags.rejectUnknownReservedTags;

@ApplicationScoped
public class KmsJsonHandler {

    private final KmsService service;
    private final ObjectMapper objectMapper;
    private final RegionResolver regionResolver;
    private final KmsCustomKeyStoreService customKeyStores;
    private final KmsAttestationDocuments attestationDocuments;
    private final SecureRandom secureRandom = new SecureRandom();

    @Inject
    public KmsJsonHandler(KmsService service, ObjectMapper objectMapper, RegionResolver regionResolver,
                          KmsCustomKeyStoreService customKeyStores, KmsAttestationDocuments attestationDocuments) {
        this.service = service;
        this.objectMapper = objectMapper;
        this.regionResolver = regionResolver;
        this.customKeyStores = customKeyStores;
        this.attestationDocuments = attestationDocuments;
    }

    /**
     * The request another service sends AWS KMS for {@code action} on the key {@code keyId}: {@code members}, where
     * given, with the key under each key identifier member the operation requires.
     */
    public static ObjectNode requestForKey(String action, String keyId, JsonNode members) {
        ObjectNode request = members != null && members.isObject() ? (ObjectNode) members.deepCopy()
                : JacksonConfig.jsonMapper().createObjectNode();
        for (String member : KmsRequestShapes.requiredKeyMembers(action)) {
            request.put(member, keyId);
        }
        return request;
    }

    /**
     * Answers {@code action}. First, each member its input gives as a boolean is read as KMS's deserializer reads one
     * ({@link #booleanMember}), so one of another JSON type, such as a number, is refused before anything else: IAM
     * gives such a value no condition key, and an operation reading it otherwise would act on a request AWS refuses.
     * A dry run is one of an operation whose request takes {@code DryRun}: it is checked as
     * the call itself is, and is then answered with DryRunOperationException, the grant calls answering before they
     * change anything, and the others in place of their result, recording no use of a key ({@link #used}). Before
     * the operation runs, each key identifier member its request requires is checked, and a key member KMS refuses
     * an alias in is refused one ({@link KmsService#refuseAliases}).
     */
    public Response handle(String action, JsonNode request, String region) {
        for (String member : KmsRequestShapes.booleanMembers(action)) {
            booleanMember(request, member);
        }
        boolean dryRun = KmsRequestShapes.takes(action, "DryRun") && dryRun(request);
        for (String member : KmsRequestShapes.requiredKeyMembers(action)) {
            validateKeyIdMember(request, member);
        }
        KmsService.refuseAliases(action, member -> JsonNodes.asText(request.path(member), ""));
        return switch (action) {
            case "CreateKey" -> handleCreateKey(request, region);
            case "GenerateRandom" -> handleGenerateRandom(request, region);
            case "GetPublicKey" -> handleGetPublicKey(request, region);
            case "DescribeKey" -> handleDescribeKey(request, region);
            case "GetKeyLastUsage" -> handleGetKeyLastUsage(request, region);
            case "ReplicateKey" -> handleReplicateKey(request, region);
            case "UpdatePrimaryRegion" -> handleUpdatePrimaryRegion(request, region);
            case "ListKeys" -> handleListKeys(request, region);
            case "CreateGrant" -> handleCreateGrant(request, region, dryRun);
            case "ListGrants" -> handleListGrants(request, region);
            case "ListRetirableGrants" -> handleListRetirableGrants(request, region);
            case "RevokeGrant" -> handleRevokeGrant(request, region, dryRun);
            case "RetireGrant" -> handleRetireGrant(request, region, dryRun);
            case "Encrypt" -> used(action, dryRun, handleEncrypt(request, region));
            case "Decrypt" -> used(action, dryRun, handleDecrypt(request, region));
            case "ReEncrypt" -> used(action, dryRun, handleReEncrypt(request, region));
            case "GenerateDataKey" -> used(action, dryRun, handleGenerateDataKey(request, region));
            case "GenerateDataKeyWithoutPlaintext" ->
                    used(action, dryRun, handleGenerateDataKeyWithoutPlaintext(request, region));
            case "GenerateDataKeyPair" -> used(action, dryRun, handleGenerateDataKeyPair(request, region));
            case "GenerateDataKeyPairWithoutPlaintext" ->
                    used(action, dryRun, handleGenerateDataKeyPairWithoutPlaintext(request, region));
            case "Sign" -> used(action, dryRun, handleSign(request, region));
            case "Verify" -> used(action, dryRun, handleVerify(request, region));
            case "GenerateMac" -> used(action, dryRun, handleGenerateMac(request, region));
            case "VerifyMac" -> used(action, dryRun, handleVerifyMac(request, region));
            case "DeriveSharedSecret" -> used(action, dryRun, handleDeriveSharedSecret(request, region));
            case "Encapsulate" -> used(action, dryRun, handleEncapsulate(request, region));
            case "Decapsulate" -> used(action, dryRun, handleDecapsulate(request, region));
            case "CreateAlias" -> handleCreateAlias(request, region);
            case "UpdateAlias" -> handleUpdateAlias(request, region);
            case "DeleteAlias" -> handleDeleteAlias(request, region);
            case "ListAliases" -> handleListAliases(request, region);
            case "ScheduleKeyDeletion" -> handleScheduleKeyDeletion(request, region);
            case "CancelKeyDeletion" -> handleCancelKeyDeletion(request, region);
            case "TagResource" -> handleTagResource(request, region);
            case "UntagResource" -> handleUntagResource(request, region);
            case "ListResourceTags" -> handleListResourceTags(request, region);
            case "GetKeyPolicy" -> handleGetKeyPolicy(request, region);
            case "PutKeyPolicy" -> handlePutKeyPolicy(request, region);
            case "ListKeyPolicies" -> handleListKeyPolicies(request, region);
            case "UpdateKeyDescription" -> handleUpdateKeyDescription(request, region);
            case "GetKeyRotationStatus" -> handleGetKeyRotationStatus(request, region);
            case "EnableKeyRotation" -> handleEnableKeyRotation(request, region);
            case "DisableKeyRotation" -> handleDisableKeyRotation(request, region);
            case "EnableKey" -> handleEnableKey(request, region);
            case "DisableKey" -> handleDisableKey(request, region);
            case "RotateKeyOnDemand" -> handleRotateKeyOnDemand(request, region);
            case "ListKeyRotations" -> handleListKeyRotations(request, region);
            case "GetParametersForImport" -> handleGetParametersForImport(request, region);
            case "ImportKeyMaterial" -> handleImportKeyMaterial(request, region);
            case "DeleteImportedKeyMaterial" -> handleDeleteImportedKeyMaterial(request, region);
            case "CreateCustomKeyStore" -> handleCreateCustomKeyStore(request, region);
            case "UpdateCustomKeyStore" -> handleUpdateCustomKeyStore(request, region);
            case "ConnectCustomKeyStore" -> handleConnectCustomKeyStore(request, region);
            case "DisconnectCustomKeyStore" -> handleDisconnectCustomKeyStore(request, region);
            case "DeleteCustomKeyStore" -> handleDeleteCustomKeyStore(request, region);
            case "DescribeCustomKeyStores" -> handleDescribeCustomKeyStores(request, region);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation", "Operation " + action + " is not supported."))
                    .build();
        };
    }

    private Response handleListKeyRotations(JsonNode request, String region) {
        JsonNode include = request.path("IncludeKeyMaterial");
        if (!include.isMissingNode() && !include.isNull() && !include.isString()) {
            throw new AwsException("SerializationException", jsonToken(include) + " can not be converted to a String", 400);
        }
        KmsService.Page<KmsService.KeyRotation> page = service.listKeyRotations(JsonNodes.asText(request.path("KeyId")),
                JsonNodes.asText(include, null), region, marker(request), limit("ListKeyRotations", request));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode rotations = response.putArray("Rotations");
        for (KmsService.KeyRotation rotation : page.items()) {
            ObjectNode entry = rotations.addObject();
            entry.put("KeyId", rotation.keyId());
            entry.put("KeyMaterialId", rotation.keyMaterialId());
            entry.put("KeyMaterialState", rotation.keyMaterialState());
            if (rotation.rotationDate() != null) {
                entry.put("RotationDate", rotation.rotationDate() / 1000.0);
                entry.put("RotationType", "ON_DEMAND");
            }
            if (rotation.importState() != null) {
                entry.put("ImportState", rotation.importState());
            }
            if (rotation.expirationModel() != null) {
                entry.put("ExpirationModel", rotation.expirationModel());
            }
            if (rotation.validTo() != null) {
                entry.put("ValidTo", rotation.validTo());
            }
        }
        putTruncation(response, page);
        return Response.ok(response).build();
    }

    private Response handleCreateKey(JsonNode request, String region) {
        String description = JsonNodes.asText(request.path("Description"), null);
        String keyUsage = JsonNodes.asText(request.path("KeyUsage"), "ENCRYPT_DECRYPT");
        String keySpec = !request.path("KeySpec").isMissingNode()
                ? JsonNodes.asText(request.path("KeySpec"), "SYMMETRIC_DEFAULT")
                : JsonNodes.asText(request.path("CustomerMasterKeySpec"), "SYMMETRIC_DEFAULT");
        String policy = request.path("Policy").isMissingNode() ? null : JsonNodes.asText(request.path("Policy"), null);
        Map<String, String> tags = new HashMap<>();
        request.path("Tags").forEach(t -> tags.put(JsonNodes.asText(t.path("TagKey")), JsonNodes.asText(t.path("TagValue"))));
        rejectUnknownReservedTags(tags,"TagException");
        String origin = JsonNodes.asText(request.path("Origin"), null);
        boolean multiRegion = booleanMember(request, "MultiRegion");
        KmsKey key = service.createKey(description, keyUsage, keySpec, policy, tags, origin, multiRegion, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("KeyMetadata", addKeyMetadata(key));
        return Response.ok(response).build();
    }

    private Response handleReplicateKey(JsonNode request, String region) {
        String description = JsonNodes.asText(request.path("Description"), null);
        String policy = request.path("Policy").isMissingNode() ? null : JsonNodes.asText(request.path("Policy"), null);
        String replicaRegion = requiredText(request, "ReplicaRegion");
        Map<String, String> tags = new HashMap<>();
        request.path("Tags").forEach(t -> tags.put(JsonNodes.asText(t.path("TagKey")), JsonNodes.asText(t.path("TagValue"))));
        rejectUnknownReservedTags(tags, "TagException");

        KmsKey replica = service.replicateKey(JsonNodes.asText(request.path("KeyId")), description, policy,
                tags, replicaRegion, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ReplicaKeyMetadata", addKeyMetadata(replica));
        response.put("ReplicaPolicy", replica.getPolicy());
        ArrayNode replicaTags = response.putArray("ReplicaTags");
        addTags(replicaTags, replica.getTags().entrySet());
        return Response.ok(response).build();
    }

    private Response handleUpdatePrimaryRegion(JsonNode request, String region) {
        String keyId = stringMember("UpdatePrimaryRegion", "KeyId", request);
        String primaryRegion = stringMember("UpdatePrimaryRegion", "PrimaryRegion", request);
        service.updatePrimaryRegion(keyId, primaryRegion, region);
        return Response.ok().build();
    }

    private Response handleGetPublicKey(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        KmsKey key = service.getPublicKey(keyId, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", key.getArn());
        response.put("PublicKey", key.getPublicKeyEncoded());
        response.put("CustomerMasterKeySpec", key.getKeySpec().name());
        response.put("KeySpec", key.getKeySpec().name());
        response.put("KeyUsage", key.getKeyUsage().name());

        addAlgorithms(key, response);

        return Response.ok(response).build();
    }

    private Response handleDescribeKey(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        KmsKey key = service.describeKey(keyId, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("KeyMetadata", addKeyMetadata(key));
        return Response.ok(response).build();
    }

    private Response handleListKeys(JsonNode request, String region) {
        KmsService.Page<KmsKey> page = service.listKeys(region, marker(request), limit("ListKeys", request));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("Keys");
        for (KmsKey k : page.items()) {
            ObjectNode entry = array.addObject();
            entry.put("KeyId", k.getKeyId());
            entry.put("KeyArn", k.getArn());
        }
        putTruncation(response, page);
        return Response.ok(response).build();
    }

    /** MarkerType has length >= 1 in the model, so a present but empty Marker is refused, not ignored. */
    private static String marker(JsonNode request) {
        JsonNode node = request.path("Marker");
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            // MarkerType is a string; any other JSON value is refused rather than coerced.
            throw new AwsException("SerializationException", jsonToken(node) + " can not be converted to a String", 400);
        }
        String marker = node.stringValue(null);
        if (marker.isEmpty()) {
            throw SmithyValidationErrors.validationException("Value '' at 'marker' failed to satisfy constraint: "
                    + "Member must have length greater than or equal to 1");
        }
        return marker;
    }

    /**
     * The model types Limit as an integer in LimitType [1..1000], so anything else is refused
     * rather than coerced. A Limit above an action's documented page size is clamped by the service.
     * The range is the one the generated request shapes give {@code operation}'s Limit.
     */
    private static Integer limit(String operation, JsonNode request) {
        Integer limit = integer(request, "Limit");
        if (limit != null) {
            KmsRequestShapes.Range range = KmsRequestShapes.range(operation, "Limit");
            range.require("limit", limit);
        }
        return limit;
    }

    /** The integer {@code member} gives, null when it is absent; refused rather than coerced when it is no integer. */
    private static Integer integer(JsonNode request, String member) {
        JsonNode value = request.path(member);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber() || !JsonNodes.canConvertToInt(value)) {
            throw new AwsException("SerializationException",
                    (value.isNumber() ? "NUMBER_VALUE" : "STRING_VALUE") + " can not be converted to an Integer", 400);
        }
        return JsonNodes.intValue(value);
    }

    private static void putTruncation(ObjectNode response, KmsService.Page<?> page) {
        response.put("Truncated", page.truncated());
        if (page.truncated()) {
            response.put("NextMarker", page.nextMarker());
        }
    }

    private Response handleListGrants(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        String marker = request.path("Marker").isMissingNode() ? null : JsonNodes.asText(request.path("Marker"), null);
        Integer limit = request.path("Limit").isMissingNode() ? null : JsonNodes.asInt(request.path("Limit"), 0);
        String grantId = request.path("GrantId").isMissingNode() ? null : JsonNodes.asText(request.path("GrantId"), null);
        String granteePrincipal = request.path("GranteePrincipal").isMissingNode() ? null : JsonNodes.asText(request.path("GranteePrincipal"), null);

        Map<String, Object> result = service.listGrants(keyId, region, marker, limit, grantId, granteePrincipal);
        return grantListResponse(result);
    }

    private Response handleListRetirableGrants(JsonNode request, String region) {
        String retiringPrincipal = JsonNodes.asText(request.path("RetiringPrincipal"), null);
        String marker = request.path("Marker").isMissingNode() ? null : JsonNodes.asText(request.path("Marker"), null);
        Integer limit = request.path("Limit").isMissingNode() ? null : JsonNodes.asInt(request.path("Limit"), 0);

        Map<String, Object> result = service.listRetirableGrants(retiringPrincipal, region, marker, limit);

        return grantListResponse(result);
    }

    private Response grantListResponse(Map<String, Object> result) {
        ObjectNode response = objectMapper.createObjectNode();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> grants = (List<Map<String, Object>>) result.get("Grants");
        ArrayNode array = response.putArray("Grants");
        for (Map<String, Object> grant : grants) {
            ObjectNode entry = array.addObject();
            entry.put("GrantId", (String) grant.get("GrantId"));
            entry.put("KeyId", (String) grant.get("KeyId"));
            entry.put("GranteePrincipal", (String) grant.get("GranteePrincipal"));
            entry.put("CreationDate", ((Number) grant.get("CreationDate")).longValue());
            if (grant.get("Name") != null) {
                entry.put("Name", (String) grant.get("Name"));
            }
            if (grant.get("Constraints") != null) {
                entry.set("Constraints", objectMapper.valueToTree(grant.get("Constraints")));
            }
            ArrayNode operations = entry.putArray("Operations");
            @SuppressWarnings("unchecked")
            List<String> operationValues = (List<String>) grant.get("Operations");
            operationValues.forEach(operations::add);
            if (grant.get("RetiringPrincipal") != null) {
                entry.put("RetiringPrincipal", (String) grant.get("RetiringPrincipal"));
            }
        }
        response.put("Truncated", (boolean) result.get("Truncated"));
        if (Boolean.TRUE.equals(result.get("Truncated"))) {
            response.put("NextMarker", (String) result.get("NextMarker"));
        }
        return Response.ok(response).build();
    }

    private Response handleCreateGrant(JsonNode request, String region, boolean dryRun) {
        String keyId = JsonNodes.asText(request.path("KeyId"), null);
        String granteePrincipal = JsonNodes.asText(request.path("GranteePrincipal"), null);
        List<String> operations = new ArrayList<>();
        request.path("Operations").forEach(operation -> operations.add(JsonNodes.asText(operation)));
        String retiringPrincipal = request.path("RetiringPrincipal").isMissingNode()
                ? null : JsonNodes.asText(request.path("RetiringPrincipal"), null);
        String name = request.path("Name").isMissingNode() ? null : JsonNodes.asText(request.path("Name"), null);
        // A grant allows the principals it names, so a name the model refuses, "*" among them, must not be stored.
        validatePattern("CreateGrant", "GranteePrincipal", granteePrincipal);
        validatePattern("CreateGrant", "RetiringPrincipal", retiringPrincipal);
        JsonNode constraintsNode = request.path("Constraints");
        if (!constraintsNode.isMissingNode() && !constraintsNode.isNull() && !constraintsNode.isObject()) {
            throw SmithyValidationErrors.validationException(
                    "Value at 'constraints' failed to satisfy constraint: "
                            + "Member must be a structure");
        }
        Map<String, Object> constraints = constraintsNode.isObject()
                ? objectMapper.convertValue(constraintsNode, Map.class)
                : null;

        KmsGrant grant = service.createGrant(
                keyId, granteePrincipal, operations, retiringPrincipal, name, constraints, region, dryRun);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("GrantId", grant.getGrantId());
        response.put("GrantToken", grant.getGrantToken());
        return Response.ok(response).build();
    }

    private Response handleRevokeGrant(JsonNode request, String region, boolean dryRun) {
        String keyId = JsonNodes.asText(request.path("KeyId"), null);
        String grantId = JsonNodes.asText(request.path("GrantId"), null);

        service.revokeGrant(keyId, grantId, region, dryRun);
        return Response.ok().build();
    }

    private Response handleRetireGrant(JsonNode request, String region, boolean dryRun) {
        String grantToken = request.path("GrantToken").isMissingNode()
                ? null : JsonNodes.asText(request.path("GrantToken"), null);
        String keyId = request.path("KeyId").isMissingNode()
                ? null : JsonNodes.asText(request.path("KeyId"), null);
        String grantId = request.path("GrantId").isMissingNode()
                ? null : JsonNodes.asText(request.path("GrantId"), null);

        service.retireGrant(grantToken, keyId, grantId, region, dryRun);
        return Response.ok().build();
    }

    private static boolean dryRun(JsonNode request) {
        return booleanMember(request, "DryRun");
    }

    /**
     * The request's boolean {@code member}, read as KMS's JSON deserializer reads a boolean (measured on AWS):
     * true or false, or a string naming one in any case ({@code true}, {@code yes}, {@code y}, {@code t}
     * or {@code 1}, and {@code false}, {@code no}, {@code n}, {@code f} or {@code 0}); absent or null is
     * false. Any other value is refused with the deserializer's SerializationException.
     */
    private static boolean booleanMember(JsonNode request, String member) {
        return JsonBooleanCoercion.fromJson(request.path(member), "DECIMAL_VALUE cannot be converted to Boolean");
    }

    /**
     * The result of the cryptographic operation {@code action} performed, or DryRunOperationException for a dry run.
     * A use the request condition key table gives a key's record as holding is recorded on each key the result names in
     * the members the table gives ({@link ElapsedConditionKeys#recordedResources}), ReEncrypt's two, with the ID of
     * this request ({@link AwsRequestIds#current()}), which the response's headers carry, so that GetKeyLastUsage's
     * {@code KmsRequestId} is the one the caller read; a dry run uses none.
     */
    private Response used(String action, boolean dryRun, Response result) {
        if (dryRun) {
            throw KmsService.dryRunOperation();
        }
        if (result.getEntity() instanceof JsonNode body) {
            List<String> keyArns = new ArrayList<>();
            for (String member : ElapsedConditionKeys.recordedResources("kms:" + action)) {
                keyArns.add(JsonNodes.asText(body.path(member), null));
            }
            service.recordUses(action, keyArns, AwsRequestIds.current());
        }
        return result;
    }

    // Blob fields arrive base64-encoded on the wire. A value that is not valid base64 is a
    // client deserialization error, not a server fault — without this the IllegalArgumentException
    // escapes to the dispatcher's generic catch and surfaces as 500 InternalFailure.
    private static byte[] decodeBlob(JsonNode request, String field) {
        try {
            return Base64.getDecoder().decode(JsonNodes.asText(request.path(field)));
        } catch (IllegalArgumentException e) {
            throw new AwsException("SerializationException", field + " is not valid base64.", 400);
        }
    }

    private Response handleEncrypt(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        byte[] plaintext = requireSizedBlob(request, "Plaintext", true, KmsService.MAX_PLAINTEXT_BYTES);
        Map<String, String> context = readEncryptionContext(request.path("EncryptionContext"));
        String algorithm = JsonNodes.asText(request.path("EncryptionAlgorithm"), null);

        KmsService.EncryptResult result = service.encrypt(keyId, plaintext, context, algorithm, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("CiphertextBlob", Base64.getEncoder().encodeToString(result.ciphertext()));
        response.put("KeyId", result.keyArn());
        response.put("EncryptionAlgorithm", result.encryptionAlgorithm());
        return Response.ok(response).build();
    }

    private Response handleDecrypt(JsonNode request, String region) {
        byte[] ciphertext = requireSizedBlob(request, "CiphertextBlob", false, KmsService.MAX_CIPHERTEXT_BYTES);
        Map<String, String> context = readEncryptionContext(request.path("EncryptionContext"));
        String requestKeyId = JsonNodes.asText(request.path("KeyId"), null);
        String algorithm = JsonNodes.asText(request.path("EncryptionAlgorithm"), null);

        Optional<RSAPublicKey> recipient = recipient("Decrypt", request);
        KmsService.DecryptResult result = service.decryptAndResolveKey(ciphertext, context, region, requestKeyId, algorithm);

        ObjectNode response = objectMapper.createObjectNode();
        putPlaintext(response, "Plaintext", result.plaintext(), recipient.orElse(null));
        if (result.keyArn() != null) {
            response.put("KeyId", result.keyArn());
        }
        response.put("EncryptionAlgorithm", result.encryptionAlgorithm());
        return Response.ok(response).build();
    }

    private Response handleGenerateDataKey(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        String spec = readDataKeySpec(request);
        Integer numberOfBytes = readNumberOfBytes("GenerateDataKey", request);
        Map<String, String> context = readEncryptionContext(request.path("EncryptionContext"));

        Optional<RSAPublicKey> recipient = recipient("GenerateDataKey", request);
        Map<String, Object> result = service.generateDataKey(keyId, spec, numberOfBytes, context, region,
                "GenerateDataKey");

        ObjectNode response = objectMapper.createObjectNode();
        putPlaintext(response, "Plaintext", (byte[]) result.get("Plaintext"), recipient.orElse(null));
        response.put("CiphertextBlob", Base64.getEncoder().encodeToString((byte[]) result.get("CiphertextBlob")));
        response.put("KeyId", (String) result.get("KeyId"));
        return Response.ok(response).build();
    }

    private Response handleGenerateDataKeyWithoutPlaintext(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        String spec = readDataKeySpec(request);
        Integer numberOfBytes = readNumberOfBytes("GenerateDataKeyWithoutPlaintext", request);
        Map<String, String> context = readEncryptionContext(request.path("EncryptionContext"));

        Map<String, Object> result = service.generateDataKeyWithoutPlaintext(keyId, spec, numberOfBytes, context, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("CiphertextBlob", Base64.getEncoder().encodeToString((byte[]) result.get("CiphertextBlob")));
        response.put("KeyId", (String) result.get("KeyId"));
        return Response.ok(response).build();
    }

    private Response handleGenerateDataKeyPair(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        String spec = readDataKeyPairSpec(request);
        Map<String, String> context = readEncryptionContext(request.path("EncryptionContext"));

        Optional<RSAPublicKey> recipient = recipient("GenerateDataKeyPair", request);
        KmsService.DataKeyPair result = service.generateDataKeyPair(keyId, spec, context, region);

        ObjectNode response = dataKeyPairResponse(result);
        putPlaintext(response, "PrivateKeyPlaintext", result.privateKeyPlaintext(), recipient.orElse(null));
        return Response.ok(response).build();
    }

    private Response handleGenerateDataKeyPairWithoutPlaintext(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        String spec = readDataKeyPairSpec(request);
        Map<String, String> context = readEncryptionContext(request.path("EncryptionContext"));

        KmsService.DataKeyPair result = service.generateDataKeyPairWithoutPlaintext(keyId, spec, context, region);

        return Response.ok(dataKeyPairResponse(result)).build();
    }

    private ObjectNode dataKeyPairResponse(KmsService.DataKeyPair result) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("PrivateKeyCiphertextBlob", Base64.getEncoder().encodeToString(result.privateKeyCiphertextBlob()));
        response.put("PublicKey", Base64.getEncoder().encodeToString(result.publicKey()));
        response.put("KeyId", result.keyArn());
        response.put("KeyPairSpec", result.keyPairSpec());
        return response;
    }

    private Response handleDeriveSharedSecret(JsonNode request, String region) {
        byte[] peerPublicKey = requireSizedBlob(request, "PublicKey", false, KmsService.MAX_PUBLIC_KEY_BYTES);
        String algorithm = JsonNodes.asText(request.path("KeyAgreementAlgorithm"), null);
        Optional<RSAPublicKey> recipient = recipient("DeriveSharedSecret", request);

        KmsService.SharedSecret result = service.deriveSharedSecret(JsonNodes.asText(request.path("KeyId")), algorithm,
                peerPublicKey, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", result.keyArn());
        putPlaintext(response, "SharedSecret", result.secret(), recipient.orElse(null));
        response.put("KeyAgreementAlgorithm", algorithm);
        response.put("KeyOrigin", result.keyOrigin());
        return Response.ok(response).build();
    }

    private Response handleEncapsulate(JsonNode request, String region) {
        String algorithm = JsonNodes.asText(request.path("EncapsulationAlgorithm"), null);

        KmsService.EncapsulatedSecret result = service.encapsulate(JsonNodes.asText(request.path("KeyId")), algorithm,
                region);

        ObjectNode response = sharedSecretResponse(result.keyArn(), algorithm, result.secret());
        response.put("SharedSecretCiphertextBlob", Base64.getEncoder().encodeToString(result.ciphertext()));
        return Response.ok(response).build();
    }

    private Response handleDecapsulate(JsonNode request, String region) {
        byte[] ciphertext = requireSizedBlob(request, "SharedSecretCiphertextBlob", false,
                KmsService.MAX_CIPHERTEXT_BYTES);
        String algorithm = JsonNodes.asText(request.path("EncapsulationAlgorithm"), null);

        KmsService.SharedSecret result = service.decapsulate(JsonNodes.asText(request.path("KeyId")), algorithm,
                ciphertext, region);

        return Response.ok(sharedSecretResponse(result.keyArn(), algorithm, result.secret())).build();
    }

    private ObjectNode sharedSecretResponse(String keyArn, String algorithm, byte[] secret) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", keyArn);
        response.put("SharedSecret", Base64.getEncoder().encodeToString(secret));
        response.put("EncapsulationAlgorithm", algorithm);
        return response;
    }

    /**
     * The key the response of {@code operation} is encrypted under: that of the verified attestation document the
     * request's {@code Recipient} holds, empty where the request has none. A Recipient holding no document, or one with
     * no key, is refused, never answered in plaintext.
     */
    private Optional<RSAPublicKey> recipient(String operation, JsonNode request) {
        KmsRequestShapes.Attestation attestation = KmsRequestShapes.attestation();
        JsonNode recipient = request.path(attestation.recipient());
        if (recipient.isMissingNode() || recipient.isNull()) {
            return Optional.empty();
        }
        String algorithm = JsonNodes.asText(recipient.path("KeyEncryptionAlgorithm"), null);
        if (algorithm != null) {
            KmsService.validateEnumMember("recipient.keyEncryptionAlgorithm", algorithm,
                    KmsRequestShapes.enumValues(operation, attestation.recipient() + ".KeyEncryptionAlgorithm"));
        }
        byte[] document = requireSizedBlob(recipient, attestation.member(), false,
                (int) attestation.length().max());
        RSAPublicKey key = attestationDocuments.verify(document).recipientKey();
        if (key == null) {
            throw new AwsException("ValidationException", "The attestation document has no public key.", 400);
        }
        return Optional.of(key);
    }

    /**
     * Puts {@code plaintext} in {@code response} as {@code member}, or, for a non-null recipient, encrypted under it as
     * {@code CiphertextForRecipient} in its place.
     */
    private void putPlaintext(ObjectNode response, String member, byte[] plaintext,
                              RSAPublicKey recipient) {
        if (recipient == null) {
            response.put(member, Base64.getEncoder().encodeToString(plaintext));
            return;
        }
        try {
            response.put("CiphertextForRecipient", Base64.getEncoder().encodeToString(
                    RecipientEnvelope.seal(recipient, plaintext, secureRandom)));
        } catch (GeneralSecurityException e) {
            throw new AwsException("ValidationException",
                    "The public key of the attestation document cannot encrypt the response.", 400);
        }
    }

    private Response handleReEncrypt(JsonNode request, String region) {
        byte[] ciphertext = requireSizedBlob(request, "CiphertextBlob", false, KmsService.MAX_CIPHERTEXT_BYTES);
        String destKeyId = JsonNodes.asText(request.path("DestinationKeyId"));
        Map<String, String> sourceContext = readEncryptionContext(request.path("SourceEncryptionContext"));
        Map<String, String> destContext = readEncryptionContext(request.path("DestinationEncryptionContext"));
        String sourceAlgorithm = JsonNodes.asText(request.path("SourceEncryptionAlgorithm"), null);
        String destAlgorithm = JsonNodes.asText(request.path("DestinationEncryptionAlgorithm"), null);

        String sourceKeyId = JsonNodes.asText(request.path("SourceKeyId"), null);
        KmsService.DecryptResult source = service.decryptAndResolveKey(
                ciphertext, sourceContext, region, sourceKeyId, sourceAlgorithm);
        KmsService.EncryptResult destination = service.encrypt(
                destKeyId, source.plaintext(), destContext, destAlgorithm, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("CiphertextBlob", Base64.getEncoder().encodeToString(destination.ciphertext()));
        response.put("KeyId", destination.keyArn());
        response.put("SourceKeyId", source.keyArn());
        response.put("SourceEncryptionAlgorithm", source.encryptionAlgorithm());
        response.put("DestinationEncryptionAlgorithm", destination.encryptionAlgorithm());
        return Response.ok(response).build();
    }

    /**
     * EncryptionContextType is a map of string to string, so any other JSON value is refused rather than read as no
     * context, or a value read as its text: data encrypted without the caller's context would decrypt without it too,
     * and a policy on the context, which reads string values alone, would not see the pair the key is used with.
     */
    private static Map<String, String> readEncryptionContext(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new AwsException("SerializationException", jsonToken(node) + " can not be converted to a Map", 400);
        }
        Map<String, String> result = new HashMap<>();
        node.properties().iterator().forEachRemaining(e -> {
            if (!e.getValue().isString()) {
                throw new AwsException("SerializationException",
                        jsonToken(e.getValue()) + " can not be converted to a String", 400);
            }
            result.put(e.getKey(), e.getValue().stringValue(null));
        });
        return result;
    }

    private static String jsonToken(JsonNode node) {
        return node.isString() ? "STRING_VALUE"
                : node.isNumber() ? "NUMBER_VALUE"
                : node.isBoolean() ? (node.booleanValue() ? "TRUE_VALUE" : "FALSE_VALUE")
                : node.isNull() ? "VALUE_NULL"
                : node.isArray() ? "START_ARRAY" : "START_OBJECT";
    }

    private Response handleSign(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        byte[] message = requireSizedBlob(request, "Message", true, KmsService.MAX_PLAINTEXT_BYTES);
        String algorithm = JsonNodes.asText(request.path("SigningAlgorithm"), null);
        KmsMessageType messageType = KmsMessageType.fromString(JsonNodes.asText(request.path("MessageType"), "RAW"));

        KmsService.SignResult result = service.signAndResolveKey(keyId, message, algorithm, messageType, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", result.keyArn());
        response.put("Signature", Base64.getEncoder().encodeToString(result.signature()));
        response.put("SigningAlgorithm", algorithm);
        return Response.ok(response).build();
    }

    private Response handleVerify(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        byte[] signature = requireSizedBlob(request, "Signature", false, KmsService.MAX_CIPHERTEXT_BYTES);
        byte[] message = requireSizedBlob(request, "Message", true, KmsService.MAX_PLAINTEXT_BYTES);
        String algorithm = JsonNodes.asText(request.path("SigningAlgorithm"), null);
        KmsMessageType messageType = KmsMessageType.fromString(JsonNodes.asText(request.path("MessageType"), "RAW"));

        KmsService.VerifyResult result = service.verifyAndResolveKey(keyId, message, signature, algorithm, messageType,
                region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", result.keyArn());
        response.put("SignatureValid", true);
        response.put("SigningAlgorithm", algorithm);
        return Response.ok(response).build();
    }

    private Response handleGenerateMac(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        byte[] message = requireSizedBlob(request, "Message", true, KmsService.MAX_PLAINTEXT_BYTES);
        String algorithm = JsonNodes.asText(request.path("MacAlgorithm"), null);

        KmsService.GenerateMacResult result = service.generateMacAndResolveKey(keyId, message, algorithm, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", result.keyArn());
        response.put("Mac", Base64.getEncoder().encodeToString(result.mac()));
        response.put("MacAlgorithm", algorithm);
        return Response.ok(response).build();
    }

    private Response handleVerifyMac(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        byte[] mac = requireSizedBlob(request, "Mac", false, KmsService.MAX_CIPHERTEXT_BYTES);
        byte[] message = requireSizedBlob(request, "Message", true, KmsService.MAX_PLAINTEXT_BYTES);
        String algorithm = JsonNodes.asText(request.path("MacAlgorithm"), null);

        KmsService.VerifyMacResult result = service.verifyMacAndResolveKey(keyId, message, mac, algorithm, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", result.keyArn());
        response.put("MacAlgorithm", algorithm);
        response.put("MacValid", true);
        return Response.ok(response).build();
    }

    private Response handleCreateAlias(JsonNode request, String region) {
        service.createAlias(aliasName("CreateAlias", request), JsonNodes.asText(request.path("TargetKeyId")), region);
        return Response.ok().build();
    }

    private Response handleUpdateAlias(JsonNode request, String region) {
        service.updateAlias(aliasName("UpdateAlias", request), JsonNodes.asText(request.path("TargetKeyId")), region);
        return Response.ok().build();
    }

    private Response handleDeleteAlias(JsonNode request, String region) {
        service.deleteAlias(aliasName("DeleteAlias", request), region);
        return Response.ok().build();
    }

    /** The {@code AliasName} of {@code operation}'s request, as {@link #stringMember} reads it. */
    private static String aliasName(String operation, JsonNode request) {
        return stringMember(operation, "AliasName", request);
    }

    /**
     * The string {@code member} of {@code operation}'s request, null where it has none and the model does not require
     * it, refused as KMS refuses it: a JSON value other than a string with SerializationException, and with
     * ValidationException one the model requires and the request lacks, or one outside the length or the pattern the
     * model gives the member, or outside its enum, each violation listed. A member of a structure the request carries
     * is named by its path, such as {@code XksProxyAuthenticationCredential.AccessKeyId}, and a member the model marks
     * sensitive is refused without its value.
     */
    private static String stringMember(String operation, String member, JsonNode request) {
        List<String> names = new ArrayList<>();
        JsonNode node = request;
        for (String segment : member.split("\\.")) {
            names.add(Character.toLowerCase(segment.charAt(0)) + segment.substring(1));
            node = node.path(segment);
        }
        String name = String.join(".", names);
        SmithyValidationErrors.Violations form = KmsRequestShapes.sensitive(operation, member)
                ? SmithyValidationErrors.Violations.WITHOUT_VALUES
                : SmithyValidationErrors.Violations.QUOTED;
        if (node.isMissingNode() || node.isNull()) {
            if (KmsRequestShapes.requires(operation, member)) {
                throw SmithyValidationErrors.validationException(form.notNull(name));
            }
            return null;
        }
        if (!node.isString()) {
            throw new AwsException("SerializationException", jsonToken(node) + " can not be converted to a String",
                    400);
        }
        String value = node.stringValue(null);
        List<String> violations = new ArrayList<>();
        int characters = value.codePointCount(0, value.length());
        Optional<KmsRequestShapes.Range> length = KmsRequestShapes.lengthIfModeled(operation, member);
        if (length.isPresent() && characters < length.get().min()) {
            violations.add(form.constraint(name, value,
                    "Member must have length greater than or equal to " + length.get().min()));
        }
        if (length.isPresent() && characters > length.get().max()) {
            violations.add(form.constraint(name, value,
                    "Member must have length less than or equal to " + length.get().max()));
        }
        Optional<String> pattern = KmsRequestShapes.patternIfModeled(operation, member);
        if (pattern.isPresent() && !VendoredPatterns.compile(pattern.get()).matcher(value).matches()) {
            violations.add(form.constraint(name, value,
                    "Member must satisfy regular expression pattern: " + pattern.get()));
        }
        List<String> allowed = KmsRequestShapes.enumValues(operation, member);
        if (!allowed.isEmpty() && !allowed.contains(value)) {
            violations.add(form.constraint(name, value, "Member must satisfy enum value set: " + allowed));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        return value;
    }

    private Response handleCreateCustomKeyStore(JsonNode request, String region) {
        String operation = "CreateCustomKeyStore";
        String id = customKeyStores.create(new KmsCustomKeyStoreService.CreateRequest(
                stringMember(operation, "CustomKeyStoreName", request),
                stringMember(operation, "CustomKeyStoreType", request),
                stringMember(operation, "XksProxyConnectivity", request),
                stringMember(operation, "XksProxyUriEndpoint", request),
                stringMember(operation, "XksProxyUriPath", request),
                xksCredential(operation, request)), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("CustomKeyStoreId", id);
        return Response.ok(response).build();
    }

    private Response handleUpdateCustomKeyStore(JsonNode request, String region) {
        String operation = "UpdateCustomKeyStore";
        customKeyStores.update(new KmsCustomKeyStoreService.UpdateRequest(
                stringMember(operation, "CustomKeyStoreId", request),
                stringMember(operation, "NewCustomKeyStoreName", request),
                stringMember(operation, "XksProxyConnectivity", request),
                stringMember(operation, "XksProxyUriEndpoint", request),
                stringMember(operation, "XksProxyUriPath", request),
                xksCredential(operation, request)), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    /** The proxy credential of {@code operation}'s request, null where it gives none, each member checked. */
    private static XksProxyClient.Credential xksCredential(String operation, JsonNode request) {
        JsonNode credential = request.path("XksProxyAuthenticationCredential");
        if (credential.isMissingNode() || credential.isNull()) {
            return null;
        }
        if (!credential.isObject()) {
            throw new AwsException("SerializationException", credential.isArray()
                    ? "Start of list found where not expected" : jsonToken(credential) + " can not be converted to a "
                    + "structure", 400);
        }
        return new XksProxyClient.Credential(
                stringMember(operation, "XksProxyAuthenticationCredential.AccessKeyId", request),
                stringMember(operation, "XksProxyAuthenticationCredential.RawSecretAccessKey", request));
    }

    private Response handleConnectCustomKeyStore(JsonNode request, String region) {
        customKeyStores.connect(stringMember("ConnectCustomKeyStore", "CustomKeyStoreId", request), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDisconnectCustomKeyStore(JsonNode request, String region) {
        customKeyStores.disconnect(stringMember("DisconnectCustomKeyStore", "CustomKeyStoreId", request), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDeleteCustomKeyStore(JsonNode request, String region) {
        customKeyStores.delete(stringMember("DeleteCustomKeyStore", "CustomKeyStoreId", request), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDescribeCustomKeyStores(JsonNode request, String region) {
        String operation = "DescribeCustomKeyStores";
        KmsService.Page<KmsCustomKeyStore> page = customKeyStores.describe(
                stringMember(operation, "CustomKeyStoreId", request),
                stringMember(operation, "CustomKeyStoreName", request), region, marker(request),
                limit(operation, request));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("CustomKeyStores");
        for (KmsCustomKeyStore store : page.items()) {
            ObjectNode entry = array.addObject();
            entry.put("CustomKeyStoreId", store.customKeyStoreId());
            entry.put("CustomKeyStoreName", store.customKeyStoreName());
            entry.put("ConnectionState", store.connectionState());
            if (store.connectionErrorCode() != null) {
                entry.put("ConnectionErrorCode", store.connectionErrorCode());
            }
            entry.put("CreationDate", store.creationDate());
            entry.put("CustomKeyStoreType", store.customKeyStoreType());
            ObjectNode proxy = entry.putObject("XksProxyConfiguration");
            proxy.put("Connectivity", store.connectivity());
            proxy.put("AccessKeyId", store.accessKeyId());
            proxy.put("UriEndpoint", store.uriEndpoint());
            proxy.put("UriPath", store.uriPath());
        }
        putTruncation(response, page);
        return Response.ok(response).build();
    }

    private Response handleListAliases(JsonNode request, String region) {
        JsonNode keyIdNode = request.path("KeyId");
        String keyId = (keyIdNode.isMissingNode() || keyIdNode.isNull()) ? null : JsonNodes.asText(keyIdNode);
        KmsService.Page<KmsAlias> page = service.listAliases(keyId, region, marker(request),
                limit("ListAliases", request));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("Aliases");
        for (KmsAlias a : page.items()) {
            ObjectNode entry = array.addObject();
            entry.put("AliasName", a.getAliasName());
            entry.put("AliasArn", a.getAliasArn());
            entry.put("TargetKeyId", a.getTargetKeyId());
            entry.put("CreationDate", a.getCreationDate());
        }
        putTruncation(response, page);
        return Response.ok(response).build();
    }

    private Response handleScheduleKeyDeletion(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        int days = pendingWindowInDays(request);
        service.scheduleKeyDeletion(keyId, days, region);

        KmsKey key = service.describeKey(keyId, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", key.getArn());
        response.put("DeletionDate", key.getDeletionDate());
        response.put("KeyState", key.getKeyState());
        response.put("PendingWindowInDays", days);
        return Response.ok(response).build();
    }

    /**
     * The waiting period a ScheduleKeyDeletion asks for: an integer in the range the model gives, refused as
     * {@code Limit} is when it is not one, of the days the API reference says KMS takes within it, and the days it
     * says KMS reads when the request gives none.
     */
    private static int pendingWindowInDays(JsonNode request) {
        ParameterWindows.Window window = KmsRequestShapes.window("ScheduleKeyDeletion", "PendingWindowInDays");
        Integer days = integer(request, "PendingWindowInDays");
        if (days == null) {
            return Math.toIntExact(window.defaultValue());
        }
        KmsRequestShapes.Range range = KmsRequestShapes.range("ScheduleKeyDeletion", "PendingWindowInDays");
        range.require("pendingWindowInDays", days);
        if (days < window.min() || window.max() < days) {
            throw new AwsException("ValidationException",
                    "PendingWindowInDays must be between " + window.min() + " and " + window.max(), 400);
        }
        return days;
    }

    private Response handleCancelKeyDeletion(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        service.cancelKeyDeletion(keyId, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", service.describeKey(keyId, region).getArn());
        return Response.ok(response).build();
    }

    private Response handleTagResource(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        Map<String, String> tags = new HashMap<>();
        request.path("Tags").forEach(t -> tags.put(JsonNodes.asText(t.path("TagKey")), JsonNodes.asText(t.path("TagValue"))));
        ReservedTags.rejectReservedTagsOnUpdate(tags);
        service.tagResource(keyId, tags, region);
        return Response.ok().build();
    }

    private Response handleUntagResource(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        List<String> keys = new ArrayList<>();
        request.path("TagKeys").forEach(k -> keys.add(JsonNodes.asText(k)));
        service.untagResource(keyId, keys, region);
        return Response.ok().build();
    }

    private Response handleListResourceTags(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        KmsService.Page<Map.Entry<String, String>> page = service.listResourceTags(
                keyId, region, marker(request), limit("ListResourceTags", request));
        ObjectNode response = objectMapper.createObjectNode();
        addTags(response.putArray("Tags"), page.items());
        putTruncation(response, page);
        return Response.ok(response).build();
    }

    private Response handleGetKeyPolicy(JsonNode request, String region) {
        String policyName = policyName("GetKeyPolicy", request);
        Map<String, Object> result = service.getKeyPolicy(JsonNodes.asText(request.path("KeyId")), policyName, region);
        return Response.ok(objectMapper.valueToTree(result)).build();
    }

    /**
     * The key policy a request names, the one the model documents as the default when it names none. A name the model
     * gives no such policy is refused as AWS refuses it on PutKeyPolicy, and one the operation cannot set as its API
     * reference says.
     */
    private static String policyName(String action, JsonNode request) {
        KmsRequestShapes.PolicyNames names = KmsRequestShapes.policyNames(action);
        JsonNode given = request.path(names.member());
        if (given.isMissingNode() || given.isNull()) {
            return names.defaultName();
        }
        if (!given.isString()) {
            // PolicyNameType is a string; any other JSON value is refused rather than coerced.
            throw new AwsException("SerializationException", jsonToken(given) + " can not be converted to a String",
                    400);
        }
        String name = given.stringValue(null);
        if (!names.valid().contains(name)) {
            throw new AwsException("ValidationException", "Invalid policy name", 400);
        }
        if (!names.settable().contains(name)) {
            throw new AwsException("ValidationException",
                    "The " + name + " policy can only be managed by the RAM service.", 400);
        }
        return name;
    }

    private Response handlePutKeyPolicy(JsonNode request, String region) {
        policyName("PutKeyPolicy", request);
        service.putKeyPolicy(
                JsonNodes.asText(request.path("KeyId")),
                JsonNodes.asText(request.path("Policy")),
                region);
        return Response.ok().build();
    }

    private Response handleListKeyPolicies(JsonNode request, String region) {
        // Limit and Marker are accepted by simply not being read; see the service javadoc.
        Map<String, Object> result = service.listKeyPolicies(
                requiredText(request, "KeyId"),
                region);
        return Response.ok(objectMapper.valueToTree(result)).build();
    }

    private Response handleUpdateKeyDescription(JsonNode request, String region) {
        service.updateKeyDescription(
                JsonNodes.asText(request.path("KeyId")),
                requiredText(request, "Description"),
                region);
        return Response.ok().build();
    }

    private String requiredText(JsonNode request, String field) {
        JsonNode value = request.path(field);
        if (value.isMissingNode() || value.isNull()) {
            throw new AwsException("ValidationException", field + " is required", 400);
        }
        return JsonNodes.asText(value);
    }

    /**
     * The key's last use as botocore's GetKeyLastUsage response gives it: its {@code KeyLastUsage} an empty object
     * where it was not used since tracking started, its dates in epoch seconds. A use recorded before Floci recorded
     * the request and CloudTrail event IDs of one has its {@code Operation} and {@code Timestamp} alone.
     */
    private Response handleGetKeyLastUsage(JsonNode request, String region) {
        KmsService.KeyLastUsage usage = service.getKeyLastUsage(JsonNodes.asText(request.path("KeyId")), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", usage.keyId());
        ObjectNode lastUsage = response.putObject("KeyLastUsage");
        if (usage.lastUse() != null) {
            lastUsage.put("Operation", usage.lastUse().getOperation());
            lastUsage.put("Timestamp", usage.lastUse().getDate() / 1000.0);
            if (usage.lastUse().getCloudTrailEventId() != null) {
                lastUsage.put("CloudTrailEventId", usage.lastUse().getCloudTrailEventId());
            }
            if (usage.lastUse().getKmsRequestId() != null) {
                lastUsage.put("KmsRequestId", usage.lastUse().getKmsRequestId());
            }
        }
        response.put("TrackingStartDate", usage.trackingStartDate());
        response.put("KeyCreationDate", usage.creationDate());
        return Response.ok(response).build();
    }

    private Response handleGetKeyRotationStatus(JsonNode request, String region) {
        String keyId = JsonNodes.asText(request.path("KeyId"));
        KmsService.KeyRotationStatus status = service.getKeyRotationStatus(keyId, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", status.keyArn());
        response.put("KeyRotationEnabled", status.enabled());
        if (status.enabled()) {
            response.put("RotationPeriodInDays", status.rotationPeriodInDays());
            response.put("NextRotationDate", status.nextRotationDate() / 1000.0);
        }
        return Response.ok(response).build();
    }

    private Response handleEnableKeyRotation(JsonNode request, String region) {
        Integer rotationPeriodInDays = integer(request, "RotationPeriodInDays");
        KmsService.requireRotationPeriodInRange(rotationPeriodInDays);
        service.enableKeyRotation(JsonNodes.asText(request.path("KeyId")), rotationPeriodInDays, region);
        return Response.ok().build();
    }

    private Response handleDisableKeyRotation(JsonNode request, String region) {
        service.disableKeyRotation(JsonNodes.asText(request.path("KeyId")), region);
        return Response.ok().build();
    }

    private Response handleEnableKey(JsonNode request, String region) {
        service.enableKey(JsonNodes.asText(request.path("KeyId")), region);
        return Response.ok().build();
    }

    private Response handleDisableKey(JsonNode request, String region) {
        service.disableKey(JsonNodes.asText(request.path("KeyId")), region);
        return Response.ok().build();
    }

    private Response handleRotateKeyOnDemand(JsonNode request, String region) {
        String keyId = service.rotateKeyOnDemand(JsonNodes.asText(request.path("KeyId")), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", keyId);
        return Response.ok(response).build();
    }

    private Response handleGenerateRandom(JsonNode request, String region) {
        Optional<RSAPublicKey> recipient = recipient("GenerateRandom", request);
        if (!request.path("CustomKeyStoreId").isMissingNode()) {
            throw new AwsException("ValidationException",
                    "Custom key stores are not supported.",
                    400);
        }
        if (!request.path("NumberOfBytes").isNumber()) {
            throw new AwsException("ValidationException", "NumberOfBytes is required.", 400);
        }
        int numberOfBytes = JsonNodes.asInt(request.path("NumberOfBytes"), 0);
        byte[] randomBytes = service.generateRandom(numberOfBytes);
        ObjectNode response = objectMapper.createObjectNode();
        putPlaintext(response, "Plaintext", randomBytes, recipient.orElse(null));
        return Response.ok(response).build();
    }

    private Response handleGetParametersForImport(JsonNode request, String region) {
        String keyId = requireKeyId(request);
        KmsService.ImportParameters parameters = service.getParametersForImport(
                keyId,
                JsonNodes.asText(request.path("WrappingAlgorithm"), null),
                JsonNodes.asText(request.path("WrappingKeySpec"), null),
                region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", parameters.keyArn());
        response.put("PublicKey", parameters.publicKeyEncoded());
        response.put("ImportToken", parameters.importToken());
        response.put("ParametersValidTo", parameters.parametersValidTo());
        return Response.ok(response).build();
    }

    private Response handleImportKeyMaterial(JsonNode request, String region) {
        String keyId = requireKeyId(request);
        String importToken = JsonNodes.asText(request.path("ImportToken"), null);
        byte[] encryptedKeyMaterial = requireBlob(request, "EncryptedKeyMaterial");
        Long validTo = request.hasNonNull("ValidTo") ? JsonNodes.asLong(request.path("ValidTo"), 0L) : null;

        KmsKey key = service.importKeyMaterial(keyId, importToken, encryptedKeyMaterial,
                JsonNodes.asText(request.path("ExpirationModel"), null), validTo,
                JsonNodes.asText(request.path("ImportType"), null), region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", key.getArn());
        response.put("KeyMaterialId", key.getKeyMaterialId());
        return Response.ok(response).build();
    }

    private Response handleDeleteImportedKeyMaterial(JsonNode request, String region) {
        KmsKey key = service.deleteImportedKeyMaterial(requireKeyId(request), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("KeyId", key.getArn());
        if (key.getKeyMaterialId() != null) {
            response.put("KeyMaterialId", key.getKeyMaterialId());
        }
        return Response.ok(response).build();
    }

    // The model check lists every KMS key spec, yet only the data key specs pass.
    private static String readDataKeySpec(JsonNode request) {
        String spec = JsonNodes.asText(request.path("KeySpec"), null);
        if (spec != null && !"AES_256".equals(spec) && !"AES_128".equals(spec)) {
            throw SmithyValidationErrors.validationException("Value '" + spec
                    + "' at 'keySpec' failed to satisfy constraint: Member must satisfy enum value set: [RSA_2048, "
                    + "RSA_3072, RSA_4096, ECC_NIST_P256, ECC_NIST_P384, ECC_NIST_P521, ECC_SECG_P256K1, "
                    + "ECC_NIST_EDWARDS25519, SYMMETRIC_DEFAULT, HMAC_224, HMAC_256, HMAC_384, HMAC_512, SM2, "
                    + "ML_DSA_44, ML_DSA_65, ML_DSA_87, ML_KEM_512, ML_KEM_768, ML_KEM_1024]");
        }
        return spec;
    }

    private static final List<String> DATA_KEY_PAIR_SPECS =
            KmsRequestShapes.enumValues("GenerateDataKeyPair", "KeyPairSpec");

    private static String readDataKeyPairSpec(JsonNode request) {
        String spec = JsonNodes.asText(request.path("KeyPairSpec"), null);
        if (spec == null) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull("keyPairSpec"));
        }
        if (!DATA_KEY_PAIR_SPECS.contains(spec)) {
            throw SmithyValidationErrors.validationException("Value '" + spec
                    + "' at 'keyPairSpec' failed to satisfy constraint: Member must satisfy enum value set: "
                    + DATA_KEY_PAIR_SPECS.toString());
        }
        return spec;
    }

    private static Integer readNumberOfBytes(String operation, JsonNode request) {
        JsonNode numberOfBytes = request.path("NumberOfBytes");
        if (!numberOfBytes.isNumber()) {
            return null;
        }
        KmsRequestShapes.Range range = KmsRequestShapes.range(operation, "NumberOfBytes");
        range.require("numberOfBytes", JsonNodes.asInt(numberOfBytes, 0));
        return JsonNodes.asInt(numberOfBytes, 0);
    }

    /**
     * Refuses a {@code value} the pattern botocore's model gives {@code operation}'s {@code member} does not match whole.
     * An empty value is left to the operation's own check.
     */
    private static void validatePattern(String operation, String member, String value) {
        String pattern = KmsRequestShapes.pattern(operation, member);
        if (value != null && !value.isEmpty() && !VendoredPatterns.compile(pattern).matcher(value).matches()) {
            throw SmithyValidationErrors.validationException("Value '" + value + "' at '"
                    + Character.toLowerCase(member.charAt(0)) + member.substring(1)
                    + "' failed to satisfy constraint: Member must satisfy regular expression pattern: " + pattern);
        }
    }

    private static void validateKeyIdMember(JsonNode request, String member) {
        String name = Character.toLowerCase(member.charAt(0)) + member.substring(1);
        JsonNode value = request.path(member);
        if (value.isMissingNode() || value.isNull()) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull(name));
        }
        String keyId = JsonNodes.asText(value);
        String pattern = "Value '" + keyId + "' at '" + name
                + "' failed to satisfy constraint: Member must satisfy regular expression pattern: ^\\p{ASCII}+$";
        if (keyId.isEmpty()) {
            throw SmithyValidationErrors.validationException(List.of("Value '' at '" + name
                    + "' failed to satisfy constraint: Member must have length greater than or equal to 1", pattern));
        }
        if (!keyId.chars().allMatch(c -> c < 128)) {
            throw SmithyValidationErrors.validationException(pattern);
        }
    }

    // KMS hides the value of a sensitive member, even when it is null.
    private static byte[] requireSizedBlob(JsonNode request, String member, boolean sensitive, int max) {
        String name = Character.toLowerCase(member.charAt(0)) + member.substring(1);
        JsonNode value = request.path(member);
        if (value.isMissingNode() || value.isNull()) {
            throw SmithyValidationErrors.validationException("Value " + (sensitive ? "" : "null ")
                    + "at '" + name + "' failed to satisfy constraint: Member must not be null");
        }
        byte[] blob = decodeBlob(request, member);
        KmsService.validateBlobLength(name, blob, max);
        return blob;
    }

    private static String requireKeyId(JsonNode request) {
        String keyId = JsonNodes.asText(request.path("KeyId"), null);
        if (keyId == null || keyId.isBlank()) {
            throw new AwsException("ValidationException", "KeyId is required.", 400);
        }
        return keyId;
    }

    /**
     * A required blob member. {@link #decodeBlob} reads a missing member as an empty blob, which
     * would reach the operation as key material of the wrong length instead of the absent member
     * it actually is.
     */
    private static byte[] requireBlob(JsonNode request, String member) {
        if (!request.path(member).isString()) {
            throw new AwsException("ValidationException", member + " is required.", 400);
        }
        return decodeBlob(request, member);
    }

    private ObjectNode addKeyMetadata(KmsKey k) {
        ObjectNode keyMetadata = objectMapper.createObjectNode();
        keyMetadata.put("AWSAccountId", regionResolver.getAccountId());
        keyMetadata.put("KeyId", k.getKeyId());
        keyMetadata.put("Arn", k.getArn());
        keyMetadata.put("CreationDate", k.getCreationDate());
        keyMetadata.put("Enabled", k.isEnabled());
        keyMetadata.put("Description", k.getDescription() == null ? "" : k.getDescription());
        keyMetadata.put("KeyUsage", k.getKeyUsage().name());
        keyMetadata.put("KeyState", k.getKeyState());
        keyMetadata.put("Origin", k.getOrigin());
        if (k.getExpirationModel() != null) {
            keyMetadata.put("ExpirationModel", k.getExpirationModel());
        }
        if (k.getValidTo() > 0) {
            keyMetadata.put("ValidTo", k.getValidTo());
        }
        keyMetadata.put("KeyManager", k.getKeyManager());
        keyMetadata.put("CustomerMasterKeySpec", k.getKeySpec().name());
        keyMetadata.put("KeySpec", k.getKeySpec().name());
        keyMetadata.put("MultiRegion", k.isMultiRegion());
        if (k.isMultiRegion()) {
            keyMetadata.set("MultiRegionConfiguration", addMultiRegionConfiguration(k));
        }
        addAlgorithms(k, keyMetadata);
        if (k.getDeletionDate() > 0) {
            keyMetadata.put("DeletionDate", k.getDeletionDate());
        }
        return keyMetadata;
    }

    private ObjectNode addMultiRegionConfiguration(KmsKey key) {
        ObjectNode configuration = objectMapper.createObjectNode();
        configuration.put("MultiRegionKeyType", key.getMultiRegionKeyType());

        String primaryRegion = key.getMultiRegionPrimaryRegion();
        KmsKey primary = service.listKeys(primaryRegion).stream()
                .filter(candidate -> candidate.isMultiRegion())
                .filter(candidate -> key.getKeyId().equals(candidate.getKeyId()))
                .filter(candidate -> "PRIMARY".equals(candidate.getMultiRegionKeyType()))
                .findFirst()
                .orElseGet(() -> {
                    KmsKey fallback = new KmsKey();
                    fallback.setArn(regionResolver.buildArn("kms", primaryRegion, "key/" + key.getKeyId()));
                    return fallback;
                });
        ObjectNode primaryKey = configuration.putObject("PrimaryKey");
        primaryKey.put("Arn", primary.getArn());
        primaryKey.put("Region", primaryRegion);

        ArrayNode replicas = configuration.putArray("ReplicaKeys");
        for (KmsKey candidate : service.listAllMultiRegionKeys(key.getKeyId())) {
            if (!"PRIMARY".equals(candidate.getMultiRegionKeyType())) {
                ObjectNode replica = replicas.addObject();
                replica.put("Arn", candidate.getArn());
                replica.put("Region", AwsArnUtils.regionOrDefault(candidate.getArn(), ""));
            }
        }
        return configuration;
    }

    private static void addTags(ArrayNode array, Iterable<Map.Entry<String, String>> tags) {
        for (Map.Entry<String, String> entry : tags) {
            ObjectNode tag = array.addObject();
            tag.put("TagKey", entry.getKey());
            tag.put("TagValue", entry.getValue());
        }
    }

    private ObjectNode errorResponse(String code, String message) {
        ObjectNode error = objectMapper.createObjectNode();
        error.put("__type", code);
        error.put("message", message);
        return error;
    }

    private void addAlgorithms(KmsKey key, ObjectNode response) {
        if (KmsKeyUsage.SIGN_VERIFY == key.getKeyUsage()) {
            ArrayNode signingAlgorithms = response.putArray("SigningAlgorithms");
            key.getKeySpec().getAlgorithm()
                    .stream()
                    .filter(algorithm -> algorithm.getKeyUsage() == KmsKeyUsage.SIGN_VERIFY)
                    .map(KmsKeySpec.Algorithm::getAlgName)
                    .filter(Objects::nonNull)
                    .forEach(signingAlgorithms::add);
        } else if (KmsKeyUsage.ENCRYPT_DECRYPT == key.getKeyUsage()) {
            if (key.getKeySpec().getKeyType() == KmsKeySpec.KeyType.RSA
                || key.getKeySpec().getKeyType() == KmsKeySpec.KeyType.SYMMETRIC) {
                ArrayNode encryptionAlgorithms = response.putArray("EncryptionAlgorithms");
                key.getKeySpec().getAlgorithm()
                        .stream()
                        .filter(algorithm -> algorithm.getKeyUsage() == KmsKeyUsage.ENCRYPT_DECRYPT)
                        .map(KmsKeySpec.Algorithm::getAlgName)
                        .filter(Objects::nonNull)
                        .forEach(encryptionAlgorithms::add);
            }
        } else if (KmsKeyUsage.GENERATE_VERIFY_MAC == key.getKeyUsage()
                && key.getKeySpec().getKeyType() == KmsKeySpec.KeyType.HMAC) {
                    response.putArray("MacAlgorithms").add(key.getKeySpec().getAlgorithm().getFirst().getAlgName());
        } else if (KmsKeyUsage.KEY_AGREEMENT == key.getKeyUsage()) {
            ArrayNode keyAgreementAlgorithms = response.putArray("KeyAgreementAlgorithms");
            KmsRequestShapes.enumValues("DeriveSharedSecret", "KeyAgreementAlgorithm")
                    .forEach(keyAgreementAlgorithms::add);
        } else if (KmsKeyUsage.ENCAPSULATE_DECAPSULATE == key.getKeyUsage()) {
            ArrayNode encapsulationAlgorithms = response.putArray("EncapsulationAlgorithms");
            KmsRequestShapes.enumValues("Encapsulate", "EncapsulationAlgorithm").forEach(encapsulationAlgorithms::add);
        }
    }
}
