/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.columnar.numeric;

import org.apache.lucene.store.ByteArrayDataInput;
import org.apache.lucene.store.ByteBuffersDataOutput;
import org.apache.lucene.store.ByteBuffersIndexInput;
import org.apache.lucene.store.Directory;
import org.elasticsearch.columnar.substrate.BlockBytesCodec;
import org.elasticsearch.test.ESTestCase;

import java.io.IOException;
import java.util.Arrays;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.lessThanOrEqualTo;

public class ByteAlignedTerminalTests extends ESTestCase {

    private static final int[] BLOCK_SIZES = { 128, 256, 2048 };

    private static int[] countsAround(int blockSize) {
        return new int[] {
            1,
            2,
            blockSize - 1,
            blockSize,
            blockSize + 1,
            2 * blockSize - 1,
            2 * blockSize,
            2 * blockSize + 1,
            3 * blockSize + randomIntBetween(1, blockSize - 1) };
    }

    private static long[] randomPattern(int n, int width, long seed) {
        return switch (randomIntBetween(0, 6)) {
            case 0 -> OrdinalPatterns.constant(n, OrdinalPatterns.top(width));
            case 1 -> OrdinalPatterns.repeatedTuple(n, OrdinalPatterns.tuple(randomFrom(2, 3, 4, 7, 8), width, seed));
            case 2 -> OrdinalPatterns.tupleRuns(n, randomFrom(2, 3, 7), randomIntBetween(1, 90), width, seed);
            case 3 -> OrdinalPatterns.singleValueRuns(n, randomIntBetween(1, 300), width, seed);
            case 4 -> OrdinalPatterns.monotonic(n, width, seed);
            case 5 -> OrdinalPatterns.uniform(n, width, seed);
            case 6 -> OrdinalPatterns.skewed(n, width, seed);
            default -> throw new AssertionError();
        };
    }

    public void testRoundTripThroughRealBlocksAndCodecs() throws IOException {
        for (int iteration = 0; iteration < 12; iteration++) {
            final int blockSize = BLOCK_SIZES[randomIntBetween(0, BLOCK_SIZES.length - 1)];
            final OrdinalTerminal terminal = randomFrom(OrdinalTerminal.values());
            final byte codec = randomBoolean() ? BlockBytesCodec.IDENTITY_ID : BlockBytesCodec.ZSTD_ID;
            final int width = randomIntBetween(1, 40);
            final long base = randomFrom(0L, 1L, 5_000L, 1L << 20);
            try (Directory dir = newDirectory()) {
                for (int n : countsAround(blockSize)) {
                    final long[] values = OrdinalPatterns.plus(randomPattern(n, width, randomLong()), base);
                    final NumericPipeline pipeline = NumericPipeline.compressedOrdinalPipeline(blockSize, terminal);
                    final LongBlocks.Metadata meta = OrdinalBlocks.write(dir, "t" + n, pipeline, codec, values);
                    assertThat(meta.terminalId(), equalTo(pipeline.terminalId()));
                    assertThat(meta.numBlocks(), equalTo((long) ((n + blockSize - 1) / blockSize)));
                    assertArrayEquals(values, OrdinalBlocks.readAll(dir, "t" + n, meta));
                }
            }
        }
    }

    public void testRandomAccessAcrossBlockTransitions() throws IOException {
        final int blockSize = 128;
        final OrdinalTerminal terminal = OrdinalTerminal.BYTE_ALIGNED;
        final long[] values = OrdinalPatterns.plus(OrdinalPatterns.tupleRuns(20 * blockSize + 33, 3, 40, 13, randomLong()), 100);
        try (Directory dir = newDirectory()) {
            final LongBlocks.Metadata meta = OrdinalBlocks.write(
                dir,
                "t",
                NumericPipeline.compressedOrdinalPipeline(blockSize, terminal),
                BlockBytesCodec.ZSTD_ID,
                values
            );
            final long[] positions = new long[400];
            for (int i = 0; i < positions.length; i++) {
                positions[i] = switch (i % 4) {
                    case 0 -> randomIntBetween(0, values.length - 1);
                    case 1 -> (long) blockSize * randomIntBetween(1, 20) - 1;
                    case 2 -> Math.min(values.length - 1, (long) blockSize * randomIntBetween(0, 20));
                    default -> values.length - 1 - randomIntBetween(0, 40);
                };
            }
            assertThat(OrdinalBlocks.valueAt(dir, "t", meta, positions, values), equalTo((long) positions.length));
        }
    }

