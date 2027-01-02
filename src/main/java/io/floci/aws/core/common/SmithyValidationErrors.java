package io.floci.aws.core.common;

import java.util.ArrayList;
import java.util.List;

/**
 * The message AWS's Smithy validation layer answers when a request breaks its model's constraints:
 * "1 validation error detected: a" or "N validation errors detected: a; b", each violation reading
 * "Value at 'path' failed to satisfy constraint: ...". The wording is Smithy's, shared by every
 * service built on it; only the error code differs by protocol.
 */
public final class SmithyValidationErrors {

    private SmithyValidationErrors() {}

    /**
     * The message for one or more violations. An empty list is the caller's bug, so it fails rather
     * than answering "0 validation errors"; check {@code isEmpty()} before throwing.
     */
    public static String message(List<String> violations) {
        if (violations.isEmpty()) {
            throw new IllegalArgumentException("no violations to report");
        }
        String count = violations.size() == 1
                ? "1 validation error detected: "
                : violations.size() + " validation errors detected: ";
        return count + String.join("; ", violations);
    }

    /** The violation for a required member the request leaves out. */
    public static String notNull(String path) {
        return "Value null at '" + path + "' failed to satisfy constraint: Member must not be null";
    }

    /** The same violation in the form some operations answer, without {@code null} after "Value". */
    public static String notNullWithoutValue(String path) {
        return "Value at '" + path + "' failed to satisfy constraint: Member must not be null";
    }

    /** The 400 error carrying {@link #message} under the protocol's validation error code. */
    public static AwsException exception(String errorCode, List<String> violations) {
        return new AwsException(errorCode, message(violations), 400);
    }

    public static AwsException exception(String errorCode, String violation) {
        return exception(errorCode, List.of(violation));
    }

    /** The code most JSON services use, on both the awsJson and the restJson protocols. */
    public static AwsException validationException(List<String> violations) {
        return exception("ValidationException", violations);
    }

    public static AwsException validationException(String violation) {
        return validationException(List.of(violation));
    }

    /** The error inside the one-violation envelope. Other errors, and messages already inside it, pass through. */
    public static AwsException inEnvelope(AwsException e) {
        if (!"ValidationException".equals(e.getErrorCode()) || e.getMessage().startsWith(message(List.of("")))) {
            return e;
        }
        return validationException(e.getMessage());
    }

    /** The awsQuery protocol's code. */
    public static final String QUERY_CODE = "ValidationError";

    /** The awsQuery protocol's code, with {@code violations}. */
    public static AwsException validationError(List<String> violations) {
        return exception(QUERY_CODE, violations);
    }

    public static AwsException validationError(String violation) {
        return validationError(List.of(violation));
    }

    /** The code of REST JSON services that model their validation failure as BadRequestException. */
    public static AwsException badRequest(List<String> violations) {
        return exception("BadRequestException", violations);
    }

    public static AwsException badRequest(String violation) {
        return badRequest(List.of(violation));
    }

    /** The violation for a number outside {@code min} to {@code max}, or {@code null} for one inside. */
    public static String outOfRange(String path, long value, long min, long max) {
        return Violations.QUOTED.outOfRange(path, value, min, max);
    }

    /**
     * The violation for a number below {@code min}, with the value already written: a number too
     * large for a {@code long} is still a number, and the bound it breaks is one that fits in one.
     */
    public static String valueTooSmall(String path, String value, long min) {
        return Violations.QUOTED.valueTooSmall(path, value, min);
    }

    /** The violation for a number above {@code max}, with the value already written. */
    public static String valueTooLarge(String path, String value, long max) {
        return Violations.QUOTED.valueTooLarge(path, value, max);
    }

    /** The violation for a string outside its length bounds, or {@code null} for one inside. */
    public static String lengthOutOfRange(String path, String value, int min, int max) {
        return Violations.QUOTED.lengthOutOfRange(path, value, min, max);
    }

    /**
     * The violation for a list holding a member count outside its bounds, or {@code null} for one
     * inside. The offending value is left out, which is the form this package already answers for a
     * tag list and for an audience: quoting it would echo every member of the list back in the
     * message.
     */
    public static String sizeOutOfRange(String path, int size, int min, int max) {
        if (size < min) {
            return "Value at '" + path + "' failed to satisfy constraint: "
                    + "Member must have length greater than or equal to " + min;
        }
        if (size > max) {
            return "Value at '" + path + "' failed to satisfy constraint: "
                    + "Member must have length less than or equal to " + max;
        }
        return null;
    }

