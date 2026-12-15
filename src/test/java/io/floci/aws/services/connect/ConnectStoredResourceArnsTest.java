package io.floci.aws.services.connect;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.connect.model.ConnectInstance;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** What Amazon Connect gives IAM of an instance: its tags by its own ARN, and the instance its own ARN names. */
class ConnectStoredResourceArnsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private ConnectService service;
    private ConnectStoredResourceArns stored;
    private ConnectInstance instance;

    @BeforeEach
    void setUp() {
        service = new ConnectService(new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT),
                mock(IamService.class));
        stored = new ConnectStoredResourceArns(service);
        instance = service.createInstance("CONNECT_MANAGED", "stored-arns", null, true, false,
                Map.of("team", "data"), REGION);
    }

    /** IAM reads an instance's tags by its own ARN alone, never another partition's or a resource beneath it. */
    @Test
    void storedTagsAnswerOnlyAnInstancesOwnArn() {
        String arn = instance.getArn();

        assertEquals(Map.of("team", "data"), stored.storedTags(arn));
        assertEquals(Map.of(), stored.storedTags(arn.replace("arn:aws:", "arn:aws-cn:")));
        assertEquals(Map.of(), stored.storedTags(arn + "/queue/q-1"));
        assertEquals(Map.of(), stored.storedTags(arn.replace(":" + ACCOUNT + ":", ":111111111111:")));
    }

    /**
     * An instance is named by its id or by its own ARN, the one IAM checks the request on; an ARN of another shape
     * is refused rather than read for the text after its first slash, and its ARN in another Region names no instance
     * in the request's.
     */
    @Test
    void anInstanceIsNamedByItsIdOrItsOwnArnAlone() {
        String id = instance.getId();
        String arn = instance.getArn();

        assertEquals(id, service.describeInstance(id, REGION).getId());
        assertEquals(id, service.describeInstance(arn, REGION).getId());

        AwsException otherShape = assertThrows(AwsException.class,
                () -> service.describeInstance("arn:aws:connect:us-east-1::other/" + id, REGION));
        assertEquals("InvalidParameterException", otherShape.getErrorCode());
        AwsException otherService = assertThrows(AwsException.class,
                () -> service.describeInstance(arn.replace(":connect:", ":chime:"), REGION));
        assertEquals("InvalidParameterException", otherService.getErrorCode());

        AwsException otherRegion = assertThrows(AwsException.class,
                () -> service.describeInstance(arn.replace(":us-east-1:", ":us-west-2:"), REGION));
        assertEquals("ResourceNotFoundException", otherRegion.getErrorCode());
        AwsException otherAccount = assertThrows(AwsException.class,
                () -> service.describeInstance(arn.replace(":" + ACCOUNT + ":", ":111111111111:"), REGION));
        assertEquals("ResourceNotFoundException", otherAccount.getErrorCode());
    }
}
