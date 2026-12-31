package io.floci.aws.services.s3;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestSigning;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * The {@code s3} actions that take an S3 key the S3 user guide equates with a global key, an S3 key AWS's pages say
 * holds a property of how the request was signed or sent, or {@code s3:ExistingObjectTag/<key>}, read from the table
 * {@code tools/aws/regen_s3control_tag_condition_keys.py} generates from the Service Reference and the pages'
 * sentences. S3 and S3 Control authorization supply the first with its global key's value, the second from the
 * request's signing and connection ({@link #signingKeys}), and the third from the tags of the object version the
 * request targets, not from a request member. The tags an S3 Control request carries are read as every service's
 * are, by the tag-on-create table ({@code TagOnCreate}).
 */
public final class S3ControlTagConditionKeys {

    /** A signing key holding the value the way the request was signed gives it ({@link SigningKey#values}). */
    public static final String AUTHENTICATION_METHOD = "authenticationMethod";
    /** A signing key holding the algorithm the request was signed with, where the table names it as a value. */
    public static final String SIGNATURE_VERSION = "signatureVersion";
    /** A signing key holding the age of the request's signature, in {@link SigningKey#unit}. */
    public static final String SIGNATURE_AGE = "signatureAge";
    /** A signing key holding the value of the request header {@link SigningKey#header}. */
    public static final String HEADER = "header";
    /** A signing key holding the version of the TLS the request was sent over. */
    public static final String TLS_VERSION = "tlsVersion";
    private static final Set<String> VALUE_SOURCES =
            Set.of(AUTHENTICATION_METHOD, SIGNATURE_VERSION, SIGNATURE_AGE, HEADER, TLS_VERSION);

    /**
     * What gives a signing key its value, as AWS's pages say ({@code signingKeys}).
     *
     * @param valueFrom              one of {@link #AUTHENTICATION_METHOD}, {@link #SIGNATURE_VERSION},
     *                               {@link #SIGNATURE_AGE}, {@link #HEADER} and {@link #TLS_VERSION}
     * @param values                 the value each way of signing ({@link RequestSigning#METHODS}) gives the key, or
     *                               the value the request's algorithm gives it for each signature version
     * @param methods                the ways of signing the key is given for, any when empty
     * @param header                 the request header the key holds the value of
     * @param signatureVersions      the algorithm each signature version the key is given for signs with, any version
     *                               when empty
     * @param unit                   the unit of a signature's age
     * @param redactedOnServiceCalls whether a call a service makes for its caller has the key redacted
     */
    public record SigningKey(String valueFrom, Map<String, String> values, Set<String> methods, String header,
                             Map<String, String> signatureVersions, TimeUnit unit, boolean redactedOnServiceCalls) {

        /** Whether the key is given for a request signed as {@code signing} is, by its way and its algorithm. */
        public boolean givenFor(RequestSigning signing) {
            return signing != null && (methods.isEmpty() || methods.contains(signing.method()))
                    && (signatureVersions.isEmpty() || signatureVersions.containsValue(signing.algorithm()));
        }
    }

    private static final JsonNode TABLE = VendoredResources.read("aws/s3control-tag-condition-keys.json",
            "S3 Control tag condition keys", input -> {
                JsonNode document = JacksonConfig.jsonMapper().readTree(input);
                if (!document.path("actions").isObject() || document.path("actions").isEmpty()
                        || !document.path("equatedKeys").isObject() || !document.path("signingKeys").isObject()
                        || !document.path("existingObjectTag").path("key").isString()
                        || !document.path("existingObjectTag").path("prefix").isString()
                        || !document.path("existingObjectTag").path("onOverwriteOrDelete").isBoolean()) {
                    throw new IllegalStateException("Malformed S3 Control tag condition key table");
                }
                return document;
            });

    /**
     * The existing-object-tag key as the Service Reference spells it, the one the S3 user guide says verifies "that an
     * existing object tag has the specific tag key and value": {@code s3:ExistingObjectTag/<key>}.
     */
    public static final String EXISTING_OBJECT_TAG = JsonNodes.asText(TABLE.path("existingObjectTag").path("key"));
    /** The start of the key of each tag of the existing object, {@link #EXISTING_OBJECT_TAG} up to its placeholder. */
    public static final String EXISTING_OBJECT_TAG_PREFIX =
            JsonNodes.asText(TABLE.path("existingObjectTag").path("prefix"));
    /**
     * Whether a check deciding an object's deletion or overwrite reads {@link #EXISTING_OBJECT_TAG}: false, as the S3
     * user guide's note on the key says "you cannot create a policy to grant or deny a user permissions to delete or
     * overwrite an object based on its existing tags".
     */
    public static final boolean EXISTING_OBJECT_TAG_ON_OVERWRITE_OR_DELETE =
            TABLE.path("existingObjectTag").path("onOverwriteOrDelete").booleanValue();

