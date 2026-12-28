package io.floci.aws.services.amazonmq;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks the data of a RabbitMQ configuration: Cuttlefish {@code key = value} lines, blank lines and {@code #}
 * comments, with sections holding the limits of one instance type and deployment mode between two lines naming it
 * ({@code {{m7g.large.3}}}).
 */
final class RabbitMqConfigurationData {

    private static final Pattern SETTING = Pattern.compile("([\\w.$/\\\\-]+)\\s*=.*");
    private static final Pattern SECTION = Pattern.compile("\\{\\{([^{}]*)}}");
    /** An instance family and size, and the mode: 1 for a single-instance broker, 3 for a cluster. */
    private static final Pattern SECTION_NAME = Pattern.compile("[a-z0-9]+\\.[a-z0-9]+\\.[13]");

    private RabbitMqConfigurationData() {
    }

    /** Refuses data that is not a RabbitMQ configuration, naming the first line at fault. */
    static void check(String data) {
        String section = null;
        int sectionLine = 0;
        int number = 0;
        for (String raw : data.lines().toList()) {
            number++;
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            Matcher marker = SECTION.matcher(line);
            if (marker.matches()) {
                String name = marker.group(1);
                if (!SECTION_NAME.matcher(name).matches() || section != null && !section.equals(name)) {
                    throw AmazonMqErrors.unparsed("invalid section [" + name + "] at line " + number);
                }
                section = section == null ? name : null;
                sectionLine = number;
                continue;
            }
            Matcher setting = SETTING.matcher(line);
            if (!setting.matches()) {
                throw AmazonMqErrors.unparsed("invalid token at line " + number);
            }
            if (section != null && !ConfigurationRules.permitsInSection(setting.group(1))) {
                throw AmazonMqErrors.unparsed("invalid key [" + setting.group(1) + "] in section [" + section
                        + "] at line " + number);
            }
        }
        if (section != null) {
            throw AmazonMqErrors.unparsed("invalid section [" + section + "] at line " + sectionLine);
        }
    }

    /** Whether data {@link #check} accepted has a section, which only RabbitMQ 4 supports. */
    static boolean hasSection(String data) {
        return data.lines().anyMatch(line -> SECTION.matcher(line.strip()).matches());
    }
}
