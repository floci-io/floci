package io.floci.aws.testing;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.Base64Url;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An OpenID Connect issuer on the loopback address, serving its discovery document and one RSA key, whose tokens
 * {@link #sign} signs. Each has a key id of its own, so a key set cached for an earlier issuer on the same port
 * verifies none of its tokens.
 */
public final class LocalOidcIssuer implements AutoCloseable {

    /** The address {@link #url} names, whichever loopback address the JVM prefers. */
    private static final String HOST = "127.0.0.1";

    private final HttpServer server;
    private final KeyPair keys;
    private final String keyId = "key-" + UUID.randomUUID();
    private final AtomicInteger requests = new AtomicInteger();

    private LocalOidcIssuer(HttpServer server, KeyPair keys) {
        this.server = server;
        this.keys = keys;
    }

    public static LocalOidcIssuer start() throws IOException, GeneralSecurityException {
        HttpServer server = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        LocalOidcIssuer issuer = new LocalOidcIssuer(server, rsaKeys());
        RSAPublicKey key = issuer.publicKey();
        server.createContext("/.well-known/openid-configuration", exchange -> issuer.respond(exchange,
                "{\"issuer\":\"" + issuer.url() + "\",\"jwks_uri\":\"" + issuer.url() + "/jwks\"}"));
        server.createContext("/jwks", exchange -> issuer.respond(exchange,
                "{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"" + issuer.keyId + "\",\"alg\":\"RS256\",\"use\":\"sig\",\"n\":\""
                        + unsigned(key.getModulus()) + "\",\"e\":\"" + unsigned(key.getPublicExponent()) + "\"}]}"));
        server.start();
        return issuer;
    }

    public String url() {
        return "http://" + HOST + ":" + server.getAddress().getPort();
    }

    public String keyId() {
        return keyId;
    }

    public RSAPublicKey publicKey() {
        return (RSAPublicKey) keys.getPublic();
    }

    /** How many requests the issuer answered, for its discovery document and its keys together. */
    public int requests() {
        return requests.get();
    }

    /** A JWT of the claims, signed with RS256 by the key the issuer publishes. */
    public String sign(String claims) throws GeneralSecurityException {
        return sign(claims, keyId, keys.getPrivate());
    }

    /** A JWT of the claims, signed with RS256 by the key the issuer publishes, naming no key. */
    public String signNamingNoKey(String claims) throws GeneralSecurityException {
        return sign(claims, null, keys.getPrivate());
    }

    /** A JWT of the claims, signed with RS256 by {@code key} and naming {@code kid}, or no key for a null one. */
    public static String sign(String claims, String kid, PrivateKey key) throws GeneralSecurityException {
        String header = kid == null ? "{\"alg\":\"RS256\",\"typ\":\"JWT\"}"
                : "{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"" + kid + "\"}";
        String signed = Base64Url.encode(header) + "." + Base64Url.encode(claims);
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(key);
        signature.update(signed.getBytes(StandardCharsets.UTF_8));
        return signed + "." + Base64Url.encode(signature.sign());
    }

    public static KeyPair rsaKeys() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private void respond(HttpExchange exchange, String body) throws IOException {
        requests.incrementAndGet();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static String unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        int start = bytes.length > 1 && bytes[0] == 0 ? 1 : 0;
        byte[] magnitude = new byte[bytes.length - start];
        System.arraycopy(bytes, start, magnitude, 0, magnitude.length);
        return Base64Url.encode(magnitude);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
