package com.example.server.brain;

import com.example.server.brain.Brain.Evidence;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.lucene.analysis.CharArraySet;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.TermInSetQuery;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.similarities.BM25Similarity;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.util.BytesRef;

/** One commit replaces all chunks for a single immutable media version. */
final class SearchTextIndex {
  private static final Pattern QUESTION =
      Pattern.compile(
          "请问|请帮我|分别|课程|视频|对比|比较(?!并?交换|和交换)|区别|哪些|什么|如何|怎么|为什么|关系|联系|"
              + "介绍|讲解|讲到|提到|两门|各自|不同|相同|异同|是否|之间|哪里|哪门|哪里讲");
  private static final Set<String> STOP =
      Set.of(
          "the",
          "a",
          "an",
          "is",
          "are",
          "of",
          "for",
          "in",
          "to",
          "what",
          "how",
          "and",
          "with",
          "or",
          "does",
          "compare",
          "course",
          "courses",
          "between",
          "difference",
          "vs",
          "中的",
          "里的",
          "讲的",
          "说的",
          "一下",
          "一下子",
          "对于",
          "的是",
          "有何",
          "关于",
          "这个");
  // Chinese bigrams and normalized words, preserving class names and English abbreviations.
  private final CJKAnalyzer analyzer = new CJKAnalyzer(CharArraySet.EMPTY_SET);
  private final Path directory;

  SearchTextIndex(String directory) {
    this.directory = Path.of(directory);
  }

  void close() {
    analyzer.close();
  }

  private static String normalize(String text) {
    return text.replace('.', ' ').replace('$', ' ');
  }

  Set<String> tokens(String input, boolean question) {
    String text = normalize(question ? QUESTION.matcher(input).replaceAll(" ") : input);
    Set<String> terms = new LinkedHashSet<>();
    try (var stream = analyzer.tokenStream("content", text)) {
      var term = stream.addAttribute(CharTermAttribute.class);
      stream.reset();
      while (stream.incrementToken()) {
        String word = term.toString();
        if (question
            && (STOP.contains(word)
                || (word.length() == 1
                    && Character.isIdeographic(word.charAt(0))
                    && input.length() > 1))) continue;
        if (!question || terms.size() < 128) terms.add(word);
      }
      stream.end();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return terms;
  }

  synchronized void replace(String key, Map<String, List<Evidence>> chunks) {
    List<Document> documents = new ArrayList<>();
    chunks.forEach(
        (chunkId, segments) -> {
          var doc = new Document();
          doc.add(new StringField("scope", key, Field.Store.NO));
          doc.add(new StringField("chunk", chunkId, Field.Store.YES));
          for (var e : segments) {
            if ("VISION".equals(e.source())) {
              doc.add(new TextField("content", normalize(e.indexText()), Field.Store.NO));
              continue;
            }
            doc.add(new TextField("content", normalize(e.transcript()), Field.Store.NO));
            for (String line : e.ocrTexts())
              doc.add(new TextField("content", normalize(line), Field.Store.NO));
          }
          documents.add(doc);
        });
    try (var dir = FSDirectory.open(directory)) {
      if (documents.isEmpty() && !DirectoryReader.indexExists(dir)) return;
      try (var writer =
          new IndexWriter(dir, new IndexWriterConfig(analyzer).setCommitOnClose(false))) {
        var version = new Term("scope", key);
        if (documents.isEmpty()) writer.deleteDocuments(version);
        else writer.updateDocuments(version, documents);
        writer.commit();
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  boolean has(String key) {
    try (var dir = FSDirectory.open(directory)) {
      if (!DirectoryReader.indexExists(dir)) return false;
      try (var reader = DirectoryReader.open(dir)) {
        return new IndexSearcher(reader).count(new TermQuery(new Term("scope", key))) > 0;
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static boolean shortKeyword(String query) {
    return query.matches("[\\p{IsHan}]{3,8}")
        && !QUESTION.matcher(query).find()
        && !query.matches(".*[的和与或吗呢为何在是有].*");
  }

  List<String> search(Set<String> scopes, Set<String> terms, int chunkCount) throws IOException {
    return search(scopes, terms, chunkCount, false);
  }

  List<String> search(Set<String> scopes, Set<String> terms, int chunkCount, boolean all)
      throws IOException {
    if (terms.isEmpty() || chunkCount == 0) return List.of();
    var query = new BooleanQuery.Builder();
    query.add(
        new TermInSetQuery("scope", scopes.stream().map(BytesRef::new).toList()),
        BooleanClause.Occur.FILTER);
    for (String term : terms)
      query.add(new TermQuery(new Term("content", term)), BooleanClause.Occur.SHOULD);
    query.setMinimumNumberShouldMatch(all ? terms.size() : Math.max(1, terms.size() / 4));
    try (var dir = FSDirectory.open(directory);
        var reader = DirectoryReader.open(dir)) {
      var searcher = new IndexSearcher(reader);
      searcher.setSimilarity(new BM25Similarity());
      var fields = searcher.storedFields();
      List<String> ids = new ArrayList<>();
      // Bound by the selected chunks, never the whole collection. Reserve coverage in fusion.
      for (var hit : searcher.search(query.build(), chunkCount).scoreDocs) {
        ids.add(fields.document(hit.doc).get("chunk"));
      }
      return ids;
    }
  }
}
