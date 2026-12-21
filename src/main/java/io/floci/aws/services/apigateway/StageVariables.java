package io.floci.aws.services.apigateway;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Resolves {@code ${stageVariables.<name>}} references, which REST and WebSocket integrations share. */
public final class StageVariables {

    private static final Pattern REFERENCE = Pattern.compile("\\$\\{stageVariables\\.([^}]+)}");

    private StageVariables() {
    }

    /**
     * {@code value} with each {@code ${stageVariables.<name>}} replaced by that variable, or by nothing when
     * {@code variables} does not set it.
     *
     * @param value     the text holding the references, or null
     * @param variables the stage's variables, or null for none
     * @return the resolved text, or null when {@code value} is null
     */
    public static String substitute(String value, Map<String, String> variables) {
        if (value == null) {
            return null;
        }
        Map<String, String> vars = variables == null ? Map.of() : variables;
        return REFERENCE.matcher(value)
                .replaceAll(match -> Matcher.quoteReplacement(vars.getOrDefault(match.group(1), "")));
    }
}
