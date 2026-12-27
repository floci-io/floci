package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.ses.model.ArchivingOptions;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.ConfigurationSetListManagementOptions;
import io.floci.aws.services.ses.model.ContactListOptions;
import io.floci.aws.services.ses.model.DashboardOptions;
import io.floci.aws.services.ses.model.DeliveryOptions;
import io.floci.aws.services.ses.model.EventDestination;
import io.floci.aws.services.ses.model.GuardianOptions;
import io.floci.aws.services.ses.model.MessageSecurityOptions;
import io.floci.aws.services.ses.model.MessageThreading;
import io.floci.aws.services.ses.model.SigningScheme;
import io.floci.aws.services.ses.model.SuppressionOptions;
import io.floci.aws.services.ses.model.Tag;
import io.floci.aws.services.ses.model.TrackingOptions;
import io.floci.aws.services.ses.model.VdmOptions;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.ses.SesV2Json.coerceBooleanOrFalse;
import static io.floci.aws.services.ses.SesV2Json.expectedNullError;
import static io.floci.aws.services.ses.SesV2Json.intMemberOrAbsent;
import static io.floci.aws.services.ses.SesV2Json.parseOptionString;
import static io.floci.aws.services.ses.SesV2Json.parseTagsArray;
import static io.floci.aws.services.ses.SesV2Json.readOptionBody;
import static io.floci.aws.services.ses.SesV2Json.remapV1Exception;
import static io.floci.aws.services.ses.SesV2Json.stringMapMemberOrAbsent;
import static io.floci.aws.services.ses.SesV2Json.stringMemberOrAbsent;

/**
 * SES V2 configuration-set endpoints ({@code /v2/email/configuration-sets}), including the event
 * destinations. Most operations call
 * {@link SesConfigurationSetService} directly; create, the tracking and delivery option setters
 * and delete go through the {@link SesService} facade, which supplies the verified-domain and
 * dedicated-pool probes those validations need and guards the delete against tenant associations.
 */
