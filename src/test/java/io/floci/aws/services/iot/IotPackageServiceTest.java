package io.floci.aws.services.iot;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iot.model.IotPackage;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class IotPackageServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final InMemoryStorage<String, IotPackage> packageEntries = new InMemoryStorage<>();
    private final IotPackageService service = new IotPackageService(
            new AccountAwareStorageBackend<>(packageEntries, null, ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
            AccountAwareStorageBackend.inMemory(ACCOUNT), new RegionResolver(REGION, ACCOUNT));

    /**
     * IAM reads the tags IoT keeps on a package or a package version by its whole ARN, for its
     * {@code aws:ResourceTag} keys: a package saved before stores kept accounts apart included, read where it sits and
     * left there, and nothing for another account or an ARN naming something else.
     */
    @Test
    void iamReadsTheTagsOfAPackageOrAVersionInPlace() {
        String packageArn = service.createPackage("firmware", tagged("data"), REGION).packageArn();
        String versionArn = service.createPackageVersion("firmware", "1.0", tagged("web"), REGION)
                .packageVersionArn();

        assertEquals(Map.of("team", "data"), service.storedTags(packageArn));
        assertEquals(Map.of("team", "web"), service.storedTags(versionArn));

        String stored = packageEntries.keys().stream().filter(key -> key.endsWith(":firmware")).findFirst()
                .orElseThrow();
        String bare = stored.substring(stored.indexOf("package:"));
        packageEntries.put(bare, packageEntries.get(stored).orElseThrow());
        packageEntries.delete(stored);
        Set<String> before = Set.copyOf(packageEntries.keys());
        assertEquals(Map.of("team", "data"), service.storedTags(packageArn));
        assertEquals(before, Set.copyOf(packageEntries.keys()));

        assertEquals(Map.of(), service.storedTags(packageArn.replace(ACCOUNT, "111111111111")));
        assertEquals(Map.of(), service.storedTags(packageArn + "-absent"));
        assertEquals(Map.of(), service.storedTags("arn:aws:iot:" + REGION + ":" + ACCOUNT + ":policy/firmware"));
    }

    private ObjectNode tagged(String team) {
        ObjectNode request = mapper.createObjectNode();
        request.putObject("tags").put("team", team);
        return request;
    }
}
