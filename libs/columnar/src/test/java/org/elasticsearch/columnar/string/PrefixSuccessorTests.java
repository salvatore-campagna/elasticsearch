/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.columnar.string;

import org.apache.lucene.util.BytesRef;
import org.elasticsearch.test.ESTestCase;

public class PrefixSuccessorTests extends ESTestCase {

    public void testAllFfPrefixHasNoSuccessor() {
        assertNull(StringColumnReader.prefixSuccessor(new BytesRef(new byte[] { (byte) 0xFF })));
        assertNull(StringColumnReader.prefixSuccessor(new BytesRef(new byte[] { (byte) 0xFF, (byte) 0xFF, (byte) 0xFF })));
    }

    public void testTrailingFfBytesAreDropped() {
        final BytesRef successor = StringColumnReader.prefixSuccessor(new BytesRef(new byte[] { 'a', 'b', (byte) 0xFF, (byte) 0xFF }));
        assertEquals(new BytesRef(new byte[] { 'a', 'c' }), successor);
    }

    public void testOffsetIsHonored() {
        final byte[] bytes = new byte[] { 'x', 'a', 'b', 'y' };
        assertEquals(new BytesRef("ac"), StringColumnReader.prefixSuccessor(new BytesRef(bytes, 1, 2)));
    }

    public void testRangeHoldsExactlyTheValuesWithThePrefix() {
        for (int iteration = 0; iteration < 200; iteration++) {
            final BytesRef prefix = randomBytes(1, 4);
            final BytesRef successor = StringColumnReader.prefixSuccessor(prefix);
            for (int probe = 0; probe < 200; probe++) {
                final BytesRef value = randomValueNear(prefix, successor);
                assertEquals(
                    "prefix " + prefix + " value " + value,
                    StringMatchOracle.startsWith(value, prefix),
                    StringMatchOracle.inRange(value, prefix, true, successor, false)
                );
            }
        }
    }

    private BytesRef randomValueNear(BytesRef prefix, BytesRef successor) {
        return switch (randomIntBetween(0, 3)) {
            case 0 -> concat(prefix, randomBytes(0, 3));
            case 1 -> randomBytes(0, 6);
            case 2 -> successor == null ? randomBytes(0, 6) : concat(successor, randomBytes(0, 2));
            case 3 -> successor == null ? prefix : BytesRef.deepCopyOf(successor);
            default -> throw new AssertionError();
        };
    }

    private BytesRef randomBytes(int minLength, int maxLength) {
        final byte[] bytes = new byte[randomIntBetween(minLength, maxLength)];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = randomBoolean() ? (byte) 0xFF : (byte) randomIntBetween(0, 255);
        }
        return new BytesRef(bytes);
    }

    private static BytesRef concat(BytesRef head, BytesRef tail) {
        final byte[] bytes = new byte[head.length + tail.length];
        System.arraycopy(head.bytes, head.offset, bytes, 0, head.length);
        System.arraycopy(tail.bytes, tail.offset, bytes, head.length, tail.length);
        return new BytesRef(bytes);
    }
}
