package com.example.server.brain;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.brain.Brain.Evidence;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoContext.VideoSegment;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class VisionEvidenceTest {
  @TempDir Path index;
  private static final String DESCRIPTION = "蓝色三角形旁有一张流程图";
  private static final String LOOKALIKE = "{\"vision\":\"普通画面中的字面标记\"}";

  @Test
  void roundTripsTypedRowsWithoutTrustingOcrMarkers() throws Exception {
    var db = mock(JdbcTemplate.class);
    var catalog = new BrainCatalog(db, null, new ObjectMapper(), "local", "1");
    var writes = new ArrayList<Object[]>();
    when(db.batchUpdate(
            startsWith("INSERT INTO vb_segment"), org.mockito.ArgumentMatchers.<Object[]>anyList()))
        .thenAnswer(
            i -> {
              writes.addAll(i.<List<Object[]>>getArgument(1));
              return new int[writes.size()];
            });
    catalog.persist(
        1,
        "v",
        new VideoContext(
            "test",
            "",
            List.of(
                new VideoSegment(0, 1000, "讲述", List.of(), List.of()),
                new VideoSegment(0, 1000, "", List.of(LOOKALIKE), List.of()),
                new VideoSegment(1500, 4500, "", List.of(), List.of(), DESCRIPTION))));
    assertEquals(3, writes.size());
    when(db.query(
            contains("FROM vb_segment"),
            org.mockito.ArgumentMatchers.<RowMapper<Evidence>>any(),
            any(Object[].class)))
        .thenAnswer(
            i -> {
              RowMapper<Evidence> mapper = i.getArgument(1);
              var rows = new ArrayList<Evidence>();
              for (var values : writes) {
                ResultSet row = mock(ResultSet.class);
                when(row.getInt(1)).thenReturn((Integer) values[2]);
                when(row.getLong(2)).thenReturn((Long) values[3]);
                when(row.getLong(3)).thenReturn((Long) values[4]);
                when(row.getString(4)).thenReturn((String) values[5]);
                when(row.getString(5)).thenReturn((String) values[6]);
                when(row.getString(6)).thenReturn("课程");
                when(row.getLong(7)).thenReturn(1L);
                when(row.getString(8)).thenReturn("v");
                rows.add(mapper.mapRow(row, rows.size()));
              }
              return rows;
            });
    var rows = catalog.segments(1, "v");
    assertEquals(List.of("ASR", "OCR", "VISION"), rows.stream().map(Evidence::source).toList());
    assertEquals(LOOKALIKE, rows.get(1).quote());
    assertTrue(rows.getLast().text().isBlank());
    assertEquals(DESCRIPTION, rows.getLast().indexText());
    assertEquals(1500, rows.getLast().startMs());
  }

  @Test
  void lexicalHitIsPlayableButCannotBecomeAnOriginalQuoteOrWikiRelationship() {
    var vision =
        new Evidence(
            "1:v:s0",
            1,
            "演示课",
            "v",
            "s0",
            1000,
            4000,
            "VISION",
            DESCRIPTION + "。AQS 使用 CAS。",
            "",
            List.of(),
            "1:v:c0");
    var raw =
        new Evidence(
            "1:v:s1",
            1,
            "演示课",
            "v",
            "s1",
            1500,
            7000,
            "ASR",
            "本节讨论网络结构",
            "本节讨论网络结构",
            List.of(),
            "1:v:c0");
    var rows = List.of(vision, raw);
    var scope = new Brain.Scope(3, 4, Map.of(1L, "v"), rows);
    var search = new BrainSearch(mock(BrainVectorIndex.class), index.toString(), 4000, 0.55);
    try {
      search.indexText(rows);
      var answer = search.search(scope, "蓝色三角形", "TEXT", false, Brain.Graph.empty());
      assertEquals(1, answer.hits().size());
      var hit = answer.hits().getFirst().evidence();
      assertEquals("VISION", hit.source());
      assertEquals(vision.id(), hit.id());
      assertEquals(vision.startMs(), hit.startMs());
      assertTrue(answer.claims().stream().anyMatch(c -> "VISION".equals(c.kind())));
      assertFalse(answer.claims().stream().anyMatch(c -> "QUOTE".equals(c.kind())));
      assertTrue(
          search.search(scope, "网络结构", "TEXT", false, Brain.Graph.empty()).claims().stream()
              .anyMatch(c -> "QUOTE".equals(c.kind())));
    } finally {
      search.close();
    }
    var facts = GraphFacts.extract(1, rows, Map.of());
    assertTrue(facts.stream().noneMatch(f -> f.evidenceId().equals(vision.id())));
    assertTrue(BrainGraph.preview(scope, "AQS 和 CAS 有什么联系？").edges().isEmpty());
    var member = new Brain.Member(1, "演示课", "v", "READY", "READY", "READY", "");
    var pages = WikiBuilder.build("合成", List.of(new Wiki.Input(member, rows, facts)));
    assertFalse(pages.toString().contains(DESCRIPTION));
    assertTrue(pages.toString().contains("本节讨论网络结构"));
  }
}
