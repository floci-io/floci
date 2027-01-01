package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SdkResponseReaderTest {

    private static String read(String service, String action, String answer) {
        return SdkResponseReader.read(SdkModels.service(service).orElseThrow(), action,
                JacksonConfig.jsonMapper().readTree(answer)).toString();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "cloudwatchlogs|describeLogGroups|{'logGroups':[{'storedBytes':0,'arn':'a','creationTime':1798456280340}]}|{'LogGroups':[{'Arn':'a','CreationTime':1798456280340,'StoredBytes':0}]}",
            "cloudwatchlogs|listTagsForResource|{'tags':{'zeta':'1','Alpha':'2'}}|{'Tags':{'zeta':'1','Alpha':'2'}}",
            "cloudwatchlogs|describeMetricFilters|{'metricFilters':[{'metricTransformations':[{'defaultValue':0}]}]}|{'MetricFilters':[{'MetricTransformations':[{'DefaultValue':0.0}]}]}",
            "cloudwatchlogs|putRetentionPolicy|{}|{}",
            "cloudwatchlogs|putRetentionPolicy|{'logGroupName':'g'}|{}",
            "dynamodb|getItem|{'Item':{'z':{'NULL':true},'b':{'BOOL':true},'s':{'SS':['x']},'bin':{'B':'aGk='}}}|{'Item':{'z':{'Nul':true},'b':{'Bool':true},'s':{'Ss':['x']},'bin':{'B':'hi'}}}",
            "ecs|describeClusters|{'failures':[{'reason':'MISSING','arn':'a'}],'clusters':[]}|{'Clusters':[],'Failures':[{'Arn':'a','Reason':'MISSING'}]}",
            "kms|listAliases|{'Truncated':false,'Aliases':[],'NextMarker':null,'Unknown':1}|{'Aliases':[],'Truncated':false}",
            "sqs|listQueues|{}|{}",
    })
    void aResponse_hasTheNamesOfTheSdkInTheirOrder(String service, String action, String answer, String expected) {
        assertEquals(expected.replace('\'', '"'), read(service, action, answer.replace('\'', '"')));
    }

    @ParameterizedTest
    @CsvSource({
            "1798456294.067, 2026-12-28T11:11:34.067Z", "1798456294, 2026-12-28T11:11:34Z",
            "1.7984562945E9, 2026-12-28T11:11:34.500Z", "'\"2026-12-28T11:11:34.000Z\"', 2026-12-28T11:11:34Z"
    })
    void aTimestamp_isIsoTextWithoutZeroMilliseconds(String wire, String expected) {
        assertEquals("{\"KeyMetadata\":{\"CreationDate\":\"" + expected + "\"}}",
                read("kms", "describeKey", "{\"KeyMetadata\":{\"CreationDate\":" + wire + "}}"));
    }

    @ParameterizedTest
    @CsvSource({"0.5343855023384094, 0.5343855", "0.0005427136202342808, 5.427136E-4", "1, 1.0"})
    void aFloat_hasTheDigitsOfSinglePrecision(String wire, String expected) {
        assertEquals("{\"SentimentScore\":{\"Mixed\":" + expected + "}}",
                read("comprehend", "detectSentiment", "{\"SentimentScore\":{\"Mixed\":" + wire + "}}"));
    }

    @Test
    void aBlob_isItsText() {
        assertEquals("{\"Plaintext\":\"hi\uFFFD\"}", read("kms", "generateRandom", "{\"Plaintext\":\"aGn/\"}"));
    }
}
