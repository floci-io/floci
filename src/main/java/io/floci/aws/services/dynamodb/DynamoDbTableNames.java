package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Resolves DynamoDB {@code TableName} inputs that may be either a short table
 * name or a full table ARN.
 */
public final class DynamoDbTableNames {

    private static final Pattern ACCOUNT_PATTERN = Pattern.compile("\\d{12}");
    private static final Pattern KNOWN_PARTITION = Pattern.compile(AwsArnUtils.PARTITION_REGEX);
    static final String ARN_FORMAT = "'arn:<awsPartition>:<vendor>:<region>:<subscriber>:resourceType/resourceName', "
            + "where Resource name must have length less than or equal to 255, "
            + "Resource name must have length greater than or equal to 3, "
            + "Resource name must satisfy regular expression pattern: [a-zA-Z0-9_.-]+";

    static final int MIN_NAME_LENGTH = 3;
    static final int MAX_NAME_LENGTH = 255;
    static final String NAME_LENGTH_REFUSAL = "TableName must be at least " + MIN_NAME_LENGTH
            + " characters long and at most " + MAX_NAME_LENGTH + " characters long";
    private static final int MAX_INPUT_LENGTH = 1024;

    private DynamoDbTableNames() {}

    public record ResolvedTableRef(String name, String region) {}

    public static String resolve(String input) {
        return resolveInternal(input).name();
    }

