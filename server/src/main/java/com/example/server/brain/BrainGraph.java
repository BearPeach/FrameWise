package com.example.server.brain;

import static com.example.server.brain.Brain.*;

import com.example.server.brain.GraphFacts.Fact;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class BrainGraph {
  private static final Logger log = LoggerFactory.getLogger(BrainGraph.class);
  private static final Pattern QUESTION =
      Pattern.compile(
          "联系|关系|关联|依赖|使用|实现|调用|基于|继承|包含|支持|路径|图谱|相连|从.{1,64}(?:追到|追溯到|经由).{1,64}(?:沿途|中间|经过)|通过(?!多少|几|了|率)|利用|→|->|"
              + "(?i:\\b(?:related|relationship|connect(?:ed|ion)?|depends?|uses?|implements?|extends?|calls?|based on|links?|path|graph)\\b)");
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final ObjectMapper json;
  private final GraphModel model;
  private final GraphNeo neo;
  private final GraphProjection projection;

  public BrainGraph(
      JdbcTemplate db, TransactionTemplate tx, ObjectMapper json, GraphModel model, GraphNeo neo) {
    this.db = db;
    this.tx = tx;
    this.json = json;
    this.model = model;
    this.neo = neo;
    this.projection = new GraphProjection(db, json);
  }

  public static boolean relationQuery(String query) {
    return query != null
        && QUESTION.matcher(query).find()
        && AnswerSupport.literal(query).isBlank();
  }

  static boolean probe(String mode, String query) {
    return mode.equals("GRAPH") || (mode.equals("AUTO") && relationQuery(query));
  }

  // In AUTO a lexical hint can start a probe, but an empty probe cannot decide intent.
  // Preserve explicit graph mode and partial paths so missing edges stay visible.
  static String answerMode(String mode, Graph graph, boolean generate) {
    return generate && mode.equals("AUTO") && graph.edges().isEmpty() && graph.paths().isEmpty()
        ? "HYBRID"
        : mode;
  }

  /**
   * Offline evaluation with the same deterministic extraction and traversal as the live service.
   */
  public static Graph preview(Scope scope, String query) {
    List<Fact> facts = new ArrayList<>();
    scope
        .versions()
        .forEach(
            (mid, version) -> {
              var segments =
                  scope.evidence().stream()
                      .filter(e -> mid == e.mediaId() && version.equals(e.version()))
                      .toList();
              facts.addAll(GraphFacts.extract(mid, segments, Map.of()));
            });
    return GraphPaths.resolve(scope, query, facts, List.of());
  }

  private String encode(List<Fact> facts) {
    try {
      return json.writeValueAsString(facts);
    } catch (java.io.IOException failure) {
      throw new IllegalStateException("无法保存关系依据", failure);
    }
  }

  private List<Fact> decode(String raw) {
    try {
      return json.readValue(raw, new TypeReference<List<Fact>>() {});
    } catch (java.io.IOException failure) {
      throw new IllegalStateException("关系索引损坏，请重建", failure);
    }
  }

  private static final String LIVE =
      """
      FROM vb_member m JOIN vb_library k ON k.id=m.kb_id
      JOIN media_files f ON f.id=m.media_id AND f.user_id=k.user_id AND f.status='COMPLETED'
      JOIN vb_document d ON d.media_id=m.media_id
      """;
  private static final String SOURCES =
      LIVE
          + """
      JOIN vb_graph_source s ON s.kb_id=m.kb_id AND s.media_id=m.media_id
        AND s.generation=m.generation AND s.version=d.version
      """;

  public void index(
      long kb, long mediaId, String version, String generation, List<Evidence> segments) {
    if (segments.stream().anyMatch(e -> e.mediaId() != mediaId || !version.equals(e.version())))
      throw new IllegalArgumentException("图谱片段版本不一致");
    String current =
        "SELECT m.media_id "
            + LIVE
            + " WHERE m.kb_id=? AND m.media_id=? AND d.version=? AND m.generation=?";
    Object[] args = {kb, mediaId, version, generation};
    if (db.queryForList(current, Long.class, args).isEmpty()) return;
    var source = new GraphNeo.Source(kb, mediaId, version, generation);
    var existing =
        db.queryForList(
            """
        SELECT replicated FROM vb_graph_source
        WHERE kb_id=? AND media_id=? AND version=? AND generation=? AND revision=?
        """,
            Boolean.class,
            kb,
            mediaId,
            version,
            generation,
            BrainCatalog.GRAPH_REV);
    if (!existing.isEmpty()) {
      if (neo.enabled() && !existing.getFirst()) replicate(source);
      return;
    }
    var facts = GraphFacts.structured(mediaId, segments, Map.of(), model.propose(segments));
    String data = encode(facts);
    // Lock after extraction: a version or membership may have changed during the model call.
    tx.executeWithoutResult(
        t -> {
          if (db.queryForList(current + " FOR UPDATE", Long.class, args).isEmpty()) return;
          db.update(
              """
        INSERT INTO vb_graph_source(kb_id,media_id,version,generation,revision,facts)
        VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE revision=?,facts=?,replicated=FALSE
        """,
              kb,
              mediaId,
              version,
              generation,
              BrainCatalog.GRAPH_REV,
              data,
              BrainCatalog.GRAPH_REV,
              data);
          projection.replace(source, facts);
        });
    if (neo.enabled()) replicate(source);
  }

  public void delete(long kb, long mediaId, String version, String generation) {
    db.update(
        "DELETE FROM vb_graph_source WHERE kb_id=? AND media_id=? AND version=? AND generation=?",
        kb,
        mediaId,
        version,
        generation);
    if (neo.enabled()) neo.remove(new GraphNeo.Source(kb, mediaId, version, generation));
  }

  @Scheduled(fixedDelay = 60000, initialDelay = 12000)
  public void repairReplica() {
    if (!neo.enabled()) return;
    var pending =
        db.query(
            "SELECT s.kb_id,s.media_id,s.version,s.generation "
                + SOURCES
                + " WHERE s.replicated=FALSE AND s.revision=? ORDER BY s.kb_id,s.media_id LIMIT 4",
            (r, n) ->
                new GraphNeo.Source(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4)),
            BrainCatalog.GRAPH_REV);
    for (var source : pending) replicate(source);
  }

  private void replicate(GraphNeo.Source source) {
    try {
      tx.executeWithoutResult(
          t -> {
            Object[] key = {source.kb(), source.media(), source.version(), source.generation()};
            var rows =
                db.queryForList(
                    "SELECT s.facts "
                        + SOURCES
                        + " WHERE s.kb_id=? AND s.media_id=? AND s.version=? AND s.generation=? AND s.replicated=FALSE FOR UPDATE",
                    String.class,
                    key);
            if (rows.isEmpty()) return;
            neo.replace(source, decode(rows.getFirst()));
            db.update(
                "UPDATE vb_graph_source SET replicated=TRUE WHERE kb_id=? AND media_id=? AND version=? AND generation=?",
                key);
          });
    } catch (RuntimeException error) {
      log.warn(
          "vb_graph_replica_pending media={} kind={}",
          source.media(),
          error.getClass().getSimpleName());
    }
  }

  private void backfill(Scope scope, List<GraphNeo.Source> missing, List<Fact> dictionary) {
    tx.executeWithoutResult(
        status -> {
          var params =
              new ArrayList<Object>(List.of(scope.userId(), scope.kbId(), BrainCatalog.GRAPH_REV));
          for (var s : missing) {
            params.add(s.media());
            params.add(s.version());
            params.add(s.generation());
          }
          var rows =
              db.query(
                  "SELECT s.media_id,s.version,s.generation,s.topology,IF(s.topology IS NULL,s.facts,NULL) "
                      + SOURCES
                      + " WHERE k.user_id=? AND k.id=? AND s.revision=? AND (s.media_id,s.version,s.generation) IN ("
                      + String.join(",", Collections.nCopies(missing.size(), "(?,?,?)"))
                      + ") ORDER BY s.media_id FOR UPDATE",
                  (r, n) ->
                      new Object[] {
                        new GraphNeo.Source(
                            scope.kbId(), r.getLong(1), r.getString(2), r.getString(3)),
                        r.getString(4),
                        r.getString(5)
                      },
                  params.toArray());
          for (var r : rows) {
            if (r[1] != null) {
              dictionary.addAll(projection.read((String) r[1]));
              continue;
            }
            var facts = decode((String) r[2]);
            projection.replace((GraphNeo.Source) r[0], facts);
            dictionary.addAll(facts);
          }
        });
  }

  public Graph explore(Scope scope, String query) {
    if (scope.versions().isEmpty()) return Graph.empty("请勾选来源。");
    try {
      List<Object> params =
          new ArrayList<>(List.of(scope.userId(), scope.kbId(), BrainCatalog.GRAPH_REV));
      scope
          .versions()
          .forEach(
              (mid, v) -> {
                params.add(mid);
                params.add(v);
              });
      String placeholders = String.join(",", Collections.nCopies(scope.versions().size(), "(?,?)"));
      var rows =
          db.query(
              "SELECT s.media_id,s.version,s.generation,s.topology "
                  + SOURCES
                  + " WHERE k.user_id=? AND k.id=? AND s.revision=? AND (s.media_id,s.version) IN ("
                  + placeholders
                  + ") ORDER BY s.media_id",
              (r, i) ->
                  Map.entry(
                      new GraphNeo.Source(
                          scope.kbId(), r.getLong(1), r.getString(2), r.getString(3)),
                      Objects.toString(r.getString(4), "")),
              params.toArray());
      List<String> warnings = new ArrayList<>();
      if (rows.size() != scope.versions().size()) warnings.add("部分课程图谱尚未就绪，仅使用已核实的关系。");
      var sources = new LinkedHashSet<GraphNeo.Source>();
      var dictionary = new ArrayList<Fact>();
      for (var row : rows) {
        var source = row.getKey();
        sources.add(source);
        if (!row.getValue().isEmpty()) dictionary.addAll(projection.read(row.getValue()));
      }
      if (rows.stream().anyMatch(r -> r.getValue().isEmpty())) {
        // Upgrade legacy snapshots once using the existing MySQL facts, without calling a model.
        backfill(
            scope,
            rows.stream().filter(r -> r.getValue().isEmpty()).map(Map.Entry::getKey).toList(),
            dictionary);
      }
      var result =
          GraphPaths.explore(
              scope,
              query,
              dictionary,
              keys -> projection.adjacent(scope, sources, keys, warnings),
              neo,
              warnings);
      // Membership may have been revoked and re-added under the same document version
      // during the remote call. Recheck the exact generations, not just the media IDs.
      if (!sources.isEmpty()) {
        List<Object> checked =
            new ArrayList<>(List.of(scope.userId(), scope.kbId(), BrainCatalog.GRAPH_REV));
        sources.forEach(
            s -> {
              checked.add(s.media());
              checked.add(s.version());
              checked.add(s.generation());
            });
        String keys = String.join(",", Collections.nCopies(sources.size(), "(?,?,?)"));
        Integer count =
            db.queryForObject(
                "SELECT COUNT(*) "
                    + SOURCES
                    + " WHERE k.user_id=? AND k.id=? AND s.revision=? AND (s.media_id,s.version,s.generation) IN ("
                    + keys
                    + ")",
                Integer.class,
                checked.toArray());
        if (!Objects.equals(count, sources.size())) return Graph.empty("图谱来源已变更，请重新检索。");
      }
      return result;
    } catch (RuntimeException failure) {
      log.warn("vb_graph_read_failed kind={}", failure.getClass().getSimpleName());
      return Graph.empty("图谱暂不可用，请使用原文检索。");
    }
  }
}
