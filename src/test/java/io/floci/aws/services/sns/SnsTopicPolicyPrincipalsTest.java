package io.floci.aws.services.sns;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A topic policy keeps each role or user it names by unique id: once one is deleted the policy is shown and decided as
 * that id, still after one is created again under its name, as the IAM User Guide says "the principal ID appears in
 * resource-based policies because AWS can no longer map it back to a valid ARN".
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SnsTopicPolicyPrincipalsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @TempDir
    Path dir;

    @Test
    void aTopicPolicyKeepsItsPrincipalsByUniqueId() {
        EmulatorConfig config = StorageFactories.config(dir.resolve("data"), ACCOUNT);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        IamService iam = new IamService(StorageFactories.open(config, "memory"), config, regionResolver,
                Clock.systemUTC());
        SnsService service = new SnsService(StorageFactories.open(config, "memory"), config, regionResolver, null,
                null, null, JacksonConfig.jsonMapper(), SnsMessageSigner.inMemory("http://localhost:4566"), null, iam);
        String userId = iam.createUser("publisher", "/").getUserId();
        String user = "arn:aws:iam::" + ACCOUNT + ":user/publisher";
        String topicArn = "arn:aws:sns:" + REGION + ":" + ACCOUNT + ":kept";
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + user + "\"},\"Action\":\"sns:Publish\",\"Resource\":\"" + topicArn + "\"}]}";
        service.createTopic("kept", Map.of("Policy", policy), null, REGION);

        assertEquals(Optional.of(policy), service.findTopicPolicy(topicArn));

        iam.deleteUser("publisher");
        iam.createUser("publisher", "/");
        String kept = policy.replace(user, userId);
        assertEquals(Optional.of(kept), service.findTopicPolicy(topicArn));
        assertEquals(kept, service.getTopicAttributes(topicArn, REGION).get("Policy"));

        service.setTopicAttributes(topicArn, "Policy", policy, REGION);
        assertEquals(Optional.of(policy), service.findTopicPolicy(topicArn));
    }
}