    /**
     * Whether {@code name} holds only what a table or index name can contain: {@code a-z}, {@code A-Z}, {@code 0-9},
     * {@code _}, {@code -} and {@code .}
     * (https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/HowItWorks.NamingRulesDataTypes.html).
     * Every item call asks, so no regex runs.
     */
    static boolean hasOnlyNameChars(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean allowed = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9'
                    || c == '_' || c == '-' || c == '.';
            if (!allowed) {
                return false;
            }
        }
        return !name.isEmpty();
    }

    static boolean isValidName(String name) {
        return MIN_NAME_LENGTH <= name.length() && name.length() <= MAX_NAME_LENGTH && hasOnlyNameChars(name);
    }

    /** Whether the input is a non-empty name rather than a table ARN. */
    static boolean isShortName(String input) {
        return input != null && !input.isEmpty() && !AwsArnUtils.looksLikeArn(input);
    }

    /**
     * Validates a short table name for use with CreateTable.
     * CreateTable requires min length 3 and missing TableName is a distinct error.
     */
    public static String requireShortName(String input) {
        if (input == null) {
            throw new AwsException("ValidationException",
                    "The parameter 'TableName' is required but was not present in the request", 400);
        }
        if (input.isEmpty()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.lengthOutOfRange("tableName", input, MIN_NAME_LENGTH, MAX_NAME_LENGTH));
        }
        if (AwsArnUtils.looksLikeArn(input)) {
            throw invalid("TableName must be a short name, not an ARN: " + input);
        }
        validateTableName(input);
        return input;
    }

    public static void requireTableCallArn(String input, String region, String partition, String callerAccount) {
        requireTableCallAccount(input, callerAccount);
        requireInputLength(input);
        String violation = tableCallArnViolation(input, region, partition, "tableName");
        if (violation != null) {
            throw SmithyValidationErrors.validationException(violation);
        }
    }

    /** Checks the short name of a table call, which reports every problem of an empty name too. */
    public static void requireTableCallName(String input) {
        requireInputLength(input);
        if (input != null && !AwsArnUtils.looksLikeArn(input)) {
            validateTableName(input);
        }
    }

    private static void requireInputLength(String input) {
        if (input != null && MAX_INPUT_LENGTH < input.length()) {
            throw SmithyValidationErrors.validationException(violation(input, "tableName",
                    "Member must have length less than or equal to " + MAX_INPUT_LENGTH));
        }
    }

    /** Table calls and DynamoDB's older item call validator refuse another account before anything else. */
    public static void requireTableCallAccount(String input, String callerAccount) {
        if (input == null || !AwsArnUtils.looksLikeArn(input)) {
            return;
        }
        AwsArnUtils.Arn arn = parseOrNull(input);
        if (arn != null && !hasEmptyFormatSegment(arn)) {
            requireSameAccount(arn.accountId(), callerAccount);
        }
    }

    /** The fault of a table ARN apart from its account, worded as the table calls word it, or {@code null}. */
    public static String tableCallArnViolation(String input, String region, String partition, String member) {
        if (input == null || !AwsArnUtils.looksLikeArn(input)) {
            return null;
        }
        AwsArnUtils.Arn arn = parseOrNull(input);
        if (arn == null || hasEmptyFormatSegment(arn) || !hasOneSlash(arn.resource())) {
            return arnFormat(input, member);
        }
        String segment = invalidSegment(arn, region, partition);
        if (segment != null) {
            return "Invalid " + segment + " in '" + input + "'";
        }
        return arnNameViolation(input, arn, member);
    }

    private static boolean hasEmptyFormatSegment(AwsArnUtils.Arn arn) {
        return arn.partition().isEmpty() || arn.service().isEmpty() || arn.resource().isEmpty();
    }

    public static void requireItemCallArn(String input, String region, String partition) {
        String violation = itemCallArnViolation(input, region, partition, "tableName");
        if (violation != null) {
            throw SmithyValidationErrors.validationException(violation);
        }
    }

    /**
     * The fault of a table ARN an item call names as a constraint on {@code member}, or {@code null}.
     * An empty Region breaks the format here, and the account is judged last.
     */
    public static String itemCallArnViolation(String input, String region, String partition, String member) {
        if (input == null || !AwsArnUtils.looksLikeArn(input)) {
            return null;
        }
        AwsArnUtils.Arn arn = parseOrNull(input);
        if (arn == null || arn.partition().isEmpty() || arn.service().isEmpty() || arn.region().isEmpty()
                || arn.resource().isEmpty() || !hasOneSlash(arn.resource())) {
            return arnFormat(input, member);
        }
        String segment = invalidSegment(arn, region, partition);
        if (segment != null) {
            return violation(input, member, "Invalid " + segment);
        }
        String nameViolation = arnNameViolation(input, arn, member);
        if (nameViolation != null) {
            return nameViolation;
        }
        return ACCOUNT_PATTERN.matcher(arn.accountId()).matches()
                ? null : violation(input, member, "Invalid subscriber ID");
    }

    private static AwsArnUtils.Arn parseOrNull(String input) {
        try {
            return AwsArnUtils.parse(input);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private static boolean hasOneSlash(String resource) {
        int slash = resource.indexOf('/');
        return slash >= 0 && resource.indexOf('/', slash + 1) < 0;
    }

    private static String invalidSegment(AwsArnUtils.Arn arn, String region, String partition) {
        String resource = arn.resource();
        return !arn.partition().equals(partition) ? "AWS partition"
                : !"dynamodb".equals(arn.service()) ? "vendor code"
                : !arn.region().equals(region) ? "AWS region"
                : !"table".equals(resource.substring(0, resource.indexOf('/'))) ? "resource type"
                : null;
    }

    private static String arnNameViolation(String input, AwsArnUtils.Arn arn, String member) {
        String name = arn.resource().substring(arn.resource().indexOf('/') + 1);
        List<String> violations = violations(input, member, "Table name of ARN must ", name, name.length());
        return violations.isEmpty() ? null : violations.getFirst();
    }

    private static String arnFormat(String input, String member) {
        return violation(input, member, "Valid ARN format is " + ARN_FORMAT);
    }

    public static void requireCallerAccount(String input, String callerAccount) {
        if (namesAnotherAccount(input, callerAccount)) {
            throw accessDenied();
        }
    }

    public static boolean namesAnotherAccount(String input, String callerAccount) {
        return isAnotherAccount(accountOf(input, callerAccount), callerAccount);
    }

    // The calls other than BatchWriteItem refuse a malformed table ARN first.
    public static void requireOneAccount(Collection<String> inputs, String region, String callerAccount) {
        for (String input : inputs) {
            if (input != null && AwsArnUtils.looksLikeArn(input)) {
                resolveWithRegion(input, region);
                requireKnownPartition(input);
            }
        }
        requireOneAccount(inputs, callerAccount);
    }

    public static void requireKnownPartition(String arn) {
        if (!KNOWN_PARTITION.matcher(AwsArnUtils.parse(arn).partition()).matches()) {
            throw invalid("Invalid table ARN: " + arn);
        }
    }

    public static void requireOneAccount(Collection<String> inputs, String callerAccount) {
        if (inputs.stream().map(input -> accountOf(input, callerAccount)).distinct().count() > 1) {
            throw new AwsException("ValidationException",
                    "Invalid request! All tables in the request must be from a single account.", 400);
        }
    }

    private static String accountOf(String input, String callerAccount) {
        if (input == null || !AwsArnUtils.looksLikeArn(input)) {
            return callerAccount;
        }
        try {
            return AwsArnUtils.parse(input).accountId();
        } catch (IllegalArgumentException ignored) {
            // The checks that follow refuse a malformed ARN.
            return callerAccount;
        }
    }

    public static AwsException callerNotAuthorized() {
        return new AwsException("AccessDeniedException",
                "The caller is not authorized to access the specified resource.", 400);
    }

    static AwsException notResourceOwner() {
        return new AwsException("ValidationException",
                "This action is only supported by accounts that match the resource owner’s account.", 400);
    }

    static void requireSameAccount(String account, String callerAccount) {
        if (isAnotherAccount(account, callerAccount)) {
            throw accessDenied();
        }
    }

    private static boolean isAnotherAccount(String account, String callerAccount) {
        return !account.equals(callerAccount);
    }

    private static AwsException accessDenied() {
        return new AwsException("AccessDeniedException", "Access is denied", 400);
    }

    public static String resolveForCreate(String input, String requestRegion) {
        if (input != null && AwsArnUtils.looksLikeArn(input)) {
            return resolveWithRegion(input, requestRegion).name();
        }
        return requireShortName(input);
    }

    public static ResolvedTableRef resolveWithRegion(String input, String requestRegion) {
        ResolvedTableRef ref = resolveInternal(input);
        if (ref.region() != null && !ref.region().equals(requestRegion)) {
            throw invalid("Region '" + ref.region() + "' in ARN does not match request region '" + requestRegion + "'");
        }
        return ref;
    }

    private static ResolvedTableRef resolveInternal(String input) {
        if (input == null) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("tableName"));
        }
        if (input.isEmpty()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.lengthOutOfRange("tableName", input, 1, MAX_NAME_LENGTH));
        }
        if (AwsArnUtils.looksLikeArn(input)) {
            return parseArn(input);
        }
        validateTableName(input);
        return new ResolvedTableRef(input, null);
    }

    private static ResolvedTableRef parseArn(String input) {
        AwsArnUtils.Arn base;
        try {
            base = AwsArnUtils.parse(input);
        } catch (IllegalArgumentException e) {
            throw invalid("Invalid table ARN: " + input);
        }
        if (!"dynamodb".equals(base.service())) {
            throw invalid("Invalid table ARN: " + input);
        }
        String region = base.region();
        String account = base.accountId();
        String resource = base.resource();
        if (region.isBlank()) {
            throw invalid("Table ARN missing region: " + input);
        }
        if (!ACCOUNT_PATTERN.matcher(account).matches()) {
            throw invalid("Table ARN has invalid account id: " + input);
        }
        if (!resource.startsWith("table/")) {
            throw invalid("Table ARN resource must start with 'table/': " + input);
        }

        String tableResource = resource.substring("table/".length());
        int slash = tableResource.indexOf('/');
        String tableName = slash >= 0 ? tableResource.substring(0, slash) : tableResource;
        if (tableName.isEmpty()) {
            throw invalid("Table ARN is missing table name: " + input);
        }
        if (slash >= 0) {
            String suffix = tableResource.substring(slash + 1);
            if (suffix.startsWith("index/") || suffix.startsWith("stream/")) {
                throw invalid("TableName does not accept index or stream ARNs: " + input);
            }
            throw invalid("Invalid table ARN: " + input);
        }

        // Every call reports only the first problem of the name in a table ARN, measured in UTF-16 units.
        List<String> violations = violations(input, "tableName", "Table name of ARN must ", tableName,
                tableName.length());
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations.getFirst());
        }
        return new ResolvedTableRef(tableName, region);
    }

    static boolean isTableArn(String value, String region, String partition) {
        try {
            return region.equals(parseArn(value).region())
                    && partition.equals(AwsArnUtils.parse(value).partition());
        } catch (AwsException notATableArn) {
            return false;
        }
    }

    private static void validateTableName(String tableName) {
        List<String> violations = nameViolations(tableName);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    /**
     * The first violation of a short table name as an item call reports it, or {@code null} for a
     * valid one. The length counts characters and hides a bad pattern.
     */
    static String nameViolation(String tableName) {
        List<String> violations = violations(tableName, "tableName", "Member must ", tableName,
                tableName.codePointCount(0, tableName.length()));
        return violations.isEmpty() ? null : violations.getFirst();
    }

    /**
     * The violations of the one pattern and length range that table, index and backup names share, as DynamoDB
     * words them for the member at {@code memberPath}: the pattern first, then the length.
     */
    static List<String> nameViolations(String name, String memberPath) {
        List<String> violations = new ArrayList<>();
        if (!hasOnlyNameChars(name)) {
            violations.add(SmithyValidationErrors.pattern(memberPath, name, "[a-zA-Z0-9_.-]+"));
        }
        String lengthViolation = SmithyValidationErrors.lengthOutOfRange(memberPath, name, MIN_NAME_LENGTH,
                MAX_NAME_LENGTH);
        if (lengthViolation != null) {
            violations.add(lengthViolation);
        }
        return violations;
    }

    /**
     * Every violation of a short table name as the table calls and the older item validator
     * report them, the length first. The length counts UTF-16 units, so an emoji counts twice.
     */
    static List<String> nameViolations(String tableName) {
        return olderNameViolations(tableName, "tableName");
    }

    static List<String> olderNameViolations(String name, String memberPath) {
        return violations(name, memberPath, "Member must ", name, name.length());
    }

    /** The length problem, then the pattern problem, of a table name the error quotes as {@code value}. */
    private static List<String> violations(String value, String member, String rule, String tableName,
            int length) {
        List<String> violations = new ArrayList<>();
        if (length < MIN_NAME_LENGTH) {
            violations.add(violation(value, member,
                    rule + "have length greater than or equal to " + MIN_NAME_LENGTH));
        } else if (MAX_NAME_LENGTH < length) {
            violations.add(violation(value, member,
                    rule + "have length less than or equal to " + MAX_NAME_LENGTH));
        }
        if (!hasOnlyNameChars(tableName)) {
            violations.add(violation(value, member, rule + "satisfy regular expression pattern: [a-zA-Z0-9_.-]+"));
        }
        return violations;
    }

    private static String violation(String value, String member, String constraint) {
        return SmithyValidationErrors.Violations.QUOTED.constraint(member, value, constraint);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
