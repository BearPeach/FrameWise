package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static com.example.server.brain.BrainSearchTest.segment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BrainSemanticTest {
  @TempDir java.nio.file.Path dir;

  @Test
  void boundariesPreserveLiteralTextAndTiming() {
    var text = "数据库联合索引遵守最左前缀。接下来介绍消息幂等与订单去重。" + "🌿".repeat(270);
    var source = segment(5, "v", 8, text, "画面中的独立说明");
    var parts = SemanticPassages.pieces(source);
    assertTrue(parts.size() >= 4);
    assertEquals("数据库联合索引遵守最左前缀。", parts.getFirst().quote());
    assertEquals("OCR", parts.getLast().source());
    for (var p : parts) {
      assertTrue(source.text().contains(p.quote()));
      assertEquals(source.id(), p.id());
      assertEquals(source.startMs(), p.startMs());
      assertEquals(source.endMs(), p.endMs());
      assertFalse(Character.isLowSurrogate(p.quote().charAt(0)));
      assertFalse(Character.isHighSurrogate(p.quote().charAt(p.quote().length() - 1)));
      assertTrue(p.quote().length() <= 240);
    }
    assertEquals(
        text,
        String.join(
            "",
            parts.stream().filter(e -> e.source().equals("ASR")).map(Evidence::quote).toList()));
  }

  @Test
  void rerankerResolvesSynonymWithinLegacyChunkAndFailsClosedToLocal() {
    var a = segment(1, "v", 0, "队列长度需要限制。");
    var b = segment(1, "v", 1, "互斥访问保护临界区。");
    var scope = new Scope(1, 1, Map.of(1L, "v"), List.of(a, b));
    var vectors = mock(BrainVectorIndex.class);
    var scorer = mock(BgeReranker.class);
    String question = "怎样避免多人同时写入？";
    when(vectors.search(anySet(), eq(question), anyInt(), anyDouble()))
        .thenReturn(List.of(a.chunkId()));
    when(scorer.score(eq(question), anyList()))
        .thenAnswer(
            call -> {
              List<String> items = call.getArgument(1);
              return items.stream().mapToDouble(line -> line.contains("互斥") ? .93 : .01).toArray();
            })
        .thenThrow(new IllegalStateException("offline"));
    var search = new BrainSearch(vectors, dir.toString(), 3000, .55, scorer);
    try {
      var selected = search.search(scope, question, "VECTOR", true, Graph.empty());
      assertEquals(b.id(), selected.hits().getFirst().evidence().id());
      var fallback = search.search(scope, question, "VECTOR", true, Graph.empty());
      assertTrue(fallback.warnings().stream().anyMatch(w -> w.contains("重排不可用")));
      search.indexText(List.of(a, b));
      assertEquals(
          b.id(),
          search
              .search(scope, "互斥访问", "TEXT", true, Graph.empty())
              .hits()
              .getFirst()
              .evidence()
              .id());
      verify(scorer, times(2)).score(anyString(), anyList());
    } finally {
      search.close();
    }
  }

  @Test
  void validatesIndicesAndReturnedScores() throws Exception {
    var bge = new BgeReranker(new ObjectMapper(), "", "", "", 500);
    var json =
        """
       {"results":[{"index":1,"relevance_score":0.93},{"index":0,"relevance_score":0.04}]}
       """;
    assertArrayEquals(new double[] {.04, .93}, bge.parse(json.getBytes(StandardCharsets.UTF_8), 2));
    for (var bad :
        List.of(
            json.replace(":1,", ":0,"),
            json.replace(":1,", ":-1,"),
            json.replace("0.93", "2.5"),
            "{}"))
      assertThrows(
          IllegalStateException.class, () -> bge.parse(bad.getBytes(StandardCharsets.UTF_8), 2));
  }

  @Test
  void passageKeysPinVersionAndCoalesceBeforeFetching() {
    var fetched = new ArrayList<List<EvidenceWindow.Key>>();
    var window =
        new EvidenceWindow(
            Map.of(9L, "v"),
            keys -> {
              fetched.add(keys);
              return List.of(segment(9, "v", 3, "原文"));
            });
    window.load(
        List.of("9:v:p3.0", "9:v:p3.1", "9:stale:p3.1", "9:v:p-1.0", "10:v:p3.0", "9:v:p3.test"),
        'c');
    assertEquals(List.of(List.of(new EvidenceWindow.Key(9, "v", 's', 3))), fetched);
    window.load(List.of("9:v:p3.2"), 'c');
    assertEquals(1, fetched.size());
  }
}
