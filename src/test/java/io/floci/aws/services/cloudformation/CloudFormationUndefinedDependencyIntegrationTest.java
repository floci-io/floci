package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationUndefinedDependencyIntegrationTest {

    private final String name = "cfn-dependson-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private String stackId;

    @BeforeEach
    void openClient() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1);
    }

    @AfterEach
    void deleteStack() {
        try (CloudFormationClient client = cfn) {
            if (stackId != null) {
                client.deleteStack(request -> request.stackName(stackId));
                CfnStackWaits.awaitStatus(client, stackId, "DELETE_COMPLETE");
            }
        }
    }

    @Test
    void createRejectsAParameterUsedAsADependsOnTarget() {
        String template = """
                Parameters:
                  QueueLabel: {Type: String, Default: example}
                Resources:
                  Queue:
                    Type: AWS::SQS::Queue
                    DependsOn: QueueLabel
                """;
        CloudFormationException error = assertThrows(CloudFormationException.class, () -> createStack(template));

        assertMissingDependencies(error, "QueueLabel");
        CloudFormationException absent = assertThrows(CloudFormationException.class,
                () -> cfn.describeStacks(request -> request.stackName(name)));
        assertTrue(absent.awsErrorDetails().errorMessage().contains("does not exist"));
    }

    @Test
    void aFalseConditionDoesNotDeclareAMissingTarget() {
        String template = """
                Conditions:
                  Disabled: {Fn::Equals: [one, two]}
                Resources:
                  Always: {Type: 'AWS::SQS::Queue'}
                  Conditional:
                    Type: AWS::SQS::Queue
                    Condition: Disabled
                    DependsOn: Missing
                """;
        CloudFormationException error = assertThrows(CloudFormationException.class, () -> createStack(template));

        assertMissingDependencies(error, "Missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Transform: AWS::Serverless-2016-10-31\n"})
    void updateReportsOnlyUndefinedTargetsAndPreservesTheStack(String transform) {
        String original = transform + """
                Resources:
                  First: {Type: 'AWS::SQS::Queue'}
                  Second:
                    Type: AWS::SQS::Queue
                    DependsOn: [First]
                """;
        createStack(original);
        CfnStackWaits.awaitStatus(cfn, stackId, "CREATE_COMPLETE");
        String invalid = original.replace("[First]", "[First, MissingA, MissingB, MissingA]");
        CloudFormationException error = assertThrows(CloudFormationException.class,
                () -> cfn.updateStack(request -> request.stackName(stackId).templateBody(invalid)));

        assertMissingDependencies(error, "MissingA, MissingB");
        assertEquals(original, cfn.getTemplate(request -> request.stackName(stackId)).templateBody());
    }

    @Test
    void createRejectsReadsOfLogicalIdsTheTemplateDoesNotDeclare() {
        String template = """
                Conditions:
                  Disabled: {Fn::Equals: [one, two]}
                Resources:
                  Queue:
                    Type: AWS::SQS::Queue
                    Properties:
                      QueueName: {Ref: MissingName}
                      Tags:
                        - Key: sub
                          Value: {Fn::Sub: 'a-${MissingSub}'}
                        - Key: branch
                          Value: {Fn::If: [Disabled, {Ref: MissingBranch}, kept]}
                """;
        CloudFormationException error = assertThrows(CloudFormationException.class, () -> createStack(template));

        assertMissingDependencies(error, "MissingName, MissingSub, MissingBranch");
        CloudFormationException absent = assertThrows(CloudFormationException.class,
                () -> cfn.describeStacks(request -> request.stackName(name)));
        assertTrue(absent.awsErrorDetails().errorMessage().contains("does not exist"));
    }

    @Test
    void createRejectsAGetAttOnAResourceTheTemplateDoesNotDeclare() {
        String template = """
                Parameters:
                  QueueLabel: {Type: String, Default: example}
                Resources:
                  Queue:
                    Type: AWS::SQS::Queue
                    Properties:
                      Tags:
                        - Key: arn
                          Value: {Fn::GetAtt: [QueueLabel, Arn]}
                """;
        CloudFormationException error = assertThrows(CloudFormationException.class, () -> createStack(template));

        assertValidationError(error, "Template error: instance of Fn::GetAtt references undefined resource QueueLabel");
    }

    @Test
    void createRejectsAGetAttOnAPseudoParameter() {
        String template = """
                Resources:
                  Queue:
                    Type: AWS::SQS::Queue
                    Properties:
                      Tags:
                        - Key: arn
                          Value: {Fn::GetAtt: ['AWS::Region', Arn]}
                """;
        CloudFormationException error = assertThrows(CloudFormationException.class, () -> createStack(template));

        assertValidationError(error, "Template error: instance of Fn::GetAtt references undefined resource AWS::Region");
    }

    @Test
    void createRejectsARefInTheAttributeOperandOfAGetAtt() {
        String template = """
                Resources:
                  First: {Type: 'AWS::SQS::Queue'}
                  Second:
                    Type: AWS::SQS::Queue
                    Properties:
                      Tags:
                        - Key: attribute
                          Value: {Fn::GetAtt: [First, {Ref: MissingAttribute}]}
                """;
        CloudFormationException error = assertThrows(CloudFormationException.class, () -> createStack(template));

        assertMissingDependencies(error, "MissingAttribute");
    }

    @Test
    void createRejectsNamesThatOnlyLookLikePseudoParametersOrEscapes() {
        String template = """
                Resources:
                  Queue:
                    Type: AWS::SQS::Queue
                    Properties:
                      Tags:
                        - Key: pseudo
                          Value: {Ref: 'AWS::NotAParameter'}
                        - Key: sub
                          Value: {Fn::Sub: 'a-${AWS::AlsoNotAParameter}'}
                        - Key: escape
                          Value: {Ref: '!Literal'}
                """;
        CloudFormationException error = assertThrows(CloudFormationException.class, () -> createStack(template));

        assertMissingDependencies(error, "AWS::NotAParameter, AWS::AlsoNotAParameter, !Literal");
    }

    @Test
    void createRejectsASubAttributeReadOfAnUndeclaredResource() {
        String template = """
                Resources:
                  Queue:
                    Type: AWS::SQS::Queue
                    Properties:
                      Tags:
                        - Key: arn
                          Value: {Fn::Sub: 'a-${Missing.Arn}'}
                """;
        CloudFormationException error = assertThrows(CloudFormationException.class, () -> createStack(template));

        assertValidationError(error, "Template error: instance of Fn::Sub references invalid resource attribute Missing.Arn");
    }

    @Test
    void createAcceptsReadsOfParametersPseudoParametersAndEscapedSubVariables() {
        String template = """
                Parameters:
                  QueueLabel: {Type: String, Default: example}
                Resources:
                  First: {Type: 'AWS::SQS::Queue'}
                  Second:
                    Type: AWS::SQS::Queue
                    Properties:
                      Tags:
                        - Key: label
                          Value: {Ref: QueueLabel}
                        - Key: region
                          Value: {Ref: 'AWS::Region'}
                        - Key: sub
                          Value: {Fn::Sub: '${QueueLabel}-${AWS::StackName}-${!Literal}-${First.QueueName}'}
                        - Key: arn
                          Value: {Fn::GetAtt: [First, Arn]}
                """;
        createStack(template);

        CfnStackWaits.awaitStatus(cfn, stackId, "CREATE_COMPLETE");
    }

    @Test
    void updateRejectsARefToAnUndeclaredLogicalIdAndPreservesTheStack() {
        String original = """
                Resources:
                  Queue:
                    Type: AWS::SQS::Queue
                    Properties:
                      Tags:
                        - Key: label
                          Value: first
                """;
        createStack(original);
        CfnStackWaits.awaitStatus(cfn, stackId, "CREATE_COMPLETE");
        String invalid = original.replace("Value: first", "Value: {Ref: Missing}");
        CloudFormationException error = assertThrows(CloudFormationException.class,
                () -> cfn.updateStack(request -> request.stackName(stackId).templateBody(invalid)));

        assertMissingDependencies(error, "Missing");
        assertEquals(original, cfn.getTemplate(request -> request.stackName(stackId)).templateBody());
        assertEquals("CREATE_COMPLETE",
                cfn.describeStacks(request -> request.stackName(stackId)).stacks().get(0).stackStatusAsString());
    }

    /**
     * ValidateTemplate makes the same checks of the names. AWS's emulator evaluation suite records the
     * Ref and the Fn::Sub variable for it (cfnerr-validate-unresolved-ref,
     * cfnerr-validate-sub-undefined-variable).
     */
    @ParameterizedTest
    @ValueSource(strings = {"{Ref: GhostResource}", "{Fn::Sub: 'a-${GhostResource}'}"})
    void validateTemplateRejectsAReadOfALogicalIdTheTemplateDoesNotDeclare(String read) {
        String template = """
                Resources:
                  Topic:
                    Type: AWS::SNS::Topic
                    Properties:
                      DisplayName: %s
                """.formatted(read);
        CloudFormationException error = assertThrows(CloudFormationException.class, () -> validate(template));

        assertMissingDependencies(error, "GhostResource");
        validate("Parameters:\n  GhostResource: {Type: String}\n" + template);
    }

    @Test
    void validateTemplateRejectsAnAttributeReadOfAResourceTheTemplateDoesNotDeclare() {
        String template = """
                Parameters:
                  QueueLabel: {Type: String, Default: example}
                Resources:
                  Queue:
                    Type: AWS::SQS::Queue
                    Properties:
                      Tags:
                        - Key: arn
                          Value: {Fn::GetAtt: [QueueLabel, Arn]}
                """;
        CloudFormationException getAtt = assertThrows(CloudFormationException.class, () -> validate(template));
        CloudFormationException sub = assertThrows(CloudFormationException.class,
                () -> validate(template.replace("{Fn::GetAtt: [QueueLabel, Arn]}", "{Fn::Sub: 'a-${Missing.Arn}'}")));

        assertValidationError(getAtt, "Template error: instance of Fn::GetAtt references undefined resource QueueLabel");
        assertValidationError(sub, "Template error: instance of Fn::Sub references invalid resource attribute Missing.Arn");
    }

    /**
     * An Fn::GetAtt in Outputs must name a resource too. AWS's emulator evaluation suite records it
     * for ValidateTemplate (validate-template-named-iam-and-dangling-getatt) and for CreateStack
     * (check_deploy_stream_getatt_undeclared_logical_id_rejected).
     */
    @ParameterizedTest
    @ValueSource(strings = {"!GetAtt GhostFn.Arn", "{Fn::GetAtt: [GhostFn, Arn]}"})
    void validateTemplateRejectsAGetAttInOutputsOnAResourceTheTemplateDoesNotDeclare(String read) {
        String template = """
                Resources:
                  Queue: {Type: 'AWS::SQS::Queue'}
                Outputs:
                  QueueArn:
                    Value: %s
                """.formatted(read);
        CloudFormationException error = assertThrows(CloudFormationException.class, () -> validate(template));

        assertValidationError(error, "Template error: instance of Fn::GetAtt references undefined resource GhostFn");
        validate(template.replace("GhostFn", "Queue"));
    }

    @Test
    void createRejectsAGetAttInOutputsOnAResourceTheTemplateDoesNotDeclare() {
        String template = """
                Resources:
                  Queue: {Type: 'AWS::SQS::Queue'}
                Outputs:
                  QueueArn:
                    Value: {Fn::GetAtt: [GhostFn, Arn]}
                """;
        CloudFormationException error = assertThrows(CloudFormationException.class, () -> createStack(template));

        assertValidationError(error, "Template error: instance of Fn::GetAtt references undefined resource GhostFn");
        CloudFormationException absent = assertThrows(CloudFormationException.class,
                () -> cfn.describeStacks(request -> request.stackName(name)));
        assertTrue(absent.awsErrorDetails().errorMessage().contains("does not exist"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Transform: ExampleMacro\n"})
    void validateTemplateRejectsADependsOnTargetThatIsNoResource(String transform) {
        String template = transform + """
                Parameters:
                  QueueLabel: {Type: String, Default: example}
                Resources:
                  First: {Type: 'AWS::SQS::Queue'}
                  Second:
                    Type: AWS::SQS::Queue
                    DependsOn: [First, QueueLabel, Missing]
                """;
        CloudFormationException error = assertThrows(CloudFormationException.class, () -> validate(template));

        assertMissingDependencies(error, "QueueLabel, Missing");
        validate(template.replace("[First, QueueLabel, Missing]", "[First]"));
    }

    @Test
    void validateTemplateLeavesTheReadsOfATemplateWithATransformToItsMacro() {
        validate("""
                Transform: ExampleMacro
                Resources:
                  Queue:
                    Type: AWS::SQS::Queue
                    Properties:
                      QueueName: {Ref: DeclaredByTheMacro}
                Outputs:
                  Arn:
                    Value: {Fn::GetAtt: [DeclaredByTheMacro, Arn]}
                """);
    }

    private void validate(String template) {
        cfn.validateTemplate(request -> request.templateBody(template));
    }

    private void createStack(String template) {
        stackId = cfn.createStack(request -> request.stackName(name).templateBody(template)).stackId();
    }

    private static void assertMissingDependencies(CloudFormationException error, String targets) {
        assertValidationError(error, "Template format error: Unresolved resource dependencies [" + targets
                + "] in the Resources block of the template");
    }

    private static void assertValidationError(CloudFormationException error, String message) {
        assertEquals(400, error.statusCode());
        assertEquals("ValidationError", error.awsErrorDetails().errorCode());
        assertEquals(message, error.awsErrorDetails().errorMessage());
    }
}
