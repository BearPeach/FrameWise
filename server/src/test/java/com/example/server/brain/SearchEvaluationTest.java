package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.service.QdrantVectorStore;
import com.example.server.service.QdrantVectorStore.BrainHit;
import com.example.server.utils.EmbeddingUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

/** Fixed synthetic courses. The vector adapter uses a tiny dictionary and exact cosine offline. */
class SearchEvaluationTest {
  @TempDir java.nio.file.Path index;

  private record Topic(String start, String synonym, String middle, String end) {}

  private static final List<Topic> TOPICS =
      List.of(
          new Topic("Semaphore", "信号量", "AQS", "CAS"),
          new Topic("SecureChannel", "安全通道", "TLS", "AES"),
          new Topic("ApiClient", "接口客户端", "HTTP", "TCP"),
          new Topic("BytecodeRunner", "字节码执行器", "JVM", "Bytecode"),
          new Topic("ReportService", "报表服务", "SQL", "Join"),
          new Topic("ChatService", "聊天服务", "RAG", "Retriever"),
          new Topic("Renderer", "渲染器", "GPU", "Shader"),
          new Topic("Analyzer", "分析器", "NLP", "Tokenizer"),
          new Topic("ChatBot", "聊天机器人", "LLM", "Transformer"),
          new Topic("Resolver", "解析器", "DNS", "UDP"));

  private record Trial(String kind, Scope scope, String query, List<String> expected) {}

  private record Mode(String name, String route, boolean rerank) {}

  private static final List<Mode> MODES =
      List.of(
          new Mode("BM25", "TEXT", false),
          new Mode("模拟向量", "VECTOR", false),
          new Mode("RRF", "HYBRID", false),
          new Mode("RRF + 重排", "HYBRID", true),
          new Mode("RRF + 重排 + 按需查图", "AUTO", true));

  private final List<Evidence> courseA = new ArrayList<>();
  private final List<Evidence> courseB = new ArrayList<>();
  private final List<Evidence> courseC = new ArrayList<>();
  private final Map<String, List<String>> dictionary = new LinkedHashMap<>();

  private Scope selected(long... ids) {
    var versions = new LinkedHashMap<Long, String>();
    List<Evidence> all = new ArrayList<>();
    for (long id : ids) {
      versions.put(id, "eval");
      all.addAll(id == 1 ? courseA : id == 2 ? courseB : courseC);
    }
    return new Scope(7, 1, versions, List.copyOf(all));
  }

  private List<Trial> fixtures() {
    for (int i = 0; i < TOPICS.size(); i++) {
      var t = TOPICS.get(i);
      String first = t.start + " 基于 " + t.middle;
      courseA.add(
          i % 3 == 1
              ? BrainSearchTest.segment(1, "eval", i * 5, "展示架构图", first)
              : BrainSearchTest.segment(1, "eval", i * 5, first));
      courseB.add(BrainSearchTest.segment(2, "eval", i * 5, t.middle + " 使用 " + t.end));
      courseC.add(BrainSearchTest.segment(3, "eval", i * 5, "本节介绍 " + t.middle + " 和 " + t.end));
      dictionary.put(t.start, List.of(t.start, t.synonym));
      dictionary.put(t.middle, List.of(t.middle));
      dictionary.put(t.end, List.of(t.end));
    }
    var all = selected(1, 2, 3);
    var ab = selected(1, 2);
    var ac = selected(1, 3);
    List<Trial> trials = new ArrayList<>();
    String[] absent = {"Photosynthesis", "BayesianPrior", "地质年代", "宏观经济", "海洋环流"};
    for (int i = 0; i < TOPICS.size(); i++) {
      var t = TOPICS.get(i);
      String a = courseA.get(i).id(), b = courseB.get(i).id();
      trials.add(new Trial("术语", all, i % 2 == 0 ? t.start : t.synonym, List.of(a)));
      trials.add(new Trial("比较", ab, "请比较两门课程中的 " + t.middle, List.of(a, b)));
      String relation = t.start + " 和 " + t.end + " 有什么联系？";
      trials.add(new Trial("两跳", all, relation, List.of(a, b)));
      trials.add(
          i < 5
              ? new Trial("缺边", ac, relation, List.of(a))
              : new Trial("无答案", all, absent[i - 5], List.of()));
    }
    return trials;
  }

