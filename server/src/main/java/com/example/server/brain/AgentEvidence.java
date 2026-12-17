package com.example.server.brain;

import static com.example.server.brain.Brain.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Agent-local evidence ledger. Only the server maps an opaque handle to a playable source. */
final class AgentEvidence {
  private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
  private static final int MAX_SOURCES = 20;
  private final Scope scope;
  private final String question;
  private final boolean compare, rerank;
  private boolean relation;
  private String suggestedQuery = "";
  private final BrainSearch search;
  private final BrainQuery questions;
  private final List<Step> steps;
  private final Map<String, Evidence> originals = new LinkedHashMap<>();
  private final Map<String, Hit> hits = new LinkedHashMap<>();
  private final Map<String, String> handles = new HashMap<>();
  private final Map<String, List<String>> excerpts = new HashMap<>();
  private final Set<String> requests = new HashSet<>();
  private final Set<String> warnings = new LinkedHashSet<>();
  private final List<Claim> conclusions = new ArrayList<>();
  private Graph graph;
  private int semanticCalls;
  private int reviews;
  private int searches;
  private String deficit;
  private boolean planned;
  private boolean insufficient;
  private boolean abstained;
  private String fallback;

  AgentEvidence(
      Scope scope,
      String question,
      boolean compare,
      boolean rerank,
      BrainSearch search,
      BrainQuery questions,
      List<Step> steps) {
    this.scope = scope;
    this.question = question;
    this.compare = compare;
    this.rerank = rerank;
    this.search = search;
    this.questions = questions;
    this.steps = steps;
    for (var e : scope.evidence())
      if (ClaimVerifier.textual(e)
          && e.version().equals(scope.versions().get(e.mediaId()))
          && e.startMs() >= 0
          && e.endMs() > e.startMs()) originals.put(e.id(), e);
  }

  boolean hasEvidence() {
    return !hits.isEmpty();
  }

  int reviews() {
    return reviews;
  }

  boolean needsEvidence() {
    return deficit != null;
  }

  private boolean missing(String reason) {
    insufficient = true;
    deficit = reason;
    steps.add(new Step("证据评估", reason + "。"));
    return false;
  }

  void stop() {
    if (abstained && !relation && !compare && searches > 0) return;
    if (deficit == null) fallback("回答缺少有效的原文引用");
    else warnings.add(deficit + "，已降级为可核实的原文与证据缺口提示。");
  }

  /**
   * One local search, charged against the same tool budget. A rewrite is only a query, never a
   * claim, handle, course selector or proof. Reuse the ordinary tool and evidence checks.
   */
  String reflect(JsonNode draft, int round) {
    // First-turn abstention can still be checked. Never follow a batch of rejected tool calls
    // by silently executing a retrieval on the model's behalf.
    if ((searches == 0 && round > 1) || hits.size() >= MAX_SOURCES) return null;
    var candidates = new LinkedHashSet<String>();
    candidates.add(suggestedQuery);
    candidates.add(field(draft, "retryQuery", 120));
    candidates.add(question);
    candidates.addAll(GraphFacts.queryAliases(question));
    String query =
        candidates.stream()
            .filter(
                q ->
                    !q.isBlank()
                        && q.length() <= 500
                        && q.codePoints().noneMatch(Character::isISOControl))
            .filter(q -> !requests.contains(requestKey("keywordSearch", q)))
            .findFirst()
            .orElse(null);
    if (query == null) return null;
    steps.add(new Step("反思补检", deficit + "，已在原课程范围内补查字幕与画面文字。"));
    var args = JSON.objectNode().put("query", query).put("need", "补查遗漏的原文依据");
    if (!planned) args.put("plan", "用关键词核实原问题");
    return deficit + "。\n" + execute("keywordSearch", args, round);
  }

  private static String requestKey(String tool, String value) {
    return tool + "\n" + value.replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
  }

