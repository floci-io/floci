package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;


import static io.floci.aws.services.ec2.Ec2CatalogAssertions.assertDescribedAndOfferedInEveryUsWest2Zone;

@QuarkusTest
class Ec2M6iCatalogIntegrationTest {

    @ParameterizedTest
    @CsvSource({
            "m5d.large,2,8192,Intel,3,10",
            "m5d.xlarge,4,16384,Intel,4,15",
            "m5d.2xlarge,8,32768,Intel,4,15",
            "m5d.4xlarge,16,65536,Intel,8,30",
            "m6i.large,2,8192,Intel,3,10",
            "m6i.xlarge,4,16384,Intel,4,15",
            "m6i.2xlarge,8,32768,Intel,4,15",
            "m6i.4xlarge,16,65536,Intel,8,30",
            "m8i.large,2,8192,Intel,3,20"})
    void typeIsDescribedAndOfferedInEveryUsWest2Zone(String type, int vcpus, long mib, String maker,
                                                    int interfaces, int ipv4PerInterface) {
        assertDescribedAndOfferedInEveryUsWest2Zone(type, vcpus, mib, maker, interfaces, ipv4PerInterface);
    }
}
