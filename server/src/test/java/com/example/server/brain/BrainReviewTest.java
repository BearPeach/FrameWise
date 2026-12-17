package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static com.example.server.brain.BrainSearchTest.segment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.service.AgentTelemetry;
import com.example.server.service.AnalysisDispatchService;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import java.util.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BrainReviewTest {
  private final ObjectMapper json = new ObjectMapper();
  private final BrainCatalog catalog = mock(BrainCatalog.class);
  private final BrainSearch search = mock(BrainSearch.class);
  private final DeepSeekUtils model = mock(DeepSeekUtils.class);
  private final AgentTelemetry telemetry = new AgentTelemetry(null, json, null);
  private final BrainQuery service =
      new BrainQuery(
          catalog,
          search,
          mock(BrainGraph.class),
          model,
          mock(AnalysisDispatchService.class),
          telemetry,
          json);
  private final Evidence text = segment(1, "v", 0, "只有测试期间允许访问。");
  private final Evidence slide = segment(1, "v", 1, "", "仅限测试环境").excerpt("OCR", "仅限测试环境");
  private final Evidence vision = segment(1, "v", 2, "").excerpt("VISION", "推测存在一个圆形物体");
  private final Scope scope = new Scope(1, 9, Map.of(1L, "v"), List.of(text, slide, vision));

  @AfterEach
  void close() {
    service.close();
  }

  private static Answer hits(Evidence... clips) {
    var hits = Arrays.stream(clips).map(e -> new Hit(e, 1, null, .01)).toList();
    return new Answer(List.of(), hits, Graph.empty(), List.of(), 0);
  }

  private Answer summarize(Evidence... clips) {
    return service.finish(scope, "使用限制", hits(clips), false, true, System.nanoTime());
  }

  @Test
  void onlyVisualHintsNeverGenerateOrEnterTheVerifier() {
    var result = summarize(vision);
    assertTrue(result.claims().isEmpty());
    assertEquals(vision, result.hits().getFirst().evidence());
    var claim =
        new Claim(
            "未经核验",
            "SUMMARY",
            List.of(vision.id()),
            List.of(new Quote(vision.id(), vision.quote())));
    assertTrue(
        ClaimVerifier.check(List.of(claim), Map.of(vision.id(), vision), model, json).isEmpty());
    verifyNoInteractions(model);
  }

  @Test
  void mixedResultsSendOnlyTranscriptAndLiteralOcrToTheModel() {
    when(model.libraryTurn(anyList(), eq(List.of())))
        .thenAnswer(
            call -> {
              String data = call.getArgument(0).toString();
              assertFalse(data.contains(vision.quote()));
              assertFalse(data.contains(vision.id()));
              assertTrue(data.contains(slide.quote()));
              if (data.contains("verdicts")) {
                assertTrue(data.contains("使用限制"));
                return AiMessage.from(
                    "{\"coverage\":\"sufficient\",\"gap\":\"none\",\"verdicts\":[{\"index\":0,\"status\":\"supported\"}]}");
              }
              assertTrue(data.contains(text.quote()));
              return AiMessage.from(
                  """
          {"items":[{"text":"仅限测试环境","id":"%s","quote":"仅限测试环境"}]}
          """
                      .formatted(slide.id()));
            });
    var result = summarize(vision, text, slide);
    assertEquals(1, result.claims().size());
    assertEquals(List.of(slide.id()), result.hits().stream().map(h -> h.evidence().id()).toList());
    assertEquals(
        List.of(new Quote(slide.id(), slide.quote())), result.claims().getFirst().quotes());
    verify(model, times(2)).libraryTurn(anyList(), eq(List.of()));
    verify(catalog, times(3)).verify(scope);
  }

  @ParameterizedTest
  @ValueSource(strings = {"contradicted", "insufficient", "unknown"})
  void literalCitationWithoutSemanticSupportDoesNotPublishSummary(String status) {
    when(model.libraryTurn(anyList(), eq(List.of())))
        .thenReturn(
            AiMessage.from(
                """
            {"items":[{"text":"全天都能访问","id":"%s","quote":"测试期间允许访问"}]}
            """
                    .formatted(text.id())),
            AiMessage.from(
                """
            {"coverage":"sufficient","gap":"none","verdicts":[{"index":0,"status":"%s"}]}
            """
                    .formatted(status)));
    var result = summarize(text);
    assertTrue(result.claims().isEmpty());
    assertFalse(result.toString().contains("全天都能访问"));
    assertEquals(text, result.hits().getFirst().evidence());
    assertTrue(result.warnings().stream().anyMatch(w -> w.contains("已隐藏摘要")));
    verify(model, times(2)).libraryTurn(anyList(), eq(List.of()));
  }

  @Test
  void explicitAbstentionIsDifferentFromAModelOutage() {
    when(model.libraryTurn(anyList(), eq(List.of())))
        .thenReturn(AiMessage.from("{\"items\":[]}"), AiMessage.from("invalid"));
    var refused = summarize(text);
    assertEquals("REFUSAL", refused.claims().getFirst().kind());
    assertTrue(refused.hits().isEmpty());
    var broken = summarize(text);
    assertEquals(text, broken.hits().getFirst().evidence());
    assertFalse(broken.warnings().isEmpty());
    verify(model, times(2)).libraryTurn(anyList(), eq(List.of()));
  }

  @Test
  void revokedSourceBlocksTheIndependentReview() {
    when(model.libraryTurn(anyList(), eq(List.of())))
        .thenReturn(
            AiMessage.from(
                """
        {"items":[{"text":"仅限测试","id":"%s","quote":"测试期间允许访问"}]}
        """
                    .formatted(text.id())));
    doNothing().doThrow(new NoSuchElementException("已移出")).when(catalog).verify(scope);
    assertThrows(NoSuchElementException.class, () -> summarize(text));
    verify(model).libraryTurn(anyList(), eq(List.of()));
  }

  @Test
  void agentDoesNotAssignHandlesToVisualHintsOrOfferThemThroughContext() throws Exception {
    var lookup = mock(BrainSearch.Lookup.class);
    when(search.lookup(scope, "测试", false)).thenReturn(lookup);
    when(lookup.candidates("TEXT", false)).thenReturn(hits(vision, slide));
    var ledger = new AgentEvidence(scope, "测试", false, false, search, service, new ArrayList<>());
    var response =
        json.readTree(
            ledger.execute(
                "keywordSearch",
                json.readTree(
                    """
        {"query":"测试","need":"核对原文","plan":"查证限制"}
        """),
                1));
    assertEquals(1, response.path("evidence").size());
    assertEquals(slide.quote(), response.at("/evidence/0/quote").asText());
    var context =
        ledger.execute(
            "expandContext",
            json.readTree(
                """
        {"id":"E1","need":"核对前后文"}
        """),
            2);
    assertTrue(context.contains(text.quote()));
    assertFalse(context.contains(vision.quote()));
    assertFalse(ledger.originals().containsKey(vision.id()));
    assertFalse(ledger.result(System.nanoTime()).toString().contains(vision.quote()));
  }
}
