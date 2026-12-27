package io.floci.aws.services.athena;

import org.hamcrest.Matcher;

import java.util.List;

import static org.hamcrest.Matchers.matchesPattern;

/** The tables and patterns the ListTableMetadata tests share. */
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
        return matchesPattern("Unclosed character class near index 6\norders\\[\n      \\^ "
                + "\\(Service: AmazonDataCatalog; Status Code: 400; Error Code: InvalidInputException; "
                + "Request ID: [0-9a-f-]{36}; Proxy: null\\)");
    }
}
