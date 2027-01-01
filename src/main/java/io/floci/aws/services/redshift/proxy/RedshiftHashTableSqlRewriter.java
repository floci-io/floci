package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.RedshiftAuditSql;
import io.floci.aws.services.redshift.RedshiftAuditSql.Kind;
import io.floci.aws.services.redshift.RedshiftAuditSql.Token;
import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter.Replacement;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Prototype for unqualified, unquoted hash-prefixed table names in simple SQL statements.
 * The PostgreSQL identifier retains its hash, and creating it explicitly requests a temporary table.
 */
final class RedshiftHashTableSqlRewriter {

    private RedshiftHashTableSqlRewriter() {
    }

    static String rewrite(String sql) {
        if (sql == null || sql.indexOf('#') < 0) {
            return sql;
        }
        List<Token> tokens = RedshiftAuditSql.tokens(sql);
        if (tokens.isEmpty() || tokens.stream().anyMatch(token -> token.kind() == Kind.INVALID)) {
            return sql;
        }
        // This initial slice handles only one statement; do not infer scope across statements.
        for (int i = 0; i < tokens.size() - 1; i++) {
            if (symbol(tokens.get(i), ";")) {
                return sql;
            }
        }
        List<Replacement> edits = new ArrayList<>();
        Token first = tokens.getFirst();
        if (first.keyword("CREATE")) {
            int table = 1;
            boolean temporary = isTemporaryKeyword(tokens, table);
            if (temporary) {
                table++;
            }
            if (!keyword(tokens, table, "TABLE")) {
                return sql;
            }
            int name = table + 1;
            if (keyword(tokens, name, "IF") && keyword(tokens, name + 1, "NOT")
                    && keyword(tokens, name + 2, "EXISTS")) {
                name += 3;
            }
            rewriteTempRelationName(tokens, name, table, temporary, edits);
            // CTAS reads from the query below; the column-list remains untouched.
            rewriteTopLevelQuery(tokens, false, edits);
        } else if (first.keyword("SELECT")) {
            rewriteTopLevelQuery(tokens, true, edits);
        } else if (first.keyword("INSERT") && keyword(tokens, 1, "INTO")) {
            replaceName(tokens, 2, edits);
            rewriteTopLevelQuery(tokens, false, edits);
        } else if (first.keyword("COPY")) {
            replaceName(tokens, 1, edits);
        } else if (first.keyword("MERGE") && keyword(tokens, 1, "INTO")) {
            replaceName(tokens, 2, edits);
            int depth = 0;
            for (int i = 3; i < tokens.size(); i++) {
                Token token = tokens.get(i);
                if (symbol(token, "(")) {
                    depth++;
                } else if (symbol(token, ")")) {
                    depth--;
                } else if (depth == 0 && token.keyword("USING")) {
                    replaceName(tokens, i + 1, edits);
                    break;
                }
            }
        } else if (first.keyword("UPDATE")) {
            replaceName(tokens, 1, edits);
        } else if (first.keyword("DELETE") && keyword(tokens, 1, "FROM")) {
            replaceName(tokens, 2, edits);
        } else if (first.keyword("DROP") && keyword(tokens, 1, "TABLE")) {
            int name = keyword(tokens, 2, "IF") && keyword(tokens, 3, "EXISTS") ? 4 : 2;
            replaceName(tokens, name, edits);
        }
        return edits.isEmpty() ? sql : RedshiftDateSqlRewriter.applyReplacements(sql, edits);
    }

    private static void rewriteTopLevelQuery(List<Token> tokens, boolean selectInto, List<Replacement> edits) {
        int depth = 0;
        boolean select = false;
        for (int i = 0; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (symbol(token, "(")) {
                depth++;
            } else if (symbol(token, ")")) {
                depth--;
            } else if (depth == 0) {
                if (token.keyword("SELECT")) {
                    select = true;
                } else if (select && (token.keyword("FROM") || token.keyword("JOIN"))) {
                    replaceName(tokens, i + 1, edits);
                } else if (select && selectInto && token.keyword("INTO")) {
                    int name = i + 1;
                    boolean temporary = isTemporaryKeyword(tokens, name);
                    if (temporary) {
                        name++;
                    }
                    if (keyword(tokens, name, "TABLE")) {
                        name++;
                    }
                    rewriteTempRelationName(tokens, name, i + 1, temporary, edits);
                }
            }
        }
    }

    private static boolean isTemporaryKeyword(List<Token> tokens, int index) {
        return keyword(tokens, index, "TEMP") || keyword(tokens, index, "TEMPORARY");
    }

    private static void rewriteTempRelationName(List<Token> tokens, int nameIndex, int tempInsertIndex,
                                                boolean temporary, List<Replacement> edits) {
        int editIndex = edits.size();
        if (replaceName(tokens, nameIndex, edits) && !temporary) {
            int start = tokens.get(tempInsertIndex).start();
            edits.add(editIndex, new Replacement(start, start, "TEMP "));
        }
    }

    private static boolean replaceName(List<Token> tokens, int index, List<Replacement> edits) {
        if (index + 1 >= tokens.size()) {
            return false;
        }
        Token hash = tokens.get(index);
        Token name = tokens.get(index + 1);
        if (!symbol(hash, "#") || name.kind() != Kind.WORD || hash.end() != name.start()
                || !name.text().matches("[A-Za-z_][A-Za-z0-9_$]*")
                || index + 2 < tokens.size() && symbol(tokens.get(index + 2), ".")) {
            return false;
        }
        edits.add(new Replacement(hash.start(), name.end(), quoteUnqualifiedHashName("#" + name.text())));
        return true;
    }

    /** Normalizes the same unquoted identifier in both the SQL rewriter and S3 COPY parser. */
    static String quoteUnqualifiedHashName(String name) {
        return name.matches("#[A-Za-z_][A-Za-z0-9_$]*")
                ? "\"" + name.toLowerCase(Locale.ROOT) + "\"" : name;
    }

    private static boolean keyword(List<Token> tokens, int index, String keyword) {
        return index < tokens.size() && tokens.get(index).keyword(keyword);
    }

    private static boolean symbol(Token token, String symbol) {
        return token.kind() == Kind.SYMBOL && token.text().equals(symbol);
    }
}
