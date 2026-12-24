package io.floci.aws.services.dms.migration;

import io.floci.aws.services.rds.proxy.MySqlProtocolHandler;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Arrays;

/**
 * A MySQL or MariaDB replication client on a plain JDK socket: it signs in as the task's source user, registers
 * nothing, and reads the binary log from a position with {@code COM_BINLOG_DUMP}, the way a replica's I/O thread
 * does. It speaks only what change capture needs: the v10 handshake, TLS, {@code mysql_native_password} and
 * {@code caching_sha2_password}, text queries returning one value, and the dump stream.
 *
 * <p>TLS follows {@link DmsEndpointResolver#requiresTls}: like the JDBC connection's {@code sslMode=REQUIRED}, it
 * encrypts without checking the backend's certificate, which Floci's own database container makes up.
 */
final class MySqlReplicationClient implements MySqlBinlogChangeSource.BinlogConnection {

    /** A MySQL ERR packet: the server refused, so trying again would not help. */
    static final class ServerError extends IOException {
        private final int code;

        ServerError(int code, String message) {
            super(message);
            this.code = code;
        }

        int code() {
            return code;
        }
    }

    static final Duration HEARTBEAT = Duration.ofSeconds(10);
    static final Duration READ_TIMEOUT = Duration.ofSeconds(60);

    private static final int CLIENT_LONG_PASSWORD = 0x0001;
    private static final int CLIENT_LONG_FLAG = 0x0004;
    private static final int CLIENT_PROTOCOL_41 = 0x0200;
    private static final int CLIENT_SSL = 0x0800;
    private static final int CLIENT_TRANSACTIONS = 0x2000;
    private static final int CLIENT_SECURE_CONNECTION = 0x8000;
    private static final int CLIENT_PLUGIN_AUTH = 0x0008_0000;
    private static final int CLIENT_PLUGIN_AUTH_LENENC_CLIENT_DATA = 0x0020_0000;
    private static final int MAX_PACKET = 0xFF_FFFF;
    private static final int UTF8MB4_GENERAL_CI = 45;
    private static final int COM_QUERY = 0x03;
    private static final int COM_BINLOG_DUMP = 0x12;
    private static final int OK = 0x00;
    private static final int AUTH_MORE_DATA = 0x01;
    private static final int EOF = 0xFE;
    private static final int ERR = 0xFF;
    private static final int FAST_AUTH_SUCCESS = 0x03;
    private static final int PERFORM_FULL_AUTH = 0x04;
    private static final String NATIVE_PASSWORD = "mysql_native_password";
    private static final String CACHING_SHA2_PASSWORD = "caching_sha2_password";
    private static final String SHA256_PASSWORD = "sha256_password";
    private static final String CLEAR_PASSWORD = "mysql_clear_password";

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final boolean checksum;
    private int sequence;

    private MySqlReplicationClient(Socket socket, InputStream in, OutputStream out, boolean checksum) {
        this.socket = socket;
        this.in = in;
        this.out = out;
        this.checksum = checksum;
    }

