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
 * Writes a block's values one after another, each in the same whole number of little-endian bytes: a
 * {@code byte} holding that number, then the values in the order they arrived. A block whose values are all
 * zero writes the number {@code 0} and nothing else. The number is the bytes the block's widest value needs,
 * from one to eight.
 *
 * <p>This terminal is meant for a block that a block codec such as zstd compresses afterwards. A compressor
 * finds a repeat as a byte string that occurred earlier in the block. {@link ForTerminal} hides such repeats:
 * it packs a width narrower than a byte against the next value, and lays 128 values out in lanes so that
 * neighbours are far apart in the bytes. A value then has different bytes depending on its position, and a
 * repeated tuple of values does not repeat in the bytes. Here a value always has the same bytes wherever it
 * sits, and a repeated tuple is a repeated byte string at a distance of tuple length times width, which is
 * what the compressor looks for. The bytes above a value's width are zero, which the compressor's entropy
 * coding stores in a fraction of a bit.
 *
 * <p>A block written without a compressor after it is larger than the same block from {@link ForTerminal}, so
 * use this terminal only for blocks that are compressed.
 *
 * <p>An instance reuses one buffer, so one thread at a time may use it.
 */
public final class ByteAlignedTerminal implements BlockTerminal {

    /** Frozen id of this terminal. */
    static final byte ID = (byte) 0x41;

    /** Room past the last value, since a value of 3 or 5 to 7 bytes is written and read as a whole int or long. */
    private static final int SLACK = Long.BYTES;

    private final byte[] bytes;

    public ByteAlignedTerminal(int blockSize) {
        this.bytes = new byte[blockSize * Long.BYTES + SLACK];
    }

    @Override
    public byte id() {
        return ID;
    }

    @Override
    public void encode(long[] block, int valueCount, DataOutput out) throws IOException {
        long or = 0;
        for (int i = 0; i < valueCount; i++) {
            or |= block[i];
        }
        final int bytesNeeded = (Long.SIZE - Long.numberOfLeadingZeros(or) + Byte.SIZE - 1) / Byte.SIZE;
        final int bytesPerValue = bytesNeeded;
        out.writeByte((byte) bytesPerValue);
        if (bytesPerValue == 0) {
            return;
        }
        switch (bytesPerValue) {
            case 1 -> {
                for (int i = 0; i < valueCount; i++) {
                    bytes[i] = (byte) block[i];
                }
            }
            case 2 -> {
                for (int i = 0; i < valueCount; i++) {
                    ByteUtils.writeShortLE((short) block[i], bytes, i * Short.BYTES);
                }
            }
            case 3 -> {
                for (int i = 0; i < valueCount; i++) {
                    ByteUtils.writeIntLE((int) block[i], bytes, i * 3);
                }
            }
            case 4 -> {
                for (int i = 0; i < valueCount; i++) {
                    ByteUtils.writeIntLE((int) block[i], bytes, i * Integer.BYTES);
                }
            }
            case 5, 6, 7, 8 -> {
                for (int i = 0, at = 0; i < valueCount; i++, at += bytesPerValue) {
                    ByteUtils.writeLongLE(block[i], bytes, at);
                }
            }
            default -> throw new AssertionError("a width is at most eight bytes: " + bytesPerValue);
        }
        out.writeBytes(bytes, valueCount * bytesPerValue);
    }

    @Override
    public void decode(DataInput in, int valueCount, long[] block) throws IOException {
        final int bytesPerValue = in.readByte();
        if (bytesPerValue < 0 || bytesPerValue > Long.BYTES) {
            throw new IOException("corrupt block: [" + bytesPerValue + "] bytes per value");
        }
        if (bytesPerValue == 0) {
            Arrays.fill(block, 0L);
            return;
        }
        in.readBytes(bytes, 0, valueCount * bytesPerValue);
        switch (bytesPerValue) {
            case 1 -> {
                for (int i = 0; i < valueCount; i++) {
                    block[i] = bytes[i] & 0xFFL;
                }
            }
            case 2 -> {
                for (int i = 0; i < valueCount; i++) {
                    block[i] = ByteUtils.readShortLE(bytes, i * Short.BYTES) & 0xFFFFL;
                }
            }
            case 3 -> {
                for (int i = 0; i < valueCount; i++) {
                    block[i] = ByteUtils.readIntLE(bytes, i * 3) & 0xFFFFFFL;
                }
            }
            case 4 -> {
                for (int i = 0; i < valueCount; i++) {
                    block[i] = ByteUtils.readIntLE(bytes, i * Integer.BYTES) & 0xFFFFFFFFL;
                }
            }
            case 5, 6, 7, 8 -> {
                final long mask = bytesPerValue == Long.BYTES ? -1L : (1L << (bytesPerValue * Byte.SIZE)) - 1;
                for (int i = 0, at = 0; i < valueCount; i++, at += bytesPerValue) {
                    block[i] = ByteUtils.readLongLE(bytes, at) & mask;
                }
            }
            default -> throw new AssertionError("the width was checked above: " + bytesPerValue);
        }
        Arrays.fill(block, valueCount, block.length, 0L);
    }
}
