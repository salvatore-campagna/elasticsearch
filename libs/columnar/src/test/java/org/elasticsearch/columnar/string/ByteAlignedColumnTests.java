/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.columnar.string;

import org.apache.lucene.search.DocIdSetIterator;
import org.apache.lucene.store.Directory;
import org.apache.lucene.util.BytesRef;
import org.elasticsearch.columnar.numeric.OrdinalTerminal;

import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import java.util.function.Predicate;

import static org.hamcrest.Matchers.greaterThan;

public class ByteAlignedColumnTests extends ColumnarStringTestCase {

    private static final long SEED = 20261209L;
    private static final int TERMS = 300;
    private static final int PREFIX_DOCS = 1366;

    public void testNullsEscapesMissingDocumentsAndQueriesOnTheAlignedTerminal() throws IOException {
        final BytesRef[] terms = terms(TERMS);
        final BytesRef[][] docs = tupleRuns(terms, 15_000, 3, 99, new Random(SEED));
        for (int d = PREFIX_DOCS + 1; d < docs.length; d++) {
            if (d % 17 == 0) {
                docs[d] = null;
            } else if (d % 13 == 0) {
                docs[d] = new BytesRef[] { null, docs[d][0], docs[d][0], new BytesRef("escaped-" + d) };
            } else if (d % 11 == 0) {
                docs[d] = new BytesRef[] { null };
            }
        }
        for (OrdinalTerminal terminal : OrdinalTerminal.values()) {
            withColumn(docs, StringColumnOptions.DEFAULT.withOrdinalTerminal(terminal), (meta, reader) -> {
                final StringColumnMetadata.Dictionary dictionary = dictionaryOf(meta);
                if (terminal == OrdinalTerminal.BYTE_ALIGNED) {
                    assertEquals("the column was meant to reach the aligned terminal", 0x41, dictionary.ordinals().terminalId());
                }
                assertTrue(dictionary.hasEscapes());
                assertTrue(dictionary.numNullSlots() > 0);
                int rank = 0;
                for (BytesRef[] doc : docs) {
                    if (doc == null) {
                        continue;
                    }
                    assertEquals(doc.length, reader.valueCount(rank));
                    final long first = reader.firstValueAddress(rank++);
                    for (int slot = 0; slot < doc.length; slot++) {
                        assertEquals(doc[slot], reader.valueAt(first + slot));
                    }
                }
                for (BytesRef target : new BytesRef[] {
                    terms[0],
                    terms[TERMS - 1],
                    new BytesRef("escaped-1404"),
                    new BytesRef("absent") }) {
                    assertMatches(docs, reader.matchTerm(target), value -> value.equals(target));
                }
                final BytesRef low = terms[50];
                final BytesRef high = terms[120];
                assertMatches(
                    docs,
                    reader.matchRange(low, true, high, false),
                    value -> value.compareTo(low) >= 0 && value.compareTo(high) < 0
                );
                assertMatches(docs, reader.matchPrefix(new BytesRef("escaped-")), value -> value.utf8ToString().startsWith("escaped-"));
            });
        }
    }

    public void testTheDefaultOptionsKeepThePackedTerminal() throws IOException {
        assertEquals(OrdinalTerminal.FOR, StringColumnOptions.DEFAULT.ordinalTerminal());
        assertEquals(OrdinalTerminal.FOR, StringColumnOptions.PAYLOADS.ordinalTerminal());
        final BytesRef[][] docs = tupleRuns(terms(TERMS), 40_000, 3, 99, new Random(SEED));
        final Layout asked = assertEveryDocumentReadsBack("tuples-of-3", docs, OrdinalTerminal.BYTE_ALIGNED);
        assertEquals("the column was meant to gain from the aligned terminal", 0x41, asked.terminalId());
        final Layout[] byDefault = new Layout[1];
        withColumn(docs, StringColumnOptions.DEFAULT, (meta, reader) -> {
            final StringColumnMetadata.Dictionary dictionary = dictionaryOf(meta);
            byDefault[0] = new Layout(dictionary.ordinals().terminalId(), dictionary.ordinals().blockSize(), 0);
        });
        assertEquals(0x40, byDefault[0].terminalId());
        assertEquals(StringColumnOptions.DEFAULT_PACKED_ORDINAL_BLOCK_SIZE, byDefault[0].blockSize());
    }

