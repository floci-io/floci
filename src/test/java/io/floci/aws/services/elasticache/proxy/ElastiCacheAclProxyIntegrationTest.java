package io.floci.aws.services.elasticache.proxy;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.auth.IamAuthTokenAuthorizer;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.TransitEncryption;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TlsTrust;
import io.floci.aws.testutil.IamServiceTestHelper;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ElastiCacheAclProxyIntegrationTest {
    /** A second user, whose rules let it check keys exist but not write them. */
    private static final String AUDITOR_ACCESS = "on ~* &* -@all +ping +exists";

    @TempDir
    static Path directory;

    private final AtomicReference<AuthMode> memberMode = new AtomicReference<>();
    private final AtomicReference<String> access = new AtomicReference<>();
    private String name;
    private ElastiCacheAuthProxy proxy;
    private SSLContext trust;

    private String docker(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(arguments));
        Path output = Files.createTempFile(directory, "docker-", ".log");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        if (!process.waitFor(90, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("Docker command timed out");
        }
        assertEquals(0, process.exitValue(), () -> {
            try {
                return Files.readString(output);
            } catch (Exception e) {
                return "Docker command failed";
            }
        });
        return Files.readString(output).trim();
    }

    private static String command(Socket socket, String... values) throws Exception {
        StringBuilder request = new StringBuilder("*" + values.length + "\r\n");
        for (String value : values) {
            request.append('$').append(value.getBytes(StandardCharsets.UTF_8).length).append("\r\n")
                    .append(value).append("\r\n");
        }
        socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)).readLine();
    }

    private static Socket connect(int port, SSLContext trust) throws Exception {
        SSLSocket socket = (SSLSocket) trust.getSocketFactory().createSocket("127.0.0.1", port);
        socket.setSoTimeout(5000);
        SSLParameters parameters = socket.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");
        socket.setSSLParameters(parameters);
        socket.startHandshake();
        return socket;
    }

    @BeforeAll
    void startBackend() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(),
                "Docker is required for actual Valkey ACL enforcement");
        name = "floci-acl-test-" + UUID.randomUUID();
        docker("run", "--detach", "--name", name, "--publish", "127.0.0.1::6379", "valkey/valkey:8",
                "valkey-server", "--protected-mode", "no", "--save", "", "--appendonly", "no");
        await().atMost(20, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals("PONG", docker("exec", name, "valkey-cli", "PING")));
        int backendPort = Integer.parseInt(docker("inspect", "--format",
                "{{(index (index .NetworkSettings.Ports \"6379/tcp\") 0).HostPort}}", name));
        assertEquals("OK", docker("exec", name, "valkey-cli", "SET", "other:key", "private-example"));
        FlociCertificateAuthority authority = FlociCertificateAuthority.loadOrCreate(directory.resolve("ca"));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        ElastiCacheTlsCertificates certificates = new ElastiCacheTlsCertificates(authority, config,
                new CertificateGenerator());
        trust = TlsTrust.trusting(authority.certificate());
        // IAM enforcement off: a token whose signature holds signs in.
        IamAuthTokenAuthorizer unenforced = mock(IamAuthTokenAuthorizer.class);
        when(unenforced.allows(any(), any(), any())).thenReturn(true);
        SigV4Validator sigV4 = new SigV4Validator(
                IamServiceTestHelper.iamServiceWithAccessKey("AKIDCACHE", "secret-cache"), unenforced);
        proxy = new ElastiCacheAuthProxy("acl-test", AuthMode.PASSWORD, "127.0.0.1", backendPort,
                new ElastiCacheAuthProxy.PasswordValidator() {
                    @Override
                    public boolean validatePassword(String username, String password) {
                        return "subscriber".equals(username) && "synthetic-password".equals(password)
                                || "auditor".equals(username) && "auditor-password".equals(password);
                    }

                    @Override
                    public boolean hasMembers() { return true; }

                    @Override
                    public AuthMode memberAuthMode(String username) {
                        if ("auditor".equals(username)) {
                            return AuthMode.PASSWORD;
                        }
                        return "subscriber".equals(username) ? memberMode.get() : null;
                    }

                    @Override
                    public String accessString(String username) {
                        return "auditor".equals(username) ? AUDITOR_ACCESS : access.get();
                    }

                    @Override
                    public TransitEncryption transitEncryption() { return TransitEncryption.REQUIRED; }
                }, sigV4, certificates::sslContext);
        proxy.start(0);
    }

    @ParameterizedTest
    @EnumSource(value = AuthMode.class, names = {"PASSWORD", "IAM"})
    void backendEnforcesCommandsKeysAndChannelsWithoutDefaultUserEscape(AuthMode mode) throws Exception {
        memberMode.set(mode);
        access.set("on ~* &allowed:* -@all +subscribe +psubscribe +ping");
        String credential = mode == AuthMode.IAM ? SigV4TokenTestHelper.createElastiCacheToken(
                "acl-test", "subscriber", "AKIDCACHE", "secret-cache", Instant.now().minusSeconds(60), 900)
                : "synthetic-password";
        int port = proxy.localPort();
        try (Socket invalid = connect(port, trust)) {
            assertTrue(command(invalid, "AUTH", "subscriber", "wrong-credential").startsWith("-ERR"));
        }
        try (Socket subscriber = connect(port, trust)) {
            assertEquals("+OK", command(subscriber, "AUTH", "subscriber", credential));
            assertEquals("+PONG", command(subscriber, "PING"));
            assertTrue(command(subscriber, "SET", "key", "value").startsWith("-NOPERM"));
            assertTrue(command(subscriber, "GET", "key").startsWith("-NOPERM"));
            assertTrue(command(subscriber, "PUBLISH", "allowed:channel", "message").startsWith("-NOPERM"));
            assertTrue(command(subscriber, "FLUSHALL").startsWith("-NOPERM"));
            assertTrue(command(subscriber, "AUTH", "default", "anything").startsWith("-WRONGPASS"));
            assertTrue(command(subscriber, "HELLO", "2", "AUTH", "default", "anything").startsWith("-WRONGPASS"));
            assertTrue(command(subscriber, "SET", "key", "still-denied").startsWith("-NOPERM"));
            assertTrue(command(subscriber, "SUBSCRIBE", "forbidden:channel").startsWith("-NOPERM"));
            assertEquals("*3", command(subscriber, "SUBSCRIBE", "allowed:channel"));
        }
        // Permission updates are applied on the next successful authentication.
        access.set("on ~allowed:* &* +@all");
        try (Socket writer = connect(port, trust)) {
            assertEquals("+OK", command(writer, "AUTH", "subscriber", credential));
            assertEquals("+OK", command(writer, "SET", "allowed:key", "value"));
            assertEquals(":1", command(writer, "EXISTS", "allowed:key"));
            assertTrue(command(writer, "SET", "other:key", "value").startsWith("-NOPERM"));
            assertTrue(command(writer, "GET", "other:key").startsWith("-NOPERM"));
            assertTrue(command(writer, "ACL", "SETUSER", "default", "on", "nopass", "+@all").startsWith("-NOPERM"));
            assertTrue(command(writer, "CONFIG", "SET", "requirepass", "").startsWith("-NOPERM"));
            assertTrue(command(writer, "MONITOR").startsWith("-NOPERM"));
            assertTrue(command(writer, "SLOWLOG", "GET").startsWith("-NOPERM"));
            assertTrue(command(writer, "SYNC").startsWith("-NOPERM"),
                    "SYNC must not expose keys outside the user's allowed pattern");
            assertTrue(command(writer, "PSYNC", "?", "-1").startsWith("-NOPERM"),
                    "PSYNC must not expose keys outside the user's allowed pattern");
            assertAll(
                    () -> assertTrue(command(writer, "SAVE").startsWith("-NOPERM"), "SAVE must be denied"),
                    () -> assertTrue(command(writer, "BGSAVE").startsWith("-NOPERM"), "BGSAVE must be denied"),
                    () -> assertTrue(command(writer, "BGREWRITEAOF").startsWith("-NOPERM"), "BGREWRITEAOF must be denied"),
                    () -> assertTrue(command(writer, "MIGRATE", "127.0.0.1", "1", "allowed:key", "0", "100")
                            .startsWith("-NOPERM"), "MIGRATE must be denied even for an allowed key"));
            assertEquals(":1", command(writer, "EXISTS", "allowed:key"));
            assertEquals("+PONG", command(writer, "PING"));
        }
        access.set("on ~* &* -@all +ping");
        try (Socket hello = connect(port, trust)) {
            assertTrue(command(hello, "HELLO", "2", "AUTH", "subscriber", credential).startsWith("*"));
        }
    }

    @Test
    void changedPermissionsApplyToAnAlreadyOpenSession() throws Exception {
        memberMode.set(AuthMode.PASSWORD);
        access.set("on ~allowed:* &* -@all +get +ping");
        try (Socket open = connect(proxy.localPort(), trust)) {
            assertEquals("+OK", command(open, "AUTH", "subscriber", "synthetic-password"));
            assertEquals("+PONG", command(open, "PING"));
            assertTrue(command(open, "SET", "allowed:key", "value").startsWith("-NOPERM"));

            access.set("on ~allowed:* &* -@all +get +set +ping");
            proxy.refreshUser("subscriber");
            assertEquals("+OK", command(open, "SET", "allowed:key", "value"));

            access.set("on ~allowed:* &* -@all +get +ping");
            proxy.refreshUser("subscriber");
            assertTrue(command(open, "SET", "allowed:key", "value").startsWith("-NOPERM"));
        }
    }

    @Test
    void aSessionThatSignsInAgainRunsAsItsNewUserAndKeepsItsUserWhenRefused() throws Exception {
        memberMode.set(AuthMode.PASSWORD);
        access.set("on ~* &* -@all +ping +set");
        try (Socket session = connect(proxy.localPort(), trust)) {
            assertEquals("+OK", command(session, "AUTH", "subscriber", "synthetic-password"));
            assertEquals("+OK", command(session, "SET", "shared:key", "written"));
            assertTrue(command(session, "EXISTS", "shared:key").startsWith("-NOPERM"));

            assertEquals("+OK", command(session, "AUTH", "auditor", "auditor-password"));
            assertEquals(":1", command(session, "EXISTS", "shared:key"));
            assertTrue(command(session, "SET", "shared:key", "overwritten").startsWith("-NOPERM"));

            assertTrue(command(session, "AUTH", "subscriber", "wrong-password").startsWith("-WRONGPASS"));
            assertEquals(":1", command(session, "EXISTS", "shared:key"), "a refused sign-in keeps the session's user");

            assertEquals("+OK", command(session, "AUTH", "subscriber", "synthetic-password"));
            assertEquals("+OK", command(session, "SET", "shared:key", "rewritten"));
            assertTrue(command(session, "HELLO", "2", "AUTH", "auditor", "auditor-password").startsWith("*"));
        }
    }

    @Test
    void anIamSessionCannotSignInAgainInsideATransaction() throws Exception {
        memberMode.set(AuthMode.IAM);
        access.set("on ~* &* +@all");
        String token = SigV4TokenTestHelper.createElastiCacheToken(
                "acl-test", "subscriber", "AKIDCACHE", "secret-cache", Instant.now().minusSeconds(60), 900);
        try (Socket session = connect(proxy.localPort(), trust)) {
            assertEquals("+OK", command(session, "AUTH", "subscriber", token));
            assertEquals("+OK", command(session, "AUTH", "subscriber", token), "a fresh token is taken outside one");

            assertEquals("+OK", command(session, "MULTI"));
            assertTrue(command(session, "AUTH", "subscriber", token)
                    .startsWith("-ERR Command not allowed inside a transaction"));
            assertEquals("+QUEUED", command(session, "SET", "transaction:key", "value"));
            assertTrue(command(session, "EXEC").startsWith("-EXECABORT"));
            assertEquals(":0", command(session, "EXISTS", "transaction:key"));

            assertEquals("+OK", command(session, "MULTI"));
            assertEquals("+QUEUED", command(session, "AUTH", "auditor", "auditor-password"),
                    "a password sign-in is queued like any command");
            assertEquals("*1", command(session, "EXEC"));
        }
    }

    @AfterAll
    void stopBackend() throws Exception {
        try {
            if (proxy != null) {
                proxy.stop();
            }
        } finally {
            if (name != null) {
                docker("rm", "--force", "--volumes", name);
            }
        }
    }
}
