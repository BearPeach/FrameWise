package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.service.QdrantVectorStore;
import com.example.server.service.QdrantVectorStore.BrainHit;
import com.example.server.utils.EmbeddingUtils;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

class BrainSearchTest {
  @TempDir java.nio.file.Path dir;
  private final QdrantVectorStore store = mock(QdrantVectorStore.class);
  private final EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
  private final JdbcTemplate db = mock(JdbcTemplate.class);
  private final BrainVectorIndex vectors = new BrainVectorIndex(db, store, embeddings);
  private BrainSearch search;

  static Evidence segment(long media, String version, int ordinal, String text, String... ocr) {
    String key = media + ":" + version + ":";
    return new Evidence(
        key + "s" + ordinal,
        media,
        "课程" + media,
        version,
        "s" + ordinal,
        60_000L * ordinal,
        60_000L * (ordinal + 1),
        "ASR",
        text,
        text,
        List.of(ocr),
        key + "c" + (ordinal / 5));
  }

  private final Evidence a = segment(1, "v", 0, "Semaphore 的内部同步器基于 AQS");
  private final Evidence b = segment(2, "v", 0, "AQS 使用 CAS");
  private final Evidence c = segment(3, "v", 0, "仅仅一起介绍 AQS 和 CAS");
  private final Scope ab = new Scope(1, 1, Map.of(1L, "v", 2L, "v"), List.of(a, b));
  private final List<Double> embedding = List.of(0.2, 0.1);

  @BeforeEach
  void prepare() {
    when(store.brainEnabled()).thenReturn(true);
    when(embeddings.embed(anyString())).thenReturn(embedding);
    search = new BrainSearch(vectors, dir.toString(), 3000, 0.55);
    search.indexText(List.of(a));
    search.indexText(List.of(b));
  }

  @AfterEach
  void cleanup() {
    search.close();
  }

  @Test
  void persistentVersionFilterReindexAndOcrLocalization() {
    var first = segment(1, "next", 0, "本段是开头");
    var last = segment(1, "next", 1, "请看画面", "AbstractQueuedSynchronizer", "线程互斥");
    var scope = new Scope(1, 1, Map.of(1L, "next"), List.of(first, last, a, b));
    search.indexText(List.of(first, last));
    search.indexText(List.of(first, last));
    search.close();
    search = new BrainSearch(vectors, dir.toString(), 3000, 0.55);
    assertTrue(search.hasText(1, "next"));
    assertTrue(search.search(scope, "AQS", "TEXT", false, null).hits().isEmpty());
    for (String q : List.of("AbstractQueuedSynchronizer", "互斥")) {
      var answer = search.search(scope, q, "TEXT", false, Graph.empty());
      assertEquals(1, answer.hits().size());
      assertEquals(last.id(), answer.hits().getFirst().evidence().id());
      assertEquals("OCR", answer.hits().getFirst().evidence().source());
      assertTrue(answer.hits().getFirst().evidence().quote().contains(q));
    }
    when(db.queryForList(anyString(), eq(Integer.class), eq(1L), eq("v"))).thenReturn(List.of(2));
    search.delete(1, "v");
    assertFalse(search.hasText(1, "v"));
    assertTrue(search.hasText(1, "next"));
    assertTrue(search.hasText(2, "v"));
    verify(store).deleteBrain("1:v", 2);
    verifyNoInteractions(embeddings);
  }

  @Test
  void oneQueryEmbeddingAndRrfWithDistractors() {
    when(store.searchBrain(eq(Set.of("1:v", "2:v")), eq(embedding), anyInt(), anyDouble()))
        .thenReturn(
            List.of(
                new BrainHit("3:v", c.chunkId(), 1.0),
                new BrainHit("1:v", "1:retired:c0", 0.98),
                new BrainHit("1:v", a.chunkId(), 0.9),
                new BrainHit("2:v", b.chunkId(), 0.86),
                new BrainHit("2:v", b.chunkId(), 0.86)));
    var hits = search.search(ab, "CAS", "HYBRID", false, null).hits();
    assertEquals(2, hits.size());
    var best = hits.getFirst();
    assertEquals(b.id(), best.evidence().id());
    assertEquals(1, best.textRank());
    assertEquals(2, best.vectorRank());
    assertEquals(1.0 / 61 + 1.0 / 62, best.score(), 1e-10);
    verify(embeddings).embed("CAS");
    var semantic = search.search(ab, "原子更新", "VECTOR", false, null).hits();
    assertTrue(semantic.stream().allMatch(h -> h.textRank() == null));
    assertEquals(a.id(), semantic.getFirst().evidence().id());
    verify(embeddings).embed("原子更新");
  }

