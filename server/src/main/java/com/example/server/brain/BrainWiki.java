package com.example.server.brain;

import static com.example.server.brain.Wiki.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Asynchronous incremental publication. The job queue owns media indexing; Wiki never starts a
 * model job.
 */
@Service
public class BrainWiki {
  private static final String POLICY = "wiki-2";
  private final BrainCatalog catalog;
  private final JdbcTemplate db;
  private final ObjectMapper json;
  private final TransactionTemplate tx;

  public BrainWiki(
      BrainCatalog catalog, JdbcTemplate db, ObjectMapper json, TransactionTemplate template) {
    this.catalog = catalog;
    this.db = db;
    this.json = json;
    this.tx = new TransactionTemplate(Objects.requireNonNull(template.getTransactionManager()));
    this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  private record Source(String generation, String factsRevision) {}

  private record Snapshot(
      String name, List<Brain.Member> members, Map<Long, Source> sources, String key) {}

  private static final class Changed extends RuntimeException {}

  private Snapshot snapshot(long user, long kb) {
    var name =
        db
            .queryForList(
                "SELECT name FROM vb_library WHERE user_id=? AND id=?", String.class, user, kb)
            .stream()
            .findFirst()
            .orElseThrow(() -> new NoSuchElementException("找不到知识库"));
    // Full catalog, independent of the query selection and its 100-course limit.
    var members = catalog.members(kb, user);
    Map<Long, Source> sources = new LinkedHashMap<>();
    db.query(
        """
        SELECT m.media_id,m.generation,g.revision
        FROM vb_member m JOIN vb_document d ON m.media_id=d.media_id
        LEFT JOIN vb_graph_source g ON g.kb_id=m.kb_id AND g.media_id=m.media_id
          AND g.version=d.version AND g.generation=m.generation AND g.revision=?
        WHERE m.kb_id=? ORDER BY m.media_id
        """,
        r -> {
          sources.put(r.getLong(1), new Source(r.getString(2), r.getString(3)));
        },
        BrainCatalog.GRAPH_REV,
        kb);
    var signature =
        members.stream()
            .map(m -> List.of(m.mediaId(), m.title(), m.version(), m.textStatus(), m.graphStatus()))
            .toList();
    return new Snapshot(
        name, members, sources, digest(encode(List.of(POLICY, name, signature, sources))));
  }

  private List<Input> inputs(long kb, Snapshot current, Set<Long> ids) {
    if (ids.isEmpty()) return List.of();
    var versions = new TreeMap<Long, String>();
    var members = current.members().stream().filter(m -> ids.contains(m.mediaId())).toList();
    for (var m : members)
      if (Set.of("READY", "PARTIAL").contains(m.textStatus()))
        versions.put(m.mediaId(), m.version());
    var byCourse = new HashMap<Long, List<Brain.Evidence>>();
    for (var row : catalog.segments(versions))
      byCourse.computeIfAbsent(row.mediaId(), k -> new ArrayList<>()).add(row);
    var stored = new HashMap<Long, String>();
    var ready =
        members.stream()
            .filter(
                m ->
                    byCourse.containsKey(m.mediaId())
                        && Set.of("READY", "PARTIAL").contains(m.graphStatus())
                        && current.sources().get(m.mediaId()).factsRevision() != null)
            .toList();
    for (int i = 0; i < ready.size(); i += 128) {
      var part = ready.subList(i, Math.min(i + 128, ready.size()));
      var args = new ArrayList<Object>(List.of(kb, BrainCatalog.GRAPH_REV));
      for (var m : part) {
        args.add(m.mediaId());
        args.add(m.version());
        args.add(current.sources().get(m.mediaId()).generation());
      }
      db.query(
          "SELECT media_id,facts FROM vb_graph_source WHERE kb_id=? AND revision=? AND (media_id,version,generation) IN ("
              + String.join(",", Collections.nCopies(part.size(), "(?,?,?)"))
              + ")",
          r -> {
            stored.put(r.getLong(1), r.getString(2));
          },
          args.toArray());
    }
    if (stored.size() != ready.size()) throw new Changed();
    var inputs = new ArrayList<Input>();
    for (var m : members) {
      var segments = byCourse.getOrDefault(m.mediaId(), List.of());
      List<GraphFacts.Fact> facts = List.of();
      if (!segments.isEmpty() && Set.of("READY", "PARTIAL").contains(m.graphStatus())) {
        var raw = stored.get(m.mediaId());
        List<GraphFacts.Fact> parsed = null;
        if (raw != null)
          try {
            parsed = json.readValue(raw, new TypeReference<List<GraphFacts.Fact>>() {});
          } catch (IOException malformed) {
            /* recover from current originals below */
          }
        facts = parsed != null ? parsed : GraphFacts.extract(m.mediaId(), segments, Map.of());
      }
      inputs.add(new Input(m, segments, facts));
    }
    return inputs;
  }

  private Runnable prepare(long kb, Snapshot current) {
    var previous = new TreeMap<Long, WikiDelta.Source>();
    db.query(
        "SELECT media_id,fingerprint,dependencies FROM vb_wiki_source WHERE kb_id=?",
        r -> {
          previous.put(
              r.getLong(1),
              new WikiDelta.Source(
                  r.getString(2),
                  new TreeSet<>(Arrays.asList(decode(r.getString(3), String[].class)))));
        },
        kb);
    var signatures = new TreeMap<Long, String>();
    for (var m : current.members()) {
      var src = current.sources().get(m.mediaId());
      if (src == null) throw new Changed();
      signatures.put(
          m.mediaId(),
          digest(
              encode(
                  List.of(POLICY, m.title(), m.version(), m.textStatus(), m.graphStatus(), src))));
    }
    var existing = new HashMap<String, String>();
    var retained = new HashMap<String, Node>();
    var old =
        db.queryForList(
            "SELECT body FROM vb_wiki_page WHERE kb_id=? AND page_id='index'", String.class, kb);
    Page prior = old.isEmpty() ? null : decode(old.getFirst(), Page.class);
    db.query(
        "SELECT page_id,revision,node FROM vb_wiki_page WHERE kb_id=?",
        r -> {
          existing.put(r.getString(1), r.getString(2));
          retained.put(r.getString(1), decode(r.getString(3), Node.class));
        },
        kb);
    retained.remove("index");
    long oldTopics = retained.values().stream().filter(n -> n.type().equals("TOPIC")).count();
    boolean full = prior == null || previous.isEmpty() || oldTopics >= WikiBuilder.MAX_TOPICS;
    var delta = WikiDelta.plan(previous, signatures, ids -> inputs(kb, current, ids), full);
    var rebuilt = WikiBuilder.build(current.name(), delta.inputs());
    if (!full
        && oldTopics + rebuilt.stream().filter(p -> p.type().equals("TOPIC")).count()
            > WikiBuilder.MAX_TOPICS) {
      // A global topic budget may displace an unrelated topic. Preserve clean-build semantics.
      full = true;
      delta = WikiDelta.plan(previous, signatures, ids -> inputs(kb, current, ids), true);
      rebuilt = WikiBuilder.build(current.name(), delta.inputs());
    }
    if (full) retained.clear();
    else {
      var affected = List.copyOf(delta.affected());
      for (long id : affected) retained.remove("course-" + id);
      for (int i = 0; i < affected.size(); i += 128) {
        var part = affected.subList(i, Math.min(i + 128, affected.size()));
        var args = new ArrayList<Object>();
        args.add(kb);
        args.addAll(part);
        db.query(
            "SELECT DISTINCT page_id FROM vb_wiki_evidence WHERE kb_id=? AND media_id IN ("
                + String.join(",", Collections.nCopies(part.size(), "?"))
                + ")",
            r -> {
              retained.remove(r.getString(1));
            },
            args.toArray());
      }
    }
    var evidence = new HashMap<String, Brain.Evidence>();
    for (var input : delta.inputs()) for (var e : input.segments()) evidence.put(e.id(), e);
    var pages = new ArrayList<>(rebuilt);
    pages.set(0, WikiDelta.guide(current.name(), retained.values(), prior, rebuilt, evidence));
    existing.keySet().removeAll(retained.keySet());
    var ids = new HashSet<>(retained.keySet());
    var delete = new ArrayList<Object[]>();
    var writes = new ArrayList<Object[]>();
    var edges = new ArrayList<Object[]>();
    var proofs = new ArrayList<Object[]>();
    for (var page : pages) if (!ids.add(page.id())) throw new IllegalStateException("Wiki 页面标识重复");
    for (var page : pages) {
      String body = encode(page);
      var links = new LinkedHashSet<String>();
      var refs = new LinkedHashMap<String, Brain.Evidence>();
      var generations = new TreeMap<Long, String>();
      var searchable = new StringJoiner("\n").add(page.title()).add(page.summary());
      page.aliases().forEach(searchable::add);
      for (var block : page.blocks()) {
        searchable.add(block.heading()).add(block.text());
        links.addAll(block.links());
        for (var cite : block.citations()) {
          var item = cite.evidence();
          var original = evidence.get(item.id());
          if (original == null
              || !original.excerpt(item.source(), item.quote()).equals(item)
              || !isLiteral(original, item)) throw new IllegalStateException("Wiki 引文与原片不符");
          generations.put(item.mediaId(), current.sources().get(item.mediaId()).generation());
          refs.put(item.id(), item);
          searchable.add(item.quote());
        }
      }
      if (!ids.containsAll(links)) throw new IllegalStateException("Wiki 链接已失效");
      links.remove(page.id());
      String revision = digest(encode(generations) + body);
      if (revision.equals(existing.remove(page.id()))) continue;
      var node =
          new Node(
              page.id(),
              page.type(),
              page.title(),
              page.summary(),
              page.aliases(),
              List.copyOf(links),
              revision);
      // The revision and both indexes change atomically. Cascades drop only the old outgoing rows.
      delete.add(new Object[] {kb, page.id()});
      writes.add(
          new Object[] {
            kb, page.id(), revision, encode(node), body, GraphFacts.norm(searchable.toString())
          });
      for (String id : links) edges.add(new Object[] {kb, page.id(), id});
      for (var item : refs.values())
        proofs.add(
            new Object[] {
              kb,
              page.id(),
              item.mediaId(),
              generations.get(item.mediaId()),
              item.version(),
              item.segmentId()
            });
    }
    for (String removed : existing.keySet()) delete.add(new Object[] {kb, removed});
    var finalDelta = delta;
    return () -> {
      batch("DELETE FROM vb_wiki_page WHERE kb_id=? AND page_id=?", delete);
      batch(
          "INSERT INTO vb_wiki_page(kb_id,page_id,revision,node,body,searchable) VALUES(?,?,?,?,?,?)",
          writes);
      batch("INSERT INTO vb_wiki_link(kb_id,source_id,target_id) VALUES(?,?,?)", edges);
      batch(
          "INSERT INTO vb_wiki_evidence(kb_id,page_id,media_id,generation,version,segment_id) VALUES(?,?,?,?,?,?)",
          proofs);
      batch(
          "DELETE FROM vb_wiki_source WHERE kb_id=? AND media_id=?",
          finalDelta.removed().stream().map(id -> new Object[] {kb, id}).toList());
      batch(
          """
      INSERT INTO vb_wiki_source(kb_id,media_id,fingerprint,dependencies) VALUES(?,?,?,?)
      ON DUPLICATE KEY UPDATE fingerprint=?,dependencies=?
      """,
          finalDelta.updated().entrySet().stream()
              .map(
                  entry -> {
                    var source = entry.getValue();
                    String deps = encode(source.dependencies());
                    return new Object[] {
                      kb, entry.getKey(), source.fingerprint(), deps, source.fingerprint(), deps
                    };
                  })
              .toList());
      db.update(
          """
        INSERT INTO vb_wiki_state(kb_id,fingerprint) VALUES(?,?)
        ON DUPLICATE KEY UPDATE fingerprint=?
        """,
          kb,
          current.key(),
          current.key());
    };
  }

  private void batch(String sql, List<Object[]> args) {
    for (int i = 0; i < args.size(); i += 128)
      db.batchUpdate(sql, args.subList(i, Math.min(args.size(), i + 128)));
  }

  private static boolean isLiteral(Brain.Evidence source, Brain.Evidence excerpt) {
    if (excerpt.quote().isBlank()) return false;
    return switch (excerpt.source()) {
      case "ASR" -> source.transcript().contains(excerpt.quote());
      case "OCR" ->
          source.ocrTexts().stream().anyMatch(t -> t.contains(excerpt.quote()))
              || String.join(" ", source.ocrTexts()).equals(excerpt.quote());
      default -> false;
    };
  }

  private record Library(long user, long kb) {}

  private final ConcurrentMap<Library, CompletableFuture<Void>> building =
      new ConcurrentHashMap<>();
  private final ThreadPoolExecutor workers =
      new ThreadPoolExecutor(
          2,
          2,
          20,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(32),
          Thread.ofPlatform().daemon(true).name("wiki-publish-", 0).factory());

  @jakarta.annotation.PreDestroy
  void stop() {
    workers.shutdownNow();
  }

  private String published(long kb) {
    return db
        .queryForList("SELECT fingerprint FROM vb_wiki_state WHERE kb_id=?", String.class, kb)
        .stream()
        .findFirst()
        .orElse("");
  }

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 2000, initialDelay = 5000)
  public void drain() {
    var due =
        db.query(
            """
        SELECT k.user_id,q.kb_id FROM vb_wiki_refresh q JOIN vb_library k ON k.id=q.kb_id
        WHERE q.due<=NOW(3) ORDER BY q.due,q.kb_id LIMIT 12
        """,
            (r, i) -> new Library(r.getLong(1), r.getLong(2)));
    for (var key : due) submit(key);
  }