    private static final Map<String, String> EQUATED_KEYS = readEquatedKeys();
    private static final Map<String, SigningKey> SIGNING_KEYS = readSigningKeys();
    private static final Set<String> SIGNING_HEADERS = readSigningHeaders();

    private S3ControlTagConditionKeys() {}

    /**
     * Each S3 key the S3 user guide equates with a global key, with that key: "You can use either the
     * aws:ResourceAccount or s3:ResourceAccount condition key".
     */
    public static Map<String, String> equatedKeys() {
        return EQUATED_KEYS;
    }

    private static Map<String, String> readEquatedKeys() {
        Map<String, String> keys = new LinkedHashMap<>();
        TABLE.path("equatedKeys").properties()
                .forEach(entry -> keys.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return Collections.unmodifiableMap(keys);
    }

    /**
     * Each S3 key AWS's pages say holds a property of how the request was signed or sent, with what gives it its
     * value: "REST-QUERY-STRING is the s3:authType value for query strings"; "s3:signatureAge limits the maximum age
     * of X-Amz-Date in a signature only for presigned requests".
     */
    public static Map<String, SigningKey> signingKeys() {
        return SIGNING_KEYS;
    }

    /** The request headers a signing key holds the value of. */
    public static Set<String> signingHeaders() {
        return SIGNING_HEADERS;
    }

    private static Map<String, SigningKey> readSigningKeys() {
        Map<String, SigningKey> keys = new LinkedHashMap<>();
        TABLE.path("signingKeys").properties().forEach(entry -> {
            JsonNode facts = entry.getValue();
            String valueFrom = JsonNodes.asText(facts.path("valueFrom"));
            Map<String, String> values = texts(facts.path("values").properties());
            Set<String> methods = texts(facts.path("methods"));
            boolean methodValues = AUTHENTICATION_METHOD.equals(valueFrom);
            if (!VALUE_SOURCES.contains(valueFrom) || !RequestSigning.METHODS.containsAll(methods)
                    || methodValues && !RequestSigning.METHODS.containsAll(values.keySet())) {
                throw new IllegalStateException("The S3 Control tag condition key table gives " + entry.getKey()
                        + " a value source or a way of signing Floci does not read");
            }
            String unit = JsonNodes.asText(facts.path("unit"), null);
            keys.put(entry.getKey(), new SigningKey(valueFrom, values, methods,
                    JsonNodes.asText(facts.path("header"), null), texts(facts.path("signatureVersions").properties()),
                    unit == null ? null : TimeUnit.valueOf(unit.toUpperCase(Locale.ROOT)),
                    facts.path("redactedOnServiceCalls").asBoolean(false)));
        });
        return Collections.unmodifiableMap(keys);
    }

    private static Set<String> readSigningHeaders() {
        Set<String> headers = new LinkedHashSet<>();
        SIGNING_KEYS.values().stream().map(SigningKey::header).filter(Objects::nonNull).forEach(headers::add);
        return Collections.unmodifiableSet(headers);
    }

    private static Map<String, String> texts(Set<Map.Entry<String, JsonNode>> properties) {
        Map<String, String> texts = new LinkedHashMap<>();
        properties.forEach(property -> texts.put(property.getKey(), JsonNodes.asText(property.getValue())));
        return Collections.unmodifiableMap(texts);
    }

    private static Set<String> texts(JsonNode list) {
        Set<String> texts = new LinkedHashSet<>();
        list.forEach(value -> texts.add(JsonNodes.asText(value)));
        return Collections.unmodifiableSet(texts);
    }

    /** Whether the Service Reference lists the condition key for this S3 action. */
    public static boolean takes(String action, String key) {
        for (JsonNode taken : TABLE.path("actions").path(action == null ? "" : action)) {
            if (key.equals(JsonNodes.asText(taken))) {
                return true;
            }
        }
        return false;
    }
}
