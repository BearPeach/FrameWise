package com.example.server.brain;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.LongStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

/** Opt-in Java service benchmark. Fresh schema, real JDBC and Lucene, no external calls. */
@EnabledIfEnvironmentVariable(named = "FW_LOAD_PORT", matches = "[0-9]{1,5}")
class BrainLoadTest {
  @TempDir Path directory;
  private static final int COURSES = 1000, CLIPS = 10;
  private final ObjectMapper json = new ObjectMapper();

  private record Metric(
      int courses,
      int threads,
      int samples,
      int failures,
      double requestsPerSecond,
      double p50Ms,
      double p95Ms,
      double p99Ms,
      int maxLoadedSegments) {}

  private static String label(long course, int clip) {
    return "Lab" + course + "Unit" + clip;
  }

  static void seed(JdbcTemplate db, BrainSearch search, BrainCatalog catalog) {
    db.update("INSERT INTO vb_library(id,user_id,name) VALUES(1,1,'FrameWise load fixtures')");
    for (long start = 1; start <= COURSES; start += 50) {
      var files = new ArrayList<Object[]>();
      var segments = new ArrayList<Object[]>();
      for (long id = start; id < start + 50; id++) {
        files.add(new Object[] {id, "fixture-" + id + ".mp4", "test/" + id});
        for (int n = 0; n < CLIPS; n++)
          segments.add(
              new Object[] {
                id,
                "v" + id,
                n,
                n * 60000L,
                (n + 1) * 60000L,
                "并发编程课程笔记。实验编号 " + label(id, n) + " 对照线程调度、任务执行和队列容量限制。"
              });
      }
      db.batchUpdate(
          "INSERT INTO media_files(id,user_id,filename,status,file_path) VALUES(?,1,?,'COMPLETED',?)",
          files);
      db.batchUpdate(
          "INSERT INTO vb_segment(media_id,version,ordinal,start_ms,end_ms,transcript,ocr) VALUES(?,?,?,?,?,?,'[]')",
          segments);
    }
    db.update("INSERT INTO vb_member SELECT 1,id,UUID() FROM media_files");
    db.update(
        "INSERT INTO vb_document(media_id,version,context_version) SELECT id,CONCAT('v',id),'test' FROM media_files");
    db.update(
        "INSERT INTO vb_job(kb_id,media_id,version,generation,branch,config_rev,state) SELECT 0,media_id,version,'','TEXT','1','READY' FROM vb_document");
    for (long start = 1; start <= COURSES; start += 50) {
      var versions = new LinkedHashMap<Long, String>();
      for (long id = start; id < start + 50; id++) versions.put(id, "v" + id);
      var grouped = new LinkedHashMap<Long, List<Brain.Evidence>>();
      for (var e : catalog.segments(versions))
        grouped.computeIfAbsent(e.mediaId(), k -> new ArrayList<>()).add(e);
      grouped.values().forEach(search::indexText);
    }
  }

  private int query(BrainCatalog catalog, BrainSearch search, int index, int size) {
    long start = 1 + (index * 37L) % (COURSES - size + 1);
    long expected = start + (index * 31L) % size;
    int n = (index / 3) % CLIPS;
    var selected = LongStream.range(start, start + size).boxed().toList();
    var scope = catalog.scope(1, 1, selected);
    var reply = search.search(scope, label(expected, n), "TEXT", false, Brain.Graph.empty());
    catalog.verify(scope);
    if (reply.hits().isEmpty()
        || !reply.hits().getFirst().evidence().id().equals(expected + ":v" + expected + ":s" + n))
      throw new IllegalStateException("wrong top result");
    return scope.evidence().size();
  }

  private Metric run(BrainCatalog catalog, BrainSearch search, int size, int concurrency, int count)
      throws Exception {
    var ms = new double[count];
    var loaded = new int[count];
    var failed = new java.util.concurrent.atomic.AtomicInteger();
    var barrier = new CyclicBarrier(concurrency + 1);
    var futures = new ArrayList<Future<?>>();
    double seconds;
    try (var pool = Executors.newFixedThreadPool(concurrency)) {
      for (int t = 0; t < concurrency; t++) {
        int offset = t;
        futures.add(
            pool.submit(
                () -> {
                  barrier.await(20, TimeUnit.SECONDS);
                  for (int i = offset; i < count; i += concurrency) {
                    long t0 = System.nanoTime();
                    try {
                      loaded[i] = query(catalog, search, i, size);
                    } catch (RuntimeException failure) {
                      failed.incrementAndGet();
                    }
                    ms[i] = (System.nanoTime() - t0) / 1e6;
                  }
                  return null;
                }));
      }
      long began = System.nanoTime();
      barrier.await(20, TimeUnit.SECONDS);
      for (var f : futures) f.get(120, TimeUnit.SECONDS);
      seconds = (System.nanoTime() - began) / 1e9;
    }
    Arrays.sort(ms);
    return new Metric(
        size,
        concurrency,
        count,
        failed.get(),
        count / seconds,
        ms[(int) Math.ceil(count * .50) - 1],
        ms[(int) Math.ceil(count * .95) - 1],
        ms[(int) Math.ceil(count * .99) - 1],
        Arrays.stream(loaded).max().orElseThrow());
  }

  @Test
  void benchmark() throws Exception {
    var conf = new HikariConfig();
    conf.setJdbcUrl(
        "jdbc:mysql://127.0.0.1:"
            + System.getenv("FW_LOAD_PORT")
            + "/framewise_load_ci?allowPublicKeyRetrieval=true&useSSL=false&rewriteBatchedStatements=true");
    conf.setUsername(System.getenv().getOrDefault("DOVIDEO_IT_USER", "root"));
    conf.setPassword(System.getenv("DOVIDEO_IT_PASSWORD"));
    conf.setMaximumPoolSize(12);
    try (var ds = new HikariDataSource(conf)) {
      var db = new JdbcTemplate(ds);
      assertEquals("framewise_load_ci", db.queryForObject("SELECT DATABASE()", String.class));
      assertEquals(
          0,
          db.queryForObject(
              "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=database()",
              Integer.class));
      Flyway.configure().dataSource(ds).load().migrate();
      var catalog = new BrainCatalog(db, null, json, "local", "1");
      var search = new BrainSearch(null, directory.toString(), 4000, .55);
      try {
        seed(db, search, catalog);
        assertEquals(
            COURSES * CLIPS, db.queryForObject("SELECT COUNT(*) FROM vb_segment", Integer.class));
        var metrics = new ArrayList<Metric>();
        for (int size : List.of(10, 100)) {
          for (int i = 0; i < 20; i++) assertEquals(1, query(catalog, search, i, size));
          for (int concurrency : List.of(1, 8)) {
            var sample = run(catalog, search, size, concurrency, 200);
            metrics.add(sample);
            json.writerWithDefaultPrettyPrinter()
                .writeValue(Path.of(System.getenv("FW_LOAD_OUT")).toFile(), metrics);
            assertEquals(0, sample.failures());
            assertEquals(1, sample.maxLoadedSegments());
          }
        }
      } finally {
        search.close();
      }
    }
  }
}
