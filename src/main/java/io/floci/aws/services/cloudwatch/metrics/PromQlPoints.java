package io.floci.aws.services.cloudwatch.metrics;

import java.util.Arrays;
import java.util.SortedMap;

/**
 * A series' samples as a query gathers them: times and values in two growing arrays of primitives, sixteen bytes a
 * sample, put in time order once gathered, a later sample at a time replacing an earlier one.
 */
final class PromQlPoints {

    private long[] millis = new long[4];
    private double[] values = new double[4];
    private int size;

    void add(long time, double value) {
        if (size == millis.length) {
            millis = Arrays.copyOf(millis, size * 2);
            values = Arrays.copyOf(values, size * 2);
        }
        millis[size] = time;
        values[size++] = value;
    }

    int size() {
        return size;
    }

    /** A series of these samples in time order, one for each time, the last added at it. */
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
        long[] times = new long[size];
        double[] floats = new double[size];
        int count = 0;
        for (int index : order) {
            if (count > 0 && times[count - 1] == millis[index]) {
                floats[count - 1] = values[index];
            } else {
                times[count] = millis[index];
                floats[count++] = values[index];
            }
        }
        return new PromQlValue.Series(labels, Arrays.copyOf(times, count), Arrays.copyOf(floats, count));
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
