package io.floci.aws.services.lambdamicrovms;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.lambdamicrovms.LambdaMicrovmsService.BuildSpec;
import io.floci.aws.services.lambdamicrovms.LambdaMicrovmsService.Microvm;
import io.floci.aws.services.lambdamicrovms.LambdaMicrovmsService.MicrovmBuild;
import io.floci.aws.services.lambdamicrovms.LambdaMicrovmsService.MicrovmImage;
import io.floci.aws.services.lambdamicrovms.LambdaMicrovmsService.MicrovmImageVersion;
import io.floci.aws.services.lambdamicrovms.LambdaMicrovmsService.RunSettings;
import io.floci.aws.services.lambdamicrovms.LambdaMicrovmsService.RuntimeSettings;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AWS Lambda MicroVMs control plane ("Lambda Microvms", apiVersion 2025-09-09,
 * rest-json, signs as {@code lambda}). Images with a converging version/build
 * lifecycle, the managed base-image catalog, and basic MicroVM CRUD.
 *
 * <p>Routes live under the {@code /2025-09-09} prefix and collide with nothing
 * the classic Lambda controllers serve. Registered under the lambda service
 * descriptor because requests sign as {@code lambda}.</p>
 */
@Path("/2025-09-09")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class LambdaMicrovmsController {

    /**
     * The memory tier an image gets when the request names none. The service
     * reports {@code resources} on the create response even though nothing in
     * the request or in the CloudFormation resource type sets it.
     */
    private static final int DEFAULT_MEMORY_MIB = 2048;

    /**
     * Snapshot sizes as recorded from a real build. An emulator cannot produce
     * true sizes, and a client that reads them wants plausible magnitudes
     * rather than zeros.
     */
    private static final long CODE_INSTALL_SIZE_BYTES = 186400768L;
    private static final long DISK_SNAPSHOT_SIZE_BYTES = 25600000L;
    private static final long MEMORY_SNAPSHOT_SIZE_BYTES = 609087488L;

    private final LambdaMicrovmsService service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public LambdaMicrovmsController(LambdaMicrovmsService service,
                                    RegionResolver regionResolver,
                                    ObjectMapper objectMapper) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    // ---------------------------------------------------------------- images

    @POST
    @Path("/microvm-images")
    public Response createMicrovmImage(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = parse(body);
        LambdaMicrovmRequestShapes.check("CreateMicrovmImage", request);
        JsonNode codeArtifact = request.path("codeArtifact");
        MicrovmImage image = service.createImage(
                region,
                regionResolver.getAccountId(),
                text(request, "name"),
                text(request, "baseImageArn"),
                text(request, "buildRoleArn"),
                codeArtifact.isMissingNode() ? null : text(codeArtifact, "uri"),
                text(request, "description"), text(request, "baseImageVersion"), runtimeSettings(request),
                mapMember(request, "tags"), text(request, "kmsKeyIdentifier"));
        return Response.status(201).entity(imageNode(image, ImageShape.CREATE)).build();
    }

    @GET
    @Path("/microvm-images")
    public Response listMicrovmImages(@Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        for (MicrovmImage image : service.listImages(region)) {
            items.add(imageNode(image, ImageShape.LIST));
        }
        root.putNull("nextToken");
        return Response.ok(root).build();
    }

    @GET
    @Path("/microvm-images/{imageIdentifier}")
    public Response getMicrovmImage(@Context HttpHeaders headers,
                                    @PathParam("imageIdentifier") String imageIdentifier) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(imageNode(service.getImage(region, imageIdentifier), ImageShape.GET)).build();
    }

    @PUT
    @Path("/microvm-images/{imageIdentifier}")
    public Response updateMicrovmImage(@Context HttpHeaders headers,
                                       @PathParam("imageIdentifier") String imageIdentifier,
                                       String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = parse(body);
        LambdaMicrovmRequestShapes.check("UpdateMicrovmImage", request);
        JsonNode updArtifact = request.path("codeArtifact");
        // Read the active version before the update mints a new one.
        String activeBefore = service.getImage(region, imageIdentifier).latestActiveImageVersion;
        MicrovmImage image = service.updateImage(region, imageIdentifier,
                text(request, "baseImageArn"), text(request, "buildRoleArn"),
                updArtifact.isMissingNode() ? null : text(updArtifact, "uri"),
                text(request, "description"), text(request, "baseImageVersion"), runtimeSettings(request),
                text(request, "kmsKeyIdentifier"));
        return Response.ok(imageNode(image, ImageShape.UPDATE, activeBefore)).build();
    }

    @DELETE
    @Path("/microvm-images/{imageIdentifier}")
    public Response deleteMicrovmImage(@Context HttpHeaders headers,
                                       @PathParam("imageIdentifier") String imageIdentifier) {
        String region = regionResolver.resolveRegion(headers);
        MicrovmImage deleted = service.getImage(region, imageIdentifier);
        service.deleteImage(region, imageIdentifier);
        // Recorded live: the delete response carries the ARN and DELETING state.
        ObjectNode node = objectMapper.createObjectNode();
        node.put("imageIdentifier", deleted.imageArn);
        node.put("state", "DELETING");
        return Response.ok(node).build();
    }

    // -------------------------------------------------------------- versions

    @GET
    @Path("/microvm-images/{imageIdentifier}/versions")
    public Response listVersions(@Context HttpHeaders headers,
                                 @PathParam("imageIdentifier") String imageIdentifier) {
        String region = regionResolver.resolveRegion(headers);
        MicrovmImage image = service.getImage(region, imageIdentifier);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        for (MicrovmImageVersion version : image.versions) {
            items.add(versionNode(image, version));
        }
        root.putNull("nextToken");
        return Response.ok(root).build();
    }

    @GET
    @Path("/microvm-images/{imageIdentifier}/versions/{imageVersion}")
    public Response getVersion(@Context HttpHeaders headers,
                               @PathParam("imageIdentifier") String imageIdentifier,
                               @PathParam("imageVersion") String imageVersion) {
        String region = regionResolver.resolveRegion(headers);
        MicrovmImage image = service.getImage(region, imageIdentifier);
        return Response.ok(versionNode(image, service.getVersion(region, imageIdentifier, imageVersion))).build();
    }

    @PATCH
    @Path("/microvm-images/{imageIdentifier}/versions/{imageVersion}")
    public Response updateVersion(@Context HttpHeaders headers,
                                  @PathParam("imageIdentifier") String imageIdentifier,
                                  @PathParam("imageVersion") String imageVersion,
                                  String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = parse(body);
        MicrovmImage image = service.getImage(region, imageIdentifier);
        MicrovmImageVersion version = service.updateVersionStatus(
                region, imageIdentifier, imageVersion, text(request, "status"));
        return Response.ok(versionNode(image, version)).build();
    }

    @DELETE
    @Path("/microvm-images/{imageIdentifier}/versions/{imageVersion}")
    public Response deleteVersion(@Context HttpHeaders headers,
                                  @PathParam("imageIdentifier") String imageIdentifier,
                                  @PathParam("imageVersion") String imageVersion) {
        String region = regionResolver.resolveRegion(headers);
        MicrovmImage image = service.getImage(region, imageIdentifier);
        service.deleteVersion(region, imageIdentifier, imageVersion);
        // Recorded: the delete echoes what it is deleting, in DELETING.
        ObjectNode node = objectMapper.createObjectNode();
        node.put("imageIdentifier", image.imageArn);
        node.put("imageVersion", imageVersion);
        node.put("state", "DELETING");
        return Response.ok(node).build();
    }

    // ---------------------------------------------------------------- builds

    @GET
    @Path("/microvm-images/{imageIdentifier}/versions/{imageVersion}/builds")
    public Response listBuilds(@Context HttpHeaders headers,
                               @PathParam("imageIdentifier") String imageIdentifier,
                               @PathParam("imageVersion") String imageVersion) {
        String region = regionResolver.resolveRegion(headers);
        MicrovmImage image = service.getImage(region, imageIdentifier);
        MicrovmImageVersion version = service.getVersion(region, imageIdentifier, imageVersion);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        for (MicrovmBuild build : version.builds) {
            items.add(buildNode(image, version, build));
        }
        root.putNull("nextToken");
        return Response.ok(root).build();
    }

    @GET
    @Path("/microvm-images/{imageIdentifier}/versions/{imageVersion}/builds/{buildId}")
    public Response getBuild(@Context HttpHeaders headers,
                             @PathParam("imageIdentifier") String imageIdentifier,
                             @PathParam("imageVersion") String imageVersion,
                             @PathParam("buildId") String buildId) {
        String region = regionResolver.resolveRegion(headers);
        MicrovmImage image = service.getImage(region, imageIdentifier);
        MicrovmImageVersion version = service.getVersion(region, imageIdentifier, imageVersion);
        MicrovmBuild build = version.builds.stream()
                .filter(b -> b.buildId.equals(buildId))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "MicroVM image build not found: " + buildId, 404));
        return Response.ok(buildNode(image, version, build, true)).build();
    }

    // -------------------------------------------------------- managed images

    @GET
    @Path("/managed-microvm-images")
    public Response listManagedImages(@Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(catalogNode(service.listManagedImages(region))).build();
    }

    @GET
    @Path("/managed-microvm-images/{imageIdentifier}/versions")
    public Response listManagedImageVersions(@Context HttpHeaders headers,
                                             @PathParam("imageIdentifier") String imageIdentifier) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(catalogNode(service.listManagedImageVersions(region, imageIdentifier))).build();
    }

    // ------------------------------------------------------------------- vms

    @POST
    @Path("/microvms")
    public Response runMicrovm(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = parse(body);
        LambdaMicrovmRequestShapes.check("RunMicrovm", request);
        Microvm vm = service.runMicrovm(region, regionResolver.getAccountId(),
                text(request, "imageIdentifier"), runSettings(request));
        return Response.ok(vmNode(vm)).build();
    }

    @GET
    @Path("/microvms")
    public Response listMicrovms(@Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        for (Microvm vm : service.listMicrovms(region)) {
            items.add(vmSummaryNode(vm));
        }
        root.putNull("nextToken");
        return Response.ok(root).build();
    }

    @GET
    @Path("/microvms/{microvmIdentifier}")
    public Response getMicrovm(@Context HttpHeaders headers,
                               @PathParam("microvmIdentifier") String microvmIdentifier) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(vmNode(service.getMicrovm(region, microvmIdentifier))).build();
    }

    @DELETE
    @Path("/microvms/{microvmIdentifier}")
    public Response terminateMicrovm(@Context HttpHeaders headers,
                                     @PathParam("microvmIdentifier") String microvmIdentifier) {
        String region = regionResolver.resolveRegion(headers);
        service.terminateMicrovm(region, microvmIdentifier);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    // ------------------------------------------------------------- rendering

    /**
     * The four shapes an image is returned in. The module previously modelled
     * two through a boolean; the live service has four, and they differ by
     * more than one member each.
     *
     * <p>{@code CREATE} and {@code UPDATE} return full detail and differ only
     * in the state they claim and in tags — create sends tags as null, update
     * omits the member. {@code GET} is a much smaller summary carrying tags as
     * an object, and {@code LIST} is smaller again, without tags or
     * updatedAt.</p>
     */
    private enum ImageShape { CREATE, UPDATE, GET, LIST }

    private ObjectNode imageNode(MicrovmImage image, ImageShape shape) {
        return imageNode(image, shape, null);
    }

    /**
     * @param activeBeforeUpdate the version that was active before an update
     *                           minted a new one. An update reports it rather
     *                           than the version it just created, because the
     *                           new one is not built yet at the moment the PUT
     *                           answers.
     */
    private ObjectNode imageNode(MicrovmImage image, ImageShape shape, String activeBeforeUpdate) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("name", image.name);
        node.put("imageArn", image.imageArn);
        node.put("createdAt", EpochSeconds.fromInstant(image.createdAt));

        boolean detail = shape == ImageShape.CREATE || shape == ImageShape.UPDATE;
        // A mutation reports the state it is entering, not the one it left.
        switch (shape) {
            case CREATE -> node.put("state", "CREATING");
            case UPDATE -> node.put("state", "UPDATING");
            default -> node.put("state", image.state);
        }

        // Builds converge instantly here, so an image has an active version the
        // moment it exists. A mutation response must not say the version it is
        // creating is already active: it reports a transitional state, and a
        // body claiming CREATING or UPDATING while naming that version as
        // active contradicts itself. A reconciler reading it would launch a
        // MicroVM off a version that, against the live service, does not exist
        // yet. Create therefore reports null and update reports whatever was
        // active before it ran.
        String active = switch (shape) {
            case CREATE -> null;
            case UPDATE -> activeBeforeUpdate;
            default -> image.latestActiveImageVersion;
        };
        if (active == null) {
            node.putNull("latestActiveImageVersion");
        } else {
            node.put("latestActiveImageVersion", active);
        }
        node.putNull("latestFailedImageVersion");

        // updatedAt is on everything but the list item.
        if (shape != ImageShape.LIST) {
            node.put("updatedAt", EpochSeconds.fromInstant(image.updatedAt));
        }

        if (detail) {
            if (image.description == null) {
                node.putNull("description");
            } else {
                node.put("description", image.description);
            }
            node.put("baseImageArn", image.baseImageArn);
            node.put("baseImageVersion", image.baseImageVersion);
            node.put("buildRoleArn", image.buildRoleArn);
            node.putObject("codeArtifact").put("uri", image.codeArtifactUri);
            node.put("imageVersion", image.versions.get(image.versions.size() - 1).imageVersion);
            putKmsKey(node, image.kmsKeyIdentifier);
            // Neither is settable — not by the request, not by the
            // CloudFormation resource type. The service fills them in.
            node.putArray("resources").addObject().put("minimumMemoryInMiB", DEFAULT_MEMORY_MIB);
            putRuntimeSettings(node, regionOf(image.imageArn), image.runtimeSettings);
        }

        // Create sends tags as null, Get sends an object, Update omits the
        // member and List does too. The asymmetry is the service's.
        if (shape == ImageShape.CREATE) {
            node.putNull("tags");
        } else if (shape == ImageShape.GET) {
            ObjectNode tags = node.putObject("tags");
            service.snapshotTags(image.tags).forEach(tags::put);
        }
        return node;
    }

    private ObjectNode versionNode(MicrovmImage image, MicrovmImageVersion version) {
        // Older records have no snapshot, so only their parent's last known inputs remain available.
        BuildSpec buildSpec = version.buildSpec != null ? version.buildSpec : BuildSpec.from(image);
        ObjectNode node = objectMapper.createObjectNode();
        node.put("imageArn", image.imageArn);
        node.put("imageVersion", version.imageVersion);
        node.put("state", version.state);
        node.put("status", version.status);
        node.put("createdAt", EpochSeconds.fromInstant(version.createdAt));
        node.put("updatedAt", EpochSeconds.fromInstant(
                version.updatedAt != null ? version.updatedAt : version.createdAt));
        node.put("baseImageArn", buildSpec.baseImageArn());
        node.put("baseImageVersion", buildSpec.baseImageVersion());
        node.put("buildRoleArn", buildSpec.buildRoleArn());
        node.putObject("codeArtifact").put("uri", buildSpec.codeArtifactUri());
        putKmsKey(node, buildSpec.kmsKeyIdentifier());
        // A version's description is its own and nothing sets it. It stays null
        // even once the parent image has one, which is why it cannot simply be
        // read off the image.
        node.putNull("description");
        node.putNull("stateReason");
        // A version sends tags as null, unlike the image Get which sends an
        // object. Recorded.
        node.putNull("tags");
        node.putArray("resources").addObject().put("minimumMemoryInMiB", DEFAULT_MEMORY_MIB);
        putRuntimeSettings(node, regionOf(image.imageArn),
                version.runtimeSettings != null ? version.runtimeSettings : RuntimeSettings.defaults());
        return node;
    }

    private RuntimeSettings runtimeSettings(JsonNode request) {
        JsonNode logging = request.path("logging");
        List<String> architectures = new ArrayList<>();
        for (JsonNode cpu : request.path("cpuConfigurations")) {
            architectures.add(JsonNodes.asText(cpu.path("architecture")));
        }
        return new RuntimeSettings(
                request.hasNonNull("egressNetworkConnectors")
                        ? listMember(request, "egressNetworkConnectors") : null,
                text(logging.path("cloudWatch"), "logGroup"), logging.hasNonNull("disabled"),
                mapMember(request, "environmentVariables"),
                listMember(request, "additionalOsCapabilities"), architectures);
    }

    private Map<String, String> mapMember(JsonNode request, String name) {
        return request.hasNonNull(name)
                ? objectMapper.convertValue(request.get(name), new TypeReference<Map<String, String>>() {}) : Map.of();
    }

    private List<String> listMember(JsonNode request, String name) {
        return request.hasNonNull(name)
                ? objectMapper.convertValue(request.get(name), new TypeReference<List<String>>() {}) : List.of();
    }

    private void putRuntimeSettings(ObjectNode node, String region, RuntimeSettings settings) {
        putConnectors(node.putArray("egressNetworkConnectors"), settings.egressNetworkConnectors(), region,
                "INTERNET_EGRESS");
        if (settings.loggingDisabled()) {
            node.putObject("logging").putObject("disabled");
        } else if (settings.logGroup() != null) {
            node.putObject("logging").putObject("cloudWatch").put("logGroup", settings.logGroup());
        }
        if (!settings.environmentVariables().isEmpty()) {
            ObjectNode environment = node.putObject("environmentVariables");
            settings.environmentVariables().forEach(environment::put);
        }
        if (!settings.additionalOsCapabilities().isEmpty()) {
            ArrayNode capabilities = node.putArray("additionalOsCapabilities");
            settings.additionalOsCapabilities().forEach(capabilities::add);
        }
        if (!settings.architectures().isEmpty()) {
            ArrayNode cpus = node.putArray("cpuConfigurations");
            settings.architectures().forEach(architecture -> cpus.addObject().put("architecture", architecture));
        }
    }

    private ObjectNode buildNode(MicrovmImage image, MicrovmImageVersion version, MicrovmBuild build) {
        return buildNode(image, version, build, false);
    }

    /**
     * @param withSnapshot Get carries a snapshotBuild breakdown that the list
     *                     item does not.
     */
    private ObjectNode buildNode(MicrovmImage image, MicrovmImageVersion version,
                                 MicrovmBuild build, boolean withSnapshot) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("buildId", build.buildId);
        node.put("buildState", build.buildState);
        node.put("architecture", "ARM_64");
        node.put("chipset", "GRAVITON");
        node.put("chipsetGeneration", build.chipsetGeneration);
        node.put("imageArn", image.imageArn);
        node.put("imageVersion", version.imageVersion);
        node.put("createdAt", EpochSeconds.fromInstant(build.createdAt));
        node.putNull("stateReason");
        node.putNull("terminationReasonCode");
        if (withSnapshot) {
            ObjectNode snapshot = node.putObject("snapshotBuild");
            snapshot.put("codeInstallSizeInBytes", CODE_INSTALL_SIZE_BYTES);
            snapshot.put("diskSnapshotSizeInBytes", DISK_SNAPSHOT_SIZE_BYTES);
            snapshot.put("memorySnapshotSizeInBytes", MEMORY_SNAPSHOT_SIZE_BYTES);
        }
        return node;
    }

    /**
     * Region segment of an ARN: {@code arn:aws:lambda:<region>:<account>:...}.
     * Read back off the image rather than from the request, so a response
     * cannot name a different region than the resource it describes.
     */
    private static String regionOf(String arn) {
        return AwsArnUtils.regionOrDefault(arn, "");
    }

    /**
     * The list item is a five-member summary, not the detail node. An emulator
     * returning the full node passes a naive check and still diverges: a client
     * reading a member off a list entry that the service never sends there
     * works against the emulator and breaks against AWS.
     */
    private ObjectNode vmSummaryNode(Microvm vm) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("microvmId", vm.microvmId);
        node.put("state", vm.state);
        node.put("imageArn", vm.imageArn);
        node.put("imageVersion", vm.imageVersion);
        node.put("startedAt", EpochSeconds.fromInstant(vm.startedAt));
        return node;
    }

    private RunSettings runSettings(JsonNode request) {
        JsonNode idle = request.path("idlePolicy");
        return new RunSettings(text(request, "imageVersion"), text(request, "executionRoleArn"),
                listMember(request, "ingressNetworkConnectors"), listMember(request, "egressNetworkConnectors"),
                integerMember(request, "maximumDurationInSeconds"),
                idle.hasNonNull("autoResumeEnabled") ? idle.get("autoResumeEnabled").booleanValue(false) : null,
                integerMember(idle, "maxIdleDurationSeconds"), integerMember(idle, "suspendedDurationSeconds"),
                text(request, "kmsKeyIdentifier"));
    }

    /** The customer managed key a request named, as it named it; a resource with an AWS owned key has none. */
    private static void putKmsKey(ObjectNode node, String kmsKeyIdentifier) {
        if (kmsKeyIdentifier != null) {
            node.put("kmsKeyIdentifier", kmsKeyIdentifier);
        }
    }

    private static Integer integerMember(JsonNode request, String name) {
        return request.hasNonNull(name) ? JsonNodes.intValue(request.get(name)) : null;
    }

    private static void putConnectors(ArrayNode node, List<String> connectors, String region, String defaultName) {
        if (connectors == null || connectors.isEmpty()) {
            node.add(AwsArnUtils.Arn.of("lambda", region, "aws",
                    "network-connector:aws-network-connector:" + defaultName).toString());
        } else {
            connectors.forEach(node::add);
        }
    }

    private ObjectNode vmNode(Microvm vm) {
        // Field set and defaults mirror the recorded live responses: managed
        // default connectors, the 8h maximumDurationInSeconds, and null-valued
        // members present rather than omitted.
        ObjectNode node = objectMapper.createObjectNode();
        node.put("microvmId", vm.microvmId);
        node.put("state", vm.state);
        node.put("imageArn", vm.imageArn);
        node.put("imageVersion", vm.imageVersion);
        node.put("endpoint", vm.endpoint);
        RunSettings settings = vm.runSettings != null
                ? vm.runSettings : RunSettings.defaults();
        node.put("maximumDurationInSeconds", settings.maximumDurationInSeconds() != null
                ? settings.maximumDurationInSeconds() : 28800);
        String region = regionOf(vm.imageArn);
        putConnectors(node.putArray("egressNetworkConnectors"), settings.egressNetworkConnectors(), region,
                "INTERNET_EGRESS");
        putConnectors(node.putArray("ingressNetworkConnectors"), settings.ingressNetworkConnectors(), region,
                "HTTP_INGRESS");
        node.put("executionRoleArn", settings.executionRoleArn());
        putKmsKey(node, settings.kmsKeyIdentifier());
        if (settings.autoResumeEnabled() == null) {
            node.putNull("idlePolicy");
        } else {
            node.putObject("idlePolicy").put("autoResumeEnabled", settings.autoResumeEnabled())
                    .put("maxIdleDurationSeconds", settings.maxIdleDurationSeconds())
                    .put("suspendedDurationSeconds", settings.suspendedDurationSeconds());
        }
        node.putNull("terminationReasonCode");
        if (vm.stateReason == null) {
            node.putNull("stateReason");
        } else {
            node.put("stateReason", vm.stateReason);
        }
        node.put("startedAt", EpochSeconds.fromInstant(vm.startedAt));
        if (vm.terminatedAt == null) {
            node.putNull("terminatedAt");
        } else {
            node.put("terminatedAt", EpochSeconds.fromInstant(vm.terminatedAt));
        }
        return node;
    }

    private ObjectNode catalogNode(List<Map<String, Object>> entries) {
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("items");
        for (Map<String, Object> entry : entries) {
            ObjectNode node = items.addObject();
            entry.forEach((k, v) -> {
                if (v instanceof Double d) {
                    node.put(k, d);
                } else {
                    node.put(k, String.valueOf(v));
                }
            });
        }
        root.putNull("nextToken");
        return root;
    }

    private JsonNode parse(String body) {
        try {
            return objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw new AwsException("ValidationException", "Malformed request body", 400);
        }
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }
}
