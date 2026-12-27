package io.floci.aws.core.common.dns;

import io.floci.core.dns.DnsPackets;
import io.floci.core.dns.DnsRecord;

import java.nio.ByteBuffer;

public record SrvRecord(int priority, int weight, int port, String target) implements DnsRecord {
    public SrvRecord(int port, String target) {
        this(1, 1, port, target);
    }

    public SrvRecord {
        if (priority < 0 || priority > 65535 || weight < 0 || weight > 65535) {
            throw new IllegalArgumentException("SRV priority and weight must fit unsigned 16-bit fields");
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("Invalid SRV port: " + port);
        }
    }

    @Override
    public int type() {
        return 33;
    }

    @Override
    public byte[] data() {
        byte[] name = ".".equals(target) ? new byte[]{0} : DnsPackets.encodeName(target);
        return ByteBuffer.allocate(6 + name.length).putShort((short) priority).putShort((short) weight)
                .putShort((short) port).put(name).array();
    }
}
