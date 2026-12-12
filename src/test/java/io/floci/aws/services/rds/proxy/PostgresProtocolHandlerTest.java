package io.floci.aws.services.rds.proxy;

import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.BackendAuthenticator;
import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.core.common.auth.IamAuthTokenAuthorizer;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.IamServiceTestHelper;
import io.floci.aws.testutil.LogCapture;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

@ResourceLock(ParallelLocks.PORTS)
class PostgresProtocolHandlerTest {

    private static final int SSL_REQUEST_CODE = 80877103;
    private static final int STARTUP_PROTOCOL_VERSION = 196608;

    /** Fails the test if the backend is ever contacted; the client fails validation first. */
    private static final PostgresProtocolHandler.BackendConnector NEVER_CONNECT = () -> {
        throw new AssertionError("backend must not be contacted before the client is authenticated");
    };

    @TempDir
    Path tempDir;

    @Test
    void rejectsStartupMessageAboveTheHandshakeLimitBeforeReadingPayload() throws Exception {
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(input);
        out.writeInt(1_048_577);
        out.writeInt(STARTUP_PROTOCOL_VERSION);

        IOException error = assertThrows(IOException.class, () -> PostgresProtocolHandler.authenticate(
                new MemorySocket(input.toByteArray()), NEVER_CONNECT,
                "dbadmin", "adminpass", "postgres",
                false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000));

        assertEquals("PostgreSQL startup message length exceeds the 1048576 byte limit: 1048577",
                error.getMessage());
    }

    @Test
    void acceptsStartupMessageAtTheHandshakeLimit() throws Exception {
        byte[] startup = new byte[1_048_576];
        ByteArrayOutputStream headerBytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(headerBytes);
        out.writeInt(startup.length);
        out.writeInt(STARTUP_PROTOCOL_VERSION);
        byte[] header = headerBytes.toByteArray();
        System.arraycopy(header, 0, startup, 0, header.length);

        MemorySocket client = new MemorySocket(startup);
        assertNull(PostgresProtocolHandler.authenticate(
                client, NEVER_CONNECT,
                "dbadmin", "adminpass", "postgres",
                false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000));
    }

    @Test
    void rejectsNegativeStartupMessageLength() throws Exception {
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(input);
        out.writeInt(-1);
        out.writeInt(STARTUP_PROTOCOL_VERSION);

        IOException error = assertThrows(IOException.class, () -> PostgresProtocolHandler.authenticate(
                new MemorySocket(input.toByteArray()), NEVER_CONNECT,
                "dbadmin", "adminpass", "postgres",
                false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000));

        assertEquals("PostgreSQL startup message length is below the 8 byte minimum: -1",
                error.getMessage());
    }

    @Test
    void rejectsPasswordMessageBelowItsProtocolMinimum() throws Exception {
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(input);
        writeStartup(out, "dbadmin", "postgres");
        out.writeByte('p');
        out.writeInt(4);

        IOException error = assertThrows(IOException.class, () -> PostgresProtocolHandler.authenticate(
                new MemorySocket(input.toByteArray()), NEVER_CONNECT,
                "dbadmin", "adminpass", "postgres",
                false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000));

        assertEquals("PostgreSQL password message length is below the 5 byte minimum: 4",
                error.getMessage());
    }

    @Test
    void rejectsOversizedBackendAuthenticationMessage() throws Exception {
        ByteArrayOutputStream backendInput = new ByteArrayOutputStream();
        DataOutputStream backendOut = new DataOutputStream(backendInput);
        backendOut.writeByte('R');
        backendOut.writeInt(1_048_577);

        IOException error = assertThrows(IOException.class, () -> PostgresProtocolHandler.authenticate(
                new MemorySocket(startupAndPassword()), () -> new MemorySocket(backendInput.toByteArray()),
                "dbadmin", "adminpass", "postgres",
                false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000));

        assertEquals("PostgreSQL backend authentication message length exceeds the 1048576 byte limit: 1048577",
                error.getMessage());
    }

    @Test
    void rejectsOversizedBackendMessageBeforeBufferingIt() throws Exception {
        ByteArrayOutputStream backendInput = new ByteArrayOutputStream();
        DataOutputStream backendOut = new DataOutputStream(backendInput);
        backendOut.writeByte('R');
        backendOut.writeInt(8);
        backendOut.writeInt(0);
        backendOut.writeByte('Z');
        backendOut.writeInt(1_048_577);

        IOException error = assertThrows(IOException.class, () -> PostgresProtocolHandler.authenticate(
                new MemorySocket(startupAndPassword()), () -> new MemorySocket(backendInput.toByteArray()),
                "dbadmin", "adminpass", "postgres",
                false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000));

        assertEquals("PostgreSQL backend message length exceeds the 1048576 byte limit: 1048577",
                error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void relaysPostgresRefusalOfTheBackendLogin(boolean afterPassword) throws Exception {
        ByteArrayOutputStream backendInput = new ByteArrayOutputStream();
        DataOutputStream backendOut = new DataOutputStream(backendInput);
        if (afterPassword) {
            backendOut.writeByte('R');
            backendOut.writeInt(8);
            backendOut.writeInt(3);
        }
        String reason = "no pg_hba.conf entry for replication connection from host \"172.17.0.1\", "
                + "user \"dbadmin\", no encryption";
        writeErrorResponse(backendOut, "FATAL", "28000", reason);
        MemorySocket client = new MemorySocket(startupAndPassword());

        assertNull(PostgresProtocolHandler.authenticate(
                client, () -> new MemorySocket(backendInput.toByteArray()),
                "dbadmin", "adminpass", "postgres",
                false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000));

        DataInputStream clientIn = new DataInputStream(
                new ByteArrayInputStream(client.getOutputStream().toByteArray()));
        readCleartextPasswordChallenge(clientIn);
        Map<Character, String> error = readErrorResponse(clientIn);
        assertEquals("FATAL", error.get('S'));
        assertEquals("28000", error.get('C'));
        assertEquals(reason, error.get('M'));
    }

    @Test
    void rejectsOversizedSaslContinuationMessage() throws Exception {
        ByteArrayOutputStream backendInput = new ByteArrayOutputStream();
        DataOutputStream backendOut = new DataOutputStream(backendInput);
        byte[] mechanisms = PostgresWire.cStringBytes("SCRAM-SHA-256");
        backendOut.writeByte('R');
        backendOut.writeInt(8 + mechanisms.length + 1);
        backendOut.writeInt(10);
        backendOut.write(mechanisms);
        backendOut.writeByte(0);
        backendOut.writeByte('R');
        backendOut.writeInt(1_048_577);

        IOException error = assertThrows(IOException.class, () -> PostgresProtocolHandler.authenticate(
                new MemorySocket(startupAndPassword()), () -> new MemorySocket(backendInput.toByteArray()),
                "dbadmin", "adminpass", "postgres",
                false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000));

        assertEquals("PostgreSQL SASL continue message length exceeds the 1048576 byte limit: 1048577",
                error.getMessage());
    }

    @Test
    void logsInToAScramBackendThatProvesItsSignature() throws Exception {
        MemorySocket client = new MemorySocket(startupAndPassword());

        PostgresProtocolHandler.AuthenticatedSession session = authenticateAgainst(client,
                server -> mockScramBackend(server, "adminpass", false));

        assertNotNull(session);
        DataInputStream clientIn = new DataInputStream(
                new ByteArrayInputStream(client.getOutputStream().toByteArray()));
        readCleartextPasswordChallenge(clientIn);
        readAuthenticationOk(clientIn);
        readReadyForQuery(clientIn);
        session.backend().close();
    }

    @Test
    void refusesAScramBackendWhoseServerSignatureIsWrong() throws Exception {
        MemorySocket client = new MemorySocket(startupAndPassword());

        PostgresProtocolHandler.AuthenticatedSession session = authenticateAgainst(client,
                server -> mockScramBackend(server, "adminpass", true));

        assertNull(session);
        DataInputStream clientIn = new DataInputStream(
                new ByteArrayInputStream(client.getOutputStream().toByteArray()));
        readCleartextPasswordChallenge(clientIn);
        Map<Character, String> error = readErrorResponse(clientIn);
        assertEquals("FATAL", error.get('S'));
        assertEquals("08006", error.get('C'));
        assertEquals("Backend database authentication failed", error.get('M'));
    }

    @Test
    void logsInToAnMd5Backend() throws Exception {
        MemorySocket client = new MemorySocket(startupAndPassword());

        PostgresProtocolHandler.AuthenticatedSession session = authenticateAgainst(client,
                server -> mockMd5Backend(server, "dbadmin", "adminpass"));

        assertNotNull(session);
        session.backend().close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void installsTheDatabaseFunctionsAsTheSuperuserWhereTheyAreMissing(boolean handover) throws Exception {
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        DataOutputStream clientOut = new DataOutputStream(input);
        writeStartup(clientOut, "dbadmin", "appdb");
        writePassword(clientOut, "adminpass");
        MemorySocket client = new MemorySocket(input.toByteArray());
        MemorySocket session = loggedInBackend(out -> {
            writeDataRow(out, "1");
            writeCommandComplete(out, "SELECT 1");
            writeReadyForQuery(out);
        });
        MemorySocket installer = loggedInBackend(out -> {
            writeCommandComplete(out, "COMMIT");
            writeReadyForQuery(out);
        });

        assertNotNull(authenticateWithDatabaseFunctions(client, backends(session, installer), DATABASE_FUNCTIONS_SQL,
                handover ? new PostgresProtocolHandler.BackendLogin("rdsadmin", "start-secret") : null, 5000));

        assertLoggedIn(client);
        assertEquals("appdb", frontendStartup(session).get("database"));
        assertEquals(List.of("p:adminpass", PostgresProtocolHandler.MISSING_DATABASE_FUNCTIONS_QUERY),
                frontendMessages(session));
        Map<String, String> installerStartup = frontendStartup(installer);
        assertEquals(handover ? "rdsadmin" : "dbadmin", installerStartup.get("user"));
        assertEquals("appdb", installerStartup.get("database"));
        assertEquals(List.of(handover ? "p:start-secret" : "p:adminpass", DATABASE_FUNCTIONS_SQL, "X"),
                frontendMessages(installer));
    }

    @Test
    void skipsTheInstallWhereTheDatabaseFunctionsAreInPlace() throws Exception {
        MemorySocket client = new MemorySocket(startupAndPassword());
        MemorySocket session = loggedInBackend(out -> {
            writeCommandComplete(out, "SELECT 0");
            writeReadyForQuery(out);
        });

        assertNotNull(authenticateWithDatabaseFunctions(client, backends(session), DATABASE_FUNCTIONS_SQL, null, 5000));

        assertLoggedIn(client);
        assertEquals(List.of("p:adminpass", PostgresProtocolHandler.MISSING_DATABASE_FUNCTIONS_QUERY),
                frontendMessages(session));
    }

    @Test
    void aFailedCheckForTheDatabaseFunctionsIsLoggedAndTheLoginIsRefused() throws Exception {
        MemorySocket client = new MemorySocket(startupAndPassword());
        MemorySocket session = loggedInBackend(out -> writeErrorAndReadyForQuery(out, "ERROR", "42501",
                "permission denied for table pg_proc"));

        List<LogRecord> records = LogCapture.captureFromThisThread(PostgresProtocolHandler.class, () ->
                assertNull(assertDoesNotThrow(() -> authenticateWithDatabaseFunctions(client, backends(session),
                        DATABASE_FUNCTIONS_SQL, null, 5000))));

        assertPreparationRefused(client);
        assertTrue(records.stream().map(LogCapture::formatted).anyMatch(line -> line.equals(
                "Could not check for the Floci database functions in database postgres: "
                        + "permission denied for table pg_proc")));
    }

    @Test
    void aFailedInstallOfTheDatabaseFunctionsIsLoggedAndTheLoginIsRefused() throws Exception {
        MemorySocket client = new MemorySocket(startupAndPassword());
        MemorySocket session = loggedInBackend(out -> {
            writeDataRow(out, "1");
            writeCommandComplete(out, "SELECT 1");
            writeReadyForQuery(out);
        });
        MemorySocket installer = loggedInBackend(out -> writeErrorAndReadyForQuery(out, "ERROR", "55P03",
                "canceling statement due to lock timeout"));

        List<LogRecord> records = LogCapture.captureFromThisThread(PostgresProtocolHandler.class, () ->
                assertNull(assertDoesNotThrow(() -> authenticateWithDatabaseFunctions(client,
                        backends(session, installer), DATABASE_FUNCTIONS_SQL, null, 5000))));

        assertPreparationRefused(client);
        assertTrue(records.stream().map(LogCapture::formatted).anyMatch(line -> line.equals(
                "Could not install the Floci database functions in database postgres: "
                        + "canceling statement due to lock timeout")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInstallerConnectionThatFailsOrTimesOutIsLoggedAndTheLoginIsRefused(boolean timesOut) throws Exception {
        MemorySocket client = new MemorySocket(startupAndPassword());
        MemorySocket session = loggedInBackend(out -> {
            writeDataRow(out, "1");
            writeCommandComplete(out, "SELECT 1");
            writeReadyForQuery(out);
        });
        try (ServerSocket silent = loopbackServerSocket()) {
            List<Socket> connections = new ArrayList<>(List.of(session));
            PostgresProtocolHandler.BackendConnector connector = () -> {
                if (!connections.isEmpty()) {
                    return connections.removeFirst();
                }
                if (timesOut) {
                    return connectTestSocket("localhost", silent.getLocalPort());
                }
                throw new IOException("Connection refused");
            };

            List<LogRecord> records = LogCapture.captureFromThisThread(PostgresProtocolHandler.class, () ->
                    assertNull(assertDoesNotThrow(() -> authenticateWithDatabaseFunctions(client, connector,
                            DATABASE_FUNCTIONS_SQL, null, 500))));

            assertPreparationRefused(client);
            LogRecord failure = records.stream().filter(record -> LogCapture.formatted(record).equals(
                    "Could not install the Floci database functions in database postgres")).findFirst().orElseThrow();
            assertEquals(timesOut ? "SocketTimeoutException" : "IOException",
                    failure.getThrown().getClass().getSimpleName());
        }
    }

    @Test
    void aPhysicalReplicationConnectionIsNotCheckedForTheDatabaseFunctions() throws Exception {
        MemorySocket client = new MemorySocket(replicationStartupAndPassword("true"));
        MemorySocket session = loggedInBackend(answers -> { });

        assertNotNull(authenticateWithDatabaseFunctions(client, backends(session), DATABASE_FUNCTIONS_SQL, null, 5000));

        assertLoggedIn(client);
        assertEquals("true", frontendStartup(session).get("replication"));
        assertEquals(List.of("p:adminpass"), frontendMessages(session));
    }

    @Test
    void aLogicalReplicationConnectionIsCheckedAndGivenTheDatabaseFunctions() throws Exception {
        MemorySocket client = new MemorySocket(replicationStartupAndPassword("database"));
        MemorySocket session = loggedInBackend(out -> {
            writeDataRow(out, "1");
            writeCommandComplete(out, "SELECT 1");
            writeReadyForQuery(out);
        });
        MemorySocket installer = loggedInBackend(out -> {
            writeCommandComplete(out, "COMMIT");
            writeReadyForQuery(out);
        });

        assertNotNull(authenticateWithDatabaseFunctions(client, backends(session, installer), DATABASE_FUNCTIONS_SQL,
                null, 5000));

        assertLoggedIn(client);
        assertEquals("database", frontendStartup(session).get("replication"));
        assertEquals(List.of("p:adminpass", PostgresProtocolHandler.MISSING_DATABASE_FUNCTIONS_QUERY),
                frontendMessages(session));
        assertEquals(List.of("p:adminpass", DATABASE_FUNCTIONS_SQL, "X"), frontendMessages(installer));
    }

    @ParameterizedTest
    @CsvSource({"database,false", "DATABASE,false", "true,true", "t,true", "on,true", "1,true",
            "false,false", "off,false", "maybe,false"})
    void requestsPhysicalReplicationExcludesTheLogicalKind(String value, boolean expected) {
        assertEquals(expected, PostgresProtocolHandler.requestsPhysicalReplication(Map.of("replication", value)));
    }

    @Test
    void requestsPhysicalReplicationIsFalseWithoutTheParameter() {
        assertEquals(false, PostgresProtocolHandler.requestsPhysicalReplication(Map.of("user", "approle")));
    }

    private static byte[] replicationStartupAndPassword(String replication) throws IOException {
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(input);
        Map<String, String> startup = new LinkedHashMap<>();
        startup.put("user", "dbadmin");
        startup.put("database", "postgres");
        startup.put("replication", replication);
        writeStartup(out, startup);
        writePassword(out, "adminpass");
        return input.toByteArray();
    }

    @Test
    void aSessionIsNotCheckedForTheDatabaseFunctionsWithoutTheirSql() throws Exception {
        MemorySocket client = new MemorySocket(startupAndPassword());
        MemorySocket session = loggedInBackend(answers -> { });

        assertNotNull(authenticateWithDatabaseFunctions(client, backends(session), null, null, 5000));

        assertLoggedIn(client);
        assertEquals(List.of("p:adminpass"), frontendMessages(session));
    }

    @ParameterizedTest
    @CsvSource({
            "auth_db, postgres, auth_db",
            "'', postgres, postgres",
            "'', '', postgres",
            "auth_db, '', auth_db"
    })
    void resolveEffectiveDbNamePrefersClientDatabase(String clientDb, String instanceDb, String expected) {
        String clientDatabase = clientDb.isEmpty() ? null : clientDb;
        String instanceDatabase = instanceDb.isEmpty() ? null : instanceDb;
        assertEquals(expected, PostgresProtocolHandler.resolveEffectiveDbName(clientDatabase, instanceDatabase));
    }

    @Test
    void forwardsClientDatabaseToBackendStartup() throws Exception {
        AtomicReference<String> backendDatabase = new AtomicReference<>();

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendStartup(backendServer, backendDatabase, false);
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = ProxyTestAuthentication.start(() ->
                        PostgresProtocolHandler.authenticate(
                                proxyClient, () -> backend,
                                "dbadmin", "adminpass", "postgres",
                                false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000));

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeStartup(clientOut, "dbadmin", "auth_db");
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, "adminpass");
                readAuthenticationOk(clientIn);
                readReadyForQuery(clientIn);

                ourClient.close();
                authThread.awaitAuthentication();
                proxyClient.close();
                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");

            }

            assertEquals("auth_db", backendDatabase.get());
        }
    }

    @Test
    void forwardsClientStartupParametersToBackendInOrder() throws Exception {
        Map<String, String> clientStartup = new LinkedHashMap<>();
        clientStartup.put("user", "dbadmin");
        clientStartup.put("database", "auth_db");
        clientStartup.put("application_name", "psql");
        clientStartup.put("options", "-c search_path=foo -c work_mem=64MB");
        clientStartup.put("_pq_.test_extension", "on");
        clientStartup.put("DateStyle", "ISO");

        Map<String, String> backendStartup = backendStartupFor(clientStartup, true);

        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("user", "dbadmin");
        expected.put("database", "auth_db");
        expected.put("application_name", "psql");
        expected.put("options", "-c search_path=foo -c work_mem=64MB");
        expected.put("DateStyle", "ISO");
        assertEquals(List.copyOf(expected.entrySet()), List.copyOf(backendStartup.entrySet()));
    }

    @Test
    void sendsOnlyUserAndDatabaseWhenNotForwardingStartupParameters() throws Exception {
        Map<String, String> clientStartup = new LinkedHashMap<>();
        clientStartup.put("user", "dbadmin");
        clientStartup.put("database", "auth_db");
        clientStartup.put("client_protocol_version", "2");

        Map<String, String> backendStartup = backendStartupFor(clientStartup, false);

        assertEquals(List.of("user", "database"), List.copyOf(backendStartup.keySet()));
    }

    @Test
    void doesNotSendAuthenticationOkWhenBackendStartupFails() throws Exception {
        AtomicReference<String> backendDatabase = new AtomicReference<>();

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendStartup(backendServer, backendDatabase, true);
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = ProxyTestAuthentication.start(() ->
                        PostgresProtocolHandler.authenticate(
                                proxyClient, () -> backend,
                                "dbadmin", "adminpass", "postgres",
                                false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000));

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeStartup(clientOut, "dbadmin", "missing_db");
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, "adminpass");

                int firstResponse = clientIn.read();
                assertEquals('E', firstResponse);
                assertNotEquals('R', firstResponse);

                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");

            }

            assertEquals("missing_db", backendDatabase.get());
        }
    }

