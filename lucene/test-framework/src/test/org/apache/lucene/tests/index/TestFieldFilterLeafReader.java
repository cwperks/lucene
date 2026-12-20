/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.lucene.tests.index;

import java.util.Set;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.IntPoint;
import org.apache.lucene.document.KnnByteVectorField;
import org.apache.lucene.document.KnnFloat16VectorField;
import org.apache.lucene.document.KnnFloatVectorField;
import org.apache.lucene.document.NumericDocValuesField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.VectorSimilarityFunction;
import org.apache.lucene.search.AcceptDocs;
import org.apache.lucene.search.TopKnnCollector;
import org.apache.lucene.tests.util.LuceneTestCase;
import org.apache.lucene.tests.util.TestUtil;

public class TestFieldFilterLeafReader extends LuceneTestCase {
  public void testFieldAccessMatchesFieldInfos() throws Exception {
    try (var dir = newDirectory();
        var writer =
            new IndexWriter(dir, newIndexWriterConfig().setCodec(TestUtil.getDefaultCodec()))) {
      var doc = new Document();
      doc.add(NumericDocValuesField.indexedField("number", 7));
      doc.add(new IntPoint("point", 42));
      doc.add(new KnnFloatVectorField("floats", new float[] {1, 2}));
      doc.add(
          new KnnFloat16VectorField(
              "halves", new short[] {0, 0}, VectorSimilarityFunction.EUCLIDEAN));
      doc.add(new KnnByteVectorField("bytes", new byte[] {1, 2}));
      writer.addDocument(doc);

      writer.commit();
      var fields = Set.of("number", "point", "floats", "halves", "bytes");
      for (boolean negate : new boolean[] {false, true}) {
        try (var reader = DirectoryReader.open(dir)) {
          var leaf = getOnlyLeafReader(reader);
          leaf.incRef();
          try (var view = new FieldFilterLeafReader(leaf, fields, negate)) {
            for (String field : fields) {
              assertEquals(field, negate, view.getFieldInfos().fieldInfo(field) == null);
            }
            assertEquals(negate, view.getNumericDocValues("number") == null);
            assertEquals(negate, view.getDocValuesSkipper("number") == null);
            assertEquals(negate, view.getPointValues("point") == null);
            assertEquals(negate, view.getFloatVectorValues("floats") == null);
            assertEquals(negate, view.getFloat16VectorValues("halves") == null);
            assertEquals(negate, view.getByteVectorValues("bytes") == null);

            // The collector overloads can be called directly without a FieldInfos lookup.
            var acceptDocs = AcceptDocs.fromLiveDocs(view.getLiveDocs(), view.maxDoc());
            int expected = negate ? 0 : 1;
            var floats = new TopKnnCollector(1, 10);
            view.searchNearestVectors("floats", new float[] {1, 2}, floats, acceptDocs);
            assertEquals(expected, floats.topDocs().scoreDocs.length);
            var halves = new TopKnnCollector(1, 10);
            view.searchNearestVectors("halves", new short[] {0, 0}, halves, acceptDocs);
            assertEquals(expected, halves.topDocs().scoreDocs.length);
            var bytes = new TopKnnCollector(1, 10);
            view.searchNearestVectors("bytes", new byte[] {1, 2}, bytes, acceptDocs);
            assertEquals(expected, bytes.topDocs().scoreDocs.length);
          }
        }
      }
    }
  }
}
