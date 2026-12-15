package io.floci.aws.services.iot.model;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iot.rules.RuleSql;
import io.floci.aws.services.iot.rules.RuleSqlParser;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class IotTopicRuleTest {

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();

    @Test
    void theParsedStatementIsNeverPersisted() throws Exception {
        IotTopicRule rule = new IotTopicRule();
        rule.setRuleName("persistenceRule");
        rule.setSql("SELECT * FROM 'a/b'");
        rule.setCompiledSql(RuleSql.Compilation.of(RuleSqlParser.parse(rule.getSql())));

        String json = objectMapper.writeValueAsString(rule);

        assertFalse(json.contains("compiledSql"), json);
        assertNull(objectMapper.readValue(json, IotTopicRule.class).getCompiledSql());
    }

    @Test
    void changingTheSqlDropsTheParsedStatement() {
        IotTopicRule rule = new IotTopicRule();
        rule.setSql("SELECT * FROM 'a/b'");
        rule.setCompiledSql(RuleSql.Compilation.of(RuleSqlParser.parse(rule.getSql())));
        assertNotNull(rule.getCompiledSql());

        rule.setSql("SELECT * FROM 'c/d'");

        assertNull(rule.getCompiledSql());
    }
}