@Path("/v2/email")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class SesConfigurationSetController {

    private static final Logger LOG = Logger.getLogger(SesConfigurationSetController.class);
    private static final String SIGNATURE_FORMAT_DETACHED = "DETACHED";

    private final SesConfigurationSetService configSetService;
    private final SesService sesService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public SesConfigurationSetController(SesConfigurationSetService configSetService,
                                         SesService sesService, RegionResolver regionResolver,
                                         ObjectMapper objectMapper) {
        this.configSetService = configSetService;
        this.sesService = sesService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/configuration-sets")
    public Response createConfigurationSet(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            SesV2RequestShapes.check("CreateConfigurationSet", request);
            String name = JsonNodes.asText(request.path("ConfigurationSetName"), null);
            ContactListOptions contactListOptions = parseContactListOptions(request.path("ContactListOptions"));
            MessageThreading messageThreading = parseMessageThreading(request.path("TrackingOptions"));
            SesConfigurationSetService.validateName(name);
            ConfigurationSet cs = new ConfigurationSet(name);
            cs.setContactListOptions(contactListOptions);
            List<Tag> parsedTags = parseTagsArray(request.path("Tags"));
            if (parsedTags != null) {
                cs.setTags(parsedTags);
            }
            JsonNode suppressionNode = request.path("SuppressionOptions");
            if (!suppressionNode.isMissingNode() && !suppressionNode.isNull()) {
                JsonNode reasonsNode = suppressionNode.path("SuppressedReasons");
                if (reasonsNode.isMissingNode() || reasonsNode.isNull()) {
                    throw new AwsException("InternalFailure",
                            "An internal failure has occurred.", 500);
                }
                SuppressionOptions options = new SuppressionOptions();
                options.setSuppressedReasons(parseSuppressedReasons(reasonsNode));
                cs.setSuppressionOptions(options);
            }
            JsonNode sendingNode = request.path("SendingOptions");
            if (!sendingNode.isMissingNode() && !sendingNode.isNull()) {
                cs.setSendingEnabled(coerceBooleanOrFalse(sendingNode.path("SendingEnabled")));
            }
            JsonNode reputationNode = request.path("ReputationOptions");
            if (!reputationNode.isMissingNode() && !reputationNode.isNull()) {
                cs.setReputationMetricsEnabled(
                        coerceBooleanOrFalse(reputationNode.path("ReputationMetricsEnabled")));
            }
            JsonNode trackingNode = request.path("TrackingOptions");
            if (!trackingNode.isMissingNode() && !trackingNode.isNull()) {
                cs.setTrackingOptions(parseTrackingOptions(trackingNode, messageThreading));
            }
            JsonNode deliveryNode = request.path("DeliveryOptions");
            if (!deliveryNode.isMissingNode() && !deliveryNode.isNull()) {
                cs.setDeliveryOptions(parseDeliveryOptions(deliveryNode));
            }
            JsonNode archivingNode = request.path("ArchivingOptions");
            if (!archivingNode.isMissingNode() && !archivingNode.isNull()) {
                cs.setArchivingOptions(parseArchivingOptions(archivingNode));
            }
            JsonNode vdmNode = request.path("VdmOptions");
            if (!vdmNode.isMissingNode() && !vdmNode.isNull()) {
                cs.setVdmOptions(parseVdmOptions(vdmNode));
            }
            JsonNode messageSecurityNode = request.path("MessageSecurityOptions");
            if (!messageSecurityNode.isMissingNode() && !messageSecurityNode.isNull()) {
                cs.setMessageSecurityOptions(parseMessageSecurityOptions(messageSecurityNode));
            }
            sesService.createConfigurationSet(cs, region);
            LOG.infov("SES V2 CreateConfigurationSet: {0}", name);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        } catch (Exception e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    /**
     * The binding SDKs sent before the Filter member moved this operation to POST (AWS SDK for Java
     * 2.55.8, botocore 1.43.105). It is gone from the model, but SES still answers it (probed
     * 2026-10-03), so it stays for older SDKs and takes no filter.
     */
    @GET
    @Path("/configuration-sets")
    public Response listConfigurationSets(@Context HttpHeaders headers,
                                          @QueryParam("PageSize") String pageSize,
                                          @QueryParam("NextToken") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        return configurationSetsPage(configSetService.listV2(region, null,
                SesListPaging.parseQueryPageSize(pageSize), nextToken));
    }

    /**
     * The binding SDKs use since the Filter member was added. Unlike ListEmailIdentities, SES
     * ignores a key it does not know and treats an empty name as no filter (probed 2026-10-03).
     */
    @POST
    @Path("/list-configuration-sets")
    public Response listConfigurationSetsWithFilter(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        JsonNode request = readOptionBody(objectMapper, body);
        Map<String, String> filter = stringMapMemberOrAbsent(request, "Filter");
        Integer pageSize = intMemberOrAbsent(request, "PageSize");
        String nextToken = stringMemberOrAbsent(request, "NextToken");
        String nameContains = filter == null ? null : filter.get("CONFIGURATION_SET_NAME_CONTAINS");
        if (nameContains != null && nameContains.isEmpty()) {
            nameContains = null;
        }
        return configurationSetsPage(configSetService.listV2(region, nameContains, pageSize, nextToken));
    }

    private Response configurationSetsPage(PaginatedResult<ConfigurationSet> page) {
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode arr = result.putArray("ConfigurationSets");
        for (ConfigurationSet cs : page.items()) {
            arr.add(cs.getName());
        }
        result.put("NextToken", page.nextToken());
        return Response.ok(result).build();
    }

    @GET
    @Path("/configuration-sets/{configurationSetName}")
    public Response getConfigurationSet(@Context HttpHeaders headers,
                                         @PathParam("configurationSetName") String name) {
        String region = regionResolver.resolveRegion(headers);
        try {
            ConfigurationSet cs = configSetService.get(name, region);
            ObjectNode result = objectMapper.createObjectNode();
            result.put("ConfigurationSetName", cs.getName());
            ArrayNode tags = result.putArray("Tags");
            for (Tag t : cs.getTags()) {
                ObjectNode tagNode = objectMapper.createObjectNode();
                tagNode.put("Key", t.key());
                tagNode.put("Value", t.value());
                tags.add(tagNode);
            }
            if (cs.getSuppressionOptions() != null) {
                ObjectNode suppressionNode = result.putObject("SuppressionOptions");
                ArrayNode reasons = suppressionNode.putArray("SuppressedReasons");
                for (String r : cs.getSuppressionOptions().getSuppressedReasons()) {
                    reasons.add(r);
                }
            }
            ObjectNode sendingNode = result.putObject("SendingOptions");
            sendingNode.put("SendingEnabled", cs.isSendingEnabledEffective());
            // AWS always returns ReputationOptions (true by default), like SendingOptions.
            ObjectNode reputationNode = result.putObject("ReputationOptions");
            reputationNode.put("ReputationMetricsEnabled", cs.isReputationMetricsEnabledEffective());
            if (cs.getTrackingOptions() != null) {
                result.set("TrackingOptions", trackingOptionsNode(cs.getTrackingOptions()));
            }
            // The option models carry @JsonProperty/@JsonInclude(NON_NULL), so let
            // Jackson shape the response and omit unset members.
            if (cs.getDeliveryOptions() != null) {
                result.set("DeliveryOptions", objectMapper.valueToTree(cs.getDeliveryOptions()));
            }
            if (cs.getArchivingOptions() != null) {
                result.set("ArchivingOptions", objectMapper.valueToTree(cs.getArchivingOptions()));
            }
            if (cs.getVdmOptions() != null) {
                result.set("VdmOptions", objectMapper.valueToTree(cs.getVdmOptions()));
            }
            if (cs.getMessageSecurityOptions() != null) {
                result.set("MessageSecurityOptions",
                        objectMapper.valueToTree(cs.getMessageSecurityOptions()));
            }
            if (cs.getContactListOptions() != null) {
                result.set("ContactListOptions", objectMapper.valueToTree(cs.getContactListOptions()));
            }
            return Response.ok(result).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @PUT
    @Path("/configuration-sets/{configurationSetName}/suppression-options")
    public Response putConfigurationSetSuppressionOptions(@Context HttpHeaders headers,
                                                          @PathParam("configurationSetName") String name,
                                                          String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            SesV2RequestShapes.check("PutConfigurationSetSuppressionOptions", request);
            List<String> reasons = parseSuppressedReasons(request.path("SuppressedReasons"));
            configSetService.putSuppressionOptions(name, reasons, region);
            LOG.infov("SES V2 PutConfigurationSetSuppressionOptions: {0} on {1}", reasons, name);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @PUT
    @Path("/configuration-sets/{configurationSetName}/sending")
    public Response putConfigurationSetSendingOptions(@Context HttpHeaders headers,
                                                       @PathParam("configurationSetName") String name,
                                                       String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            // Reuse the AWS-aligned SendingEnabled deserialization shared with CreateConfigurationSet:
            // absent -> false, otherwise SesV2Json.coerceBoolean. An empty body / {} therefore
            // disables sending (200). Verified against real AWS.
            boolean enabled = coerceBooleanOrFalse(
                    readOptionBody(objectMapper, body).path("SendingEnabled"));
            configSetService.setSendingEnabled(name, enabled, region);
            LOG.infov("SES V2 PutConfigurationSetSendingOptions: {0} on {1}", enabled, name);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @PUT
    @Path("/configuration-sets/{configurationSetName}/reputation-options")
    public Response putConfigurationSetReputationOptions(@Context HttpHeaders headers,
                                                         @PathParam("configurationSetName") String name,
                                                         String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            boolean enabled = coerceBooleanOrFalse(request.path("ReputationMetricsEnabled"));
            configSetService.setReputationMetricsEnabled(name, enabled, region);
            LOG.infov("SES V2 PutConfigurationSetReputationOptions: {0} on {1}", enabled, name);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @PUT
    @Path("/configuration-sets/{configurationSetName}/tracking-options")
    public Response putConfigurationSetTrackingOptions(@Context HttpHeaders headers,
                                                       @PathParam("configurationSetName") String name,
                                                       String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            TrackingOptions options = parseTrackingOptions(request, null);
            // An all-null body clears the options rather than persisting an
            // empty object that GetConfigurationSet would echo.
            if (options.getCustomRedirectDomain() == null && options.getHttpsPolicy() == null) {
                options = null;
            }
            sesService.setConfigurationSetTrackingOptions(name, options, region);
            LOG.infov("SES V2 PutConfigurationSetTrackingOptions on {0}", name);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @PUT
    @Path("/configuration-sets/{configurationSetName}/delivery-options")
    public Response putConfigurationSetDeliveryOptions(@Context HttpHeaders headers,
                                                       @PathParam("configurationSetName") String name,
                                                       String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            sesService.setConfigurationSetDeliveryOptions(name, parseDeliveryOptions(request), region);
            LOG.infov("SES V2 PutConfigurationSetDeliveryOptions on {0}", name);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @PUT
    @Path("/configuration-sets/{configurationSetName}/archiving-options")
    public Response putConfigurationSetArchivingOptions(@Context HttpHeaders headers,
                                                        @PathParam("configurationSetName") String name,
                                                        String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            configSetService.setArchivingOptions(name, parseArchivingOptions(request), region);
            LOG.infov("SES V2 PutConfigurationSetArchivingOptions on {0}", name);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @PUT
    @Path("/configuration-sets/{configurationSetName}/vdm-options")
    public Response putConfigurationSetVdmOptions(@Context HttpHeaders headers,
                                                  @PathParam("configurationSetName") String name,
                                                  String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            SesV2RequestShapes.check("PutConfigurationSetVdmOptions", request);
            JsonNode vdmNode = request.path("VdmOptions");
            VdmOptions options = (vdmNode.isMissingNode() || vdmNode.isNull())
                    ? null : parseVdmOptions(vdmNode);
            configSetService.setVdmOptions(name, options, region);
            LOG.infov("SES V2 PutConfigurationSetVdmOptions on {0}", name);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @POST
    @Path("/update-configuration-sets")
    public Response updateConfigurationSet(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            SesV2RequestShapes.check("UpdateConfigurationSet", request);
            String name = request.path("ConfigurationSetName").stringValue(null);
            if (name == null || name.isBlank()) {
                throw new AwsException("BadRequestException", "ConfigurationSetName is required.", 400);
            }
            ContactListOptions contactListOptions = parseContactListOptions(request.path("ContactListOptions"));
            JsonNode messageSecurityNode = request.path("MessageSecurityOptions");
            MessageSecurityOptions messageSecurityOptions = (messageSecurityNode.isMissingNode() || messageSecurityNode.isNull())
                    ? null : parseMessageSecurityOptions(messageSecurityNode);
            JsonNode trackingNode = request.path("TrackingOptions");
            TrackingOptions trackingOptions = (trackingNode.isMissingNode() || trackingNode.isNull())
                    ? null : parseTrackingOptions(trackingNode, parseMessageThreading(trackingNode));
            sesService.updateConfigurationSet(name, messageSecurityOptions, contactListOptions, trackingOptions,
                    region);
            LOG.infov("SES V2 UpdateConfigurationSet on {0}", name);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    /** Reject a non-object option block, mirroring the AWS deserialization layer. */
    private static void requireOptionObject(JsonNode node) {
        if (!node.isObject()) {
            throw expectedNullError();
        }
    }

    // Enabled takes the shared SES v2 boolean coercion, which Jackson's own binding does not match.
    private EventDestination parseEventDestination(JsonNode edNode) {
        boolean enabled = coerceBooleanOrFalse(edNode.path("Enabled"));
        ObjectNode withoutEnabled = (ObjectNode) edNode.deepCopy();
        withoutEnabled.remove("Enabled");
        EventDestination dest = objectMapper.treeToValue(withoutEnabled, EventDestination.class);
        dest.setEnabled(enabled);
        return dest;
    }

    /**
     * Reads a {@code SuppressedReasons} member whose type {@link SesV2RequestShapes} has already
     * checked; reason values are validated by the service layer. A {@code null} element is kept, so
     * that validation rejects it as AWS does (verified against real AWS SES V2 on 2026-06-13).
     * Missing / null yields an empty list for the PUT path, which AWS treats as an explicit empty
     * override.
     */
    private static List<String> parseSuppressedReasons(JsonNode reasonsNode) {
        List<String> reasons = new ArrayList<>();
        for (JsonNode r : reasonsNode) {
            reasons.add(r.stringValue(null));
        }
        return reasons;
    }

    /**
     * SES writes every member once {@code MessageThreading} is stored, an unset one as null and an
     * unset {@code HttpsPolicy} as its default. Without {@code MessageThreading} this is unprobed.
     */
    private ObjectNode trackingOptionsNode(TrackingOptions options) {
        MessageThreading threading = options.getMessageThreading();
        if (threading == null) {
            return objectMapper.valueToTree(options);
        }
        ObjectNode node = objectMapper.createObjectNode();
        node.put("CustomRedirectDomain", options.getCustomRedirectDomain());
        node.put("HttpsPolicy", options.getHttpsPolicy() != null ? options.getHttpsPolicy() : "OPTIONAL");
        ObjectNode threadingNode = node.putObject("MessageThreading");
        threadingNode.put("Status", threading.status());
        threadingNode.put("ReplyToLocalPartPrefix", threading.replyToLocalPartPrefix());
        threadingNode.put("ReplyToDisplayName", threading.replyToDisplayName());
        threadingNode.put("ReplyRuleSetArn", threading.replyRuleSetArn());
        return node;
    }

    /** Null when the tracking options name none; the model's constraints on it are checked here. */
    private static MessageThreading parseMessageThreading(JsonNode trackingNode) {
        JsonNode node = trackingNode.path("MessageThreading");
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        MessageThreading threading = new MessageThreading(
                JsonNodes.asText(node.path("Status"), null),
                JsonNodes.asText(node.path("ReplyToLocalPartPrefix"), null),
                JsonNodes.asText(node.path("ReplyToDisplayName"), null),
                JsonNodes.asText(node.path("ReplyRuleSetArn"), null));
        SesMessageThreadingRules.requireModelConstraints(threading);
        return threading;
    }

    private static TrackingOptions parseTrackingOptions(JsonNode node, MessageThreading messageThreading) {
        requireOptionObject(node);
        TrackingOptions t = new TrackingOptions();
        t.setCustomRedirectDomain(parseOptionString(node.path("CustomRedirectDomain"), "CustomRedirectDomain"));
        t.setHttpsPolicy(parseOptionString(node.path("HttpsPolicy"), "HttpsPolicy"));
        t.setMessageThreading(messageThreading);
        return t;
    }

    private static DeliveryOptions parseDeliveryOptions(JsonNode node) {
        requireOptionObject(node);
        DeliveryOptions d = new DeliveryOptions();
        d.setTlsPolicy(parseOptionString(node.path("TlsPolicy"), "TlsPolicy"));
        d.setSendingPoolName(parseOptionString(node.path("SendingPoolName"), "SendingPoolName"));
        JsonNode max = node.path("MaxDeliverySeconds");
        if (!max.isMissingNode() && !max.isNull()) {
            if (!max.isNumber()) {
                throw new AwsException("BadRequestException",
                        "MaxDeliverySeconds must be a number.", 400);
            }
            if (!max.isIntegralNumber()) {
                throw new AwsException("BadRequestException",
                        "MaxDeliverySeconds must be an integer.", 400);
            }
            d.setMaxDeliverySeconds(JsonNodes.asLong(max, 0L));
        }
        d.setSharedPoolDeliveryMode(stringMemberOrAbsent(node, "SharedPoolDeliveryMode"));
        if (d.getTlsPolicy() == null && d.getSendingPoolName() == null && d.getMaxDeliverySeconds() == null
                && d.getSharedPoolDeliveryMode() == null) {
            return null;
        }
        return d;
    }

    private static ArchivingOptions parseArchivingOptions(JsonNode node) {
        requireOptionObject(node);
        ArchivingOptions a = new ArchivingOptions();
        a.setArchiveArn(parseOptionString(node.path("ArchiveArn"), "ArchiveArn"));
        if (a.getArchiveArn() == null) {
            return null;
        }
        return a;
    }

    // Probed 2026-10-04: SES leaves the stored value alone when SigningScheme is absent, resets an
    // empty union to DefaultScheme, lets SmimeScheme win when both members are sent, and stores a
    // missing SignatureFormat as DETACHED. Returns null for "no change".
    private static MessageSecurityOptions parseMessageSecurityOptions(JsonNode node) {
        JsonNode schemeNode = node.path("SigningScheme");
        if (schemeNode.isMissingNode() || schemeNode.isNull()) {
            return null;
        }
        JsonNode smimeNode = schemeNode.path("SmimeScheme");
        if (smimeNode.isMissingNode() || smimeNode.isNull()) {
            return new MessageSecurityOptions(SigningScheme.defaultScheme());
        }
        String format = smimeNode.path("SignatureFormat").stringValue(null);
        if (format == null) {
            format = SIGNATURE_FORMAT_DETACHED;
        } else if (!SIGNATURE_FORMAT_DETACHED.equals(format)) {
            throw SmithyValidationErrors.badRequest(
                    "Value at "
                            + "'messageSecurityOptions.signingScheme.smimeScheme.signatureFormat' failed to "
                            + "satisfy constraint: Member must satisfy enum value set: [DETACHED]");
        }
        return new MessageSecurityOptions(SigningScheme.smime(format));
    }

    // SES reports a missing ContactListName ahead of the configuration set name, so it is checked while
    // reading; which union members are set is left to the service, which SES checks later.
    private static ContactListOptions parseContactListOptions(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        JsonNode listNode = node.path("ListManagementOptions");
        ConfigurationSetListManagementOptions list = null;
        if (!listNode.isMissingNode() && !listNode.isNull()) {
            String listName = JsonNodes.asText(listNode.path("ContactListName"), null);
            if (listName == null) {
                throw SmithyValidationErrors.badRequest(SmithyValidationErrors.notNullWithoutValue(
                        "contactListOptions.listManagementOptions.contactListName"));
            }
            list = new ConfigurationSetListManagementOptions(listName,
                    JsonNodes.asText(listNode.path("TopicName"), null));
        }
        JsonNode noListNode = node.path("NoContactListOptions");
        return new ContactListOptions(!noListNode.isMissingNode() && !noListNode.isNull(), list);
    }

    private static VdmOptions parseVdmOptions(JsonNode node) {
        VdmOptions v = new VdmOptions();
        JsonNode dashboard = node.path("DashboardOptions");
        if (!dashboard.isMissingNode() && !dashboard.isNull()) {
            String engagementMetrics = dashboard.path("EngagementMetrics").stringValue(null);
            if (engagementMetrics != null) {
                DashboardOptions d = new DashboardOptions();
                d.setEngagementMetrics(engagementMetrics);
                v.setDashboardOptions(d);
            }
        }
        JsonNode guardian = node.path("GuardianOptions");
        if (!guardian.isMissingNode() && !guardian.isNull()) {
            String optimized = guardian.path("OptimizedSharedDelivery").stringValue(null);
            if (optimized != null) {
                GuardianOptions g = new GuardianOptions();
                g.setOptimizedSharedDelivery(optimized);
                v.setGuardianOptions(g);
            }
        }
        // An all-null block (e.g. an empty PUT body) clears the options rather
        // than persisting an empty object that GetConfigurationSet would echo.
        if (v.getDashboardOptions() == null && v.getGuardianOptions() == null) {
            return null;
        }
        return v;
    }

    @DELETE
    @Path("/configuration-sets/{configurationSetName}")
    public Response deleteConfigurationSet(@Context HttpHeaders headers,
                                            @PathParam("configurationSetName") String name) {
        String region = regionResolver.resolveRegion(headers);
        try {
            sesService.deleteConfigurationSet(name, region);
            LOG.infov("SES V2 DeleteConfigurationSet: {0}", name);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @POST
    @Path("/configuration-sets/{configurationSetName}/event-destinations")
    public Response createConfigurationSetEventDestination(@Context HttpHeaders headers,
                                                           @PathParam("configurationSetName") String configurationSetName,
                                                           String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            SesV2RequestShapes.check("CreateConfigurationSetEventDestination", request);
            String edName = JsonNodes.asText(request.path("EventDestinationName"), null);
            if (edName == null || edName.isBlank()) {
                throw new AwsException("BadRequestException", "EventDestinationName is required.", 400);
            }
            JsonNode edNode = request.path("EventDestination");
            if (edNode.isMissingNode() || edNode.isNull()) {
                throw new AwsException("BadRequestException", "EventDestination is required.", 400);
            }
            EventDestination dest = parseEventDestination(edNode);
            configSetService.createEventDestination(configurationSetName, edName, dest,
                    regionResolver.getAccountId(), region, true);
            LOG.infov("SES V2 CreateConfigurationSetEventDestination: {0} on {1}", edName, configurationSetName);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        } catch (Exception e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/configuration-sets/{configurationSetName}/event-destinations")
    public Response getConfigurationSetEventDestinations(@Context HttpHeaders headers,
                                                         @PathParam("configurationSetName") String configurationSetName) {
        String region = regionResolver.resolveRegion(headers);
        try {
            List<EventDestination> dests =
                    configSetService.getEventDestinations(configurationSetName, region);
            ObjectNode result = objectMapper.createObjectNode();
            ArrayNode arr = result.putArray("EventDestinations");
            for (EventDestination ed : dests) {
                arr.add(objectMapper.valueToTree(ed));
            }
            return Response.ok(result).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @PUT
    @Path("/configuration-sets/{configurationSetName}/event-destinations/{eventDestinationName}")
    public Response updateConfigurationSetEventDestination(@Context HttpHeaders headers,
                                                           @PathParam("configurationSetName") String configurationSetName,
                                                           @PathParam("eventDestinationName") String eventDestinationName,
                                                           String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            SesV2RequestShapes.check("UpdateConfigurationSetEventDestination", request);
            JsonNode edNode = request.path("EventDestination");
            if (edNode.isMissingNode() || edNode.isNull()) {
                throw new AwsException("BadRequestException", "EventDestination is required.", 400);
            }
            EventDestination dest = parseEventDestination(edNode);
            configSetService.updateEventDestination(configurationSetName, eventDestinationName,
                    dest, regionResolver.getAccountId(), region, true);
            LOG.infov("SES V2 UpdateConfigurationSetEventDestination: {0} on {1}",
                    eventDestinationName, configurationSetName);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        } catch (Exception e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    @DELETE
    @Path("/configuration-sets/{configurationSetName}/event-destinations/{eventDestinationName}")
    public Response deleteConfigurationSetEventDestination(@Context HttpHeaders headers,
                                                           @PathParam("configurationSetName") String configurationSetName,
                                                           @PathParam("eventDestinationName") String eventDestinationName) {
        String region = regionResolver.resolveRegion(headers);
        try {
            configSetService.deleteEventDestination(configurationSetName, eventDestinationName,
                    region);
            LOG.infov("SES V2 DeleteConfigurationSetEventDestination: {0} on {1}",
                    eventDestinationName, configurationSetName);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }
}
