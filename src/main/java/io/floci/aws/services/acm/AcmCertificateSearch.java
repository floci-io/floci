package io.floci.aws.services.acm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/** {@code SearchCertificates}: a filter statement, an order and a page over the certificates of one region. */
@ApplicationScoped
public class AcmCertificateSearch {

    private static final String OPERATION = "SearchCertificates";
    private static final int DEFAULT_PAGE = 100;
    private static final int MAX_TOKEN_LENGTH = 10_000;
    /** Moves every date an X.509 certificate can carry above zero, so its digits sort as the date does. */
    private static final BigDecimal YEAR_ONE = BigDecimal.valueOf(62_135_596_800L);

    private final AcmService service;
    private final RegionResolver regionResolver;
    private final SignedMarkers markers = new SignedMarkers(MAX_TOKEN_LENGTH);

    @Inject
    public AcmCertificateSearch(AcmService service, RegionResolver regionResolver) {
        this.service = service;
        this.regionResolver = regionResolver;
    }

    /** A result and where it sorts: by {@code key}, then by ARN. A result without the sorted member comes first. */
    private record Row(String key, String arn, ObjectNode result) {
        private static final Comparator<Row> ORDER = Comparator.comparing(Row::key).thenComparing(Row::arn);

        /** An ARN holds no space, so the first one ends it. */
        String cursor() {
            return arn + " " + key;
        }

        static Row at(String cursor) {
            int space = cursor.indexOf(' ');
            return new Row(cursor.substring(space + 1), cursor.substring(0, space), null);
        }
    }

    public ObjectNode search(JsonNode request, String region) {
        AcmRequestShapes.check(OPERATION, request);
        JsonNode statement = request.path("FilterStatement");
        boolean filtered = statement.isObject();
        if (filtered) {
            validateStatement(statement);
        }
        String sortBy = JsonNodes.asText(request.path("SortBy"), "CERTIFICATE_ARN");
        String sortOrder = JsonNodes.asText(request.path("SortOrder"), "ASCENDING");
        String scope = String.join("\n", regionResolver.getAccountId(), region, sortBy, sortOrder,
                filtered ? statement.toString() : "");
        Comparator<Row> order = "DESCENDING".equals(sortOrder) ? Row.ORDER.reversed() : Row.ORDER;
        Row last = decode(scope, JsonNodes.asText(request.path("NextToken"), null));
        int limit = JsonNodes.asInt(request.path("MaxResults"), DEFAULT_PAGE);

        List<Certificate> certificates = service.regionCertificates(region);
        Map<String, List<String>> consumers = service.certificateInUseBy(certificates);
        List<Row> rows = certificates.stream()
                .map(certificate -> result(certificate, !consumers.get(certificate.getArn()).isEmpty()))
                .filter(result -> !filtered || matches(statement, result))
                .map(result -> new Row(sortKey(result, sortBy), JsonNodes.asText(result.path("CertificateArn")),
                        result))
                .filter(row -> last == null || order.compare(row, last) > 0)
                .sorted(order)
                .limit(limit + 1L)
                .toList();

        ObjectNode response = JsonNodeFactory.instance.objectNode();
        ArrayNode results = response.putArray("Results");
        rows.stream().limit(limit).forEach(row -> results.add(row.result()));
        if (rows.size() > limit) {
            response.put("NextToken", markers.issue(scope, rows.get(limit - 1).cursor()));
        }
        return response;
    }

    private Row decode(String scope, String token) {
        if (token == null) {
            return null;
        }
        String cursor = markers.cursorOf(scope, token);
        if (cursor == null) {
            throw new AwsException("ValidationException", "Invalid Next Token received", 400);
        }
        return Row.at(cursor);
    }

    // ============ Results ============

    private static ObjectNode result(Certificate certificate, boolean inUse) {
        ObjectNode result = JsonNodeFactory.instance.objectNode();
        result.put("CertificateArn", certificate.getArn());
        result.set("X509Attributes", CertificateDetails.of(certificate).x509Attributes());
        result.putObject("CertificateMetadata").set("AcmCertificateMetadata", metadata(certificate, inUse));
        return result;
    }

