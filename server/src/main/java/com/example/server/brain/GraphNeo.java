package com.example.server.brain;

import static com.example.server.brain.GraphFacts.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Rebuildable projection. Neither remote label strings nor unverified edge IDs become evidence. */
@Component
final class GraphNeo {
  record Source(long kb, long media, String version, String generation) {
    String token() {
      return id(Long.toString(kb), Long.toString(media), version, generation);
    }

    String proof(Fact f) {
      return id(
          token(),
          f.evidenceId(),
          f.subject().key(),
          f.predicate(),
          f.object().key(),
          f.source(),
          f.quote());
    }
  }

  private final boolean enabled;
  private final String endpoint, authorization;
  private final ObjectMapper json;
  private final HttpClient client;

  GraphNeo(
      ObjectMapper json,
      @Value("${videobrain.graph.neo4j.enabled:false}") boolean enabled,
      @Value("${videobrain.graph.neo4j.url:http://127.0.0.1:7474}") String url,
      @Value("${videobrain.graph.neo4j.database:neo4j}") String database,
      @Value("${videobrain.graph.neo4j.username:neo4j}") String username,
      @Value("${videobrain.graph.neo4j.password:}") String password) {
    this.json = json;
    this.enabled = enabled;
    endpoint = url.replaceFirst("/+$", "") + "/db/" + database + "/tx/commit";
    authorization =
        "Basic "
            + Base64.getEncoder()
                .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
    client =
        enabled ? HttpClient.newBuilder().connectTimeout(Duration.ofMillis(700)).build() : null;
  }

  @org.springframework.context.event.EventListener(
      org.springframework.boot.context.event.ApplicationReadyEvent.class)
  public void ensureLookupIndex() {
    if (!enabled) return;
    try {
      commit(
          List.of(
              query(
                  "CREATE INDEX fw_concept_lookup IF NOT EXISTS FOR (n:VBConcept) ON (n.kb,n.concept)",
                  Map.of())),
          4000);
    } catch (RuntimeException e) {
      org.slf4j.LoggerFactory.getLogger(GraphNeo.class).warn("neo4j_lookup_index_unavailable");
    }
  }

  boolean enabled() {
    return enabled;
  }

  private static Map<String, Object> query(String cypher, Map<String, Object> args) {
    return Map.of("statement", cypher, "parameters", args);
  }

  private JsonNode commit(List<Map<String, Object>> statements, int ms) {
    try {
      var request =
          HttpRequest.newBuilder(URI.create(endpoint))
              .timeout(Duration.ofMillis(ms))
              .header("Authorization", authorization)
              .header("Content-Type", "application/json")
              .header("Accept", "application/json")
              .POST(
                  HttpRequest.BodyPublishers.ofByteArray(
                      json.writeValueAsBytes(Map.of("statements", statements))))
              .build();
      var reply = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
      if (reply.statusCode() != 200) throw new IllegalStateException("图服务响应异常");
      JsonNode body = json.readTree(reply.body());
      if (!body.path("errors").isArray()
          || !body.path("errors").isEmpty()
          || body.path("results").size() != statements.size())
        throw new IllegalStateException("图服务提交失败");
      return body.path("results").path(0).path("data");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("图服务请求中断", e);
    } catch (IOException e) {
      throw new IllegalStateException("图服务不可用", e);
    }
  }

  void replace(Source source, List<Fact> facts) {
    var rows =
        facts.stream()
            .filter(Fact::relation)
            .map(
                f ->
                    Map.of(
                        "a",
                        f.subject().key(),
                        "b",
                        f.object().key(),
                        "verb",
                        f.predicate(),
                        "proof",
                        source.proof(f)))
            .toList();
    Map<String, Object> args = Map.of("kb", source.kb(), "src", source.token());
    List<Map<String, Object>> batch = new ArrayList<>();
    batch.add(query("MATCH (:VBConcept {kb:$kb})-[r:VB_REL {src:$src}]->() DELETE r", args));
    if (!rows.isEmpty())
      batch.add(
          query(
              """
        UNWIND $rows AS row
        MERGE (a:VBConcept {kb:$kb, concept:row.a})
        MERGE (b:VBConcept {kb:$kb, concept:row.b})
        CREATE (a)-[:VB_REL {src:$src, verb:row.verb, proof:row.proof}]->(b)
        """,
              Map.of("kb", source.kb(), "src", source.token(), "rows", rows)));
    batch.add(
        query(
            "MATCH (n:VBConcept {kb:$kb}) WHERE NOT (n)--() DELETE n", Map.of("kb", source.kb())));
    commit(batch, 4000);
  }

