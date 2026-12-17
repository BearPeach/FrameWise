package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static com.example.server.brain.GraphFacts.*;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Directed paths over assertions already restricted to this request. */
final class GraphPaths {
  private final Map<String, Term> terms = new LinkedHashMap<>();
  private final Map<String, Set<String>> mentions = new HashMap<>();
  private final Map<String, Edge> edges = new LinkedHashMap<>();
  private final Map<String, Evidence> evidence = new LinkedHashMap<>();
  private final Set<String> shown = new LinkedHashSet<>();
  private final Set<Edge> visible = new LinkedHashSet<>();
  private final List<Path> paths = new ArrayList<>();
  private final List<String> warnings;
  private final String kb;
  private static final int LIMIT = 24;

  private final Map<String, Set<String>> neighbors = new HashMap<>();
  private List<List<Fact>> routes = List.of();
  private boolean remote;

  private GraphPaths(
      Scope scope,
      List<Fact> facts,
      List<String> warnings,
      EntityAlignment alignment,
      boolean plan) {
    this.warnings = new ArrayList<>(warnings);
    kb = Long.toString(scope.kbId());
    Map<String, Evidence> sources = new HashMap<>();
    for (var e : scope.evidence())
      if (e.version().equals(scope.versions().get(e.mediaId()))) sources.put(e.id(), e);
    Map<String, Set<String>> citations = new LinkedHashMap<>();
    Set<String> superseded = new HashSet<>();
    for (var raw : facts) {
      var e = sources.get(raw.evidenceId());
      if (!plan && !raw.supportedBy(e)) continue;
      var fact = alignment.align(raw);
      if (fact.relation()) {
        String left = id(kb, fact.subject().key()), right = id(kb, fact.object().key());
        if (left.equals(right)) continue;
        neighbors.computeIfAbsent(left, k -> new HashSet<>()).add(right);
        neighbors.computeIfAbsent(right, k -> new HashSet<>()).add(left);
      }
      if (plan) {
        terms.put(id(kb, fact.subject().key()), fact.subject());
        if (fact.relation()) terms.put(id(kb, fact.object().key()), fact.object());
        continue;
      }
      includeQuote(e, fact);
      String a = node(fact.subject(), e.id());
      if (!fact.relation()) continue;
      String b = node(fact.object(), e.id());
      String key = id(a, fact.predicate(), b);
      String base = basePredicate(fact.predicate());
      if (!base.equals(fact.predicate())) superseded.add(id(a, base, b));
      citations.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(e.id());
      edges.putIfAbsent(key, new Edge(key, a, b, fact.predicate(), List.of()));
    }
    // Recompute after scope filtering. The broader edge remains available if
    // the independently cited, qualified edge is removed from the selection.
    superseded.forEach(edges::remove);
    edges.replaceAll(
        (key, e) ->
            new Edge(
                key,
                e.from(),
                e.to(),
                e.predicate(),
                citations.get(key).stream().limit(20).toList()));
  }

  private void includeQuote(Evidence e, Fact fact) {
    Evidence previous = evidence.get(e.id());
    if (previous == null) {
      evidence.put(e.id(), e.excerpt(fact.source(), fact.quote()));
      return;
    }
    if (previous.source().equals("ASR+OCR")
        || (previous.source().equals(fact.source()) && previous.quote().contains(fact.quote())))
      return;
    // A segment can support multiple nodes and edges. Never let the first
    // excerpt hide a second edge or a mention in another modality.
    String modality = previous.source().equals(fact.source()) ? fact.source() : "ASR+OCR";
    String quote =
        switch (modality) {
          case "ASR" -> e.transcript();
          case "OCR" -> String.join("\n", e.ocrTexts());
          default -> e.text();
        };
    evidence.put(e.id(), e.excerpt(modality, quote));
  }

  private String node(Term term, String evidenceId) {
    String key = id(kb, term.key());
    terms.merge(
        key,
        term,
        (a, b) ->
            a.aliases().containsAll(b.aliases())
                ? a
                : new Term(
                    a.key(),
                    a.name(),
                    a.type(),
                    Stream.concat(a.aliases().stream(), b.aliases().stream()).distinct().toList()));
    mentions.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(evidenceId);
    return key;
  }

  private record Match(int start, int end, String key) {}

