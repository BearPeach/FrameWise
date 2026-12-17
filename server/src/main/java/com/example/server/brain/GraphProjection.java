package com.example.server.brain;

import static com.example.server.brain.GraphFacts.*;
import static com.example.server.brain.GraphNeo.Source;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** Compact vocabulary/adjacency for disambiguation, separately indexed literal assertions. */
final class GraphProjection {
  private final JdbcTemplate db;
  private final ObjectMapper json;

  GraphProjection(JdbcTemplate db, ObjectMapper json) {
    this.db = db;
    this.json = json;
  }

  record Link(int from, int to) {}

  record Dictionary(List<Term> terms, List<Link> links) {
    List<Fact> sketch() {
      var result = new ArrayList<Fact>();
      for (var t : terms) result.add(new Fact("", "", "", t, "", null));
      for (var pair : links)
        result.add(new Fact("", "", "", terms.get(pair.from()), "link", terms.get(pair.to())));
      return result;
    }
  }

  private String encode(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  List<Fact> read(String raw) {
    try {
      return json.readValue(raw, Dictionary.class).sketch();
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  void replace(Source s, List<Fact> facts) {
    var terms = new LinkedHashMap<Term, Integer>();
    var links = new LinkedHashSet<Link>();
    var params = new ArrayList<Object[]>();
    for (var f : facts) {
      if (!f.evidenceId().startsWith(s.media() + ":" + s.version() + ":s")) continue;
      int a = terms.computeIfAbsent(f.subject(), k -> terms.size());
      if (f.relation())
        links.add(new Link(a, terms.computeIfAbsent(f.object(), k -> terms.size())));
      params.add(
          new Object[] {
            s.kb(),
            s.media(),
            s.version(),
            s.generation(),
            params.size(),
            id(f.subject().key()),
            f.relation() ? id(f.object().key()) : null,
            encode(f)
          });
    }
    db.update(
        "DELETE FROM vb_graph_fact WHERE kb_id=? AND media_id=? AND version=? AND generation=?",
        s.kb(),
        s.media(),
        s.version(),
        s.generation());
    for (int i = 0; i < params.size(); i += 128)
      db.batchUpdate(
          "INSERT INTO vb_graph_fact(kb_id,media_id,version,generation,ordinal,subject_hash,object_hash,fact) VALUES(?,?,?,?,?,?,?,?)",
          params.subList(i, Math.min(i + 128, params.size())));
    db.update(
        "UPDATE vb_graph_source SET topology=? WHERE kb_id=? AND media_id=? AND version=? AND generation=?",
        encode(new Dictionary(List.copyOf(terms.keySet()), List.copyOf(links))),
        s.kb(),
        s.media(),
        s.version(),
        s.generation());
  }

  Map<Source, List<Fact>> adjacent(
      Brain.Scope scope, Set<Source> selected, Set<String> rawKeys, List<String> warnings) {
    var results = new LinkedHashMap<Source, List<Fact>>();
    if (selected.isEmpty() || rawKeys.isEmpty()) return results;
    var hashes = rawKeys.stream().map(key -> id(key)).distinct().toList();
    var keys = String.join(",", Collections.nCopies(hashes.size(), "?"));
    var tuple = String.join(",", Collections.nCopies(selected.size(), "(?,?,?)"));
    var args = new ArrayList<Object>(List.of(scope.kbId(), scope.userId()));
    for (var s : selected) {
      args.add(s.media());
      args.add(s.version());
      args.add(s.generation());
    }
    args.addAll(hashes);
    args.addAll(hashes);
    var sql =
        """
        SELECT r.media_id,r.version,r.generation,r.fact FROM vb_graph_fact r
        JOIN vb_library k ON k.id=r.kb_id JOIN vb_member m ON m.kb_id=r.kb_id AND m.media_id=r.media_id AND m.generation=r.generation
        JOIN vb_document d ON d.media_id=m.media_id AND d.version=r.version
        JOIN media_files f ON f.id=r.media_id AND f.user_id=k.user_id AND f.status='COMPLETED'
        WHERE r.kb_id=? AND k.user_id=? AND (r.media_id,r.version,r.generation) IN (%s)
          AND (r.subject_hash IN (%s) OR r.object_hash IN (%s))
        ORDER BY r.media_id,r.ordinal LIMIT 4097
        """
            .formatted(tuple, keys, keys);
    db.query(
        sql,
        (org.springframework.jdbc.core.RowCallbackHandler)
            r -> {
              if (r.getRow() > 4096) {
                warnings.add("邻接事实超过 4096 条，建议缩小范围。");
                return;
              }
              var source = new Source(scope.kbId(), r.getLong(1), r.getString(2), r.getString(3));
              try {
                var f = json.readValue(r.getString(4), Fact.class);
                if (selected.contains(source)
                    && f.evidenceId().startsWith(source.media() + ":" + source.version() + ":s"))
                  results.computeIfAbsent(source, k -> new ArrayList<>()).add(f);
              } catch (java.io.IOException ex) {
                throw new IllegalStateException(ex);
              }
            },
        args.toArray());
    return results;
  }
}
