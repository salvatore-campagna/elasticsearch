/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.columnar.numeric;

import org.apache.lucene.store.ByteBuffersDataOutput;
import org.apache.lucene.store.ByteBuffersIndexInput;
import org.apache.lucene.store.DataInput;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexInput;
import org.apache.lucene.store.IndexOutput;
import org.elasticsearch.columnar.FormatVersion;
import org.elasticsearch.columnar.substrate.BlockBytesCodec;

import java.io.IOException;

/** Writes a sequence through {@link LongBlocks} and reads it back, so a size is what a column really stores. */
public final class OrdinalBlocks {

    /** The bytes a sequence occupies, by what they are for. */
    public record Sizes(long blockBytes, long navigationBytes, long metadataBytes) {
        public long total() {
            return blockBytes + navigationBytes + metadataBytes;
        }
    }

    private OrdinalBlocks() {}

    /** Writes {@code values} and answers where they landed; the directory keeps the files under {@code name}. */
    public static LongBlocks.Metadata write(Directory dir, String name, NumericPipeline pipeline, byte codecId, long[] values)
        throws IOException {
        try (
            IndexOutput data = dir.createOutput(name + ".data", IOContext.DEFAULT);
            IndexOutput navigation = dir.createOutput(name + ".nav", IOContext.DEFAULT)
        ) {
            final LongBlocks.Writer writer = new LongBlocks.Writer(pipeline, BlockBytesCodec.forId(codecId), data, navigation);
            for (long value : values) {
                writer.add(value);
            }
            return writer.finish();
        }
    }

    public static Sizes sizes(Directory dir, String name, LongBlocks.Metadata meta) throws IOException {
        final ByteBuffersDataOutput metadata = new ByteBuffersDataOutput();
        meta.writeTo(metadata, FormatVersion.CURRENT);
        return new Sizes(dir.fileLength(name + ".data"), dir.fileLength(name + ".nav"), metadata.size());
    }

    /** Reads every block through a reader built from the metadata alone, as a segment is opened. */
    static long[] readAll(Directory dir, String name, LongBlocks.Metadata meta) throws IOException {
        try (
            IndexInput data = dir.openInput(name + ".data", IOContext.DEFAULT);
            IndexInput nav = dir.openInput(name + ".nav", IOContext.DEFAULT)
        ) {
            final LongBlocks.Reader reader = new LongBlocks.Reader(meta, data, nav);
            final long[] out = new long[Math.toIntExact(meta.numValues())];
            for (long block = 0; block < meta.numBlocks(); block++) {
                final long[] decoded = reader.block(block);
                final int from = Math.toIntExact(block * meta.blockSize());
                System.arraycopy(decoded, 0, out, from, Math.min(meta.blockSize(), out.length - from));
            }
            return out;
        }
    }

    /** Reads the blocks in {@code order}, which is how random access reaches them. */
    static long valueAt(Directory dir, String name, LongBlocks.Metadata meta, long[] positions, long[] expected) throws IOException {
        long checked = 0;
        try (
            IndexInput data = dir.openInput(name + ".data", IOContext.DEFAULT);
            IndexInput nav = dir.openInput(name + ".nav", IOContext.DEFAULT)
        ) {
            final LongBlocks.Reader reader = new LongBlocks.Reader(meta, data, nav);
            for (long position : positions) {
                final long[] block = reader.block(position / meta.blockSize());
                if (block[(int) (position % meta.blockSize())] != expected[(int) position]) {
                    throw new AssertionError(
                        "value at ["
                            + position
                            + "] read back as ["
                            + block[(int) (position % meta.blockSize())]
                            + "], expected ["
                            + expected[(int) position]
                            + "]"
                    );
                }
                checked++;
            }
        }
        return checked;
    }

    /**
     * The bytes a block-level pipeline stores for {@code values}, one block at a time through the codec, and
     * the values read back through that pipeline. Used for pipelines no reader can be rebuilt for.
     */
    static long encodeDecode(NumericPipeline pipeline, byte codecId, long[] values, long[] decodedOut) throws IOException {
        final int blockSize = pipeline.blockSize();
        final NumericBlockEncoder encoder = new NumericBlockEncoder(pipeline, blockSize);
        final BlockBytesCodec codec = BlockBytesCodec.forId(codecId);
        final long[] block = new long[blockSize];
        long bytes = 0;
        for (int start = 0; start < values.length; start += blockSize) {
            final int count = Math.min(blockSize, values.length - start);
            java.util.Arrays.fill(block, 0L);
            System.arraycopy(values, start, block, 0, count);
            final ByteBuffersDataOutput out = new ByteBuffersDataOutput();
            codec.write(o -> encoder.encode(block, count, o), out);
            bytes += out.size();
            if (decodedOut != null) {
                final long[] decoded = new long[blockSize];
                final DataInput stored = codec.read(new ByteBuffersIndexInput(out.toDataInput(), "block"), Math.toIntExact(out.size()));
                encoder.decode(stored, count, decoded);
                System.arraycopy(decoded, 0, decodedOut, start, count);
            }
        }
        return bytes;
    }
}
