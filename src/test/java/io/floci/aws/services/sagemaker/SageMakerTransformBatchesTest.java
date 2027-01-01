package io.floci.aws.services.sagemaker;

import io.floci.aws.services.sagemaker.SageMakerTransformBatches.AssembleMode;
import io.floci.aws.services.sagemaker.SageMakerTransformBatches.BatchReader;
import io.floci.aws.services.sagemaker.SageMakerTransformBatches.PayloadTooLargeException;
import io.floci.aws.services.sagemaker.SageMakerTransformBatches.SplitMode;
import io.floci.aws.services.sagemaker.SageMakerTransformBatches.Strategy;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SageMakerTransformBatchesTest {

    @Test
    void emptyObjectProducesNoBatchesInEveryMode() throws IOException {
        assertEquals(List.of(), split("", SplitMode.NONE, Strategy.MULTI_RECORD, 100));
        assertEquals(List.of(), split("", SplitMode.LINE, Strategy.SINGLE_RECORD, 100));
        assertEquals(List.of(), split("", SplitMode.LINE, Strategy.MULTI_RECORD, 100));
    }

    @Test
    void splitTypeNoneSendsWholeObjectAndEnforcesLimit() throws IOException {
        assertEquals(List.of("hello\nworld"), split("hello\nworld", SplitMode.NONE, Strategy.SINGLE_RECORD, 11));
        assertThrows(PayloadTooLargeException.class,
                () -> split("hello\nworld!", SplitMode.NONE, Strategy.SINGLE_RECORD, 11));
        assertEquals(List.of("hello\nworld!"), split("hello\nworld!", SplitMode.NONE, Strategy.SINGLE_RECORD, 0));
    }

    @Test
    void lineSplittingPreservesLastLineWithoutFinalNewline() throws IOException {
        assertEquals(List.of("first\n", "second"),
                split("first\nsecond", SplitMode.LINE, Strategy.SINGLE_RECORD, 100));
        assertEquals(List.of("only"),
                split("only", SplitMode.LINE, Strategy.SINGLE_RECORD, 100));
        assertEquals(List.of("first\nsecond"),
                split("first\nsecond", SplitMode.LINE, Strategy.MULTI_RECORD, 100));
        assertEquals(List.of("first\n", "second"),
                split("first\nsecond", SplitMode.LINE, Strategy.MULTI_RECORD, 6));
    }

    @Test
    void lineSplittingPreservesCrlfBoundaries() throws IOException {
        assertEquals(List.of("a\r\n", "b\r\n"),
                split("a\r\nb\r\n", SplitMode.LINE, Strategy.SINGLE_RECORD, 100));
        assertEquals(List.of("a\r\n", "b"),
                split("a\r\nb", SplitMode.LINE, Strategy.SINGLE_RECORD, 100));
        assertEquals(List.of("a\r\nb\r\n"),
                split("a\r\nb\r\n", SplitMode.LINE, Strategy.MULTI_RECORD, 6));
        assertEquals(List.of("a\r\n", "b\r\n"),
                split("a\r\nb\r\n", SplitMode.LINE, Strategy.MULTI_RECORD, 5));
    }

    @Test
    void lineExactlyAtLimitSucceedsAndOneByteAboveFails() throws IOException {
        assertEquals(List.of("12345\n"),
                split("12345\n", SplitMode.LINE, Strategy.SINGLE_RECORD, 6));
        assertThrows(PayloadTooLargeException.class,
                () -> split("123456\n", SplitMode.LINE, Strategy.SINGLE_RECORD, 6));
        assertEquals(List.of("12345\n", "ab\n"),
                split("12345\nab\n", SplitMode.LINE, Strategy.MULTI_RECORD, 6));
        assertThrows(PayloadTooLargeException.class,
                () -> split("ab\n123456\n", SplitMode.LINE, Strategy.MULTI_RECORD, 6));
        assertThrows(PayloadTooLargeException.class,
                () -> split("ééé", SplitMode.LINE, Strategy.SINGLE_RECORD, 5));
        assertEquals(List.of("ééé"),
                split("ééé", SplitMode.LINE, Strategy.SINGLE_RECORD, 6));
    }

    @Test
    void multiRecordPacksSeveralLinesPerBatchUpToLimit() throws IOException {
        assertEquals(List.of("aa\nbb\n", "cc\ndd\n", "ee\n"),
                split("aa\nbb\ncc\ndd\nee\n", SplitMode.LINE, Strategy.MULTI_RECORD, 6));
        assertEquals(List.of("aa\nbb\n", "cccc\n", "d\n"),
                split("aa\nbb\ncccc\nd\n", SplitMode.LINE, Strategy.MULTI_RECORD, 6));
        assertEquals(List.of("aa\nbb\ncc\ndd\nee\n"),
                split("aa\nbb\ncc\ndd\nee\n", SplitMode.LINE, Strategy.MULTI_RECORD, 0));
    }

    @Test
    void assembleModeJoinsRawBytesOrTerminatesLinesWithoutDoubling() throws IOException {
        List<byte[]> bare = List.of(bytes("one"), bytes("two"));
        assertEquals("onetwo", text(SageMakerTransformBatches.assemble(bare, AssembleMode.NONE)));
        assertEquals("one\ntwo\n", text(SageMakerTransformBatches.assemble(bare, AssembleMode.LINE)));

        List<byte[]> terminated = List.of(bytes("one\n"), bytes("two\n"));
        assertEquals("one\ntwo\n", text(SageMakerTransformBatches.assemble(terminated, AssembleMode.LINE)));

        List<byte[]> mixed = List.of(bytes("first"), bytes(""), bytes("third\n"), bytes("fourth"));
        assertEquals("first\nthird\nfourth\n", text(SageMakerTransformBatches.assemble(mixed, AssembleMode.LINE)));
        assertEquals("", text(SageMakerTransformBatches.assemble(List.of(), AssembleMode.LINE)));
    }

    private static List<String> split(String content, SplitMode splitMode, Strategy strategy, long limit)
            throws IOException {
        BatchReader reader = SageMakerTransformBatches.reader(
                new ByteArrayInputStream(bytes(content)), splitMode, strategy, limit);
        List<String> batches = new ArrayList<>();
        for (byte[] batch = reader.nextBatch(); batch != null; batch = reader.nextBatch()) {
            batches.add(new String(batch, StandardCharsets.UTF_8));
        }
        return batches;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(InputStream data) throws IOException {
        return new String(data.readAllBytes(), StandardCharsets.UTF_8);
    }
}
