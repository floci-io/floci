package io.floci.aws.services.redshift.spectrum;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The data types a Lambda UDF takes and returns, as the Redshift documentation lists them, and the PostgreSQL name
 * each maps to. Aliases collapse to one canonical name so two spellings of a signature are the same function.
 */
final class ExternalFunctionTypes {
    private static final Pattern MODIFIER = Pattern.compile("\\s*\\(\\s*(\\d+)(?:\\s*,\\s*(\\d+))?\\s*\\)\\s*$");
    private static final Map<String, String> CANONICAL = Map.ofEntries(
            Map.entry("smallint", "smallint"), Map.entry("int2", "smallint"),
            Map.entry("integer", "integer"), Map.entry("int", "integer"), Map.entry("int4", "integer"),
            Map.entry("bigint", "bigint"), Map.entry("int8", "bigint"),
            Map.entry("decimal", "numeric"), Map.entry("numeric", "numeric"),
            Map.entry("real", "real"), Map.entry("float4", "real"),
            Map.entry("double precision", "double precision"), Map.entry("float8", "double precision"),
            Map.entry("float", "double precision"),
            Map.entry("char", "character"), Map.entry("character", "character"), Map.entry("nchar", "character"),
            Map.entry("bpchar", "character"),
            Map.entry("varchar", "character varying"), Map.entry("character varying", "character varying"),
            Map.entry("nvarchar", "character varying"), Map.entry("text", "text"),
            Map.entry("boolean", "boolean"), Map.entry("bool", "boolean"),
            Map.entry("date", "date"),
            Map.entry("timestamp", "timestamp"), Map.entry("timestamp without time zone", "timestamp"));
    private static final String SUPER_TYPE = "pg_catalog.super";

    private ExternalFunctionTypes() {
    }

    /** The canonical base name, with no length or precision; what identifies an argument in a signature. */
    static String base(String declared) {
        return base(declared, false);
    }

    static String base(String declared, boolean allowSuper) {
        return resolve(declared, allowSuper).base();
    }

    /** The canonical name with the length or precision the declaration gave, for a return type. */
    static String declared(String declared) {
        return declared(declared, false);
    }

    static String declared(String declared, boolean allowSuper) {
        Resolved type = resolve(declared, allowSuper);
        return type.modifier() == null ? type.base() : type.base() + type.modifier();
    }

    private record Resolved(String base, String modifier) { }

    private static Resolved resolve(String declared, boolean allowSuper) {
        String text = declared.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        String modifier = null;
        int precision = -1;
        int scale = -1;
        Matcher matcher = MODIFIER.matcher(text);
        if (matcher.find()) {
            precision = Integer.parseInt(matcher.group(1));
            scale = matcher.group(2) == null ? -1 : Integer.parseInt(matcher.group(2));
            modifier = "(" + matcher.group(1) + (matcher.group(2) == null ? "" : "," + matcher.group(2)) + ")";
            text = text.substring(0, matcher.start());
        }
        String base = allowSuper && isSuperName(text) ? SUPER_TYPE : CANONICAL.get(text);
        if (base == null) {
            throw new SpectrumSqlException("0A000", "Data type \"" + declared.trim()
                    + "\" is not supported for a Lambda UDF");
        }
        if (modifier != null && !modifierFits(base, precision, scale)) {
            throw new SpectrumSqlException("42601", "Invalid type modifier " + modifier + " for data type \""
                    + base + "\"");
        }
        return new Resolved(base, modifier);
    }

    /** Only the types that take a length or precision accept one, within the bounds Redshift documents. */
    private static boolean modifierFits(String base, int precision, int scale) {
        return switch (base) {
            case "numeric" -> precision >= 1 && precision <= 38 && scale <= precision;
            case "character" -> scale < 0 && precision >= 1 && precision <= 4096;
            case "character varying" -> scale < 0 && precision >= 1 && precision <= 65535;
            default -> false;
        };
    }

    /** True when the text names a supported type, which tells an argument name from the start of a type. */
    static boolean isType(String declared) {
        return isType(declared, false);
    }

    static boolean isType(String declared, boolean allowSuper) {
        try {
            resolve(declared, allowSuper);
            return true;
        } catch (SpectrumSqlException unsupported) {
            return false;
        }
    }

    private static boolean isSuperName(String text) {
        return "super".equals(text) || SUPER_TYPE.equals(text) || "\"super\"".equals(text)
                || text.matches("^\"?pg_catalog\"?\\s*\\.\\s*\"?super\"?$");
    }
}
