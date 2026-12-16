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
        assertEquals(expected, CfnReplacementPolicy.engineRecords(type), type);
    }
}
