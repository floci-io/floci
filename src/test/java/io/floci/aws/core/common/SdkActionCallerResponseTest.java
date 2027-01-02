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
        // Qualified because of the HttpServer of the JDK above.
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
                        exchange.getResponseHeaders().add(header.split("=", 2)[0],
                                header.split("=", 2)[1].replace('\'', '"'));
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
            "s3:listObjectsV2|{'Bucket':'b'}||<ListBucketResult xmlns='u'><IsTruncated>false</IsTruncated><Contents><Key>a</Key><Size>0</Size><ETag>&quot;e&quot;</ETag><ChecksumAlgorithm>CRC32</ChecksumAlgorithm></Contents><Contents><Key>b</Key></Contents><Prefix></Prefix></ListBucketResult>|{'Contents':[{'ChecksumAlgorithm':['CRC32'],'ETag':'\\'e\\'','Key':'a','Size':0},{'Key':'b'}],'IsTruncated':false,'Prefix':''}",
            "s3:listObjectsV2|{'Bucket':'b'}||<ListBucketResult><KeyCount>0</KeyCount></ListBucketResult>|{'KeyCount':0}",
            "s3:getBucketAcl|{'Bucket':'b'}||<AccessControlPolicy><AccessControlList><Grant><Grantee xmlns:xsi='http://www.w3.org/2001/XMLSchema-instance' xsi:type='CanonicalUser'><ID>i</ID></Grantee><Permission>READ</Permission></Grant></AccessControlList></AccessControlPolicy>|{'Grants':[{'Grantee':{'Id':'i','Type':'CanonicalUser'},'Permission':'READ'}]}",
            "s3:getBucketLocation|{'Bucket':'b'}||<LocationConstraint xmlns='u'>eu-west-1</LocationConstraint>|{'LocationConstraint':'eu-west-1'}",
            "s3:getBucketLocation|{'Bucket':'b'}||<LocationConstraint xmlns='u'/>|{'LocationConstraint':''}",
            "s3:getBucketVersioning|{'Bucket':'b'}||<VersioningConfiguration/>|{}",
            "s3:getBucketPolicy|{'Bucket':'b'}||{'Version':'1'}|{'Policy':'{\\'Version\\':\\'1\\'}'}",
            "s3:deleteObject|{'Bucket':'b','Key':'k'}|||{}",
            "s3:headObject|{'Bucket':'b','Key':'k'}|Content-Length=7;ETag='e';Last-Modified=Mon, 28 Dec 2026 11:49:43 GMT;Expires=never;x-amz-meta-zz=1;x-amz-object-lock-retain-until-date=2027-01-01T00:00:00Z;x-amz-server-side-encryption-bucket-key-enabled=true||{'BucketKeyEnabled':true,'ContentLength':7,'ETag':'\\'e\\'','Expires':'never','LastModified':'2026-12-28T11:49:43Z','Metadata':{'zz':'1'},'ObjectLockRetainUntilDate':'2027-01-01T00:00:00Z'}",
            "s3:getObject|{'Bucket':'b','Key':'k'}|Content-Type=text/plain|hi|{'ContentLength':2,'ContentType':'text/plain','Metadata':{},'Body':'hi'}",
            "route53:listHostedZones|{}||<ListHostedZonesResponse><HostedZones><HostedZone><Id>/hostedzone/Z</Id><Config><PrivateZone>true</PrivateZone></Config><ResourceRecordSetCount>3</ResourceRecordSetCount></HostedZone></HostedZones><MaxItems>1</MaxItems></ListHostedZonesResponse>|{'HostedZones':[{'Config':{'PrivateZone':true},'Id':'Z','ResourceRecordSetCount':3}],'MaxItems':'1'}",
            "route53:listHostedZonesByName|{}||<ListHostedZonesByNameResponse><HostedZones><HostedZone><Id>/hostedzone/Z</Id></HostedZone></HostedZones></ListHostedZonesByNameResponse>|{'HostedZones':[{'Id':'/hostedzone/Z'}]}",
            "cloudfront:getDistributionConfig|{'Id':'E'}|ETag=E1|<DistributionConfig><Comment>c</Comment><Enabled>false</Enabled></DistributionConfig>|{'DistributionConfig':{'Comment':'c','Enabled':false},'ETag':'E1'}",
    })
    void aRestXmlAnswer_isReadFromItsHeadersAndBody(String target, String request, String headers, String body,
                                                    String expected) {
        answer(200, headers, bytes(body));

        assertEquals(expected.replace('\'', '"'), call(target, request));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "headObject|404|S3.NoSuchKeyException|(Service: S3, Status Code: 404, Request ID: r, Extended Request ID: x) (SDK Attempt Count: 1) (Service: S3, Status Code: 404, Request ID: r, Extended Request ID: x)",
            "headObject|403|S3.S3Exception|Forbidden (Service: S3, Status Code: 403, Request ID: r, Extended Request ID: x)",
            "headObject|412|S3.S3Exception|Precondition Failed (Service: S3, Status Code: 412, Request ID: r, Extended Request ID: x)",
            "getObject|304|S3.S3Exception|(Service: S3, Status Code: 304, Request ID: r, Extended Request ID: x) (SDK Attempt Count: 1)",
    })
    void anErrorWithoutABody_isWordedAsTheSdkWordsIt(String api, int status, String error, String message) {
        answer(status, "x-amzn-RequestId=r;x-amz-id-2=x", new byte[0]);

        SdkActionCaller.ServiceException refused = assertThrows(SdkActionCaller.ServiceException.class,
                () -> call("s3:" + api, "{'Bucket':'b','Key':'k'}"));
        assertEquals(error, refused.exceptionName());
        assertEquals(message, refused.sdkMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "route53:getHostedZone|{'Id':'Z'}||<GetHostedZoneResponse>|GetHostedZone could not be read: it is not well-formed XML",
            "s3:listObjectsV2|{'Bucket':'b'}||<ListBucketResult><KeyCount>x</KeyCount></ListBucketResult>|ListObjectsV2 could not be read: For input string: 'x'",
            "s3:getObject|{'Bucket':'b','Key':'k'}|Last-Modified=soon|hi|GetObject could not be read: Text 'soon' could not be parsed at index 0",
            "kms:listAliases|{}||{'Aliases':[|ListAliases could not be read: it is not well-formed JSON",
            "signin:createOAuth2Token|{'TokenInput':{'ClientId':'c','GrantType':'g'}}||{'accessToken':|CreateOAuth2Token could not be read: it is not well-formed JSON",
            "apigateway:getRestApi|{'RestApiId':'a'}||<html/>|GetRestApi could not be read: it is not well-formed JSON",
            "appconfigdata:getLatestConfiguration|{'ConfigurationToken':'t'}|Next-Poll-Interval-In-Seconds=soon|on|GetLatestConfiguration could not be read: For input string: 'soon'",
    })
    void anAnswerThatDoesNotRead_isRefused(String target, String request, String headers, String body, String message) {
        answer(200, headers, bytes(body));

        assertEquals("The response of " + message,
                assertThrows(AwsException.class, () -> call(target, request)).getMessage().replace('"', '\''));
    }

    @Test
    void aCborAnswer_isReadFromItsBody() {
        answer(200, "Content-Type=application/cbor", JacksonConfig.cborMapper().writeValueAsBytes(
                request("{'Name':'b','CreationTime':1798460700.108,'State':'CREATING','Other':1}")));

        assertEquals("{\"CreationTime\":\"2026-12-28T12:25:00.108Z\",\"Name\":\"b\",\"State\":\"CREATING\"}",
                call("eventbridgev2:createEventBus", "{'Name':'b'}"));
    }

    @Test
    void aMalformedCborAnswer_isRefused() {
        answer(200, "Content-Type=application/cbor", new byte[] {(byte) 0xa1, 0x64, 'N'});

        assertEquals("The response of CreateEventBus could not be read: it is not well-formed CBOR",
                assertThrows(AwsException.class, () -> call("eventbridgev2:createEventBus", "{'Name':'b'}")).getMessage());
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
