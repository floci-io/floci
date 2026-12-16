package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;


import static io.floci.aws.services.ec2.Ec2CatalogAssertions.assertDescribedAndOfferedInEveryUsWest2Zone;

@QuarkusTest
class Ec2T3aCatalogIntegrationTest {

    @ParameterizedTest
    @CsvSource({
            "t3.large,2,8192,Intel,3,12",
            "t3.xlarge,4,16384,Intel,4,15",
            "t3.2xlarge,8,32768,Intel,4,15",
            "t3a.micro,2,1024,AMD,2,2",
            "t3a.small,2,2048,AMD,2,4",
            "t3a.medium,2,4096,AMD,3,6",
            "t3a.large,2,8192,AMD,3,12",
            "t3a.xlarge,4,16384,AMD,4,15",
            "t3a.2xlarge,8,32768,AMD,4,15"})
    void typeIsDescribedAndOfferedInEveryUsWest2Zone(String type, int vcpus, long mib, String maker,
                                                    int interfaces, int ipv4PerInterface) {
        assertDescribedAndOfferedInEveryUsWest2Zone(type, vcpus, mib, maker, interfaces, ipv4PerInterface);
    }
}