    private static ObjectNode metadata(Certificate certificate, boolean inUse) {
        boolean imported = certificate.getType() == CertificateType.IMPORTED;
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        putTime(node, "CreatedAt", certificate.getCreatedAt());
        node.put("Exported", Boolean.TRUE.equals(certificate.getExported()));
        node.put("InUse", inUse);
        node.put("RenewalEligibility", "INELIGIBLE");
        putTime(node, "RevokedAt", certificate.getRevokedAt());
        node.put("Status", certificate.getStatus().name());
        node.put("Type", certificate.getType().name());
        if (certificate.getManagedBy() != null) {
            node.put("ManagedBy", certificate.getManagedBy());
        }
        if (imported) {
            putTime(node, "ImportedAt", certificate.getImportedAt());
            node.put("CertificateKeyPairOrigin", "CUSTOMER_PROVIDED");
            return node;
        }
        putTime(node, "IssuedAt", certificate.getIssuedAt());
        node.put("ExportOption", certificate.getCertOptions() == null || certificate.getCertOptions().export() == null
                ? "DISABLED" : certificate.getCertOptions().export());
        if (certificate.getValidationMethod() != null) {
            node.put("ValidationMethod", certificate.getValidationMethod().name());
        }
        node.put("CertificateKeyPairOrigin", "AWS_MANAGED");
        return node;
    }

    private static void putTime(ObjectNode node, String member, Instant time) {
        if (time != null) {
            node.put(member, EpochSeconds.fromInstant(time));
        }
    }

    // ============ Filters ============

    /** Refuses a union that does not set exactly one member, at any depth, and a time that is not a number. */
    private static void validateStatement(JsonNode statement) {
        String operator = onlyMember("CertificateFilterStatement", statement);
        JsonNode operand = statement.get(operator);
        switch (operator) {
            case "And", "Or" -> operand.forEach(AcmCertificateSearch::validateStatement);
            case "Not" -> validateStatement(operand);
            default -> validateFilter(operand);
        }
    }

    private static void validateFilter(JsonNode filter) {
        String member = onlyMember("CertificateFilter", filter);
        if ("AcmCertificateMetadataFilter".equals(member)) {
            onlyMember(member, filter.get(member));
        } else if ("X509AttributeFilter".equals(member)) {
            JsonNode attribute = filter.get(member);
            String name = onlyMember(member, attribute);
            switch (name) {
                case "Subject", "SubjectAlternativeName" -> onlyMember(name + "Filter", attribute.get(name));
                case "NotAfter", "NotBefore" -> validateRange(attribute.get(name), name);
                default -> {
                    // A single value, which the generated shapes have checked.
                }
            }
        }
    }

    private static void validateRange(JsonNode range, String name) {
        for (String bound : List.of("Start", "End")) {
            if (range.hasNonNull(bound) && !range.get(bound).isNumber()) {
                throw AcmRequestShapes.MESSAGES.type(OPERATION + "." + name + "." + bound, "timestamp");
            }
        }
    }

    private static String onlyMember(String union, JsonNode value) {
        List<String> set = value.propertyNames().stream().filter(value::hasNonNull).toList();
        if (set.size() == 1) {
            return set.getFirst();
        }
        String rule = "Each " + union + " must contain exactly one member.";
        throw new AwsException("ValidationException", set.isEmpty() ? rule
                : rule + " A " + union + " in your request contains the members " + set + ".", 400);
    }

    private static boolean matches(JsonNode statement, ObjectNode result) {
        String operator = onlyMember("CertificateFilterStatement", statement);
        JsonNode operand = statement.get(operator);
        return switch (operator) {
            case "And" -> stream(operand).allMatch(member -> matches(member, result));
            case "Or" -> stream(operand).anyMatch(member -> matches(member, result));
            case "Not" -> !matches(operand, result);
            default -> matchesFilter(operand, result);
        };
    }

    private static boolean matchesFilter(JsonNode filter, ObjectNode result) {
        String member = onlyMember("CertificateFilter", filter);
        JsonNode condition = filter.get(member);
        return switch (member) {
            case "X509AttributeFilter" -> matchesAttribute(condition, result.path("X509Attributes"));
            case "AcmCertificateMetadataFilter" -> {
                String name = onlyMember(member, condition);
                yield condition.get(name).equals(metadataOf(result).get(name));
            }
            default -> condition.equals(result.get(member));
        };
    }