  private static final Pattern IDENTIFIER = Pattern.compile("[a-zA-Z][a-zA-Z0-9_+#.\\-]*");
  private static final Pattern PAIR =
      Pattern.compile("(?:和|与|跟|到|之间|\\band\\b|\\bbetween\\b|→|->)", Pattern.CASE_INSENSITIVE);
  private static final Set<String> QUESTION_WORDS =
      Set.of(
          "what",
          "which",
          "where",
          "how",
          "why",
          "does",
          "do",
          "is",
          "can",
          "relationship",
          "connection",
          "between",
          "the",
          "in",
          "are",
          "explain",
          "show",
          "describe",
          "use",
          "uses");
  private boolean ambiguous;

  private List<String> seeds(String query) {
    String q = norm(query);
    List<Match> found = new ArrayList<>();
    for (var entry : terms.entrySet()) {
      Term t = entry.getValue();
      for (String name : Stream.concat(Stream.of(t.name()), t.aliases().stream()).toList()) {
        String s = norm(name);
        int i = q.indexOf(s);
        while (i >= 0) {
          int end = i + s.length();
          if ((i == 0 || !word(s.charAt(0)) || !word(q.charAt(i - 1)))
              && (end == q.length() || !word(s.charAt(s.length() - 1)) || !word(q.charAt(end)))) {
            found.add(new Match(i, end, entry.getKey()));
            break;
          }
          i = q.indexOf(s, i + 1);
        }
      }
    }
    // Resolve a shared alias only when a second unambiguous query term singles out
    // one neighbour. Equal support stays ambiguous, including for acronym-only queries.
    var choices = new HashMap<String, Set<String>>();
    for (var m : found)
      choices.computeIfAbsent(m.start() + ":" + m.end(), k -> new HashSet<>()).add(m.key());
    var context = new HashSet<String>();
    choices.values().stream().filter(group -> group.size() == 1).forEach(context::addAll);
    for (var group : choices.values())
      if (group.size() > 1) {
        var matches =
            group.stream()
                .filter(
                    key ->
                        context.contains(key)
                            || !Collections.disjoint(
                                neighbors.getOrDefault(key, Set.of()), context))
                .toList();
        if (matches.size() == 1) group.retainAll(matches);
      }
    found.removeIf(m -> !choices.get(m.start() + ":" + m.end()).contains(m.key()));
    found.sort(
        Comparator.comparingInt(Match::start)
            .thenComparing(Comparator.comparingInt(Match::end).reversed()));
    Set<String> result = new LinkedHashSet<>();
    Match last = null;
    for (Match m : found) {
      if (last != null && m.start() < last.end()) {
        if (m.start() != last.start() || m.end() != last.end()) continue;
        if (!m.key().equals(last.key())) ambiguous = true;
      }
      result.add(m.key());
      last = m;
    }
    return result.stream().limit(LIMIT).toList();
  }

  private static boolean word(char c) {
    return c < 128 && (c == '_' || Character.isLetterOrDigit(c));
  }

  private void checkMissingEndpoint(String query, String key) {
    Term known = terms.get(key);
    String rest = query;
    for (String label :
        Stream.concat(Stream.of(known.name()), known.aliases().stream())
            .sorted(Comparator.comparingInt(String::length).reversed())
            .toList()) {
      rest =
          Pattern.compile(Pattern.quote(label), Pattern.CASE_INSENSITIVE)
              .matcher(rest)
              .replaceAll(" ");
    }
    var other =
        IDENTIFIER
            .matcher(rest)
            .results()
            .map(m -> m.group())
            .filter(s -> Character.isUpperCase(s.charAt(0)) && !QUESTION_WORDS.contains(norm(s)))
            .findFirst();
    if (other.isEmpty() && !PAIR.matcher(rest).find()) return;
    var first = starts(key);
    int knownStart =
        Stream.concat(Stream.of(known.name()), known.aliases().stream())
            .mapToInt(s -> norm(query).indexOf(norm(s)))
            .filter(i -> i >= 0)
            .min()
            .orElse(0);
    if (!first.isEmpty() && (other.isEmpty() || query.indexOf(other.get()) > knownStart))
      missingBridge(first, other.orElse("目标概念"));
    else warnings.add("缺少第一跳证据，未找到另一端概念的关系原文。");
  }

  private void path(List<Edge> route) {
    if (paths.size() >= 6) return;
    visible.addAll(route);
    paths.add(
        new Path(
            route.stream().map(Edge::id).toList(),
            route.stream().map(e -> e.evidenceIds().getFirst()).toList()));
  }

