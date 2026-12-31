package io.floci.aws.services.rolesanywhere;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.SigV4HeaderSignatureFilter;
import io.floci.aws.core.common.auth.CredentialScope;
import io.floci.aws.core.common.auth.SigV4AuthorizationHeader;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

import static io.floci.aws.services.rolesanywhere.RolesAnywhereErrors.denied;

/**
 * Verifies the signature of a {@code CreateSession} request: the SigV4 canonical request, signed with the private key
 * of the X.509 certificate that {@code X-Amz-X509} carries instead of with a secret access key, as the IAM Roles
 * Anywhere User Guide's "authentication signing process" describes it.
 *
 * <p>The certificate's own key type decides how the signature is read. A header declaring the algorithm of another key
 * type, or leaving one of the authentication headers unsigned, is not refused for that: the guide's
 * {@code additionalEventData} reports both on requests that "authenticated successfully".
 *
 * <p>The refusals carry AWS's {@code AccessDeniedException}, the one authorization error CreateSession answers. Nothing
 * published gives their messages, which are Floci's own.
 */
final class X509RequestSignature {

    private static final Logger LOG = Logger.getLogger(X509RequestSignature.class);

    /** The algorithms the guide's "Task 2: Create a string to sign" lists. */
    private static final Set<String> ALGORITHMS = Set.of(
            "AWS4-X509-RSA-SHA256", "AWS4-X509-ECDSA-SHA256", "AWS4-X509-MLDSA");
    /** "The X-Amz-X509-Chain header MUST NOT exceed the maximum depth of 5 certificates." */
    private static final int MAX_CHAIN_CERTIFICATES = 5;
    private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");
    private static final String MISMATCH = "The request signature we calculated does not match the signature you "
            + "provided.";

    private X509RequestSignature() {
    }

    /** A request as it arrived; {@code headers} gives the value of the header of a lowercase name, or null. */
    record SignedRequest(String method, String rawPath, String rawQuery, UnaryOperator<String> headers, byte[] body) {
    }

    /** Who signed a verified request: its certificate, the intermediate ones it sent, and the Region it signed for. */
    record Signer(X509Certificate certificate, List<X509Certificate> chain, String region) {
    }

    static Signer verify(SignedRequest request, Clock clock) {
        String authorization = request.headers().apply("authorization");
        String algorithm = algorithm(authorization);
        SigV4AuthorizationHeader signed = SigV4AuthorizationHeader.parse(authorization, algorithm);
        CredentialScope scope = signed == null ? null : CredentialScope.parse(signed.credential());
        if (scope == null || isBlank(signed.signedHeaders()) || isBlank(signed.signature())) {
            throw denied("Authorization header requires 'Credential' (in the form <certificate serial number>/<date>/"
                    + "<region>/rolesanywhere/aws4_request), 'SignedHeaders' and 'Signature' parameters.");
        }
        if (!RolesAnywhereService.SERVICE.equals(scope.service())) {
            throw denied("Credential should be scoped to correct service: '" + RolesAnywhereService.SERVICE + "'.");
        }
        String amzDate = requireCurrent(request.headers().apply("x-amz-date"), scope, clock);

        List<X509Certificate> certificates = certificates(request.headers().apply("x-amz-x509"));
        if (certificates.size() != 1) {
            throw denied("The X-Amz-X509 header must carry one Base64-encoded DER certificate.");
        }
        List<X509Certificate> chain = certificates(request.headers().apply("x-amz-x509-chain"));
        if (chain.size() > MAX_CHAIN_CERTIFICATES) {
            throw denied("The X-Amz-X509-Chain header must not carry more than " + MAX_CHAIN_CERTIFICATES
                    + " certificates.");
        }
        X509Certificate certificate = certificates.getFirst();
        if (!certificate.getSerialNumber().equals(serialNumber(scope.accessKeyId()))) {
            throw denied("The serial number in the Credential does not match the signing certificate.");
        }
        if (!matches(request, algorithm, signed, scope, amzDate, certificate)) {
            throw denied(MISMATCH);
        }
        return new Signer(certificate, chain, scope.region());
    }