    private static boolean matchesAttribute(JsonNode condition, JsonNode attributes) {
        String name = onlyMember("X509AttributeFilter", condition);
        JsonNode expected = condition.get(name);
        return switch (name) {
            case "Subject" -> matchesText(expected.path("CommonName"), attributes.path("Subject").path("CommonName"));
            case "SubjectAlternativeName" -> stream(attributes.path("SubjectAlternativeNames"))
                    .anyMatch(alternative -> matchesText(expected.path("DnsName"), alternative.path("DnsName")));
            case "ExtendedKeyUsage" -> stream(attributes.path("ExtendedKeyUsages")).anyMatch(expected::equals);
            case "KeyUsage" -> stream(attributes.path("KeyUsages")).anyMatch(expected::equals);
            case "NotAfter", "NotBefore" -> matchesRange(expected, attributes.path(name));
            default -> expected.equals(attributes.get(name));
        };
    }

    private static boolean matchesText(JsonNode condition, JsonNode actual) {
        if (!actual.isString()) {
            return false;
        }
        String value = JsonNodes.asText(condition.path("Value"));
        String text = JsonNodes.asText(actual);
        return "CONTAINS".equals(JsonNodes.asText(condition.path("ComparisonOperator")))
                ? text.contains(value) : text.equals(value);
    }

    /** Both bounds are inclusive. */
    private static boolean matchesRange(JsonNode range, JsonNode actual) {
        if (!actual.isNumber()) {
            return false;
        }
        BigDecimal time = JsonNodes.decimalValue(actual);
        return (!range.hasNonNull("Start") || time.compareTo(JsonNodes.decimalValue(range.get("Start"))) >= 0)
                && (!range.hasNonNull("End") || time.compareTo(JsonNodes.decimalValue(range.get("End"))) <= 0);
    }

    // ============ Order ============

    /** The value of the member {@code sortBy} names, as text that sorts the way the value does. */
    private static String sortKey(ObjectNode result, String sortBy) {
        JsonNode attributes = result.path("X509Attributes");
        JsonNode value = switch (sortBy) {
            case "CERTIFICATE_ARN" -> result.path("CertificateArn");
            case "COMMON_NAME" -> attributes.path("Subject").path("CommonName");
            case "NOT_AFTER" -> attributes.path("NotAfter");
            case "NOT_BEFORE" -> attributes.path("NotBefore");
            case "KEY_ALGORITHM" -> attributes.path("KeyAlgorithm");
            case "CREATED_AT" -> metadataOf(result).path("CreatedAt");
            case "EXPORTED" -> metadataOf(result).path("Exported");
            case "EXPORT_OPTION" -> metadataOf(result).path("ExportOption");
            case "IMPORTED_AT" -> metadataOf(result).path("ImportedAt");
            case "IN_USE" -> metadataOf(result).path("InUse");
            case "ISSUED_AT" -> metadataOf(result).path("IssuedAt");
            case "MANAGED_BY" -> metadataOf(result).path("ManagedBy");
            case "RENEWAL_ELIGIBILITY" -> metadataOf(result).path("RenewalEligibility");
            case "REVOKED_AT" -> metadataOf(result).path("RevokedAt");
            case "STATUS" -> metadataOf(result).path("Status");
            case "TYPE" -> metadataOf(result).path("Type");
            case "VALIDATION_METHOD" -> metadataOf(result).path("ValidationMethod");
            case "CERTIFICATE_KEY_PAIR_ORIGIN" -> metadataOf(result).path("CertificateKeyPairOrigin");
            // Floci renews no certificate and issues none over ACME, so these sort by ARN alone.
            default -> JsonNodeFactory.instance.missingNode();
        };
        return value.isNumber() ? String.format(Locale.ROOT, "%020.3f", JsonNodes.decimalValue(value).add(YEAR_ONE))
                : JsonNodes.asText(value, "");
    }

    private static JsonNode metadataOf(ObjectNode result) {
        return result.path("CertificateMetadata").path("AcmCertificateMetadata");
    }

    private static Stream<JsonNode> stream(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false);
    }
}
