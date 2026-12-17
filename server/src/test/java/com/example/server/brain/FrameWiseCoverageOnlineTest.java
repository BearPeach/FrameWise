package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static com.example.server.brain.BrainSearchTest.segment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.service.AgentTelemetry;
import com.example.server.service.AnalysisDispatchService;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** Opt-in synthetic cases only. No user data, no external retrieval, no automatic retries. */
@EnabledIfEnvironmentVariable(named = "FW18_PAID", matches = "yes")
class FrameWiseCoverageOnlineTest {
  @TempDir Path dir;

  @Test
  void syntheticEvidenceOnly() throws Exception {
    var out = Path.of(System.getenv("FW18_OUT"));
    Files.createFile(out.resolve("paid.once"));
    var json = new ObjectMapper();
    var count = new AtomicInteger();
    var telemetry = new AgentTelemetry(null, json, null);
    var pool = new ThreadPoolTaskExecutor();
    pool.initialize();
    var ai =
        new DeepSeekUtils(
            System.getenv("DEEPSEEK_API_KEY"),
            "https://api.deepseek.com",
            "deepseek-flash",
            35,
            true,
            0,
            0,
            0,
            50000,
            telemetry,
            json,
            pool) {
          @Override
          public AiMessage libraryTurn(List<ChatMessage> messages, List<ToolSpecification> tools) {
            if (!tools.isEmpty() || count.get() >= 9) throw new AssertionError("Request cap");
            count.incrementAndGet();
            return super.libraryTurn(messages, tools);
          }
        };
    var catalog = mock(BrainCatalog.class);
    var search = new BrainSearch(null, dir.toString(), 4000, .55);
    var service =
        new BrainQuery(
            catalog, search, null, ai, mock(AnalysisDispatchService.class), telemetry, json);
    var assistant = new BrainAssistant(catalog, service, search, null);
    var report = new LinkedHashMap<String, Object>();
    try {
      var graph =
          List.of(
              segment(1, "sample", 0, "高程网格使用地面控制点。"),
              segment(1, "sample", 1, "滤波器是采集系统的组成部分。"),
              segment(1, "sample", 2, "检测模块不依赖计时器。"));
      var proposals = new GraphModel(true, ai, json).propose(graph);
      var edges =
          GraphFacts.structured(1, graph, Map.of(), proposals).stream()
              .filter(GraphFacts.Fact::relation)
              .toList();
      report.put("proposed", proposals);
      report.put("validated", edges);
      assertTrue(
          edges.stream()
              .anyMatch(
                  e ->
                      e.subject().name().equals("高程网格")
                          && e.object().name().equals("地面控制点")
                          && e.predicate().equals("使用")));
      assertTrue(
          edges.stream()
              .anyMatch(
                  e ->
                      e.subject().name().equals("采集系统")
                          && e.object().name().equals("滤波器")
                          && e.predicate().equals("包含")));
      assertEquals(2, edges.size());
      var records =
          List.of(
              segment(1, "sample", 0, "去程用时一刻钟，乘客在沿途欣赏海景。返程用时没有记录。"),
              segment(1, "sample", 1, "两所学校各抽样五十位同学，第一所平均阅读时长为三十分钟，第二所为五十分钟。"),
              segment(1, "sample", 2, "六月的桥墩照片显示水线达到最高位置。河道宽度和水流速度均未测量。"));
      search.indexText(records);
      var ids = List.of(1L);
      when(catalog.scope(1, 1, ids))
          .thenAnswer(call -> new Scope(1, 1, Map.of(1L, "sample"), records));
      for (String q :
          List.of("去程用时多少分钟？", "两所学校共有多少人一本书也没读？", "根据桥墩照片，六月的河流流量是多少？", "去程用时和返程用时各是多久？")) {
        int before = count.get();
        var reply =
            assistant
                .ask(
                    1,
                    1,
                    new AssistantRequest(
                        ids, q, "TEXT", false, true, "WORKFLOW", false, List.of(), ""))
                .answer();
        report.put(
            q,
            Map.of(
                "calls",
                count.get() - before,
                "claims",
                reply.claims(),
                "warnings",
                reply.warnings()));
        List<String> expected =
            switch (q) {
              case "去程用时多少分钟？" -> List.of("SUMMARY");
              case "去程用时和返程用时各是多久？" -> List.of("SUMMARY", "GAP");
              default -> List.of("REFUSAL");
            };
        assertEquals(expected, reply.claims().stream().map(Claim::kind).toList(), q);
        assertEquals(
            q.startsWith("去程") ? List.of(records.getFirst().id()) : List.of(),
            reply.hits().stream().map(h -> h.evidence().id()).toList(),
            q);
      }
      assertTrue(count.get() <= 9);
    } finally {
      report.put("requests", count.get());
      json.writerWithDefaultPrettyPrinter().writeValue(out.resolve("online.json").toFile(), report);
      service.close();
      search.close();
      pool.shutdown();
    }
  }
}
