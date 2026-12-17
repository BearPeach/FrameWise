package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static com.example.server.brain.BrainSearchTest.segment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.service.AnalysisDispatchService;
import com.example.server.utils.DeepSeekUtils;
import dev.langchain4j.data.message.AiMessage;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class ModelCoverageTest {
  @TempDir java.nio.file.Path dir;
  private final DeepSeekUtils ai = mock(DeepSeekUtils.class);
  private final BrainCatalog catalog = mock(BrainCatalog.class);
  private final Evidence fact = segment(1, "v", 0, "出发时刻为正午，行程用时一刻钟。");
  private final Evidence other = segment(1, "v", 1, "返程用时没有统计。");

  private Answer ask(String question, String status, String gap, String verdict) {
    var search = new BrainSearch(null, dir.toString(), 3000, .55);
    var query = new BrainQuery(catalog, search, null, ai, mock(AnalysisDispatchService.class));
    var ids = List.of(1L);
    var clips = List.of(fact, other);
    var scope = new Scope(1, 1, Map.of(1L, "v"), clips);
    when(catalog.scope(1, 1, ids)).thenReturn(scope);
    var draft =
        AiMessage.from(
            """
      {"items":[{"text":"行程用时一刻钟。","id":"1:v:s0","quote":"行程用时一刻钟"}]}
      """);
    var review =
        AiMessage.from(
            """
      {"coverage":"%s","gap":"%s","verdicts":[{"index":0,"status":"%s"}]}
      """
                .formatted(status, gap, verdict));
    when(ai.libraryTurn(anyList(), eq(List.of()))).thenReturn(draft, review);
    try {
      search.indexText(clips);
      var assistant = new BrainAssistant(catalog, query, search, null);
      var request =
          new AssistantRequest(
              ids, question, "TEXT", false, true, "WORKFLOW", false, List.of(), "");
      var reply = assistant.ask(1, 1, request);
      verify(ai, times(2)).libraryTurn(anyList(), eq(List.of()));
      verify(catalog, atLeast(3)).verify(scope);
      return reply.answer();
    } finally {
      search.close();
      query.close();
    }
  }

  @Test
  void validEvidenceCanOverrideLocalHeuristics() {
    var q = "行程用时多少分钟？";
    assertNotNull(AnswerSupport.missing(q, List.of(fact.quote())));
    var answer = ask(q, "sufficient", "none", "supported");
    assertEquals(List.of("SUMMARY"), answer.claims().stream().map(Claim::kind).toList());
    assertEquals(List.of(fact.id()), answer.hits().stream().map(h -> h.evidence().id()).toList());
  }

  @Test
  void correctStatementDoesNotAnswerUnrelatedQuestion() {
    var reply = ask("行程用时和天气变化有什么因果联系？", "insufficient", "causality", "supported");
    assertTrue(reply.hits().isEmpty());
    assertEquals("REFUSAL", reply.claims().getFirst().kind());
    assertTrue(reply.claims().getFirst().text().contains("因果"));
  }

  @Test
  void partialAnswerKeepsOnlyVerifiedEvidence() {
    var answer = ask("行程用时和返程用时是多少？", "partial", "comparison", "supported");
    assertEquals(List.of("SUMMARY", "GAP"), answer.claims().stream().map(Claim::kind).toList());
    assertEquals(List.of(fact.id()), answer.hits().stream().map(h -> h.evidence().id()).toList());
  }

  @Test
  void invalidOrContradictoryReviewCannotPublishDraft() {
    var a = ask("行程用时是多少？", "sufficient", "quantity", "supported");
    assertTrue(a.claims().stream().noneMatch(c -> "SUMMARY".equals(c.kind())));
    assertFalse(a.warnings().isEmpty());
    assertFalse(a.hits().isEmpty());
  }
}