  private CompletableFuture<Void> submit(Library key) {
    var future = new CompletableFuture<Void>();
    var active = building.putIfAbsent(key, future);
    if (active != null) {
      if (!active.isDone()) return active;
      building.remove(key, active);
      return submit(key);
    }
    try {
      workers.execute(
          () -> {
            String ticket = null;
            try {
              ticket =
                  db
                      .queryForList(
                          "SELECT request_id FROM vb_wiki_refresh WHERE kb_id=?",
                          String.class,
                          key.kb())
                      .stream()
                      .findFirst()
                      .orElse(null);
              refresh(key);
              if (ticket != null)
                db.update(
                    "DELETE FROM vb_wiki_refresh WHERE kb_id=? AND request_id=?", key.kb(), ticket);
              future.complete(null);
            } catch (Throwable failure) {
              if (ticket != null)
                try {
                  db.update(
                      """
              UPDATE vb_wiki_refresh SET due=TIMESTAMPADD(SECOND,LEAST(300,POWER(2,LEAST(8,failures+1))),NOW(3)),failures=failures+1
              WHERE kb_id=? AND request_id=?
              """,
                      key.kb(),
                      ticket);
                } catch (RuntimeException secondary) {
                  failure.addSuppressed(secondary);
                }
              org.slf4j.LoggerFactory.getLogger(BrainWiki.class)
                  .warn(
                      "wiki_refresh_retry kb={} kind={}",
                      key.kb(),
                      failure.getClass().getSimpleName());
              future.completeExceptionally(failure);
            } finally {
              building.remove(key, future);
            }
          });
    } catch (RejectedExecutionException busy) {
      building.remove(key, future);
      future.completeExceptionally(busy);
    }
    return future;
  }

