/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.columnar.numeric;

import java.util.Arrays;
import java.util.Random;

/**
 * Deterministic ordinal sequences. Each is a function of its arguments only, so a table built from them
 * can be rebuilt byte for byte. Values lie in {@code [base, base + 2^width)} and some value reaches the
 * top of that range, so the width a block needs is the width the caller asked for.
 */
final class OrdinalPatterns {

    private OrdinalPatterns() {}

    static long top(int width) {
        return (1L << width) - 1;
    }

    static long[] constant(int n, long value) {
        final long[] v = new long[n];
        Arrays.fill(v, value);
        return v;
    }

    /** {@code tuple} repeated end to end. */
    static long[] repeatedTuple(int n, long[] tuple) {
        final long[] v = new long[n];
        for (int i = 0; i < n; i++) {
            v[i] = tuple[i % tuple.length];
        }
        return v;
    }

    /** A tuple of {@code length} distinct values spread over the width, the last one at the top. */
    static long[] tuple(int length, int width, long seed) {
        final Random r = new Random(seed);
        final long[] t = new long[length];
        for (int i = 0; i < length; i++) {
            t[i] = i == length - 1 ? top(width) : (r.nextLong() & top(width)) % top(width);
        }
        return t;
    }

    /** Each tuple repeated {@code runs} times in a row before the next tuple, which is a new one every time. */
    static long[] tupleRuns(int n, int tupleLength, int runs, int width, long seed) {
        final long[] v = new long[n];
        final Random r = new Random(seed);
        int at = 0;
        long[] tuple = tuple(tupleLength, width, r.nextLong());
        int repeats = 0;
        while (at < n) {
            for (int i = 0; i < tupleLength && at < n; i++) {
                v[at++] = tuple[i];
            }
            if (++repeats == runs) {
                tuple = tuple(tupleLength, width, r.nextLong());
                repeats = 0;
            }
        }
        return v;
    }

    /** Runs of one value each, {@code runLength} long, the value changing between runs. */
    static long[] singleValueRuns(int n, int runLength, int width, long seed) {
        final long[] v = new long[n];
        final Random r = new Random(seed);
        long current = r.nextLong() & top(width);
        for (int i = 0; i < n; i++) {
            if (i > 0 && i % runLength == 0) {
                current = r.nextLong() & top(width);
            }
            v[i] = current;
        }
        v[n - 1] = top(width);
        return v;
    }

    /** Non-decreasing values, stepping up now and then, ending at the top of the width. */
    static long[] monotonic(int n, int width, long seed) {
        final long[] v = new long[n];
        final Random r = new Random(seed);
        final double stepProbability = Math.min(1.0, (double) top(width) / Math.max(1, n));
        long current = 0;
        for (int i = 0; i < n; i++) {
            if (r.nextDouble() < stepProbability && current < top(width)) {
                current++;
            }
            v[i] = current;
        }
        v[n - 1] = top(width);
        return v;
    }

    static long[] uniform(int n, int width, long seed) {
        final long[] v = new long[n];
        final Random r = new Random(seed);
        for (int i = 0; i < n; i++) {
            v[i] = r.nextLong() & top(width);
        }
        v[n - 1] = top(width);
        return v;
    }

    /** Nine in ten values come from a head of sixteen, the rest from the whole width. */
    static long[] skewed(int n, int width, long seed) {
        final long[] v = new long[n];
        final Random r = new Random(seed);
        final long[] head = tuple(16, width, seed + 1);
        for (int i = 0; i < n; i++) {
            v[i] = r.nextInt(10) != 0 ? head[r.nextInt(head.length)] : r.nextLong() & top(width);
        }
        v[n - 1] = top(width);
        return v;
    }

    /** A repeated tuple, with one value in {@code every} replaced by a value of {@code outlierWidth} bits. */
    static long[] repetitiveWithOutliers(int n, int tupleLength, int width, int every, int outlierWidth, long seed) {
        final long[] v = repeatedTuple(n, tuple(tupleLength, width, seed));
        final Random r = new Random(seed + 2);
        for (int i = every / 2; i < n; i += every) {
            v[i] = (r.nextLong() & top(outlierWidth)) | (1L << (outlierWidth - 1));
        }
        return v;
    }

