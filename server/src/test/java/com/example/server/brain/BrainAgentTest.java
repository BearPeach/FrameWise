package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static com.example.server.brain.BrainSearchTest.segment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.service.AgentTelemetry;
import com.example.server.service.AnalysisDispatchService;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** Exercise the real LangChain4j wire format against an in-process, scripted provider. */
class BrainAgentTest {
  @TempDir java.nio.file.Path dir;
  private static final String RELATION = "Semaphore 和 CAS 有什么联系？";
  private final Evidence a = segment(1, "v", 0, "Semaphore 的内部同步器基于 AQS。", "信号量与同步队列");
  private final Evidence next = segment(1, "v", 1, "这里共有五个许可。");
  private final Evidence b = segment(2, "v", 0, "AQS 使用 CAS 更新同步状态。");
  private final BrainCatalog catalog = mock(BrainCatalog.class);
  private final AnalysisDispatchService quota = mock(AnalysisDispatchService.class);
  private final BrainVectorIndex vectors = mock(BrainVectorIndex.class);
  private final BrainGraph graph = mock(BrainGraph.class);
  private final ObjectMapper json = new ObjectMapper();
  private final AgentTelemetry telemetry = new AgentTelemetry(null, json, null);
  private final ThreadPoolTaskExecutor workers = new ThreadPoolTaskExecutor();
  private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
  private final List<Map<String, Object>> replies = new CopyOnWriteArrayList<>();
  private HttpServer server;
  private BrainSearch search;
  private BrainQuery questions;
  private BrainAssistant assistant;
  private Scope scope;

