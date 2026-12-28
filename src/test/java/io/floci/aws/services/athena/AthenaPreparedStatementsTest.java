package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.athena.model.PreparedStatement;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AthenaPreparedStatementsTest {

    private static final String ACCOUNT = "741680800000";
    private static final String REGION = "eu-west-2";
    private static final Instant NOW = Instant.parse("2026-12-27T10:00:00Z");

    private AthenaPreparedStatements statements;

    @BeforeEach
    void setUp() {
        RegionResolver regions = mock(RegionResolver.class);
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        statements = new AthenaPreparedStatements(new InMemoryStorageFactory(ACCOUNT), regions,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void aWorkgroupTakesAThousandStatementsAndRefusesTheNext() {
        for (int i = 0; i < AthenaPreparedStatements.MAX_PER_WORKGROUP; i++) {
            statements.create(REGION, "team", "statement_" + i, "SELECT 1", null);
        }

        String refusal = "Cannot create prepared statement one_more. The number of prepared statements in this "
                + "workgroup exceeds the limit of 1000.";
        assertEquals(refusal, refused(() -> statements.create(REGION, "team", "one_more", "SELECT 1", null)));
        assertEquals(refusal, refused(() -> statements.prepare(REGION, "team", "one_more", "SELECT 1")));

        statements.prepare(REGION, "team", "statement_0", "SELECT 2");
        assertEquals("SELECT 2", statements.get(REGION, "team", "statement_0").queryStatement());
        statements.create(REGION, "other", "one_more", "SELECT 1", null);
    }

    @Test
    void preparingAgainReplacesTheQueryAndKeepsTheDescription() {
        statements.create(REGION, "team", "by_year", "SELECT 1", "yearly");

        statements.prepare(REGION, "team", "by_year", "SELECT 2");

        assertEquals(new PreparedStatement("by_year", "SELECT 2", "team", "yearly", NOW),
                statements.get(REGION, "team", "by_year"));
    }

    @Test
    void deletingAWorkgroupsStatementsLeavesTheOthers() {
        statements.create(REGION, "team", "by_year", "SELECT 1", null);
        statements.create(REGION, "team-b", "by_year", "SELECT 1", null);
        statements.create("us-east-1", "team", "by_year", "SELECT 1", null);

        statements.deleteAll(REGION, "team");

        assertEquals(List.of(), statements.list(REGION, "team", null, null).get("PreparedStatements"));
        statements.get(REGION, "team-b", "by_year");
        statements.get("us-east-1", "team", "by_year");
    }

    @Test
    void aPageTokenOfAnotherWorkgroupIsMalformed() {
        Consumer<String> fill = group -> {
            statements.create(REGION, group, "first", "SELECT 1", null);
            statements.create(REGION, group, "second", "SELECT 1", null);
        };
        fill.accept("team");
        fill.accept("other");
        Map<String, Object> page = statements.list(REGION, "team", 1, null);
        String token = String.valueOf(page.get("NextToken"));

        assertEquals("The nextPageToken is malformed: " + token,
                refused(() -> statements.list(REGION, "other", 1, token)));
        assertEquals(List.of(new PreparedStatement("second", null, null, null, NOW)),
                statements.list(REGION, "team", 1, token).get("PreparedStatements"));
    }

    private static String refused(Runnable call) {
        AwsException refused = assertThrows(AwsException.class, call::run);
        assertEquals("InvalidRequestException", refused.getErrorCode());
        assertEquals(Map.of("AthenaErrorCode", "INVALID_INPUT", "ErrorCode", "INVALID_INPUT"),
                refused.getExtendedData());
        return refused.getMessage();
    }
}
