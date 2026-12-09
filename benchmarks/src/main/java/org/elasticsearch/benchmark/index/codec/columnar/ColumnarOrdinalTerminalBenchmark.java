/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.benchmark.index.codec.columnar;

import org.apache.lucene.store.ByteArrayDataInput;
import org.apache.lucene.store.ByteArrayDataOutput;
import org.apache.lucene.store.ByteBuffersDataOutput;
import org.apache.lucene.store.ByteBuffersIndexInput;
import org.apache.lucene.store.IndexInput;
import org.elasticsearch.benchmark.internal.BenchmarkLogging;
import org.elasticsearch.columnar.numeric.NumericBlockEncoder;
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
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * Measures how fast an ordinal terminal turns blocks of dictionary ordinals into bytes and back, with and without the
 * block codec that follows it in a column that stores its ordinals compressed. It runs the numeric pipeline of
 * {@link NumericPipeline#compressedOrdinalPipeline} on the ordinals of a generated workload, and nothing else: no
 * dictionary, no addressing, no reader. Use it to compare {@link OrdinalTerminal} values, or to see what a change
 * to one terminal does to the work per block.
 *
 * <p>Each benchmark method processes every block of the workload once:
 * <ul>
 *   <li>{@code encodeOnly} and {@code decodeOnly}: the terminal and the transforms before it.
 *   <li>{@code encodeAndCompress} and {@code decompressAndDecode}: the same, plus zstd per block.
 * </ul>
 *
 * <p>Throughput is operations per second, one operation being one pass over the workload. The auxiliary counters
 * {@code valuesProcessed} and {@code storedBytes} are summed over the operations of an iteration, so
 * {@code storedBytes / valuesProcessed} is the bytes stored per value. {@code storedBytes} is the size after the
 * terminal for {@code encodeOnly} and {@code decodeOnly}, and after zstd for the other two.
 *
 * <p>Scalability dimensions, all {@code @Param}:
 * <ul>
 *   <li>{@code terminal}: the encoding under test. Add a new {@link OrdinalTerminal} value to the list to compare it.
 *   <li>{@code blockSize}: values per compressed block. This is the unit zstd sees.
 *   <li>{@code shape}, {@code valueCount}, {@code vocabulary}, {@code tupleLength}, {@code meanRun}: the data, see
 *   {@link OrdinalWorkload}. {@code vocabulary} sets the ordinal width, {@code meanRun} and {@code tupleLength}
 *   set how much repeats, {@code valueCount} sets how many blocks there are.
 * </ul>
 * Include one {@code RANDOM} point when comparing terminals, since it has nothing for zstd to find.
 *
 * <p>Run all defaults:
 * <pre>
 * ./gradlew -p benchmarks run --args 'ColumnarOrdinalTerminalBenchmark'
 * </pre>
 * Sweep one dimension and hold the rest at their defaults, with JSON output for later analysis:
 * <pre>
 * ./gradlew -p benchmarks run --args 'ColumnarOrdinalTerminalBenchmark -p meanRun=1,4,16,88 -rf json -rff /tmp/terminal-meanrun.json'
 * </pre>
 */
@Fork(value = 1, jvmArgsPrepend = { "--add-modules=jdk.incubator.vector" })
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@State(Scope.Benchmark)
public class ColumnarOrdinalTerminalBenchmark {

    static {
        BenchmarkLogging.configure();
    }

    private static final int OUTPUT_SLACK = 1024;

    @Param({ "FOR", "BYTE_ALIGNED" })
    private OrdinalTerminal terminal;

    @Param({ "2048" })
    private int blockSize;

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

    private long[] values;
    private int actualValues;
    private long storedAfterTerminal;
    private long storedAfterCodec;
    private int[] blockCounts;
    private int blocks;
    private long[] work;
    private long[] decoded;
    private NumericBlockEncoder encoder;
    private BlockBytesCodec codec;
    private BlockBytesCodec.BlockEncoder blockEncoder;
    private int blockValueCount;
    private byte[][] encodedBlocks;
    private IndexInput[] compressedInputs;
    private int[] compressedLengths;
    private ByteArrayDataOutput output;
    private byte[] outputBuffer;
    private final ByteArrayDataInput input = new ByteArrayDataInput();

    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Thread)
    public static class Throughput {
        public double valuesProcessed;
        public double storedBytes;

        @Setup(Level.Iteration)
        public void reset() {
            valuesProcessed = 0;
            storedBytes = 0;
        }

        void add(int values, long stored) {
            valuesProcessed += values;
            storedBytes += stored;
        }
    }

    @Setup(Level.Trial)
    public void setup() throws IOException {
        values = OrdinalWorkload.ordinals(OrdinalWorkload.docs(shape, valueCount, vocabulary, tupleLength, meanRun, seed));
        actualValues = values.length;
        blocks = (actualValues + blockSize - 1) / blockSize;
        blockCounts = new int[blocks];
        for (int b = 0; b < blocks; b++) {
            blockCounts[b] = Math.min(blockSize, actualValues - b * blockSize);
        }
        work = new long[blockSize];
        decoded = new long[blockSize];
        encoder = new NumericBlockEncoder(NumericPipeline.compressedOrdinalPipeline(blockSize, terminal), blockSize);
        codec = BlockBytesCodec.forId(BlockBytesCodec.ZSTD_ID);
        blockEncoder = out -> encoder.encode(work, blockValueCount, out);
        outputBuffer = new byte[blockSize * Long.BYTES + OUTPUT_SLACK];
        output = new ByteArrayDataOutput(outputBuffer);

        encodedBlocks = new byte[blocks][];
        compressedInputs = new IndexInput[blocks];
        compressedLengths = new int[blocks];
        for (int b = 0; b < blocks; b++) {
            blockValueCount = blockCounts[b];
            System.arraycopy(values, b * blockSize, work, 0, blockValueCount);
            output.reset(outputBuffer);
            encoder.encode(work, blockValueCount, output);
            encodedBlocks[b] = Arrays.copyOf(outputBuffer, output.getPosition());
            storedAfterTerminal += encodedBlocks[b].length;

            System.arraycopy(values, b * blockSize, work, 0, blockValueCount);
            final ByteBuffersDataOutput compressed = new ByteBuffersDataOutput();
            codec.write(blockEncoder, compressed);
            compressedLengths[b] = Math.toIntExact(compressed.size());
            storedAfterCodec += compressedLengths[b];
            compressedInputs[b] = new ByteBuffersIndexInput(compressed.toDataInput(), "block-" + b);
        }
        verifyRoundTrips();
    }

    private void verifyRoundTrips() throws IOException {
        for (int b = 0; b < blocks; b++) {
            input.reset(encodedBlocks[b]);
            encoder.decode(input, blockCounts[b], decoded);
            check(b, 0);
            compressedInputs[b].seek(0);
            encoder.decode(codec.read(compressedInputs[b], compressedLengths[b]), blockCounts[b], decoded);
            check(b, 1);
        }
    }

    private void check(int block, int path) {
        for (int i = 0; i < blockCounts[block]; i++) {
            if (decoded[i] != values[block * blockSize + i]) {
                throw new IllegalStateException(
                    "terminal [" + terminal + "] path [" + path + "] block [" + block + "] value [" + i + "] did not round trip"
                );
            }
        }
    }

    @Benchmark
    public void encodeOnly(Throughput counters, Blackhole bh) throws IOException {
        for (int b = 0; b < blocks; b++) {
            blockValueCount = blockCounts[b];
            System.arraycopy(values, b * blockSize, work, 0, blockValueCount);
            output.reset(outputBuffer);
            encoder.encode(work, blockValueCount, output);
            bh.consume(output.getPosition());
        }
        counters.add(actualValues, storedAfterTerminal);
    }

    @Benchmark
    public void decodeOnly(Throughput counters, Blackhole bh) throws IOException {
        for (int b = 0; b < blocks; b++) {
            input.reset(encodedBlocks[b]);
            encoder.decode(input, blockCounts[b], decoded);
            bh.consume(decoded[0]);
            bh.consume(decoded[blockCounts[b] - 1]);
        }
        counters.add(actualValues, storedAfterTerminal);
    }

    @Benchmark
    public void encodeAndCompress(Throughput counters, Blackhole bh) throws IOException {
        for (int b = 0; b < blocks; b++) {
            blockValueCount = blockCounts[b];
            System.arraycopy(values, b * blockSize, work, 0, blockValueCount);
            output.reset(outputBuffer);
            codec.write(blockEncoder, output);
            bh.consume(output.getPosition());
        }
        counters.add(actualValues, storedAfterCodec);
    }

    @Benchmark
    public void decompressAndDecode(Throughput counters, Blackhole bh) throws IOException {
        for (int b = 0; b < blocks; b++) {
            compressedInputs[b].seek(0);
            encoder.decode(codec.read(compressedInputs[b], compressedLengths[b]), blockCounts[b], decoded);
            bh.consume(decoded[0]);
            bh.consume(decoded[blockCounts[b] - 1]);
        }
        counters.add(actualValues, storedAfterCodec);
    }
}
