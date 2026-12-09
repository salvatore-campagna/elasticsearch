/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.columnar.numeric;

import org.apache.lucene.store.DataInput;
import org.apache.lucene.store.DataOutput;

import java.io.IOException;
import java.util.Arrays;

/**
 * Terminals that hold the width of every value fixed, so that an experiment can change the arrangement of
 * the bytes without changing the width, or the width without changing the arrangement. None of them is
 * registered, so a column cannot be written with one.
 */
final class FixedWidthTerminals {

    private FixedWidthTerminals() {}

    /** The lanes {@link ForUtil} lays a block out in, at a width the caller names rather than the data's. */
    static final class Interleaved implements BlockTerminal {

        private final int bitsPerValue;
        private final DocValuesForUtil forUtil;

        Interleaved(int bitsPerValue, int blockSize) {
            this.bitsPerValue = bitsPerValue;
            this.forUtil = new DocValuesForUtil(blockSize);
        }

        @Override
        public byte id() {
            return 0x7a;
        }

        @Override
        public void encode(long[] block, int valueCount, DataOutput out) throws IOException {
            Arrays.fill(block, valueCount, block.length, 0L);
            forUtil.encode(block, bitsPerValue, out);
        }

        @Override
        public void decode(DataInput in, int valueCount, long[] block) throws IOException {
            forUtil.decode(bitsPerValue, in, block);
        }
    }

    /** Consecutive values packed bit after bit, least significant bit first, with no padding between them. */
    static final class Sequential implements BlockTerminal {

        private final int bitsPerValue;

        Sequential(int bitsPerValue) {
            assert bitsPerValue >= 1 && bitsPerValue <= 56 : bitsPerValue;
            this.bitsPerValue = bitsPerValue;
        }

        @Override
        public byte id() {
            return 0x7b;
        }

        @Override
        public void encode(long[] block, int valueCount, DataOutput out) throws IOException {
            final byte[] bytes = new byte[(valueCount * bitsPerValue + 7) / 8];
            long bit = 0;
            for (int i = 0; i < valueCount; i++) {
                assert block[i] >>> bitsPerValue == 0 : "value [" + block[i] + "] needs more than [" + bitsPerValue + "] bits";
                for (int b = 0; b < bitsPerValue; b++, bit++) {
                    if (((block[i] >>> b) & 1L) != 0) {
                        bytes[(int) (bit >>> 3)] |= (byte) (1 << (bit & 7));
                    }
                }
            }
            out.writeBytes(bytes, bytes.length);
        }

        @Override
        public void decode(DataInput in, int valueCount, long[] block) throws IOException {
            final byte[] bytes = new byte[(valueCount * bitsPerValue + 7) / 8];
            in.readBytes(bytes, 0, bytes.length);
            long bit = 0;
            for (int i = 0; i < valueCount; i++) {
                long value = 0;
                for (int b = 0; b < bitsPerValue; b++, bit++) {
                    value |= (long) ((bytes[(int) (bit >>> 3)] >>> (bit & 7)) & 1) << b;
                }
                block[i] = value;
            }
            Arrays.fill(block, valueCount, block.length, 0L);
        }
    }

    /** Consecutive values in a fixed number of little-endian bytes, whatever the data needs. */
    static final class SequentialBytes implements BlockTerminal {

        private final int bytesPerValue;

        SequentialBytes(int bytesPerValue) {
            this.bytesPerValue = bytesPerValue;
        }

        @Override
        public byte id() {
            return 0x7c;
        }

        @Override
        public void encode(long[] block, int valueCount, DataOutput out) throws IOException {
            for (int i = 0; i < valueCount; i++) {
                for (int b = 0; b < bytesPerValue; b++) {
                    out.writeByte((byte) (block[i] >>> (Byte.SIZE * b)));
                }
            }
        }

        @Override
        public void decode(DataInput in, int valueCount, long[] block) throws IOException {
            for (int i = 0; i < valueCount; i++) {
                long value = 0;
                for (int b = 0; b < bytesPerValue; b++) {
                    value |= (in.readByte() & 0xFFL) << (Byte.SIZE * b);
                }
                block[i] = value;
            }
            Arrays.fill(block, valueCount, block.length, 0L);
        }
    }

    /** {@link ForUtil}'s lanes at the width the data needs rounded up to a whole byte, the width passed in rather than packed to. */
    static final class RoundedUpInterleaved implements BlockTerminal {

        private final DocValuesForUtil forUtil;

        RoundedUpInterleaved(int blockSize) {
            this.forUtil = new DocValuesForUtil(blockSize);
        }

        @Override
        public byte id() {
            return 0x7d;
        }

        @Override
        public void encode(long[] block, int valueCount, DataOutput out) throws IOException {
            Arrays.fill(block, valueCount, block.length, 0L);
            long or = 0;
            for (long l : block) {
                or |= l;
            }
            final int bits = or == 0 ? 0 : Long.SIZE - Long.numberOfLeadingZeros(or);
            final int rounded = bits == 0 ? 0 : Math.min(Long.SIZE, (bits + 7) / 8 * 8);
            out.writeVInt(rounded);
            if (rounded > 0) {
                forUtil.encode(block, rounded, out);
            }
        }

        @Override
        public void decode(DataInput in, int valueCount, long[] block) throws IOException {
            final int bits = in.readVInt();
            if (bits == 0) {
                Arrays.fill(block, 0L);
            } else {
                forUtil.decode(bits, in, block);
            }
        }
    }
}