  private void refresh(Library key) {
    long kb = key.kb(), user = key.user();
    for (int attempt = 0; attempt < 3; attempt++) {
      try {
        var before = published(kb);
        var current = snapshot(user, kb);
        if (before.equals(current.key())) return;
        // Expensive extraction, component traversal and page serialization run without a library
        // lock.
        Runnable write = prepare(kb, current);
        tx.executeWithoutResult(
            status -> {
              catalog.own(user, kb);
              if (!before.equals(published(kb)) || !current.key().equals(snapshot(user, kb).key()))
                throw new Changed();
              write.run();
              if (!current.key().equals(snapshot(user, kb).key())) throw new Changed();
            });
        return;
      } catch (Changed retry) {
        /* discard a stale build */
      }
    }
    throw new Changed();
  }

  private <T> T read(long user, long kb, Function<String, T> action) {
    for (int attempt = 0; attempt < 3; attempt++) {
      String key = snapshot(user, kb).key();
      if (!key.equals(published(kb))) {
        try {
          submit(new Library(user, kb)).get(8, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new CancellationException();
        } catch (ExecutionException | TimeoutException busy) {
          break;
        }
        continue;
      }
      // A hit takes no FOR UPDATE lock. Fences also protect reads during revoke/re-add.
      var result = action.apply(key);
      if (key.equals(published(kb)) && key.equals(snapshot(user, kb).key())) return result;
    }
    throw new IllegalArgumentException("课程索引正在更新，请稍后刷新 Wiki");
  }

  private List<Node> nodes(long kb, String term) {
    return db.query(
        """
        SELECT node FROM vb_wiki_page WHERE kb_id=? AND LOCATE(?,searchable)>0
        ORDER BY page_id
        """,
        (r, n) -> decode(r.getString(1), Node.class),
        kb,
        term);
  }

  public Graph graph(long user, long kb) {
    return read(user, kb, version -> new Graph(version, nodes(kb, "")));
  }

  public Article page(long user, long kb, String id) {
    // Commit the withdrawal even when the requested page itself has disappeared.
    var article =
        read(
            user,
            kb,
            version -> {
              var rows =
                  db.queryForList(
                      "SELECT body FROM vb_wiki_page WHERE kb_id=? AND page_id=?",
                      String.class,
                      kb,
                      id);
              if (rows.isEmpty()) return null;
              var backlinks =
                  db.queryForList(
                      """
          SELECT source_id FROM vb_wiki_link WHERE kb_id=? AND target_id=? ORDER BY source_id
          """,
                      String.class,
                      kb,
                      id);
              return new Article(version, decode(rows.getFirst(), Page.class), backlinks);
            });
    if (article == null) throw new NoSuchElementException("页面已撤回，请刷新 Wiki");
    return article;
  }

  public List<String> search(long user, long kb, String q) {
    if (q == null || q.isBlank() || q.length() > 120)
      throw new IllegalArgumentException("请输入 1 至 120 个字符");
    var term = GraphFacts.norm(q);
    return read(
        user,
        kb,
        version ->
            nodes(kb, term).stream()
                .sorted(Comparator.comparingInt(n -> rank(n, term)))
                .map(Node::id)
                .toList());
  }

  private static int rank(Node n, String term) {
    if (GraphFacts.norm(n.title()).equals(term)) return 0;
    if (n.aliases().stream().map(GraphFacts::norm).anyMatch(term::equals)) return 1;
    if (GraphFacts.norm(n.title()).contains(term)) return 2;
    return n.aliases().stream().map(GraphFacts::norm).anyMatch(a -> a.contains(term)) ? 3 : 4;
  }

  public Brain.Playback play(
      long user,
      long kb,
      String id,
      String fingerprint,
      long mediaId,
      String version,
      String segmentId) {
    return play(user, kb, id, fingerprint, mediaId, version, segmentId, List.of());
  }

  public Brain.Playback play(
      long user,
      long kb,
      String id,
      String fingerprint,
      long mediaId,
      String version,
      String segmentId,
      List<String> refs) {
    boolean valid =
        read(
            user,
            kb,
            key ->
                key.equals(fingerprint)
                    && !db.queryForList(
                            """
        SELECT e.media_id FROM vb_wiki_evidence e JOIN vb_member m
        ON m.kb_id=e.kb_id AND m.media_id=e.media_id AND m.generation=e.generation
        WHERE e.kb_id=? AND e.page_id=? AND e.media_id=? AND e.version=? AND e.segment_id=? LIMIT 1
        """,
                            Long.class,
                            kb,
                            id,
                            mediaId,
                            version,
                            segmentId)
                        .isEmpty());
    if (!valid) throw new IllegalArgumentException("页面来源已变更，请刷新 Wiki");
    var result = catalog.play(user, kb, List.of(mediaId), mediaId, version, segmentId, refs);
    if (!snapshot(user, kb).key().equals(fingerprint))
      throw new IllegalArgumentException("来源已变更，请刷新 Wiki");
    return result;
  }

  private String encode(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (IOException ex) {
      throw new IllegalStateException("无法生成 Wiki 页面", ex);
    }
  }

  private <T> T decode(String data, Class<T> type) {
    try {
      return json.readValue(data, type);
    } catch (IOException ex) {
      throw new IllegalStateException("Wiki 索引损坏", ex);
    }
  }

  private static String digest(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
