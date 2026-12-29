package io.floci.aws.services.amplifygen3;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.PathType;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.amplifygen3.model.Gen3Environment.Variable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The settings of the sign-in of a backend, the {@code backend.auth} block of an {@code amplify.jsonc} (Amplify User
 * Guide, "Auth configuration").
 */
final class Gen3AuthSettings {

    private static final String SCHEMA = "amplifygen3/auth-config.schema.json";
    /** A secret variable of the environment, the only form a secret has. */
    static final Pattern REFERENCE = Pattern.compile("\\$\\{env:([A-Za-z_][A-Za-z0-9_]*)}");
    private static final Pattern WILDCARD_ORIGIN = Pattern.compile("[^:]+://([^/:]*\\*[^/:]*)(?::[^/]*)?(?:/.*)?");
    /** The sites of one app, the only wildcard over the domain that all apps share. */
    private static final Pattern OWN_SITES = Pattern.compile("\\*--[a-z0-9-]+\\.amplify\\.app");
    private static final int MIN_PASSWORD = 8;
    private static final int MAX_PASSWORD = 128;
    /** The name of an app that has set none. */
    static final String APP_NAME = "App";
    private static final String COOKIE_PREFIX = "amplifygen3";
    /** The names of the social providers by their keys (Amplify User Guide, "Provider settings"). */
    private static final Map<String, String> SOCIAL = Map.ofEntries(Map.entry("cognito", "Amazon Cognito"),
            Map.entry("apple", "Apple"), Map.entry("microsoft", "Microsoft"), Map.entry("discord", "Discord"),
            Map.entry("facebook", "Facebook"), Map.entry("github", "GitHub"), Map.entry("google", "Google"),
            Map.entry("linkedin", "LinkedIn"), Map.entry("slack", "Slack"), Map.entry("spotify", "Spotify"),
            Map.entry("twitter", "X (Twitter)"));

    private Gen3AuthSettings() {
    }

    /**
     * The settings a deployment sends to its branch, or null when it leaves those of the branch as they are: the block
     * of the environment, or else that of the file, or else what is stored on the environment.
     *
     * @param file   the {@code amplify.jsonc}, or empty for none
     * @param stored the JSON document on the environment, or null
     * @throws IllegalArgumentException for settings Amplify cannot use, with the reason
     */
    static String sent(Optional<String> file, String environmentName, JsonNode stored,
                       Map<String, Variable> variables) {
        JsonNode config = file.map(Gen3SiteRules::read).orElseGet(AmplifyGen3Service::object);
        JsonNode auth = config.path("env").path(environmentName).path("backend").path("auth");
        if (auth.isMissingNode()) {
            auth = config.path("backend").path("auth");
        }
        if (auth.isMissingNode()) {
            if (stored == null) {
                return null;
            }
            auth = Gen3SiteRules.read(stored.stringValue());
        }
        check(auth, variables);
        return auth.toString();
    }

    private static void check(JsonNode auth, Map<String, Variable> variables) {
        String problems = Schema.problems(auth.toString());
        if (!problems.isEmpty()) {
            throw invalid(problems);
        }
        JsonNode password = auth.path("emailAndPassword");
        if (password.path("minPasswordLength").asInt(MIN_PASSWORD)
                > password.path("maxPasswordLength").asInt(MAX_PASSWORD)) {
            throw invalid("emailAndPassword.minPasswordLength is more than maxPasswordLength");
        }
        boolean required = password.path("requireEmailVerification").asBoolean(false);
        JsonNode verification = auth.path("emailVerification");
        if (!required && verification.path("sendOnSignIn").asBoolean(false)) {
            throw invalid("emailVerification.sendOnSignIn needs emailAndPassword.requireEmailVerification");
        }
        if (required && password.path("enabled").asBoolean(false)
                && !verification.path("sendOnSignUp").asBoolean(true)
                && !verification.path("sendOnSignIn").asBoolean(true)) {
            throw invalid("emailVerification.sendOnSignUp and sendOnSignIn cannot both be false while"
                    + " emailAndPassword.requireEmailVerification is true");
        }
        checkOrigins("trustedOrigins", auth.path("trustedOrigins"));
        checkOrigins("plugins.passkey.origins", auth.path("plugins").path("passkey").path("origins"));
        if (isOn(auth, "passkey")) {
            RelyingParty.of(auth, null);
        }
        checkProviders(auth.path("plugins").path("genericOAuth").path("providers"));
        Matcher reference = REFERENCE.matcher(auth.toString());
        while (reference.find()) {
            Variable variable = variables.get(reference.group(1));
            if (variable == null || !"SENSITIVE".equals(variable.type()) || variable.value() == null
                    || variable.value().isEmpty()) {
                throw invalid(reference.group() + " names no secret variable of the environment");
            }
        }
    }

