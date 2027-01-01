package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * The size the inline policies of an IAM user, group or role can reach together, and whether white space counts in
 * it, as the IAM user guide's character limits give them: "User policy size can't exceed 2,048 characters", "IAM
 * doesn't count white space when calculating the size of a policy against these limits". The table is the vendored
 * {@code aws/iam-quotas.json}, generated from the user guide's page of IAM and AWS STS quotas and the General
 * Reference's page of IAM quotas by {@code tools/aws/fetch_iam_quotas.py}. A missing or malformed file is a build
 * defect, so loading fails rather than leaving a policy unlimited.
 */
public final class IamQuotas {

    static final String RESOURCE_NAME = "aws/iam-quotas.json";

    private record InlinePolicySizes(Map<String, Integer> sizes, boolean whiteSpaceCounted) {
    }

    private static final class Holder {
        static final InlinePolicySizes INLINE_POLICY_SIZES = VendoredResources.read(RESOURCE_NAME, "IAM quotas",
                IamQuotas::inlinePolicySizes);
    }

    private static final class AccountQuotas {
        static final Map<String, Integer> DEFAULTS = VendoredResources.read(RESOURCE_NAME, "IAM account quotas",
                IamQuotas::accountQuotas);
    }

    private IamQuotas() {
    }

    private static InlinePolicySizes inlinePolicySizes(InputStream input) throws IOException {
        JsonNode read = JacksonConfig.jsonMapper().readTree(input).path("inlinePolicySizes");
        JsonNode sizes = read.path("sizes");
        JsonNode counted = read.path("whiteSpace").path("counted");
        if (!sizes.isObject() || sizes.isEmpty() || !counted.isBoolean()) {
            throw new IllegalStateException("Malformed IAM quota table: " + read);
        }
        Map<String, Integer> byEntity = new HashMap<>();
        for (Map.Entry<String, JsonNode> size : sizes.properties()) {
            if (!size.getValue().isInt() || size.getValue().asInt() <= 0) {
                throw new IllegalStateException("Malformed IAM quota table: " + size);
            }
            byEntity.put(size.getKey(), size.getValue().asInt());
        }
        return new InlinePolicySizes(Map.copyOf(byEntity), counted.asBoolean());
    }

    private static Map<String, Integer> accountQuotas(InputStream input) throws IOException {
        JsonNode rows = JacksonConfig.jsonMapper().readTree(input).path("accountQuotas");
        if (!rows.isArray() || rows.isEmpty()) {
            throw new IllegalStateException("Malformed IAM quota table: no accountQuotas");
        }
        Map<String, Integer> defaults = new HashMap<>();
        for (JsonNode row : rows) {
            JsonNode value = row.path("default");
            if (!row.path("name").isString() || !value.isInt() || value.asInt() <= 0) {
                throw new IllegalStateException("Malformed IAM quota table: " + row);
            }
            defaults.put(row.path("name").asString(), value.asInt());
        }
        return Map.copyOf(defaults);
    }

    /**
     * The default the General Reference's table of IAM quotas gives the quota it names {@code name}, as it writes the
     * name ({@code "MFA devices per user"}).
     *
     * @throws IllegalStateException when the table has no such row
     */
    public static int accountQuota(String name) {
        Integer value = AccountQuotas.DEFAULTS.get(name);
        if (value == null) {
            throw new IllegalStateException("The IAM quota table has no quota " + name);
        }
        return value;
    }

    /**
     * The size the inline policies of an {@code entity}, the guide's name of it lower-cased ({@code user},
     * {@code group}, {@code role}), can reach together.
     *
     * @throws IllegalStateException when the guide gives no size for the entity
     */
    public static int inlinePolicySize(String entity) {
        Integer size = Holder.INLINE_POLICY_SIZES.sizes().get(entity);
        if (size == null) {
            throw new IllegalStateException("The IAM quota table gives no inline policy size of a " + entity);
        }
        return size;
    }

    /** The size of a policy document as IAM counts it against these limits, white space left out unless it counts. */
    public static int policySize(String document) {
        if (Holder.INLINE_POLICY_SIZES.whiteSpaceCounted()) {
            return document.length();
        }
        return (int) document.chars().filter(character -> !Character.isWhitespace(character)).count();
    }
}
