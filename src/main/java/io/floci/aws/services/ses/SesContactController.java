package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ses.model.Contact;
import io.floci.aws.services.ses.model.ContactList;
import io.floci.aws.services.ses.model.Tag;
import io.floci.aws.services.ses.model.Topic;
import io.floci.aws.services.ses.model.TopicPreference;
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
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.ses.SesV2Json.coerceBoolean;
import static io.floci.aws.services.ses.SesV2Json.coerceBooleanOrFalse;
import static io.floci.aws.services.ses.SesV2Json.intMemberOrAbsent;
import static io.floci.aws.services.ses.SesV2Json.parseTagsArray;
import static io.floci.aws.services.ses.SesV2Json.putTimestamp;
import static io.floci.aws.services.ses.SesV2Json.readOptionBody;
import static io.floci.aws.services.ses.SesV2Json.remapV1Exception;

/**
 * SES V2 contact-list and contact endpoints ({@code /v2/email/contact-lists}). Every operation
 * is a single-domain call on {@link SesContactService}, so this controller does not touch the
 * {@link SesService} facade at all; the send-path opt-out collection that also reads contacts
 * stays behind the facade.
 */
@Path("/v2/email")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class SesContactController {

    private static final Logger LOG = Logger.getLogger(SesContactController.class);

    private final SesContactService contactService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public SesContactController(SesContactService contactService, RegionResolver regionResolver,
                                ObjectMapper objectMapper) {
        this.contactService = contactService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/contact-lists")
    public Response createContactList(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            if (body == null || body.isEmpty()) {
                throw new AwsException("BadRequestException", "Request body is required.", 400);
            }
            JsonNode request = readOptionBody(objectMapper, body);
            SesV2RequestShapes.check("CreateContactList", request);
            // Read leniently; the service surfaces a missing ContactListName as the AWS Smithy
            // validation error rather than a custom "required" message.
            String name = JsonNodes.asText(request.path("ContactListName"), null);
            List<Topic> topics = parseTopicsArray(request.path("Topics"));
            List<Tag> tags = parseTagsArray(request.path("Tags"));
            String description = JsonNodes.asText(request.path("Description"), null);
            contactService.createContactList(name, description, topics, tags,
                    parseAttributesSchema(request.path("AttributesSchema")), region);
            LOG.infov("SES V2 CreateContactList: {0}", name);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @GET
    @Path("/contact-lists")
    public Response listContactLists(@Context HttpHeaders headers,
                                     @QueryParam("PageSize") String pageSize,
                                     @Context UriInfo uriInfo) {
        String region = regionResolver.resolveRegion(headers);
        String nextToken = SesListPaging.queryToken(uriInfo);
        PaginatedResult<ContactList> page = contactService.listContactLists(region,
                SesListPaging.V2_LIST_CONTACT_LISTS, SesListPaging.parseQueryPageSize(pageSize), nextToken);
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode lists = result.putArray("ContactLists");
        for (ContactList cl : page.items()) {
            ObjectNode item = lists.addObject();
            item.put("ContactListName", cl.getContactListName());
            putTimestamp(item, "LastUpdatedTimestamp", cl.getLastUpdatedTimestamp());
        }
        result.put("NextToken", page.nextToken());
        return Response.ok(result).build();
    }

    @GET
    @Path("/contact-lists/{contactListName}")
    public Response getContactList(@Context HttpHeaders headers,
                                   @PathParam("contactListName") String contactListName) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(contactListJson(contactService.getContactList(contactListName, region)))
                .build();
    }

    @PUT
    @Path("/contact-lists/{contactListName}")
    public Response updateContactList(@Context HttpHeaders headers,
                                      @PathParam("contactListName") String contactListName,
                                      String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            SesV2RequestShapes.check("UpdateContactList", request);
            List<Topic> topics = parseTopicsArray(request.path("Topics"));
            String description = JsonNodes.asText(request.path("Description"), null);
            contactService.updateContactList(contactListName, description, topics,
                    parseAttributesSchema(request.path("AttributesSchema")), region);
            LOG.infov("SES V2 UpdateContactList: {0}", contactListName);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @DELETE
    @Path("/contact-lists/{contactListName}")
    public Response deleteContactList(@Context HttpHeaders headers,
                                      @PathParam("contactListName") String contactListName) {
        String region = regionResolver.resolveRegion(headers);
        contactService.deleteContactList(contactListName, region);
        LOG.infov("SES V2 DeleteContactList: {0}", contactListName);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private List<Topic> parseTopicsArray(JsonNode topicsNode) {
        if (topicsNode == null || topicsNode.isMissingNode() || topicsNode.isNull()) {
            return null;
        }
        List<Topic> out = new ArrayList<>();
        for (JsonNode t : topicsNode) {
            Topic topic = new Topic(
                    JsonNodes.asText(t.path("TopicName"), null),
                    JsonNodes.asText(t.path("DisplayName"), null),
                    JsonNodes.asText(t.path("DefaultSubscriptionStatus"), null),
                    JsonNodes.asText(t.path("Description"), null));
            topic.setSubscriptionManagement(JsonNodes.asText(t.path("SubscriptionManagement"), null));
            out.add(topic);
        }
        return out;
    }

    private static Map<String, String> parseAttributesSchema(JsonNode schemaNode) {
        if (schemaNode.isMissingNode() || schemaNode.isNull()) {
            return null;
        }
        Map<String, String> schema = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> attribute : schemaNode.properties()) {
            schema.put(attribute.getKey(), JsonNodes.asText(attribute.getValue(), null));
        }
        return schema;
    }

    private ObjectNode contactListJson(ContactList cl) {
        ObjectNode result = objectMapper.createObjectNode();
        result.put("ContactListName", cl.getContactListName());
        result.put("Description", cl.getDescription());
        List<Topic> topics = cl.getTopics();
        if (topics == null) {
            result.putNull("Topics");
        } else {
            ArrayNode topicNodes = result.putArray("Topics");
            for (Topic t : topics) {
                ObjectNode to = topicNodes.addObject();
                to.put("TopicName", t.getTopicName());
                to.put("DisplayName", t.getDisplayName());
                to.put("DefaultSubscriptionStatus", t.getDefaultSubscriptionStatus());
                to.put("Description", t.getDescription());
                to.put("SubscriptionManagement", t.effectiveSubscriptionManagement());
            }
        }
        putTimestamp(result, "CreatedTimestamp", cl.getCreatedTimestamp());
        putTimestamp(result, "LastUpdatedTimestamp", cl.getLastUpdatedTimestamp());
        ArrayNode tags = result.putArray("Tags");
        for (Tag tag : cl.getTags()) {
            ObjectNode tn = tags.addObject();
            tn.put("Key", tag.key());
            tn.put("Value", tag.value());
        }
        ObjectNode schemaDetails = result.putObject("AttributesSchemaDetails");
        for (Map.Entry<String, String> attribute : cl.getAttributesSchema().entrySet()) {
            ObjectNode detail = schemaDetails.putObject(attribute.getKey());
            detail.put("Type", attribute.getValue());
            // SES reports PENDING while it indexes the contacts; Floci has no index to build.
            detail.put("Status", "ACTIVE");
        }
        return result;
    }

    @POST
    @Path("/contact-lists/{contactListName}/contacts")
    public Response createContact(@Context HttpHeaders headers,
                                  @PathParam("contactListName") String contactListName, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            if (body == null || body.isEmpty()) {
                throw new AwsException("BadRequestException", "Request body is required.", 400);
            }
            JsonNode request = readOptionBody(objectMapper, body);
            SesV2RequestShapes.check("CreateContact", request);
            String emailAddress = JsonNodes.asText(request.path("EmailAddress"), null);
            List<TopicPreference> prefs = parseTopicPreferences(request.path("TopicPreferences"));
            Boolean unsubscribeAll = parseUnsubscribeAll(request);
            String attributesData = JsonNodes.asText(request.path("AttributesData"), null);
            contactService.createContact(contactListName, emailAddress, prefs, unsubscribeAll,
                    attributesData, JsonNodes.asText(request.path("DefaultSubscriptionStatus"), null), region);
            LOG.infov("SES V2 CreateContact: {0} in {1}", emailAddress, contactListName);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @POST
    @Path("/contact-lists/{contactListName}/contacts/list")
    public Response listContacts(@Context HttpHeaders headers,
                                 @PathParam("contactListName") String contactListName, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            SesV2RequestShapes.check("ListContacts", request);
            Integer pageSize = intMemberOrAbsent(request, "PageSize");
            String nextToken = JsonNodes.asText(request.path("NextToken"), null);
            SesContactService.ContactFilter filter = parseContactFilter(request);
            JsonNode namesNode = request.path("AttributesToGet");
            List<String> attributesToGet =
                    namesNode.valueStream().map(name -> JsonNodes.asText(name, null)).toList();
            SesContactService.ContactPage listed = contactService.listContacts(contactListName, region,
                    SesListPaging.V2_LIST_CONTACTS, pageSize, nextToken, filter, attributesToGet);
            ObjectNode result = objectMapper.createObjectNode();
            ArrayNode arr = result.putArray("Contacts");
            for (Contact c : listed.contacts().items()) {
                ObjectNode contact = contactJson(c, listed.list(), false);
                contact.put("AttributesData", SesContactAttributes.select(c.getAttributesData(), attributesToGet,
                        listed.list().getAttributesSchema()));
                // SES leaves out INHERIT here, and only here.
                if (filter != null && filter.attributeFilter() != null && !c.optsOutByDefault()) {
                    contact.putNull("DefaultSubscriptionStatus");
                }
                arr.add(contact);
            }
            result.put("NextToken", listed.contacts().nextToken());
            return Response.ok(result).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    private static SesContactService.ContactFilter parseContactFilter(JsonNode request) {
        JsonNode filterNode = request.path("Filter");
        if (filterNode.isMissingNode() || filterNode.isNull()) {
            return null;
        }
        JsonNode topicNode = filterNode.path("TopicFilter");
        SesContactService.TopicFilter topicFilter = null;
        if (!topicNode.isMissingNode() && !topicNode.isNull()) {
            topicFilter = new SesContactService.TopicFilter(JsonNodes.asText(topicNode.path("TopicName"), null),
                    coerceBooleanOrFalse(topicNode.path("UseDefaultIfPreferenceUnavailable")));
        }
        return new SesContactService.ContactFilter(JsonNodes.asText(filterNode.path("FilteredStatus"), null),
                topicFilter, SesContactAttributeFilter.parse(filterNode.path("AttributeFilter")));
    }

    @GET
    @Path("/contact-lists/{contactListName}/contacts/{emailAddress}")
    public Response getContact(@Context HttpHeaders headers,
                               @PathParam("contactListName") String contactListName,
                               @PathParam("emailAddress") String emailAddress) {
        String region = regionResolver.resolveRegion(headers);
        SesContactService.ContactWithList result =
                contactService.getContact(contactListName, emailAddress, region);
        return Response.ok(contactJson(result.contact(), result.list(), true)).build();
    }

    @PUT
    @Path("/contact-lists/{contactListName}/contacts/{emailAddress}")
    public Response updateContact(@Context HttpHeaders headers,
                                  @PathParam("contactListName") String contactListName,
                                  @PathParam("emailAddress") String emailAddress, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            SesV2RequestShapes.check("UpdateContact", request);
            JsonNode prefsNode = request.path("TopicPreferences");
            boolean prefsPresent = !prefsNode.isMissingNode() && !prefsNode.isNull();
            List<TopicPreference> prefs = prefsPresent ? parseTopicPreferences(prefsNode) : null;
            Boolean unsubscribeAll = parseUnsubscribeAll(request);
            String attributesData = JsonNodes.asText(request.path("AttributesData"), null);
            contactService.updateContact(contactListName, emailAddress, prefs, prefsPresent,
                    unsubscribeAll, attributesData,
                    JsonNodes.asText(request.path("DefaultSubscriptionStatus"), null), region);
            LOG.infov("SES V2 UpdateContact: {0} in {1}", emailAddress, contactListName);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @DELETE
    @Path("/contact-lists/{contactListName}/contacts/{emailAddress}")
    public Response deleteContact(@Context HttpHeaders headers,
                                  @PathParam("contactListName") String contactListName,
                                  @PathParam("emailAddress") String emailAddress) {
        String region = regionResolver.resolveRegion(headers);
        contactService.deleteContact(contactListName, emailAddress, region);
        LOG.infov("SES V2 DeleteContact: {0} in {1}", emailAddress, contactListName);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private List<TopicPreference> parseTopicPreferences(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        List<TopicPreference> out = new ArrayList<>();
        for (JsonNode p : node) {
            out.add(new TopicPreference(
                    JsonNodes.asText(p.path("TopicName"), null),
                    JsonNodes.asText(p.path("SubscriptionStatus"), null)));
        }
        return out;
    }

    // UnsubscribeAll is a Boolean; AWS coerces it the same way as any other SES v2 boolean
    // (see coerceBoolean). Absent leaves it unset.
    private static Boolean parseUnsubscribeAll(JsonNode request) {
        if (!request.has("UnsubscribeAll")) {
            return null;
        }
        return coerceBoolean(request.path("UnsubscribeAll"));
    }

    private ObjectNode contactJson(Contact c, ContactList list, boolean full) {
        ObjectNode result = objectMapper.createObjectNode();
        if (full) {
            result.put("ContactListName", list.getContactListName());
        }
        result.put("EmailAddress", c.getEmailAddress());
        ArrayNode prefs = result.putArray("TopicPreferences");
        for (TopicPreference p : contactService.managedTopicPreferences(c, list)) {
            ObjectNode po = prefs.addObject();
            po.put("TopicName", p.getTopicName());
            po.put("SubscriptionStatus", p.getSubscriptionStatus());
        }
        ArrayNode defaults = result.putArray("TopicDefaultPreferences");
        for (TopicPreference p : contactService.deriveTopicDefaultPreferences(c, list)) {
            ObjectNode po = defaults.addObject();
            po.put("TopicName", p.getTopicName());
            po.put("SubscriptionStatus", p.getSubscriptionStatus());
        }
        result.put("UnsubscribeAll", c.isUnsubscribeAll());
        result.put("DefaultSubscriptionStatus", c.effectiveDefaultSubscriptionStatus());
        if (full && c.getAttributesData() != null) {
            result.put("AttributesData", c.getAttributesData());
        }
        if (full) {
            putTimestamp(result, "CreatedTimestamp", c.getCreatedTimestamp());
        }
        putTimestamp(result, "LastUpdatedTimestamp", c.getLastUpdatedTimestamp());
        return result;
    }
}
