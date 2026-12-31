/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.columnar.substrate;

import org.apache.lucene.store.ByteArrayDataInput;
import org.apache.lucene.store.DataInput;
import org.apache.lucene.store.DataOutput;
import org.apache.lucene.store.IndexInput;
import org.apache.lucene.util.ArrayUtil;
import org.apache.lucene.util.compress.LZ4;

import java.io.IOException;

/**
 * Compresses a block's bytes with LZ4, which finds a repeat as a byte string that occurred earlier in the block and
 * has no entropy stage after it. Decompression is the same for the fast and the high compression writer, so both
 * write the same codec id and a reader does not know which wrote a block.
 *
 * <p>The stored shape is the one of {@link ZstdBlockBytesCodec}: a marker, then for a compressed block the length
 * of the block before compression and the compressed bytes. A block whose bytes do not shrink is stored plain.
 *
 * <p>Holds scratch, so a reader and a writer each take their own rather than sharing one. The input a read hands
 * back views that scratch, so it is only good until the next block is read.
 */
final class Lz4BlockBytesCodec implements BlockBytesCodec {

    private static final byte STORED_PLAIN = 0;
    private static final byte STORED_COMPRESSED = 1;

    private final LZ4.FastCompressionHashTable fast;
    private final LZ4.HighCompressionHashTable high;
    private final Scratch block = new Scratch();
    private final Scratch compressed = new Scratch();
    private final ByteArrayDataInput decompressedInput = new ByteArrayDataInput();
    private byte[] decompressed = new byte[0];

    Lz4BlockBytesCodec(boolean highCompression) {
        this.fast = highCompression ? null : new LZ4.FastCompressionHashTable();
        this.high = highCompression ? new LZ4.HighCompressionHashTable() : null;
    }

    @Override
    public byte id() {
        return LZ4_ID;
    }

    @Override
    public void write(BlockEncoder encoder, DataOutput out) throws IOException {
        block.reset();
        encoder.encode(block);
        final int length = block.length;

        compressed.reset();
        if (high != null) {
            LZ4.compress(block.bytes, 0, length, compressed, high);
        } else {
            LZ4.compress(block.bytes, 0, length, compressed, fast);
        }
        final int size = compressed.length;
        if (vIntBytes(length) + size >= length) {
            out.writeByte(STORED_PLAIN);
            out.writeBytes(block.bytes, 0, length);
            return;
        }
        out.writeByte(STORED_COMPRESSED);
        out.writeVInt(length);
        out.writeBytes(compressed.bytes, 0, size);
    }

    @Override
    public DataInput read(IndexInput in, int length) throws IOException {
        if (in.readByte() == STORED_PLAIN) {
            return in;
        }
        final int uncompressed = in.readVInt();
        decompressed = ArrayUtil.growNoCopy(decompressed, uncompressed);
        LZ4.decompress(in, uncompressed, decompressed, 0);
        decompressedInput.reset(decompressed, 0, uncompressed);
        return decompressedInput;
    }

    private static int vIntBytes(int value) {
        return (Integer.SIZE - 1 - Integer.numberOfLeadingZeros(value | 1)) / 7 + 1;
    }

    /** A growable sink, reused across blocks so encoding one allocates nothing. */
    private static final class Scratch extends DataOutput {

        private byte[] bytes = new byte[0];
        private int length;

        void reset() {
            length = 0;
        }

        @Override
        public void writeByte(byte b) {
            bytes = ArrayUtil.grow(bytes, length + 1);
            bytes[length++] = b;
        }

        @Override
        public void writeBytes(byte[] src, int offset, int count) {
            bytes = ArrayUtil.grow(bytes, length + count);
            System.arraycopy(src, offset, bytes, length, count);
            length += count;
        }
    }
}