  @BeforeEach
  void setup() throws IOException {
    workers.initialize();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          try (exchange) {
            requests.add(json.readTree(exchange.getRequestBody()));
            if (requests.size() > replies.size()) {
              exchange.sendResponseHeaders(503, -1);
              return;
            }
            var message = replies.get(requests.size() - 1);
            var choice =
                Map.of(
                    "index",
                    0,
                    "message",
                    message,
                    "finish_reason",
                    message.containsKey("tool_calls") ? "tool_calls" : "stop");
            var body =
                json.writeValueAsBytes(
                    Map.of(
                        "id",
                        "local",
                        "model",
                        "test",
                        "choices",
                        List.of(choice),
                        "usage",
                        Map.of(
                            "prompt_tokens", 300, "completion_tokens", 95, "total_tokens", 395)));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
          }
        });
    server.start();
    search = new BrainSearch(vectors, dir.toString(), 3000, .55);
    search.indexText(List.of(a, next));
    search.indexText(List.of(b));
    var versions = new LinkedHashMap<Long, String>();
    versions.put(1L, "v");
    versions.put(2L, "v");
    scope = new Scope(7, 9, versions, List.of(a, next, b));
    when(catalog.scope(7, 9, List.of(1L, 2L))).thenReturn(scope);
    initModel(50000);
  }

  private void initModel(long tokens) {
    if (questions != null) questions.close();
    var model =
        new DeepSeekUtils(
            "test",
            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
            "test",
            5,
            true,
            0,
            0,
            0,
            tokens,
            telemetry,
            json,
            workers);
    questions = new BrainQuery(catalog, search, graph, model, quota, telemetry, json);
    var agent = new BrainAgent(catalog, questions, search, model, telemetry, json);
    assistant = new BrainAssistant(catalog, questions, search, agent);
  }

  @AfterEach
  void close() {
    server.stop(0);
    workers.shutdown();
    search.close();
    questions.close();
  }

  private Map<String, Object> call(String tool, String args) {
    return Map.of(
        "id",
        "call-" + UUID.randomUUID(),
        "type",
        "function",
        "function",
        Map.of("name", tool, "arguments", args));
  }

  private void tool(String name, String value) throws IOException {
    String key = name.equals("expandContext") || name.equals("getVideoSegment") ? "id" : "query";
    replies.add(
        Map.of(
            "role",
            "assistant",
            "tool_calls",
            List.of(
                call(
                    name,
                    json.writeValueAsString(
                        Map.of(key, value, "need", "核实示例", "plan", "查定义；查示例"))))));
  }

  private void say(String text) {
    replies.add(Map.of("role", "assistant", "content", text));
  }

  private void finish(String id, String quote) {
    say(
        """
         {"sufficient":true,"items":[{"text":"五个许可","citations":[{"id":"%s","quote":"%s"}]}]}
         """
            .formatted(id, quote));
  }

  private AssistantReply ask(String q, boolean compare) {
    return assistant.ask(
        7,
        9,
        new AssistantRequest(
            List.of(1L, 2L), q, "AUTO", false, false, "AGENT", compare, List.of(), ""));
  }

  private boolean has(AssistantReply reply, String kind) {
    return reply.answer().claims().stream().anyMatch(c -> kind.equals(c.kind()));
  }

  @Test
  void toolOutputsDriveFollowUpAndOnlyServerHandlesCanBeCited() throws Exception {
    tool("keywordSearch", "Semaphore");
    tool("getVideoSegment", "E1");
    tool("expandContext", "E1");
    finish("E2", "共有五个许可");
    say(
        "{\"coverage\":\"sufficient\",\"gap\":\"none\",\"verdicts\":[{\"index\":0,\"status\":\"supported\"}]}");
    var result = ask("信号量示例中能通过多少个请求？", false);
    assertEquals(5, requests.size(), result.toString());
    assertFalse(requests.getLast().has("tools"));
    assertEquals("共有五个许可", result.answer().claims().getFirst().quotes().getFirst().text());
    assertEquals(6, requests.getFirst().path("tools").size());
    assertEquals("disabled", requests.getFirst().at("/thinking/type").asText());
    assertFalse(requests.getFirst().has("response_format"));
    assertFalse(requests.getFirst().toString().contains(a.transcript()));
    assertTrue(requests.get(1).at("/messages/3/content").asText().contains(a.transcript()));
    assertTrue(requests.get(2).at("/messages/5/content").asText().contains("信号量与同步队列"));
    assertFalse(requests.get(2).toString().contains(b.transcript()));
    assertTrue(requests.get(3).at("/messages/7/content").asText().contains(next.transcript()));
    assertEquals(List.of(next.id()), result.answer().claims().getFirst().evidenceIds());
    assertEquals(60000, result.answer().hits().getFirst().evidence().startMs());
    assertEquals("共有五个许可", result.answer().hits().getFirst().evidence().quote());
    assertTrue(has(result, "SYNTHESIS"));
    assertTrue(result.steps().stream().anyMatch(s -> s.title().contains("引用核验")));
    assertEquals(0, telemetry.currentUsage().estimatedTokens());
    verify(quota).requireAiQuota(7L);
    verifyNoInteractions(vectors, graph);
  }

  @Test
  void aVerbAloneCannotForceAgentIntoPathMode() throws Exception {
    tool("keywordSearch", "许可");
    say(
        """
      {"sufficient":true,"requiresPath":false,"items":[{"text":"可使用五个许可","citations":[{"id":"E1","quote":"共有五个许可"}]}]}
      """);
    say(
        """
      {"requiresPath":false,"coverage":"sufficient","gap":"none","verdicts":[{"index":0,"status":"supported"}]}
      """);
    var reply = ask("示例中可以使用多少个许可？", false);
    assertTrue(has(reply, "SYNTHESIS"));
    assertEquals(3, requests.size());
    verifyNoInteractions(graph);
  }

  @Test
  void reviewerCanRequireAPathWithoutAKeywordAndRetryCannotDropIt() throws Exception {
    String question = "Semaphore 到 CAS 中间有哪些环节？";
    assertFalse(BrainGraph.relationQuery(question));
    when(graph.explore(scope, question)).thenReturn(Graph.empty("缺少第二跳"));
    tool("keywordSearch", "Semaphore");
    String draft =
        """
      {"sufficient":true,"requiresPath":false,"items":[{"text":"已经连通","citations":[{"id":"E1","quote":"内部同步器"}]}]}
      """;
    say(draft);
    say(
        """
      {"requiresPath":true,"coverage":"sufficient","gap":"none","verdicts":[{"index":0,"status":"supported"}]}
      """);
    say(draft);
    var reply = ask(question, false);
    assertFalse(has(reply, "SYNTHESIS"));
    assertTrue(has(reply, "GAP"));
    assertEquals(4, requests.size());
    verify(graph).explore(scope, question);
  }

  @Test
  void reviewerCanNameTheMissingEvidenceForOneLocalRetry() throws Exception {
    tool("keywordSearch", "Semaphore");
    finish("E1", "内部同步器");
    say(
        """
      {"coverage":"insufficient","gap":"quantity","retryQuery":"共有五个许可","verdicts":[{"index":0,"status":"insufficient"}]}
      """);
    finish("E2", "共有五个许可");
    say(
        """
      {"coverage":"sufficient","gap":"none","verdicts":[{"index":0,"status":"supported"}]}
      """);
    var reply = ask("示例中的许可数量？", false);
    assertTrue(has(reply, "SYNTHESIS"));
    assertTrue(reply.steps().stream().anyMatch(step -> step.detail().contains("共有五个许可")));
    assertEquals(List.of(next.id()), reply.answer().claims().getFirst().evidenceIds());
    assertEquals(5, requests.size());
    verifyNoInteractions(vectors, graph);
  }

  @Test
  void graphAnswerRequiresBothEdgesAndPreservesPlayablePath() throws Exception {
    when(graph.explore(scope, RELATION)).thenReturn(BrainGraph.preview(scope, RELATION));
    tool("graphSearch", RELATION);
    say(
        """
      {"sufficient":true,"items":[{"text":"由此可见 Semaphore 从不直接调用 CAS。","citations":[
      {"id":"E1","quote":"内部同步器基于 AQS"},{"id":"E2","quote":"CAS 更新同步状态"}]}]}
      """);
    var reply = ask(RELATION, true);
    assertFalse(reply.toString().contains("从不直接调用"));
    assertEquals(3, reply.answer().claims().size());
    assertEquals(
        2, reply.answer().claims().stream().filter(c -> c.kind().equals("RELATION")).count());
    assertTrue(has(reply, "INFERENCE"));
    assertEquals(List.of(a.id(), b.id()), reply.answer().graph().paths().getFirst().evidenceIds());
    verifyNoInteractions(vectors);
  }

  @Test
  void comparisonNeedsDistinctCoursesEvenWithARealQuote() throws Exception {
    tool("keywordSearch", "Semaphore");
    finish("E1", "内部同步器");
    finish("E1", "内部同步器");
    var reply = ask("比较两个示例", true);
    assertFalse(has(reply, "SYNTHESIS"));
    assertTrue(has(reply, "GAP"));
  }

  @Test
  void noInventedRelationIfGraphIsMissing() throws Exception {
    when(graph.explore(scope, RELATION)).thenReturn(Graph.empty("缺少第二跳"));
    tool("keywordSearch", "Semaphore");
    finish("E1", "内部同步器");
    finish("E1", "内部同步器");
    var reply = ask(RELATION, false);
    assertTrue(has(reply, "GAP"));
    assertFalse(has(reply, "SYNTHESIS"));
    assertFalse(has(reply, "INFERENCE"));
    assertEquals(3, requests.size());
  }

  @Test
  void fabricatedHandlesAndVerbatimQuotesFailClosed() throws Exception {
    tool("keywordSearch", "Semaphore");
    finish("E8", "内部同步器");
    finish("E1", "随便编的原文");
    var reply = ask("Semaphore", false);
    assertEquals(3, requests.size());
    assertFalse(has(reply, "SYNTHESIS"));
    assertTrue(has(reply, "QUOTE"));
    assertFalse(reply.toString().contains("五个许可"));
    assertTrue(reply.steps().stream().anyMatch(s -> s.title().equals("反思补检")));
    assertTrue(reply.answer().warnings().stream().anyMatch(w -> w.contains("降级")));
  }

  @Test
  void rejectedCallsCannotChangeScopeOrReadGuessedIds() throws Exception {
    replies.add(
        Map.of(
            "role",
            "assistant",
            "tool_calls",
            List.of(
                call(
                    "hybridSearch",
                    "{\"query\":\"AQS\",\"plan\":\"计划\",\"need\":\"目的\",\"mediaIds\":[42]}"),
                call("expandContext", "{\"plan\":\"核对片段\",\"need\":\"原文\",\"id\":\"E7\"}"))));
    say("{\"sufficient\":false,\"items\":[]}");
    var reply = ask("AQS", false);
    assertEquals(2, reply.steps().stream().filter(s -> s.title().equals("未执行工具")).count());
    assertFalse(requests.getLast().toString().contains(a.transcript()));
    assertTrue(has(reply, "GAP"));
    verifyNoInteractions(vectors, graph);
  }

  @Test
  void duplicateAndThirdSemanticLookupsAreBlockedAndLastTurnHasNoTools() throws Exception {
    when(vectors.search(anySet(), anyString(), anyInt(), anyDouble()))
        .thenReturn(List.of(a.chunkId()));
    tool("vectorSearch", "Semaphore");
    tool("vectorSearch", "  semaphore ");
    tool("hybridSearch", "AQS");
    tool("vectorSearch", "许可");
    say("{\"sufficient\":false,\"items\":[]}");
    var result = ask("示例", false);
    assertEquals(5, requests.size());
    assertFalse(requests.getLast().has("tools"));
    assertEquals("json_object", requests.getLast().at("/response_format/type").asText());
    assertEquals(2, result.steps().stream().filter(s -> s.title().equals("未执行工具")).count());
    assertTrue(has(result, "REFUSAL"));
    assertTrue(result.answer().hits().isEmpty());
    assertFalse(has(result, "QUOTE"));
    verify(vectors, times(2)).search(eq(Set.of("1:v", "2:v")), anyString(), anyInt(), anyDouble());
  }

  @Test
  void unrelatedNumberCannotBecomeAClaimOrAnAnswerAfterReflection() throws IOException {
    tool("keywordSearch", "Semaphore");
    for (int i = 0; i < 2; i++) {
      finish("E1", "内部同步器");
      say(
          "{\"coverage\":\"insufficient\",\"gap\":\"quantity\",\"verdicts\":[{\"index\":0,\"status\":\"insufficient\"}]}");
    }
    var reply = ask("Semaphore 获取许可的超时时长是多少毫秒？", false);
    assertEquals(5, requests.size());
    assertTrue(reply.answer().claims().getFirst().text().contains("计算所需"));
    assertEquals(1, reply.steps().stream().filter(s -> s.title().equals("反思补检")).count());
    assertTrue(has(reply, "REFUSAL"));
    assertFalse(has(reply, "SYNTHESIS"));
    assertTrue(reply.answer().hits().isEmpty());
    assertFalse(reply.toString().contains("五个许可"));
  }

  @Test
  void changedMembershipStopsSecondModelCall() throws Exception {
    tool("keywordSearch", "Semaphore");
    doNothing()
        .doNothing()
        .doThrow(new NoSuchElementException("课程已移出"))
        .when(catalog)
        .verify(scope);
    assertThrows(NoSuchElementException.class, () -> ask("Semaphore", false));
    assertEquals(1, requests.size());
  }

  @Test
  void failedProviderDoesNotTriggerMoreModelOrVectorCalls() {
    var reply = ask("Semaphore", false);
    assertEquals(1, requests.size());
    assertTrue(has(reply, "QUOTE"));
    assertTrue(reply.answer().warnings().stream().anyMatch(w -> w.contains("降级")));
    verifyNoInteractions(vectors);
  }

  @Test
  void closedToolListAndBudgetPreventPaidRetries() throws Exception {
    tool("runSql", "Semaphore");
    var reply = ask("Semaphore", false);
    assertEquals(1, requests.size());
    assertTrue(reply.answer().warnings().stream().anyMatch(w -> w.contains("未授权")));
    initModel(1);
    assertTrue(
        ask("Semaphore", false).answer().warnings().stream().anyMatch(w -> w.contains("上限")));
    assertEquals(1, requests.size());
  }

  @Test
  void oldAgentFlagStaysLocalAndUnknownStrategiesFailBeforeAnyCall() throws Exception {
    var legacy =
        json.readValue(
            """
        {"agent":true,"mediaIds":[1,2],"mode":"TEXT","query":"Semaphore"}
        """,
            AssistantRequest.class);
    assertTrue(has(assistant.ask(7, 9, legacy), "QUOTE"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            assistant.ask(
                7,
                9,
                new AssistantRequest(
                    List.of(1L, 2L), "AQS", "AUTO", false, false, "other", false, null, null)));
    assertTrue(requests.isEmpty());
    verifyNoInteractions(quota, vectors);
  }

  @Test
  void literalQuoteAloneDoesNotProveAnExaggeratedClaim() throws IOException {
    tool("keywordSearch", "Semaphore");
    say(
        """
      {"sufficient":true,"items":[{"text":"Semaphore 一定不依赖 AQS","citations":[{"id":"E1","quote":"内部同步器基于 AQS"}]}]}
      """);
    say(
        """
      {"coverage":"sufficient","gap":"none","verdicts":[{"index":0,"status":"contradicted"}]}
      """);
    finish("E1", "内部同步器基于 AQS");
    say(
        "{\"coverage\":\"sufficient\",\"gap\":\"none\",\"verdicts\":[{\"index\":0,\"status\":\"contradicted\"}]}");
    var result = ask("介绍 Semaphore", false);
    assertFalse(has(result, "SYNTHESIS"));
    assertTrue(has(result, "QUOTE"));
    assertFalse(result.toString().contains("一定不依赖"));
    assertTrue(result.answer().warnings().stream().anyMatch(s -> s.contains("矛盾")));
    assertEquals(5, requests.size());
    assertEquals(1, result.steps().stream().filter(s -> s.title().equals("反思补检")).count());
    assertTrue(has(result, "GAP"));
  }

  @Test
  void immediateAbstentionCanStillBeCheckedOnceWithoutBroadeningScope() {
    say("{\"sufficient\":false,\"items\":[],\"retryQuery\":\"许可\"}");
    finish("E1", "共有五个许可");
    say(
        "{\"coverage\":\"sufficient\",\"gap\":\"none\",\"verdicts\":[{\"index\":0,\"status\":\"supported\"}]}");
    var reply = ask("演示中的许可数量？", false);
    assertEquals(3, requests.size());
    assertEquals(List.of(next.id()), reply.answer().claims().getFirst().evidenceIds());
    assertTrue(has(reply, "SYNTHESIS"));
    verifyNoInteractions(vectors, graph);
  }

  @Test
  void missingEvidenceRewritesRetrievesAndVerifiesInOneBudget() throws IOException {
    tool("keywordSearch", "未收录词条");
    say("{\"sufficient\":false,\"items\":[],\"retryQuery\":\"许可\"}");
    finish("E1", "共有五个许可");
    say(
        "{\"coverage\":\"sufficient\",\"gap\":\"none\",\"verdicts\":[{\"index\":0,\"status\":\"supported\"}]}");
    var result = ask("示例中的许可数量？", false);
    assertEquals(4, requests.size());
    assertTrue(requests.get(2).toString().contains("这里共有五个许可"));
    assertFalse(requests.get(2).has("tools"));
    assertTrue(result.steps().stream().anyMatch(s -> s.title().equals("反思补检")));
    assertTrue(has(result, "SYNTHESIS"));
    assertFalse(has(result, "GAP"));
    assertEquals(List.of(next.id()), result.answer().claims().getFirst().evidenceIds());
    verify(quota).requireAiQuota(7L);
    verifyNoInteractions(vectors, graph);
  }

  @Test
  void supportedButOffTopicDraftTriggersTargetedRetrieval() throws IOException {
    tool("keywordSearch", "Semaphore");
    say(
        """
        {"sufficient":true,"retryQuery":"许可","items":[{"text":"提到了内部同步器",
        "citations":[{"id":"E1","quote":"内部同步器"}]}]}
        """);
    say(
        """
        {"coverage":"insufficient","gap":"quantity","verdicts":[{"index":0,"status":"supported"}]}
        """);
    finish("E2", "共有五个许可");
    say(
        """
        {"coverage":"sufficient","gap":"none","verdicts":[{"index":0,"status":"supported"}]}
        """);
    var reply = ask("示例中的许可数量？", false);
    assertEquals(5, requests.size());
    assertTrue(requests.get(3).toString().contains("计算所需的数据"));
    assertTrue(has(reply, "SYNTHESIS"));
    assertEquals(List.of(next.id()), reply.answer().claims().getFirst().evidenceIds());
    assertEquals(1, reply.steps().stream().filter(s -> s.title().equals("反思补检")).count());
  }

  @Test
  void failedReviewCannotBeReusedAsProofForTheSecondDraft() throws IOException {
    tool("keywordSearch", "Semaphore");
    say(
        """
        {"sufficient":true,"retryQuery":"许可","items":[{"text":"许可数量为九个",
        "citations":[{"id":"E1","quote":"内部同步器"}]}]}
        """);
    say(
        "{\"coverage\":\"sufficient\",\"gap\":\"none\",\"verdicts\":[{\"index\":0,\"status\":\"insufficient\"}]}");
    finish("E2", "共有五个许可");
    say(
        "{\"coverage\":\"sufficient\",\"gap\":\"none\",\"verdicts\":[{\"index\":0,\"status\":\"supported\"}]}");
    var result = ask("示例中的许可数量？", false);
    assertEquals(5, requests.size());
    assertTrue(has(result, "SYNTHESIS"));
    assertFalse(result.toString().contains("九个"));
    assertTrue(requests.getLast().toString().contains("共有五个许可"));
    assertFalse(requests.getLast().toString().contains("内部同步器"));
    assertEquals(List.of(next.id()), result.answer().claims().getFirst().evidenceIds());
    assertEquals(0, telemetry.currentUsage().estimatedTokens());
  }

  @Test
  void noReflectionUnlessThereIsRoomForBothAnswerAndReview() throws IOException {
    tool("keywordSearch", "Semaphore");
    tool("getVideoSegment", "E1");
    tool("expandContext", "E1");
    finish("E2", "共有五个许可");
    say(
        "{\"coverage\":\"sufficient\",\"gap\":\"none\",\"verdicts\":[{\"index\":0,\"status\":\"contradicted\"}]}");
    var result = ask("示例中的许可数量？", false);
    assertEquals(5, requests.size());
    assertFalse(has(result, "SYNTHESIS"));
    assertTrue(has(result, "GAP"));
    assertFalse(result.steps().stream().anyMatch(s -> s.title().equals("反思补检")));
  }

  @Test
  void revokedSourceBeforeSupplementIsNeverSentToTheModel() throws IOException {
    tool("keywordSearch", "未收录词条");
    say("{\"sufficient\":false,\"items\":[],\"retryQuery\":\"许可\"}");
    doNothing()
        .doNothing()
        .doNothing()
        .doThrow(new NoSuchElementException("已移出"))
        .when(catalog)
        .verify(scope);
    assertThrows(NoSuchElementException.class, () -> ask("示例中的许可数量？", false));
    assertEquals(2, requests.size());
  }

  @Test
  void multipleQuotesFromOneSegmentAreKeptPerClaim() throws IOException {
    tool("keywordSearch", "Semaphore");
    say(
        """
      {"sufficient":true,"items":[
        {"text":"提到 Semaphore","citations":[{"id":"E1","quote":"Semaphore"}]},
        {"text":"同步器基于 AQS","citations":[{"id":"E1","quote":"内部同步器基于 AQS"}]}]}
      """);
    say(
        """
      {"coverage":"sufficient","gap":"none","verdicts":[{"index":1,"status":"supported"},{"index":0,"status":"supported"}]}
      """);
    var result = ask("介绍 Semaphore", false);
    var items = result.answer().claims();
    assertEquals(2, items.size());
    assertEquals("Semaphore", items.getFirst().quotes().getFirst().text());
    assertEquals("内部同步器基于 AQS", items.getLast().quotes().getFirst().text());
  }

  @Test
  void malformedVerdictWithholdsTheDraft() throws IOException {
    tool("keywordSearch", "Semaphore");
    finish("E1", "内部同步器");
    say(
        """
      {"coverage":"sufficient","gap":"none","verdicts":[{"index":9,"status":"supported"}]}
      """);
    var result = ask("介绍 Semaphore", false);
    assertFalse(has(result, "SYNTHESIS"));
    assertTrue(result.answer().warnings().stream().anyMatch(w -> w.contains("核验暂不可用")));
  }
}
