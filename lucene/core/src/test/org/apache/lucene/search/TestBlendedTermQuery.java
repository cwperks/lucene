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
package org.apache.lucene.search;

import java.io.IOException;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field.Store;
import org.apache.lucene.document.StringField;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.MultiReader;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.similarities.Similarity;
import org.apache.lucene.store.Directory;
import org.apache.lucene.tests.index.RandomIndexWriter;
import org.apache.lucene.tests.search.QueryUtils;
import org.apache.lucene.tests.util.LuceneTestCase;

public class TestBlendedTermQuery extends LuceneTestCase {

  public void testEquals() {
    Term t1 = new Term("foo", "bar");

    BlendedTermQuery bt1 = new BlendedTermQuery.Builder().add(t1).build();
    BlendedTermQuery bt2 = new BlendedTermQuery.Builder().add(t1).build();
    QueryUtils.checkEqual(bt1, bt2);

    bt1 =
        new BlendedTermQuery.Builder()
            .setRewriteMethod(BlendedTermQuery.BOOLEAN_REWRITE)
            .add(t1)
            .build();
    bt2 =
        new BlendedTermQuery.Builder()
            .setRewriteMethod(BlendedTermQuery.DISJUNCTION_MAX_REWRITE)
            .add(t1)
            .build();
    QueryUtils.checkUnequal(bt1, bt2);

    Term t2 = new Term("foo", "baz");

    bt1 = new BlendedTermQuery.Builder().add(t1).add(t2).build();
    bt2 = new BlendedTermQuery.Builder().add(t2).add(t1).build();
    QueryUtils.checkEqual(bt1, bt2);

    float boost1 = random().nextFloat();
    float boost2 = random().nextFloat();
    bt1 = new BlendedTermQuery.Builder().add(t1, boost1).add(t2, boost2).build();
    bt2 = new BlendedTermQuery.Builder().add(t2, boost2).add(t1, boost1).build();
    QueryUtils.checkEqual(bt1, bt2);
  }

  public void testToString() {
    assertEquals("Blended()", new BlendedTermQuery.Builder().build().toString());
    Term t1 = new Term("foo", "bar");
    assertEquals("Blended(foo:bar)", new BlendedTermQuery.Builder().add(t1).build().toString());
    Term t2 = new Term("foo", "baz");
    assertEquals(
        "Blended(foo:bar foo:baz)",
        new BlendedTermQuery.Builder().add(t1).add(t2).build().toString());
    assertEquals(
        "Blended((foo:bar)^4.0 (foo:baz)^3.0)",
        new BlendedTermQuery.Builder().add(t1, 4).add(t2, 3).build().toString());
  }

  public void testSearcherStatisticsAreBlended() throws IOException {
    try (Directory dir = newDirectory();
        RandomIndexWriter writer = new RandomIndexWriter(random(), dir)) {
      Term a = new Term("f", "aa");
      Term b = new Term("f", "ab");
      for (Term term : new Term[] {a, b}) {
        Document doc = new Document();
        doc.add(new StringField("f", term.text(), Store.NO));
        writer.addDocument(doc);
      }
      try (IndexReader reader = writer.getReader()) {
        // Model a second shard with eight more documents containing b.
        IndexSearcher searcher =
            new IndexSearcher(reader) {
              @Override
              public FieldStats fieldStats(String field) {
                return new FieldStats(field, 10, 10, 10, 10);
              }

              @Override
              public TermStats termStats(Term term, int docFreq, long totalTermFreq) {
                long remote = b.equals(term) ? 8 : 0;
                return new TermStats(term.bytes(), docFreq + remote, totalTermFreq + remote);
              }
            };
        float rare = searcher.search(new TermQuery(a), 1).scoreDocs[0].score;
        float common = searcher.search(new TermQuery(b), 1).scoreDocs[0].score;
        assertTrue(rare > common);
        // BM25 alone would not catch an incorrect blended total term frequency.
        Similarity delegate = searcher.getSimilarity();
        searcher.setSimilarity(
            new Similarity() {
              @Override
              public SimScorer scorer(float boost, FieldStats field, TermStats... stats) {
                assertEquals(1, stats.length);
                assertEquals(9, stats[0].docFreq());
                assertEquals(10, stats[0].totalTermFreq());
                return delegate.scorer(boost, field, stats);
              }
            });
        IndexSearcher local = new IndexSearcher(reader);
        for (BlendedTermQuery.RewriteMethod method :
            new BlendedTermQuery.RewriteMethod[] {
              BlendedTermQuery.BOOLEAN_REWRITE, BlendedTermQuery.DISJUNCTION_MAX_REWRITE
            }) {
          Query query =
              new BlendedTermQuery.Builder().setRewriteMethod(method).add(a).add(b).build();
          // A distributed searcher may rewrite locally before collecting remote statistics.
          Query rewritten = local.rewrite(query);
          TopDocs hits = searcher.search(rewritten, 2);
          assertEquals(2, hits.totalHits.value());
          for (ScoreDoc hit : hits.scoreDocs) {
            assertEquals(common, hit.score, 0f);
          }
          assertEquals(
              local.search(new TermQuery(a), 1).scoreDocs[0].score,
              local.search(rewritten, 2).scoreDocs[0].score,
              0f);
        }
        // Both completions have the same edit distance and boost.
        TopDocs fuzzy = searcher.search(new FuzzyQuery(new Term("f", "ac"), 1), 2);
        assertEquals(2, fuzzy.totalHits.value());
        assertEquals(fuzzy.scoreDocs[0].score, fuzzy.scoreDocs[1].score, 0f);
      }
    }
  }

