package io.floci.aws.services.account;

import io.floci.aws.core.common.JsonErrorResponseUtils;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.account.model.AcceptedPrimaryEmail;
import io.floci.aws.services.account.model.AccountInformation;
import io.floci.aws.services.account.model.AlternateContact;
import io.floci.aws.services.account.model.GovCloudAccount;
import io.floci.aws.services.account.model.MpaConfiguration;
import io.floci.aws.services.account.model.MpaConfigurationRequest;
import io.floci.aws.services.account.model.PrimaryContact;
import io.floci.aws.services.account.model.PrimaryEmailUpdate;
import io.floci.aws.services.account.model.RegionStatus;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.temporal.ChronoUnit;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class AccountController {
    private static final String APPROVED = "APPROVED";

    private final AccountService accountService;
    private final MpaConfigurationService mpaConfigurations;
    private final ObjectMapper objectMapper;
    private final RequestContext requestContext;

    @Inject
    public AccountController(AccountService accountService, MpaConfigurationService mpaConfigurations,
                             ObjectMapper objectMapper, RequestContext requestContext) {
        this.accountService = accountService;
        this.mpaConfigurations = mpaConfigurations;
        this.objectMapper = objectMapper;
        this.requestContext = requestContext;
    }

    @POST
    @Path("/putAlternateContact")
    public Response putAlternateContact(String body) {
        accountService.putAlternateContact(requestContext.getAccountId(), readTree(body));
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    @POST
    @Path("/getAlternateContact")
    public Response getAlternateContact(String body) {
        AlternateContact contact = accountService.getAlternateContact(requestContext.getAccountId(), readTree(body));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("AlternateContact", objectMapper.valueToTree(contact));
        return Response.ok(response).build();
    }

    @POST
    @Path("/deleteAlternateContact")
    public Response deleteAlternateContact(String body) {
        accountService.deleteAlternateContact(requestContext.getAccountId(), readTree(body));
        return Response.ok().build();
    }

    @POST
    @Path("/putContactInformation")
    public Response putContactInformation(String body) {
        accountService.putContactInformation(requestContext.getAccountId(), readTree(body));
        return Response.ok().build();
    }

    @POST
    @Path("/getContactInformation")
    public Response getContactInformation(String body) {
        PrimaryContact contact = accountService.getContactInformation(requestContext.getAccountId(), readTree(body));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ContactInformation", objectMapper.valueToTree(contact.contactInformation()));
        response.put("VerificationStatus", contact.verificationStatus());
        return Response.ok(response).build();
    }

    @POST
    @Path("/sendPhoneNumberVerification")
    public Response sendPhoneNumberVerification(String body) {
        String status = accountService.sendPhoneNumberVerification(
                requestContext.getAccountId(), readTree(body), requestContext.getRegion());
        return Response.ok(objectMapper.createObjectNode().put("Status", status)).build();
    }

    @POST
    @Path("/verifyPhoneNumber")
    public Response verifyPhoneNumber(String body) {
        String status = accountService.verifyPhoneNumber(requestContext.getAccountId(), readTree(body));
        return Response.ok(objectMapper.createObjectNode().put("Status", status)).build();
    }

    @POST
    @Path("/getAccountInformation")
    public Response getAccountInformation(String body) {
        AccountInformation information = accountService.getAccountInformation(
                requestContext.getAccountId(), readTree(body));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("AccountId", information.accountId());
        if (information.accountName() != null) {
            response.put("AccountName", information.accountName());
        }
        if (information.accountCreatedDate() != null) {
            response.put("AccountCreatedDate",
                    information.accountCreatedDate().truncatedTo(ChronoUnit.SECONDS).toString());
        }
        response.put("AccountState", information.accountState());
        return Response.ok(response).build();
    }

    @POST
    @Path("/putAccountName")
    public Response putAccountName(String body) {
        accountService.putAccountName(requestContext.getAccountId(), readTree(body));
        return Response.ok().build();
    }

    @POST
    @Path("/listRegions")
    public Response listRegions(String body) {
        PaginatedResult<RegionStatus> page = accountService.listRegions(
                requestContext.getAccountId(), readTree(body), requestContext.getRegion());
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode regions = response.putArray("Regions");
        page.items().forEach(status -> regions.add(regionNode(status)));
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/getRegionOptStatus")
    public Response getRegionOptStatus(String body) {
        return Response.ok(regionNode(accountService.getRegionOptStatus(
                requestContext.getAccountId(), readTree(body), requestContext.getRegion()))).build();
    }

    @POST
    @Path("/enableRegion")
    public Response enableRegion(String body) {
        accountService.enableRegion(requestContext.getAccountId(), readTree(body), requestContext.getRegion());
        return Response.ok().build();
    }

    @POST
    @Path("/disableRegion")
    public Response disableRegion(String body) {
        accountService.disableRegion(requestContext.getAccountId(), readTree(body), requestContext.getRegion());
        return Response.ok().build();
    }

    @POST
    @Path("/getPrimaryEmail")
    public Response getPrimaryEmail(String body) {
        String email = accountService.getPrimaryEmail(requestContext.getAccountId(), readTree(body));
        return Response.ok(objectMapper.createObjectNode().put("PrimaryEmail", email)).build();
    }

    @POST
    @Path("/startPrimaryEmailUpdate")
    public Response startPrimaryEmailUpdate(String body) {
        String status = accountService.startPrimaryEmailUpdate(
                requestContext.getAccountId(), readTree(body), requestContext.getRegion());
        return Response.ok(objectMapper.createObjectNode().put("Status", status)).build();
    }

    @POST
    @Path("/acceptPrimaryEmailUpdate")
    public Response acceptPrimaryEmailUpdate(String body) {
        AcceptedPrimaryEmail accepted = accountService.acceptPrimaryEmailUpdate(
                requestContext.getAccountId(), readTree(body));
        ObjectNode response = objectMapper.createObjectNode().put("Status", accepted.status());
        putPresent(response, "MpaSessionArn", accepted.mpaSessionArn());
        return Response.ok(response).build();
    }

    @POST
    @Path("/getPrimaryEmailUpdateStatus")
    public Response getPrimaryEmailUpdateStatus(String body) {
        PrimaryEmailUpdate update = accountService.getPrimaryEmailUpdateStatus(
                requestContext.getAccountId(), readTree(body));
        ObjectNode response = objectMapper.createObjectNode().put("Status", update.status())
                .put("UpdatedAt", update.updatedAt().getEpochSecond());
        if (update.mpaSessionArn() != null) {
            response.putObject("MpaStatus").put("SessionArn", update.mpaSessionArn()).put("Status", APPROVED);
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/putMpaConfiguration")
    public Response putMpaConfiguration(String body) {
        MpaConfigurationRequest started = mpaConfigurations.put(requestContext.getAccountId(), readTree(body));
        ObjectNode response = objectMapper.createObjectNode();
        putPresent(response, "CurrentTeamSessionArn", started.currentTeamSessionArn());
        response.put("NewTeamSessionArn", started.newTeamSessionArn());
        return Response.accepted(response).build();
    }

    @POST
    @Path("/getMpaConfiguration")
    public Response getMpaConfiguration(String body) {
        MpaConfiguration configuration = mpaConfigurations.get(requestContext.getAccountId(), readTree(body));
        ObjectNode response = objectMapper.createObjectNode();
        putPresent(response, "MpaApprovalTeamArn", configuration.teamArn());
        putPresent(response, "ProtectedActionsVersion", configuration.protectedActionsVersion());
        MpaConfigurationRequest request = configuration.request();
        if (request != null) {
            ObjectNode details = response.putObject("ConfigurationRequest");
            putPresent(details, "CurrentTeamSessionArn", request.currentTeamSessionArn());
            putPresent(details, "NewTeamSessionArn", request.newTeamSessionArn());
            details.put("Operation", request.operation()).put("Status", APPROVED);
            putPresent(details, "RequestedTeamArn", request.requestedTeamArn());
            putPresent(details, "RequestedProtectedActionsVersion", request.requestedVersion());
            details.put("StartedAt", request.startedAt().truncatedTo(ChronoUnit.SECONDS).toString())
                    .put("CompletedAt", request.completedAt().truncatedTo(ChronoUnit.SECONDS).toString());
        }
        return Response.ok(response).build();
    }

    @POST
    @Path("/deleteMpaConfiguration")
    public Response deleteMpaConfiguration(String body) {
        MpaConfigurationRequest started = mpaConfigurations.delete(requestContext.getAccountId(), readTree(body));
        return Response.accepted(objectMapper.createObjectNode()
                .put("MpaSessionArn", started.currentTeamSessionArn())).build();
    }

    @POST
    @Path("/getGovCloudAccountInformation")
    public Response getGovCloudAccountInformation(String body) {
        GovCloudAccount linked = accountService.getGovCloudAccountInformation(
                requestContext.getAccountId(), readTree(body));
        return Response.ok(objectMapper.createObjectNode().put("GovCloudAccountId", linked.accountId())
                .put("AccountState", linked.state())).build();
    }

    private static void putPresent(ObjectNode node, String member, String value) {
        if (value != null) {
            node.put(member, value);
        }
    }

    private ObjectNode regionNode(RegionStatus status) {
        return objectMapper.createObjectNode().put("RegionName", status.regionName())
                .put("RegionOptStatus", status.regionOptStatus());
    }

    private JsonNode readTree(String body) {
        JsonNode request;
        try {
            request = objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
        }
        if (!request.isObject()) {
            throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
        }
        return request;
    }
}
