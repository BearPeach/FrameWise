package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;

import com.example.server.dto.VideoContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "FW16_ONLINE", matches = "yes")
class FrameVisionOnlineTest {
  @Test
  void diagram() throws Exception {
    var out = Path.of(System.getenv("FW16_OUT"));
    Files.createFile(out.resolve("vision.once"));
    var input = out.resolve("diagram.png");
    // Test-only single slide. Never read a user-provided image.
    var slide = new BufferedImage(672, 392, BufferedImage.TYPE_INT_RGB);
    var g = slide.createGraphics();
    try {
      g.setColor(Color.WHITE);
      g.fillRect(0, 0, 672, 392);
      g.setColor(new Color(31, 101, 210));
      g.fillRoundRect(30, 150, 142, 90, 20, 20);
      g.setColor(new Color(247, 153, 33));
      for (int i = 0; i < 3; i++) g.fillRect(260 + i * 52, 157, 44, 76);
      g.setColor(new Color(37, 151, 92));
      g.fillOval(506, 130, 130, 130);
      g.setColor(Color.BLACK);
      for (int x : List.of(180, 424)) {
        g.fillRect(x, 191, 52, 8);
        g.fillPolygon(new int[] {x + 52, x + 52, x + 73}, new int[] {180, 210, 195}, 3);
      }
    } finally {
      g.dispose();
    }
    ImageIO.write(slide, "png", input.toFile());
    var json = new ObjectMapper();
    var metrics = new AgentTelemetry(null, json, null);
    var result = new LinkedHashMap<String, Object>();
    for (String model : List.of("Qwen/Qwen3-VL-8B-Instruct", "Qwen/Qwen2.5-VL-72B-Instruct")) {
      var service =
          new FrameVision(
              json,
              metrics,
              true,
              "https://api.siliconflow.cn/v1",
              System.getenv("SILICONFLOW_API_KEY"),
              model,
              1,
              20000,
              21000,
              180);
      var batch = service.start(null);
      batch.sample(List.of(input), List.of(1234L), 9000L);
      assertFalse(batch.empty());
      var ctx =
          batch.append(
              new VideoContext(
                  "synthetic",
                  "",
                  List.of(new VideoContext.VideoSegment(0, 9000, "合成示意图", null, null))));
      var descriptions =
          ctx.segments().stream()
              .map(VideoContext.VideoSegment::visionDescription)
              .filter(s -> !s.isBlank())
              .toList();
      result.put(model, descriptions);
      json.writeValue(out.resolve("vision.json").toFile(), result);
      if (!descriptions.isEmpty()) return;
    }
    fail("No usable visual output");
  }
}
