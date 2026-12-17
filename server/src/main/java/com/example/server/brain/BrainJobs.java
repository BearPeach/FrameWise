package com.example.server.brain;

import com.example.server.dto.VideoContext;
import com.example.server.service.AgentExecutionBudget;
import com.example.server.service.AiService;
import com.example.server.service.MediaService;
import jakarta.annotation.PreDestroy;
import java.util.*;
import java.util.concurrent.*;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** A job row is created in the membership transaction. MQ carries the row ID only. */
@Service
public class BrainJobs {
  private static final Logger log = LoggerFactory.getLogger(BrainJobs.class);
  private final BrainCatalog catalog;
  private final AiService ai;
  private final MediaService media;
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final RocketMQTemplate mq;
  private final BrainSearch search;
  private SpeechBoundaries boundaries;

  @org.springframework.beans.factory.annotation.Autowired
  void boundaries(SpeechBoundaries boundaries) {
    this.boundaries = boundaries;
  }

  private final BrainGraph graph;
  private final String topic;
  private final boolean useMq;
  private final ScheduledExecutorService renew = Executors.newSingleThreadScheduledExecutor();
  private final ExecutorService fallback =
      new ThreadPoolExecutor(
          1,
          2,
          30,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(16),
          new ThreadPoolExecutor.AbortPolicy());

  public BrainJobs(
      BrainCatalog catalog,
      AiService ai,
      MediaService media,
      JdbcTemplate db,
      TransactionTemplate tx,
      RocketMQTemplate mq,
      BrainSearch search,
      BrainGraph graph,
      @Value("${videobrain.mq.topic:videobrain-index}") String topic,
      @Value("${videobrain.mq.enabled:true}") boolean useMq) {
    this.catalog = catalog;
    this.ai = ai;
    this.media = media;
    this.db = db;
    this.tx = tx;
    this.mq = mq;
    this.search = search;
    this.graph = graph;
    this.topic = topic;
    this.useMq = useMq;
  }

  @PreDestroy
  void shutdown() {
    fallback.shutdownNow();
    renew.shutdownNow();
  }

  record Job(
      long id,
      long kb,
      long media,
      String version,
      String generation,
      String branch,
      int attempt) {}

  private static final String VALID =
      """
    EXISTS (SELECT 1 FROM vb_document d JOIN vb_member m ON m.media_id=d.media_id
      JOIN vb_library l ON l.id=m.kb_id JOIN media_files f ON f.id=m.media_id AND f.user_id=l.user_id
      WHERE d.version=j.version AND d.media_id=j.media_id AND f.status='COMPLETED'
      AND (j.kb_id=0 OR (j.kb_id=m.kb_id AND j.generation=m.generation)))
    """;

  @Scheduled(fixedDelayString = "${videobrain.dispatch-ms:1500}", initialDelay = 2500)
  public void dispatch() {
    db.update(
        "UPDATE vb_job SET state='PENDING',next_at=NOW(3) WHERE state='RUNNING' AND next_at<NOW(3)");
    for (long id :
        db.queryForList(
            "SELECT id FROM vb_job j WHERE state='PENDING' AND next_at<=NOW(3) AND "
                + VALID
                + " ORDER BY id LIMIT 12",
            Long.class)) {
      if (db.update(
              "UPDATE vb_job SET next_at=NOW(3)+INTERVAL 45 SECOND WHERE id=? AND state='PENDING' AND next_at<=NOW(3)",
              id)
          != 1) continue;
      if (useMq) {
        try {
          mq.convertAndSend(topic, Long.toString(id));
          continue;
        } catch (RuntimeException unavailable) {
          log.warn(
              "vb_dispatch_fallback job={} kind={}", id, unavailable.getClass().getSimpleName());
        }
      }
      try {
        fallback.execute(() -> consume(id));
      } catch (RejectedExecutionException busy) {
        break;
      } // the next dispatch scan will reclaim it
    }
  }

  private static final String JOB_FIELDS =
      "SELECT id,kb_id,media_id,version,generation,branch,attempts FROM vb_job j ";
  private static final org.springframework.jdbc.core.RowMapper<Job> JOB_MAPPER =
      (r, i) ->
          new Job(
              r.getLong(1),
              r.getLong(2),
              r.getLong(3),
              r.getString(4),
              r.getString(5),
              r.getString(6),
              r.getInt(7));

