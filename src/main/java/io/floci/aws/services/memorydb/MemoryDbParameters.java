package io.floci.aws.services.memorydb;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.VendoredResources;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MemoryDB's engine versions, default parameter groups and the parameters of each family, vendored by
 * {@code tools/aws/fetch_memorydb_parameters.py}.
 */
final class MemoryDbParameters {

    private static final Data DATA = VendoredResources.read("aws/memorydb-parameters.json",
            "MemoryDB parameters", input -> new ObjectMapper().readValue(input, Data.class));
    private static final Pattern RANGE = Pattern.compile("(\\d*)-(\\d*)");
    private static final Pattern INTEGER = Pattern.compile("-?\\d{1,18}");

    private MemoryDbParameters() {
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Data(List<EngineVersion> engineVersions, List<DefaultGroup> defaultGroups, Map<String, Family> families) {
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    record EngineVersion(@JsonProperty("Engine") String engine, @JsonProperty("EngineVersion") String version,
                         @JsonProperty("ParameterGroupFamily") String family) {
    }

    /** A group every account has: its parameters are those of the family {@code parametersOf}, but for its values. */
    @RegisterForReflection
    record DefaultGroup(String name, String family, String description, String parametersOf,
                        Map<String, String> values) {
    }

    @RegisterForReflection
    record Family(String minimumEngineVersion, List<Parameter> parameters) {
    }

    /** A parameter of a family. One no value is given of, {@code notify-keyspace-events}, has none by default. */
    @RegisterForReflection
    record Parameter(@JsonProperty("Name") String name, @JsonProperty("Value") String value,
                     @JsonProperty("Description") String description, @JsonProperty("DataType") String dataType,
                     @JsonProperty("AllowedValues") String allowedValues) {

        void check(String given) {
            if (!"integer".equals(dataType)) {
                if (allowedValues != null && !Arrays.asList(allowedValues.split(",")).contains(given)) {
                    throw invalid("invalid parameter value, allowed values are:" + allowedValues);
                }
                return;
            }
            if (!INTEGER.matcher(given).matches()) {
                throw invalid("invalid integer value: " + given);
            }
            long number = Long.parseLong(given);
            if (Arrays.stream(allowedValues.split(",")).noneMatch(range -> admits(range, number))) {
                throw invalid("value:" + given + " is outside of range:" + allowedValues);
            }
        }

        /** Whether a number is in a range: {@code 1-75}, {@code 20-}, {@code 0} or, for any number, {@code -}. */
        private static boolean admits(String range, long number) {
            Matcher bounds = RANGE.matcher(range);
            if (!bounds.matches()) {
                return number == Long.parseLong(range);
            }
            return (bounds.group(1).isEmpty() || number >= Long.parseLong(bounds.group(1)))
                    && (bounds.group(2).isEmpty() || number <= Long.parseLong(bounds.group(2)));
        }
    }

    static List<DefaultGroup> defaultGroups() {
        return DATA.defaultGroups();
    }

    static Optional<DefaultGroup> defaultGroup(String name) {
        return DATA.defaultGroups().stream().filter(group -> group.name().equals(name)).findFirst();
    }

    static Family family(String name) {
        Family family = DATA.families().get(name);
        if (family == null) {
            throw invalid("ParameterGroupFamily " + name + " is not a valid parameter group family.");
        }
        return family;
    }

    /** The parameter group family of an engine version, or empty for a version AWS does not list. */
    static Optional<String> familyOf(String engine, String version) {
        return DATA.engineVersions().stream()
                .filter(listed -> listed.engine().equalsIgnoreCase(engine) && listed.version().equals(version))
                .map(EngineVersion::family)
                .findFirst();
    }

    /** The default group of a family, the one with its default values. */
    static Optional<String> defaultGroupOf(String family) {
        return DATA.defaultGroups().stream()
                .filter(group -> group.family().equals(family) && group.values().isEmpty())
                .map(DefaultGroup::name)
                .findFirst();
    }

    static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValueException", message, 400);
    }
}
