package io.floci.aws.services.elbv2;

import io.floci.aws.services.elbv2.model.TargetGroup;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ElbV2ProtocolVersionsTest {

    /** The table under "Protocol version" in the target groups page of the user guide. */
    @ParameterizedTest
    @CsvSource({
            "HTTP1,HTTP_1_1,GET,text/plain,true",
            "HTTP1,HTTP_2,GET,text/plain,true",
            "HTTP1,HTTP_2,POST,application/grpc,false",
            "HTTP2,HTTP_1_1,GET,text/plain,false",
            "HTTP2,HTTP_2,GET,text/plain,true",
            "HTTP2,HTTP_2,POST,application/grpc+proto,true",
            "GRPC,HTTP_1_1,POST,application/grpc,false",
            "GRPC,HTTP_2,GET,text/plain,false",
            "GRPC,HTTP_2,POST,text/plain,true",
            "GRPC,HTTP_2,POST,application/grpc,true"})
    void acceptsTheCombinationsTheGuideListsAsSuccess(String protocolVersion, HttpVersion version, String method,
                                                      String contentType, boolean accepted) {
        assertEquals(accepted, ElbV2ProtocolVersions.accepts(group("HTTP", protocolVersion), version,
                HttpMethod.valueOf(method), contentType));
    }

    @Test
    void aGroupWithNoProtocolVersionTakesHttp1() {
        assertFalse(ElbV2ProtocolVersions.sendsHttp2(group("HTTPS", null)));
        assertFalse(ElbV2ProtocolVersions.sendsHttp2(group("TCP", "HTTP2")));
    }

    private static TargetGroup group(String protocol, String protocolVersion) {
        TargetGroup group = new TargetGroup();
        group.setProtocol(protocol);
        group.setProtocolVersion(protocolVersion);
        return group;
    }
}