  void fallback(String reason) {
    fallback = reason;
    steps.add(new Step("切换到原文检索", reason + "，停止调用模型。"));
  }

  private static String field(JsonNode node, String name, int max) {
    if (node == null || !node.path(name).isTextual()) return "";
    String text = node.path(name).textValue().strip();
    return text.length() > max ? "" : text;
  }

  private String rejected(String reason) {
    steps.add(new Step("未执行工具", reason));
    return JSON.objectNode().put("error", reason).toString();
  }

  String execute(String tool, JsonNode args, int round) {
    boolean segment = tool.equals("getVideoSegment") || tool.equals("expandContext");
    String key = segment ? "id" : "query";
    String value = field(args, key, segment ? 4 : 500);
    String need = field(args, "need", 80);
    if (value.isEmpty()
        || need.isEmpty()
        || !Set.of(key, "need", "plan")
            .containsAll(args.properties().stream().map(Map.Entry::getKey).toList()))
      return rejected("仅允许提交检索词或本轮片段编号、plan 和 need。");
    if (!planned) {
      String plan = field(args, "plan", 160);
      if (plan.isEmpty()) return rejected("首次调用请用 plan 列出待查子问题。");
      planned = true;
      steps.add(new Step("任务规划", plan));
    }
    if (!requests.add(requestKey(tool, value))) return rejected("已查过相同内容，请改写问题或结束检索。");
    if (segment && !hits.containsKey(value)) return rejected("只能读取本轮已命中的片段编号。");
    if ((tool.equals("vectorSearch") || tool.equals("hybridSearch")) && ++semanticCalls > 2)
      return rejected("已用完两次语义检索，请改用本地工具或结束检索。");

    ObjectNode result = JSON.objectNode();
    String label;
    switch (tool) {
      case "keywordSearch", "vectorSearch", "hybridSearch" -> {
        searches++;
        String route =
            tool.equals("keywordSearch")
                ? "TEXT"
                : tool.equals("vectorSearch") ? "VECTOR" : "HYBRID";
        label = route.equals("TEXT") ? "关键词检索" : route.equals("VECTOR") ? "向量检索" : "混合检索";
        var answer = search.lookup(scope, value, compare).candidates(route, rerank);
        warnings.addAll(answer.warnings());
        answer.hits().stream()
            .filter(h -> ClaimVerifier.textual(h.evidence()))
            .limit(5)
            .forEach(h -> offer(result, h, false));
      }
      case "graphSearch" -> {
        searches++;
        label = "关系查证";
        Graph checked = checkGraph(value);
        // Only the original question's path can justify the final answer.
        if (value.equals(question)) graph = checked;
        var evidence = new HashMap<String, Evidence>();
        checked.evidence().forEach(e -> evidence.put(e.id(), e));
        for (var claim : SearchGraphEvidence.claims(checked, true).stream().limit(6).toList()) {
          var proof = result.withArray("relations").addObject().put("text", claim.text());
          for (String id : claim.evidenceIds()) {
            var e = evidence.get(id);
            if (e != null) {
              String handle = offer(result, new Hit(e, null, null, 0), false);
              if (handle != null) proof.withArray("ids").add(handle);
            }
          }
        }
        if (!result.has("evidence"))
          checked.evidence().stream()
              .limit(4)
              .forEach(e -> offer(result, new Hit(e, null, null, 0), false));
      }
      case "getVideoSegment" -> {
        label = "读取原片字幕";
        offer(result, hits.get(value), true);
      }
      case "expandContext" -> {
        label = "扩展上下文";
        Evidence anchor = hits.get(value).evidence();
        for (var neighbor : scope.window().around(anchor))
          offer(result, new Hit(neighbor, null, null, 0), false);
      }
      default -> throw new IllegalArgumentException("未知工具");
    }
    int count = result.path("evidence").size();
    if (count == 0) result.put("notice", "未找到新依据，请换词补查或明确证据不足。");
    steps.add(
        new Step(
            "第 " + round + " 轮 · " + label, need + " · " + clip(value, 90) + " · " + count + " 段"));
    return result.toString();
  }

