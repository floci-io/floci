package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.sqs.model.MessageAttributeValue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class SnsPublishChecks {

    private static final int MAX_VIOLATIONS = 10;
    private static final int MAX_NAME_LENGTH = 256;
    private static final int MAX_SUBJECT_LENGTH = 100;
    private static final int MAX_ID_LENGTH = 80;
    private static final int MAX_BATCH_ENTRIES = 10;
    private static final int MAX_NUMBER_PRECISION = 38;
    private static final String ALLOWED_CHARACTERS =
            "#x9 | #xA | #xD | [#x20-#xD7FF] | [#xE000-#xFFFD] | [#x10000-#x10FFFF]";
    private static final List<String> TYPE_PREFIXES = List.of("String", "Number", "Binary");
    private static final Set<String> RESERVED_NAMES = reservedNames();

    private SnsPublishChecks() {}

    private static Set<String> reservedNames() {
        Set<String> names = new HashSet<>();
        addAll(names, "AWS.SNS.SMS.", "SMSType", "SenderID", "MaxPrice");
        addAll(names, "AWS.MM.SMS.", "OriginationNumber", "EntityId", "TemplateId");
        for (String platform : List.of("ADM", "APNS", "APNS_SANDBOX", "APNS_VOIP", "APNS_VOIP_SANDBOX",
                "APNS_PASSBOOK", "APNS_PASSBOOK_SANDBOX", "MACOS", "MACOS_SANDBOX", "GCM", "FCM", "BAIDU",
                "WNS", "MPNS")) {
            names.add("AWS.SNS.MOBILE." + platform + ".TTL");
        }
        addAll(names, "AWS.SNS.MOBILE.APNS.", "TOPIC", "PUSH_TYPE", "PRIORITY", "COLLAPSE_ID");
        addAll(names, "AWS.SNS.MOBILE.BAIDU.", "DeployStatus", "MessageType", "MessageKey");
        addAll(names, "AWS.SNS.MOBILE.MPNS.", "Type", "NotificationClass");
        addAll(names, "AWS.SNS.MOBILE.WNS.", "Type", "CachePolicy", "Group", "Tag", "SuppressPopup", "Match");
        return Set.copyOf(names);
    }

    private static void addAll(Set<String> names, String prefix, String... suffixes) {
        for (String suffix : suffixes) {
            names.add(prefix + suffix);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, MessageAttributeValue> attributesOf(Map<String, Object> entry) {
        return (Map<String, MessageAttributeValue>) entry.get("MessageAttributes");
    }

    static void requireMembers(String message, Map<String, MessageAttributeValue> attributes) {
        rejectEmptyNames(attributes);
        List<String> violations = new ArrayList<>();
        addMissingDataTypes(violations, "messageAttributes.", attributes);
        if (message == null) {
            violations.add(SmithyValidationErrors.notNull("message"));
        }
        throwIfAny(violations);
    }

    static void requireBatchMembers(List<Map<String, Object>> entries) {
        if (entries == null) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notNull("publishBatchRequestEntries"));
        }
        for (Map<String, Object> entry : entries) {
            rejectEmptyNames(attributesOf(entry));
        }
        List<String> violations = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            Map<String, Object> entry = entries.get(i);
            String path = "publishBatchRequestEntries." + (i + 1) + ".member.";
            addMissingDataTypes(violations, path + "messageAttributes.", attributesOf(entry));
            if (entry.get("Id") == null) {
                violations.add(SmithyValidationErrors.notNull(path + "id"));
            }
            if (entry.get("Message") == null) {
                violations.add(SmithyValidationErrors.notNull(path + "message"));
            }
        }
        throwIfAny(violations);
    }

    private static void rejectEmptyNames(Map<String, MessageAttributeValue> attributes) {
        if (attributes != null && attributes.containsKey("")) {
            throw new AwsException("MalformedInput", "End of list found where not expected", 400);
        }
    }

    private static void addMissingDataTypes(List<String> violations, String prefix,
                                            Map<String, MessageAttributeValue> attributes) {
        if (attributes == null) {
            return;
        }
        for (Map.Entry<String, MessageAttributeValue> attribute : attributes.entrySet()) {
            MessageAttributeValue value = attribute.getValue();
            if (value != null && value.getDataType() == null) {
                violations.add(SmithyValidationErrors.notNull(prefix + attribute.getKey() + ".member.dataType"));
            }
        }
    }

    private static void throwIfAny(List<String> violations) {
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(
                    violations.subList(0, Math.min(violations.size(), MAX_VIOLATIONS)));
        }
    }

    static void rejectSurrogates(Map<String, MessageAttributeValue> attributes) {
        if (attributes == null) {
            return;
        }
        for (Map.Entry<String, MessageAttributeValue> attribute : attributes.entrySet()) {
            MessageAttributeValue value = attribute.getValue();
            if (value != null && value.getStringValue() != null
                    && value.getStringValue().chars().anyMatch(c -> Character.isSurrogate((char) c))) {
                throw invalidParameter("Invalid attribute value was passed in for message attribute "
                        + attribute.getKey());
            }
        }
    }

    static void checkAttributes(Map<String, MessageAttributeValue> attributes) {
        if (attributes == null) {
            return;
        }
        for (Map.Entry<String, MessageAttributeValue> attribute : attributes.entrySet()) {
            if (attribute.getValue() != null) {
                checkName(attribute.getKey());
                checkType(attribute.getKey(), attribute.getValue().getDataType());
                checkValue(attribute.getKey(), attribute.getValue());
            }
        }
    }

    private static AwsException invalidValue(String message) {
        return new AwsException("ParameterValueInvalid", message, 400);
    }

    private static void checkName(String name) {
        if (name.length() > MAX_NAME_LENGTH) {
            throw invalidValue("Length of message attribute name must be less than 256 bytes.");
        }
        if (name.startsWith(".")) {
            throw invalidValue("Invalid message attribute name starting with character '.' was found.");
        }
        if (name.endsWith(".")) {
            throw invalidValue("Invalid message attribute name ending with character '.' was found.");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '-' && c != '_' && c != '.') {
                throw invalidValue("Invalid non-alphanumeric character '#x" + hex(c)
                        + "' was found in the message attribute name. Can only include alphanumeric characters,"
                        + " hyphens, underscores, or dots.");
            }
            if (c == '.' && i > 0 && name.charAt(i - 1) == '.') {
                throw invalidValue("Message attribute name can not have successive '.' character.");
            }
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if ((lower.startsWith("aws.") || lower.startsWith("amazon.")) && !RESERVED_NAMES.contains(name)) {
            throw invalidValue("Message attribute names starting with 'AWS.' or 'Amazon.' are reserved for use by Amazon.");
        }
    }

    private static String hex(int codePoint) {
        return Integer.toHexString(codePoint).toUpperCase(Locale.ROOT);
    }

    private static void checkType(String name, String type) {
        if (type.isEmpty()) {
            throw invalidValue("The message attribute '" + name + "' must contain non-empty message attribute type.");
        }
        if (type.length() > MAX_NAME_LENGTH) {
            throw invalidValue("Length of message attribute type must be less than 256 bytes.");
        }
        requireAllowedCharacters(name, type, "type");
        if (baseType(type) == null) {
            throw invalidValue("The message attribute '" + name + "' has an invalid message attribute type,"
                    + " the set of supported type prefixes is Binary, Number, and String.");
        }
    }

    private static String baseType(String type) {
        for (String base : TYPE_PREFIXES) {
            if (type.equals(base) || type.startsWith(base + ".") && type.length() > base.length() + 1) {
                return base;
            }
        }
        return null;
    }

    private static void requireAllowedCharacters(String name, String text, String field) {
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            if (!isAllowedCharacter(codePoint)) {
                throw invalidValue("Invalid binary character '#x" + hex(codePoint)
                        + "' was found in the message attribute '" + name + "' " + field
                        + ", the set of allowed characters is " + ALLOWED_CHARACTERS + ".");
            }
            i += Character.charCount(codePoint);
        }
    }

    private static boolean isAllowedCharacter(int c) {
        return c == 0x9 || c == 0xA || c == 0xD || 0x20 <= c && c <= 0xD7FF
                || 0xE000 <= c && c <= 0xFFFD || 0x10000 <= c;
    }

    private static void checkValue(String name, MessageAttributeValue attribute) {
        String type = attribute.getDataType();
        String text = attribute.getStringValue();
        byte[] bytes = attribute.getBinaryValue();
        if (text == null && bytes == null || text != null && text.isEmpty() || bytes != null && bytes.length == 0) {
            throw invalidValue("The message attribute '" + name
                    + "' must contain non-empty message attribute value for message attribute type '" + type + "'.");
        }
        if (text != null && bytes != null) {
            throw invalidValue("Message attribute name '" + name + "' has multiple values.");
        }
        String base = baseType(type);
        if ("Binary".equals(base) && text != null) {
            throw invalidValue("The message attribute '" + name + "' with type 'Binary' must use field 'Binary'.");
        }
        if (!"Binary".equals(base) && bytes != null) {
            throw invalidValue("The message attribute '" + name + "' with type '" + base
                    + "' must use field 'String'.");
        }
        if ("Number".equals(base)) {
            checkNumber(name, text);
        } else if ("String".equals(base)) {
            requireAllowedCharacters(name, text, "value");
        }
    }

    private static void checkNumber(String name, String text) {
        BigDecimal number;
        try {
            number = new BigDecimal(text);
        } catch (NumberFormatException e) {
            throw invalidValue("Could not cast message attribute '" + name + "' value to number.");
        }
        if (number.precision() > MAX_NUMBER_PRECISION) {
            throw invalidValue("Message attribute '" + name + "' number value [" + text
                    + "] must have less than 38 precision digits.");
        }
        long exponent = (long) number.precision() - number.scale() - 1;
        if (exponent < -128 || 125 < exponent) {
            throw invalidValue("Message attribute '" + name + "' number value [" + text
                    + "] scale must be 10^-128 and 10^126.");
        }
    }

    static void checkEmptyMessage(String message) {
        if (message.isEmpty()) {
            throw invalidParameter("Empty message");
        }
    }

    static void checkSubject(String subject) {
        if (subject == null) {
            return;
        }
        if (subject.trim().isEmpty() || subject.length() > MAX_SUBJECT_LENGTH
                || subject.chars().anyMatch(c -> c < 0x20 && c != '\t' || c == 0x7F)) {
            throw invalidParameter("Subject");
        }
    }

    static void checkGroupAndDeduplication(boolean fifo, boolean contentBased, String groupId,
                                           String deduplicationId) {
        if (!fifo) {
            if (deduplicationId != null) {
                throw invalidParameter("MessageDeduplicationId Reason: The request includes MessageDeduplicationId"
                        + " parameter that is not valid for this topic type");
            }
            if (groupId != null && !isValidId(groupId)) {
                throw invalidIdPattern("MessageGroupId");
            }
            return;
        }
        if (groupId == null || groupId.isEmpty()) {
            throw invalidParameter("The MessageGroupId parameter is required for FIFO topics");
        }
        boolean explicitDeduplication = deduplicationId != null && !(deduplicationId.isEmpty() && contentBased);
        if (explicitDeduplication && !isValidId(deduplicationId)) {
            throw invalidIdPattern("MessageDeduplicationId");
        }
        if (!isValidId(groupId)) {
            throw invalidIdPattern("MessageGroupId");
        }
        if (!explicitDeduplication && !contentBased) {
            throw invalidParameter("The topic should either have ContentBasedDeduplication enabled or"
                    + " MessageDeduplicationId provided explicitly");
        }
    }

    static boolean isExplicitDeduplicationId(String deduplicationId) {
        return deduplicationId != null && !deduplicationId.isEmpty();
    }

    private static AwsException invalidParameter(String reason) {
        return new AwsException("InvalidParameter", "Invalid parameter: " + reason, 400);
    }

    private static AwsException invalidIdPattern(String name) {
        return invalidParameter("The " + name + " parameter can only include alphanumeric and punctuation"
                + " characters. 1 to 128 in length");
    }

    private static boolean isValidId(String id) {
        if (id.isEmpty() || id.length() > 128) {
            return false;
        }
        return id.chars().allMatch(c -> 0x21 <= c && c <= 0x7E);
    }

    static void checkBatchShape(List<Map<String, Object>> entries) {
        if (entries.isEmpty()) {
            throw new AwsException("EmptyBatchRequest", "The batch request doesn't contain any entries.", 400);
        }
        if (entries.size() > MAX_BATCH_ENTRIES) {
            throw new AwsException("TooManyEntriesInBatchRequest",
                    "The batch request contains more entries than permissible.", 400);
        }
        if (entries.stream().map(entry -> entry.get("Id")).distinct().count() != entries.size()) {
            throw new AwsException("BatchEntryIdsNotDistinct",
                    "Two or more batch entries in the request have the same Id.", 400);
        }
        for (Map<String, Object> entry : entries) {
            String id = (String) entry.get("Id");
            if (id.length() > MAX_ID_LENGTH) {
                throw new AwsException("InvalidBatchEntryId",
                        "The Id of a batch entry in the batch request is too long: " + id, 400);
            }
            if (!id.matches("[A-Za-z0-9_-]+")) {
                throw new AwsException("InvalidBatchEntryId",
                        "The Id of a batch entry in the batch request contains an impermissible character: " + id,
                        400);
            }
        }
    }
}
