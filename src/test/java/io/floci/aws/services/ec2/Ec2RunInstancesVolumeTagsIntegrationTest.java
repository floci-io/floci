package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateTagSpecificationRequest;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagSpecification;
import software.amazon.awssdk.services.ec2.model.Volume;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** RunInstances tags each resource it creates with the TagSpecification naming that resource's type. */
@QuarkusTest
class Ec2RunInstancesVolumeTagsIntegrationTest {

    @Test
    void eachCreatedResourceGetsTheTagsOfItsOwnType() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "468201357924", Region.US_EAST_1)) {
            Instance instance = ec2.runInstances(r -> r.imageId("ami-test").instanceType("t3.micro")
                    .minCount(1).maxCount(1).tagSpecifications(
                            spec(ResourceType.INSTANCE, "Scope", "instance"),
                            spec(ResourceType.VOLUME, "Scope", "volume"),
                            spec(ResourceType.NETWORK_INTERFACE, "Scope", "network-interface")))
                    .instances().getFirst();
            try {
                assertEquals(Map.of("Scope", "instance"), tagsOf(instance.tags()));
                List<Volume> volumes = volumesOf(ec2, instance.instanceId());
                assertFalse(volumes.isEmpty());
                volumes.forEach(volume -> assertEquals(Map.of("Scope", "volume"), tagsOf(volume.tags())));
                assertEquals(Map.of("Scope", "network-interface"), tagsOf(ec2.describeNetworkInterfaces(r -> r
                        .networkInterfaceIds(instance.networkInterfaces().getFirst().networkInterfaceId()))
                        .networkInterfaces().getFirst().tagSet()));
            } finally {
                ec2.terminateInstances(r -> r.instanceIds(instance.instanceId()));
            }
        }
    }

    @Test
    void aLaunchTemplatesTagsReachTheirResourcesWithTheRequestsOverThem() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "468201357925", Region.US_EAST_1)) {
            String templateId = ec2.createLaunchTemplate(r -> r.launchTemplateName("volume-tags-" + UUID.randomUUID())
                    .launchTemplateData(d -> d.imageId("ami-test").instanceType("t3.micro").tagSpecifications(
                            templateSpec(ResourceType.INSTANCE, "instance"),
                            templateSpec(ResourceType.VOLUME, "volume"),
                            templateSpec(ResourceType.NETWORK_INTERFACE, "network-interface"))))
                    .launchTemplate().launchTemplateId();
            try {
                Instance instance = ec2.runInstances(r -> r.minCount(1).maxCount(1)
                        .launchTemplate(t -> t.launchTemplateId(templateId))
                        .tagSpecifications(spec(ResourceType.VOLUME, "Scope", "request-volume")))
                        .instances().getFirst();
                try {
                    assertEquals(Map.of("Team", "template", "Scope", "instance"), tagsOf(instance.tags()));
                    volumesOf(ec2, instance.instanceId()).forEach(volume -> assertEquals(
                            Map.of("Team", "template", "Scope", "request-volume"), tagsOf(volume.tags())));
                    assertEquals(Map.of("Team", "template", "Scope", "network-interface"),
                            tagsOf(ec2.describeNetworkInterfaces(r -> r.networkInterfaceIds(
                                    instance.networkInterfaces().getFirst().networkInterfaceId()))
                                    .networkInterfaces().getFirst().tagSet()));
                } finally {
                    ec2.terminateInstances(r -> r.instanceIds(instance.instanceId()));
                }
            } finally {
                ec2.deleteLaunchTemplate(r -> r.launchTemplateId(templateId));
            }
        }
    }

    @Test
    void aReservedVolumeTagKeyLaunchesNothing() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "468201357926", Region.US_EAST_1)) {
            assertThrows(Ec2Exception.class, () -> ec2.runInstances(r -> r.imageId("ami-test")
                    .instanceType("t3.micro").minCount(1).maxCount(1)
                    .tagSpecifications(spec(ResourceType.VOLUME, "aws:reserved", "value"))));

            assertEquals(List.of(), ec2.describeInstances().reservations().stream()
                    .flatMap(reservation -> reservation.instances().stream()).toList());
            assertEquals(List.of(), ec2.describeVolumes().volumes());
        }
    }

    // Catches: template and request tags over the limit together only failing when the launch tags its volumes, after
    // the instance and its volumes exist.
    @Test
    void templateAndRequestTagsOverTheLimitTogetherLaunchNothing() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "468201357927", Region.US_EAST_1)) {
            List<Tag> fiftyTags = IntStream.rangeClosed(1, 50)
                    .mapToObj(i -> Tag.builder().key("template-" + i).value("v").build()).toList();
            String templateId = ec2.createLaunchTemplate(r -> r.launchTemplateName("volume-tag-limit-" + UUID.randomUUID())
                    .launchTemplateData(d -> d.imageId("ami-test").instanceType("t3.micro").tagSpecifications(
                            LaunchTemplateTagSpecificationRequest.builder().resourceType(ResourceType.VOLUME)
                                    .tags(fiftyTags).build())))
                    .launchTemplate().launchTemplateId();
            try {
                Ec2Exception error = assertThrows(Ec2Exception.class, () -> ec2.runInstances(r -> r.minCount(1)
                        .maxCount(1).launchTemplate(t -> t.launchTemplateId(templateId))
                        .tagSpecifications(spec(ResourceType.VOLUME, "request", "v"))));

                assertEquals("TagLimitExceeded", error.awsErrorDetails().errorCode());
                assertEquals(List.of(), ec2.describeInstances().reservations().stream()
                        .flatMap(reservation -> reservation.instances().stream()).toList());
                assertEquals(List.of(), ec2.describeVolumes().volumes());
            } finally {
                ec2.deleteLaunchTemplate(r -> r.launchTemplateId(templateId));
            }
        }
    }

    private static TagSpecification spec(ResourceType type, String key, String value) {
        return TagSpecification.builder().resourceType(type).tags(Tag.builder().key(key).value(value).build()).build();
    }

    private static LaunchTemplateTagSpecificationRequest templateSpec(ResourceType type, String scope) {
        return LaunchTemplateTagSpecificationRequest.builder().resourceType(type)
                .tags(Tag.builder().key("Team").value("template").build(),
                        Tag.builder().key("Scope").value(scope).build())
                .build();
    }

    private static List<Volume> volumesOf(Ec2Client ec2, String instanceId) {
        return ec2.describeVolumes(r -> r.filters(f -> f.name("attachment.instance-id").values(instanceId))).volumes();
    }

    private static Map<String, String> tagsOf(List<Tag> tags) {
        return tags.stream().collect(Collectors.toMap(Tag::key, Tag::value));
    }
}