  private Graph checkGraph(String query) {
    var graph = questions.boundedGraph(scope, query);
    scope.evidence().stream().filter(ClaimVerifier::textual).forEach(e -> originals.put(e.id(), e));
    var checked = SearchGraphEvidence.validate(graph, originals);
    warnings.addAll(checked.warnings());
    return checked;
  }

  private static String clip(String s, int length) {
    if (s.length() <= length) return s;
    return s.substring(0, Character.isHighSurrogate(s.charAt(length - 1)) ? length - 1 : length);
  }

  private String offer(ObjectNode result, Hit hit, boolean expand) {
    Evidence e = hit.evidence();
    if (!ClaimVerifier.textual(e)) return null;
    var original = scope.window().get(e.id());
    if (!ClaimVerifier.textual(original)
        || !e.version().equals(scope.versions().get(e.mediaId()))
        || !original.excerpt(e.source(), e.quote()).equals(e)
        || e.quote() == null
        || e.quote().isBlank()
        || !original.text().contains(e.quote())) return null;
    originals.putIfAbsent(e.id(), original);
    String handle = handles.get(e.id());
    if (handle == null) {
      if (hits.size() >= MAX_SOURCES) return null;
      handle = "E" + (hits.size() + 1);
      handles.put(e.id(), handle);
      hits.put(handle, hit);
    }
    var records = result.withArray("evidence");
    for (var row : records) if (row.path("id").asText().equals(handle)) return handle;
    var item =
        records
            .addObject()
            .put("id", handle)
            .put("course", clip(original.title(), 90))
            .put("startMs", original.startMs())
            .put("endMs", original.endMs());
    List<String> visible = excerpts.computeIfAbsent(handle, ignored -> new ArrayList<>());
    if (expand) {
      String asr = clip(original.transcript(), 1300);
      item.put("asr", asr);
      visible.add(asr);
      for (String line : original.ocrTexts().stream().limit(4).toList()) {
        String slide = clip(line, 180);
        item.withArray("ocr").add(slide);
        visible.add(slide);
      }
    } else {
      String quote = clip(e.quote(), 420);
      item.put("source", e.source()).put("quote", quote);
      visible.add(quote);
    }
    return handle;
  }

  /** Reject the entire draft on a bad citation. Never show the model's unverified prose. */
  Map<String, Evidence> originals() {
    return Collections.unmodifiableMap(originals);
  }

