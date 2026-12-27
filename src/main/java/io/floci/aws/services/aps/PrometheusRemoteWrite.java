package io.floci.aws.services.aps;

import com.google.protobuf.CodedOutputStream;
import org.xerial.snappy.Snappy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Encodes samples as a Prometheus remote write 1.0 request, the body a workspace's {@code api/v1/remote_write} takes:
 * a {@code WriteRequest} protobuf message compressed in Snappy's block format, sent with the headers below. The
 * specification's schema, of which only the members written here are used:
 *
 * <pre>
 * message WriteRequest { repeated TimeSeries timeseries = 1; }
 * message TimeSeries   { repeated Label labels = 1; repeated Sample samples = 2; }
 * message Label        { string name = 1; string value = 2; }
 * message Sample       { double value = 1; int64 timestamp = 2; }
 * </pre>
 *
 * A series' labels are written sorted by name, as the specification requires.
 */
final class PrometheusRemoteWrite {

    static final String CONTENT_TYPE = "application/x-protobuf";
    static final String CONTENT_ENCODING = "snappy";
    static final String VERSION = "0.1.0";

    /** One sample of a series: its labels, {@code __name__} included, its value and its time in milliseconds. */
    record Sample(Map<String, String> labels, double value, long timestampMillis) {
    }

    private interface Body {
        void write(CodedOutputStream out) throws IOException;
    }

    private PrometheusRemoteWrite() {
    }

    /** The request body: each sample as a series of its own. */
    static byte[] encode(List<Sample> samples) {
        byte[] request = message(out -> {
            for (Sample sample : samples) {
                out.writeByteArray(1, timeSeries(sample));
            }
        });
        try {
            return Snappy.compress(request);
        } catch (IOException e) {
            throw new UncheckedIOException("Snappy could not compress a remote write request", e);
        }
    }

    private static byte[] timeSeries(Sample sample) {
        return message(out -> {
            for (Map.Entry<String, String> label : new TreeMap<>(sample.labels()).entrySet()) {
                out.writeByteArray(1, message(labelOut -> {
                    labelOut.writeString(1, label.getKey());
                    labelOut.writeString(2, label.getValue());
                }));
            }
            out.writeByteArray(2, message(sampleOut -> {
                sampleOut.writeDouble(1, sample.value());
                sampleOut.writeInt64(2, sample.timestampMillis());
            }));
        });
    }

    private static byte[] message(Body body) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        CodedOutputStream out = CodedOutputStream.newInstance(bytes);
        try {
            body.write(out);
            out.flush();
        } catch (IOException e) {
            throw new UncheckedIOException("A remote write message could not be encoded", e);
        }
        return bytes.toByteArray();
    }
}
