package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoContext.VideoSegment;
import com.example.server.utils.MediaProcessRunner;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.OcrUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

class FrameVisionTest {
  private final ObjectMapper json = new ObjectMapper();
  private final AgentTelemetry telemetry = mock(AgentTelemetry.class);
  private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
  private HttpServer server;
  private String base;
  private volatile int status = 200;
  private volatile int delay = 0;
  private volatile String reply =
      "{\"choices\":[{\"message\":{\"content\":\"蓝色三角形位于左上角\"},\"finish_reason\":\"stop\"}],\"usage\":{\"total_tokens\":65}}";
  @TempDir Path dir;

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          try (exchange) {
            if (!"Bearer fake".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
              exchange.sendResponseHeaders(401, -1);
              return;
            }
            requests.add(json.readTree(exchange.getRequestBody()));
            if (delay > 0) {
              try {
                Thread.sleep(delay);
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
              }
            }
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
          }
        });
    server.start();
    base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/";
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private FrameVision service(int limit, long timeout) {
    return new FrameVision(
        json, telemetry, true, base, "fake", "test-model", limit, timeout, 4000, 96);
  }

  private static Path frame(Path path, Color color) throws Exception {
    var image = new BufferedImage(1000, 300, BufferedImage.TYPE_INT_RGB);
    var g = image.createGraphics();
    try {
      g.setColor(color);
      g.fillRect(0, 0, 1000, 300);
    } finally {
      g.dispose();
    }
    ImageIO.write(image, "jpg", path.toFile());
    return path;
  }

  private static VideoContext raw() {
    return new VideoContext(
        "private-video-path",
        "sensitive goal",
        List.of(new VideoSegment(2000, 6000, "原始讲述", List.of("原始字幕"), List.of())));
  }

  @Test
  void disabledOrIncompleteConfigurationAndLegacyCheckpoints() throws Exception {
    assertNull(
        new FrameVision(json, telemetry, false, base, "fake", "test-model", 2, 1500, 3000, 90)
            .start("t"));
    assertNull(
        new FrameVision(json, telemetry, true, base, "", "test-model", 2, 1500, 3000, 90)
            .start("t"));
    assertNull(
        new FrameVision(
                json,
                telemetry,
                true,
                "http://example.invalid/v1",
                "fake",
                "test-model",
                2,
                1500,
                3000,
                90)
            .start("t"));
    assertNull(service(0, 1500).start("t"));
    var old =
        json.readValue(
            """
        {"startMs":0,"endMs":1000,"transcript":"旧转写","ocrTexts":["原始字幕"],"evidenceFrames":[]}
        """,
            VideoSegment.class);
    assertEquals("", old.visionDescription());
    assertThrows(
        IllegalArgumentException.class,
        () -> new VideoSegment(0, 1000, "字幕", List.of(), List.of(), "生成描述"));
    assertTrue(requests.isEmpty());
  }

  @Test
  void samplesDistributedFramesWithinLimitsAndKeepsModalitiesSeparate() throws Exception {
    var batch = service(2, 3000).start("trace");
    var a = frame(dir.resolve("a.jpg"), Color.RED);
    var b = frame(dir.resolve("b.jpg"), Color.BLUE);
    batch.sample(List.of(a, a, b), List.of(100L, 2500L, 9700L), 10000);
    VideoContext output = batch.append(raw());
    assertEquals(2, requests.size());
    assertEquals(
        List.of(100L, 2000L, 9700L),
        output.segments().stream().map(VideoSegment::startMs).toList());
    assertEquals(10000, output.segments().getLast().endMs());
    assertEquals(raw().segments().getFirst(), output.segments().get(1));
    assertEquals("原始讲述", output.transcriptText());
    var generated = output.segments().getFirst();
    assertEquals("蓝色三角形位于左上角", generated.visionDescription());
    assertTrue(generated.transcript().isBlank());
    assertTrue(generated.ocrTexts().isEmpty());
    JsonNode request = requests.getFirst();
    assertEquals("test-model", request.path("model").asText());
    assertEquals(96, request.path("max_tokens").asInt());
    assertFalse(request.toString().contains("private-video-path"));
    assertFalse(request.toString().contains("sensitive goal"));
    assertFalse(request.toString().contains("原始讲述"));
    String data = request.at("/messages/0/content/1/image_url/url").asText();
    assertTrue(data.startsWith("data:image/jpeg;base64,"));
    var image =
        ImageIO.read(
            new ByteArrayInputStream(
                Base64.getDecoder().decode(data.substring(data.indexOf(',') + 1))));
    assertEquals(768, image.getWidth());
    verify(telemetry, times(2)).increment("trace", "visionTokensReported", 65L);
  }

  @Test
  void excludesMissingTimestampsDuplicateImagesAndAbstention() throws Exception {
    var photo = frame(dir.resolve("img.jpg"), Color.YELLOW);
    var batch = service(6, 2000).start("t");
    batch.sample(List.of(photo, photo, photo, photo), List.of(-1L, 1200L, 2500L, 9000L), 9000);
    reply = "{\"choices\":[{\"message\":{\"content\":\"NONE\"}}]}";
    assertEquals(raw(), batch.append(raw()));
    assertEquals(1, requests.size());
  }

  @Test
  void serviceFailureStopsFurtherCallsWithoutLosingTheLiteralContext() throws Exception {
    var batch = service(6, 3000).start("t");
    batch.sample(
        List.of(frame(dir.resolve("a.jpg"), Color.RED), frame(dir.resolve("b.jpg"), Color.GREEN)),
        List.of(0L, 1000L),
        8000);
    status = 429;
    assertEquals(raw(), batch.append(raw()));
    assertEquals(1, requests.size());
    verify(telemetry).increment("t", "visionFailures", 1);
  }

  @Test
  void slowOrMalformedServicePreservesText() throws Exception {
    for (int timeout : List.of(2000, 100)) {
      var batch = service(1, timeout).start("t");
      batch.sample(List.of(frame(dir.resolve("a.jpg"), Color.RED)), List.of(0L), 8000);
      reply =
          timeout == 100
              ? "{\"choices\":[{\"message\":{\"content\":\"超时结果不得进入片段\"}}]}"
              : "unstructured response";
      delay = timeout == 100 ? 800 : 0;
      assertEquals(raw(), batch.append(raw()));
    }
    verify(telemetry, times(2)).increment("t", "visionFailures", 1);
  }

  @Test
  void freshFramesAreUsedOnceAndCachedTextOnlyNeedsBoundedResampling() throws Exception {
    var runner = mock(MediaProcessRunner.class);
    var store = mock(MinioUtils.class);
    var pool = mock(ThreadPoolTaskExecutor.class);
    var ocr = mock(OcrUtils.class);
    when(store.readableSource(anyString())).thenReturn("synthetic");
    when(runner.probe("synthetic")).thenReturn(new MediaProcessRunner.Metadata(12_000L, false));
    when(ocr.recognize(any())).thenReturn("");
    doAnswer(
            i -> {
              i.<Runnable>getArgument(0).run();
              return null;
            })
        .when(pool)
        .execute(any(Runnable.class));
    doAnswer(
            i -> {
              List<String> args = i.getArgument(0);
              frame(Path.of(args.getLast().replace("%06d", "000001")), Color.CYAN);
              Files.writeString(i.getArgument(1, Path.class), "[showinfo] n: 0 pts_time:1.5\n");
              return null;
            })
        .when(runner)
        .ffmpeg(anyList(), any(Path.class), any());
    var contexts =
        new VideoContextService(
            mock(SegmentedTranscriptionService.class),
            ocr,
            store,
            pool,
            pool,
            telemetry,
            new MediaWorkspaceBudget(0, 5),
            runner,
            service(2, 3000));
    var batch = contexts.libraryFrames("trace");
    var literal = contexts.recover("fake-path", "索引", "trace", null, batch);
    assertTrue(literal.segments().isEmpty());
    assertTrue(requests.isEmpty());
    var first = contexts.describeLibrary(literal, batch, "trace");
    assertEquals(1500, first.segments().getFirst().startMs());
    assertEquals(1, requests.size());
    verify(runner, times(1)).ffmpeg(anyList(), any(Path.class), any());
    var second = contexts.describeLibrary(raw(), contexts.libraryFrames("cache"), "cache");
    assertEquals(2, second.segments().size());
    verify(runner, times(2)).ffmpeg(anyList(), any(Path.class), any());
    verify(ocr, times(1)).recognize(any());
  }
}