  private Job read(long id) {
    return db.query(JOB_FIELDS + "WHERE id=?", JOB_MAPPER, id).stream().findFirst().orElse(null);
  }

  private boolean live(Job j) {
    return !db.queryForList(
            "SELECT id FROM vb_job j WHERE id=? AND attempts=? AND state='RUNNING' AND " + VALID,
            Long.class,
            j.id,
            j.attempt)
        .isEmpty();
  }

  public void consume(long id) {
    Job job =
        tx.execute(
            status -> {
              if (db.update(
                      "UPDATE vb_job j SET state='RUNNING',attempts=attempts+1,next_at=NOW(3)+INTERVAL 120 SECOND "
                          + "WHERE id=? AND state='PENDING' AND "
                          + VALID,
                      id)
                  != 1) return null;
              return read(id);
            });
    if (job == null) return;
    ScheduledFuture<?> heartbeat =
        renew.scheduleAtFixedRate(
            () -> {
              try {
                db.update(
                    "UPDATE vb_job SET next_at=NOW(3)+INTERVAL 120 SECOND WHERE id=? AND attempts=? AND state='RUNNING'",
                    id,
                    job.attempt);
              } catch (RuntimeException e) {
                log.warn("vb_lease_failed job={}", id);
              }
            },
            30,
            30,
            TimeUnit.SECONDS);
    try (var budget = AgentExecutionBudget.open(TimeUnit.MINUTES.toMillis(70))) {
      if (!live(job)) return;
      if (job.branch.equals("TEXT")) {
        long owner =
            db.queryForObject("SELECT user_id FROM media_files WHERE id=?", Long.class, job.media);
        VideoContext ctx = ai.contextForLibrary(media.requireOwnedMedia(job.media, owner));
        if (!live(job)) return;
        Map<Integer, List<Integer>> offsets =
            boundaries == null ? Map.of() : boundaries.prepare(ctx);
        tx.executeWithoutResult(
            t -> {
              if (!live(job)) return;
              db.update(
                  "DELETE FROM vb_segment WHERE media_id=? AND version=?", job.media, job.version);
              catalog.persist(job.media, job.version, ctx, offsets);
              search.indexText(catalog.segments(job.media, job.version));
              complete(job, ctx.coverage().degraded() ? "有缺失的语音或画面，可重试补全" : "");
            });
      } else {
        var segments = catalog.segments(job.media, job.version);
        if (segments.isEmpty()) throw new IllegalStateException("missing segments");
        if (job.branch.equals("VECTOR")) search.indexVectors(segments);
        else graph.index(job.kb, job.media, job.version, job.generation, segments);
        complete(job, "");
      }
      log.info(
          "vb_index job={} media={} branch={} attempt={}",
          job.id,
          job.media,
          job.branch,
          job.attempt);
    } catch (Exception failure) {
      String branch =
          switch (job.branch) {
            case "TEXT" -> "文本解析";
            case "VECTOR" -> "向量索引";
            default -> "图谱构建";
          };
      boolean retry = job.attempt < 3 && !(failure instanceof IllegalArgumentException);
      db.update(
          """
        UPDATE vb_job SET state=?,message=?,next_at=NOW(3)+INTERVAL 15 SECOND
        WHERE id=? AND state='RUNNING' AND attempts=?
        """,
          retry ? "PENDING" : "FAILED",
          branch + (retry ? "等待重试" : "失败，请检查服务后重试"),
          id,
          job.attempt);
      log.warn(
          "vb_index_failed job={} branch={} kind={} attempt={}",
          id,
          job.branch,
          failure.getClass().getSimpleName(),
          job.attempt);
    } finally {
      heartbeat.cancel(false);
      db.update(
          "UPDATE vb_job j SET state='RETIRED' WHERE id=? AND attempts=? AND state='RUNNING' AND NOT "
              + VALID,
          id,
          job.attempt);
      if (!job.branch.equals("VECTOR")) WikiRefresh.media(db, job.media);
    }
  }

  private void complete(Job job, String note) {
    db.update(
        "UPDATE vb_job j SET state='READY',message=? WHERE id=? AND attempts=? AND state='RUNNING' AND "
            + VALID,
        note,
        job.id,
        job.attempt);
  }