    /**
     * Signs in to {@code host:port} and prepares the session for a dump: the server's binary log checksum, and a
     * heartbeat so a quiet source still sends something before {@link #READ_TIMEOUT}.
     */
    static MySqlReplicationClient connect(String host, int port, String username, String password, boolean tls,
                                          Duration connectTimeout) throws IOException {
        Socket socket = new Socket();
        try {
            socket.setKeepAlive(true);
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), (int) connectTimeout.toMillis());
            socket.setSoTimeout((int) connectTimeout.toMillis());
            Session session = new Session(socket);
            Socket secured = session.logIn(host, port, username, password == null ? "" : password, tls);
            MySqlReplicationClient probe = new MySqlReplicationClient(secured, session.in, session.out, false);
            boolean checksum = probe.binlogChecksum();
            long heartbeatNanos = HEARTBEAT.toNanos();
            probe.execute("SET @master_heartbeat_period = " + heartbeatNanos
                    + ", @source_heartbeat_period = " + heartbeatNanos);
            secured.setSoTimeout((int) READ_TIMEOUT.toMillis());
            return new MySqlReplicationClient(secured, session.in, session.out, checksum);
        } catch (IOException | RuntimeException e) {
            closeQuietly(socket);
            throw e;
        }
    }

    /** Asks the server to stream its binary log from {@code from}, blocking for new events at its end. */
    void dump(MySqlBinlogPosition from, long serverId) throws IOException {
        if (from.position() > 0xFFFF_FFFFL) {
            throw new IllegalArgumentException("Binary log position " + from.format() + " is beyond 4 GiB.");
        }
        byte[] file = from.file().getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream command = new ByteArrayOutputStream(11 + file.length);
        command.write(COM_BINLOG_DUMP);
        writeLittleEndian(command, from.position(), 4);
        writeLittleEndian(command, 0, 2);
        writeLittleEndian(command, serverId, 4);
        command.writeBytes(file);
        sequence = 0;
        writePacket(command.toByteArray());
    }

    /** The next event of the dump, without the packet's status byte. */
    @Override
    public byte[] nextEvent() throws IOException {
        byte[] packet = readPacket();
        if (packet.length == 0) {
            throw new IOException("The MySQL server sent an empty binary log packet.");
        }
        int marker = packet[0] & 0xFF;
        if (marker == OK) {
            return Arrays.copyOfRange(packet, 1, packet.length);
        }
        if (marker == ERR) {
            throw error(packet);
        }
        if (marker == EOF && packet.length < 9) {
            throw new EOFException("The MySQL server ended the binary log stream.");
        }
        throw new IOException("The MySQL server sent an unexpected binary log packet starting with " + marker + ".");
    }

    @Override
    public boolean checksumEnabled() {
        return checksum;
    }

    @Override
    public void close() {
        closeQuietly(socket);
    }

    private boolean binlogChecksum() throws IOException {
        String algorithm;
        try {
            algorithm = queryValue("SELECT @@global.binlog_checksum");
        } catch (ServerError e) {
            // A server older than binlog checksums (MySQL 5.6.2, MariaDB 5.3) has no such variable and logs none.
            return false;
        }
        execute("SET @master_binlog_checksum = @@global.binlog_checksum,"
                + " @source_binlog_checksum = @@global.binlog_checksum");
        return algorithm != null && !"NONE".equalsIgnoreCase(algorithm);
    }

    void execute(String sql) throws IOException {
        byte[] response = query(sql);
        if ((response[0] & 0xFF) != OK) {
            throw new IOException("The MySQL server answered " + sql + " with a result set.");
        }
    }

    /** The first column of the first row {@code sql} returns, or {@code null}. */
    String queryValue(String sql) throws IOException {
        byte[] response = query(sql);
        if ((response[0] & 0xFF) == OK) {
            return null;
        }
        long columns = new MySqlBinlogBuffer(response).readLengthEncoded();
        for (long i = 0; i < columns; i++) {
            readPacket();
        }
        readUntilEof();
        String value = null;
        boolean first = true;
        while (true) {
            byte[] row = readPacket();
            int marker = row[0] & 0xFF;
            if (marker == EOF && row.length < 9) {
                return value;
            }
            if (marker == ERR) {
                throw error(row);
            }
            if (first) {
                value = new MySqlBinlogBuffer(row).readLengthEncodedString();
                first = false;
            }
        }
    }

    private byte[] query(String sql) throws IOException {
        byte[] text = sql.getBytes(StandardCharsets.UTF_8);
        byte[] command = new byte[text.length + 1];
        command[0] = COM_QUERY;
        System.arraycopy(text, 0, command, 1, text.length);
        sequence = 0;
        writePacket(command);
        byte[] response = readPacket();
        if (response.length == 0) {
            throw new IOException("The MySQL server sent an empty response to " + sql + ".");
        }
        if ((response[0] & 0xFF) == ERR) {
            throw error(response);
        }
        return response;
    }

    private void readUntilEof() throws IOException {
        while (true) {
            byte[] packet = readPacket();
            if ((packet[0] & 0xFF) == EOF && packet.length < 9) {
                return;
            }
            if ((packet[0] & 0xFF) == ERR) {
                throw error(packet);
            }
        }
    }

    private byte[] readPacket() throws IOException {
        Frame frame = readFrame(in);
        sequence = frame.sequence() + 1;
        return frame.payload();
    }

    /** One MySQL packet, its continuations joined, and the sequence id of its last part. */
    private record Frame(int sequence, byte[] payload) {
    }

    private static Frame readFrame(InputStream from) throws IOException {
        int packetSequence;
        ByteArrayOutputStream joined = null;
        while (true) {
            byte[] header = from.readNBytes(4);
            if (header.length < 4) {
                throw new EOFException("The MySQL server closed the connection.");
            }
            int length = (header[0] & 0xFF) | (header[1] & 0xFF) << 8 | (header[2] & 0xFF) << 16;
            packetSequence = header[3] & 0xFF;
            byte[] payload = from.readNBytes(length);
            if (payload.length < length) {
                throw new EOFException("The MySQL server closed the connection inside a packet.");
            }
            if (length < MAX_PACKET && joined == null) {
                return new Frame(packetSequence, payload);
            }
            if (joined == null) {
                joined = new ByteArrayOutputStream(length * 2);
            }
            joined.writeBytes(payload);
            if (length < MAX_PACKET) {
                return new Frame(packetSequence, joined.toByteArray());
            }
        }
    }

    private void writePacket(byte[] payload) throws IOException {
        writePacket(out, sequence, payload);
        sequence++;
    }

    private static void writePacket(OutputStream to, int sequence, byte[] payload) throws IOException {
        int offset = 0;
        int seq = sequence;
        do {
            int length = Math.min(MAX_PACKET, payload.length - offset);
            to.write(length & 0xFF);
            to.write((length >> 8) & 0xFF);
            to.write((length >> 16) & 0xFF);
            to.write(seq++ & 0xFF);
            to.write(payload, offset, length);
            offset += length;
            if (length < MAX_PACKET) {
                break;
            }
        } while (true);
        to.flush();
    }

    private static ServerError error(byte[] packet) {
        MySqlBinlogBuffer buffer = new MySqlBinlogBuffer(packet);
        buffer.skip(1);
        int code = buffer.readUnsigned16();
        if (buffer.remaining() > 0 && (packet[buffer.position()] & 0xFF) == '#') {
            buffer.skip(Math.min(6, buffer.remaining()));
        }
        return new ServerError(code, "MySQL error " + code + ": " + buffer.readString(buffer.remaining()));
    }

    private static void writeLittleEndian(ByteArrayOutputStream to, long value, int bytes) {
        for (int i = 0; i < bytes; i++) {
            to.write((int) (value >> (8 * i)) & 0xFF);
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Closing a socket that is already broken has nothing left to report.
        }
    }

    /** The connection phase: handshake, optional TLS upgrade, and the authentication exchange. */
    private static final class Session {
        private final Socket plain;
        private InputStream in;
        private OutputStream out;
        private int sequence;

        Session(Socket socket) throws IOException {
            this.plain = socket;
            this.in = new BufferedInputStream(socket.getInputStream());
            this.out = new BufferedOutputStream(socket.getOutputStream());
        }

        private byte[] readPacket() throws IOException {
            Frame frame = readFrame(in);
            sequence = frame.sequence() + 1;
            if (frame.payload().length == 0) {
                throw new IOException("The MySQL server sent an empty packet while signing in.");
            }
            return frame.payload();
        }

        Socket logIn(String host, int port, String username, String password, boolean tls) throws IOException {
            byte[] greeting = readPacket();
            if ((greeting[0] & 0xFF) == ERR) {
                throw error(greeting);
            }
            MySqlBinlogBuffer handshake = new MySqlBinlogBuffer(greeting);
            int protocol = handshake.readUnsigned8();
            if (protocol != 10) {
                throw new IOException("The MySQL server speaks handshake protocol " + protocol + ", not 10.");
            }
            handshake.readNulTerminated();
            handshake.skip(4);
            byte[] nonceStart = handshake.readBytes(8);
            handshake.skip(1);
            int capabilities = handshake.readUnsigned16();
            handshake.skip(3);
            capabilities |= handshake.readUnsigned16() << 16;
            int authDataLength = handshake.readUnsigned8();
            handshake.skip(10);
            byte[] nonceEnd = handshake.readBytes(Math.max(13, authDataLength - 8));
            String plugin = handshake.hasRemaining() ? handshake.readNulTerminated() : NATIVE_PASSWORD;
            byte[] nonce = new byte[8 + nonceEnd.length - 1];
            System.arraycopy(nonceStart, 0, nonce, 0, 8);
            System.arraycopy(nonceEnd, 0, nonce, 8, nonceEnd.length - 1);

            int client = CLIENT_LONG_PASSWORD | CLIENT_LONG_FLAG | CLIENT_PROTOCOL_41 | CLIENT_TRANSACTIONS
                    | CLIENT_SECURE_CONNECTION | CLIENT_PLUGIN_AUTH
                    | (capabilities & CLIENT_PLUGIN_AUTH_LENENC_CLIENT_DATA);
            Socket socket = plain;
            if (tls) {
                if ((capabilities & CLIENT_SSL) == 0) {
                    throw new IOException("The MySQL server at " + host + ":" + port + " does not offer TLS.");
                }
                client |= CLIENT_SSL;
                ByteArrayOutputStream request = new ByteArrayOutputStream(32);
                writeLittleEndian(request, client, 4);
                writeLittleEndian(request, MAX_PACKET, 4);
                request.write(UTF8MB4_GENERAL_CI);
                request.writeBytes(new byte[23]);
                writePacket(out, sequence++, request.toByteArray());
                socket = upgrade(plain, host, port);
                in = new BufferedInputStream(socket.getInputStream());
                out = new BufferedOutputStream(socket.getOutputStream());
            }

            ByteArrayOutputStream response = new ByteArrayOutputStream(128);
            writeLittleEndian(response, client, 4);
            writeLittleEndian(response, MAX_PACKET, 4);
            response.write(UTF8MB4_GENERAL_CI);
            response.writeBytes(new byte[23]);
            response.writeBytes(username.getBytes(StandardCharsets.UTF_8));
            response.write(0);
            byte[] auth = authResponse(plugin, password, nonce, tls);
            if ((client & CLIENT_PLUGIN_AUTH_LENENC_CLIENT_DATA) != 0) {
                writeLengthEncoded(response, auth.length);
            } else {
                response.write(auth.length);
            }
            response.writeBytes(auth);
            response.writeBytes(plugin.getBytes(StandardCharsets.UTF_8));
            response.write(0);
            writePacket(out, sequence++, response.toByteArray());
            authenticate(plugin, password, tls);
            return socket;
        }

        private void authenticate(String initialPlugin, String password, boolean tls) throws IOException {
            String plugin = initialPlugin;
            while (true) {
                byte[] packet = readPacket();
                int marker = packet[0] & 0xFF;
                if (marker == OK) {
                    return;
                }
                if (marker == ERR) {
                    throw error(packet);
                }
                if (marker == EOF) {
                    MySqlBinlogBuffer request = new MySqlBinlogBuffer(packet);
                    request.skip(1);
                    plugin = request.readNulTerminated();
                    byte[] challenge = request.readRemaining();
                    if (challenge.length > 0 && challenge[challenge.length - 1] == 0) {
                        challenge = Arrays.copyOf(challenge, challenge.length - 1);
                    }
                    writePacket(out, sequence++, authResponse(plugin, password, challenge, tls));
                } else if (marker == AUTH_MORE_DATA && CACHING_SHA2_PASSWORD.equals(plugin) && packet.length > 1) {
                    if ((packet[1] & 0xFF) == FAST_AUTH_SUCCESS) {
                        continue;
                    }
                    if ((packet[1] & 0xFF) != PERFORM_FULL_AUTH) {
                        throw new IOException("The MySQL server sent an unknown caching_sha2_password step.");
                    }
                    if (!tls) {
                        throw new ServerError(0, "The MySQL server wants the password of a caching_sha2_password"
                                + " account in full, which change capture sends only over TLS.");
                    }
                    writePacket(out, sequence++, nulTerminated(password));
                } else {
                    throw new IOException("The MySQL server sent an unexpected authentication packet " + marker
                            + " for plugin " + plugin + ".");
                }
            }
        }

        private static byte[] authResponse(String plugin, String password, byte[] nonce, boolean tls)
                throws ServerError {
            switch (plugin) {
                case NATIVE_PASSWORD, CACHING_SHA2_PASSWORD -> {
                    try {
                        return MySqlProtocolHandler.scramblePassword(password, nonce, plugin);
                    } catch (GeneralSecurityException e) {
                        throw new IllegalStateException("SHA-1 and SHA-256 are always available", e);
                    }
                }
                case SHA256_PASSWORD, CLEAR_PASSWORD -> {
                    if (!tls) {
                        throw new ServerError(0, "The MySQL account signs in with " + plugin
                                + ", which sends the password in full; change capture does so only over TLS.");
                    }
                    return nulTerminated(password);
                }
                default -> throw new ServerError(0, "The MySQL account signs in with " + plugin
                        + ", which change capture does not support.");
            }
        }

        private static byte[] nulTerminated(String password) {
            byte[] bytes = password.getBytes(StandardCharsets.UTF_8);
            return Arrays.copyOf(bytes, bytes.length + 1);
        }

        private static void writeLengthEncoded(ByteArrayOutputStream to, int value) {
            if (value < 0xFB) {
                to.write(value);
            } else if (value < 0x1_0000) {
                to.write(0xFC);
                writeLittleEndian(to, value, 2);
            } else {
                to.write(0xFD);
                writeLittleEndian(to, value, 3);
            }
        }

        private static Socket upgrade(Socket plain, String host, int port) throws IOException {
            try {
                SSLContext context = SSLContext.getInstance("TLS");
                context.init(null, new TrustManager[]{new EncryptOnlyTrustManager()}, new SecureRandom());
                SSLSocket secured = (SSLSocket) context.getSocketFactory().createSocket(plain, host, port, true);
                secured.setUseClientMode(true);
                secured.startHandshake();
                return secured;
            } catch (GeneralSecurityException e) {
                throw new IOException("Could not start TLS to the MySQL server at " + host + ":" + port + ".", e);
            }
        }
    }

    /**
     * Accepts the server's certificate unchecked, as Connector/J does for {@code sslMode=REQUIRED}: the connection
     * is encrypted, and the backend is Floci's own container.
     */
    private static final class EncryptOnlyTrustManager implements X509TrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
            // Floci presents no client certificate.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
            // sslMode=REQUIRED: encrypt, do not verify; the JDBC connection to the same backend does the same.
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
