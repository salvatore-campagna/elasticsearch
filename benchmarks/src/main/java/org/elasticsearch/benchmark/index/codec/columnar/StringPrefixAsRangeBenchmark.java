/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.benchmark.index.codec.columnar;

import org.apache.lucene.store.Directory;
import org.apache.lucene.store.MMapDirectory;
import org.apache.lucene.util.BytesRef;
import org.elasticsearch.benchmark.internal.BenchmarkLogging;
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
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * A prefix query against the same prefix written as the range {@code [prefix, successor(prefix))}, over a
 * column with no skip index. Both arms must return the same documents, which {@link #setup()} checks against
 * a count taken from the generated values.
 *
 * <p>{@code prefixAsBuilt} is the query a keyword field builds today: a {@code PrefixQuery} over doc values for
 * the Lucene formats, and the prefix query of the column for ColumNAR. {@code prefixAsRange} is the rewrite.
 *
 * <p>The prefix is cut from a non-empty value at the middle of the non-empty values in term order. It is the
 * shortest cut that matches at most {@code selectivity} of the documents, or the whole value when no cut does,
 * so a column whose values share a long head still gets a selective prefix. The data shapes cover values that
 * arrive in term order, where the prefix of a column can be bisected, and values that do not.
 *
 * <p>Run commands (from the repository root):
 * <pre>
 * # Smoke test: one fork, no warmup, one iteration.
 * ./gradlew :benchmarks:run --args="StringPrefixAsRangeBenchmark -f 1 -wi 0 -i 1 -p numDocs=100000 -rf json -rff prefix-as-range.json"
 *
 * # Full run.
 * ./gradlew :benchmarks:run --args="StringPrefixAsRangeBenchmark -rf json -rff prefix-as-range.json"
 * </pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@State(Scope.Benchmark)
@Fork(value = 1, jvmArgsPrepend = { "--add-modules=jdk.incubator.vector" })
@Threads(1)
@Warmup(iterations = 3)
@Measurement(iterations = 5)
public class StringPrefixAsRangeBenchmark {

    static {
        BenchmarkLogging.configure();
    }

    @Param({ "1000000" })
    int numDocs;

    @Param({ "LUCENE_SORTED", "ES819_SORTED", "COLUMNAR_PLAIN" })
    StringFormat format;

    @Param({ "POD_NAME", "RANDOM_FIXED_WIDTH", "MOSTLY_EMPTY", "HOSTNAME", "CLUSTERED_POD_NAME", "SORTED_POD_NAME" })
    StringData data;

    @Param({ "0.0001", "0.01", "0.2" })
    double selectivity;

    private Path path;
    private Directory directory;
    private StringFormat.Column column;
    private BytesRef prefix;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        final BytesRef[] values = data.generate(numDocs, new Random(42));
        prefix = choosePrefix(values);
        final long expected = Arrays.stream(values).filter(value -> startsWith(value, prefix)).count();

        path = Files.createTempDirectory("string-prefix-as-range");
        directory = new MMapDirectory(path);
        format.write(directory, values);
        column = format.open(directory, numDocs, 1024);
        if (format.isColumnar()) {
            format.requirePlainLayout(column, numDocs, data.ordered());
        }

        final long built = column.queryPrefixAsBuilt(prefix);
        final long rewritten = column.queryPrefixAsRange(prefix);
        if (built != expected || rewritten != expected) {
            throw new AssertionError(
                "prefix [" + prefix.utf8ToString() + "] expected " + expected + " built " + built + " range " + rewritten
            );
        }
        System.err.println("prefix-as-range " + format + " " + data + " prefix=[" + prefix.utf8ToString() + "] hits=" + expected);
    }

    @Benchmark
    public void prefixAsBuilt(Blackhole bh) throws IOException {
        bh.consume(column.queryPrefixAsBuilt(prefix));
    }

    @Benchmark
    public void prefixAsRange(Blackhole bh) throws IOException {
        bh.consume(column.queryPrefixAsRange(prefix));
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        column.close();
        directory.close();
        try (Stream<Path> files = Files.walk(path)) {
            files.sorted(Comparator.reverseOrder()).forEach(file -> {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
            });
        }
    }

    private BytesRef choosePrefix(BytesRef[] values) {
        final BytesRef[] sorted = Arrays.stream(values).filter(value -> value.length > 0).sorted().toArray(BytesRef[]::new);
        final BytesRef middle = sorted[sorted.length / 2];
        final long limit = (long) (selectivity * values.length);
        for (int length = 1; length < middle.length; length++) {
            final BytesRef candidate = new BytesRef(middle.bytes, middle.offset, length);
            if (Arrays.stream(values).filter(value -> startsWith(value, candidate)).count() <= limit) {
                return BytesRef.deepCopyOf(candidate);
            }
        }
        return BytesRef.deepCopyOf(middle);
    }

    private static boolean startsWith(BytesRef value, BytesRef prefix) {
        return value.length >= prefix.length
            && Arrays.equals(
                value.bytes,
                value.offset,
                value.offset + prefix.length,
                prefix.bytes,
                prefix.offset,
                prefix.offset + prefix.length
            );
    }
}
