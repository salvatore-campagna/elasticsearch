/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.benchmark.index.codec.columnar;

import org.apache.lucene.codecs.Codec;
import org.apache.lucene.codecs.DocValuesFormat;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.FieldType;
import org.apache.lucene.index.BinaryDocValues;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.DocValuesType;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.NoMergePolicy;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.apache.lucene.util.BytesRef;
import org.elasticsearch.benchmark.internal.BenchmarkLogging;
import org.elasticsearch.columnar.ColumNARDocValuesFormat;
import org.elasticsearch.columnar.ColumnarFieldType;
import org.elasticsearch.columnar.FormatVersion;
import org.elasticsearch.columnar.numeric.NumericPipeline;
import org.elasticsearch.columnar.numeric.OrdinalTerminal;
import org.elasticsearch.columnar.string.StringBinaryPayload;
import org.elasticsearch.columnar.string.StringColumnOptions;
import org.elasticsearch.columnar.string.StringColumnOptionsSelector;
import org.elasticsearch.index.codec.Elasticsearch96Codec;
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
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * Measures a whole string column through the real codec and the Lucene doc values API, written with a chosen
 * {@link OrdinalTerminal} for its dictionary ordinals. It writes multi-valued string documents with
 * {@link ColumNARDocValuesFormat}, reads them back with {@code BinaryDocValues}, and keeps everything else at the
 * defaults of {@link StringColumnOptions#DEFAULT}. Use it to see what an ordinal encoding does to a column as a
 * user of the codec sees it: the layout the writer picks, the bytes it stores, and the cost of a read.
 *
 * <p>The writer decides per column whether to store its ordinals packed or compressed, so a terminal can change
 * the layout and not only the bytes. The auxiliary counter {@code columnBytes} is the size of all the column files
 * of the written index. It is reported by {@code write} and {@code readPerDocument}, which handle every document, so
 * {@code columnBytes / documents} is the bytes per document there. {@code readSparse} does not report it, since it
 * handles a sample of the documents. Compare the bytes across terminals first: equal bytes mean that the terminal
 * did not change what the writer stored.
 *
 * <p>Benchmark methods:
 * <ul>
 *   <li>{@code write}: index every document into a fresh directory.
 *   <li>{@code readPerDocument}: read every document in order.
 *   <li>{@code readSparse}: read a sorted sample of documents, chosen by {@code access}. {@code CLUSTERED} takes
 *   runs of neighbours, {@code DISPERSED} takes random documents.
 * </ul>
 * Throughput is operations per second. {@code documents} counts the documents handled per operation. Everything is
 * in memory, so cold reads and I/O are not measured.
 *
 * <p>Scalability dimensions, all {@code @Param}:
 * <ul>
 *   <li>{@code terminal}: the ordinal encoding under test. Add a new {@link OrdinalTerminal} value to compare it.
 *   <li>{@code access}: how many blocks a sparse read touches.
 *   <li>{@code shape}, {@code valueCount}, {@code vocabulary}, {@code tupleLength}, {@code meanRun}: the data, see
 *   {@link OrdinalWorkload}. A {@code vocabulary} too large for the dictionary admission policy makes the column
 *   plain, and then no terminal applies.
 * </ul>
 *
 * <p>Run all defaults:
 * <pre>
 * ./gradlew -p benchmarks run --args 'ColumnarOrdinalTerminalColumnBenchmark'
 * </pre>
 * Sweep one dimension and hold the rest at their defaults, with JSON output for later analysis:
 * <pre>
 * ./gradlew -p benchmarks run --args 'ColumnarOrdinalTerminalColumnBenchmark -p valueCount=10000,100000,1000000 -rf json -rff /tmp/column-valuecount.json'
 * </pre>
 */
@Fork(value = 1, jvmArgsPrepend = { "--add-modules=jdk.incubator.vector" })
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@State(Scope.Benchmark)
public class ColumnarOrdinalTerminalColumnBenchmark {

    static {
        BenchmarkLogging.configure();
    }

    private static final String FIELD = "value";

    @Param({ "FOR", "BYTE_ALIGNED" })
    private OrdinalTerminal terminal;

    @Param({ "CLUSTERED", "DISPERSED" })
    private ColumnarOrdinalReadBenchmark.Access access;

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

    private BytesRef[] payloads;
    private Directory directory;
    private DirectoryReader reader;
    private int docCount;
    private int[] targets;
    private long columnBytes;
    private FieldType fieldType;

    @AuxCounters(AuxCounters.Type.EVENTS)
    @State(Scope.Thread)
    public static class Throughput {
        public double documents;
        public double columnBytes;

        @Setup(Level.Iteration)
        public void reset() {
            documents = 0;
            columnBytes = 0;
        }
    }

    @Setup(Level.Trial)
    public void setup() throws IOException {
        fieldType = new FieldType();
        fieldType.setDocValuesType(DocValuesType.BINARY);
        fieldType.freeze();
        payloads = payloads();
        docCount = payloads.length;
        targets = targets();
        directory = new ByteBuffersDirectory();
        writeAll(directory, terminal);
        reader = DirectoryReader.open(directory);
        columnBytes = columnBytes(directory);
        verifySparseReads();
    }

    private void verifySparseReads() throws IOException {
        final int reads = readSparse(reader, FIELD, targets, (doc, value) -> {
            if (value.equals(payloads[doc]) == false) {
                throw new IllegalStateException("document [" + doc + "] did not read back the value it was written with");
            }
        });
        if (reads != targets.length) {
            throw new IllegalStateException("read [" + reads + "] of [" + targets.length + "] sampled documents");
        }
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        reader.close();
        directory.close();
    }

    private BytesRef[] payloads() {
        final String[][] docs = OrdinalWorkload.docs(shape, valueCount, vocabulary, tupleLength, meanRun, seed);
        final BytesRef[] out = new BytesRef[docs.length];
        BytesRef previous = null;
        String[] previousDoc = null;
        for (int d = 0; d < docs.length; d++) {
            if (docs[d] == previousDoc) {
                out[d] = previous;
                continue;
            }
            final BytesRef[] slots = new BytesRef[docs[d].length];
            for (int i = 0; i < slots.length; i++) {
                slots[i] = new BytesRef(docs[d][i]);
            }
            previous = BytesRef.deepCopyOf(new StringBinaryPayload.Builder().encode(List.of(slots)));
            previousDoc = docs[d];
            out[d] = previous;
        }
        return out;
    }

    private int[] targets() {
        final Random random = new Random(seed);
        final int count = Math.min(4096, docCount);
        final int[] out = new int[count];
        if (access == ColumnarOrdinalReadBenchmark.Access.CLUSTERED) {
            final int cluster = 64;
            final int clusters = Math.max(1, count / cluster);
            final int[] starts = new int[clusters];
            for (int i = 0; i < clusters; i++) {
                starts[i] = random.nextInt(Math.max(1, docCount - cluster));
            }
            Arrays.sort(starts);
            int at = 0;
            int floor = -1;
            for (int start : starts) {
                for (int i = 0; i < cluster && at < count; i++) {
                    final int doc = Math.max(start + i, floor + 1);
                    if (doc < docCount) {
                        out[at++] = doc;
                        floor = doc;
                    }
                }
            }
            return distinctSorted(Arrays.copyOf(out, at));
        }
        for (int i = 0; i < count; i++) {
            out[i] = random.nextInt(docCount);
        }
        Arrays.sort(out);
        return distinctSorted(out);
    }

    private Codec codec(OrdinalTerminal ordinalTerminal) {
        final DocValuesFormat format = new ColumNARDocValuesFormat(
            (fieldName, fieldTypeKind) -> NumericPipeline::defaultPipeline,
            field -> ColumnarFieldType.STRING,
            ColumNARDocValuesFormat.DEFAULT_BLOCK_SIZE,
            StringColumnOptionsSelector.always(StringColumnOptions.DEFAULT.withOrdinalTerminal(ordinalTerminal)),
            FormatVersion.CURRENT
        );
        return new Elasticsearch96Codec() {
            @Override
            public DocValuesFormat getDocValuesFormatForField(String field) {
                return format;
            }
        };
    }

    private void writeAll(Directory target, OrdinalTerminal ordinalTerminal) throws IOException {
        final IndexWriterConfig config = new IndexWriterConfig().setCodec(codec(ordinalTerminal)).setUseCompoundFile(false);
        config.setMergePolicy(NoMergePolicy.INSTANCE);
        try (IndexWriter writer = new IndexWriter(target, config)) {
            for (BytesRef payload : payloads) {
                final Document doc = new Document();
                doc.add(new Field(FIELD, payload, fieldType));
                writer.addDocument(doc);
            }
            writer.commit();
        }
    }

    private static long columnBytes(Directory target) throws IOException {
        long bytes = 0;
        for (String file : target.listAll()) {
            if (file.endsWith(".cnd")
                || file.endsWith(".cna")
                || file.endsWith(".cnl")
                || file.endsWith(".cnn")
                || file.endsWith(".cns")
                || file.endsWith(".cnm")) {
                bytes += target.fileLength(file);
            }
        }
        return bytes;
    }

    @Benchmark
    public void write(Throughput counters, Blackhole bh) throws IOException {
        try (Directory target = new ByteBuffersDirectory()) {
            writeAll(target, terminal);
            bh.consume(target.listAll().length);
        }
        counters.documents += docCount;
        counters.columnBytes += columnBytes;
    }

    @Benchmark
    public void readPerDocument(Throughput counters, Blackhole bh) throws IOException {
        for (LeafReaderContext leaf : reader.leaves()) {
            final BinaryDocValues values = leaf.reader().getBinaryDocValues(FIELD);
            final int maxDoc = leaf.reader().maxDoc();
            for (int doc = 0; doc < maxDoc; doc++) {
                if (values.advanceExact(doc)) {
                    bh.consume(values.binaryValue().length);
                }
            }
        }
        counters.documents += docCount;
        counters.columnBytes += columnBytes;
    }

    @Benchmark
    public void readSparse(Throughput counters, Blackhole bh) throws IOException {
        final int reads = readSparse(reader, FIELD, targets, (doc, value) -> bh.consume(value.length));
        counters.documents += reads;
    }

    /** Receives a document and the value read for it. */
    @FunctionalInterface
    interface SparseRead {
        void accept(int doc, BytesRef value) throws IOException;
    }

    /**
     * Reads the documents {@code targets}, global document ids in ascending order, through the leaf that holds each
     * one, and answers how many distinct documents it read a value for. A leaf numbers its documents from zero, so a
     * target is taken to the leaf that owns it and its {@code docBase} is subtracted before the leaf is asked.
     */
    static int readSparse(IndexReader reader, String field, int[] targets, SparseRead read) throws IOException {
        int reads = 0;
        int next = 0;
        for (LeafReaderContext leaf : reader.leaves()) {
            final int end = leaf.docBase + leaf.reader().maxDoc();
            final BinaryDocValues values = leaf.reader().getBinaryDocValues(field);
            int previous = -1;
            while (next < targets.length && targets[next] < end) {
                final int doc = targets[next++];
                if (doc > previous && doc >= leaf.docBase && values != null && values.advanceExact(doc - leaf.docBase)) {
                    read.accept(doc, values.binaryValue());
                    reads++;
                    previous = doc;
                }
            }
        }
        return reads;
    }

    private static int[] distinctSorted(int[] sorted) {
        int distinct = 0;
        for (int i = 0; i < sorted.length; i++) {
            if (i == 0 || sorted[i] != sorted[i - 1]) {
                sorted[distinct++] = sorted[i];
            }
        }
        return Arrays.copyOf(sorted, distinct);
    }
}
