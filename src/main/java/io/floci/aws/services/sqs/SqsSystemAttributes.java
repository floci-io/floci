package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AwsException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

public final class SqsSystemAttributes {

    public record Attribute(String name, String dataType, String stringValue, String binaryValue) {}

    private static final String TRACE_HEADER = "AWSTraceHeader";
    private static final int MAX_BYTES = 65536;
    private static final Pattern HEX = Pattern.compile("[0-9a-fA-F]+");
    private static final Pattern PARENT = Pattern.compile("[0-9a-f]{16}");

    private SqsSystemAttributes() {
    }

    public static AwsException listValuesUnsupported(String operation) {
        return new AwsException("AWS.SimpleQueueService.UnsupportedOperation",
                "Message attribute list values in " + operation + " operation are not supported.", 400);
    }

    public static void checkSize(List<Attribute> attributes) {
        if (size(attributes) > MAX_BYTES) {
            throw invalid("One or more parameters are invalid. Reason: Message System Attributes must be shorter than "
                    + MAX_BYTES + " bytes.");
        }
    }

    public static void checkBatchSize(int totalBytes) {
        if (totalBytes > MAX_BYTES) {
            throw new AwsException("AWS.SimpleQueueService.BatchRequestTooLong", totalBytes + " bytes sent. Message system attributes of "
                    + "batch requests must not be longer than " + MAX_BYTES + " bytes.", 400);
        }
    }

    public static int size(List<Attribute> attributes) {
        int total = 0;
        if (attributes != null) {
            for (Attribute attribute : attributes) {
                total += SqsService.messageAttributeSize(attribute.name(), attribute.dataType(),
                        attribute.stringValue(), attribute.binaryValue());
            }
        }
        return total;
    }

    public static void validate(List<Attribute> attributes) {
        if (attributes == null || attributes.isEmpty()) {
            return;
        }
        for (Attribute attribute : attributes) {
            if (attribute.name().isEmpty()) {
                throw invalid("The request must contain non-empty message system attribute names.");
            }
        }
        List<Attribute> others = new ArrayList<>();
        Attribute trace = null;
        for (Attribute attribute : attributes) {
            if (TRACE_HEADER.equals(attribute.name())) {
                trace = attribute;
            } else {
                others.add(attribute);
            }
        }
        if (!others.isEmpty()) {
            others.sort(Comparator.comparing(Attribute::name));
            Attribute first = others.get(0);
            checkShape(first);
            throw invalid("Message system attribute name '" + first.name() + "' is invalid.");
        }
        if (trace != null) {
            checkShape(trace);
        }
    }

    public static String traceHeader(List<Attribute> attributes) {
        if (attributes == null) {
            return null;
        }
        for (Attribute attribute : attributes) {
            if (TRACE_HEADER.equals(attribute.name()) && "String".equals(attribute.dataType())
                    && isTraceHeader(attribute.stringValue())) {
                return attribute.stringValue();
            }
        }
        return null;
    }

    static boolean isTraceHeader(String value) {
        if (value == null) {
            return false;
        }
        for (String piece : value.split(";")) {
            String trimmed = piece.trim();
            int equals = trimmed.indexOf('=');
            if (equals < 1) {
                return false;
            }
            String key = trimmed.substring(0, equals);
            String val = trimmed.substring(equals + 1);
            if (key.equalsIgnoreCase("Root")) {
                String[] parts = val.split("-");
                if (parts.length != 3 || !HEX.matcher(parts[1]).matches() || !HEX.matcher(parts[2]).matches()) {
                    return false;
                }
            } else if (key.equalsIgnoreCase("Parent")) {
                if (!PARENT.matcher(val).matches()) {
                    return false;
                }
            } else if (key.equalsIgnoreCase("Sampled")) {
                if (!val.equals("0") && !val.equals("1") && !val.equals("?")) {
                    return false;
                }
            }
        }
        return true;
    }

    private static void checkShape(Attribute attribute) {
        String name = attribute.name();
        String dataType = attribute.dataType();
        if (dataType == null || dataType.isEmpty()) {
            throw invalid("Message system attribute '" + name + "' must contain a non-empty attribute type.");
        }
        int dot = dataType.indexOf('.');
        String prefix = dot < 0 ? dataType : dataType.substring(0, dot);
        boolean knownPrefix = prefix.equals("String") || prefix.equals("Number") || prefix.equals("Binary");
        if (!knownPrefix || dot == dataType.length() - 1) {
            throw invalid("The type of message system attribute '" + name + "' is invalid. "
                    + "You must use only the following supported type prefixes: Binary, Number, String.");
        }
        boolean hasString = attribute.stringValue() != null && !attribute.stringValue().isEmpty();
        boolean hasBinary = attribute.binaryValue() != null && !attribute.binaryValue().isEmpty();
        if (hasString && hasBinary) {
            throw invalid("Message system attribute '" + name + "' must have a single value.");
        }
        if (prefix.equals("Binary") && !hasBinary) {
            throw invalid(hasString
                    ? "Message system attribute '" + name + "' with type '" + dataType + "' must use field 'Binary'."
                    : emptyValue(name, dataType));
        }
        if (!prefix.equals("Binary") && !hasString) {
            throw invalid(hasBinary
                    ? "Message system attribute '" + name + "' with type '" + dataType + "' must use field 'String'."
                    : emptyValue(name, dataType));
        }
        if (prefix.equals("Number")) {
            try {
                new BigDecimal(attribute.stringValue());
            } catch (NumberFormatException e) {
                throw invalid("Can't cast the value of message system attribute '" + name + "' to a number.");
            }
        }
    }

    private static String emptyValue(String name, String dataType) {
        return "Message system attribute '" + name + "' must contain a non-empty value of type '" + dataType + "'.";
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }
}
