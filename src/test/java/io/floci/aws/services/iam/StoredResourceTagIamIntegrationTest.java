package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.Route53ResolverRequests;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.config.ConfigClient;
import software.amazon.awssdk.services.config.model.Owner;
import software.amazon.awssdk.services.efs.EfsClient;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A condition on {@code aws:ResourceTag} reads the tags a service keeps on the resource a request names, for the types
 * the request-resources table gives resource-tag keys: a Config rule, an EFS file system and a Route 53 Resolver rule.
 * A caller allowed an action only on resources tagged {@code team=blue} may act on the blue one and is refused the red
 * one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StoredResourceTagIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.US_EAST_1;
    private static final String BLUE_ONLY = "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"blue\"}}";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aConfigRuleIsCheckedWithItsTags() {
        String blue = "blue-" + suffix();
        String red = "red-" + suffix();
        try (ConfigClient admin = AwsTestClients.create(ConfigClient.builder(), ACCOUNT, REGION, endpoint)) {
            for (String[] rule : new String[][] {{blue, "blue"}, {red, "red"}}) {
                admin.putConfigRule(r -> r.configRule(c -> c.configRuleName(rule[0]).source(s -> s.owner(Owner.AWS)
                        .sourceIdentifier("S3_BUCKET_VERSIONING_ENABLED"))).tags(t -> t.key("team").value(rule[1])));
            }
            cleanup.register(() -> {
                try (ConfigClient owner = AwsTestClients.create(ConfigClient.builder(), ACCOUNT, REGION, endpoint)) {
                    owner.deleteConfigRule(r -> r.configRuleName(red));
                }
            });
        }
        UserCredentials user = user("config:DeleteConfigRule");
        try (ConfigClient caller = AwsTestClients.create(ConfigClient.builder(), user.accessKeyId(),
                user.secretAccessKey(), REGION, endpoint)) {
            denied(() -> caller.deleteConfigRule(r -> r.configRuleName(red)));
            caller.deleteConfigRule(r -> r.configRuleName(blue));
        }
    }

    @Test
    void anEfsFileSystemIsCheckedWithItsTags() {
        String blue;
        String red;
        try (EfsClient admin = AwsTestClients.create(EfsClient.builder(), ACCOUNT, REGION, endpoint)) {
            blue = admin.createFileSystem(r -> r.creationToken("blue-" + suffix())
                    .tags(t -> t.key("team").value("blue"))).fileSystemId();
            red = admin.createFileSystem(r -> r.creationToken("red-" + suffix())
                    .tags(t -> t.key("team").value("red"))).fileSystemId();
            for (String id : new String[] {blue, red}) {
                cleanup.register(() -> {
                    try (EfsClient owner = AwsTestClients.create(EfsClient.builder(), ACCOUNT, REGION, endpoint)) {
                        owner.deleteFileSystem(r -> r.fileSystemId(id));
                    }
                });
            }
        }
        UserCredentials user = user("elasticfilesystem:DescribeFileSystems");
        try (EfsClient caller = AwsTestClients.create(EfsClient.builder(), user.accessKeyId(), user.secretAccessKey(),
                REGION, endpoint)) {
            denied(() -> caller.describeFileSystems(r -> r.fileSystemId(red)));
            assertEquals(blue, caller.describeFileSystems(r -> r.fileSystemId(blue)).fileSystems().getFirst()
                    .fileSystemId());
        }
    }

    @Test
    void aResolverRuleIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION.id(), "route53resolver");
        String blue = resolverRule(admin, "blue");
        String red = resolverRule(admin, "red");
        UserCredentials user = user("route53resolver:GetResolverRule");
        String caller = auth(user.accessKeyId(), REGION.id(), "route53resolver");
        Route53ResolverRequests.call("GetResolverRule", "{\"ResolverRuleId\":\"" + red + "\"}", caller)
                .statusCode(400).body(containsString("AccessDeniedException"))
                .body(containsString("not authorized to perform: route53resolver:GetResolverRule"));
        Route53ResolverRequests.call("GetResolverRule", "{\"ResolverRuleId\":\"" + blue + "\"}", caller)
                .statusCode(200);
    }

    private String resolverRule(String authorization, String team) {
        String id = Route53ResolverRequests.call("CreateResolverRule", """
                {"CreatorRequestId":"%s","Name":"%s","RuleType":"SYSTEM","DomainName":"%s.example.com",
                 "Tags":[{"Key":"team","Value":"%s"}]}""".formatted(suffix(), team + "-" + suffix(), team, team),
                authorization).statusCode(200).extract().path("ResolverRule.Id");
        cleanup.register(() -> Route53ResolverRequests.call(endpoint.getPort(), "DeleteResolverRule",
                "{\"ResolverRuleId\":\"" + id + "\"}", authorization));
        return id;
    }

    private UserCredentials user(String action) {
        String name = "tags-" + suffix();
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "blue", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"*",%s}]}"""
                .formatted(action, BLUE_ONLY));
        return credentials;
    }

    private static void denied(Runnable call) {
        AwsServiceException e = assertThrows(AwsServiceException.class, call::run);
        assertTrue(e.awsErrorDetails().errorCode().startsWith("AccessDenied"), e.awsErrorDetails().errorCode());
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
