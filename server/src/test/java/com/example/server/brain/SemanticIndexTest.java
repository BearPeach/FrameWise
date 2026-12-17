package com.example.server.brain;

import static com.example.server.brain.BrainSearchTest.segment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.VideoContext;
import com.example.server.utils.EmbeddingUtils;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SemanticIndexTest {
  @TempDir Path dir;

  private static VideoContext context(String transcript) {
    return new VideoContext(
        "test",
        "",
        List.of(new VideoContext.VideoSegment(1200, 3450, transcript, List.of(), List.of())));
  }

  @Test
  void decisionsArePersistableAndNeverCostAnotherEmbeddingOnRead() {
    var service = mock(EmbeddingUtils.class);
    String first = "队列存放任务。", next = "工作线程领取任务。", other = "月球绕地球公转。";
    var expected = List.of(first, next, other);
    String text = first + next + other;
    when(service.embedMany(expected))
        .thenReturn(List.of(List.of(1d, 0d), List.of(.95, .05), List.of(0d, 1d)));
    var ctx = context(text);
    var breaks = new SpeechBoundaries(service, .62, 1).prepare(ctx).get(0);
    assertEquals(List.of((first + next).length(), text.length()), breaks);
    var row =
        new Brain.Evidence(
            "1:v:s0", 1, "课", "v", "s0", 1200, 3450, "ASR", text, text, List.of(), "1:v:c0",
            breaks);
    var chunks = SemanticPassages.index(Map.of(row.chunkId(), List.of(row)));
    assertEquals(Set.of("1:v:p0.0", "1:v:p0.1"), chunks.keySet());
    assertEquals(first + next, chunks.get("1:v:p0.0").getFirst().quote());
    var search = new BrainSearch(null, dir.toString(), 4000, .55);
    try {
      search.indexText(List.of(row));
      var scope = new Brain.Scope(1, 1, Map.of(1L, "v"), List.of(row));
      var hit =
          search
              .search(scope, "月球", "TEXT", false, Brain.Graph.empty())
              .hits()
              .getFirst()
              .evidence();
      assertEquals(other, hit.quote());
      assertEquals(1200, hit.startMs());
      assertEquals(3450, hit.endMs());
      verify(service).embedMany(expected);
      verifyNoMoreInteractions(service);
    } finally {
      search.close();
    }
  }

  @Test
  void optionalBatchesAreBoundedAndMalformedVectorsFallBack() {
    var service = mock(EmbeddingUtils.class);
    var ctx = context("先看课本。再看黑板。");
    assertTrue(new SpeechBoundaries(service, .6, 0).prepare(ctx).isEmpty());
    verifyNoInteractions(service);
    when(service.embedMany(anyList())).thenReturn(List.of(List.of(0d), List.of(1d)));
    assertTrue(new SpeechBoundaries(service, .6, 1).prepare(ctx).isEmpty());
    clearInvocations(service);
    when(service.embedMany(anyList()))
        .thenAnswer(
            call -> Collections.nCopies(call.<List<String>>getArgument(0).size(), List.of(.5, .5)));
    var many = new VideoContext("test", "", Collections.nCopies(80, ctx.segments().getFirst()));
    assertEquals(16, new SpeechBoundaries(service, .6, 1).prepare(many).size());
    verify(service, times(1)).embedMany(anyList());
  }

  @Test
  void unscoredCoursesRetainTheirRrfOrderBeyondTheRemoteCap() {
    var rows = new ArrayList<Brain.Evidence>();
    var versions = new LinkedHashMap<Long, String>();
    for (long i = 60; i >= 1; i--) {
      rows.add(segment(i, "v", 0, "该课程讲解互斥访问。"));
      versions.put(i, "v");
    }
    var vectors = mock(BrainVectorIndex.class);
    when(vectors.search(anySet(), anyString(), anyInt(), anyDouble()))
        .thenReturn(rows.stream().map(Brain.Evidence::chunkId).toList());
    var remote = mock(BgeReranker.class);
    when(remote.score(anyString(), anyList()))
        .thenAnswer(
            call -> {
              assertEquals(48, call.<List<String>>getArgument(1).size());
              var values = new double[48];
              Arrays.fill(values, .87);
              return values;
            });
    var search = new BrainSearch(vectors, dir.toString(), 4000, .55, remote);
    try {
      var scope = new Brain.Scope(1, 1, versions, rows);
      var result = search.lookup(scope, "比较互斥访问", true).answer("VECTOR", true, Brain.Graph.empty());
      assertEquals(60, result.hits().size());
      for (int i = 48; i < 60; i++) {
        var hit = result.hits().get(i);
        assertEquals(60 - i, hit.evidence().mediaId());
        assertEquals(1d / (61 + i), hit.score(), 1e-8);
      }
      verify(remote, times(1)).score(anyString(), anyList());
    } finally {
      search.close();
    }
  }
}
