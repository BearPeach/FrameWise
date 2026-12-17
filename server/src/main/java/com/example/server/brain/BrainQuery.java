package com.example.server.brain;

import static com.example.server.brain.Brain.*;

import com.example.server.service.AgentExecutionBudget;
import com.example.server.service.AgentTelemetry;
import com.example.server.service.AnalysisDispatchService;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class BrainQuery {
  private final BrainCatalog catalog;
  private final BrainSearch search;
  private final BrainGraph graph;
  private final DeepSeekUtils llm;
  private final AnalysisDispatchService dispatch;
  private final AgentTelemetry telemetry;
  private final ObjectMapper json;
  private final ExecutorService graphPool =
      new ThreadPoolExecutor(
          2,
          4,
          60,
          TimeUnit.SECONDS,
          new ArrayBlockingQueue<>(8),
          new ThreadPoolExecutor.AbortPolicy());

  public BrainQuery(
      BrainCatalog catalog,
      BrainSearch search,
      BrainGraph graph,
      DeepSeekUtils llm,
      AnalysisDispatchService dispatch) {
    this(catalog, search, graph, llm, dispatch, null, new ObjectMapper());
  }

  @Autowired
  public BrainQuery(
      BrainCatalog catalog,
      BrainSearch search,
      BrainGraph graph,
      DeepSeekUtils llm,
      AnalysisDispatchService dispatch,
      AgentTelemetry telemetry,
      ObjectMapper json) {
    this.catalog = catalog;
    this.search = search;
    this.graph = graph;
    this.llm = llm;
    this.dispatch = dispatch;
    this.telemetry = telemetry;
    this.json = json;
  }

  @PreDestroy
  void close() {
    graphPool.shutdownNow();
  }

  static String text(String s, boolean emptyAllowed) {
    String trimmed = Objects.requireNonNullElse(s, "").strip();
    if ((!emptyAllowed && trimmed.isEmpty()) || trimmed.length() > 500)
      throw new IllegalArgumentException("检索问题须为 1 至 500 个字符");
    return trimmed;
  }

  Graph boundedGraph(Scope scope, String query) {
    Future<Graph> work = null;
    try {
      work = graphPool.submit(() -> graph.explore(scope, query));
      return work.get(
          Math.min(4500, AgentExecutionBudget.remainingMillis()), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("查询已取消");
    } catch (TimeoutException | ExecutionException | RejectedExecutionException e) {
      return Graph.empty("图谱服务暂不可用，关系路径尚未核实，请查看原文。");
    } finally {
      if (work != null && !work.isDone()) work.cancel(true);
    }
  }

  public Graph explore(long user, long kb, List<Long> ids, String q) {
    var scope = catalog.scope(user, kb, ids);
    var result = boundedGraph(scope, text(q, true));
    catalog.verify(scope);
    return result;
  }

  public Answer ask(
      long user,
      long kb,
      List<Long> ids,
      String raw,
      String rawMode,
      boolean rerank,
      boolean generate) {
    return ask(user, kb, ids, raw, rawMode, rerank, generate, false);
  }

  Answer ask(
      long user,
      long kb,
      List<Long> ids,
      String raw,
      String rawMode,
      boolean rerank,
      boolean generate,
      boolean compare) {
    long start = System.nanoTime();
    String query = text(raw, false);
    String mode = mode(rawMode);
    var scope = authorized(user, kb, ids, mode, generate);
    boolean trace = BrainGraph.probe(mode, query);
    Graph g = trace ? boundedGraph(scope, query) : Graph.empty();
    String route = BrainGraph.answerMode(mode, g, generate);
    Answer base =
        generate
            ? search.lookup(scope, query, compare).answer(route, rerank, g, true)
            : compare
                ? search.lookup(scope, query, true).answer(route, rerank, g)
                : search.search(scope, query, route, rerank, g);
    return finish(scope, query, base, BrainGraph.probe(route, query), generate, start);
  }

  static String mode(String rawMode) {
    String mode = Objects.requireNonNullElse(rawMode, "AUTO").strip().toUpperCase(Locale.ROOT);
    if (!Set.of("TEXT", "VECTOR", "HYBRID", "AUTO", "GRAPH").contains(mode))
      throw new IllegalArgumentException("未知检索方式");
    return mode;
  }

  Scope authorized(long user, long kb, List<Long> ids, String mode, boolean generate) {
    var scope = catalog.scope(user, kb, ids);
    // All remote retrieval and optional generation share a single request quota check.
    if (generate || !mode.equals("TEXT")) dispatch.requireAiQuota(user);
    return scope;
  }

  Answer finish(
      Scope scope, String query, Answer base, boolean trace, boolean generate, long start) {
    var warnings = new LinkedHashSet<>(base.warnings());
    warnings.addAll(base.graph().warnings());
    var claims = new ArrayList<>(base.claims());
    var selected = new LinkedHashMap<String, String>();
    var originals = new LinkedHashMap<String, Evidence>();
    for (var hit : base.hits()) {
      Evidence e = hit.evidence();
      var original = scope.window().get(e.id());
      if (!ClaimVerifier.textual(e)
          || !ClaimVerifier.textual(original)
          || !e.version().equals(scope.versions().get(e.mediaId()))
          || !original.excerpt(e.source(), e.quote()).equals(e)
          || e.quote() == null
          || e.quote().isBlank()
          || !original.text().contains(e.quote())) continue;
      selected.put(e.id(), e.quote().substring(0, Math.min(1200, e.quote().length())));
      originals.put(e.id(), original);
      if (selected.size() >= 8) break;
    }
    // Never let prose generation invent a missing graph edge or override a refusal.
    if (generate
        && !selected.isEmpty()
        && !trace
        && claims.stream().noneMatch(c -> c.kind().equals("REFUSAL"))) {
      catalog.verify(scope);
      try (var budget = AgentExecutionBudget.open(45_000);
          var usage = telemetry == null ? null : telemetry.openRequestUsage()) {
        var draft = ClaimVerifier.summarize(query, selected, llm, json);
        if (draft != null && draft.items() != null && draft.items().isEmpty()) {
          catalog.verify(scope);
          return new Answer(
              List.of(new Claim("摘要核对未找到能回答该问题的原文，请调整问题或扩大课程范围。", "REFUSAL", List.of())),
              List.of(),
              Graph.empty(),
              List.copyOf(warnings),
              TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
        }
        var extra = grounded(draft, selected);
        if (extra.isEmpty()) warnings.add("摘要不可用或未通过逐字引文核对，已保留原文。");
        else {
          catalog.verify(scope);
          var assessment = ClaimVerifier.review(query, extra, originals, llm, json);
          String rejection = ClaimVerifier.rejection(assessment.verdicts(), extra.size());
          if (Boolean.TRUE.equals(assessment.requiresPath())) {
            catalog.verify(scope);
            return new Answer(
                List.of(new Claim("该问题需要逐步核实关系路径，当前引文不足以证明，请使用查图或深度思考。", "GAP", List.of())),
                base.hits(),
                base.graph(),
                List.copyOf(warnings),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
          }
          if (assessment.coverage() == ClaimVerifier.Coverage.INSUFFICIENT) {
            catalog.verify(scope);
            return new Answer(
                List.of(new Claim(assessment.missing() + "，暂时无法作答。", "REFUSAL", List.of())),
                List.of(),
                Graph.empty(),
                List.copyOf(warnings),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
          }
          if (rejection == null) {
            // Retrieval candidates can overlap a keyword without supporting the answer.
            // Keep only the sources the independent review actually examined.
            var cited = new HashSet<String>();
            extra.forEach(claim -> cited.addAll(claim.evidenceIds()));
            var supported = new ArrayList<>(extra);
            claims.stream().filter(c -> c.kind().equals("GAP")).forEach(supported::add);
            if (assessment.coverage() == ClaimVerifier.Coverage.PARTIAL)
              supported.add(new Claim(assessment.missing() + "，仅列出已核实的部分。", "GAP", List.of()));
            catalog.verify(scope);
            return new Answer(
                List.copyOf(supported),
                base.hits().stream().filter(h -> cited.contains(h.evidence().id())).toList(),
                Graph.empty(),
                List.copyOf(warnings),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
          } else warnings.add(rejection + "，已隐藏摘要并保留原文。");
        }
      } catch (AgentExecutionBudget.DeadlineExceededException
          | com.example.server.service.AgentLoopService.BudgetExceededException exhausted) {
        warnings.add("摘要已达时间或用量上限，已保留检索证据。");
      }
      var gap = AnswerSupport.missing(query, List.copyOf(selected.values()));
      if (gap != null) {
        catalog.verify(scope);
        return new Answer(
            List.of(new Claim(gap, "REFUSAL", List.of())),
            List.of(),
            Graph.empty(),
            List.copyOf(warnings),
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
      }
    }
    catalog.verify(scope);
    return new Answer(
        List.copyOf(claims),
        base.hits(),
        base.graph(),
        List.copyOf(warnings),
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
  }

  static List<Claim> grounded(DeepSeekUtils.LibraryDraft draft, Map<String, String> sources) {
    if (draft == null || draft.items() == null) return List.of();
    var accepted = new ArrayList<Claim>();
    for (var item : draft.items()) {
      if (item == null || item.id() == null || item.text() == null || item.quote() == null)
        continue;
      String origin = sources.get(item.id());
      String quote = item.quote().strip(), text = item.text().strip();
      if (origin == null
          || quote.codePointCount(0, quote.length()) < 4
          || quote.length() > 400
          || !origin.contains(quote)
          || text.isBlank()
          || text.length() > 360
          || text.matches("(?si).*(https?://|\\d+:\\d+|\\d+ms|<[^>]*>).*")) continue;
      accepted.add(
          new Claim(text, "SUMMARY", List.of(item.id()), List.of(new Quote(item.id(), quote))));
      if (accepted.size() == 4) break;
    }
    return List.copyOf(accepted);
  }
}
