/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.columnar.string;

import org.apache.lucene.codecs.CodecUtil;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.IOContext;
import org.apache.lucene.store.IndexOutput;
import org.apache.lucene.util.BytesRef;
import org.elasticsearch.columnar.FormatVersion;
import org.elasticsearch.columnar.numeric.LongBlocks;
import org.elasticsearch.columnar.numeric.NumericBlockEncoder;
import org.elasticsearch.columnar.numeric.NumericColumnMetadata;
import org.elasticsearch.columnar.numeric.NumericPipeline;
import org.elasticsearch.columnar.numeric.OrdinalBlocks;
import org.elasticsearch.columnar.numeric.OrdinalTerminal;
import org.elasticsearch.columnar.substrate.BlockBytesCodec;
import org.elasticsearch.columnar.substrate.ColumnarCodecUtil;
import org.elasticsearch.logging.LogManager;
import org.elasticsearch.logging.Logger;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.zip.GZIPInputStream;

import static org.hamcrest.Matchers.equalTo;

/**
 * Writes the same documents through the real string column writer once per ordinal terminal and compares what
 * each stores. Each row is logged on a line starting with {@code COLUMN|}, so a script can lift the table out of
 * the test output. A row says whether the ordinals were stored compressed and through which terminal, because a
 * column whose ordinals the writer keeps packed never reaches the terminal and says nothing about it.
 */
public class OrdinalTerminalColumnTests extends ColumnarStringTestCase {

    private static final Logger logger = LogManager.getLogger(OrdinalTerminalColumnTests.class);

    private static final long SEED = 20261206L;
    private static final String HOST_MAC_REPLAY = System.getProperty(
        "tests.columnar.hostMacReplay",
        System.getProperty("user.home") + "/workspace/todo/columnar-vocabulary-article/results/anatomy/host-mac-syslog.txt.gz"
    );

    private static final OrdinalTerminal[] ARMS = OrdinalTerminal.values();

    /** What one arm wrote. */
    private record Arm(
        OrdinalTerminal terminal,
        String layout,
        long total,
        long[] fileBytes,
        int dictionarySize,
        boolean escapes,
        byte ordinalCodec,
        byte ordinalTerminal,
        int ordinalBlockSize,
        long dictionaryBytes,
        long afterDictionaryBytes,
        long replayBytes,
        long[] ordinals,
        long escapeValues
    ) {}

    private static final String[] EXTENSIONS = { "cna", "cnd", "cnk", "cnl", "cnm", "cnn" };

    private static String term(int index, int length) {
        final String hex = Integer.toHexString(index);
        return "t" + "0".repeat(Math.max(0, length - 1 - hex.length())) + hex;
    }

    private static BytesRef[][] pairRuns(int docs, int vocabulary, int meanRun, int tupleLength, long seed) {
        final Random r = new Random(seed);
        final BytesRef[][] out = new BytesRef[docs][];
        BytesRef[] current = null;
        int left = 0;
        for (int d = 0; d < docs; d++) {
            if (left == 0) {
                current = new BytesRef[tupleLength];
                for (int i = 0; i < tupleLength; i++) {
                    current[i] = new BytesRef(term(r.nextInt(vocabulary), 6));
                }
                left = 1 + r.nextInt(2 * meanRun - 1);
            }
            out[d] = current;
            left--;
        }
        return out;
    }

    /**
     * Tuples that visit every term of the vocabulary, each repeated in a short run, so that the dictionary
     * the writer builds holds the vocabulary rather than the sample a random draw would reach.
     */
    private static BytesRef[][] walkedPairs(int vocabulary, int run, int tuples) {
        final BytesRef[][] out = new BytesRef[tuples * run][];
        for (int t = 0; t < tuples; t++) {
            final BytesRef[] tuple = {
                new BytesRef(term((int) ((long) t * 2 % vocabulary), 6)),
                new BytesRef(term((int) (((long) t * 31 + 7) % vocabulary), 6)) };
            for (int r = 0; r < run; r++) {
                out[t * run + r] = tuple;
            }
        }
        return out;
    }

