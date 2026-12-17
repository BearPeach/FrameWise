package com.example.server.brain;

import static com.example.server.brain.Brain.*;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** Request-local tool orchestration. Prior questions are search hints, never evidence. */
@Service
public final class BrainAssistant {
  private static final Pattern FOLLOW_UP =
      Pattern.compile(
          "^(?:那|这|它|其|他|她|两者|上述|刚才|上面|前者|后者|前一个|第二个|还有|再|继续|"
              + "举例|举个|具体|展开|详细|多说|解释一下|换个|补充|对比一下|比较一下|和|与|跟|"
              + "为啥|为什么[？?。!！]*$|怎么用|如何使用|有什么区别|有什么联系|有何关系|有哪些|"
              + "证据呢|原文呢|依据呢|在哪|哪一段|哪门课|哪个视频|然后呢|"
              + "(?:请)?(?:是什么|什么意思|如何理解|讲了什么|讲的什么|主要讲|关键知识点|知识点|重点|"
              + "核心内容|核心观点|主要内容|总结一下|概括一下|怎么理解|有什么用|有哪些例子|有何作用)|"
              + "(?:it|they|its|this|that|these|those|why|what about|how about|tell me more|explain further)\\b)",
          Pattern.CASE_INSENSITIVE);

  private final BrainCatalog catalog;
  private final BrainQuery questions;
  private final BrainSearch search;
  private final BrainAgent agent;

  public BrainAssistant(
      BrainCatalog catalog, BrainQuery questions, BrainSearch search, BrainAgent agent) {
    this.catalog = catalog;
    this.questions = questions;
    this.search = search;
    this.agent = agent;
  }