    public void testEmptySequence() throws IOException {
        try (Directory dir = newDirectory()) {
            final LongBlocks.Metadata meta = OrdinalBlocks.write(
                dir,
                "t",
                NumericPipeline.compressedOrdinalPipeline(128, OrdinalTerminal.BYTE_ALIGNED),
                BlockBytesCodec.ZSTD_ID,
                new long[0]
            );
            assertThat(meta.numBlocks(), equalTo(0L));
            assertArrayEquals(new long[0], OrdinalBlocks.readAll(dir, "t", meta));
        }
    }

    public void testWidthIsPickedFromTheWidestValueOfTheBlock() throws IOException {
        final int blockSize = 128;
        for (int bits = 1; bits <= 64; bits++) {
            final long widest = bits == 64 ? Long.MIN_VALUE : 1L << (bits - 1);
            final int bytesNeeded = (bits + 7) / 8;
            assertThat(headerOf(blockSize, widest), equalTo(bytesNeeded));
        }
    }

    private static int headerOf(int blockSize, long widest) throws IOException {
        final long[] block = new long[blockSize];
        block[blockSize / 2] = widest;
        final ByteBuffersDataOutput out = new ByteBuffersDataOutput();
        new ByteAlignedTerminal(blockSize).encode(block, blockSize, out);
        return out.toArrayCopy()[0];
    }

    public void testPayloadIsExactlyOneHeaderByteAndConsecutiveValues() throws IOException {
        final int blockSize = 256;
        for (int valueCount : new int[] { 1, 7, blockSize - 1, blockSize }) {
            final long[] block = new long[blockSize];
            for (int i = 0; i < valueCount; i++) {
                block[i] = randomLongBetween(0, (1L << 20) - 1);
            }
            block[0] = 1L << 19;
            final long[] expected = Arrays.copyOf(block, blockSize);
            final ByteAlignedTerminal terminal = new ByteAlignedTerminal(blockSize);
            final ByteBuffersDataOutput out = new ByteBuffersDataOutput();
            terminal.encode(block, valueCount, out);
            final int bytesPerValue = 3;
            assertThat(out.size(), equalTo(1L + (long) valueCount * bytesPerValue));
            final byte[] bytes = out.toArrayCopy();
            for (int i = 0; i < valueCount; i++) {
                long read = 0;
                for (int b = 0; b < bytesPerValue; b++) {
                    read |= (bytes[1 + i * bytesPerValue + b] & 0xFFL) << (8 * b);
                }
                assertThat("value [" + i + "] sits at its own position", read, equalTo(expected[i]));
            }
            final long[] decoded = new long[blockSize];
            Arrays.fill(decoded, -1L);
            terminal.decode(new ByteBuffersIndexInput(out.toDataInput(), "block"), valueCount, decoded);
            assertArrayEquals(Arrays.copyOf(expected, blockSize), decoded);
        }
    }

    public void testAllZeroBlockCostsTheHeaderOnly() throws IOException {
        final ByteAlignedTerminal terminal = new ByteAlignedTerminal(128);
        final ByteBuffersDataOutput out = new ByteBuffersDataOutput();
        terminal.encode(new long[128], 100, out);
        assertThat(out.size(), equalTo(1L));
        final long[] decoded = new long[128];
        Arrays.fill(decoded, 5L);
        terminal.decode(new ByteBuffersIndexInput(out.toDataInput(), "block"), 100, decoded);
        assertArrayEquals(new long[128], decoded);
    }

    public void testNegativeAndFullRangeValuesRoundTripAtEightBytes() throws IOException {
        final long[] block = new long[128];
        for (int i = 0; i < block.length; i++) {
            block[i] = randomFrom(-1L, Long.MIN_VALUE, Long.MAX_VALUE, randomLong(), 0L);
        }
        final ByteAlignedTerminal terminal = new ByteAlignedTerminal(128);
        final ByteBuffersDataOutput out = new ByteBuffersDataOutput();
        terminal.encode(block.clone(), 128, out);
        final long[] decoded = new long[128];
        terminal.decode(new ByteBuffersIndexInput(out.toDataInput(), "block"), 128, decoded);
        assertArrayEquals(block, decoded);
    }

    public void testCorruptWidthIsRejected() {
        final ByteBuffersDataOutput out = new ByteBuffersDataOutput();
        out.writeByte((byte) 9);
        final ByteAlignedTerminal terminal = new ByteAlignedTerminal(128);
        expectThrows(IOException.class, () -> terminal.decode(new ByteBuffersIndexInput(out.toDataInput(), "block"), 1, new long[128]));
    }

