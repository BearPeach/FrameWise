package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

class BrainGraphTest {
  private static final String Q = "课程中讲的 Semaphore 和 CAS 有什么联系？";
  private static final Evidence A = sample(1, "Semaphore 的内部同步器基于 AQS。");
  private static final Evidence B = sample(2, "AQS 使用 CAS 更新同步状态。");
  private static final Evidence C = sample(3, "本讲介绍 AQS 和 CAS。");

  private static Evidence sample(long id, String text, String... ocr) {
    return new Evidence(
        "e" + id, id, "课" + id, "v1", "s0", 10000, 20000, "ASR", text, text, List.of(ocr), "c0");
  }

  private static Scope scope(Evidence... evidence) {
    Map<Long, String> versions = new LinkedHashMap<>();
    for (var e : evidence) versions.put(e.mediaId(), e.version());
    return new Scope(4, 7, versions, List.of(evidence));
  }

  private static Graph query(String q, Evidence... evidence) {
    return BrainGraph.preview(scope(evidence), q);
  }

  @Test
  void pathUsesEvidenceOrderNotMediaOrder() {
    var graph = query(Q, B, A, C);
    assertEquals(2, graph.edges().size());
    assertEquals(1, graph.paths().size());
    assertEquals(List.of("e1", "e2"), graph.paths().getFirst().evidenceIds());
    assertEquals("的内部同步器基于", graph.edges().getFirst().predicate());
    assertEquals("使用", graph.edges().getLast().predicate());
    assertEquals(graph.edges().getFirst().to(), graph.edges().getLast().from());
    assertTrue(graph.edges().stream().noneMatch(e -> e.evidenceIds().contains("e3")));
    assertEquals(graph, query(Q, B, A, C));
  }

  @Test
  void excludeStaleOrUnselectedEvenWhenEvidenceIsPresent() {
    for (var selection :
        List.of(Map.of(1L, "v1", 3L, "v1"), Map.of(1L, "v1", 2L, "v2", 3L, "v1"))) {
      var graph = BrainGraph.preview(new Scope(4, 7, selection, List.of(A, B, C)), Q);
      assertTrue(graph.paths().isEmpty());
      assertEquals(1, graph.edges().size());
      assertTrue(
          graph.warnings().stream()
              .anyMatch(s -> s.contains("第二跳") && s.contains("AQS") && s.contains("CAS")));
      assertFalse(graph.evidence().contains(B));
      assertTrue(graph.evidence().stream().noneMatch(e -> e.mediaId() == 2));
    }
    assertTrue(query(Q, A).paths().isEmpty());
    assertTrue(query(Q, B).paths().isEmpty());
    assertTrue(query("How does Semaphore use CAS?", A).paths().isEmpty());
    assertTrue(query("Semaphore 依赖 CAS 吗？", A).paths().isEmpty());
  }

  @Test
  void cooccurrenceNegationConditionAndQuestionHaveNoEdges() {
    for (String text :
        List.of(
            C.transcript(),
            "上节课讲了 CAS，今天开始学习 AQS。",
            "AQS 不使用 CAS。",
            "AQS 并未使用 CAS。",
            "如果需要，AQS 使用 CAS。",
            "在特定条件下，AQS 使用 CAS。",
            "AQS 使用 CAS 吗？",
            "AQS does not use CAS.",
            "If necessary, AQS uses CAS.",
            "Does AQS use CAS?")) {
      var graph = query("", sample(3, text));
      assertTrue(graph.edges().isEmpty(), text);
      assertTrue(graph.nodes().size() >= 2, text);
    }
  }

  @Test
  void aliasesAndOcrKeepDirectQuotes() {
    var b = sample(2, "今天讲排序", "AbstractQueuedSynchronizer uses Compare-and-Swap to update state.");
    var graph = query("信号量和比较并交换有什么联系？", A, b);
    assertEquals(2, graph.paths().getFirst().edgeIds().size());
    var source = graph.evidence().stream().filter(e -> e.mediaId() == 2).findFirst().orElseThrow();
    assertEquals("OCR", source.source());
    assertTrue(b.ocrTexts().getFirst().contains(source.quote()));
    assertEquals(1, query("抽象队列同步器", B, C).edges().size());
    assertEquals(1, query("AQS", sample(2, "AQS 提供以 CAS 方式更新同步状态的操作。")).edges().size());
  }

