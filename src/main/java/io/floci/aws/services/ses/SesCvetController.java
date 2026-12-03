package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ses.model.CustomVerificationEmailTemplate;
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

import static io.floci.aws.services.ses.SesV2Json.cvetNotFound;
import static io.floci.aws.services.ses.SesV2Json.parseTagsArray;
import static io.floci.aws.services.ses.SesV2Json.readOptionBody;
import static io.floci.aws.services.ses.SesV2Json.remapCvetException;
import static io.floci.aws.services.ses.SesV2Json.remapCvetWriteException;
import static io.floci.aws.services.ses.SesV2Json.remapV1Exception;

/**
 * SES V2 custom verification email template endpoints
 * ({@code /v2/email/custom-verification-email-templates}).
 * Get, list and delete call {@link SesCvetService} directly; create and update go through the
 * {@link SesService} facade, which validates the template (including the From-address verified
 * check against the identity domain) before the store write. Sending one of these templates stays
 * with the send endpoints.
 */
@Path("/v2/email")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class SesCvetController {

    private static final Logger LOG = Logger.getLogger(SesCvetController.class);

    private final SesCvetService cvetService;
    private final SesService sesService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public SesCvetController(SesCvetService cvetService, SesService sesService,
                             RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.cvetService = cvetService;
        this.sesService = sesService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/custom-verification-email-templates")
    public Response createCustomVerificationEmailTemplate(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        CustomVerificationEmailTemplate t;
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            t = parseCvet(request);
            // Tags exist only on the create request; UpdateCustomVerificationEmailTemplate has no
            // Tags member and preserves the stored ones.
            t.setTags(parseTagsArray(request.path("Tags")));
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
        return writeCvet(t, () -> sesService.createCustomVerificationEmailTemplate(t, region));
    }

    @GET
    @Path("/custom-verification-email-templates")
    public Response listCustomVerificationEmailTemplates(@Context HttpHeaders headers,
                                                         @QueryParam("PageSize") String pageSize,
                                                         @QueryParam("NextToken") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<CustomVerificationEmailTemplate> page = cvetService.listCustomVerificationEmailTemplates(
                region, SesListPaging.V2_LIST_CUSTOM_VERIFICATION_EMAIL_TEMPLATES,
                SesListPaging.parseQueryPageSize(pageSize), nextToken);
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode items = result.putArray("CustomVerificationEmailTemplates");
        for (CustomVerificationEmailTemplate t : page.items()) {
            items.add(cvetJson(t, false));
        }
        result.put("NextToken", page.nextToken());
        return Response.ok(result).build();
    }

    @GET
    @Path("/custom-verification-email-templates/{templateName}")
    public Response getCustomVerificationEmailTemplate(@Context HttpHeaders headers,
                                                       @PathParam("templateName") String templateName) {
        String region = regionResolver.resolveRegion(headers);
        try {
            return Response.ok(
                    cvetJson(cvetService.getCustomVerificationEmailTemplate(templateName, region),
                            true)).build();
        } catch (AwsException e) {
            throw remapCvetException(e, templateName);
        }
    }

    @PUT
    @Path("/custom-verification-email-templates/{templateName}")
    public Response updateCustomVerificationEmailTemplate(@Context HttpHeaders headers,
                                                          @PathParam("templateName") String templateName, String body) {
        String region = regionResolver.resolveRegion(headers);
        CustomVerificationEmailTemplate t;
        try {
            t = parseCvet(readOptionBody(objectMapper, body));
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
        t.setTemplateName(templateName);
        return writeCvet(t, () -> sesService.replaceCustomVerificationEmailTemplate(t, region));
    }

    private Response writeCvet(CustomVerificationEmailTemplate template, Runnable write) {
        try {
            write.run();
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapCvetWriteException(e, template);
        }
    }

    @DELETE
    @Path("/custom-verification-email-templates/{templateName}")
    public Response deleteCustomVerificationEmailTemplate(@Context HttpHeaders headers,
                                                          @PathParam("templateName") String templateName) {
        String region = regionResolver.resolveRegion(headers);
        if (!cvetService.deleteCustomVerificationEmailTemplate(templateName, region)) {
            throw cvetNotFound(templateName);
        }
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private CustomVerificationEmailTemplate parseCvet(JsonNode request) {
        CustomVerificationEmailTemplate t = new CustomVerificationEmailTemplate();
        t.setTemplateName(JsonNodes.asText(request.path("TemplateName"), null));
        t.setFromEmailAddress(JsonNodes.asText(request.path("FromEmailAddress"), null));
        t.setTemplateSubject(JsonNodes.asText(request.path("TemplateSubject"), null));
        t.setTemplateContent(JsonNodes.asText(request.path("TemplateContent"), null));
        t.setSuccessRedirectionURL(JsonNodes.asText(request.path("SuccessRedirectionURL"), null));
        t.setFailureRedirectionURL(JsonNodes.asText(request.path("FailureRedirectionURL"), null));
        return t;
    }

    // List omits TemplateContent (matches AWS); Get includes it.
    private ObjectNode cvetJson(CustomVerificationEmailTemplate t, boolean includeContent) {
        ObjectNode o = objectMapper.createObjectNode();
        o.put("TemplateName", t.getTemplateName());
        o.put("FromEmailAddress", t.getFromEmailAddress());
        // A v1 update can clear the subject or the content; a cleared member is left out.
        if (t.getTemplateSubject() != null) {
            o.put("TemplateSubject", t.getTemplateSubject());
        }
        if (includeContent && t.getTemplateContent() != null) {
            o.put("TemplateContent", t.getTemplateContent());
        }
        o.put("SuccessRedirectionURL", t.getSuccessRedirectionURL());
        o.put("FailureRedirectionURL", t.getFailureRedirectionURL());
        return o;
    }
}