    /**
     * Refuses a wildcard over addresses or hosts of others. Floci has no list of public suffixes, so it does not
     * notice one of those.
     */
    private static void checkOrigins(String setting, JsonNode origins) {
        for (String origin : JsonNodes.asTexts(origins)) {
            Matcher wildcard = WILDCARD_ORIGIN.matcher(origin.toLowerCase(Locale.ROOT));
            if (!wildcard.matches()) {
                continue;
            }
            String host = wildcard.group(1);
            String domain = host.substring(host.lastIndexOf('*') + 1);
            boolean own = domain.startsWith(".") && domain.indexOf('.', 1) > 0
                    && !domain.matches(".*\\.[0-9]+") && !domain.endsWith(".amplify.app");
            if (!own && !OWN_SITES.matcher(host).matches()) {
                throw invalid(setting + ": " + origin + " trusts hosts of others");
            }
        }
    }

    private static void checkProviders(JsonNode providers) {
        Set<String> ids = new HashSet<>();
        for (JsonNode provider : providers) {
            String id = provider.path("providerId").stringValue("");
            if (!ids.add(id)) {
                throw invalid("plugins.genericOAuth has two providers " + id);
            }
            if (!provider.has("discoveryUrl") && !(provider.has("authorizationUrl") && provider.has("tokenUrl"))) {
                throw invalid("the provider " + id + " has neither a discoveryUrl nor both an authorizationUrl"
                        + " and a tokenUrl");
            }
        }
    }

    /** The values of the variables that the providers of {@code document} name as their secrets, by their keys. */
    static Map<String, String> secrets(String document, Map<String, Variable> variables) {
        JsonNode settings = of(document);
        Map<String, String> secrets = new HashMap<>();
        Matcher reference = REFERENCE.matcher(settings.path("socialProviders").toString()
                + settings.path("plugins").path("genericOAuth"));
        while (reference.find()) {
            Variable variable = variables.get(reference.group(1));
            if (variable != null && variable.value() != null) {
                secrets.put(reference.group(1), variable.value());
            }
        }
        return secrets;
    }

    private static IllegalArgumentException invalid(String problem) {
        return new IllegalArgumentException("backend.auth is not valid: " + problem);
    }

    /** The settings of a branch. One that no deployment has sent any to has the defaults, as an empty block has. */
    static ObjectNode of(String document) {
        JsonNode settings = document == null ? AmplifyGen3Service.object() : Gen3SiteRules.read(document);
        ObjectNode own = settings.deepCopy().asObject();
        if (own.isEmpty()) {
            own.putObject("emailAndPassword").put("enabled", true);
        }
        return own;
    }

    /** Whether a browser may ask from {@code origin} because of {@code trustedOrigins}. */
    static boolean trusts(JsonNode settings, String origin) {
        return JsonNodes.asTexts(settings.path("trustedOrigins")).stream()
                .anyMatch(entry -> Pattern.matches(List.of(entry.split("\\*", -1)).stream().map(Pattern::quote)
                        .collect(Collectors.joining(".+")), origin));
    }

    private static boolean isOn(JsonNode settings, String plugin) {
        return settings.path("plugins").path(plugin).path("enabled").asBoolean(false);
    }

    /**
     * Whether the page may send the browser on to {@code page}, an address on the web or one of a mobile app. An entry
     * for an app need not name a host, and then any will do.
     */
    static boolean trustsPage(JsonNode settings, String page) {
        URI target = URI.create(page);
        if (target.getScheme() == null || target.getRawPath() == null) {
            return false;
        }
        if (target.getScheme().matches("(?i)https?")) {
            return trusts(settings, RelyingParty.origin(page));
        }
        return JsonNodes.asTexts(settings.path("trustedOrigins")).stream().filter(entry -> !entry.contains("*"))
                .map(URI::create).anyMatch(entry -> target.getScheme().equalsIgnoreCase(entry.getScheme())
                        && (entry.getRawAuthority() == null
                                || entry.getRawAuthority().equalsIgnoreCase(target.getRawAuthority()))
                        && (target.normalize().getRawPath() + "/").startsWith(
                                entry.getRawPath().replaceFirst("/$", "") + "/"));
    }

    static boolean servesPage(JsonNode settings) {
        return settings.path("platform").path("hostedUi").path("enabled").asBoolean(false);
    }

