package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplication;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkEnvironment;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ElasticBeanstalkStoredResourceArnsTest {

    private static final String REGION = "us-east-1";

    /**
     * IAM reads the caller's environment an ARN names by its name alone, its application open, as the ARN its
     * application's name is part of, and reads the tags kept on an application, a version or an environment by ARN, in
     * the ARN's account; nothing for an ARN that gives the application and leaves the name open (a request giving only
     * the application's name), a name the caller has no environment of, another type, another account, another
     * partition or another service.
     */
    @Test
    void iamReadsAnEnvironmentNamedByItsNameAndItsTagsInPlace() {
        ElasticBeanstalkService service = ElasticBeanstalkServicePersistenceTest.serviceWithStorage(
                new ElasticBeanstalkServicePersistenceTest.SharedStorageFactory());
        BeanstalkApplication application = service.createApplication(REGION, "shop", null, Map.of("team", "web"));
        service.createApplicationVersion(REGION, "shop", "v1", null, false, null, null, Map.of("team", "build"));
        BeanstalkEnvironment environment = service.createEnvironment(REGION, "shop", "shop-prod",
                null, null, null, null, null, "v1", List.of(), Map.of("team", "data"));
        ElasticBeanstalkStoredResourceArns stored = new ElasticBeanstalkStoredResourceArns(service);
        String environmentArn = "arn:aws:elasticbeanstalk:us-east-1:000000000000:environment/shop/shop-prod";
        String versionArn = "arn:aws:elasticbeanstalk:us-east-1:000000000000:applicationversion/shop/v1";

        String byName = "arn:aws:elasticbeanstalk:us-east-1:000000000000:environment/*/";

        assertEquals(environmentArn, environment.getEnvironmentArn());
        assertEquals(Optional.of(environmentArn), stored.resolveStoredArn(byName + "shop-prod"));
        assertEquals(Optional.empty(), stored.resolveStoredArn(byName + "shop-none"));
        assertEquals(Optional.empty(), stored.resolveStoredArn(byName.replace("/*/", "/shop/") + "*"));
        assertEquals(Optional.empty(), stored.resolveStoredArn(environmentArn));
        assertEquals(Optional.empty(),
                stored.resolveStoredArn((byName + "shop-prod").replace("000000000000", "111111111111")));
        assertEquals(Optional.empty(),
                stored.resolveStoredArn((byName + "shop-prod").replace("arn:aws:", "arn:aws-cn:")));

        assertEquals(Map.of("team", "web"), stored.storedTags(application.getApplicationArn()));
        assertEquals(Map.of("team", "build"), stored.storedTags(versionArn));
        assertEquals(Map.of("team", "data"), stored.storedTags(environmentArn));

        assertEquals(Map.of(), stored.storedTags(environmentArn.replace("000000000000", "111111111111")));
        assertEquals(Map.of(), stored.storedTags(environmentArn.replace("arn:aws:", "arn:aws-cn:")));
        assertEquals(Map.of(), stored.storedTags(versionArn.replace("arn:aws:", "arn:aws-cn:")));
        assertEquals(Map.of(), stored.storedTags(environmentArn.replace(":elasticbeanstalk:", ":sqs:")));
    }

    /**
     * A request naming an environment acts on the one IAM checked: an id given beside a name must be that environment's
     * and a name must name one, an environment's settings are read under its own application only, and the tags of an
     * application whose name holds a {@code /} are read by its ARN.
     */
    @Test
    void aRequestActsOnTheEnvironmentIamChecked() {
        ElasticBeanstalkService service = ElasticBeanstalkServicePersistenceTest.serviceWithStorage(
                new ElasticBeanstalkServicePersistenceTest.SharedStorageFactory());
        service.createApplication(REGION, "shop", null, Map.of());
        service.createApplication(REGION, "team/shop", null, Map.of("team", "web"));
        service.createApplicationVersion(REGION, "shop", "v1", null, false, null, null, Map.of());
        service.createEnvironment(REGION, "shop", "shop-prod", null, null, null, null, null, "v1", List.of(), Map.of());
        BeanstalkEnvironment other = service.createEnvironment(REGION, "shop", "shop-test",
                null, null, null, null, null, "v1", List.of(), Map.of());

        assertEquals("InvalidParameterValue", assertThrows(AwsException.class, () -> service.updateEnvironment(REGION,
                "shop-prod", other.getEnvironmentId(), "moved", null, null, null, List.of())).getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class, () -> service.updateEnvironment(REGION,
                "shop-none", other.getEnvironmentId(), "moved", null, null, null, List.of())).getErrorCode());
        assertNotEquals("moved", service.describeEnvironments(REGION, "shop", List.of("shop-test"), null, null, false)
                .iterator().next().getDescription());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.describeConfigurationSettings(REGION, "team/shop", "shop-prod", null)).getErrorCode());

        assertEquals(Map.of("team", "web"), new ElasticBeanstalkStoredResourceArns(service)
                .storedTags("arn:aws:elasticbeanstalk:us-east-1:000000000000:application/team/shop"));
    }
}