  @Test
  void conflictingExpansionDoesNotBridgeCourses() {
    var alternate = sample(4, "中央认证服务（CAS）使用 HTTPS。");
    var graph = query("CAS", B, alternate);
    assertTrue(graph.warnings().stream().anyMatch(s -> s.contains("多种含义")));
    assertTrue(graph.paths().isEmpty());
    assertTrue(query("AQS 和 HTTPS 有什么关系？", B, alternate).paths().isEmpty());
    assertEquals(1, query("中央认证服务", B, alternate).paths().size());
  }

  @Test
  void independentSupportAndGenericRelations() {
    var other = sample(9, "AQS 使用 CAS。");
    assertEquals(2, query("", B, other).edges().getFirst().evidenceIds().size());
    assertEquals(List.of("e9"), query("", other).edges().getFirst().evidenceIds());
    assertEquals(
        2,
        query(
                "Alpha 和 Gamma 的关系",
                sample(4, "Alpha depends on Beta."),
                sample(5, "Beta calls Gamma."))
            .paths()
            .getFirst()
            .edgeIds()
            .size());
    assertEquals(
        2,
        query("深度学习和注意力机制的关系", sample(4, "深度学习依赖神经网络。"), sample(5, "神经网络使用注意力机制。"))
            .paths()
            .getFirst()
            .edgeIds()
            .size());
    assertTrue(query("CAS 使用 AQS", B).paths().isEmpty());
    assertFalse(BrainGraph.relationQuery("老师在哪讲过 AQS？"));
    assertTrue(BrainGraph.relationQuery(Q));
  }

  @Test
  void staleJobAndEmptyScopeSkipProcessing() {
    var db = mock(JdbcTemplate.class);
    var tx = mock(TransactionTemplate.class);
    var neo = mock(GraphNeo.class);
    var model = mock(GraphModel.class);
    var service = new BrainGraph(db, tx, new ObjectMapper(), model, neo);
    service.index(7, 1, "v1", "expired", List.of(A));
    assertTrue(service.explore(scope(), Q).evidence().isEmpty());
    verifyNoInteractions(tx, neo, model);
  }

  @Test
  void evidenceRoundtripAndMissingQuote() throws Exception {
    var json = new ObjectMapper();
    var facts = GraphFacts.extract(1, List.of(A), Map.of());
    var fact = json.readValue(json.writeValueAsString(facts.getFirst()), GraphFacts.Fact.class);
    assertEquals(facts.getFirst(), fact);
    assertTrue(
        GraphPaths.resolve(scope(sample(1, "其他内容")), Q, List.of(fact), List.of())
            .edges()
            .isEmpty());
    var reversed =
        new GraphFacts.Fact(
            A.id(), fact.source(), fact.quote(), fact.object(), fact.predicate(), fact.subject());
    assertTrue(GraphPaths.resolve(scope(A), Q, List.of(reversed), List.of()).edges().isEmpty());
  }

  @Test
  void oneSegmentCanProveTwoStepsAcrossModalities() {
    var graph = query(Q, sample(1, A.transcript(), B.transcript()));
    assertEquals(List.of("e1", "e1"), graph.paths().getFirst().evidenceIds());
    var excerpt = graph.evidence().getFirst();
    assertEquals("ASR+OCR", excerpt.source());
    assertEquals(excerpt.text(), excerpt.quote());
  }

