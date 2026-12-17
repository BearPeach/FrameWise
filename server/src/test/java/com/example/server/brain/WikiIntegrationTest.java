package com.example.server.brain;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.VideoContext;
import com.example.server.entity.MediaFile;
import com.example.server.service.MediaService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.stream.LongStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Opt-in only. The runner must provide a fresh, dedicated database. No cleanup touches other data.
 */
@EnabledIfEnvironmentVariable(named = "VB_WIKI_IT_PORT", matches = "[0-9]{1,5}")
class WikiIntegrationTest {
  private static final long OWNER = 7, OTHER = 8, A = 1, B = 2, C = 3;
  private static final String DATABASE = "videobrain_wiki_ci";
  private final ObjectMapper json = new ObjectMapper();
  private final MediaService media = mock(MediaService.class);
  private JdbcTemplate db;
  private TransactionTemplate tx;
  private final java.util.List<java.util.Set<Long>> segmentReads = new java.util.ArrayList<>();
  private BrainCatalog catalog;
  private BrainWiki wiki;
  private long library, shared, foreign;

  @Test
  void wholeLibraryWikiTracksCurrentMembershipAndMediaVersions() {
    int port = Integer.parseInt(System.getenv("VB_WIKI_IT_PORT"));
    assertTrue(port > 0 && port <= 65535);
    var ds =
        new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:"
                + port
                + "/"
                + DATABASE
                + "?allowPublicKeyRetrieval=true&useSSL=false",
            System.getenv().getOrDefault("DOVIDEO_IT_USER", "root"),
            System.getenv("DOVIDEO_IT_PASSWORD"));
    db = new JdbcTemplate(ds);
    assertEquals(DATABASE, db.queryForObject("SELECT DATABASE()", String.class));
    assertEquals(
        0,
        db.queryForObject(
            "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=database()",
            Integer.class),
        "Wiki integration tests require an empty database");
    Flyway.configure().dataSource(ds).load().migrate();
    tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    catalog =
        new BrainCatalog(db, media, json, "fixture", "1") {
          @Override
          List<Brain.Evidence> segments(Map<Long, String> selected) {
            if (!selected.isEmpty()) segmentReads.add(java.util.Set.copyOf(selected.keySet()));
            return super.segments(selected);
          }
        };
    // Production injects a Spring proxy for the transactional catalog. Fields live on the target.
    var factory = new ProxyFactory(catalog);
    factory.setProxyTargetClass(true);
    var proxy = (BrainCatalog) factory.getProxy();
    wiki = new BrainWiki(proxy, db, json, tx);
    tx.executeWithoutResult(status -> seedCourses());
    checkBatchAndGraph();
    checkWholeLibraryAndIsolation();
    checkRevocationAndReindex();
    checkIncrementalReads();
    checkQueue();
    wiki.stop();
  }

  private void checkQueue() {
    catalog.rename(OWNER, shared, "第一次改名");
    catalog.rename(OWNER, shared, "最终名称");
    assertEquals(
        1,
        db.queryForObject(
            "SELECT COUNT(*) FROM vb_wiki_refresh WHERE kb_id=?", Integer.class, shared));
    db.update("UPDATE vb_wiki_refresh SET due=NOW(3) WHERE kb_id=?", shared);
    wiki.drain();
    org.awaitility.Awaitility.await()
        .atMost(java.time.Duration.ofSeconds(10))
        .until(
            () ->
                db.queryForObject(
                        "SELECT COUNT(*) FROM vb_wiki_refresh WHERE kb_id=?", Integer.class, shared)
                    == 0);
    // Assert publication without invoking a Wiki read, which itself can repair a miss.
    assertTrue(
        db.queryForObject(
                "SELECT body FROM vb_wiki_page WHERE kb_id=? AND page_id='index'",
                String.class,
                shared)
            .contains("最终名称"));
  }

  private void checkBatchAndGraph() {
    assertEquals(2, catalog.list(OWNER).size());
    var scope = catalog.scope(OWNER, library, List.of(A, B, C));
    assertTrue(scope.evidence().isEmpty());
    var graph = new BrainGraph(db, tx, json, mock(GraphModel.class), mock(GraphNeo.class));
    var result = graph.explore(scope, "Semaphore 和 CAS 有什么关系");
    assertEquals(1, result.paths().size(), result.warnings().toString());
    assertEquals(
        List.of(A + ":" + version(A) + ":s0", B + ":" + version(B) + ":s0"),
        result.paths().getFirst().evidenceIds());
    assertTrue(scope.evidence().stream().noneMatch(e -> e.segmentId().equals("s1")));
    assertEquals(
        3,
        db.queryForObject(
            "SELECT COUNT(*) FROM vb_graph_source WHERE kb_id=? AND topology IS NOT NULL",
            Integer.class,
            library));
    tx.executeWithoutResult(
        status -> {
          db.update("UPDATE vb_graph_source SET facts='not-json' WHERE kb_id=?", library);
          var projected =
              graph.explore(
                  catalog.scope(OWNER, library, List.of(A, B, C)), "Semaphore 和 CAS 有什么关系");
          assertEquals(result.paths(), projected.paths());
          status.setRollbackOnly();
        });
    var fresh = catalog.scope(OWNER, library, List.of(A, B, C));
    fresh
        .window()
        .load(
            List.of(
                A + ":" + version(A) + ":c0",
                B + ":" + version(B) + ":c0",
                C + ":" + version(B) + ":c0"),
            'c');
    assertEquals(3, fresh.evidence().size());
    assertTrue(fresh.evidence().stream().noneMatch(e -> e.mediaId() == C));
    var old = fresh.versions().get(A);
    tx.executeWithoutResult(
        status -> {
          db.update("UPDATE vb_document SET version=UUID() WHERE media_id=?", A);
          var rows = catalog.segments(Map.of(A, version(A), B, old));
          assertTrue(rows.isEmpty());
          assertThrows(IllegalArgumentException.class, () -> catalog.verify(fresh));
          status.setRollbackOnly();
        });
  }

  private void checkIncrementalReads() {
    wiki.graph(OWNER, shared);
    segmentReads.clear();
    db.update("UPDATE media_files SET filename='new-archive.mp4' WHERE id=101");
    var delta = wiki.graph(OWNER, shared);
    assertEquals(List.of(java.util.Set.of(101L)), segmentReads);
    assertTrue(delta.nodes().stream().anyMatch(n -> n.title().equals("new-archive")));
    segmentReads.clear();
    catalog.rename(OWNER, shared, "新目录");
    assertEquals("新目录", wiki.page(OWNER, shared, "index").page().title());
    assertTrue(segmentReads.isEmpty());
    catalog.remove(OWNER, shared, 101L);
    assertTrue(wiki.search(OWNER, shared, "ArchiveMarker").isEmpty());
    assertTrue(segmentReads.isEmpty());
    var incremental = wiki.graph(OWNER, shared);
    db.update("DELETE FROM vb_wiki_state WHERE kb_id=?", shared);
    db.update("DELETE FROM vb_wiki_source WHERE kb_id=?", shared);
    var clean = wiki.graph(OWNER, shared);
    assertEquals(incremental, clean);
    assertEquals(1, segmentReads.size());
    assertEquals(100, segmentReads.getFirst().size());
  }

  private void seedCourses() {
    library = catalog.create(OWNER, "并发原理").id();
    shared = catalog.create(OWNER, "全部课程").id();
    foreign = catalog.create(OTHER, "全部课程").id();
    for (long id = 1; id <= 102; id++) {
      String path = "fixture-" + id;
      db.update(
          """
          INSERT INTO media_files(id,user_id,filename,status,file_path)
          VALUES(?,?,?,'COMPLETED',?)
          """,
          id,
          id == 102 ? OTHER : OWNER,
          path + ".mp4",
          path);
      if (id == A || id == B) {
        var file = new MediaFile();
        file.setId(id);
        file.setFilePath(path);
        when(media.requireOwnedMedia(id, OWNER)).thenReturn(file);
        when(media.readableSource(path)).thenReturn("stream-" + id);
      }
    }
    catalog.add(OWNER, library, List.of(A, B, C));
    catalog.add(OWNER, shared, LongStream.rangeClosed(1, 100).boxed().toList());
    catalog.add(OWNER, shared, List.of(101L));
    catalog.add(OTHER, foreign, List.of(102L));
    for (long id = 1; id <= 102; id++) {
      String text =
          switch ((int) id) {
            case 1 -> "Semaphore 的内部同步器基于 AQS。";
            case 2 -> "AQS 使用 CAS 更新同步状态。";
            case 3 -> "本讲介绍 AQS 和 CAS。";
            case 101 -> "ArchiveMarker 使用 HTTP。";
            case 102 -> "PrivateMarker 使用 TLS。";
            default -> "第" + id + "节补充材料。";
          };
      persist(id, text);
      if (id <= C) publish(library, id);
      if (id <= C || id >= 101) publish(id == 102 ? foreign : shared, id);
    }
    db.update("UPDATE vb_job SET state='READY'");
  }

  private void persist(long id, String text) {
    var segment = new VideoContext.VideoSegment(10_000, 20_000, text, List.of(), List.of());
    var next = new VideoContext.VideoSegment(20_000, 30_000, "补充阅读材料。", List.of(), List.of());
    catalog.persist(
        id,
        version(id),
        new VideoContext("fixture-" + id, "", id == B ? List.of(segment, next) : List.of(segment)));
  }

  private String version(long id) {
    return db.queryForObject("SELECT version FROM vb_document WHERE media_id=?", String.class, id);
  }

  private String generation(long kb, long id) {
    return db.queryForObject(
        "SELECT generation FROM vb_member WHERE kb_id=? AND media_id=?", String.class, kb, id);
  }

  private void publish(long kb, long id) {
    stage(kb, id);
    markReady(kb, id);
  }

  private void stage(long kb, long id) {
    String version = version(id);
    String batch = generation(kb, id);
    var facts = GraphFacts.extract(id, catalog.segments(id, version), Map.of());
    assertFalse(facts.isEmpty());
    db.update(
        """
        INSERT INTO vb_graph_source(kb_id,media_id,version,generation,revision,facts)
        VALUES(?,?,?,?,?,?)
        """,
        kb,
        id,
        version,
        batch,
        BrainCatalog.GRAPH_REV,
        json.valueToTree(facts).toString());
  }

  private void markReady(long kb, long id) {
    db.update(
        """
        UPDATE vb_job SET state='READY' WHERE kb_id=? AND media_id=? AND version=?
          AND generation=? AND branch='GRAPH'
        """,
        kb,
        id,
        version(id),
        generation(kb, id));
  }

  private void checkWholeLibraryAndIsolation() {
    var ids = LongStream.rangeClosed(1, 101).boxed().toList();
    assertThrows(IllegalArgumentException.class, () -> BrainCatalog.selection(ids));
    var all = wiki.graph(OWNER, shared);
    assertEquals(101, all.nodes().stream().filter(n -> n.type().equals("COURSE")).count());
    assertTrue(all.nodes().stream().anyMatch(n -> n.id().equals("course-101")));
    assertFalse(wiki.search(OWNER, shared, "ArchiveMarker").isEmpty());
    assertTrue(wiki.search(OWNER, library, "ArchiveMarker").isEmpty());
    assertThrows(NoSuchElementException.class, () -> wiki.page(OWNER, library, "course-101"));

    assertFalse(wiki.search(OTHER, foreign, "PrivateMarker").isEmpty());
    assertTrue(wiki.search(OWNER, shared, "PrivateMarker").isEmpty());
    assertThrows(NoSuchElementException.class, () -> wiki.graph(OTHER, library));
    assertThrows(NoSuchElementException.class, () -> wiki.page(OTHER, library, "course-1"));
    assertThrows(NoSuchElementException.class, () -> wiki.search(OTHER, library, "AQS"));
    assertThrows(NoSuchElementException.class, () -> wiki.graph(OWNER, foreign));
    assertThrows(NoSuchElementException.class, () -> wiki.page(OWNER, library, "course-102"));
  }

  private static List<Wiki.Citation> citations(Wiki.Article article) {
    return article.page().blocks().stream().flatMap(b -> b.citations().stream()).toList();
  }

  private static List<Brain.Evidence> direct(Wiki.Article article) {
    return citations(article).stream()
        .filter(c -> c.role().equals("DIRECT"))
        .map(Wiki.Citation::evidence)
        .toList();
  }

  private Brain.Playback play(long kb, Brain.Evidence e) {
    return catalog.play(OWNER, kb, List.of(e.mediaId()), e.mediaId(), e.version(), e.segmentId());
  }

  private Brain.Playback playCitation(Wiki.Article article, Brain.Evidence e) {
    return wiki.play(
        OWNER,
        library,
        article.page().id(),
        article.version(),
        e.mediaId(),
        e.version(),
        e.segmentId());
  }

  private void checkRevocationAndReindex() {
    var initial = wiki.graph(OWNER, library);
    assertEquals(initial, wiki.graph(OWNER, library));
    assertEquals(
        initial.nodes().size(), initial.nodes().stream().map(Wiki.Node::id).distinct().count());
    var aqs =
        initial.nodes().stream()
            .filter(
                n ->
                    n.type().equals("CONCEPT")
                        && n.aliases().contains("AbstractQueuedSynchronizer"))
            .findFirst()
            .orElseThrow();
    assertTrue(wiki.search(OWNER, library, "AbstractQueuedSynchronizer").contains(aqs.id()));
    var concept = wiki.page(OWNER, library, aqs.id());
    assertEquals(initial.version(), concept.version());
    assertEquals(concept, wiki.page(OWNER, library, aqs.id()));
    assertFalse(concept.backlinks().isEmpty());
    for (var link : concept.backlinks()) {
      assertTrue(
          initial.nodes().stream()
              .anyMatch(n -> n.id().equals(link) && n.links().contains(aqs.id())));
    }
    assertTrue(
        citations(concept).stream()
            .anyMatch(c -> c.evidence().mediaId() == C && c.role().equals("MENTION")));

    var topic =
        initial.nodes().stream().filter(n -> n.type().equals("TOPIC")).findFirst().orElseThrow();
    var article = wiki.page(OWNER, library, topic.id());
    assertTrue(article.page().blocks().stream().anyMatch(block -> block.heading().equals("跨课推断")));
    var proof = direct(article);
    assertEquals(List.of(A, B), proof.stream().map(Brain.Evidence::mediaId).toList());
    var a = proof.getFirst();
    var b = proof.getLast();
    assertEquals(a.startMs(), b.startMs());
    assertEquals(a.endMs(), b.endMs());
    assertNotEquals(a.id(), b.id());
    assertEquals("stream-1", playCitation(article, a).url());
    assertEquals("stream-2", playCitation(article, b).url());
    assertThrows(
        NoSuchElementException.class,
        () ->
            wiki.play(
                OTHER, library, topic.id(), article.version(), B, b.version(), b.segmentId()));
    // s1 is a valid timeline segment for B, but it is not cited by this topic.
    assertEquals("stream-2", catalog.play(OWNER, library, List.of(B), B, b.version(), "s1").url());
    assertThrows(
        IllegalArgumentException.class,
        () -> wiki.play(OWNER, library, topic.id(), article.version(), B, b.version(), "s1"));

    String previousBatch = generation(library, B);
    catalog.remove(OWNER, library, B);
    var removed = wiki.graph(OWNER, library);
    assertNotEquals(initial.version(), removed.version());
    assertFalse(removed.nodes().stream().anyMatch(n -> n.id().equals("course-2")));
    assertThrows(NoSuchElementException.class, () -> wiki.page(OWNER, library, "course-2"));
    assertThrows(NoSuchElementException.class, () -> play(library, b));
    assertThrows(IllegalArgumentException.class, () -> playCitation(article, b));
    assertEquals("stream-2", play(shared, b).url());
    assertTrue(
        citations(wiki.page(OWNER, shared, "course-2")).stream()
            .anyMatch(c -> c.evidence().id().equals(b.id())));
    var reduced = wiki.page(OWNER, library, aqs.id());
    assertTrue(
        citations(reduced).stream()
            .anyMatch(c -> c.evidence().mediaId() == C && c.role().equals("MENTION")));
    assertFalse(citations(reduced).stream().anyMatch(c -> c.evidence().mediaId() == B));
    assertMissingSecondStep(topic.id());

    catalog.add(OWNER, library, List.of(B));
    assertNotEquals(previousBatch, generation(library, B));
    // A delayed write from the retired membership must not restore the old conclusion.
    db.update(
        """
        INSERT INTO vb_graph_source(kb_id,media_id,version,generation,revision,facts)
        SELECT ?,media_id,version,?,revision,facts FROM vb_graph_source
        WHERE kb_id=? AND media_id=?
        """,
        library,
        previousBatch,
        shared,
        B);
    assertMissingSecondStep(topic.id());
    stage(library, B);
    // A worker can write facts before its job transitions to READY.
    assertMissingSecondStep(topic.id());
    markReady(library, B);
    var restored = wiki.page(OWNER, library, topic.id());
    assertTrue(restored.page().blocks().stream().anyMatch(block -> block.heading().equals("跨课推断")));
    assertEquals(proof, direct(restored));
    assertNotEquals(article.version(), restored.version());
    assertThrows(IllegalArgumentException.class, () -> playCitation(article, b));
    assertEquals("stream-2", playCitation(restored, direct(restored).getLast()).url());

    // Keep the old rows deliberately. Version selection must revoke them before background cleanup.
    tx.executeWithoutResult(
        status -> {
          db.update(
              "UPDATE vb_document SET version=?,context_version=NULL WHERE media_id=?",
              BrainCatalog.uid(),
              B);
          catalog.schedule(B);
          persist(B, "本讲介绍 CAS。");
          db.update(
              "UPDATE vb_job SET state='READY' WHERE branch='TEXT' AND media_id=? AND version=?",
              B,
              version(B));
          publish(library, B);
        });
    var current = wiki.page(OWNER, library, "course-2");
    assertNotEquals(restored.version(), current.version());
    assertFalse(citations(current).isEmpty());
    String latest = version(B);
    assertTrue(citations(current).stream().allMatch(c -> c.evidence().version().equals(latest)));
    assertEquals("stream-2", playCitation(current, citations(current).getFirst().evidence()).url());
    assertThrows(IllegalArgumentException.class, () -> playCitation(restored, b));
    assertThrows(IllegalArgumentException.class, () -> play(library, b));
    assertThrows(IllegalArgumentException.class, () -> play(shared, b));
    assertMissingSecondStep(topic.id());
  }

  private void assertMissingSecondStep(String topicId) {
    var article = wiki.page(OWNER, library, topicId);
    assertEquals(List.of(A), direct(article).stream().map(Brain.Evidence::mediaId).toList());
    assertTrue(
        article.page().blocks().stream().anyMatch(block -> block.heading().equals("缺少第二跳证据")));
    assertFalse(article.page().blocks().stream().anyMatch(block -> block.heading().equals("跨课推断")));
    assertTrue(
        citations(article).stream()
            .anyMatch(c -> c.evidence().mediaId() == C && c.role().equals("MENTION")));
  }
}
