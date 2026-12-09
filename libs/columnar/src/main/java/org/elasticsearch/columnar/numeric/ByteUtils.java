/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.columnar.numeric;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/** Little-endian {@code long}, {@code int} and {@code short} access over byte arrays. */
final class ByteUtils {

    private static final VarHandle LITTLE_ENDIAN_LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LITTLE_ENDIAN_INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LITTLE_ENDIAN_SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);

    private ByteUtils() {}

    static void writeLongLE(long value, byte[] array, int offset) {
        LITTLE_ENDIAN_LONG.set(array, offset, value);
    }

    static long readLongLE(byte[] array, int offset) {
        return (long) LITTLE_ENDIAN_LONG.get(array, offset);
    }

    static void writeIntLE(int value, byte[] array, int offset) {
        LITTLE_ENDIAN_INT.set(array, offset, value);
    }

    static int readIntLE(byte[] array, int offset) {
        return (int) LITTLE_ENDIAN_INT.get(array, offset);
    }

    static void writeShortLE(short value, byte[] array, int offset) {
        LITTLE_ENDIAN_SHORT.set(array, offset, value);
    }

    static short readShortLE(byte[] array, int offset) {
        return (short) LITTLE_ENDIAN_SHORT.get(array, offset);
    }
}
