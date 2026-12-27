package com.floci.test;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.CapacityReservation;
import software.amazon.awssdk.services.resourcegroups.ResourceGroupsClient;
import software.amazon.awssdk.services.resourcegroups.model.BadRequestException;
import software.amazon.awssdk.services.resourcegroups.model.CreateGroupResponse;
import software.amazon.awssdk.services.resourcegroups.model.GroupConfigurationItem;
import software.amazon.awssdk.services.resourcegroups.model.GroupConfigurationParameter;
import software.amazon.awssdk.services.resourcegroups.model.GroupFilter;
import software.amazon.awssdk.services.resourcegroups.model.GroupFilterName;
import software.amazon.awssdk.services.resourcegroups.model.GroupIdentifier;
import software.amazon.awssdk.services.resourcegroups.model.GroupResourcesResponse;
import software.amazon.awssdk.services.resourcegroups.model.ListGroupResourcesResponse;
import software.amazon.awssdk.services.resourcegroups.model.NotFoundException;
import software.amazon.awssdk.services.resourcegroups.model.QueryType;
import software.amazon.awssdk.services.resourcegroups.model.ResourceIdentifier;
import software.amazon.awssdk.services.resourcegroups.model.ResourceQuery;
import software.amazon.awssdk.services.sqs.SqsClient;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Resource Groups through the AWS SDK")
class ResourceGroupsTest {
    @Test
    @DisplayName("Create a tag-query group, list it and resolve the resources its tags match")
    void tagQueryGroupLifecycle() {
        try (ResourceGroupsClient groups = TestFixtures.resourceGroupsClient();
                SqsClient sqs = TestFixtures.sqsClient()) {
            String name = TestFixtures.uniqueName("tag-group");
            String value = TestFixtures.uniqueName("value");
            String queueUrl = sqs.createQueue(request -> request.queueName(TestFixtures.uniqueName("tag-group-queue"))
                    .tags(Map.of("rg-compat", value))).queueUrl();
            String query = "{\"ResourceTypeFilters\":[\"AWS::AllSupported\"],"
                    + "\"TagFilters\":[{\"Key\":\"rg-compat\",\"Values\":[\"" + value + "\"]}]}";
            try {
                String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                        .attributeNamesWithStrings("QueueArn")).attributesAsStrings().get("QueueArn");
                CreateGroupResponse created = groups.createGroup(request -> request.name(name)
                        .description("compat tag group")
                        .resourceQuery(ResourceQuery.builder().type(QueryType.TAG_FILTERS_1_0).query(query).build()));
                String arn = created.group().groupArn();
                // Group accepts a name as well as an ARN. The modeled ARN regex excludes EUSC Region names.
                // Keep this lifecycle portable; capacityPoolLifecycle separately exercises ARN requests.
                try {
                    assertThat(arn).startsWith("arn:" + TestFixtures.partition() + ":resource-groups:"
                            + TestFixtures.region().id() + ":").endsWith(":group/" + name);
                    assertThat(created.resourceQuery().type()).isEqualTo(QueryType.TAG_FILTERS_1_0);
                    assertThat(created.resourceQuery().query()).isEqualTo(query);
                    assertThat(groups.getGroupQuery(request -> request.group(name)).groupQuery().resourceQuery().query())
                            .isEqualTo(query);
                    assertThat(groups.listGroupsPaginator(request -> request.maxResults(1)).stream()
                            .flatMap(page -> page.groupIdentifiers().stream()))
                            .filteredOn(identifier -> identifier.groupName().equals(name))
                            .singleElement().extracting(GroupIdentifier::groupArn, GroupIdentifier::description)
                            .containsExactly(arn, "compat tag group");
                    assertThat(groups.listGroups(request -> request.filters(GroupFilter.builder()
                            .name(GroupFilterName.CONFIGURATION_TYPE).values("AWS::EC2::CapacityReservationPool")
                            .build())).groupIdentifiers()).extracting(GroupIdentifier::groupName)
                            .doesNotContain(name);
                    assertThat(groups.listGroupResources(request -> request.group(name)).resourceIdentifiers())
                            .extracting(ResourceIdentifier::resourceArn).containsExactly(queueArn);
                    assertThatThrownBy(() -> groups.groupResources(request -> request.group(name)
                            .resourceArns(queueArn))).isInstanceOf(BadRequestException.class);
                } finally {
                    groups.deleteGroup(request -> request.group(name));
                }
                assertThat(groups.listGroupsPaginator(request -> request.maxResults(50)).stream()
                        .flatMap(page -> page.groupIdentifiers().stream()))
                        .extracting(GroupIdentifier::groupName).doesNotContain(name);
            } finally {
                sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            }
        }
    }

    @Test
    @DisplayName("Store verified membership and delete only the group")
    void capacityPoolLifecycle() {
        try (ResourceGroupsClient groups = TestFixtures.resourceGroupsClient();
                Ec2Client ec2 = TestFixtures.ec2Client()) {
            String name = TestFixtures.uniqueName("capacity-pool");
            CapacityReservation reservation = ec2.createCapacityReservation(request -> request
                    .instanceType("t3.micro").instancePlatform("Linux/UNIX")
                    .availabilityZone(TestFixtures.region().id() + "a").instanceCount(1))
                    .capacityReservation();
            try {
                String arn = groups.createGroup(request -> request.name(name).tags(Map.of("purpose", "compat"))
                        .configuration(List.of(
                                GroupConfigurationItem.builder().type("AWS::EC2::CapacityReservationPool").build(),
                                GroupConfigurationItem.builder().type("AWS::ResourceGroups::Generic").parameters(
                                        GroupConfigurationParameter.builder().name("allowed-resource-types")
                                                .values("AWS::EC2::CapacityReservation").build()).build())))
                        .group().groupArn();
                try {
                    assertThat(groups.getGroup(request -> request.groupName(name)).group().groupArn()).isEqualTo(arn);
                    GroupResourcesResponse added = groups.groupResources(request -> request
                            .group(arn).resourceArns(reservation.capacityReservationArn()));
                    assertThat(added.succeeded()).containsExactly(reservation.capacityReservationArn());
                    assertThat(added.failed()).isEmpty();
                    assertThat(added.pending()).isEmpty();
                    ListGroupResourcesResponse listed = groups.listGroupResources(request -> request.group(arn));
                    assertThat(listed.resourceIdentifiers()).singleElement().satisfies(identifier -> {
                        assertThat(identifier.resourceArn()).isEqualTo(reservation.capacityReservationArn());
                        assertThat(identifier.resourceType()).isEqualTo("AWS::EC2::CapacityReservation");
                    });
                    assertThat(listed.resources()).singleElement().satisfies(resource ->
                            assertThat(resource.identifier().resourceArn()).isEqualTo(reservation.capacityReservationArn()));
                } finally {
                    groups.deleteGroup(request -> request.groupName(name));
                }
                assertThatThrownBy(() -> groups.getGroup(request -> request.groupName(name)))
                        .isInstanceOf(NotFoundException.class);
                assertThat(ec2.describeCapacityReservations(request -> request
                        .capacityReservationIds(reservation.capacityReservationId())).capacityReservations()).hasSize(1);
            } finally {
                ec2.cancelCapacityReservation(request -> request.capacityReservationId(reservation.capacityReservationId()));
            }
        }
    }
}