  public AssistantReply ask(long user, long kb, AssistantRequest request) {
    long start = System.nanoTime();
    String query = effectiveQuery(request);
    String mode = BrainQuery.mode(request.mode());
    var steps = new ArrayList<Step>();
    if (!query.equals(request.query().strip()))
      steps.add(new Step("补全追问", "已将上文加入检索词，所有引用仍从本次所选课程提取。"));

    String strategy = Objects.requireNonNullElse(request.strategy(), "WORKFLOW");
    if ("AGENT".equals(strategy)) {
      if (!mode.equals("AUTO")) throw new IllegalArgumentException("深度思考使用自动选取工具，请改用自动检索");
      var scope = questions.authorized(user, kb, request.mediaIds(), mode, true);
      return agent.ask(scope, request, query, steps, start);
    }
    if (!"WORKFLOW".equals(strategy)) throw new IllegalArgumentException("不支持的回答模式");
    var scope = questions.authorized(user, kb, request.mediaIds(), mode, request.generate());
    int courses = scope.versions().size();
    steps.add(new Step("核对检索范围", "已确认 " + courses + " 门课程的访问权限和当前版本。"));
    var lookup = search.lookup(scope, query, request.compare());
    boolean trace = BrainGraph.probe(mode, query);
    // Simple AUTO / HYBRID questions can run both retrieval branches in parallel.
    boolean probe = !mode.equals("VECTOR") && (trace || mode.equals("TEXT") || lookup.comparison());
    var covered = probe ? lookup.probe(mode.equals("TEXT")) : java.util.Set.<Long>of();
    if (probe)
      steps.add(new Step("本地关键词检索", "BM25 候选来自 " + covered.size() + " / " + courses + " 门课程。"));
    var graph = trace ? questions.boundedGraph(scope, query) : Graph.empty();
    var missing = new LinkedHashSet<>(scope.versions().keySet());
    missing.removeAll(covered);
    // VECTOR keeps strict vector-only results. A relationship claim always needs a graph path.
    if (probe
        && !missing.isEmpty()
        && (lookup.comparison() || covered.isEmpty() || (trace && graph.paths().isEmpty()))) {
      var names = GraphFacts.queryAliases(query);
      if (names.isEmpty()) names.add(query);
      String pattern = names.stream().map(BrainAssistant::literal).collect(Collectors.joining("|"));
      int added =
          lookup.supplement(missing, Pattern.compile(pattern, Pattern.CASE_INSENSITIVE), names);
      steps.add(
          new Step("逐课补证", "对 " + missing.size() + " 门未命中的课程复查原词和已知别名，" + added + " 门找到匹配原文。"));
    }

    // A membership or document may have changed during the bounded graph lookup.
    catalog.verify(scope);
    String route = BrainGraph.answerMode(mode, graph, request.generate());
    Answer base = lookup.answer(route, request.rerank(), graph, request.generate());
    if (!probe && !mode.equals("VECTOR")) {
      long matches = base.hits().stream().filter(h -> h.textRank() != null).count();
      steps.add(new Step("本地关键词检索", "与向量并行检索，" + matches + " 个保留片段带有关键词排名。"));
    }
    if (trace) {
      var checked = base.graph();
      steps.add(
          new Step(
              "核验图谱路径",
              "已核对 "
                  + checked.edges().size()
                  + " 条带引文的关系，"
                  + (checked.paths().isEmpty()
                      ? "未取得完整路径。"
                      : "保留 " + checked.paths().size() + " 条完整路径。")));
    }
    if (lookup.vectorRequested()) {
      long vectorHits = base.hits().stream().filter(h -> h.vectorRank() != null).count();
      steps.add(new Step("向量检索", "已请求一次语义检索，" + vectorHits + " 个保留片段带有向量排名。"));
    }
    long represented = base.hits().stream().map(h -> h.evidence().mediaId()).distinct().count();
    steps.add(
        new Step(
            request.rerank() ? "合并与重排" : "合并证据",
            "按片段编号去重后保留 "
                + base.hits().size()
                + " 个片段，覆盖 "
                + represented
                + " / "
                + courses
                + " 门课程。"));
    Answer answer =
        questions.finish(
            scope, query, base, BrainGraph.probe(route, query), request.generate(), start);
    if (answer.claims().stream().anyMatch(c -> c.kind().equals("REFUSAL")))
      steps.add(new Step("证据评估", "当前原文不足以回答问题，未采用摘要。"));

    if (request.generate()) {
      long count = answer.claims().stream().filter(c -> c.kind().equals("SUMMARY")).count();
      boolean partial = answer.claims().stream().anyMatch(c -> c.kind().equals("GAP"));
      steps.add(
          new Step(
              "模型评估与核验",
              count == 0
                  ? "未采纳模型摘要。"
                  : (partial ? "仅部分问题有依据，" : "问题所需证据已覆盖，") + "已核验 " + count + " 条摘要。"));
    }
    long gaps = answer.claims().stream().filter(c -> c.kind().equals("GAP")).count();
    steps.add(
        new Step(
            "复核来源",
            "已复核当前权限与版本，返回 "
                + answer.hits().size()
                + " 个片段。"
                + (gaps > 0 ? "标明 " + gaps + " 处证据缺口。" : "")));
    return new AssistantReply(answer, List.copyOf(steps), query);
  }

  private static String literal(String name) {
    String before = name.matches("(?s)[a-zA-Z0-9_].*") ? "(?<![a-zA-Z0-9_])" : "";
    String after = name.matches("(?s).*[a-zA-Z0-9_]") ? "(?![a-zA-Z0-9_])" : "";
    return before + Pattern.quote(name) + after;
  }

  static String effectiveQuery(AssistantRequest request) {
    String question = BrainQuery.text(request.query(), false);
    List<String> previous = request.history() == null ? List.of() : request.history();
    if (previous.size() > 3) throw new IllegalArgumentException("最多可提供最近 3 个问题");
    String anchor = Objects.requireNonNullElse(request.context(), "").strip();
    if (anchor.length() > 160) throw new IllegalArgumentException("上下文最多 160 个字符");
    for (String item : previous) BrainQuery.text(item, false);
    if (question.length() > 60 || !FOLLOW_UP.matcher(question).find()) return question;
    if (anchor.isEmpty()) {
      for (var item : previous.reversed()) {
        String prior = item.strip();
        if (FOLLOW_UP.matcher(prior).find()) continue;
        anchor = prior;
        break;
      }
    }
    if (anchor.isEmpty() || anchor.equals(question)) return question;
    int end = Math.min(160, anchor.length());
    if (Character.isHighSurrogate(anchor.charAt(end - 1))) end--;
    return anchor.substring(0, end).replaceAll("\\s+", " ").strip() + " " + question;
  }
}