    private static BytesRef[][] singleValueRuns(int docs, int vocabulary, int run, long seed) {
        final Random r = new Random(seed);
        final BytesRef[][] out = new BytesRef[docs][];
        BytesRef current = null;
        for (int d = 0; d < docs; d++) {
            if (d % run == 0) {
                current = new BytesRef(term(r.nextInt(vocabulary), 6));
            }
            out[d] = new BytesRef[] { current };
        }
        return out;
    }

    private static BytesRef[][] randomOrder(int docs, int vocabulary, long seed) {
        final Random r = new Random(seed);
        final BytesRef[][] out = new BytesRef[docs][];
        for (int d = 0; d < docs; d++) {
            out[d] = new BytesRef[] { new BytesRef(term(r.nextInt(vocabulary), 6)) };
        }
        return out;
    }

    private static BytesRef[][] frequentHeadWithTail(int docs, int head, int tailDistinct, long seed) {
        final Random r = new Random(seed);
        final BytesRef[][] out = new BytesRef[docs][];
        for (int d = 0; d < docs; d++) {
            final String value = r.nextInt(100) < 95
                ? term(r.nextInt(head), 8)
                : "tail-" + Long.toHexString(r.nextInt(tailDistinct) * 2654435761L);
            out[d] = new BytesRef[] { new BytesRef(value) };
        }
        return out;
    }

    private static BytesRef[][] clustered(int distinct, int copies, boolean shuffle, long seed) {
        final List<BytesRef> values = new ArrayList<>();
        for (int t = 0; t < distinct; t++) {
            for (int c = 0; c < copies; c++) {
                values.add(new BytesRef(term(t, 6)));
            }
        }
        if (shuffle) {
            java.util.Collections.shuffle(values, new Random(seed));
        }
        final BytesRef[][] out = new BytesRef[values.size()][];
        for (int d = 0; d < out.length; d++) {
            out[d] = new BytesRef[] { values.get(d) };
        }
        return out;
    }

    private static BytesRef[][] hostMacReplay() throws IOException {
        final List<BytesRef[]> docs = new ArrayList<>();
        try (
            BufferedReader in = new BufferedReader(
                new InputStreamReader(new GZIPInputStream(Files.newInputStream(Paths.get(HOST_MAC_REPLAY))), "UTF-8")
            )
        ) {
            String line;
            while ((line = in.readLine()) != null) {
                final String[] parts = line.split(" ");
                final BytesRef[] slots = new BytesRef[parts.length];
                for (int i = 0; i < parts.length; i++) {
                    slots[i] = new BytesRef(parts[i]);
                }
                docs.add(slots);
            }
        }
        return docs.toArray(new BytesRef[0][]);
    }

    private static int headerLength(Directory dir) throws IOException {
        try (IndexOutput out = dir.createOutput("header-probe", IOContext.DEFAULT)) {
            ColumnarCodecUtil.writeHeader(out, "ColumNARTestColumn", FormatVersion.CURRENT, new byte[16], "");
            return Math.toIntExact(out.getFilePointer());
        } finally {
            dir.deleteFile("header-probe");
        }
    }

