package com.example.server.brain;

import static com.example.server.brain.Brain.*;

import com.example.server.service.AgentExecutionBudget;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public final class BrainSearch {
  private static final Pattern COMPARE =
      Pattern.compile(
          "对比|比较(?!并?交换|和交换)|区别|差别|各自|分别|异同|不同|相同|compare(?!and)|differ|\\bvs\\b",
          Pattern.CASE_INSENSITIVE);
  private static final int PER_COURSE = 12;
  private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
  private final SearchTextIndex text;
  private final BrainVectorIndex vectors;
  private final long timeoutMs;
  private final double threshold;

  private final BgeReranker bge;

  BrainSearch(BrainVectorIndex vectors, String directory, long timeoutMs, double threshold) {
    this(vectors, directory, timeoutMs, threshold, null);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public BrainSearch(
      BrainVectorIndex vectors,
      @Value("${brain.search.index-dir:${user.home}/.videobrain/lucene}") String directory,
      @Value("${brain.search.timeout-ms:4000}") long timeoutMs,
      @Value("${brain.search.vector-threshold:0.55}") double threshold,
      BgeReranker bge) {
    this.bge = bge;
    this.vectors = vectors;
    this.text = new SearchTextIndex(directory);
    this.timeoutMs = Math.max(1, timeoutMs);
    this.threshold = threshold;
  }

  @PreDestroy
  void close() {
    workers.shutdownNow();
    text.close();
  }

  static String key(Evidence e) {
    return e.mediaId() + ":" + e.version();
  }

  private static Map<String, List<Evidence>> chunks(List<Evidence> segments, boolean indexing) {
    Map<String, List<Evidence>> result = new LinkedHashMap<>();
    Set<String> seen = new LinkedHashSet<>();
    for (var e : segments) {
      if (indexing && !key(segments.getFirst()).equals(key(e)))
        throw new IllegalArgumentException("一次只能索引一个视频版本");
      if (!e.indexText().isBlank() && seen.add(e.id()))
        result.computeIfAbsent(e.chunkId(), k -> new ArrayList<>()).add(e);
    }
    if (indexing && result.isEmpty()) throw new IllegalArgumentException("没有可索引的片段");
    return result;
  }

  public void indexText(List<Evidence> segments) {
    var blocks = SemanticPassages.index(chunks(segments, true));
    text.replace(key(segments.getFirst()), blocks);
  }

  public boolean hasText(long mediaId, String version) {
    return text.has(mediaId + ":" + version);
  }

  public void indexVectors(List<Evidence> segments) {
    var blocks = SemanticPassages.index(chunks(segments, true));
    vectors.index(segments.getFirst(), blocks);
  }

  public void delete(long mediaId, String version) {
    text.replace(mediaId + ":" + version, Map.of());
    vectors.delete(mediaId, version);
  }

  public Answer search(Scope scope, String query, String mode, boolean rerank, Graph graph) {
    return lookup(scope, query, false).answer(mode, rerank, graph);
  }

  Lookup lookup(Scope scope, String query, boolean compare) {
    return new Lookup(scope, query, compare);
  }

  /** A single question owns this scope, optional lexical probe and any local supplements. */
  final class Lookup {
    private final long start = System.nanoTime();
    private final Scope scope;
    private final String query;
    private final boolean compare;
    private final Set<String> keys = new LinkedHashSet<>();
    private final Map<String, Evidence> current = new LinkedHashMap<>();
    private final Set<String> terms;
    private final Set<String> warnings = new LinkedHashSet<>();
    private final Map<Long, Evidence> extra = new LinkedHashMap<>();
    private Map<String, Integer> observed;
    private boolean vectorRequested;

    private Lookup(Scope scope, String query, boolean compare) {
      if (scope.versions().isEmpty()) throw new IllegalArgumentException("请勾选课程");
      if (query == null || query.isBlank()) throw new IllegalArgumentException("请输入检索问题");
      this.scope = scope;
      this.query = query;
      this.compare = compare || COMPARE.matcher(query).find();
      scope.versions().forEach((id, v) -> keys.add(id + ":" + v));
      terms = text.tokens(query, true);
    }

    boolean comparison() {
      return compare;
    }

    boolean vectorRequested() {
      return vectorRequested;
    }

    private Future<List<String>> lexical(boolean exact) {
      return workers.submit(
          () -> text.search(keys, terms, Math.max(48, PER_COURSE * keys.size()), exact));
    }

    Set<Long> probe(boolean textOnly) {
      if (observed == null) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        observed =
            ranks(
                await(
                    lexical(textOnly && SearchTextIndex.shortKeyword(query)),
                    deadline,
                    "文本",
                    warnings),
                scope.window());
      }
      var covered = new LinkedHashSet<Long>();
      observed.keySet().forEach(id -> covered.add(scope.window().course(id)));
      return covered;
    }

    // Only inspect an original, in-scope quotation. Cap both scan length and per-course work.
    int supplement(Set<Long> targets, Pattern literal, Set<String> aliases) {
      if (aliases.size() == 1 && aliases.contains(query) && SearchTextIndex.shortKeyword(query))
        return 0;
      var missing = new LinkedHashSet<String>();
      targets.forEach(id -> missing.add(id + ":" + scope.versions().get(id)));
      var expanded = text.tokens(String.join(" ", aliases), true);
      var matches =
          await(
              workers.submit(() -> text.search(missing, expanded, 48)),
              System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs),
              "别名",
              warnings);
      scope.window().load(matches, 'c');
      var examined = new HashMap<Long, Integer>();
      var chars = new HashMap<Long, Integer>();
      for (var e : scope.evidence()) {
        long id = e.mediaId();
        if (!targets.contains(id)
            || extra.containsKey(id)
            || examined.merge(id, 1, Integer::sum) > 48) continue;
        int budget = Math.min(4096, 32768 - chars.getOrDefault(id, 0));
        for (int i = -1; i < Math.min(e.ocrTexts().size(), 24) && budget > 0; i++) {
          String line = i < 0 ? e.transcript() : e.ocrTexts().get(i);
          int length = Math.min(budget, line.length());
          budget -= length;
          chars.merge(id, length, Integer::sum);
          if (literal.matcher(line).region(0, length).find()) {
            extra.put(id, e.excerpt(i == -1 ? "ASR" : "OCR", line));
            break;
          }
        }
      }
      return extra.size();
    }

    Answer answer(String mode, boolean rerank, Graph graph) {
      return answer(mode, rerank, graph, false);
    }

    Answer answer(String mode, boolean rerank, Graph graph, boolean modelReview) {
      return resolve(mode, rerank, graph, true, modelReview);
    }

    // Tools collect evidence for subquestions. Only the complete question is assessed.
    Answer candidates(String mode, boolean rerank) {
      return resolve(mode, rerank, Graph.empty(), false, false);
    }

    private Answer resolve(
        String mode, boolean rerank, Graph graph, boolean assess, boolean modelReview) {
      String route = BrainQuery.mode(mode);
      boolean relation = BrainGraph.probe(route, query);
      scope.evidence().forEach(e -> current.put(e.id(), e));
      var checked = SearchGraphEvidence.validate(graph, current);
      warnings.addAll(checked.warnings());
      long remaining = Math.min(timeoutMs, AgentExecutionBudget.remainingMillis());
      long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(remaining);
      boolean exact = route.equals("TEXT") && SearchTextIndex.shortKeyword(query);
      Future<List<String>> lexical =
          route.equals("VECTOR") || observed != null ? null : lexical(exact);
      boolean complete = observed != null && route.equals("AUTO") && !checked.paths().isEmpty();
      vectorRequested = !route.equals("TEXT") && !complete;
      Future<List<String>> semantic =
          !vectorRequested
              ? null
              : workers.submit(
                  () -> {
                    try (var budget = AgentExecutionBudget.open(remaining)) {
                      return vectors.search(keys, query, PER_COURSE, threshold);
                    }
                  });
      Map<String, Integer> textRanks =
          route.equals("VECTOR")
              ? Map.of()
              : observed != null
                  ? observed
                  : ranks(await(lexical, deadline, "文本", warnings), scope.window());
      var vectorRanks = ranks(await(semantic, deadline, "向量", warnings), scope.window());
      var candidates = new LinkedHashSet<>(textRanks.keySet());
      candidates.addAll(vectorRanks.keySet());
      // Rank identifiers before touching transcript or OCR columns. Give each course a
      // first hit before filling the remaining budget, including in comparison mode.
      var ordered =
          candidates.stream()
              .sorted(
                  Comparator.<String>comparingDouble(
                          id -> rrf(textRanks.get(id), vectorRanks.get(id)))
                      .reversed())
              .toList();
      var chosen = new LinkedHashSet<String>();
      var courses = new LinkedHashSet<Long>();
      for (String id : ordered) if (courses.add(scope.window().course(id))) chosen.add(id);
      for (String id : ordered) {
        if (chosen.size() >= 48) break;
        chosen.add(id);
      }
      scope.window().load(chosen, 'c');
      scope.evidence().forEach(e -> current.put(e.id(), e));
      var blocks =
          SemanticPassages.candidates(chunks(List.copyOf(current.values()), false), chosen);
      var ranked = new ArrayList<Hit>();
      String literal = assess && !relation ? AnswerSupport.literal(query) : "";
      var eligible = new LinkedHashMap<String, List<Passage>>();
      for (String chunk : chosen) {
        if (!blocks.containsKey(chunk)) continue;
        var passages = new ArrayList<Passage>();
        for (var piece : blocks.get(chunk)) {
          if (exact && !piece.quote().contains(query)) continue;
          if (!literal.isBlank()
              && ("VISION".equals(piece.source())
                  || !GraphFacts.norm(piece.quote()).contains(literal))) continue;
          var e = current.get(piece.id()).excerpt(piece.source(), piece.quote());
          var value = coverage(e.quote(), terms);
          if (value > 0 || vectorRanks.containsKey(chunk)) passages.add(new Passage(e, value));
        }
        passages.sort(Comparator.comparingDouble(Passage::coverage).reversed());
        if (!passages.isEmpty()) eligible.put(chunk, passages);
      }
      boolean remote = rerank && !route.equals("TEXT") && bge != null;
      var scores = new HashMap<Passage, Double>();
      if (remote && !eligible.isEmpty()) {
        // Round-robin across chunks, so a long legacy block cannot exhaust the request.
        var pool = new LinkedHashSet<Passage>();
        for (int i = 0; pool.size() < BgeReranker.LIMIT; i++) {
          boolean more = false;
          for (var group : eligible.values())
            if (i < group.size()) {
              more = true;
              pool.add(group.get(i));
              if (pool.size() == BgeReranker.LIMIT) break;
            }
          if (!more) break;
        }
        try {
          var values = bge.score(query, pool.stream().map(p -> p.evidence().quote()).toList());
          int j = 0;
          for (var p : pool) scores.put(p, values[j++]);
        } catch (RuntimeException unavailable) {
          AgentExecutionBudget.propagateCancellation(unavailable);
          warnings.add("语义重排不可用，已退回本地词项排序。");
        }
      }
      eligible.forEach(
          (chunk, group) -> {
            var best = group.getFirst();
            for (var p : group)
              if (scores.getOrDefault(p, -1d) > scores.getOrDefault(best, -1d)) best = p;
            var t = textRanks.get(chunk);
            var v = vectorRanks.get(chunk);
            double score = rrf(t, v) * (rerank ? 1 + best.coverage() : 1);
            if (scores.containsKey(best)) score = 0.9 * scores.get(best) + 0.1 * rrf(t, v) * 30;
            else if (!scores.isEmpty())
              // Never invent a zero relevance judgment for candidates outside the service cap.
              score = rrf(t, v);
            ranked.add(new Hit(best.evidence(), t, v, score));
          });
      ranked.sort(
          Comparator.comparingDouble(Hit::score).reversed().thenComparing(h -> h.evidence().id()));

      var claims = new ArrayList<>(SearchGraphEvidence.claims(checked, relation));
      var pinned = new LinkedHashMap<String, Hit>();
      checked.evidence().forEach(e -> pinned.put(e.id(), hit(e, textRanks, vectorRanks, 1)));
      var results = new LinkedHashMap<String, Hit>();
      claims.forEach(
          claim -> claim.evidenceIds().forEach(id -> results.putIfAbsent(id, pinned.get(id))));
      // Preserve exact local matches for courses missed by BM25, without fabricating ranks.
      for (var e : extra.values()) {
        if (!literal.isBlank() && !GraphFacts.norm(e.quote()).contains(literal)) continue;
        if (!compare && results.size() >= 12) break;
        results.putIfAbsent(e.id(), hit(e, textRanks, vectorRanks, 1));
      }
      var hits = diversify(results, ranked, compare);
      if (assess
          && (!modelReview || relation || !literal.isBlank())
          && checked.paths().isEmpty()
          && checked.edges().isEmpty()) {
        var gap =
            AnswerSupport.missing(
                query,
                hits.stream()
                    .map(Hit::evidence)
                    .filter(ClaimVerifier::textual)
                    .map(Evidence::quote)
                    .toList());
        if (gap != null)
          return new Answer(
              List.of(new Claim(gap, "REFUSAL", List.of())),
              List.of(),
              Graph.empty(),
              List.copyOf(warnings),
              TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
      }
      appendQuotes(claims, hits, compare, relation, current, scope, warnings, terms);
      return new Answer(
          List.copyOf(claims),
          hits,
          checked,
          List.copyOf(warnings),
          TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }
  }

  private static List<String> await(
      Future<List<String>> future, long deadline, String branch, Set<String> warnings) {
    if (future == null) return List.of();
    try {
      return future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      warnings.add(branch + "检索超时，已略过此路结果。");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      warnings.add(branch + "检索已取消。");
    } catch (ExecutionException e) {
      warnings.add(branch + "检索暂不可用，请检查索引和服务状态。");
    }
    future.cancel(true);
    return List.of();
  }

  private static Map<String, Integer> ranks(List<String> ids, EvidenceWindow window) {
    var ranks = new LinkedHashMap<String, Integer>();
    var counts = new HashMap<Long, Integer>();
    for (String id : ids) {
      var course = window.course(id);
      if (course == null || ranks.containsKey(id)) continue;
      if (counts.merge(course, 1, Integer::sum) <= PER_COURSE) ranks.put(id, ranks.size() + 1);
    }
    return ranks;
  }

  private static Hit hit(
      Evidence evidence, Map<String, Integer> text, Map<String, Integer> vector, double boost) {
    Integer t = text.get(evidence.chunkId());
    Integer v = vector.get(evidence.chunkId());
    return new Hit(evidence, t, v, rrf(t, v) * boost);
  }

  private static double rrf(Integer t, Integer v) {
    return (t == null ? 0 : 1.0 / (60 + t)) + (v == null ? 0 : 1.0 / (60 + v));
  }

  private record Passage(Evidence evidence, double coverage) {}

  private double coverage(String line, Set<String> terms) {
    if (terms.isEmpty()) return 0;
    var words = text.tokens(line, false);
    return (double) terms.stream().filter(words::contains).count() / terms.size();
  }

  private static List<Hit> diversify(Map<String, Hit> results, List<Hit> ranked, boolean compare) {
    var represented = new LinkedHashSet<Long>();
    results.values().forEach(h -> represented.add(h.evidence().mediaId()));
    for (var h : ranked) {
      if (!compare && results.size() >= 12) break;
      if (represented.add(h.evidence().mediaId())) results.putIfAbsent(h.evidence().id(), h);
    }
    for (var h : ranked) {
      if (results.size() >= 12) break;
      results.putIfAbsent(h.evidence().id(), h);
    }
    return List.copyOf(results.values());
  }

  private void appendQuotes(
      List<Claim> claims,
      List<Hit> hits,
      boolean compare,
      boolean relation,
      Map<String, Evidence> current,
      Scope scope,
      Set<String> warnings,
      Set<String> terms) {
    var titles = new LinkedHashMap<Long, String>();
    current.values().forEach(e -> titles.put(e.mediaId(), e.title()));
    var quoted = new LinkedHashSet<Long>();
    var used = new LinkedHashSet<String>();
    claims.forEach(claim -> used.addAll(claim.evidenceIds()));
    for (var hit : hits) {
      var e = hit.evidence();
      if (used.contains(e.id())) {
        quoted.add(e.mediaId());
        continue;
      }
      if (hit.vectorRank() != null && hit.textRank() == null && coverage(e.quote(), terms) == 0)
        warnings.add("语义命中定位到知识块，片段仅供核对，请结合相邻字幕查看。");
      if ((relation && !compare)
          || (compare && quoted.contains(e.mediaId()))
          || (!compare && claims.size() >= 3)) continue;
      var quote = e.quote();
      if (quote.codePointCount(0, quote.length()) > 180)
        quote = quote.substring(0, quote.offsetByCodePoints(0, 180)) + "…";
      if ("VISION".equals(e.source())) {
        claims.add(
            new Claim("《" + e.title() + "》" + quote + "（请回看原片核实）", "VISION", List.of(e.id())));
        continue;
      }
      claims.add(new Claim("《" + e.title() + "》原文“" + quote + "”", "QUOTE", List.of(e.id())));
      quoted.add(e.mediaId());
    }
    if (compare)
      for (long id : scope.versions().keySet()) {
        if (quoted.contains(id)) continue;
        String gap = "《" + titles.getOrDefault(id, "课程 " + id) + "》未找到足以比较的引文。";
        warnings.add(gap);
        claims.add(new Claim(gap, "GAP", List.of()));
      }
    if (hits.isEmpty()) claims.add(new Claim("所选课程中没有找到可核实的依据，暂时无法回答。", "REFUSAL", List.of()));
  }
}
