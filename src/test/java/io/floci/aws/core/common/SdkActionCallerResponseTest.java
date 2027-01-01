package io.floci.aws.core.common;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What a call reads from the answer of a service, which a local server gives here. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SdkActionCallerResponseTest {

    private static final String ASSET = "{'Domain':'d','Repository':'r','Format':'npm','Package':'p','PackageVersion':'1','Asset':'a'}";

    private HttpServer server;
    private SdkActionCaller caller;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.start();
        io.quarkus.vertx.http.HttpServer listener = mock();
        when(listener.getLocalBaseUri()).thenReturn(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
        caller = new SdkActionCaller(mock(IamService.class), listener, JacksonConfig.jsonMapper());
    }

    @AfterEach
    void stopServer() {
        caller.close();
        server.stop(0);
    }

    private void answer(int status, String headers, byte[] body) {
        server.createContext("/", exchange -> {
            try (exchange) {
                if (headers != null) {
                    for (String header : headers.split(";")) {
                        exchange.getResponseHeaders().add(header.split("=", 2)[0], header.split("=", 2)[1]);
                    }
                }
                exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
                exchange.getResponseBody().write(body);
            }
        });
    }

    private static byte[] bytes(String body) {
        return (body == null ? "" : body.replace('\'', '"')).getBytes(StandardCharsets.UTF_8);
    }

    private static JsonNode request(String request) {
        return JacksonConfig.jsonMapper().readTree(bytes(request));
    }

    private String call(String target, String request) {
        String[] action = target.split(":");
        return caller.call(action[0], action[1], request(request), "us-east-1",
                new SdkActionCaller.Caller("arn:aws:iam::000000000000:role/r", "s"), Duration.ofSeconds(10)).toString();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "apigateway:getRestApi|{'RestApiId':'a'}|200||{'id':'a','createdDate':1798458599,'endpointConfiguration':{'types':['REGIONAL']},'tags':{},'other':1}|{'CreatedDate':'2026-12-28T11:49:59Z','EndpointConfiguration':{'Types':['REGIONAL']},'Id':'a','Tags':{}}",
            "apigateway:getResources|{'RestApiId':'a'}|200||{'item':[{'id':'r','path':'/'}]}|{'Items':[{'Id':'r','Path':'/'}]}",
            "apigateway:deleteRestApi|{'RestApiId':'a'}|202||deleted|{}",
            "lambda:invoke|{'FunctionName':'f'}|200|X-Amz-Executed-Version=$LATEST;X-Amz-Function-Error=Unhandled|{'b':1}|{'ExecutedVersion':'$LATEST','FunctionError':'Unhandled','Payload':'{\\'b\\':1}','StatusCode':200}",
            "lambda:invoke|{'FunctionName':'f'}|204|||{'Payload':'','StatusCode':204}",
            "signin:createOAuth2Token|{'TokenInput':{'ClientId':'c','GrantType':'g'}}|200||{'accessToken':{'accessKeyId':'k'},'tokenType':'t','expiresIn':900,'other':1}|{'TokenOutput':{'AccessToken':{'AccessKeyId':'k'},'ExpiresIn':900,'TokenType':'t'}}",
            "appconfigdata:getLatestConfiguration|{'ConfigurationToken':'t'}|200|Next-Poll-Interval-In-Seconds=60|on|{'Configuration':'on','NextPollIntervalInSeconds':60}",
            "codeartifact:getPackageVersionAsset|" + ASSET + "|200|X-PackageVersion=1|hi|{'PackageVersion':'1','Asset':'hi'}",
    })
    void aRestJsonAnswer_isReadFromItsHeadersStatusAndBody(String target, String request, int status, String headers,
                                                           String body, String expected) {
        answer(status, headers, bytes(body));

        assertEquals(expected.replace('\'', '"'), call(target, request));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "kms:listAliases|{}||{'Aliases':[|ListAliases could not be read: it is not well-formed JSON",
            "signin:createOAuth2Token|{'TokenInput':{'ClientId':'c','GrantType':'g'}}||{'accessToken':|CreateOAuth2Token could not be read: it is not well-formed JSON",
            "apigateway:getRestApi|{'RestApiId':'a'}||<html/>|GetRestApi could not be read: it is not well-formed JSON",
            "appconfigdata:getLatestConfiguration|{'ConfigurationToken':'t'}|Next-Poll-Interval-In-Seconds=soon|on|GetLatestConfiguration could not be read: For input string: 'soon'",
    })
    void anAnswerThatDoesNotRead_isRefused(String target, String request, String headers, String body, String message) {
        answer(200, headers, bytes(body));

        assertEquals("The response of " + message.replace('\'', '"'),
                assertThrows(AwsException.class, () -> call(target, request)).getMessage());
    }

    @Test
    void aStreamedBodyThatIsNotText_isReadByNoCallButIsDelivered() {
        answer(200, null, new byte[] {'a', (byte) 0xff});

        assertEquals("Failed to convert 'Asset' to string", assertThrows(SdkActionCaller.UnreadableBodyException.class,
                () -> call("codeartifact:getPackageVersionAsset", ASSET)).getMessage());
        assertDoesNotThrow(() -> caller.deliver("codeartifact", "getPackageVersionAsset", request(ASSET), "us-east-1",
                new SdkActionCaller.Caller("arn:aws:iam::000000000000:role/r", "s")));
    }
}
