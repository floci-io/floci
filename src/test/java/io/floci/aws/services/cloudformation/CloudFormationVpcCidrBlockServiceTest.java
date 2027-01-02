package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.provisioners.Ec2NetworkCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2SecurityGroupCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2SecurityGroupRuleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.Ec2VpcCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.SsmCfnProvisioner;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcCidrBlockAssociation;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssm.SsmServiceFixture;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.deploy;
import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.stack;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What {@code Fn::GetAtt} reads from a VPC whose blocks an {@code AWS::EC2::VPCCidrBlock} changes, through the real
 * stack engine over a real EC2 service.
 */
class CloudFormationVpcCidrBlockServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String STACK = "dual-stack";
    private static final String IPV6 = """
              Ipv6:
                Type: AWS::EC2::VPCCidrBlock
                Properties: {VpcId: !Ref Vpc, AmazonProvidedIpv6CidrBlock: true}
            """;
    private static final String PODS = """
              Pods:
                Type: AWS::EC2::VPCCidrBlock
                Properties: {VpcId: !Ref Vpc, CidrBlock: 100.64.0.0/16}
            """;
    private static final String MORE_PODS = """
              MorePods:
                Type: AWS::EC2::VPCCidrBlock
                Properties: {VpcId: !Ref Vpc, CidrBlock: 100.65.0.0/16}
            """;
    /** A rule whose create-only CidrIpv6 reads the VPC's block. */
    private static final String RULE = """
              Group:
                Type: AWS::EC2::SecurityGroup
                Properties: {GroupDescription: dual-stack, VpcId: !Ref Vpc}
              Rule:
                Type: AWS::EC2::SecurityGroupIngress
                DependsOn: Ipv6
                Properties:
                  GroupId: !GetAtt Group.GroupId
                  IpProtocol: "-1"
                  CidrIpv6: !Select [0, !GetAtt Vpc.Ipv6CidrBlocks]
                  Description: %s
            """;
    private static final String BROKEN = """
              Broken:
                Type: AWS::EC2::VPCCidrBlock
                DependsOn: Pods
                Properties: {VpcId: !Ref Vpc, CidrBlock: 192.168.0.0/16}
            """;

    /** A parameter that holds the VPC's association ids, and one that holds what the first one does. */
    private static final String READERS = """
              Reader:
                Type: AWS::SSM::Parameter
                Properties: {Name: reader, Type: String, Value: !Join [",", !GetAtt Vpc.CidrBlockAssociations]}
              ReaderOfReader:
                Type: AWS::SSM::Parameter
                Properties: {Name: reader-of-reader, Type: String, Value: !GetAtt Reader.Value}
            """;

    private Ec2Service ec2;
    private SsmService ssm;
    private CloudFormationService cfn;

    @BeforeEach
    void setUp() {
        ec2 = Ec2ServiceFixtures.mockModeService();
        ssm = SsmServiceFixture.service(new InMemoryStorageFactory(ACCOUNT), REGION, ACCOUNT);
        cfn = CloudFormationServiceFixture.create(new Ec2VpcCfnProvisioner(ec2), new Ec2NetworkCfnProvisioner(ec2),
                new Ec2SecurityGroupCfnProvisioner(ec2), new Ec2SecurityGroupRuleCfnProvisioner(ec2),
                new SsmCfnProvisioner(ssm));
    }

    @Test
    void aBlockAddedAndRemovedByUpdatesLeavesTheUnchangedVpcAlone() throws Exception {
        String vpcId = run("CREATE", IPV6, "CREATE_COMPLETE").get("Vpc");

        Map<String, String> added = run("UPDATE", IPV6 + PODS, "UPDATE_COMPLETE");

        assertEquals(vpcId, added.get("Vpc"));
        assertEquals(2, vpc().getCidrBlockAssociationSet().size());

        // The removed block is disassociated in the cleanup, after the outputs are resolved.
        deploy(cfn, STACK, "UPDATE", template(IPV6));
        assertEquals(added.get("Associations"), stack(cfn, STACK).getOutputs().get("Associations"));
        assertEquals(1, vpc().getCidrBlockAssociationSet().size());
        run("UPDATE", IPV6 + RULE.formatted("one"), "UPDATE_COMPLETE");
    }

    @Test
    void aRuleThatReadsTheBlockIsNotReplaced() throws Exception {
        String ruleId = run("CREATE", IPV6 + RULE.formatted("one"), "CREATE_COMPLETE").get("Rule");

        assertEquals(List.of("Add Pods null"), preview(IPV6 + PODS + RULE.formatted("one")));
        assertEquals(List.of("Modify Rule False"), preview(IPV6 + RULE.formatted("two")));

        assertEquals(ruleId, run("UPDATE", IPV6 + PODS + RULE.formatted("two"), "UPDATE_COMPLETE").get("Rule"));
    }

    /** Nothing orders the group and the block, so which blocks its tag names is not defined. */
    @Test
    void aReaderWithoutADependsOnIsCreated() throws Exception {
        run("CREATE", IPV6 + PODS + """
                  Group:
                    Type: AWS::EC2::SecurityGroup
                    Properties:
                      GroupDescription: unordered
                      VpcId: !Ref Vpc
                      Tags: [{Key: blocks, Value: !Join [" ", !GetAtt Vpc.CidrBlockAssociations]}]
                """, "CREATE_COMPLETE");
    }

    @Test
    void aRolledBackUpdateForgetsTheBlockItAssociated() throws Exception {
        run("CREATE", IPV6, "CREATE_COMPLETE");

        deploy(cfn, STACK, "UPDATE", template(IPV6 + PODS + BROKEN));

        Stack rolledBack = stack(cfn, STACK);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", rolledBack.getStatus());
        assertEquals(1, vpc().getCidrBlockAssociationSet().size());
        assertEquals(vpc().getCidrBlockAssociationSet().getFirst().getAssociationId(),
                rolledBack.getResources().get("Vpc").getAttributes().get("CidrBlockAssociations"));
    }

    @Test
    void aVpcTagChangeAfterAnAddedBlockLeavesTheReadersWithTheBlock() throws Exception {
        run("CREATE", READERS, "CREATE_COMPLETE");
        deploy(cfn, STACK, "UPDATE", template(READERS + PODS));

        deploy(cfn, STACK, "UPDATE", template(READERS + PODS)
                .replace("{CidrBlock: 10.0.0.0/16}", "{CidrBlock: 10.0.0.0/16, Tags: [{Key: stage, Value: two}]}"));

        assertEquals("UPDATE_COMPLETE", stack(cfn, STACK).getStatus());
        assertEquals(2, associations().size());
        assertReadersHold(associations());
    }

    /** The readers come before the blocks in the template, and nothing orders them. */
    @Test
    void anUpdateThatAddsBlocksUpdatesTheirUnchangedReaders() throws Exception {
        run("CREATE", IPV6 + READERS, "CREATE_COMPLETE");

        run("UPDATE", IPV6 + READERS + PODS + MORE_PODS, "UPDATE_COMPLETE");

        assertEquals(3, associations().size());
        assertReadersHold(associations());
        assertEquals(1, updates("Reader"));
    }

    /** The cleanup that disassociates the block runs after the readers' turn, so the next update updates them. */
    @Test
    void theUpdateAfterARemovedBlockUpdatesItsUnchangedReaders() throws Exception {
        run("CREATE", IPV6 + PODS + READERS, "CREATE_COMPLETE");
        deploy(cfn, STACK, "UPDATE", template(IPV6 + READERS));
        assertEquals(1, associations().size());

        // A failed update in between puts the readers back, and the next one still updates them.
        deploy(cfn, STACK, "UPDATE", template(IPV6 + READERS + BROKEN.replace("DependsOn: Pods", "DependsOn: Reader")));
        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack(cfn, STACK).getStatus());

        run("UPDATE", IPV6 + READERS + RULE.formatted("one"), "UPDATE_COMPLETE");

        assertReadersHold(associations());
    }

    @Test
    void aRolledBackUpdatePutsTheReadersBack() throws Exception {
        run("CREATE", IPV6 + PODS + READERS, "CREATE_COMPLETE");
        List<String> before = associations();

        deploy(cfn, STACK, "UPDATE", template(IPV6 + PODS + READERS + MORE_PODS
                + BROKEN.replace("DependsOn: Pods", "DependsOn: MorePods")));

        assertEquals("UPDATE_ROLLBACK_COMPLETE", stack(cfn, STACK).getStatus());
        assertEquals(before, associations());
        assertReadersHold(before);
    }

    private List<String> associations() {
        return vpc().getCidrBlockAssociationSet().stream().map(VpcCidrBlockAssociation::getAssociationId).toList();
    }

    private void assertReadersHold(List<String> associations) {
        assertEquals(associations, List.of(ssm.getParameter("reader", REGION).getValue().split(",")));
        assertEquals(associations, List.of(ssm.getParameter("reader-of-reader", REGION).getValue().split(",")));
    }

    private long updates(String logicalId) {
        return stack(cfn, STACK).getEvents().stream().filter(event -> logicalId.equals(event.getLogicalResourceId())
                && "UPDATE_COMPLETE".equals(event.getResourceStatus())).count();
    }

    /** Deploys the VPC with {@code resources}, and checks that the outputs are what EC2 has. */
    private Map<String, String> run(String type, String resources, String status) throws Exception {
        deploy(cfn, STACK, type, template(resources));
        Stack deployed = stack(cfn, STACK);
        assertEquals(status, deployed.getStatus(), deployed.getStatusReason());
        Map<String, String> outputs = deployed.getOutputs();
        assertEquals(vpc().getIpv6CidrBlockAssociationSet().stream().map(VpcIpv6CidrBlockAssociation::getIpv6CidrBlock)
                .collect(Collectors.joining()), outputs.get("Ipv6Block"));
        assertEquals(associations(), List.of(outputs.get("Associations").split(",")));
        return outputs;
    }

    /** What a change set of the VPC with {@code resources} says it would do: action, logical id and replacement. */
    private List<String> preview(String resources) {
        ChangeSet changeSet = cfn.createChangeSet(STACK, "preview-" + UUID.randomUUID(), "UPDATE", template(resources),
                null, Map.of(), List.of(), Map.of(), REGION);
        return cfn.computeChangeSetChanges(changeSet, REGION).stream()
                .map(change -> change.action() + " " + change.logicalResourceId() + " " + change.replacement())
                .toList();
    }

    private static String template(String resources) {
        return """
                Resources:
                  Vpc:
                    Type: AWS::EC2::VPC
                    Properties: {CidrBlock: 10.0.0.0/16}
                %sOutputs:
                  Vpc: {Value: !Ref Vpc}
                  Ipv6Block: {Value: !Select [0, !GetAtt Vpc.Ipv6CidrBlocks]}
                  Associations: {Value: !Join [",", !GetAtt Vpc.CidrBlockAssociations]}
                %s""".formatted(resources, resources.contains("  Rule:") ? "  Rule: {Value: !Ref Rule}\n" : "");
    }

    private Vpc vpc() {
        return ec2.describeVpcs(REGION, List.of(stack(cfn, STACK).getResources().get("Vpc").getPhysicalId()), Map.of())
                .getFirst();
    }
}
