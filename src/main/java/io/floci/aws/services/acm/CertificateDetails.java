package io.floci.aws.services.acm;

import io.floci.aws.core.common.CertificateMaterialException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.Pem;
import io.floci.aws.services.acm.model.Certificate;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1OctetString;
import org.bouncycastle.asn1.ASN1String;
import org.bouncycastle.asn1.x500.AttributeTypeAndValue;
import org.bouncycastle.asn1.x500.RDN;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x500.style.IETFUtils;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.OtherName;
import org.bouncycastle.cert.X509CertificateHolder;
import org.jboss.logging.Logger;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.cert.CertificateEncodingException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** What ACM reads out of a certificate's X.509 encoding: its names, usages, serial number and validity. */
public final class CertificateDetails {

    private static final Logger LOG = Logger.getLogger(CertificateDetails.class);

    /** An extended key usage by ACM's name and its OID, which is empty for a certificate that declares none. */
    public record KeyPurpose(String name, String oid) {}

    /** The {@code DistinguishedName} member each attribute type goes under; any other type is a custom attribute. */
    private static final Map<ASN1ObjectIdentifier, String> NAME_MEMBERS = Map.ofEntries(
            Map.entry(BCStyle.CN, "CommonName"),
            Map.entry(BCStyle.C, "Country"),
            Map.entry(BCStyle.DN_QUALIFIER, "DistinguishedNameQualifier"),
            Map.entry(BCStyle.GENERATION, "GenerationQualifier"),
            Map.entry(BCStyle.GIVENNAME, "GivenName"),
            Map.entry(BCStyle.INITIALS, "Initials"),
            Map.entry(BCStyle.L, "Locality"),
            Map.entry(BCStyle.O, "Organization"),
            Map.entry(BCStyle.OU, "OrganizationalUnit"),
            Map.entry(BCStyle.PSEUDONYM, "Pseudonym"),
            Map.entry(BCStyle.SERIALNUMBER, "SerialNumber"),
            Map.entry(BCStyle.ST, "State"),
            Map.entry(BCStyle.SURNAME, "Surname"),
            Map.entry(BCStyle.T, "Title"));

    private static final Map<KeyPurposeId, String> PURPOSES = Map.ofEntries(
            Map.entry(KeyPurposeId.id_kp_serverAuth, "TLS_WEB_SERVER_AUTHENTICATION"),
            Map.entry(KeyPurposeId.id_kp_clientAuth, "TLS_WEB_CLIENT_AUTHENTICATION"),
            Map.entry(KeyPurposeId.id_kp_codeSigning, "CODE_SIGNING"),
            Map.entry(KeyPurposeId.id_kp_emailProtection, "EMAIL_PROTECTION"),
            Map.entry(KeyPurposeId.id_kp_timeStamping, "TIME_STAMPING"),
            Map.entry(KeyPurposeId.id_kp_OCSPSigning, "OCSP_SIGNING"),
            Map.entry(KeyPurposeId.id_kp_ipsecEndSystem, "IPSEC_END_SYSTEM"),
            Map.entry(KeyPurposeId.id_kp_ipsecTunnel, "IPSEC_TUNNEL"),
            Map.entry(KeyPurposeId.id_kp_ipsecUser, "IPSEC_USER"),
            Map.entry(KeyPurposeId.anyExtendedKeyUsage, "ANY"));

    private static final Map<String, Integer> USAGES = usages();

    private final Certificate certificate;
    /** Null while the certificate is not issued, when it has no encoding yet. */
    private final X509CertificateHolder x509;

    private CertificateDetails(Certificate certificate, X509CertificateHolder x509) {
        this.certificate = certificate;
        this.x509 = x509;
    }

    public static CertificateDetails of(Certificate certificate) {
        // A pending record of an earlier release holds a body it was never issued with, but no serial.
        String body = certificate.getSerial() == null ? null : certificate.getCertificateBody();
        return new CertificateDetails(certificate, body == null ? null : parse(certificate.getArn(), body));
    }

    private static X509CertificateHolder parse(String arn, String body) {
        try {
            return new X509CertificateHolder(Pem.parseCertificate(body).getEncoded());
        } catch (CertificateMaterialException | IOException | CertificateEncodingException e) {
            LOG.warnv(e, "The body of certificate {0} could not be read", arn);
            return null;
        }
    }

    /** ACM's names of the key usages, {@code ANY} when an issued certificate restricts none. */
    public List<String> keyUsages() {
        if (x509 == null) {
            return List.of();
        }
        KeyUsage usage = KeyUsage.fromExtensions(x509.getExtensions());
        if (usage == null) {
            return List.of("ANY");
        }
        return USAGES.entrySet().stream().filter(entry -> usage.hasUsages(entry.getValue())).map(Map.Entry::getKey)
                .toList();
    }

    /** The extended key usages, a single {@code NONE} when an issued certificate declares none. */
    public List<KeyPurpose> extendedKeyUsages() {
        if (x509 == null) {
            return List.of();
        }
        ExtendedKeyUsage usage = ExtendedKeyUsage.fromExtensions(x509.getExtensions());
        if (usage == null) {
            return List.of(new KeyPurpose("NONE", ""));
        }
        List<KeyPurpose> purposes = new ArrayList<>();
        for (KeyPurposeId purpose : usage.getUsages()) {
            purposes.add(new KeyPurpose(PURPOSES.getOrDefault(purpose, "CUSTOM"), purpose.getId()));
        }
        return purposes;
    }

