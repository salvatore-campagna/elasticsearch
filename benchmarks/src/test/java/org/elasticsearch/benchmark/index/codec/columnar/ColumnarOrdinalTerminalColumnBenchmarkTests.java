/*
 * Copyright Elasticsearch B.V. and/or licensed to Elasticsearch B.V. under one
 * or more contributor license agreements. Licensed under the "Elastic License
 * 2.0", the "GNU Affero General Public License v3.0 only", and the "Server Side
 * Public License v 1"; you may not use this file except in compliance with, at
 * your election, the "Elastic License 2.0", the "GNU Affero General Public
 * License v3.0 only", or the "Server Side Public License, v 1".
 */

package org.elasticsearch.benchmark.index.codec.columnar;

import org.apache.lucene.document.BinaryDocValuesField;
import org.apache.lucene.document.Document;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.NoMergePolicy;
import org.apache.lucene.store.Directory;
import org.apache.lucene.util.BytesRef;
import org.elasticsearch.test.ESTestCase;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;

public class ColumnarOrdinalTerminalColumnBenchmarkTests extends ESTestCase {

    private static final String FIELD = "value";

    public void testSparseReadsGoToTheLeafThatOwnsTheDocument() throws IOException {
        final int docs = 500;
        try (Directory dir = newDirectory()) {
            final IndexWriterConfig config = new IndexWriterConfig().setMaxBufferedDocs(50).setMergePolicy(NoMergePolicy.INSTANCE);
            try (IndexWriter writer = new IndexWriter(dir, config)) {
                for (int d = 0; d < docs; d++) {
                    final Document document = new Document();
                    document.add(new BinaryDocValuesField(FIELD, new BytesRef("doc-" + d)));
                    writer.addDocument(document);
                }
                writer.commit();
            }
            try (DirectoryReader reader = DirectoryReader.open(dir)) {
                assertThat(reader.leaves().size(), greaterThan(1));
                final TreeSet<Integer> sample = new TreeSet<>();
                for (LeafReaderContext leaf : reader.leaves()) {
                    sample.add(leaf.docBase);
                    sample.add(leaf.docBase + leaf.reader().maxDoc() - 1);
                }
                while (sample.size() < 80) {
                    sample.add(between(0, docs - 1));
                }
                final int[] targets = sample.stream().mapToInt(Integer::intValue).toArray();
                final Map<Integer, String> read = new HashMap<>();
                final int reads = ColumnarOrdinalTerminalColumnBenchmark.readSparse(
                    reader,
                    FIELD,
                    targets,
                    (doc, value) -> read.put(doc, value.utf8ToString())
                );
                assertThat(reads, equalTo(targets.length));
                for (int target : targets) {
                    assertThat(read.get(target), equalTo("doc-" + target));
                }
            }
        }
    }

    public void testADocumentSampledTwiceIsReadOnce() throws IOException {
        try (Directory dir = newDirectory()) {
            final IndexWriterConfig config = new IndexWriterConfig().setMaxBufferedDocs(10).setMergePolicy(NoMergePolicy.INSTANCE);
            try (IndexWriter writer = new IndexWriter(dir, config)) {
                for (int d = 0; d < 30; d++) {
                    final Document document = new Document();
                    document.add(new BinaryDocValuesField(FIELD, new BytesRef("doc-" + d)));
                    writer.addDocument(document);
                }
                writer.commit();
            }
            try (DirectoryReader reader = DirectoryReader.open(dir)) {
                final int reads = ColumnarOrdinalTerminalColumnBenchmark.readSparse(
                    reader,
                    FIELD,
                    new int[] { 5, 5, 6, 12, 12 },
                    (doc, value) -> {}
                );
                assertThat(reads, equalTo(3));
            }
        }
    }
}
