/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.benchmark.index.codec.columnar;

import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexInput;
import org.apache.lucene.store.IndexOutput;
import org.elasticsearch.benchmark.internal.BenchmarkLogging;
import org.elasticsearch.columnar.numeric.LongBlocks;
import org.elasticsearch.columnar.numeric.NumericPipeline;
import org.elasticsearch.columnar.numeric.OrdinalTerminal;
import org.elasticsearch.columnar.substrate.BlockBytesCodec;
import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

import java.io.IOException;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * Measures reading dictionary ordinals back from a stored column of blocks, through the real
 * {@link LongBlocks.Reader}, for the two ways a column stores them: packed in small blocks with no block codec,
 * or compressed with zstd in large blocks. Use it to see what a point read costs in each layout, and what an
 * ordinal terminal or a block size does to that cost.
 *
 * <p>The {@code arm} selects the layout:
 * <ul>
 *   <li>{@code PACKED}: the layout of a column that stays packed, blocks of {@value #PACKED_BLOCK_SIZE} values
 *   and no block codec. It ignores {@code blockSize}.
 *   <li>{@code COMPRESSED_FOR} and {@code COMPRESSED_BYTE_ALIGNED}: blocks of {@code blockSize} values written
 *   through that {@link OrdinalTerminal} and compressed with zstd. Add a new terminal as an arm to compare it.
 * </ul>
 *
 * <p>A read decodes the whole block that holds the value, so the block size sets the work of a sparse read. The
 * {@code access} pattern decides how many blocks a pass touches: {@code SEQUENTIAL} reads the first values in
 * order, {@code CLUSTERED} reads runs of {@value #CLUSTER} neighbours at random places, {@code DISPERSED} reads
 * random positions. Throughput is passes per second, one pass being {@value #ACCESSES} reads. The auxiliary
 * counters give the work behind it, summed over the passes of an iteration. {@code blocksDecoded} counts block
 * changes the way the reader's one block cache sees them, so a pass that starts in the block the previous pass ended
 * in does not count it. {@code valuesDecoded} is that count times the block size. {@code estimatedStoredBytesRead}
 * is that count times the average stored size of a block, an estimate and not the sum of the blocks' own lengths.
 *
 * <p>Scalability dimensions, all {@code @Param}:
 * <ul>
 *   <li>{@code arm} and {@code blockSize}: the storage layout and the unit that a read decodes.
 *   <li>{@code access}: how many blocks a pass touches.
 *   <li>{@code shape}, {@code valueCount}, {@code vocabulary}, {@code tupleLength}, {@code meanRun}: the data, see
 *   {@link OrdinalWorkload}. {@code valueCount} sets how many blocks there are to spread reads over.
 * </ul>
 * Reads are in memory, so the benchmark isolates decode cost. It does not show cold reads or I/O.
 *
 * <p>Run all defaults:
 * <pre>
 * ./gradlew -p benchmarks run --args 'ColumnarOrdinalReadBenchmark'
 * </pre>
 * Sweep one dimension and hold the rest at their defaults, with JSON output for later analysis:
 * <pre>
 * ./gradlew -p benchmarks run --args 'ColumnarOrdinalReadBenchmark -p blockSize=256,1024,2048,8192 -p arm=COMPRESSED_FOR,COMPRESSED_BYTE_ALIGNED -rf json -rff /tmp/read-blocksize.json'
 * </pre>
 */
@Fork(value = 1, jvmArgsPrepend = { "--add-modules=jdk.incubator.vector" })
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@State(Scope.Benchmark)
public class ColumnarOrdinalReadBenchmark {

    static {
        BenchmarkLogging.configure();
    }

    public enum Arm {
        PACKED,
        COMPRESSED_FOR,
        COMPRESSED_BYTE_ALIGNED;

        NumericPipeline pipeline(int blockSize) {
            return switch (this) {
                case PACKED -> NumericPipeline.runsAndOutliersPipeline(PACKED_BLOCK_SIZE);
                case COMPRESSED_FOR -> NumericPipeline.compressedOrdinalPipeline(blockSize, OrdinalTerminal.FOR);
                case COMPRESSED_BYTE_ALIGNED -> NumericPipeline.compressedOrdinalPipeline(blockSize, OrdinalTerminal.BYTE_ALIGNED);
            };
        }

        byte codecId() {
            return this == PACKED ? BlockBytesCodec.IDENTITY_ID : BlockBytesCodec.ZSTD_ID;
        }
    }

    public enum Access {
        SEQUENTIAL,
        CLUSTERED,
        DISPERSED
    }

    static final int PACKED_BLOCK_SIZE = 128;
    static final int ACCESSES = 8192;
    static final int CLUSTER = 64;

    @Param({ "PACKED", "COMPRESSED_FOR", "COMPRESSED_BYTE_ALIGNED" })
    private Arm arm;

    @Param({ "2048" })
    private int blockSize;

    @Param({ "SEQUENTIAL", "CLUSTERED", "DISPERSED" })
    private Access access;

    @Param({ "TUPLE_RUNS" })
    private OrdinalWorkload.Shape shape;

    @Param({ "100000" })
    private int valueCount;

    @Param({ "300" })
    private int vocabulary;

    @Param({ "2" })
    private int tupleLength;

    @Param({ "88" })
    private int meanRun;

    @Param("20261206")
    private long seed;

    private Directory directory;
    private IndexInput data;
    private IndexInput navigation;
    private LongBlocks.Reader reader;
    private int readBlockSize;
    private long[] values;
    private int[] positions;
    private int blocksDecodedPerPass;
    private double storedBytesPerBlock;

    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Thread)
    public static class Reads {
        public double accesses;
        public double blocksDecoded;
        public double valuesDecoded;
        public double estimatedStoredBytesRead;

        @Setup(Level.Iteration)
        public void reset() {
            accesses = 0;
            blocksDecoded = 0;
            valuesDecoded = 0;
            estimatedStoredBytesRead = 0;
        }
    }

    @Setup(Level.Trial)
    public void setup() throws IOException {
        values = OrdinalWorkload.ordinals(OrdinalWorkload.docs(shape, valueCount, vocabulary, tupleLength, meanRun, seed));
        final NumericPipeline pipeline = arm.pipeline(blockSize);
        readBlockSize = pipeline.blockSize();
        directory = new ByteBuffersDirectory();
        final LongBlocks.Metadata meta;
        try (
            IndexOutput dataOut = directory.createOutput("data", IOContext.DEFAULT);
            IndexOutput navOut = directory.createOutput("nav", IOContext.DEFAULT)
        ) {
            final LongBlocks.Writer writer = new LongBlocks.Writer(pipeline, BlockBytesCodec.forId(arm.codecId()), dataOut, navOut);
            for (long value : values) {
                writer.add(value);
            }
            meta = writer.finish();
        }
        data = directory.openInput("data", IOContext.DEFAULT);
        navigation = directory.openInput("nav", IOContext.DEFAULT);
        reader = new LongBlocks.Reader(meta, data, navigation);
        storedBytesPerBlock = (double) directory.fileLength("data") / meta.numBlocks();
        positions = positions();
        blocksDecodedPerPass = 0;
        long previous = positions[positions.length - 1] / readBlockSize;
        for (int position : positions) {
            final long block = position / readBlockSize;
            if (block != previous) {
                blocksDecodedPerPass++;
                previous = block;
            }
        }
        for (int position : positions) {
            if (reader.block(position / readBlockSize)[position % readBlockSize] != values[position]) {
                throw new IllegalStateException("arm [" + arm + "] position [" + position + "] did not round trip");
            }
        }
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        data.close();
        navigation.close();
        directory.close();
    }

    private int[] positions() {
        final Random random = new Random(seed);
        final int count = Math.min(ACCESSES, values.length);
        final int[] out = new int[count];
        switch (access) {
            case SEQUENTIAL -> {
                for (int i = 0; i < count; i++) {
                    out[i] = i;
                }
            }
            case CLUSTERED -> {
                for (int at = 0; at < count; at += CLUSTER) {
                    final int start = random.nextInt(Math.max(1, values.length - CLUSTER));
                    for (int i = 0; i < CLUSTER && at + i < count; i++) {
                        out[at + i] = start + i;
                    }
                }
            }
            case DISPERSED -> {
                for (int i = 0; i < count; i++) {
                    out[i] = random.nextInt(values.length);
                }
            }
        }
        return out;
    }

    @Benchmark
    public void read(Reads reads, Blackhole bh) throws IOException {
        for (int position : positions) {
            bh.consume(reader.block(position / readBlockSize)[position % readBlockSize]);
        }
        reads.accesses += positions.length;
        reads.blocksDecoded += blocksDecodedPerPass;
        reads.valuesDecoded += (double) blocksDecodedPerPass * readBlockSize;
        reads.estimatedStoredBytesRead += blocksDecodedPerPass * storedBytesPerBlock;
    }
}
