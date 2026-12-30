package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Protocol;
import software.amazon.awssdk.services.s3.model.RoutingRule;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("S3 website routing rules")
class S3WebsiteRoutingRulesTest {

    private static final String BUCKET = "compat-website-routing-" + UUID.randomUUID().toString().substring(0, 8);

    private static S3Client s3;

    @BeforeAll
    static void setup() {
        s3 = TestFixtures.s3Client();
        s3.createBucket(b -> b.bucket(BUCKET));
    }

    @AfterAll
    static void cleanup() {
        if (s3 != null) {
            try {
                s3.deleteBucket(b -> b.bucket(BUCKET));
            } finally {
                s3.close();
            }
        }
    }

    @Test
    @DisplayName("GetBucketWebsite returns the rules PutBucketWebsite stored, in order")
    void routingRulesRoundTrip() {
        List<RoutingRule> rules = List.of(
                RoutingRule.builder()
                        .condition(c -> c.keyPrefixEquals("docs/"))
                        .redirect(r -> r.replaceKeyPrefixWith("documents/"))
                        .build(),
                RoutingRule.builder()
                        .condition(c -> c.httpErrorCodeReturnedEquals("404"))
                        .redirect(r -> r.protocol(Protocol.HTTPS).hostName("example.org")
                                .replaceKeyWith("missing.html").httpRedirectCode("302"))
                        .build());

        putRules(rules);

        assertThat(s3.getBucketWebsite(b -> b.bucket(BUCKET)).routingRules()).isEqualTo(rules);
    }

    @Test
    @DisplayName("PutBucketWebsite refuses a redirect code outside 3XX")
    void invalidRedirectCodeIsRefused() {
        assertThatThrownBy(() -> putRules(List.of(
                RoutingRule.builder().redirect(r -> r.httpRedirectCode("200")).build())))
                .isInstanceOfSatisfying(S3Exception.class, e -> {
                    assertThat(e.statusCode()).isEqualTo(400);
                    assertThat(e.awsErrorDetails().errorCode()).isEqualTo("InvalidRequest");
                    assertThat(e.awsErrorDetails().errorMessage()).isEqualTo(
                            "The provided HTTP redirect code (200) is not valid. Valid codes are 3XX except 300.");
                });
    }

    private static void putRules(List<RoutingRule> rules) {
        s3.putBucketWebsite(b -> b.bucket(BUCKET).websiteConfiguration(w -> w
                .indexDocument(i -> i.suffix("index.html"))
                .routingRules(rules)));
    }
}
