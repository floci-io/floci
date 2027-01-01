package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.redshift.proxy.RedshiftInternalAuth;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RedshiftDataConnectionFactoryTest {

    @ParameterizedTest
    @ValueSource(strings = {"analytics", "analytics?user=other", "data + 100%/ café", " ", "db\ud83d\ude00"})
    void requestedDatabaseIsSentLiterallyAndPreservesBackendError(String database) throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                ExecutorService executor = Executors.newSingleThreadExecutor()) {
            listener.setSoTimeout(5000);
            Future<Map<String, String>> startup = executor.submit(() -> {
                try (Socket socket = listener.accept()) {
                    socket.setSoTimeout(5000);
                    PostgresWire.Startup packet = PostgresWire.readStartup(socket.getInputStream(), 10000, "startup");
                    while (packet.code() == PostgresWire.GSSENC_REQUEST || packet.code() == PostgresWire.SSL_REQUEST) {
                        socket.getOutputStream().write('N');
                        packet = PostgresWire.readStartup(socket.getInputStream(), 10000, "startup");
                    }
                    assertEquals(PostgresWire.PROTOCOL_3, packet.code());
                    Map<String, String> parameters = PostgresWire.startupParameters(packet.body());
                    PostgresWire.write(socket.getOutputStream(), 'E', PostgresWire.fields(Map.of(
                            'S', "FATAL", 'C', "3D000", 'M', "database does not exist")));
                    return parameters;
                }
            });
            RedshiftDataResourceResolver.DatabaseTarget target = new RedshiftDataResourceResolver.DatabaseTarget(
                    "arn:aws:redshift-serverless:us-east-1:000000000000:workgroup/wg-id",
                    listener.getInetAddress().getHostAddress(), listener.getLocalPort(),
                    database, "root", "Secret123");
            SQLException failure = assertThrows(SQLException.class,
                    () -> new RedshiftDataConnectionFactory().open(target));
            assertEquals("3D000", failure.getSQLState());
            Map<String, String> parameters = startup.get(5, TimeUnit.SECONDS);
            assertEquals(database, parameters.get("database"));
            assertEquals("root", parameters.get("user"));
            assertTrue(RedshiftInternalAuth.consumeDataApiToken(parameters.get("application_name")).isPresent());
        }
    }
}
