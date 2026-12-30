package io.floci.aws.services.kms;

import org.bouncycastle.asn1.ASN1Encoding;
import org.bouncycastle.asn1.ASN1Set;
import org.bouncycastle.asn1.DERNull;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.asn1.DERSet;
import org.bouncycastle.asn1.cms.CMSObjectIdentifiers;
import org.bouncycastle.asn1.cms.ContentInfo;
import org.bouncycastle.asn1.cms.EncryptedContentInfo;
import org.bouncycastle.asn1.cms.EnvelopedData;
import org.bouncycastle.asn1.cms.KeyTransRecipientInfo;
import org.bouncycastle.asn1.cms.RecipientIdentifier;
import org.bouncycastle.asn1.cms.RecipientInfo;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.RSAESOAEPparams;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;

/**
 * The {@code CiphertextForRecipient} of a response: the plaintext in a CMS EnvelopedData (RFC 5652) for the public key
 * of an attestation document, in the form the AWS Nitro Enclaves SDK opens: version 2, one recipient named by its
 * subject key identifier, the content key under RSAES-OAEP with SHA-256 and the content under AES-256-CBC.
 */
final class RecipientEnvelope {

    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 16;
    private static final AlgorithmIdentifier SHA_256 =
            new AlgorithmIdentifier(NISTObjectIdentifiers.id_sha256, DERNull.INSTANCE);
    private static final AlgorithmIdentifier OAEP_SHA_256 = new AlgorithmIdentifier(
            PKCSObjectIdentifiers.id_RSAES_OAEP, new RSAESOAEPparams(SHA_256,
                    new AlgorithmIdentifier(PKCSObjectIdentifiers.id_mgf1, SHA_256),
                    RSAESOAEPparams.DEFAULT_P_SOURCE_ALGORITHM));

    private RecipientEnvelope() {
    }

    static byte[] seal(RSAPublicKey recipient, byte[] plaintext, SecureRandom random)
            throws GeneralSecurityException {
        byte[] key = new byte[KEY_BYTES];
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(key);
        random.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        EncryptedContentInfo content = new EncryptedContentInfo(CMSObjectIdentifiers.data,
                new AlgorithmIdentifier(NISTObjectIdentifiers.id_aes256_CBC, new DEROctetString(iv)),
                new DEROctetString(cipher.doFinal(plaintext)));
        RecipientInfo keyTransport = new RecipientInfo(new KeyTransRecipientInfo(
                new RecipientIdentifier(new DEROctetString(subjectKeyIdentifier(recipient))), OAEP_SHA_256,
                new DEROctetString(CipherUtils.encryptRsaOaep(recipient, "SHA-256", key))));
        EnvelopedData enveloped = new EnvelopedData(null, new DERSet(keyTransport), content, (ASN1Set) null);
        try {
            return new ContentInfo(CMSObjectIdentifiers.envelopedData, enveloped).getEncoded(ASN1Encoding.DER);
        } catch (IOException e) {
            throw new GeneralSecurityException("Could not encode the recipient's envelope", e);
        }
    }

    /** The SHA-1 of the subject public key, the first method RFC 5280 gives of naming a key. */
    private static byte[] subjectKeyIdentifier(RSAPublicKey key) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-1").digest(
                SubjectPublicKeyInfo.getInstance(key.getEncoded()).getPublicKeyData().getOctets());
    }
}
