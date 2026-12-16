package io.floci.aws.services.cloudformation.provisioners;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CfnReplacementPolicyTest {

    @ParameterizedTest
    @CsvSource({
            "AWS::EMR::Cluster, true",
            "AWS::EMRContainers::VirtualCluster, true",
            "AWS::EMRServerless::Application, true",
            "AWS::EMR::Studio, true",
            "Custom::Anything, false",
            "AWS::Nope::Nope, false"
    })
    void engineRecordsOnlyOptedInTypes(String type, boolean expected) {
        // The first lookup loads the real table, which parses every row against the row grammar and
        // fails the load on a bad row; CfnSchemaCoverageTest does not repeat that grammar.
        assertEquals(expected, CfnReplacementPolicy.engineRecords(type), type);
    }
}
