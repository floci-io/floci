package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.ses.model.AccountSuppressionAttributes;
import io.floci.aws.services.ses.model.AccountVdmAttributes;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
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

import static io.floci.aws.services.ses.SesV2Json.coerceBoolean;
import static io.floci.aws.services.ses.SesV2Json.coerceBooleanOrFalse;
import static io.floci.aws.services.ses.SesV2Json.readOptionBody;
import static io.floci.aws.services.ses.SesV2Json.remapV1Exception;
import static io.floci.aws.services.ses.SesV2Json.stringMemberOrAbsent;

/**
 * SES V2 account-level endpoints ({@code /v2/email/account}). The settings live in
 * {@link SesAccountService}; {@code GetAccount} also reads the account
 * suppression attributes from {@link SesSuppressionService} and the sent-mail count from
 * {@link SesSentEmailService}, a read-only composition that needs no facade orchestration, so this
 * controller does not depend on {@link SesService}.
 */
@Path("/v2/email")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class SesAccountController {

    private static final Logger LOG = Logger.getLogger(SesAccountController.class);

    private final SesAccountService accountService;
    private final SesSuppressionService suppressionService;
    private final SesSentEmailService sentEmailService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public SesAccountController(SesAccountService accountService,
                                SesSuppressionService suppressionService,
                                SesSentEmailService sentEmailService,
                                RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.accountService = accountService;
        this.suppressionService = suppressionService;
        this.sentEmailService = sentEmailService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @GET
    @Path("/account")
    public Response getAccount(@Context HttpHeaders headers) {
        String region = regionResolver.resolveRegion(headers);
        long sentCount = sentEmailService.countInRegion(region);
        boolean sendingEnabled = accountService.isAccountSendingEnabled(region);
        AccountSuppressionAttributes suppression =
                suppressionService.getAccountSuppressionAttributes(region);

        ObjectNode result = objectMapper.createObjectNode();
        result.put("DedicatedIpAutoWarmupEnabled",
                accountService.isDedicatedIpAutoWarmupEnabled(region));
        result.put("EnforcementStatus", "HEALTHY");
        result.put("ProductionAccessEnabled", true);
        result.put("SendingEnabled", sendingEnabled);

        result.putObject("DeliveryAttributes")
                .put("SharedPoolDeliveryMode", accountService.getSharedPoolDeliveryMode(region));

        ObjectNode sendQuota = result.putObject("SendQuota");
        sendQuota.put("Max24HourSend", 200.0);
        sendQuota.put("MaxSendRate", 1.0);
        sendQuota.put("SentLast24Hours", (double) sentCount);

        ObjectNode suppressionAttrs = result.putObject("SuppressionAttributes");
        ArrayNode reasons = suppressionAttrs.putArray("SuppressedReasons");
        for (String r : suppression.getSuppressedReasons()) {
            reasons.add(r);
        }

        // AWS only surfaces VdmAttributes once VDM has been configured for the region (an untouched
        // region omits the key entirely), and only adds the Dashboard/Guardian sub-attributes while
        // VdmEnabled is ENABLED.
        accountService.findAccountVdmAttributes(region).ifPresent(vdm -> {
            ObjectNode vdmAttrs = result.putObject("VdmAttributes");
            vdmAttrs.put("VdmEnabled", featureStatus(vdm.vdmEnabled()));
            if (vdm.vdmEnabled()) {
                vdmAttrs.putObject("DashboardAttributes")
                        .put("EngagementMetrics", featureStatus(vdm.engagementMetrics()));
                vdmAttrs.putObject("GuardianAttributes")
                        .put("OptimizedSharedDelivery", featureStatus(vdm.optimizedSharedDelivery()));
            }
        });

        // Like VdmAttributes, AWS omits Details until PutAccountDetails has run for the region.
        accountService.findAccountDetails(region).ifPresent(details -> {
            ObjectNode d = result.putObject("Details");
            d.put("MailType", details.mailType());
            d.put("WebsiteURL", details.websiteUrl());
            if (details.contactLanguage() != null) {
                d.put("ContactLanguage", details.contactLanguage());
            }
            if (details.useCaseDescription() != null) {
                d.put("UseCaseDescription", details.useCaseDescription());
            }
            if (details.additionalContactEmailAddresses() != null
                    && !details.additionalContactEmailAddresses().isEmpty()) {
                ArrayNode addrs = d.putArray("AdditionalContactEmailAddresses");
                details.additionalContactEmailAddresses().forEach(addrs::add);
            }
            ObjectNode review = d.putObject("ReviewDetails");
            review.put("Status", details.reviewStatus());
            review.put("CaseId", details.caseId());
        });

        return Response.ok(result).build();
    }

    @PUT
    @Path("/account/vdm")
    public Response putAccountVdmAttributes(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            SesV2RequestShapes.check("PutAccountVdmAttributes", request);
            JsonNode vdm = request.path("VdmAttributes");
            if (vdm.isMissingNode() || vdm.isNull()) {
                throw new AwsException("BadRequestException", "VdmAttributes is required.", 400);
            }
            boolean vdmEnabled = parseFeatureStatus(vdm, "VdmEnabled",
                    "vdmAttributes.vdmEnabled", true);
            boolean engagement = parseFeatureStatus(
                    vdm.path("DashboardAttributes"), "EngagementMetrics",
                    "vdmAttributes.dashboardAttributes.engagementMetrics", false);
            boolean osd = parseFeatureStatus(
                    vdm.path("GuardianAttributes"), "OptimizedSharedDelivery",
                    "vdmAttributes.guardianAttributes.optimizedSharedDelivery", false);
            accountService.putAccountVdmAttributes(region,
                    new AccountVdmAttributes(vdmEnabled, engagement, osd));
            LOG.infov("SES V2 PutAccountVdmAttributes: enabled={0}, engagement={1}, osd={2}",
                    vdmEnabled, engagement, osd);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @POST
    @Path("/account/details")
    public Response putAccountDetails(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);

            // Parse every member first (rejecting wrong JSON types as a serialization error, the way
            // AWS does before validation), then validate the parsed values together so all constraint
            // violations are aggregated into one response.
            String mailType = stringMemberOrAbsent(request, "MailType");
            String websiteUrl = stringMemberOrAbsent(request, "WebsiteURL");
            String contactLanguage = stringMemberOrAbsent(request, "ContactLanguage");
            String useCaseDescription = stringMemberOrAbsent(request, "UseCaseDescription");

            List<String> additionalContacts = null;
            JsonNode contacts = request.path("AdditionalContactEmailAddresses");
            if (!contacts.isMissingNode() && !contacts.isNull()) {
                // A typed list member: reject a non-array, and reject non-string elements, rather than
                // coercing (asText would turn 123 into "123"), matching how AWS rejects type mismatches.
                if (!contacts.isArray()) {
                    throw new AwsException("SerializationException", null, 400);
                }
                additionalContacts = new ArrayList<>();
                for (JsonNode node : contacts) {
                    if (!node.isString()) {
                        throw new AwsException("SerializationException", null, 400);
                    }
                    additionalContacts.add(node.stringValue(null));
                }
            }
            JsonNode productionAccess = request.path("ProductionAccessEnabled");
            boolean productionAccessEnabled = !productionAccess.isMissingNode() && !productionAccess.isNull()
                    && coerceBoolean(productionAccess);

            // The service owns validation and the synthetic review/case so they can't be bypassed; the
            // controller only parses the REST JSON and rejects wrong JSON types.
            accountService.putAccountDetails(region, mailType, websiteUrl, contactLanguage,
                    useCaseDescription, additionalContacts, productionAccessEnabled);
            LOG.infov("SES V2 PutAccountDetails: region={0}, mailType={1}", region, mailType);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @POST
    @Path("/account/delivery")
    public Response putAccountDeliveryAttributes(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            String mode = stringMemberOrAbsent(request, "SharedPoolDeliveryMode");
            accountService.putSharedPoolDeliveryMode(region, mode);
            LOG.infov("SES V2 PutAccountDeliveryAttributes: region={0}, mode={1}", region, mode);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @PUT
    @Path("/account/dedicated-ips/warmup")
    public Response putAccountDedicatedIpWarmupAttributes(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            JsonNode enabledNode = request.path("AutoWarmupEnabled");
            // AutoWarmupEnabled has a default of false: the SDK omits it when false, so a missing
            // member is treated as false rather than rejected. A present value goes through the
            // shared SES v2 boolean coercion.
            boolean enabled = coerceBooleanOrFalse(enabledNode);
            accountService.setDedicatedIpAutoWarmup(region, enabled);
            LOG.infov("SES V2 PutAccountDedicatedIpWarmupAttributes: {0}", enabled);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @PUT
    @Path("/account/suppression")
    public Response putAccountSuppressionAttributes(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            SesV2RequestShapes.check("PutAccountSuppressionAttributes", request);
            List<String> reasons = new ArrayList<>();
            for (JsonNode r : request.path("SuppressedReasons")) {
                if (r.isNull()) {
                    throw new AwsException("BadRequestException",
                            "SuppressedReasons entries must be strings.", 400);
                }
                reasons.add(r.stringValue(null));
            }
            suppressionService.putAccountSuppressionAttributes(region, reasons);
            LOG.infov("SES V2 PutAccountSuppressionAttributes: {0}", reasons);
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        }
    }

    @PUT
    @Path("/account/sending")
    public Response putAccountSendingAttributes(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            JsonNode request = readOptionBody(objectMapper, body);
            accountService.setAccountSendingEnabled(region,
                    coerceBooleanOrFalse(request.path("SendingEnabled")));
            return Response.ok(objectMapper.createObjectNode()).build();
        } catch (AwsException e) {
            throw remapV1Exception(e);
        } catch (Exception e) {
            throw new AwsException("BadRequestException", e.getMessage(), 400);
        }
    }

    private static String featureStatus(boolean enabled) {
        return enabled ? "ENABLED" : "DISABLED";
    }

    // Parse an AWS FeatureStatus (ENABLED/DISABLED) field. A required member that is absent, or any
    // value outside the enum, is a Smithy BadRequestException the way AWS returns it; an absent
    // optional member defaults to DISABLED (false).
    private static boolean parseFeatureStatus(JsonNode parent, String field, String path, boolean required) {
        JsonNode node = parent.path(field);
        if (node.isMissingNode() || node.isNull()) {
            if (required) {
                throw SmithyValidationErrors.badRequest(
                        SmithyValidationErrors.notNull(path));
            }
            return false;
        }
        if (node.isString()) {
            String value = JsonNodes.asText(node);
            if ("ENABLED".equals(value)) {
                return true;
            }
            if ("DISABLED".equals(value)) {
                return false;
            }
        }
        throw SmithyValidationErrors.badRequest(
                "Value at '" + path
                        + "' failed to satisfy constraint: Member must satisfy enum value set: [ENABLED, DISABLED]");
    }
}
