package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApsRulesFileTest {

    // Catches: a group's evaluation interval not read, read in the wrong unit, or one Prometheus cannot read taken as a
    // value.
    @Test
    void aGroupsEvaluationIntervalIsRead() {
        ApsRulesFile file = ApsRulesFile.parse("""
                groups:
                  - name: every-minute
                    interval: 1m
                  - name: default
                  - name: unread
                    interval: soon
                """.getBytes(StandardCharsets.UTF_8));

        assertEquals(Duration.ofMinutes(1), file.groups().get(0).interval());
        assertNull(file.groups().get(1).interval());
        assertNull(file.groups().get(2).interval());
    }

    // Catches: a group's interval or rules a merge key gives read as none, so a group inheriting a 1-second interval
    // from another group's anchor passes the minimum, or its rules go uncounted; a merged value read over the group's
    // own, or the last mapping of a merged sequence over the first, where Cortex's yaml.v3 decoder keeps the group's
    // own keys wherever they are written and then the first mapping's; the group sent on rewritten.
    @Test
    void aGroupsSettingsAMergeKeyGivesAreReadAsCortexReadsThem() {
        ApsRulesFile file = parse("""
                groups:
                  - name: anchored
                    <<: &fast
                      interval: 1s
                      rules:
                        - record: job:up:sum
                          expr: sum by (job) (up)
                    interval: 30s
                  - name: inheriting
                    <<: *fast
                  - <<: [{interval: 10s}, {interval: 2m}]
                    name: first
                  - interval: 1m
                    <<: {interval: 5s}
                    name: own
                """);

        assertEquals(List.of("anchored", "inheriting", "first", "own"),
                file.groups().stream().map(ApsRulesFile.Group::name).toList());
        assertEquals(List.of(Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(10),
                Duration.ofMinutes(1)), file.groups().stream().map(ApsRulesFile.Group::interval).toList());
        assertEquals(2, file.rules());
        assertTrue(file.groups().get(1).yaml().contains("<<:"), file.groups().get(1).yaml());
    }

    // Catches: a group name a merge key gives read as none, so a name given twice goes past the check Prometheus's
    // rulefmt makes.
    @Test
    void aGroupNameAMergeKeyGivesCountsAsGiven() {
        AwsException e = assertThrows(AwsException.class, () -> parse("""
                groups:
                  - name: same
                  - <<: {name: same}
                """));

        assertEquals("groupname: \"same\" is repeated in the same file", e.getMessage());
    }

    @Test
    void eachGroupIsADocumentOfItsOwnWithItsScalarsAsWritten() {
        ApsRulesFile file = parse("""
                groups:
                  - name: records
                    rules:
                      - record: job:up:sum
                        expr: sum by (job) (up)
                        labels:
                          enabled: yes
                          ratio: 1.50
                          code: 010
                  - name: alerts
                    interval: 30s
                    rules:
                      - alert: Down
                        expr: up == 0
                      - alert: Slow
                        expr: rate(x[5m]) > 1
                """);

        assertEquals(List.of("records", "alerts"), file.groups().stream().map(ApsRulesFile.Group::name).toList());
        assertEquals(3, file.rules());
        String records = file.groups().get(0).yaml();
        assertTrue(records.startsWith("name: records\n"), records);
        assertTrue(records.contains("enabled: yes\n"), records);
        assertTrue(records.contains("ratio: 1.50\n"), records);
        // Only a leading-zero numeral is quoted, so YAML 1.1 cannot read it as octal; its text is kept.
        assertTrue(records.contains("code: '010'\n"), records);
        assertTrue(file.groups().get(1).yaml().contains("interval: 30s\n"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "groups:\n", "groups: ~\n", "groups: []\n", "{}\n"})
    void aFileOfNoGroupsHasNone(String rules) {
        assertEquals(0, parse(rules).groups().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"just text\n", "- name: g\n", "groups: g\n", "groups:\n  - g\n", "rules: []\n",
        "groups: []\nextra: 1\n", "groups: [\n", "groups: []\ngroups: []\n"})
    void aFileThatIsNoListOfGroupsIsMalformed(String rules) {
        AwsException e = assertThrows(AwsException.class, () -> parse(rules));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(ApsRulesFile.MALFORMED, e.getMessage());
    }

    @Test
    void bytesThatAreNoUtf8AreMalformed() {
        AwsException e = assertThrows(AwsException.class,
                () -> ApsRulesFile.parse(new byte[] {'g', (byte) 0xff, ':'}));

        assertEquals(ApsRulesFile.MALFORMED, e.getMessage());
    }

    @Test
    void aGroupNameGivenTwiceIsRefusedAsPrometheusWordsIt() {
        AwsException e = assertThrows(AwsException.class, () -> parse("""
                groups:
                  - name: g
                    rules: []
                  - name: g
                    rules: []
                """));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("groupname: \"g\" is repeated in the same file", e.getMessage());
    }

    @Test
    void aGroupWithoutANameIsLeftForCortexToRefuse() {
        ApsRulesFile file = parse("groups:\n  - rules: []\n");

        assertEquals(1, file.groups().size());
        assertEquals(null, file.groups().get(0).name());
    }

    private static ApsRulesFile parse(String rules) {
        return ApsRulesFile.parse(rules.getBytes(StandardCharsets.UTF_8));
    }
}
