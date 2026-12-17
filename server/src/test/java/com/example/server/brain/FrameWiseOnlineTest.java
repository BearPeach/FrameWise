package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.VideoContext;
import com.example.server.service.*;
import com.example.server.utils.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * Paid opt-in. Only the reviewed, synthetic corpus is accepted. No application datastore or
 * credentials in reports.
 */
@EnabledIfEnvironmentVariable(named = "FW16_ONLINE", matches = "yes")
class FrameWiseOnlineTest {
  private final Path out = Path.of(System.getenv("FW16_OUT"));
  private final ObjectMapper json = new ObjectMapper();
  @TempDir Path directory;

  private static final String MODEL = "BAAI/bge-m3";

  private static class BoundedVectors extends EmbeddingUtils {
    final AtomicInteger count = new AtomicInteger();

    BoundedVectors() {
      super(System.getenv("SILICONFLOW_API_KEY"), "https://api.siliconflow.cn/v1", MODEL);
    }

    @Override
    public List<List<Double>> embedMany(List<String> texts) {
      if (count.incrementAndGet() > 30) throw new AssertionError("No further embedding calls");
      return super.embedMany(texts);
    }
  }

  record Input(String key, String role, String text) {}

  @Test
  void vectors() throws Exception {
    var file = out.resolve("inputs.json");
    var data = Files.readAllBytes(file);
    assertEquals(
        "f04bf9c8737a621d6c5070fa68e5ccebedd77e883662b77141ec6c30271ffca2",
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)));
    List<Input> inputs = json.readValue(data, new TypeReference<List<Input>>() {});
    assertEquals(271, inputs.size());
    Files.createFile(out.resolve("vectors.once"));
    var model = new BoundedVectors();
    var map = new LinkedHashMap<String, List<Double>>();
    try {
      for (int i = 0; i < inputs.size(); i += 16) {
        var part = inputs.subList(i, Math.min(i + 16, inputs.size()));
        var batch = model.embedMany(part.stream().map(Input::text).toList());
        for (int n = 0; n < part.size(); n++) map.put(part.get(n).key(), batch.get(n));
      }
      json.writeValue(out.resolve("vectors.json").toFile(), Map.of("model", MODEL, "vectors", map));
      var clip =
          new VideoContext.VideoSegment(
              0, 60000, "线程池使用有界队列缓冲任务。任务排队等待空闲工作线程。月球围绕地球公转。", null, null);
      var breaks =
          new SpeechBoundaries(model, .62, 1)
              .prepare(new VideoContext("synthetic", "", List.of(clip)));
      json.writeValue(
          out.resolve("semantic.json").toFile(), Map.of("text", clip.transcript(), "ends", breaks));
      assertFalse(breaks.isEmpty());
    } finally {
      Files.writeString(out.resolve("vectors.count"), Integer.toString(model.count.get()));
    }
  }

  @Test
  void answer() throws Exception {
    Files.createFile(out.resolve("answer.once"));
    var counter = new AtomicInteger();
    var telemetry = new AgentTelemetry(null, json, null);
    var pool = new ThreadPoolTaskExecutor();
    pool.initialize();
    var llm =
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
          public AiMessage libraryTurn(List<ChatMessage> m, List<ToolSpecification> t) {
            if (counter.get() >= 6) throw new IllegalStateException("No further model calls");
            counter.incrementAndGet();
            return super.libraryTurn(m, t);
          }
        };
    var catalog = mock(BrainCatalog.class);
    var search = new BrainSearch(mock(BrainVectorIndex.class), directory.toString(), 4000, .55);
    var query =
        new BrainQuery(
            catalog,
            search,
            mock(BrainGraph.class),
            llm,
            mock(AnalysisDispatchService.class),
            telemetry,
            json);
    try {
      var a =
          BrainSearchTest.segment(1, "fixture", 0, "Semaphore 使用许可计数限制并发数。示例中有五个许可，可以同时放行五个请求。");
      var b = BrainSearchTest.segment(1, "fixture", 1, "对照实验中，线程池的有界队列最多可以容纳五十个等待任务。");
      search.indexText(List.of(a, b));
      var ids = List.of(1L);
      when(catalog.scope(1, 1, ids))
          .thenReturn(new Scope(1, 1, Map.of(1L, "fixture"), List.of(a, b)));
      var assistant =
          new BrainAssistant(
              catalog, query, search, new BrainAgent(catalog, query, search, llm, telemetry, json));
      var report = new LinkedHashMap<String, Object>();
      for (String strategy : List.of("WORKFLOW", "AGENT")) {
        int before = counter.get();
        String question = "请用关键词 Semaphore 查找本课示例。它最多同时放行多少个请求？";
        var result =
            assistant.ask(
                1,
                1,
                new AssistantRequest(
                    ids,
                    question,
                    strategy.equals("AGENT") ? "AUTO" : "TEXT",
                    false,
                    true,
                    strategy,
                    false,
                    List.of(),
                    ""));
        report.put(
            strategy,
            Map.of(
                "calls",
                counter.get() - before,
                "claims",
                result.answer().claims(),
                "warnings",
                result.answer().warnings(),
                "elapsedMs",
                result.answer().elapsedMs(),
                "steps",
                result.steps().stream().map(Brain.Step::title).toList()));
        json.writerWithDefaultPrettyPrinter()
            .writeValue(out.resolve("answers.json").toFile(), report);
      }
    } finally {
      Files.writeString(out.resolve("deepseek.count"), Integer.toString(counter.get()));
      query.close();
      search.close();
      pool.shutdown();
    }
  }
}
