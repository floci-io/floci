package io.floci.aws.services.apigateway;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.tls.TlsCertificateGenerator.LeafUsage;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.ApiGatewayRequests;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.bouncycastle.asn1.x500.X500Name;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.ClientCertificate;
import software.amazon.awssdk.services.apigateway.model.GenerateClientCertificateResponse;
import software.amazon.awssdk.services.apigateway.model.IntegrationType;
import software.amazon.awssdk.services.apigateway.model.Op;
import software.amazon.awssdk.services.apigateway.model.PatchOperation;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The certificates API Gateway presents to a stage's HTTP backends, from their creation to the backend's handshake. */
@QuarkusTest
class ApiGatewayClientCertificateIntegrationTest {

    private static final String INVALID_ID = "Invalid client certificate id specified";
    private static final String STAGE = "test";
    private static final String STAGE_CERTIFICATE = "/clientCertificateId";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    AcmService acm;

    private ApiGatewayClient client;

    @BeforeEach
    void createClient() {
        client = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                Apache5HttpClient.builder());
        cleanup.register(client::close);
    }

    @Test
    void aCertificateIsGeneratedDescribedTaggedAndDeleted() {
        GenerateClientCertificateResponse created =
                client.generateClientCertificate(r -> r.description("backend").tags(Map.of("team", "data")));
        String id = created.clientCertificateId();
        deleteAfterwards(id);
        assertTrue(id.matches("[a-z0-9]{6}"), id);
        assertEquals(Duration.ofDays(365), Duration.between(created.createdDate(), created.expirationDate()));
        X509Certificate certificate = Pem.parseCertificate(created.pemEncodedCertificate());
        assertEquals("CN=ApiGateway,L=Seattle,C=US", certificate.getSubjectX500Principal().getName());
        assertEquals(certificate.getSubjectX500Principal(), certificate.getIssuerX500Principal());
        assertEquals(created.expirationDate(), certificate.getNotAfter().toInstant());

        given().get("/clientcertificates/" + id).then().statusCode(200)
                .body("keySet()", equalTo(Set.of("clientCertificateId", "description",
                        "pemEncodedCertificate", "createdDate", "expirationDate", "tags")));
        client.updateClientCertificate(r -> r.clientCertificateId(id).patchOperations(replace("/description", "new")));
        String arn = "arn:aws:apigateway:us-east-1::/clientcertificates/" + id;
        client.tagResource(r -> r.resourceArn(arn).tags(Map.of("tier", "web")));
        client.untagResource(r -> r.resourceArn(arn).tagKeys("team"));
        assertEquals("new", client.getClientCertificate(r -> r.clientCertificateId(id)).description());
        assertEquals(Map.of("tier", "web"), client.getClientCertificate(r -> r.clientCertificateId(id)).tags());
        assertEquals(Map.of("tier", "web"), client.getTags(r -> r.resourceArn(arn)).tags());

        assertRefused(400, "Invalid patch path  '/x' specified for op 'replace'. Must be one of: [/description]",
                () -> client.updateClientCertificate(r -> r.clientCertificateId(id)
                        .patchOperations(replace("/description", "lost"), replace("/x", "y"))));
        assertRefused(400, "Invalid add operation with path: /description",
                () -> client.updateClientCertificate(r -> r.clientCertificateId(id).patchOperations(
                        PatchOperation.builder().op(Op.ADD).path("/description").value("lost").build())));
        assertEquals("new", client.getClientCertificate(r -> r.clientCertificateId(id)).description());

        given().delete("/clientcertificates/" + id).then().statusCode(202);
        assertRefused(404, INVALID_ID, () -> client.getClientCertificate(r -> r.clientCertificateId(id)));
        assertRefused(404, INVALID_ID, () -> client.deleteClientCertificate(r -> r.clientCertificateId(id)));
        assertRefused(404, INVALID_ID, () -> client.updateClientCertificate(r -> r.clientCertificateId(id)
                .patchOperations(replace("/description", "x"))));
    }

    @Test
    void tagsThatAreNoMapOfStringsAreRefused() {
        for (String tags : List.of("\"team\"", "{\"team\":null}", "{\"team\":7}")) {
            given().contentType("application/json").body("{\"description\":\"badly tagged\",\"tags\":" + tags + "}")
                    .post("/clientcertificates").then().statusCode(400);
        }
        assertTrue(client.getClientCertificatesPaginator(r -> { }).items().stream()
                .noneMatch(certificate -> "badly tagged".equals(certificate.description())));
    }

    @Test
    void certificatesAreListedInPages() {
        List<String> ids = new ArrayList<>();
        for (int index = 0; index < 3; index++) {
            ids.add(generate());
        }
        List<String> listed = client.getClientCertificatesPaginator(r -> r.limit(1)).items().stream()
                .map(ClientCertificate::clientCertificateId).toList();
        assertTrue(listed.containsAll(ids), listed.toString());
        assertEquals(1, client.getClientCertificates(r -> r.limit(1)).items().size());
    }

    @Test
    void aStageKeepsItsCertificateFromBeingDeleted() {
        String apiId = api("http://127.0.0.1:1/");
        String id = generate();
        assertRefused(400, INVALID_ID, () -> assign(apiId, "absent"));
        assertRefused(400, "Invalid remove operation with path: " + STAGE_CERTIFICATE,
                () -> client.updateStage(r -> r.restApiId(apiId).stageName(STAGE).patchOperations(
                        PatchOperation.builder().op(Op.REMOVE).path(STAGE_CERTIFICATE).build())));
        assertNull(stageCertificate(apiId));

        assign(apiId, id);
        assertEquals(id, stageCertificate(apiId));
        assertRefused(400, "Cannot delete client certificate. Certificate ID '" + id + "', is referenced in stage "
                + STAGE + ".", () -> client.deleteClientCertificate(r -> r.clientCertificateId(id)));

        assign(apiId, "");
        assertNull(stageCertificate(apiId));
        client.deleteClientCertificate(r -> r.clientCertificateId(id));
    }

    @Test
    void aBackendIsPresentedTheCertificateOfTheStage() throws Exception {
        GenerateClientCertificateResponse generated = client.generateClientCertificate(r -> { });
        deleteAfterwards(generated.clientCertificateId());
        KeyPair keys = keyPair();
        X509Certificate imported = clientCertificate(keys, LeafUsage.CLIENT);
        String importedArn = importCertificate(keys, imported);
        HttpsServer backend = backendTrusting(Pem.parseCertificate(generated.pemEncodedCertificate()), imported);
        String apiId = api("https://localhost:" + backend.getAddress().getPort() + "/");

        given().get("/execute-api/" + apiId + "/" + STAGE + "/x").then().statusCode(502);
        assign(apiId, generated.clientCertificateId());
        presented(apiId, "CN=ApiGateway,L=Seattle,C=US");
        assign(apiId, importedArn);
        presented(apiId, "CN=gateway.example");
        assertRefusedDeletion(importedArn);

        assign(apiId, "");
        given().get("/execute-api/" + apiId + "/" + STAGE + "/x").then().statusCode(502);
    }

    @Test
    void aStageTakesOnlyAnAcmCertificateMadeForClients() throws Exception {
        String apiId = api("http://127.0.0.1:1/");
        assertRefused(400, "Certificate does not exist or is not owned by the caller's account.",
                () -> assign(apiId, "arn:aws:acm:us-east-1:000000000000:certificate/"
                        + "00000000-0000-0000-0000-000000000000"));
        assertRefused(400, "Certificate does not exist or is not owned by the caller's account.",
                () -> assign(apiId, "arn:aws:acm"));
        KeyPair keys = keyPair();
        String forServers = importCertificate(keys, clientCertificate(keys, LeafUsage.CODE_SIGNING));
        AwsServiceException refusal = assertThrows(AwsServiceException.class, () -> assign(apiId, forServers));
        assertEquals("ACM certificate Extended Key Usage must include clientAuth when present, but found "
                + "[{Name: CODE_SIGNING,OID: 1.3.6.1.5.5.7.3.3}].", refusal.awsErrorDetails().errorMessage());
        assertNull(stageCertificate(apiId));
    }

    private void assertRefusedDeletion(String certificateArn) {
        assertThrows(RuntimeException.class, () -> acm.deleteCertificate(certificateArn, "us-east-1"));
        assertNotEquals(null, acm.describeCertificate(certificateArn, "us-east-1"));
    }

    private static void presented(String apiId, String subject) {
        given().get("/execute-api/" + apiId + "/" + STAGE + "/x").then().statusCode(200)
                .body("subject", equalTo(subject));
    }

    private String generate() {
        String id = client.generateClientCertificate(r -> { }).clientCertificateId();
        deleteAfterwards(id);
        return id;
    }

    private void deleteAfterwards(String id) {
        cleanup.register(() -> given().delete("/clientcertificates/" + id));
    }

    private void assign(String apiId, String certificateId) {
        client.updateStage(r -> r.restApiId(apiId).stageName(STAGE)
                .patchOperations(replace(STAGE_CERTIFICATE, certificateId)));
    }

    private String stageCertificate(String apiId) {
        return client.getStage(r -> r.restApiId(apiId).stageName(STAGE)).clientCertificateId();
    }

    private static PatchOperation replace(String path, String value) {
        return PatchOperation.builder().op(Op.REPLACE).path(path).value(value).build();
    }

    /** An API whose every request goes to {@code backend}, deployed to the stage. */
    private String api(String backend) {
        String apiId = client.createRestApi(r -> r.name("client-certificates")).id();
        cleanup.register(() -> client.deleteRestApi(r -> r.restApiId(apiId)));
        String resourceId = client.createResource(r -> r.restApiId(apiId)
                .parentId(ApiGatewayRequests.rootResourceId(apiId)).pathPart("{proxy+}")).id();
        client.putMethod(r -> r.restApiId(apiId).resourceId(resourceId).httpMethod("GET").authorizationType("NONE"));
        client.putIntegration(r -> r.restApiId(apiId).resourceId(resourceId).httpMethod("GET")
                .type(IntegrationType.HTTP_PROXY).integrationHttpMethod("GET").uri(backend)
                .tlsConfig(tls -> tls.insecureSkipVerification(true)));
        client.createDeployment(r -> r.restApiId(apiId).stageName(STAGE));
        return apiId;
    }

    /** A server that takes a request only with one of {@code trusted}, and answers the subject it was presented. */
    private HttpsServer backendTrusting(X509Certificate... trusted) throws Exception {
        CertificateGenerator.GeneratedCertificate own = new CertificateGenerator()
                .generateSelfSignedCertificate("localhost", List.of("localhost"), KeyAlgorithm.RSA_2048);
        KeyStore identity = KeyStore.getInstance("PKCS12");
        identity.load(null, null);
        identity.setKeyEntry("server", Pem.parsePrivateKey(own.privateKeyPem()), new char[0],
                new X509Certificate[] {Pem.parseCertificate(own.certificatePem())});
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(identity, new char[0]);
        KeyStore anchors = KeyStore.getInstance("PKCS12");
        anchors.load(null, null);
        for (X509Certificate certificate : trusted) {
            anchors.setCertificateEntry(certificate.getSubjectX500Principal().getName(), certificate);
        }
        TrustManagerFactory trustManagers =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(anchors);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null);

        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(context) {
            @Override
            public void configure(HttpsParameters parameters) {
                SSLParameters required = context.getDefaultSSLParameters();
                required.setNeedClientAuth(true);
                parameters.setSSLParameters(required);
            }
        });
        server.createContext("/", exchange -> {
            String subject = ((HttpsExchange) exchange).getSSLSession().getPeerPrincipal().getName();
            byte[] body = ("{\"subject\":\"" + subject + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        cleanup.register(() -> server.stop(0));
        return server;
    }

    private String importCertificate(KeyPair keys, X509Certificate certificate) throws Exception {
        String arn = acm.importCertificate(pem("CERTIFICATE", certificate.getEncoded()),
                pem("PRIVATE KEY", keys.getPrivate().getEncoded()), null, null, Map.of(), "us-east-1").getArn();
        cleanup.register(() -> acm.deleteCertificate(arn, "us-east-1"));
        return arn;
    }

    private static KeyPair keyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    /** Valid both now and at the time the application's test clock stands still at. */
    private static X509Certificate clientCertificate(KeyPair keys, LeafUsage usage) throws Exception {
        X500Name name = new X500Name("CN=gateway.example");
        return new CertificateGenerator().signCertificate(name, keys.getPublic(), name, keys.getPrivate(),
                List.of("gateway.example"), false, usage, Instant.parse("2025-12-01T00:00:00Z"),
                Instant.parse("2045-12-01T00:00:00Z"));
    }

    private static String pem(String label, byte[] encoded) {
        return "-----BEGIN " + label + "-----\n" + Base64.getMimeEncoder().encodeToString(encoded) + "\n-----END "
                + label + "-----\n";
    }

    private static void assertRefused(int status, String message, Runnable call) {
        AwsServiceException refusal = assertThrows(AwsServiceException.class, call::run);
        assertEquals(message, refusal.awsErrorDetails().errorMessage());
        assertEquals(status, refusal.statusCode());
        assertFalse(refusal.awsErrorDetails().errorCode().isEmpty());
    }
}
