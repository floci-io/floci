package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.ec2.model.InstanceTypeInfo;
import software.amazon.awssdk.services.ec2.model.NetworkCardInfo;

import java.util.List;

import static io.floci.aws.services.ec2.Ec2CatalogAssertions.assertDescribedAndOfferedInEveryUsWest2Zone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Ec2StorageAndGpuCatalogIntegrationTest {

    @ParameterizedTest
    @CsvSource({
            "i3.large,2,15616,Intel,3,10,475,1",
            "i4i.metal,128,1048576,Intel,15,50,30000,1",
            "g4dn.2xlarge,8,32768,Intel,3,10,225,1",
            "p4d.24xlarge,96,1179648,Intel,15,50,8000,4"})
    void typeIsDescribedAndOfferedInEveryUsWest2Zone(String type, int vcpus, long mib, String maker,
                                                    int interfaces, int ipv4PerInterface, long storageGiB,
                                                    int cards) {
        InstanceTypeInfo info = assertDescribedAndOfferedInEveryUsWest2Zone(
                type, vcpus, mib, maker, interfaces, ipv4PerInterface);

        assertTrue(info.instanceStorageSupported());
        assertEquals(storageGiB, info.instanceStorageInfo().totalSizeInGB());
        List<NetworkCardInfo> networkCards = info.networkInfo().networkCards();
        assertEquals(cards, networkCards.size());
        for (int i = 0; i < cards; i++) {
            assertEquals(i, networkCards.get(i).networkCardIndex());
            assertEquals(interfaces, networkCards.get(i).maximumNetworkInterfaces());
        }
    }
}
