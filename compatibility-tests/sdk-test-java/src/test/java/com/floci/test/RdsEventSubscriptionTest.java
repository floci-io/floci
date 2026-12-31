package com.floci.test;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.EventSubscription;
import software.amazon.awssdk.services.rds.model.SubscriptionCategoryNotFoundException;
import software.amazon.awssdk.services.sns.SnsClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("RDS event subscriptions")
class RdsEventSubscriptionTest {

    @Test
    @DisplayName("A subscription keeps its source ids and categories, and refuses a category that does not exist")
    void aSubscriptionKeepsItsSourceIdsAndCategories() {
        String name = TestFixtures.uniqueName("rds-events");
        try (RdsClient rds = TestFixtures.rdsClient(); SnsClient sns = TestFixtures.snsClient()) {
            assertThat(rds.describeEventCategories(r -> r.sourceType("db-parameter-group")).eventCategoriesMapList())
                    .singleElement()
                    .satisfies(map -> assertThat(map.eventCategories()).containsExactly("configuration change"));

            String topic = sns.createTopic(r -> r.name(name)).topicArn();
            try {
                assertThatThrownBy(() -> rds.createEventSubscription(r -> r.subscriptionName(name).snsTopicArn(topic)
                        .sourceType("db-parameter-group").eventCategories("backup")))
                        .isInstanceOf(SubscriptionCategoryNotFoundException.class);

                rds.createEventSubscription(r -> r.subscriptionName(name).snsTopicArn(topic)
                        .sourceType("db-parameter-group").sourceIds("params-one")
                        .eventCategories("configuration change"));
                try {
                    EventSubscription stored = rds.describeEventSubscriptions(r -> r.subscriptionName(name))
                            .eventSubscriptionsList().get(0);
                    assertThat(stored.sourceIdsList()).containsExactly("params-one");
                    assertThat(stored.eventCategoriesList()).containsExactly("configuration change");
                } finally {
                    rds.deleteEventSubscription(r -> r.subscriptionName(name));
                }
            } finally {
                sns.deleteTopic(r -> r.topicArn(topic));
            }
        }
    }
}
