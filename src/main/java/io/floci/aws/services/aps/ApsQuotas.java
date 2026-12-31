package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AMP's quotas, read once from the vendored {@code aws/aps-quotas.json}, which tools/aws/regen_aps_quotas.py copies
 * from the AMP user guide's service quotas page: each quota's default, whether it is adjustable and the code of its
 * Service Quotas page, and the page's additional limits on ingested data, one sentence each. A missing or malformed
 * resource is a build defect, so loading fails with {@link IllegalStateException}, as does asking for a quota the
 * table does not list.
 */
final class ApsQuotas {

    static final String RESOURCE_NAME = "aws/aps-quotas.json";

    /** A quota as the page gives it; {@code quotaCode} is null for one that is not adjustable. */
    record Quota(String name, long value, boolean adjustable, String quotaCode, String description) {
    }

    private static final class Holder {
        static final ApsQuotas TABLE = VendoredResources.read(RESOURCE_NAME, "AMP quota table", ApsQuotas::parse);
    }

    private final Map<String, Quota> quotas;
    private final List<String> ingestLimits;

    private ApsQuotas(Map<String, Quota> quotas, List<String> ingestLimits) {
        this.quotas = Map.copyOf(quotas);
        this.ingestLimits = List.copyOf(ingestLimits);
    }

    static ApsQuotas table() {
        return Holder.TABLE;
    }

    static ApsQuotas parse(InputStream in) throws IOException {
        JsonNode root = JacksonConfig.jsonMapper().readTree(in);
        Map<String, Quota> quotas = new LinkedHashMap<>();
        for (JsonNode quota : root.path("quotas")) {
            String name = JsonNodes.asText(quota.path("name"), null);
            JsonNode value = quota.path("value");
            JsonNode adjustable = quota.path("adjustable");
            String code = JsonNodes.asText(quota.path("quotaCode"), null);
            String description = JsonNodes.asText(quota.path("description"), null);
            if (name == null || !value.isIntegralNumber() || !adjustable.isBoolean()
                    || adjustable.booleanValue() != (code != null) || description == null) {
                throw new IllegalStateException(RESOURCE_NAME + " gives " + quota + ", which is not a quota");
            }
            quotas.put(name, new Quota(name, value.longValue(), adjustable.booleanValue(), code, description));
        }
        List<String> ingestLimits = new ArrayList<>();
        for (JsonNode limit : root.path("ingestLimits")) {
            ingestLimits.add(JsonNodes.asText(limit, ""));
        }
        if (quotas.isEmpty() || ingestLimits.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " lists no quota or no limit on ingested data");
        }
        return new ApsQuotas(quotas, ingestLimits);
    }

    /** The quota the page names {@code name}. */
    Quota quota(String name) {
        Quota quota = quotas.get(name);
        if (quota == null) {
            throw new IllegalStateException(RESOURCE_NAME + " lists no quota named " + name);
        }
        return quota;
    }

    /** The default of the quota the page names {@code name}. */
    long value(String name) {
        return quota(name).value();
    }

    /** Whether the page lists {@code sentence} among its additional limits on ingested data. */
    boolean limitsIngestion(String sentence) {
        return ingestLimits.contains(sentence);
    }
}
