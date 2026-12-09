/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.benchmark.index.codec.columnar;

import java.util.Random;
import java.util.TreeMap;

/**
 * Generates the multi-valued string documents and the dictionary ordinals that the ordinal benchmarks share, from
 * five parameters that move the cost of an ordinal encoding:
 *
 * <ul>
 *   <li>{@code shape}: how documents follow one another, see {@link Shape}.
 *   <li>{@code valueCount}: the volume. The generator writes {@code valueCount / tupleLength} documents.
 *   <li>{@code vocabulary}: the number of distinct terms a document can draw. The ordinal width follows the number
 *   of distinct terms that were drawn, which is at most {@code vocabulary}.
 *   <li>{@code tupleLength}: values per document, from one to {@link #MAX_TUPLE_LENGTH}.
 *   <li>{@code meanRun}: the number of consecutive documents that repeat the same tuple. One means no repeats.
 * </ul>
 *
 * <p>An ordinal is the rank of its term among the drawn terms, starting at one, as a dictionary column assigns it.
 * The same arguments and seed always give the same data.
 */
public final class OrdinalWorkload {

    public enum Shape {
        /** Random tuples, each repeated for a run of documents of random length with the mean {@code meanRun}. */
        TUPLE_RUNS,
        /** Tuples whose terms advance by a fixed step per tuple, each repeated for exactly {@code meanRun} documents. */
        WALKED_TUPLES,
        /** Random tuples with no repeats. {@code meanRun} is ignored. */
        RANDOM,
        /**
         * Documents in term order, as an index sorted by the field holds them: the terms rise through the vocabulary,
         * and a tuple takes consecutive terms. {@code meanRun} is ignored.
         */
        SORTED,
        /**
         * The first {@code PREFIX_DOCS} documents repeat tuples in runs of {@code meanRun}, and every document after them
         * is a random tuple, which is what a trial on the start of a column cannot see.
         */
        REPETITIVE_THEN_RANDOM
    }

    static final int MAX_TUPLE_LENGTH = 8;

    static final int PREFIX_DOCS = 1366;

    private static final int[] STRIDES = { 2, 31, 37, 41, 43, 47, 53, 59 };

    private OrdinalWorkload() {}

    static String[][] docs(Shape shape, int valueCount, int vocabulary, int tupleLength, int meanRun, long seed) {
        if (tupleLength < 1 || tupleLength > MAX_TUPLE_LENGTH) {
            throw new IllegalArgumentException("tupleLength must be in [1, " + MAX_TUPLE_LENGTH + "], got [" + tupleLength + "]");
        }
        if (valueCount < tupleLength) {
            throw new IllegalArgumentException("valueCount [" + valueCount + "] is below tupleLength [" + tupleLength + "]");
        }
        if (vocabulary < 1 || meanRun < 1) {
            throw new IllegalArgumentException("vocabulary [" + vocabulary + "] and meanRun [" + meanRun + "] must be at least one");
        }
        final int docCount = valueCount / tupleLength;
        final Random random = new Random(seed);
        final String[][] docs = new String[docCount][];
        switch (shape) {
            case TUPLE_RUNS -> {
                String[] current = null;
                int left = 0;
                for (int d = 0; d < docCount; d++) {
                    if (left == 0) {
                        current = randomTuple(random, vocabulary, tupleLength);
                        left = 1 + random.nextInt(2 * meanRun - 1);
                    }
                    docs[d] = current;
                    left--;
                }
            }
            case WALKED_TUPLES -> {
                String[] current = null;
                for (int d = 0; d < docCount; d++) {
                    if (d % meanRun == 0) {
                        final long tuple = d / meanRun;
                        current = new String[tupleLength];
                        for (int i = 0; i < tupleLength; i++) {
                            current[i] = term((int) ((STRIDES[i] * tuple + 7L * i) % vocabulary));
                        }
                    }
                    docs[d] = current;
                }
            }
            case SORTED -> {
                for (int d = 0; d < docCount; d++) {
                    final int base = (int) ((long) d * vocabulary / docCount);
                    final String[] tuple = new String[tupleLength];
                    for (int i = 0; i < tupleLength; i++) {
                        tuple[i] = term(Math.min(vocabulary - 1, base + i));
                    }
                    docs[d] = tuple;
                }
            }
            case REPETITIVE_THEN_RANDOM -> {
                String[] current = null;
                int left = 0;
                for (int d = 0; d < docCount; d++) {
                    if (d >= PREFIX_DOCS || left == 0) {
                        current = randomTuple(random, vocabulary, tupleLength);
                        left = d >= PREFIX_DOCS ? 1 : 1 + random.nextInt(2 * meanRun - 1);
                    }
                    docs[d] = current;
                    left--;
                }
            }
            case RANDOM -> {
                for (int d = 0; d < docCount; d++) {
                    docs[d] = randomTuple(random, vocabulary, tupleLength);
                }
            }
        }
        return docs;
    }

    static long[] ordinals(String[][] docs) {
        final TreeMap<String, Long> terms = new TreeMap<>();
        int slots = 0;
        for (String[] doc : docs) {
            for (String value : doc) {
                terms.putIfAbsent(value, 0L);
                slots++;
            }
        }
        long next = 1;
        for (var entry : terms.entrySet()) {
            entry.setValue(next++);
        }
        final long[] ordinals = new long[slots];
        int at = 0;
        for (String[] doc : docs) {
            for (String value : doc) {
                ordinals[at++] = terms.get(value);
            }
        }
        return ordinals;
    }

    private static String[] randomTuple(Random random, int vocabulary, int tupleLength) {
        final String[] tuple = new String[tupleLength];
        for (int i = 0; i < tupleLength; i++) {
            tuple[i] = term(random.nextInt(vocabulary));
        }
        return tuple;
    }

    private static String term(int index) {
        final String hex = Integer.toHexString(index);
        return "t" + "0".repeat(Math.max(0, 5 - hex.length())) + hex;
    }
}