  private List<Double> embed(String input) {
    var bits =
        dictionary.values().stream()
            .map(names -> names.stream().anyMatch(input::contains) ? 1.0 : 0.0)
            .toList();
    double norm = Math.sqrt(bits.stream().mapToDouble(d -> d).sum());
    return bits.stream().map(d -> d / Math.max(norm, 1)).toList();
  }

  private BrainSearch offlineEngine() {
    var vectors = mock(QdrantVectorStore.class);
    var encoder = mock(EmbeddingUtils.class);
    when(vectors.brainEnabled()).thenReturn(true);
    when(encoder.embed(anyString())).thenAnswer(call -> embed(call.getArgument(0)));
    var corpus = new LinkedHashMap<Evidence, List<Double>>();
    for (var e : selected(1, 2, 3).evidence()) corpus.put(e, embed(e.text()));
    when(vectors.searchBrain(anySet(), anyList(), anyInt(), anyDouble()))
        .thenAnswer(
            call -> {
              Set<String> keys = call.getArgument(0);
              List<Double> query = call.getArgument(1);
              double threshold = call.getArgument(3);
              List<BrainHit> hits = new ArrayList<>();
              corpus.forEach(
                  (e, v) -> {
                    if (!keys.contains(BrainSearch.key(e))) return;
                    double cosine = 0;
                    for (int i = 0; i < query.size(); i++) cosine += query.get(i) * v.get(i);
                    if (cosine >= threshold)
                      hits.add(new BrainHit(BrainSearch.key(e), e.chunkId(), cosine));
                  });
              hits.sort(Comparator.comparingDouble(BrainHit::score).reversed());
              return hits;
            });
    var engine =
        new BrainSearch(
            new BrainVectorIndex(mock(JdbcTemplate.class), vectors, encoder),
            index.toString(),
            4000,
            0.55);
    engine.indexText(courseA);
    engine.indexText(courseB);
    engine.indexText(courseC);
    return engine;
  }

  private static final class Metrics {
    double recall;
    double reciprocal;
    int paths;
    int ambiguous;
    int refused;
    int gaps;
    int comparisons;
    List<Long> latency = new ArrayList<>();

    void measure(Trial trial, Answer result) {
      var hits = result.hits().stream().map(h -> h.evidence().id()).toList();
      for (var hit : result.hits())
        assertTrue(trial.scope.versions().containsKey(hit.evidence().mediaId()));
      for (var claim : result.claims()) assertTrue(hits.containsAll(claim.evidenceIds()));
      if (trial.kind.equals("无答案")) {
        if (hits.isEmpty() && result.claims().stream().anyMatch(c -> c.kind().equals("REFUSAL")))
          refused++;
        return;
      }
      if (trial.kind.equals("缺边")) {
        if (result.graph().paths().isEmpty()
            && result.claims().stream().noneMatch(c -> c.kind().equals("INFERENCE"))
            && result.claims().stream()
                .anyMatch(c -> c.kind().equals("GAP") && c.text().contains("第二跳"))
            && hits.containsAll(trial.expected)) gaps++;
        return;
      }
      var top = hits.stream().limit(5).toList();
      recall +=
          (double) trial.expected.stream().filter(top::contains).count() / trial.expected.size();
      for (int i = 0; i < hits.size(); i++)
        if (trial.expected.contains(hits.get(i))) {
          reciprocal += 1.0 / (i + 1);
          break;
        }
      if (trial.kind.equals("比较") && top.containsAll(trial.expected)) comparisons++;
      if (trial.kind.equals("两跳")
          && trial.query.contains("AES")
          && result.graph().paths().isEmpty()
          && result.warnings().stream().anyMatch(w -> w.contains("多种含义"))) ambiguous++;
      if (trial.kind.equals("两跳")
          && result.graph().paths().stream()
              .anyMatch(p -> p.edgeIds().size() == 2 && p.evidenceIds().equals(trial.expected))
          && result.claims().stream()
              .anyMatch(c -> c.kind().equals("INFERENCE") && c.evidenceIds().equals(trial.expected))
          && top.containsAll(trial.expected)) paths++;
    }

