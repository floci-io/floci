package io.floci.aws.services.accessanalyzer;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.accessanalyzer.model.Analyzer;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AccessAnalyzerServiceTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "123456789012";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final InMemoryStorage<String, Analyzer> raw = new InMemoryStorage<>();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-28T10:15:30.987Z"), ZoneOffset.UTC);
    private AccessAnalyzerService service;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        AccountAwareStorageBackend<Analyzer> store = new AccountAwareStorageBackend<>(raw, null, ACCOUNT_ID);
        when(storageFactory.create(eq("accessanalyzer"), eq("accessanalyzer-analyzers.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) store);

        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        when(regionResolver.buildArn(eq("access-analyzer"), eq(REGION), any(String.class)))
                .thenAnswer(invocation -> "arn:aws:access-analyzer:" + REGION + ":" + ACCOUNT_ID + ":"
                        + invocation.getArgument(2, String.class));
        service = new AccessAnalyzerService(storageFactory, regionResolver, clock);
    }

    @Test
    void quotasAreAppliedPerExactAnalyzerType() {
        service.createAnalyzer(request("external", "ACCOUNT"), REGION);
        service.createAnalyzer(request("unused", "ACCOUNT_UNUSED_ACCESS"), REGION);

        AwsException duplicateType = assertThrows(AwsException.class,
                () -> service.createAnalyzer(request("external-2", "ACCOUNT"), REGION));
        assertEquals("ServiceQuotaExceededException", duplicateType.getErrorCode());
    }

    @Test
    void organizationInternalAccessLimitIsOne() {
        service.createAnalyzer(request("internal", "ORGANIZATION_INTERNAL_ACCESS"), REGION);
        AwsException duplicateType = assertThrows(AwsException.class,
                () -> service.createAnalyzer(request("internal-2", "ORGANIZATION_INTERNAL_ACCESS"), REGION));
        assertEquals("ServiceQuotaExceededException", duplicateType.getErrorCode());
    }

    @Test
    void clearRemovesPersistedState() {
        service.createAnalyzer(request("reset-me", "ACCOUNT"), REGION);
        service.clear();
        assertTrue(service.listAnalyzers(REGION, null, null, null).items().isEmpty());
    }

    @Test
    void purgingAnAccountForgetsItsDeletesAlone() {
        service.createAnalyzer(request("gone", "ACCOUNT"), REGION);
        service.deleteAnalyzer(REGION, "gone", "token");
        service.purgeAccount("111122223333");
        service.deleteAnalyzer(REGION, "gone", "token");

        service.purgeAccount(ACCOUNT_ID);
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.deleteAnalyzer(REGION, "gone", "token")).getErrorCode());
    }

    /**
     * IAM's tag lookup reads the tags an analyzer was created with, from the analyzer whose ARN it is given, and those
     * of an analyzer stored before storage was account-aware, in place, without migrating it; nothing for an ARN of
     * another account or Region, or of no analyzer.
     */
    @Test
    void storedTagsAreTheTagsOfTheAnalyzerTheArnNames() {
        ObjectNode tagged = request("tagged", "ACCOUNT");
        tagged.putObject("tags").put("team", "data");
        String arn = service.createAnalyzer(tagged, REGION).getArn();
        Analyzer legacy = new Analyzer();
        legacy.setName("legacy");
        legacy.setArn("arn:aws:access-analyzer:" + REGION + ":" + ACCOUNT_ID + ":analyzer/legacy");
        legacy.setTags(Map.of("tier", "web"));
        raw.put(REGION + "::legacy", legacy);

        assertEquals(Map.of("team", "data"), service.storedTags(arn));
        assertEquals(Map.of("tier", "web"), service.storedTags(legacy.getArn()));
        assertTrue(raw.get(REGION + "::legacy").isPresent());
        assertEquals(Map.of(), service.storedTags(arn.replace(ACCOUNT_ID, "111122223333")));
        assertEquals(Map.of(), service.storedTags(arn.replace(REGION, "eu-west-1")));
        assertEquals(Map.of(), service.storedTags(arn + "0"));
        assertEquals(Map.of(), service.storedTags(arn + "/archive-rule/rule"));
    }

    /** An analyzer stored before archive rules were served has none, and one with rules reads back whole. */
    @Test
    void archiveRulesSurviveStorage() {
        Analyzer stored = mapper.readValue("{\"name\":\"old\",\"type\":\"ACCOUNT\"}", Analyzer.class);
        assertEquals(Map.of(), stored.getArchiveRules());
        assertFalse(mapper.writeValueAsString(stored).contains("archiveRules"));

        service.createAnalyzer(request("kept", "ACCOUNT"), REGION);
        ObjectNode rule = mapper.createObjectNode().put("analyzerName", "kept").put("ruleName", "r");
        rule.putObject("filter").putObject("resourceType").putArray("eq").add("AWS::S3::Bucket");
        service.createArchiveRule(REGION, "kept", rule);
        Analyzer kept = service.getAnalyzer(REGION, "kept");

        assertEquals(kept.getArchiveRules(),
                mapper.readValue(mapper.writeValueAsString(kept), Analyzer.class).getArchiveRules());
        assertEquals(Instant.parse("2026-12-28T10:15:30Z"), kept.getArchiveRules().get("r").createdAt());
    }

    private ObjectNode request(String name, String type) {
        ObjectNode request = mapper.createObjectNode();
        request.put("analyzerName", name);
        request.put("type", type);
        return request;
    }
}
