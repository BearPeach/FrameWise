package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

/** Replay privately annotated, cached segments. Never put questions or quotes in the report. */
@EnabledIfEnvironmentVariable(named = "FW_LOCAL_REPLAY", matches = "1")
class LocalReplayTest {
  record Segment(long startMs, long endMs, String transcript, List<String> ocrTexts) {}

  record Check(String query, Long startMs, String source, String contains) {}

  record Fixture(List<Segment> segments, List<Check> cases) {}

  record Row(int ordinal, boolean answerable, boolean refused, int rank) {}

  record Score(
      int clips,
      long positive,
      long top1,
      long top5,
      long falseRefusal,
      long negative,
      long correctRefusal,
      List<Row> rows) {}

  @TempDir Path dir;

  @Test
  void localReplay() throws Exception {
    var json = new ObjectMapper();
    String file = System.getProperty("fw.replay", "");
    String input =
        file.isBlank() ? System.getenv("FW_REPLAY_DATA") : Files.readString(Path.of(file));
    assertNotNull(input);
    Fixture data = json.readValue(input, Fixture.class);
    assertFalse(data.segments.isEmpty());
    assertFalse(data.cases.isEmpty());
    var pieces = new ArrayList<Evidence>();
    for (var segment : data.segments) {
      int i = pieces.size();
      assertTrue(segment.startMs >= 0 && segment.endMs > segment.startMs);
      pieces.add(
          new Evidence(
              "1:local:s" + i,
              1,
              "本地样本",
              "local",
              "s" + i,
              segment.startMs,
              segment.endMs,
              "ASR",
              segment.transcript,
              segment.transcript,
              segment.ocrTexts,
              "1:local:c" + i / 5));
    }
    var catalog = mock(BrainCatalog.class);
    var ids = List.of(1L);
    when(catalog.scope(1, 1, ids)).thenAnswer(call -> new Scope(1, 1, Map.of(1L, "local"), pieces));
    var engine = new BrainSearch(null, dir.toString(), 4000, .55);
    var query = new BrainQuery(catalog, engine, null, null, null);
    var assistant = new BrainAssistant(catalog, query, engine, null);
    var scores = new ArrayList<Row>();
    try {
      engine.indexText(pieces);
      for (var c : data.cases) {
        boolean positive = c.startMs != null;
        if (positive) {
          assertTrue(Set.of("ASR", "OCR").contains(c.source) && !c.contains.isBlank());
          assertTrue(
              pieces.stream()
                  .anyMatch(
                      p ->
                          p.startMs() == c.startMs
                              && (c.source.equals("ASR")
                                  ? p.transcript().contains(c.contains)
                                  : p.ocrTexts().stream().anyMatch(s -> s.contains(c.contains)))),
              "Check label " + scores.size());
        } else assertTrue(c.source == null && c.contains == null);
        var req =
            new AssistantRequest(
                ids, c.query, "TEXT", false, false, "WORKFLOW", false, List.of(), "");
        var reply = assistant.ask(1, 1, req).answer();
        assertTrue(
            reply.warnings().stream()
                .noneMatch(s -> s.contains("超时") || s.contains("暂不可用") || s.contains("已取消")));
        boolean refusal =
            reply.hits().isEmpty()
                && reply.claims().stream().anyMatch(cl -> cl.kind().equals("REFUSAL"))
                && reply.claims().stream().allMatch(cl -> cl.evidenceIds().isEmpty());
        int rank = 0;
        for (int j = 0; positive && j < reply.hits().size(); j++) {
          var hit = reply.hits().get(j).evidence();
          if (hit.startMs() == c.startMs
              && hit.source().equals(c.source)
              && hit.quote().contains(c.contains)) {
            rank = j + 1;
            break;
          }
        }
        scores.add(new Row(scores.size() + 1, positive, refusal, rank));
      }
    } finally {
      query.close();
      engine.close();
    }
    long positives = scores.stream().filter(Row::answerable).count();
    var score =
        new Score(
            pieces.size(),
            positives,
            scores.stream().filter(r -> r.rank == 1).count(),
            scores.stream().filter(r -> r.rank > 0 && r.rank <= 5).count(),
            scores.stream().filter(r -> r.answerable && r.refused).count(),
            scores.size() - positives,
            scores.stream().filter(r -> !r.answerable && r.refused).count(),
            scores);
    json.writerWithDefaultPrettyPrinter()
        .writeValue(Path.of("target/local-replay.json").toFile(), score);
  }
}
