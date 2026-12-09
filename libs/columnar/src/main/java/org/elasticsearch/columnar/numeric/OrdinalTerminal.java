/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.columnar.numeric;

/**
 * The terminal a dictionary column's compressed ordinals are written with.
 *
 * <p>Only {@link #FOR} is readable by every reader. {@link #BYTE_ALIGNED} writes the terminal id {@code 0x41}, which a
 * reader without it rejects. A segment written with it carries
 * {@link org.elasticsearch.columnar.FormatVersion#VERSION_BYTE_ALIGNED_ORDINALS}, and a writer of an earlier version
 * keeps {@link #FOR}.
 */
public enum OrdinalTerminal {

    /** Bit-packed in {@link ForTerminal}'s lanes, the layout of every column written before {@link #BYTE_ALIGNED}. */
    FOR {
        @Override
        BlockTerminal newTerminal(int blockSize) {
            return new ForTerminal(blockSize);
        }
    },

    /** Consecutive whole bytes per value, any width from one to eight bytes. */
    BYTE_ALIGNED {
        @Override
        BlockTerminal newTerminal(int blockSize) {
            return new ByteAlignedTerminal(blockSize);
        }
    };

    abstract BlockTerminal newTerminal(int blockSize);
}