  private void connect(String a, String b) {
    var accepted = new LinkedHashSet<List<Edge>>();
    for (var route : routes) {
      var path = new ArrayList<Edge>();
      String at = a;
      for (var fact : route) {
        String left = id(kb, fact.subject().key()), right = id(kb, fact.object().key());
        var edge = edges.get(id(left, fact.predicate(), right));
        if (!at.equals(left) || edge == null || !edge.evidenceIds().contains(fact.evidenceId()))
          break;
        path.add(edge);
        at = right;
      }
      if (path.size() == route.size() && at.equals(b)) accepted.add(path);
    }
    if (!accepted.isEmpty()) {
      int length = accepted.stream().mapToInt(List::size).min().orElseThrow();
      accepted.stream().filter(p -> p.size() == length).forEach(this::path);
      return;
    }
    // Missing or lagging projections must not erase a locally proven route.
    int before = paths.size();
    localConnect(a, b);
    if (remote && paths.size() > before && warnings.stream().noneMatch(w -> w.contains("Neo4j")))
      warnings.add("Neo4j 路径尚未同步，已根据 MySQL 中的原文证据补全。");
  }

  private void localConnect(String a, String b) {
    List<Edge> first = edges.values().stream().filter(e -> e.from().equals(a)).toList();
    for (var e : first) if (e.to().equals(b)) path(List.of(e));
    if (!paths.isEmpty()) return;
    Map<String, List<Edge>> incoming = new HashMap<>();
    for (var e : edges.values())
      if (e.to().equals(b)) incoming.computeIfAbsent(e.from(), k -> new ArrayList<>()).add(e);
    for (var e : first)
      for (var next : incoming.getOrDefault(e.to(), List.of())) path(List.of(e, next));
  }

  private List<Edge> starts(String key) {
    return edges.values().stream()
        .filter(e -> e.from().equals(key))
        .sorted(
            Comparator.comparingInt(
                    (Edge e) ->
                        e.predicate().equals(GraphFacts.basePredicate(e.predicate())) ? 1 : 0)
                .thenComparing(Edge::id))
        .limit(3)
        .toList();
  }

  private void missingBridge(List<Edge> first, String end) {
    visible.addAll(first);
    String names =
        first.stream()
            .map(e -> terms.get(e.to()).name())
            .distinct()
            .collect(java.util.stream.Collectors.joining("、"));
    warnings.add("缺少第二跳证据，未找到从 " + names + " 到 " + end + " 的直接关系原文。");
  }

  private void gap(String a, String b) {
    String start = terms.get(a).name(), end = terms.get(b).name();
    var first = starts(a);
    if (!first.isEmpty()) {
      missingBridge(first, end);
      return;
    }
    for (var e : edges.values())
      if (e.to().equals(b)) {
        visible.add(e);
        warnings.add("缺少第一跳证据，未找到从 " + start + " 到 " + terms.get(e.from()).name() + " 的直接关系原文。");
        return;
      }
    warnings.add("未找到从 " + start + " 到 " + end + " 的有向关系证据，共同出现不足以证明联系。");
  }

  private void select(String query) {
    boolean browse = query.isBlank();
    var keys = seeds(query);
    shown.addAll(keys);
    if (!browse && keys.isEmpty()) {
      warnings.add("所选课程中未找到匹配的概念。");
      return;
    }
    if (ambiguous) warnings.add("缩写有多种含义，请用全称查询，未合并同名概念。");
    else if (keys.size() == 2) {
      String a = keys.getFirst(), b = keys.getLast();
      connect(a, b);
      if (paths.isEmpty() && neutral(query)) connect(b, a);
      if (paths.isEmpty()) gap(a, b);
    } else if (keys.size() > 2) warnings.add("请指定两个概念查询路径。");
    int before = warnings.size();
    if (keys.size() == 1) checkMissingEndpoint(query, keys.getFirst());
    boolean missing = warnings.size() > before;
    for (var e : edges.values()) {
      if (!browse && !keys.contains(e.from()) && !keys.contains(e.to())) continue;
      if (visible.size() >= LIMIT) {
        warnings.add("仅显示部分邻接关系。");
        break;
      }
      visible.add(e);
      if (!missing && !ambiguous && keys.size() == 1) path(List.of(e));
    }
    for (var edge : visible) {
      shown.add(edge.from());
      shown.add(edge.to());
    }
    if (browse) terms.keySet().stream().limit(LIMIT).forEach(shown::add);
    if (visible.isEmpty()) warnings.add("仅有概念提及，未找到有直接引文的关系。");
  }

