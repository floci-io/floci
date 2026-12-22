package io.floci.aws.services.aps;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import org.junit.jupiter.api.Test;
import org.xerial.snappy.Snappy;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PrometheusRemoteWriteTest {

    @Test
    void eachSampleIsATimeSeriesWithItsLabelsSortedByNameAndOneSample() throws Exception {
        byte[] body = PrometheusRemoteWrite.encode(List.of(
                new PrometheusRemoteWrite.Sample(Map.of("alias", "latency", "__name__", "anomaly_detector:score",
                        "job", "api"), 0.75, 1735695000123L),
                new PrometheusRemoteWrite.Sample(Map.of("__name__", "anomaly_detector:value"), -2.5, 1L)));

        UnknownFieldSet request = UnknownFieldSet.parseFrom(Snappy.uncompress(body));
        List<ByteString> series = request.getField(1).getLengthDelimitedList();
        assertEquals(2, series.size());

        UnknownFieldSet first = UnknownFieldSet.parseFrom(series.get(0));
        List<ByteString> labels = first.getField(1).getLengthDelimitedList();
        assertEquals(List.of("__name__=anomaly_detector:score", "alias=latency", "job=api"),
                labels.stream().map(PrometheusRemoteWriteTest::label).toList());
        UnknownFieldSet sample = UnknownFieldSet.parseFrom(first.getField(2).getLengthDelimitedList().get(0));
        assertEquals(0.75, Double.longBitsToDouble(sample.getField(1).getFixed64List().get(0)));
        assertEquals(1735695000123L, sample.getField(2).getVarintList().get(0));

        UnknownFieldSet second = UnknownFieldSet.parseFrom(series.get(1));
        UnknownFieldSet secondSample = UnknownFieldSet.parseFrom(second.getField(2).getLengthDelimitedList().get(0));
        assertEquals(-2.5, Double.longBitsToDouble(secondSample.getField(1).getFixed64List().get(0)));
    }

    private static String label(ByteString bytes) {
        try {
            UnknownFieldSet label = UnknownFieldSet.parseFrom(bytes);
            return label.getField(1).getLengthDelimitedList().get(0).toStringUtf8() + "="
                    + label.getField(2).getLengthDelimitedList().get(0).toStringUtf8();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
