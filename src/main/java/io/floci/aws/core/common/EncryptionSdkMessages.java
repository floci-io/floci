package io.floci.aws.core.common;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * AWS Encryption SDK messages, as the services that encrypt with the SDK under an AWS KMS key write and read them:
 * Cognito the codes it hands a custom sender trigger, Parameter Store an advanced SecureString value ("Parameter Store
 * uses envelope encryption with the AWS Encryption SDK"). A message is format version 1, framed, with one encrypted
 * data key per key provider, the data key a {@code GenerateDataKey} request returns, and the encryption context in its
 * header. This class only lays the message out and seals it; its caller asks AWS KMS for the data key with the context
 * {@link Writer#encryptionContext} gives, and for the plaintext of the encrypted one a message read holds.
 */
public final class EncryptionSdkMessages {

    /** The key provider an AWS KMS key's encrypted data key names, its provider information being the key's ARN. */
    public static final String KMS_PROVIDER_ID = "aws-kms";

    private static final byte VERSION = 1;
    private static final byte TYPE = (byte) 0x80;
    private static final byte FRAMED = 2;
    private static final int MESSAGE_ID_LENGTH = 16;
    private static final int DATA_KEY_LENGTH = 32;
    private static final int IV_LENGTH = 12;
    private static final int TAG_LENGTH = 16;
    private static final int FRAME_LENGTH = 4096;
    private static final int FINAL_FRAME = 0xFFFFFFFF;
    private static final int P384_FIELD_LENGTH = 48;
    // The Encryption SDK writes every P-384 signature at this length; DER encodings vary by a byte.
    private static final int SIGNATURE_LENGTH = 103;
    private static final int MAX_SIGNING_ATTEMPTS = 64;
    private static final String PUBLIC_KEY_CONTEXT_KEY = "aws-crypto-public-key";
    private static final byte[] FRAME_CONTENT = "AWSKMSEncryptionClient Frame".getBytes(StandardCharsets.UTF_8);
    private static final byte[] FINAL_FRAME_CONTENT = "AWSKMSEncryptionClient Final Frame"
            .getBytes(StandardCharsets.UTF_8);

    private EncryptionSdkMessages() {
    }

    /** An algorithm suite: AES-256-GCM under a key derived with HKDF, its messages signed with ECDSA P-384 or not. */
    public enum Suite {
        /** {@code 0x0178}: the key derived with HKDF-SHA256, unsigned. */
        AES_256_GCM_HKDF_SHA256((short) 0x0178, "HmacSHA256", false),
        /** {@code 0x0378}: the key derived with HKDF-SHA384, signed with ECDSA P-384; the SDK's default. */
        AES_256_GCM_HKDF_SHA384_ECDSA_P384((short) 0x0378, "HmacSHA384", true);

        private final short id;
        private final String hmac;
        private final boolean signed;

        Suite(short id, String hmac, boolean signed) {
            this.id = id;
            this.hmac = hmac;
            this.signed = signed;
        }

        /** The suite's identifier, as a message's header gives it. */
        public int id() {
            return Short.toUnsignedInt(id);
        }

        private static Suite of(int id) {
            for (Suite suite : values()) {
                if (suite.id() == id) {
                    return suite;
                }
            }
            throw new IllegalArgumentException("An Encryption SDK message of the algorithm suite " + id
                    + " is not read");
        }
    }

    /** An encrypted copy of a message's data key: the provider holding the key it is encrypted under, and its bytes. */
    public record EncryptedDataKey(String providerId, String providerInfo, byte[] ciphertext) {
    }

    /**
     * A message read: its suite, its encryption context, the encrypted copies of its data key, and what it carries,
     * still sealed.
     */
    public static final class Message {
        private final Suite suite;
        private final byte[] messageId;
        private final Map<String, String> encryptionContext;
        private final List<EncryptedDataKey> dataKeys;
        private final byte[] header;
        private final byte[] headerIv;
        private final byte[] headerTag;
        private final List<byte[][]> frames;

        private Message(Suite suite, byte[] messageId, Map<String, String> encryptionContext,
                        List<EncryptedDataKey> dataKeys, byte[] header, byte[] headerIv, byte[] headerTag,
                        List<byte[][]> frames) {
            this.suite = suite;
            this.messageId = messageId;
            this.encryptionContext = encryptionContext;
            this.dataKeys = dataKeys;
            this.header = header;
            this.headerIv = headerIv;
            this.headerTag = headerTag;
            this.frames = frames;
        }

        public Suite suite() {
            return suite;
        }

        /** The encryption context the message's data key was generated with, in its header. */
        public Map<String, String> encryptionContext() {
            return encryptionContext;
        }

        /** The encrypted copies of the message's data key, in the order its header gives them. */
        public List<EncryptedDataKey> dataKeys() {
            return dataKeys;
        }

        /** The first encrypted copy of the data key under an AWS KMS key. */
        public EncryptedDataKey kmsDataKey() {
            return dataKeys.stream().filter(key -> KMS_PROVIDER_ID.equals(key.providerId())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("The message holds no data key under a KMS key"));
        }

        /**
         * What the message carries, opened with {@code dataKey}, the plaintext of one of its encrypted data keys. The
         * header's tag and each frame's are checked.
         *
         * @throws IllegalArgumentException where a tag does not match: the data key is not the message's, or the
         *         message was changed
         */
        public byte[] content(byte[] dataKey) {
            try {
                SecretKeySpec key = deriveKey(suite, dataKey, messageId);
                open(key, headerIv, header, headerTag);
                ByteArrayOutputStream content = new ByteArrayOutputStream();
                for (byte[][] frame : frames) {
                    content.write(open(key, frame[0], frame[1], frame[2]));
                }
                return content.toByteArray();
            } catch (GeneralSecurityException e) {
                throw new IllegalArgumentException("The Encryption SDK message does not open with its data key", e);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /**
     * A writer of one message of {@code suite} with the encryption context {@code context}, which a signed suite adds
     * its public key to.
     */
    public static Writer writer(Suite suite, Map<String, String> context, SecureRandom random) {
        return new Writer(suite, context, random);
    }

    /** Whether {@code bytes} is laid out as a message: format version 1, of the one type there is. */
    public static boolean isMessage(byte[] bytes) {
        return bytes != null && bytes.length > 2 && bytes[0] == VERSION && bytes[1] == TYPE;
    }

    /**
     * The message {@code bytes} lays out, of an unsigned suite, read as the Encryption SDK reads one. A signed one is
     * not read: no service reading its own messages back signs them.
     *
     * @throws IllegalArgumentException for bytes laid out otherwise, or a message of a signed or unknown suite
     */
    public static Message parse(byte[] bytes) {
        if (!isMessage(bytes)) {
            throw new IllegalArgumentException("Not an Encryption SDK message");
        }
        try {
            ByteBuffer in = ByteBuffer.wrap(bytes);
            in.position(2);
            Suite suite = Suite.of(Short.toUnsignedInt(in.getShort()));
            if (suite.signed) {
                throw new IllegalArgumentException("A signed Encryption SDK message is not read");
            }
            byte[] messageId = bytes(in, MESSAGE_ID_LENGTH);
            int contextLength = Short.toUnsignedInt(in.getShort());
            int contextEnd = in.position() + contextLength;
            Map<String, String> context = new TreeMap<>();
            if (contextLength > 0) {
                for (int pairs = Short.toUnsignedInt(in.getShort()); pairs > 0; pairs--) {
                    context.put(text(in), text(in));
                }
            }
            if (in.position() != contextEnd) {
                throw new IllegalArgumentException("The Encryption SDK message's context is not as long as it says");
            }
            List<EncryptedDataKey> dataKeys = new ArrayList<>();
            for (int count = Short.toUnsignedInt(in.getShort()); count > 0; count--) {
                dataKeys.add(new EncryptedDataKey(text(in), text(in), bytes(in, Short.toUnsignedInt(in.getShort()))));
            }
            if (in.get() != FRAMED || in.getInt() != 0 || in.get() != IV_LENGTH) {
                throw new IllegalArgumentException("The Encryption SDK message is not framed as it is written");
            }
            int frameLength = in.getInt();
            byte[] header = Arrays.copyOf(bytes, in.position());
            byte[] headerIv = bytes(in, IV_LENGTH);
            byte[] headerTag = bytes(in, TAG_LENGTH);
            List<byte[][]> frames = new ArrayList<>();
            for (int expected = 1; ; expected++) {
                int sequenceNumber = in.getInt();
                boolean last = sequenceNumber == FINAL_FRAME;
                if (last) {
                    sequenceNumber = in.getInt();
                }
                if (sequenceNumber != expected) {
                    throw new IllegalArgumentException("The Encryption SDK message's frames are out of order");
                }
                byte[] iv = bytes(in, IV_LENGTH);
                int length = last ? in.getInt() : frameLength;
                if (length < 0 || length > frameLength) {
                    throw new IllegalArgumentException("The Encryption SDK message's frame is longer than its frames");
                }
                frames.add(new byte[][] {iv, frameAad(messageId, last, sequenceNumber, length),
                        bytes(in, length + TAG_LENGTH)});
                if (last) {
                    break;
                }
            }
            if (in.hasRemaining()) {
                throw new IllegalArgumentException("The Encryption SDK message runs on past its final frame");
            }
            return new Message(suite, messageId, Collections.unmodifiableMap(context), List.copyOf(dataKeys), header,
                    headerIv, headerTag, List.copyOf(frames));
        } catch (BufferUnderflowException e) {
            throw new IllegalArgumentException("The Encryption SDK message ends early", e);
        }
    }

    /** Writes one message: the context its data key is generated with first, then the message itself. */
    public static final class Writer {
        private final Suite suite;
        private final Map<String, String> context;
        private final KeyPair signingKey;
        private final SecureRandom random;

        private Writer(Suite suite, Map<String, String> context, SecureRandom random) {
            this.suite = suite;
            this.random = random;
            this.context = new TreeMap<>(context);
            try {
                this.signingKey = suite.signed ? signingKeyPair(random) : null;
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Cannot make an Encryption SDK signing key", e);
            }
            if (signingKey != null) {
                this.context.put(PUBLIC_KEY_CONTEXT_KEY, Base64.getEncoder().encodeToString(
                        compressedPoint((ECPublicKey) signingKey.getPublic())));
            }
        }

        /** The encryption context to generate the data key with, and that the message's header holds. */
        public Map<String, String> encryptionContext() {
            return Collections.unmodifiableMap(context);
        }

        /**
         * The message carrying {@code content}, sealed with the data key {@code dataKey}, whose copy encrypted under
         * the AWS KMS key {@code keyArn} is {@code encryptedDataKey}.
         */
        public byte[] write(String keyArn, byte[] encryptedDataKey, byte[] dataKey, byte[] content) {
            try {
                byte[] messageId = new byte[MESSAGE_ID_LENGTH];
                random.nextBytes(messageId);
                SecretKeySpec cipherKey = deriveKey(suite, dataKey, messageId);

                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                DataOutputStream message = new DataOutputStream(bytes);
                message.writeByte(VERSION);
                message.writeByte(TYPE);
                message.writeShort(suite.id);
                message.write(messageId);
                byte[] serializedContext = serialize(context);
                message.writeShort(serializedContext.length);
                message.write(serializedContext);
                message.writeShort(1);
                writeWithLength(message, KMS_PROVIDER_ID.getBytes(StandardCharsets.UTF_8));
                writeWithLength(message, keyArn.getBytes(StandardCharsets.UTF_8));
                writeWithLength(message, encryptedDataKey);
                message.writeByte(FRAMED);
                message.writeInt(0);
                message.writeByte(IV_LENGTH);
                message.writeInt(FRAME_LENGTH);
                byte[] headerIv = new byte[IV_LENGTH];
                byte[] headerTag = seal(cipherKey, headerIv, bytes.toByteArray(), new byte[0]);
                message.write(headerIv);
                message.write(headerTag);

                int sequenceNumber = 1;
                int offset = 0;
                for (; content.length - offset > FRAME_LENGTH; offset += FRAME_LENGTH, sequenceNumber++) {
                    byte[] iv = frameIv(sequenceNumber);
                    message.writeInt(sequenceNumber);
                    message.write(iv);
                    message.write(seal(cipherKey, iv, frameAad(messageId, false, sequenceNumber, FRAME_LENGTH),
                            Arrays.copyOfRange(content, offset, offset + FRAME_LENGTH)));
                }
                byte[] last = Arrays.copyOfRange(content, offset, content.length);
                byte[] iv = frameIv(sequenceNumber);
                message.writeInt(FINAL_FRAME);
                message.writeInt(sequenceNumber);
                message.write(iv);
                message.writeInt(last.length);
                message.write(seal(cipherKey, iv, frameAad(messageId, true, sequenceNumber, last.length), last));

                if (signingKey != null) {
                    byte[] signature = sign(signingKey.getPrivate(), bytes.toByteArray());
                    message.writeShort(signature.length);
                    message.write(signature);
                }
                return bytes.toByteArray();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Cannot write an Encryption SDK message", e);
            }
        }
    }

    private static KeyPair signingKeyPair(SecureRandom random) throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp384r1"), random);
        return generator.generateKeyPair();
    }

    private static byte[] compressedPoint(ECPublicKey publicKey) {
        byte[] point = new byte[1 + P384_FIELD_LENGTH];
        point[0] = (byte) (publicKey.getW().getAffineY().testBit(0) ? 0x03 : 0x02);
        byte[] x = unsigned(publicKey.getW().getAffineX());
        System.arraycopy(x, 0, point, point.length - x.length, x.length);
        return point;
    }

    private static byte[] unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        return bytes[0] == 0 && bytes.length > 1 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes;
    }

    /** HKDF with the suite's hash, no salt and the suite ID and message ID as info, per format version 1. */
    private static SecretKeySpec deriveKey(Suite suite, byte[] dataKey, byte[] messageId)
            throws GeneralSecurityException {
        Mac extract = Mac.getInstance(suite.hmac);
        extract.init(new SecretKeySpec(new byte[extract.getMacLength()], suite.hmac));
        byte[] pseudoRandomKey = extract.doFinal(dataKey);
        Mac expand = Mac.getInstance(suite.hmac);
        expand.init(new SecretKeySpec(pseudoRandomKey, suite.hmac));
        expand.update(ByteBuffer.allocate(Short.BYTES).putShort(suite.id).array());
        expand.update(messageId);
        expand.update((byte) 1);
        return new SecretKeySpec(Arrays.copyOf(expand.doFinal(), DATA_KEY_LENGTH), "AES");
    }

    /** A frame's IV: its sequence number, big-endian, at the end of the IV's bytes. */
    private static byte[] frameIv(int sequenceNumber) {
        return ByteBuffer.allocate(IV_LENGTH).putInt(IV_LENGTH - Integer.BYTES, sequenceNumber).array();
    }

    /** What a frame's tag covers beside its content: the message ID, its kind, its sequence number and length. */
    private static byte[] frameAad(byte[] messageId, boolean last, int sequenceNumber, long length) {
        byte[] kind = last ? FINAL_FRAME_CONTENT : FRAME_CONTENT;
        return ByteBuffer.allocate(MESSAGE_ID_LENGTH + kind.length + Integer.BYTES + Long.BYTES)
                .put(messageId).put(kind).putInt(sequenceNumber).putLong(length).array();
    }

    /** AES-GCM; returns the ciphertext followed by the tag. */
    private static byte[] seal(SecretKeySpec key, byte[] iv, byte[] aad, byte[] plaintext)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_LENGTH * Byte.SIZE, iv));
        cipher.updateAAD(aad);
        return cipher.doFinal(plaintext);
    }

    /** AES-GCM; opens the ciphertext followed by the tag {@code sealed}, or only a tag. */
    private static byte[] open(SecretKeySpec key, byte[] iv, byte[] aad, byte[] sealed)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_LENGTH * Byte.SIZE, iv));
        cipher.updateAAD(aad);
        return cipher.doFinal(sealed);
    }

    private static byte[] sign(PrivateKey key, byte[] data) throws GeneralSecurityException {
        byte[] signature = null;
        for (int attempt = 0; attempt < MAX_SIGNING_ATTEMPTS
                && (signature == null || signature.length != SIGNATURE_LENGTH); attempt++) {
            Signature signer = Signature.getInstance("SHA384withECDSA");
            signer.initSign(key);
            signer.update(data);
            signature = signer.sign();
        }
        return signature;
    }

    /** The key-value pairs in ascending key order, each length-prefixed, after their count; none for no pairs. */
    private static byte[] serialize(Map<String, String> sortedContext) throws IOException {
        if (sortedContext.isEmpty()) {
            return new byte[0];
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeShort(sortedContext.size());
        for (Map.Entry<String, String> entry : sortedContext.entrySet()) {
            writeWithLength(out, entry.getKey().getBytes(StandardCharsets.UTF_8));
            writeWithLength(out, entry.getValue().getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }

    private static void writeWithLength(DataOutputStream out, byte[] value) throws IOException {
        out.writeShort(value.length);
        out.write(value);
    }

    private static byte[] bytes(ByteBuffer in, int length) {
        byte[] bytes = new byte[length];
        in.get(bytes);
        return bytes;
    }

    private static String text(ByteBuffer in) {
        return new String(bytes(in, Short.toUnsignedInt(in.getShort())), StandardCharsets.UTF_8);
    }
}
