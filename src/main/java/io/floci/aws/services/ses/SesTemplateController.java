package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ses.model.EmailTemplate;
import io.floci.aws.services.ses.model.Tag;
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

import java.util.List;

import static io.floci.aws.services.ses.SesV2Json.parseTagsArray;
import static io.floci.aws.services.ses.SesV2Json.putTimestamp;
import static io.floci.aws.services.ses.SesV2Json.readOptionBody;
import static io.floci.aws.services.ses.SesV2Json.remapV1Exception;

/**
 * SES V2 email-template endpoints ({@code /v2/email/templates}). Talks to
 * {@link SesTemplateService} directly; only
 * {@code DeleteEmailTemplate} goes through the {@link SesService} facade, which wraps the delete in
 * the tenant-association guard.
 */
@Path("/v2/email")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class SesTemplateController {

    private static final Logger LOG = Logger.getLogger(SesTemplateController.class);

    private final SesTemplateService templateService;
    private final SesService sesService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public SesTemplateController(SesTemplateService templateService, SesService sesService,
                                 RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.templateService = templateService;
        this.sesService = sesService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/templates")
    public Response createEmailTemplate(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            String templateName = JsonNodes.asText(request.path("TemplateName"), null);
            if (templateName == null || templateName.isEmpty()) {
                throw new AwsException("BadRequestException", "TemplateName is required.", 400);
            }
            EmailTemplate template = parseTemplateContent(templateName, request.path("TemplateContent"));
            List<Tag> parsedTags = parseTagsArray(request.path("Tags"));
            if (parsedTags != null) {
                template.setTags(parsedTags);
            }
            templateService.createTemplate(template, region, regionResolver.getAccountId());
            LOG.infov("SES V2 CreateEmailTemplate: {0}", templateName);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @GET
    @Path("/templates")
    public Response listEmailTemplates(@Context HttpHeaders headers,
                                       @QueryParam("PageSize") String pageSize,
                                       @QueryParam("NextToken") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<EmailTemplate> page = templateService.listTemplates(region,
                SesListPaging.V2_LIST_EMAIL_TEMPLATES, SesListPaging.parseQueryPageSize(pageSize), nextToken);
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode items = result.putArray("TemplatesMetadata");
        for (EmailTemplate t : page.items()) {
            ObjectNode item = objectMapper.createObjectNode();
            item.put("TemplateName", t.getTemplateName());
            putTimestamp(item, "CreatedTimestamp", t.getCreatedTimestamp());
            items.add(item);
        }
        result.put("NextToken", page.nextToken());
        return Response.ok(result).build();
    }

    @GET
    @Path("/templates/{templateName}")
    public Response getEmailTemplate(@Context HttpHeaders headers,
                                      @PathParam("templateName") String templateName) {
        String region = regionResolver.resolveRegion(headers);
        try {
            EmailTemplate template = templateService.getTemplate(templateName, region);
            return Response.ok(buildTemplateResponse(template)).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @PUT
    @Path("/templates/{templateName}")
    public Response updateEmailTemplate(@Context HttpHeaders headers,
                                         @PathParam("templateName") String templateName,
                                         String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            EmailTemplate template = parseTemplateContent(templateName, request.path("TemplateContent"));
            templateService.updateTemplate(template, region);
            LOG.infov("SES V2 UpdateEmailTemplate: {0}", templateName);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @DELETE
    @Path("/templates/{templateName}")
    public Response deleteEmailTemplate(@Context HttpHeaders headers,
                                         @PathParam("templateName") String templateName) {
        String region = regionResolver.resolveRegion(headers);
        try {
            sesService.deleteTemplate(templateName, region);
            LOG.infov("SES V2 DeleteEmailTemplate: {0}", templateName);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @POST
    @Path("/templates/{templateName}/render")
    public Response testRenderEmailTemplate(@Context HttpHeaders headers,
                                             @PathParam("templateName") String templateName,
                                             String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            if (body == null || body.isEmpty()) {
                throw new AwsException("BadRequestException", "Request body is required.", 400);
            }
            JsonNode request = readOptionBody(objectMapper, body);
            JsonNode templateDataNode = request.path("TemplateData");
            if (!templateDataNode.isMissingNode() && !templateDataNode.isNull()
                    && !templateDataNode.isString()) {
                throw new AwsException("BadRequestException",
                        "TemplateData must be a JSON-encoded string.", 400);
            }
            String templateDataRaw = JsonNodes.asText(templateDataNode, "");
            String rendered = templateService.renderTestTemplate(templateName, templateDataRaw,
                    region, regionResolver.getAccountId());
            ObjectNode result = objectMapper.createObjectNode();
            result.put("RenderedTemplate", rendered);
            return Response.ok(result).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    private EmailTemplate parseTemplateContent(String templateName, JsonNode content) {
        String subject = JsonNodes.asText(content.path("Subject"), null);
        String text = JsonNodes.asText(content.path("Text"), null);
        String html = JsonNodes.asText(content.path("Html"), null);
        return new EmailTemplate(templateName, subject, text, html);
    }

    private ObjectNode buildTemplateResponse(EmailTemplate template) {
        ObjectNode result = objectMapper.createObjectNode();
        result.put("TemplateName", template.getTemplateName());
        ObjectNode content = result.putObject("TemplateContent");
        if (template.getSubject() != null) {
            content.put("Subject", template.getSubject());
        }
        if (template.getTextPart() != null) {
            content.put("Text", template.getTextPart());
        }
        if (template.getHtmlPart() != null) {
            content.put("Html", template.getHtmlPart());
        }
        ArrayNode tags = result.putArray("Tags");
        for (Tag t : template.getTags()) {
            ObjectNode tagNode = objectMapper.createObjectNode();
            tagNode.put("Key", t.key());
            tagNode.put("Value", t.value());
            tags.add(tagNode);
        }
        return result;
    }
}