    /** The {@code X509Attributes} of a search result. */
    ObjectNode x509Attributes() {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        if (x509 == null) {
            requestedNames(node);
        } else {
            node.set("Issuer", distinguishedName(x509.getIssuer()));
            node.set("Subject", distinguishedName(x509.getSubject()));
            node.set("SubjectAlternativeNames", subjectAlternativeNames());
        }
        ArrayNode extended = node.putArray("ExtendedKeyUsages");
        extendedKeyUsages().forEach(purpose -> extended.add(purpose.name()));
        ArrayNode usages = node.putArray("KeyUsages");
        keyUsages().forEach(usages::add);
        if (certificate.getKeyAlgorithm() != null) {
            node.put("KeyAlgorithm", certificate.getKeyAlgorithm().name());
        }
        if (certificate.getSerial() != null) {
            node.put("SerialNumber", certificate.getSerial());
        }
        if (certificate.getNotAfter() != null) {
            node.put("NotAfter", EpochSeconds.fromInstant(certificate.getNotAfter()));
        }
        if (certificate.getNotBefore() != null) {
            node.put("NotBefore", EpochSeconds.fromInstant(certificate.getNotBefore()));
        }
        return node;
    }

    /** The names a certificate was requested for, which is what ACM knows of one it has not issued. */
    private void requestedNames(ObjectNode node) {
        node.putObject("Subject").put("CommonName", certificate.getDomainName());
        ArrayNode names = node.putArray("SubjectAlternativeNames");
        certificate.getSubjectAlternativeNames().forEach(name -> names.addObject().put("DnsName", name));
    }

    private static ObjectNode distinguishedName(X500Name name) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        for (RDN rdn : name.getRDNs()) {
            for (AttributeTypeAndValue attribute : rdn.getTypesAndValues()) {
                String value = attribute.getValue() instanceof ASN1String text
                        ? text.getString() : IETFUtils.valueToString(attribute.getValue());
                String member = NAME_MEMBERS.get(attribute.getType());
                if (BCStyle.DC.equals(attribute.getType())) {
                    node.withArray("DomainComponents").add(value);
                } else if (member == null) {
                    node.withArray("CustomAttributes").addObject()
                            .put("ObjectIdentifier", attribute.getType().getId()).put("Value", value);
                } else if (!node.has(member)) {
                    node.put(member, value);
                }
            }
        }
        return node;
    }

    private ArrayNode subjectAlternativeNames() {
        ArrayNode names = JsonNodeFactory.instance.arrayNode();
        GeneralNames declared = GeneralNames.fromExtensions(x509.getExtensions(), Extension.subjectAlternativeName);
        if (declared != null) {
            for (GeneralName name : declared.getNames()) {
                generalName(name).ifPresent(names::add);
            }
        }
        return names;
    }

    private static Optional<ObjectNode> generalName(GeneralName name) {
        ObjectNode node = JsonNodeFactory.instance.objectNode();
        switch (name.getTagNo()) {
            case GeneralName.dNSName -> node.put("DnsName", text(name));
            case GeneralName.rfc822Name -> node.put("Rfc822Name", text(name));
            case GeneralName.uniformResourceIdentifier -> node.put("UniformResourceIdentifier", text(name));
            case GeneralName.registeredID -> node.put("RegisteredId", name.getName().toString());
            case GeneralName.directoryName ->
                    node.set("DirectoryName", distinguishedName(X500Name.getInstance(name.getName())));
            case GeneralName.iPAddress -> node.put("IpAddress", address(ASN1OctetString.getInstance(name.getName())));
            case GeneralName.otherName -> {
                OtherName other = OtherName.getInstance(name.getName());
                node.putObject("OtherName").put("ObjectIdentifier", other.getTypeID().getId())
                        .put("Value", other.getValue().toString());
            }
            default -> {
                // The API has no member for an X.400 address or an EDI party name.
                return Optional.empty();
            }
        }
        return Optional.of(node);
    }

    private static String text(GeneralName name) {
        return ((ASN1String) name.getName()).getString();
    }

    private static String address(ASN1OctetString octets) {
        try {
            return InetAddress.getByAddress(octets.getOctets()).getHostAddress();
        } catch (UnknownHostException e) {
            LOG.debugv(e, "An IP address name of {0} octets is neither IPv4 nor IPv6", octets.getOctets().length);
            return octets.toString();
        }
    }

    /** The usages in the order of their bits in the extension. */
    private static Map<String, Integer> usages() {
        Map<String, Integer> usages = new LinkedHashMap<>();
        usages.put("DIGITAL_SIGNATURE", KeyUsage.digitalSignature);
        usages.put("NON_REPUDIATION", KeyUsage.nonRepudiation);
        usages.put("KEY_ENCIPHERMENT", KeyUsage.keyEncipherment);
        usages.put("DATA_ENCIPHERMENT", KeyUsage.dataEncipherment);
        usages.put("KEY_AGREEMENT", KeyUsage.keyAgreement);
        usages.put("CERTIFICATE_SIGNING", KeyUsage.keyCertSign);
        usages.put("CRL_SIGNING", KeyUsage.cRLSign);
        usages.put("ENCIPHER_ONLY", KeyUsage.encipherOnly);
        usages.put("DECIPHER_ONLY", KeyUsage.decipherOnly);
        return usages;
    }
}
