package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.service.QdrantVectorStore;
import com.example.server.service.QdrantVectorStore.BrainHit;
import com.example.server.service.QdrantVectorStore.BrainPoint;
import com.example.server.utils.EmbeddingUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

/** Static Chinese labels; both vector modes operate locally. No model, database or user content. */
class FrameWiseEvaluationTest {
  private static final String VERSION = "fw16";
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Path ROOT = Path.of("target", "framewise-eval-v16");
  @TempDir Path index;

  record Question(
      String id,
      String kind,
      List<String> scope,
      List<String> gold,
      List<String> decoys,
      String question,
      String reference) {}

  record Route(
      String from, String firstPredicate, String bridge, String secondPredicate, String to) {}

  record Mode(String name, String route, boolean rerank) {}

  private static final List<Mode> MODES =
      List.of(
          new Mode("BM25", "TEXT", false),
          new Mode("VECTOR", "VECTOR", false),
          new Mode("RRF", "HYBRID", false),
          new Mode("RRF_LOCAL", "HYBRID", true),
          new Mode("RRF_AUTO_GRAPH", "AUTO", false),
          new Mode("RRF_LOCAL_AUTO_GRAPH", "AUTO", true));

  private final Map<String, Evidence> library = new LinkedHashMap<>();
  private final Map<String, String> labels = new HashMap<>();
  private final Map<String, Route> routes = new LinkedHashMap<>();
  private final List<Question> questions = new ArrayList<>();

  private static List<String[]> read(String name, int columns) throws IOException {
    try (var data =
        Objects.requireNonNull(
            FrameWiseEvaluationTest.class.getResourceAsStream(
                "/evaluation/fw16-" + name + ".tsv"))) {
      return new String(data.readAllBytes(), StandardCharsets.UTF_8)
          .lines()
          .skip(1)
          .filter(s -> !s.isBlank())
          .map(
              row -> {
                String[] fields = row.split("\t", -1);
                assertEquals(columns, fields.length, row);
                assertFalse(Arrays.stream(fields).anyMatch(String::isBlank), row);
                return fields;
              })
          .toList();
    }
  }

  private static List<String> codes(String text) {
    return text.equals("-") ? List.of() : List.of(text.split(","));
  }

  private void load() throws IOException {
    var courseIds = new LinkedHashMap<String, Long>();
    for (var row : read("passages", 4)) {
      String id = row[0];
      assertTrue(id.matches("[A-Z][1-3][1-5]"), id);
      long media = courseIds.computeIfAbsent(id.substring(0, 2), k -> 1L + courseIds.size());
      String prefix = media + ":" + VERSION + ":";
      int n = id.charAt(2) - '1';
      assertTrue(Set.of("ASR", "OCR").contains(row[2]));
      boolean speech = row[2].equals("ASR");
      Evidence e =
          new Evidence(
              prefix + "s" + n,
              media,
              row[1],
              VERSION,
              "s" + n,
              n * 60000L,
              (n + 1) * 60000L,
              row[2],
              row[3],
              speech ? row[3] : "",
              speech ? List.of() : List.of(row[3]),
              prefix + "c0");
      assertNull(library.put(id, e), id);
      assertNull(labels.put(e.id(), id));
    }
    assertEquals(30, courseIds.size());
    assertEquals(150, library.size());
    for (var row : read("routes", 6))
      assertNull(routes.put(row[0], new Route(row[1], row[2], row[3], row[4], row[5])));
    var ids = new HashSet<String>();
    var texts = new HashSet<String>();
    for (var row : read("questions", 7)) {
      Question q =
          new Question(row[0], row[1], codes(row[2]), codes(row[3]), codes(row[4]), row[5], row[6]);
      assertTrue(ids.add(q.id) && texts.add(q.question), q.id);
      assertEquals(q.kind.equals("拒答"), q.gold.isEmpty(), q.id);
      assertTrue(!q.decoys.isEmpty() && Collections.disjoint(q.gold, q.decoys), q.id);
      assertEquals(new HashSet<>(q.gold).size(), q.gold.size(), q.id);
      assertEquals(routes.containsKey(q.id), Set.of("两跳", "缺边").contains(q.kind), q.id);
      if (routes.containsKey(q.id)) {
        assertEquals(q.kind.equals("缺边"), routes.get(q.id).secondPredicate.equals("-"), q.id);
        assertEquals(q.kind.equals("缺边") ? 1 : 2, q.gold.size(), q.id);
      }
      assertTrue(
          q.scope.stream()
              .allMatch(k -> courseIds.keySet().stream().anyMatch(c -> c.startsWith(k))),
          q.id);
      var scope = selected(q);
      var allowed = scope.evidence().stream().map(e -> labels.get(e.id())).toList();
      assertTrue(allowed.containsAll(q.gold) && allowed.containsAll(q.decoys), q.id);
      if (q.kind.equals("比较") || q.kind.equals("两跳"))
        assertEquals(
            2, q.gold.stream().map(id -> library.get(id).mediaId()).distinct().count(), q.id);
      if (q.kind.equals("图文"))
        assertTrue(q.gold.stream().anyMatch(id -> library.get(id).source().equals("OCR")), q.id);
      questions.add(q);
    }
    assertEquals(120, questions.size());
    assertTrue(ids.containsAll(routes.keySet()));
  }