  public void testBlendAcrossDisjointShards() throws IOException {
    Term rare = new Term("f", "aa");
    Term common = new Term("f", "ab");
    try (Directory left = newDirectory();
        Directory right = newDirectory();
        RandomIndexWriter first = new RandomIndexWriter(random(), left);
        RandomIndexWriter second = new RandomIndexWriter(random(), right)) {
      for (int i = 0; i < 10; i++) {
        Document doc = new Document();
        doc.add(new StringField("f", i == 0 ? rare.text() : common.text(), Store.NO));
        (i == 0 ? first : second).addDocument(doc);
      }
      try (IndexReader a = first.getReader();
          IndexReader b = second.getReader();
          MultiReader both = new MultiReader(new IndexReader[] {a, b}, false)) {
        IndexSearcher reference = new IndexSearcher(both);
        Query query = new BlendedTermQuery.Builder().add(rare).add(common).build();
        float expected = reference.search(query, 10).scoreDocs[0].score;
        for (IndexReader shard : new IndexReader[] {a, b}) {
          IndexSearcher searcher =
              new IndexSearcher(shard) {
                @Override
                public FieldStats fieldStats(String field) throws IOException {
                  return reference.fieldStats(field);
                }

                @Override
                public TermStats termStats(Term term, int docFreq, long totalTermFreq)
                    throws IOException {
                  return globalStats(term);
                }

                @Override
                protected TermStats missingTermStats(Term term) throws IOException {
                  return globalStats(term);
                }

                private TermStats globalStats(Term term) throws IOException {
                  int df = both.docFreq(term);
                  return df == 0 ? null : reference.termStats(term, df, both.totalTermFreq(term));
                }
              };
          TopDocs hits = searcher.search(query, 10);
          assertEquals(shard.numDocs(), hits.scoreDocs.length);
          for (ScoreDoc hit : hits.scoreDocs) {
            assertEquals(expected, hit.score, 0f);
          }
        }
      }
    }
  }

  public void testBlendedScores() throws IOException {
    Directory dir = newDirectory();
    RandomIndexWriter w = new RandomIndexWriter(random(), dir);

    Document doc = new Document();
    doc.add(new StringField("f", "a", Store.NO));
    w.addDocument(doc);

    doc = new Document();
    doc.add(new StringField("f", "b", Store.NO));
    for (int i = 0; i < 10; ++i) {
      w.addDocument(doc);
    }

    IndexReader reader = w.getReader();
    IndexSearcher searcher = newSearcher(reader);
    BlendedTermQuery query =
        new BlendedTermQuery.Builder()
            .setRewriteMethod(new BlendedTermQuery.DisjunctionMaxRewrite(0f))
            .add(new Term("f", "a"))
            .add(new Term("f", "b"))
            .build();

    TopDocs topDocs = searcher.search(query, 20);
    assertEquals(11, topDocs.totalHits.value());
    // All docs must have the same score
    for (int i = 0; i < topDocs.scoreDocs.length; ++i) {
      assertEquals(topDocs.scoreDocs[0].score, topDocs.scoreDocs[i].score, 0.0f);
    }

    reader.close();
    w.close();
    dir.close();
  }
}