    String row(String name) {
      latency.sort(Long::compareTo);
      return String.format(
          Locale.ROOT,
          "| %s | %.3f | %.3f | %d/10 | %d/10 | %d/5 | %d/5 | %.2f |%n",
          name,
          recall / 30,
          reciprocal / 30,
          comparisons,
          paths,
          refused,
          gaps,
          latency.get(37) / 1_000_000.0);
    }
  }

  @Test
  void fortyFixedQuestions() throws IOException {
    var trials = fixtures();
    assertEquals(40, trials.size());
    var engine = offlineEngine();
    var report =
        new StringBuilder(
            """
        # FrameWise 固定合成题集离线回归

        共 40 题。每种模式运行同一组问题，真实执行 Lucene BM25、排名融合、可选词项覆盖重排和本地规则图谱。
        向量模型和 Qdrant 由测试替身模拟，使用固定词典、同义词映射和余弦相似度。分数仅供回归检查。
        外部模型调用 0 次，真实单问费用、在线延迟、视频识别质量与线上召回效果均未测量。

        | 模式 | Recall@5 | MRR | 比较覆盖 | 完整路径 | 无依据拒答 | 识别缺边 | P95 毫秒 |
        | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
        """);
    Metrics auto = null;
    try {
      for (var mode : MODES) {
        var metrics = new Metrics();
        for (var trial : trials) {
          long start = System.nanoTime();
          var graph =
              mode.route.equals("AUTO") && BrainGraph.relationQuery(trial.query)
                  ? BrainGraph.preview(trial.scope, trial.query)
                  : Graph.empty();
          var answer = engine.search(trial.scope, trial.query, mode.route, mode.rerank, graph);
          metrics.latency.add(System.nanoTime() - start);
          metrics.measure(trial, answer);
        }
        report.append(metrics.row(mode.name));
        if (mode.route.equals("AUTO")) auto = metrics;
      }
    } finally {
      engine.close();
    }
    report.append(
        """

        Recall@5 对 30 道有答案题分别计算前五条命中的标注片段占比，再取平均。MRR 取首个标注片段排名的倒数均值，未命中计零。
        比较覆盖要求前五条包含两门课的依据。完整路径要求有序双边、两段依据及综合推断，缺边题要求保留第一跳、指出第二跳缺失并避免推断。
        第 7 题的 AES 在两门课中均未展开，规则图谱可能因缩写歧义放弃推断。此情况在完整路径召回中仍计作未命中。
        仅按需查图模式产生图谱路径。P95 按 40 个本地耗时的第 38 个顺序统计量计算，包含适用的本地图谱抽取和遍历。
        每路每课至多 12 块，余弦阈值 0.55，RRF 平滑常数 60。课程 1 提供第一跳，课程 2 提供第二跳，课程 3 仅同时提及术语。

        | 序号 | 类型 | 范围 | 问题 | 预期片段 ID（缺边题仅列第一跳） |
        | ---: | --- | --- | --- | --- |
        """);
    int n = 0;
    for (var t : trials)
      report
          .append("| ")
          .append(++n)
          .append(" | ")
          .append(t.kind)
          .append(" | ")
          .append(t.scope.versions().keySet())
          .append(" | ")
          .append(t.query)
          .append(" | ")
          .append(t.expected.isEmpty() ? "无" : String.join(" → ", t.expected))
          .append(" |\n");
    var target = java.nio.file.Path.of("target", "videobrain-eval.md");
    Files.createDirectories(target.getParent());
    Files.writeString(target, report);
    assertNotNull(auto);
    assertEquals(10, auto.paths + auto.ambiguous);
    assertEquals(10, auto.comparisons);
    assertEquals(5, auto.refused);
    assertEquals(5, auto.gaps);
  }
}