    /**
     * The violation for a list holding a string member outside its length bounds, or {@code null} when
     * every member is inside. The whole list is quoted and the member rules are nested, as AWS words
     * it: "Value '[a, ]' at 'names' failed to satisfy constraint: Member must satisfy constraint:
     * [Member must have length less than or equal to 255, Member must have length greater than or equal to 1]".
     */
    public static String memberLengthOutOfRange(String path, List<String> values, int min, int max) {
        boolean broken = values.stream().mapToInt(v -> v.codePointCount(0, v.length()))
                .anyMatch(length -> length < min || length > max);
        return broken ? Violations.QUOTED.constraint(path, values.toString(),
                "Member must satisfy constraint: " + constraintSet(min, max, null, null)) : null;
    }

    /** Also used by services that reject whitespace-only input as an empty member. */
    public static String lengthTooShort(String path, String value, int min) {
        return Violations.QUOTED.lengthTooShort(path, value, min);
    }

    /** The violation for a string that does not match the pattern its shape declares. */
    public static String pattern(String path, String value, String pattern) {
        return Violations.QUOTED.pattern(path, value, pattern);
    }

    /** The violation for a value outside its enum, listing the allowed values in the model's order. */
    public static String notInEnum(String value, String path, List<String> allowed) {
        return Violations.QUOTED.notInEnum(value, path, allowed);
    }

    /**
     * The rules a string shape declares, worded the way AWS lists them inside a nested constraint
     * set and in the order every capture of one here reads: the maximum length first, then the
     * minimum, then the pattern, then the enum. A bound the shape does not declare is left out, a
     * minimum of zero being no bound at all.
     */
    public static List<String> constraintSet(int min, int max, String pattern, List<String> allowed) {
        List<String> rules = new ArrayList<>();
        if (max != Integer.MAX_VALUE) {
            rules.add("Member must have length less than or equal to " + max);
        }
        if (min > 0) {
            rules.add("Member must have length greater than or equal to " + min);
        }
        if (pattern != null) {
            rules.add("Member must satisfy regular expression pattern: " + pattern);
        }
        if (allowed != null && !allowed.isEmpty()) {
            rules.add("Member must satisfy enum value set: " + allowed);
        }
        return rules;
    }

    /**
     * The violation for a list holding a value outside its members' enum. The list is checked as a
     * whole, so the whole list is the offending value and the enum constraint is nested.
     */
    public static String notAllInEnum(List<String> values, String path, List<String> allowed) {
        return "Value '" + values + "' at '" + path + "' failed to satisfy constraint: "
                + "Member must satisfy constraint: [Member must satisfy enum value set: " + allowed + "]";
    }

    /**
     * The same violations in the form one service writes them, which is not the same everywhere.
     * Most services, STS among them, quote the offending value beside the member; IAM names the
     * member and leaves the value out, which is what every capture of it since 2025-03 reads and
     * what {@code docs/services/iam.md} records as the reading. Choosing a form here rather than at
     * each message means a later capture changes one object instead of a package.
     *
     * <p>A required member the request leaves out differs too, the word {@code null} sitting where
     * the value would: a service that quotes its values carries it and one that does not leaves the
     * member named alone, which is what {@link #notNull(String)} picks between. A list held to its
     * member count and a list checked as a whole read the same either way, the list being what AWS
     * names there rather than a value, so {@link SmithyValidationErrors#sizeOutOfRange} and
     * {@link SmithyValidationErrors#notAllInEnum} stay outside this form.
     */
    public static final class Violations {

        /** The offending value quoted beside the member, which is what most services answer. */
        public static final Violations QUOTED = new Violations(true, "Value");

        /** The member named with no value beside it, which is what IAM answers. */
        public static final Violations WITHOUT_VALUES = new Violations(false, "Value");

        /** The member named as one of the input, "Value of the input at 'sortBy'", which is what ACM answers. */
        public static final Violations OF_THE_INPUT = new Violations(false, "Value of the input");

        private final boolean quoted;
        private final String subject;