  boolean accept(
      JsonNode draft, java.util.function.Function<List<Claim>, ClaimVerifier.Assessment> verify) {
    if (draft == null || !draft.path("sufficient").isBoolean()) return false;
    if (draft.has("requiresPath") && !draft.get("requiresPath").isBoolean()) return false;
    // For legacy responses only, keep the local hint as a conservative fallback.
    // A retry cannot drop a path obligation raised by either model call.
    relation |=
        draft.has("requiresPath")
            ? draft.get("requiresPath").booleanValue()
            : BrainGraph.relationQuery(question);
    abstained = !draft.path("sufficient").booleanValue();
    if (abstained) return missing("现有片段不足以支持完整结论");
    if (!planned) return false;
    var items = draft.path("items");
    if (!items.isArray() || items.isEmpty() || items.size() > 4) return false;
    var accepted = new ArrayList<Claim>();
    var cited = new LinkedHashSet<String>();
    var courses = new HashSet<Long>();
    var quotes = new LinkedHashMap<String, String>();
    for (var item : items) {
      String text = field(item, "text", 360);
      var refs = item.path("citations");
      if (text.isEmpty()
          || text.matches("(?si).*(https?://|\\d+:\\d+|\\d+ms|<[^>]*>|\\[\\d+\\]|\\bE\\d+\\b).*")
          || !refs.isArray()
          || refs.isEmpty()
          || refs.size() > 4) return false;
      var ids = new LinkedHashSet<String>();
      var citedQuotes = new LinkedHashSet<Quote>();
      for (var ref : refs) {
        String id = field(ref, "id", 4);
        String quote = field(ref, "quote", 400);
        if (!hits.containsKey(id)
            || quote.codePointCount(0, quote.length()) < 4
            || excerpts.get(id).stream().noneMatch(s -> s.contains(quote)))
          return missing("引用编号或逐字引文无法核实");
        Evidence e = originals.get(hits.get(id).evidence().id());
        if (!e.transcript().contains(quote)
            && e.ocrTexts().stream().noneMatch(s -> s.contains(quote)))
          return missing("逐字引文未在语音或画面文字中找到");
        quotes.putIfAbsent(id, quote);
        citedQuotes.add(new Quote(e.id(), quote));
        ids.add(e.id());
        courses.add(e.mediaId());
      }
      cited.addAll(ids);
      accepted.add(new Claim(text, "SYNTHESIS", List.copyOf(ids), List.copyOf(citedQuotes)));
    }
    if (compare && courses.size() < 2) return missing("比较缺少其他课程的引文");
    if (relation) return acceptPath(cited);
    String literal = AnswerSupport.literal(question);
    if (!literal.isBlank()
        && accepted.stream()
            .flatMap(c -> c.quotes().stream())
            .noneMatch(q -> GraphFacts.norm(q.text()).contains(literal)))
      return missing("未核实指定的连续原文");
    reviews++;
    var assessment = verify.apply(accepted);
    suggestedQuery = assessment.retryQuery();
    if (Boolean.TRUE.equals(assessment.requiresPath())
        || (assessment.requiresPath() == null && BrainGraph.relationQuery(question)))
      return acceptPath(cited);
    var verdicts = assessment.verdicts();
    if (assessment.coverage() == ClaimVerifier.Coverage.INSUFFICIENT
        || assessment.coverage() == ClaimVerifier.Coverage.PARTIAL) {
      abstained = assessment.coverage() == ClaimVerifier.Coverage.INSUFFICIENT;
      steps.add(new Step("充分性核验", assessment.missing() + "。"));
      return missing(assessment.missing());
    }
    String reason = ClaimVerifier.rejection(verdicts, accepted.size());
    if (reason != null) {
      steps.add(new Step("结论核验", reason + "，已隐藏生成结论。"));
      if (!verdicts.isEmpty()) return missing(reason);
      fallback(reason);
      return true;
    }
    insufficient = false;
    steps.add(new Step("结论核验", "逐项复核条件、范围、数值和否定，" + verdicts.size() + " 条结论通过。"));
    quotes.forEach(
        (id, quote) -> {
          Hit h = hits.get(id);
          Evidence e = originals.get(h.evidence().id());
          hits.put(
              id,
              new Hit(
                  e.excerpt(e.transcript().contains(quote) ? "ASR" : "OCR", quote),
                  h.textRank(),
                  h.vectorRank(),
                  h.score()));
        });
    conclusions.addAll(accepted);
    steps.add(new Step("证据评估", "已取得 " + courses.size() + " 门课的依据，模型判定可以作答。"));
    steps.add(new Step("引用核验", accepted.size() + " 条结论关联的 " + cited.size() + " 段引文均与原文匹配。"));
    return true;
  }

