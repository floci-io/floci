package io.floci.aws.services.rolesanywhere;

import io.floci.aws.core.common.JsonErrorResponseUtils;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.services.iam.ServiceRoleSessions;
import io.floci.aws.services.rolesanywhere.RolesAnywhereSessionService.CreatedSession;
import io.floci.aws.services.rolesanywhere.X509RequestSignature.SignedRequest;
import io.floci.aws.services.rolesanywhere.model.AttributeMapping;
import io.floci.aws.services.rolesanywhere.model.CredentialSummary;
import io.floci.aws.services.rolesanywhere.model.Crl;
import io.floci.aws.services.rolesanywhere.model.InstanceProperty;
import io.floci.aws.services.rolesanywhere.model.MappingRule;
import io.floci.aws.services.rolesanywhere.model.NotificationSettingDetail;
import io.floci.aws.services.rolesanywhere.model.Profile;
import io.floci.aws.services.rolesanywhere.model.Source;
import io.floci.aws.services.rolesanywhere.model.SourceData;
import io.floci.aws.services.rolesanywhere.model.Subject;
import io.floci.aws.services.rolesanywhere.model.TipConfiguration;
import io.floci.aws.services.rolesanywhere.model.TrustAnchor;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpServerRequest;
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
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * IAM Roles Anywhere REST JSON routes, mounted under {@link RolesAnywhereRouteFilter#INTERNAL_PREFIX}: the control
 * plane and {@code CreateSession}, the one data plane operation.
 */
@Path(RolesAnywhereRouteFilter.INTERNAL_PREFIX)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class RolesAnywhereController {

    private final RolesAnywhereService service;
    private final RolesAnywhereSessionService sessionService;
    private final CurrentVertxRequest currentRequest;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public RolesAnywhereController(RolesAnywhereService service, RolesAnywhereSessionService sessionService,
                                   CurrentVertxRequest currentRequest, RegionResolver regionResolver,
                                   ObjectMapper objectMapper) {
        this.service = service;
        this.sessionService = sessionService;
        this.currentRequest = currentRequest;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    /**
     * Signed with an X.509 certificate, over the request as it arrived: its path before
     * {@link RolesAnywhereRouteFilter} moved it, its query, headers and body unread.
     */
    @POST
    @Path("/sessions")
    public Response createSession(byte[] body) {
        HttpServerRequest request = currentRequest.getCurrent().request();
        byte[] payload = body == null ? new byte[0] : body;
        SignedRequest signed = new SignedRequest(request.method().name(), request.path(), request.query(),
                name -> headerValue(request, name), payload);
        CreatedSession created = sessionService.createSession(signed,
                readTree(new String(payload, StandardCharsets.UTF_8)));
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("credentialSet").add(credentialSetNode(created));
        response.put("subjectArn", created.subjectArn());
        return Response.status(Response.Status.CREATED).entity(response).build();
    }

    private static String headerValue(HttpServerRequest request, String name) {
        if ("host".equals(name)) {
            return RequestHost.of(request);
        }
        List<String> values = request.headers().getAll(name);
        return values.isEmpty() ? null : String.join(",", values);
    }

    // --------------------------------------------------------- trust anchors

    @POST
    @Path("/trustanchors")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createTrustAnchor(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        TrustAnchor anchor = service.createTrustAnchor(readTree(body), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("trustAnchor", trustAnchorNode(anchor));
        return Response.status(Response.Status.CREATED).entity(response).build();
    }

    @GET
    @Path("/trustanchor/{trustAnchorId}")
    public Response getTrustAnchor(@PathParam("trustAnchorId") String trustAnchorId,
                                   @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("trustAnchor", trustAnchorNode(service.getTrustAnchor(trustAnchorId, region)));
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/trustanchor/{trustAnchorId}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateTrustAnchor(@PathParam("trustAnchorId") String trustAnchorId,
                                      @Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("trustAnchor", trustAnchorNode(
                service.updateTrustAnchor(trustAnchorId, readTree(body), region)));
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/trustanchor/{trustAnchorId}")
    public Response deleteTrustAnchor(@PathParam("trustAnchorId") String trustAnchorId,
                                      @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("trustAnchor", trustAnchorNode(service.deleteTrustAnchor(trustAnchorId, region)));
        return Response.ok(response).build();
    }

    @POST
    @Path("/trustanchor/{trustAnchorId}/enable")
    public Response enableTrustAnchor(@PathParam("trustAnchorId") String trustAnchorId,
                                      @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("trustAnchor", trustAnchorNode(service.enableTrustAnchor(trustAnchorId, region)));
        return Response.ok(response).build();
    }

    @POST
    @Path("/trustanchor/{trustAnchorId}/disable")
    public Response disableTrustAnchor(@PathParam("trustAnchorId") String trustAnchorId,
                                       @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("trustAnchor", trustAnchorNode(service.disableTrustAnchor(trustAnchorId, region)));
        return Response.ok(response).build();
    }

    @GET
    @Path("/trustanchors")
    public Response listTrustAnchors(@Context HttpHeaders headers,
                                     @QueryParam("pageSize") Integer pageSize,
                                     @QueryParam("nextToken") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        RolesAnywhereService.Page<TrustAnchor> page = service.listTrustAnchors(region, pageSize, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("trustAnchors");
        for (TrustAnchor anchor : page.items()) {
            items.add(trustAnchorNode(anchor));
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/put-notifications-settings")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response putNotificationSettings(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("trustAnchor", trustAnchorNode(service.putNotificationSettings(readTree(body), region)));
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/reset-notifications-settings")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response resetNotificationSettings(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("trustAnchor", trustAnchorNode(service.resetNotificationSettings(readTree(body), region)));
        return Response.ok(response).build();
    }

    // -------------------------------------------------------------- profiles

    @POST
    @Path("/profiles")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createProfile(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        Profile profile = service.createProfile(readTree(body), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("profile", profileNode(profile));
        return Response.status(Response.Status.CREATED).entity(response).build();
    }

    @GET
    @Path("/profile/{profileId}")
    public Response getProfile(@PathParam("profileId") String profileId,
                               @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("profile", profileNode(service.getProfile(profileId, region)));
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/profile/{profileId}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateProfile(@PathParam("profileId") String profileId,
                                  @Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("profile", profileNode(service.updateProfile(profileId, readTree(body), region)));
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/profile/{profileId}")
    public Response deleteProfile(@PathParam("profileId") String profileId,
                                  @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("profile", profileNode(service.deleteProfile(profileId, region)));
        return Response.ok(response).build();
    }

    @POST
    @Path("/profile/{profileId}/enable")
    public Response enableProfile(@PathParam("profileId") String profileId,
                                  @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("profile", profileNode(service.enableProfile(profileId, region)));
        return Response.ok(response).build();
    }

    @POST
    @Path("/profile/{profileId}/disable")
    public Response disableProfile(@PathParam("profileId") String profileId,
                                   @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("profile", profileNode(service.disableProfile(profileId, region)));
        return Response.ok(response).build();
    }

    @GET
    @Path("/profiles")
    public Response listProfiles(@Context HttpHeaders headers,
                                 @QueryParam("pageSize") Integer pageSize,
                                 @QueryParam("nextToken") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        RolesAnywhereService.Page<Profile> page = service.listProfiles(region, pageSize, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("profiles");
        for (Profile profile : page.items()) {
            items.add(profileNode(profile));
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @PUT
    @Path("/profiles/{profileId}/mappings")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response putAttributeMapping(@PathParam("profileId") String profileId,
                                        @Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("profile", profileNode(service.putAttributeMapping(profileId, readTree(body), region)));
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/profiles/{profileId}/mappings")
    public Response deleteAttributeMapping(@PathParam("profileId") String profileId,
                                           @QueryParam("certificateField") String certificateField,
                                           @QueryParam("specifiers") List<String> specifiers,
                                           @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("profile", profileNode(
                service.deleteAttributeMapping(profileId, certificateField, specifiers, region)));
        return Response.ok(response).build();
    }

    // ------------------------------------------------------------------ crls

    @POST
    @Path("/crls")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response importCrl(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        Crl crl = service.importCrl(readTree(body), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("crl", crlNode(crl));
        return Response.status(Response.Status.CREATED).entity(response).build();
    }

    @GET
    @Path("/crl/{crlId}")
    public Response getCrl(@PathParam("crlId") String crlId, @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("crl", crlNode(service.getCrl(crlId, region)));
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/crl/{crlId}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateCrl(@PathParam("crlId") String crlId,
                              @Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("crl", crlNode(service.updateCrl(crlId, readTree(body), region)));
        return Response.ok(response).build();
    }

    @DELETE
    @Path("/crl/{crlId}")
    public Response deleteCrl(@PathParam("crlId") String crlId, @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("crl", crlNode(service.deleteCrl(crlId, region)));
        return Response.ok(response).build();
    }

    @POST
    @Path("/crl/{crlId}/enable")
    public Response enableCrl(@PathParam("crlId") String crlId, @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("crl", crlNode(service.enableCrl(crlId, region)));
        return Response.ok(response).build();
    }

    @POST
    @Path("/crl/{crlId}/disable")
    public Response disableCrl(@PathParam("crlId") String crlId, @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("crl", crlNode(service.disableCrl(crlId, region)));
        return Response.ok(response).build();
    }

    @GET
    @Path("/crls")
    public Response listCrls(@Context HttpHeaders headers,
                             @QueryParam("pageSize") Integer pageSize,
                             @QueryParam("nextToken") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        RolesAnywhereService.Page<Crl> page = service.listCrls(region, pageSize, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("crls");
        for (Crl crl : page.items()) {
            items.add(crlNode(crl));
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    // -------------------------------------------------------------- subjects

    @GET
    @Path("/subject/{subjectId}")
    public Response getSubject(@PathParam("subjectId") String subjectId, @Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("subject", subjectDetailNode(service.getSubject(subjectId, region)));
        return Response.ok(response).build();
    }

    @GET
    @Path("/subjects")
    public Response listSubjects(@Context HttpHeaders headers,
                                 @QueryParam("pageSize") Integer pageSize,
                                 @QueryParam("nextToken") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        RolesAnywhereService.Page<Subject> page = service.listSubjects(region, pageSize, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("subjects");
        for (Subject subject : page.items()) {
            items.add(subjectSummaryNode(subject));
        }
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    // ------------------------------------------------------------------ tags

    @GET
    @Path("/ListTagsForResource")
    public Response listTagsForResource(@QueryParam("resourceArn") String resourceArn) {
        Map<String, String> tags = service.listTagsForResource(resourceArn);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode array = response.putArray("tags");
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            ObjectNode tag = array.addObject();
            tag.put("key", entry.getKey());
            tag.put("value", entry.getValue());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/TagResource")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response tagResource(String body) {
        JsonNode root = readTree(body);
        String resourceArn = root.has("resourceArn") && !root.get("resourceArn").isNull()
                ? root.get("resourceArn").asString()
                : null;
        service.tagResource(resourceArn, root.get("tags"));
        return Response.status(Response.Status.CREATED).entity(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/UntagResource")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response untagResource(String body) {
        JsonNode root = readTree(body);
        String resourceArn = root.has("resourceArn") && !root.get("resourceArn").isNull()
                ? root.get("resourceArn").asString()
                : null;
        List<String> tagKeys = new ArrayList<>();
        if (root.has("tagKeys") && root.get("tagKeys").isArray()) {
            for (JsonNode keyNode : root.get("tagKeys")) {
                tagKeys.add(keyNode.asString());
            }
        }
        service.untagResource(resourceArn, tagKeys);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    // --------------------------------------------------------- serialization

    private ObjectNode trustAnchorNode(TrustAnchor anchor) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("trustAnchorId", anchor.getTrustAnchorId());
        node.put("trustAnchorArn", anchor.getTrustAnchorArn());
        node.put("name", anchor.getName());
        node.put("enabled", anchor.isEnabled());
        node.put("createdAt", anchor.getCreatedAt());
        node.put("updatedAt", anchor.getUpdatedAt());
        if (anchor.getAliasName() != null) {
            node.put("aliasName", anchor.getAliasName());
        }
        if (anchor.getAliasArn() != null) {
            node.put("aliasArn", anchor.getAliasArn());
        }
        if (anchor.getPreviousAliasName() != null) {
            node.put("previousAliasName", anchor.getPreviousAliasName());
        }
        if (anchor.getCrlDpRevocationEnabled() != null) {
            node.put("crlDpRevocationEnabled", anchor.getCrlDpRevocationEnabled());
        }
        if (anchor.getSource() != null) {
            Source source = anchor.getSource();
            ObjectNode sourceNode = node.putObject("source");
            sourceNode.put("sourceType", source.getSourceType());
            if (source.getSourceData() != null) {
                SourceData data = source.getSourceData();
                ObjectNode dataNode = sourceNode.putObject("sourceData");
                if (data.getX509CertificateData() != null) {
                    dataNode.put("x509CertificateData", data.getX509CertificateData());
                }
                if (data.getAcmPcaArn() != null) {
                    dataNode.put("acmPcaArn", data.getAcmPcaArn());
                }
            }
        }
        ArrayNode settings = node.putArray("notificationSettings");
        for (NotificationSettingDetail detail : anchor.getNotificationSettings()) {
            ObjectNode settingNode = settings.addObject();
            settingNode.put("enabled", detail.isEnabled());
            settingNode.put("event", detail.getEvent());
            if (detail.getThreshold() != null) {
                settingNode.put("threshold", detail.getThreshold());
            }
            if (detail.getChannel() != null) {
                settingNode.put("channel", detail.getChannel());
            }
            if (detail.getConfiguredBy() != null) {
                settingNode.put("configuredBy", detail.getConfiguredBy());
            }
        }
        return node;
    }

    private ObjectNode profileNode(Profile profile) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("profileId", profile.getProfileId());
        node.put("profileArn", profile.getProfileArn());
        node.put("name", profile.getName());
        node.put("requireInstanceProperties", profile.isRequireInstanceProperties());
        node.put("enabled", profile.isEnabled());
        node.put("createdBy", profile.getCreatedBy());
        if (profile.getSessionPolicy() != null) {
            node.put("sessionPolicy", profile.getSessionPolicy());
        }
        ArrayNode roles = node.putArray("roleArns");
        for (String roleArn : profile.getRoleArns()) {
            roles.add(roleArn);
        }
        ArrayNode managedPolicies = node.putArray("managedPolicyArns");
        for (String policyArn : profile.getManagedPolicyArns()) {
            managedPolicies.add(policyArn);
        }
        node.put("createdAt", profile.getCreatedAt());
        node.put("updatedAt", profile.getUpdatedAt());
        node.put("durationSeconds", profile.getDurationSeconds());
        node.put("acceptRoleSessionName", profile.isAcceptRoleSessionName());
        ArrayNode mappings = node.putArray("attributeMappings");
        for (AttributeMapping mapping : profile.getAttributeMappings()) {
            ObjectNode mappingNode = mappings.addObject();
            mappingNode.put("certificateField", mapping.getCertificateField());
            ArrayNode rules = mappingNode.putArray("mappingRules");
            for (MappingRule rule : mapping.getMappingRules()) {
                rules.addObject().put("specifier", rule.getSpecifier());
            }
        }
        if (profile.getAliasName() != null) {
            node.put("aliasName", profile.getAliasName());
        }
        if (profile.getAliasArn() != null) {
            node.put("aliasArn", profile.getAliasArn());
        }
        if (profile.getPreviousAliasName() != null) {
            node.put("previousAliasName", profile.getPreviousAliasName());
        }
        if (profile.getTipConfiguration() != null) {
            TipConfiguration tip = profile.getTipConfiguration();
            ObjectNode tipNode = node.putObject("tipConfiguration");
            tipNode.put("status", tip.getStatus());
            if (tip.getSubjectType() != null) {
                tipNode.put("subjectType", tip.getSubjectType());
            }
            if (tip.getSubjectSource() != null) {
                tipNode.put("subjectSource", tip.getSubjectSource());
            }
        }
        return node;
    }

    private ObjectNode crlNode(Crl crl) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("crlId", crl.getCrlId());
        node.put("crlArn", crl.getCrlArn());
        node.put("name", crl.getName());
        node.put("enabled", crl.isEnabled());
        node.put("crlData", crl.getCrlData());
        node.put("trustAnchorArn", crl.getTrustAnchorArn());
        node.put("createdAt", crl.getCreatedAt());
        node.put("updatedAt", crl.getUpdatedAt());
        if (crl.getAliasName() != null) {
            node.put("aliasName", crl.getAliasName());
        }
        if (crl.getAliasArn() != null) {
            node.put("aliasArn", crl.getAliasArn());
        }
        if (crl.getPreviousAliasName() != null) {
            node.put("previousAliasName", crl.getPreviousAliasName());
        }
        return node;
    }

    private ObjectNode credentialSetNode(CreatedSession created) {
        ServiceRoleSessions.Session session = created.session();
        ObjectNode node = objectMapper.createObjectNode();
        ObjectNode assumedRoleUser = node.putObject("assumedRoleUser");
        assumedRoleUser.put("arn", session.assumedRoleArn());
        assumedRoleUser.put("assumedRoleId", session.assumedRoleId());
        ObjectNode credentials = node.putObject("credentials");
        credentials.put("accessKeyId", session.accessKeyId());
        credentials.put("secretAccessKey", session.secretAccessKey());
        credentials.put("sessionToken", session.sessionToken());
        credentials.put("expiration", session.expiration().toString());
        node.put("packedPolicySize", session.packedPolicySize());
        node.put("roleArn", session.roleArn());
        if (session.sourceIdentity() != null) {
            node.put("sourceIdentity", session.sourceIdentity());
        }
        return node;
    }

    private ObjectNode subjectSummaryNode(Subject subject) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("subjectId", subject.getSubjectId());
        node.put("subjectArn", subject.getSubjectArn());
        node.put("enabled", subject.isEnabled());
        if (subject.getX509Subject() != null) {
            node.put("x509Subject", subject.getX509Subject());
        }
        if (subject.getLastSeenAt() != null) {
            node.put("lastSeenAt", subject.getLastSeenAt());
        }
        node.put("createdAt", subject.getCreatedAt());
        node.put("updatedAt", subject.getUpdatedAt());
        return node;
    }

    private ObjectNode subjectDetailNode(Subject subject) {
        ObjectNode node = subjectSummaryNode(subject);
        ArrayNode credentials = node.putArray("credentials");
        for (CredentialSummary credential : subject.getCredentials()) {
            ObjectNode credNode = credentials.addObject();
            if (credential.getSeenAt() != null) {
                credNode.put("seenAt", credential.getSeenAt());
            }
            if (credential.getSerialNumber() != null) {
                credNode.put("serialNumber", credential.getSerialNumber());
            }
            if (credential.getIssuer() != null) {
                credNode.put("issuer", credential.getIssuer());
            }
            credNode.put("enabled", credential.isEnabled());
            if (credential.getX509CertificateData() != null) {
                credNode.put("x509CertificateData", credential.getX509CertificateData());
            }
            credNode.put("failed", credential.isFailed());
        }
        ArrayNode props = node.putArray("instanceProperties");
        for (InstanceProperty prop : subject.getInstanceProperties()) {
            ObjectNode propNode = props.addObject();
            if (prop.getSeenAt() != null) {
                propNode.put("seenAt", prop.getSeenAt());
            }
            ObjectNode map = propNode.putObject("properties");
            for (Map.Entry<String, String> entry : prop.getProperties().entrySet()) {
                map.put(entry.getKey(), entry.getValue());
            }
            propNode.put("failed", prop.isFailed());
        }
        return node;
    }

    private JsonNode readTree(String body) {
        if (body == null || body.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(body);
        } catch (RuntimeException e) {
            throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
        }
    }
}