    private Arm write(BytesRef[][] docs, StringColumnOptions options, OrdinalTerminal terminal) throws IOException {
        final Directory[] captured = new Directory[1];
        final Arm[] result = new Arm[1];
        withColumnAndSkipIndex(docs, options, dir -> {
            captured[0] = dir;
            return dir;
        }, (metadata, reader, skipIndex) -> {
            final long[] fileBytes = new long[EXTENSIONS.length];
            long total = 0;
            for (int i = 0; i < EXTENSIONS.length; i++) {
                fileBytes[i] = captured[0].fileLength("str." + EXTENSIONS[i]);
                total += fileBytes[i];
            }
            for (int d = 0; d < docs.length; d++) {
                final long first = reader.firstValueAddress(d);
                assertThat(reader.valueCount(d), equalTo((long) docs[d].length));
                for (int slot = 0; slot < docs[d].length; slot++) {
                    assertEquals("doc [" + d + "] slot [" + slot + "] reads back as written", docs[d][slot], reader.valueAt(first + slot));
                }
            }
            if (metadata instanceof StringColumnMetadata.Dictionary dictionary) {
                final NumericColumnMetadata ordinalMeta = dictionary.ordinals();
                final DictionaryStringColumnReader dictionaryReader = (DictionaryStringColumnReader) reader;
                final long[] ordinals = new long[Math.toIntExact(dictionary.numValues())];
                for (int i = 0; i < ordinals.length; i++) {
                    ordinals[i] = dictionaryReader.ordinalAt(i);
                }
                final int header = headerLength(captured[0]);
                final long dictionaryBytes = ordinalMeta.valuesOffset() - header;
                final long afterDictionary = fileBytes[1] - ordinalMeta.valuesOffset() - CodecUtil.footerLength();
                long replay = -1;
                if (ordinalMeta.blockBytesCodecId() == BlockBytesCodec.ZSTD_ID) {
                    final NumericPipeline pipeline = NumericPipeline.compressedOrdinalPipeline(
                        ordinalMeta.blockSize(),
                        terminalOfId(ordinalMeta.terminalId())
                    );
                    try (Directory scratch = newDirectory()) {
                        final LongBlocks.Metadata replayMeta = OrdinalBlocks.write(
                            scratch,
                            "replay",
                            pipeline,
                            BlockBytesCodec.ZSTD_ID,
                            ordinals
                        );
                        replay = OrdinalBlocks.sizes(scratch, "replay", replayMeta).blockBytes();
                    }
                }
                result[0] = new Arm(
                    terminal,
                    "DICTIONARY",
                    total,
                    fileBytes,
                    dictionary.dictionarySize(),
                    dictionary.hasEscapes(),
                    ordinalMeta.blockBytesCodecId(),
                    ordinalMeta.terminalId(),
                    ordinalMeta.blockSize(),
                    dictionaryBytes,
                    afterDictionary,
                    replay,
                    ordinals,
                    dictionary.escapes() == null ? 0 : dictionary.escapes().numValues()
                );
            } else {
                result[0] = new Arm(
                    terminal,
                    metadata.layout().name(),
                    total,
                    fileBytes,
                    0,
                    false,
                    (byte) -1,
                    (byte) -1,
                    -1,
                    0,
                    0,
                    -1,
                    null,
                    0
                );
            }
        });
        return result[0];
    }

