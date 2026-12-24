package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The StatsD server Airflow sends its metrics to, in the environment's own container: Amazon MWAA's images send them
 * to one next to Airflow at this address too. It adds up what each minute brings, and hands over the minutes that
 * have ended when asked.
 */
final class MwaaStatsdCollector {

    /** Amazon MWAA's own settings, which an environment's configuration options cannot change. */
    static final Map<String, String> AIRFLOW_ENV = Map.of(
            "AIRFLOW__METRICS__STATSD_ON", "True",
            "AIRFLOW__METRICS__STATSD_HOST", "localhost",
            "AIRFLOW__METRICS__STATSD_PORT", "8125",
            "AIRFLOW__METRICS__STATSD_PREFIX", "airflow",
            "AIRFLOW__METRICS__METRICS_ALLOW_LIST", "",
            "AIRFLOW__METRICS__METRICS_BLOCK_LIST", "");

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SOCKET = "/tmp/mwaa-statsd.sock";

    /**
     * Keeps the last hour's minutes, for a Floci that was away, each of 5000 names at most, and as many gauges'
     * last values.
     */
    private static final String SERVER = """
            import json, os, select, socket, sys, time

            minutes, gauges = {}, {}

            def add(line):
                head, kind, *extra = line.split("|")
                name, value = head.rsplit(":", 1)
                number, rate = float(value), 1.0
                for part in extra:
                    if part.startswith("@"):
                        rate = float(part[1:])
                if kind == "c":
                    number /= rate
                elif kind == "g":
                    if value[0] in "+-":
                        number += gauges.get(name, 0.0)
                    gauges.pop(name, None)
                    gauges[name] = number
                    if len(gauges) > 5000:
                        del gauges[next(iter(gauges))]
                elif kind != "ms":
                    return
                minute = minutes.setdefault(int(time.time() // 60) * 60, {})
                if name in minute:
                    entry = minute[name]
                    entry[1] += 1
                    entry[2] += number
                    entry[3] = min(entry[3], number)
                    entry[4] = max(entry[4], number)
                elif len(minute) < 5000:
                    minute[name] = [kind, 1, number, number, number]
                for old in sorted(minutes)[:-60]:
                    del minutes[old]

            if os.path.exists(sys.argv[1]):
                os.unlink(sys.argv[1])
            metrics = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            metrics.bind(("127.0.0.1", 8125))
            readers = socket.socket(socket.AF_UNIX)
            readers.bind(sys.argv[1])
            readers.listen(4)
            while True:
                for ready in select.select([metrics, readers], [], [])[0]:
                    if ready is metrics:
                        for line in metrics.recv(65535).decode("utf-8", "replace").splitlines():
                            try:
                                add(line)
                            except (ValueError, IndexError, ZeroDivisionError):
                                continue
                        continue
                    reader = readers.accept()[0]
                    reader.settimeout(5)
                    ended = {m: v for m, v in minutes.items() if m + 60 <= time.time()}
                    try:
                        reader.sendall(json.dumps(ended).encode())
                        for minute in ended:
                            del minutes[minute]
                    except OSError:
                        pass
                    finally:
                        reader.close()
            """;

    /** What the read exits with in a container that has no collector, as one an older Floci started. */
    static final int NO_COLLECTOR = 3;

    private static final String READER = """
            import os, socket, sys

            if not os.path.exists(sys.argv[1]):
                sys.exit(3)
            server = socket.socket(socket.AF_UNIX)
            server.settimeout(5)
            server.connect(sys.argv[1])
            while True:
                part = server.recv(65536)
                if not part:
                    break
                sys.stdout.buffer.write(part)
            """;

    /** A metric over one minute, by the name Airflow gives it: the samples it had, or a counter's total as the sum. */
    record Sample(long minute, String name, Kind kind, double count, double sum, double min, double max) {

        Sample dividedBy(double divisor) {
            return new Sample(minute, name, kind, count, sum / divisor, min / divisor, max / divisor);
        }
    }

    /** What StatsD calls {@code c}, {@code g} and {@code ms}. */
    enum Kind {
        COUNTER, GAUGE, TIMER;

        private static Kind of(String type) {
            return switch (type) {
                case "c" -> COUNTER;
                case "g" -> GAUGE;
                default -> TIMER;
            };
        }
    }

    private MwaaStatsdCollector() {
    }

    /** Runs the server in the background of the container's bootstrap script. */
    static String serveCommand() {
        return "(while true; do python3 -c '" + SERVER + "' " + SOCKET + "; sleep 5; done) &\n";
    }

    /** Prints the minutes that have ended, which the server then forgets. */
    static String[] readCommand() {
        return new String[]{"python3", "-c", READER, SOCKET};
    }

    static List<Sample> parse(String output) {
        JsonNode minutes;
        try {
            minutes = MAPPER.readTree(output);
        } catch (JacksonException e) {
            throw new IllegalStateException("The StatsD server's answer is not JSON", e);
        }
        String prefix = AIRFLOW_ENV.get("AIRFLOW__METRICS__STATSD_PREFIX") + ".";
        List<Sample> samples = new ArrayList<>();
        for (Map.Entry<String, JsonNode> minute : minutes.properties()) {
            for (Map.Entry<String, JsonNode> metric : minute.getValue().properties()) {
                if (metric.getKey().startsWith(prefix)) {
                    JsonNode entry = metric.getValue();
                    samples.add(new Sample(Long.parseLong(minute.getKey()), metric.getKey().substring(prefix.length()),
                            Kind.of(entry.path(0).asString()), entry.path(1).doubleValue(),
                            entry.path(2).doubleValue(), entry.path(3).doubleValue(), entry.path(4).doubleValue()));
                }
            }
        }
        return samples;
    }
}
