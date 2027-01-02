package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.amplifygen3.model.Gen3Environment.Variable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Gen3AuthSettingsTest {

    private static final String SSO = "{\"providerId\":\"acme-sso\",\"name\":\"Acme SSO\",\"clientId\":\"a\","
            + "\"clientSecret\":\"${env:SECRET}\",\"discoveryUrl\":\"https://a.test/config\"}";
    private static final Map<String, Variable> VARIABLES = Map.of(
            "SECRET", new Variable("s", "SENSITIVE", "BACKEND", null),
            "PLAIN", new Variable("p", "PLAINTEXT", "BACKEND", null));
    private static final String URL = "http://b.test:4566";
    private static final JsonNode STORED = StringNode.valueOf("{\"appName\":\"Stored\"}");

    @Test
    void theBlockOfTheEnvironmentComesFirstThenThatOfTheFileThenWhatIsStored() {
        String file = """
                {
                  // A comment.
                  "backend": {"auth": {"appName": "Root"}},
                  "env": {"production": {"backend": {"auth": {"appName": "Own"}}}}
                }
                """;
        assertEquals("{\"appName\":\"Own\"}", sent(file, "production"));
        assertEquals("{\"appName\":\"Root\"}", sent(file, "preview"));
        assertEquals("{\"appName\":\"Stored\"}", sent("{}", "preview"));
        assertEquals("{}", sent("{\"backend\":{\"auth\":{}}}", "preview"));
        assertNull(Gen3AuthSettings.sent(Optional.empty(), "preview", null, Map.of()));
    }

    @Test
    void anEmptyDocumentGoesBackToTheDefaults() {
        assertEquals("{}", Gen3AuthSettings.sent(Optional.empty(), "preview", StringNode.valueOf("{}"), Map.of()));
        assertTrue(enabled("{}"));
        assertTrue(enabled(null));
        // A block that sets anything replaces them whole.
        assertFalse(enabled("{\"appName\":\"Shop\"}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"appname\":\"Shop\"}",
        "{\"session\":{\"expiresIn\":10}}",
        "{\"emailAndPassword\":{\"minPasswordLength\":12,\"maxPasswordLength\":10}}",
        "{\"emailVerification\":{\"sendOnSignIn\":true}}",
        "{\"emailAndPassword\":{\"enabled\":true,\"requireEmailVerification\":true},"
                + "\"emailVerification\":{\"sendOnSignUp\":false,\"sendOnSignIn\":false}}",
        "{\"socialProviders\":{\"google\":{\"clientId\":\"a\",\"clientSecret\":\"plain\"}}}",
        "{\"socialProviders\":{\"google\":{\"clientId\":\"a\",\"clientSecret\":\"${env:PLAIN}\"}}}",
        "{\"socialProviders\":{\"google\":{\"clientId\":\"a\",\"clientSecret\":\"${env:NONE}\"}}}",
        "{\"plugins\":{\"genericOAuth\":{\"providers\":[{\"providerId\":\"a\",\"clientId\":\"a\","
                + "\"clientSecret\":\"${env:SECRET}\",\"tokenUrl\":\"https://a.test/token\"}]}}}",
        "{\"plugins\":{\"passkey\":{\"enabled\":true,\"origins\":[\"https://a.test\",\"https://b.test\"]}}}",
        "{\"plugins\":{\"passkey\":{\"enabled\":true,\"origins\":[\"https://*.amplify.app\"]}}}",
        "{\"plugins\":{\"genericOAuth\":{\"providers\":[" + SSO + "," + SSO + "]}}}"})
    void settingsThatCannotBeUsedAreRefused(String auth) {
        assertThrows(IllegalArgumentException.class, () -> check(auth));
    }

    @ParameterizedTest
    @ValueSource(strings = {"  ", "no JSON", "[]"})
    void aStoredDocumentThatIsNoObjectIsRefused(String document) {
        assertThrows(IllegalArgumentException.class, () -> Gen3AuthSettings.sent(Optional.empty(), "preview",
                StringNode.valueOf(document), Map.of()));
    }

    @Test
    void aSecretIsAReferenceToASecretVariable() {
        check("{\"socialProviders\":{\"google\":{\"clientId\":\"a\",\"clientSecret\":\"${env:SECRET}\"}}}");
    }

    @Test
    void theProvidersAreNamedAndTheirSecretsTakenFromTheDeployment() {
        String auth = "{\"socialProviders\":{\"twitter\":{\"clientId\":\"a\",\"clientSecret\":\"${env:SECRET}\"}},"
                + "\"plugins\":{\"genericOAuth\":{\"providers\":[" + SSO + "]}}}";
        check(auth);
        JsonNode methods = Gen3AuthSettings.methods(Gen3AuthSettings.of(auth), URL);
        assertEquals("[{\"id\":\"twitter\",\"name\":\"X (Twitter)\"}]", methods.path("social").toString());
        assertEquals("[{\"id\":\"acme-sso\",\"name\":\"Acme SSO\"}]", methods.path("oauth").toString());
        assertEquals(Map.of("SECRET", "s"), Gen3AuthSettings.secrets(auth, VARIABLES));
        assertEquals(Map.of(), Gen3AuthSettings.secrets("{}", VARIABLES));
    }

    @Test
    void accountsAreLinkedOnlyWhenTheSettingsSaySo() {
        assertEquals("{\"accountLinking\":{\"enabled\":false}}", accounts("{}"));
        assertEquals("{\"accountLinking\":{\"enabled\":true,\"trustedProviders\":[\"google\"]}}", accounts(
                "{\"account\":{\"accountLinking\":{\"enabled\":true,\"trustedProviders\":[\"google\"]}}}"));
    }

    private static String accounts(String auth) {
        return Gen3AuthSettings.options(Gen3AuthSettings.of(auth), "http://b.test").path("account").toString();
    }

    @ParameterizedTest
    @CsvSource({"https://*.example.com, true", "https://*--shop.amplify.app, true", "myapp://callback, true",
        "https://*.amplify.app, false", "https://*, false", "https://*.com, false", "https://*example.com, false",
        "https://*.0.0.1, false"})
    void aWildcardCannotTrustHostsOfOthers(String origin, boolean allowed) {
        String auth = "{\"trustedOrigins\":[\"" + origin + "\"]}";
        if (allowed) {
            check(auth);
        } else {
            assertThrows(IllegalArgumentException.class, () -> check(auth));
        }
    }

    @ParameterizedTest
    @CsvSource({"http://app.test:5173, true", "https://a.b.example.com, true", "https://example.com, false",
        "https://a.example.com.evil.net, false", "https://app.test:5173, false"})
    void anOriginMatchesAWholeEntry(String origin, boolean trusted) {
        JsonNode settings = Gen3AuthSettings.of(
                "{\"trustedOrigins\":[\"http://app.test:5173\",\"https://*.example.com\"]}");
        assertEquals(trusted, Gen3AuthSettings.trusts(settings, origin));
    }

    @Test
    void theCookiesAreLockedToTheHostOverHttpsOnly() {
        assertEquals("amplifygen3", cookies("{}", "http://b.test").path("cookiePrefix").stringValue());

        JsonNode https = cookies("{\"advanced\":{\"defaultCookieAttributes\":{\"sameSite\":\"None\"}}}",
                "https://b.test");
        assertEquals("__Host-amplifygen3", https.path("cookiePrefix").stringValue());
        assertTrue(https.at("/defaultCookieAttributes/secure").booleanValue());
        assertEquals("none", https.at("/defaultCookieAttributes/sameSite").stringValue());

        JsonNode shared = cookies(
                "{\"advanced\":{\"crossSubDomainCookies\":{\"enabled\":true,\"domain\":\".b.test\"}}}",
                "https://a.b.test");
        assertEquals("amplifygen3", shared.path("cookiePrefix").stringValue());
        assertTrue(shared.path("useSecureCookies").booleanValue());
        assertEquals(".b.test", shared.at("/crossSubDomainCookies/domain").stringValue());
    }

    @Test
    void aSignInScreenLearnsTheMethods() {
        JsonNode methods = Gen3AuthSettings.methods(Gen3AuthSettings.of(
                "{\"emailAndPassword\":{\"enabled\":true,\"disableSignUp\":true,\"minPasswordLength\":12}}"), URL);
        assertTrue(methods.at("/emailAndPassword/enabled").booleanValue());
        assertFalse(methods.at("/emailAndPassword/signUp").booleanValue());
        assertEquals(12, methods.at("/emailAndPassword/minPasswordLength").intValue());
        assertEquals(128, methods.at("/emailAndPassword/maxPasswordLength").intValue());
    }

    @Test
    void thePasswordNeedsAnEmailOnlyWhenTheSettingsSaySo() {
        JsonNode required = Gen3AuthSettings.of("{\"emailAndPassword\":{\"enabled\":true,"
                + "\"requireEmailVerification\":true},\"plugins\":{\"magicLink\":{\"enabled\":true,\"expiresIn\":600},"
                + "\"emailOtp\":{\"enabled\":false}}}");
        JsonNode options = Gen3AuthSettings.options(required, "http://b.test");
        assertTrue(options.at("/emailVerification/sendOnSignIn").booleanValue());
        assertTrue(options.at("/emailAndPassword/revokeSessionsOnPasswordReset").booleanValue());
        assertEquals("{\"magicLink\":{\"enabled\":true,\"expiresIn\":600}}",
                Gen3AuthSettings.plugins(required, URL).toString());
        JsonNode methods = Gen3AuthSettings.methods(required, URL);
        assertTrue(methods.at("/emailAndPassword/verificationEmailOnSignUp").booleanValue());
        assertTrue(methods.path("magicLink").booleanValue());
        assertFalse(methods.path("emailOtp").booleanValue());
        assertEquals(22, methods.path("locales").size());

        assertFalse(Gen3AuthSettings.options(Gen3AuthSettings.of("{}"), "http://b.test")
                .at("/emailVerification/sendOnSignIn").booleanValue());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
        "{}|-|b.test|http://b.test:4566|false",
        "{}|test|test|http://b.test:4566|true",
        "{\"trustedOrigins\":[\"https://A.test:443/\",\"https://*.b.test\",\"shop://in\"]}"
                + "|-|a.test|https://a.test|true",
        "{\"trustedOrigins\":[\"https://a.test\",\"https://a.test:81\"]}"
                + "|-|a.test|https://a.test,https://a.test:81|true",
        "{\"trustedOrigins\":[\"https://a.c.test\",\"https://b.c.test\"]}"
                + "|c.test|c.test|https://a.c.test,https://b.c.test|true"})
    void aPasskeyBelongsToTheSiteOfTheSettingsOrElseToTheBackend(String auth, String rpId, String host,
                                                                 String origins, boolean set) {
        ObjectNode settings = Gen3AuthSettings.of(auth).deepCopy();
        ObjectNode passkey = settings.putObject("plugins").putObject("passkey").put("enabled", true);
        if (rpId != null) {
            passkey.put("rpId", rpId);
        }
        check(settings.toString());
        JsonNode party = Gen3AuthSettings.methods(settings, URL).path("passkeyRelyingParty");
        assertEquals(host, party.path("rpId").stringValue());
        assertEquals(List.of(origins.split(",")), JsonNodes.asTexts(party.path("origins")));
        JsonNode plugin = Gen3AuthSettings.plugins(settings, URL).path("passkey");
        assertEquals(host, plugin.path("rpId").stringValue());
        assertEquals(set, plugin.has("origins"));
    }

    @Test
    void theSecondStepTakesAnEmailedCodeOnlyWhenTheSettingsSaySo() {
        assertEquals("{\"totp\":false,\"emailOtp\":false}", second("{\"otp\":{\"enabled\":true}}"));
        assertEquals("{\"totp\":true,\"emailOtp\":false}", second("{\"enabled\":true}"));
        assertEquals("{\"totp\":true,\"emailOtp\":true}", second("{\"enabled\":true,\"otp\":{\"enabled\":true}}"));
    }

    private static String second(String twoFactor) {
        return Gen3AuthSettings.methods(Gen3AuthSettings.of("{\"plugins\":{\"twoFactor\":" + twoFactor + "}}"), URL)
                .path("twoFactor").toString();
    }

    private static JsonNode cookies(String document, String url) {
        return Gen3AuthSettings.options(Gen3AuthSettings.of(document), url).path("advanced");
    }

    private static boolean enabled(String document) {
        return Gen3AuthSettings.of(document).at("/emailAndPassword/enabled").asBoolean(false);
    }

    private static String sent(String file, String environment) {
        return Gen3AuthSettings.sent(Optional.of(file), environment, STORED, Map.of());
    }

    private static void check(String auth) {
        Gen3AuthSettings.sent(Optional.of("{\"backend\":{\"auth\":" + auth + "}}"), "preview", null,
                VARIABLES);
    }
}
