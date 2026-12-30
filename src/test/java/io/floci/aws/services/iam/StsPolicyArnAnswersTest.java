package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What STS answers the managed session policies a request names, as AWS's evaluation suite records it and
 * {@code aws/sts-policy-arn-answers.json} vendors it.
 */
class StsPolicyArnAnswersTest {

    /** How a recording writes the account it ran in, which stands for twelve digits. */
    private static final String ACCOUNT_BINDING = "{{account}}";
    private static final String ACCOUNT = "000000000000";
    private static final String POLICY = "arn:aws:iam::" + ACCOUNT + ":policy/team/kept";
    private static final String NOT_A_POLICY = "arn:aws:iam::" + ACCOUNT + ":role/kept";

    private static JsonNode vendored() throws IOException {
        try (InputStream in = StsPolicyArnAnswersTest.class.getClassLoader()
                .getResourceAsStream(StsPolicyArnAnswers.RESOURCE)) {
            return JacksonConfig.jsonMapper().readTree(in);
        }
    }

    private static int limit(String operation) {
        return StsRequestShapes.policyArnLimit(operation).orElseThrow();
    }

    /**
     * Every answer the suite records to a request STS took past the member's constraints is the one this gives the
     * same ARNs, each as the file samples it at its length: a refusal its recorded code and message, the policy named
     * by an accepted one being there and the one named by a refused one not.
     */
    @Test
    void everyRecordedAnswerIsTheOneTheSameArnsAreGiven() throws IOException {
        int replayed = 0;
        for (JsonNode answer : vendored().path("answers")) {
            String placed = answer.path("class").asString();
            if ("constraint".equals(placed)) {
                continue;
            }
            List<String> arns = new ArrayList<>();
            answer.path("samples").forEach(arn -> arns.add(arn.asString()));
            if (arns.stream().anyMatch(arn -> arn.contains("{{"))) {
                continue;
            }
            String operation = answer.path("operation").asString();
            boolean accepted = answer.path("status").intValue() == 200;
            Optional<StsPolicyArnAnswers.Refusal> refusal = StsPolicyArnAnswers.refusal(operation, arns,
                    limit(operation), arn -> accepted);
            String where = answer.path("recording").asString() + " step " + answer.path("step").intValue();
            if (accepted) {
                assertTrue(refusal.isEmpty(), where + " was accepted");
            } else {
                String message = answer.path("message").asString().replace(ACCOUNT_BINDING, ACCOUNT);
                assertEquals(Optional.of(new StsPolicyArnAnswers.Refusal(answer.path("status").intValue(),
                        answer.path("code").asString(), message)), refusal, where);
            }
            replayed++;
        }
        assertTrue(replayed >= 8, "the vendored file replays " + replayed + " answers");
    }

    /** The suite's checks assert the refusal of eleven ARNs, one past the ten botocore documents, on two operations. */
    @Test
    void moreArnsThanTheOperationTakesAreRefusedWhereTheSuiteRecordsIt() {
        List<String> eleven = Collections.nCopies(limit("AssumeRole") + 1, POLICY);
        String message = "The limit of ARNs for the PolicyArns parameter was exceeded. 10 ARNs can be requested at"
                + " most in an API request.";

        for (String operation : List.of("AssumeRole", "AssumeRoleWithWebIdentity")) {
            assertEquals(Optional.of(new StsPolicyArnAnswers.Refusal(400, "ValidationError", message)),
                    StsPolicyArnAnswers.refusal(operation, eleven, limit(operation), arn -> true), operation);
            assertTrue(StsPolicyArnAnswers.refusal(operation, eleven.subList(0, limit(operation)), limit(operation),
                    arn -> true).isEmpty(), operation + " takes as many as botocore documents");
        }
    }