    public void testTerminalRebuildsFromItsId() {
        final NumericPipeline written = NumericPipeline.compressedOrdinalPipeline(2048, OrdinalTerminal.BYTE_ALIGNED);
        final NumericPipeline rebuilt = NumericPipeline.Registry.rebuild(written.terminalId(), written.transformIds(), 2048);
        assertThat(rebuilt.terminalId(), equalTo(written.terminalId()));
        assertThat(rebuilt.terminal().getClass(), equalTo(ByteAlignedTerminal.class));
    }

    public void testStoredBytesNeverExceedTheBlockPlusTheFireBitmaskTheWidthHeaderAndTheCodecMarker() throws IOException {
        final int blockSize = 2048;
        final long[] values = OrdinalPatterns.uniform(5 * blockSize + 11, 16, randomLong());
        try (Directory dir = newDirectory()) {
            final long rawPayload = values.length * 2L;
            final LongBlocks.Metadata meta = OrdinalBlocks.write(
                dir,
                "t",
                new NumericPipeline(new BlockTransform[0], new ByteAlignedTerminal(blockSize), blockSize),
                BlockBytesCodec.ZSTD_ID,
                values
            );
            final long perBlockOverhead = 3;
            assertThat(
                OrdinalBlocks.sizes(dir, "t", meta).blockBytes(),
                lessThanOrEqualTo(rawPayload + meta.numBlocks() * perBlockOverhead)
            );
        }
    }

    public void testDecodeConsumesExactlyTheEncodedBytes() throws IOException {
        for (int blockSize : new int[] { 128, 256, 2048, 8192 }) {
            final ByteAlignedTerminal terminal = new ByteAlignedTerminal(blockSize);
            for (int width = 8; width >= 0; width--) {
                final long mask = width == 8 ? -1L : (1L << (8 * width)) - 1;
                for (int count : new int[] { 1, 2, blockSize - 1, blockSize }) {
                    final long[] values = new long[blockSize];
                    Arrays.fill(values, -1L);
                    for (int i = 0; i < count; i++) {
                        values[i] = randomLong() & mask;
                    }
                    values[0] = mask;
                    final ByteBuffersDataOutput out = new ByteBuffersDataOutput();
                    terminal.encode(values, count, out);
                    final int length = Math.toIntExact(out.size());
                    assertThat(length, equalTo(1 + count * width));
                    out.writeInt(0x12345678);
                    final ByteArrayDataInput input = new ByteArrayDataInput(out.toArrayCopy());
                    final long[] decoded = new long[blockSize];
                    Arrays.fill(decoded, 123L);
                    terminal.decode(input, count, decoded);
                    assertThat(input.getPosition(), equalTo(length));
                    assertThat(input.readInt(), equalTo(0x12345678));
                    assertArrayEquals(Arrays.copyOf(values, count), Arrays.copyOf(decoded, count));
                    for (int i = count; i < blockSize; i++) {
                        assertThat(decoded[i], equalTo(0L));
                    }
                }
            }
        }
    }

    public void testSignedExtremesRoundTripThroughTheOrdinalPipeline() throws IOException {
        final long[][] cases = {
            { Long.MIN_VALUE, Long.MAX_VALUE },
            { Long.MIN_VALUE, Long.MIN_VALUE + 1 },
            { Long.MAX_VALUE, Long.MAX_VALUE - 1 },
            { -1, 0 },
            { -5000, -4999 },
            { 0, 0 } };
        final NumericBlockEncoder encoder = new NumericBlockEncoder(
            NumericPipeline.compressedOrdinalPipeline(128, OrdinalTerminal.BYTE_ALIGNED),
            128
        );
        for (long[] values : cases) {
            final long[] block = new long[128];
            Arrays.fill(block, 77L);
            System.arraycopy(values, 0, block, 0, values.length);
            final ByteBuffersDataOutput out = new ByteBuffersDataOutput();
            encoder.encode(block, values.length, out);
            final int length = Math.toIntExact(out.size());
            out.writeInt(0x12345678);
            final ByteArrayDataInput input = new ByteArrayDataInput(out.toArrayCopy());
            encoder.decode(input, values.length, block);
            assertThat(input.getPosition(), equalTo(length));
            assertThat(input.readInt(), equalTo(0x12345678));
            assertArrayEquals(values, Arrays.copyOf(block, values.length));
        }
    }
}
