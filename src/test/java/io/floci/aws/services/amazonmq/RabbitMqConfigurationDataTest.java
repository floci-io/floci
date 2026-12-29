package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RabbitMqConfigurationDataTest {

    @Test
    void settingsCommentsAndSectionsAreTaken() {
        String data = """
                # limits
                connection_max = 1000

                {{m7g.large.3}}
                connection_max=2000
                runtime_parameters.limits.shovel = 5
                {{m7g.large.3}}
                {{m7g.large.1}}
                {{m7g.large.1}}
                auth_backends.1 = oauth2
                """;
        RabbitMqConfigurationData.check(data);
        assertTrue(RabbitMqConfigurationData.hasSection(data));
        assertFalse(RabbitMqConfigurationData.hasSection("consumer_timeout = 1"));
        RabbitMqConfigurationData.check("");
    }

    @Test
    void theFirstLineAtFaultIsNamed() {
        assertRefused("invalid token at line 1", "<?xml version=\"1.0\"?><broker/>");
        assertRefused("invalid token at line 2", "heartbeat = 60\nheartbeat 60");
        assertRefused("invalid section [m7g.large.2] at line 2", "a = 1\n{{m7g.large.2}}\n{{m7g.large.2}}");
        assertRefused("invalid section [m7g.large.1] at line 1", "{{m7g.large.1}}\nvhost_max = 1");
        assertRefused("invalid section [m7g.large.3] at line 2", "{{m7g.large.1}}\n{{m7g.large.3}}");
        assertRefused("invalid key [heartbeat] in section [m7g.large.1] at line 2",
                "{{m7g.large.1}}\nheartbeat = 60\n{{m7g.large.1}}");
    }

    private static void assertRefused(String reason, String data) {
        assertEquals("The specified configuration data could not be parsed for reason [" + reason
                + "]. Check your syntax.", assertThrows(AwsException.class,
                () -> RabbitMqConfigurationData.check(data)).getMessage());
    }
}
