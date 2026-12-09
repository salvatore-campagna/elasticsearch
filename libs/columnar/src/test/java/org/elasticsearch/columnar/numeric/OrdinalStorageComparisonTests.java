/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.columnar.numeric;

import org.apache.lucene.store.Directory;
import org.elasticsearch.columnar.substrate.BlockBytesCodec;
import org.elasticsearch.logging.LogManager;
import org.elasticsearch.logging.Logger;
import org.elasticsearch.test.ESTestCase;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.lessThanOrEqualTo;

/**
 * Compares how the three ordinal terminals store the same deterministic sequences, through the writer and the
 * compressor a dictionary column uses. Every row of the table is logged on a line starting with
 * {@code STORAGE|}, {@code ISOLATION|} or {@code SWEEP|}, so a script can lift the table out of the test
 * output. The assertions are the invariants every arm must keep, not a claim that one arm wins: which one is
 * smaller is the finding, and differs by pattern.
 */
public class OrdinalStorageComparisonTests extends ESTestCase {

    private static final Logger logger = LogManager.getLogger(OrdinalStorageComparisonTests.class);

    private static final int BLOCK = 2048;
    private static final int VALUES = 20_000;
    private static final int[] WIDTHS = { 7, 8, 9, 12, 13, 15, 16, 17, 23, 24, 25 };
    private static final long SEED = 20261206L;

    private record Pattern(String name, int values, IntFunction<long[]> ofWidth) {}

    private static List<Pattern> patterns() {
        final List<Pattern> patterns = new ArrayList<>();
        patterns.add(new Pattern("constant", VALUES, w -> OrdinalPatterns.constant(VALUES, OrdinalPatterns.top(w))));
        patterns.add(
            new Pattern("alternating-pair", VALUES, w -> OrdinalPatterns.repeatedTuple(VALUES, OrdinalPatterns.tuple(2, w, SEED)))
        );
        for (int length : new int[] { 3, 4, 7, 8 }) {
            patterns.add(
                new Pattern("tuple-" + length, VALUES, w -> OrdinalPatterns.repeatedTuple(VALUES, OrdinalPatterns.tuple(length, w, SEED)))
            );
        }
        patterns.add(new Pattern("pair-runs-88", VALUES, w -> OrdinalPatterns.tupleRuns(VALUES, 2, 88, w, SEED)));
        patterns.add(new Pattern("tuple7-runs-30", VALUES, w -> OrdinalPatterns.tupleRuns(VALUES, 7, 30, w, SEED)));
        for (int run : new int[] { 2, 3, 177 }) {
            patterns.add(new Pattern("single-runs-" + run, VALUES, w -> OrdinalPatterns.singleValueRuns(VALUES, run, w, SEED)));
        }
        patterns.add(new Pattern("monotonic", VALUES, w -> OrdinalPatterns.monotonic(VALUES, w, SEED)));
        patterns.add(new Pattern("uniform", VALUES, w -> OrdinalPatterns.uniform(VALUES, w, SEED)));
        patterns.add(new Pattern("skewed-head-16", VALUES, w -> OrdinalPatterns.skewed(VALUES, w, SEED)));
        patterns.add(
            new Pattern(
                "pair-with-outliers",
                VALUES,
                w -> OrdinalPatterns.repetitiveWithOutliers(VALUES, 2, Math.max(2, w - 6), 500, w, SEED)
            )
        );
        patterns.add(new Pattern("clustered-64x312", 64 * 312, w -> OrdinalPatterns.clustered(64, 312, w, SEED)));
        patterns.add(new Pattern("shuffled-64x312", 64 * 312, w -> OrdinalPatterns.shuffled(64, 312, w, SEED)));
        return patterns;
    }

    private record Written(OrdinalBlocks.Sizes sizes, long identityBlockBytes) {}

    private Written writeThrough(OrdinalTerminal terminal, long[] values) throws IOException {
        final NumericPipeline pipeline = NumericPipeline.compressedOrdinalPipeline(BLOCK, terminal);
        try (Directory dir = newDirectory()) {
            final LongBlocks.Metadata meta = OrdinalBlocks.write(dir, "z", pipeline, BlockBytesCodec.ZSTD_ID, values);
            assertArrayEquals(
                "the sequence reads back through a reader built from the metadata",
                values,
                OrdinalBlocks.readAll(dir, "z", meta)
            );
            assertThat(meta.terminalId(), equalTo(pipeline.terminalId()));
            final OrdinalBlocks.Sizes sizes = OrdinalBlocks.sizes(dir, "z", meta);
            final LongBlocks.Metadata raw = OrdinalBlocks.write(dir, "i", pipeline, BlockBytesCodec.IDENTITY_ID, values);
            final long identity = OrdinalBlocks.sizes(dir, "i", raw).blockBytes();
            assertThat(
                "a block the compressor cannot shrink costs the marker and nothing else",
                sizes.blockBytes(),
                lessThanOrEqualTo(identity + meta.numBlocks())
            );
            return new Written(sizes, identity);
        }
    }

    public void testStorageComparisonAcrossPatternsAndWidths() throws IOException {
        for (Pattern pattern : patterns()) {
            for (int width : WIDTHS) {
                final long[] values = pattern.ofWidth().apply(width);
                final Written forWritten = writeThrough(OrdinalTerminal.FOR, values);
                final Written byteWritten = writeThrough(OrdinalTerminal.BYTE_ALIGNED, values);
                if (pattern.name().equals("constant")) {
                    final long blocks = (values.length + BLOCK - 1) / BLOCK;
                    for (Written w : new Written[] { forWritten, byteWritten }) {
                        assertThat("a constant block collapses to its headers", w.sizes().blockBytes(), lessThanOrEqualTo(blocks * 8));
                    }
                }
                logger.info(
                    "STORAGE|{}|{}|{}|for={}|{}|{}|{}|byte={}|{}|{}|{}",
                    pattern.name(),
                    width,
                    values.length,
                    forWritten.sizes().blockBytes(),
                    forWritten.identityBlockBytes(),
                    forWritten.sizes().navigationBytes(),
                    forWritten.sizes().metadataBytes(),
                    byteWritten.sizes().blockBytes(),
                    byteWritten.identityBlockBytes(),
                    byteWritten.sizes().navigationBytes(),
                    byteWritten.sizes().metadataBytes()
                );
            }
        }
    }

