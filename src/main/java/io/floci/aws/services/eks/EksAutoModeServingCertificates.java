package io.floci.aws.services.eks;

import com.fasterxml.jackson.databind.JsonNode;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1OctetString;
import org.bouncycastle.asn1.pkcs.Attribute;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.RDN;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x500.style.IETFUtils;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.Extensions;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;

import java.io.StringReader;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The kubelet serving certificates of Auto Mode's nodes. A kubelet that registers its own node asks for its serving
 * certificate with a {@code kubernetes.io/kubelet-serving} CertificateSigningRequest, which EKS approves once it has
 * checked that the names it asks for are its instance's. Without it the kubelet serves no TLS, and its pods' logs,
 * exec and port-forward fail.
 */
final class EksAutoModeServingCertificates {

    static final String SIGNER = "kubernetes.io/kubelet-serving";
    private static final String NODE_USER_PREFIX = "system:node:";
    private static final String NODES_GROUP = "system:nodes";
    /** The usages a kubelet serving certificate may have, as Kubernetes's own approver allows them. */
    private static final Set<String> USAGES = Set.of("digital signature", "key encipherment", "server auth");

    private EksAutoModeServingCertificates() {
    }

    /** A node Auto Mode launched: its name, and the DNS names and addresses its instance has. */
    record Node(String name, Set<String> dnsNames, Set<String> addresses) {
    }

    /**
     * The names of the pending requests in {@code requests} (a CertificateSigningRequest list) to approve: those a
     * node in {@code nodes} made for a serving certificate naming only itself.
     */
    static List<String> approvable(JsonNode requests, Map<String, Node> nodes) {
        List<String> names = new ArrayList<>();
        for (JsonNode request : requests.path("items")) {
            String node = nodeName(request);
            if (node != null && approvable(request, nodes.get(node))) {
                names.add(request.path("metadata").path("name").asText());
            }
        }
        return names;
    }

    private static boolean approvable(JsonNode request, Node node) {
        JsonNode spec = request.path("spec");
        if (node == null || !SIGNER.equals(spec.path("signerName").asText())
                || !request.path("status").path("conditions").isEmpty() || !hasServingUsages(spec.path("usages"))) {
            return false;
        }
        try {
            return namesOnlyItself(parse(spec.path("request").asText()), node);
        } catch (Exception e) {
            return false;
        }
    }

    /** The node a request's user is, or null when it isn't a node. */
    private static String nodeName(JsonNode request) {
        String user = request.path("spec").path("username").asText();
        return user.startsWith(NODE_USER_PREFIX) ? user.substring(NODE_USER_PREFIX.length()) : null;
    }

    private static boolean hasServingUsages(JsonNode usages) {
        boolean serverAuth = false;
        for (JsonNode usage : usages) {
            if (!USAGES.contains(usage.asText())) {
                return false;
            }
            serverAuth |= "server auth".equals(usage.asText());
        }
        return serverAuth;
    }

    private static PKCS10CertificationRequest parse(String request) throws Exception {
        String pem = new String(Base64.getDecoder().decode(request), StandardCharsets.UTF_8);
        try (PEMParser parser = new PEMParser(new StringReader(pem))) {
            return (PKCS10CertificationRequest) parser.readObject();
        }
    }

    /**
     * Whether the request's subject is the node's ({@code CN=system:node:<name>}, {@code O=system:nodes}, nothing
     * else), and it asks for at least one name, each a DNS name or address of the node's instance. A request with more
     * than one extension request is refused: Kubernetes signs the names of the first, so each must be the one checked.
     */
    private static boolean namesOnlyItself(PKCS10CertificationRequest request, Node node) throws Exception {
        X500Name subject = request.getSubject();
        RDN[] rdns = subject.getRDNs();
        if (rdns.length != 2 || !(NODE_USER_PREFIX + node.name()).equals(only(subject, BCStyle.CN))
                || !NODES_GROUP.equals(only(subject, BCStyle.O))) {
            return false;
        }
        Attribute[] attributes = request.getAttributes(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest);
        if (attributes.length != 1 || attributes[0].getAttrValues().size() != 1) {
            return false;
        }
        GeneralNames names = GeneralNames.fromExtensions(
                Extensions.getInstance(attributes[0].getAttrValues().getObjectAt(0)), Extension.subjectAlternativeName);
        if (names == null || names.getNames().length == 0) {
            return false;
        }
        for (GeneralName name : names.getNames()) {
            boolean own = switch (name.getTagNo()) {
                case GeneralName.dNSName -> node.dnsNames().contains(name.getName().toString());
                case GeneralName.iPAddress -> node.addresses().contains(InetAddress.getByAddress(
                        ASN1OctetString.getInstance(name.getName()).getOctets()).getHostAddress());
                default -> false;
            };
            if (!own) {
                return false;
            }
        }
        return true;
    }

    private static String only(X500Name subject, ASN1ObjectIdentifier type) {
        RDN[] rdns = subject.getRDNs(type);
        return rdns.length == 1 && !rdns[0].isMultiValued()
                ? IETFUtils.valueToString(rdns[0].getFirst().getValue()) : null;
    }
}
