package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplication;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkEnvironment;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
                null, null, null, null, null, "v1", List.of(), List.of(), Map.of("team", "data"));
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
     * IAM finds the caller's environment a request names by its id alone as the ARN Elastic Beanstalk stores for it;
     * nothing for an id no environment has, an environment of another Region, or another type.
     */
    @Test
    void iamFindsAnEnvironmentNamedByItsIdAlone() {
        ElasticBeanstalkService service = ElasticBeanstalkServicePersistenceTest.serviceWithStorage(
                new ElasticBeanstalkServicePersistenceTest.SharedStorageFactory());
        service.createApplication(REGION, "shop", null, Map.of());
        service.createApplicationVersion(REGION, "shop", "v1", null, false, null, null, Map.of());
        BeanstalkEnvironment environment = service.createEnvironment(REGION, "shop", "shop-prod",
                null, null, null, null, null, "v1", List.of(), List.of(), Map.of());
        ElasticBeanstalkStoredResourceArns stored = new ElasticBeanstalkStoredResourceArns(service);
        List<String> id = List.of(environment.getEnvironmentId());

        assertEquals(Optional.of("arn:aws:elasticbeanstalk:us-east-1:000000000000:environment/shop/shop-prod"),
                stored.findByMembers("environment", List.of("EnvironmentId"), id, REGION));
        assertEquals(Optional.empty(), stored.findByMembers("environment", List.of("EnvironmentId"),
                List.of("e-none"), REGION));
        assertEquals(Optional.empty(), stored.findByMembers("environment", List.of("EnvironmentId"), id,
                "eu-west-1"));
        assertEquals(Optional.empty(), stored.findByMembers("application", List.of("EnvironmentId"), id, REGION));
    }

    /**
     * A request naming an environment acts on the one IAM checked: an id given beside a name must be that environment's
     * and a name must name one, a name of spaces included (IAM finds by the id only where the name is absent or
     * empty), an environment's settings are read under its own application only, and the tags of an application whose
     * name holds a {@code /} are read by its ARN.
     */
    @Test
    void aRequestActsOnTheEnvironmentIamChecked() {
        ElasticBeanstalkService service = ElasticBeanstalkServicePersistenceTest.serviceWithStorage(
                new ElasticBeanstalkServicePersistenceTest.SharedStorageFactory());
        service.createApplication(REGION, "shop", null, Map.of());
        service.createApplication(REGION, "team/shop", null, Map.of("team", "web"));
        service.createApplicationVersion(REGION, "shop", "v1", null, false, null, null, Map.of());
        service.createEnvironment(REGION, "shop", "shop-prod", null, null, null, null, null, "v1", List.of(),
                List.of(), Map.of());
        BeanstalkEnvironment other = service.createEnvironment(REGION, "shop", "shop-test",
                null, null, null, null, null, "v1", List.of(), List.of(), Map.of());

        assertEquals("InvalidParameterValue", assertThrows(AwsException.class, () -> service.updateEnvironment(REGION,
                "shop-prod", other.getEnvironmentId(), "moved", null, null, null, null, List.of(), List.of()))
                .getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class, () -> service.updateEnvironment(REGION,
                "shop-none", other.getEnvironmentId(), "moved", null, null, null, null, List.of(), List.of()))
                .getErrorCode());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class, () -> service.updateEnvironment(REGION,
                "    ", other.getEnvironmentId(), "moved", null, null, null, null, List.of(), List.of()))
                .getErrorCode());
        assertNotEquals("moved", service.describeEnvironments(REGION, "shop", List.of("shop-test"), null, null, false)
                .iterator().next().getDescription());
        assertEquals("moved", service.updateEnvironment(REGION, "", other.getEnvironmentId(), "moved", null, null,
                null, null, List.of(), List.of()).getDescription());
        assertEquals("InvalidParameterValue", assertThrows(AwsException.class,
                () -> service.describeConfigurationSettings(REGION, "team/shop", "shop-prod", null)).getErrorCode());

        assertEquals(Map.of("team", "web"), new ElasticBeanstalkStoredResourceArns(service)
                .storedTags("arn:aws:elasticbeanstalk:us-east-1:000000000000:application/team/shop"));
    }

    /**
     * IAM learns which application, version or environment Elastic Beanstalk holds under the names an ARN's variables
     * give, which settles an ARN whose names hold a {@code /}: version {@code c/d} of application {@code a/b}, not
     * {@code b/c/d} of {@code a}; environment {@code prod} of {@code team/shop}, not of {@code team}. Nothing in
     * another account, Region or partition, or of a type it holds none of.
     */
    @Test
    void iamLearnsWhichOfTheNamesAnArnSplitsIntoElasticBeanstalkHolds() {
        ElasticBeanstalkService service = ElasticBeanstalkServicePersistenceTest.serviceWithStorage(
                new ElasticBeanstalkServicePersistenceTest.SharedStorageFactory());
        service.createApplication(REGION, "a", null, Map.of());
        service.createApplication(REGION, "a/b", null, Map.of());
        service.createApplication(REGION, "team/shop", null, Map.of());
        service.createApplicationVersion(REGION, "a/b", "c/d", null, false, null, null, Map.of());
        service.createApplicationVersion(REGION, "team/shop", "v1", null, false, null, null, Map.of());
        service.createEnvironment(REGION, "team/shop", "prod", null, null, null, null, null, "v1", List.of(),
                List.of(), Map.of());
        service.createConfigurationTemplate(REGION, "a/b", "t/u", platform(), null, List.of(), Map.of("team", "c"));
        ElasticBeanstalkStoredResourceArns stored = new ElasticBeanstalkStoredResourceArns(service);

        assertTrue(stored.holds("application", place("ApplicationName", "a/b")));
        assertFalse(stored.holds("application", place("ApplicationName", "a/b/c")));
        assertTrue(stored.holds("applicationversion", place("ApplicationName", "a/b", "VersionLabel", "c/d")));
        assertFalse(stored.holds("applicationversion", place("ApplicationName", "a", "VersionLabel", "b/c/d")));
        assertTrue(stored.holds("environment", place("ApplicationName", "team/shop", "EnvironmentName", "prod")));
        assertFalse(stored.holds("environment", place("ApplicationName", "team", "EnvironmentName", "shop/prod")));
        assertFalse(stored.holds("environment", place("ApplicationName", "a", "EnvironmentName", "prod")));
        assertTrue(stored.holds("configurationtemplate", place("ApplicationName", "a/b", "TemplateName", "t/u")));
        assertFalse(stored.holds("configurationtemplate", place("ApplicationName", "a", "TemplateName", "b/t/u")));
        assertEquals(Map.of("team", "c"), stored.storedTags(
                "arn:aws:elasticbeanstalk:us-east-1:000000000000:configurationtemplate/a/b/t/u"));

        Map<String, String> other = new HashMap<>(place("ApplicationName", "a/b"));
        other.put("Account", "111111111111");
        assertFalse(stored.holds("application", other));
        other = new HashMap<>(place("ApplicationName", "a/b"));
        other.put("Region", "eu-west-1");
        assertFalse(stored.holds("application", other));
        other = new HashMap<>(place("ApplicationName", "a/b"));
        other.put("Partition", "aws-cn");
        assertFalse(stored.holds("application", other));
    }

    private static ElasticBeanstalkService.TemplateSource platform() {
        return new ElasticBeanstalkService.TemplateSource("64bit Amazon Linux 2023 v4.3.0 running Docker", null, null,
                null, null);
    }

    private static Map<String, String> place(String... names) {
        Map<String, String> values = new HashMap<>(Map.of("Partition", "aws", "Region", REGION,
                "Account", "000000000000"));
        for (int index = 0; index < names.length; index += 2) {
            values.put(names[index], names[index + 1]);
        }
        return values;
    }
}
