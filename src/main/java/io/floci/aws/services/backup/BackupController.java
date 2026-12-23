package io.floci.aws.services.backup;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.QueryTimestamps;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.backup.model.BackupJob;
import io.floci.aws.services.backup.model.BackupPlan;
import io.floci.aws.services.backup.model.BackupRule;
import io.floci.aws.services.backup.model.BackupSelection;
import io.floci.aws.services.backup.model.BackupVault;
import io.floci.aws.services.backup.model.BackupVaultNotifications;
import io.floci.aws.services.backup.model.ControlInputParameter;
import io.floci.aws.services.backup.model.ControlScope;
import io.floci.aws.services.backup.model.Framework;
import io.floci.aws.services.backup.model.FrameworkControl;
import io.floci.aws.services.backup.model.Lifecycle;
import io.floci.aws.services.backup.model.RecoveryPoint;
import io.floci.aws.services.backup.model.ReportDeliveryChannel;
import io.floci.aws.services.backup.model.ReportPlan;
import io.floci.aws.services.backup.model.ReportSetting;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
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

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class BackupController {

    private static final Logger LOG = Logger.getLogger(BackupController.class);

    private final BackupService service;
    private final BackupAuditService audit;
    private final BackupRestoreTestingService restoreTesting;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public BackupController(BackupService service, BackupAuditService audit,
                            BackupRestoreTestingService restoreTesting, RegionResolver regionResolver,
                            ObjectMapper objectMapper) {
        this.service = service;
        this.audit = audit;
        this.restoreTesting = restoreTesting;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    // ── Vault ──────────────────────────────────────────────────────────────────

    @PUT
    @Path("/backup-vaults/{backupVaultName}")
    public Response createBackupVault(@Context HttpHeaders headers,
                                       @PathParam("backupVaultName") String vaultName,
                                       String body) throws IOException {
        String region = regionResolver.resolveRegion(headers);
        JsonNode req = objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        String encryptionKeyArn  = textOrNull(req, "EncryptionKeyArn");
        String creatorRequestId  = textOrNull(req, "CreatorRequestId");
        Map<String, String> tags = readStringMap(req, "BackupVaultTags");

        BackupVault vault = service.createBackupVault(vaultName, encryptionKeyArn, creatorRequestId, tags, region);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("BackupVaultName", vault.getBackupVaultName());
        out.put("BackupVaultArn", vault.getBackupVaultArn());
        out.put("CreationDate", vault.getCreationDate());
        return Response.status(200).entity(out).build();
    }

    @PUT
    @Path("/logically-air-gapped-backup-vaults/{backupVaultName}")
    public Response createLogicallyAirGappedBackupVault(@Context HttpHeaders headers,
                                                         @PathParam("backupVaultName") String vaultName,
                                                         String body) throws IOException {
        String region = regionResolver.resolveRegion(headers);
        JsonNode req = objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        BackupVault vault = service.createLogicallyAirGappedBackupVault(vaultName,
                textOrNull(req, "EncryptionKeyArn"),
                textOrNull(req, "CreatorRequestId"),
                readStringMap(req, "BackupVaultTags"),
                longOrNull(req, "MinRetentionDays"),
                longOrNull(req, "MaxRetentionDays"),
                region);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("BackupVaultName", vault.getBackupVaultName());
        out.put("BackupVaultArn", vault.getBackupVaultArn());
        out.put("CreationDate", vault.getCreationDate());
        out.put("VaultState", vault.getVaultState());
        return Response.status(200).entity(out).build();
    }

    @GET
    @Path("/backup-vaults/{backupVaultName}")
    public Response describeBackupVault(@Context HttpHeaders headers,
                                         @PathParam("backupVaultName") String vaultName) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(vaultJson(service.describeBackupVault(vaultName, region))).build();
    }

    @DELETE
    @Path("/backup-vaults/{backupVaultName}")
    public Response deleteBackupVault(@Context HttpHeaders headers,
                                       @PathParam("backupVaultName") String vaultName) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteBackupVault(vaultName, region);
        return Response.noContent().build();
    }

    @GET
    @Path("/backup-vaults/")
    public Response listBackupVaults(@Context HttpHeaders headers,
                                      @QueryParam("vaultType") String byVaultType,
                                      @QueryParam("maxResults") String maxResults,
                                      @QueryParam("nextToken") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<BackupVault> page = service.listBackupVaults(region, byVaultType,
                Pagination.parseMaxResults(maxResults, "InvalidParameterValueException"), nextToken);
        ObjectNode out = objectMapper.createObjectNode();
        ArrayNode list = out.putArray("BackupVaultList");
        page.items().forEach(v -> list.add(vaultJson(v)));
        if (page.nextToken() != null) {
            out.put("NextToken", page.nextToken());
        }
        return Response.ok(out).build();
    }

    /** The vault as AWS reports it: its stored form minus Floci's internal incarnation id. */
    private ObjectNode vaultJson(BackupVault vault) {
        ObjectNode node = objectMapper.valueToTree(vault);
        node.remove(BackupVault.VAULT_ID_FIELD);
        // AWS reports a standard vault as BACKUP_VAULT. Stored standard vaults (including ones
        // persisted before VaultType existed) leave it null, so it is filled here at read time.
        if (vault.getVaultType() == null) {
            node.put("VaultType", "BACKUP_VAULT");
        }
        return node;
    }

    // ── Vault access policy ────────────────────────────────────────────────────
    //
    // These three used to be one unconditional GET that always answered
    // ResourceNotFoundException, on the reasoning that a policy is "an optional,
    // never-configured aspect of a vault in the emulator". That error contract was
    // right and is kept below for the genuinely-unconfigured case; what was missing is
    // any way to configure one. A vault could be created and never given a policy, a
    // lock or a notification target, so every Gruntwork example that configures a vault
    // failed at apply.

    @PUT
    @Path("/backup-vaults/{backupVaultName}/access-policy")
    public Response putBackupVaultAccessPolicy(@Context HttpHeaders headers,
                                                @PathParam("backupVaultName") String vaultName,
                                                String body) throws IOException {
        String region = regionResolver.resolveRegion(headers);
        JsonNode req = objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        // AWS accepts Policy as a JSON string. Terraform sends a string; the console
        // sends a string. An object is accepted too and re-serialised, because refusing
        // it would be stricter than AWS for no benefit to the caller.
        JsonNode policyNode = req.path("Policy");
        String policy = policyNode.isMissingNode() || policyNode.isNull() ? null
                : (policyNode.isString() ? JsonNodes.asText(policyNode) : policyNode.toString());
        service.putBackupVaultAccessPolicy(vaultName, region, policy);
        return Response.noContent().build();
    }

    @GET
    @Path("/backup-vaults/{backupVaultName}/access-policy")
    public Response getBackupVaultAccessPolicy(@Context HttpHeaders headers,
                                                @PathParam("backupVaultName") String vaultName) {
        String region = regionResolver.resolveRegion(headers);
        String policy = service.getBackupVaultAccessPolicy(vaultName, region);
        BackupVault vault = service.describeBackupVault(vaultName, region);
        ObjectNode out = objectMapper.createObjectNode();
        out.put("BackupVaultName", vault.getBackupVaultName());
        out.put("BackupVaultArn", vault.getBackupVaultArn());
        out.put("Policy", policy);
        return Response.ok(out).build();
    }

    @DELETE
    @Path("/backup-vaults/{backupVaultName}/access-policy")
    public Response deleteBackupVaultAccessPolicy(@Context HttpHeaders headers,
                                                   @PathParam("backupVaultName") String vaultName) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteBackupVaultAccessPolicy(vaultName, region);
        return Response.noContent().build();
    }

    // ── Vault notifications ────────────────────────────────────────────────────

    @PUT
    @Path("/backup-vaults/{backupVaultName}/notification-configuration")
    public Response putBackupVaultNotifications(@Context HttpHeaders headers,
                                                 @PathParam("backupVaultName") String vaultName,
                                                 String body) throws IOException {
        String region = regionResolver.resolveRegion(headers);
        JsonNode req = objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        // null, not an empty list, when the member is absent: the service answers a missing
        // parameter with MissingParameterValueException and an empty one with
        // InvalidParameterValueException, and readStringList cannot tell them apart.
        JsonNode eventsNode = req.path("BackupVaultEvents");
        List<String> events = eventsNode.isMissingNode() || eventsNode.isNull() ? null
                : readStringList(eventsNode);
        service.putBackupVaultNotifications(vaultName, region, stringOrNull(req, "SNSTopicArn"), events);
        return Response.noContent().build();
    }

    @GET
    @Path("/backup-vaults/{backupVaultName}/notification-configuration")
    public Response getBackupVaultNotifications(@Context HttpHeaders headers,
                                                 @PathParam("backupVaultName") String vaultName) {
        String region = regionResolver.resolveRegion(headers);
        BackupVaultNotifications notifications = service.getBackupVaultNotifications(vaultName, region);
        BackupVault vault = service.describeBackupVault(vaultName, region);
        ObjectNode out = objectMapper.createObjectNode();
        out.put("BackupVaultName", vault.getBackupVaultName());
        out.put("BackupVaultArn", vault.getBackupVaultArn());
        out.put("SNSTopicArn", notifications.getSnsTopicArn());
        ArrayNode events = out.putArray("BackupVaultEvents");
        notifications.getBackupVaultEvents().forEach(events::add);
        return Response.ok(out).build();
    }

    @DELETE
    @Path("/backup-vaults/{backupVaultName}/notification-configuration")
    public Response deleteBackupVaultNotifications(@Context HttpHeaders headers,
                                                    @PathParam("backupVaultName") String vaultName) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteBackupVaultNotifications(vaultName, region);
        return Response.noContent().build();
    }

    // ── Vault lock ─────────────────────────────────────────────────────────────

    @PUT
    @Path("/backup-vaults/{backupVaultName}/vault-lock")
    public Response putBackupVaultLockConfiguration(@Context HttpHeaders headers,
                                                     @PathParam("backupVaultName") String vaultName,
                                                     String body) throws IOException {
        String region = regionResolver.resolveRegion(headers);
        JsonNode req = objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        service.putBackupVaultLockConfiguration(vaultName, region,
                longOrNull(req, "MinRetentionDays"),
                longOrNull(req, "MaxRetentionDays"),
                longOrNull(req, "ChangeableForDays"));
        return Response.noContent().build();
    }

    @DELETE
    @Path("/backup-vaults/{backupVaultName}/vault-lock")
    public Response deleteBackupVaultLockConfiguration(@Context HttpHeaders headers,
                                                        @PathParam("backupVaultName") String vaultName) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteBackupVaultLockConfiguration(vaultName, region);
        return Response.noContent().build();
    }

    // ── Plan ───────────────────────────────────────────────────────────────────

    @PUT
    @Path("/backup/plans/")
    public Response createBackupPlan(@Context HttpHeaders headers, String body) throws IOException {
        String region = regionResolver.resolveRegion(headers);
        JsonNode req = objectMapper.readTree(body);
        JsonNode planNode = req.path("BackupPlan");
        String planName = JsonNodes.asText(planNode.path("BackupPlanName"));
        List<BackupRule> rules = readRules(planNode.path("Rules"));
        String creatorRequestId = textOrNull(req, "CreatorRequestId");

        BackupPlan plan = service.createBackupPlan(planName, rules, creatorRequestId,
                readStringMap(req, "BackupPlanTags"), region);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("BackupPlanId", plan.getBackupPlanId());
        out.put("BackupPlanArn", plan.getBackupPlanArn());
        out.put("CreationDate", plan.getCreationDate());
        out.put("VersionId", plan.getVersionId());
        return Response.status(200).entity(out).build();
    }

    @GET
    @Path("/backup/plans/{backupPlanId}/")
    public Response getBackupPlan(@PathParam("backupPlanId") String planId) {
        BackupPlan plan = service.getBackupPlan(planId);
        ObjectNode out = objectMapper.createObjectNode();
        out.put("BackupPlanId", plan.getBackupPlanId());
        out.put("BackupPlanArn", plan.getBackupPlanArn());
        out.put("CreationDate", plan.getCreationDate());
        out.put("VersionId", plan.getVersionId());
        ObjectNode planBody = out.putObject("BackupPlan");
        planBody.put("BackupPlanName", plan.getBackupPlanName());
        planBody.set("Rules", objectMapper.valueToTree(plan.getRules()));
        return Response.ok(out).build();
    }

    @POST
    @Path("/backup/plans/{backupPlanId}")
    public Response updateBackupPlan(@PathParam("backupPlanId") String planId, String body) throws IOException {
        JsonNode req = objectMapper.readTree(body);
        JsonNode planNode = req.path("BackupPlan");
        String planName = planNode.has("BackupPlanName") ? JsonNodes.asText(planNode.path("BackupPlanName")) : null;
        List<BackupRule> rules = readRules(planNode.path("Rules"));

        BackupPlan plan = service.updateBackupPlan(planId, planName, rules);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("BackupPlanId", plan.getBackupPlanId());
        out.put("BackupPlanArn", plan.getBackupPlanArn());
        out.put("VersionId", plan.getVersionId());
        return Response.ok(out).build();
    }

    @DELETE
    @Path("/backup/plans/{backupPlanId}")
    public Response deleteBackupPlan(@PathParam("backupPlanId") String planId) {
        BackupPlan plan = service.deleteBackupPlan(planId);
        ObjectNode out = objectMapper.createObjectNode();
        out.put("BackupPlanId", plan.getBackupPlanId());
        out.put("BackupPlanArn", plan.getBackupPlanArn());
        out.put("DeletionDate", plan.getDeletionDate());
        out.put("VersionId", plan.getVersionId());
        return Response.ok(out).build();
    }

    @GET
    @Path("/backup/plans/")
    public Response listBackupPlans(@Context HttpHeaders headers,
                                      @QueryParam("includeDeleted") @DefaultValue("false") boolean includeDeleted,
                                      @QueryParam("maxResults") String maxResults,
                                      @QueryParam("nextToken") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<BackupPlan> page = service.listBackupPlans(region, includeDeleted,
                Pagination.parseMaxResults(maxResults, "InvalidParameterValueException"), nextToken);
        ObjectNode out = objectMapper.createObjectNode();
        ArrayNode list = out.putArray("BackupPlansList");
        for (BackupPlan plan : page.items()) {
            ObjectNode item = objectMapper.createObjectNode();
            item.put("BackupPlanId", plan.getBackupPlanId());
            item.put("BackupPlanArn", plan.getBackupPlanArn());
            item.put("BackupPlanName", plan.getBackupPlanName());
            item.put("CreationDate", plan.getCreationDate());
            item.put("VersionId", plan.getVersionId());
            if (plan.getDeletionDate() != null) {
                item.put("DeletionDate", plan.getDeletionDate());
            }
            list.add(item);
        }
        if (page.nextToken() != null) {
            out.put("NextToken", page.nextToken());
        }
        return Response.ok(out).build();
    }

    // ── Selection ──────────────────────────────────────────────────────────────

    @PUT
    @Path("/backup/plans/{backupPlanId}/selections/")
    public Response createBackupSelection(@PathParam("backupPlanId") String planId,
                                           String body) throws IOException {
        JsonNode req = objectMapper.readTree(body);
        JsonNode selNode = req.path("BackupSelection");
        String selectionName    = JsonNodes.asText(selNode.path("SelectionName"));
        String iamRoleArn       = JsonNodes.asText(selNode.path("IamRoleArn"));
        List<String> resources  = readStringList(selNode.path("Resources"));
        List<String> notResources = readStringList(selNode.path("NotResources"));
        String creatorRequestId = textOrNull(req, "CreatorRequestId");

        BackupSelection sel = service.createBackupSelection(planId, selectionName, iamRoleArn,
                resources, notResources, creatorRequestId);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("SelectionId", sel.getSelectionId());
        out.put("BackupPlanId", sel.getBackupPlanId());
        out.put("CreationDate", sel.getCreationDate());
        return Response.status(200).entity(out).build();
    }

    @GET
    @Path("/backup/plans/{backupPlanId}/selections/{selectionId}")
    public Response getBackupSelection(@PathParam("backupPlanId") String planId,
                                        @PathParam("selectionId") String selectionId) {
        BackupSelection sel = service.getBackupSelection(planId, selectionId);
        ObjectNode out = objectMapper.createObjectNode();
        out.put("BackupPlanId", sel.getBackupPlanId());
        out.put("SelectionId", sel.getSelectionId());
        out.put("CreationDate", sel.getCreationDate());
        ObjectNode selBody = out.putObject("BackupSelection");
        selBody.put("SelectionName", sel.getSelectionName());
        selBody.put("IamRoleArn", sel.getIamRoleArn());
        selBody.set("Resources", objectMapper.valueToTree(sel.getResources()));
        selBody.set("NotResources", objectMapper.valueToTree(sel.getNotResources()));
        return Response.ok(out).build();
    }

    @DELETE
    @Path("/backup/plans/{backupPlanId}/selections/{selectionId}")
    public Response deleteBackupSelection(@PathParam("backupPlanId") String planId,
                                           @PathParam("selectionId") String selectionId) {
        service.deleteBackupSelection(planId, selectionId);
        return Response.noContent().build();
    }

    @GET
    @Path("/backup/plans/{backupPlanId}/selections/")
    public Response listBackupSelections(@PathParam("backupPlanId") String planId) {
        List<BackupSelection> selections = service.listBackupSelections(planId);
        ObjectNode out = objectMapper.createObjectNode();
        ArrayNode list = out.putArray("BackupSelectionsList");
        for (BackupSelection sel : selections) {
            ObjectNode item = objectMapper.createObjectNode();
            item.put("SelectionId", sel.getSelectionId());
            item.put("SelectionName", sel.getSelectionName());
            item.put("BackupPlanId", sel.getBackupPlanId());
            item.put("IamRoleArn", sel.getIamRoleArn());
            item.put("CreationDate", sel.getCreationDate());
            list.add(item);
        }
        return Response.ok(out).build();
    }

    // ── Job ────────────────────────────────────────────────────────────────────

    @PUT
    @Path("/backup-jobs")
    public Response startBackupJob(@Context HttpHeaders headers, String body) throws IOException {
        String region = regionResolver.resolveRegion(headers);
        JsonNode req = objectMapper.readTree(body);
        String vaultName   = JsonNodes.asText(req.path("BackupVaultName"));
        String resourceArn = JsonNodes.asText(req.path("ResourceArn"));
        String iamRoleArn  = JsonNodes.asText(req.path("IamRoleArn"));
        Lifecycle lifecycle = req.has("Lifecycle")
                ? objectMapper.treeToValue(req.path("Lifecycle"), Lifecycle.class)
                : null;

        BackupJob job = service.startBackupJob(vaultName, resourceArn, iamRoleArn, lifecycle, region);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("BackupJobId", job.getBackupJobId());
        out.put("BackupVaultArn", job.getBackupVaultArn());
        out.put("CreationDate", job.getCreationDate());
        out.put("RecoveryPointArn", "");
        return Response.status(200).entity(out).build();
    }

    @GET
    @Path("/backup-jobs/{backupJobId}")
    public Response describeBackupJob(@PathParam("backupJobId") String jobId) {
        return Response.ok(jobJson(service.describeBackupJob(jobId))).build();
    }

    @POST
    @Path("/backup-jobs/{backupJobId}")
    public Response stopBackupJob(@PathParam("backupJobId") String jobId) {
        service.stopBackupJob(jobId);
        return Response.noContent().build();
    }

    @GET
    @Path("/backup-jobs/")
    public Response listBackupJobs(@QueryParam("backupVaultName") String byVaultName,
                                    @QueryParam("state") String byState,
                                    @QueryParam("resourceArn") String byResourceArn,
                                    @QueryParam("resourceType") String byResourceType,
                                    @QueryParam("createdAfter") String createdAfter,
                                    @QueryParam("createdBefore") String createdBefore,
                                    @QueryParam("completeAfter") String completeAfter,
                                    @QueryParam("completeBefore") String completeBefore,
                                    @QueryParam("maxResults") String maxResults,
                                    @QueryParam("nextToken") String nextToken) {
        PaginatedResult<BackupJob> page = service.listBackupJobs(byVaultName, byState, byResourceArn, byResourceType,
                QueryTimestamps.parse("InvalidParameterValueException", "createdAfter", createdAfter),
                QueryTimestamps.parse("InvalidParameterValueException", "createdBefore", createdBefore),
                QueryTimestamps.parse("InvalidParameterValueException", "completeAfter", completeAfter),
                QueryTimestamps.parse("InvalidParameterValueException", "completeBefore", completeBefore),
                Pagination.parseMaxResults(maxResults, "InvalidParameterValueException"), nextToken);
        ObjectNode out = objectMapper.createObjectNode();
        ArrayNode list = out.putArray("BackupJobs");
        page.items().forEach(job -> list.add(jobJson(job)));
        if (page.nextToken() != null) {
            out.put("NextToken", page.nextToken());
        }
        return Response.ok(out).build();
    }

    private ObjectNode jobJson(BackupJob job) {
        ObjectNode node = objectMapper.valueToTree(job);
        node.remove(BackupVault.VAULT_ID_FIELD);
        return node;
    }

    // ── Recovery Point ─────────────────────────────────────────────────────────

    @GET
    @Path("/backup-vaults/{backupVaultName}/recovery-points/{recoveryPointArn}")
    public Response describeRecoveryPoint(@Context HttpHeaders headers,
                                           @PathParam("backupVaultName") String vaultName,
                                           @PathParam("recoveryPointArn") String recoveryPointArn) {
        String region = regionResolver.resolveRegion(headers);
        return Response.ok(service.describeRecoveryPoint(vaultName, recoveryPointArn, region)).build();
    }

    @GET
    @Path("/backup-vaults/{backupVaultName}/recovery-points/")
    public Response listRecoveryPointsByBackupVault(@Context HttpHeaders headers,
                                                     @PathParam("backupVaultName") String vaultName,
                                                     @QueryParam("resourceArn") String byResourceArn,
                                                     @QueryParam("resourceType") String byResourceType,
                                                     @QueryParam("maxResults") String maxResults,
                                                     @QueryParam("nextToken") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<RecoveryPoint> page = service.listRecoveryPointsByBackupVault(vaultName, region,
                byResourceArn, byResourceType,
                Pagination.parseMaxResults(maxResults, "InvalidParameterValueException"), nextToken);
        ObjectNode out = objectMapper.createObjectNode();
        ArrayNode list = out.putArray("RecoveryPoints");
        page.items().forEach(list::addPOJO);
        if (page.nextToken() != null) {
            out.put("NextToken", page.nextToken());
        }
        return Response.ok(out).build();
    }

    @DELETE
    @Path("/backup-vaults/{backupVaultName}/recovery-points/{recoveryPointArn}")
    public Response deleteRecoveryPoint(@Context HttpHeaders headers,
                                         @PathParam("backupVaultName") String vaultName,
                                         @PathParam("recoveryPointArn") String recoveryPointArn) {
        String region = regionResolver.resolveRegion(headers);
        service.deleteRecoveryPoint(vaultName, recoveryPointArn, region);
        return Response.noContent().build();
    }

    // ── Audit Manager: frameworks ──────────────────────────────────────────────

    @POST
    @Path("/audit/frameworks")
    public Response createFramework(@Context HttpHeaders headers, String body) throws IOException {
        String region = regionResolver.resolveRegion(headers);
        JsonNode req = readBody(body);
        BackupRequestShapes.check("CreateFramework", req);
        Framework framework = audit.createFramework(textOrNull(req, "FrameworkName"),
                textOrNull(req, "FrameworkDescription"), readControls(req.path("FrameworkControls")),
                auditTags(req, "FrameworkTags"), textOrNull(req, "IdempotencyToken"), region);
        ObjectNode out = objectMapper.createObjectNode();
        out.put("FrameworkArn", framework.getFrameworkArn());
        out.put("FrameworkName", framework.getFrameworkName());
        return Response.ok(out).build();
    }

    @GET
    @Path("/audit/frameworks/{frameworkName}")
    public Response describeFramework(@Context HttpHeaders headers, @PathParam("frameworkName") String name) {
        Framework framework = audit.describeFramework(name, regionResolver.resolveRegion(headers));
        ObjectNode out = objectMapper.createObjectNode();
        out.put("CreationTime", EpochSeconds.fromMillis(framework.getCreationTimeMillis()));
        out.put("DeploymentStatus", "COMPLETED");
        out.put("FrameworkArn", framework.getFrameworkArn());
        out.set("FrameworkControls", objectMapper.valueToTree(framework.getFrameworkControls()));
        out.put("FrameworkDescription", framework.getFrameworkDescription());
        out.put("FrameworkName", framework.getFrameworkName());
        out.put("FrameworkStatus", "ACTIVE");
        // AWS answers null even for a framework created with a token.
        out.putNull("IdempotencyToken");
        return Response.ok(out).build();
    }

    @PUT
    @Path("/audit/frameworks/{frameworkName}")
    public Response updateFramework(@Context HttpHeaders headers, @PathParam("frameworkName") String name,
                                    String body) throws IOException {
        JsonNode req = readBody(body);
        BackupRequestShapes.check("UpdateFramework", req);
        Framework framework = audit.updateFramework(name, textOrNull(req, "FrameworkDescription"),
                readControls(req.path("FrameworkControls")), regionResolver.resolveRegion(headers));
        ObjectNode out = objectMapper.createObjectNode();
        out.put("CreationTime", EpochSeconds.fromMillis(framework.getCreationTimeMillis()));
        out.put("FrameworkArn", framework.getFrameworkArn());
        out.put("FrameworkName", framework.getFrameworkName());
        return Response.ok(out).build();
    }

    @DELETE
    @Path("/audit/frameworks/{frameworkName}")
    public Response deleteFramework(@Context HttpHeaders headers, @PathParam("frameworkName") String name) {
        audit.deleteFramework(name, regionResolver.resolveRegion(headers));
        return Response.ok().build();
    }

    @GET
    @Path("/audit/frameworks")
    public Response listFrameworks(@Context HttpHeaders headers,
                                   @QueryParam("MaxResults") String maxResults,
                                   @QueryParam("NextToken") String nextToken) {
        PaginatedResult<Framework> page = audit.listFrameworks(
                Pagination.parseMaxResults(maxResults, "MaxResults", "ValidationException"), nextToken,
                regionResolver.resolveRegion(headers));
        ObjectNode out = objectMapper.createObjectNode();
        ArrayNode list = out.putArray("Frameworks");
        for (Framework framework : page.items()) {
            ObjectNode item = list.addObject();
            item.put("CreationTime", EpochSeconds.fromMillis(framework.getCreationTimeMillis()));
            item.put("DeploymentStatus", "COMPLETED");
            item.put("FrameworkArn", framework.getFrameworkArn());
            item.put("FrameworkDescription", framework.getFrameworkDescription());
            item.put("FrameworkName", framework.getFrameworkName());
            item.put("NumberOfControls", framework.getFrameworkControls().size());
        }
        out.put("NextToken", page.nextToken());
        return Response.ok(out).build();
    }

    // ── Audit Manager: report plans ────────────────────────────────────────────

    @POST
    @Path("/audit/report-plans")
    public Response createReportPlan(@Context HttpHeaders headers, String body) throws IOException {
        String region = regionResolver.resolveRegion(headers);
        JsonNode req = readBody(body);
        BackupRequestShapes.check("CreateReportPlan", req);
        ReportPlan plan = audit.createReportPlan(textOrNull(req, "ReportPlanName"),
                textOrNull(req, "ReportPlanDescription"), readChannel(req.path("ReportDeliveryChannel")),
                readSetting(req.path("ReportSetting")), auditTags(req, "ReportPlanTags"),
                textOrNull(req, "IdempotencyToken"), region);
        return Response.ok(reportPlanSummary(plan)).build();
    }

    @GET
    @Path("/audit/report-plans/{reportPlanName}")
    public Response describeReportPlan(@Context HttpHeaders headers, @PathParam("reportPlanName") String name) {
        ObjectNode out = objectMapper.createObjectNode();
        out.set("ReportPlan", reportPlanJson(audit.describeReportPlan(name, regionResolver.resolveRegion(headers)),
                false));
        return Response.ok(out).build();
    }

    @PUT
    @Path("/audit/report-plans/{reportPlanName}")
    public Response updateReportPlan(@Context HttpHeaders headers, @PathParam("reportPlanName") String name,
                                     String body) throws IOException {
        JsonNode req = readBody(body);
        BackupRequestShapes.check("UpdateReportPlan", req);
        ReportPlan plan = audit.updateReportPlan(name, textOrNull(req, "ReportPlanDescription"),
                readChannel(req.path("ReportDeliveryChannel")), readSetting(req.path("ReportSetting")),
                regionResolver.resolveRegion(headers));
        return Response.ok(reportPlanSummary(plan)).build();
    }

    @DELETE
    @Path("/audit/report-plans/{reportPlanName}")
    public Response deleteReportPlan(@Context HttpHeaders headers, @PathParam("reportPlanName") String name) {
        audit.deleteReportPlan(name, regionResolver.resolveRegion(headers));
        return Response.ok().build();
    }

    @GET
    @Path("/audit/report-plans")
    public Response listReportPlans(@Context HttpHeaders headers,
                                    @QueryParam("MaxResults") String maxResults,
                                    @QueryParam("NextToken") String nextToken) {
        PaginatedResult<ReportPlan> page = audit.listReportPlans(
                Pagination.parseMaxResults(maxResults, "MaxResults", "InvalidParameterValueException"), nextToken,
                regionResolver.resolveRegion(headers));
        ObjectNode out = objectMapper.createObjectNode();
        out.put("NextToken", page.nextToken());
        ArrayNode list = out.putArray("ReportPlans");
        page.items().forEach(plan -> list.add(reportPlanJson(plan, true)));
        return Response.ok(out).build();
    }

    private ObjectNode reportPlanSummary(ReportPlan plan) {
        ObjectNode out = objectMapper.createObjectNode();
        out.put("CreationTime", EpochSeconds.fromMillis(plan.getCreationTimeMillis()));
        out.put("ReportPlanArn", plan.getReportPlanArn());
        out.put("ReportPlanName", plan.getReportPlanName());
        return out;
    }

    /**
     * A report plan as Describe answers it, or as List does when {@code listed}: List answers the setting's four lists
     * null, whatever they hold, and keeps {@code NumberOfFrameworks}.
     */
    private ObjectNode reportPlanJson(ReportPlan plan, boolean listed) {
        ObjectNode out = objectMapper.createObjectNode();
        out.put("CreationTime", EpochSeconds.fromMillis(plan.getCreationTimeMillis()));
        out.put("DeploymentStatus", "COMPLETED");
        out.putNull("LastAttemptedExecutionTime");
        out.putNull("LastSuccessfulExecutionTime");
        out.set("ReportDeliveryChannel", objectMapper.valueToTree(plan.getReportDeliveryChannel()));
        out.put("ReportPlanArn", plan.getReportPlanArn());
        out.put("ReportPlanDescription", plan.getReportPlanDescription());
        out.put("ReportPlanName", plan.getReportPlanName());
        ReportSetting setting = plan.getReportSetting();
        ObjectNode settingNode = out.putObject("ReportSetting");
        putList(settingNode, "Accounts", listed ? null : setting.accounts());
        putList(settingNode, "FrameworkArns", listed ? null : setting.frameworkArns());
        settingNode.put("NumberOfFrameworks", setting.frameworkArns().size());
        putList(settingNode, "OrganizationUnits", listed ? null : setting.organizationUnits());
        putList(settingNode, "Regions", listed ? null : setting.regions());
        settingNode.put("ReportTemplate", setting.reportTemplate());
        ObjectNode timing = out.putObject("ReportTiming");
        timing.put("ReportFrequencyHours", 24);
        timing.put("ReportStartHour", 0);
        return out;
    }

    private static void putList(ObjectNode node, String field, List<String> values) {
        if (values == null) {
            node.putNull(field);
        } else {
            ArrayNode array = node.putArray(field);
            values.forEach(array::add);
        }
    }

    private JsonNode readBody(String body) throws IOException {
        return objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
    }

    /** The controls sent, or null when the member is absent: Update keeps the stored controls then. */
    private static List<FrameworkControl> readControls(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        List<FrameworkControl> controls = new ArrayList<>();
        for (JsonNode control : node) {
            List<ControlInputParameter> parameters = new ArrayList<>();
            for (JsonNode parameter : control.path("ControlInputParameters")) {
                parameters.add(new ControlInputParameter(textOrNull(parameter, "ParameterName"),
                        textOrNull(parameter, "ParameterValue")));
            }
            JsonNode scope = control.path("ControlScope");
            controls.add(new FrameworkControl(parameters, textOrNull(control, "ControlName"),
                    scope.isMissingNode() || scope.isNull() ? null
                            : new ControlScope(listOrNull(scope.path("ComplianceResourceIds")),
                                    listOrNull(scope.path("ComplianceResourceTypes")),
                                    mapOrNull(scope.path("Tags")))));
        }
        return controls;
    }

    private static ReportDeliveryChannel readChannel(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        return new ReportDeliveryChannel(listOrNull(node.path("Formats")), textOrNull(node, "S3BucketName"),
                textOrNull(node, "S3KeyPrefix"));
    }

    private static ReportSetting readSetting(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        return new ReportSetting(textOrNull(node, "ReportTemplate"), listOrNull(node.path("FrameworkArns")),
                listOrNull(node.path("Accounts")), listOrNull(node.path("OrganizationUnits")),
                listOrNull(node.path("Regions")));
    }

    /** A list member as sent, a JSON null element kept as null; its shape was checked by {@link BackupRequestShapes}. */
    private static List<String> listOrNull(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        List<String> result = new ArrayList<>();
        node.forEach(element -> result.add(element.isNull() ? null : JsonNodes.asText(element)));
        return result;
    }

    /** The tags of a framework or report plan as sent, a null value kept for the service to refuse as AWS does. */
    private static Map<String, String> auditTags(JsonNode req, String field) {
        Map<String, String> tags = mapOrNull(req.path(field));
        return tags == null ? new HashMap<>() : tags;
    }

    private static Map<String, String> mapOrNull(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        Map<String, String> result = new LinkedHashMap<>();
        node.properties().forEach(entry -> result.put(entry.getKey(),
                entry.getValue().isNull() ? null : JsonNodes.asText(entry.getValue())));
        return result;
    }

    // ── Untag (POST /untag/{arn} with body — distinct from shared DELETE /tags pattern) ──

    @POST
    @Path("/untag/{resourceArn: .*}")
    public Response untagResource(@PathParam("resourceArn") String resourceArn,
                                   String body) throws IOException {
        JsonNode req = objectMapper.readTree(body);
        checkUntag(req);
        List<String> tagKeys = readStringList(req.path("TagKeyList"));
        if (BackupAuditService.isAuditArn(resourceArn)) {
            audit.untagResource(resourceArn, tagKeys);
        } else if (BackupRestoreTestingService.isPlanArn(resourceArn)) {
            restoreTesting.untagResource(resourceArn, tagKeys);
        } else {
            service.untagResource(resourceArn, tagKeys);
        }
        // 200 with an empty body on every Backup resource, as AWS answers (probed).
        return Response.ok().build();
    }

    /** An untag of any Backup resource, checked as AWS checked it on each of them (probed). */
    private static void checkUntag(JsonNode req) {
        BackupRequestShapes.check("UntagResource", req);
        JsonNode keys = req.path("TagKeyList");
        if (keys.isMissingNode() || keys.isNull()) {
            throw BackupTagRefusals.missing(BackupTagRefusals.UNTAG_MISSING);
        }
        for (JsonNode key : keys) {
            if (key.isNull()) {
                throw BackupTagRefusals.nullKey();
            }
        }
        if (keys.isEmpty()) {
            throw BackupTagRefusals.empty(BackupTagRefusals.UNTAG_EMPTY);
        }
    }

    // ── Supported resource types ───────────────────────────────────────────────

    @GET
    @Path("/supported-resource-types")
    public Response getSupportedResourceTypes() {
        ObjectNode out = objectMapper.createObjectNode();
        ArrayNode list = out.putArray("ResourceTypes");
        service.getSupportedResourceTypes().forEach(list::add);
        return Response.ok(out).build();
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    // Absent and null both mean "not supplied", which for these members is meaningful:
    // omitting ChangeableForDays is what selects compliance mode.
    //
    // A present value must be an INTEGRAL NUMBER, and is rejected rather than coerced.
    // asLong() would silently accept anything: 1.5 truncates to 1, true becomes 1, and
    // the string "7" becomes 7 -- so a request AWS rejects with a serialization error
    // would instead succeed here against a value the caller never asked for, and a
    // retention floor could be set from a number that was never sent. Matches the
    // existing shape in KinesisJsonHandler#optionalMaxRecordSize and
    // TimestreamInfluxDbValidation, which reject on !isIntegralNumber() for the same
    // reason. Found by Greptile on the fork PR.
    private static Long longOrNull(JsonNode node, String field) {
        JsonNode n = node.path(field);
        if (n.isMissingNode() || n.isNull()) {
            return null;
        }
        // canConvertToLong as well as isIntegralNumber, because the first alone leaves
        // one coercion open: 18446744073709551623 IS an integral number, and
        // longValue() keeps its low 64 bits, wrapping it to 7, which then passes the
        // retention checks as if the caller had sent it. Kinesis guards the same way
        // with canConvertToInt (KinesisJsonHandler#optionalMaxRecordSize). Rejecting
        // a value we cannot represent is the whole point of not coercing.
        if (!n.isIntegralNumber() || !JsonNodes.canConvertToLong(n)) {
            throw new AwsException("InvalidParameterValueException",
                    field + " must be an integer", 400);
        }
        return JsonNodes.longValue(n);
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode n = node.path(field);
        return n.isMissingNode() || n.isNull() ? null : JsonNodes.asText(n);
    }

    /**
     * Like {@link #textOrNull} but refuses to invent a string out of something that is not one.
     *
     * <p>{@code asText()} coerces: a request carrying {@code "SNSTopicArn": 123} yields the
     * nonblank string {@code "123"}, which passes every present-and-nonblank check the service
     * makes and is stored as the topic. The configuration then reads back as valid while naming a
     * topic that cannot exist. This is the same coercion Greptile found in {@link #longOrNull}
     * above, in the other direction, and it gets the same answer: reject a value we would have to
     * fabricate rather than read.
     *
     * <p>Used for the fields where the fabricated value would survive validation. The advisory
     * ones -- CreatorRequestId and the like -- stay on textOrNull, because a coerced value there
     * is stored and echoed and misleads nobody.
     */
    private static String stringOrNull(JsonNode node, String field) {
        JsonNode n = node.path(field);
        if (n.isMissingNode() || n.isNull()) {
            return null;
        }
        if (!n.isString()) {
            throw new AwsException("InvalidParameterValueException",
                    field + " must be a string", 400);
        }
        return JsonNodes.asText(n);
    }

    private Map<String, String> readStringMap(JsonNode node, String field) {
        JsonNode mapNode = node.path(field);
        if (mapNode.isMissingNode() || mapNode.isNull()) {
            return new HashMap<>();
        }
        if (!mapNode.isObject() || mapNode.properties().stream()
                .anyMatch(entry -> !entry.getValue().isString())) {
            throw new AwsException("InvalidParameterValueException",
                    field + " must be an object with string values", 400);
        }
        Map<String, String> result = new HashMap<>();
        mapNode.properties().forEach(entry -> result.put(entry.getKey(), entry.getValue().stringValue(null)));
        return result;
    }

    private static List<String> readStringList(JsonNode node) {
        List<String> result = new ArrayList<>();
        if (node == null || node.isMissingNode() || node.isNull()) {
            return result;
        }
        node.forEach(n -> result.add(JsonNodes.asText(n)));
        return result;
    }

    private List<BackupRule> readRules(JsonNode rulesNode) throws IOException {
        List<BackupRule> rules = new ArrayList<>();
        if (rulesNode == null || rulesNode.isMissingNode() || !rulesNode.isArray()) {
            return rules;
        }
        for (JsonNode ruleNode : rulesNode) {
            rules.add(objectMapper.treeToValue(ruleNode, BackupRule.class));
        }
        return rules;
    }
}