  @Test
  void noisyNarrationAndBilingualSlidesGiveOnlyOneSupportedRoute() {
    var a =
        sample(
            1,
            "第一讲信号量sim four的内部同步器基于AQS同步器负责管理共享许可。",
            "JAVA /| CONCURRENCY LESSON 01\nSemaphore is based on AQS.\nSemaphore 的内部同步器基于 AQS。");
    var b =
        sample(
            2,
            "第二讲同步状态AQS使用CAS更新同步状态比较并交换是一种原子操作。",
            "JAVA / CONCURRENCY LESSON 02\nAQS uses CAS.\nAQS 使用 CAS 更新同步状态。");
    var c =
        sample(
            3,
            "第三讲术语索引本讲仅介绍AQS和CAS2个术语。",
            "JAVA /| CONCURRENCY LESSON 03\nAQS and CAS\n本讲仅介绍 AQS 和 CAS 两个术语。");
    var graph = query(Q, a, b, c);
    assertEquals(1, graph.paths().size());
    assertEquals(List.of("e1", "e2"), graph.paths().getFirst().evidenceIds());
    assertEquals(List.of("的内部同步器基于", "使用"), graph.edges().stream().map(Edge::predicate).toList());
    var overview = query("", a, b, c);
    assertEquals(
        List.of("AQS", "CAS", "Semaphore"),
        overview.nodes().stream().map(Node::name).sorted().toList());
    assertEquals(2, overview.edges().size());
    for (var citation : graph.evidence())
      if (citation.mediaId() != 3) {
        assertEquals("OCR", citation.source());
        assertTrue(citation.ocrTexts().getFirst().contains(citation.quote()));
        assertFalse(citation.quote().contains("LESSON"));
      }
    assertTrue(query(Q, a, c).paths().isEmpty());
    assertTrue(query(Q, a, c).warnings().stream().anyMatch(w -> w.contains("第二跳")));
    assertTrue(query("", sample(1, a.transcript()), sample(2, b.transcript())).edges().isEmpty());
  }

  @Test
  void retainQualifiedEvidenceWithoutMergingIndependentPredicates() {
    var plain = sample(1, "Renderer is based on Engine.");
    var qualified = sample(2, "Renderer 的底层模块基于 Engine。");
    var another = sample(3, "Renderer calls Engine.");
    var graph = query("Renderer 和 Engine 的关系", plain, qualified);
    assertEquals(1, graph.paths().size());
    assertEquals(List.of("e2"), graph.paths().getFirst().evidenceIds());
    assertEquals("的底层模块基于", graph.edges().getFirst().predicate());
    assertEquals(2, query("", plain, qualified, another).edges().size());
    assertEquals(List.of("e1"), query("", plain).edges().getFirst().evidenceIds());
    assertEquals(
        "SHA256", query("SHA256", sample(4, "Hasher uses SHA256.")).nodes().getFirst().name());
    var noise = query("", sample(5, "第四节后端接口介绍HTTP和TCP2种协议。"));
    assertEquals(List.of("HTTP", "TCP"), noise.nodes().stream().map(Node::name).sorted().toList());
  }

  @Test
  void neoUnavailableAndReplayStayGrounded() {
    var source = new GraphNeo.Source(7, 1, "v1", "generation");
    var other = new GraphNeo.Source(7, 1, "v1", "another");
    var facts = GraphFacts.extract(1, List.of(A), Map.of());
    assertNotEquals(source.proof(facts.getFirst()), other.proof(facts.getFirst()));
    var warnings = new ArrayList<String>();
    // Invalid URI fails locally, without opening a connection.
    var neo = new GraphNeo(new ObjectMapper(), true, "invalid endpoint", "neo4j", "test", "");
    assertTrue(
        neo.paths(
                Map.of(source, facts),
                new EntityAlignment(facts),
                "semaphore",
                "aqs",
                false,
                warnings)
            .isEmpty());
    assertTrue(warnings.stream().anyMatch(w -> w.contains("MySQL")));
    var db = mock(JdbcTemplate.class);
    when(db.queryForList(anyString(), eq(Long.class), any(Object[].class))).thenReturn(List.of(1L));
    when(db.queryForList(anyString(), eq(Boolean.class), any(Object[].class)))
        .thenReturn(List.of(true));
    var tx = mock(TransactionTemplate.class);
    var model = mock(GraphModel.class);
    new BrainGraph(db, tx, new ObjectMapper(), model, neo)
        .index(7, 1, "v1", "generation", List.of(A));
    verifyNoInteractions(tx, model);
  }
}
