package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.LaunchTemplateVersion;
import software.amazon.awssdk.services.ec2.model.Tag;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The {@code TagSpecifications} and {@code VersionDescription} of a launch template through stack updates. */
@QuarkusTest
class CloudFormationLaunchTemplateTagsIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-lt-tags");

    @Test
    void anUpdateChangesTheTagsTheStackDeclaresAndDescribesItsVersion() {
        stack.create(template("first", Map.of("team", "a", "stage", "dev"), ""));
        assertEquals(Map.of("team", "a", "stage", "dev"), tags());
        ec2().createTags(r -> r.resources(id()).tags(Tag.builder().key("outside").value("1").build()));

        stack.update(template("second", Map.of("team", "b", "cost", "42"), ""), "UPDATE_COMPLETE");

        assertEquals(Map.of("team", "b", "cost", "42", "outside", "1"), tags());
        assertEquals(List.of("first", "second"), descriptions("1", "2"));

        stack.update(template("third", Map.of(), ""), "UPDATE_COMPLETE");

        assertEquals(Map.of("outside", "1"), tags());
    }

    @Test
    void aFailedUpdatePutsTheTagsBack() {
        stack.create(template("first", Map.of("team", "a", "stage", "dev"), ""));

        stack.update(template("second", Map.of("team", "b", "cost", "42"), CfnStackWaits.failingResourceAfter("Lt")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(Map.of("team", "a", "stage", "dev"), tags());

        stack.update(template("third", Map.of("team", "a"), ""), "UPDATE_COMPLETE");

        assertEquals(Map.of("team", "a"), tags());
    }

    @Test
    void anUpdateWithTooManyTagsChangesNeitherTheTagsNorTheVersions() {
        stack.create(template("first", Map.of("team", "a", "stage", "dev"), ""));
        ec2().createTags(r -> r.resources(id()).tags(IntStream.range(0, 48)
                .mapToObj(i -> Tag.builder().key("outside" + i).value("1").build()).toList()));
        Map<String, String> before = tags();

        stack.update(template("second", Map.of("team", "b", "cost", "42", "owner", "me"), ""),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(before, tags());
        assertEquals(1, ec2().describeLaunchTemplateVersions(r -> r.launchTemplateName(stack.name()))
                .launchTemplateVersions().size());
    }

    private String id() {
        return ec2().describeLaunchTemplates(r -> r.launchTemplateNames(stack.name())).launchTemplates().getFirst()
                .launchTemplateId();
    }

    private Map<String, String> tags() {
        return ec2().describeLaunchTemplates(r -> r.launchTemplateNames(stack.name())).launchTemplates().getFirst()
                .tags().stream().collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private List<String> descriptions(String... versions) {
        Map<Long, String> descriptions = ec2().describeLaunchTemplateVersions(r -> r.launchTemplateName(stack.name())
                .versions(versions)).launchTemplateVersions().stream()
                .collect(Collectors.toMap(LaunchTemplateVersion::versionNumber, LaunchTemplateVersion::versionDescription));
        return Arrays.stream(versions).map(version -> descriptions.get(Long.valueOf(version))).toList();
    }

    private Ec2Client ec2() {
        return stack.client(Ec2Client.builder());
    }

    private String template(String description, Map<String, String> tags, String laterResource) {
        String declared = tags.isEmpty() ? "" : tags.entrySet().stream()
                .map(tag -> "{\"Key\": \"%s\", \"Value\": \"%s\"}".formatted(tag.getKey(), tag.getValue()))
                .collect(Collectors.joining(", ",
                        ", \"TagSpecifications\": [{\"ResourceType\": \"launch-template\", \"Tags\": [", "]}]"));
        return """
                {"Resources": {
                  "Lt": {"Type": "AWS::EC2::LaunchTemplate", "Properties": {"LaunchTemplateName": "%1$s",
                    "VersionDescription": "%2$s", "LaunchTemplateData": {"InstanceType": "t3.micro"}%3$s}}%4$s
                }}
                """.formatted(stack.name(), description, declared, laterResource);
    }
}