    @Test
    void forceSslRefusesPlaintextStartupBeforeContactingTheBackend() throws Exception {
        try (ServerSocket clientServer = loopbackServerSocket();
             Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort());
             Socket proxyClient = acceptTestSocket(clientServer)) {

            AtomicReference<Object> outcome = new AtomicReference<>();
            ProxyTestTask<Void> authThread = ProxyTestTask.start(() -> {
                outcome.set(authenticateRequiringSsl(proxyClient));
                return null;
            });

            DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
            writeStartup(clientOut, "dbadmin", "appdb");
            DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());
            Map<Character, String> error = readErrorResponse(clientIn);

            assertEquals("FATAL", error.get('S'));
            assertEquals("28000", error.get('C'));
            assertEquals("no pg_hba.conf entry for host \"" + ourClient.getLocalAddress().getHostAddress()
                    + "\", user \"dbadmin\", database \"appdb\", no encryption", error.get('M'));
            assertEquals(-1, clientIn.read(), "the proxy closes the refused connection");
            authThread.await();
            assertFalse(authThread.thread().isAlive(), "authThread did not terminate");
            assertEquals("no session", outcome.get());
        }
    }

    @Test
    void forceSslAcceptsStartupOverTls() throws Exception {
        try (ServerSocket clientServer = loopbackServerSocket();
             Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort());
             Socket proxyClient = acceptTestSocket(clientServer)) {

            ProxyTestTask<Object> authThread = ProxyTestTask.start(() -> authenticateRequiringSsl(proxyClient));

            DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
            writeSslRequest(clientOut);
            assertEquals('S', new DataInputStream(ourClient.getInputStream()).readUnsignedByte());
            try (SSLSocket sslClient = trustedClientSocket(ourClient)) {
                sslClient.startHandshake();
                writeStartup(new DataOutputStream(sslClient.getOutputStream()), "dbadmin", "appdb");
                readCleartextPasswordChallenge(new DataInputStream(sslClient.getInputStream()));
            } finally {
                authThread.await();
                assertFalse(authThread.thread().isAlive(), "authThread did not terminate");
            }
        }
    }

    private Object authenticateRequiringSsl(Socket proxyClient) {
        try {
            PostgresProtocolHandler.AuthenticatedSession session = PostgresProtocolHandler.authenticate(
                    proxyClient, NEVER_CONNECT, "dbadmin", "adminpass", "postgres",
                    false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                    (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000,
                    true, true, (user, database, parameters) -> { }, null, true);
            return session == null ? "no session" : session;
        } catch (IOException e) {
            return e;
        }
    }

    @Test
    void acceptsPostgresSslRequestAndContinuesStartup() throws Exception {
        AtomicReference<String> backendDatabase = new AtomicReference<>();

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendStartup(backendServer, backendDatabase, false);
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = ProxyTestAuthentication.start(() ->
                        PostgresProtocolHandler.authenticate(
                                proxyClient, () -> backend,
                                "dbadmin", "adminpass", "postgres",
                                false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000));

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeSslRequest(clientOut);
                assertEquals('S', clientIn.readUnsignedByte());

                SSLSocket sslClient = trustedClientSocket(ourClient);
                sslClient.startHandshake();
                clientOut = new DataOutputStream(sslClient.getOutputStream());
                clientIn = new DataInputStream(sslClient.getInputStream());

                writeStartup(clientOut, "dbadmin", "auth_db");
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, "adminpass");
                readAuthenticationOk(clientIn);
                readReadyForQuery(clientIn);

                ourClient.close();
                authThread.awaitAuthentication();
                proxyClient.close();
                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");

            }

            assertEquals("auth_db", backendDatabase.get());
        }
    }

    @ParameterizedTest
    @CsvSource({"172.17.0.5, true, false", "never-registered.example.com, false, false",
            "host.docker.internal, true, true", "never-registered.example.com, false, true"})
    void hostnameVerificationRequiresRegisteredAdvertisedHost(String advertisedHost, boolean registered,
                                                              boolean legacyCa) throws Exception {
        try (ServerSocket clientServer = loopbackServerSocket();
             Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort());
             Socket proxyClient = acceptTestSocket(clientServer)) {

            RdsProxyTlsCertificates tlsCertificates = testTlsCertificates();
            Path caCertFile = tempDir.resolve("tls/rds-ca.crt");
            if (legacyCa) {
                CertificateGenerator.GeneratedCertificate legacy = new CertificateGenerator()
                        .generateSelfSignedCertificate("localhost", List.of("localhost", "172.17.0.5"),
                                KeyAlgorithm.RSA_2048);
                Files.writeString(caCertFile.resolveSibling("rds-ca.crt"), legacy.certificatePem());
                Files.writeString(caCertFile.resolveSibling("rds-ca.key"), legacy.privateKeyPem());
                Files.writeString(caCertFile.resolveSibling("rds-ca.metadata.json"),
                        "{\"hostnames\":[\"localhost\",\"172.17.0.5\"]}");
            }
            tlsCertificates.ensureHost("172.17.0.5");
            Path trustedCaFile = Files.copy(caCertFile, tempDir.resolve("trusted-ca.crt"));
            if (legacyCa) {
                tlsCertificates.ensureHost("host.docker.internal");
                tlsCertificates = testTlsCertificates();
            }
            RdsProxyTlsCertificates serverCertificates = tlsCertificates;

            AtomicReference<Throwable> authFailure = new AtomicReference<>();
            ProxyTestTask<Void> authThread = ProxyTestTask.start(() -> {
                try {
                    PostgresProtocolHandler.authenticate(
                            proxyClient, NEVER_CONNECT,
                            "dbadmin", "adminpass", "postgres",
                            false, testSigV4Validator(), testBinding(), serverCertificates,
                            (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000);
                } catch (IOException expected) {
                    // Closing or rejecting TLS ends authentication before PostgreSQL startup.
                } catch (Throwable failure) {
                    authFailure.set(failure);
                    throw failure;
                }
                return null;
            });

            try {
                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeSslRequest(clientOut);
                assertEquals('S', clientIn.readUnsignedByte());

                try (SSLSocket sslClient = verifyingClientSocket(ourClient, trustedCaFile, advertisedHost)) {
                    if (registered) {
                        sslClient.startHandshake();
                        X509Certificate serverCertificate = (X509Certificate)
                                sslClient.getSession().getPeerCertificates()[0];
                        assertEquals(-1, serverCertificate.getBasicConstraints(),
                                "strict TLS clients require an end-entity server certificate, not the trusted CA");
                        assertTrue(serverCertificate.getExtendedKeyUsage().contains("1.3.6.1.5.5.7.3.1"));
                        assertEquals(2, sslClient.getSession().getPeerCertificates().length);
                        try (InputStream trustedCa = Files.newInputStream(trustedCaFile)) {
                            assertEquals(CertificateFactory.getInstance("X.509").generateCertificate(trustedCa),
                                    sslClient.getSession().getPeerCertificates()[1]);
                        }
                    } else {
                        assertThrows(SSLHandshakeException.class, sslClient::startHandshake);
                    }
                }
            } finally {
                proxyClient.close();
                authThread.await();
                assertFalse(authThread.thread().isAlive(), "authThread did not terminate");
            }
            assertNull(authFailure.get(), "TLS authentication thread failed");
        }
    }

    @Test
    void cancelRequestInsideTlsIsForwardedToTheBackend() throws Exception {
        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket();
             Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort());
             Socket proxyClient = acceptTestSocket(clientServer)) {

            RdsProxyTlsCertificates tlsCertificates = testTlsCertificates();
            tlsCertificates.ensureHost("localhost");
            Path trustedCaFile = Files.copy(tempDir.resolve("tls/rds-ca.crt"), tempDir.resolve("trusted-ca.crt"));
            ProxyTestAuthentication authThread = ProxyTestAuthentication.start(() ->
                    PostgresProtocolHandler.authenticate(
                            proxyClient, () -> connectTestSocket("localhost", backendServer.getLocalPort()),
                            "dbadmin", "adminpass", "postgres",
                            false, testSigV4Validator(), testBinding(), tlsCertificates,
                            (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000));

            DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
            writeSslRequest(clientOut);
            assertEquals('S', new DataInputStream(ourClient.getInputStream()).readUnsignedByte());
            try (SSLSocket sslClient = verifyingClientSocket(ourClient, trustedCaFile, "localhost")) {
                DataOutputStream tlsOut = new DataOutputStream(sslClient.getOutputStream());
                tlsOut.writeInt(16);
                tlsOut.writeInt(80877102);
                tlsOut.writeInt(4242);
                tlsOut.writeInt(0x5eed);
                tlsOut.flush();

                backendServer.setSoTimeout(5000);
                try (Socket backend = acceptTestSocket(backendServer)) {
                    backend.setSoTimeout(5000);
                    DataInputStream backendIn = new DataInputStream(backend.getInputStream());
                    assertEquals(16, backendIn.readInt());
                    assertEquals(80877102, backendIn.readInt());
                    assertEquals(4242, backendIn.readInt());
                    assertEquals(0x5eed, backendIn.readInt());
                    assertEquals(-1, backendIn.read(), "the proxy closes the cancel connection");
                }
            } finally {
                authThread.await();
                assertFalse(authThread.isAlive(), "authThread did not terminate");
            }
        }
    }

    @Test
    void closesClientWhenBackendClosesDuringBridge() throws Exception {
        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendClosesDuringBridge(backendServer);
                return null;
            });

            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                Socket proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendServer.getLocalPort());

                ProxyTestAuthentication authThread = ProxyTestAuthentication.start(() ->
                        PostgresProtocolHandler.authenticate(
                                proxyClient, () -> backend,
                                "dbadmin", "adminpass", "postgres",
                                false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000));

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeStartup(clientOut, "dbadmin", "auth_db");
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, "adminpass");
                readAuthenticationOk(clientIn);
                readReadyForQuery(clientIn);

                writeSimpleQuery(clientOut, "select 1");

                assertEquals(-1, clientIn.read(), "backend close must be visible to the client");
                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");

            }
        }
    }

    @Test
    void iamSessionRunsAsTheRoleNamedInTheToken() throws Exception {
        AtomicReference<Map<String, String>> backendStartup = new AtomicReference<>();
        AtomicReference<String> backendQuery = new AtomicReference<>();

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendRoleSwitch(backendServer, backendStartup, backendQuery, "approle", true);
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeStartup(clientOut, "approle", "postgres");
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("approle"));
                readAuthenticationOk(clientIn);

                Map<String, String> params = readParametersUntilReadyForQuery(clientIn);
                assertEquals("approle", params.get("session_authorization"));
                assertEquals("off", params.get("is_superuser"));

                ourClient.close();
                authThread.awaitAuthentication();
                proxyClient.close();
                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");

            }

            assertEquals("dbadmin", backendStartup.get().get("user"), "backend connection is still opened as master");
            assertEquals("SET SESSION AUTHORIZATION \"approle\"", backendQuery.get());
        }
    }

    @Test
    void iamSessionIsOpenedAsTheHandoverSuperuserWhenTheMasterIsNone() throws Exception {
        AtomicReference<Map<String, String>> backendStartup = new AtomicReference<>();
        AtomicReference<String> backendQuery = new AtomicReference<>();

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendRoleSwitch(backendServer, backendStartup, backendQuery, "approle", true);
                return null;
            });

            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                Socket proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);
                ProxyTestAuthentication authThread = ProxyTestAuthentication.start(() ->
                        PostgresProtocolHandler.authenticate(
                                proxyClient, () -> backend, "dbadmin", "adminpass", "postgres",
                                true, testSigV4Validator(), testBinding(), testTlsCertificates(),
                                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000, true, true,
                                (user, database, parameters) -> { }, null, false,
                                new PostgresProtocolHandler.BackendLogin("rdsadmin", "start-secret")));

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());
                writeStartup(clientOut, "approle", "postgres");
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("approle"));
                readAuthenticationOk(clientIn);
                assertEquals("approle", readParametersUntilReadyForQuery(clientIn).get("session_authorization"));

                ourClient.close();
                authThread.awaitAuthentication();
                proxyClient.close();
                authThread.await();
                backendTask.await();
                assertFalse(authThread.isAlive(), "authThread did not terminate");

            }

            assertEquals("rdsadmin", backendStartup.get().get("user"));
            assertEquals("SET SESSION AUTHORIZATION \"approle\"", backendQuery.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void noClientLogsInAsTheHandoverSuperuser(boolean iam) throws Exception {
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(input);
        writeStartup(out, "rdsadmin", "postgres");
        writePassword(out, iam ? rdsToken("rdsadmin") : "start-secret");
        MemorySocket client = new MemorySocket(input.toByteArray());

        assertNull(PostgresProtocolHandler.authenticate(
                client, NEVER_CONNECT, "dbadmin", "adminpass", "postgres",
                true, testSigV4Validator(), testBinding(), testTlsCertificates(),
                (user, pass) -> PasswordValidator.AuthResult.PASSTHROUGH, 5000, true, true,
                (user, database, parameters) -> { }, null, false,
                new PostgresProtocolHandler.BackendLogin("rdsadmin", "start-secret")));

        DataInputStream clientIn = new DataInputStream(
                new ByteArrayInputStream(client.getOutputStream().toByteArray()));
        readCleartextPasswordChallenge(clientIn);
        Map<Character, String> error = readErrorResponse(clientIn);
        assertEquals("FATAL", error.get('S'));
        assertEquals("28P01", error.get('C'));
        assertEquals("password authentication failed for user \"rdsadmin\"", error.get('M'));
    }

    @Test
    void roleQueryFollowsOnlyTheGrantsThatMakeAMember() {
        String query = PostgresProtocolHandler.databaseRoleQuery("app_user", true, false);

        assertTrue(query.contains("'inherit_option')::pg_catalog.bool, true) OR COALESCE("));
        assertTrue(query.contains("'set_option')::pg_catalog.bool, true))"));
        assertEquals(2, query.split("pg_catalog.to_jsonb\\(a\\) OPERATOR\\(pg_catalog.->>\\) 'inherit_option'",
                -1).length - 1, "Both the first grant and every indirect one must make a member");
    }

    @Test
    void iamSessionAppliesClientStartupParametersAsTheTokenRole() throws Exception {
        AtomicReference<Map<String, String>> backendStartup = new AtomicReference<>();
        AtomicReference<String> settingsQuery = new AtomicReference<>();

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendRoleSwitch(backendServer, backendStartup, new AtomicReference<>(),
                        "approle", true, (in, out) -> {
                            settingsQuery.set(readSimpleQuery(in));
                            writeParameterStatus(out, "application_name", "svc");
                            writeCommandComplete(out, "SELECT 1");
                            writeReadyForQuery(out);
                            answerRoleAdmission(in, out, "approle", true, true);
                        });
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                Map<String, String> clientStartup = new LinkedHashMap<>();
                clientStartup.put("user", "approle");
                clientStartup.put("database", "postgres");
                clientStartup.put("application_name", "svc");
                clientStartup.put("options", "-c search_path=app --statement-timeout=5s");
                writeStartup(clientOut, clientStartup);
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("approle"));
                readAuthenticationOk(clientIn);

                Map<String, String> params = readParametersUntilReadyForQuery(clientIn);
                assertEquals("approle", params.get("session_authorization"));
                assertEquals("svc", params.get("application_name"));

                ourClient.close();
                authThread.awaitAuthentication();
                proxyClient.close();
                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");

            }

            assertEquals(List.of("user", "database", "client_encoding"), List.copyOf(backendStartup.get().keySet()),
                    "client startup parameters are not applied to the master session");
            assertEquals("UTF8", backendStartup.get().get("client_encoding"));
            assertEquals("SELECT pg_catalog.set_config(E'search_path', E'app', false), "
                    + "pg_catalog.set_config(E'statement_timeout', E'5s', false), "
                    + "pg_catalog.set_config(E'application_name', E'svc', false)",
                    settingsQuery.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void iamReplicationSessionNeedsTheTokenRolesReplicationPrivilege(boolean privileged) throws Exception {
        AtomicReference<Map<String, String>> backendStartup = new AtomicReference<>();
        AtomicReference<String> privilegeQuery = new AtomicReference<>();

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendRoleSwitch(backendServer, backendStartup, new AtomicReference<>(),
                        "approle", true, (in, out) -> {
                            answerRoleAdmission(in, out, "approle", true, true);
                            privilegeQuery.set(readSimpleQuery(in));
                            writeDataRow(out, "100", privileged ? "t" : "f");
                            writeCommandComplete(out, "SELECT 1");
                            writeReadyForQuery(out);
                            if (!privileged) {
                                assertEquals(-1, in.read(), "refusal must close the backend");
                            }
                        });
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                Map<String, String> clientStartup = new LinkedHashMap<>();
                clientStartup.put("user", "approle");
                clientStartup.put("database", "postgres");
                clientStartup.put("replication", "database");
                writeStartup(clientOut, clientStartup);
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("approle"));

                if (privileged) {
                    readAuthenticationOk(clientIn);
                    assertEquals("approle", readParametersUntilReadyForQuery(clientIn).get("session_authorization"));
                } else {
                    Map<Character, String> refusal = readErrorResponse(clientIn);
                    assertEquals("FATAL", refusal.get('S'));
                    assertEquals("42501", refusal.get('C'));
                    assertEquals("permission denied to start WAL sender", refusal.get('M'));
                    assertEquals(-1, clientIn.read());
                }

                ourClient.close();
                authThread.awaitAuthentication();
                proxyClient.close();
                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");

            }

            assertEquals(List.of("user", "database", "client_encoding", "replication"),
                    List.copyOf(backendStartup.get().keySet()));
            assertEquals("database", backendStartup.get().get("replication"));
            assertEquals(PostgresProtocolHandler.replicationPrivilegeQuery(), privilegeQuery.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void iamReplicationSessionHandsPhysicalReplicationCommandsToPostgresAsAPermissionError(boolean replication)
            throws Exception {
        List<String> relayed = new CopyOnWriteArrayList<>();

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendRoleSwitch(backendServer, new AtomicReference<>(), new AtomicReference<>(),
                        "approle", true, (in, out) -> {
                            answerRoleAdmission(in, out, "approle", true, true);
                            if (replication) {
                                readSimpleQuery(in);
                                writeDataRow(out, "100", "t");
                                writeCommandComplete(out, "SELECT 1");
                                writeReadyForQuery(out);
                            }
                            for (int i = 0; i < 2; i++) {
                                relayed.add(readSimpleQuery(in));
                                writeCommandComplete(out, "OK");
                                writeReadyForQuery(out);
                            }
                        });
                return null;
            });

            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                Socket proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                Map<String, String> clientStartup = new LinkedHashMap<>();
                clientStartup.put("user", "approle");
                clientStartup.put("database", "postgres");
                if (replication) {
                    clientStartup.put("replication", "database");
                }
                writeStartup(clientOut, clientStartup);
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("approle"));
                readAuthenticationOk(clientIn);
                readParametersUntilReadyForQuery(clientIn);

                writeSimpleQuery(clientOut, "BASE_BACKUP");
                writeSimpleQuery(clientOut, "IDENTIFY_SYSTEM");
                for (int i = 0; i < 2; i++) {
                    assertEquals('C', clientIn.readByte());
                    clientIn.readNBytes(clientIn.readInt() - 4);
                    readReadyForQuery(clientIn);
                }

                ourClient.close();
                authThread.awaitAuthentication();
                proxyClient.close();
                authThread.await();
                backendTask.await();
                assertFalse(authThread.isAlive(), "authThread did not terminate");

            }
        }

        assertEquals(List.of(replication ? PostgresProtocolHandler.PHYSICAL_REPLICATION_REFUSAL : "BASE_BACKUP",
                "IDENTIFY_SYSTEM"), relayed);
    }

    @Test
    void iamSessionIsRefusedWhenPostgresRefusesAStartupParameterForTheTokenRole() throws Exception {
        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendRoleSwitch(backendServer, new AtomicReference<>(), new AtomicReference<>(),
                        "approle", true, (in, out) -> {
                            readSimpleQuery(in);
                            // What PostgreSQL answers when a role that is not a member of
                            // the master asks to act as it.
                            writeErrorAndReadyForQuery(out, "ERROR", "42501",
                                    "permission denied to set role \"dbadmin\"");
                        });
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                Map<String, String> clientStartup = new LinkedHashMap<>();
                clientStartup.put("user", "approle");
                clientStartup.put("database", "postgres");
                clientStartup.put("options", "-c role=dbadmin");
                writeStartup(clientOut, clientStartup);
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("approle"));

                Map<Character, String> error = readErrorResponse(clientIn);
                assertEquals("FATAL", error.get('S'));
                assertEquals("42501", error.get('C'));
                assertEquals("permission denied to set role \"dbadmin\"", error.get('M'));
                assertEquals(-1, clientIn.read(), "the login must fail, not continue without the parameter");

                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");

            }
        }
    }

    @Test
    void iamSessionIsRefusedBeforeAnyParameterIsAppliedWhenOneWouldRestoreTheMaster() throws Exception {
        AtomicReference<Integer> afterHandover = new AtomicReference<>();

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendRoleSwitch(backendServer, new AtomicReference<>(), new AtomicReference<>(),
                        "approle", true, (in, out) -> afterHandover.set(in.read()));
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                Map<String, String> clientStartup = new LinkedHashMap<>();
                clientStartup.put("user", "approle");
                clientStartup.put("database", "postgres");
                clientStartup.put("options", "-c session_replication_role=replica -c session_authorization=dbadmin");
                writeStartup(clientOut, clientStartup);
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("approle"));

                Map<Character, String> error = readErrorResponse(clientIn);
                assertEquals("FATAL", error.get('S'));
                assertEquals("42501", error.get('C'));
                assertEquals("permission denied to set session authorization", error.get('M'));
                assertEquals(-1, clientIn.read(), "the login must fail");

                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");

            }
        }
        assertEquals(-1, afterHandover.get(), "no setting may reach the backend once one is refused");
    }

    @Test
    void iamSessionIsRefusedWhenPostgresReportsAnotherSessionRoleAfterTheParameters() throws Exception {
        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendRoleSwitch(backendServer, new AtomicReference<>(), new AtomicReference<>(),
                        "approle", true, (in, out) -> {
                            readSimpleQuery(in);
                            writeParameterStatus(out, "session_authorization", "dbadmin");
                            writeParameterStatus(out, "is_superuser", "on");
                            writeCommandComplete(out, "SELECT 1");
                            writeReadyForQuery(out);
                        });
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                Map<String, String> clientStartup = new LinkedHashMap<>();
                clientStartup.put("user", "approle");
                clientStartup.put("database", "postgres");
                clientStartup.put("application_name", "svc");
                writeStartup(clientOut, clientStartup);
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("approle"));

                Map<Character, String> error = readErrorResponse(clientIn);
                assertEquals("FATAL", error.get('S'));
                assertEquals("42501", error.get('C'));
                assertEquals(-1, clientIn.read(), "the session must not be handed over as the master");

                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");

            }
        }
    }

    @Test
    void iamSessionReopensTheBackendWithTheRoleDefaultsAsStartupOptions() throws Exception {
        List<String> tried = new ArrayList<>();
        AtomicReference<Map<String, String>> reopenedStartup = new AtomicReference<>();
        AtomicReference<String> handover = new AtomicReference<>();
        List<String> afterHandover = new ArrayList<>();

        try (ServerSocket lookupServer = loopbackServerSocket();
             ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            ProxyTestTask<Void> lookupTask = ProxyTestTask.start(() -> {
                mockBackendRoleDefaultsLookup(lookupServer, List.of(
                        new String[] {"temp_file_limit", "1GB"},
                        new String[] {"no_such_parameter", "on"},
                        new String[] {"role", "reader"},
                        new String[] {"session_authorization", "dbadmin"},
                        new String[] {"client_encoding", "LATIN1"},
                        new String[] {"search_path", "app, public"}), tried);
                return null;
            });
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendRoleSwitch(backendServer, reopenedStartup, handover, "approle", true, (in, out) -> {
                    for (int i = 0; i < 3; i++) {
                        afterHandover.add(readSimpleQuery(in));
                        writeCommandComplete(out, "SELECT 1");
                        writeReadyForQuery(out);
                    }
                    answerRoleAdmission(in, out, "approle", true, true);
                }, false);
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                List<Socket> backends = new ArrayList<>(List.of(
                        connectTestSocket("localhost", lookupServer.getLocalPort()),
                        connectTestSocket("localhost", backendServer.getLocalPort())));

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, () -> backends.remove(0));

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                Map<String, String> clientStartup = new LinkedHashMap<>();
                clientStartup.put("user", "approle");
                clientStartup.put("database", "postgres");
                clientStartup.put("application_name", "svc");
                writeStartup(clientOut, clientStartup);
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("approle"));
                readAuthenticationOk(clientIn);

                List<Map<Character, String>> notices = new ArrayList<>();
                Map<String, String> params = readParametersAndNoticesUntilReadyForQuery(clientIn, notices);
                assertEquals("approle", params.get("session_authorization"));
                assertEquals(1, notices.size(), notices.toString());
                assertEquals("WARNING", notices.get(0).get('S'));
                assertEquals("42704", notices.get(0).get('C'));
                assertEquals("unrecognized configuration parameter \"no_such_parameter\"", notices.get(0).get('M'));

                ourClient.close();
                authThread.awaitAuthentication();
                proxyClient.close();
                authThread.await();
                lookupTask.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");

            }
        }

        assertEquals(List.of(
                        "SELECT pg_catalog.set_config(E'temp_file_limit', E'1GB', false)",
                        "SELECT pg_catalog.set_config(E'no_such_parameter', E'on', false)",
                        "SELECT pg_catalog.set_config(E'search_path', E'app, public', false)"),
                tried, "each default is tried on the lookup session; role, client_encoding and session_authorization are not");
        assertEquals("dbadmin", reopenedStartup.get().get("user"));
        assertEquals("-c temp_file_limit=1GB -c search_path=app,\\ public", reopenedStartup.get().get("options"),
                "the accepted defaults become startup options, the refused one is left out");
        assertEquals("UTF8", reopenedStartup.get().get("client_encoding"));
        assertEquals("SET SESSION AUTHORIZATION \"approle\"", handover.get());
        assertEquals(List.of(
                        "SELECT pg_catalog.set_config(E'role', E'reader', false)",
                        "SELECT pg_catalog.set_config(E'application_name', E'svc', false)",
                        "SELECT pg_catalog.set_config(E'client_encoding', E'LATIN1', false)"),
                afterHandover, "role as the role, then the client's settings, then the role's encoding before the ASCII identity check");
    }

    @Test
    void iamSessionFailsWhenARoleDefaultHitsAnErrorOtherThanARefusal() throws Exception {
        try (ServerSocket lookupServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            ProxyTestTask<Void> lookupTask = ProxyTestTask.start(() -> {
                mockBackendRoleDefaultsLookup(lookupServer,
                        List.<String[]>of(new String[] {"broken_default", "on"}), new ArrayList<>());
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", lookupServer.getLocalPort());

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeStartup(clientOut, "approle", "postgres");
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("approle"));

                Map<Character, String> error = readErrorResponse(clientIn);
                assertEquals("FATAL", error.get('S'));
                assertEquals("XX000", error.get('C'));
                assertEquals("could not read block 0", error.get('M'));
                assertEquals(-1, clientIn.read(), "the login must fail");

                authThread.await();
                lookupTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");
            }
        }
    }

    @Test
    void startupOptionsEscapeWhatPgSplitOptsSplitsOn() throws Exception {
        String options = PostgresProtocolHandler.startupOptions(List.of(
                new PostgresProtocolHandler.SessionSetting("search_path", "app, public"),
                new PostgresProtocolHandler.SessionSetting("application_name", "a\\b\tc")));
        assertEquals("-c search_path=app,\\ public -c application_name=a\\\\b\\\tc", options);
        assertEquals(List.of(
                        new PostgresProtocolHandler.SessionSetting("search_path", "app, public"),
                        new PostgresProtocolHandler.SessionSetting("application_name", "a\\b\tc")),
                PostgresProtocolHandler.parseOptions(options), "PostgreSQL reads back what was escaped");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "client_encoding|UTF8|true",
            "CLIENT_ENCODING|UTF8|true",
            "options|-c client_encoding=LATIN1|true",
            "options|--client-encoding=LATIN1|true",
            "options|-c search_path=app|false",
            "application_name|svc|false"
    })
    void clientChoseEncodingSeesEveryWayAClientCanAskForOne(String name, String value, boolean expected) {
        assertEquals(expected, PostgresProtocolHandler.clientChoseEncoding(Map.of("user", "approle", name, value)));
    }

    @Test
    void roleDefaultsQueryReadsTheRoleWideDefaultsBeforeTheDatabaseSpecificOnes() {
        String sql = PostgresProtocolHandler.roleDefaultsQuery("o'brien");
        assertEquals(true, sql.contains("r.rolname = E'o''brien'"), sql);
        assertEquals(true, sql.endsWith("ORDER BY s.setdatabase = 0 DESC, c.n"), sql);
    }

    @Test
    void settingsFromDataRowsReadsNameValueRowsAndSkipsEverythingElse() throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(buffer);
        writeDataRow(out, "search_path", "app, public");
        writeCommandComplete(out, "SELECT 1");
        writeDataRow(out, "work_mem", "");
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(buffer.toByteArray()));
        List<byte[]> messages = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            int type = in.readByte();
            int length = in.readInt();
            ByteArrayOutputStream message = new ByteArrayOutputStream();
            DataOutputStream messageOut = new DataOutputStream(message);
            messageOut.writeByte(type);
            messageOut.writeInt(length);
            messageOut.write(in.readNBytes(length - 4));
            messages.add(message.toByteArray());
        }

        assertEquals(List.of(
                        new PostgresProtocolHandler.SessionSetting("search_path", "app, public"),
                        new PostgresProtocolHandler.SessionSetting("work_mem", "")),
                PostgresProtocolHandler.settingsFromDataRows(messages));
    }

    @Test
    void sessionSettingsApplyOptionsFirstThenTheOtherParametersInOrder() throws Exception {
        Map<String, String> startup = new LinkedHashMap<>();
        startup.put("user", "approle");
        startup.put("application_name", "svc");
        startup.put("database", "postgres");
        startup.put("_pq_.test_extension", "on");
        startup.put("DateStyle", "ISO");
        startup.put("replication", "off");
        startup.put("options", "-c search_path=app");

        assertEquals(List.of(
                        new PostgresProtocolHandler.SessionSetting("search_path", "app"),
                        new PostgresProtocolHandler.SessionSetting("application_name", "svc"),
                        new PostgresProtocolHandler.SessionSetting("DateStyle", "ISO")),
                PostgresProtocolHandler.sessionSettings(startup));
    }

    @ParameterizedTest
    @ValueSource(strings = {"f", "OFF", "0", "database", "true", "on", "maybe"})
    void sessionSettingsLeaveReplicationToTheBackendStartup(String value) throws Exception {
        assertEquals(List.of(), PostgresProtocolHandler.sessionSettings(
                Map.of("user", "approle", "replication", value)));
    }

    @ParameterizedTest
    @CsvSource({"database,true", "true,true", "t,true", "on,true", "1,true",
            "false,false", "off,false", "0,false", "DATABASE,false", "o,false", "maybe,false"})
    void requestsReplicationReadsTheValuesPostgresStartsAWalSenderFor(String value, boolean expected) {
        assertEquals(expected, PostgresProtocolHandler.requestsReplication(Map.of("replication", value)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "BASE_BACKUP",
            "BASE_BACKUP (LABEL 'x', CHECKPOINT 'fast')",
            " \t\r\n\fBASE_BACKUP LABEL 'x'",
            "base_backup",
            "START_REPLICATION 0/0",
            "START_REPLICATION PHYSICAL 0/0 TIMELINE 1",
            "START_REPLICATION SLOT s 0/0",
            "START_REPLICATION SLOT s PHYSICAL 0/0",
            "START_REPLICATION SLOT \"LOGICAL\" 0/0",
            "START_REPLICATION SLOT s /* LOGICAL */ 0/0",
            "START_REPLICATION SLOT LOGICAL 0/0",
            "CREATE_REPLICATION_SLOT s PHYSICAL",
            "CREATE_REPLICATION_SLOT s TEMPORARY PHYSICAL RESERVE_WAL",
            "CREATE_REPLICATION_SLOT \"LOGICAL\" PHYSICAL",
            "CREATE_REPLICATION_SLOT s TEMPORARY \"LOGICAL\" x",
            "CREATE_REPLICATION_SLOT s (LOGICAL) PHYSICAL",
            "CREATE_REPLICATION_SLOT",
            "READ_REPLICATION_SLOT s",
            "TIMELINE_HISTORY 1",
            "UPLOAD_MANIFEST"})
    void physicalReplicationCommandsAreNotPermittedOnLogicalReplication(String command) {
        assertFalse(PostgresProtocolHandler.permittedOnLogicalReplication(command));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "IDENTIFY_SYSTEM",
            "IDENTIFY_SYSTEM;",
            "SHOW wal_level",
            "CREATE_REPLICATION_SLOT s LOGICAL pgoutput",
            "CREATE_REPLICATION_SLOT \"s\" TEMPORARY LOGICAL pgoutput (SNAPSHOT 'nothing')",
            "\n  CREATE_REPLICATION_SLOT logical LOGICAL test_decoding EXPORT_SNAPSHOT",
            "DROP_REPLICATION_SLOT s WAIT",
            "ALTER_REPLICATION_SLOT s (FAILOVER true)",
            "START_REPLICATION SLOT s LOGICAL 0/0",
            "START_REPLICATION SLOT \"s\" LOGICAL 16/B374D848 (\"proto_version\" '1', \"publication_names\" 'pub')",
            "SELECT 1",
            "BEGIN; SELECT pg_catalog.pg_current_wal_lsn()",
            "",
            "/* c */ BASE_BACKUP",
            "SELECT 1; BASE_BACKUP"})
    void logicalReplicationCommandsAndSqlArePermittedOnLogicalReplication(String command) {
        assertTrue(PostgresProtocolHandler.permittedOnLogicalReplication(command));
    }

    @Test
    void handoverStartupParametersCarryTheClientsReplicationChoice() {
        assertEquals(Map.of("client_encoding", "UTF8"),
                PostgresProtocolHandler.handoverStartupParameters(Map.of("application_name", "svc"), Map.of()));
        assertEquals(List.of("options", "client_encoding", "replication"), List.copyOf(
                PostgresProtocolHandler.handoverStartupParameters(
                        Map.of("replication", "database"), Map.of("options", "-c work_mem=8MB")).keySet()));
    }

    @ParameterizedTest
    @CsvSource({"t,true", "TRUE,true", "y,true", "yes,true", "on,true", "1,true",
            "f,false", "fal,false", "n,false", "of,false", "off,false", "0,false"})
    void parseBoolReadsWhatPostgresReads(String value, boolean expected) {
        assertEquals(Boolean.valueOf(expected), PostgresProtocolHandler.parseBool(value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "o", "truex", "10", "nope"})
    void parseBoolRefusesWhatPostgresRefuses(String value) {
        assertNull(PostgresProtocolHandler.parseBool(value));
    }

    @Test
    void sessionAuthorizationNamingAnotherRoleIsRefusedWhateverItsSpelling() throws Exception {
        for (Map<String, String> startup : List.of(
                Map.of("options", "-c session_authorization=dbadmin"),
                Map.of("options", "--session-authorization=dbadmin"),
                Map.of("Session_Authorization", "dbadmin"))) {
            List<PostgresProtocolHandler.SessionSetting> settings = PostgresProtocolHandler.sessionSettings(startup);
            PostgresProtocolHandler.StartupParameterException e = assertThrows(
                    PostgresProtocolHandler.StartupParameterException.class,
                    () -> PostgresProtocolHandler.refuseSessionAuthorizationChange(settings, "approle"),
                    startup.toString());
            assertEquals("42501", e.sqlState());
            assertEquals("permission denied to set session authorization", e.getMessage());
        }
    }

    @Test
    void sessionAuthorizationNamingTheTokenRoleIsAllowed() throws Exception {
        PostgresProtocolHandler.refuseSessionAuthorizationChange(
                PostgresProtocolHandler.sessionSettings(Map.of("options", "-c session_authorization=approle")),
                "approle");
    }

    @Test
    void parseOptionsReadsEverySwitchFormPostgresAccepts() throws Exception {
        assertEquals(List.of(
                        new PostgresProtocolHandler.SessionSetting("search_path", "app, public"),
                        new PostgresProtocolHandler.SessionSetting("work_mem", "64MB"),
                        new PostgresProtocolHandler.SessionSetting("statement_timeout", "5s"),
                        new PostgresProtocolHandler.SessionSetting("application_name", "a\\b")),
                PostgresProtocolHandler.parseOptions(
                        "  -c search_path=app,\\ public -cwork_mem=64MB\t--statement-timeout=5s -c application_name=a\\\\b "));
    }

    @Test
    void parseOptionsSplitsOnlyOnAsciiWhitespaceAndDropsATrailingBackslash() throws Exception {
        assertEquals(List.of(
                        new PostgresProtocolHandler.SessionSetting("application_name", "a\u00A0b"),
                        new PostgresProtocolHandler.SessionSetting("search_path", "app")),
                PostgresProtocolHandler.parseOptions("-c application_name=a\u00A0b\u000B-c search_path=app\\"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "-B 128|invalid command-line argument for server process: -B",
            "-c|invalid command-line argument for server process: -c",
            "-c work_mem|-c work_mem requires a value",
            "--work_mem|--work_mem requires a value"
    })
    void parseOptionsRefusesWhatPostgresRefuses(String options, String message) {
        PostgresProtocolHandler.StartupParameterException e = assertThrows(
                PostgresProtocolHandler.StartupParameterException.class,
                () -> PostgresProtocolHandler.parseOptions(options));
        assertEquals("42601", e.sqlState());
        assertEquals(message, e.getMessage());
    }

    @Test
    void setConfigStatementQuotesNamesAndValuesAsEscapeStrings() {
        assertEquals("SELECT pg_catalog.set_config(E'application_name', E'it''s a \\\\ path', false)",
                PostgresProtocolHandler.setConfigStatement(List.of(
                        new PostgresProtocolHandler.SessionSetting("application_name", "it's a \\ path"))));
    }

    @Test
    void iamSessionIsRejectedWhenTheTokenRoleDoesNotExist() throws Exception {
        AtomicReference<Map<String, String>> backendStartup = new AtomicReference<>();
        AtomicReference<String> backendQuery = new AtomicReference<>();

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendRoleSwitch(backendServer, backendStartup, backendQuery, "nosuchrole", false);
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeStartup(clientOut, "nosuchrole", "postgres");
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("nosuchrole"));

                Map<Character, String> error = readErrorResponse(clientIn);
                assertEquals("FATAL", error.get('S'));
                assertEquals("28P01", error.get('C'));
                assertEquals("password authentication failed for user \"nosuchrole\"", error.get('M'));

                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");

            }

            assertEquals(PostgresProtocolHandler.databaseRoleQuery("nosuchrole", true, false), backendQuery.get());
        }
    }

    @Test
    void iamSessionIsRejectedWhenTheTokenWasGeneratedForAnotherHost() throws Exception {
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(input);
        writeStartup(out, "app_user", "postgres");
        writePassword(out, SigV4TokenTestHelper.createRdsToken("other.example.local", 7001, "app_user",
                "AKIATEST", "secret", Instant.now(), 900));
        MemorySocket client = new MemorySocket(input.toByteArray());

        assertNull(PostgresProtocolHandler.authenticate(
                client, NEVER_CONNECT,
                "dbadmin", "adminpass", "postgres",
                true, testSigV4Validator(), testBinding(), testTlsCertificates(),
                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000));

        DataInputStream clientIn = new DataInputStream(
                new ByteArrayInputStream(client.getOutputStream().toByteArray()));
        readCleartextPasswordChallenge(clientIn);
        Map<Character, String> error = readErrorResponse(clientIn);
        assertEquals("FATAL", error.get('S'));
        assertEquals("28P01", error.get('C'));
        assertEquals("password authentication failed for user \"app_user\"", error.get('M'));
    }

    @Test
    void iamSessionForTheMasterUserKeepsTheMasterSession() throws Exception {
        AtomicReference<String> backendDatabase = new AtomicReference<>();

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendMasterSession(backendServer, (in, out) ->
                        answerRoleAdmission(in, out, "dbadmin", true, false));
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeStartup(clientOut, "dbadmin", "postgres");
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("dbadmin"));
                // The backend answers only admission, so reaching ReadyForQuery proves
                // no SET SESSION AUTHORIZATION was issued for the master user.
                readAuthenticationOk(clientIn);
                readReadyForQuery(clientIn);

                ourClient.close();
                authThread.awaitAuthentication();
                proxyClient.close();
                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");

            }
        }
    }

    @Test
    void iamSessionIsTerminatedWhenPostgresReportsAnotherSessionRole() throws Exception {
        AtomicReference<String> backendQuery = new AtomicReference<>();

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendRoleSwitch(backendServer, new AtomicReference<>(), backendQuery,
                        "approle", true, (in, out) -> {
                            answerRoleAdmission(in, out, "approle", true, true);
                            readSimpleQuery(in);
                            // What PostgreSQL reports after RESET SESSION AUTHORIZATION and
                            // friends hand the session back to the connection's master role.
                            writeParameterStatus(out, "session_authorization", "masteruser");
                            assertEquals(-1, in.read(), "the role change must close the backend session");
                        });
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeStartup(clientOut, "approle", "postgres");
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("approle"));
                readAuthenticationOk(clientIn);
                readParametersUntilReadyForQuery(clientIn);

                writeSimpleQuery(clientOut, "RESET SESSION AUTHORIZATION");

                Map<Character, String> error = readErrorResponse(clientIn);
                assertEquals("FATAL", error.get('S'));
                assertEquals("42501", error.get('C'));
                assertEquals("permission denied to set session authorization", error.get('M'));
                assertEquals(-1, clientIn.read(), "session must be closed, not handed back as master");

                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");
            }
        }
    }

    @Test
    void iamSessionKeepsRelayingWhenTheReportedRoleIsUnchanged() throws Exception {
        byte[] wideRow = new byte[40_000];
        Arrays.fill(wideRow, (byte) 'x');

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendRoleSwitch(backendServer, new AtomicReference<>(),
                        new AtomicReference<>(), "approle", true, (in, out) -> {
                            answerRoleAdmission(in, out, "approle", true, true);
                            readSimpleQuery(in);
                            writeParameterStatus(out, "session_authorization", "approle");
                            writeMessage(out, 'D', wideRow);
                            writeCommandComplete(out, "SELECT 1");
                            writeReadyForQuery(out);
                        });
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeStartup(clientOut, "approle", "postgres");
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("approle"));
                readAuthenticationOk(clientIn);
                readParametersUntilReadyForQuery(clientIn);

                writeSimpleQuery(clientOut, "SET SESSION AUTHORIZATION approle");

                assertEquals('S', clientIn.readByte());
                clientIn.readNBytes(clientIn.readInt() - 4);
                assertEquals('D', clientIn.readByte());
                // A message larger than the relay buffer must arrive whole.
                assertEquals(wideRow.length, clientIn.readInt() - 4);
                assertEquals(wideRow.length, clientIn.readNBytes(wideRow.length).length);
                assertEquals('C', clientIn.readByte());
                clientIn.readNBytes(clientIn.readInt() - 4);
                readReadyForQuery(clientIn);

                ourClient.close();
                authThread.awaitAuthentication();
                proxyClient.close();
                authThread.await();
                backendTask.await();
            }
        }
    }

    @Test
    void iamSessionIsTerminatedWhenAnotherSessionRoleFollowsABurstOfRows() throws Exception {
        int rows = 2_000;

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendRoleSwitch(backendServer, new AtomicReference<>(),
                        new AtomicReference<>(), "approle", true, (in, out) -> {
                            answerRoleAdmission(in, out, "approle", true, true);
                            readSimpleQuery(in);
                            // One write, so the rows and the role switch reach the relay
                            // together and are parsed out of its buffer, not off the socket.
                            ByteArrayOutputStream burst = new ByteArrayOutputStream();
                            DataOutputStream burstOut = new DataOutputStream(burst);
                            for (int i = 0; i < rows; i++) {
                                writeDataRow(burstOut, Integer.toString(i));
                            }
                            writeCommandComplete(burstOut, "SELECT " + rows);
                            writeParameterStatus(burstOut, "session_authorization", "masteruser");
                            writeParameterStatus(burstOut, "is_superuser", "on");
                            writeCommandComplete(burstOut, "RESET");
                            writeReadyForQuery(burstOut);
                            burst.writeTo(out);
                            out.flush();
                        });
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeStartup(clientOut, "approle", "postgres");
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, rdsToken("approle"));
                readAuthenticationOk(clientIn);
                readParametersUntilReadyForQuery(clientIn);

                writeSimpleQuery(clientOut, "SELECT g FROM generate_series(0, 1999) g; RESET SESSION AUTHORIZATION");

                for (int i = 0; i < rows; i++) {
                    assertEquals('D', clientIn.readByte(), "row " + i + " must arrive whole and in order");
                    byte[] row = clientIn.readNBytes(clientIn.readInt() - 4);
                    String value = Integer.toString(i);
                    assertEquals(value, new String(row, row.length - value.length(), value.length(),
                            StandardCharsets.UTF_8));
                }
                assertEquals('C', clientIn.readByte());
                clientIn.readNBytes(clientIn.readInt() - 4);
                Map<Character, String> error = readErrorResponse(clientIn);
                assertEquals("FATAL", error.get('S'));
                assertEquals("42501", error.get('C'));
                assertEquals("permission denied to set session authorization", error.get('M'));
                assertEquals(-1, clientIn.read(), "session must be closed, not handed back as master");

                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");
            }
        }
    }

    @Test
    void nonIamSessionRelaysSessionAuthorizationChanges() throws Exception {
        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendMasterSession(backendServer, (in, out) -> {
                    answerRoleAdmission(in, out, "dbadmin", false, false);
                    readSimpleQuery(in);
                    writeParameterStatus(out, "session_authorization", "approle");
                    writeCommandComplete(out, "SET");
                    writeReadyForQuery(out);
                });
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeStartup(clientOut, "dbadmin", "postgres");
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, "adminpass");
                readAuthenticationOk(clientIn);
                readReadyForQuery(clientIn);

                // The master session is the backend's own identity, so switching roles is its
                // business. The guard applies only to IAM sessions.
                writeSimpleQuery(clientOut, "SET SESSION AUTHORIZATION approle");
                Map<String, String> params = readParametersUntilReadyForQuery(clientIn);
                assertEquals("approle", params.get("session_authorization"));

                ourClient.close();
                authThread.awaitAuthentication();
                proxyClient.close();
                authThread.await();
                backendTask.await();
            }
        }
    }

    @Test
    void quotesRoleNamesContainingDoubleQuotes() {
        assertEquals("\"app\"\"role\"", PostgresProtocolHandler.quoteIdentifier("app\"role"));
    }

    @Test
    void backendThatAcceptsButNeverAnswersFailsWithinTheHandshakeTimeout() throws Exception {
        try (ServerSocket silentBackend = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            PostgresProtocolHandler.BackendConnector connector =
                    () -> connectTestSocket("localhost", silentBackend.getLocalPort());

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                proxyClient = acceptTestSocket(clientServer);

                AtomicReference<IOException> authFailure = new AtomicReference<>();
                ProxyTestTask<Void> authThread = ProxyTestTask.start(() -> {
                    try {
                        PostgresProtocolHandler.authenticate(
                                proxyClient, connector,
                                "dbadmin", "adminpass", "postgres",
                                false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 200);
                    } catch (IOException e) {
                        authFailure.set(e);
                    }
                    return null;
                });

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeStartup(clientOut, "dbadmin", "postgres");
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, "adminpass");

                // The silent backend accepts the TCP connection but never answers; the backend-side
                // handshake read deadline must fire well within the 5s join instead of hanging.
                authThread.await();
                assertEquals(false, authThread.thread().isAlive(), "authThread did not terminate");
                assertNotNull(authFailure.get(),
                        "expected authenticate to fail once the backend stayed silent");

                ourClient.close();
                proxyClient.close();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"true,replaced", "true,revoked", "true,missing", "true,malformed", "true,error",
            "false,replaced", "false,revoked", "false,missing", "false,malformed", "false,error"})
    void finalRoleAdmissionRefusesChangedOrUnverifiableSessionIdentity(boolean databaseIam, String fault) throws Exception {
        assertAdmissionRefused(true, databaseIam, "approle", (in, out) -> {
            assertEquals(PostgresProtocolHandler.databaseRoleQuery("approle", true, false, databaseIam), readSimpleQuery(in));
            writeDataRow(out, "100", "t");
            writeCommandComplete(out, "SELECT 1");
            writeReadyForQuery(out);
            assertEquals(true, readSimpleQuery(in).contains("pg_db_role_setting"));
            writeCommandComplete(out, "SELECT 0");
            writeReadyForQuery(out);
            assertEquals("SET SESSION AUTHORIZATION \"approle\"", readSimpleQuery(in));
            writeParameterStatus(out, "session_authorization", "approle");
            writeCommandComplete(out, "SET");
            writeReadyForQuery(out);
            assertEquals(PostgresProtocolHandler.databaseRoleQuery("approle", true, true, databaseIam), readSimpleQuery(in));
            switch (fault) {
                case "replaced" -> writeDataRow(out, "101", "t");
                case "revoked" -> writeDataRow(out, "100", "f");
                case "malformed" -> writeDataRow(out, "not-an-oid", "t");
                case "error" -> writeErrorResponse(out, "ERROR", "XX000", "catalog unavailable");
                case "missing" -> { /* A role no longer present has no row. */ }
                default -> throw new AssertionError(fault);
            }
            if (!fault.equals("error")) {
                writeCommandComplete(out, fault.equals("missing") ? "SELECT 0" : "SELECT 1");
            }
            writeReadyForQuery(out);
            assertEquals(-1, in.read(), "refusal must close the backend before any further query");
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void initialRoleRefusalPrecedesDefaultsAndHandover(boolean iam) throws Exception {
        assertAdmissionRefused(iam, (in, out) -> {
            assertEquals(PostgresProtocolHandler.databaseRoleQuery("approle", iam, false), readSimpleQuery(in));
            writeDataRow(out, "100", "f");
            writeCommandComplete(out, "SELECT 1");
            writeReadyForQuery(out);
            assertEquals(-1, in.read(), "no default, handover or startup query may follow initial refusal");
        });
    }

    @ParameterizedTest
    @CsvSource({"false,true,pam,28000", "true,true,pam,28P01", "false,false,pam,28P01",
            "false,true,f,28P01", "false,true,unexpected,28P01"})
    void pamRefusalIsConfinedToNativePasswordMembership(boolean iam, boolean databaseIam,
                                                        String admission, String code) throws Exception {
        runAdmissionRefused(iam, databaseIam, "approle", (in, out) -> {
            assertEquals(PostgresProtocolHandler.databaseRoleQuery("approle", iam, false, databaseIam), readSimpleQuery(in));
            writeDataRow(out, "100", admission);
            writeCommandComplete(out, "SELECT 1");
            writeReadyForQuery(out);
            assertEquals(-1, in.read(), "no defaults or handover may follow refusal");
        }, code);
    }

    @Test
    void roleRefusalLogsSanitizedIdentityWithoutBackendSecrets() throws Exception {
        String user = "app\nrole\r";
        List<LogRecord> records = LogCapture.capture(PostgresProtocolHandler.class, () ->
                assertDoesNotThrow(() -> runAdmissionRefused(true, false, user, (in, out) -> {
                    assertEquals(PostgresProtocolHandler.databaseRoleQuery(user, true, false, false), readSimpleQuery(in));
                    writeErrorResponse(out, "ERROR", "XX000", "SECRET_SQL X-Amz-Credential=SECRET_TOKEN");
                    writeReadyForQuery(out);
                    assertEquals(-1, in.read());
                })));
        List<String> logs = records.stream().map(LogCapture::formatted).toList();
        assertTrue(logs.stream().anyMatch(line -> line.contains("user approle: catalog query returned an error")));
        assertFalse(logs.stream().anyMatch(line -> line.contains("SECRET_") || line.contains("X-Amz-")
                || line.contains("\n") || line.contains("\r")));
    }

    private void assertAdmissionRefused(boolean iam, BackendScript script) throws Exception {
        assertAdmissionRefused(iam, true, "approle", script);
    }

    private void assertAdmissionRefused(boolean iam, boolean databaseIam, String user, BackendScript script) {
        List<LogRecord> records = LogCapture.capture(PostgresProtocolHandler.class, () ->
                assertDoesNotThrow(() -> runAdmissionRefused(iam, databaseIam, user, script)));
        assertTrue(records.stream().anyMatch(record -> record.getMessage().contains("PostgreSQL role admission refused")));
    }

    private void runAdmissionRefused(boolean iam, boolean databaseIam, String user, BackendScript script) throws Exception {
        runAdmissionRefused(iam, databaseIam, user, script, "28P01");
    }

    private void runAdmissionRefused(boolean iam, boolean databaseIam, String user, BackendScript script,
                                     String code) throws Exception {

        AtomicReference<Throwable> authFailure = new AtomicReference<>();
        AtomicReference<PostgresProtocolHandler.AuthenticatedSession> result = new AtomicReference<>();
        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendMasterSession(backendServer, script);
                return null;
            });
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort());
                 Socket proxyClient = acceptTestSocket(clientServer);
                 Socket backend = connectTestSocket("localhost", backendServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                ProxyTestTask<Void> authThread = ProxyTestTask.start(() -> {
                    try {
                        result.set(PostgresProtocolHandler.authenticate(proxyClient, () -> backend,
                                "dbadmin", "adminpass", "postgres", true, testSigV4Validator(),
                                testBinding(), testTlsCertificates(),
                                (loginUser, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5_000, true, databaseIam));
                    } catch (Throwable failure) {
                        authFailure.set(failure);
                    }
                    return null;
                });
                DataOutputStream out = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream in = new DataInputStream(ourClient.getInputStream());
                writeStartup(out, user, "postgres");
                readCleartextPasswordChallenge(in);
                writePassword(out, iam ? rdsToken(user) : "adminpass");
                Map<Character, String> refusal = readErrorResponse(in);
                assertEquals("FATAL", refusal.get('S'));
                assertEquals(code, refusal.get('C'));
                assertEquals((code.equals("28000") ? "PAM" : "password")
                        + " authentication failed for user \"" + user + "\"", refusal.get('M'));
                assertEquals(-1, in.read(), "neither AuthenticationOK nor ReadyForQuery may follow refusal");
                authThread.await();
                backendTask.await();
                assertFalse(authThread.thread().isAlive());

                assertNull(authFailure.get());

                assertNull(result.get());
                assertTrue(proxyClient.isClosed());
                assertTrue(backend.isClosed());
            }
        }
    }

    private ProxyTestAuthentication startIamAuth(Socket proxyClient, Socket backend) {
        return startIamAuth(proxyClient, backend, true, true);
    }

    private ProxyTestAuthentication startIamAuth(Socket proxyClient,
                                                 PostgresProtocolHandler.BackendConnector connector) {
        return ProxyTestAuthentication.start(() -> PostgresProtocolHandler.authenticate(
                proxyClient, connector,
                "dbadmin", "adminpass", "postgres",
                true, testSigV4Validator(), testBinding(), testTlsCertificates(),
                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000, true));
    }

    private ProxyTestAuthentication startIamAuth(Socket proxyClient, Socket backend,
                                                 boolean iamEnabled, boolean forwardStartupParameters) {
        return ProxyTestAuthentication.start(() -> PostgresProtocolHandler.authenticate(
                proxyClient, () -> backend,
                "dbadmin", "adminpass", "postgres",
                iamEnabled, testSigV4Validator(), testBinding(), testTlsCertificates(),
                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000,
                forwardStartupParameters));
    }

    /**
     * Logs the master in through the proxy with {@code clientStartup} and returns the
     * StartupMessage parameters the backend received, in the order it received them.
     */
    private Map<String, String> backendStartupFor(Map<String, String> clientStartup,
                                                  boolean forwardStartupParameters) throws Exception {
        AtomicReference<Map<String, String>> backendStartup = new AtomicReference<>();

        try (ServerSocket backendServer = loopbackServerSocket();
             ServerSocket clientServer = loopbackServerSocket()) {

            int backendPort = backendServer.getLocalPort();
            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                mockBackendStartup(backendServer, new AtomicReference<>(), backendStartup, false);
                return null;
            });

            Socket proxyClient;
            try (Socket ourClient = connectTestSocket("localhost", clientServer.getLocalPort())) {
                ourClient.setSoTimeout(5_000);
                proxyClient = acceptTestSocket(clientServer);
                Socket backend = connectTestSocket("localhost", backendPort);

                ProxyTestAuthentication authThread = startIamAuth(proxyClient, backend, false, forwardStartupParameters);

                DataOutputStream clientOut = new DataOutputStream(ourClient.getOutputStream());
                DataInputStream clientIn = new DataInputStream(ourClient.getInputStream());

                writeStartup(clientOut, clientStartup);
                readCleartextPasswordChallenge(clientIn);
                writePassword(clientOut, "adminpass");
                readAuthenticationOk(clientIn);
                readReadyForQuery(clientIn);

                ourClient.close();
                authThread.awaitAuthentication();
                proxyClient.close();
                authThread.await();
                backendTask.await();
                assertEquals(false, authThread.isAlive(), "authThread did not terminate");

            }
        }
        return backendStartup.get();
    }

    private static String rdsToken(String dbUser) throws Exception {
        return SigV4TokenTestHelper.createRdsToken("localhost", 7001, dbUser,
                "AKIATEST", "secret", Instant.now(), 900);
    }

    /**
     * Mock backend that completes startup as master and then answers one simple query: either
     * reporting the handover to {@code role}, or replying with the ErrorResponse PostgreSQL sends
     * for a role the database does not have.
     */
    private static void mockBackendRoleSwitch(ServerSocket server,
                                              AtomicReference<Map<String, String>> backendStartup,
                                              AtomicReference<String> backendQuery,
                                              String role, boolean roleExists) throws IOException {
        mockBackendRoleSwitch(server, backendStartup, backendQuery, role, roleExists, null);
    }

    private static void mockBackendRoleSwitch(ServerSocket server,
                                              AtomicReference<Map<String, String>> backendStartup,
                                              AtomicReference<String> backendQuery,
                                              String role, boolean roleExists,
                                              BackendScript afterHandover) throws IOException {
        mockBackendRoleSwitch(server, backendStartup, backendQuery, role, roleExists, afterHandover, true);
    }

    private static void mockBackendRoleSwitch(ServerSocket server,
                                              AtomicReference<Map<String, String>> backendStartup,
                                              AtomicReference<String> backendQuery,
                                              String role, boolean roleExists,
                                              BackendScript afterHandover, boolean initialAdmission) throws IOException {
        try (Socket socket = acceptTestSocket(server)) {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());

            int length = in.readInt();
            assertEquals(STARTUP_PROTOCOL_VERSION, in.readInt());
            byte[] payload = in.readNBytes(length - 8);
            backendStartup.set(PostgresWire.startupParameters(payload));

            out.writeByte('R');
            out.writeInt(8);
            out.writeInt(3);
            out.flush();

            assertEquals('p', in.readByte());
            in.readNBytes(in.readInt() - 4);

            out.writeByte('R');
            out.writeInt(8);
            out.writeInt(0);
            writeParameterStatus(out, "session_authorization", "dbadmin");
            writeParameterStatus(out, "is_superuser", "on");
            writeBackendKeyData(out);
            writeReadyForQuery(out);

            if (initialAdmission) {
                String admission = readSimpleQuery(in);
                assertEquals(PostgresProtocolHandler.databaseRoleQuery(role, true, false), admission);
                if (!roleExists) {
                    backendQuery.set(admission);
                    writeCommandComplete(out, "SELECT 0");
                    writeReadyForQuery(out);
                    return;
                }
                writeDataRow(out, "100", "t");
                writeCommandComplete(out, "SELECT 1");
                writeReadyForQuery(out);
            }
            String query = readSimpleQuery(in);
            if (query.contains("pg_db_role_setting")) {
                // A role with no defaults: the proxy carries on with this session.
                writeCommandComplete(out, "SELECT 0");
                writeReadyForQuery(out);
                query = readSimpleQuery(in);
            }
            backendQuery.set(query);

            if (!roleExists) {
                writeErrorResponse(out, "ERROR", "42704", "role \"" + role + "\" does not exist");
                writeReadyForQuery(out);
                return;
            }

            writeParameterStatus(out, "session_authorization", role);
            writeParameterStatus(out, "is_superuser", "off");
            writeCommandComplete(out, "SET");
            writeReadyForQuery(out);

            if (afterHandover != null) {
                afterHandover.run(in, out);
            } else {
                answerRoleAdmission(in, out, role, true, true);
            }
        }
    }

    /**
     * The master session the proxy reads the role's defaults on: answers the lookup with
     * {@code roleDefaults}, then each default the proxy tries, recording them in {@code tried},
     * until the proxy terminates the session. {@code no_such_parameter} is refused as PostgreSQL
     * refuses an unknown parameter; {@code broken_default} fails with an internal error.
     */
    private static void mockBackendRoleDefaultsLookup(ServerSocket server, List<String[]> roleDefaults,
                                                      List<String> tried) throws IOException {
        try (Socket socket = acceptTestSocket(server)) {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());

            int length = in.readInt();
            assertEquals(STARTUP_PROTOCOL_VERSION, in.readInt());
            in.readNBytes(length - 8);
            out.writeByte('R');
            out.writeInt(8);
            out.writeInt(3);
            out.flush();
            assertEquals('p', in.readByte());
            in.readNBytes(in.readInt() - 4);
            out.writeByte('R');
            out.writeInt(8);
            out.writeInt(0);
            writeParameterStatus(out, "session_authorization", "dbadmin");
            writeBackendKeyData(out);
            writeReadyForQuery(out);

            answerRoleAdmission(in, out, "approle", true, false);
            assertEquals(true, readSimpleQuery(in).contains("pg_db_role_setting"));
            for (String[] setting : roleDefaults) {
                writeDataRow(out, setting[0], setting[1]);
            }
            writeCommandComplete(out, "SELECT " + roleDefaults.size());
            writeReadyForQuery(out);

            while (true) {
                int type = in.read();
                if (type < 0 || type == 'X') {
                    return;
                }
                assertEquals('Q', type);
                byte[] body = in.readNBytes(in.readInt() - 4);
                String query = new String(body, 0, body.length - 1, StandardCharsets.UTF_8);
                tried.add(query);
                if (query.contains("no_such_parameter")) {
                    writeErrorResponse(out, "ERROR", "42704",
                            "unrecognized configuration parameter \"no_such_parameter\"");
                } else if (query.contains("broken_default")) {
                    writeErrorResponse(out, "ERROR", "XX000", "could not read block 0");
                } else {
                    writeCommandComplete(out, "SELECT 1");
                }
                writeReadyForQuery(out);
            }
        }
    }

    private static Map<String, String> readParametersAndNoticesUntilReadyForQuery(
            DataInputStream in, List<Map<Character, String>> notices) throws IOException {
        Map<String, String> params = new HashMap<>();
        while (true) {
            int type = in.readByte();
            byte[] payload = in.readNBytes(in.readInt() - 4);
            if (type == 'Z') {
                return params;
            }
            if (type == 'N') {
                Map<Character, String> fields = new HashMap<>();
                int i = 0;
                while (i < payload.length && payload[i] != 0) {
                    char field = (char) payload[i++];
                    int start = i;
                    while (payload[i] != 0) {
                        i++;
                    }
                    fields.put(field, new String(payload, start, i - start, StandardCharsets.UTF_8));
                    i++;
                }
                notices.add(fields);
            }
            if (type == 'S') {
                int nameEnd = 0;
                while (payload[nameEnd] != 0) {
                    nameEnd++;
                }
                int valueEnd = nameEnd + 1;
                while (payload[valueEnd] != 0) {
                    valueEnd++;
                }
                params.put(new String(payload, 0, nameEnd, StandardCharsets.UTF_8),
                        new String(payload, nameEnd + 1, valueEnd - nameEnd - 1, StandardCharsets.UTF_8));
            }
        }
    }

    /** Drives the backend side of a bridged session, once the client is past authentication. */
    @FunctionalInterface
    private interface BackendScript {
        void run(DataInputStream in, DataOutputStream out) throws IOException;
    }

    /** Backend that completes a plain master startup and then runs {@code script}. */
    private static void mockBackendMasterSession(ServerSocket server, BackendScript script)
            throws IOException {
        try (Socket socket = acceptTestSocket(server)) {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());

            int length = in.readInt();
            assertEquals(STARTUP_PROTOCOL_VERSION, in.readInt());
            in.readNBytes(length - 8);

            out.writeByte('R');
            out.writeInt(8);
            out.writeInt(3);
            out.flush();

            assertEquals('p', in.readByte());
            in.readNBytes(in.readInt() - 4);

            out.writeByte('R');
            out.writeInt(8);
            out.writeInt(0);
            writeReadyForQuery(out);

            script.run(in, out);
        }
    }

    private static void answerRoleAdmission(DataInputStream in, DataOutputStream out, String role,
                                            boolean iam, boolean sessionRole) throws IOException {
        assertEquals(PostgresProtocolHandler.databaseRoleQuery(role, iam, sessionRole), readSimpleQuery(in));
        writeDataRow(out, "100", "t");
        writeCommandComplete(out, "SELECT 1");
        writeReadyForQuery(out);
    }

    private static String readSimpleQuery(DataInputStream in) throws IOException {
        assertEquals('Q', in.readByte());
        byte[] query = in.readNBytes(in.readInt() - 4);
        return new String(query, 0, query.length - 1, StandardCharsets.UTF_8);
    }

    private static void writeMessage(DataOutputStream out, char type, byte[] payload)
            throws IOException {
        out.writeByte(type);
        out.writeInt(4 + payload.length);
        out.write(payload);
        out.flush();
    }

    private static void writeParameterStatus(DataOutputStream out, String name, String value)
            throws IOException {
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        byte[] valueBytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeByte('S');
        out.writeInt(4 + nameBytes.length + 1 + valueBytes.length + 1);
        out.write(nameBytes);
        out.writeByte(0);
        out.write(valueBytes);
        out.writeByte(0);
        out.flush();
    }

    private static void writeBackendKeyData(DataOutputStream out) throws IOException {
        out.writeByte('K');
        out.writeInt(12);
        out.writeInt(4242);
        out.writeInt(1234);
        out.flush();
    }

    private static void writeDataRow(DataOutputStream out, String... values) throws IOException {
        ByteArrayOutputStream row = new ByteArrayOutputStream();
        DataOutputStream rowOut = new DataOutputStream(row);
        rowOut.writeShort(values.length);
        for (String value : values) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            rowOut.writeInt(bytes.length);
            rowOut.write(bytes);
        }
        out.writeByte('D');
        out.writeInt(4 + row.size());
        row.writeTo(out);
        out.flush();
    }

    private static void writeCommandComplete(DataOutputStream out, String tag) throws IOException {
        byte[] tagBytes = tag.getBytes(StandardCharsets.UTF_8);
        out.writeByte('C');
        out.writeInt(4 + tagBytes.length + 1);
        out.write(tagBytes);
        out.writeByte(0);
        out.flush();
    }

    @Test
    void refusalFramesAreWrittenBeforeThePeerClosesAfterTheError() throws Exception {
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        OutputStream peer = new OutputStream() {
            private boolean closed;

            @Override
            public void write(int value) throws IOException {
                if (closed) {
                    throw new IOException("peer closed after the error response");
                }
                received.write(value);
            }

            @Override
            public void flush() {
                closed = true;
            }
        };
        DataOutputStream out = new DataOutputStream(peer);
        writeErrorAndReadyForQuery(out, "ERROR", "42501", "permission denied");

        DataInputStream in = new DataInputStream(new ByteArrayInputStream(received.toByteArray()));
        Map<Character, String> error = readErrorResponse(in);
        assertEquals("ERROR", error.get('S'));
        assertEquals("42501", error.get('C'));
        assertEquals("permission denied", error.get('M'));
        readReadyForQuery(in);
        assertEquals(-1, in.read());
        assertThrows(IOException.class, () -> out.writeByte('Z'));
    }

    private static void writeErrorAndReadyForQuery(DataOutputStream out, String severity,
                                                   String sqlState, String message) throws IOException {
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        DataOutputStream frames = new DataOutputStream(response);
        writeErrorResponse(frames, severity, sqlState, message);
        writeReadyForQuery(frames);
        response.writeTo(out);
        out.flush();
    }

    private static void writeReadyForQuery(DataOutputStream out) throws IOException {
        out.writeByte('Z');
        out.writeInt(5);
        out.writeByte('I');
        out.flush();
    }

    /** Collects ParameterStatus values the client is handed, stopping at ReadyForQuery. */
    private static Map<String, String> readParametersUntilReadyForQuery(DataInputStream in)
            throws IOException {
        Map<String, String> params = new HashMap<>();
        while (true) {
            int type = in.readByte();
            byte[] payload = in.readNBytes(in.readInt() - 4);
            if (type == 'Z') {
                return params;
            }
            if (type == 'S') {
                int nameEnd = 0;
                while (payload[nameEnd] != 0) {
                    nameEnd++;
                }
                int valueEnd = nameEnd + 1;
                while (payload[valueEnd] != 0) {
                    valueEnd++;
                }
                params.put(new String(payload, 0, nameEnd, StandardCharsets.UTF_8),
                        new String(payload, nameEnd + 1, valueEnd - nameEnd - 1, StandardCharsets.UTF_8));
            }
        }
    }

    private static Map<Character, String> readErrorResponse(DataInputStream in) throws IOException {
        assertEquals('E', in.readByte());
        byte[] payload = in.readNBytes(in.readInt() - 4);
        Map<Character, String> fields = new HashMap<>();
        int i = 0;
        while (i < payload.length && payload[i] != 0) {
            char fieldType = (char) payload[i];
            i++;
            int start = i;
            while (payload[i] != 0) {
                i++;
            }
            fields.put(fieldType, new String(payload, start, i - start, StandardCharsets.UTF_8));
            i++;
        }
        return fields;
    }

    private static Socket connectTestSocket(String host, int port) throws IOException {
        return withTcpNoDelay(new Socket(host, port));
    }

    private static Socket acceptTestSocket(ServerSocket server) throws IOException {
        return withTcpNoDelay(server.accept());
    }

    private static Socket withTcpNoDelay(Socket socket) throws IOException {
        try {
            socket.setTcpNoDelay(true);
            return socket;
        } catch (IOException failure) {
            try (socket) {
                throw failure;
            }
        }
    }

    /** The endpoint the test proxy publishes; {@link #rdsToken} signs tokens for exactly this endpoint. */
    private static RdsProxyBinding testBinding() {
        return new RdsProxyBinding("localhost", 7001, "us-east-1", "123456789012", "db-ABCDEFGHIJKL01234", true);
    }

    private static RdsSigV4Validator testSigV4Validator() {
        return new RdsSigV4Validator(IamServiceTestHelper.iamServiceWithAccessKey("AKIATEST", "secret"),
                mock(IamAuthTokenAuthorizer.class));
    }

    private RdsProxyTlsCertificates testTlsCertificates() {
        return new RdsProxyTlsCertificates(FlociCertificateAuthority.loadOrCreate(tempDir.resolve("tls")),
                new CertificateGenerator());
    }

    /**
     * Wraps {@code socket} in a client-side {@link SSLSocket} that trusts only {@code caCertFile}
     * and enforces standard HTTPS-style hostname verification against {@code advertisedHost} —
     * the same SAN-matching behavior libpq performs for {@code sslmode=verify-full}.
     */
    private static SSLSocket verifyingClientSocket(Socket socket, Path caCertFile, String advertisedHost)
            throws Exception {
        X509Certificate ca;
        try (InputStream in = Files.newInputStream(caCertFile)) {
            ca = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, null);
        trustStore.setCertificateEntry("rds-ca", ca);

        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);

        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);

        SSLSocket sslSocket = (SSLSocket) context.getSocketFactory()
                .createSocket(socket, advertisedHost, socket.getPort(), true);
        sslSocket.setUseClientMode(true);
        SSLParameters params = sslSocket.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        sslSocket.setSSLParameters(params);
        return sslSocket;
    }

    private static void mockBackendStartup(ServerSocket server, AtomicReference<String> backendDatabase,
                                           boolean failWithError) throws IOException {
        mockBackendStartup(server, backendDatabase, new AtomicReference<>(), failWithError);
    }

    private static void mockBackendStartup(ServerSocket server, AtomicReference<String> backendDatabase,
                                           AtomicReference<Map<String, String>> backendStartup,
                                           boolean failWithError) throws IOException {
        try (Socket socket = acceptTestSocket(server)) {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());

            int length = in.readInt();
            int proto = in.readInt();
            assertEquals(STARTUP_PROTOCOL_VERSION, proto);
            byte[] payload = in.readNBytes(length - 8);
            backendStartup.set(PostgresWire.startupParameters(payload));
            backendDatabase.set(backendStartup.get().get("database"));

            out.writeByte('R');
            out.writeInt(8);
            out.writeInt(3);
            out.flush();

            assertEquals('p', in.readByte());
            int pwLength = in.readInt();
            in.readNBytes(pwLength - 4);

            out.writeByte('R');
            out.writeInt(8);
            out.writeInt(0);
            out.flush();

            if (failWithError) {
                writeErrorResponse(out, "FATAL", "3D000", "database \"missing_db\" does not exist");
            } else {
                out.writeByte('Z');
                out.writeInt(5);
                out.writeByte('I');
                out.flush();
            }
        }
    }

    @FunctionalInterface
    private interface MockBackend {
        void serve(ServerSocket server) throws Exception;
    }

    /** Authenticates {@code client} with the proxy against {@code backend}, and fails on the backend's failure. */
    private PostgresProtocolHandler.AuthenticatedSession authenticateAgainst(MemorySocket client,
                                                                          MockBackend backend) throws Exception {
        try (ServerSocket server = loopbackServerSocket()) {

            ProxyTestTask<Void> backendTask = ProxyTestTask.start(() -> {
                backend.serve(server);
                return null;
            });
            PostgresProtocolHandler.AuthenticatedSession session = PostgresProtocolHandler.authenticate(
                    client, () -> connectTestSocket("localhost", server.getLocalPort()),
                    "dbadmin", "adminpass", "postgres",
                    false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                    (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, 5000);
            backendTask.await();

            return session;
        }
    }

    private static void writeAuthentication(DataOutputStream out, int code, byte[]... parts) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(PostgresWire.int32(code));
        for (byte[] part : parts) {
            body.write(part);
        }
        writeMessage(out, 'R', body.toByteArray());
    }

    private static byte[] readPasswordMessageBody(DataInputStream in) throws IOException {
        assertEquals('p', in.readByte());
        return in.readNBytes(in.readInt() - 4);
    }

    private static void readBackendStartup(DataInputStream in) throws IOException {
        int length = in.readInt();
        assertEquals(STARTUP_PROTOCOL_VERSION, in.readInt());
        in.readNBytes(length - 8);
    }

    /**
     * A backend that logs the proxy in with SCRAM-SHA-256: it checks the client's proof, then sends
     * its own signature, or, with {@code forgeSignature}, one that does not match and nothing after.
     */
    private static void mockScramBackend(ServerSocket server, String password, boolean forgeSignature)
            throws Exception {
        try (Socket socket = acceptTestSocket(server)) {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            readBackendStartup(in);
            writeAuthentication(out, 10, PostgresWire.cStringBytes("SCRAM-SHA-256"), new byte[] {0});

            byte[] initial = readPasswordMessageBody(in);
            PostgresWire.CString mechanism = PostgresWire.cString(initial, 0);
            assertEquals("SCRAM-SHA-256", mechanism.value());
            String clientFirst = new String(initial, mechanism.next() + 4, initial.length - mechanism.next() - 4,
                    StandardCharsets.UTF_8);
            String clientFirstBare = clientFirst.substring("n,,".length());
            String nonce = clientFirstBare.substring(clientFirstBare.indexOf("r=") + 2) + "backend";
            byte[] salt = "floci-test-salt!".getBytes(StandardCharsets.UTF_8);
            String serverFirst = "r=" + nonce + ",s=" + Base64.getEncoder().encodeToString(salt) + ",i=4096";
            writeAuthentication(out, 11, serverFirst.getBytes(StandardCharsets.UTF_8));

            String clientFinal = new String(readPasswordMessageBody(in), StandardCharsets.UTF_8);
            int proofAt = clientFinal.indexOf(",p=");
            byte[] proof = Base64.getDecoder().decode(clientFinal.substring(proofAt + 3));
            byte[] authMessage = (clientFirstBare + "," + serverFirst + "," + clientFinal.substring(0, proofAt))
                    .getBytes(StandardCharsets.UTF_8);
            byte[] salted = BackendAuthenticator.saltedPassword(password, salt, 4096);
            byte[] clientKey = BackendAuthenticator.hmac(salted, "Client Key".getBytes(StandardCharsets.UTF_8));
            byte[] clientSignature = BackendAuthenticator.hmac(
                    MessageDigest.getInstance("SHA-256").digest(clientKey), authMessage);
            for (int i = 0; i < clientKey.length; i++) {
                assertEquals(clientKey[i], (byte) (proof[i] ^ clientSignature[i]), "client proof");
            }
            byte[] serverSignature = forgeSignature ? new byte[32] : BackendAuthenticator.hmac(
                    BackendAuthenticator.hmac(salted, "Server Key".getBytes(StandardCharsets.UTF_8)), authMessage);
            writeAuthentication(out, 12,
                    ("v=" + Base64.getEncoder().encodeToString(serverSignature)).getBytes(StandardCharsets.UTF_8));
            if (forgeSignature) {
                // The proxy refuses the login here and closes the connection, so no AuthenticationOk is sent.
                in.readAllBytes();
                return;
            }
            writeAuthentication(out, 0);
            writeReadyForQuery(out);
        }
    }

    /** A backend that logs the proxy in with MD5, checking its answer. */
    private static void mockMd5Backend(ServerSocket server, String user, String password) throws Exception {
        try (Socket socket = acceptTestSocket(server)) {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            readBackendStartup(in);
            byte[] salt = {9, 8, 7, 6};
            writeAuthentication(out, 5, salt);

            String expected = BackendAuthenticator.md5Answer(user, password, salt);
            assertArrayEquals(PostgresWire.cStringBytes(expected), readPasswordMessageBody(in));
            writeAuthentication(out, 0);
            writeReadyForQuery(out);
        }
    }

    private static void mockBackendClosesDuringBridge(ServerSocket server) throws IOException {
        try (Socket socket = acceptTestSocket(server)) {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());

            int length = in.readInt();
            int proto = in.readInt();
            assertEquals(STARTUP_PROTOCOL_VERSION, proto);
            in.readNBytes(length - 8);

            out.writeByte('R');
            out.writeInt(8);
            out.writeInt(3);
            out.flush();

            assertEquals('p', in.readByte());
            int pwLength = in.readInt();
            in.readNBytes(pwLength - 4);

            out.writeByte('R');
            out.writeInt(8);
            out.writeInt(0);
            out.writeByte('Z');
            out.writeInt(5);
            out.writeByte('I');
            out.flush();

            assertEquals('Q', in.readByte());
            int queryLength = in.readInt();
            in.readNBytes(queryLength - 4);
        }
    }

    private static void writeStartup(DataOutputStream out, String user, String database) throws IOException {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("user", user);
        parameters.put("database", database);
        writeStartup(out, parameters);
    }

    private static void writeStartup(DataOutputStream out, Map<String, String> parameters) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
            body.write(parameter.getKey().getBytes(StandardCharsets.UTF_8));
            body.write(0);
            body.write(parameter.getValue().getBytes(StandardCharsets.UTF_8));
            body.write(0);
        }
        body.write(0);

        out.writeInt(4 + 4 + body.size());
        out.writeInt(STARTUP_PROTOCOL_VERSION);
        body.writeTo(out);
        out.flush();
    }

    private static ServerSocket loopbackServerSocket() throws IOException {
        return new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    }

    private static void writeSslRequest(DataOutputStream out) throws IOException {
        out.writeInt(8);
        out.writeInt(SSL_REQUEST_CODE);
        out.flush();
    }

    private static SSLSocket trustedClientSocket(Socket socket) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {}

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, null);
        SSLSocket sslSocket = (SSLSocket) context.getSocketFactory()
                .createSocket(socket, socket.getInetAddress().getHostAddress(), socket.getPort(), true);
        sslSocket.setUseClientMode(true);
        return sslSocket;
    }

    private static void writePassword(DataOutputStream out, String password) throws IOException {
        byte[] pw = password.getBytes(StandardCharsets.UTF_8);
        out.writeByte('p');
        out.writeInt(4 + pw.length + 1);
        out.write(pw);
        out.writeByte(0);
        out.flush();
    }

    private static void writeSimpleQuery(DataOutputStream out, String query) throws IOException {
        byte[] queryBytes = query.getBytes(StandardCharsets.UTF_8);
        out.writeByte('Q');
        out.writeInt(4 + queryBytes.length + 1);
        out.write(queryBytes);
        out.writeByte(0);
        out.flush();
    }

    private static void readCleartextPasswordChallenge(DataInputStream in) throws IOException {
        assertEquals('R', in.readByte());
        assertEquals(8, in.readInt());
        assertEquals(3, in.readInt());
    }

    private static void readAuthenticationOk(DataInputStream in) throws IOException {
        assertEquals('R', in.readByte());
        assertEquals(8, in.readInt());
        assertEquals(0, in.readInt());
    }

    private static void readReadyForQuery(DataInputStream in) throws IOException {
        assertEquals('Z', in.readByte());
        assertEquals(5, in.readInt());
        assertEquals('I', in.readByte());
    }

    private static byte[] startupAndPassword() throws IOException {
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(input);
        writeStartup(out, "dbadmin", "postgres");
        writePassword(out, "adminpass");
        return input.toByteArray();
    }

    private static void writeErrorResponse(DataOutputStream out, String severity, String sqlState,
                                           String message) throws IOException {
        ByteArrayOutputStream fields = new ByteArrayOutputStream();
        fields.write('S');
        fields.write(severity.getBytes(StandardCharsets.UTF_8));
        fields.write(0);
        fields.write('C');
        fields.write(sqlState.getBytes(StandardCharsets.UTF_8));
        fields.write(0);
        fields.write('M');
        fields.write(message.getBytes(StandardCharsets.UTF_8));
        fields.write(0);
        fields.write(0);

        byte[] payload = fields.toByteArray();
        out.writeByte('E');
        out.writeInt(4 + payload.length);
        out.write(payload);
        out.flush();
    }

    private static final String DATABASE_FUNCTIONS_SQL = "SELECT 'install the database functions'";

    @FunctionalInterface
    private interface BackendAnswers {
        void write(DataOutputStream out) throws IOException;
    }

    /** A backend that takes a cleartext password, reports the login ready, then sends {@code answers}. */
    private static MemorySocket loggedInBackend(BackendAnswers answers) throws IOException {
        ByteArrayOutputStream input = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(input);
        writeAuthentication(out, 3);
        writeAuthentication(out, 0);
        writeReadyForQuery(out);
        answers.write(out);
        return new MemorySocket(input.toByteArray());
    }

    private static PostgresProtocolHandler.BackendConnector backends(Socket... sockets) {
        List<Socket> connections = new ArrayList<>(Arrays.asList(sockets));
        return () -> {
            if (connections.isEmpty()) {
                throw new AssertionError("no further backend connection was expected");
            }
            return connections.removeFirst();
        };
    }

    private PostgresProtocolHandler.AuthenticatedSession authenticateWithDatabaseFunctions(
            MemorySocket client, PostgresProtocolHandler.BackendConnector backends, String databaseFunctionsSql,
            PostgresProtocolHandler.BackendLogin handoverLogin, int timeoutMillis) throws IOException {
        return PostgresProtocolHandler.authenticate(client, backends, "dbadmin", "adminpass", "postgres",
                false, testSigV4Validator(), testBinding(), testTlsCertificates(),
                (user, pass) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT, timeoutMillis, true, true,
                (user, database, parameters) -> { }, null, false, handoverLogin, databaseFunctionsSql);
    }

    private static void assertPreparationRefused(MemorySocket client) throws IOException {
        DataInputStream clientIn = new DataInputStream(
                new ByteArrayInputStream(client.getOutputStream().toByteArray()));
        readCleartextPasswordChallenge(clientIn);
        Map<Character, String> error = readErrorResponse(clientIn);
        assertEquals("FATAL", error.get('S'));
        assertEquals("42501", error.get('C'));
        assertEquals("could not prepare the database for the session", error.get('M'));
    }

    private static void assertLoggedIn(MemorySocket client) throws IOException {
        DataInputStream clientIn = new DataInputStream(
                new ByteArrayInputStream(client.getOutputStream().toByteArray()));
        readCleartextPasswordChallenge(clientIn);
        readAuthenticationOk(clientIn);
        readReadyForQuery(clientIn);
    }

    private static Map<String, String> frontendStartup(MemorySocket backend) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(backend.getOutputStream().toByteArray()));
        int length = in.readInt();
        assertEquals(STARTUP_PROTOCOL_VERSION, in.readInt());
        return PostgresWire.startupParameters(in.readNBytes(length - 8));
    }

    /** What the proxy sent the backend after its startup: {@code p:} and the password, a query, or {@code X}. */
    private static List<String> frontendMessages(MemorySocket backend) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(backend.getOutputStream().toByteArray()));
        in.readNBytes(in.readInt() - 4);
        List<String> messages = new ArrayList<>();
        int type;
        while ((type = in.read()) != -1) {
            byte[] body = in.readNBytes(in.readInt() - 4);
            String text = body.length == 0 ? "" : new String(body, 0, body.length - 1, StandardCharsets.UTF_8);
            messages.add(switch (type) {
                case 'p' -> "p:" + text;
                case 'Q' -> text;
                default -> String.valueOf((char) type);
            });
        }
        return messages;
    }

    private static final class MemorySocket extends Socket {
        private final ByteArrayInputStream input;
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();

        private MemorySocket(byte[] input) {
            this.input = new ByteArrayInputStream(input);
        }

        @Override
        public ByteArrayInputStream getInputStream() {
            return input;
        }

        @Override
        public ByteArrayOutputStream getOutputStream() {
            return output;
        }
    }

}
