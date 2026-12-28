package io.floci.aws.services.athena;

import org.hamcrest.Matcher;

import java.util.List;
import java.util.regex.Pattern;

import static org.hamcrest.Matchers.matchesPattern;

/** The tables, patterns and refusals the table metadata tests share. */
final class AthenaTableMetadataFixtures {

    static final String TABLE = "orders";
    static final String VIEW = "v_recent";
    static final List<String> NAMES = List.of(TABLE, "orders_old", VIEW);

    /** Finds {@link #VIEW} alone. */
    static final String VIEW_PATTERN = "v_*";
    /** Finds {@link #TABLE} alone, in the 256 characters a pattern may have. */
    static final String LONGEST_PATTERN = TABLE + "|" + "w".repeat(255 - TABLE.length());
    static final String TOO_LONG_PATTERN = LONGEST_PATTERN + "w";
    static final String MALFORMED_PATTERN = "orders[";

    private AthenaTableMetadataFixtures() {
    }

    /** Glue's refusal of {@link #MALFORMED_PATTERN}, relayed. Inferred from AWS's refusal of another member. */
    static Matcher<String> relayedRefusal() {
        return relayed("Unclosed character class near index 6\norders[\n      ^", "InvalidInputException");
    }

    /** Glue's refusal of a database it does not hold, relayed. */
    static Matcher<String> relayedMissingDatabase(String database) {
        return relayed("Database " + database + " not found.", "EntityNotFoundException");
    }

    /** Glue's refusal of a table it does not hold, relayed. It is the same when the database is missing too. */
    static Matcher<String> relayedMissingTable() {
        return relayed("Entity Not Found", "EntityNotFoundException");
    }

    /** Glue's refusal of attributes without the name, relayed. */
    static Matcher<String> relayedMissingName() {
        return relayed("AttributesToGet must contain NAME.", "InvalidInputException");
    }

    private static Matcher<String> relayed(String message, String errorCode) {
        return matchesPattern(Pattern.quote(message + " (Service: AmazonDataCatalog; Status Code: 400; Error Code: "
                + errorCode + "; Request ID: ") + "[0-9a-f-]{36}; Proxy: null\\)");
    }
}
