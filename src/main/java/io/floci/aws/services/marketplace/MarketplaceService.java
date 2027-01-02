package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.marketplace.model.MarketplaceChangeSetRequest;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@ApplicationScoped
public class MarketplaceService implements Resettable {
    private static final String CATALOG = "AWSMarketplace";
    // How the request-resources table renders a variable no member of the request fills.
    private static final String OPEN_ENTITY_TYPE = "*";
    private static final String REGION = "us-east-1"; // partition-literal: AWS Marketplace is commercial-only and AWS pins its APIs to these regions
    private static final Pattern CLIENT_TOKEN = Pattern.compile("[!-~]{1,64}");
    private static final Pattern RESOURCE_ID = Pattern.compile("[\\w\\-]{1,255}");
    private static final Pattern CHANGE_SET_NAME = Pattern.compile("[\\w\\s+=.:@-]{1,100}");
    private static final Set<String> SUPPORTED_CHANGE_TYPES = Set.of(
            "AddDeliveryOptions", "AddDimension", "AddDimensions", "AddInstanceTypes", "AddRegions",
            "AddRepositories", "AddRevisions", "AllowProductProcurement", "AssociateAudience",
            "AssociateOffers", "AssociateSolution", "CreateBrandingSettings", "CreateExperience",
            "CreateOffer", "CreateOfferSet", "CreateOfferUsingResaleAuthorization", "CreateProcurementPolicy",
            "CreateProduct", "CreateReplacementOffer", "CreateReplacementOfferUsingResaleAuthorization",
            "CreateResaleAuthorization", "CreateSolution", "DenyProductProcurement", "DisassociateAudience",
            "DisassociateOffers", "DisassociateSolution", "ReleaseOffer", "ReleaseOfferSet", "ReleaseProduct",
            "ReleaseResaleAuthorization", "ReleaseSolution", "RestrictDeliveryOptions", "RestrictDimension",
            "RestrictDimensions", "RestrictExperience", "RestrictInstanceTypes", "RestrictRegions", "RestrictResaleAuthorization",
            "ReviveExperience", "UpdateAvailability", "UpdateBrandingSettings", "UpdateBuyerEngagementOptions",
            "UpdateBuyerTargetingTerms", "UpdateBuyerValidityTerms", "UpdateCustomerVerificationTerms",
            "UpdateDeliveryOptions", "UpdateDeliveryOptionsVisibility", "UpdateDimension", "UpdateDimensions",
            "UpdateExperience", "UpdateFutureRegionSupport", "UpdateInformation", "UpdateLegalTerms", "UpdateMarkup",
            "UpdatePaymentScheduleTerms", "UpdatePricingTerms", "UpdateProcurementPolicy", "UpdateRelatedProducts",
            "UpdateRenewalTerms", "UpdateSupportTerms", "UpdateTargeting", "UpdateValidityTerms", "UpdateVisibility");
    private static final Logger LOG = Logger.getLogger(MarketplaceService.class);
    // The members of a stored resource policy that keeps the unique id of a principal it names.
    private static final String POLICY = "policy";
    private static final String PRINCIPAL_IDS = "principalIds";

    private final ObjectMapper mapper;
    private final AccountAwareStorageBackend<JsonNode> entities;
    private final AccountAwareStorageBackend<JsonNode> changeSets;
    private final AccountAwareStorageBackend<JsonNode> resourcePolicies;
    private final AccountAwareStorageBackend<JsonNode> tags;
    private final AccountAwareStorageBackend<JsonNode> assessments;
    private final RequestContext requestContext;
    private final MarketplaceSellerTesting sellerTesting;
    // Keeps the principals a resource policy names by unique id; none outside a running emulator.
    private IamService iamService;

    @Inject
    public MarketplaceService(StorageFactory factory, ObjectMapper mapper, RequestContext requestContext,
                              MarketplaceSellerTesting sellerTesting, IamService iamService) {
        this(factory, mapper, requestContext, sellerTesting);
        this.iamService = iamService;
    }

    public MarketplaceService(StorageFactory factory, ObjectMapper mapper, RequestContext requestContext,
                              MarketplaceSellerTesting sellerTesting) {
        this(mapper,
                factory.create("marketplace", "marketplace-entities.json", type()),
                factory.create("marketplace", "marketplace-change-sets.json", type()),
                factory.create("marketplace", "marketplace-resource-policies.json", type()),
                factory.create("marketplace", "marketplace-tags.json", type()),
                factory.create("marketplace", "marketplace-assessments.json", type()),
                requestContext, sellerTesting);
    }

    MarketplaceService(ObjectMapper mapper,
                       AccountAwareStorageBackend<JsonNode> entities,
                       AccountAwareStorageBackend<JsonNode> changeSets,
                       AccountAwareStorageBackend<JsonNode> resourcePolicies,
                       AccountAwareStorageBackend<JsonNode> tags,
                       AccountAwareStorageBackend<JsonNode> assessments,
                       RequestContext requestContext,
                       MarketplaceSellerTesting sellerTesting) {
        this.mapper = mapper;
        this.entities = entities;
        this.changeSets = changeSets;
        this.resourcePolicies = resourcePolicies;
        this.tags = tags;
        this.assessments = assessments;
        this.requestContext = requestContext;
        this.sellerTesting = sellerTesting;
    }

    private static TypeReference<Map<String, JsonNode>> type() {
        return new TypeReference<>() {};
    }