  static Graph resolve(Scope scope, String query, List<Fact> facts, List<String> warnings) {
    var verified =
        facts.stream().filter(f -> f.supportedBy(scope.window().get(f.evidenceId()))).toList();
    return finish(
        new GraphPaths(scope, verified, warnings, new EntityAlignment(verified), false),
        Objects.toString(query, "").strip());
  }

  static Graph explore(
      Scope scope,
      String raw,
      Map<GraphNeo.Source, List<Fact>> sources,
      GraphNeo neo,
      List<String> warnings) {
    return explore(
        scope,
        raw,
        sources.values().stream().flatMap(Collection::stream).toList(),
        keys -> sources,
        neo,
        warnings);
  }

  static Graph explore(
      Scope scope,
      String raw,
      List<Fact> dictionary,
      java.util.function.Function<Set<String>, Map<GraphNeo.Source, List<Fact>>> load,
      GraphNeo neo,
      List<String> warnings) {
    String query = Objects.toString(raw, "").strip();
    var alignment = new EntityAlignment(dictionary);
    var plan = new GraphPaths(scope, dictionary, warnings, alignment, true);
    var keys = plan.seeds(query);
    var targets = new LinkedHashSet<>(keys);
    if (query.isBlank()) plan.terms.keySet().stream().limit(LIMIT).forEach(targets::add);
    var rawKeys = new LinkedHashSet<String>();
    for (var k : targets) rawKeys.addAll(alignment.keys(plan.terms.get(k).key()));
    var sources = load.apply(rawKeys);
    var facts = sources.values().stream().flatMap(Collection::stream).toList();
    boolean remote = keys.size() == 2 && !plan.ambiguous && neo.enabled();
    List<List<Fact>> routes =
        remote
            ? neo.paths(
                sources,
                alignment,
                plan.terms.get(keys.getFirst()).key(),
                plan.terms.get(keys.getLast()).key(),
                neutral(query),
                warnings)
            : List.of();
    var wanted = new LinkedHashSet<String>();
    routes.forEach(path -> path.forEach(f -> wanted.add(f.evidenceId())));
    // Reserve one mention per target even when the first concept has hundreds of citations.
    var remaining = new HashSet<>(targets);
    var adjacent = new LinkedHashSet<String>();
    var mentions = new LinkedHashSet<String>();
    for (var rawFact : facts) {
      var f = alignment.align(rawFact);
      String a = id(plan.kb, f.subject().key()),
          b = f.relation() ? id(plan.kb, f.object().key()) : "";
      if (!targets.contains(a) && !targets.contains(b)) continue;
      if (remaining.remove(a) | remaining.remove(b)) wanted.add(f.evidenceId());
      (f.relation() ? adjacent : mentions).add(f.evidenceId());
    }
    for (var group : List.of(adjacent, mentions))
      for (var eid : group) {
        if (wanted.size() >= 128) break;
        wanted.add(eid);
      }
    if (!wanted.containsAll(adjacent)) warnings.add("候选关系较多，已限制邻接证据数量。");
    scope.window().load(wanted, 's');
    var selected = facts.stream().filter(f -> wanted.contains(f.evidenceId())).toList();
    var g = new GraphPaths(scope, selected, warnings, alignment, false);
    g.remote = remote;
    g.routes = routes.stream().map(path -> path.stream().map(alignment::align).toList()).toList();
    g.ambiguous = plan.ambiguous;
    return finish(g, query);
  }

  private static boolean neutral(String query) {
    return query.matches("(?is).*(?:联系|关系|关联|between|related|connection).*");
  }

  private static Graph finish(GraphPaths g, String query) {
    g.select(query);
    var ids = new LinkedHashSet<String>();
    g.visible.forEach(e -> ids.addAll(e.evidenceIds()));
    var nodes =
        g.shown.stream()
            .map(
                key -> {
                  Term t = g.terms.get(key);
                  var refs = g.mentions.get(key).stream().limit(30).toList();
                  ids.addAll(refs);
                  return new Node(key, t.name(), t.type(), t.aliases(), refs);
                })
            .toList();
    return new Graph(
        nodes,
        List.copyOf(g.visible),
        List.copyOf(g.paths),
        ids.stream().map(g.evidence::get).toList(),
        List.copyOf(g.warnings));
  }
}
