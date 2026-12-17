package com.example.server.brain;

import static com.example.server.brain.Brain.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Resolve paths against current, server-owned evidence before allowing claims or playback. */
final class SearchGraphEvidence {
  private SearchGraphEvidence() {}

  static Graph validate(Graph graph, Map<String, Evidence> current) {
    if (graph == null) return Graph.empty();
    var quotes = new LinkedHashMap<String, Evidence>();
    for (var suggestion : graph.evidence()) {
      var original = current.get(suggestion.id());
      if (original == null
          || original.mediaId() != suggestion.mediaId()
          || !original.version().equals(suggestion.version())) continue;
      var quote = suggestion.quote();
      if (quote == null || quote.isBlank()) continue;
      if (original.transcript().contains(quote))
        quotes.put(original.id(), original.excerpt("ASR", quote));
      else if (original.ocrTexts().stream().anyMatch(line -> line.contains(quote))
          || String.join("\n", original.ocrTexts()).equals(quote))
        quotes.put(original.id(), original.excerpt("OCR", quote));
      else if (original.text().equals(quote))
        quotes.put(original.id(), original.excerpt("ASR+OCR", quote));
    }
    var nodes = new LinkedHashMap<String, Node>();
    for (var node : graph.nodes()) {
      var ids = node.evidenceIds().stream().filter(quotes::containsKey).distinct().toList();
      if (!ids.isEmpty())
        nodes.put(node.id(), new Node(node.id(), node.name(), node.type(), node.aliases(), ids));
    }
    var edges = new LinkedHashMap<String, Edge>();
    for (var edge : graph.edges()) {
      if (!nodes.containsKey(edge.from()) || !nodes.containsKey(edge.to())) continue;
      var ids = edge.evidenceIds().stream().filter(quotes::containsKey).distinct().toList();
      if (!ids.isEmpty())
        edges.put(edge.id(), new Edge(edge.id(), edge.from(), edge.to(), edge.predicate(), ids));
    }
    var paths = graph.paths().stream().filter(p -> complete(p, edges)).distinct().toList();
    var warnings = new ArrayList<>(graph.warnings());
    if (paths.size() < graph.paths().size() || edges.size() < graph.edges().size())
      warnings.add("部分关系缺少当前所选课程的有效引文，已排除不完整路径。");
    return new Graph(
        List.copyOf(nodes.values()),
        List.copyOf(edges.values()),
        paths,
        List.copyOf(quotes.values()),
        List.copyOf(warnings));
  }

  private static boolean complete(Path path, Map<String, Edge> edges) {
    int n = path.edgeIds().size();
    if (n < 1 || n > 2 || path.evidenceIds().size() != n) return false;
    for (int i = 0; i < n; i++) {
      Edge edge = edges.get(path.edgeIds().get(i));
      if (edge == null || !edge.evidenceIds().contains(path.evidenceIds().get(i))) return false;
      if (i > 0 && !edges.get(path.edgeIds().get(i - 1)).to().equals(edge.from())) return false;
    }
    return true;
  }

  static List<Claim> claims(Graph graph, boolean relationQuestion) {
    var claims = new LinkedHashSet<Claim>();
    Map<String, String> names = new LinkedHashMap<>();
    graph.nodes().forEach(n -> names.put(n.id(), n.name()));
    Map<String, Edge> edges = new LinkedHashMap<>();
    graph.edges().forEach(e -> edges.put(e.id(), e));
    Map<String, Long> media = new LinkedHashMap<>();
    graph.evidence().forEach(e -> media.put(e.id(), e.mediaId()));
    for (var path : graph.paths()) {
      for (int i = 0; i < path.edgeIds().size(); i++) {
        var edge = edges.get(path.edgeIds().get(i));
        claims.add(relation(edge, names, path.evidenceIds().get(i)));
      }
      if (path.edgeIds().size() == 2) {
        var first = edges.get(path.edgeIds().getFirst());
        var last = edges.get(path.edgeIds().getLast());
        boolean cross = path.evidenceIds().stream().map(media::get).distinct().count() > 1;
        String text =
            (cross ? "跨课程综合推断" : "两步综合推断")
                + "可通过 "
                + names.get(first.to())
                + " 将 "
                + names.get(first.from())
                + " 与 "
                + names.get(last.to())
                + " 联系起来，"
                + "两条引文分别支持其中一步。";
        claims.add(new Claim(text, "INFERENCE", path.evidenceIds()));
      }
    }
    if (graph.paths().isEmpty() && relationQuestion) {
      graph.edges().stream()
          .limit(4)
          .forEach(edge -> claims.add(relation(edge, names, edge.evidenceIds().getFirst())));
      String reason = graph.warnings().isEmpty() ? "" : String.join(" ", graph.warnings());
      claims.add(new Claim("所选课程中未能核实完整关系路径。" + reason, "GAP", List.of()));
    }
    return List.copyOf(claims);
  }

  private static Claim relation(Edge edge, Map<String, String> names, String id) {
    return new Claim(
        names.get(edge.from()) + " " + edge.predicate() + " " + names.get(edge.to()),
        "RELATION",
        List.of(id));
  }
}
