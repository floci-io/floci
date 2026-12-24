package io.floci.aws.testing;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Signs attestation documents as the AWS Nitro Attestation PKI does, under a root of its own: a COSE_Sign1 structure
 * over a CBOR document, with the chain from the root to the certificate that signs it. The CBOR is encoded here, not by
 * the library that reads it.
 */
public final class NitroAttestation {

    private static final int COSE_SIGN1_TAG = 18;
    private static final int ES384 = -35;

    private final X509Certificate root;
    private final PrivateKey rootKey;

    private NitroAttestation(X509Certificate root, PrivateKey rootKey) {
        this.root = root;
        this.rootKey = rootKey;
    }

    /** A new root. */
    public static NitroAttestation create() {
        try {
            KeyPair pair = keyPair();
            X509Certificate root = certificate("CN=test.nitro-enclaves", "CN=test.nitro-enclaves", pair,
                    pair.getPrivate(), true, KeyUsage.keyCertSign | KeyUsage.cRLSign, Instant.now().plus(Duration.ofDays(30)));
            return new NitroAttestation(root, pair.getPrivate());
        } catch (GeneralSecurityException | OperatorCreationException | IOException e) {
            throw new IllegalStateException("Could not create an attestation root", e);
        }
    }

    /** Writes the root's certificate to a PEM file, its key beside it, and gives the file's path. */
    public String save() {
        try {
            Path file = Files.createTempFile("nitro-attestation-root", ".pem");
            Path key = keyFile(file);
            Files.writeString(file, "-----BEGIN CERTIFICATE-----\n"
                    + Base64.getMimeEncoder().encodeToString(root.getEncoded()) + "\n-----END CERTIFICATE-----\n");
            Files.write(key, rootKey.getEncoded());
            file.toFile().deleteOnExit();
            key.toFile().deleteOnExit();
            return file.toString();
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("Could not save the attestation root", e);
        }
    }

    /** The root {@link #save} wrote to {@code file}. */
    public static NitroAttestation load(String file) {
        try {
            X509Certificate root = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(Files.readAllBytes(Path.of(file))));
            return new NitroAttestation(root, KeyFactory.getInstance("EC").generatePrivate(
                    new PKCS8EncodedKeySpec(Files.readAllBytes(keyFile(Path.of(file))))));
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("Could not load the attestation root at " + file, e);
        }
    }

    private static Path keyFile(Path certificate) {
        return certificate.resolveSibling(certificate.getFileName() + ".key");
    }

    public X509Certificate root() {
        return root;
    }

    /** The fields of a document signed at {@code timestamp}, its registers in {@code field}, for {@code signed}. */
    public static Map<String, Object> document(String field, Map<Integer, byte[]> registers, Instant timestamp,
                                               byte[] publicKey) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("module_id", "i-0123456789abcdef0-enc0123456789abcdef");
        document.put("timestamp", timestamp.toEpochMilli());
        document.put("digest", "SHA384");
        document.put(field, registers);
        if (publicKey != null) {
            document.put("public_key", publicKey);
        }
        return document;
    }

    /** A register's value: {@code fill} in each of its 48 bytes. */
    public static byte[] register(int fill) {
        byte[] value = new byte[48];
        Arrays.fill(value, (byte) fill);
        return value;
    }

    /** {@code document} signed under this root, with its chain where it gives none, as a request carries it. */
    public byte[] sign(Map<String, Object> document) {
        return sign(document, false, KeyUsage.digitalSignature, Instant.now().plus(Duration.ofHours(3)));
    }

    /** As {@link #sign(Map)}, by a certificate of a CA or not, of the key usage and the expiry given. */
    public byte[] sign(Map<String, Object> document, boolean ca, int usage, Instant expires) {
        try {
            KeyPair intermediate = keyPair();
            KeyPair signer = keyPair();
            Map<String, Object> signed = new LinkedHashMap<>(document);
            signed.putIfAbsent("certificate", certificate("CN=signer", "CN=intermediate", signer,
                    intermediate.getPrivate(), ca, usage, expires).getEncoded());
            signed.putIfAbsent("cabundle", List.of(root.getEncoded(), certificate("CN=intermediate",
                    root.getSubjectX500Principal().getName(), intermediate, rootKey, true, KeyUsage.keyCertSign,
                    expires.plus(Duration.ofDays(1))).getEncoded()));
            byte[] header = cbor(Map.of(1, ES384));
            byte[] payload = cbor(signed);
            Signature signature = Signature.getInstance("SHA384withECDSAinP1363Format");
            signature.initSign(signer.getPrivate());
            signature.update(cbor(List.of("Signature1", header, new byte[0], payload)));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(0xc0 | COSE_SIGN1_TAG);
            out.write(cbor(List.of(header, Map.of(), payload, signature.sign())));
            return out.toByteArray();
        } catch (GeneralSecurityException | OperatorCreationException | IOException e) {
            throw new IllegalStateException("Could not sign an attestation document", e);
        }
    }

    private static KeyPair keyPair() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp384r1"));
        return generator.generateKeyPair();
    }

    private static X509Certificate certificate(String subject, String issuer, KeyPair pair, PrivateKey issuerKey,
                                               boolean ca, int usage, Instant expires)
            throws GeneralSecurityException, OperatorCreationException, IOException {
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(new X500Name(issuer),
                BigInteger.valueOf(System.nanoTime()), Date.from(Instant.now().minus(Duration.ofDays(2))),
                Date.from(expires), new X500Name(subject), pair.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(ca));
        builder.addExtension(Extension.keyUsage, true, new KeyUsage(usage));
        return new JcaX509CertificateConverter().getCertificate(
                builder.build(new JcaContentSignerBuilder("SHA384withECDSA").build(issuerKey)));
    }

    /** {@code value} in CBOR (RFC 8949): a map, a list, a text or byte string, or an integer. */
    public static byte[] cbor(Object value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        encode(value, out);
        return out.toByteArray();
    }

    private static void encode(Object value, ByteArrayOutputStream out) {
        switch (value) {
            case Map<?, ?> map -> {
                head(5, map.size(), out);
                map.forEach((key, held) -> {
                    encode(key, out);
                    encode(held, out);
                });
            }
            case List<?> list -> {
                head(4, list.size(), out);
                list.forEach(held -> encode(held, out));
            }
            case byte[] bytes -> {
                head(2, bytes.length, out);
                out.writeBytes(bytes);
            }
            case String text -> {
                byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                head(3, bytes.length, out);
                out.writeBytes(bytes);
            }
            case Number number -> {
                long integer = number.longValue();
                head(integer < 0 ? 1 : 0, integer < 0 ? -1 - integer : integer, out);
            }
            default -> throw new IllegalArgumentException("No CBOR for " + value.getClass());
        }
    }

    /** A head in its shortest form, which RFC 9052 has the structure a signature covers encoded in. */
    private static void head(int major, long argument, ByteArrayOutputStream out) {
        if (argument < 24) {
            out.write(major << 5 | (int) argument);
            return;
        }
        int power = argument < 1L << 8 ? 0 : argument < 1L << 16 ? 1 : argument < 1L << 32 ? 2 : 3;
        out.write(major << 5 | 24 + power);
        for (int shift = (1 << power) - 1; shift >= 0; shift--) {
            out.write((int) (argument >>> 8 * shift));
        }
    }
}
