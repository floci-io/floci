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
import java.util.Locale;
import java.util.Map;

/**
 * The limitations of AMP's scrapers, read once from the vendored {@code aws/aps-scraper-limitations.json}, which
 * tools/aws/regen_aps_scraper_limitations.py copies from the AMP user guide's managed collector page: those of a
 * scraper's configuration, which its "Scraper configuration" section lists after the sample, and those of the scrapers
 * themselves, which its "Scraper limitations" section lists. Each is a bullet as the page prints it, with the one
 * number its words give. A missing or malformed resource is a build defect, so loading fails with
 * {@link IllegalStateException}, as does asking for a limitation the page does not list.
 */
final class ApsScraperLimitations {

    static final String RESOURCE_NAME = "aws/aps-scraper-limitations.json";

    /**
     * A limitation as the page prints it: its name, its sentences, the code values they name, the one number they give
     * or null, the example it prints or null, and its note or null.
     */
    record Limitation(String name, String text, List<String> code, Long value, String listing, String note) {

        /** Its value, which a limitation that gives none is read for as a build defect. */
        long requireValue() {
            if (value == null) {
                throw new IllegalStateException(RESOURCE_NAME + " gives the limitation " + name + " no value");
            }
            return value;
        }

        /** Its value, once its sentences give it in {@code unit}, the words after the number. */
        long valueIn(String unit) {
            long number = requireValue();
            if (!text.contains(number + " " + unit)
                    && !text.contains(String.format(Locale.ROOT, "%,d", number) + " " + unit)) {
                throw new IllegalStateException(RESOURCE_NAME + " no longer gives the limitation " + name + " in "
                        + unit + ": " + text);
            }
            return number;
        }
    }

    private static final class Holder {
        static final ApsScraperLimitations TABLE = VendoredResources.read(RESOURCE_NAME, "AMP scraper limitations",
                ApsScraperLimitations::parse);
    }

    private final Map<String, Limitation> configuration;
    private final Map<String, Limitation> scrapers;

    private ApsScraperLimitations(Map<String, Limitation> configuration, Map<String, Limitation> scrapers) {
        this.configuration = Map.copyOf(configuration);
        this.scrapers = Map.copyOf(scrapers);
    }

    static ApsScraperLimitations table() {
        return Holder.TABLE;
    }

    static ApsScraperLimitations parse(InputStream in) throws IOException {
        JsonNode root = JacksonConfig.jsonMapper().readTree(in);
        return new ApsScraperLimitations(limitations(root, "configuration"), limitations(root, "scrapers"));
    }

    private static Map<String, Limitation> limitations(JsonNode root, String list) {
        Map<String, Limitation> limitations = new LinkedHashMap<>();
        for (JsonNode item : root.path(list)) {
            String name = JsonNodes.asText(item.path("name"), null);
            String text = JsonNodes.asText(item.path("text"), null);
            JsonNode value = item.path("value");
            if (name == null || text == null || !item.path("code").isArray()
                    || !(value.isNull() || value.isIntegralNumber())) {
                throw new IllegalStateException(RESOURCE_NAME + " gives " + item + ", which is not a limitation");
            }
            List<String> code = new ArrayList<>();
            for (JsonNode element : item.path("code")) {
                code.add(JsonNodes.asText(element, ""));
            }
            limitations.put(name, new Limitation(name, text, List.copyOf(code),
                    value.isIntegralNumber() ? value.longValue() : null, JsonNodes.asText(item.path("listing"), null),
                    JsonNodes.asText(item.path("note"), null)));
        }
        if (limitations.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " lists no limitation in " + list);
        }
        return limitations;
    }

    /** The limitation of a scraper's configuration the page names {@code name}. */
    Limitation configuration(String name) {
        return find(configuration, "configuration", name);
    }

    /** The limitation of the scrapers the page names {@code name}. */
    Limitation scraper(String name) {
        return find(scrapers, "scrapers", name);
    }

    private static Limitation find(Map<String, Limitation> limitations, String list, String name) {
        Limitation limitation = limitations.get(name);
        if (limitation == null) {
            throw new IllegalStateException(RESOURCE_NAME + " lists no limitation named " + name + " in " + list);
        }
        return limitation;
    }
}