    static String appName(JsonNode settings) {
        return settings.path("appName").stringValue(APP_NAME);
    }

    /** Whether a page of the backend itself can ask for a passkey. */
    static boolean takesPasskeysOn(JsonNode settings, String url) {
        if (!isOn(settings, "passkey")) {
            return false;
        }
        RelyingParty party = RelyingParty.of(settings, url);
        String host = URI.create(url).getHost();
        return party.origins().contains(RelyingParty.origin(url))
                && (host.equals(party.rpId()) || host.endsWith("." + party.rpId()));
    }

    /**
     * The plugins of Better Auth that the settings turn on, without the providers.
     *
     * @param url that of the backend
     */
    static ObjectNode plugins(JsonNode settings, String url) {
        ObjectNode plugins = AmplifyGen3Service.object();
        for (String name : List.of("magicLink", "emailOtp", "twoFactor")) {
            if (isOn(settings, name)) {
                plugins.set(name, settings.path("plugins").path(name).deepCopy());
            }
        }
        if (isOn(settings, "passkey")) {
            RelyingParty party = RelyingParty.of(settings, url);
            ObjectNode passkey = plugins.putObject("passkey").put("rpId", party.rpId());
            if (party.isSet()) {
                party.origins().forEach(passkey.putArray("origins")::add);
            }
        }
        return plugins;
    }

    /**
     * Where passkeys work (Amplify User Guide, "Set the passkey domain and origins").
     *
     * @param isSet whether the settings say so, and it is not just where the backend is
     */
    private record RelyingParty(String rpId, List<String> origins, boolean isSet) {

        /** @param url that of the backend, or null to only check the settings */
        static RelyingParty of(JsonNode settings, String url) {
            JsonNode passkey = settings.path("plugins").path("passkey");
            String rpId = passkey.path("rpId").stringValue(null);
            List<String> exact = exact(passkey.path("origins"));
            if (exact.isEmpty()) {
                exact = exact(settings.path("trustedOrigins"));
            }
            boolean isSet = rpId != null || !exact.isEmpty();
            if (exact.isEmpty() && url != null) {
                exact = List.of(origin(url));
            }
            List<String> hosts = exact.stream().map(origin -> URI.create(origin).getHost()).distinct().toList();
            if (rpId == null && hosts.size() > 1) {
                throw invalid("plugins.passkey needs an rpId, since its origins are on more than one host: "
                        + String.join(", ", hosts));
            }
            return new RelyingParty(rpId != null || hosts.isEmpty() ? rpId : hosts.getFirst(), exact, isSet);
        }

        /** Those a browser can be on, which leaves out the address of a mobile app. */
        private static List<String> exact(JsonNode origins) {
            return JsonNodes.asTexts(origins).stream().filter(origin -> !origin.contains("*")
                    && origin.toLowerCase(Locale.ROOT).matches("https?://.*")).map(RelyingParty::origin).distinct()
                    .toList();
        }

        /** The origin as a browser names it. */
        private static String origin(String url) {
            URI uri = URI.create(url.toLowerCase(Locale.ROOT));
            if (uri.getHost() == null) {
                throw invalid(url + " is no origin");
            }
            int usual = uri.getScheme().equals("https") ? 443 : 80;
            return uri.getScheme() + "://" + uri.getHost()
                    + (uri.getPort() == -1 || uri.getPort() == usual ? "" : ":" + uri.getPort());
        }
    }

