package io.floci.aws.services.acm;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateOptions;
import io.floci.aws.services.acm.model.CertificateStatus;
import io.floci.aws.services.acm.model.DomainValidation;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.acm.model.ListResult;
import io.floci.aws.services.acm.model.ResourceRecord;
import io.floci.aws.services.acm.model.RevocationReason;
import io.floci.aws.services.acm.model.ValidationMethod;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * JSON handler for AWS Certificate Manager (ACM) API operations.
 *
 * <p>Implements the AWS JSON 1.1 protocol for ACM operations including
 * certificate request, import, export, listing, and lifecycle management.</p>
 *
 * @see <a href="https://docs.aws.amazon.com/acm/latest/APIReference/Welcome.html">AWS ACM API Reference</a>
 */
@ApplicationScoped
public class AcmJsonHandler {

    private static final Logger LOG = Logger.getLogger(AcmJsonHandler.class);

    private final AcmService service;
    private final ObjectMapper objectMapper;

    @Inject
    public AcmJsonHandler(AcmService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region) {
        return switch (action) {
            case "RequestCertificate" -> handleRequestCertificate(request, region);
            case "DescribeCertificate" -> handleDescribeCertificate(request, region);
            case "GetCertificate" -> handleGetCertificate(request, region);
            case "ListCertificates" -> handleListCertificates(request, region);
            case "DeleteCertificate" -> handleDeleteCertificate(request, region);
            case "ImportCertificate" -> handleImportCertificate(request, region);
            case "ExportCertificate" -> handleExportCertificate(request, region);
            case "AddTagsToCertificate" -> handleAddTagsToCertificate(request, region);
            case "ListTagsForCertificate" -> handleListTagsForCertificate(request, region);
            case "RemoveTagsFromCertificate" -> handleRemoveTagsFromCertificate(request, region);
            case "GetAccountConfiguration" -> handleGetAccountConfiguration(request, region);
            case "PutAccountConfiguration" -> handlePutAccountConfiguration(request, region);
            case "UpdateCertificateOptions" -> handleUpdateCertificateOptions(request, region);
            case "RevokeCertificate" -> handleRevokeCertificate(request, region);
            case "RenewCertificate" -> handleRenewCertificate(request, region);
            case "ResendValidationEmail" -> handleResendValidationEmail(request, region);
            case "ListCertificateDomainValidations" -> handleListCertificateDomainValidations(request, region);
            case "SearchCertificates" -> handleSearchCertificates(request, region);
            default -> Response.status(400)
                .entity(new AwsErrorResponse("UnsupportedOperation", "Operation " + action + " is not supported."))
                .build();
        };
    }