  private boolean acceptPath(Set<String> cited) {
    relation = true;
    if (graph == null) graph = checkGraph(question);
    // A→B→C supports a path, never an assertion or denial of a direct A→C edge.
    // Let the model select proofs, then verbalize only the verified predicates.
    var paths = graph.paths().stream().filter(p -> cited.containsAll(p.evidenceIds())).toList();
    if (paths.isEmpty()) return missing("关系路径缺少逐步引文");
    insufficient = false;
    graph = new Graph(graph.nodes(), graph.edges(), paths, graph.evidence(), graph.warnings());
    conclusions.addAll(SearchGraphEvidence.claims(graph, true));
    for (var e : graph.evidence()) {
      String handle = handles.get(e.id());
      if (handle != null) hits.put(handle, new Hit(e, null, null, 0));
    }
    steps.add(new Step("证据评估", "已找到 " + paths.size() + " 条有完整引文的关系路径。"));
    steps.add(new Step("引用核验", "已按原文逐步核对关系方向，仅展示路径支持的结论。"));
    return true;
  }

  Answer result(long start) {
    List<Claim> claims = new ArrayList<>(conclusions);
    if (fallback != null) {
      warnings.add(fallback + "，已降级为原文检索。");
      // No paid calls on fallback. Preserve earlier successful tools even if local search misses.
      if (hits.isEmpty()) {
        var answer = search.lookup(scope, question, compare).candidates("TEXT", rerank);
        warnings.addAll(answer.warnings());
        for (var hit :
            answer.hits().stream()
                .filter(h -> ClaimVerifier.textual(h.evidence()))
                .limit(6)
                .toList()) offer(JSON.objectNode(), hit, false);
      }
    }
    if (relation && graph == null) graph = checkGraph(question);
    if (graph == null) graph = Graph.empty();
    if (!relation && conclusions.isEmpty()) {
      String gap =
          fallback == null
              ? null
              : AnswerSupport.missing(
                  question, hits.values().stream().map(h -> h.evidence().quote()).toList());
      if (gap == null && abstained && !compare && searches > 0) gap = deficit + "，请调整问题或扩大课程范围。";
      if (gap != null) {
        steps.add(new Step("证据评估", gap));
        return new Answer(
            List.of(new Claim(gap, "REFUSAL", List.of())),
            List.of(),
            Graph.empty(),
            List.copyOf(warnings),
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
      }
    }
    if (relation && conclusions.isEmpty()) {
      SearchGraphEvidence.claims(graph, true).stream()
          .filter(c -> !insufficient || !c.kind().equals("INFERENCE"))
          .forEach(claims::add);
    }
    if (insufficient) claims.add(new Claim("现有课程依据不足，暂时无法给出完整结论。", "GAP", List.of()));
    if (conclusions.isEmpty() && (!relation || graph.paths().isEmpty())) {
      for (var h : hits.values().stream().limit(4).toList()) {
        var e = h.evidence();
        claims.add(
            new Claim(
                "《" + e.title() + "》原文“" + clip(e.quote(), 180) + "”", "QUOTE", List.of(e.id())));
      }
      if (hits.isEmpty() && !insufficient)
        claims.add(new Claim("所选课程中没有找到可核实的原文。", "REFUSAL", List.of()));
    }
    if (compare) {
      var citedIds = new HashSet<String>();
      for (var c : claims) citedIds.addAll(c.evidenceIds());
      var missing = new HashSet<>(scope.versions().keySet());
      for (String id : citedIds) missing.remove(originals.get(id).mediaId());
      if (!missing.isEmpty())
        claims.add(new Claim("另有 " + missing.size() + " 门课缺少可用于比较的引文。", "GAP", List.of()));
    }
    var sources = new LinkedHashMap<String, Hit>();
    for (var c : claims)
      for (String id : c.evidenceIds()) {
        var hit = hits.get(handles.get(id));
        if (hit != null) sources.putIfAbsent(id, hit);
      }
    hits.values().forEach(hit -> sources.putIfAbsent(hit.evidence().id(), hit));
    for (var e : graph.evidence()) sources.putIfAbsent(e.id(), new Hit(e, null, null, 0));
    return new Answer(
        List.copyOf(claims),
        List.copyOf(sources.values()),
        graph,
        List.copyOf(warnings),
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
  }
}
