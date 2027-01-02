package io.floci.aws.core.common.dns;

import com.github.dockerjava.api.DockerClient;
import io.floci.core.dns.DnsRecord;
import io.floci.core.docker.ContainerExec;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.datagram.DatagramSocket;
import io.vertx.core.datagram.DatagramSocketOptions;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.AliasTarget;
import software.amazon.awssdk.services.route53.model.Change;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.services.route53.model.ResourceRecordSet;

import java.net.DatagramPacket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DnsTestQuery {

    private DnsTestQuery() {
    }

    static byte[] query(String name, int type, int transactionId) {
        ByteBuffer query = ByteBuffer.allocate(512);
        query.putShort((short) transactionId).putShort((short) 0x0100).putShort((short) 1);
        query.putShort((short) 0).putShort((short) 0).putShort((short) 0);
        for (String label : name.split("\\.")) {
            byte[] encoded = label.getBytes(StandardCharsets.US_ASCII);
            query.put((byte) encoded.length).put(encoded);
        }
        query.put((byte) 0).putShort((short) type).putShort((short) 1);
        return Arrays.copyOf(query.array(), query.position());
    }

    static byte[] query(DatagramSocket listener, String name, int type) throws Exception {
        byte[] request = query(name, type, 1234);
        // Vert.x and the JDK both name their UDP socket DatagramSocket.
        try (java.net.DatagramSocket client = new java.net.DatagramSocket(
                0, InetAddress.getByName("127.0.0.1"))) {
            client.connect(InetAddress.getByName(listener.localAddress().host()), listener.localAddress().port());
            client.setSoTimeout(5000);
            client.send(new DatagramPacket(request, request.length));
            DatagramPacket reply = new DatagramPacket(new byte[4096], 4096);
            client.receive(reply);
            return Arrays.copyOf(reply.getData(), reply.getLength());
        }
    }

    /** Binds {@code dns} on a free loopback port, sends it {@code request} and returns its answer. */
    static byte[] ask(Vertx vertx, EmbeddedDnsServer dns, byte[] request) throws Exception {
        DatagramSocket server = dns.bind(vertx, "127.0.0.1", 0, true)
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        DatagramSocket client = vertx.createDatagramSocket(new DatagramSocketOptions().setIpV6(false));
        try {
            client.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            CompletableFuture<byte[]> received = new CompletableFuture<>();
            client.handler(packet -> received.complete(packet.data().getBytes()));

            client.send(Buffer.buffer(request), server.localAddress().port(), "127.0.0.1")
                    .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            // A forwarded query waits for its target too.
            return received.get(10, TimeUnit.SECONDS);
        } finally {
            try {
                server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            } finally {
                client.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
        }
    }

    static int rcode(byte[] answer) {
        return ByteBuffer.wrap(answer).getShort(2) & 15;
    }

    /** A NOERROR response to an A query for {@code name} that holds one answer, {@code address}, as its last record. */
    static void assertAddress(byte[] response, String address, String name) {
        assertEquals(0, rcode(response), name);
        assertEquals(1, ByteBuffer.wrap(response).getShort(6), name);
        assertArrayEquals(new DnsRecord.Address(1, address).data(),
                Arrays.copyOfRange(response, response.length - 4, response.length), name);
    }

    static ResourceRecordSet alias(String name, String type, String target, String zone,
                                   boolean evaluateTargetHealth) {
        return ResourceRecordSet.builder().name(name).type(type).aliasTarget(AliasTarget.builder()
                .dnsName(target + ".").hostedZoneId(zone).evaluateTargetHealth(evaluateTargetHealth).build()).build();
    }

    static void change(Route53Client client, String zone, ChangeAction action, ResourceRecordSet record) {
        client.changeResourceRecordSets(r -> r.hostedZoneId(zone).changeBatch(b -> b.changes(
                Change.builder().action(action).resourceRecordSet(record).build())));
    }

    static byte[] queryGuest(DockerClient docker, String containerId, String name, String address, int port)
            throws Exception {
        byte[] packet = DnsTestQuery.query(name, 1, 0x1234);
        ContainerExec.Result result = ContainerExec.run(docker, containerId,
                new String[] {"python", "-c",
                        "import socket,sys; s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); s.settimeout(3); "
                                + "s.sendto(bytes.fromhex(sys.argv[1]),(sys.argv[2],int(sys.argv[3]))); "
                                + "print(s.recvfrom(4096)[0].hex()); s.close()",
                        HexFormat.of().formatHex(packet), address, Integer.toString(port)}, 10);
        assertEquals(0, result.exitCode(), result.summary());
        byte[] response = HexFormat.of().parseHex(result.stdout().replaceAll("\\s", ""));
        assertTrue(response.length >= 12, "Guest must receive an actual DNS packet: " + result.summary());
        assertEquals(0x1234, ByteBuffer.wrap(response).getShort(0) & 65535);
        return response;
    }
}