  @Test
  void timeoutDegradesAndMissingCourseIsExplicit() {
    when(store.searchBrain(anySet(), anyList(), anyInt(), anyDouble()))
        .thenAnswer(
            call -> {
              Thread.sleep(10_000);
              return List.of();
            });
    search.close();
    search = new BrainSearch(vectors, dir.toString(), 500, 0.55);
    var result = search.search(ab, "对比课程中的 Semaphore", "AUTO", false, null);
    assertEquals(a.id(), result.hits().getFirst().evidence().id());
    assertTrue(result.warnings().stream().anyMatch(s -> s.contains("向量检索超时")));
    assertTrue(
        result.claims().stream()
            .anyMatch(cl -> cl.kind().equals("GAP") && cl.text().contains("课程2")));
    assertTrue(result.elapsedMs() < 5000);
  }

  @Test
  void pinsEachRelationAndRejectsMissingOrForgedEvidence() {
    var nodes =
        List.of(
            new Node("s", "Semaphore", "", List.of(), List.of(a.id())),
            new Node("q", "AQS", "", List.of(), List.of(a.id(), b.id())),
            new Node("c", "CAS", "", List.of(), List.of(b.id())));
    var edges =
        List.of(
            new Edge("a", "s", "q", "基于", List.of(a.id())),
            new Edge("b", "q", "c", "使用", List.of(b.id())));
    var path = new Path(List.of("a", "b"), List.of(a.id(), b.id()));
    var graph = new Graph(nodes, edges, List.of(path), List.of(a, b), List.of());
    var result = search.search(ab, "Semaphore 和 CAS 有什么联系", "GRAPH", true, graph);
    assertEquals(path.evidenceIds(), result.hits().stream().map(h -> h.evidence().id()).toList());
    assertEquals(2, result.claims().stream().filter(x -> x.kind().equals("RELATION")).count());
    assertTrue(result.claims().stream().anyMatch(x -> x.text().contains("跨课程综合推断")));
    for (var scope :
        List.of(
            new Scope(1, 1, Map.of(1L, "v", 3L, "v"), List.of(a, c, b)),
            new Scope(1, 1, ab.versions(), List.of(a, segment(2, "v", 0, "无关的原文"))))) {
      var incomplete = search.search(scope, "Semaphore 和 CAS 有什么联系", "GRAPH", true, graph);
      assertTrue(incomplete.graph().paths().isEmpty());
      assertTrue(incomplete.claims().stream().anyMatch(cl -> cl.kind().equals("GAP")));
      assertFalse(incomplete.claims().stream().anyMatch(cl -> cl.kind().equals("INFERENCE")));
      assertFalse(incomplete.hits().stream().anyMatch(h -> h.evidence().id().equals(b.id())));
    }
  }

  @Test
  void cacheRetainedForRemoteRetryAndNoReembedding() {
    byte[] cache = ByteBuffer.allocate(16).putDouble(0.2).putDouble(0.1).array();
    when(db.queryForList(anyString(), eq(1L), eq("v")))
        .thenReturn(List.of())
        .thenReturn(List.of(Map.of("chunk_id", a.chunkId(), "embedding", cache)));
    doThrow(new IllegalStateException("offline")).doNothing().when(store).upsertBrain(anyList());
    assertThrows(IllegalStateException.class, () -> search.indexVectors(List.of(a, a)));
    search.indexVectors(List.of(a));
    verify(embeddings).embed(anyString());
    verify(store, times(2))
        .upsertBrain(List.of(new QdrantVectorStore.BrainPoint("1:v", a.chunkId(), embedding)));
  }

  @Test
  void noEvidenceNoClaimAndEmptyScopeRejected() {
    var result = search.search(ab, "GeothermalReservoir", "HYBRID", false, Graph.empty());
    assertTrue(result.hits().isEmpty());
    assertEquals("REFUSAL", result.claims().getFirst().kind());
    assertThrows(
        IllegalArgumentException.class,
        () -> search.search(new Scope(2, 1, Map.of(), List.of(a)), "CAS", "TEXT", false, null));
  }
}
