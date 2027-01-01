package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.CloudFormationService.ChangeDetail;
import io.floci.aws.services.cloudformation.CloudFormationService.ResourceChange;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.provisioners.Ec2InstanceCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2SecurityGroupCfnProvisioner;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a change set says about an {@code AWS::EC2::Instance} whose block device mappings change, against
 * what executing it does to the instance. The stack engine and the EC2 service are real.
 */
class CloudFormationInstanceMappingsChangeSetServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String STACK = "instance-mappings";

    private static final String SDF_8 = "{\"DeviceName\":\"/dev/sdf\",\"Ebs\":{\"VolumeSize\":8}}";
    private static final String SDF_16 = "{\"DeviceName\":\"/dev/sdf\",\"Ebs\":{\"VolumeSize\":16}}";
    private static final String SDF_8_KEPT =
            "{\"DeviceName\":\"/dev/sdf\",\"Ebs\":{\"VolumeSize\":8,\"DeleteOnTermination\":false}}";
    private static final String SDF_SIZED =
            "{\"DeviceName\":\"/dev/sdf\",\"Ebs\":{\"VolumeSize\":{\"Ref\":\"Size\"}}}";
    private static final String SDG_9 = "{\"DeviceName\":\"/dev/sdg\",\"Ebs\":{\"VolumeSize\":9}}";

    private final Ec2Service ec2 = Ec2ServiceFixtures.realCatalogService();
    private final CloudFormationService cfn = CloudFormationServiceFixture.create(
            new Ec2InstanceCfnProvisioner(ec2), new Ec2SecurityGroupCfnProvisioner(ec2));

    @AfterEach
    void stopService() {
        cfn.stop();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            SDF_8 + "|" + SDF_16 + "|true",
            SDF_8 + "|" + SDF_8_KEPT + "|false",
            SDF_8 + "," + SDG_9 + "|" + SDG_9 + "," + SDF_8 + "|false",
            SDF_8 + "|" + SDF_8 + "," + SDG_9 + "|true",
            SDF_8 + "," + SDG_9 + "|" + SDF_8 + "|true",
            SDF_8 + "||true",
            "|''|false",
            "''||false"
    })
    void aMappingChangeIsAConditionalReplacement(String before, String after, boolean replaced) throws Exception {
        create(template(mappings(before), ""), Map.of());

        ChangeSet changeSet = update(template(mappings(after), ""), Map.of());

        assertEquals(Map.of("Server", "Conditional"), replacements(changeSet));
        assertEquals(List.of(new ChangeDetail("Properties", "BlockDeviceMappings", "Conditionally", "Static",
                "DirectModification", null)), change(changeSet, "Server").details());
        assertExecutionReplaces(changeSet, Map.of("Server", replaced));
    }

    @Test
    void aSizeFromAParameterIsAConditionalReplacement() throws Exception {
        String template = template(mappings(SDF_SIZED), "");
        create(template, Map.of("Size", "8"));

        ChangeSet changeSet = update(template, Map.of("Size", "16"));

        assertEquals(Map.of("Server", "Conditional"), replacements(changeSet));
        assertEquals(List.of(
                new ChangeDetail("Properties", "BlockDeviceMappings", "Conditionally", "Dynamic",
                        "DirectModification", null),
                new ChangeDetail("Properties", "BlockDeviceMappings", "Conditionally", "Static",
                        "ParameterReference", "Size")), change(changeSet, "Server").details());
        assertExecutionReplaces(changeSet, Map.of("Server", true));
    }

    @Test
    void anotherPropertyChangeDoesNotReportTheUnchangedMappings() throws Exception {
        String template = template(mappings(SDF_8), "");
        create(template, Map.of());

        ChangeSet changeSet = update(template.replace("t3.micro", "t3.small"), Map.of());

        assertEquals(Map.of("Server", "False"), replacements(changeSet));
        assertExecutionReplaces(changeSet, Map.of("Server", false));
    }

    @Test
    void aCreateOnlyChangeBesideAMappingChangeStaysACertainReplacement() throws Exception {
        create(template(mappings(SDF_8), ""), Map.of());

        ChangeSet changeSet = update(
                template(mappings(SDF_16), "").replace("ami-12345678", "ami-87654321"), Map.of());

        assertEquals(Map.of("Server", "True"), replacements(changeSet));
        assertExecutionReplaces(changeSet, Map.of("Server", true));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {SDF_16 + "|true", SDF_8_KEPT + "|false"})
    void whatReadsTheInstanceFollowsItsConditionalReplacement(String after, boolean replaced) throws Exception {
        String groups = """
                , "Named": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                    "GroupDescription": "d", "GroupName": {"Fn::Sub": "named-${Server}"}}}
                , "Tagged": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                    "GroupDescription": "d", "GroupName": "tagged", "Tags": [{"Key": "server", "Value": {"Ref": "Server"}}]}}
                , "OfNamed": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                    "GroupDescription": "d", "GroupName": {"Fn::Sub": "of-${Named}"}}}
                """;
        create(template(mappings(SDF_8), groups), Map.of());

        ChangeSet changeSet = update(template(mappings(after), groups), Map.of());

        assertEquals(Map.of("Server", "Conditional", "Named", "Conditional", "Tagged", "False",
                "OfNamed", "Conditional"), replacements(changeSet));
        assertEquals(List.of(new ChangeDetail("Properties", "GroupName", "Always", "Dynamic",
                "ResourceReference", "Server")), change(changeSet, "Named").details());
        assertEquals(List.of(new ChangeDetail("Tags", null, "Never", "Dynamic",
                "ResourceReference", "Server")), change(changeSet, "Tagged").details());
        assertExecutionReplaces(changeSet,
                Map.of("Server", replaced, "Named", replaced, "Tagged", false, "OfNamed", replaced));
        Stack stack = CloudFormationServiceFixture.stack(cfn, STACK);
        assertEquals(stack.getResources().get("Server").getPhysicalId(),
                ec2.describeTags(REGION, Map.of("resource-id",
                        List.of(stack.getResources().get("Tagged").getPhysicalId()))).getFirst().get("value"));
    }

    @Test
    void aMappingThatReadsAReplacedResourceIsAConditionalReplacement() throws Exception {
        String keyed = "{\"DeviceName\":\"/dev/sdf\",\"Ebs\":{\"VolumeSize\":8,\"KmsKeyId\":{\"Ref\":\"Group\"}}}";
        String group = """
                , "Group": {"Type": "AWS::EC2::SecurityGroup", "Properties": {
                    "GroupDescription": "d", "GroupName": "%s"}}
                """;
        create(template(mappings(keyed), group.formatted("one")), Map.of());

        ChangeSet changeSet = update(template(mappings(keyed), group.formatted("two")), Map.of());

        assertEquals(Map.of("Server", "Conditional", "Group", "True"), replacements(changeSet));
        assertEquals(List.of(new ChangeDetail("Properties", "BlockDeviceMappings", "Conditionally", "Static",
                "ResourceReference", "Group")), change(changeSet, "Server").details());
        assertExecutionReplaces(changeSet, Map.of("Server", true, "Group", true));
    }

    @Test
    void mappingsOverALaunchTemplateAreAConditionalReplacement() throws Exception {
        launchTemplate();
        create(template(FROM_TEMPLATE.formatted(1), ""), Map.of());

        ChangeSet overridden = update(template(FROM_TEMPLATE.formatted(1) + mappings(SDF_16), ""), Map.of());

        assertEquals(Map.of("Server", "Conditional"), replacements(overridden));
        assertExecutionReplaces(overridden, Map.of("Server", true));
    }

    @Test
    void anotherLaunchTemplateVersionStaysACertainReplacement() throws Exception {
        launchTemplate();
        create(template(FROM_TEMPLATE.formatted(1), ""), Map.of());

        ChangeSet changeSet = update(template(FROM_TEMPLATE.formatted(2), ""), Map.of());

        assertEquals(Map.of("Server", "True"), replacements(changeSet));
        assertExecutionReplaces(changeSet, Map.of("Server", true));
    }

    private static final String FROM_TEMPLATE =
            ", \"LaunchTemplate\": {\"LaunchTemplateName\": \"sized\", \"Version\": \"%d\"}";

    /** Version 1 maps /dev/sdf with 8 GiB, version 2 with 16. */
    private void launchTemplate() {
        ec2.createLaunchTemplate(REGION, "sized", sized(8), List.of());
        ec2.createLaunchTemplateVersion(REGION, null, "sized", null, sized(16));
    }

    private static LaunchTemplateData sized(int size) {
        LaunchTemplateData.Ebs ebs = new LaunchTemplateData.Ebs();
        ebs.setVolumeSize(size);
        LaunchTemplateData.BlockDeviceMapping mapping = new LaunchTemplateData.BlockDeviceMapping();
        mapping.setDeviceName("/dev/sdf");
        mapping.setEbs(ebs);
        LaunchTemplateData data = new LaunchTemplateData();
        data.setBlockDeviceMappings(List.of(mapping));
        return data;
    }

    /** The property with these entries: none for an empty text, and no property for null. */
    private static String mappings(String entries) {
        return entries == null ? "" : ", \"BlockDeviceMappings\": [" + entries + "]";
    }

    private static String template(String instanceProperties, String otherResources) {
        return """
                {"Parameters": {"Size": {"Type": "Number", "Default": 8}},
                 "Resources": {"Server": {"Type": "AWS::EC2::Instance", "Properties": {
                   "ImageId": "ami-12345678", "InstanceType": "t3.micro"%s}}%s}}
                """.formatted(instanceProperties, otherResources);
    }

    private void create(String template, Map<String, String> parameters) throws Exception {
        execute(changeSet("CREATE", template, parameters));
        assertEquals("CREATE_COMPLETE", CloudFormationServiceFixture.stack(cfn, STACK).getStatus());
    }

    private ChangeSet update(String template, Map<String, String> parameters) {
        return changeSet("UPDATE", template, parameters);
    }

    private ChangeSet changeSet(String type, String template, Map<String, String> parameters) {
        return cfn.createChangeSet(STACK, "to-" + type, type, template, null, parameters, List.of(), Map.of(),
                REGION, ACCOUNT);
    }

    private void execute(ChangeSet changeSet) throws Exception {
        cfn.executeChangeSet(STACK, changeSet.getChangeSetName(), REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
    }

    private ResourceChange change(ChangeSet changeSet, String logicalId) {
        return cfn.computeChangeSetChanges(changeSet, REGION).stream()
                .filter(change -> logicalId.equals(change.logicalResourceId())).findFirst().orElseThrow();
    }

    private Map<String, String> replacements(ChangeSet changeSet) {
        return cfn.computeChangeSetChanges(changeSet, REGION).stream()
                .collect(Collectors.toMap(ResourceChange::logicalResourceId, ResourceChange::replacement));
    }

    private void assertExecutionReplaces(ChangeSet changeSet, Map<String, Boolean> expected) throws Exception {
        Map<String, String> before = physicalIds();
        execute(changeSet);
        Stack stack = CloudFormationServiceFixture.stack(cfn, STACK);
        assertEquals("UPDATE_COMPLETE", stack.getStatus(), stack.getStatusReason());
        Map<String, Boolean> replaced = new HashMap<>();
        physicalIds().forEach((id, physicalId) -> replaced.put(id, !physicalId.equals(before.get(id))));
        assertEquals(expected, replaced);
    }

    private Map<String, String> physicalIds() {
        Map<String, String> ids = new HashMap<>();
        CloudFormationServiceFixture.stack(cfn, STACK).getResources()
                .forEach((id, resource) -> ids.put(id, resource.getPhysicalId()));
        return ids;
    }
}
