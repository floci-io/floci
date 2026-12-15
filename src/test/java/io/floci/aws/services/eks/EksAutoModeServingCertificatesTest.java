package io.floci.aws.services.eks;

import io.floci.aws.core.common.JacksonConfig;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.ExtensionsGenerator;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EksAutoModeServingCertificatesTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final List<String> SERVING = List.of("digital signature", "server auth");
    private static final Map<String, EksAutoModeServingCertificates.Node> NODES = Map.of("i-1",
            new EksAutoModeServingCertificates.Node("i-1", Set.of("i-1", "ip-10-0-1-21.ec2.internal"),
                    Set.of("10.0.1.21")));

    @Test
    void aNodesRequestNamingOnlyItsInstanceIsApproved() {
        JsonNode requests = list(request("csr-own", "system:node:i-1", EksAutoModeServingCertificates.SIGNER, SERVING,
                "CN=system:node:i-1, O=system:nodes", dns("i-1"), dns("ip-10-0-1-21.ec2.internal"),
                ip("10.0.1.21")));

        assertEquals(List.of("csr-own"), EksAutoModeServingCertificates.approvable(requests, NODES));
    }

    @Test
    void requestsNamingAnythingButTheNodesOwnInstanceAreLeftPending() {
        String subject = "CN=system:node:i-1, O=system:nodes";
        JsonNode requests = list(
                request("other-address", "system:node:i-1", EksAutoModeServingCertificates.SIGNER, SERVING, subject,
                        dns("i-1"), ip("10.0.1.99")),
                request("other-name", "system:node:i-1", EksAutoModeServingCertificates.SIGNER, SERVING, subject,
                        dns("i-1"), dns("kubernetes.default")),
                request("no-names", "system:node:i-1", EksAutoModeServingCertificates.SIGNER, SERVING, subject),
                request("other-subject", "system:node:i-1", EksAutoModeServingCertificates.SIGNER, SERVING,
                        "CN=system:node:i-2, O=system:nodes", dns("i-1")),
                request("extra-subject", "system:node:i-1", EksAutoModeServingCertificates.SIGNER, SERVING,
                        "CN=system:node:i-1, O=system:nodes, OU=admins", dns("i-1")),
                request("client-usage", "system:node:i-1", EksAutoModeServingCertificates.SIGNER,
                        List.of("digital signature", "server auth", "client auth"), subject, dns("i-1")),
                request("other-signer", "system:node:i-1", "kubernetes.io/kube-apiserver-client-kubelet", SERVING,
                        subject, dns("i-1")),
                request("other-node", "system:node:i-2", EksAutoModeServingCertificates.SIGNER, SERVING,
                        "CN=system:node:i-2, O=system:nodes", dns("i-2")),
                request("not-a-node", "admin", EksAutoModeServingCertificates.SIGNER, SERVING, subject, dns("i-1")));

        assertEquals(List.of(), EksAutoModeServingCertificates.approvable(requests, NODES));
    }

    /**
     * Kubernetes signs the names of a request's first extension request; one with a second, naming the node's own
     * instance after foreign names, is refused rather than checked on either.
     */
    @Test
    void aRequestWithTwoExtensionRequestsIsLeftPending() {
        ObjectNode request = request("csr-two", "system:node:i-1", EksAutoModeServingCertificates.SIGNER, SERVING,
                "CN=system:node:i-1, O=system:nodes", dns("i-1"));
        request.withObject("spec").put("request", pkcs10("CN=system:node:i-1, O=system:nodes",
                new GeneralName[]{dns("kubernetes.default"), ip("10.0.1.99")}, new GeneralName[]{dns("i-1")}));

        assertEquals(List.of(), EksAutoModeServingCertificates.approvable(list(request), NODES));
    }

    @Test
    void aRequestAlreadyDecidedIsLeftAlone() {
        ObjectNode decided = request("csr-denied", "system:node:i-1", EksAutoModeServingCertificates.SIGNER, SERVING,
                "CN=system:node:i-1, O=system:nodes", dns("i-1"));
        decided.putObject("status").putArray("conditions").addObject().put("type", "Denied").put("status", "True");

        assertEquals(List.of(), EksAutoModeServingCertificates.approvable(list(decided), NODES));
    }

    static JsonNode list(JsonNode... requests) {
        ObjectNode list = MAPPER.createObjectNode();
        ArrayNode items = list.putArray("items");
        for (JsonNode request : requests) {
            items.add(request);
        }
        return list;
    }

    /** A CertificateSigningRequest {@code user} made, its PKCS#10 request for {@code subject} and {@code names}. */
    static ObjectNode request(String name, String user, String signer, List<String> usages, String subject,
            GeneralName... names) {
        ObjectNode request = MAPPER.createObjectNode();
        request.putObject("metadata").put("name", name);
        ObjectNode spec = request.putObject("spec");
        spec.put("signerName", signer).put("username", user).put("request",
                names.length == 0 ? pkcs10(subject) : pkcs10(subject, names));
        usages.forEach(spec.putArray("usages")::add);
        request.putObject("status");
        return request;
    }

    static GeneralName dns(String name) {
        return new GeneralName(GeneralName.dNSName, name);
    }

    static GeneralName ip(String address) {
        return new GeneralName(GeneralName.iPAddress, address);
    }

    /** A PKCS#10 request for {@code subject} with one extension request for each of {@code attributes}' names. */
    private static String pkcs10(String subject, GeneralName[]... attributes) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(256);
            KeyPair key = generator.generateKeyPair();
            JcaPKCS10CertificationRequestBuilder builder = new JcaPKCS10CertificationRequestBuilder(
                    new X500Name(subject), key.getPublic());
            for (GeneralName[] names : attributes) {
                ExtensionsGenerator extensions = new ExtensionsGenerator();
                extensions.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(names));
                builder.addAttribute(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest, extensions.generate());
            }
            StringWriter pem = new StringWriter();
            try (JcaPEMWriter writer = new JcaPEMWriter(pem)) {
                writer.writeObject(builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(key.getPrivate())));
            }
            return Base64.getEncoder().encodeToString(pem.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