    public void testARepetitivePrefixPromotesAColumnThatIsRandomAfterIt() throws IOException {
        final BytesRef[] terms = terms(TERMS);
        final Random random = new Random(SEED);
        final BytesRef[][] docs = new BytesRef[100_000][];
        BytesRef[] tuple = null;
        int left = 0;
        for (int d = 0; d < docs.length; d++) {
            if (d >= PREFIX_DOCS || left == 0) {
                tuple = new BytesRef[] { terms[random.nextInt(TERMS)], terms[random.nextInt(TERMS)], terms[random.nextInt(TERMS)] };
                left = 1 + random.nextInt(99);
            }
            docs[d] = tuple;
            left--;
        }
        final Layout packedFor = assertEveryDocumentReadsBack("repetitive-prefix-then-random", docs, OrdinalTerminal.FOR);
        final Layout byteAligned = assertEveryDocumentReadsBack("repetitive-prefix-then-random", docs, OrdinalTerminal.BYTE_ALIGNED);
        assertEquals("asking for FOR keeps the column packed", 0x40, packedFor.terminalId());
        assertEquals(StringColumnOptions.DEFAULT_PACKED_ORDINAL_BLOCK_SIZE, packedFor.blockSize());
        assertEquals("the repetitive prefix promotes the column to the aligned terminal", 0x41, byteAligned.terminalId());
        assertEquals(StringColumnOptions.DEFAULT_COMPRESSED_ORDINAL_BLOCK_SIZE, byteAligned.blockSize());
        assertThat(
            "the part of the column after the prefix is random, and the promoted column is larger",
            byteAligned.total(),
            greaterThan(packedFor.total())
        );
    }

    public void testColumnsWhoseDistributionChangesAfterTheTrial() throws IOException {
        final BytesRef[] terms = terms(5000);
        final BytesRef[] narrow = Arrays.copyOf(terms, 20);
        final Random random = new Random(SEED);
        final BytesRef[][] randomThenRepetitive = concat(
            tupleRuns(terms, PREFIX_DOCS, 3, 1, random),
            tupleRuns(terms, 100_000 - PREFIX_DOCS, 3, 99, random)
        );
        final BytesRef[][] narrowThenWide = concat(
            tupleRuns(narrow, PREFIX_DOCS, 3, 99, random),
            tupleRuns(terms, 100_000 - PREFIX_DOCS, 3, 1, random)
        );
        for (OrdinalTerminal terminal : OrdinalTerminal.values()) {
            assertEveryDocumentReadsBack("random-then-repetitive", randomThenRepetitive, terminal);
            assertEveryDocumentReadsBack("narrow-then-wide", narrowThenWide, terminal);
        }
    }

    private record Layout(int terminalId, int blockSize, long total) {}

    private Layout assertEveryDocumentReadsBack(String name, BytesRef[][] docs, OrdinalTerminal terminal) throws IOException {
        final Directory[] directory = new Directory[1];
        final Layout[] layout = new Layout[1];
        withColumnAndSkipIndex(docs, StringColumnOptions.DEFAULT.withOrdinalTerminal(terminal), dir -> {
            directory[0] = dir;
            return dir;
        }, (meta, reader, skipIndex) -> {
            long total = 0;
            for (String file : directory[0].listAll()) {
                total += directory[0].fileLength(file);
            }
            final StringColumnMetadata.Dictionary dictionary = dictionaryOf(meta);
            layout[0] = new Layout(dictionary.ordinals().terminalId(), dictionary.ordinals().blockSize(), total);
            logger.info(
                "NONSTATIONARY|{}|{}|terminal=0x{}|codec={}|block={}|total={}",
                name,
                terminal,
                Integer.toHexString(dictionary.ordinals().terminalId()),
                dictionary.ordinals().blockBytesCodecId(),
                dictionary.ordinals().blockSize(),
                total
            );
            for (int d = 0; d < docs.length; d++) {
                assertEquals(docs[d].length, reader.valueCount(d));
                final long first = reader.firstValueAddress(d);
                for (int slot = 0; slot < docs[d].length; slot++) {
                    assertEquals(docs[d][slot], reader.valueAt(first + slot));
                }
            }
        });
        return layout[0];
    }

    private static void assertMatches(BytesRef[][] docs, DocIdSetIterator actual, Predicate<BytesRef> predicate) throws IOException {
        for (int d = 0; d < docs.length; d++) {
            boolean expected = false;
            if (docs[d] != null) {
                for (BytesRef value : docs[d]) {
                    expected |= value != null && predicate.test(value);
                }
            }
            if (expected) {
                assertEquals(d, actual.nextDoc());
            }
        }
        assertEquals(DocIdSetIterator.NO_MORE_DOCS, actual.nextDoc());
    }

    private static BytesRef[] terms(int count) {
        final BytesRef[] terms = new BytesRef[count];
        for (int i = 0; i < count; i++) {
            terms[i] = new BytesRef("t" + String.format(Locale.ROOT, "%05d", i));
        }
        return terms;
    }

    private static BytesRef[][] tupleRuns(BytesRef[] terms, int docCount, int tupleLength, int maxRun, Random random) {
        final BytesRef[][] docs = new BytesRef[docCount][];
        BytesRef[] tuple = null;
        int left = 0;
        for (int d = 0; d < docCount; d++) {
            if (left == 0) {
                tuple = new BytesRef[tupleLength];
                for (int i = 0; i < tupleLength; i++) {
                    tuple[i] = terms[random.nextInt(terms.length)];
                }
                left = 1 + random.nextInt(maxRun);
            }
            docs[d] = tuple;
            left--;
        }
        return docs;
    }

    private static BytesRef[][] concat(BytesRef[][] first, BytesRef[][] second) {
        final BytesRef[][] docs = new BytesRef[first.length + second.length][];
        System.arraycopy(first, 0, docs, 0, first.length);
        System.arraycopy(second, 0, docs, first.length, second.length);
        return docs;
    }
}
