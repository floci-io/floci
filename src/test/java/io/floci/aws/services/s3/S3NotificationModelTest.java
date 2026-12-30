package io.floci.aws.services.s3;

import io.floci.aws.services.s3.model.FilterRule;
import io.floci.aws.services.s3.model.LambdaNotification;
import io.floci.aws.services.s3.model.QueueNotification;
import io.floci.aws.services.s3.model.TopicNotification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.util.List;

import static io.floci.aws.testing.LocaleTestSupport.withTurkishLocale;
import static org.junit.jupiter.api.Assertions.*;

class S3NotificationModelTest {

    // --- matchesKey ---

    @Test
    void matchesKeyWithNullFilterRulesFromJacksonDeserialization() {
        QueueNotification qn = new QueueNotification("id", "arn:aws:sqs:us-east-1:000000000000:q",
                List.of("s3:ObjectCreated:*"), null);
        assertTrue(qn.matchesKey("anything"));

        TopicNotification tn = new TopicNotification("id", "arn:aws:sns:us-east-1:000000000000:t",
                List.of("s3:ObjectCreated:*"), null);
        assertTrue(tn.matchesKey("anything"));

        LambdaNotification ln = new LambdaNotification("id", "arn:aws:lambda:us-east-1:000000000000:function:test",
                List.of("s3:ObjectCreated:*"), null);
        assertTrue(ln.matchesKey("anything"));
    }

    @Test
    void matchesKeyWithEmptyFilterRulesMatchesAll() {
        QueueNotification qn = new QueueNotification("id", "arn", List.of("s3:ObjectCreated:*"));
        assertTrue(qn.matchesKey("anything"));
    }

    @Test
    void matchesKeyEnforcesAllRules() {
        QueueNotification qn = new QueueNotification("id", "arn", List.of("s3:ObjectCreated:*"),
                List.of(new FilterRule("prefix", "images/"), new FilterRule("suffix", ".jpg")));
        assertTrue(qn.matchesKey("images/photo.jpg"));
        assertFalse(qn.matchesKey("images/photo.png"));
        assertFalse(qn.matchesKey("docs/photo.jpg"));

        LambdaNotification ln = new LambdaNotification("id", "arn", List.of("s3:ObjectCreated:*"),
                List.of(new FilterRule("prefix", "images/"), new FilterRule("suffix", ".jpg")));
        assertTrue(ln.matchesKey("images/photo.jpg"));
        assertFalse(ln.matchesKey("images/photo.png"));
        assertFalse(ln.matchesKey("docs/photo.jpg"));
    }

    // --- FilterRule.matches ---

    @Test
    void filterRulePrefixMatch() {
        FilterRule rule = new FilterRule("prefix", "images/");
        assertTrue(rule.matches("images/photo.jpg"));
        assertFalse(rule.matches("docs/file.txt"));
        assertFalse(rule.matches(null));
    }

    @Test
    void filterRuleSuffixMatch() {
        FilterRule rule = new FilterRule("suffix", ".jpg");
        assertTrue(rule.matches("images/photo.jpg"));
        assertFalse(rule.matches("images/photo.png"));
    }

    @Test
    void filterRuleUnknownNameDoesNotMatch() {
        FilterRule rule = new FilterRule("extension", ".jpg");
        assertFalse(rule.matches("photo.jpg"));
    }

    @Test
    void filterRuleNameIsCaseInsensitive() {
        assertTrue(new FilterRule("Prefix", "images/").matches("images/photo.jpg"));
        assertTrue(new FilterRule("SUFFIX", ".jpg").matches("photo.jpg"));
    }

    @Test
    @ResourceLock(Resources.GLOBAL)
    void filterRuleNameIsCaseInsensitiveUnderTurkishLocale() {
        withTurkishLocale(() -> {
            assertTrue(new FilterRule("PREFIX", "images/").matches("images/photo.jpg"));
            assertTrue(new FilterRule("SUFFIX", ".jpg").matches("images/photo.jpg"));
            assertTrue(new FilterRule("PrEfIx", "images/").matches("images/photo.jpg"));
            assertTrue(new FilterRule("SuFfIx", ".jpg").matches("images/photo.jpg"));
            assertFalse(new FilterRule("PREFIX", "docs/").matches("images/photo.jpg"));
            assertFalse(new FilterRule("SUFFIX", ".png").matches("images/photo.jpg"));
            assertFalse(new FilterRule(null, "images/").matches("images/photo.jpg"));
            assertFalse(new FilterRule("PREFIX", null).matches("images/photo.jpg"));
        });
    }
}