  @Scheduled(fixedDelay = 30000, initialDelay = 8000)
  public void reconcile() {
    // Losing the final membership revokes this version, even if a new membership arrives later.
    db.update(
        "DELETE d FROM vb_document d LEFT JOIN vb_member m ON m.media_id=d.media_id WHERE m.media_id IS NULL");
    var changed =
        db.queryForList(
            """
      SELECT d.media_id FROM vb_document d LEFT JOIN agent_checkpoints a
      ON a.media_id=d.media_id AND a.checkpoint_key='media:context'
      WHERE d.context_version IS NOT NULL AND (
       (JSON_VALID(a.payload) AND d.context_version<>JSON_UNQUOTE(JSON_EXTRACT(a.payload,'$.coverage.version')))
       OR EXISTS(SELECT 1 FROM vb_job j WHERE j.media_id=d.media_id AND j.version=d.version
            AND j.branch='VECTOR' AND j.config_rev<>?)) LIMIT 30
      """,
            Long.class,
            catalog.vectorRevision);
    for (long mid : changed)
      tx.executeWithoutResult(
          t -> {
            db.update(
                "UPDATE vb_document SET context_version=NULL,partial=0,version=? WHERE media_id=? AND context_version IS NOT NULL",
                BrainCatalog.uid(),
                mid);
            catalog.schedule(mid);
            WikiRefresh.media(db, mid);
          });
    var missing =
        db.queryForList(
            """
      SELECT DISTINCT d.media_id FROM vb_document d JOIN vb_member m ON m.media_id=d.media_id
      WHERE NOT EXISTS(SELECT 1 FROM vb_job j WHERE j.media_id=d.media_id AND j.version=d.version AND j.branch='TEXT')
      OR (d.context_version IS NOT NULL AND (
        NOT EXISTS(SELECT 1 FROM vb_job j WHERE j.media_id=d.media_id AND j.version=d.version AND j.branch='VECTOR')
        OR NOT EXISTS(SELECT 1 FROM vb_job j WHERE j.media_id=d.media_id AND j.version=d.version AND j.branch='GRAPH'
          AND j.kb_id=m.kb_id AND j.generation=m.generation AND j.config_rev=?))) LIMIT 30
      """,
            Long.class,
            BrainCatalog.GRAPH_REV);
    catalog.schedule(missing);
    var expired =
        db.query(
            JOB_FIELDS + "WHERE state<>'RUNNING' AND NOT " + VALID + " ORDER BY id LIMIT 50",
            JOB_MAPPER);
    for (var j : expired) {
      long id = j.id();
      try {
        if (j.branch.equals("GRAPH")) graph.delete(j.kb, j.media, j.version, j.generation);
        else if (j.branch.equals("VECTOR")) search.delete(j.media, j.version);
        else {
          search.delete(j.media, j.version);
          db.update("DELETE FROM vb_segment WHERE media_id=? AND version=?", j.media, j.version);
        }
        db.update("DELETE FROM vb_job WHERE id=? AND state<>'RUNNING'", id);
      } catch (RuntimeException e) {
        log.warn("vb_cleanup_pending job={} kind={}", id, e.getClass().getSimpleName());
      }
    }
  }

  /** MySQL holds the evidence. Losing the local Lucene directory needs no new model calls. */
  @Scheduled(fixedDelay = 120000, initialDelay = 12000)
  public void repairText() {
    var docs =
        db.query(
            "SELECT d.media_id,d.version FROM vb_document d JOIN vb_job j ON j.media_id=d.media_id "
                + "AND j.version=d.version WHERE j.state='READY' AND j.branch='TEXT' ORDER BY d.media_id",
            (rs, i) -> Map.entry(rs.getLong(1), rs.getString(2)));
    var missing = docs.stream().filter(d -> !search.hasText(d.getKey(), d.getValue())).toList();
    for (int i = 0; i < missing.size(); i += 16) {
      var versions = new LinkedHashMap<Long, String>();
      missing
          .subList(i, Math.min(i + 16, missing.size()))
          .forEach(d -> versions.put(d.getKey(), d.getValue()));
      var grouped = new LinkedHashMap<Long, List<Brain.Evidence>>();
      for (var row : catalog.segments(versions))
        grouped.computeIfAbsent(row.mediaId(), k -> new ArrayList<>()).add(row);
      grouped.values().forEach(search::indexText);
    }
  }
}
