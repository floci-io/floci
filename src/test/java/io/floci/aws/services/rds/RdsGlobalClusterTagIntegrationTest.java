package io.floci.aws.services.rds;

import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.GlobalClusterNotFoundException;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.RdsRequests.rds;
import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A global cluster is not in a region, so its ARN names none ({@code arn:aws:rds::<account>:global-cluster:<id>}).
 * Tagging it by that ARN was refused as "not in region", and a global cluster had no tag handle at all, so the
 * terraform provider could not update the tags of an {@code aws_rds_global_cluster} after creating it.
 */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsGlobalClusterTagIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    private String id;
    private String arn;

    @BeforeEach
    void names() {
        // each test has a global cluster of its own, so a leftover of another run or test cannot be what it finds
        id = "tag-test-global-" + UUID.randomUUID().toString().substring(0, 8);
        arn = "arn:aws:rds::" + ACCOUNT + ":global-cluster:" + id;
    }

    private void createGlobalCluster() {
        rds("CreateGlobalCluster")
                .formParam("GlobalClusterIdentifier", id)
                .formParam("Engine", "aurora-postgresql")
                .formParam("Tags.Tag.1.Key", "team")
                .formParam("Tags.Tag.1.Value", "data")
                .when().post("/").then().statusCode(200);
    }

    @AfterEach
    void cleanUp() {
        rds("DeleteGlobalCluster").formParam("GlobalClusterIdentifier", id).when().post("/");
    }

    @Test
    void aGlobalClusterIsTaggedByItsRegionlessArnThroughTheSdk() {
        try (RdsClient client = rdsClient("us-east-1", ACCOUNT)) {
            String clusterArn = client.createGlobalCluster(b -> b.globalClusterIdentifier(id).engine("aurora-postgresql")
                    .tags(Tag.builder().key("team").value("data").build())).globalCluster().globalClusterArn();
            assertEquals(arn, clusterArn);

            client.addTagsToResource(b -> b.resourceName(clusterArn).tags(Tag.builder().key("owner").value("forerunners").build()));
            List<Tag> tags = client.listTagsForResource(b -> b.resourceName(clusterArn)).tagList();
            assertEquals(List.of("owner", "team"), tags.stream().map(Tag::key).sorted().toList());

            client.removeTagsFromResource(b -> b.resourceName(clusterArn).tagKeys("team"));
            tags = client.listTagsForResource(b -> b.resourceName(clusterArn)).tagList();
            assertEquals(List.of("owner"), tags.stream().map(Tag::key).toList());
            assertTrue(tags.stream().anyMatch(t -> t.key().equals("owner") && t.value().equals("forerunners")));
        }
    }

    @Test
    void aGlobalClusterIsTaggedByItsRegionlessArn() {
        createGlobalCluster();

        rds("AddTagsToResource")
                .formParam("ResourceName", arn)
                .formParam("Tags.Tag.1.Key", "owner")
                .formParam("Tags.Tag.1.Value", "forerunners")
                .when().post("/").then().statusCode(200);

        rds("ListTagsForResource").formParam("ResourceName", arn)
                .when().post("/").then().statusCode(200)
                .body(containsString("<Key>team</Key>"))
                .body(containsString("<Key>owner</Key>"))
                .body(containsString("<Value>forerunners</Value>"));
    }

    @Test
    void tagsOfAGlobalClusterCanBeRemoved() {
        createGlobalCluster();

        rds("RemoveTagsFromResource")
                .formParam("ResourceName", arn)
                .formParam("TagKeys.member.1", "team")
                .when().post("/").then().statusCode(200);

        rds("ListTagsForResource").formParam("ResourceName", arn)
                .when().post("/").then().statusCode(200)
                .body(not(containsString("<Key>team</Key>")));
    }

    @Test
    void anUnknownGlobalClusterIsNotFound() {
        rds("AddTagsToResource")
                .formParam("ResourceName", "arn:aws:rds::" + ACCOUNT + ":global-cluster:no-such-global")
                .formParam("Tags.Tag.1.Key", "k")
                .formParam("Tags.Tag.1.Value", "v")
                .when().post("/").then().statusCode(404)
                .body(containsString("GlobalClusterNotFoundFault"));
    }

    @Test
    void anArnThatIsNotTheGlobalClustersOwnNamesNoGlobalCluster() {
        createGlobalCluster();

        // the same identifier with a Region in the ARN, which a global cluster's own ARN does not have
        try (RdsClient client = rdsClient("us-east-1", ACCOUNT)) {
            assertThrows(GlobalClusterNotFoundException.class, () -> client.addTagsToResource(b -> b
                    .resourceName("arn:aws:rds:us-east-1:" + ACCOUNT + ":global-cluster:" + id)
                    .tags(Tag.builder().key("k").value("v").build())));
        }
        // and one of another account
        rds("AddTagsToResource")
                .formParam("ResourceName", "arn:aws:rds::111111111111:global-cluster:" + id)
                .formParam("Tags.Tag.1.Key", "k")
                .formParam("Tags.Tag.1.Value", "v")
                .when().post("/").then().statusCode(400)
                .body(containsString("is not in the current account"));
    }

    @Test
    void aRegionlessArnOfAnotherTypeIsStillRefused() {
        rds("AddTagsToResource")
                .formParam("ResourceName", "arn:aws:rds::" + ACCOUNT + ":cluster:some-cluster")
                .formParam("Tags.Tag.1.Key", "k")
                .formParam("Tags.Tag.1.Value", "v")
                .when().post("/").then().statusCode(400)
                .body(containsString("is not in region"));
    }
}
