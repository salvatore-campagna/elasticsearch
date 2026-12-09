/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.columnar.numeric;

import org.apache.lucene.store.ByteBuffersDirectory;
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
 * Stores the same fixed-seed sequences through every ordinal terminal at every width from 1 to 63 bits, with
 * zstd per block of 2048 as a compressed dictionary column does, and logs one {@code WIDTHSWEEP|} row per
 * case and arm for a script to turn into a CSV.
 *
 * <p>Supported range: a width of 1 to 63 bits. A dictionary ordinal is an {@code int}, so 1 to 31 bits is the
 * range an ordinal can take; wider widths exercise the general numeric terminal only. 64 bits is excluded
 * because a non-negative sequence cannot need it, and negative values are covered by {@code ByteAlignedTerminalTests}.
 * The consecutive tight arm stops at 56 bits, as its test implementation does. A block whose values are all
 * equal needs no width at all and is swept apart, in {@link #testConstantBlocksNeedNoWidth}.
 *
 * <p>The arms differ only in the terminal. Offset stage, block size, codec, compressor level and the
 * values are the same. The test asserts that every arm reads back every value; it asserts nothing about
 * which arm is smaller.
 */
public class OrdinalWidthSweepTests extends ESTestCase {

    private static final Logger logger = LogManager.getLogger(OrdinalWidthSweepTests.class);

    private static final int BLOCK = 2048;
    private static final int MAX_WIDTH = 63;
    private static final int MAX_TIGHT_WIDTH = 56;
    private static final int[] LENGTHS = { 1000, BLOCK, 10_000 };
    private static final long SEED = 20261207L;

    private record Pattern(String name, int length, IntFunction<long[]> ofWidth) {}

    private static List<Pattern> patterns(int n) {
        final List<Pattern> patterns = new ArrayList<>();
        patterns.add(new Pattern("alternating-pair", n, w -> OrdinalPatterns.repeatedTuple(n, OrdinalPatterns.extremeTuple(2, w, SEED))));
        for (int length : new int[] { 3, 5, 7 }) {
            patterns.add(
                new Pattern("tuple-" + length, n, w -> OrdinalPatterns.repeatedTuple(n, OrdinalPatterns.extremeTuple(length, w, SEED)))
            );
        }
        patterns.add(new Pattern("tuple-runs-2x88", n, w -> OrdinalPatterns.extremeTupleRuns(n, 2, 88, w, SEED)));
        patterns.add(new Pattern("uniform", n, w -> OrdinalPatterns.uniform(n, w, SEED)));
        patterns.add(new Pattern("head-with-outliers", n, w -> OrdinalPatterns.headWithWideOutliers(n, BLOCK, w, SEED)));
        final int copies = Math.max(1, n / 64);
        patterns.add(new Pattern("clustered", 64 * copies, w -> OrdinalPatterns.spreadClustered(64, copies, w, SEED)));
        patterns.add(
            new Pattern(
                "shuffled",
                64 * copies,
                w -> OrdinalPatterns.shuffledCopy(OrdinalPatterns.spreadClustered(64, copies, w, SEED), SEED)
            )
        );
        return patterns;
    }

    private enum Arm {
        FOR,
        BYTE_ALIGNED,
        FOR_ROUNDED_WIDTH,
        CONSECUTIVE_TIGHT;

        boolean registered() {
            return this == FOR || this == BYTE_ALIGNED;
        }

        NumericPipeline pipeline(int width) {
            return switch (this) {
                case FOR -> NumericPipeline.compressedOrdinalPipeline(BLOCK, OrdinalTerminal.FOR);
                case BYTE_ALIGNED -> NumericPipeline.compressedOrdinalPipeline(BLOCK, OrdinalTerminal.BYTE_ALIGNED);
                case FOR_ROUNDED_WIDTH -> new NumericPipeline(
                    new BlockTransform[] { OffsetTransform.INSTANCE },
                    new FixedWidthTerminals.RoundedUpInterleaved(BLOCK),
                    BLOCK
                );
                case CONSECUTIVE_TIGHT -> new NumericPipeline(
                    new BlockTransform[] { OffsetTransform.INSTANCE },
                    new FixedWidthTerminals.Sequential(width),
                    BLOCK
                );
            };
        }
    }

    /** The widest value of each block once the offset stage has run, which is the width a terminal is asked to store. */
    private static int[] effectiveWidths(long[] values) throws IOException {
        final int blocks = (values.length + BLOCK - 1) / BLOCK;
        final int[] widths = new int[blocks];
        final long[] block = new long[BLOCK];
        for (int b = 0; b < blocks; b++) {
            final int count = Math.min(BLOCK, values.length - b * BLOCK);
            System.arraycopy(values, b * BLOCK, block, 0, count);
            OffsetTransform.INSTANCE.tryEncode(block, count, new MetadataBuffer());
            long or = 0;
            for (int i = 0; i < count; i++) {
                or |= block[i];
            }
            widths[b] = Long.SIZE - Long.numberOfLeadingZeros(or);
        }
        return widths;
    }

    private void sweep(String patternName, int width, long[] values, int[] effective) throws IOException {
        int min = Integer.MAX_VALUE;
        int max = 0;
        for (int w : effective) {
            min = Math.min(min, w);
            max = Math.max(max, w);
        }
        for (Arm arm : Arm.values()) {
            if (arm == Arm.CONSECUTIVE_TIGHT && width > MAX_TIGHT_WIDTH) {
                continue;
            }
            final NumericPipeline pipeline = arm.pipeline(width);
            try (Directory dir = new ByteBuffersDirectory()) {
                final LongBlocks.Metadata meta = OrdinalBlocks.write(dir, "z", pipeline, BlockBytesCodec.ZSTD_ID, values);
                final OrdinalBlocks.Sizes sizes = OrdinalBlocks.sizes(dir, "z", meta);
                final LongBlocks.Metadata raw = OrdinalBlocks.write(dir, "i", pipeline, BlockBytesCodec.IDENTITY_ID, values);
                final long identity = OrdinalBlocks.sizes(dir, "i", raw).blockBytes();
                if (arm.registered()) {
                    assertArrayEquals(values, OrdinalBlocks.readAll(dir, "z", meta));
                } else {
                    final long[] decoded = new long[values.length];
                    OrdinalBlocks.encodeDecode(pipeline, BlockBytesCodec.ZSTD_ID, values, decoded);
                    assertArrayEquals(values, decoded);
                }
                assertThat(sizes.blockBytes(), lessThanOrEqualTo(identity + meta.numBlocks()));
                logger.info(
                    "WIDTHSWEEP|pattern={}|width={}|n={}|effMin={}|effMax={}|arm={}|terminalId={}|block={}|nav={}|meta={}|total={}|identityBlock={}|roundTrip=ok",
                    patternName,
                    width,
                    values.length,
                    min,
                    max,
                    arm,
                    pipeline.terminalId(),
                    sizes.blockBytes(),
                    sizes.navigationBytes(),
                    sizes.metadataBytes(),
                    sizes.total(),
                    identity
                );
            }
        }
    }

    public void testEveryWidthEveryPattern() throws IOException {
        for (int n : LENGTHS) {
            for (int width = 1; width <= MAX_WIDTH; width++) {
                for (Pattern pattern : patterns(n)) {
                    final long[] values = pattern.ofWidth().apply(width);
                    final int[] effective = effectiveWidths(values);
                    for (int block = 0; block < effective.length; block++) {
                        assertThat(
                            "pattern ["
                                + pattern.name()
                                + "] width ["
                                + width
                                + "] n ["
                                + n
                                + "] block ["
                                + block
                                + "] needs the width asked for",
                            effective[block],
                            equalTo(width)
                        );
                    }
                    sweep(pattern.name(), width, values, effective);
                }
            }
        }
    }

    public void testConstantBlocksNeedNoWidth() throws IOException {
        for (int n : LENGTHS) {
            for (int width : new int[] { 1, 8, 13, 16, 24, 31, 63 }) {
                final long[] values = OrdinalPatterns.constant(n, OrdinalPatterns.top(width));
                final int[] effective = effectiveWidths(values);
                for (int w : effective) {
                    assertThat("the offset stage takes a constant block to zero", w, equalTo(0));
                }
                sweep("constant-zero-width", width, values, effective);
            }
        }
    }
}
