package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.signer.SignerService;
import io.floci.aws.services.signer.model.SigningProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.DoubleNode;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SignerCfnProvisionerTest {

    private static final String PROFILE_ARN_PREFIX = "arn:aws:signer:eu-west-1:000000000000:/signing-profiles/";
    private static final String STUB_VERSION = "AbCdEfGhIj";

    private final SignerService signerService = mock(SignerService.class);
    private final SignerCfnProvisioner provisioner = new SignerCfnProvisioner(signerService);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    /**
     * A stand-in for the service's own upsert: it answers the identifiers the Signer API would, so the
     * assertions here stay about what the provisioner puts on the resource. That a stack-created
     * profile is readable through the API is asserted by
     * {@code CloudFormationLambdaCodeSigningIntegrationTest}.
     */
    @BeforeEach
    void stubService() {
        when(signerService.putSigningProfile(anyString(), anyString(), nullable(String.class),
                nullable(Integer.class), anyMap(), anyString()))
                .thenAnswer(inv -> {
                    String name = inv.getArgument(0);
                    String platformId = inv.getArgument(1);
                    String arn = PROFILE_ARN_PREFIX + name;
                    SigningProfile profile = new SigningProfile();
                    profile.setProfileName(name);
                    profile.setPlatformId(platformId);
                    profile.setProfileVersion(STUB_VERSION);
                    profile.setArn(arn);
                    profile.setProfileVersionArn(arn + "/" + STUB_VERSION);
                    return profile;
                });
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, "eu-west-1", "000000000000", "my-stack", priorPhysicalId);
    }

    private static StackResource profile() {
        StackResource r = new StackResource();
        r.setLogicalId("Profile");
        r.setResourceType("AWS::Signer::SigningProfile");
        r.setAttributes(new HashMap<>());
        return r;
    }

    private ObjectNode props(String profileName) {
        ObjectNode props = mapper.createObjectNode().put("PlatformId", "AWSLambda-SHA384-ECDSA");
        if (profileName != null) {
            props.put("ProfileName", profileName);
        }
        return props;
    }

    @Test
    void namedProfileRefsItsArnAndExposesEveryAttribute() {
        StackResource r = profile();

        provisioner.provision(r, props("my_profile"), ctx(null));

        String arn = PROFILE_ARN_PREFIX + "my_profile";
        String version = r.getAttributes().get("ProfileVersion");
        assertEquals(arn, r.getPhysicalId());
        assertEquals(arn, r.getAttributes().get("Arn"));
        assertEquals("my_profile", r.getAttributes().get("ProfileName"));
        assertTrue(version.matches("[A-Za-z0-9]{10}"), version);
        assertEquals(arn + "/" + version, r.getAttributes().get("ProfileVersionArn"));
    }

    @Test
    void unnamedProfileGetsTheLogicalIdAndARandomSuffix() {
        StackResource r = profile();

        provisioner.provision(r, props(null), ctx(null));

        String name = r.getAttributes().get("ProfileName");
        assertTrue(name.matches("Profile_[A-Za-z0-9]{12}"), name);
        assertEquals(PROFILE_ARN_PREFIX + name, r.getPhysicalId());
    }

    @Test
    void generatedNameStaysWithinTheProfileNameLimit() {
        StackResource r = profile();
        r.setLogicalId("L".repeat(80));

        provisioner.provision(r, props(null), ctx(null));

        String name = r.getAttributes().get("ProfileName");
        assertEquals(64, name.length());
        assertTrue(name.matches("L{51}_[A-Za-z0-9]{12}"), name);
    }

    @Test
    void updateWithTheSameCreateOnlyPropertiesKeepsTheProfile() {
        StackResource r = profile();
        provisioner.provision(r, props(null), ctx(null));
        Map<String, String> created = new HashMap<>(r.getAttributes());
        String physicalId = r.getPhysicalId();

        ObjectNode tagged = props(null);
        tagged.putArray("Tags").addObject().put("Key", "team").put("Value", "a");
        provisioner.provision(r, tagged, ctx(physicalId));

        assertEquals(physicalId, r.getPhysicalId());
        assertEquals(created, r.getAttributes());
    }

    @Test
    void changedPlatformReplacesAnUnnamedProfile() {
        StackResource r = profile();
        provisioner.provision(r, props(null), ctx(null));
        String physicalId = r.getPhysicalId();

        provisioner.provision(r, props(null).put("PlatformId", "Notation-OCI-SHA384-ECDSA"), ctx(physicalId));

        assertNotEquals(physicalId, r.getPhysicalId());
        assertTrue(r.getAttributes().get("ProfileName").matches("Profile_[A-Za-z0-9]{12}"));
    }

    @Test
    void changedValidityPeriodReplacesAnUnnamedProfile() {
        StackResource r = profile();
        provisioner.provision(r, props(null), ctx(null));
        String physicalId = r.getPhysicalId();

        ObjectNode changed = props(null);
        changed.putObject("SignatureValidityPeriod").put("Type", "DAYS").put("Value", 30);
        provisioner.provision(r, changed, ctx(physicalId));

        assertNotEquals(physicalId, r.getPhysicalId());
    }

    @Test
    void reorderedValidityPeriodKeysKeepTheProfile() {
        StackResource r = profile();
        ObjectNode created = props(null);
        created.putObject("SignatureValidityPeriod").put("Type", "DAYS").put("Value", 30);
        provisioner.provision(r, created, ctx(null));
        String physicalId = r.getPhysicalId();

        ObjectNode reordered = props(null);
        reordered.putObject("SignatureValidityPeriod").put("Value", 30).put("Type", "DAYS");
        reordered.putArray("Tags").addObject().put("Key", "team").put("Value", "a");
        provisioner.provision(r, reordered, ctx(physicalId));

        assertEquals(physicalId, r.getPhysicalId());
    }

    @Test
    void rollbackOfAReplacementRestoresThePriorProfile() {
        StackResource r = profile();
        provisioner.provision(r, props(null), ctx(null));
        Map<String, String> created = new HashMap<>(r.getAttributes());
        String physicalId = r.getPhysicalId();
        r = ProvisionContexts.provisionUpdate(provisioner, r, props(null).put("PlatformId", "Notation-OCI-SHA384-ECDSA"),
                ctx(physicalId));

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(physicalId, r.getPhysicalId());
        assertEquals(created, r.getAttributes());
    }

    @Test
    void rollbackOfAnInPlaceUpdateKeepsTheProfile() {
        StackResource r = profile();
        provisioner.provision(r, props(null), ctx(null));
        String physicalId = r.getPhysicalId();
        ObjectNode tagged = props(null);
        tagged.putArray("Tags").addObject().put("Key", "team").put("Value", "a");
        provisioner.provision(r, tagged, ctx(physicalId));

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(physicalId, r.getPhysicalId());
    }

    @Test
    void committedReplacementCleansUpTheDisplacedProfile() {
        StackResource r = profile();
        provisioner.provision(r, props(null), ctx(null));
        String physicalId = r.getPhysicalId();
        r = ProvisionContexts.provisionUpdate(provisioner, r, props(null).put("PlatformId", "Notation-OCI-SHA384-ECDSA"),
                ctx(physicalId));

        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(physicalId, provisioner.updateCleanupPhysicalId(r));
        assertTrue(provisioner.completeUpdate(r).complete());
        provisioner.clearUpdate(r);

        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void replacingACustomNamedProfileIsRefused() {
        StackResource r = profile();
        provisioner.provision(r, props("my_profile"), ctx(null));
        ObjectNode changed = props("my_profile").put("PlatformId", "Notation-OCI-SHA384-ECDSA");

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(r, changed, ctx(r.getPhysicalId())));

        assertEquals("ValidationError", e.getErrorCode());
    }

    @Test
    void missingPlatformIdIsRejected() {
        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(profile(), mapper.createObjectNode(), ctx(null)));

        assertEquals("ValidationError", e.getErrorCode());
    }

    @Test
    void unknownPlatformIdIsRejected() {
        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(profile(), props(null).put("PlatformId", "AWSIoT"), ctx(null)));

        assertEquals("ValidationError", e.getErrorCode());
    }

    @Test
    void validityPeriodWithoutAKnownTypeAndAValueIsRejectedAsSignerRejectsIt() throws Exception {
        String noType = "Signature validity period type must be one of [DAYS, MONTHS, YEARS]";
        Map<String, String> cases = Map.of(
                "{\"Type\": \"WEEKS\", \"Value\": 30}", noType,
                "{}", noType,
                "{\"Value\": 999999}", noType,
                "{\"Type\": \"DAYS\"}", "Signature validity period value must be greater than 0.");
        for (Map.Entry<String, String> period : cases.entrySet()) {
            ObjectNode props = props(null);
            props.set("SignatureValidityPeriod", mapper.readTree(period.getKey()));

            AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(profile(), props, ctx(null)),
                    period.getKey());

            assertEquals("ValidationError", e.getErrorCode(), period.getKey());
            assertEquals(period.getValue(), e.getMessage(), period.getKey());
        }
    }

    @Test
    void validityPeriodOutsideTheSignerLimitsIsRejected() {
        for (String period : List.of("DAYS:0", "DAYS:4106", "MONTHS:136", "YEARS:12")) {
            ObjectNode props = props(null);
            props.putObject("SignatureValidityPeriod").put("Type", period.split(":")[0])
                    .put("Value", Integer.parseInt(period.split(":")[1]));

            AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(profile(), props, ctx(null)),
                    period);

            assertEquals("ValidationError", e.getErrorCode(), period);
        }
    }

    @Test
    void validityPeriodValueThatIsNotAnIntegerIsRejected() {
        for (JsonNode value : List.<JsonNode>of(DoubleNode.valueOf(11.5), BooleanNode.TRUE,
                LongNode.valueOf(99_999_999_999L))) {
            ObjectNode props = props(null);
            props.putObject("SignatureValidityPeriod").put("Type", "YEARS").set("Value", value);

            AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(profile(), props, ctx(null)),
                    value.toString());

            assertEquals("ValidationError", e.getErrorCode(), value.toString());
        }
    }

    @Test
    void validityPeriodAtTheSignerLimitIsAccepted() {
        ObjectNode props = props(null);
        props.putObject("SignatureValidityPeriod").put("Type", "YEARS").put("Value", 11);

        provisioner.provision(profile(), props, ctx(null));
    }

    @Test
    void profileNameOutsideThePatternIsRejected() {
        for (String name : List.of("thiink-signing-profile", "", " ")) {
            AwsException e = assertThrows(AwsException.class,
                    () -> provisioner.provision(profile(), props(name), ctx(null)), "'" + name + "'");

            assertEquals("ValidationError", e.getErrorCode(), "'" + name + "'");
        }
    }

    @Test
    void provisionCreatesTheProfileThroughTheSignerService() {
        ObjectNode props = props("my_profile");
        props.putObject("SignatureValidityPeriod").put("Type", "DAYS").put("Value", 30);
        props.putArray("Tags").addObject().put("Key", "team").put("Value", "a");

        provisioner.provision(profile(), props, ctx(null));

        verify(signerService).putSigningProfile("my_profile", "AWSLambda-SHA384-ECDSA",
                "DAYS", Integer.valueOf(30), Map.of("team", "a"), "eu-west-1");
    }

    @Test
    void tagsOnlyUpdateReplacesTheTagsInsteadOfMintingAVersion() {
        StackResource r = profile();
        provisioner.provision(r, props("my_profile"), ctx(null));

        ObjectNode tagged = props("my_profile");
        tagged.putArray("Tags").addObject().put("Key", "team").put("Value", "a");
        provisioner.provision(r, tagged, ctx(r.getPhysicalId()));

        verify(signerService).replaceTags("my_profile", Map.of("team", "a"), "eu-west-1");
        verify(signerService, times(1)).putSigningProfile(anyString(), anyString(),
                any(), any(), anyMap(), anyString());
    }

    @Test
    void deleteCancelsTheProfileThePhysicalIdNames() {
        String arn = PROFILE_ARN_PREFIX + "my_profile";

        provisioner.delete("AWS::Signer::SigningProfile", arn, "eu-west-1");

        verify(signerService).cancelSigningProfile("my_profile", "eu-west-1");
    }

    @Test
    void aStringValidityPeriodReachesTheServiceAsANumber() {
        ObjectNode props = props("my_profile");
        props.putObject("SignatureValidityPeriod").put("Type", "DAYS").put("Value", "135");

        provisioner.provision(profile(), props, ctx(null));

        verify(signerService).putSigningProfile(eq("my_profile"), eq("AWSLambda-SHA384-ECDSA"),
                eq("DAYS"), eq(Integer.valueOf(135)), anyMap(), eq("eu-west-1"));
    }

    @Test
    void aStackCannotTakeOverASigningProfileItDidNotCreate() {
        when(signerService.findSigningProfile("my_profile", "eu-west-1"))
                .thenReturn(Optional.of(new SigningProfile()));

        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.provision(profile(), props("my_profile"), ctx(null)));

        assertEquals("ValidationError", e.getErrorCode());
        verify(signerService, never()).putSigningProfile(anyString(), anyString(),
                any(), any(), anyMap(), anyString());
    }

    @Test
    void aTagsOnlyUpdateAdoptsAProfileThatPredatesTheService() throws Exception {
        StackResource r = profile();
        r.setPhysicalId(PROFILE_ARN_PREFIX + "legacy");
        r.getAttributes().put("Arn", PROFILE_ARN_PREFIX + "legacy");
        r.getAttributes().put("ProfileName", "legacy");
        r.getAttributes().put("ProfileVersion", "abcdefghij");
        r.getAttributes().put("FlociSigningProfileCreateOnly",
                "AWSLambda-SHA384-ECDSA|legacy|DAYS|30");
        when(signerService.findSigningProfile("legacy", "eu-west-1")).thenReturn(Optional.empty());

        ObjectNode props = props("legacy");
        props.putObject("SignatureValidityPeriod").put("Type", "DAYS").put("Value", 30);
        props.putArray("Tags").addObject().put("Key", "team").put("Value", "a");
        provisioner.provision(r, props, ctx(r.getPhysicalId()));

        verify(signerService).adoptSigningProfile("legacy", "AWSLambda-SHA384-ECDSA", "abcdefghij",
                "DAYS", Integer.valueOf(30), "eu-west-1");
        verify(signerService).replaceTags(eq("legacy"), eq(Map.of("team", "a")), eq("eu-west-1"));
    }

    @Test
    void rollbackOfATagsOnlyUpdateRestoresThePreviousTags() {
        StackResource r = profile();
        provisioner.provision(r, props("my_profile"), ctx(null));

        when(signerService.findSigningProfile("my_profile", "eu-west-1"))
                .thenReturn(Optional.of(profileWithTags(Map.of("env", "old"))));
        ObjectNode tagged = props("my_profile");
        tagged.putArray("Tags").addObject().put("Key", "team").put("Value", "a");
        provisioner.provision(r, tagged, ctx(r.getPhysicalId()));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(signerService).replaceTags("my_profile", Map.of("env", "old"), "eu-west-1");
        assertFalse(r.getAttributes().containsKey("FlociSigningProfilePriorTags"));
    }

    @Test
    void aTagsUpdateThatChangesNothingLeavesNoSnapshot() {
        StackResource r = profile();
        provisioner.provision(r, props("my_profile"), ctx(null));

        when(signerService.findSigningProfile("my_profile", "eu-west-1"))
                .thenReturn(Optional.of(profileWithTags(Map.of("env", "same"))));
        ObjectNode tagged = props("my_profile");
        tagged.putArray("Tags").addObject().put("Key", "env").put("Value", "same");
        provisioner.provision(r, tagged, ctx(r.getPhysicalId()));

        assertFalse(r.getAttributes().containsKey("FlociSigningProfilePriorTags"));
        verify(signerService, never())
                .replaceTags(anyString(), anyMap(), anyString());
    }

    @Test
    void intrinsicTagValuesAreResolvedBeforeTheyReachTheService() throws Exception {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            if (node != null && node.isObject() && node.has("Fn::Sub")) {
                return mapper.getNodeFactory().textNode("resolved-" + node.path("Fn::Sub").asString());
            }
            return node;
        });
        ProvisionContext context =
                new ProvisionContext(engine, "eu-west-1", "000000000000", "my-stack", null);
        ObjectNode props = props("my_profile");
        props.putArray("Tags").addObject()
                .put("Key", "team")
                .set("Value", mapper.readTree("{\"Fn::Sub\":\"platform\"}"));

        provisioner.provision(profile(), props, context);

        verify(signerService).putSigningProfile(eq("my_profile"), eq("AWSLambda-SHA384-ECDSA"),
                any(), any(), eq(Map.of("team", "resolved-platform")), eq("eu-west-1"));
    }

    private static SigningProfile profileWithTags(Map<String, String> tags) {
        SigningProfile profile = new SigningProfile();
        profile.setProfileName("my_profile");
        profile.setPlatformId("AWSLambda-SHA384-ECDSA");
        profile.setProfileVersion("AbCdEfGhIj");
        profile.setTags(new LinkedHashMap<>(tags));
        return profile;
    }
}
