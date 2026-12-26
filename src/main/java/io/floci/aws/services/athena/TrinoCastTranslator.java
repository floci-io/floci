package io.floci.aws.services.athena;

import io.trino.grammar.sql.SqlBaseBaseListener;
import io.trino.grammar.sql.SqlBaseParser.ArrayTypeContext;
import io.trino.grammar.sql.SqlBaseParser.CastContext;
import io.trino.grammar.sql.SqlBaseParser.DateTimeTypeContext;
import io.trino.grammar.sql.SqlBaseParser.GenericTypeContext;
import io.trino.grammar.sql.SqlBaseParser.LegacyArrayTypeContext;
import io.trino.grammar.sql.SqlBaseParser.LegacyMapTypeContext;
import io.trino.grammar.sql.SqlBaseParser.RowFieldContext;
import io.trino.grammar.sql.SqlBaseParser.RowTypeContext;
import io.trino.grammar.sql.SqlBaseParser.SingleStatementContext;
import io.trino.grammar.sql.SqlBaseParser.TypeContext;
import io.trino.grammar.sql.SqlBaseParser.TypeParameterContext;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.tree.IterativeParseTreeWalker;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;

/**
 * Writes the types of a statement's casts in DuckDB's syntax, from the tree Trino's own grammar gives the statement.
 * Everything else, and a type both spell alike, stays as it stands in the text, comments and spacing included.
 */
final class TrinoCastTranslator {

    private final String sql;
    /** Where each code point starts, which is what ANTLR counts; null where each is one char. */
    private final int[] codePoints;

    private TrinoCastTranslator(String sql) {
        this.sql = sql;
        this.codePoints = sql.codePointCount(0, sql.length()) == sql.length() ? null
                : IntStream.rangeClosed(0, sql.length()).filter(i -> startsCodePoint(sql, i)).toArray();
    }

    /**
     * {@code sql} with its cast types in DuckDB's syntax. Throws what {@link TrinoStatementParser#read} throws for a
     * statement it does not read.
     */
    static String translate(String sql) {
        return TrinoStatementParser.read(sql, new TrinoCastTranslator(sql)::write);
    }

    private String write(SingleStatementContext statement) {
        // A cast is left after those in its operand, so the types come in the order of the text. A chain of
        // operators nests as deep in the tree as it is long, which a recursive walk has no stack for.
        List<TypeContext> types = new ArrayList<>();
        new IterativeParseTreeWalker().walk(new SqlBaseBaseListener() {
            @Override
            public void exitCast(CastContext cast) {
                types.add(cast.type());
            }
        }, statement);
        StringBuilder out = new StringBuilder(sql.length() + 16);
        int written = 0;
        for (TypeContext type : types) {
            out.append(sql, written, start(type)).append(type(type));
            written = end(type);
        }
        return out.append(sql, written, sql.length()).toString();
    }

    private String type(TypeContext type) {
        return switch (type) {
            case LegacyArrayTypeContext array -> type(array.type()) + "[]";
            // Trino refuses a size, but dropping it would give an array of another length.
            case ArrayTypeContext array when array.INTEGER_VALUE() != null ->
                    type(array.type()) + "[" + array.INTEGER_VALUE().getText() + "]";
            case ArrayTypeContext array -> type(array.type()) + "[]";
            case LegacyMapTypeContext map -> map(map.keyType, map.valueType);
            case RowTypeContext row -> row(row.rowField());
            // DuckDB's types with a time zone take no precision.
            case DateTimeTypeContext time when time.WITH() != null -> time.base.getText() + " "
                    + sql.substring(index(time.WITH().getSymbol().getStartIndex()), end(time));
            case GenericTypeContext generic -> generic(generic);
            default -> text(type);
        };
    }

    private String generic(GenericTypeContext generic) {
        List<TypeContext> types = generic.typeParameter().stream().map(TypeParameterContext::type).toList();
        String name = generic.identifier().getText().toUpperCase(Locale.ROOT);
        if (name.equals("ARRAY") && types.size() == 1 && types.getFirst() != null) {
            return type(types.getFirst()) + "[]";
        }
        if (name.equals("MAP") && types.size() == 2 && types.get(0) != null && types.get(1) != null) {
            return map(types.get(0), types.get(1));
        }
        return text(generic);
    }

    private String map(TypeContext key, TypeContext value) {
        return "MAP(" + type(key) + ", " + type(value) + ")";
    }

    private String row(List<RowFieldContext> fields) {
        List<String> written = new ArrayList<>();
        for (int i = 0; i < fields.size(); i++) {
            RowFieldContext field = fields.get(i);
            String name = field.identifier() == null ? "field" + i : text(field.identifier());
            written.add(name + " " + type(field.type()));
        }
        return "STRUCT(" + String.join(", ", written) + ")";
    }

    private String text(ParserRuleContext node) {
        return sql.substring(start(node), end(node));
    }

    private int start(ParserRuleContext node) {
        return index(node.getStart().getStartIndex());
    }

    private int end(ParserRuleContext node) {
        return index(node.getStop().getStopIndex() + 1);
    }

    private int index(int codePoint) {
        return codePoints == null ? codePoint : codePoints[codePoint];
    }

    private static boolean startsCodePoint(String sql, int i) {
        return i == 0 || i == sql.length() || !Character.isSurrogatePair(sql.charAt(i - 1), sql.charAt(i));
    }
}
