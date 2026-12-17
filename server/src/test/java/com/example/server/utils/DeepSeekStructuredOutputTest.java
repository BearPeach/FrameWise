package com.example.server.utils;

import static org.junit.jupiter.api.Assertions.*;

import com.example.server.dto.VideoContext;
import com.example.server.service.AgentLoopService;
import com.example.server.service.AgentTelemetry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

class DeepSeekStructuredOutputTest {
  private final ObjectMapper json = new ObjectMapper();
  private final ThreadPoolTaskExecutor workers = new ThreadPoolTaskExecutor();
  private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
  private final VideoContext context =
      new VideoContext(
          "test", "g", List.of(new VideoContext.VideoSegment(0, 1000, "fixture", null, null)));
  private HttpServer server;

  @BeforeEach
  void start() throws IOException {
    workers.initialize();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
  }

  @AfterEach
  void stop() {
    server.stop(0);
    workers.shutdown();
  }

  private DeepSeekUtils model(boolean compact, String finish, String output) {
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          try (exchange) {
            requests.add(json.readTree(exchange.getRequestBody()));
            var choice =
                Map.of(
                    "index",
                    0,
                    "message",
                    Map.of("role", "assistant", "content", output),
                    "finish_reason",
                    finish);
            byte[] bytes =
                json.writeValueAsBytes(
                    Map.of("id", "fixture", "model", "fixture", "choices", List.of(choice)));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
          }
        });
    server.start();
    return new DeepSeekUtils(
        "fixture",
        "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
        "fixture",
        5,
        compact,
        0,
        0,
        0,
        50000,
        new AgentTelemetry(null, json, null),
        json,
        workers);
  }

  @Test
  void deepSeekJsonCarriesNonThinkingAndTheExistingTokenCap() {
    var client =
        model(
            true,
            "stop",
            """
        {"understoodGoal":"g","tasks":["summarize"]}
        """);
    assertEquals(List.of("summarize"), client.plan(context).tasks());
    assertEquals(1, requests.size());
    var body = requests.get(0);
    assertEquals("json_object", body.at("/response_format/type").asText());
    assertEquals("disabled", body.at("/thinking/type").asText());
    assertEquals(8192, body.path("max_tokens").asInt());
  }

  @Test
  void lengthFinishStopsBeforeRepeatingThePaidRequest() {
    var client = model(true, "length", "{");
    assertThrows(AgentLoopService.BudgetExceededException.class, () -> client.plan(context));
    assertEquals(1, requests.size());
  }

  @Test
  void invalidJsonGetsOneRepairAndDoesNotChangeOtherProviders() {
    var client = model(false, "stop", "{");
    var failure = assertThrows(IllegalStateException.class, () -> client.plan(context));
    assertInstanceOf(IllegalArgumentException.class, failure.getCause());
    assertEquals(2, requests.size());
    assertFalse(requests.get(0).has("thinking"));
    assertFalse(requests.get(0).has("response_format"));
  }
}