    public ObjectNode batchDescribeEntities(JsonNode request, String region) {
        validateRegion(region);
        ArrayNode inputs = requireArray(request, "EntityRequestList");
        if (inputs.isEmpty() || inputs.size() > 20) {
            throw validation("EntityRequestList must contain between 1 and 20 items.");
        }
        completePending();
        ObjectNode out = mapper.createObjectNode();
        ObjectNode details = out.putObject("EntityDetails");
        ObjectNode errors = out.putObject("Errors");
        for (JsonNode input : inputs) {
            String catalog = text(input, "Catalog", true);
            String id = text(input, "EntityId", true);
            if (!CATALOG.equals(catalog)) {
                errors.set(id, errorDetail("ValidationException", "Catalog must be AWSMarketplace."));
                continue;
            }
            JsonNode entity = entities.get(id).orElse(null);
            if (entity == null) {
                errors.set(id, errorDetail("ResourceNotFoundException", "Entity not found."));
            } else {
                details.set(id, entity.deepCopy());
            }
        }
        return out;
    }

    public ObjectNode startChangeSet(JsonNode request, String region) {
        validateRegion(region);
        requireCatalog(text(request, "Catalog", true));
        ArrayNode changes = requireArray(request, "ChangeSet");
        if (changes.isEmpty() || changes.size() > 20) {
            throw validation("ChangeSet must contain between 1 and 20 changes.");
        }
        String token = text(request, "ClientRequestToken", false);
        if (token != null && !CLIENT_TOKEN.matcher(token).matches()) {
            throw validation("ClientRequestToken must contain 1 to 64 visible ASCII characters.");
        }
        String name = text(request, "ChangeSetName", false);
        if (name != null && !CHANGE_SET_NAME.matcher(name).matches()) {
            throw validation("ChangeSetName is invalid.");
        }
        String intent = JsonNodes.asText(request.path("Intent"), "APPLY");
        if (!Set.of("APPLY", "VALIDATE").contains(intent)) {
            throw validation("Intent must be APPLY or VALIDATE.");
        }

        JsonNode idempotencyPayload = request.deepCopy();
        MarketplaceChangeSetRequest retry = new MarketplaceChangeSetRequest(token, idempotencyPayload);
        if (token != null) {
            for (JsonNode existing : changeSets.scan(key -> true)) {
                if (!token.equals(JsonNodes.asText(existing.path("ClientRequestToken"), null))) {
                    continue;
                }
                if (!retry.matches(existing.path("_IdempotencyRequest"))) {
                    throw validation("ClientRequestToken was already used with different parameters.");
                }
                return ids(existing);
            }
        }

        ArrayNode normalized = normalizeChanges(changes, region);
        validateNoDuplicateChanges(normalized);
        String id = "cs-" + compactId();
        String arn = arn(region, "AWSMarketplace/ChangeSet/" + id);
        ObjectNode cs = mapper.createObjectNode();
        cs.put("ChangeSetId", id);
        cs.put("ChangeSetArn", arn);
        if (name != null) {
            cs.put("ChangeSetName", name);
        }
        cs.put("Intent", intent);
        cs.put("StartTime", Instant.now().toString());
        cs.put("Status", "PREPARING");
        cs.put("_Region", region);
        cs.set("ChangeSet", normalized);
        if (token != null) {
            cs.put("ClientRequestToken", token);
            cs.set("_IdempotencyRequest", idempotencyPayload);
        }
        changeSets.put(id, cs);
        if (request.path("ChangeSetTags").isArray()) {
            tags.put(arn, request.path("ChangeSetTags").deepCopy());
        }
        return ids(cs);
    }

    public ObjectNode cancelChangeSet(String catalog, String id, String region) {
        validateRegion(region);
        requireCatalog(catalog);
        ObjectNode cs = changeSet(id);
        ensureStoredRegion(cs, region);
        String status = JsonNodes.asText(cs.path("Status"));
        if (!"PREPARING".equals(status) && !"APPLYING".equals(status)) {
            throw new AwsException("ResourceInUseException",
                    "Change set cannot be cancelled in status " + status + ".", 423);
        }
        cs.put("Status", "CANCELLED");
        cs.put("EndTime", Instant.now().toString());
        changeSets.put(id, cs);
        return ids(cs);
    }

    public ObjectNode describeChangeSet(String catalog, String id, String region) {
        validateRegion(region);
        requireCatalog(catalog);
        ObjectNode cs = changeSet(id);
        ensureStoredRegion(cs, region);
        if ("PREPARING".equals(JsonNodes.asText(cs.path("Status")))) {
            applyChangeSet(cs);
            changeSets.put(id, cs);
        }
        return publicChangeSet(cs);
    }

    public ObjectNode listChangeSets(JsonNode request, String region) {
        validateRegion(region);
        requireCatalog(text(request, "Catalog", true));
        completePending();
        List<JsonNode> all = new ArrayList<>(changeSets.scan(key -> true));
        all.removeIf(cs -> !region.equals(JsonNodes.asText(cs.path("_Region"), REGION)));
        all.removeIf(cs -> !matchesChangeSetFilters(cs, request.get("FilterList")));
        sortChangeSets(all, request.get("Sort"));
        return page("ChangeSetSummaryList", all.stream().map(this::changeSummary).toList(), request, 20, 1, 20);
    }

    public ObjectNode describeEntity(String catalog, String id, String region) {
        validateRegion(region);
        requireCatalog(catalog);
        completePending();
        JsonNode entity = entities.get(id).orElseThrow(() -> notFound("Entity", id));
        return (ObjectNode) entity.deepCopy();
    }

