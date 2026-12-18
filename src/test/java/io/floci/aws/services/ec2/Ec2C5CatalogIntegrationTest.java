package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;


import static io.floci.aws.services.ec2.Ec2CatalogAssertions.assertDescribedAndOfferedInEveryUsWest2Zone;

@QuarkusTest
class Ec2C5CatalogIntegrationTest {

    @ParameterizedTest
    @CsvSource({
            "c5.large,2,4096,Intel,3,10",
            "c5.xlarge,4,8192,Intel,4,15",
            "c5.2xlarge,8,16384,Intel,4,15",
            "c5.4xlarge,16,32768,Intel,8,30",
            "c5.9xlarge,36,73728,Intel,8,30",
            "c5.12xlarge,48,98304,Intel,8,30",
            "c5.18xlarge,72,147456,Intel,15,50",
            "c5.24xlarge,96,196608,Intel,15,50",
            "c4.large,2,3840,Intel,3,10",
            "c6i.large,2,4096,Intel,3,10",
            "c6i.xlarge,4,8192,Intel,4,15",
            "c6i.2xlarge,8,16384,Intel,4,15",
            "c6i.4xlarge,16,32768,Intel,8,30"})
    void typeIsDescribedAndOfferedInEveryUsWest2Zone(String type, int vcpus, long mib, String maker,
                                                    int interfaces, int ipv4PerInterface) {
        assertDescribedAndOfferedInEveryUsWest2Zone(type, vcpus, mib, maker, interfaces, ipv4PerInterface);
    }
}