    private static String ext(long[] fileBytes) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < EXTENSIONS.length; i++) {
            sb.append(EXTENSIONS[i]).append('=').append(fileBytes[i]).append(i + 1 < EXTENSIONS.length ? "," : "");
        }
        return sb.toString();
    }

    private static OrdinalTerminal terminalOfId(byte id) {
        for (OrdinalTerminal terminal : OrdinalTerminal.values()) {
            if (expectedTerminalId(terminal) == id) {
                return terminal;
            }
        }
        throw new AssertionError("no ordinal terminal has the id [" + id + "]");
    }

    private static byte expectedTerminalId(OrdinalTerminal terminal) {
        return switch (terminal) {
            case FOR -> (byte) 0x40;
            case BYTE_ALIGNED -> (byte) 0x41;
        };
    }

    /** What the ordinals occupy through each terminal and the block compressor, whatever the writer chose for them. */
    private static long[] forcedCompressedBytes(long[] ordinals, int blockSize) throws IOException {
        final OrdinalTerminal[] terminals = OrdinalTerminal.values();
        final long[] bytes = new long[terminals.length];
        for (int i = 0; i < terminals.length; i++) {
            try (Directory scratch = new org.apache.lucene.store.ByteBuffersDirectory()) {
                final LongBlocks.Metadata meta = OrdinalBlocks.write(
                    scratch,
                    "forced",
                    NumericPipeline.compressedOrdinalPipeline(blockSize, terminals[i]),
                    BlockBytesCodec.ZSTD_ID,
                    ordinals
                );
                bytes[i] = OrdinalBlocks.sizes(scratch, "forced", meta).blockBytes();
            }
        }
        return bytes;
    }

    private static int ordinalBits(Arm arm) {
        return Long.SIZE - Long.numberOfLeadingZeros(arm.dictionarySize() + 1L + (arm.escapes() ? 1 : 0));
    }

    /**
     * The terminal the writer's trial is expected to pick, or null for packed ordinals, from the bytes of the first two
     * compressed blocks: packed, compressed through the packed terminal, and compressed through the terminal the column
     * asked for. The limits are the ones the rule is meant to have: compressed at half of packed or less, the asked
     * terminal over the packed one at four fifths or less, and a switch from packed at 15 percent of packed or less.
     */
    private static OrdinalTerminal expectedTerminal(long packed, long forBytes, long askedBytes, OrdinalTerminal asked) {
        if (packed <= 0) {
            return null;
        }
        final boolean forCompresses = forBytes <= packed * 0.5;
        if (asked == OrdinalTerminal.FOR) {
            return forCompresses ? OrdinalTerminal.FOR : null;
        }
        if (forCompresses) {
            return askedBytes <= forBytes * 0.8 ? asked : OrdinalTerminal.FOR;
        }
        return askedBytes <= packed * 0.15 ? asked : null;
    }

    private static final int TRIAL_VALUES = 2 * StringColumnOptions.DEFAULT_COMPRESSED_ORDINAL_BLOCK_SIZE;

    /**
     * The two prices the writer compares to pick a shape for the ordinals, rebuilt here from its description: the
     * first two compressed blocks of ordinals through the compressed pipeline and zstd, against the same values
     * through the packed pipeline in blocks of 128. The test asserts the decision this reaches is the one the writer
     * took, which is what makes the rebuild trustworthy.
     */
    private static long[] trialBytes(long[] ordinals, OrdinalTerminal terminal) throws IOException {
        final int packedBlock = StringColumnOptions.DEFAULT_PACKED_ORDINAL_BLOCK_SIZE;
        final int compressedBlock = StringColumnOptions.DEFAULT_COMPRESSED_ORDINAL_BLOCK_SIZE;
        final NumericBlockEncoder packedEncoder = new NumericBlockEncoder(
            NumericPipeline.runsAndOutliersPipeline(packedBlock),
            packedBlock
        );
        final long[] packedScratch = new long[packedBlock];
        final org.apache.lucene.store.ByteBuffersDataOutput packedOut = new org.apache.lucene.store.ByteBuffersDataOutput();
        for (int start = 0; start + packedBlock <= TRIAL_VALUES; start += packedBlock) {
            System.arraycopy(ordinals, start, packedScratch, 0, packedBlock);
            packedEncoder.encode(packedScratch, packedBlock, packedOut);
        }
        final NumericBlockEncoder compressedEncoder = new NumericBlockEncoder(
            NumericPipeline.compressedOrdinalPipeline(compressedBlock, terminal),
            compressedBlock
        );
        final BlockBytesCodec codec = BlockBytesCodec.forId(BlockBytesCodec.ZSTD_ID);
        final long[] compressedScratch = new long[compressedBlock];
        final org.apache.lucene.store.ByteBuffersDataOutput compressedOut = new org.apache.lucene.store.ByteBuffersDataOutput();
        for (int start = 0; start + compressedBlock <= TRIAL_VALUES; start += compressedBlock) {
            final int at = start;
            codec.write(o -> {
                System.arraycopy(ordinals, at, compressedScratch, 0, compressedBlock);
                compressedEncoder.encode(compressedScratch, compressedBlock, o);
            }, compressedOut);
        }
        return new long[] { packedOut.size(), compressedOut.size() };
    }

    private void compare(String name, BytesRef[][] docs) throws IOException {
        compare(name, docs, false);
    }

    private void compare(String name, BytesRef[][] docs, boolean expectAlignedCompression) throws IOException {
        long values = 0;
        for (BytesRef[] doc : docs) {
            values += doc.length;
        }
        final StringColumnOptions defaults = StringColumnOptions.DEFAULT;
        final Arm plain = write(docs, defaults.withPolicies(DictionaryPolicy.NONE, defaults.summary()), OrdinalTerminal.FOR);
        assertThat(plain.layout(), equalTo("PLAIN"));
        logger.info("COLUMN|{}|{}|PLAIN|total={}|files={}", name, values, plain.total(), ext(plain.fileBytes()));
        Arm baseline = null;
        long otherBytes = -1;
        for (OrdinalTerminal terminal : ARMS) {
            final Arm arm = write(docs, defaults.withOrdinalTerminal(terminal), terminal);
            if (baseline == null) {
                baseline = arm;
            }
            final boolean compressed = arm.ordinalCodec() == BlockBytesCodec.ZSTD_ID;
            OrdinalTerminal expectedTerminal = null;
            if (expectAlignedCompression && terminal != OrdinalTerminal.FOR) {
                assertThat("the case is meant to reach the aligned terminal", arm.ordinalCodec(), equalTo(BlockBytesCodec.ZSTD_ID));
            }
            long[] forced = { -1, -1, -1 };
            long[] trial = { -1, -1 };
            long summaryBytes = -1;
            if (arm.layout().equals("DICTIONARY")) {
                final Arm withoutSummary = write(
                    docs,
                    defaults.withPolicies(defaults.dictionary(), SummaryPolicy.NONE).withOrdinalTerminal(terminal),
                    terminal
                );
                if (withoutSummary.layout().equals("DICTIONARY")
                    && withoutSummary.dictionarySize() == arm.dictionarySize()
                    && withoutSummary.escapeValues() == arm.escapeValues()
                    && withoutSummary.ordinalCodec() == arm.ordinalCodec()) {
                    summaryBytes = arm.total() - withoutSummary.total();
                    assertTrue("the summary adds bytes and never removes them", summaryBytes >= 0);
                }
                if (arm.ordinals().length >= TRIAL_VALUES) {
                    trial = trialBytes(arm.ordinals(), terminal);
                    final long[] forTrial = trialBytes(arm.ordinals(), OrdinalTerminal.FOR);
                    expectedTerminal = expectedTerminal(forTrial[0], forTrial[1], trial[1], terminal);
                    assertThat("the rebuilt trial reaches the decision the writer took", expectedTerminal != null, equalTo(compressed));
                    if (compressed) {
                        assertThat(
                            "the terminal the column records is the one the trial picked",
                            arm.ordinalTerminal(),
                            equalTo(expectedTerminalId(expectedTerminal))
                        );
                    }
                } else {
                    assertThat("a column below the trial size is packed", compressed, equalTo(false));
                }
            }
            if (arm.layout().equals("DICTIONARY") && baseline.layout().equals("DICTIONARY")) {
                assertThat("the dictionary is the same under every terminal", arm.dictionarySize(), equalTo(baseline.dictionarySize()));
                assertThat("the escapes are the same under every terminal", arm.escapeValues(), equalTo(baseline.escapeValues()));
                assertArrayEquals("every value names the same ordinal under every terminal", baseline.ordinals(), arm.ordinals());
                assertThat(
                    "the dictionary bytes are the same under every terminal",
                    arm.dictionaryBytes(),
                    equalTo(baseline.dictionaryBytes())
                );
                assertThat("the addressing is the same under every terminal", arm.fileBytes()[0], equalTo(baseline.fileBytes()[0]));
                assertThat("the lengths are the same under every terminal", arm.fileBytes()[3], equalTo(baseline.fileBytes()[3]));
                if (compressed && arm.escapes() == false) {
                    final long other = arm.afterDictionaryBytes() - arm.replayBytes();
                    assertTrue("the ordinal blocks fit in the bytes after the dictionary", other >= 0);
                    if (otherBytes < 0) {
                        otherBytes = other;
                    }
                    assertThat("what follows the ordinal blocks does not depend on the terminal", other, equalTo(otherBytes));
                }
                forced = forcedCompressedBytes(arm.ordinals(), StringColumnOptions.DEFAULT_COMPRESSED_ORDINAL_BLOCK_SIZE);
                if (compressed) {
                    assertThat("the replay is what the column stores", forced[expectedTerminal.ordinal()], equalTo(arm.replayBytes()));
                }
            }
            logger.info(
                "COLUMN|{}|{}|{}|layout={}|ordinals={}|terminal={}|dictionarySize={}|ordinalBits={}|escapes={}|total={}|dictionaryBytes={}|afterDictionary={}|forced={}/{}|otherAfterOrdinals={}|ordinalBlockSize={}|trial={}/{}|summaryBytes={}|files={}",
                name,
                values,
                terminal,
                arm.layout(),
                compressed ? "zstd" : "packed",
                compressed ? String.format(java.util.Locale.ROOT, "0x%02x", arm.ordinalTerminal()) : "unused",
                arm.dictionarySize(),
                arm.layout().equals("DICTIONARY") ? ordinalBits(arm) : 0,
                arm.escapeValues(),
                arm.total(),
                arm.dictionaryBytes(),
                arm.afterDictionaryBytes(),
                forced[0],
                forced[1],
                arm.replayBytes() < 0 ? -1 : arm.afterDictionaryBytes() - arm.replayBytes(),
                arm.ordinalBlockSize(),
                trial[0],
                trial[1],
                summaryBytes,
                ext(arm.fileBytes())
            );
        }
    }

    public void testOrdinalBytesAreWhatTheReplayWritesOnceTheSummaryIsOff() throws IOException {
        final BytesRef[][] docs = pairRuns(60_000, 200, 88, 2, SEED + 200);
        final StringColumnOptions noSummary = StringColumnOptions.DEFAULT.withPolicies(
            StringColumnOptions.DEFAULT_DICTIONARY,
            SummaryPolicy.NONE
        );
        for (OrdinalTerminal terminal : ARMS) {
            final Arm arm = write(docs, noSummary.withOrdinalTerminal(terminal), terminal);
            assertThat(arm.ordinalCodec(), equalTo(BlockBytesCodec.ZSTD_ID));
            assertThat(arm.escapes(), equalTo(false));
            assertThat(
                "without the summary the bytes after the dictionary are the ordinal blocks",
                arm.afterDictionaryBytes(),
                equalTo(arm.replayBytes())
            );
        }
    }

    public void testRepeatedPairsAndTuples() throws IOException {
        compare("pairs-runs88-vocab5000", pairRuns(40_000, 5000, 88, 2, SEED));
        compare("pairs-runs88-vocab200", pairRuns(60_000, 200, 88, 2, SEED + 200), true);
        for (int length : new int[] { 3, 4, 7, 8 }) {
            compare("tuple" + length + "-runs50-vocab300", pairRuns(40_000, 300, 50, length, SEED + length), true);
        }
    }

    public void testSingleValuedRunsAndRandomOrder() throws IOException {
        compare("single-runs177-vocab5000", singleValueRuns(40_000, 5000, 177, SEED));
        compare("single-runs3-vocab5000", singleValueRuns(40_002, 5000, 3, SEED));
        compare("single-random-vocab300", randomOrder(40_000, 300, SEED));
    }

    public void testFrequentHeadWithEscapedTail() throws IOException {
        compare("head100-tail30000", frequentHeadWithTail(60_000, 100, 30_000, SEED));
    }

    public void testDictionarySizesAcrossOrdinalWidths() throws IOException {
        for (int vocabulary : new int[] { 100, 200, 300, 4000, 33_000, 66_000 }) {
            compare("walked-pairs-run4-vocab" + vocabulary, walkedPairs(vocabulary, 4, Math.max(vocabulary, 2048)));
        }
    }

    public void testValueCountsAroundTheCompressedBlock() throws IOException {
        for (int docs : new int[] { 2047, 2048, 2049, 4095, 4096, 4097, 6143, 6144, 6145 }) {
            compare("pairs-docs" + docs + "-vocab300", pairRuns(docs, 300, 88, 2, SEED + docs));
        }
    }

    public void testSmallDictionaries() throws IOException {
        for (int vocabulary : new int[] { 3, 7, 15, 31, 63 }) {
            compare("pairs-runs88-vocab" + vocabulary, pairRuns(60_000, vocabulary, 88, 2, SEED + vocabulary));
        }
    }

    public void testClusteredAndShuffledOrder() throws IOException {
        compare("clustered-300x133", clustered(300, 133, false, SEED));
        compare("shuffled-300x133", clustered(300, 133, true, SEED));
    }

    public void testHostMacPilotReplay() throws IOException {
        assumeTrue("the saved host.mac input is at [" + HOST_MAC_REPLAY + "]", Files.exists(Paths.get(HOST_MAC_REPLAY)));
        compare("host.mac-pilot", hostMacReplay(), true);
    }
}