    private long isolate(BlockTerminal terminal, long[] values) throws IOException {
        final long[] decoded = new long[values.length];
        final NumericPipeline pipeline = new NumericPipeline(new BlockTransform[0], terminal, BLOCK);
        final long bytes = OrdinalBlocks.encodeDecode(pipeline, BlockBytesCodec.ZSTD_ID, values, decoded);
        assertArrayEquals(values, decoded);
        return bytes;
    }

    public void testIsolatingWidthFromArrangement() throws IOException {
        for (Pattern pattern : patterns()) {
            for (int width : WIDTHS) {
                final long[] values = pattern.ofWidth().apply(width);
                final int alignedBytes = (width + 7) / 8;
                final long interleavedAtWidth = isolate(new FixedWidthTerminals.Interleaved(width, BLOCK), values);
                final long sequentialAtWidth = isolate(new FixedWidthTerminals.Sequential(width), values);
                final long interleavedAligned = isolate(new FixedWidthTerminals.Interleaved(alignedBytes * 8, BLOCK), values);
                final long sequentialAligned = isolate(new FixedWidthTerminals.SequentialBytes(alignedBytes), values);
                if (width % 8 == 0) {
                    assertThat("at a byte width the two widths are the same bytes", interleavedAtWidth, equalTo(interleavedAligned));
                    assertThat("at a byte width the two widths are the same bytes", sequentialAtWidth, equalTo(sequentialAligned));
                }
                logger.info(
                    "ISOLATION|{}|{}|{}|interleaved-width={}|sequential-width={}|interleaved-aligned={}|sequential-aligned={}",
                    pattern.name(),
                    width,
                    values.length,
                    interleavedAtWidth,
                    sequentialAtWidth,
                    interleavedAligned,
                    sequentialAligned
                );
            }
        }
    }

    public void testSizesAroundTheCompressionUnitAndOffsets() throws IOException {
        final int[] counts = { 1, 2047, 2048, 2049, 4095, 4096, 4097, 100_000 };
        final long[] bases = { 0L, 5_000L, 1L << 20 };
        for (long base : bases) {
            for (int n : counts) {
                final long[] values = OrdinalPatterns.plus(OrdinalPatterns.tupleRuns(n, 2, 88, 13, SEED), base);
                final Written forWritten = writeThrough(OrdinalTerminal.FOR, values);
                final Written byteWritten = writeThrough(OrdinalTerminal.BYTE_ALIGNED, values);
                logger.info(
                    "SWEEP|pair-runs-88|13|base={}|n={}|for={}|byte={}",
                    base,
                    n,
                    forWritten.sizes().total(),
                    byteWritten.sizes().total()
                );
            }
        }
    }

    /**
     * The walked-pairs column that the aligned terminal stores larger than {@code FOR}: tuples whose terms advance by a
     * fixed step, each repeated for a run. Varying the run and putting the tuples in a shuffled order says whether the
     * regression is the progression across tuples or the repetition within them.
     */
    public void testWalkedPairsRegressionByRunAndOrder() throws IOException {
        final int vocabulary = 200;
        final int values = 16_384;
        for (int run : new int[] { 1, 2, 4, 8, 16 }) {
            final int tuples = values / (2 * run);
            final long[][] pairs = new long[tuples][];
            for (int t = 0; t < tuples; t++) {
                pairs[t] = new long[] { (2L * t) % vocabulary + 1, (31L * t + 7) % vocabulary + 1 };
            }
            for (boolean shuffled : new boolean[] { false, true }) {
                final long[][] ordered = pairs.clone();
                if (shuffled) {
                    final java.util.Random r = new java.util.Random(SEED);
                    for (int i = ordered.length - 1; i > 0; i--) {
                        final int j = r.nextInt(i + 1);
                        final long[] t = ordered[i];
                        ordered[i] = ordered[j];
                        ordered[j] = t;
                    }
                }
                final long[] sequence = new long[tuples * 2 * run];
                int at = 0;
                for (long[] pair : ordered) {
                    for (int r = 0; r < run; r++) {
                        sequence[at++] = pair[0];
                        sequence[at++] = pair[1];
                    }
                }
                final long forBytes = isolateWithOffset(OrdinalTerminal.FOR, sequence);
                final long byteBytes = isolateWithOffset(OrdinalTerminal.BYTE_ALIGNED, sequence);
                logger.info(
                    "WALKED|run={}|order={}|values={}|for={}|byte={}",
                    run,
                    shuffled ? "shuffled" : "walked",
                    sequence.length,
                    forBytes,
                    byteBytes
                );
            }
        }
    }

    private long isolateWithOffset(OrdinalTerminal terminal, long[] values) throws IOException {
        try (Directory dir = newDirectory()) {
            final NumericPipeline pipeline = NumericPipeline.compressedOrdinalPipeline(BLOCK, terminal);
            final LongBlocks.Metadata meta = OrdinalBlocks.write(dir, "w", pipeline, BlockBytesCodec.ZSTD_ID, values);
            assertArrayEquals(values, OrdinalBlocks.readAll(dir, "w", meta));
            return OrdinalBlocks.sizes(dir, "w", meta).blockBytes();
        }
    }
}
