package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.floci.aws.services.ssm.model.Parameter;
import io.floci.aws.services.ssm.model.ParameterHistory;
import io.floci.aws.services.ssm.model.ParameterStringFilter;
import io.floci.aws.services.ssm.model.ServiceSetting;
import io.floci.aws.services.ssm.model.SsmAssociation;
import io.floci.aws.services.ssm.model.SsmDocument;
import io.floci.aws.services.ssm.session.SsmSessionService;
import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SsmServiceTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final List<Map<String, Object>> events = new ArrayList<>();
    private SsmService ssmService;

    @Test
    void labeledCurrentVersionUsesKeyIdFromLegacyHistory() {
        InMemoryStorage<String, Parameter> parameters = new InMemoryStorage<>();
        InMemoryStorage<String, List<ParameterHistory>> history = new InMemoryStorage<>();
        SsmService service = new SsmService(parameters, history, 5);
        Parameter current = new Parameter("/legacy/key", "secret", "SecureString");
        current.setVersion(1);
        current.setKeyId("alias/legacy-key");
        parameters.put("us-east-1::/legacy/key", current);
        ParameterHistory oldRecord = new ParameterHistory(current);
        oldRecord.setKeyId(null);
        oldRecord.setLabels(List.of("release"));
        history.put("us-east-1::/legacy/key", List.of(oldRecord));

        assertEquals(1, service.getParametersByPath("/legacy", false, List.of(
                new ParameterStringFilter("Label", null, List.of("release")),
                new ParameterStringFilter("KeyId", null, List.of("alias/legacy-key"))), "us-east-1").size());
    }

    @BeforeEach
    void setUp() {
        ssmService = new SsmService(
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                5
        );
    }

    /** The lookup IAM reads the documents and parameters {@code service} holds through, with no session held. */
    private static StoredResourceArns lookup(SsmService service) {
        return new SsmStoredResourceArns(service, mock(SsmSessionService.class));
    }

    @Test
    void aDocumentRecordsItsTypeUnderItsOwnArnAndItsAutomationDefinitions() {
        String arns = "arn:aws:ssm:us-east-1:000000000000:";
        ssmService.createDocument("Restart", "{}", "Automation", "us-east-1");
        StoredResourceArns lookup = lookup(ssmService);
        List<String> members = List.of("DocumentType", "CategoryEnum");
        Map<String, List<String>> automation = Map.of("DocumentType", List.of("Automation"));

        assertEquals(automation, lookup.recordedValues(arns + "document/Restart", members));
        assertEquals(automation, lookup.recordedValues(arns + "automation-definition/Restart:$DEFAULT", members));
        assertEquals(Map.of("DocumentType", List.of("Session")),
                lookup.recordedValues("arn:aws:ssm:us-east-1::document/AWS-StartSSHSession", members));

        assertEquals(Map.of(), lookup.recordedValues(arns + "document/Restart", List.of("CategoryEnum")));
        assertEquals(Map.of(), lookup.recordedValues(arns + "document/Missing", members));
        assertEquals(Map.of(), lookup.recordedValues(arns + "parameter/Restart", members));
        assertEquals(Map.of(), lookup.recordedValues("arn:aws:ssm:us-west-2:000000000000:document/Restart", members));
        assertEquals(Map.of(), lookup.recordedValues("arn:aws-cn:ssm:us-east-1:000000000000:document/Restart", members));
        assertEquals(Map.of(), lookup.recordedValues("arn:aws:ssm:us-east-1::document/Restart", members));
    }

    @Test
    void updateAssociationWithoutANameDoesNotSelectTheSessionDocument() throws Exception {
        String id = "d50f951e-8dff-4640-9a67-143a0e039b30";
        assertEquals(List.of("arn:aws:ssm:us-east-1:000000000000:association/" + id),
                RequestResources.ofBody("ssm:UpdateAssociation",
                        MAPPER.readTree("{\"AssociationId\":\"" + id + "\"}"),
                        "aws", "us-east-1", "000000000000", lookup(ssmService)));
    }

    @Test
    void publicParametersAndCatalogPathsResolveWithoutAnAccountUnlessStored() throws Exception {
        InMemoryStorage<String, Parameter> parameters = new InMemoryStorage<>();
        SsmService service = new SsmService(parameters, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), 5,
                new RegionResolver("us-east-1", "000000000000"), new Ec2ImageCatalog(), null);
        String callerPrefix = "arn:aws:ssm:us-east-1:000000000000:parameter/";
        String publicPrefix = "arn:aws:ssm:us-east-1::parameter/";
        String amiName = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64";
        String publicArn = publicPrefix + "aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64";

        assertEquals(List.of(publicArn), RequestResources.ofBody("ssm:GetParameter",
                MAPPER.readTree("{\"Name\":\"" + amiName + "\"}"), "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of(publicArn), RequestResources.ofBody("ssm:GetParameter",
                MAPPER.readTree("{\"Name\":\" " + amiName + " \"}"), "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of(publicArn), RequestResources.ofBody("ssm:GetParameter",
                MAPPER.readTree("{\"Name\":\"" + publicArn + "\"}"), "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of("arn:aws-us-gov:ssm:us-gov-west-1::parameter" + amiName), RequestResources.ofBody(
                "ssm:GetParameter", MAPPER.readTree("{\"Name\":\"" + amiName + "\"}"),
                "aws-us-gov", "us-gov-west-1", "000000000000", lookup(service)));
        assertEquals(List.of("arn:aws-cn:ssm:cn-north-1::parameter" + amiName), RequestResources.ofBody(
                "ssm:GetParameter", MAPPER.readTree("{\"Name\":\"" + amiName + "\"}"),
                "aws-cn", "cn-north-1", "000000000000", lookup(service)));

        assertEquals(List.of(publicPrefix + "aws/service"), RequestResources.ofBody("ssm:GetParametersByPath",
                MAPPER.readTree("{\"Path\":\"/aws/service\"}"), "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of(publicPrefix + "aws/service/"), RequestResources.ofBody("ssm:GetParametersByPath",
                MAPPER.readTree("{\"Path\":\"/aws/service/\"}"), "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of(publicPrefix + "aws/service/ami-amazon-linux-latest"), RequestResources.ofBody(
                "ssm:GetParametersByPath", MAPPER.readTree("{\"Path\":\"/aws/service/ami-amazon-linux-latest\"}"),
                "aws", "us-east-1", "000000000000", lookup(service)));

        assertEquals(List.of(callerPrefix + amiName), RequestResources.ofBody("ssm:GetParameter",
                MAPPER.readTree("{\"Name\":\"/" + amiName + "\"}"), "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of(callerPrefix + "aws/reference/secretsmanager/secret"), RequestResources.ofBody(
                "ssm:GetParameter", MAPPER.readTree("{\"Name\":\"/aws/reference/secretsmanager/secret\"}"),
                "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of(callerPrefix + "aws/service-other/x"), RequestResources.ofBody("ssm:GetParameter",
                MAPPER.readTree("{\"Name\":\"/aws/service-other/x\"}"), "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of(callerPrefix + "aws/service/not-in-catalog"), RequestResources.ofBody("ssm:GetParameter",
                MAPPER.readTree("{\"Name\":\"/aws/service/not-in-catalog\"}"),
                "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of(callerPrefix + "aws"), RequestResources.ofBody("ssm:GetParametersByPath",
                MAPPER.readTree("{\"Path\":\"/aws\"}"), "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of(callerPrefix + "aws/service-other"), RequestResources.ofBody("ssm:GetParametersByPath",
                MAPPER.readTree("{\"Path\":\"/aws/service-other\"}"), "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of(callerPrefix), RequestResources.ofBody("ssm:GetParametersByPath",
                MAPPER.readTree("{\"Path\":\"/\"}"), "aws", "us-east-1", "000000000000", lookup(service)));

        assertEquals(List.of(publicArn, callerPrefix + "app/private"), RequestResources.ofBody("ssm:GetParameters",
                MAPPER.readTree("{\"Names\":[\"" + amiName + "\",\"/app/private\"]}"),
                "aws", "us-east-1", "000000000000", lookup(service)));

        String retainedName = "/aws/service/retained-x";
        parameters.put("us-east-1::" + retainedName, new Parameter(retainedName, "v2", "String"));
        assertEquals(List.of(callerPrefix + "aws/service/retained-x"), RequestResources.ofBody("ssm:GetParameter",
                MAPPER.readTree("{\"Name\":\"" + retainedName + "\"}"), "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of(callerPrefix + "aws/service/retained-x"), RequestResources.ofBody("ssm:GetParameter",
                MAPPER.readTree("{\"Name\":\"" + retainedName + ":1\"}"),
                "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of(callerPrefix + "aws/service"), RequestResources.ofBody("ssm:GetParametersByPath",
                MAPPER.readTree("{\"Path\":\"/aws/service\"}"), "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of(publicPrefix + "aws/service/ami-amazon-linux-latest"), RequestResources.ofBody(
                "ssm:GetParametersByPath", MAPPER.readTree("{\"Path\":\"/aws/service/ami-amazon-linux-latest\"}"),
                "aws", "us-east-1", "000000000000", lookup(service)));
        assertEquals(List.of(publicArn), RequestResources.ofBody("ssm:GetParameter",
                MAPPER.readTree("{\"Name\":\"" + amiName + "\"}"), "aws", "us-east-1", "000000000000", lookup(service)));
    }

    @Test
    void describeDocumentPermissionEmptyByDefault() {
        ssmService.createDocument("MyDoc", "{}", "Command", "us-east-1");
        List<String> accountIds = ssmService.describeDocumentPermission("MyDoc", "us-east-1");
        assertTrue(accountIds.isEmpty());
    }

    @Test
    void describeDocumentPermissionUnknownDocumentThrowsInvalidDocument() {
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.describeDocumentPermission("NoSuchDoc", "us-east-1"));
        assertEquals("InvalidDocument", ex.getErrorCode());
    }

    @Test
    void modifyDocumentPermissionUnknownDocumentThrowsInvalidDocument() {
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.modifyDocumentPermission("NoSuchDoc",
                        List.of("111111111111"), List.of(), "us-east-1"));
        assertEquals("InvalidDocument", ex.getErrorCode());
    }

    @Test
    void modifyDocumentPermissionAddsAndRemovesAccounts() {
        String region = "us-east-1";
        ssmService.createDocument("ShareDoc", "{}", "Command", region);
        ssmService.modifyDocumentPermission("ShareDoc",
                List.of("111111111111", "222222222222"), List.of(), region);
        assertEquals(List.of("111111111111", "222222222222"),
                ssmService.describeDocumentPermission("ShareDoc", region));

        ssmService.modifyDocumentPermission("ShareDoc",
                List.of(), List.of("111111111111"), region);
        assertEquals(List.of("222222222222"),
                ssmService.describeDocumentPermission("ShareDoc", region));
    }

    @Test
    void modifyDocumentPermissionIsIdempotentAndRegionScoped() {
        String region = "us-east-1";
        ssmService.createDocument("Doc", "{}", "Command", region);
        ssmService.modifyDocumentPermission("Doc", List.of("333333333333"), List.of(), region);
        ssmService.modifyDocumentPermission("Doc", List.of("333333333333"), List.of(), region);
        assertEquals(List.of("333333333333"), ssmService.describeDocumentPermission("Doc", region));
        // The document itself is region-scoped, so the other region has no document to describe.
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.describeDocumentPermission("Doc", "eu-west-1"));
        assertEquals("InvalidDocument", ex.getErrorCode());
    }

    @Test
    void putAndGetParameter() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/db/host", "localhost", "String", null, false, region);
        Parameter param = ssmService.getParameter("/app/db/host", region);

        assertEquals("/app/db/host", param.getName());
        assertEquals("localhost", param.getValue());
        assertEquals("String", param.getType());
        assertEquals(1, param.getVersion());
        assertNotNull(param.getLastModifiedDate());
    }

    @Test
    void putParameterCountsTheValueLimitInCharacters() {
        String region = "eu-west-1";
        ssmService.putParameter("/limit/ok", "\u00e9" + "a".repeat(4095), "String", null, false, region);
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.putParameter("/limit/over", "\u00e9" + "a".repeat(4096), "String", null, false, region));
        assertEquals("ValidationException", ex.getErrorCode());
    }

    /** A parameter policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
    @Test
    void aParameterPolicyKeepsItsPrincipalsByUniqueId(@TempDir Path dir) {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        ssmService.useIamService(fixture.iam());
        String region = KeptPrincipalFixture.REGION;
        ssmService.putParameter("/kept/shared", "value", "String", null, false, null, null, null, "Advanced", null,
                region);
        String arn = ssmService.getParameter("/kept/shared", region).getArn();
        String policy = KeptPrincipalFixture.policy("ssm:GetParameter", arn);
        ssmService.putResourcePolicy(arn, policy, null, null, region);
        assertEquals(policy, ssmService.getResourcePolicies(arn, region).getFirst().policy());

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, ssmService.getResourcePolicies(arn, region).getFirst().policy());
        assertEquals(Optional.of(kept), ssmService.storedParameterPolicy(arn));
    }

    @Test
    void putParameterWithoutTierTakesTheDefaultTierSetting() {
        String region = "eu-west-1";
        ssmService.updateServiceSetting("/ssm/parameter-store/default-parameter-tier", "Advanced", region);
        ssmService.putParameter("/limit/default-adv", "a".repeat(5000), "String", null, false, region);
        assertEquals("Advanced", ssmService.getParameter("/limit/default-adv", region).getTier());
    }

    @Test
    void putParameterWithoutTierKeepsTheAdvancedLimitOfTheDefaultTierSetting() {
        String region = "eu-west-1";
        ssmService.updateServiceSetting("/ssm/parameter-store/default-parameter-tier", "Advanced", region);
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.putParameter("/limit/default-adv-over", "a".repeat(8193), "String", null, false, region));
        assertEquals("The specified parameter value is too large. Advanced-tier parameters support a maximum"
                + " parameter value of 8192 characters.", ex.getMessage());
    }

    @Test
    void putParameterWithoutTierIsStandardOnceTheDefaultTierSettingIsReset() {
        String region = "eu-west-1";
        ssmService.updateServiceSetting("/ssm/parameter-store/default-parameter-tier", "Advanced", region);
        ssmService.resetServiceSetting("/ssm/parameter-store/default-parameter-tier", region);
        assertThrows(AwsException.class, () ->
                ssmService.putParameter("/limit/default-std", "a".repeat(5000), "String", null, false, region));
    }

    @Test
    void overwriteWithoutTierUpgradesAStandardParameterWhenTheDefaultIsIntelligentTiering() {
        String region = "eu-west-1";
        ssmService.putParameter("/limit/it-up", "v", "String", null, false, region);
        ssmService.updateServiceSetting("/ssm/parameter-store/default-parameter-tier", "Intelligent-Tiering", region);
        ssmService.putParameter("/limit/it-up", "a".repeat(5000), "String", null, true, region);
        assertEquals("Advanced", ssmService.getParameter("/limit/it-up", region).getTier());
    }

    @Test
    void overwriteWithoutTierStaysStandardWhenTheDefaultIsIntelligentTieringAndTheValueFits() {
        String region = "eu-west-1";
        ssmService.putParameter("/limit/it-small", "v", "String", null, false, region);
        ssmService.updateServiceSetting("/ssm/parameter-store/default-parameter-tier", "Intelligent-Tiering", region);
        ssmService.putParameter("/limit/it-small", "w", "String", null, true, region);
        assertEquals("Standard", ssmService.getParameter("/limit/it-small", region).getTier());
    }

    @ParameterizedTest
    @CsvSource({"text, v, Standard", "url, https://example.com, Advanced", "json, {}, Advanced",
            "jsonc, {}, Advanced"})
    void intelligentTieringPicksAdvancedForADataTypeThatNeedsIt(String dataType, String value, String expected) {
        String region = "eu-west-1";
        ssmService.putParameter("/tier/new", value, "String", null, false, null, null, null, "Intelligent-Tiering",
                null, dataType, null, region);
        assertEquals(expected, ssmService.getParameter("/tier/new", region).getTier());

        // Changing the data type of a Standard parameter upgrades it in the same way.
        ssmService.putParameter("/tier/changed", "v", "String", null, false, region);
        ssmService.putParameter("/tier/changed", value, "String", null, true, null, null, null,
                "Intelligent-Tiering", null, dataType, null, region);
        assertEquals(expected, ssmService.getParameter("/tier/changed", region).getTier());
    }

    @Test
    void overwriteWithoutTierKeepsAnAdvancedParameterWhenTheDefaultIsStandard() {
        String region = "eu-west-1";
        ssmService.putParameter("/limit/adv-keep", "v", "String", null, false, null, null, null, "Advanced", null, region);
        ssmService.putParameter("/limit/adv-keep", "a".repeat(5000), "String", null, true, region);
        assertEquals("Advanced", ssmService.getParameter("/limit/adv-keep", region).getTier());
    }

    @Test
    void putParameterOverwriteKeepsTheAdvancedLimit() {
        String region = "eu-west-1";
        ssmService.putParameter("/limit/adv", "v", "String", null, false, null, null, null, "Advanced", null, region);
        ssmService.putParameter("/limit/adv", "a".repeat(8192), "String", null, true, region);
        assertThrows(AwsException.class, () ->
                ssmService.putParameter("/limit/adv", "a".repeat(8193), "String", null, true, region));
        assertEquals(2, ssmService.getParameter("/limit/adv", region).getVersion());
    }

    @Test
    void putParameterOverwrite() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);
        ssmService.putParameter("/app/key", "v2", "String", null, true, region);
        Parameter param = ssmService.getParameter("/app/key", region);

        assertEquals("v2", param.getValue());
        assertEquals(2, param.getVersion());
    }

    @Test
    void putParameterWithoutOverwriteThrows() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);
        assertThrows(AwsException.class, () ->
                ssmService.putParameter("/app/key", "v2", "String", null, false, region));
    }

    @Test
    void putParameterOverwriteWithoutATypeKeepsTheStoredType() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/hosts", "a,b", "StringList", null, false, region);
        ssmService.putParameter("/app/hosts", "a,b,c", null, null, true, region);
        Parameter param = ssmService.getParameter("/app/hosts", region);

        assertEquals("StringList", param.getType());
        assertEquals("a,b,c", param.getValue());
        assertEquals(2, param.getVersion());
    }

    @Test
    void putParameterOverwriteWithATypeReplacesTheStoredType() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/hosts", "a,b", "StringList", null, false, region);
        ssmService.putParameter("/app/hosts", "a", "String", null, true, region);

        assertEquals("String", ssmService.getParameter("/app/hosts", region).getType());
    }

    @Test
    void putParameterCreateWithoutATypeStoresAString() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/new", "v1", null, null, false, region);

        assertEquals("String", ssmService.getParameter("/app/new", region).getType());
    }

    @Test
    void getParameterNotFound() {
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.getParameter("/nonexistent", "eu-west-1"));
        assertEquals("ParameterNotFound", ex.getErrorCode());
    }

    @Test
    void addTagsToResource_keyOutsideTheAwsPattern_isRejectedBeforeTheLookup() {
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.addTagsToResource("/no/such/param", Map.of("a,b", "x"), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertEquals("1 validation error detected: Value at 'tags.1.member.key' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: ^([\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*)$",
                ex.getMessage());
    }

    @Test
    void addTagsToResource_namesTheOffendingKeyByItsPosition() {
        String region = "eu-west-1";
        ssmService.putParameter("/tags/position", "v", "String", null, false, region);
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("ok", "1");
        tags.put("a,b", "x");

        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.addTagsToResource("/tags/position", tags, region));
        assertTrue(ex.getMessage().contains("'tags.2.member.key'"), ex.getMessage());
        assertTrue(ssmService.listTagsForResource("/tags/position", region).isEmpty());
    }

    @Test
    void addTagsToResource_validKeyIsApplied() {
        String region = "eu-west-1";
        ssmService.putParameter("/tags/valid", "v", "String", null, false, region);

        ssmService.addTagsToResource("/tags/valid", Map.of("team:name/x=y+z-@_. 1", "v"), region);

        assertEquals(Map.of("team:name/x=y+z-@_. 1", "v"), ssmService.listTagsForResource("/tags/valid", region));
    }

    @Test
    void addTagsToResource_emptyKeyIsRejected() {
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.addTagsToResource("/no/such/param", Map.of("", "x"), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("1 validation error detected: Value at 'tags.1.member.key' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1", ex.getMessage());
    }

    @Test
    void addTagsToResource_keyLongerThan128IsRejected() {
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.addTagsToResource("/no/such/param", Map.of("k".repeat(129), "x"), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("1 validation error detected: Value at 'tags.1.member.key' failed to satisfy constraint: "
                + "Member must have length less than or equal to 128", ex.getMessage());
    }

    @Test
    void addTagsToResource_keyLengthCountsCodePoints() {
        String region = "eu-west-1";
        ssmService.putParameter("/tags/code-points", "v", "String", null, false, region);
        String letter = new String(Character.toChars(0x20000));

        ssmService.addTagsToResource("/tags/code-points", Map.of(letter.repeat(128), "x"), region);
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.addTagsToResource("/tags/code-points", Map.of(letter.repeat(129), "x"), region));

        assertEquals(Map.of(letter.repeat(128), "x"), ssmService.listTagsForResource("/tags/code-points", region));
        assertEquals("1 validation error detected: Value at 'tags.1.member.key' failed to satisfy constraint: "
                + "Member must have length less than or equal to 128", ex.getMessage());
    }

    @Test
    void restoreParameter_overwritesANameThatPutParameterRejectsUnderThatExactName() {
        String legacy = " /legacy name ";
        assertThrows(AwsException.class,
                () -> ssmService.putParameter(legacy, "v", "String", null, true, "us-east-1"));

        ssmService.restoreParameter(legacy, "v1", "String", null, null, null, null, null, "us-east-1");
        long version = ssmService.restoreParameter(legacy, "v2", "String", "restored", null, null, null, null,
                "us-east-1");

        assertEquals(2L, version);
        Parameter restored = ssmService.getParameter(legacy, "us-east-1");
        assertEquals(legacy, restored.getName());
        assertEquals("v2", restored.getValue());
        assertEquals("restored", restored.getDescription());
        assertThrows(AwsException.class, () -> ssmService.getParameter("/legacy name", "us-east-1"));
    }

    @Test
    void restoreParameter_reinstatesAValueOverTheTierLimitStoredBeforeItWasEnforced() {
        String oversized = "a".repeat(4097);
        ssmService.restoreParameter("/legacy/big", "short", "String", null, null, null, null, null,
                "us-east-1");
        long version = ssmService.restoreParameter("/legacy/big", oversized, "String", null, null, null, null, null,
                "us-east-1");

        assertEquals(2L, version);
        assertEquals(oversized, ssmService.getParameter("/legacy/big", "us-east-1").getValue());
    }

    @Test
    void putParameter_invalidTagKeyIsRejectedAndTheParameterIsNotCreated() {
        String region = "eu-west-1";
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.putParameter("/tags/rejected", "v", "String", null, false,
                        Map.of("a,b", "x"), region));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("1 validation error detected: Value at 'tags.1.member.key' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: ^([\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*)$",
                ex.getMessage());
        AwsException missing = assertThrows(AwsException.class, () ->
                ssmService.getParameter("/tags/rejected", region));
        assertEquals("ParameterNotFound", missing.getErrorCode());
    }

    @Test
    void getParameters() {
        String region = "eu-west-1";
        ssmService.putParameter("/a", "1", "String", null, false, region);
        ssmService.putParameter("/b", "2", "String", null, false, region);
        ssmService.putParameter("/c", "3", "String", null, false, region);

        List<Parameter> params = ssmService.getParameters(List.of("/a", "/c", "/missing"), false, region);
        assertEquals(2, params.size());
    }

    @Test
    void getParametersByPathRecursive() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/db/host", "localhost", "String", null, false, region);
        ssmService.putParameter("/app/db/port", "5432", "String", null, false, region);
        ssmService.putParameter("/app/db/nested/deep", "value", "String", null, false, region);
        ssmService.putParameter("/app/cache/host", "redis", "String", null, false, region);

        List<Parameter> results = ssmService.getParametersByPath("/app/db", true, region);
        assertEquals(3, results.size());
    }

    @Test
    void getParametersByPathNonRecursive() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/db/host", "localhost", "String", null, false, region);
        ssmService.putParameter("/app/db/port", "5432", "String", null, false, region);
        ssmService.putParameter("/app/db/nested/deep", "value", "String", null, false, region);

        List<Parameter> results = ssmService.getParametersByPath("/app/db", false, region);
        assertEquals(2, results.size());
    }

    @Test
    void deleteParameter() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "value", "String", null, false, region);
        ssmService.deleteParameter("/app/key", region);
        assertThrows(AwsException.class, () -> ssmService.getParameter("/app/key", region));
    }

    @Test
    void deleteParameterNotFoundThrows() {
        assertThrows(AwsException.class, () -> ssmService.deleteParameter("/missing", "eu-west-1"));
    }

    @Test
    void deleteParameters() {
        String region = "eu-west-1";
        ssmService.putParameter("/a", "1", "String", null, false, region);
        ssmService.putParameter("/b", "2", "String", null, false, region);

        List<String> deleted = ssmService.deleteParameters(List.of("/a", "/missing"), region);
        assertEquals(1, deleted.size());
        assertEquals("/a", deleted.getFirst());
    }

    @Test
    void getParameterHistory() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);
        ssmService.putParameter("/app/key", "v2", "String", null, true, region);
        ssmService.putParameter("/app/key", "v3", "String", null, true, region);

        List<ParameterHistory> history = ssmService.getParameterHistory("/app/key", region);
        assertEquals(3, history.size());
        assertEquals("v1", history.get(0).getValue());
        assertEquals("v3", history.get(2).getValue());
    }

    @Test
    void getParameterByVersionSelectorReturnsThatVersion() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "SecureString", null, false, region);
        ssmService.putParameter("/app/key", "v2", "SecureString", null, true, region);

        Parameter first = ssmService.getParameter("/app/key:1", region);
        assertEquals("/app/key", first.getName());
        assertEquals("v1", first.getValue());
        assertEquals(1, first.getVersion());
        assertEquals(":1", first.getSelector());
        assertEquals("v2", ssmService.getParameter("/app/key:2", region).getValue());
        assertEquals("v2", ssmService.getParameter("/app/key", region).getValue());
    }

    @Test
    void getParameterByLabelSelectorReturnsLabeledVersion() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);
        ssmService.putParameter("/app/key", "v2", "String", null, true, region);
        ssmService.labelParameterVersion("/app/key", 1, List.of("previous"), region);

        Parameter labeled = ssmService.getParameter("/app/key:previous", region);
        assertEquals("v1", labeled.getValue());
        assertEquals(":previous", labeled.getSelector());
    }

    @Test
    void labelParameterVersionRejectsNumericAndReservedLabels() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);

        SsmService.LabelParameterVersionResult result = ssmService.labelParameterVersion(
                "/app/key", 1L, List.of("2", "aws:label", "ssm.label", "valid-label", "valid.label_1"), region);

        assertEquals(1, result.parameterVersion());
        assertEquals(List.of("2", "aws:label", "ssm.label"), result.invalidLabels());

        Parameter labeled = ssmService.getParameter("/app/key:valid-label", region);
        assertEquals("v1", labeled.getValue());
        assertEquals(":valid-label", labeled.getSelector());

        // Numeric label was rejected, so :2 asks for version 2 which does not exist
        AwsException ex = assertThrows(AwsException.class,
                () -> ssmService.getParameter("/app/key:2", region));
        assertEquals("ParameterVersionNotFound", ex.getErrorCode());
    }

    @Test
    void labelParameterVersionEmptyLabelsThrowsValidationException() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);

        AwsException ex = assertThrows(AwsException.class,
                () -> ssmService.labelParameterVersion("/app/key", 1L, List.of(), region));
        assertEquals("ValidationException", ex.getErrorCode());
    }

    @Test
    void labelParameterVersionMoreThan10LabelsThrowsValidationException() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);

        List<String> elevenLabels = List.of(
                "l1", "l2", "l3", "l4", "l5", "l6", "l7", "l8", "l9", "l10", "l11");
        AwsException ex = assertThrows(AwsException.class,
                () -> ssmService.labelParameterVersion("/app/key", 1L, elevenLabels, region));
        assertEquals("ValidationException", ex.getErrorCode());
    }

    @Test
    void labelParameterVersionEmptyLabelStringThrowsValidationException() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);

        AwsException ex = assertThrows(AwsException.class,
                () -> ssmService.labelParameterVersion("/app/key", 1L, List.of(""), region));
        assertEquals("ValidationException", ex.getErrorCode());
    }

    @Test
    void labelParameterVersionLabelOver100CharsThrowsValidationException() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);

        String tooLong = "a".repeat(101);
        AwsException ex = assertThrows(AwsException.class,
                () -> ssmService.labelParameterVersion("/app/key", 1L, List.of(tooLong), region));
        assertEquals("ValidationException", ex.getErrorCode());
    }

    @Test
    void labelParameterVersionMovesLabelBetweenVersions() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);
        ssmService.putParameter("/app/key", "v2", "String", null, true, region);

        ssmService.labelParameterVersion("/app/key", 1L, List.of("prod"), region);
        assertEquals("v1", ssmService.getParameter("/app/key:prod", region).getValue());

        ssmService.labelParameterVersion("/app/key", 2L, List.of("prod"), region);
        assertEquals("v2", ssmService.getParameter("/app/key:prod", region).getValue());
    }

    @Test
    void labelParameterVersionEnforcesMaxLabelsPerVersion() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);

        List<String> tenLabels = List.of("l1", "l2", "l3", "l4", "l5", "l6", "l7", "l8", "l9", "l10");
        SsmService.LabelParameterVersionResult result = ssmService.labelParameterVersion(
                "/app/key", 1L, tenLabels, region);
        assertEquals(0, result.invalidLabels().size());

        AwsException ex = assertThrows(AwsException.class,
                () -> ssmService.labelParameterVersion("/app/key", 1L, List.of("l11"), region));
        assertEquals("ParameterVersionLabelLimitExceeded", ex.getErrorCode());
    }

    @Test
    void labelParameterVersionDefaultsToLatestVersionWhenVersionOmitted() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);
        ssmService.putParameter("/app/key", "v2", "String", null, true, region);

        SsmService.LabelParameterVersionResult result = ssmService.labelParameterVersion(
                "/app/key", null, List.of("latest-label"), region);
        assertEquals(2, result.parameterVersion());
        assertEquals("v2", ssmService.getParameter("/app/key:latest-label", region).getValue());
    }

    @Test
    void labelParameterVersionWithExplicitZeroVersionThrowsParameterVersionNotFound() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);

        AwsException zero = assertThrows(AwsException.class,
                () -> ssmService.labelParameterVersion("/app/key", 0L, List.of("prod"), region));
        assertEquals("ParameterVersionNotFound", zero.getErrorCode());

        AwsException negative = assertThrows(AwsException.class,
                () -> ssmService.labelParameterVersion("/app/key", -1L, List.of("prod"), region));
        assertEquals("ParameterVersionNotFound", negative.getErrorCode());
    }

    @Test
    void labelParameterVersionDoesNotMutateStoredHistoryObjectsInPlace() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);
        ssmService.putParameter("/app/key", "v2", "String", null, true, region);
        ssmService.labelParameterVersion("/app/key", 1L, List.of("prod"), region);

        List<ParameterHistory> before = ssmService.getParameterHistory("/app/key", region);
        ParameterHistory v1Before = before.stream().filter(h -> h.getVersion() == 1).findFirst().orElseThrow();
        assertTrue(v1Before.getLabels().contains("prod"));

        // Move to version 2
        ssmService.labelParameterVersion("/app/key", 2L, List.of("prod"), region);

        // Previous history instance should not be mutated in-place
        assertTrue(v1Before.getLabels().contains("prod"));

        List<ParameterHistory> after = ssmService.getParameterHistory("/app/key", region);
        ParameterHistory v1After = after.stream().filter(h -> h.getVersion() == 1).findFirst().orElseThrow();
        ParameterHistory v2After = after.stream().filter(h -> h.getVersion() == 2).findFirst().orElseThrow();
        assertFalse(v1After.getLabels().contains("prod"));
        assertTrue(v2After.getLabels().contains("prod"));
    }

    @Test
    void concurrentLabelUpdatesDoNotLoseLabels() throws Exception {
        String region = "eu-west-1";
        ssmService.putParameter("/app/concurrent", "v1", "String", null, false, region);
        ssmService.putParameter("/app/concurrent", "v2", "String", null, true, region);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch latch = new CountDownLatch(1);

        Future<?> f1 = executor.submit(() -> {
            try {
                latch.await();
                ssmService.labelParameterVersion("/app/concurrent", 1L, List.of("label-v1"), region);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        Future<?> f2 = executor.submit(() -> {
            try {
                latch.await();
                ssmService.labelParameterVersion("/app/concurrent", 2L, List.of("label-v2"), region);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        latch.countDown();
        f1.get();
        f2.get();
        executor.shutdown();

        Parameter p1 = ssmService.getParameter("/app/concurrent:label-v1", region);
        Parameter p2 = ssmService.getParameter("/app/concurrent:label-v2", region);
        assertEquals("v1", p1.getValue());
        assertEquals("v2", p2.getValue());
    }

    @Test
    void unlabelParameterVersionRemovesLabelsAndReportsMissingOnes() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);
        ssmService.labelParameterVersion("/app/key", 1L, List.of("prod", "stable"), region);

        SsmService.UnlabelParameterVersionResult result = ssmService.unlabelParameterVersion(
                "/app/key", 1L, List.of("prod", "never-attached", "prod"), region);

        assertEquals(List.of("prod"), result.removedLabels());
        assertEquals(List.of("never-attached"), result.invalidLabels());
        ParameterHistory v1 = ssmService.getParameterHistory("/app/key", region).get(0);
        assertEquals(List.of("stable"), v1.getLabels());
        AwsException ex = assertThrows(AwsException.class,
                () -> ssmService.getParameter("/app/key:prod", region));
        assertEquals("ParameterVersionNotFound", ex.getErrorCode());
        assertEquals("v1", ssmService.getParameter("/app/key:stable", region).getValue());
    }

    @Test
    void unlabelParameterVersionLeavesLabelOnAnotherVersionInPlace() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);
        ssmService.putParameter("/app/key", "v2", "String", null, true, region);
        ssmService.labelParameterVersion("/app/key", 2L, List.of("prod"), region);

        SsmService.UnlabelParameterVersionResult result = ssmService.unlabelParameterVersion(
                "/app/key", 1L, List.of("prod"), region);

        assertEquals(List.of(), result.removedLabels());
        assertEquals(List.of("prod"), result.invalidLabels());
        assertEquals("v2", ssmService.getParameter("/app/key:prod", region).getValue());
    }

    @Test
    void unlabelParameterVersionMissingParameterThrowsParameterNotFound() {
        AwsException ex = assertThrows(AwsException.class,
                () -> ssmService.unlabelParameterVersion("/app/missing", 1L, List.of("prod"), "eu-west-1"));
        assertEquals("ParameterNotFound", ex.getErrorCode());
    }

    @Test
    void unlabelParameterVersionUnknownVersionThrowsParameterVersionNotFound() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);

        AwsException unknown = assertThrows(AwsException.class,
                () -> ssmService.unlabelParameterVersion("/app/key", 2L, List.of("prod"), region));
        assertEquals("ParameterVersionNotFound", unknown.getErrorCode());
        assertEquals("Systems Manager could not find version 2 of /app/key. Verify the version and try again.",
                unknown.getMessage());
        AwsException zero = assertThrows(AwsException.class,
                () -> ssmService.unlabelParameterVersion("/app/key", 0L, List.of("prod"), region));
        assertEquals("ParameterVersionNotFound", zero.getErrorCode());
    }

    @Test
    void unlabelParameterVersionRejectsEmptyOrOversizedLabelLists() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);

        AwsException empty = assertThrows(AwsException.class,
                () -> ssmService.unlabelParameterVersion("/app/key", 1L, List.of(), region));
        assertEquals("ValidationException", empty.getErrorCode());
        List<String> elevenLabels = List.of(
                "l1", "l2", "l3", "l4", "l5", "l6", "l7", "l8", "l9", "l10", "l11");
        AwsException tooMany = assertThrows(AwsException.class,
                () -> ssmService.unlabelParameterVersion("/app/key", 1L, elevenLabels, region));
        assertEquals("ValidationException", tooMany.getErrorCode());
    }

    @Test
    void deletesWaitForTheMonitorThatLabelUpdatesHold() throws Exception {
        String region = "eu-west-1";
        ssmService.putParameter("/app/one", "v1", "String", null, false, region);
        ssmService.putParameter("/app/two", "v1", "String", null, false, region);
        List<Thread> deleters = List.of(
                new Thread(() -> ssmService.deleteParameter("/app/one", region)),
                new Thread(() -> ssmService.deleteParameters(List.of("/app/two"), region)));

        // Holding the monitor stands in for a label or unlabel call between its lookup and its history write.
        synchronized (ssmService) {
            for (Thread deleter : deleters) {
                deleter.start();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (deleter.getState() != Thread.State.BLOCKED) {
                    assertTrue(System.nanoTime() < deadline, "delete did not wait for the service monitor");
                    Thread.onSpinWait();
                }
            }
            assertEquals("v1", ssmService.getParameter("/app/one", region).getValue());
            assertEquals("v1", ssmService.getParameter("/app/two", region).getValue());
        }
        for (Thread deleter : deleters) {
            deleter.join(TimeUnit.SECONDS.toMillis(5));
        }

        assertThrows(AwsException.class, () -> ssmService.getParameter("/app/one", region));
        assertThrows(AwsException.class, () -> ssmService.getParameter("/app/two", region));
    }

    @Test
    void unlabelParameterVersionReturnsRemovedLabelsInStoredOrder() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);
        ssmService.labelParameterVersion("/app/key", 1L, List.of("mike", "zulu", "alpha"), region);

        SsmService.UnlabelParameterVersionResult result = ssmService.unlabelParameterVersion(
                "/app/key", 1L, List.of("alpha", "yankee", "mike", "charlie"), region);

        assertEquals(List.of("mike", "alpha"), result.removedLabels());
        assertEquals(List.of("yankee", "charlie"), result.invalidLabels());
    }

    @Test
    void unlabelParameterVersionIgnoresSurroundingWhitespaceButEchoesTheNameAsSent() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);
        ssmService.labelParameterVersion("/app/key", 1L, List.of("prod"), region);

        SsmService.UnlabelParameterVersionResult result = ssmService.unlabelParameterVersion(
                " \t/app/key  ", 1L, List.of("prod"), region);
        assertEquals(List.of("prod"), result.removedLabels());

        AwsException missing = assertThrows(AwsException.class,
                () -> ssmService.unlabelParameterVersion("  /app/nope ", 1L, List.of("prod"), region));
        assertEquals("Parameter   /app/nope  not found.", missing.getMessage());
        AwsException version = assertThrows(AwsException.class,
                () -> ssmService.unlabelParameterVersion(" /app/key ", 9L, List.of("prod"), region));
        assertEquals("Systems Manager could not find version 9 of  /app/key . Verify the version and try again.",
                version.getMessage());
    }

    @Test
    void unlabelParameterVersionRejectsAnArnBeforeLookingItUp() {
        AwsException ex = assertThrows(AwsException.class,
                () -> ssmService.unlabelParameterVersion("arn:aws:ssm:us-east-1:123456789012:parameter/nope",
                        9L, List.of("prod"), "us-east-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("Parameter ARN is not supported for this operation.", ex.getMessage());
    }

    @Test
    void unlabelParameterVersionRejectsMalformedAndSsmPrefixedNames() {
        String expected = "Parameter name: can't be prefixed with \"ssm\" (case-insensitive). If formed as a path, "
                + "it can consist of sub-paths divided by slash symbol; each sub-path can be formed as a mix of "
                + "letters, numbers and the following 3 symbols .-_";
        for (String name : List.of("ssm-foo", "/ssm", "/SSM/x", "/a#b", "/a//b", "/a/b/", "a/b", "/a b", "   ",
                "/aws/a#b")) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> ssmService.unlabelParameterVersion(name, 1L, List.of("prod"), "us-east-1"), name);
            assertEquals("ValidationException", ex.getErrorCode(), name);
            assertEquals(expected, ex.getMessage(), name);
        }
        for (String name : List.of("/a:b/c", "plain-name", "/x/ssm-y", "/x/aws")) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> ssmService.unlabelParameterVersion(name, 1L, List.of("prod"), "us-east-1"), name);
            assertEquals("ParameterNotFound", ex.getErrorCode(), name);
        }
    }

    @Test
    void unlabelParameterVersionDeniesReservedAwsNames() {
        AwsException path = assertThrows(AwsException.class,
                () -> ssmService.unlabelParameterVersion("/AWS/foo", 1L, List.of("prod"), "us-east-1"));
        assertEquals("AccessDeniedException", path.getErrorCode());
        assertEquals("No access to reserved parameter name: AWS/foo.", path.getMessage());
        AwsException bare = assertThrows(AwsException.class,
                () -> ssmService.unlabelParameterVersion("awsfoo", 1L, List.of("prod"), "us-east-1"));
        assertEquals("No access to reserved parameter name: awsfoo.", bare.getMessage());
    }

    @Test
    void labelListViolationWordsEachConstraintAsAws() {
        String prefix = "failed to satisfy constraint: ";
        String member = "Member must satisfy constraint: [Member must have length less than or equal to 100, "
                + "Member must have length greater than or equal to 1]";
        assertEquals("Value null at 'labels' " + prefix + "Member must not be null",
                SsmService.labelListViolation(null));
        assertEquals("Value '[]' at 'labels' " + prefix + "Member must have length greater than or equal to 1",
                SsmService.labelListViolation(List.of()));
        assertEquals("Value '[l1, l2, l3, l4, l5, l6, l7, l8, l9, l10, l11]' at 'labels' " + prefix
                        + "Member must have length less than or equal to 10",
                SsmService.labelListViolation(List.of("l1", "l2", "l3", "l4", "l5", "l6", "l7", "l8", "l9", "l10", "l11")));
        assertEquals("Value '[]' at 'labels' " + prefix + member, SsmService.labelListViolation(List.of("")));
        assertEquals("Value '[prod, ]' at 'labels' " + prefix + member,
                SsmService.labelListViolation(List.of("prod", "")));
        assertNull(SsmService.labelListViolation(List.of("prod")));
    }

    @Test
    void unlabelParameterVersionDoesNotMutateStoredHistoryObjectsInPlace() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);
        ssmService.labelParameterVersion("/app/key", 1L, List.of("prod"), region);
        ParameterHistory before = ssmService.getParameterHistory("/app/key", region).get(0);

        ssmService.unlabelParameterVersion("/app/key", 1L, List.of("prod"), region);

        assertTrue(before.getLabels().contains("prod"));
        ParameterHistory after = ssmService.getParameterHistory("/app/key", region).get(0);
        assertFalse(after.getLabels().contains("prod"));
    }

    @Test
    void getParameterWithUnknownVersionThrowsParameterVersionNotFound() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);

        AwsException version = assertThrows(AwsException.class,
                () -> ssmService.getParameter("/app/key:9", region));
        assertEquals("ParameterVersionNotFound", version.getErrorCode());
        AwsException label = assertThrows(AwsException.class,
                () -> ssmService.getParameter("/app/key:nolabel", region));
        assertEquals("ParameterVersionNotFound", label.getErrorCode());
    }

    @Test
    void getParameterWithSelectorOnMissingParameterThrowsParameterNotFound() {
        AwsException ex = assertThrows(AwsException.class,
                () -> ssmService.getParameter("/missing:1", "eu-west-1"));
        assertEquals("ParameterNotFound", ex.getErrorCode());
    }

    @Test
    void getParametersSkipsUnknownVersionSelector() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/key", "v1", "String", null, false, region);
        ssmService.putParameter("/app/key", "v2", "String", null, true, region);

        List<Parameter> found = ssmService.getParameters(List.of("/app/key:1", "/app/key:9"), false, region);
        assertEquals(1, found.size());
        assertEquals("v1", found.getFirst().getValue());
    }

    @Test
    void parameterHistoryIsTrimmedToMax() {
        String region = "eu-west-1";
        for (int i = 1; i <= 7; i++) {
            ssmService.putParameter("/app/key", "v" + i, "String", null, i == 1 ? false : true, region);
        }

        List<ParameterHistory> history = ssmService.getParameterHistory("/app/key", region);
        assertEquals(5, history.size());
        assertEquals("v3", history.get(0).getValue());
        assertEquals("v7", history.get(4).getValue());
    }

    @Test
    void getDocumentUnknownThrowsInvalidDocument() {
        // The AWS SDK maps this code to its InvalidDocument exception class;
        // LZA's session-manager-settings Lambda branches on it to create the doc.
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.getDocument("SSM-SessionManagerRunShell", "us-east-1"));
        assertEquals("InvalidDocument", ex.getErrorCode());
    }

    @Test
    void createAndGetDocument() {
        String region = "us-east-1";
        String content = "{\"schemaVersion\":\"1.0\",\"inputs\":{\"runAsEnabled\":false}}";
        ssmService.createDocument("SSM-SessionManagerRunShell", content, "Session", region);

        SsmDocument doc = ssmService.getDocument("SSM-SessionManagerRunShell", region);
        assertEquals("SSM-SessionManagerRunShell", doc.getName());
        assertEquals(content, doc.getContent());
        assertEquals("Session", doc.getDocumentType());
        assertEquals(1, doc.getDocumentVersion());
        assertEquals("Active", doc.getStatus());
    }

    @Test
    void createDocumentTwiceThrowsAlreadyExists() {
        String region = "us-east-1";
        ssmService.createDocument("Doc", "{}", "Command", region);
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.createDocument("Doc", "{}", "Command", region));
        assertEquals("DocumentAlreadyExists", ex.getErrorCode());
    }

    @Test
    void updateDocumentBumpsVersion() {
        String region = "us-east-1";
        ssmService.createDocument("Doc", "{\"a\":1}", "Session", region);

        SsmDocument updated = ssmService.updateDocument("Doc", "{\"a\":2}", region);
        assertEquals(2, updated.getDocumentVersion());
        assertEquals("{\"a\":2}", ssmService.getDocument("Doc", region).getContent());
    }

    @Test
    void updateDocumentSameContentThrowsDuplicateDocumentContent() {
        String region = "us-east-1";
        ssmService.createDocument("Doc", "{\"a\":1}", "Session", region);
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.updateDocument("Doc", "{\"a\":1}", region));
        assertEquals("DuplicateDocumentContent", ex.getErrorCode());
    }

    @Test
    void updateDocumentUnknownThrowsInvalidDocument() {
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.updateDocument("Missing", "{}", "us-east-1"));
        assertEquals("InvalidDocument", ex.getErrorCode());
    }

    @Test
    void documentsAreRegionScoped() {
        ssmService.createDocument("Doc", "{}", "Session", "us-east-1");
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.getDocument("Doc", "eu-west-1"));
        assertEquals("InvalidDocument", ex.getErrorCode());
    }

    // ── Service settings (LZA ssm-block-public-document-sharing) ──

    private static final String PUBLIC_SHARING = "/ssm/documents/console/public-sharing-permission";
    private static final String HIGH_THROUGHPUT = "/ssm/parameter-store/high-throughput-enabled";

    @Test
    void getServiceSettingReturnsDefaultWhenNeverCustomized() {
        ServiceSetting setting = ssmService.getServiceSetting(PUBLIC_SHARING, "us-east-1");

        assertEquals(PUBLIC_SHARING, setting.getSettingId());
        assertEquals("Enable", setting.getSettingValue());
        assertEquals("Default", setting.getStatus());
        AwsArnUtils.Arn arn = AwsArnUtils.parse(setting.getArn());
        assertEquals("ssm", arn.service());
        assertEquals("us-east-1", arn.region());
        assertEquals("000000000000", arn.accountId());
        assertEquals("servicesetting" + PUBLIC_SHARING, arn.resource());
        assertNotNull(setting.getLastModifiedDate());
        assertNotNull(setting.getLastModifiedUser());
    }

    @Test
    void updateServiceSettingCustomizesValueAndStatus() {
        ssmService.updateServiceSetting(PUBLIC_SHARING, "Disable", "us-east-1");
        ServiceSetting setting = ssmService.getServiceSetting(PUBLIC_SHARING, "us-east-1");

        assertEquals("Disable", setting.getSettingValue());
        assertEquals("Customized", setting.getStatus());
        assertNotNull(setting.getLastModifiedDate());
    }

    @Test
    void resetServiceSettingRestoresDefault() {
        ssmService.updateServiceSetting(PUBLIC_SHARING, "Disable", "us-east-1");
        ServiceSetting reset = ssmService.resetServiceSetting(PUBLIC_SHARING, "us-east-1");
        assertEquals("Enable", reset.getSettingValue());

        ServiceSetting after = ssmService.getServiceSetting(PUBLIC_SHARING, "us-east-1");
        assertEquals("Enable", after.getSettingValue());
        assertEquals("Default", after.getStatus());
    }

    @Test
    void unknownServiceSettingThrows() {
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.getServiceSetting("/ssm/bogus/does-not-exist", "us-east-1"));
        assertEquals("ServiceSettingNotFound", ex.getErrorCode());
    }

    @Test
    void updateUnknownServiceSettingThrows() {
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.updateServiceSetting("/ssm/bogus/does-not-exist", "x", "us-east-1"));
        assertEquals("ServiceSettingNotFound", ex.getErrorCode());
    }

    @Test
    void serviceSettingAcceptsItsArnAsSettingId() {
        String arn = ssmService.getServiceSetting(HIGH_THROUGHPUT, "eu-west-1").getArn();

        ssmService.updateServiceSetting(arn, "true", "eu-west-1");

        ServiceSetting byId = ssmService.getServiceSetting(HIGH_THROUGHPUT, "eu-west-1");
        assertEquals("true", byId.getSettingValue());
        assertEquals("Customized", byId.getStatus());
        ServiceSetting byArn = ssmService.getServiceSetting(arn, "eu-west-1");
        assertEquals(HIGH_THROUGHPUT, byArn.getSettingId());
        assertEquals(arn, byArn.getArn());
        assertEquals("false", ssmService.resetServiceSetting(arn, "eu-west-1").getSettingValue());
    }

    @Test
    void theDefaultHostManagementRoleIsNoneUntilARoleIsNamedByIdOrArn() {
        String setting = "/ssm/managed-instance/default-ec2-instance-management-role";
        ServiceSetting unset = ssmService.getServiceSetting(setting, "us-east-1");
        assertEquals("$None", unset.getSettingValue());
        assertEquals("Default", unset.getStatus());

        String role = "service-role/AWSSystemsManagerDefaultEC2InstanceManagementRole";
        ssmService.updateServiceSetting(unset.getArn(), role, "us-east-1");
        ServiceSetting named = ssmService.getServiceSetting(setting, "us-east-1");
        assertEquals(role, named.getSettingValue());
        assertEquals("Customized", named.getStatus());
        assertEquals("$None", ssmService.resetServiceSetting(setting, "us-east-1").getSettingValue());
    }

    private AwsArnUtils.Arn highThroughputArn() {
        return AwsArnUtils.parse(ssmService.getServiceSetting(HIGH_THROUGHPUT, "eu-west-1").getArn());
    }

    private static String arn(String partition, String service, String region, String account, String resource) {
        return new AwsArnUtils.Arn(partition, service, region, account, resource).toString();
    }

    @Test
    void serviceSettingArnOfAnotherRegionServiceOrAccountIsInvalid() {
        AwsArnUtils.Arn own = highThroughputArn();
        String p = own.partition();
        for (String other : List.of(
                arn(p, "ssm", "us-east-1", own.accountId(), own.resource()),
                arn(p, "ssm", "", own.accountId(), own.resource()),
                arn(p, "ec2", own.region(), own.accountId(), own.resource()),
                arn(p, "ssm", own.region(), "111111111111", own.resource()),
                arn(p, "ssm", own.region(), "", own.resource()),
                arn(p, "ssm", own.region(), "111111111111", "servicesetting/ssm/bogus/does-not-exist"))) {
            AwsException ex = assertThrows(AwsException.class, () ->
                    ssmService.updateServiceSetting(other, "true", "eu-west-1"));
            assertEquals("ValidationException", ex.getErrorCode(), other);
            assertEquals("Invalid settingId : " + other + ".", ex.getMessage());
        }
    }

    @Test
    void serviceSettingArnInAnotherPartitionIsInvalid() {
        AwsArnUtils.Arn own = highThroughputArn();
        String otherPartition = "aws-cn".equals(own.partition()) ? "aws" : "aws-cn";
        String other = arn(otherPartition, "ssm", own.region(), own.accountId(), own.resource());
        AwsException ex = assertThrows(AwsException.class, () -> ssmService.getServiceSetting(other, "eu-west-1"));
        assertEquals("Invalid settingId : " + other + ".", ex.getMessage());
    }

    @Test
    void serviceSettingArnUsesTheDeploymentPartitionForACustomRegion() {
        SsmService china = new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), 5,
                new RegionResolver("cn-north-1", "000000000000", "aws-cn"));
        String region = "polygondwanaland-west-1";

        String settingArn = china.getServiceSetting(HIGH_THROUGHPUT, region).getArn();
        assertEquals("aws-cn", AwsArnUtils.parse(settingArn).partition());

        china.updateServiceSetting(settingArn, "true", region);
        assertEquals("true", china.getServiceSetting(settingArn, region).getSettingValue());
    }

    @Test
    void storedServiceSettingWithACommercialArnReportsTheDeploymentPartition() {
        InMemoryStorage<String, ServiceSetting> settings = new InMemoryStorage<>();
        String region = "polygondwanaland-west-1";
        SsmService commercial = new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), settings, 5,
                new RegionResolver("us-east-1", "000000000000"));
        commercial.updateServiceSetting(HIGH_THROUGHPUT, "true", region);
        Instant modified = commercial.getServiceSetting(HIGH_THROUGHPUT, region).getLastModifiedDate();
        SsmService china = new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), settings, 5,
                new RegionResolver("cn-north-1", "000000000000", "aws-cn"));

        ServiceSetting byId = china.getServiceSetting(HIGH_THROUGHPUT, region);
        assertEquals("aws-cn", AwsArnUtils.parse(byId.getArn()).partition());
        assertEquals("true", byId.getSettingValue());
        assertEquals("Customized", byId.getStatus());
        assertEquals(modified, byId.getLastModifiedDate());

        assertEquals("true", china.getServiceSetting(byId.getArn(), region).getSettingValue());
        assertEquals("false", china.resetServiceSetting(byId.getArn(), region).getSettingValue());
    }

    @Test
    void serviceSettingArnForAnotherResourceIsInvalid() {
        AwsArnUtils.Arn own = highThroughputArn();
        AwsException ex = assertThrows(AwsException.class, () -> ssmService.getServiceSetting(
                arn(own.partition(), "ssm", own.region(), own.accountId(), "parameter" + HIGH_THROUGHPUT),
                "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("Invalid settingId in ARN format. Relative Id must start with \" servicesetting\" . ",
                ex.getMessage());
    }

    @Test
    void serviceSettingResourceIsCheckedBeforeOwnership() {
        AwsArnUtils.Arn own = highThroughputArn();
        AwsException ex = assertThrows(AwsException.class, () -> ssmService.getServiceSetting(
                arn(own.partition(), "ec2", "us-east-1", own.accountId(), "parameter" + HIGH_THROUGHPUT),
                "eu-west-1"));
        assertEquals("Invalid settingId in ARN format. Relative Id must start with \" servicesetting\" . ",
                ex.getMessage());
    }

    @Test
    void serviceSettingArnWithoutSettingPathIsInvalid() {
        AwsArnUtils.Arn own = highThroughputArn();
        AwsException ex = assertThrows(AwsException.class, () -> ssmService.getServiceSetting(
                arn(own.partition(), "ssm", own.region(), own.accountId(), "servicesettingfoo"), "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("The setting id must have fully qualified setting path.", ex.getMessage());
    }

    @Test
    void truncatedServiceSettingArnIsInvalid() {
        String truncated = "arn:" + highThroughputArn().partition() + ":ssm";
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.resetServiceSetting(truncated, "eu-west-1"));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals("Invalid arn: " + truncated, ex.getMessage());
    }

    @Test
    void unknownServiceSettingByArnIsNotFound() {
        String arn = ssmService.getServiceSetting(HIGH_THROUGHPUT, "eu-west-1").getArn()
                .replace(HIGH_THROUGHPUT, "/ssm/bogus/does-not-exist");
        AwsException ex = assertThrows(AwsException.class, () -> ssmService.getServiceSetting(arn, "eu-west-1"));
        assertEquals("ServiceSettingNotFound", ex.getErrorCode());
    }

    @Test
    void serviceSettingsAreRegionScoped() {
        ssmService.updateServiceSetting(PUBLIC_SHARING, "Disable", "us-east-1");

        ServiceSetting other = ssmService.getServiceSetting(PUBLIC_SHARING, "eu-west-1");
        assertEquals("Enable", other.getSettingValue());
        assertEquals("Default", other.getStatus());
    }

    @Test
    void serviceSettingsAreAccountScoped() {
        // LZA assumes a role into each member account and updates the setting
        // there; a shared store must still keep per-account values separate.
        InMemoryStorage<String, ServiceSetting> sharedSettings = new InMemoryStorage<>();
        SsmService accountA = new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                sharedSettings, 5, new RegionResolver("us-east-1", "111111111111"));
        SsmService accountB = new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(),
                sharedSettings, 5, new RegionResolver("us-east-1", "222222222222"));

        accountA.updateServiceSetting(PUBLIC_SHARING, "Disable", "us-east-1");

        assertEquals("Disable", accountA.getServiceSetting(PUBLIC_SHARING, "us-east-1").getSettingValue());
        ServiceSetting b = accountB.getServiceSetting(PUBLIC_SHARING, "us-east-1");
        assertEquals("Enable", b.getSettingValue());
        assertEquals("222222222222", AwsArnUtils.parse(b.getArn()).accountId());
    }

    /**
     * A delete that overlaps a same-name recreate-and-share must not let the delete's
     * trailing permission cleanup wipe out the recreated document's new shares.
     * {@code documentStore.delete} is instrumented to signal once it starts and then
     * block, giving a concurrent createDocument/modifyDocumentPermission call a window
     * to run before deleteDocument reaches documentPermissionStore.delete.
     */
    @Test
    void deleteOverlappingRecreateAndShareDoesNotLoseNewPermission() throws Exception {
        String region = "us-east-1";
        String name = "RaceDoc";

        CountDownLatch deleteStarted = new CountDownLatch(1);
        CountDownLatch releaseDelete = new CountDownLatch(1);
        InMemoryStorage<String, SsmDocument> realDocumentStore = new InMemoryStorage<>();
        StorageBackend<String, SsmDocument> instrumentedDocumentStore =
                new StorageBackend<>() {
                    @Override
                    public void put(String key, SsmDocument value) {
                        realDocumentStore.put(key, value);
                    }

                    @Override
                    public Optional<SsmDocument> get(String key) {
                        return realDocumentStore.get(key);
                    }

                    @Override
                    public void delete(String key) {
                        realDocumentStore.delete(key);
                        deleteStarted.countDown();
                        try {
                            releaseDelete.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }

                    @Override
                    public List<SsmDocument> scan(Predicate<String> keyFilter) {
                        return realDocumentStore.scan(keyFilter);
                    }

                    @Override
                    public Set<String> keys() {
                        return realDocumentStore.keys();
                    }

                    @Override
                    public void flush() {
                        realDocumentStore.flush();
                    }

                    @Override
                    public void load() {
                        realDocumentStore.load();
                    }

                    @Override
                    public void clear() {
                        realDocumentStore.clear();
                    }
                };

        SsmService service = new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), instrumentedDocumentStore,
                new InMemoryStorage<>(), 5, new RegionResolver(region, "000000000000"));
        service.createDocument(name, "{}", "Command", region);
        service.modifyDocumentPermission(name, List.of("111111111111"), List.of(), region);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> deleteFuture = pool.submit(() -> service.deleteDocument(name, region));
            assertTrue(deleteStarted.await(10, TimeUnit.SECONDS),
                    "delete must finish removing the document before this window opens");

            Future<?> recreateFuture = pool.submit(() -> {
                service.createDocument(name, "{}", "Command", region);
                service.modifyDocumentPermission(name, List.of("222222222222"), List.of(), region);
                return null;
            });
            assertThrows(TimeoutException.class, () -> recreateFuture.get(300, TimeUnit.MILLISECONDS),
                    "recreate-and-share must be serialized against the in-flight delete, "
                            + "not interleaved with it");

            releaseDelete.countDown();
            deleteFuture.get(10, TimeUnit.SECONDS);
            recreateFuture.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertEquals(List.of("222222222222"), service.describeDocumentPermission(name, region),
                "the delete's trailing permission cleanup must not remove the recreated "
                        + "document's new share");
    }

    /**
     * Two overwrites of one name must not both read the same current version. The parameter
     * store's put blocks the first overwrite after it has read the version; a second overwrite
     * must wait for it rather than compute the same next version.
     */
    @Test
    void concurrentOverwritesAreSerializedAndKeepEveryVersion() throws Exception {
        String region = "us-east-1";
        CountDownLatch firstPutStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstPut = new CountDownLatch(1);
        Thread[] blocked = new Thread[1];
        InMemoryStorage<String, Parameter> parameterStore = new InMemoryStorage<>() {
            @Override
            public void put(String key, Parameter value) {
                if (value.getVersion() == 2 && blocked[0] == null) {
                    blocked[0] = Thread.currentThread();
                    firstPutStarted.countDown();
                    try {
                        releaseFirstPut.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                super.put(key, value);
            }
        };
        SsmService service = new SsmService(parameterStore, new InMemoryStorage<>(), 50);
        service.putParameter("/race/p", "v1", "String", null, false, region);

        Thread first = new Thread(() -> service.putParameter("/race/p", "v2", "String", null, true, region));
        Thread second = new Thread(() -> service.putParameter("/race/p", "v3", "String", null, true, region));
        try {
            first.start();
            assertTrue(firstPutStarted.await(10, TimeUnit.SECONDS));
            second.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (second.getState() != Thread.State.BLOCKED && second.isAlive() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertEquals(Thread.State.BLOCKED, second.getState(),
                    "a second overwrite must wait for the one in flight, not interleave with it");
        } finally {
            releaseFirstPut.countDown();
            first.join(10_000);
            second.join(10_000);
        }

        assertEquals(List.of(1L, 2L, 3L), service.getParameterHistory("/race/p", region).stream()
                .map(ParameterHistory::getVersion).toList());
    }

    @Test
    void allowedPatternIsCheckedWithoutHoldingTheWriteLock() throws Exception {
        SsmService service = new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(), 50);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // Hold the monitor putParameter writes under; an AllowedPattern check must still complete, since a
            // slow match (up to the one-second deadline) inside the lock would stall every other SSM writer.
            synchronized (service) {
                Future<?> rejected = pool.submit(() -> service.putParameter("/lock/p", "abc", "String", null,
                        false, null, null, "^[0-9]+$", null, null, "us-east-1"));
                ExecutionException e = assertThrows(ExecutionException.class,
                        () -> rejected.get(10, TimeUnit.SECONDS));
                assertEquals("ParameterPatternMismatchException", ((AwsException) e.getCause()).getErrorCode());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void testListDocuments() {
        ssmService.createDocument("Doc1", "{}", "Command", "us-east-1");
        ssmService.createDocument("Doc2", "{}", "Automation", "us-east-1");
        ssmService.createDocument("Doc3", "{}", "Command", "us-west-2");

        List<SsmDocument> eastDocs = ssmService.listDocuments("us-east-1", null);
        assertEquals(6, eastDocs.size());
        assertTrue(eastDocs.stream().anyMatch(d -> "Doc1".equals(d.getName())));
        assertTrue(eastDocs.stream().anyMatch(d -> "Doc2".equals(d.getName())));

        List<SsmDocument> westDocs = ssmService.listDocuments("us-west-2", Map.of());
        assertEquals(5, westDocs.size());
        assertTrue(westDocs.stream().anyMatch(d -> "Doc3".equals(d.getName())));
        assertFalse(westDocs.stream().anyMatch(d -> "Doc1".equals(d.getName()) || "Doc2".equals(d.getName())));

        // Filter by DocumentType, which the AWS-managed agent document now also answers to.
        List<SsmDocument> commandDocs = ssmService.listDocuments("us-east-1", Map.of("DocumentType", List.of("Command")));
        assertEquals(2, commandDocs.size());
        assertEquals("Doc1", commandDocs.get(0).getName());

        // Filter by Name
        List<SsmDocument> namedDocs = ssmService.listDocuments("us-east-1", Map.of("Name", List.of("Doc2")));
        assertEquals(1, namedDocs.size());
        assertEquals("Doc2", namedDocs.get(0).getName());

        // Blank Name filter value must match nothing, not everything
        List<SsmDocument> blankNameDocs = ssmService.listDocuments("us-east-1", Map.of("Name", List.of("")));
        assertTrue(blankNameDocs.isEmpty());

        // Self excludes AWS-owned documents; All includes them.
        List<SsmDocument> selfDocs = ssmService.listDocuments("us-east-1", Map.of("Owner", List.of("Self")));
        assertEquals(2, selfDocs.size());
        List<SsmDocument> allDocs = ssmService.listDocuments("us-east-1", Map.of("Owner", List.of("All")));
        assertEquals(6, allDocs.size());

        // Amazon selects the built-in documents.
        List<SsmDocument> amazonDocs = ssmService.listDocuments("us-east-1", Map.of("Owner", List.of("Amazon")));
        assertEquals(4, amazonDocs.size());
        assertTrue(amazonDocs.stream().allMatch(d -> "Amazon".equals(d.getOwner())));

        // Filter by PlatformTypes (all documents default to Windows/Linux/MacOS)
        List<SsmDocument> windowsDocs = ssmService.listDocuments("us-east-1", Map.of("PlatformTypes", List.of("Windows")));
        assertEquals(6, windowsDocs.size());
        List<SsmDocument> aixDocs = ssmService.listDocuments("us-east-1", Map.of("PlatformTypes", List.of("AIX")));
        assertTrue(aixDocs.isEmpty());
    }

    @Test
    void unfilteredListIncludesBuiltinDocumentsAndRegionalAccountDocuments() {
        ssmService.createDocument("EastDoc", "{}", "Command", "us-east-1");
        ssmService.createDocument("WestDoc", "{}", "Command", "us-west-2");

        List<SsmDocument> documents = ssmService.listDocuments("us-west-2", null);

        assertEquals(List.of("AWS-StartPortForwardingSession", "AWS-StartPortForwardingSessionToRemoteHost",
                        "AWS-StartSSHSession", "AWS-UpdateSSMAgent", "WestDoc"),
                documents.stream().map(SsmDocument::getName).sorted().toList());
    }

    @Test
    void testListDocuments_LegacyNullOwnerMatchesSelfAndAccountId() {
        InMemoryStorage<String, SsmDocument> legacyDocumentStore = new InMemoryStorage<>();
        SsmDocument legacyDoc = new SsmDocument("LegacyDoc", "{}", "Command");
        legacyDocumentStore.put("us-east-1::LegacyDoc", legacyDoc);
        SsmService service = new SsmService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                legacyDocumentStore, new InMemoryStorage<>(), 5,
                new RegionResolver("us-east-1", "123456789012"));

        assertNull(legacyDoc.getOwner());
        List<SsmDocument> selfDocs = service.listDocuments("us-east-1", Map.of("Owner", List.of("Self")));
        assertEquals(1, selfDocs.size());
        assertEquals("123456789012", selfDocs.get(0).getOwner());

        List<SsmDocument> accountDocs = service.listDocuments("us-east-1", Map.of("Owner", List.of("123456789012")));
        assertEquals(1, accountDocs.size());
        assertEquals("123456789012", accountDocs.get(0).getOwner());

        List<SsmDocument> unfilteredDocs = service.listDocuments("us-east-1", null);
        assertEquals(5, unfilteredDocs.size());
        assertEquals("123456789012", unfilteredDocs.stream()
                .filter(d -> "LegacyDoc".equals(d.getName())).findFirst().orElseThrow().getOwner());

        assertTrue(service.listDocuments("us-east-1", Map.of("Owner", List.of("999999999999"))).isEmpty());
    }

    @Test
    void testCreateAssociation_Success() {
        String region = "us-east-1";
        ssmService.createDocument("AWS-RunShellScript", "{}", "Command", region);

        List<SsmAssociation.Target> targets = List.of(new SsmAssociation.Target("tag:Env", List.of("prod")));
        Map<String, List<String>> parameters = Map.of("commands", List.of("echo hello"));
        SsmAssociation assoc = ssmService.createAssociation(
                "AWS-RunShellScript",
                "test-association",
                "1",
                "i-1234567890abcdef0",
                targets,
                parameters,
                "rate(30 minutes)",
                region
        );

        assertNotNull(assoc.getAssociationId());
        assertFalse(assoc.getAssociationId().isBlank());
        assertEquals("test-association", assoc.getAssociationName());
        assertEquals("AWS-RunShellScript", assoc.getName());
        assertEquals("1", assoc.getDocumentVersion());
        assertEquals("i-1234567890abcdef0", assoc.getInstanceId());
        assertEquals(targets, assoc.getTargets());
        assertEquals(parameters, assoc.getParameters());
        assertEquals("rate(30 minutes)", assoc.getScheduleExpression());
        assertNotNull(assoc.getStatus());
        assertEquals("Success", assoc.getStatus().getName());
        assertNotNull(assoc.getOverview());
        assertEquals("Success", assoc.getOverview().getStatus());
        assertEquals("Success", assoc.getOverview().getDetailedStatus());
        assertNotNull(assoc.getCreatedDate());
    }

    @Test
    void testCreateAssociation_DocumentNotFound() {
        String region = "us-east-1";
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.createAssociation("NonExistentDoc", "test-assoc", null, null, null, null, null, region));
        assertEquals("InvalidDocument", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void testListAssociations() {
        String east = "us-east-1";
        String west = "us-west-2";
        ssmService.createDocument("DocEast", "{}", "Command", east);
        ssmService.createDocument("DocWest", "{}", "Command", west);

        ssmService.createAssociation("DocEast", "assoc-1", null, "i-111", null, null, null, east);
        ssmService.createAssociation("DocEast", "assoc-2", null, "i-222", null, null, null, east);
        ssmService.createAssociation("DocWest", "assoc-3", null, "i-333", null, null, null, west);

        List<SsmAssociation> eastAssocs = ssmService.listAssociations(east);
        assertEquals(2, eastAssocs.size());
        assertTrue(eastAssocs.stream().anyMatch(a -> "assoc-1".equals(a.getAssociationName())));
        assertTrue(eastAssocs.stream().anyMatch(a -> "assoc-2".equals(a.getAssociationName())));

        List<SsmAssociation> westAssocs = ssmService.listAssociations(west);
        assertEquals(1, westAssocs.size());
        assertEquals("assoc-3", westAssocs.get(0).getAssociationName());

        // Filter by InstanceId
        List<SsmAssociation> filtered = ssmService.listAssociations(east, Map.of("InstanceId", List.of("i-111")));
        assertEquals(1, filtered.size());
        assertEquals("assoc-1", filtered.get(0).getAssociationName());

        // Blank InstanceId filter value must match nothing, not everything
        List<SsmAssociation> blankFiltered = ssmService.listAssociations(east, Map.of("InstanceId", List.of("")));
        assertTrue(blankFiltered.isEmpty());
    }

    @Test
    void testDescribeAssociation_ById() {
        String region = "us-east-1";
        ssmService.createDocument("MyDoc", "{}", "Command", region);
        SsmAssociation created = ssmService.createAssociation("MyDoc", "my-assoc", null, null, null, null, null, region);

        SsmAssociation found = ssmService.describeAssociation(created.getAssociationId(), null, null, region);
        assertEquals(created.getAssociationId(), found.getAssociationId());
        assertEquals("my-assoc", found.getAssociationName());

        // Region isolation
        AwsException exDiffRegion = assertThrows(AwsException.class, () ->
                ssmService.describeAssociation(created.getAssociationId(), null, null, "us-west-2"));
        assertEquals("AssociationDoesNotExist", exDiffRegion.getErrorCode());

        // Nonexistent ID
        AwsException exNotFound = assertThrows(AwsException.class, () ->
                ssmService.describeAssociation("non-existent-id", null, null, region));
        assertEquals("AssociationDoesNotExist", exNotFound.getErrorCode());
        assertEquals(400, exNotFound.getHttpStatus());
    }

    @Test
    void testDescribeAssociation_ByNameAndInstanceId() {
        String region = "us-east-1";
        ssmService.createDocument("MyDoc", "{}", "Command", region);
        SsmAssociation created = ssmService.createAssociation("MyDoc", "my-assoc", null, "i-12345", null, null, null, region);

        SsmAssociation found = ssmService.describeAssociation(null, "MyDoc", "i-12345", region);
        assertEquals(created.getAssociationId(), found.getAssociationId());
        assertEquals("i-12345", found.getInstanceId());

        // Nonexistent pair
        AwsException exNotFound = assertThrows(AwsException.class, () ->
                ssmService.describeAssociation(null, "MyDoc", "i-99999", region));
        assertEquals("AssociationDoesNotExist", exNotFound.getErrorCode());
    }

    @Test
    void testDeleteAssociation() {
        String region = "us-east-1";
        ssmService.createDocument("MyDoc", "{}", "Command", region);
        SsmAssociation created = ssmService.createAssociation("MyDoc", "my-assoc", null, "i-12345", null, null, null, region);

        // Delete by ID
        ssmService.deleteAssociation(created.getAssociationId(), null, null, region);

        // Subsequent describe throws AssociationDoesNotExist
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.describeAssociation(created.getAssociationId(), null, null, region));
        assertEquals("AssociationDoesNotExist", ex.getErrorCode());

        // Deleting again throws AssociationDoesNotExist
        AwsException exDeleteAgain = assertThrows(AwsException.class, () ->
                ssmService.deleteAssociation(created.getAssociationId(), null, null, region));
        assertEquals("AssociationDoesNotExist", exDeleteAgain.getErrorCode());

        // Delete by Name and InstanceId
        SsmAssociation created2 = ssmService.createAssociation("MyDoc", "my-assoc-2", null, "i-54321", null, null, null, region);
        ssmService.deleteAssociation(null, "MyDoc", "i-54321", region);

        AwsException ex2 = assertThrows(AwsException.class, () ->
                ssmService.describeAssociation(created2.getAssociationId(), null, null, region));
        assertEquals("AssociationDoesNotExist", ex2.getErrorCode());
    }

    @Test
    void testCreateAssociation_MaxErrorsMaxConcurrencyComplianceSeverityRoundTrip() {
        String region = "us-east-1";
        ssmService.createDocument("MyDoc", "{}", "Command", region);

        SsmAssociation assoc = ssmService.createAssociation(
                "MyDoc", "my-assoc", null, "i-12345", null, null, null,
                "10%", "50%", "CRITICAL", region);

        assertEquals("1", assoc.getAssociationVersion());
        assertEquals("10%", assoc.getMaxErrors());
        assertEquals("50%", assoc.getMaxConcurrency());
        assertEquals("CRITICAL", assoc.getComplianceSeverity());

        SsmAssociation found = ssmService.describeAssociation(assoc.getAssociationId(), null, null, region);
        assertEquals("10%", found.getMaxErrors());
        assertEquals("50%", found.getMaxConcurrency());
        assertEquals("CRITICAL", found.getComplianceSeverity());
    }

    @Test
    void testCreateAssociation_ValidDocumentVersionSucceeds() {
        String region = "us-east-1";
        ssmService.createDocument("MyDoc", "{\"v\":1}", "Command", region);

        SsmAssociation assoc = ssmService.createAssociation(
                "MyDoc", "my-assoc", "1", "i-12345", null, null, null, region);
        assertEquals("1", assoc.getDocumentVersion());

        // Update document to version 2; prior version 1 content is retained in version history
        ssmService.updateDocument("MyDoc", "{\"v\":2}", region);

        SsmAssociation assocV1 = ssmService.createAssociation(
                "MyDoc", "my-assoc-v1", "1", "i-11111", null, null, null, region);
        assertEquals("1", assocV1.getDocumentVersion());

        SsmAssociation assocV2 = ssmService.createAssociation(
                "MyDoc", "my-assoc-v2", "2", "i-22222", null, null, null, region);
        assertEquals("2", assocV2.getDocumentVersion());

        SsmDocument doc = ssmService.getDocument("MyDoc", region);
        assertEquals("{\"v\":1}", doc.getContentForVersion("1"));
        assertEquals("{\"v\":2}", doc.getContentForVersion("2"));

        SsmAssociation latest = ssmService.createAssociation(
                "MyDoc", "my-assoc-latest", "$LATEST", "i-99999", null, null, null, region);
        assertEquals("$LATEST", latest.getDocumentVersion());
    }

    @Test
    void testCreateAssociation_InvalidDocumentVersionThrows() {
        String region = "us-east-1";
        ssmService.createDocument("MyDoc", "{}", "Command", region);

        AwsException exNonNumeric = assertThrows(AwsException.class, () ->
                ssmService.createAssociation("MyDoc", "my-assoc", "not-a-version", "i-12345", null, null, null, region));
        assertEquals("InvalidDocumentVersion", exNonNumeric.getErrorCode());
        assertEquals(400, exNonNumeric.getHttpStatus());

        AwsException exTooHigh = assertThrows(AwsException.class, () ->
                ssmService.createAssociation("MyDoc", "my-assoc", "99", "i-12345", null, null, null, region));
        assertEquals("InvalidDocumentVersion", exTooHigh.getErrorCode());
    }

    /**
     * A document persisted before {@code Versions} was tracked deserializes with an empty
     * versions map even though its DocumentVersion may already be past 1 (issue found in PR #3057
     * review): only its current content was ever retained, so versions "1"/"2" have no recorded
     * content, but they are still valid version numbers that must not be rejected as association
     * references. {@code getContentForVersion} must not fabricate content for them, though — a
     * later review comment on the same PR pointed out that substituting the current content would
     * mislabel it as an older version's real content in GetDocument/DescribeDocument.
     *
     * <p>A third review comment on the same thread pointed out the resulting asymmetry: this test
     * shows an association can reference "1" successfully while {@code hasRetainedContent("1")}
     * (what GetDocument/DescribeDocument check) is false for the same document. That divergence is
     * intentional, not a gap to close — see the javadoc on {@link SsmDocument#hasVersion} for why
     * both alternatives (rejecting the association, or fabricating GetDocument content) are worse.
     */
    @Test
    void testCreateAssociation_LegacyDocumentVersionWithoutHistoryIsStillValid() {
        InMemoryStorage<String, SsmDocument> legacyDocumentStore = new InMemoryStorage<>();
        SsmDocument legacyDoc = new SsmDocument();
        legacyDoc.setName("LegacyDoc");
        legacyDoc.setDocumentType("Command");
        legacyDoc.setContent("v3-content");
        legacyDoc.setDocumentVersion(3);
        legacyDocumentStore.put("us-east-1::LegacyDoc", legacyDoc);
        SsmService service = new SsmService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                legacyDocumentStore, new InMemoryStorage<>(), 5,
                new RegionResolver("us-east-1", "123456789012"));

        assertTrue(legacyDoc.hasVersion("1"));
        assertTrue(legacyDoc.hasVersion("2"));
        assertTrue(legacyDoc.hasVersion("3"));
        assertFalse(legacyDoc.hasVersion("4"));
        assertFalse(legacyDoc.hasRetainedContent("1"),
                "content for version 1 was never captured for a document already at version 3 when history tracking began");
        assertTrue(legacyDoc.hasRetainedContent("3"), "the current version's content is always retained");
        assertNull(legacyDoc.getContentForVersion("1"), "no content must be fabricated for an unretained version");

        SsmAssociation assoc = service.createAssociation(
                "LegacyDoc", "legacy-assoc", "1", "i-12345", null, null, null, "us-east-1");
        assertEquals("1", assoc.getDocumentVersion());
    }

    @Test
    void testUpdateAssociation_InvalidDocumentVersionThrows() {
        String region = "us-east-1";
        ssmService.createDocument("MyDoc", "{}", "Command", region);
        SsmAssociation created = ssmService.createAssociation("MyDoc", "my-assoc", null, "i-12345", null, null, null, region);

        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.updateAssociation(created.getAssociationId(), null, "99", null, null, null, null, null, null, region));
        assertEquals("InvalidDocumentVersion", ex.getErrorCode());

        // The association's DocumentVersion is unchanged after the rejected update
        SsmAssociation found = ssmService.describeAssociation(created.getAssociationId(), null, null, region);
        assertNull(found.getDocumentVersion());
    }

    @Test
    void testCreateAssociation_DuplicateInstanceThrowsAssociationAlreadyExists() {
        String region = "us-east-1";
        ssmService.createDocument("MyDoc", "{}", "Command", region);
        ssmService.createAssociation("MyDoc", "my-assoc", null, "i-12345", null, null, null, region);

        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.createAssociation("MyDoc", "my-assoc-2", null, "i-12345", null, null, null, region));
        assertEquals("AssociationAlreadyExists", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void testCreateAssociation_DuplicateTargetsThrowsAssociationAlreadyExists() {
        String region = "us-east-1";
        ssmService.createDocument("MyDoc", "{}", "Command", region);
        List<SsmAssociation.Target> targets = List.of(new SsmAssociation.Target("tag:Env", List.of("prod")));
        ssmService.createAssociation("MyDoc", "my-assoc", null, null, targets, null, null, region);

        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.createAssociation("MyDoc", "my-assoc-2", null, null,
                        List.of(new SsmAssociation.Target("tag:Env", List.of("prod"))), null, null, region));
        assertEquals("AssociationAlreadyExists", ex.getErrorCode());
    }

    @Test
    void testUpdateAssociation_Success() {
        String region = "us-east-1";
        ssmService.createDocument("MyDoc", "{}", "Command", region);
        SsmAssociation created = ssmService.createAssociation("MyDoc", "my-assoc", null, "i-12345", null, null, null, region);
        assertEquals("1", created.getAssociationVersion());

        SsmAssociation updated = ssmService.updateAssociation(
                created.getAssociationId(), null, null, null, null,
                "rate(1 hour)", "5", null, null, region);

        assertEquals("rate(1 hour)", updated.getScheduleExpression());
        assertEquals("5", updated.getMaxErrors());
        assertEquals("2", updated.getAssociationVersion());

        SsmAssociation found = ssmService.describeAssociation(created.getAssociationId(), null, null, region);
        assertEquals("rate(1 hour)", found.getScheduleExpression());
    }

    @Test
    void testUpdateAssociation_NotFound() {
        String region = "us-east-1";
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.updateAssociation("non-existent-id", null, null, null, null, null, null, null, null, region));
        assertEquals("AssociationDoesNotExist", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void putParameterWithTags() {
        String region = "eu-west-1";
        Map<String, String> tags = Map.of("Environment", "Production", "Project", "Floci");
        ssmService.putParameter("/app/tagged", "value", "String", null, false, tags, region);

        Map<String, String> retrievedTags = ssmService.listTagsForResource("/app/tagged", region);
        assertEquals(2, retrievedTags.size());
        assertEquals("Production", retrievedTags.get("Environment"));
        assertEquals("Floci", retrievedTags.get("Project"));
    }

    @Test
    void putParameterOverwritePreservesTags() {
        String region = "eu-west-1";
        Map<String, String> tags = Map.of("Project", "demo");
        ssmService.putParameter("/app/param", "hello", "String", null, false, tags, region);

        ssmService.putParameter("/app/param", "world", "String", null, true, null, region);

        Map<String, String> retrievedTags = ssmService.listTagsForResource("/app/param", region);
        assertEquals(1, retrievedTags.size());
        assertEquals("demo", retrievedTags.get("Project"));
    }

    @Test
    void putParameterOverwriteWithTagsThrowsValidationException() {
        String region = "eu-west-1";
        Map<String, String> tags = Map.of("Project", "demo");
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.putParameter("/app/conflict", "val", "String", null, true, tags, region));
        assertEquals("ValidationException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void listTagsForResourceWithArnNormalized() {
        String region = "eu-west-1";
        Map<String, String> tags = Map.of("Project", "demo");
        ssmService.putParameter("/app/arn-test", "val", "String", null, false, tags, region);

        String arn = "arn:aws:ssm:" + region + ":000000000000:parameter/app/arn-test";
        Map<String, String> retrievedTags = ssmService.listTagsForResource(arn, region);
        assertEquals(1, retrievedTags.size());
        assertEquals("demo", retrievedTags.get("Project"));
    }

    @Test
    void listTagsForResourceWithNonAwsPartitionArnNormalized() {
        String region = "us-gov-west-1";
        Map<String, String> tags = Map.of("GovProject", "mission");
        ssmService.putParameter("/app/gov-test", "val", "String", null, false, tags, region);

        String arn = "arn:aws-us-gov:ssm:" + region + ":000000000000:parameter/app/gov-test";
        Map<String, String> retrievedTags = ssmService.listTagsForResource(arn, region);
        assertEquals(1, retrievedTags.size());
        assertEquals("mission", retrievedTags.get("GovProject"));
    }

    @Test
    void putParameter_topLevelNameArnHasParameterSlash() {
        ssmService.putParameter("arn-plain", "v", "String", null, false, "us-east-1");
        assertEquals("arn:aws:ssm:us-east-1:000000000000:parameter/arn-plain",
                ssmService.getParameter("arn-plain", "us-east-1").getArn());
    }

    @Test
    void putParameter_hierarchicalNameArnHasNoDoubleSlash() {
        ssmService.putParameter("/arn/nested", "v", "String", null, false, "us-east-1");
        assertEquals("arn:aws:ssm:us-east-1:000000000000:parameter/arn/nested",
                ssmService.getParameter("/arn/nested", "us-east-1").getArn());
    }

    @Test
    void getParameter_forAnotherService_acceptsTheArnOfATopLevelOrPathParameter() {
        ssmService.putParameter("arn-read", "top", "String", null, false, "us-east-1");
        ssmService.putParameter("/arn/read", "path", "String", null, false, "us-gov-west-1");

        assertEquals("top", ssmService.getParameter(
                ssmService.getParameter("arn-read", "us-east-1").getArn(), "us-east-1").getValue());
        assertEquals("path", ssmService.getParameter(
                "arn:aws-us-gov:ssm:us-gov-west-1:000000000000:parameter/arn/read", "us-gov-west-1").getValue());
        assertEquals("path", ssmService.getParameter(
                "arn:aws-us-gov:ssm:us-gov-west-1:000000000000:parameter/arn/read:1", "us-gov-west-1").getValue());
    }

    @Test
    void getParameter_forAnotherService_acceptsTheArnOfATopLevelParameterWithASelector() {
        ssmService.putParameter("arn-selected", "v1", "String", null, false, "us-east-1");
        ssmService.putParameter("arn-selected", "v2", "String", null, true, "us-east-1");
        ssmService.labelParameterVersion("arn-selected", 1L, List.of("stable"), "us-east-1");
        String arn = ssmService.getParameter("arn-selected", "us-east-1").getArn();

        Parameter byVersion = ssmService.getParameter(arn + ":1", "us-east-1");
        assertEquals("arn-selected", byVersion.getName());
        assertEquals("v1", byVersion.getValue());
        assertEquals("v1", ssmService.getParameter(arn + ":stable", "us-east-1").getValue());
    }

    @Test
    void tagOperations_byArn_findATopLevelParameter() {
        ssmService.putParameter("arn-tagged", "v", "String", null, false, "us-east-1");
        String arn = ssmService.getParameter("arn-tagged", "us-east-1").getArn();

        ssmService.addTagsToResource(arn, Map.of("env", "dev"), "us-east-1");
        assertEquals(Map.of("env", "dev"), ssmService.listTagsForResource(arn, "us-east-1"));
        assertEquals(Map.of("env", "dev"),
                ssmService.listTagsForResource(arn.replace(":parameter/", ":parameter"), "us-east-1"));
        ssmService.removeTagsFromResource(arn, List.of("env"), "us-east-1");
        assertEquals(Map.of(), ssmService.listTagsForResource("arn-tagged", "us-east-1"));
    }

    @Test
    void tagOperations_byLegacyArnWithoutParameterSlash_tagTheTopLevelParameter() {
        ssmService.putParameter("legacy-tagged", "v", "String", null, false, "us-east-1");
        String legacyArn = "arn:aws:ssm:us-east-1:000000000000:parameterlegacy-tagged";

        ssmService.addTagsToResource(legacyArn, Map.of("env", "dev", "team", "core"), "us-east-1");
        assertEquals(Map.of("env", "dev", "team", "core"), ssmService.listTagsForResource(legacyArn, "us-east-1"));
        ssmService.removeTagsFromResource(legacyArn, List.of("team"), "us-east-1");
        assertEquals(Map.of("env", "dev"), ssmService.listTagsForResource("legacy-tagged", "us-east-1"));
    }

    @Test
    void tagOperations_byArn_findNothingOutsideTheRequestRegionAndAccount() {
        ssmService.putParameter("/arn/scoped", "v", "String", null, false, "us-east-1");
        ssmService.putParameter("secret", "v", "String", null, false, "us-east-1");

        for (String arn : List.of("arn:aws:ssm:us-west-2:000000000000:parameter/arn/scoped",
                "arn:aws:ssm:us-east-1:111122223333:parameter/arn/scoped",
                "arn:aws-us-gov:ssm:us-east-1:000000000000:parameter/arn/scoped",
                "arn:aws:ssm:us-west-2:000000000000:parametersecret",
                "arn:aws:ssm:us-east-1:111122223333:parametersecret",
                "arn:aws-us-gov:ssm:us-east-1:000000000000:parametersecret")) {
            AwsException ex = assertThrows(AwsException.class,
                    () -> ssmService.addTagsToResource(arn, Map.of("env", "dev"), "us-east-1"));
            assertEquals("InvalidResourceId", ex.getErrorCode());
            assertThrows(AwsException.class, () -> ssmService.listTagsForResource(arn, "us-east-1"));
            assertThrows(AwsException.class,
                    () -> ssmService.removeTagsFromResource(arn, List.of("env"), "us-east-1"));
        }
        assertEquals(Map.of(), ssmService.listTagsForResource("/arn/scoped", "us-east-1"));
        assertEquals(Map.of(), ssmService.listTagsForResource("secret", "us-east-1"));
    }

    @Test
    void tagOperations_byArn_findAPathStoredWithoutLeadingSlash() {
        ssmService.putParameter("arn/relative", "v", "String", null, false, "us-east-1");
        String arn = ssmService.getParameter("arn/relative", "us-east-1").getArn();

        ssmService.addTagsToResource(arn, Map.of("env", "dev"), "us-east-1");
        assertEquals(Map.of("env", "dev"), ssmService.listTagsForResource(arn, "us-east-1"));
    }

    @Test
    void tagOperations_byArn_findAHierarchicalParameter() {
        ssmService.putParameter("/arn/tagged", "v", "String", null, false, "us-east-1");
        String arn = ssmService.getParameter("/arn/tagged", "us-east-1").getArn();

        ssmService.addTagsToResource(arn, Map.of("env", "dev"), "us-east-1");
        assertEquals(Map.of("env", "dev"), ssmService.listTagsForResource("/arn/tagged", "us-east-1"));
    }

    @Test
    void storedTagsAreTheTagsOfTheParameterDocumentOrAssociationTheWholeArnNamesAndTaggingPutsANewMap() {
        String region = "us-east-1";
        String arns = "arn:aws:ssm:us-east-1:000000000000:";
        ssmService.putParameter("/app/db", "v", "String", null, false, Map.of("team", "data"), region);
        ssmService.putParameter("plain", "v", "String", null, false, Map.of("team", "web"), region);
        ssmService.createDocument("RunIt", "{}", "Command", region);
        ssmService.addTagsToResource("Document", "RunIt", Map.of("owner", "ops"), region);
        String associationId = ssmService.createAssociation("RunIt", "nightly", null, "i-123", null, null, null, region)
                .getAssociationId();
        ssmService.addTagsToResource("Association", associationId, Map.of("cadence", "daily"), region);

        assertEquals(Map.of("team", "data"), ssmService.storedTags(arns + "parameter/app/db"));
        assertEquals(Map.of("team", "web"), ssmService.storedTags(arns + "parameter/plain"));
        assertEquals(Map.of("owner", "ops"), ssmService.storedTags(arns + "document/RunIt"));
        assertEquals(Map.of("cadence", "daily"), ssmService.storedTags(arns + "association/" + associationId));
        // Another Region, another account's parameter of that name, an ARN whose partition is not its Region's and a
        // type Floci keeps no record of hold none.
        assertEquals(Map.of(), ssmService.storedTags("arn:aws:ssm:us-west-2:000000000000:parameter/app/db"));
        assertEquals(Map.of(), ssmService.storedTags("arn:aws:ssm:us-east-1:111122223333:parameter/app/db"));
        assertEquals(Map.of(), ssmService.storedTags("arn:aws-us-gov:ssm:us-east-1:000000000000:parameter/app/db"));
        assertEquals(Map.of(), ssmService.storedTags(arns + "maintenancewindow/mw-0123456789abcdef0"));

        Map<String, String> heldParameterTags = ssmService.listTagsForResource("/app/db", region);
        Map<String, String> heldDocumentTags = ssmService.listTagsForResource("Document", "RunIt", region);
        ssmService.addTagsToResource("/app/db", Map.of("env", "prod"), region);
        ssmService.removeTagsFromResource("Document", "RunIt", List.of("owner"), region);

        assertEquals(Map.of("team", "data"), heldParameterTags);
        assertEquals(Map.of("owner", "ops"), heldDocumentTags);
        assertEquals(Map.of("team", "data", "env", "prod"), ssmService.storedTags(arns + "parameter/app/db"));
        assertEquals(Map.of(), ssmService.storedTags(arns + "document/RunIt"));
    }

    /**
     * A top-level name stored both with and without its leading slash has one ARN, which AWS's format gives both; it
     * names the slashed parameter, as the tagging operations read that ARN.
     */
    @Test
    void storedTagsOfATopLevelArnAreTheSlashedParametersWhenBothFormsAreStored() {
        ssmService.putParameter("twin", "v", "String", null, false, Map.of("form", "bare"), "us-east-1");
        ssmService.putParameter("/twin", "v", "String", null, false, Map.of("form", "slashed"), "us-east-1");
        String arn = "arn:aws:ssm:us-east-1:000000000000:parameter/twin";

        assertEquals(Map.of("form", "slashed"), ssmService.storedTags(arn));
        assertEquals(Map.of("form", "slashed"), ssmService.listTagsForResource(arn, "us-east-1"));
    }

    @Test
    void putParameterOverwriteClearsDescriptionWhenOmitted() {
        String region = "eu-west-1";
        ssmService.putParameter("/app/desc-test", "val1", "String", "Initial description", false, null, region);
        assertEquals("Initial description", ssmService.getParameter("/app/desc-test", region).getDescription());

        ssmService.putParameter("/app/desc-test", "val2", "String", null, true, null, region);
        assertNull(ssmService.getParameter("/app/desc-test", region).getDescription());
    }

    @Test
    void describeParametersWithoutFiltersListsOnlyTheRegion() {
        ssmService.putParameter("/a", "v", "String", null, false, "us-east-1");
        ssmService.putParameter("/b", "v", "String", null, false, "eu-west-1");

        assertEquals(List.of("/a"), describedNames(List.of(), "us-east-1"));
    }

    @Test
    void describeParametersPathDefaultsToOneLevel() {
        String region = "us-east-1";
        ssmService.putParameter("/app/a", "v", "String", null, false, region);
        ssmService.putParameter("/app/nested/b", "v", "String", null, false, region);
        ssmService.putParameter("/application/c", "v", "String", null, false, region);

        assertEquals(Set.of("/app/a"),
                Set.copyOf(describedNames(List.of(filter("Path", null, "/app/")), region)));
        assertEquals(Set.of("/app/a", "/app/nested/b"),
                Set.copyOf(describedNames(List.of(filter("Path", "Recursive", "/app")), region)));
    }

    @Test
    void describeParametersMatchesNameOptionsAndOrsValues() {
        String region = "us-east-1";
        ssmService.putParameter("/svc/orders/url", "v", "String", null, false, region);
        ssmService.putParameter("/svc/users/url", "v", "String", null, false, region);
        ssmService.putParameter("/other", "v", "String", null, false, region);

        assertEquals(Set.of("/svc/orders/url", "/svc/users/url"),
                Set.copyOf(describedNames(List.of(filter("Name", "Contains", "/url")), region)));
        assertEquals(Set.of("/svc/orders/url", "/other"),
                Set.copyOf(describedNames(List.of(filter("Name", "Equals", "/svc/orders/url", "/other")), region)));
    }

    @Test
    void describeParametersMatchesTypeKeyIdTierDataTypeAndTags() {
        String region = "us-east-1";
        ssmService.putParameter("/plain", "v", "String", null, false, region);
        ssmService.putParameter("/secret", "v", "SecureString", null, false, Map.of("Env", "prod"), region);

        assertEquals(List.of("/secret"), describedNames(List.of(filter("Type", null, "SecureString")), region));
        assertEquals(List.of("/secret"), describedNames(List.of(filter("KeyId", null, "alias/aws/ssm")), region));
        assertEquals(2, describedNames(List.of(filter("Tier", null, "Standard")), region).size());
        assertEquals(2, describedNames(List.of(filter("DataType", null, "text")), region).size());
        assertEquals(List.of("/secret"), describedNames(List.of(filter("tag:Env", "BeginsWith", "pr")), region));
        assertEquals(List.of("/secret"),
                describedNames(List.of(new ParameterStringFilter("tag:Env", null, List.of())), region));
        assertTrue(describedNames(List.of(filter("tag:Env", null, "dev")), region).isEmpty());
    }

    @Test
    void putParameterStoresTheDataTypeItIsGiven() {
        String region = "us-east-1";
        ssmService.putParameter("/image", "ami-0123456789abcdef0", "String", null, false, null, null, null, null,
                null, "aws:ec2:image", null, region);
        ssmService.putParameter("/plain", "v", "String", null, false, region);

        assertEquals("aws:ec2:image", ssmService.getParameter("/image", false, region).getDataType());
        assertEquals("text", ssmService.getParameter("/plain", false, region).getDataType());
        assertEquals(List.of("/image"), describedNames(List.of(filter("DataType", null, "aws:ec2:image")), region));
    }

    @ParameterizedTest
    @ValueSource(strings = {"text", "aws:ec2:image", "aws:ssm:integration", "aws:region", "aws:account:id",
            "boolean", "integer", "float", "binary", "hostname", "email", "ipv4-address", "ipv6-address", "url",
            "json", "jsonc"})
    void putParameterAcceptsEveryDataTypeAWSOffers(String dataType) {
        ssmService.putParameter("/typed", "v", "String", null, false, null, null, null, null, null, dataType, null,
                "us-east-1");

        assertEquals(dataType, ssmService.getParameter("/typed", false, "us-east-1").getDataType());
    }

    @Test
    void putParameterKeepsTheStoredDataTypeWhenAnOverwriteNamesNone() {
        String region = "us-east-1";
        ssmService.putParameter("/image", "ami-0123456789abcdef0", "String", null, false, null, null, null, null,
                null, "aws:ec2:image", null, region);
        ssmService.putParameter("/image", "ami-0fedcba9876543210", "String", null, true, region);

        assertEquals("aws:ec2:image", ssmService.getParameter("/image", false, region).getDataType());
    }

    @Test
    void putParameterRefusesADataTypeAWSDoesNotOffer() {
        AwsException e = assertThrows(AwsException.class, () -> ssmService.putParameter("/p", "v", "String", null,
                false, null, null, null, null, null, "bogus", null, "us-east-1"));

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("The following data type is not supported: bogus (Data type names are all lowercase.)",
                e.getMessage());
        assertTrue(ssmService.getParameters(List.of("/p"), false, "us-east-1").isEmpty());
    }

    @Test
    void describeParametersRejectsInvalidFilters() {
        assertFilterError("InvalidFilterKey", filter("Label", null, "prod"));
        assertFilterError("InvalidFilterKey", filter("tag:", null, "x"));
        assertFilterError("InvalidFilterOption", filter("Tier", "Contains", "Standard"));
        assertFilterError("InvalidFilterOption", filter("Path", "Equals", "/app"));
        assertFilterError("InvalidFilterValue", filter("Path", null, "app"));
        assertFilterError("InvalidFilterValue", new ParameterStringFilter("Type", null, List.of()));
    }

    @Test
    void secretReferenceCarriesTheGetSecretValueResultAsAwsFormatsIt() {
        String arn = "arn:aws:secretsmanager:us-east-1:000000000000:secret:app-AbCdEf";
        Secret described = new Secret();
        described.setArn(arn);
        described.setName("app");
        SecretVersion current = new SecretVersion();
        current.setVersionId("4aa4a0d4-4321-4661-9288-c9e2aeffd37a");
        current.setSecretString("{\"k\":\"v\"}");
        current.setVersionStages(List.of("AWSCURRENT"));
        current.setCreatedDate(Instant.parse("2026-09-28T16:47:31.824Z"));
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        when(secrets.describeSecret("app", "us-east-1")).thenReturn(described);
        when(secrets.getSecretValue(arn, null, null, "us-east-1")).thenReturn(current);
        SsmService service = new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), 5, new RegionResolver("us-east-1", "000000000000"), null, secrets);

        assertEquals("{\"ARN\":\"" + arn + "\",\"name\":\"app\",\"versionId\":\"4aa4a0d4-4321-4661-9288-c9e2aeffd37a\","
                        + "\"secretString\":\"{\\\"k\\\":\\\"v\\\"}\",\"versionStages\":[\"AWSCURRENT\"],"
                        + "\"createdDate\":\"Sep 28, 2026, 4:47:31 PM\"}",
                service.getParameter("/aws/reference/secretsmanager/app", true, "us-east-1").getSourceResult());
    }

    @Test
    void secretReplacedWhileReferenceIsReadIsNotReturnedUnderTheOldArn() {
        String oldArn = "arn:aws:secretsmanager:us-east-1:000000000000:secret:app-AAAAAA";
        Secret described = new Secret();
        described.setArn(oldArn);
        SecretVersion replacement = new SecretVersion();
        replacement.setSecretString("replacement");
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        when(secrets.describeSecret("app", "us-east-1")).thenReturn(described);
        when(secrets.getSecretValue("app", null, null, "us-east-1")).thenReturn(replacement);
        when(secrets.getSecretValue(oldArn, null, null, "us-east-1")).thenThrow(new AwsException(
                "ResourceNotFoundException", "Secrets Manager can't find the specified secret.", 400));
        SsmService service = new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), 5, new RegionResolver("us-east-1", "000000000000"), null, secrets);

        AwsException ex = assertThrows(AwsException.class, () ->
                service.getParameter("/aws/reference/secretsmanager/app", true, "us-east-1"));
        assertEquals("ParameterNotFound", ex.getErrorCode());
    }

    @Test
    void putParameterPublishesCreateWithTheDescription() throws Exception {
        SsmService service = serviceRecordingEvents();

        service.putParameter("/events/a", "v", "SecureString", "the db", false, "us-east-1");

        assertEquals(1, events.size());
        assertEvent(events.getFirst(), service.getParameter("/events/a", "us-east-1").getArn(),
                Map.of("operation", "Create", "name", "/events/a", "type", "SecureString",
                        "description", "the db"));
    }

    @Test
    void putParameterOverwritePublishesUpdateEvenForTheSameValue() throws Exception {
        SsmService service = serviceRecordingEvents();
        service.putParameter("/events/a", "v", "String", null, false, "us-east-1");

        service.putParameter("/events/a", "v", "String", null, true, "us-east-1");

        assertEquals(2, events.size());
        assertEvent(events.get(1), service.getParameter("/events/a", "us-east-1").getArn(),
                Map.of("operation", "Update", "name", "/events/a", "type", "String"));
    }

    @Test
    void failedPutParameterPublishesNothing() {
        SsmService service = serviceRecordingEvents();
        service.putParameter("/events/a", "v", "String", null, false, "us-east-1");
        events.clear();

        assertThrows(AwsException.class, () ->
                service.putParameter("/events/a", "w", "String", null, false, "us-east-1"));

        assertTrue(events.isEmpty());
    }

    @Test
    void deleteParameterPublishesDeleteWithTheDeletedParametersFields() throws Exception {
        SsmService service = serviceRecordingEvents();
        service.putParameter("/events/a", "x,y", "StringList", "list", false, "us-east-1");
        String arn = service.getParameter("/events/a", "us-east-1").getArn();
        events.clear();

        service.deleteParameter("/events/a", "us-east-1");
        assertThrows(AwsException.class, () -> service.deleteParameter("/events/a", "us-east-1"));

        assertEquals(1, events.size());
        assertEvent(events.getFirst(), arn,
                Map.of("operation", "Delete", "name", "/events/a", "type", "StringList", "description", "list"));
    }

    @Test
    void deleteParametersPublishesOneDeletePerDeletedName() throws Exception {
        SsmService service = serviceRecordingEvents();
        service.putParameter("/events/a", "v", "String", null, false, "us-east-1");
        String arn = service.getParameter("/events/a", "us-east-1").getArn();
        events.clear();

        service.deleteParameters(List.of("/events/a", "/events/missing"), "us-east-1");

        assertEquals(1, events.size());
        assertEvent(events.getFirst(), arn, Map.of("operation", "Delete", "name", "/events/a", "type", "String"));
    }

    @Test
    void labelParameterVersionPublishesOnlyLabelsThatAreAttachedOrMoved() throws Exception {
        SsmService service = serviceRecordingEvents();
        service.putParameter("/events/a", "v1", "String", null, false, "us-east-1");
        service.putParameter("/events/a", "v2", "String", null, true, "us-east-1");
        String arn = service.getParameter("/events/a", "us-east-1").getArn();
        events.clear();

        service.labelParameterVersion("/events/a", 1L, List.of("a"), "us-east-1");
        service.labelParameterVersion("/events/a", 2L, List.of("a", "b", "1abc", "awsx"), "us-east-1");
        service.labelParameterVersion("/events/a", 2L, List.of("a"), "us-east-1");

        assertEquals(3, events.size());
        assertEvent(events.get(0), arn, labelDetail("a", "", "1"));
        assertEvent(events.get(1), arn, labelDetail("a", "1", "2"));
        assertEvent(events.get(2), arn, labelDetail("b", "", "2"));
    }

    @Test
    void labelParameterVersionPublishesTheLabelledVersionsTypeAndDescription() throws Exception {
        SsmService service = serviceRecordingEvents();
        service.putParameter("/events/a", "v", "String", "one", false, "us-east-1");
        service.putParameter("/events/a", "x,y", "StringList", "two", true, "us-east-1");
        String arn = service.getParameter("/events/a", "us-east-1").getArn();
        events.clear();

        service.labelParameterVersion("/events/a", 1L, List.of("old"), "us-east-1");

        assertEquals(1, events.size());
        assertEvent(events.getFirst(), arn, Map.of("operation", "LabelParameterVersion", "name", "/events/a",
                "type", "String", "description", "one", "label", "old", "fromVersion", "", "toVersion", "1"));
    }

    @Test
    void unlabelParameterVersionPublishesOneEventWithTheLabelsItRemoved() throws Exception {
        SsmService service = serviceRecordingEvents();
        service.putParameter("/events/a", "v", "String", "one", false, "us-east-1");
        service.putParameter("/events/a", "w", "String", null, true, "us-east-1");
        service.labelParameterVersion("/events/a", 1L, List.of("x", "y"), "us-east-1");
        String arn = service.getParameter("/events/a", "us-east-1").getArn();
        events.clear();

        service.unlabelParameterVersion("/events/a", 1L, List.of("y", "missing"), "us-east-1");
        service.unlabelParameterVersion("/events/a", 2L, List.of("x"), "us-east-1");

        assertEquals(1, events.size());
        assertEvent(events.getFirst(), arn, Map.of("operation", "UnlabelParameterVersion", "name", "/events/a",
                "type", "String", "description", "one", "labels", List.of("y"), "fromVersion", "1", "toVersion", ""));
    }

    @Test
    void writesPublishOutsideTheServiceMonitor() {
        EventBridgeService eventBridge = mock(EventBridgeService.class);
        SsmService service = serviceWith(eventBridge);
        List<Boolean> monitorHeld = new ArrayList<>();
        when(eventBridge.putEvents(anyList(), anyString())).thenAnswer(invocation -> {
            monitorHeld.add(Thread.holdsLock(service));
            return null;
        });
        service.putParameter("/events/a", "v", "String", null, false, "us-east-1");
        service.putParameter("/events/b", "v", "String", null, false, "us-east-1");

        service.labelParameterVersion("/events/a", 1L, List.of("a"), "us-east-1");
        service.labelParameterVersion("/events/a", 1, List.of("b"), "us-east-1");
        service.unlabelParameterVersion("/events/a", 1, List.of("b"), "us-east-1");
        service.deleteParameter("/events/a", "us-east-1");
        service.deleteParameters(List.of("/events/b"), "us-east-1");

        assertEquals(List.of(false, false, false, false, false, false, false), monitorHeld);
    }

    @Test
    void aFailingEventBusNeitherFailsNorUndoesTheWrite() {
        EventBridgeService eventBridge = mock(EventBridgeService.class);
        when(eventBridge.putEvents(anyList(), anyString())).thenThrow(new RuntimeException("bus down"));
        SsmService service = serviceWith(eventBridge);

        assertEquals(1, service.putParameter("/events/a", "v", "String", null, false, "us-east-1"));

        verify(eventBridge).putEvents(anyList(), eq("us-east-1"));
        assertEquals("v", service.getParameter("/events/a", "us-east-1").getValue());
    }

    private SsmService serviceRecordingEvents() {
        EventBridgeService eventBridge = mock(EventBridgeService.class);
        when(eventBridge.putEvents(anyList(), eq("us-east-1"))).thenAnswer(invocation -> {
            events.addAll(invocation.getArgument(0));
            return null;
        });
        return serviceWith(eventBridge);
    }

    private static SsmService serviceWith(EventBridgeService eventBridge) {
        return new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), 5,
                new RegionResolver("us-east-1", "000000000000"), null, null,
                new SsmEventPublisher(eventBridge, MAPPER));
    }

    private static Map<String, String> labelDetail(String label, String fromVersion, String toVersion) {
        return Map.of("operation", "LabelParameterVersion", "name", "/events/a", "type", "String",
                "label", label, "fromVersion", fromVersion, "toVersion", toVersion);
    }

    private static void assertEvent(Map<String, Object> entry, String arn, Map<String, ?> detail)
            throws Exception {
        assertEquals("aws.ssm", entry.get("Source"));
        assertEquals("Parameter Store Change", entry.get("DetailType"));
        JsonNode expectedResources = MAPPER.valueToTree(List.of(arn));
        assertEquals(expectedResources, MAPPER.valueToTree(entry.get("Resources")));
        JsonNode expectedDetail = MAPPER.valueToTree(detail);
        assertEquals(expectedDetail, MAPPER.readTree((String) entry.get("Detail")));
    }

    private List<String> describedNames(List<ParameterStringFilter> filters, String region) {
        return ssmService.describeParameters(filters, region).stream().map(Parameter::getName).toList();
    }

    private static ParameterStringFilter filter(String key, String option, String... values) {
        return new ParameterStringFilter(key, option, List.of(values));
    }

    private void assertFilterError(String errorCode, ParameterStringFilter filter) {
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.describeParameters(List.of(filter), "us-east-1"));
        assertEquals(errorCode, ex.getErrorCode());
    }

    private static final String CALLER = "000000000000";
    private static final String OWNER = "100000008364";

    @Test
    void anAssociationOnASharedDocumentGivenByItsArnTakesANewDocumentVersion() {
        AccountAwareStorageBackend<List<String>> permissions = AccountAwareStorageBackend.inMemory(CALLER);
        AccountAwareStorageBackend<SsmDocument> documents = AccountAwareStorageBackend.inMemory(CALLER);
        documents.putForAccount(OWNER, "us-east-1::shared", ownerDocument("shared"));
        permissions.putForAccount(OWNER, "us-east-1::shared", List.of(CALLER));
        SsmService service = sharingService(permissions, documents);
        SsmAssociation association = service.createAssociation("arn:aws:ssm:us-east-1:" + OWNER + ":document/shared",
                null, null, "i-0123456789abcdef0", null, null, null, "us-east-1");

        SsmAssociation updated = service.updateAssociation(association.getAssociationId(), null, "1", null, null,
                null, null, null, null, "us-east-1");

        assertEquals("1", updated.getDocumentVersion());
    }

    @Test
    void aSharedDocumentGivenByAnArnOfAnotherPartitionDoesNotExist() {
        AccountAwareStorageBackend<List<String>> permissions = AccountAwareStorageBackend.inMemory(CALLER);
        AccountAwareStorageBackend<SsmDocument> documents = AccountAwareStorageBackend.inMemory(CALLER);
        documents.putForAccount(OWNER, "us-east-1::shared", ownerDocument("shared"));
        permissions.putForAccount(OWNER, "us-east-1::shared", List.of(CALLER));
        SsmService service = sharingService(permissions, documents);
        String otherPartition = "arn:aws-cn:ssm:us-east-1:" + OWNER + ":document/shared";

        AwsException e = assertThrows(AwsException.class, () -> service.createAssociation(otherPartition,
                null, null, "i-0123456789abcdef0", null, null, null, "us-east-1"));
        assertEquals("InvalidDocument", e.getErrorCode());
        assertFalse(service.reachedInItsAccount(otherPartition, CALLER));
    }

    @Test
    void aDocumentSharedBeforeStorageWasScopedByAccountIsStillShared() {
        InMemoryStorage<String, List<String>> permissions = new InMemoryStorage<>();
        InMemoryStorage<String, SsmDocument> documents = new InMemoryStorage<>();
        permissions.put("us-east-1::legacy", List.of(OWNER));
        documents.put("us-east-1::legacy", ownerDocument("legacy"));
        SsmService service = sharingService(new AccountAwareStorageBackend<>(permissions, null, CALLER),
                new AccountAwareStorageBackend<>(documents, null, CALLER));

        assertEquals(List.of(OWNER), service.documentSharedWith(CALLER, "legacy", "us-east-1"));
    }

    private static SsmService sharingService(StorageBackend<String, List<String>> permissions,
                                             StorageBackend<String, SsmDocument> documents) {
        return new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(), permissions, documents,
                new InMemoryStorage<>(), new InMemoryStorage<>(), 5, new RegionResolver("us-east-1", CALLER));
    }

    private static SsmDocument ownerDocument(String name) {
        SsmDocument document = new SsmDocument(name, "{}", "Command");
        document.setDocumentVersion(1);
        document.setVersions(new LinkedHashMap<>(Map.of("1", "{}")));
        return document;
    }
}
