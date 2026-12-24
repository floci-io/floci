package io.floci.aws.services.dms.migration;

import io.floci.aws.services.rds.proxy.MySqlProtocolHandler;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.dms.migration.MySqlBinlogTestEvents.le;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class MySqlReplicationClientTest {

    private static final byte[] NONCE = "abcdefgh0123456789AB".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SWITCH_NONCE = "ZYXWVUTSRQponmlkjihg".getBytes(StandardCharsets.US_ASCII);
    private static final String PASSWORD = "s3cret";

    private final ExecutorService server = Executors.newSingleThreadExecutor();
    private final List<String> queries = new CopyOnWriteArrayList<>();
    private ServerSocket listener;

    @AfterEach
    void tearDown() throws IOException {
        server.shutdownNow();
        if (listener != null) {
            listener.close();
        }
    }

    @Test
    void signsInWithNativePasswordAndStreamsTheDump() throws Exception {
        byte[] event = MySqlBinlogTestEvents.event(MySqlBinlogEvents.XID_EVENT, 1, 120, new byte[8], true);
        Future<byte[]> dump = serve(session -> {
            session.handshake("mysql_native_password");
            byte[] response = session.read();
            assertArrayEquals(scramble("mysql_native_password", NONCE), authResponse(response));
            session.ok();
            session.answerQueries(3);
            byte[] command = session.read();
            session.write(MySqlBinlogTestEvents.concat(new byte[]{0}, event));
            session.write(error(1236, "Could not find first log file name in binary log index file"));
            return command;
        });

        try (MySqlReplicationClient client = connect()) {
            assertTrue(client.checksumEnabled());
            client.dump(new MySqlBinlogPosition("mysql-bin.000003", 154), 4242);
            assertArrayEquals(event, client.nextEvent());
            MySqlReplicationClient.ServerError error = assertThrows(MySqlReplicationClient.ServerError.class,
                    client::nextEvent);
            assertEquals(1236, error.code());
            assertTrue(error.getMessage().contains("Could not find first log file"), error.getMessage());
        }

        byte[] command = dump.get(5, TimeUnit.SECONDS);
        assertEquals(0x12, command[0]);
        MySqlBinlogBuffer buffer = new MySqlBinlogBuffer(command, 1, command.length);
        assertEquals(154, buffer.readUnsigned32());
        assertEquals(0, buffer.readUnsigned16());
        assertEquals(4242, buffer.readUnsigned32());
        assertEquals("mysql-bin.000003", buffer.readString(buffer.remaining()));
        assertEquals("SELECT @@global.binlog_checksum", queries.get(0));
        assertTrue(queries.get(1).startsWith("SET @master_binlog_checksum"), queries.get(1));
        assertTrue(queries.get(2).startsWith("SET @master_heartbeat_period = 10000000000"), queries.get(2));
    }

    @Test
    void answersCachingSha2FastAuthAndAnAuthSwitch() throws Exception {
        Future<byte[]> served = serve(session -> {
            session.handshake("caching_sha2_password");
            assertArrayEquals(scramble("caching_sha2_password", NONCE), authResponse(session.read()));
            ByteArrayOutputStream authSwitch = new ByteArrayOutputStream();
            authSwitch.write(0xFE);
            authSwitch.writeBytes("mysql_native_password".getBytes(StandardCharsets.US_ASCII));
            authSwitch.write(0);
            authSwitch.writeBytes(SWITCH_NONCE);
            authSwitch.write(0);
            session.write(authSwitch.toByteArray());
            byte[] switched = session.read();
            session.ok();
            session.answerQueries(3);
            return switched;
        });

        try (MySqlReplicationClient ignored = connect()) {
            assertArrayEquals(scramble("mysql_native_password", SWITCH_NONCE), served.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void refusesToSendACachingSha2PasswordWithoutTls() throws Exception {
        serve(session -> {
            session.handshake("caching_sha2_password");
            session.read();
            session.write(new byte[]{0x01, 0x04});
            session.read();
            return new byte[0];
        });

        MySqlReplicationClient.ServerError error = assertThrows(MySqlReplicationClient.ServerError.class,
                this::connect);
        assertTrue(error.getMessage().contains("TLS"), error.getMessage());
    }

    private MySqlReplicationClient connect() throws IOException {
        return MySqlReplicationClient.connect("127.0.0.1", listener.getLocalPort(), "repl", PASSWORD, false,
                Duration.ofSeconds(5));
    }

    private Future<byte[]> serve(ServerScript script) throws IOException {
        listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        return server.submit(() -> {
            try (Socket socket = listener.accept()) {
                socket.setSoTimeout(5000);
                return script.run(new Session(socket.getInputStream(), socket.getOutputStream()));
            }
        });
    }

    private static byte[] scramble(String plugin, byte[] nonce) throws Exception {
        return MySqlProtocolHandler.scramblePassword(PASSWORD, nonce, plugin);
    }

    /** The auth response of a HandshakeResponse41 with a one-byte auth length. */
    private static byte[] authResponse(byte[] response) {
        int position = 32;
        while (response[position] != 0) {
            position++;
        }
        position++;
        int length = response[position] & 0xFF;
        return Arrays.copyOfRange(response, position + 1, position + 1 + length);
    }

    private static byte[] error(int code, String message) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xFF);
        le(out, code, 2);
        out.writeBytes("#HY000".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(message.getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    @FunctionalInterface
    private interface ServerScript {
        byte[] run(Session session) throws Exception;
    }

    private final class Session {
        private final InputStream in;
        private final OutputStream out;
        private int sequence;

        Session(InputStream in, OutputStream out) {
            this.in = in;
            this.out = out;
        }

        void handshake(String plugin) throws IOException {
            ByteArrayOutputStream greeting = new ByteArrayOutputStream();
            greeting.write(10);
            greeting.writeBytes("8.4.0\0".getBytes(StandardCharsets.US_ASCII));
            le(greeting, 7, 4);
            greeting.write(NONCE, 0, 8);
            greeting.write(0);
            le(greeting, 0x0200 | 0x8000, 2);
            greeting.write(45);
            le(greeting, 2, 2);
            le(greeting, 0x0008, 2);
            greeting.write(21);
            greeting.writeBytes(new byte[10]);
            greeting.write(NONCE, 8, 12);
            greeting.write(0);
            greeting.writeBytes(plugin.getBytes(StandardCharsets.US_ASCII));
            greeting.write(0);
            sequence = 0;
            write(greeting.toByteArray());
        }

        void ok() throws IOException {
            write(new byte[]{0, 0, 0, 2, 0, 0, 0});
        }

        /** Answers the checksum query with CRC32 and the two SET statements with OK. */
        void answerQueries(int count) throws IOException {
            for (int i = 0; i < count; i++) {
                byte[] query = read();
                String sql = new String(query, 1, query.length - 1, StandardCharsets.UTF_8);
                queries.add(sql);
                sequence = 1;
                if (sql.startsWith("SELECT")) {
                    write(new byte[]{1});
                    write("column-definition".getBytes(StandardCharsets.US_ASCII));
                    write(new byte[]{(byte) 0xFE, 0, 0, 2, 0});
                    write(new byte[]{5, 'C', 'R', 'C', '3', '2'});
                    write(new byte[]{(byte) 0xFE, 0, 0, 2, 0});
                } else {
                    ok();
                }
            }
        }

        byte[] read() throws IOException {
            byte[] header = in.readNBytes(4);
            if (header.length < 4) {
                throw new IOException("client closed");
            }
            int length = (header[0] & 0xFF) | (header[1] & 0xFF) << 8 | (header[2] & 0xFF) << 16;
            sequence = (header[3] & 0xFF) + 1;
            return in.readNBytes(length);
        }

        void write(byte[] payload) throws IOException {
            out.write(payload.length & 0xFF);
            out.write((payload.length >> 8) & 0xFF);
            out.write((payload.length >> 16) & 0xFF);
            out.write(sequence++ & 0xFF);
            out.write(payload);
            out.flush();
        }
    }
}