  void remove(Source s) {
    replace(s, List.of());
  }

  // The second branch joins *different* raw spellings of an aligned intermediate concept.
  // This leaves the projection independent of which courses are selected for this request.
  private static final String PATHS =
      """
      UNWIND $directions AS d
      CALL (d) {
        UNWIND d.a AS startKey
        MATCH p=(a:VBConcept {kb:$kb,concept:startKey})-[:VB_REL*1..2]->(b:VBConcept {kb:$kb})
        WHERE b.concept IN d.b
          AND all(n IN nodes(p) WHERE n.kb=$kb AND n:VBConcept)
          AND all(r IN relationships(p) WHERE r.src IN $sources)
        RETURN relationships(p) AS rels
        UNION ALL
        WITH d WHERE size(keys($bridges)) > 0
        UNWIND d.a AS startKey
        MATCH (a:VBConcept {kb:$kb,concept:startKey})-[r:VB_REL]->(m:VBConcept {kb:$kb})
        WHERE r.src IN $sources
        UNWIND $bridges[m.concept] AS alt
        WITH d,r,m,alt WHERE alt<>m.concept
        MATCH (n:VBConcept {kb:$kb,concept:alt})-[s:VB_REL]->(b:VBConcept {kb:$kb})
        WHERE b.concept IN d.b AND s.src IN $sources AND r<>s
        RETURN [r,s] AS rels
      }
      RETURN d.rank, size(rels) AS hops,
        [r IN rels | [r.proof,r.src,startNode(r).concept,r.verb,endNode(r).concept]] AS proof
      ORDER BY d.rank,hops,proof LIMIT 48
      """;

  List<List<Fact>> paths(
      Map<Source, List<Fact>> sources,
      EntityAlignment alignment,
      String from,
      String to,
      boolean neutral,
      List<String> warnings) {
    if (!enabled || sources.isEmpty()) return List.of();
    var allowed = new HashMap<String, Map.Entry<Source, Fact>>();
    sources.forEach(
        (s, facts) ->
            facts.stream()
                .filter(Fact::relation)
                .forEach(f -> allowed.put(s.proof(f), Map.entry(s, f))));
    if (allowed.isEmpty()) return List.of();
    var directions = new ArrayList<Map<String, Object>>();
    directions.add(Map.of("a", alignment.keys(from), "b", alignment.keys(to), "rank", 0));
    if (neutral)
      directions.add(Map.of("a", alignment.keys(to), "b", alignment.keys(from), "rank", 1));
    try {
      var params =
          Map.<String, Object>of(
              "kb",
              sources.keySet().iterator().next().kb(),
              "sources",
              sources.keySet().stream().map(Source::token).toList(),
              "directions",
              directions,
              "bridges",
              alignment.bridges());
      var rows = commit(List.of(query(PATHS, params)), 3000);
      var paths = new ArrayList<List<Fact>>();
      for (var row : rows) {
        var proofs = row.path("row").path(2);
        if (!proofs.isArray() || proofs.isEmpty() || proofs.size() > 2)
          throw new IllegalStateException();
        var path = new ArrayList<Fact>();
        for (var proof : proofs) {
          var entry = allowed.get(proof.path(0).asText());
          if (entry == null) throw new IllegalStateException();
          var f = entry.getValue();
          if (!entry.getKey().token().equals(proof.path(1).asText())
              || !f.subject().key().equals(proof.path(2).asText())
              || !f.predicate().equals(proof.path(3).asText())
              || !f.object().key().equals(proof.path(4).asText()))
            throw new IllegalStateException();
          path.add(f);
        }
        paths.add(List.copyOf(path));
      }
      return List.copyOf(paths);
    } catch (RuntimeException e) {
      warnings.add("Neo4j 暂不可用或关系未同步，已使用 MySQL 中有原文依据的关系。");
      return List.of();
    }
  }
}
