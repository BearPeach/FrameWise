package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.TranscriptSegment;
import com.example.server.utils.AliyunAsrUtils;
import com.example.server.utils.MediaProcessRunner;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SpeechTimingTest {
  private static final String TIMED =
      """
    {"text":"入口有五个许可。 邮件异步发送。","segments":[
      {"start":1.30,"end":1.875,"text":"入口有五个许可。"},
      {"start":2.25,"end":4.5,"text":"邮件异步发送。"}]}
    """;
  @TempDir Path directory;

  @Test
  void preservesRealOffsetsClipsAtDurationAndKeepsFrameTextSeparate() {
    var speech = SegmentedTranscriptionService.decode(TIMED, 60000);
    assertEquals(
        List.of(
            new TranscriptSegment(61300, 61875, "入口有五个许可。"),
            new TranscriptSegment(62250, 64500, "邮件异步发送。")),
        speech);
    var merged =
        VideoContextService.merge(
            speech, List.of(new VideoContextService.FramePart(62000, "画面文字", "frame")), 64000);
    assertEquals(3, merged.size());
    assertEquals(List.of("画面文字"), merged.getFirst().ocrTexts());
    assertEquals(61300, merged.get(1).startMs());
    assertEquals(61875, merged.get(1).endMs());
    assertEquals(64000, merged.getLast().endMs());
    assertEquals("邮件异步发送。", merged.getLast().transcript());
  }

  @Test
  void incompleteOrOverlappingTimesPreserveWholeText() {
    for (String bad :
        List.of(
            TIMED.replace("2.25", "1.5"),
            TIMED.replace("4.5", "80"),
            TIMED.replace("1.30", "-1"),
            TIMED.replace("\"text\":\"邮件异步发送。\"", "\"text\":\"删掉的句子\""),
            TIMED.replace("1.875", "null"),
            "{\"text\":\"入口有五个许可。 邮件异步发送。\"}")) {
      var result = SegmentedTranscriptionService.decode(bad, 60000);
      assertEquals(List.of(new TranscriptSegment(60000, 120000, "入口有五个许可。 邮件异步发送。")), result);
    }
  }

  @Test
  void autoModeNeverAddsASecondAsrRequest() throws Exception {
    var requests = new CopyOnWriteArrayList<String>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/asr",
        exchange -> {
          try (exchange) {
            requests.add(
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = TIMED.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
          }
        });
    server.start();
    try {
      Files.writeString(directory.resolve("audio_001.mp3"), "mock audio");
      var provider =
          new AliyunAsrUtils(
              "test", "http://127.0.0.1:" + server.getAddress().getPort() + "/asr", "model");
      var worker =
          new SegmentedTranscriptionService(
              mock(org.springframework.data.redis.core.StringRedisTemplate.class),
              "test",
              provider,
              mock(AgentTelemetry.class),
              mock(MediaProcessRunner.class));
      worker.timing("auto");
      assertEquals(61300, worker.transcribe("video", directory, null).getFirst().startMs());
      assertEquals(1, requests.size());
      assertFalse(requests.getFirst().contains("verbose_json"));
      worker.timing("verbose_json");
      assertEquals(2, worker.transcribe("video", directory, null).size());
      assertEquals(2, requests.size());
      assertTrue(requests.getLast().contains("verbose_json"));
      assertTrue(requests.getLast().contains("timestamp_granularities[]"));
    } finally {
      server.stop(0);
    }
  }
}
