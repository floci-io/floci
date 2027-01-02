package io.floci.aws.services.codebuild;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Re2jRegex;
import io.floci.aws.services.codebuild.model.Webhook;

import java.util.Arrays;
import java.util.List;

/**
 * Which events start a build: any filter group, all of its filters. CodeBuild evaluates patterns with RE2's syntax,
 * and an excluding filter passes the events that do not match.
 */
final class WebhookFilters {

    private static final String EVENT = "EVENT";
    private static final long MAX_COMPILED_SIZE = 10_000;
    private static final int MAX_NESTING_DEPTH = 100;

    private WebhookFilters() {
    }

    /** Refuses a group that names no event and a pattern that is no RE2 expression. */
    static void requireValid(Webhook webhook) {
        if (webhook.branchFilter() != null) {
            compiled(webhook.branchFilter());
        }
        if (webhook.filterGroups() == null) {
            return;
        }
        for (List<Webhook.Filter> group : webhook.filterGroups()) {
            if (group.stream().noneMatch(filter -> EVENT.equals(filter.type()))) {
                throw invalid("A webhook filter group must have a filter of type EVENT");
            }
            group.stream().filter(filter -> !EVENT.equals(filter.type())).forEach(filter -> compiled(filter.pattern()));
        }
    }

    static boolean pass(Webhook webhook, WebhookEvent event) {
        if (webhook.filterGroups() != null && !webhook.filterGroups().isEmpty()) {
            return webhook.filterGroups().stream()
                    .anyMatch(group -> group.stream().allMatch(filter -> passes(filter, event)));
        }
        String branches = webhook.branchFilter();
        return event.changesCode() && (branches == null || branches.isEmpty()
                || event.branch().filter(name -> compiled(branches).matcher(name).find()).isPresent());
    }

    private static boolean passes(Webhook.Filter filter, WebhookEvent event) {
        boolean excluded = Boolean.TRUE.equals(filter.excludeMatchedPattern());
        if (EVENT.equals(filter.type())) {
            return Arrays.stream(filter.pattern().split(",")).map(String::trim).anyMatch(event.type()::equals)
                    != excluded;
        }
        List<String> values = event.valuesFor(filter.type());
        if (values.isEmpty()) {
            return false;
        }
        Pattern pattern = compiled(filter.pattern());
        return values.stream().anyMatch(value -> pattern.matcher(value).find()) != excluded;
    }

    private static Pattern compiled(String regex) {
        try {
            Re2jRegex.size(regex, MAX_COMPILED_SIZE, MAX_NESTING_DEPTH);
            return Pattern.compile(regex);
        } catch (PatternSyntaxException | IllegalArgumentException e) {
            throw invalid("Invalid webhook filter pattern: " + e.getMessage());
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException(CodeBuildRequestShapes.INVALID_INPUT, message, 400);
    }
}
