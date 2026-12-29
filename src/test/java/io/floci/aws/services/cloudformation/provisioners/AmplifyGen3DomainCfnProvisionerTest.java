package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.amplifygen3.AmplifyGen3TestService;
import io.floci.aws.services.amplifygen3.model.Gen3Domain;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

class AmplifyGen3DomainCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "000000000000";
    private static final String STACK = "site";
    private static final String TYPE = "AWS::AmplifyGen3::DomainAssociation";
    private static final String ARN = "arn:aws:amplifygen3:eu-west-1:000000000000:app/shop/domain/www.site.test";
    private static final String DOMAIN = """
            {"AppName":"shop","DomainName":"www.site.test","DnsManagementType":"MANUAL",
             "Routing":{"Redirect":{"TargetUrl":"https://%s","StatusCode":"HTTP_302"}},
             "Tags":[{"Key":"%s","Value":"1"}]}""";

    private final AmplifyGen3TestService services = AmplifyGen3TestService.create(ACCOUNT, REGION,
            mock(CloudWatchLogsService.class), new MutableClock(), 0);
    private final AmplifyGen3DomainCfnProvisioner provisioner = new AmplifyGen3DomainCfnProvisioner(
            services.domains(), services.gen3(), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
    private final CloudFormationTemplateEngine engine =
            CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, STACK, MAPPER, value -> value);
    private final StackResource resource = new StackResource();
    private JsonNode applied;

    @BeforeEach
    void createTheApp() {
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":"
                + "{\"ExecutionRoleArn\":\"arn:aws:iam::000000000000:role/site\"}}";
        services.gen3().createApp(MAPPER.readTree("{\"AppName\":\"shop\",\"DefaultEnvironmentsConfiguration\":["
                + environment.formatted("PRODUCTION") + "," + environment.formatted("PREVIEW") + "]}"), REGION);
        resource.setLogicalId("Domain");
        resource.setResourceType(TYPE);
    }

    @Test
    void domainIsUpdatedInPlaceRolledBackAndDeleted() {
        provision(DOMAIN.formatted("site.test", "a"), null);
        assertEquals(ARN, resource.getPhysicalId());
        assertEquals(Set.of("DomainAssociationArn", "CreatedAt"), resource.getAttributes().keySet());
        assertEquals(ARN, resource.getAttributes().get("DomainAssociationArn"));
        Gen3Domain before = domain();
        assertEquals(new Gen3Domain.Routing(null, "https://site.test", 302), before.routing());
        assertEquals(Map.of("a", "1"), before.tags());

        provision(DOMAIN.formatted("new.test", "b"), ARN);
        assertEquals("https://new.test", domain().routing().targetUrl());
        assertEquals(Map.of("b", "1"), domain().tags());

        provisioner.rollbackUpdate(resource);
        assertEquals(before, domain());

        provisioner.delete(resource, REGION);
        provisioner.delete(resource, REGION);
        assertTrue(services.domains().list(null, null, REGION).items().isEmpty());
    }

    @Test
    void refusalsAreThoseOfAResourceHandler() {
        provision(DOMAIN.formatted("site.test", "a"), null);

        assertEquals("AlreadyExists", refused(DOMAIN.formatted("site.test", "a"), null));
        assertEquals("NotFound", refused(DOMAIN.formatted("site.test", "a").replace("shop", "blog"), null));
        assertEquals("ValidationError", refused(DOMAIN.formatted("site.test", "a").replace("MANUAL", "ROUTE_53"), ARN));
        assertEquals("InvalidRequest", refused(DOMAIN.formatted("site.test", "a")
                .replace("\"AppName\"", "\"DomainAssociationArn\":\"" + ARN + "\",\"AppName\""), null));
    }

    private Gen3Domain domain() {
        return services.domains().get("shop", "www.site.test", REGION);
    }

    private String refused(String properties, String priorPhysicalId) {
        return assertThrows(AwsException.class, () -> provision(properties, priorPhysicalId)).getErrorCode();
    }

    private void provision(String properties, String priorPhysicalId) {
        JsonNode props = MAPPER.readTree(properties);
        provisioner.provision(resource, props, new ProvisionContext(engine, REGION, ACCOUNT, STACK, priorPhysicalId,
                event -> { }, applied));
        applied = props;
    }
}
