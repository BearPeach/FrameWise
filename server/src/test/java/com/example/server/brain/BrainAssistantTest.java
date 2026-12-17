package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static com.example.server.brain.BrainSearchTest.segment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.example.server.controller.BrainController;
import com.example.server.service.AnalysisDispatchService;
import com.example.server.service.AuthService;
import com.example.server.utils.DeepSeekUtils;
import dev.langchain4j.data.message.AiMessage;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class BrainAssistantTest {
  private static final long USER = 7, KB = 9;
  private static final String RELATION = "Semaphore 和 CAS 有什么联系？";
  private final Evidence a = segment(1, "v", 0, "Semaphore 的内部同步器基于 AQS。");
  private final Evidence b = segment(2, "v", 0, "AQS 使用 CAS 更新同步状态。");
  private final Evidence c = segment(3, "v", 0, "本讲介绍 AQS 和 CAS。");
  private final Evidence alias = segment(4, "v", 0, "请看画面", "抽象队列同步器");
  private final Evidence unrelated = segment(5, "v", 0, "相机曝光参数");
  private final BrainCatalog catalog = mock(BrainCatalog.class);
  private final BrainVectorIndex vectors = mock(BrainVectorIndex.class);
  private final BrainGraph graph = mock(BrainGraph.class);
  private final DeepSeekUtils llm = mock(DeepSeekUtils.class);
  private final AnalysisDispatchService dispatch = mock(AnalysisDispatchService.class);
  private BrainSearch search;
  private BrainQuery questions;
  private BrainAssistant assistant;
  @TempDir java.nio.file.Path index;

  @BeforeEach
  void setup() {
    search = new BrainSearch(vectors, index.toString(), 3000, 0.55);
    questions = new BrainQuery(catalog, search, graph, llm, dispatch);
    assistant = new BrainAssistant(catalog, questions, search, mock(BrainAgent.class));
  }

  @AfterEach
  void close() {
    questions.close();
    search.close();
  }

  private Scope select(Evidence... evidence) {
    var versions = new LinkedHashMap<Long, String>();
    for (var clip : evidence) {
      versions.put(clip.mediaId(), clip.version());
      search.indexText(List.of(clip));
    }
    var scope = new Scope(USER, KB, versions, List.of(evidence));
    when(catalog.scope(USER, KB, List.copyOf(versions.keySet()))).thenReturn(scope);
    return scope;
  }

  private AssistantRequest request(
      Scope scope, String q, String mode, boolean generate, boolean compare) {
    return new AssistantRequest(
        List.copyOf(scope.versions().keySet()),
        q,
        mode,
        true,
        generate,
        "WORKFLOW",
        compare,
        List.of(),
        null);
  }

  @Test
  void oldAndNewHttpContractsUseAuthenticatedUserAndSummaryDefaultsOff() throws Exception {
    var scope = select(a);
    var mvc =
        MockMvcBuilders.standaloneSetup(new BrainController(catalog, questions, assistant)).build();
    mvc.perform(
            post("/analysis/kb/9/assistant")
                .requestAttr(AuthService.REQUEST_USER_ID, USER)
                .contentType("application/json")
                .content(
                    """
                {"mediaIds":[1],"query":"是什么意思？","context":"Semaphore","mode":"TEXT"}
                """))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.effectiveQuery").value("Semaphore 是什么意思？"))
        .andExpect(jsonPath("$.data.answer.hits[0].id").value(a.id()))
        .andExpect(jsonPath("$.data.steps[0].title").isString())
        .andExpect(jsonPath("$.data.steps[0].detail").isString());
    mvc.perform(
            post("/analysis/kb/9/search")
                .requestAttr(AuthService.REQUEST_USER_ID, USER)
                .contentType("application/json")
                .content(
                    """
                {"mediaIds":[1],"query":"Semaphore","mode":"TEXT"}
                """))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.hits[0].id").value(a.id()))
        .andExpect(jsonPath("$.data.steps").doesNotExist());
    verify(catalog, times(3)).verify(scope);
    verifyNoInteractions(llm, dispatch, vectors, graph);
  }

  private AssistantRequest followUp(String q, List<String> history, String context) {
    return new AssistantRequest(
        List.of(1L), q, "TEXT", false, false, "WORKFLOW", false, history, context);
  }

  @Test
  void shortQuestionsHaveBoundedAnchorsAndIndependentQuestionsIgnoreHistory() {
    for (String q : List.of("是什么意思？", "关键知识点有哪些？", "讲了什么？", "如何理解？"))
      assertEquals("AQS " + q, BrainAssistant.effectiveQuery(followUp(q, null, "AQS")));
    var history = List.of("Java 并发", "AQS 是什么", "具体一点");
    assertEquals(
        "AQS 是什么 它有什么用？", BrainAssistant.effectiveQuery(followUp("它有什么用？", history, null)));
    assertEquals("CAS 它有什么用？", BrainAssistant.effectiveQuery(followUp("它有什么用？", history, "CAS")));
    assertEquals(
        "介绍 HTTP 协议", BrainAssistant.effectiveQuery(followUp("介绍 HTTP 协议", history, "CAS")));
    assertThrows(
        IllegalArgumentException.class,
        () -> assistant.ask(USER, KB, followUp("为什么", List.of("a", "b", "c", "d"), null)));
    assertThrows(
        IllegalArgumentException.class,
        () -> assistant.ask(USER, KB, followUp("为什么", List.of("a".repeat(501)), null)));
    assertThrows(
        IllegalArgumentException.class,
        () -> assistant.ask(USER, KB, followUp("为什么", null, "a".repeat(161))));
    assertThrows(
        IllegalArgumentException.class,
        () -> assistant.ask(USER, KB, followUp("a".repeat(501), null, null)));
    verifyNoInteractions(catalog, llm, dispatch, vectors, graph);
  }

  @Test
  void localComparisonSupplementsOnlyMissingCoursesAndKeepsAnExplicitGap() {
    var scope = select(a, alias, unrelated);
    var reply = assistant.ask(USER, KB, request(scope, "AQS", "TEXT", false, true));
    var answer = reply.answer();
    assertEquals(2, answer.hits().size());
    var slide =
        answer.hits().stream().filter(h -> h.evidence().mediaId() == 4).findFirst().orElseThrow();
    assertEquals("OCR", slide.evidence().source());
    assertEquals("抽象队列同步器", slide.evidence().quote());
    assertTrue(
        answer.claims().stream()
            .anyMatch(cl -> cl.kind().equals("GAP") && cl.text().contains("课程5")));
    assertTrue(reply.steps().stream().anyMatch(s -> s.title().equals("逐课补证")));
    assertTrue(reply.steps().stream().noneMatch(s -> s.title().equals("向量检索")));
    verifyNoInteractions(vectors, graph, llm, dispatch);
  }

  @Test
  void completeAutoPathSkipsVectorAndModelEvenIfSummaryWasRequested() {
    var scope = select(a, b, c);
    when(graph.explore(scope, RELATION)).thenReturn(BrainGraph.preview(scope, RELATION));
    var reply = assistant.ask(USER, KB, request(scope, RELATION, "AUTO", true, false));
    assertEquals(List.of(a.id(), b.id()), reply.answer().graph().paths().getFirst().evidenceIds());
    assertTrue(reply.answer().claims().stream().anyMatch(cl -> cl.kind().equals("INFERENCE")));
    assertTrue(reply.steps().stream().anyMatch(s -> s.title().equals("核验图谱路径")));
    verify(graph).explore(scope, RELATION);
    verify(dispatch).requireAiQuota(USER);
    verifyNoInteractions(vectors, llm);
  }

  @Test
  void incompletePathCannotUseAnUnselectedCourseOrGenerateAnInference() {
    var scope = select(a, c);
    when(graph.explore(scope, RELATION)).thenReturn(BrainGraph.preview(scope, RELATION));
    when(vectors.search(anySet(), anyString(), anyInt(), anyDouble()))
        .thenReturn(List.of(b.chunkId(), "1:old:c0", c.chunkId(), c.chunkId()));
    var result = assistant.ask(USER, KB, request(scope, RELATION, "AUTO", true, false)).answer();
    assertTrue(result.graph().paths().isEmpty());
    assertTrue(
        result.claims().stream()
            .anyMatch(cl -> cl.kind().equals("GAP") && cl.text().contains("第二跳")));
    assertFalse(result.claims().stream().anyMatch(cl -> cl.kind().equals("INFERENCE")));
    assertEquals(
        Set.of(a.id(), c.id()),
        Set.copyOf(result.hits().stream().map(h -> h.evidence().id()).toList()));
    assertEquals(2, result.hits().size());
    verify(vectors).search(eq(Set.of("1:v", "3:v")), eq(RELATION), anyInt(), anyDouble());
    verifyNoMoreInteractions(vectors);
    verifyNoInteractions(llm);
  }

  @Test
  void emptyAutoProbeCanStillUseReviewedEvidenceForAQuestionAboutTime() {
    var clip = segment(1, "v", 0, "设备运行需要一刻钟。");
    var scope = select(clip);
    var q = "使用设备需要多少分钟？";
    when(graph.explore(scope, q)).thenReturn(Graph.empty());
    when(vectors.search(anySet(), anyString(), anyInt(), anyDouble()))
        .thenReturn(List.of(clip.chunkId()));
    when(llm.libraryTurn(anyList(), eq(List.of())))
        .thenReturn(
            AiMessage.from(
                """
        {"items":[{"text":"运行需要15分钟","id":"%s","quote":"设备运行需要一刻钟"}]}
        """
                    .formatted(clip.id())),
            AiMessage.from(
                """
        {"coverage":"sufficient","gap":"none","requiresPath":false,"verdicts":[{"index":0,"status":"supported"}]}
        """));
    var reply = assistant.ask(USER, KB, request(scope, q, "AUTO", true, false));
    assertEquals(List.of("SUMMARY"), reply.answer().claims().stream().map(Claim::kind).toList());
    verify(llm, times(2)).libraryTurn(anyList(), eq(List.of()));
    verify(graph).explore(scope, q);
  }

  @Test
  void quickReviewCannotReplaceAMissingRelationshipWithProse() {
    var scope = select(a);
    var q = "Semaphore 和 CAS 隔着什么？";
    when(llm.libraryTurn(anyList(), eq(List.of())))
        .thenReturn(
            AiMessage.from(
                """
        {"items":[{"text":"Semaphore 直接连到 CAS","id":"%s","quote":"内部同步器基于 AQS"}]}
        """
                    .formatted(a.id())),
            AiMessage.from(
                """
        {"coverage":"sufficient","gap":"none","requiresPath":true,"verdicts":[{"index":0,"status":"supported"}]}
        """));
    var reply = assistant.ask(USER, KB, request(scope, q, "TEXT", true, false));
    assertEquals(List.of("GAP"), reply.answer().claims().stream().map(Claim::kind).toList());
    assertFalse(reply.answer().toString().contains("直接连到"));
    verifyNoInteractions(graph, vectors);
  }

  @Test
  void oneQuotaOneVectorAndOneVerifiedSummary() {
    var scope = select(a, b);
    when(vectors.search(anySet(), anyString(), anyInt(), anyDouble()))
        .thenReturn(List.of(a.chunkId()));
    when(llm.libraryTurn(anyList(), eq(List.of())))
        .thenReturn(
            AiMessage.from(
                """
              {"items":[{"text":"讲到了同步器","id":"%s","quote":"内部同步器"},
              {"text":"伪造引用","id":"outside","quote":"内部同步器"},
              {"text":"伪造原话","id":"%s","quote":"不存在的句子"}]}
              """
                    .formatted(a.id(), a.id())),
            AiMessage.from(
                "{\"coverage\":\"sufficient\",\"gap\":\"none\",\"verdicts\":[{\"index\":0,\"status\":\"supported\"}]}"));
    var reply = assistant.ask(USER, KB, request(scope, "Semaphore", "HYBRID", true, false));
    assertEquals(
        1, reply.answer().claims().stream().filter(cl -> cl.kind().equals("SUMMARY")).count());
    assertTrue(reply.steps().stream().noneMatch(step -> step.title().equals("逐课补证")));
    verify(llm, times(2)).libraryTurn(anyList(), eq(List.of()));
    assertEquals(List.of(new Quote(a.id(), "内部同步器")), reply.answer().claims().getFirst().quotes());
    verify(dispatch).requireAiQuota(USER);
    verify(vectors).search(anySet(), eq("Semaphore"), anyInt(), anyDouble());
    verifyNoMoreInteractions(llm, dispatch, vectors);
  }

  @Test
  void vectorOnlyDoesNotMixInTheProbeAndEmptyResultsRefuseWithoutGeneration() {
    var scope = select(a, b);
    when(vectors.search(anySet(), anyString(), anyInt(), anyDouble()))
        .thenReturn(List.of(b.chunkId()))
        .thenReturn(List.of());
    var answer =
        assistant.ask(USER, KB, request(scope, "Semaphore", "VECTOR", false, false)).answer();
    assertEquals(1, answer.hits().size());
    assertEquals(b.id(), answer.hits().getFirst().evidence().id());
    assertNull(answer.hits().getFirst().textRank());
    var none = assistant.ask(USER, KB, request(scope, "Semaphore", "VECTOR", true, false)).answer();
    assertTrue(none.hits().isEmpty());
    assertTrue(none.claims().stream().anyMatch(c -> c.kind().equals("REFUSAL")));
    verifyNoInteractions(llm);
  }

  @Test
  void unauthorizedOrChangedScopeStopsBeforePaidWork() {
    var scope = select(a);
    when(catalog.scope(8, KB, List.of(1L))).thenThrow(new NoSuchElementException("无权访问"));
    var q = request(scope, "Semaphore", "HYBRID", true, false);
    assertThrows(NoSuchElementException.class, () -> assistant.ask(8, KB, q));
    verifyNoInteractions(dispatch);
    doThrow(new IllegalArgumentException("过期")).when(catalog).verify(scope);
    assertThrows(IllegalArgumentException.class, () -> assistant.ask(USER, KB, q));
    verifyNoInteractions(vectors, llm);
  }

  @Test
  void changeDuringRetrievalPreventsSourceDisclosureToSummary() {
    var scope = select(a);
    doNothing().doThrow(new IllegalArgumentException("版本变化")).when(catalog).verify(scope);
    var q = request(scope, "Semaphore", "HYBRID", true, false);
    assertThrows(IllegalArgumentException.class, () -> assistant.ask(USER, KB, q));
    verify(vectors).search(anySet(), eq("Semaphore"), anyInt(), anyDouble());
    verifyNoInteractions(llm);
  }
}
