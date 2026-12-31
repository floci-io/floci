package io.floci.aws.services.connect;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.connect.model.ConnectInstance;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** Each Amazon Connect instance has a service-linked role of its own, made with it and deleted with it. */
class ConnectServiceLinkedRoleTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private final IamService iamService = mock(IamService.class);
    private final ConnectService service = new ConnectService(new InMemoryStorageFactory(ACCOUNT),
            new RegionResolver(REGION, ACCOUNT), iamService);

    @Test
    void anInstanceIsCreatedWithARoleOfItsOwnThatIamCanHold() {
        ConnectInstance instance = create("own-role");
        String suffix = instance.getId().replace("-", "");
        String roleName = "AWSServiceRoleForAmazonConnect_" + suffix;

        verify(iamService).ensureServiceLinkedRole("connect.amazonaws.com", suffix, null);
        assertEquals("arn:aws:iam::" + ACCOUNT + ":role/aws-service-role/connect.amazonaws.com/" + roleName,
                instance.getServiceRole());
        assertTrue(roleName.length() <= 64, roleName);
    }

    @Test
    void deletingAnInstanceDeletesItsRole() {
        ConnectInstance instance = create("deleted-role");

        service.deleteInstance(instance.getId(), REGION);

        verify(iamService).deleteServiceLinkedRoleIfPresent(
                "AWSServiceRoleForAmazonConnect_" + instance.getId().replace("-", ""));
        assertThrows(AwsException.class, () -> service.describeInstance(instance.getId(), REGION));
    }

    private ConnectInstance create(String alias) {
        return service.createInstance("CONNECT_MANAGED", alias, null, true, false, Map.of(), REGION);
    }
}