    /**
     * What the suite records no answer to is not refused here: SAML's ARN of no policy and its eleventh ARN, web
     * identity's ARN of something else than a policy, and every request of {@code GetFederationToken}.
     */
    @Test
    void whatTheSuiteRecordsNoAnswerToIsNotRefused() {
        assertFalse(StsPolicyArnAnswers.refusal("AssumeRoleWithSAML", List.of(POLICY), limit("AssumeRoleWithSAML"),
                arn -> false).isPresent());
        assertFalse(StsPolicyArnAnswers.refusal("AssumeRoleWithSAML",
                Collections.nCopies(limit("AssumeRoleWithSAML") + 1, POLICY), limit("AssumeRoleWithSAML"),
                arn -> true).isPresent());
        assertFalse(StsPolicyArnAnswers.refusal("AssumeRoleWithWebIdentity", List.of(NOT_A_POLICY),
                limit("AssumeRoleWithWebIdentity"), arn -> false).isPresent());
        assertFalse(StsPolicyArnAnswers.refusal("GetFederationToken",
                List.of(NOT_A_POLICY, POLICY), limit("GetFederationToken"), arn -> false).isPresent());
    }

    /**
     * The form of every ARN is answered before any is looked up, and the number of them before either. A policy is
     * looked up only where the operation's refusal of one naming none is recorded.
     */
    @Test
    void theNumberComesFirstThenEveryArnsFormThenWhetherItsPolicyExists() {
        List<String> lookedUp = new ArrayList<>();
        Optional<StsPolicyArnAnswers.Refusal> refusal = StsPolicyArnAnswers.refusal("AssumeRole",
                List.of(POLICY, NOT_A_POLICY), limit("AssumeRole"), arn -> lookedUp.add(arn) && false);

        assertEquals("At least one ARN in the request is not an IAM Managed Policy ARN.",
                refusal.orElseThrow().message());
        assertEquals(List.of(), lookedUp, "no policy is looked up while an ARN's form is wrong");

        List<String> overLimit = new ArrayList<>(Collections.nCopies(limit("AssumeRole"), POLICY));
        overLimit.add(NOT_A_POLICY);
        assertTrue(StsPolicyArnAnswers.refusal("AssumeRole", overLimit, limit("AssumeRole"), arn -> true)
                .orElseThrow().message().startsWith("The limit of ARNs"));

        lookedUp.clear();
        StsPolicyArnAnswers.refusal("AssumeRoleWithSAML", List.of(POLICY), limit("AssumeRoleWithSAML"),
                arn -> lookedUp.add(arn));
        assertEquals(List.of(), lookedUp, "SAML's refusal of a missing policy is not recorded, so none is looked up");
    }

    /**
     * An ARN whose name is longer than a policy's may be names no policy that could exist and is refused as one that
     * cannot be parsed, the message naming it; the path counts the same way.
     */
    @Test
    void anArnPastAPolicysPathOrNameBoundsIsRefusedAsUnparseable() {
        String longName = "arn:aws:iam::" + ACCOUNT + ":policy/" + "n".repeat(129);
        String longPath = "arn:aws:iam::" + ACCOUNT + ":policy/" + "p".repeat(511) + "/name";

        assertEquals("PolicyDescriptorType(arn=" + longName + ") is not a valid ARN",
                StsPolicyArnAnswers.refusal("AssumeRole", List.of(longName), limit("AssumeRole"), arn -> true)
                        .orElseThrow().message());
        assertEquals("The specified ARN in the PolicyArns parameter is not valid: " + longPath + ".",
                StsPolicyArnAnswers.refusal("AssumeRoleWithSAML", List.of(longPath), limit("AssumeRoleWithSAML"),
                        arn -> true).orElseThrow().message());
        assertTrue(StsPolicyArnAnswers.refusal("AssumeRole",
                List.of("arn:aws:iam::" + ACCOUNT + ":policy/" + "n".repeat(128)), limit("AssumeRole"), arn -> true)
                .isEmpty(), "a name at the bound is a policy's");
    }

    @Test
    void aTableAnsweringAClassThisDoesNotReadIsRefused() throws IOException {
        JsonNode table = JacksonConfig.jsonMapper().readTree("""
                {"type": {"format": "arn:${Partition}:iam::${Account}:policy/${PolicyNameWithPath}",
                          "variable": "PolicyNameWithPath"},
                 "bounds": {"path": 512, "name": 128},
                 "refusals": {"AssumeRole": {"other": {"status": 400, "code": "ValidationError", "message": "x"}}}}
                """);

        assertThrows(IllegalStateException.class, () -> StsPolicyArnAnswers.table(table));
    }
}
