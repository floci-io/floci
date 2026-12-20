package io.floci.aws.services.cloudwatch.metrics;

import com.google.re2j.Pattern;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * One PromQL request's read of the stored OTLP metrics, bounded as the user guide's "PromQL limits and restrictions"
 * bound it: no more than 100,000 series or 300,000,000 samples scanned in a 24-hour window ("Max series scanned per 24h
 * window", "Max samples scanned per 24h window"), the windows being UTC days, and no longer than 20 seconds
 * ("Execution timeout"), each refused with a 422. A series or sample is scanned when the request's selectors select
 * it within the time the request reads. A query holds at most 50,000,000 samples in memory, those it loads and those
 * it computes for a range, as Prometheus's {@code --query.max-samples} default allows, and the queries running at once
 * hold samples and labels of no more than a quarter of the JVM's heap between them, a query refused with Prometheus's
 * message past either; a range's samples are given back once the function reading them has reduced them, and the rest
 * once the query ends ({@link #close}).
 *
 * <p>What a scan keeps stays bounded however much is stored: fingerprints of the label sets it counts toward the limits
 * and of those its selectors were matched against, 128 bits of a SHA-256 digest, which no two label sets can be made to
 * share.
 */
final class PromQlScan implements AutoCloseable {

    /** The bytes the queries running in this process hold between them. */
    private static final AtomicLong HELD_BY_QUERIES = new AtomicLong();

    private static final long WINDOW_MILLIS = Duration.ofDays(1).toMillis();
    /** How many units of work, a data point read or a matcher evaluated, pass between two looks at the clock. */
    private static final int CLOCK_INTERVAL = 16;

    /**
     * The limits a scan enforces, the clock it reads its run time from, and the count of the bytes the queries sharing
     * {@code maxBytesInMemory} hold between them.
     */
    record Limits(int maxSeriesPerWindow, long maxSamplesPerWindow, Duration executionTimeout, LongSupplier nanoTime,
                  long maxSamplesInMemory, long maxBytesInMemory, AtomicLong heldBytes) {

        /**
         * The guide's limits, Prometheus's sample default, and a quarter of the heap ({@code maxBytesInMemory} 0) for
         * every query in the process.
         */
        static final Limits GUIDE = new Limits(100_000, 300_000_000L, Duration.ofSeconds(20), System::nanoTime,
                50_000_000L, 0, HELD_BY_QUERIES);

        Limits(int maxSeriesPerWindow, long maxSamplesPerWindow, Duration executionTimeout, LongSupplier nanoTime) {
            this(maxSeriesPerWindow, maxSamplesPerWindow, executionTimeout, nanoTime, 50_000_000L, 0,
                    HELD_BY_QUERIES);
        }
    }

    /** The memory a sample takes in a query: its time and its value. */
    static final long SAMPLE_BYTES = Long.BYTES + Double.BYTES;
    /**
     * What a sample takes beside its own bytes while a query gathers it, its arrays growing by doubling and copied once
     * gathered: twice its bytes again, given back once the gathered samples are copied ({@link #gathered}).
     */
    static final long GATHERING_BYTES = 2 * SAMPLE_BYTES;
    /** About what an entry of the scan's own bookkeeping takes: a hash entry, its slot and a fingerprint. */
    static final long ENTRY_BYTES = 96;
    /** About what the scan's bookkeeping takes for each 24-hour window it reads: its counter and its series' set. */
    static final long WINDOW_BYTES = 256;
    /**
     * About what a series takes beside its labels while a query gathers it: two map entries and its sample arrays at
     * their starting size.
     */
    static final long SERIES_BYTES = 256;
    /** About what a sample a query computes takes: its object and its slot in a list. */
    static final long COMPUTED_SAMPLE_BYTES = 40;
    /**
     * About what parsing a request's text builds for each of its characters: an expression's nodes, or a matcher with
     * its name and value for every few characters of a selector.
     */
    static final long PARSED_BYTES_PER_CHARACTER = 24;

    /** Bytes counted against what the queries running at once may hold, given back once closed, once. */
    static final class Charge implements AutoCloseable {

        private final AtomicLong pool;
        private final long bytes;
        private final AtomicBoolean closed = new AtomicBoolean();

        private Charge(AtomicLong pool, long bytes) {
            this.pool = pool;
            this.bytes = bytes;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                pool.addAndGet(-bytes);
            }
        }
    }

    /** The first 128 bits of the SHA-256 digest of a label set ({@link #fingerprint}). */
    record Fingerprint(long high, long low) {
    }

    /** A sample of a series the scan selects. */
    @FunctionalInterface
    interface SelectedPoint {

        /**
         * {@code first} is whether the series is selected for the first time; {@code histogram} is a histogram
         * sample's stored histogram, not yet converted ({@link #convert}), null for a float sample.
         */
        void point(SortedMap<String, String> labels, Fingerprint fingerprint, boolean first, long millis,
                   double value, PromQlSeries.StoredHistogram histogram);
    }

    private final Limits limits;
    private final Set<Fingerprint> selected = new HashSet<>();
    private final Map<Fingerprint, Boolean> decided = new HashMap<>();
    private final Map<Long, Set<Fingerprint>> seriesByWindow = new HashMap<>();
    private final Map<Long, long[]> samplesByWindow = new HashMap<>();
    private final long started;
    private final MessageDigest digest = sha256();
    private int sinceClock;
    private long heldSamples;
    private long heldBytes;
    private long written;
    /**
     * The label sets and histograms the query has counted, each once however many series, samples or vectors carry
     * it.
     */
    private final Set<Object> counted = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<Object> countedInOrder = new ArrayList<>();
    private final PromQlRegex.Budget regexes;
    private final Map<String, Pattern> patterns = new HashMap<>();
    private final long maxBytes;
    private final AtomicBoolean closed = new AtomicBoolean();

    PromQlScan(Limits limits) {
        this(limits, new PromQlRegex.Budget());
    }

    /** A scan whose functions compile their regular expressions within the request's {@code regexes}. */
    PromQlScan(Limits limits, PromQlRegex.Budget regexes) {
        this.limits = limits;
        this.regexes = regexes;
        this.started = limits.nanoTime().getAsLong();
        this.maxBytes = maxBytes(limits);
    }

    /** The guide's "Max range per request": 30 days between a request's {@code start} and {@code end}. */
    static final long MAX_RANGE_MILLIS = Duration.ofDays(30).toMillis();

    /** Refuses a request whose {@code start} and {@code end} are further apart than the guide allows, with a 422. */
    static void checkRange(long start, long end) {
        boolean exceeds;
        try {
            exceeds = Math.subtractExact(end, start) > MAX_RANGE_MILLIS;
        } catch (ArithmeticException e) {
            exceeds = true;
        }
        if (exceeds) {
            throw new PromQlException(422, PromQlException.EXECUTION,
                    "the time range between start and end exceeds the maximum of 30 days");
        }
    }

    private static long maxBytes(Limits limits) {
        return limits.maxBytesInMemory() > 0 ? limits.maxBytesInMemory() : Runtime.getRuntime().maxMemory() / 4;
    }

    /**
     * Counts {@code bytes} a request is about to build, such as the expression it parses, against what the queries
     * running at once may hold, refusing it as {@link #hold} would past that.
     */
    static Charge reserve(Limits limits, long bytes) {
        if (limits.heldBytes().addAndGet(bytes) > maxBytes(limits)) {
            limits.heldBytes().addAndGet(-bytes);
            throw tooMuchMemory();
        }
        return new Charge(limits.heldBytes(), bytes);
    }

    /**
     * Counts what a query's result keeps once the query has been evaluated, while its response is written: given out
     * before the scan is closed, so the count never falls below what is held.
     */
    Charge keep(long bytes) {
        limits.heldBytes().addAndGet(bytes);
        return new Charge(limits.heldBytes(), bytes);
    }

    /** About what a query's value holds: its samples, their labels, a string's characters. */
    static long bytes(PromQlValue value) {
        return switch (value) {
            case PromQlValue.Vector vector -> computed(vector.samples());
            case PromQlValue.Matrix matrix -> {
                long bytes = 0;
                Set<PromQlHistogram> histograms = Collections.newSetFromMap(new IdentityHashMap<>());
                for (PromQlValue.Series series : matrix.series()) {
                    bytes += SERIES_BYTES + labelBytes(series.labels()) + (long) series.samples() * SAMPLE_BYTES;
                    for (PromQlHistogram histogram : series.histograms()) {
                        // A histogram the steps carried on is one object, however many samples share it.
                        if (histograms.add(histogram)) {
                            bytes += histogram.bytes();
                        }
                    }
                }
                yield bytes;
            }
            case PromQlValue.Text text -> 2L * text.value().length();
            case PromQlValue.Scalar ignored -> 0;
        };
    }

    /** About what samples a query computes take, with their labels and histograms, each histogram object once. */
    static long computed(List<PromQlValue.Sample> samples) {
        long bytes = (long) samples.size() * COMPUTED_SAMPLE_BYTES;
        Set<PromQlHistogram> histograms = Collections.newSetFromMap(new IdentityHashMap<>());
        for (PromQlValue.Sample sample : samples) {
            bytes += labelBytes(sample.labels());
            if (sample.histogram() != null && histograms.add(sample.histogram())) {
                bytes += sample.histogram().bytes();
            }
        }
        return bytes;
    }

    /**
     * Hands {@code selected} each sample from {@code from} to {@code to} of the series any of {@code selectors}, or
     * none given, selects, reading the stored requests one at a time.
     */
    void run(Iterable<OtlpMetricsService.StoredRequest> requests, String account, String region,
             List<PromQlSelector> selectors, long from, long to, SelectedPoint selected) {
        PromQlSeries.forEachPoint(requests, account, region, (labels, millis, value, histogram) -> {
            work();
            if (millis < from || millis > to) {
                return;
            }
            Fingerprint fingerprint = fingerprint(labels);
            if (selects(selectors, labels, fingerprint)) {
                boolean first = count(fingerprint, millis);
                selected.point(labels, fingerprint, first, millis, value, histogram);
            }
        });
    }

    /** About what converting a stored histogram takes for each of its bucket counts: their copies as it converts. */
    static final long CONVERSION_BYTES_PER_BUCKET = 32;

    /**
     * A stored histogram the query keeps, converted once what the conversion takes is held, and given back as it
     * ends; null when the point carries no sample.
     */
    PromQlHistogram convert(PromQlSeries.StoredHistogram stored) {
        long bytes = CONVERSION_BYTES_PER_BUCKET * stored.buckets();
        hold(0, bytes);
        try {
            return stored.convert();
        } finally {
            release(0, bytes);
        }
    }

    /**
     * Counts samples, and the other bytes they come with, that the query holds in memory, and refuses it once it holds
     * more than it may.
     */
    void hold(long samples, long bytes) {
        long added = samples * SAMPLE_BYTES + bytes;
        heldSamples += samples;
        heldBytes += added;
        // The shared count moves with this query's own before either limit is checked, so close() gives back exactly
        // what it took, whichever limit refuses the query.
        long sharedBytes = limits.heldBytes().addAndGet(added);
        if (heldSamples > limits.maxSamplesInMemory() || sharedBytes > maxBytes) {
            throw tooMuchMemory();
        }
    }

    private static PromQlException tooMuchMemory() {
        return new PromQlException(422, PromQlException.EXECUTION,
                "query processing would load too many samples into memory in query execution");
    }

    /** Gives back what {@link #hold} counted, once the query no longer holds it. */
    void release(long samples, long bytes) {
        long released = samples * SAMPLE_BYTES + bytes;
        heldSamples -= samples;
        heldBytes -= released;
        limits.heldBytes().addAndGet(-released);
    }

    /**
     * Counts the bytes of what the evaluation builds, the vectors it computes and the labels functions write, held
     * until the query ends or, built in a step of a subquery, until the step ends ({@link #forgetSince}), when
     * the subquery keeps only what it charges itself.
     */
    void write(long bytes) {
        hold(0, bytes);
        written += bytes;
    }

    /**
     * A regular expression a function compiles, anchored, compiled once for the query whatever number of times it is
     * evaluated, within the query's budget ({@link PromQlRegex.Budget}).
     */
    Pattern pattern(String regex) {
        Pattern pattern = patterns.get(regex);
        if (pattern == null) {
            pattern = PromQlRegex.anchored(regex, regexes);
            patterns.put(regex, pattern);
        }
        return pattern;
    }

    /**
     * Counts a label set the query holds, the first time a series, sample or vector carrying it is held: the same set
     * carried on, as a selector, {@code sort} or a filter carries it, is not counted again. Held as what the
     * evaluation builds ({@link #write}).
     */
    void labels(SortedMap<String, String> labels) {
        count(labels, labelBytes(labels));
    }

    /** Counts a histogram the query holds, once however many samples carry it, as {@link #labels} counts a set. */
    void histogram(PromQlHistogram histogram) {
        count(histogram, histogram.bytes());
    }

    private void count(Object held, long bytes) {
        if (counted.add(held)) {
            countedInOrder.add(held);
            write(ENTRY_BYTES + bytes);
        }
    }

    /** What the evaluation has built so far, a mark for {@link #forgetSince}. */
    record Mark(long written, int labels) {
    }

    Mark mark() {
        return new Mark(written, countedInOrder.size());
    }

    /**
     * Gives back what the evaluation built since {@code mark}, the bytes and the label sets of a subquery's step that
     * has ended, so a label set the subquery keeps is counted again, once, by the subquery.
     */
    void forgetSince(Mark mark) {
        release(0, written - mark.written());
        written = mark.written();
        while (countedInOrder.size() > mark.labels()) {
            counted.remove(countedInOrder.removeLast());
        }
    }

    /** Counts a sample being gathered, its gathering overhead with it. */
    void gather() {
        hold(1, GATHERING_BYTES);
    }

    /** Gives back the gathering overhead of {@code samples} once they have been copied to their final arrays. */
    void gathered(long samples) {
        release(0, samples * GATHERING_BYTES);
    }

    /**
     * Gives back all the query still holds, once it has ended; only the first call does, as the response's writer and
     * its end may both close it.
     */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            limits.heldBytes().addAndGet(-heldBytes);
            heldSamples = 0;
            heldBytes = 0;
        }
    }

    /** About the memory a series' label set takes: its map, and each name and value. */
    static long labelBytes(SortedMap<String, String> labels) {
        long bytes = 64;
        for (Map.Entry<String, String> label : labels.entrySet()) {
            bytes += 96 + 2L * (label.getKey().length() + label.getValue().length());
        }
        return bytes;
    }

    /** Counts a unit of work, and refuses the request once it has run past the execution timeout. */
    void work() {
        if (++sinceClock < CLOCK_INTERVAL) {
            return;
        }
        sinceClock = 0;
        if (limits.nanoTime().getAsLong() - started > limits.executionTimeout().toNanos()) {
            throw new PromQlException(422, PromQlException.EXECUTION, "the query exceeded the execution timeout of "
                    + limits.executionTimeout().toSeconds() + " seconds");
        }
    }

    /** The fingerprint of a label set: its names and values, each its UTF-8 bytes after their length. */
    Fingerprint fingerprint(SortedMap<String, String> labels) {
        return fingerprint(labels, digest);
    }

    /** {@link #fingerprint} outside a scan, such as a PromQL alarm's to identify a contributor by its labels. */
    static Fingerprint fingerprintOf(SortedMap<String, String> labels) {
        return fingerprint(labels, sha256());
    }

    private static Fingerprint fingerprint(SortedMap<String, String> labels, MessageDigest digest) {
        for (Map.Entry<String, String> label : labels.entrySet()) {
            update(digest, label.getKey());
            update(digest, label.getValue());
        }
        ByteBuffer hash = ByteBuffer.wrap(digest.digest());
        return new Fingerprint(hash.getLong(), hash.getLong());
    }

    /** Adds {@code text} to {@code digest} after its length, so no two sequences of texts give the same bytes. */
    private static void update(MessageDigest digest, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        for (int shift = Integer.SIZE - Byte.SIZE; shift >= 0; shift -= Byte.SIZE) {
            digest.update((byte) (bytes.length >>> shift));
        }
        digest.update(bytes);
    }

    /**
     * Whether any of {@code selectors}, or none given, selects a series, each matcher a unit of work. A series is
     * matched once, however many data points it has, while the decisions kept stay within the series a window may
     * scan; past that, each data point is matched again.
     */
    private boolean selects(List<PromQlSelector> selectors, SortedMap<String, String> labels,
                            Fingerprint fingerprint) {
        if (selectors.isEmpty()) {
            return true;
        }
        Boolean known = decided.get(fingerprint);
        if (known != null) {
            return known;
        }
        boolean matched = false;
        for (PromQlSelector selector : selectors) {
            if (selector.matches(labels, this::work)) {
                matched = true;
                break;
            }
        }
        if (decided.size() < limits.maxSeriesPerWindow()) {
            hold(0, ENTRY_BYTES);
            decided.put(fingerprint, matched);
        }
        return matched;
    }

    /**
     * Counts a sample of a selected series in its window, refusing the request past the window's limits, and whether
     * the series is selected for the first time. What the counting keeps is held like the query's samples are, as the
     * windows a query reads are as many as the days its data spans.
     */
    private boolean count(Fingerprint fingerprint, long millis) {
        long window = Math.floorDiv(millis, WINDOW_MILLIS);
        long[] samples = samplesByWindow.get(window);
        if (samples == null) {
            hold(0, WINDOW_BYTES);
            samples = new long[1];
            samplesByWindow.put(window, samples);
        }
        if (++samples[0] > limits.maxSamplesPerWindow()) {
            throw new PromQlException(422, PromQlException.EXECUTION, "the query would scan more than "
                    + limits.maxSamplesPerWindow() + " samples in a 24-hour window");
        }
        Set<Fingerprint> series = seriesByWindow.computeIfAbsent(window, ignored -> new HashSet<>());
        if (series.add(fingerprint)) {
            hold(0, ENTRY_BYTES);
            if (series.size() > limits.maxSeriesPerWindow()) {
                throw new PromQlException(422, PromQlException.EXECUTION, "the query would scan more than "
                        + limits.maxSeriesPerWindow() + " series in a 24-hour window");
            }
        }
        if (!selected.add(fingerprint)) {
            return false;
        }
        hold(0, ENTRY_BYTES);
        return true;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
