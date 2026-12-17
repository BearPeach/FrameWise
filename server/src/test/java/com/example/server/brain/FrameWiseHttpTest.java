package com.example.server.brain;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.controller.BrainController;
import com.example.server.entity.MediaFile;
import com.example.server.service.AuthService;
import com.example.server.service.MediaService;
import com.fasterxml.jackson.databind.*;
import com.zaxxer.hikari.*;
import jakarta.servlet.http.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.embedded.undertow.UndertowServletWebServerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.DelegatingWebMvcConfiguration;

/** Opt-in localhost HTTP + MVC + query service + Lucene + real MySQL. No login or remote AI. */
@EnabledIfEnvironmentVariable(named = "FW16_HTTP_PORT", matches = "[0-9]{1,5}")
class FrameWiseHttpTest {
  @TempDir Path directory;
  private final ObjectMapper json = new ObjectMapper();
  private final HttpClient client =
      HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
  private String url;

  private JsonNode post(String path, Object body) throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create(url + path))
            .timeout(java.time.Duration.ofSeconds(12))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)))
            .build();
    var res = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    assertEquals(200, res.statusCode());
    var root = json.readTree(res.body());
    assertEquals(0, root.path("code").asInt(-1));
    return root.get("data");
  }

  private static final List<Long> SELECTED = LongStream.rangeClosed(1, 100).boxed().toList();

  private void sample(int i, String scenario) throws Exception {
    int course = 1 + Math.floorMod(i * 17, 100), n = (i / 4) % 10;
    boolean hot = scenario.equals("hot");
    String q = hot ? "队列容量" : "Lab" + course + "Unit" + n;
    var answer =
        post(
                "assistant",
                Map.of("mode", "TEXT", "strategy", "WORKFLOW", "mediaIds", SELECTED, "query", q))
            .get("answer");
    var hits = answer.get("hits");
    assertFalse(hits.isEmpty());
    var first = hits.get(0);
    if (hot) assertTrue(first.path("quote").asText().contains(q));
    else assertEquals(course + ":v" + course + ":s" + n, first.path("id").asText());
    if (scenario.equals("answerAndPlay")) {
      var data =
          post(
              "play",
              Map.of(
                  "mediaIds",
                  SELECTED,
                  "mediaId",
                  course,
                  "version",
                  "v" + course,
                  "segmentId",
                  "s" + n));
      var rows = data.get("segments");
      assertTrue(rows.size() <= 7 && data.path("partial").asBoolean());
      assertEquals(first.get("id"), rows.get(Math.min(n, 3)).get("id"));
    }
  }

  private record Metric(
      String scenario,
      int threads,
      int count,
      int failures,
      double flowsPerSecond,
      double p50Ms,
      double p95Ms,
      double p99Ms) {}

  private Metric bench(String scenario, int threads, int count) throws Exception {
    for (int i = 0; i < 10; i++) sample(i, scenario);
    var times = new double[count];
    var failures = new AtomicInteger();
    var barrier = new CyclicBarrier(threads + 1);
    double seconds;
    try (var pool = Executors.newFixedThreadPool(threads)) {
      var futures = new ArrayList<Future<?>>();
      for (int t = 0; t < threads; t++) {
        final int start = t;
        futures.add(
            pool.submit(
                () -> {
                  barrier.await(15, TimeUnit.SECONDS);
                  for (int i = start; i < count; i += threads) {
                    long began = System.nanoTime();
                    try {
                      sample(i, scenario);
                    } catch (Exception | AssertionError e) {
                      failures.incrementAndGet();
                    }
                    times[i] = (System.nanoTime() - began) / 1e6;
                  }
                  return null;
                }));
      }
      long began = System.nanoTime();
      barrier.await(15, TimeUnit.SECONDS);
      for (var f : futures) f.get(150, TimeUnit.SECONDS);
      seconds = (System.nanoTime() - began) / 1e9;
    }
    Arrays.sort(times);
    return new Metric(
        scenario,
        threads,
        count,
        failures.get(),
        count / seconds,
        times[(int) Math.ceil(count * .5) - 1],
        times[(int) Math.ceil(count * .95) - 1],
        times[(int) Math.ceil(count * .99) - 1]);
  }

  @Test
  void benchmark() throws Exception {
    var conf = new HikariConfig();
    conf.setJdbcUrl(
        "jdbc:mysql://127.0.0.1:"
            + System.getenv("FW16_HTTP_PORT")
            + "/framewise_http_ci?allowPublicKeyRetrieval=true&useSSL=false&rewriteBatchedStatements=true");
    conf.setUsername(System.getenv().getOrDefault("DOVIDEO_IT_USER", "root"));
    conf.setPassword(System.getenv("DOVIDEO_IT_PASSWORD"));
    conf.setMaximumPoolSize(12);
    try (var ds = new HikariDataSource(conf);
        var ctx = new AnnotationConfigWebApplicationContext()) {
      var db = new JdbcTemplate(ds);
      assertEquals("framewise_http_ci", db.queryForObject("SELECT DATABASE()", String.class));
      assertEquals(
          0,
          db.queryForObject(
              "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=database()",
              Integer.class));
      Flyway.configure().dataSource(ds).load().migrate();
      var media = mock(MediaService.class);
      var file = new MediaFile();
      file.setFilePath("mock");
      when(media.requireOwnedMedia(anyLong(), eq(1L))).thenReturn(file);
      when(media.readableSource("mock")).thenReturn("http://127.0.0.1/fixture");
      var catalog = new BrainCatalog(db, media, json, "local", "1");
      var search = new BrainSearch(null, directory.toString(), 4000, .55);
      var query = new BrainQuery(catalog, search, null, null, null);
      try {
        BrainLoadTest.seed(db, search, catalog);
        var assistant = new BrainAssistant(catalog, query, search, null);
        var controller = new BrainController(catalog, query, assistant);
        ctx.register(DelegatingWebMvcConfiguration.class);
        ctx.addBeanFactoryPostProcessor(
            factory -> factory.registerSingleton("brainController", controller));
        var dispatcher =
            new DispatcherServlet(ctx) {
              @Override
              protected void doService(HttpServletRequest req, HttpServletResponse res)
                  throws Exception {
                req.setAttribute(AuthService.REQUEST_USER_ID, 1L);
                super.doService(req, res);
              }
            };
        var factory = new UndertowServletWebServerFactory(0);
        factory.setAddress(InetAddress.getByName("127.0.0.1"));
        var server =
            factory.getWebServer(
                sc -> {
                  var mvc = sc.addServlet("mvc", dispatcher);
                  mvc.setLoadOnStartup(1);
                  mvc.addMapping("/");
                });
        try {
          server.start();
          url = "http://127.0.0.1:" + server.getPort() + "/analysis/kb/1/";
          var timeline =
              post(
                  "play",
                  Map.of(
                      "mediaIds",
                      SELECTED,
                      "mediaId",
                      1,
                      "version",
                      "v1",
                      "segmentId",
                      "s0",
                      "refs",
                      List.of("s0", "s9")));
          assertEquals(5, timeline.path("segments").size());
          assertEquals(
              10,
              post("play", Map.of("mediaIds", SELECTED, "mediaId", 1, "version", "v1"))
                  .path("segments")
                  .size());
          var results = new ArrayList<Metric>();
          for (String scenario : List.of("exact", "hot", "answerAndPlay")) {
            var result = bench(scenario, 8, 200);
            results.add(result);
            json.writerWithDefaultPrettyPrinter()
                .writeValue(Path.of(System.getenv("FW16_HTTP_OUT")).toFile(), results);
            assertEquals(0, result.failures);
          }
        } finally {
          server.stop();
        }
      } finally {
        query.close();
        search.close();
      }
    }
  }
}
