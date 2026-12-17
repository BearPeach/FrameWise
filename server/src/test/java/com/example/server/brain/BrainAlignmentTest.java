package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static com.example.server.brain.BrainSearchTest.segment;
import static com.example.server.brain.GraphFacts.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

class BrainAlignmentTest {
  private static Term term(String name, String... aliases) {
    return new Term(norm(name), name, "课程术语", List.of(aliases));
  }

  private static Fact uses(Evidence e, Term from, Term to) {
    return new Fact(e.id(), "ASR", e.transcript(), from, "使用", to);
  }

  @Test
  void explicitExpansionsRequireContextAndTiesStayLocal() {
    var first = term("Adaptive Buffer Control", "ABC");
    var second = term("Active Bus Controller", "ABC");
    var bare = new Term("abc@3", "ABC", "未释义缩写", List.of());
    var a = uses(segment(1, "v", 0, "ABC 使用 Queue"), first, term("Queue"));
    var b = uses(segment(2, "v", 0, "ABC 使用 Bus"), second, term("Bus"));
    var c = uses(segment(3, "v", 0, "ABC 使用 Queue"), bare, term("Queue"));
    var d = uses(segment(3, "v", 1, "ABC 使用 Bus"), bare, term("Bus"));
    var never = uses(segment(3, "v", 2, "ABC 使用 Buffer"), bare, term("Buffer"));
    assertEquals(first.key(), new EntityAlignment(List.of(a, b, c)).align(c).subject().key());
    assertEquals(bare, new EntityAlignment(List.of(a, b, c, d)).align(c).subject());
    assertEquals(bare, new EntityAlignment(List.of(a, never)).align(never).subject());
    assertNotEquals(EntityAlignment.spelling("C++"), EntityAlignment.spelling("C#"));
    var scope =
        new Scope(
            1,
            7,
            Map.of(1L, "v", 2L, "v"),
            List.of(segment(1, "v", 0, a.quote()), segment(2, "v", 0, b.quote())));
    assertTrue(
        GraphPaths.resolve(scope, "ABC", List.of(a, b), List.of()).warnings().stream()
            .anyMatch(w -> w.contains("多种含义")));
    assertEquals(
        1, GraphPaths.resolve(scope, "ABC 和 Queue 的关系", List.of(a, b), List.of()).paths().size());
  }

  @Test
  void aPartialBigramOrSplitModalitiesCannotProveAShortKeyword(@TempDir java.nio.file.Path dir) {
    var search = new BrainSearch(mock(BrainVectorIndex.class), dir.toString(), 4000, 0);
    var a = segment(1, "v", 1, "线程会等待", "程池");
    var b = segment(1, "v", 2, "阻塞队列");
    var c = segment(1, "v", 8, "线程会等待");
    var scope = new Scope(1, 1, Map.of(1L, "v"), List.of(a, b, c));
    try {
      search.indexText(List.of(a, b, c));
      assertTrue(search.search(scope, "线程池", "TEXT", false, Graph.empty()).hits().isEmpty());
      assertEquals(
          b.id(),
          search
              .search(scope, "阻塞队列", "TEXT", false, Graph.empty())
              .hits()
              .getFirst()
              .evidence()
              .id());
      assertFalse(SearchTextIndex.shortKeyword("什么是阻塞队列"));
    } finally {
      search.close();
    }
  }