    private Response handleListCertificateDomainValidations(JsonNode request, String region) {
        Certificate cert = service.getCertificate(request.path("CertificateArn").asText(null), region);
        int maxItems = request.path("MaxItems").asInt(1000);
        if (maxItems < 1 || maxItems > 1000) {
            throw SmithyValidationErrors.validationException(
                SmithyValidationErrors.outOfRange("maxItems", maxItems, 1, 1000));
        }
        String after = request.path("NextToken").asText(null);
        List<DomainValidation> all = cert.getDomainValidationOptions();
        int start = 0;
        if (after != null) {
            // The token is the last domain the previous page returned.
            start = all.stream().map(DomainValidation::domainName).toList().indexOf(after) + 1;
            if (start == 0) {
                throw new AwsException("ValidationException", "Invalid next token.", 400);
            }
        }
        List<DomainValidation> page = all.subList(start, Math.min(all.size(), start + maxItems));
        ArrayNode summaries = objectMapper.createArrayNode();
        for (DomainValidation dv : page) {
            ObjectNode config = objectMapper.createObjectNode();
            config.put("ValidationMethod", dv.validationMethod());
            config.put("ValidationStatus", dv.validationStatus());
            ObjectNode challenge = objectMapper.createObjectNode();
            if (dv.resourceRecord() != null) {
                challenge.putObject("DnsValidationChallenge").set("ResourceRecord", resourceRecordNode(dv));
            } else if (dv.validationEmails() != null) {
                ObjectNode email = challenge.putObject("EmailValidationChallenge");
                email.put("ValidationDomain", dv.validationDomain());
                dv.validationEmails().forEach(email.putArray("ValidationEmails")::add);
            }
            config.set("ValidationChallenge", challenge);
            ObjectNode summary = summaries.addObject();
            summary.put("DomainName", dv.domainName());
            summary.set("ActiveValidationConfiguration", config);
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.set("DomainValidationSummaryList", summaries);
        if (start + page.size() < all.size() && !page.isEmpty()) {
            response.put("NextToken", page.get(page.size() - 1).domainName());
        }
        return Response.ok(response).build();
    }

    private ObjectNode resourceRecordNode(DomainValidation dv) {
        ObjectNode rrNode = objectMapper.createObjectNode();
        rrNode.put("Name", dv.resourceRecord().name());
        rrNode.put("Type", dv.resourceRecord().type());
        rrNode.put("Value", dv.resourceRecord().value());
        return rrNode;
    }

    private Response handleSearchCertificates(JsonNode request, String region) {
        JsonNode statement = request.path("FilterStatement");
        int limit = request.path("MaxResults").asInt(100);
        if (limit < 1 || limit > 500) {
            throw SmithyValidationErrors.validationException(
                SmithyValidationErrors.outOfRange("maxResults", limit, 1, 500));
        }
        boolean descending = "DESCENDING".equals(request.path("SortOrder").asText(null));
        String sortBy = request.path("SortBy").asText(null);
        if (sortBy != null && !"CREATED_AT".equals(sortBy)) {
            throw SmithyValidationErrors.validationException(
                "Value '" + sortBy + "' at 'sortBy' failed to satisfy constraint: "
                    + "Member must satisfy enum value set: [CREATED_AT]");
        }
        if (!statement.isMissingNode() && !statement.isNull() && !statement.isObject()) {
            throw SmithyValidationErrors.validationException(
                "Value at 'filterStatement' failed to satisfy constraint: Member must be a structure");
        }
        ListResult result = service.searchCertificates(
            statement.isObject() ? searchPredicate(statement) : c -> true, region, limit,
            request.path("NextToken").asText(null), descending, true);
        Map<String, List<String>> consumers = service.certificateInUseBy(result.certificates());
        ArrayNode results = objectMapper.createArrayNode();
        for (Certificate cert : result.certificates()) {
            ObjectNode meta = objectMapper.createObjectNode();
            if (cert.getCreatedAt() != null) {
                meta.put("CreatedAt", EpochSeconds.fromInstant(cert.getCreatedAt()));
            }
            if (cert.getImportedAt() != null) {
                meta.put("ImportedAt", EpochSeconds.fromInstant(cert.getImportedAt()));
            }
            if (cert.getIssuedAt() != null) {
                meta.put("IssuedAt", EpochSeconds.fromInstant(cert.getIssuedAt()));
            }
            meta.put("InUse", !consumers.get(cert.getArn()).isEmpty());
            meta.put("Status", cert.getStatus().name());
            meta.put("Type", cert.getType().name());
            if (cert.getCertOptions() != null && cert.getCertOptions().export() != null) {
                meta.put("ExportOption", cert.getCertOptions().export());
            }
            if (cert.getValidationMethod() != null) {
                meta.put("ValidationMethod", cert.getValidationMethod().name());
            }
            ObjectNode entry = results.addObject();
            entry.put("CertificateArn", cert.getArn());
            entry.putObject("CertificateMetadata").set("AcmCertificateMetadata", meta);
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Results", results);
        if (result.nextToken() != null) {
            response.put("NextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    private static final Set<String> SEARCH_METADATA_FILTERS = Set.of("Status", "Type", "ValidationMethod");

    /**
     * A CertificateFilterStatement as a predicate. Each of the three unions (statement, filter, metadata
     * filter) must carry exactly one member. Of the filter it understands CertificateArn and the Status,
     * Type and ValidationMethod of AcmCertificateMetadataFilter; any other member is refused rather than
     * ignored, which would answer every certificate to a question it was not asked.
     */
    private Predicate<Certificate> searchPredicate(JsonNode statement) {
        String member = exactlyOneMember(statement, "CertificateFilterStatement");
        JsonNode value = statement.path(member);
        if ("Filter".equals(member)) {
            return filterPredicate(value);
        }
        if ("Not".equals(member)) {
            return searchPredicate(value).negate();
        }
        if (!"And".equals(member) && !"Or".equals(member)) {
            throw unsupportedFilter();
        }
        if (!value.isArray() || value.isEmpty() || value.size() > 15) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.sizeOutOfRange(
                "filterStatement." + member.toLowerCase(), value.size(), 1, 15));
        }
        Predicate<Certificate> combined = null;
        for (JsonNode child : value) {
            Predicate<Certificate> next = searchPredicate(child);
            combined = combined == null ? next : "And".equals(member) ? combined.and(next) : combined.or(next);
        }
        return combined;
    }

    private Predicate<Certificate> filterPredicate(JsonNode filter) {
        String member = exactlyOneMember(filter, "CertificateFilter");
        if ("CertificateArn".equals(member)) {
            String arn = filter.path(member).asText();
            return c -> c.getArn().equals(arn);
        }
        if (!"AcmCertificateMetadataFilter".equals(member)) {
            throw unsupportedFilter();
        }
        JsonNode meta = filter.path(member);
        String key = exactlyOneMember(meta, "AcmCertificateMetadataFilter");
        if (!SEARCH_METADATA_FILTERS.contains(key)) {
            throw unsupportedFilter();
        }
        String wanted = meta.path(key).asText();
        if ("Status".equals(key)) {
            return c -> c.getStatus().name().equals(wanted);
        }
        if ("Type".equals(key)) {
            return c -> c.getType().name().equals(wanted);
        }
        return c -> c.getValidationMethod() != null && c.getValidationMethod().name().equals(wanted);
    }

    /** The one member a union carries; none, or several, is ValidationException naming what the request set. */
    private static String exactlyOneMember(JsonNode union, String name) {
        List<String> members = new ArrayList<>();
        if (union.isObject()) {
            union.propertyNames().iterator().forEachRemaining(members::add);
        }
        if (members.size() != 1) {
            throw new AwsException("ValidationException", "Each " + name + " must contain exactly one member. A "
                + name + " in your request contains the members [" + String.join(", ", members) + "].", 400);
        }
        return members.get(0);
    }

    private static AwsException unsupportedFilter() {
        return new AwsException("ValidationException",
            "Only the CertificateArn, Status, Type and ValidationMethod filters are supported", 400);
    }

    private Response handleResendValidationEmail(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"), null);
        String domain = JsonNodes.asText(request.path("Domain"), null);
        String validationDomain = JsonNodes.asText(request.path("ValidationDomain"), null);
        if (certificateArn == null || certificateArn.isBlank() || domain == null || domain.isBlank() || validationDomain == null || validationDomain.isBlank()) {
            return Response.status(400).entity(new AwsErrorResponse("ValidationException", "Required parameter is missing")).build();
        }
        Certificate cert = service.describeCertificate(certificateArn, region);
        boolean domainMatchesCertificate = domain.equalsIgnoreCase(cert.getDomainName())
            || cert.getSubjectAlternativeNames().stream().anyMatch(domain::equalsIgnoreCase);
        if (!domainMatchesCertificate || !AcmService.isValidationDomainOf(domain, validationDomain)) {
            return Response.status(400)
                .entity(new AwsErrorResponse("InvalidDomainValidationOptionsException",
                    "One or more values in the DomainValidationOption structure is incorrect."))
                .build();
        }
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleRequestCertificate(JsonNode request, String region) {
        String domainName = JsonNodes.asText(request.path("DomainName"), null);
        if (domainName == null || domainName.isBlank()) {
            return Response.status(400)
                .entity(new AwsErrorResponse("ValidationException",
                    SmithyValidationErrors.notNull("domainName")))
                .build();
        }
        JsonNode sanNode = request.path("SubjectAlternativeNames");
        if (sanNode.isArray() && sanNode.isEmpty()) {
            throw SmithyValidationErrors.validationException(
                "Value '[]' at 'subjectAlternativeNames' failed to satisfy "
                    + "constraint: Member must have length greater than or equal to 1");
        }
        List<String> sans = parseStringList(sanNode);
        ValidationMethod validationMethod = parseValidationMethod(JsonNodes.asText(request.path("ValidationMethod"), null));
        String idempotencyToken = JsonNodes.asText(request.path("IdempotencyToken"), null);
        KeyAlgorithm keyAlgorithm = KeyAlgorithm.fromAwsName(JsonNodes.asText(request.path("KeyAlgorithm"), null));
        String certAuthorityArn = JsonNodes.asText(request.path("CertificateAuthorityArn"), null);
        CertificateOptions options = parseOptions(request.path("Options"));
        Map<String, String> tags = parseTags(request.path("Tags"));
        Map<String, String> validationDomains = parseDomainValidationOptions(request.path("DomainValidationOptions"));

        Certificate cert = service.requestCertificate(domainName, sans, validationMethod,
            idempotencyToken, keyAlgorithm, certAuthorityArn, options, tags, validationDomains, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("CertificateArn", cert.getArn());
        return Response.ok(response).build();
    }

    private Response handleDescribeCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"));
        Certificate cert = service.describeCertificate(certificateArn, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("Certificate", buildCertificateDetail(cert));
        return Response.ok(response).build();
    }

    private Response handleGetCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"));
        Certificate cert = service.getCertificate(certificateArn, region);

        // AWS returns RequestInProgressException for certificates still pending validation
        if (cert.getStatus() == CertificateStatus.PENDING_VALIDATION) {
            throw new AwsException("RequestInProgressException",
                "Certificate " + certificateArn + " in account " + AwsArnUtils.parse(certificateArn).accountId()
                    + " not yet issued", 400);
        }

        ObjectNode response = objectMapper.createObjectNode();
        response.put("Certificate", cert.getCertificateBody());
        if (cert.getCertificateChain() != null) {
            response.put("CertificateChain", cert.getCertificateChain());
        }
        return Response.ok(response).build();
    }

    private Response handleListCertificates(JsonNode request, String region) {
        List<CertificateStatus> statuses = parseCertificateStatuses(request.path("CertificateStatuses"));
        List<KeyAlgorithm> keyTypes = parseKeyTypes(request.path("Includes").path("keyTypes"));
        int maxItems = JsonNodes.asInt(request.path("MaxItems"), 100);
        String nextToken = JsonNodes.asText(request.path("NextToken"), null);

        ListResult result = service.listCertificates(statuses, keyTypes, region, maxItems, nextToken);

        Map<String, List<String>> consumers = service.certificateInUseBy(result.certificates());
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaryList = objectMapper.createArrayNode();
        for (Certificate cert : result.certificates()) {
            summaryList.add(buildCertificateSummary(cert, consumers.get(cert.getArn())));
        }
        response.set("CertificateSummaryList", summaryList);
        if (result.nextToken() != null) {
            response.put("NextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDeleteCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"));
        service.deleteCertificate(certificateArn, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleImportCertificate(JsonNode request, String region) {
        String certificate = decodeBlob(JsonNodes.asText(request.path("Certificate")));
        String privateKey = decodeBlob(JsonNodes.asText(request.path("PrivateKey")));
        String chain = JsonNodes.asText(request.path("CertificateChain"), null);
        if (chain != null) {
            chain = decodeBlob(chain);
        }
        String existingArn = JsonNodes.asText(request.path("CertificateArn"), null);
        Map<String, String> tags = parseTags(request.path("Tags"));

        Certificate cert = service.importCertificate(certificate, privateKey, chain, existingArn, tags, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("CertificateArn", cert.getArn());
        return Response.ok(response).build();
    }

    private Response handleExportCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"));
        String passphrase = JsonNodes.asText(request.path("Passphrase"));

        Certificate cert = service.exportCertificate(certificateArn, passphrase, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("Certificate", cert.getCertificateBody());
        if (cert.getCertificateChain() != null) {
            response.put("CertificateChain", cert.getCertificateChain());
        }
        response.put("PrivateKey", cert.getPrivateKey());
        return Response.ok(response).build();
    }

    private Response handleAddTagsToCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"));
        Map<String, String> tags = parseTags(request.path("Tags"));

        service.addTagsToCertificate(certificateArn, tags, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTagsForCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"));
        Map<String, String> tags = service.listTagsForCertificate(certificateArn, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode tagsArray = objectMapper.createArrayNode();
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            ObjectNode tagNode = objectMapper.createObjectNode();
            tagNode.put("Key", entry.getKey());
            tagNode.put("Value", entry.getValue());
            tagsArray.add(tagNode);
        }
        response.set("Tags", tagsArray);
        return Response.ok(response).build();
    }

    private Response handleRemoveTagsFromCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"));
        List<Map<String, String>> tagSpecs = new ArrayList<>();
        JsonNode tagsNode = request.path("Tags");
        if (tagsNode.isArray()) {
            for (JsonNode tagNode : tagsNode) {
                Map<String, String> spec = new HashMap<>();
                spec.put("Key", JsonNodes.asText(tagNode.path("Key")));
                if (tagNode.has("Value")) {
                    spec.put("Value", JsonNodes.asText(tagNode.path("Value")));
                }
                tagSpecs.add(spec);
            }
        }

        service.removeTagsFromCertificate(certificateArn, tagSpecs, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleGetAccountConfiguration(JsonNode request, String region) {
        int daysBeforeExpiry = service.getAccountDaysBeforeExpiry();

        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode expiryEvents = objectMapper.createObjectNode();
        expiryEvents.put("DaysBeforeExpiry", daysBeforeExpiry);
        response.set("ExpiryEvents", expiryEvents);
        return Response.ok(response).build();
    }

    private Response handlePutAccountConfiguration(JsonNode request, String region) {
        String idempotencyToken = JsonNodes.asText(request.path("IdempotencyToken"), null);
        int daysBeforeExpiry = JsonNodes.asInt(request.path("ExpiryEvents").path("DaysBeforeExpiry"), 45);

        service.putAccountConfiguration(daysBeforeExpiry, idempotencyToken);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleRevokeCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"), null);
        if (certificateArn == null || certificateArn.isBlank()) {
            return Response.status(400)
                .entity(new AwsErrorResponse("ValidationException", "CertificateArn is required"))
                .build();
        }

        String reasonStr = JsonNodes.asText(request.path("RevocationReason"), null);
        if (reasonStr == null || reasonStr.isBlank()) {
            return Response.status(400)
                .entity(new AwsErrorResponse("ValidationException", "RevocationReason is required"))
                .build();
        }

        RevocationReason reason;
        try {
            reason = RevocationReason.valueOf(reasonStr);
        } catch (IllegalArgumentException e) {
            return Response.status(400)
                .entity(new AwsErrorResponse("ValidationException", "Invalid RevocationReason: " + reasonStr))
                .build();
        }

        Certificate cert = service.revokeCertificate(certificateArn, reason, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("CertificateArn", cert.getArn());
        return Response.ok(response).build();
    }

    private Response handleRenewCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"), null);
        if (certificateArn == null || certificateArn.isBlank()) {
            return Response.status(400)
                .entity(new AwsErrorResponse("ValidationException", "CertificateArn is required"))
                .build();
        }
        service.renewCertificate(certificateArn, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUpdateCertificateOptions(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"), null);
        if (certificateArn == null || certificateArn.isBlank()) {
            return Response.status(400)
                .entity(new AwsErrorResponse("ValidationException", "CertificateArn is required"))
                .build();
        }
        JsonNode optionsNode = request.path("Options");
        if (!optionsNode.isObject()) {
            return Response.status(400)
                .entity(new AwsErrorResponse("ValidationException", "Options is required"))
                .build();
        }
        service.updateCertificateOptions(certificateArn, parseUpdateOptions(optionsNode),
            optionsNode.has("ValidationMethod"), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private CertificateOptions parseUpdateOptions(JsonNode optionsNode) {
        return new CertificateOptions(
            parseOptionValue(optionsNode, "CertificateTransparencyLoggingPreference"),
            parseOptionValue(optionsNode, "Export"));
    }

    private String parseOptionValue(JsonNode optionsNode, String field) {
        if (!optionsNode.has(field)) {
            return null;
        }
        String value = JsonNodes.asText(optionsNode.path(field));
        if (!"ENABLED".equals(value) && !"DISABLED".equals(value)) {
            throw new AwsException(
                "ValidationException", field + " must be ENABLED or DISABLED", 400);
        }
        return value;
    }

    // ============ Helper Methods ============

    private ObjectNode buildCertificateDetail(Certificate cert) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("CertificateArn", cert.getArn());
        node.put("DomainName", cert.getDomainName());

        ArrayNode sans = objectMapper.createArrayNode();
        if (cert.getSubjectAlternativeNames() != null) {
            cert.getSubjectAlternativeNames().forEach(sans::add);
        }
        node.set("SubjectAlternativeNames", sans);
        node.set("SubjectAlternativeNameSummaries", sans.deepCopy());
        node.put("HasAdditionalSubjectAlternativeNames", false);

        node.put("Status", cert.getStatus().name());
        node.put("Type", cert.getType().name());
        if (cert.getManagedBy() != null) {
            node.put("ManagedBy", cert.getManagedBy());
        }

        if (cert.getKeyAlgorithm() != null) {
            node.put("KeyAlgorithm", cert.getKeyAlgorithm().getAwsName());
        }
        if (cert.getSignatureAlgorithm() != null) {
            node.put("SignatureAlgorithm", cert.getSignatureAlgorithm());
        }
        if (cert.getSerial() != null) {
            node.put("Serial", cert.getSerial());
        }
        if (cert.getSubject() != null) {
            node.put("Subject", cert.getSubject());
        }
        if (cert.getIssuer() != null) {
            node.put("Issuer", cert.getIssuer());
        }

        if (cert.getCreatedAt() != null) {
            node.put("CreatedAt", EpochSeconds.fromInstant(cert.getCreatedAt()));
        }
        if (cert.getIssuedAt() != null) {
            node.put("IssuedAt", EpochSeconds.fromInstant(cert.getIssuedAt()));
        }
        if (cert.getImportedAt() != null) {
            node.put("ImportedAt", EpochSeconds.fromInstant(cert.getImportedAt()));
        }
        if (cert.getNotBefore() != null) {
            node.put("NotBefore", EpochSeconds.fromInstant(cert.getNotBefore()));
        }
        if (cert.getNotAfter() != null) {
            node.put("NotAfter", EpochSeconds.fromInstant(cert.getNotAfter()));
        }

        ArrayNode inUseBy = objectMapper.createArrayNode();
        service.certificateInUseBy(cert).forEach(inUseBy::add);
        node.set("InUseBy", inUseBy);

        if (cert.getDomainValidationOptions() != null && !cert.getDomainValidationOptions().isEmpty()) {
            ArrayNode validations = objectMapper.createArrayNode();
            for (DomainValidation dv : cert.getDomainValidationOptions()) {
                ObjectNode dvNode = objectMapper.createObjectNode();
                dvNode.put("DomainName", dv.domainName());
                dvNode.put("ValidationDomain", dv.validationDomain());
                dvNode.put("ValidationStatus", dv.validationStatus());
                dvNode.put("ValidationMethod", dv.validationMethod());
                if (dv.resourceRecord() != null) {
                    dvNode.set("ResourceRecord", resourceRecordNode(dv));
                }
                if (dv.httpRedirect() != null) {
                    ObjectNode redirect = objectMapper.createObjectNode();
                    redirect.put("RedirectFrom", dv.httpRedirect().redirectFrom());
                    redirect.put("RedirectTo", dv.httpRedirect().redirectTo());
                    dvNode.set("HttpRedirect", redirect);
                }
                if (dv.validationEmails() != null && !dv.validationEmails().isEmpty()) {
                    ArrayNode emails = objectMapper.createArrayNode();
                    dv.validationEmails().forEach(emails::add);
                    dvNode.set("ValidationEmails", emails);
                }
                validations.add(dvNode);
            }
            node.set("DomainValidationOptions", validations);
        }

        node.put("RenewalEligibility", "INELIGIBLE");

        ArrayNode keyUsages = objectMapper.createArrayNode();
        ObjectNode ku1 = objectMapper.createObjectNode();
        ku1.put("Name", "DIGITAL_SIGNATURE");
        keyUsages.add(ku1);
        ObjectNode ku2 = objectMapper.createObjectNode();
        ku2.put("Name", "KEY_ENCIPHERMENT");
        keyUsages.add(ku2);
        node.set("KeyUsages", keyUsages);

        ArrayNode extKeyUsages = objectMapper.createArrayNode();
        ObjectNode eku1 = objectMapper.createObjectNode();
        eku1.put("Name", "TLS_WEB_SERVER_AUTHENTICATION");
        eku1.put("OID", "1.3.6.1.5.5.7.3.1");
        extKeyUsages.add(eku1);
        ObjectNode eku2 = objectMapper.createObjectNode();
        eku2.put("Name", "TLS_WEB_CLIENT_AUTHENTICATION");
        eku2.put("OID", "1.3.6.1.5.5.7.3.2");
        extKeyUsages.add(eku2);
        node.set("ExtendedKeyUsages", extKeyUsages);

        if (cert.getCertOptions() != null) {
            ObjectNode opts = objectMapper.createObjectNode();
            opts.put("CertificateTransparencyLoggingPreference",
                cert.getCertOptions().certificateTransparencyLoggingPreference());
            opts.put("Export", cert.getCertOptions().export());
            node.set("Options", opts);
        }

        return node;
    }

    private ObjectNode buildCertificateSummary(Certificate cert, List<String> consumers) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("CertificateArn", cert.getArn());
        node.put("DomainName", cert.getDomainName());

        ArrayNode sans = objectMapper.createArrayNode();
        if (cert.getSubjectAlternativeNames() != null) {
            cert.getSubjectAlternativeNames().forEach(sans::add);
        }
        node.set("SubjectAlternativeNameSummaries", sans);
        node.put("HasAdditionalSubjectAlternativeNames", false);

        node.put("Status", cert.getStatus().name());
        node.put("Type", cert.getType().name());
        if (cert.getManagedBy() != null) {
            node.put("ManagedBy", cert.getManagedBy());
        }

        if (cert.getKeyAlgorithm() != null) {
            node.put("KeyAlgorithm", cert.getKeyAlgorithm().getAwsName());
        }

        ArrayNode keyUsages = objectMapper.createArrayNode();
        keyUsages.add("DIGITAL_SIGNATURE");
        keyUsages.add("KEY_ENCIPHERMENT");
        node.set("KeyUsages", keyUsages);

        ArrayNode extKeyUsages = objectMapper.createArrayNode();
        extKeyUsages.add("TLS_WEB_SERVER_AUTHENTICATION");
        extKeyUsages.add("TLS_WEB_CLIENT_AUTHENTICATION");
        node.set("ExtendedKeyUsages", extKeyUsages);

        if (cert.getCreatedAt() != null) {
            node.put("CreatedAt", EpochSeconds.fromInstant(cert.getCreatedAt()));
        }
        if (cert.getIssuedAt() != null) {
            node.put("IssuedAt", EpochSeconds.fromInstant(cert.getIssuedAt()));
        }
        if (cert.getImportedAt() != null) {
            node.put("ImportedAt", EpochSeconds.fromInstant(cert.getImportedAt()));
        }
        if (cert.getNotBefore() != null) {
            node.put("NotBefore", EpochSeconds.fromInstant(cert.getNotBefore()));
        }
        if (cert.getNotAfter() != null) {
            node.put("NotAfter", EpochSeconds.fromInstant(cert.getNotAfter()));
        }

        node.put("RenewalEligibility", "INELIGIBLE");
        node.put("InUse", !consumers.isEmpty());

        return node;
    }

    private List<String> parseStringList(JsonNode node) {
        if (!node.isArray()) return null;
        List<String> list = new ArrayList<>();
        node.forEach(n -> list.add(JsonNodes.asText(n)));
        return list;
    }

    private Map<String, String> parseTags(JsonNode tagsNode) {
        if (!tagsNode.isArray()) return null;
        Map<String, String> tags = new HashMap<>();
        for (JsonNode tagNode : tagsNode) {
            String key = JsonNodes.asText(tagNode.path("Key"));
            String value = JsonNodes.asText(tagNode.path("Value"), null);
            tags.put(key, value);
        }
        return tags;
    }

    /**
     * Reads the requested {@code DomainValidationOptions} into a {@code ValidationDomain} per
     * {@code DomainName}. Both members are required, so an entry missing either is rejected rather
     * than dropped back to the default of validating the domain against itself.
     */
    private Map<String, String> parseDomainValidationOptions(JsonNode optionsNode) {
        if (!optionsNode.isArray()) {
            return Map.of();
        }
        Map<String, String> validationDomains = new LinkedHashMap<>();
        for (JsonNode option : optionsNode) {
            String domainName = JsonNodes.asText(option.path("DomainName"), null);
            String validationDomain = JsonNodes.asText(option.path("ValidationDomain"), null);
            if (domainName == null || domainName.isBlank() || validationDomain == null || validationDomain.isBlank()) {
                throw new AwsException(
                    "InvalidDomainValidationOptionsException",
                    "One or more values in the DomainValidationOption structure is incorrect.",
                    400);
            }
            validationDomains.put(domainName, validationDomain);
        }
        return validationDomains;
    }

    private ValidationMethod parseValidationMethod(String method) {
        if (method == null) return ValidationMethod.DNS;
        try {
            return ValidationMethod.requestable(method.toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new AwsException(
                "ValidationException",
                "Invalid validation method: " + method + ". Must be DNS or EMAIL.",
                400);
        }
    }

    private CertificateOptions parseOptions(JsonNode optionsNode) {
        if (optionsNode.isMissingNode()) return null;
        String ctPref = JsonNodes.asText(optionsNode.path("CertificateTransparencyLoggingPreference"), "ENABLED");
        // The request is the one place Export can be set: "You cannot update the value of Export after the
        // certificate is created" (CertificateOptions in the model).
        String export = parseOptionValue(optionsNode, "Export");
        return new CertificateOptions(ctPref, export == null ? "DISABLED" : export);
    }

    private List<CertificateStatus> parseCertificateStatuses(JsonNode node) {
        if (!node.isArray()) return null;
        List<CertificateStatus> list = new ArrayList<>();
        for (JsonNode n : node) {
            try {
                list.add(CertificateStatus.valueOf(JsonNodes.asText(n)));
            } catch (IllegalArgumentException e) {
                LOG.debugv("Ignoring unknown certificate status: {0}", JsonNodes.asText(n));
            }
        }
        return list.isEmpty() ? null : list;
    }

    /**
     * Decodes a base64-encoded blob field from the AWS JSON 1.1 wire protocol.
     * AWS SDKs send binary fields (Certificate, PrivateKey, Passphrase, etc.)
     * as base64-encoded strings. If the value is already in PEM format (e.g. from
     * direct HTTP calls), it is returned as-is.
     */
    private String decodeBlob(String value) {
        if (value == null || value.startsWith("-----")) {
            return value;
        }
        try {
            return new String(Base64.getDecoder().decode(value));
        } catch (IllegalArgumentException e) {
            // Not valid base64 — return as-is
            return value;
        }
    }

    private List<KeyAlgorithm> parseKeyTypes(JsonNode node) {
        if (!node.isArray()) return null;
        List<KeyAlgorithm> list = new ArrayList<>();
        for (JsonNode n : node) {
            KeyAlgorithm alg = KeyAlgorithm.fromAwsName(JsonNodes.asText(n));
            if (alg != null) {
                list.add(alg);
            }
        }
        return list.isEmpty() ? null : list;
    }
}
