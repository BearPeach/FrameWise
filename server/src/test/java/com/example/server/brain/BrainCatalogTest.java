package com.example.server.brain;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.VideoContext;
import com.example.server.entity.MediaFile;
import com.example.server.service.AiService;
import com.example.server.service.MediaService;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class BrainCatalogTest {
  @Test
  void emittedSummaryNeedsInScopeIdAndLiteralQuote() {
    var sources = Map.of("in", "原文中关于队列的说明");
    var result =
        BrainQuery.grounded(
            new DeepSeekUtils.LibraryDraft(
                List.of(
                    new DeepSeekUtils.LibrarySentence("结论", "in", "关于队列"),
                    new DeepSeekUtils.LibrarySentence("越界", "out", "关于队列"),
                    new DeepSeekUtils.LibrarySentence("伪造出处", "in", "原文不存在"),
                    new DeepSeekUtils.LibrarySentence("伪造时间 01:23", "in", "关于队列"))),
            sources);
    assertEquals(
        List.of(
            new Brain.Claim(
                "结论", "SUMMARY", List.of("in"), List.of(new Brain.Quote("in", "关于队列")))),
        result);
    assertThrows(IllegalArgumentException.class, () -> BrainCatalog.selection(List.of()));
    assertThrows(IllegalArgumentException.class, () -> BrainCatalog.name("   "));
    assertEquals(Set.of(7L), BrainCatalog.selection(List.of(7L, 7L)));
  }

  @Test
  void evidenceIdentityIsNotTheTimestamp() throws Exception {
    var a =
        new Brain.Evidence(
            "9:v:s0", 9, "A", "v", "s0", 0, 1000, "ASR", "sample", "sample", List.of(), "9:v:c0");
    var b =
        new Brain.Evidence(
            "8:v:s0", 8, "B", "v", "s0", 0, 1000, "ASR", "sample", "sample", List.of(), "8:v:c0");
    assertNotEquals(a.id(), b.id());
    var json = new ObjectMapper().valueToTree(new Brain.Hit(a, 1, null, 0.01));
    assertEquals(9, json.path("mediaId").asInt());
    assertEquals(a.id(), json.path("id").asText());
    assertEquals(1, json.path("textRank").asInt());
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "VB_IT_PORT", matches = "[0-9]+")
  void membershipOutboxVersionAndIsolation() {
    String url =
        "jdbc:mysql://127.0.0.1:"
            + System.getenv("VB_IT_PORT")
            + "/videobrain_ci?allowPublicKeyRetrieval=true&useSSL=false";
    var ds =
        new DriverManagerDataSource(
            url,
            System.getenv().getOrDefault("DOVIDEO_IT_USER", "root"),
            System.getenv("DOVIDEO_IT_PASSWORD"));
    var db = new JdbcTemplate(ds);
    assertEquals(
        0,
        db.queryForObject(
            "select count(*) from information_schema.tables where table_schema=database()",
            Integer.class));
    Flyway.configure().dataSource(ds).load().migrate();
    var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    var media = mock(MediaService.class);
    var ai = mock(AiService.class);
    var search = mock(BrainSearch.class);
    var graph = mock(BrainGraph.class);
    var catalog = new BrainCatalog(db, media, new ObjectMapper(), "fixture", "1");
    var jobs = new BrainJobs(catalog, ai, media, db, tx, null, search, graph, "fixture", false);
    try {
      db.update(
          "INSERT INTO media_files(id,user_id,filename,status,file_path) VALUES(7,1,'a.mp4','COMPLETED','a'),(9,2,'x.mp4','COMPLETED','x')");
      long a = catalog.create(1, "A").id(), b = catalog.create(1, "B").id();
      catalog.rename(1, a, "first");
      assertEquals("first", catalog.list(1).getFirst().name());
      assertThrows(NoSuchElementException.class, () -> catalog.add(2, a, List.of(9L)));
      assertThrows(
          NoSuchElementException.class,
          () -> tx.executeWithoutResult(t -> catalog.add(1, a, List.of(7L, 9L))));
      assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM vb_member", Integer.class));
      catalog.add(1, a, List.of(7L, 7L));
      catalog.add(1, a, List.of(7L));
      catalog.add(1, b, List.of(7L));
      assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM vb_job", Integer.class));
      var file = new MediaFile();
      file.setId(7L);
      file.setFilePath("a");
      when(media.requireOwnedMedia(7L, 1L)).thenReturn(file);
      when(media.readableSource("a")).thenReturn("stream");
      var splitter = mock(SpeechBoundaries.class);
      jobs.boundaries(splitter);
      String speech = "Semaphore 基于 AQS。线程池复用工作线程。";
      var offsets = List.of("Semaphore 基于 AQS。".length(), speech.length());
      when(splitter.prepare(any())).thenReturn(Map.of(0, offsets));
      when(ai.contextForLibrary(file))
          .thenReturn(
              new VideoContext(
                  "a",
                  "",
                  List.of(new VideoContext.VideoSegment(0, 4000, speech, List.of("AQS"), null))));
      long textId = db.queryForObject("SELECT id FROM vb_job", Long.class);
      jobs.consume(textId);
      jobs.consume(textId);
      verify(ai, times(1)).contextForLibrary(file);
      assertEquals(4, db.queryForObject("SELECT COUNT(*) FROM vb_job", Integer.class));
      long graphId = db.queryForObject("SELECT id FROM vb_job WHERE kb_id=?", Long.class, a);
      long vectorId = db.queryForObject("SELECT id FROM vb_job WHERE branch='VECTOR'", Long.class);
      doThrow(new IllegalStateException("test outage"))
          .doNothing()
          .when(search)
          .indexVectors(any());
      jobs.consume(vectorId);
      assertEquals("PENDING", catalog.members(a, 1).getFirst().vectorStatus());
      jobs.consume(vectorId);
      assertEquals("READY", catalog.members(a, 1).getFirst().vectorStatus());
      var scope = catalog.scope(1, a, List.of(7L));
      assertTrue(scope.evidence().isEmpty());
      scope.window().load(List.of("7:" + scope.versions().get(7L) + ":c0"), 'c');
      var first = scope.evidence().getFirst();
      assertEquals(offsets, first.speechBreaks());
      assertEquals(List.of("Semaphore 基于 AQS。", "线程池复用工作线程。"), SemanticPassages.speech(first));
      assertThrows(
          NoSuchElementException.class,
          () -> catalog.play(1, a, List.of(7L), 7, first.version(), "s0", List.of("s12")));
      assertEquals(
          "stream", catalog.play(1, a, List.of(7L), 7, first.version(), first.segmentId()).url());
      assertThrows(
          IllegalArgumentException.class,
          () -> catalog.play(1, a, List.of(7L), 7, "old", first.segmentId()));
      assertThrows(NoSuchElementException.class, () -> catalog.scope(2, a, List.of(7L)));
      assertThrows(NoSuchElementException.class, () -> catalog.scope(1, a, List.of(7L, 9L)));
      catalog.remove(1, a, 7L);
      assertThrows(NoSuchElementException.class, () -> catalog.verify(scope));
      assertThrows(
          NoSuchElementException.class,
          () -> catalog.play(1, a, List.of(7L), 7, first.version(), first.segmentId()));
      var shared = catalog.scope(1, b, List.of(7L));
      shared.window().load(List.of(first.id()), 's');
      assertEquals(first.id(), shared.evidence().getFirst().id());
      catalog.add(1, a, List.of(7L));
      jobs.consume(graphId);
      verify(graph, never()).index(anyLong(), anyLong(), any(), any(), any());
      jobs.reconcile();
      assertEquals(
          2, db.queryForObject("SELECT COUNT(*) FROM vb_job WHERE branch='GRAPH'", Integer.class));
      catalog.remove(1, a, null);
      catalog.remove(1, b, null);
      jobs.reconcile();
      assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM vb_segment", Integer.class));
      assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM vb_job", Integer.class));
      assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM media_files", Integer.class));
    } finally {
      jobs.shutdown();
    }
  }
}