  private Scope selected(Question q) {
    var versions = new LinkedHashMap<Long, String>();
    var rows = new ArrayList<Evidence>();
    library.forEach(
        (label, e) -> {
          if (q.scope.stream().anyMatch(label::startsWith)) {
            versions.put(e.mediaId(), e.version());
            rows.add(e);
          }
        });
    return new Scope(1, 16, versions, rows);
  }

  record Input(String key, String role, String text) {}

  record External(String model, Map<String, List<Double>> vectors) {}

  private static String hash(String role, String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest((role + "\n" + text).getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  // Frozen local projection. The vocabulary and document frequencies never use questions or
  // answers.
  private static final Pattern TOKENS = Pattern.compile("[a-z0-9]+|[\\p{IsHan}]");

  private static Map<String, Integer> terms(String text) {
    var result = new TreeMap<String, Integer>();
    var m = TOKENS.matcher(GraphFacts.norm(text));
    String last = "";
    int end = -1;
    while (m.find()) {
      String token = m.group();
      result.merge(token, 1, Integer::sum);
      if (m.start() == end
          && !last.isEmpty()
          && !token.isEmpty()
          && last.charAt(0) > 127
          && token.charAt(0) > 127) result.merge(last + token, 1, Integer::sum);
      last = token;
      end = m.end();
    }
    return result;
  }

  private static List<Double> unit(List<Double> vector) {
    double norm = Math.sqrt(vector.stream().mapToDouble(v -> v * v).sum());
    if (!(norm > 0) || !Double.isFinite(norm)) throw new IllegalArgumentException("空向量或非法数值");
    return vector.stream().map(v -> v / norm).toList();
  }

  private static Map<String, List<Double>> tfidf(List<Input> inputs) {
    var df = new TreeMap<String, Integer>();
    var documents = inputs.stream().filter(i -> i.role.equals("passage")).toList();
    for (var item : documents)
      for (var term : terms(item.text).keySet()) df.merge(term, 1, Integer::sum);
    var vectors = new HashMap<String, List<Double>>();
    for (var item : inputs) {
      var counts = terms(item.text);
      var vector = new ArrayList<Double>(df.size() + 1);
      df.forEach(
          (token, freq) -> {
            int n = counts.getOrDefault(token, 0);
            double idf = Math.log((documents.size() + 1.0) / (1 + freq)) + 1;
            vector.add(n == 0 ? 0.0 : (1 + Math.log(n)) * idf);
          });
      // A question with no in-vocabulary token is orthogonal to every document.
      vector.add(Collections.disjoint(counts.keySet(), df.keySet()) ? 1.0 : 0.0);
      vectors.put(item.text, unit(vector));
    }
    return vectors;
  }

  private static double cosine(List<Double> a, List<Double> b) {
    double score = 0;
    for (int i = 0; i < a.size(); i++) score += a.get(i) * b.get(i);
    return score;
  }

  private String vectorName = "TF-IDF";
  private double threshold = 0.10;

  private Map<String, List<Double>> prepareVectors(String file) throws IOException {
    var inputs = new LinkedHashMap<String, Input>();
    for (var e : library.values())
      for (var p : SemanticPassages.pieces(e)) {
        String text = p.text();
        inputs.putIfAbsent(text, new Input(hash("passage", text), "passage", text));
      }
    for (var q : questions)
      assertNull(inputs.put(q.question, new Input(hash("query", q.question), "query", q.question)));
    var all = List.copyOf(inputs.values());
    JSON.writerWithDefaultPrettyPrinter().writeValue(ROOT.resolve("inputs.json").toFile(), all);
    if (file.isBlank()) return tfidf(all);
    var source = JSON.readValue(Path.of(file).toFile(), External.class);
    assertNotNull(source.model);
    assertFalse(source.model.isBlank());
    vectorName = source.model;
    threshold = Double.parseDouble(System.getProperty("fw16.threshold", "0.55"));
    assertTrue(threshold >= 0 && threshold <= 1);
    var vectors = new HashMap<String, List<Double>>();
    int size = -1;
    for (var item : all) {
      var v = source.vectors.get(item.key);
      assertNotNull(v, "缺少输入向量 " + item.key);
      if (size < 0) size = v.size();
      assertEquals(size, v.size(), item.key);
      vectors.put(item.text, unit(v));
    }
    return vectors;
  }

  private BrainSearch createEngine(Map<String, List<Double>> embeddings) {
    var adapter = mock(EmbeddingUtils.class);
    when(adapter.embed(anyString()))
        .thenAnswer(call -> Objects.requireNonNull(embeddings.get((String) call.getArgument(0))));
    var points = new ArrayList<BrainPoint>();
    var store = mock(QdrantVectorStore.class);
    when(store.brainEnabled()).thenReturn(true);
    doAnswer(
            call -> {
              points.addAll(call.getArgument(0));
              return null;
            })
        .when(store)
        .upsertBrain(anyList());
    when(store.searchBrain(anySet(), anyList(), anyInt(), anyDouble()))
        .thenAnswer(
            call -> {
              Set<String> keys = call.getArgument(0);
              List<Double> query = call.getArgument(1);
              int perCourse = call.getArgument(2);
              double cutoff = call.getArgument(3);
              var counts = new HashMap<String, Integer>();
              return points.stream()
                  .filter(p -> keys.contains(p.scope()))
                  .map(p -> new BrainHit(p.scope(), p.chunkId(), cosine(p.vector(), query)))
                  .filter(p -> p.score() >= cutoff)
                  .sorted(
                      Comparator.comparingDouble(BrainHit::score)
                          .reversed()
                          .thenComparing(BrainHit::chunkId))
                  .filter(p -> counts.merge(p.scope(), 1, Integer::sum) <= perCourse)
                  .toList();
            });
    var vectorIndex = new BrainVectorIndex(mock(JdbcTemplate.class), store, adapter);
    return new BrainSearch(vectorIndex, index.toString(), 4000, threshold);
  }

  record Citation(String kind, String text, List<String> ids) {}

  record Candidate(String id, String source, Integer textRank, Integer vectorRank, double score) {}

  record Outcome(
      String mode,
      Question item,
      List<String> ranked,
      List<String> cited,
      List<String> claimKinds,
      List<Citation> claims,
      List<Candidate> candidates,
      List<Route> inferredRoutes,
      List<String> warnings,
      boolean queriedGraph,
      double recall5,
      double mrr5,
      double ndcg5,
      boolean decoyFirst,
      boolean refused,
      boolean pathComplete,
      boolean missingEdge,
      boolean success,
      boolean degraded) {}

  private List<String> shortIds(List<String> ids) {
    return ids.stream().map(labels::get).toList();
  }

  private static double gain(int rank) {
    return Math.log(2) / Math.log(rank + 2);
  }

  private Outcome score(Mode mode, Question q, Scope scope, Answer answer, boolean graphUsed) {
    var allowed = scope.evidence().stream().collect(Collectors.toMap(Evidence::id, e -> e));
    for (var e : answer.hits().stream().map(Hit::evidence).toList()) {
      Evidence source = allowed.get(e.id());
      assertNotNull(source, q.id);
      assertEquals(source.mediaId(), e.mediaId());
      assertEquals(source.version(), e.version());
      assertTrue(source.text().contains(e.quote()) && !e.quote().isBlank(), q.id);
    }
    var hitIds = answer.hits().stream().map(h -> h.evidence().id()).toList();
    assertEquals(hitIds.size(), new HashSet<>(hitIds).size(), q.id);
    var claimIds =
        answer.claims().stream().flatMap(c -> c.evidenceIds().stream()).distinct().toList();
    assertTrue(hitIds.containsAll(claimIds), q.id);
    var ranked = shortIds(hitIds);
    var top = ranked.stream().limit(5).toList();
    var kinds = answer.claims().stream().map(Claim::kind).toList();
    int found = 0;
    double dcg = 0, ideal = 0, rr = 0;
    for (int i = 0; i < top.size(); i++) {
      if (!q.gold.contains(top.get(i))) continue;
      if (rr == 0) rr = 1.0 / (i + 1);
      found++;
      dcg += gain(i);
    }
    for (int i = 0; i < Math.min(5, q.gold.size()); i++) ideal += gain(i);
    boolean refused = kinds.contains("REFUSAL") && claimIds.isEmpty() && ranked.isEmpty();
    boolean complete = false;
    var predicted = new ArrayList<Route>();
    Graph graph = answer.graph();
    var names = new HashMap<String, String>();
    var edges = new HashMap<String, Edge>();
    graph.nodes().forEach(n -> names.put(n.id(), n.name()));
    graph.edges().forEach(e -> edges.put(e.id(), e));
    for (var p : graph.paths()) {
      assertTrue(allowed.keySet().containsAll(p.evidenceIds()), q.id);
      if (p.edgeIds().size() != 2) continue;
      Edge first = edges.get(p.edgeIds().getFirst()), second = edges.get(p.edgeIds().getLast());
      Route route =
          new Route(
              names.get(first.from()),
              first.predicate(),
              names.get(first.to()),
              second.predicate(),
              names.get(second.to()));
      predicted.add(route);
      if (route.equals(routes.get(q.id))
          && shortIds(p.evidenceIds()).equals(q.gold)
          && top.containsAll(q.gold)
          && answer.claims().stream()
              .anyMatch(
                  c -> c.kind().equals("INFERENCE") && c.evidenceIds().equals(p.evidenceIds())))
        complete = true;
    }
    Route expected = routes.get(q.id);
    boolean gap =
        q.kind.equals("缺边")
            && graph.paths().isEmpty()
            && !kinds.contains("INFERENCE")
            && top.containsAll(q.gold)
            && graph.edges().stream()
                .anyMatch(
                    edge ->
                        expected.from.equals(names.get(edge.from()))
                            && expected.bridge.equals(names.get(edge.to()))
                            && expected.firstPredicate.equals(edge.predicate())
                            && shortIds(edge.evidenceIds()).containsAll(q.gold))
            && answer.claims().stream()
                .anyMatch(
                    c ->
                        c.kind().equals("GAP")
                            && c.text().contains("第二跳")
                            && c.text().contains(expected.bridge));
    boolean passed =
        switch (q.kind) {
          case "两跳" -> complete;
          case "拒答" -> refused;
          case "缺边" -> gap;
          default -> top.containsAll(q.gold);
        };
    boolean failure =
        answer.warnings().stream()
            .anyMatch(w -> w.contains("检索超时") || w.contains("检索暂不可用") || w.contains("检索已取消"));
    return new Outcome(
        mode.name,
        q,
        ranked,
        shortIds(claimIds),
        kinds,
        answer.claims().stream()
            .map(c -> new Citation(c.kind(), c.text(), shortIds(c.evidenceIds())))
            .toList(),
        answer.hits().stream()
            .map(
                h ->
                    new Candidate(
                        labels.get(h.evidence().id()),
                        h.evidence().source(),
                        h.textRank(),
                        h.vectorRank(),
                        h.score()))
            .toList(),
        predicted,
        answer.warnings(),
        graphUsed,
        q.gold.isEmpty() ? 0 : (double) found / q.gold.size(),
        rr,
        ideal > 0 ? dcg / ideal : 0,
        !top.isEmpty() && q.decoys.contains(top.getFirst()),
        refused,
        complete,
        gap,
        passed,
        failure);
  }

  private static long count(List<Outcome> rows, Predicate<Outcome> predicate) {
    return rows.stream().filter(predicate).count();
  }

  private static List<Outcome> cases(List<Outcome> results, String kind) {
    return results.stream().filter(r -> r.item.kind.equals(kind)).toList();
  }

  private String summarize(Mode mode, List<Outcome> results) {
    var scored = results.stream().filter(r -> !Set.of("拒答", "缺边").contains(r.item.kind)).toList();
    var pairs = cases(results, "比较");
    var chains = cases(results, "两跳");
    var gaps = cases(results, "缺边");
    var negative = cases(results, "拒答");
    return String.format(
        Locale.ROOT,
        "| %s | %.4f | %.4f | %.4f | %d/%d | %d/%d | %d/%d | %d/%d | %d/%d | %d/%d | %d/%d | %d |%n",
        mode.name,
        scored.stream().mapToDouble(Outcome::recall5).average().orElseThrow(),
        scored.stream().mapToDouble(Outcome::mrr5).average().orElseThrow(),
        scored.stream().mapToDouble(Outcome::ndcg5).average().orElseThrow(),
        count(scored, r -> !r.ranked.isEmpty() && r.item.gold.contains(r.ranked.getFirst())),
        scored.size(),
        count(scored, Outcome::decoyFirst),
        scored.size(),
        count(scored, r -> r.cited.containsAll(r.item.gold)),
        scored.size(),
        count(pairs, Outcome::success),
        pairs.size(),
        count(chains, Outcome::pathComplete),
        chains.size(),
        count(gaps, Outcome::missingEdge),
        gaps.size(),
        count(negative, Outcome::refused),
        negative.size(),
        count(results, Outcome::degraded));
  }

  @Test
  void benchmark() throws IOException {
    load();
    String vectors = System.getProperty("fw16.vectors", "");
    Path out = ROOT.resolve(vectors.isBlank() ? "offline" : "precomputed");
    Files.createDirectories(out);
    var engine = createEngine(prepareVectors(vectors));
    var report =
        new StringBuilder("# FrameWise v1.8 · v1.6 固定中文题集\n\n")
            .append("向量输入为 ")
            .append(vectorName)
            .append("，阈值为 ")
            .append(threshold)
            .append("。本地精确余弦，未连接 Qdrant 或模型服务。\n\n")
            .append(
                "| 路线 | Recall@5 | MRR@5 | nDCG@5 | 首位命中 | 首位干扰 | 引文齐全 | 比较齐全 | 两跳正确 | 缺边识别 | 正确拒答 | 检索降级数 |\n")
            .append(
                "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
    var all = new ArrayList<Outcome>();
    try (var rows = Files.newBufferedWriter(out.resolve("results.jsonl"))) {
      var courses =
          library.values().stream()
              .collect(
                  Collectors.groupingBy(
                      Evidence::mediaId, LinkedHashMap::new, Collectors.toList()));
      courses
          .values()
          .forEach(
              segments -> {
                engine.indexText(segments);
                engine.indexVectors(segments);
              });
      for (var mode : MODES) {
        var scores = new ArrayList<Outcome>();
        for (var q : questions) {
          var scope = selected(q);
          boolean graphUsed = mode.route.equals("AUTO") && BrainGraph.relationQuery(q.question);
          var graph = graphUsed ? BrainGraph.preview(scope, q.question) : Graph.empty();
          var answer = engine.search(scope, q.question, mode.route, mode.rerank, graph);
          Outcome row = score(mode, q, scope, answer, graphUsed);
          scores.add(row);
          rows.write(JSON.writeValueAsString(row));
          rows.newLine();
        }
        all.addAll(scores);
        report.append(summarize(mode, scores));
      }
    } finally {
      engine.close();
    }
    report.append("\n## 各题型达到预期的题数\n\n| 题型 | 题数 |");
    MODES.forEach(m -> report.append(" ").append(m.name).append(" |"));
    report.append("\n| --- | ---: |").append(" ---: |".repeat(MODES.size())).append("\n");
    for (String kind : questions.stream().map(Question::kind).distinct().toList()) {
      var items = cases(all, kind);
      report
          .append("| ")
          .append(kind)
          .append(" | ")
          .append(items.size() / MODES.size())
          .append(" |");
      for (var mode : MODES)
        report
            .append(" ")
            .append(count(items, r -> r.mode.equals(mode.name) && r.success))
            .append(" |");
      report.append("\n");
    }
    Files.writeString(out.resolve("summary.md"), report);
    assertEquals(questions.size() * MODES.size(), all.size());
    assertEquals(0, count(all, Outcome::degraded), "检索超时或异常。检查逐题警告后重跑，避免把基础设施故障当作消融结果。");
    String baseline = System.getProperty("fw.baseline", "");
    if (!baseline.isBlank()) compareBaseline(Path.of(baseline), all, out);
  }

  // Compare after retrieval and scoring. Labels and previous answers never enter the index.
  private void compareBaseline(Path path, List<Outcome> rows, Path out) throws IOException {
    var previous = new HashMap<String, Outcome>();
    for (String raw : Files.readAllLines(path)) {
      var old = JSON.readValue(raw, Outcome.class);
      assertNull(previous.put(old.mode + "/" + old.item.id, old), "基线有重复记录");
    }
    var improved = new ArrayList<String>();
    var regressions = new ArrayList<String>();
    for (var now : rows) {
      String key = now.mode + "/" + now.item.id;
      var old = previous.remove(key);
      assertNotNull(old, key);
      assertEquals(old.item, now.item, key + " 题目或标注已变化");
      assertFalse(old.degraded, key + " 基线存在服务降级");
      if ((old.success && !now.success)
          || (!"拒答".equals(now.item.kind) && !old.refused && now.refused)) regressions.add(key);
      if ("拒答".equals(now.item.kind) && !old.refused && now.refused) improved.add(key);
    }
    assertTrue(previous.isEmpty(), "基线存在未评测的问题");
    JSON.writerWithDefaultPrettyPrinter()
        .writeValue(
            out.resolve("comparison.json").toFile(),
            Map.of(
                "checked",
                rows.size(),
                "newCorrectRefusals",
                improved,
                "regressions",
                regressions));
    assertTrue(regressions.isEmpty(), () -> "原本通过的用例失败或新增误拒答 " + regressions);
  }
}