    /**
     * The options of Better Auth for the settings, most of which have its names, without the providers, which
     * {@link Gen3AuthProviders} adds.
     *
     * @param url that of the backend
     */
    static ObjectNode options(JsonNode settings, String url) {
        ObjectNode options = AmplifyGen3Service.object();
        options.put("appName", appName(settings));
        for (String same : List.of("trustedOrigins", "emailAndPassword", "emailVerification", "session", "user")) {
            if (settings.has(same)) {
                options.set(same, settings.get(same).deepCopy());
            }
        }
        boolean required = settings.path("emailAndPassword").path("requireEmailVerification").asBoolean(false);
        options.withObjectProperty("emailAndPassword").put("revokeSessionsOnPasswordReset", true);
        ObjectNode verification = options.withObjectProperty("emailVerification");
        if (!verification.has("sendOnSignIn")) {
            verification.put("sendOnSignIn", required);
        }
        JsonNode linking = settings.path("account").path("accountLinking");
        ObjectNode accounts = options.putObject("account").putObject("accountLinking");
        accounts.put("enabled", linking.path("enabled").asBoolean(false));
        if (linking.has("trustedProviders")) {
            accounts.set("trustedProviders", linking.get("trustedProviders").deepCopy());
        }
        boolean secure = url.startsWith("https:");
        JsonNode sent = settings.path("advanced");
        JsonNode shared = sent.path("crossSubDomainCookies");
        boolean acrossHosts = shared.path("enabled").asBoolean(false);
        ObjectNode advanced = options.putObject("advanced");
        ObjectNode cookie = advanced.putObject("defaultCookieAttributes");
        JsonNode attributes = sent.path("defaultCookieAttributes");
        cookie.put("sameSite", attributes.path("sameSite").stringValue("Lax").toLowerCase(Locale.ROOT));
        if (attributes.path("partitioned").asBoolean(false)) {
            cookie.put("partitioned", true);
        }
        // A browser keeps a cookie with either prefix over HTTPS only, and __Host- for none with a domain.
        advanced.put("useSecureCookies", secure && acrossHosts);
        advanced.put("cookiePrefix", (secure && !acrossHosts ? "__Host-" : "") + COOKIE_PREFIX);
        if (secure) {
            cookie.put("secure", true);
        }
        if (acrossHosts) {
            advanced.set("crossSubDomainCookies", shared.deepCopy());
        }
        return options;
    }

    /** What {@code GET /auth/methods} tells a sign-in screen, in the form the client SDK documents. */
    static ObjectNode methods(JsonNode settings, String url) {
        ObjectNode methods = AmplifyGen3Service.object();
        JsonNode password = settings.path("emailAndPassword");
        boolean enabled = password.path("enabled").asBoolean(false);
        boolean required = password.path("requireEmailVerification").asBoolean(false);
        methods.putObject("emailAndPassword").put("enabled", enabled)
                .put("signUp", enabled && !password.path("disableSignUp").asBoolean(false))
                .put("minPasswordLength", password.path("minPasswordLength").asInt(MIN_PASSWORD))
                .put("maxPasswordLength", password.path("maxPasswordLength").asInt(MAX_PASSWORD))
                .put("requireEmailVerification", required)
                .put("verificationEmailOnSignUp", enabled
                        && settings.path("emailVerification").path("sendOnSignUp").asBoolean(required))
                .put("passwordReset", enabled);
        ArrayNode social = methods.putArray("social");
        settings.path("socialProviders").propertyNames().forEach(id -> social.addObject().put("id", id)
                .put("name", SOCIAL.getOrDefault(id, id)));
        ArrayNode oauth = methods.putArray("oauth");
        for (JsonNode provider : settings.path("plugins").path("genericOAuth").path("providers")) {
            String id = provider.path("providerId").stringValue("");
            oauth.addObject().put("id", id).put("name", provider.path("name").stringValue(id));
        }
        boolean passkey = isOn(settings, "passkey");
        methods.put("magicLink", isOn(settings, "magicLink")).put("emailOtp", isOn(settings, "emailOtp"))
                .put("passkey", passkey).putNull("passkeyRelyingParty");
        if (passkey) {
            RelyingParty party = RelyingParty.of(settings, url);
            party.origins().forEach(methods.putObject("passkeyRelyingParty").put("rpId", party.rpId())
                    .putArray("origins")::add);
        }
        boolean twoFactor = isOn(settings, "twoFactor");
        methods.putObject("twoFactor").put("totp", twoFactor).put("emailOtp", twoFactor
                && settings.path("plugins").path("twoFactor").path("otp").path("enabled").asBoolean(false));
        ArrayNode locales = methods.put("hostedUi", servesPage(settings)).putArray("locales");
        Gen3EmailTemplates.locales().forEach(locales::add);
        return methods;
    }

    /** The schema, which the AWS CLI checks the block of a local backend with. The library takes Jackson 2 trees. */
    private static final class Schema {

        private static final ObjectMapper TREES = new ObjectMapper();
        private static final JsonSchema COMPILED = compiled();

        private static JsonSchema compiled() {
            try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(SCHEMA)) {
                if (in == null) {
                    throw new IllegalStateException(SCHEMA + " is missing from the classpath");
                }
                String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V7).getSchema(TREES.readTree(text),
                        SchemaValidatorsConfig.builder().pathType(PathType.LEGACY).build());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        static String problems(String document) {
            try {
                return COMPILED.validate(TREES.readTree(document)).stream().map(ValidationMessage::getMessage)
                        .sorted().collect(Collectors.joining("; "));
            } catch (JsonProcessingException e) {
                throw new IllegalArgumentException(e.getOriginalMessage(), e);
            }
        }
    }
}