    private static String algorithm(String authorization) {
        String declared = isBlank(authorization) ? "" : authorization.trim().split("\\s+", 2)[0];
        if (!ALGORITHMS.contains(declared)) {
            throw denied("CreateSession requires an Authorization header signed with an X.509 certificate.");
        }
        return declared;
    }

    private static String requireCurrent(String amzDate, CredentialScope scope, Clock clock) {
        Instant signedAt;
        try {
            signedAt = LocalDateTime.parse(amzDate == null ? "" : amzDate.trim(), AMZ_DATE).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            throw denied("The request requires an X-Amz-Date header in the form YYYYMMDD'T'HHMMSS'Z'.");
        }
        Instant now = clock.instant();
        if (signedAt.isBefore(now.minus(SigV4HeaderSignatureFilter.MAX_CLOCK_SKEW))) {
            throw denied("Signature expired: " + amzDate.trim() + " is too far from the current time.");
        }
        if (signedAt.isAfter(now.plus(SigV4HeaderSignatureFilter.MAX_CLOCK_SKEW))) {
            throw denied("Signature not yet current: " + amzDate.trim() + " is too far from the current time.");
        }
        if (!amzDate.trim().startsWith(scope.date())) {
            throw denied("The date in the Credential scope does not match the X-Amz-Date header.");
        }
        return amzDate.trim();
    }

    /** The certificates of a header holding Base64-encoded DER ones separated by commas; none for no header. */
    private static List<X509Certificate> certificates(String header) {
        List<X509Certificate> certificates = new ArrayList<>();
        if (isBlank(header)) {
            return certificates;
        }
        try {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            for (String encoded : header.split(",")) {
                byte[] der = Base64.getDecoder().decode(encoded.trim());
                certificates.add((X509Certificate) factory.generateCertificate(new ByteArrayInputStream(der)));
            }
        } catch (IllegalArgumentException | CertificateException e) {
            LOG.debugv("CreateSession certificate header cannot be read: {0}", e.getMessage());
            throw denied("The certificates of a CreateSession request must be Base64-encoded DER.");
        }
        return certificates;
    }

    private static BigInteger serialNumber(String credential) {
        try {
            return new BigInteger(credential);
        } catch (NumberFormatException e) {
            throw denied("The Credential must start with the decimal serial number of the signing certificate.");
        }
    }

    private static boolean matches(SignedRequest request, String algorithm, SigV4AuthorizationHeader signed,
                                   CredentialScope scope, String amzDate, X509Certificate certificate) {
        try {
            byte[] signature = HexFormat.of().parseHex(signed.signature());
            String canonicalQuery = SigV4Canonicalization.canonicalQueryString(request.rawQuery(), false);
            String canonicalHeaders = SigV4Canonicalization.canonicalHeaders(signed.signedHeaders(),
                    request.headers());
            for (String canonicalUri : SigV4Canonicalization.canonicalUriCandidates(request.rawPath())) {
                String canonicalRequest = String.join("\n", request.method(), canonicalUri, canonicalQuery,
                        canonicalHeaders, signed.signedHeaders(), Digests.sha256Hex(request.body()));
                String stringToSign = String.join("\n", algorithm, amzDate, scope.credentialScope(),
                        Digests.sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8)));
                if (verifies(certificate, stringToSign, signature)) {
                    return true;
                }
            }
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            LOG.debugv("CreateSession signature verification failed to complete: {0}", e.getMessage());
        }
        return false;
    }

    private static boolean verifies(X509Certificate certificate, String stringToSign, byte[] signature)
            throws GeneralSecurityException {
        String keyType = certificate.getPublicKey().getAlgorithm();
        Signature verifier = Signature.getInstance(switch (keyType) {
            case "RSA" -> "SHA256withRSA";
            case "EC" -> "SHA256withECDSA";
            case "ML-DSA" -> "ML-DSA";
            default -> throw new GeneralSecurityException("unsupported certificate key type " + keyType);
        });
        verifier.initVerify(certificate.getPublicKey());
        verifier.update(stringToSign.getBytes(StandardCharsets.UTF_8));
        return verifier.verify(signature);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