        private Violations(boolean quoted, String subject) {
            this.quoted = quoted;
            this.subject = subject;
        }

        /** Whether this form writes the offending value beside the member. */
        public boolean quoted() {
            return quoted;
        }

        /** This form, writing the offending value beside the member or not as {@code quoted} says. */
        public Violations quoting(boolean quoted) {
            return quoted == this.quoted ? this : new Violations(quoted, subject);
        }

        /**
         * The violation for a required member the request leaves out. The word {@code null} stands
         * where the value would, so a form that quotes its values writes it and a form that does
         * not names the member alone, "Value at 'status' failed to satisfy constraint: Member must
         * not be null", which is what IAM was captured answering for an omitted {@code Status}.
         */
        public String notNull(String path) {
            return quoted
                    ? SmithyValidationErrors.notNull(path)
                    : constraint(path, null, "Member must not be null");
        }

        /** One violation naming {@code constraint}, carrying {@code value} where this form does. */
        public String constraint(String path, String value, String constraint) {
            String member = subject + (quoted ? " '" + value + "' at '" : " at '");
            return member + path + "' failed to satisfy constraint: " + constraint;
        }

        /** The violation for a number outside {@code min} to {@code max}, or null for one inside. */
        public String outOfRange(String path, long value, long min, long max) {
            if (value < min) {
                return valueTooSmall(path, Long.toString(value), min);
            }
            if (value > max) {
                return valueTooLarge(path, Long.toString(value), max);
            }
            return null;
        }

        /** The violation for a number below {@code min}, with the value already written. */
        public String valueTooSmall(String path, String value, long min) {
            return constraint(path, value, "Member must have value greater than or equal to " + min);
        }

        /** The violation for a number above {@code max}, with the value already written. */
        public String valueTooLarge(String path, String value, long max) {
            return constraint(path, value, "Member must have value less than or equal to " + max);
        }

        /**
         * The violation for a string outside its length bounds, or null for one inside. A shape
         * whose bounds are the same length names that length rather than the bound the value sits
         * under, "Member must have length equal to 36", which is what this package answers for a
         * report's job id and what the recorded refusals for such a member carry.
         */
        public String lengthOutOfRange(String path, String value, int min, int max) {
            int length = value.codePointCount(0, value.length());
            if (length >= min && length <= max) {
                return null;
            }
            if (min == max) {
                return constraint(path, value, "Member must have length equal to " + min);
            }
            return length < min
                    ? lengthTooShort(path, value, min)
                    : constraint(path, value, "Member must have length less than or equal to " + max);
        }

        /**
         * The violation for a list of {@code size} members outside {@code min}..{@code max}, or null for one inside.
         * {@code value} is the list as the service writes it, which a form that quotes its values carries:
         * "Value '[a, b]' at 'names' failed to satisfy constraint: Member must have length less than or equal to 1".
         */
        public String sizeOutOfRange(String path, String value, int size, int min, int max) {
            if (size < min) {
                return constraint(path, value, "Member must have length greater than or equal to " + min);
            }
            if (size > max) {
                return constraint(path, value, "Member must have length less than or equal to " + max);
            }
            return null;
        }

        /** The violation for a string under {@code min} characters, an empty one included. */
        public String lengthTooShort(String path, String value, int min) {
            return constraint(path, value, "Member must have length greater than or equal to " + min);
        }

        /** The violation for a string that does not match the pattern its shape declares. */
        public String pattern(String path, String value, String pattern) {
            return constraint(path, value, "Member must satisfy regular expression pattern: " + pattern);
        }

        /**
         * The violation a map answers for a key outside the rules its key shape declares. The
         * whole set is nested under the map's own name, whichever rule the key broke, rather than
         * the entry that carried it being named: that is what IAM answers for an account property
         * key and what eight other services here answer for a map of their own.
         */
        public String mapKeys(String path, String value, List<String> rules) {
            return constraint(path, value, "Map keys must satisfy constraint: " + rules);
        }

        public String mapValues(String path, String value, List<String> rules) {
            return constraint(path, value, "Map value must satisfy constraint: " + rules);
        }

        /** The violation for a value outside its enum, the values in the model's order. */
        public String notInEnum(String value, String path, List<String> allowed) {
            return constraint(path, value, "Member must satisfy enum value set: " + allowed);
        }
    }
}
