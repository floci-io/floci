package io.floci.aws.services.cloudwatch.metrics;

import java.util.Arrays;
import java.util.SortedMap;

/**
 * A series' samples as a query gathers them: times and values in two growing arrays of primitives, sixteen bytes a
 * sample, and the histograms of histogram samples beside them, put in time order once gathered, a later sample at a
 * time replacing an earlier one, float or histogram.
 */
final class PromQlPoints {

    private long[] millis = new long[4];
    private double[] values = new double[4];
    /** Null until the series has a histogram sample; then a histogram sample's histogram, null for a float one. */
    private PromQlHistogram[] histograms;
    private int size;

    void add(long time, double value) {
        add(time, value, null);
    }

    /** A float sample, or a histogram sample when {@code histogram} is not null. */
    void add(long time, double value, PromQlHistogram histogram) {
        if (size == millis.length) {
            millis = Arrays.copyOf(millis, size * 2);
            values = Arrays.copyOf(values, size * 2);
            if (histograms != null) {
                histograms = Arrays.copyOf(histograms, size * 2);
            }
        }
        if (histogram != null && histograms == null) {
            histograms = new PromQlHistogram[millis.length];
        }
        millis[size] = time;
        if (histograms != null) {
            histograms[size] = histogram;
        }
        values[size++] = value;
    }

    int size() {
        return size;
    }

    /**
     * A series of these samples in time order, one for each time, the last added at it, its floats apart from its
     * histograms.
     */
    PromQlValue.Series series(SortedMap<String, String> labels) {
        int[] order = new int[size];
        for (int i = 0; i < size; i++) {
            order[i] = i;
        }
        boolean sorted = true;
        for (int i = 1; i < size && sorted; i++) {
            sorted = millis[i - 1] <= millis[i];
        }
        if (!sorted) {
            mergeSort(order, new int[size], 0, size);
        }
        // The index of the sample kept at each time: the last added at it.
        int[] kept = new int[size];
        int count = 0;
        for (int index : order) {
            if (count > 0 && millis[kept[count - 1]] == millis[index]) {
                kept[count - 1] = index;
            } else {
                kept[count++] = index;
            }
        }
        int histogramCount = 0;
        for (int i = 0; i < count; i++) {
            if (histogramAt(kept[i]) != null) {
                histogramCount++;
            }
        }
        long[] times = new long[count - histogramCount];
        double[] floats = new double[count - histogramCount];
        long[] histogramTimes = new long[histogramCount];
        PromQlHistogram[] keptHistograms = new PromQlHistogram[histogramCount];
        int floatIndex = 0;
        int histogramIndex = 0;
        for (int i = 0; i < count; i++) {
            PromQlHistogram histogram = histogramAt(kept[i]);
            if (histogram == null) {
                times[floatIndex] = millis[kept[i]];
                floats[floatIndex++] = values[kept[i]];
            } else {
                histogramTimes[histogramIndex] = millis[kept[i]];
                keptHistograms[histogramIndex++] = histogram;
            }
        }
        if (histogramCount == 0) {
            return new PromQlValue.Series(labels, times, floats);
        }
        return new PromQlValue.Series(labels, times, floats, histogramTimes, keptHistograms);
    }

    private PromQlHistogram histogramAt(int index) {
        return histograms == null ? null : histograms[index];
    }

    /** A stable merge sort of the indexes {@code [from, to)} by their sample's time. */
    private void mergeSort(int[] order, int[] scratch, int from, int to) {
        if (to - from < 2) {
            return;
        }
        int middle = (from + to) >>> 1;
        mergeSort(order, scratch, from, middle);
        mergeSort(order, scratch, middle, to);
        int left = from;
        int right = middle;
        int out = from;
        while (left < middle && right < to) {
            scratch[out++] = millis[order[left]] <= millis[order[right]] ? order[left++] : order[right++];
        }
        while (left < middle) {
            scratch[out++] = order[left++];
        }
        while (right < to) {
            scratch[out++] = order[right++];
        }
        System.arraycopy(scratch, from, order, from, to - from);
    }
}
