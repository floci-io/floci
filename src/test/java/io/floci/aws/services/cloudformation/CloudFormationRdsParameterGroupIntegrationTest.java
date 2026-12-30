package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.Parameter;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class CloudFormationRdsParameterGroupIntegrationTest {

    private static final String INSTANCE_GROUP = "DBParameterGroup";
    private static final String CLUSTER_GROUP = "DBClusterParameterGroup";
    private static final String FAILING_RESOURCE = """
            ,"BadSecret":{"Type":"AWS::SecretsManager::Secret","DependsOn":"Group",
              "Properties":{"SecretString":"explicit","GenerateSecretString":{"PasswordLength":32}}}
            """;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-pg");

    @ParameterizedTest
    @ValueSource(strings = {INSTANCE_GROUP, CLUSTER_GROUP})
    void anUpdateAppliesAndResetsTheTemplatesParametersOnly(String type) {
        stack.create(template(type, "\"max_connections\":200,\"work_mem\":{\"Ref\":\"WorkMem\"}", ""));
        assertEquals(Map.of("max_connections", "200", "work_mem", "4096"), parameters(type));
        setOutsideTheStack(type, "log_statement", "all");

        stack.update(template(type, "\"max_connections\":\"300\"", ""), "UPDATE_COMPLETE");

        assertEquals(Map.of("max_connections", "300", "log_statement", "all"), parameters(type));
    }

    @ParameterizedTest
    @CsvSource({INSTANCE_GROUP + ",UPDATE_COMPLETE", CLUSTER_GROUP + ",UPDATE_ROLLBACK_COMPLETE"})
    void droppingTheWholePropertyKeepsTheParametersAndFailsForAClusterGroup(String type, String status) {
        stack.create(template(type, "\"max_connections\":\"200\"", ""));

        stack.update(template(type, "", ""), status);

        assertEquals(Map.of("max_connections", "200"), parameters(type));
    }

    @ParameterizedTest
    @CsvSource({INSTANCE_GROUP + ",false", CLUSTER_GROUP + ",true"})
    void aDroppedParameterChangedOutsideTheStackIsKeptByAClusterGroupOnly(String type, boolean kept) {
        stack.create(template(type, "\"max_connections\":\"200\",\"work_mem\":\"4096\"", ""));
        setOutsideTheStack(type, "work_mem", "8192");

        stack.update(template(type, "\"max_connections\":\"200\"", ""), "UPDATE_COMPLETE");

        assertEquals(kept ? Map.of("max_connections", "200", "work_mem", "8192") : Map.of("max_connections", "200"),
                parameters(type));
    }

    @ParameterizedTest
    @ValueSource(strings = {INSTANCE_GROUP, CLUSTER_GROUP})
    void aRolledBackUpdatePutsTheParametersBack(String type) {
        stack.create(template(type, "\"max_connections\":\"200\",\"work_mem\":\"4096\"", ""));

        stack.update(template(type, "\"max_connections\":\"300\",\"log_statement\":\"all\"", FAILING_RESOURCE),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("max_connections", "200", "work_mem", "4096"), parameters(type));

        stack.update(template(type, "\"max_connections\":\"200\"", ""), "UPDATE_COMPLETE");
        assertEquals(Map.of("max_connections", "200"), parameters(type));
    }

    @ParameterizedTest
    @CsvSource({INSTANCE_GROUP + ",Description,tuned", INSTANCE_GROUP + ",Family,aurora-postgresql16",
            CLUSTER_GROUP + ",Description,tuned", CLUSTER_GROUP + ",Family,aurora-postgresql16"})
    void aGroupWithoutARequiredPropertyFailsTheStack(String type, String property, String value) {
        String template = template(type, "\"max_connections\":\"200\"", "")
                .replace("\"" + value + "\"", "{\"Ref\":\"AWS::NoValue\"}");

        stack.create(template, "ROLLBACK_COMPLETE");

        assertEquals("Model validation failed (#: required key [" + property + "] not found)",
                CfnStackWaits.failedResourceReason(stack.name()));
    }

    private String template(String type, String parameters, String otherResources) {
        return """
                {"Parameters":{"WorkMem":{"Type":"String","Default":"4096"}},
                 "Resources":{"Group":{"Type":"AWS::RDS::%1$s","Properties":{
                   "%1$sName":"%2$s","Family":"aurora-postgresql16","Description":"tuned"%3$s}}%4$s}}
                """.formatted(type, stack.name(),
                parameters.isEmpty() ? "" : ",\"Parameters\":{" + parameters + "}", otherResources);
    }

    private Map<String, String> parameters(String type) {
        RdsClient rds = stack.client(RdsClient.builder());
        List<Parameter> parameters = INSTANCE_GROUP.equals(type)
                ? rds.describeDBParameters(r -> r.dbParameterGroupName(stack.name())).parameters()
                : rds.describeDBClusterParameters(r -> r.dbClusterParameterGroupName(stack.name())).parameters();
        return parameters.stream().collect(Collectors.toMap(Parameter::parameterName, Parameter::parameterValue));
    }

    private void setOutsideTheStack(String type, String name, String value) {
        RdsClient rds = stack.client(RdsClient.builder());
        Parameter parameter = Parameter.builder().parameterName(name).parameterValue(value)
                .applyMethod("immediate").build();
        if (INSTANCE_GROUP.equals(type)) {
            rds.modifyDBParameterGroup(r -> r.dbParameterGroupName(stack.name()).parameters(parameter));
        } else {
            rds.modifyDBClusterParameterGroup(r -> r.dbClusterParameterGroupName(stack.name()).parameters(parameter));
        }
    }
}
