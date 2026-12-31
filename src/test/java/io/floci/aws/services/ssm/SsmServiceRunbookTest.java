package io.floci.aws.services.ssm;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The Automation runbook an automation runs, by the version its request names, for the role it passes. */
class SsmServiceRunbookTest {

    private static final String REGION = "us-east-1";
    private static final String FIRST = "{\"schemaVersion\":\"0.3\",\"assumeRole\":\"{{ AutomationAssumeRole }}\"}";
    private static final String SECOND = "{\"schemaVersion\":\"0.3\",\"assumeRole\":\"arn:aws:iam::000000000000:role/a\"}";

    private SsmService ssmService;

    @BeforeEach
    void setUp() {
        ssmService = new SsmService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                5, new RegionResolver(REGION, "000000000000"), new Ec2ImageCatalog(), null);
        ssmService.createDocument("restart", FIRST, "Automation", REGION);
        ssmService.updateDocument("restart", SECOND, REGION);
    }

    @Test
    void aRunbookIsReadAtTheVersionTheRequestNamesOrElseItsCurrentOne() {
        for (String version : new String[] {null, "$DEFAULT", "$LATEST", "2"}) {
            assertEquals(Optional.of(SECOND), ssmService.runbook("restart", version, REGION), version);
        }
        assertEquals(Optional.of(SECOND), ssmService.runbook(
                "arn:aws:ssm:us-east-1:000000000000:document/restart", null, REGION));
        assertEquals(Optional.of(FIRST), ssmService.runbook("restart", "1", REGION));
        assertEquals(Optional.empty(), ssmService.runbook("restart", "9", REGION));
    }

    @Test
    void aDocumentOfAnotherTypeOrOneFlociDoesNotHoldIsNoRunbook() {
        ssmService.createDocument("command", SECOND, "Command", REGION);

        assertEquals(Optional.empty(), ssmService.runbook("command", null, REGION));
        assertEquals(Optional.empty(), ssmService.runbook("missing", null, REGION));
    }
}