    public ObjectNode listEntities(JsonNode request, String region) {
        validateRegion(region);
        requireCatalog(text(request, "Catalog", true));
        String type = text(request, "EntityType", true);
        String ownership = JsonNodes.asText(request.path("OwnershipType"), "SELF");
        if (!Set.of("SELF", "SHARED").contains(ownership)) {
            throw validation("OwnershipType must be SELF or SHARED.");
        }
        completePending();
        if ("SHARED".equals(ownership) || requestsSharedScope(request.get("FilterList"))) {
            return page("EntitySummaryList", List.of(), request, 20, 1, 50);
        }
        if (request.hasNonNull("EntityTypeFilters")) {
            throw validation("EntityTypeFilters are not supported by this local catalog implementation.");
        }
        if (request.hasNonNull("EntityTypeSort")) {
            throw validation("EntityTypeSort is not supported by this local catalog implementation.");
        }
        List<JsonNode> list = new ArrayList<>(entities.scan(key -> true));
        list.removeIf(entity -> !type.equals(baseEntityType(JsonNodes.asText(entity.path("EntityType")))));
        list.removeIf(entity -> !matchesEntityFilters(entity, request.get("FilterList")));
        sortEntities(list, request.get("Sort"));
        return page("EntitySummaryList", list.stream().map(this::entitySummary).toList(), request, 20, 1, 50);
    }

    public ObjectNode catalogListTags(JsonNode request, String region) {
        validateRegion(region);
        String arn = text(request, "ResourceArn", true);
        ensureTaggable(arn);
        ObjectNode out = mapper.createObjectNode();
        out.put("ResourceArn", arn);
        out.set("Tags", tags.get(arn).map(node -> (JsonNode) node.deepCopy()).orElseGet(mapper::createArrayNode));
        return out;
    }

    public ObjectNode catalogTagResource(JsonNode request, String region) {
        validateRegion(region);
        String arn = text(request, "ResourceArn", true);
        ensureTaggable(arn);
        ArrayNode incoming = requireArray(request, "Tags");
        Map<String, String> merged = new LinkedHashMap<>();
        tags.get(arn).ifPresent(old -> old.forEach(tag ->
                merged.put(JsonNodes.asText(tag.path("Key")), JsonNodes.asText(tag.path("Value")))));
        for (JsonNode tag : incoming) {
            merged.put(text(tag, "Key", true), text(tag, "Value", true));
        }
        if (merged.size() > 50) {
            throw validation("A resource can have at most 50 tags.");
        }
        ArrayNode out = mapper.createArrayNode();
        merged.forEach((key, value) -> out.addObject().put("Key", key).put("Value", value));
        tags.put(arn, out);
        return mapper.createObjectNode();
    }

    public ObjectNode catalogUntagResource(JsonNode request, String region) {
        validateRegion(region);
        String arn = text(request, "ResourceArn", true);
        ensureTaggable(arn);
        ArrayNode keys = requireArray(request, "TagKeys");
        Set<String> remove = new HashSet<>();
        keys.forEach(key -> remove.add(JsonNodes.asText(key)));
        ArrayNode out = mapper.createArrayNode();
        tags.get(arn).ifPresent(old -> old.forEach(tag -> {
            if (!remove.contains(JsonNodes.asText(tag.path("Key")))) {
                out.add(tag.deepCopy());
            }
        }));
        tags.put(arn, out);
        return mapper.createObjectNode();
    }

    public ObjectNode putResourcePolicy(JsonNode request, String region) {
        validateRegion(region);
        String arn = text(request, "ResourceArn", true);
        ensureResource(arn);
        String policy = text(request, "Policy", true);
        try {
            mapper.readTree(policy);
        } catch (Exception e) {
            throw validation("Policy must be valid JSON.");
        }
        Map<String, String> kept = iamService == null ? Map.of() : iamService.keptPolicyPrincipals(policy);
        if (kept.isEmpty()) {
            resourcePolicies.put(arn, mapper.getNodeFactory().textNode(policy));
        } else {
            ObjectNode stored = mapper.createObjectNode().put(POLICY, policy);
            kept.forEach(stored.putObject(PRINCIPAL_IDS)::put);
            resourcePolicies.put(arn, stored);
        }
        return mapper.createObjectNode();
    }