  @Test
  void lazyReadsAreBatchedVersionedAndReusable(@TempDir java.nio.file.Path dir) {
    var calls = new ArrayList<List<EvidenceWindow.Key>>();
    var versions = Map.of(1L, "v", 2L, "next");
    var one = segment(1, "v", 5, "Semaphore 使用 Lock");
    var two = segment(2, "next", 10, "Semaphore 工作原理");
    var window =
        new EvidenceWindow(
            versions,
            keys -> {
              calls.add(keys);
              if (keys.getFirst().kind() == 's')
                return List.of(segment(1, "v", 4, "previous"), segment(1, "v", 6, "next"));
              return List.of(one, two, segment(2, "v", 10, "stale"));
            });
    var search = new BrainSearch(mock(BrainVectorIndex.class), dir.toString(), 4000, 0);
    try {
      search.indexText(List.of(one, segment(1, "v", 40, "无关内容")));
      search.indexText(List.of(two));
      var scope = new Scope(1, 1, versions, window);
      var lookup = search.lookup(scope, "Semaphore", false);
      assertEquals(Set.of(1L, 2L), lookup.probe(true));
      assertTrue(calls.isEmpty());
      assertEquals(2, lookup.answer("TEXT", false, Graph.empty()).hits().size());
      assertEquals(1, calls.size());
      assertEquals(
          Set.of(new EvidenceWindow.Key(1, "v", 'c', 1), new EvidenceWindow.Key(2, "next", 'c', 2)),
          Set.copyOf(calls.getFirst()));
      window.load(List.of("2:v:c2", "3:v:c0", "1:v:c1", "1:v:c-1", "1:v:c90000000000"), 'c');
      assertEquals(1, calls.size());
      assertEquals(List.of(one, two), scope.evidence());
      assertEquals(2, window.around(one).size());
      assertEquals(2, calls.size());
      assertEquals(2, calls.getLast().size());
      assertTrue(search.search(scope, "Geothermal", "TEXT", false, Graph.empty()).hits().isEmpty());
      assertEquals(2, calls.size());
    } finally {
      search.close();
    }
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "FW_NEO_IT_PASSWORD", matches = ".+")
  void cypherUsesOnlySelectedGenerationsAndJoinsAlignedBridges() {
    long kb = -1 - Math.abs(UUID.randomUUID().getMostSignificantBits() >>> 1);
    var neo =
        new GraphNeo(
            new ObjectMapper(),
            true,
            "http://127.0.0.1:7474",
            "neo4j",
            "neo4j",
            System.getenv("FW_NEO_IT_PASSWORD"));
    var a = segment(1, "v", 0, "Gateway 使用 MessageBroker");
    var b = segment(2, "v", 0, "Message Broker 使用 Queue");
    var c = segment(2, "old", 0, "Gateway 使用 Queue");
    var left = uses(a, term("Gateway"), term("MessageBroker"));
    var right = uses(b, term("Message Broker"), term("Queue"));
    var stale = uses(c, term("Gateway"), term("Queue"));
    var first = new GraphNeo.Source(kb, 1, "v", "current");
    var second = new GraphNeo.Source(kb, 2, "v", "current");
    var removed = new GraphNeo.Source(kb, 2, "old", "removed");
    var selected = Map.of(first, List.of(left), second, List.of(right));
    try {
      neo.replace(first, List.of(left));
      neo.replace(second, List.of(right));
      neo.replace(removed, List.of(stale));
      var warnings = new ArrayList<String>();
      var align = new EntityAlignment(List.of(left, right));
      assertEquals(
          List.of(List.of(left, right)),
          neo.paths(selected, align, "gateway", "queue", false, warnings),
          warnings.toString());
      assertTrue(neo.paths(selected, align, "queue", "gateway", false, warnings).isEmpty());
      assertEquals(
          List.of(List.of(left, right)),
          neo.paths(selected, align, "queue", "gateway", true, warnings));
      assertEquals(
          List.of(List.of(left)),
          neo.paths(selected, align, "gateway", "message broker", false, warnings));
      assertTrue(warnings.isEmpty());
      var scope = new Scope(1, kb, Map.of(1L, "v", 2L, "v"), List.of(a, b));
      var g = GraphPaths.explore(scope, "Gateway 和 Queue 的关系", selected, neo, warnings);
      assertEquals(1, g.paths().size(), g.toString());
      assertEquals(List.of(a.id(), b.id()), g.paths().getFirst().evidenceIds());
      assertTrue(g.warnings().isEmpty(), g.warnings().toString());
    } finally {
      neo.remove(first);
      neo.remove(second);
      neo.remove(removed);
    }
  }
}