    /** Each of {@code distinct} values {@code copies} times, grouped. */
    static long[] clustered(int distinct, int copies, int width, long seed) {
        final Random r = new Random(seed);
        final long[] values = new long[distinct];
        for (int i = 0; i < distinct; i++) {
            values[i] = i == distinct - 1 ? top(width) : r.nextLong() & top(width);
        }
        final long[] v = new long[distinct * copies];
        for (int i = 0; i < v.length; i++) {
            v[i] = values[i / copies];
        }
        return v;
    }

    /** The same values as {@link #clustered}, in a seeded shuffled order. */
    static long[] shuffled(int distinct, int copies, int width, long seed) {
        final long[] v = clustered(distinct, copies, width, seed);
        final Random r = new Random(seed + 3);
        for (int i = v.length - 1; i > 0; i--) {
            final int j = r.nextInt(i + 1);
            final long t = v[i];
            v[i] = v[j];
            v[j] = t;
        }
        return v;
    }

    static long[] plus(long[] values, long base) {
        final long[] v = values.clone();
        for (int i = 0; i < v.length; i++) {
            v[i] += base;
        }
        return v;
    }

    /** A tuple that holds zero and the top of the width, so a block of it needs exactly that width after the offset stage. */
    static long[] extremeTuple(int length, int width, long seed) {
        final Random r = new Random(seed);
        final long[] t = new long[length];
        for (int i = 0; i < length; i++) {
            t[i] = r.nextLong() & top(width);
        }
        t[0] = 0;
        t[length - 1] = top(width);
        return t;
    }

    /** Each extreme tuple repeated {@code runs} times before the next, which is a new one every time. */
    static long[] extremeTupleRuns(int n, int tupleLength, int runs, int width, long seed) {
        final long[] v = new long[n];
        final Random r = new Random(seed);
        long[] tuple = extremeTuple(tupleLength, width, r.nextLong());
        int repeats = 0;
        int at = 0;
        while (at < n) {
            for (int i = 0; i < tupleLength && at < n; i++) {
                v[at++] = tuple[i];
            }
            if (++repeats == runs) {
                tuple = extremeTuple(tupleLength, width, r.nextLong());
                repeats = 0;
            }
        }
        return v;
    }

    /** Sixteen head values near zero, one value in 500 a wide outlier, and the top of the width once per block. */
    static long[] headWithWideOutliers(int n, int blockSize, int width, long seed) {
        final Random r = new Random(seed);
        final int headWidth = Math.max(1, width - 6);
        final long[] head = new long[16];
        for (int i = 0; i < head.length; i++) {
            head[i] = i == 0 ? 0 : r.nextLong() & top(headWidth);
        }
        final long[] v = new long[n];
        for (int i = 0; i < n; i++) {
            v[i] = i % 500 == 250 ? r.nextLong() & top(width) : head[r.nextInt(head.length)];
        }
        for (int start = 0; start < n; start += blockSize) {
            v[start + (n - start > 1 ? 1 : 0)] = top(width);
            v[start] = 0;
        }
        return v;
    }

    /** {@code distinct} values that alternate between near zero and near the top, each {@code copies} times, grouped. */
    static long[] spreadClustered(int distinct, int copies, int width, long seed) {
        final Random r = new Random(seed);
        final long span = Math.max(1, top(width) / 8);
        final long[] values = new long[distinct];
        for (int i = 0; i < distinct; i++) {
            final long low = Math.floorMod(r.nextLong(), span);
            values[i] = i % 2 == 0 ? low : top(width) - low;
        }
        values[0] = 0;
        values[1] = top(width);
        final long[] v = new long[distinct * copies];
        for (int i = 0; i < v.length; i++) {
            v[i] = values[i / copies];
        }
        return v;
    }

    static long[] shuffledCopy(long[] values, long seed) {
        final long[] v = values.clone();
        final Random r = new Random(seed);
        for (int i = v.length - 1; i > 0; i--) {
            final int j = r.nextInt(i + 1);
            final long t = v[i];
            v[i] = v[j];
            v[j] = t;
        }
        return v;
    }
}