    /** Package-private for tests: the IAM that keeps the principals a resource policy names by unique id. */
    void useIamService(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * The policy {@code stored} holds as it is shown and decided, by the ids it keeps: a role or user deleted since by
     * its unique id, as the IAM User Guide says "the principal ID appears in resource-based policies". A policy saved
     * naming none IAM holds is stored as its text alone.
     */
    private String policyAsKept(JsonNode stored) {
        if (!stored.isObject()) {
            return JsonNodes.asText(stored);
        }
        String policy = JsonNodes.asText(stored.path(POLICY));
        Map<String, String> kept = new LinkedHashMap<>();
        stored.path(PRINCIPAL_IDS).properties().forEach(entry -> kept.put(entry.getKey(),
                JsonNodes.asText(entry.getValue())));
        return iamService == null ? policy : iamService.resourcePolicyAsKept(policy, kept);
    }

    /**
     * The resource policy of the entity or change set {@code arn} names, read in the account the ARN names, whichever
     * account asks; empty for another ARN or one with no policy.
     */
    public Optional<String> storedResourcePolicy(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "aws-marketplace")) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(resourcePolicies, AwsArnUtils.parse(arn).accountId(), arn)
                .map(this::policyAsKept);
    }

    /**
     * The ARN of the catalog entity an Entity ARN with its entity type open names, as a request naming an entity by
     * its catalog and id alone gives it, and as {@link #describeEntity} reads an entity by its id in the caller's
     * account; empty for an ARN naming its entity type, or when the ARN's account stores no entity of that id. Read in
     * place, in the ARN's account.
     */
    public Optional<String> storedEntityArn(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "aws-marketplace")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String[] parts = parsed.resource().split("/", -1);
        if (parts.length != 3 || !CATALOG.equals(parts[0]) || !OPEN_ENTITY_TYPE.equals(parts[1])) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(entities, parsed.accountId(), parts[2])
                .map(entity -> JsonNodes.asText(entity.path("EntityArn")))
                .filter(stored -> !stored.isEmpty());
    }

    /**
     * The tags the catalog keeps on the entity or change set an ARN names, read in place in the ARN's account, which
     * IAM's {@code aws:ResourceTag} keys take; empty for any other ARN or one the catalog does not hold.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "aws-marketplace")) {
            return Map.of();
        }
        Map<String, String> found = new LinkedHashMap<>();
        String named = AwsArnUtils.parse(arn).accountId();
        // An assessment's ARN names no account: it is read in the caller's.
        String account = named == null || named.isEmpty() ? accountId() : named;
        AccountAwareStorageBackend.readInAccount(tags, account, arn).ifPresent(list ->
                list.forEach(tag -> found.put(JsonNodes.asText(tag.path("Key")), JsonNodes.asText(tag.path("Value")))));
        return found;
    }

    public ObjectNode getResourcePolicy(String arn, String region) {
        validateRegion(region);
        if (arn == null || arn.isBlank()) {
            throw validation("ResourceArn is required.");
        }
        ensureResource(arn);
        JsonNode policy = resourcePolicies.get(arn).orElseThrow(() -> notFound("Resource policy", arn));
        return mapper.createObjectNode().put("Policy", policyAsKept(policy));
    }

    public ObjectNode deleteResourcePolicy(String arn, String region) {
        validateRegion(region);
        if (arn == null || arn.isBlank()) {
            throw validation("ResourceArn is required.");
        }
        ensureResource(arn);
        if (resourcePolicies.get(arn).isEmpty()) {
            throw notFound("Resource policy", arn);
        }
        resourcePolicies.delete(arn);
        return mapper.createObjectNode();
    }

    public synchronized ObjectNode startAssessment(JsonNode request, String region) {
        validateRegion(region);
        requireCatalog(text(request, "Catalog", true));
        String frameworkId = text(request, "FrameworkId", true);
        MarketplaceSellerTesting.Framework framework = MarketplaceSellerTesting.Framework.of(frameworkId)
                .orElseThrow(() -> validation("FrameworkId " + frameworkId + " can't be started."));
        String entityId = text(request, "EntityId", true);
        JsonNode controls = assessmentControls(request.path("Controls"));
        ArrayNode assessmentTags = assessmentTags(request.path("Tags"));
        String token = text(request, "ClientToken", false);
        if (token != null && !CLIENT_TOKEN.matcher(token).matches()) {
            throw validation("ClientToken must contain 1 to 64 visible ASCII characters.");
        }
        List<JsonNode> existing = assessmentsNewestFirst();
        if (token != null) {
            for (JsonNode assessment : existing) {
                if (!token.equals(JsonNodes.asText(assessment.path("_ClientToken"), null))) {
                    continue;
                }
                if (!request.equals(assessment.path("_Request"))) {
                    throw validation("ClientToken was already used with different parameters.");
                }
                return mapper.createObjectNode().set("AssessmentId", assessment.get("AssessmentId"));
            }
        }
        completePending();
        JsonNode product = entities.get(entityId).orElseThrow(() -> notFound("Entity", entityId));
        if (!MarketplaceProducts.isProduct(product)) {
            throw validation("EntityId must be the ID of a product.");
        }

        JsonNode previous = existing.stream()
                .filter(assessment -> framework.versionedId().equals(JsonNodes.asText(assessment.path("FrameworkId")))
                        && entityId.equals(targetId(assessment, "EntityId")))
                .findFirst().map(assessment -> assessment.path("ControlAssessments"))
                .orElseGet(mapper::createArrayNode);
        Instant now = Instant.now();
        ArrayNode results = sellerTesting.evaluate(framework, product, controls, previous, now);
        String id = "assessment-" + compactId();
        String arn = AwsArnUtils.Arn.of("aws-marketplace", region, "", CATALOG + "/Assessment/" + id).toString();
        ObjectNode assessment = mapper.createObjectNode()
                .put("AssessmentId", id)
                .put("AssessmentArn", arn)
                .put("FrameworkId", framework.versionedId())
                .put("AssessmentResult", MarketplaceSellerTesting.overall(results))
                .put("CreatedAt", now.truncatedTo(ChronoUnit.SECONDS).toString())
                .put("_Sequence", existing.isEmpty() ? 1 : sequence(existing.getFirst()) + 1);
        assessment.putObject("AssessmentTargetSummary").put("EntityId", entityId);
        assessment.set("ControlAssessments", results);
        if (token != null) {
            assessment.put("_ClientToken", token);
            assessment.set("_Request", request.deepCopy());
        }
        assessments.put(id, assessment);
        if (!assessmentTags.isEmpty()) {
            tags.put(arn, assessmentTags);
        }
        return mapper.createObjectNode().put("AssessmentId", id);
    }

    public ObjectNode listAssessments(JsonNode request, String region) {
        validateRegion(region);
        requireCatalog(text(request, "Catalog", true));
        List<JsonNode> list = assessmentsNewestFirst();
        String frameworkId = text(request, "FrameworkId", false);
        if (frameworkId != null) {
            list.removeIf(value -> !frameworkId.equals(baseEntityType(JsonNodes.asText(value.path("FrameworkId")))));
        }
        JsonNode target = request.get("AssessmentTargetFilter");
        if (target != null && !target.isNull()) {
            if (!target.isObject()) {
                throw validation("AssessmentTargetFilter must be an object.");
            }
            String entityId = text(target, "EntityId", false);
            String changeSetId = text(target, "ChangeSetId", false);
            if (entityId != null) {
                list.removeIf(value -> !entityId.equals(targetId(value, "EntityId")));
            }
            if (changeSetId != null) {
                list.removeIf(value -> !changeSetId.equals(targetId(value, "ChangeSetId")));
            }
            if (target.hasNonNull("EntityIds")) {
                if (frameworkId == null || entityId != null || changeSetId != null) {
                    throw validation("EntityIds requires FrameworkId and can't be combined with EntityId or "
                            + "ChangeSetId.");
                }
                keepLatestOfEach(list, requireArray(target, "EntityIds"));
            }
        }
        if (request.hasNonNull("FrameworkFilters")) {
            JsonNode filters = request.get("FrameworkFilters");
            if (!filters.isObject() || filters.size() != 1) {
                throw validation("FrameworkFilters must contain exactly one framework filter.");
            }
            if (frameworkId == null || !filters.has(frameworkId + "Filters")) {
                throw validation("FrameworkFilters must match FrameworkId.");
            }
        }
        return page("AssessmentSummaryList", list.stream().map(this::assessmentSummary).toList(), request, 20, 1, 100);
    }

    public ObjectNode describeAssessment(JsonNode request, String region) {
        validateRegion(region);
        requireCatalog(text(request, "Catalog", true));
        String id = text(request, "AssessmentIdentifier", true);
        JsonNode assessment = assessments.get(id).orElse(null);
        if (assessment == null && id.contains("/")) {
            assessment = assessments.get(id.substring(id.lastIndexOf('/') + 1)).orElse(null);
        }
        if (assessment == null) {
            throw notFound("Assessment", id);
        }
        ObjectNode out = (ObjectNode) assessment.deepCopy();
        out.remove(List.of("_Sequence", "_ClientToken", "_Request"));
        JsonNode controls = out.get("ControlAssessments");
        if (controls != null && controls.isArray()) {
            ObjectNode paged = page("ControlAssessments", toList(controls), request, 20, 1, 100);
            out.set("ControlAssessments", paged.path("ControlAssessments"));
            if (paged.has("NextToken")) {
                out.set("NextToken", paged.get("NextToken"));
            } else {
                out.remove("NextToken");
            }
        }
        return out;
    }

    private List<JsonNode> assessmentsNewestFirst() {
        List<JsonNode> list = new ArrayList<>(assessments.scan(key -> true));
        list.sort(Comparator.comparing((JsonNode value) -> JsonNodes.asText(value.path("CreatedAt")))
                .thenComparingLong(MarketplaceService::sequence).reversed());
        return list;
    }

    private static long sequence(JsonNode assessment) {
        return JsonNodes.asLong(assessment.path("_Sequence"), 0);
    }

    private static String targetId(JsonNode assessment, String field) {
        return JsonNodes.asText(assessment.path("AssessmentTargetSummary").path(field));
    }

    private static void keepLatestOfEach(List<JsonNode> newestFirst, ArrayNode entityIds) {
        if (entityIds.isEmpty() || entityIds.size() > 50) {
            throw validation("EntityIds must contain between 1 and 50 items.");
        }
        Set<String> wanted = new HashSet<>();
        entityIds.forEach(id -> wanted.add(JsonNodes.asText(id)));
        newestFirst.removeIf(value -> !wanted.remove(targetId(value, "EntityId")));
    }

    private JsonNode assessmentControls(JsonNode controls) {
        if (controls.isMissingNode() || controls.isNull()) {
            return mapper.createArrayNode();
        }
        if (!controls.isArray() || controls.isEmpty() || controls.size() > 100) {
            throw validation("Controls must contain between 1 and 100 items.");
        }
        for (JsonNode control : controls) {
            if (!RESOURCE_ID.matcher(text(control, "ControlId", true)).matches()) {
                throw validation("ControlId is invalid.");
            }
        }
        return controls;
    }

    private ArrayNode assessmentTags(JsonNode requested) {
        ArrayNode out = mapper.createArrayNode();
        if (requested.isMissingNode() || requested.isNull()) {
            return out;
        }
        if (!requested.isObject() || requested.size() > 200) {
            throw validation("Tags must be a map of at most 200 tags.");
        }
        requested.properties().forEach(tag -> {
            String value = JsonNodes.asText(tag.getValue());
            if (tag.getKey().isEmpty() || tag.getKey().length() > 128 || value.length() > 256) {
                throw validation("A tag key must have 1 to 128 characters and a tag value at most 256.");
            }
            out.addObject().put("Key", tag.getKey()).put("Value", value);
        });
        return out;
    }

    private ArrayNode normalizeChanges(ArrayNode changes, String region) {
        ArrayNode out = mapper.createArrayNode();
        for (JsonNode raw : changes) {
            if (!raw.isObject()) {
                throw validation("Each ChangeSet entry must be an object.");
            }
            ObjectNode change = (ObjectNode) raw.deepCopy();
            String changeType = text(change, "ChangeType", true);
            if (!SUPPORTED_CHANGE_TYPES.contains(changeType)) {
                throw validation("Unsupported ChangeType: " + changeType + ".");
            }
            if (MarketplaceProducts.isDimensionChange(changeType)
                    && !MarketplaceProducts.areDimensions(MarketplaceProducts.changedDimensions(change, mapper))) {
                throw validation(changeType + " requires a list of dimensions with a Key and Types.");
            }
            JsonNode entity = change.get("Entity");
            if (entity == null || !entity.isObject()) {
                throw validation("Each change requires Entity.");
            }
            String type = text(entity, "Type", true);
            String identifier = text(entity, "Identifier", false);
            if (identifier == null || "@1".equals(identifier)) {
                identifier = idForType(type);
                ((ObjectNode) entity).put("Identifier", identifier);
            }
            change.put("EntityArn", arn(region,
                    "AWSMarketplace/" + arnEntityType(type) + "/" + identifier));
            out.add(change);
        }
        return out;
    }

    private void validateNoDuplicateChanges(ArrayNode changes) {
        Set<String> seen = new HashSet<>();
        for (JsonNode change : changes) {
            String key = JsonNodes.asText(change.path("ChangeType")) + "|"
                    + JsonNodes.asText(change.path("Entity").path("Identifier"));
            if (!seen.add(key)) {
                throw validation("A change set cannot contain the same change type for the same entity more than once.");
            }
        }
    }

    private void applyChangeSet(ObjectNode changeSet) {
        changeSet.put("Status", "APPLYING");
        if (!"VALIDATE".equals(JsonNodes.asText(changeSet.path("Intent")))) {
            for (JsonNode change : changeSet.path("ChangeSet")) {
                String changeType = JsonNodes.asText(change.path("ChangeType"));
                JsonNode reference = change.path("Entity");
                String type = JsonNodes.asText(reference.path("Type"));
                String id = JsonNodes.asText(reference.path("Identifier"));
                if (changeType.toLowerCase(Locale.ROOT).startsWith("delete")) {
                    entities.delete(id);
                    continue;
                }
                ObjectNode entity = entities.get(id)
                        .filter(JsonNode::isObject)
                        .map(node -> (ObjectNode) node.deepCopy())
                        .orElseGet(mapper::createObjectNode);
                entity.put("EntityType", type);
                entity.put("EntityIdentifier", id);
                entity.put("EntityId", id);
                entity.put("EntityArn", arn(JsonNodes.asText(changeSet.path("_Region"), REGION),
                        "AWSMarketplace/" + arnEntityType(type) + "/" + id));
                entity.put("LastModifiedDate", Instant.now().toString());
                if (MarketplaceProducts.isDimensionChange(changeType)) {
                    MarketplaceProducts.applyDimensions(entity, change, mapper);
                    entities.put(id, entity);
                    continue;
                }
                JsonNode previous = entity.deepCopy();
                JsonNode details = change.get("DetailsDocument");
                if (details != null && !details.isNull()) {
                    entity.set("DetailsDocument", details.deepCopy());
                    MarketplaceProducts.keepDimensions(previous, entity);
                }
                JsonNode legacy = change.get("Details");
                if (legacy != null && !legacy.isNull()) {
                    entity.put("Details", JsonNodes.asText(legacy));
                    if (!entity.has("DetailsDocument")) {
                        try {
                            entity.set("DetailsDocument", mapper.readTree(JsonNodes.asText(legacy)));
                        } catch (Exception parseError) {
                            LOG.debug("Legacy Marketplace Details is not JSON; preserving it as an opaque string.",
                                    parseError);
                        }
                    }
                }
                entities.put(id, entity);
            }
        }
        changeSet.put("Status", "SUCCEEDED");
        changeSet.put("EndTime", Instant.now().toString());
    }

    private void completePending() {
        for (String key : changeSets.keys()) {
            JsonNode node = changeSets.get(key).orElse(null);
            if (node instanceof ObjectNode objectNode
                    && REGION.equals(JsonNodes.asText(objectNode.path("_Region"), REGION))
                    && "PREPARING".equals(JsonNodes.asText(objectNode.path("Status")))) {
                applyChangeSet(objectNode);
                changeSets.put(key, objectNode);
            }
        }
    }

    private boolean matchesChangeSetFilters(JsonNode changeSet, JsonNode filters) {
        if (filters == null || filters.isNull()) {
            return true;
        }
        validateFilterList(filters);
        for (JsonNode filter : filters) {
            String name = text(filter, "Name", true);
            ArrayNode values = requireArray(filter, "ValueList");
            if (values.isEmpty() || values.size() > 10) {
                throw validation("Filter ValueList must contain between 1 and 10 values.");
            }
            boolean match = switch (name) {
                case "ChangeSetName" -> contains(values, JsonNodes.asText(changeSet.path("ChangeSetName")));
                case "Status" -> contains(values, JsonNodes.asText(changeSet.path("Status")));
                case "EntityId" -> anyChangeEntityMatches(changeSet, values);
                case "BeforeStartTime" -> compareTime(JsonNodes.asText(changeSet.path("StartTime"), null), values, true);
                case "AfterStartTime" -> compareTime(JsonNodes.asText(changeSet.path("StartTime"), null), values, false);
                case "BeforeEndTime" -> compareTime(JsonNodes.asText(changeSet.path("EndTime"), null), values, true);
                case "AfterEndTime" -> compareTime(JsonNodes.asText(changeSet.path("EndTime"), null), values, false);
                case "Scope" -> !contains(values, "SharedWithMe");
                default -> throw validation("Unsupported ListChangeSets filter: " + name + ".");
            };
            if (!match) {
                return false;
            }
        }
        return true;
    }

    private boolean matchesEntityFilters(JsonNode entity, JsonNode filters) {
        if (filters == null || filters.isNull()) {
            return true;
        }
        validateFilterList(filters);
        for (JsonNode filter : filters) {
            String name = text(filter, "Name", true);
            ArrayNode values = requireArray(filter, "ValueList");
            if (values.isEmpty() || values.size() > 10) {
                throw validation("Filter ValueList must contain between 1 and 10 values.");
            }
            if ("Scope".equals(name)) {
                if (contains(values, "SharedWithMe")) {
                    return false;
                }
                continue;
            }
            if (!"EntityId".equals(name)) {
                throw validation("Unsupported ListEntities filter: " + name + ".");
            }
            if (!contains(values, JsonNodes.asText(entity.path("EntityId")))) {
                return false;
            }
        }
        return true;
    }

    private static void validateFilterList(JsonNode filters) {
        if (!filters.isArray() || filters.isEmpty() || filters.size() > 8) {
            throw validation("FilterList must contain between 1 and 8 filters.");
        }
    }

    private static boolean requestsSharedScope(JsonNode filters) {
        if (filters == null || !filters.isArray()) {
            return false;
        }
        for (JsonNode filter : filters) {
            if ("Scope".equals(JsonNodes.asText(filter.path("Name")))) {
                for (JsonNode value : filter.path("ValueList")) {
                    if ("SharedWithMe".equals(JsonNodes.asText(value))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private void sortChangeSets(List<JsonNode> values, JsonNode sort) {
        String sortBy = sort == null || sort.isNull() ? "StartTime" : JsonNodes.asText(sort.path("SortBy"), "StartTime");
        if (!Set.of("StartTime", "EndTime").contains(sortBy)) {
            throw validation("ListChangeSets SortBy must be StartTime or EndTime.");
        }
        boolean ascending = sort != null && "ASCENDING".equals(JsonNodes.asText(sort.path("SortOrder")));
        validateSortOrder(sort);
        Comparator<JsonNode> comparator = Comparator.comparing(value -> JsonNodes.asText(value.path(sortBy), ""));
        values.sort(ascending ? comparator : comparator.reversed());
    }

    private void sortEntities(List<JsonNode> values, JsonNode sort) {
        String sortBy = sort == null || sort.isNull() ? "LastModifiedDate" : JsonNodes.asText(sort.path("SortBy"), "LastModifiedDate");
        if (!Set.of("LastModifiedDate", "EntityId").contains(sortBy)) {
            throw validation("ListEntities SortBy must be LastModifiedDate or EntityId.");
        }
        boolean ascending = sort != null && "ASCENDING".equals(JsonNodes.asText(sort.path("SortOrder")));
        validateSortOrder(sort);
        Comparator<JsonNode> comparator = Comparator.comparing(value -> JsonNodes.asText(value.path(sortBy), ""));
        values.sort(ascending ? comparator : comparator.reversed());
    }

    private static void validateSortOrder(JsonNode sort) {
        if (sort == null || sort.isNull() || !sort.hasNonNull("SortOrder")) {
            return;
        }
        String order = JsonNodes.asText(sort.path("SortOrder"));
        if (!Set.of("ASCENDING", "DESCENDING").contains(order)) {
            throw validation("SortOrder must be ASCENDING or DESCENDING.");
        }
    }

    private static boolean anyChangeEntityMatches(JsonNode changeSet, ArrayNode values) {
        for (JsonNode change : changeSet.path("ChangeSet")) {
            if (contains(values, JsonNodes.asText(change.path("Entity").path("Identifier")))) {
                return true;
            }
        }
        return false;
    }

    private static boolean contains(ArrayNode values, String actual) {
        for (JsonNode value : values) {
            if (value.isString() && JsonNodes.asText(value).equals(actual)) {
                return true;
            }
        }
        return false;
    }

    private static boolean compareTime(String actualValue, ArrayNode values, boolean before) {
        if (actualValue == null) {
            return false;
        }
        Instant actual;
        try {
            actual = Instant.parse(actualValue);
        } catch (DateTimeParseException e) {
            return false;
        }
        for (JsonNode value : values) {
            try {
                Instant boundary = Instant.parse(JsonNodes.asText(value));
                if (before ? actual.isBefore(boundary) : actual.isAfter(boundary)) {
                    return true;
                }
            } catch (DateTimeParseException e) {
                throw validation("Time filters must use ISO-8601 timestamps.");
            }
        }
        return false;
    }

    private ObjectNode publicChangeSet(JsonNode changeSet) {
        ObjectNode copy = (ObjectNode) changeSet.deepCopy();
        copy.remove(List.of("ClientRequestToken", "_IdempotencyRequest", "_Region"));
        return copy;
    }

    private ObjectNode ids(JsonNode changeSet) {
        return mapper.createObjectNode()
                .put("ChangeSetId", JsonNodes.asText(changeSet.path("ChangeSetId")))
                .put("ChangeSetArn", JsonNodes.asText(changeSet.path("ChangeSetArn")));
    }

    private ObjectNode changeSet(String id) {
        if (id == null || id.isBlank()) {
            throw validation("ChangeSetId is required.");
        }
        JsonNode node = changeSets.get(id).orElseThrow(() -> notFound("Change set", id));
        if (!node.isObject()) {
            throw new AwsException("InternalServiceException", "Stored change set is invalid.", 500);
        }
        return (ObjectNode) node.deepCopy();
    }

    private JsonNode changeSummary(JsonNode changeSet) {
        ObjectNode out = mapper.createObjectNode();
        for (String field : List.of("ChangeSetId", "ChangeSetArn", "ChangeSetName", "StartTime", "EndTime", "Status")) {
            if (changeSet.has(field)) {
                out.set(field, changeSet.get(field));
            }
        }
        ArrayNode entityIds = out.putArray("EntityIdList");
        Set<String> unique = new LinkedHashSet<>();
        changeSet.path("ChangeSet").forEach(change -> unique.add(JsonNodes.asText(change.path("Entity").path("Identifier"))));
        unique.forEach(entityIds::add);
        return out;
    }

    private JsonNode entitySummary(JsonNode entity) {
        ObjectNode out = mapper.createObjectNode();
        out.put("Name", entityName(entity));
        out.put("EntityType", baseEntityType(JsonNodes.asText(entity.path("EntityType"))));
        out.put("EntityId", JsonNodes.asText(entity.path("EntityId")));
        out.put("EntityArn", JsonNodes.asText(entity.path("EntityArn")));
        out.put("LastModifiedDate", JsonNodes.asText(entity.path("LastModifiedDate")));
        return out;
    }

    private static String entityName(JsonNode entity) {
        JsonNode details = entity.path("DetailsDocument");
        for (String field : List.of("ProductTitle", "OfferName", "OfferSetName", "Name", "Title")) {
            if (details.hasNonNull(field) && !JsonNodes.asText(details.path(field)).isBlank()) {
                return JsonNodes.asText(details.path(field));
            }
        }
        return JsonNodes.asText(entity.path("EntityIdentifier"));
    }

    private JsonNode assessmentSummary(JsonNode assessment) {
        ObjectNode out = mapper.createObjectNode();
        for (String field : List.of("AssessmentArn", "AssessmentId", "FrameworkId", "AssessmentTargetSummary",
                "FrameworkSummary", "AssessmentResult", "CreatedAt", "ExpiresAt")) {
            if (assessment.has(field)) {
                out.set(field, assessment.get(field));
            }
        }
        return out;
    }

    private ObjectNode page(String name, List<JsonNode> values, JsonNode request,
                            int defaultSize, int min, int max) {
        int size = request.path("MaxResults").isInt() ? JsonNodes.asInt(request.path("MaxResults"), 0) : defaultSize;
        if (size < min || size > max) {
            throw validation("MaxResults is out of range.");
        }
        int offset = decodeToken(JsonNodes.asText(request.path("NextToken"), null));
        if (offset > values.size()) {
            throw validation("NextToken is invalid.");
        }
        int end = Math.min(values.size(), offset + size);
        ObjectNode out = mapper.createObjectNode();
        ArrayNode array = out.putArray(name);
        values.subList(offset, end).forEach(value -> array.add(value.deepCopy()));
        if (end < values.size()) {
            out.put("NextToken", Integer.toString(end));
        }
        return out;
    }

    private static int decodeToken(String token) {
        if (token == null || token.isBlank()) {
            return 0;
        }
        try {
            int value = Integer.parseInt(token);
            if (value < 0) {
                throw new NumberFormatException();
            }
            return value;
        } catch (NumberFormatException e) {
            throw validation("NextToken is invalid.");
        }
    }

    private ObjectNode errorDetail(String code, String message) {
        return mapper.createObjectNode().put("ErrorCode", code).put("ErrorMessage", message);
    }

    private void ensureTaggable(String arn) {
        if (assessments.scan(key -> true).stream()
                .noneMatch(assessment -> arn.equals(JsonNodes.asText(assessment.path("AssessmentArn"))))) {
            ensureResource(arn);
        }
    }

    private void ensureResource(String arn) {
        boolean exists = entities.scan(key -> true).stream()
                .anyMatch(entity -> arn.equals(JsonNodes.asText(entity.path("EntityArn"))))
                || changeSets.scan(key -> true).stream()
                .anyMatch(changeSet -> arn.equals(JsonNodes.asText(changeSet.path("ChangeSetArn"))));
        if (!exists) {
            throw notFound("Resource", arn);
        }
    }

    private static ArrayNode requireArray(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || !value.isArray()) {
            throw validation(field + " is required and must be an array.");
        }
        return (ArrayNode) value;
    }

    private static String text(JsonNode node, String field, boolean required) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull() || !value.isString() || JsonNodes.asText(value).isBlank()) {
            if (required) {
                throw validation(field + " is required.");
            }
            return null;
        }
        return JsonNodes.asText(value);
    }

    private static void requireCatalog(String catalog) {
        if (catalog == null || catalog.isBlank()) {
            throw validation("Catalog is required.");
        }
        if (!CATALOG.equals(catalog)) {
            throw validation("Catalog must be AWSMarketplace.");
        }
    }

    private static void validateRegion(String region) {
        if (!REGION.equals(region)) {
            throw validation("AWS Marketplace Catalog API is available only in us-east-1."); // partition-literal: AWS's message text
        }
    }

    private static void ensureStoredRegion(JsonNode changeSet, String region) {
        if (!region.equals(JsonNodes.asText(changeSet.path("_Region"), REGION))) {
            throw notFound("Change set", JsonNodes.asText(changeSet.path("ChangeSetId")));
        }
    }

    private static String baseEntityType(String type) {
        int version = type.indexOf('@');
        return version < 0 ? type : type.substring(0, version);
    }

    private static String idForType(String type) {
        String prefix = type.toLowerCase(Locale.ROOT).contains("offer") ? "offer-" : "prod-";
        return prefix + compactId();
    }

    private static String arnEntityType(String type) {
        return baseEntityType(type);
    }

    private static String compactId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private String arn(String region, String resource) {
        return AwsArnUtils.Arn.of("aws-marketplace", region, accountId(), resource).toString();
    }

    private String accountId() {
        return requestContext == null || requestContext.getAccountId() == null
                ? "000000000000" : requestContext.getAccountId();
    }

    private static List<JsonNode> toList(JsonNode array) {
        List<JsonNode> values = new ArrayList<>();
        array.forEach(values::add);
        return values;
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 422);
    }

    private static AwsException notFound(String kind, String id) {
        return new AwsException("ResourceNotFoundException", kind + " " + id + " was not found.", 404);
    }

    @Override
    public void clear() {
        entities.clear();
        changeSets.clear();
        resourcePolicies.clear();
        tags.clear();
        assessments.clear();
    }
}
