package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.codebuild.model.Webhook;
import io.floci.aws.services.codebuild.model.Webhook.Filter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The events of the user guide's table and the filters that pass them. */
class WebhookEventTest {

    private static final String PUSH = """
            {"ref":"refs/heads/main","before":"aaa","after":"bbb","sender":{"id":12345},
             "head_commit":{"message":"[CodeBuild] fix"},"repository":{"name":"demo"},
             "commits":[{"added":["src/App.java"],"modified":[],"removed":["README.md"]}]}""";
    private static final String PULL_REQUEST = """
            {"action":"opened","sender":{"id":7},"pull_request":{"number":42,"head":{"ref":"topic","sha":"ccc",
             "repo":{"full_name":"fork/demo"}},"base":{"ref":"main","repo":{"full_name":"acme/demo"}}}}""";

    @ParameterizedTest
    @CsvSource({
            "push,,PUSH",
            "pull_request,opened,PULL_REQUEST_CREATED",
            "pull_request,reopened,PULL_REQUEST_REOPENED",
            "pull_request,synchronize,PULL_REQUEST_UPDATED",
            "pull_request,closed,PULL_REQUEST_CLOSED",
            "pull_request,labeled,",
            "release,released,RELEASED",
            "release,prereleased,PRERELEASED",
            "release,edited,",
            "workflow_job,queued,WORKFLOW_JOB_QUEUED",
            "workflow_job,completed,",
            "ping,,",
            ",,"
    })
    void aDeliveryHasTheTypeOfItsHeaderAndAction(String header, String action, String type) {
        JsonNode payload = JacksonConfig.jsonMapper().createObjectNode().put("action", action);

        assertEquals(Optional.ofNullable(type), WebhookEvent.of(header, payload).map(WebhookEvent::type));
    }

    @Test
    void aMergedPullRequestIsNotAClosedOne() {
        assertEquals("PULL_REQUEST_MERGED",
                event("pull_request", "{\"action\":\"closed\",\"pull_request\":{\"merged\":true}}").type());
    }

    @Test
    void aBuildLearnsWhatStartedIt() {
        assertEquals(Map.of("CODEBUILD_WEBHOOK_ACTOR_ACCOUNT_ID", "12345", "CODEBUILD_WEBHOOK_EVENT", "PUSH",
                "CODEBUILD_WEBHOOK_HEAD_REF", "refs/heads/main", "CODEBUILD_WEBHOOK_PREV_COMMIT", "aaa",
                "CODEBUILD_WEBHOOK_TRIGGER", "branch/main"), event("push", PUSH).buildVariables());
        assertEquals("bbb", event("push", PUSH).sourceVersion());
        assertEquals(Map.of("CODEBUILD_WEBHOOK_ACTOR_ACCOUNT_ID", "7",
                "CODEBUILD_WEBHOOK_EVENT", "PULL_REQUEST_CREATED", "CODEBUILD_WEBHOOK_BASE_REF", "refs/heads/main",
                "CODEBUILD_WEBHOOK_HEAD_REF", "refs/heads/topic", "CODEBUILD_WEBHOOK_TRIGGER", "pr/42"),
                event("pull_request", PULL_REQUEST).buildVariables());
        assertEquals("pr/42", event("pull_request", PULL_REQUEST).sourceVersion());
        assertEquals(Optional.of("ccc"), event("pull_request", PULL_REQUEST).commit());
        assertEquals("tag/v1", event("push", "{\"ref\":\"refs/tags/v1\"}").buildVariables()
                .get("CODEBUILD_WEBHOOK_TRIGGER"));
        assertEquals("v2", event("release", "{\"action\":\"released\",\"release\":{\"tag_name\":\"v2\"}}")
                .sourceVersion());
    }

    @ParameterizedTest
    @CsvSource({
            "HEAD_REF,^refs/heads/main$,false,true",
            "HEAD_REF,^refs/heads/main$,true,false",
            "HEAD_REF,^refs/heads/dev$,true,true",
            "ACTOR_ACCOUNT_ID,12345,false,true",
            "FILE_PATH,^src/,false,true",
            "FILE_PATH,^docs/,false,false",
            "FILE_PATH,README,true,false",
            "COMMIT_MESSAGE,\\[CodeBuild\\],false,true",
            "REPOSITORY_NAME,^demo$,false,true",
            // A push has no base, so neither form of the filter can be told to hold.
            "BASE_REF,main,false,false",
            "BASE_REF,main,true,false"
    })
    void aGroupPassesWhenEachOfItsFiltersDoes(String type, String pattern, boolean excluded, boolean passes) {
        Webhook webhook = filtered(null, List.of(new Filter("EVENT", "PULL_REQUEST_CREATED, PUSH", null),
                new Filter(type, pattern, excluded)));

        assertEquals(passes, WebhookFilters.pass(webhook, event("push", PUSH)));
    }

    @Test
    void oneGroupIsEnough() {
        Webhook webhook = filtered(null, List.of(new Filter("EVENT", "RELEASED", null)),
                List.of(new Filter("EVENT", "PULL_REQUEST_CREATED", null), new Filter("BASE_REF", "main$", null)));

        assertTrue(WebhookFilters.pass(webhook, event("pull_request", PULL_REQUEST)));
        assertFalse(WebhookFilters.pass(webhook, event("push", PUSH)));
    }

    @Test
    void withoutGroupsAChangeOfTheCodeOfAMatchingBranchPasses() {
        assertTrue(WebhookFilters.pass(filtered(null), event("push", PUSH)));
        assertTrue(WebhookFilters.pass(filtered(null), event("pull_request", PULL_REQUEST)));
        assertFalse(WebhookFilters.pass(filtered(null),
                event("pull_request", "{\"action\":\"closed\",\"pull_request\":{}}")));
        assertTrue(WebhookFilters.pass(filtered("^main$"), event("push", PUSH)));
        assertFalse(WebhookFilters.pass(filtered("^dev$"), event("push", PUSH)));
        assertFalse(WebhookFilters.pass(filtered("v1"), event("push", "{\"ref\":\"refs/tags/v1\"}")));
    }

    @Test
    void aGroupWithoutAnEventAndAPatternThatIsNoExpressionAreRefused() {
        assertEquals("A webhook filter group must have a filter of type EVENT", refusal(
                filtered(null, List.of(new Filter("HEAD_REF", "main", null)))));
        assertEquals("Invalid webhook filter pattern: error parsing regexp: invalid or unsupported Perl syntax: `(?!`",
                refusal(filtered(null, List.of(new Filter("EVENT", "PUSH", null),
                        new Filter("HEAD_REF", "(?!main)", null)))));
    }

    private static String refusal(Webhook webhook) {
        AwsException refused = assertThrows(AwsException.class, () -> WebhookFilters.requireValid(webhook));
        assertEquals("InvalidInputException", refused.getErrorCode());
        return refused.getMessage();
    }

    @SafeVarargs
    private static Webhook filtered(String branchFilter, List<Filter>... groups) {
        return new Webhook(null, branchFilter, List.of(groups), null, null, null, null, null, null);
    }

    private static WebhookEvent event(String header, String payload) {
        return WebhookEvent.of(header, JacksonConfig.jsonMapper().readTree(payload)).orElseThrow();
    }
}
