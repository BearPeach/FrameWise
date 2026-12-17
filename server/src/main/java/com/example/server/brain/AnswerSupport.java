package com.example.server.brain;

import java.util.List;
import java.util.regex.Pattern;

/** Only veto checkable gaps. Similarity ranks candidates, it cannot establish a fact. */
final class AnswerSupport {
  private AnswerSupport() {}

  // A bare quoted string or an explicit verbatim lookup. Quoted topics in ordinary questions
  // (e.g. “双检锁”是什么意思) are not literal constraints.
  private static final Pattern LITERAL =
      Pattern.compile(
          "^(?:请)?(?:按原文)?(?:搜索|检索|查找|找到|找出|找)?(?:这句|原话|原文|原句|逐字)?\\s*[：:]?\\s*[“「\"]([^”」\"\\n]{2,400})[”」\"]\\s*[。？?]?$");
  private static final String NUMBER = "(?:[0-9]+(?:[./][0-9]+)?|[零〇一二两三四五六七八九十百千万亿半]+)\\s*";
  private static final Pattern CLOCK =
      Pattern.compile("(?<!\\d)\\d{1,2}:\\d\\d(?::\\d\\d)?(?!\\d)");
  private static final Pattern TOPIC = Pattern.compile("[a-z][a-z0-9_]+|(?=([\\p{IsHan}]{2}))");
  private static final Pattern GENERIC =
      Pattern.compile(
          "是多少|要多少|多少|几个?|哪一年|哪年|请问|多长|多久|一下|分别|提到的?|视频|课程|这里|这个|那个|实际|具体|记录|用时|耗时|时长|时间|数据|信息|测试|结果|测量|(?:[微毫纳]秒|秒钟|分钟|小时|千米|公里|厘米|毫米|百分[点比]|万元|美元|千瓦时)|\\b(?:how|many|long|much|the|is|after|in|of|and|ms|seconds?|hours?|minutes?|tps|qps)\\b");
  private static final Pattern UNAVAILABLE =
      Pattern.compile(
          "未(?:曾|能)?(?:采集|提供|测量|记录|统计|公开|披露|公布|确认|确定)|(?:没有|没)(?:记录|给出|测量|统计|提供|公布|采集)|无法(?:确定|计算|估算)|没法(?:单独)?(?:估算|计算)|尚未确定");
  private static final Pattern NAME =
      Pattern.compile(
          "(?:全名|真实姓名|姓名|真名)(?:究竟|到底|叫|是|为)?(?:什么|谁|啥|哪位)?[？?。]*$|\\bwhat(?:'s| is) .{0,40}full name\\b");
  private static final Pattern NAMED =
      Pattern.compile(
          "(?:名叫|名为|叫作|叫做|名字是|(?:讲师|作者|嘉宾|姓名|真名|全名)\\s*[为是:]|我叫|他叫|她叫|(?:^|\\s)(?:name is|named)\\s)\\s*(?!未知|不详|保密|未)[\\p{L}·]{2,}");
  private static final Pattern ATTRIBUTION =
      Pattern.compile("(?:亲口|亲自|谁说).{0,80}(?:原话|原句)|(?:原话|原句).{0,40}(?:亲口|谁说)");
  private static final Pattern SPEECH = Pattern.compile("说[道过:]|表示|原话|提到|告诉|回答|强调|[“「\"]");
  private static final Pattern FINAL = Pattern.compile("(?:最终|正式|最后)(?:批准|确认|确定|通过|采用|发布|版本|定稿)");
  private static final Pattern PROVISIONAL =
      Pattern.compile("未定稿|尚未批准|暂定|暂译|待确认|待审批|不是最终|不是最后|仍在等");
  private static final Pattern FINALIZED =
      Pattern.compile("(?<![未没非不])(?:已(?:经)?(?:批准|确认|定稿|发布)|最终确定|正式(?:批准|采用|发布))");
  private static final Pattern LOOKUP =
      Pattern.compile("多少|几(?:点|秒|分|天|年|个月)|哪一年|哪年|算出|求出|原话|亲口|正式批准");

  private record Measure(Pattern question, Pattern value, String label) {
    Measure(String unit, String aliases, String label) {
      this(
          Pattern.compile("(?:多少|几|几个)\\s*(?:" + unit + ")"),
          Pattern.compile(NUMBER + "(?:" + aliases + ")"),
          label);
    }
  }

  private static final Measure TIME =
      new Measure(
          Pattern.compile(
              "(?:多少|几个|几)\\s*(?:纳秒|微秒|毫秒|秒|分钟|小时|ms\\b)|how many (?:milliseconds|seconds|minutes|hours)\\b"),
          Pattern.compile(
              NUMBER
                  + "(?:纳秒|微秒|毫秒|秒|分钟|小时|(?:ns|µs|μs|us|ms|s|min|h|milliseconds?|seconds?|minutes?|hours?)\\b)"),
          "时长");
  private static final List<Measure> MEASURES =
      List.of(
          TIME,
          new Measure(
              Pattern.compile("哪(?:一)?年(?!级)|\\bwhat year\\b"),
              Pattern.compile("(?<!\\d)\\d{4}(?!\\d)|[零〇一二三四五六七八九]{4}年|(?:去年|今年|明年|前年)"),
              "年份"),
          new Measure("岁", "岁|years? old", "年龄"),
          new Measure("毫米|厘米|千米|公里|米(?!秒)", "毫米|厘米|分米|米|公里|千米|(?:mm|cm|m|km)\\b", "长度"),
          new Measure("元|块钱|万元|美元", "元|块钱|万元|美元|人民币", "金额"),
          new Measure("百分点|%", "%|个百分点|成", "比例"),
          new Measure("qps|tps|次每秒", "[万千]?(?:qps|tps|次(?:请求)?[每/]秒)", "每秒处理量"),
          new Measure("千瓦时|度电", "千瓦时|度电|kwh\\b", "用电量"));

  static String literal(String query) {
    var match = LITERAL.matcher(query.strip());
    return match.matches() ? GraphFacts.norm(match.group(1)) : "";
  }

  static String missing(String query, List<String> excerpts) {
    String q = GraphFacts.norm(query);
    String literal = literal(query);
    if (!literal.isBlank())
      return excerpts.stream().anyMatch(s -> GraphFacts.norm(s).contains(literal))
          ? null
          : "没有找到连续匹配的原文。可以去掉引号，改用关键词查找。";
    if (excerpts.isEmpty()) return null;
    boolean name = NAME.matcher(q).find(),
        speaker = ATTRIBUTION.matcher(q).find(),
        confirmed = FINAL.matcher(q).find();
    var requested = MEASURES.stream().filter(m -> m.question.matcher(q).find()).toList();
    if (!name && !speaker && !confirmed && requested.isEmpty() && !LOOKUP.matcher(q).find())
      return null;

    var lines = excerpts.stream().map(GraphFacts::norm).toList();
    var topics =
        TOPIC
            .matcher(GENERIC.matcher(q).replaceAll(" "))
            .results()
            .map(m -> m.group(1) == null ? m.group() : m.group(1))
            .distinct()
            .limit(48)
            .toList();
    var related = lines.stream().filter(s -> topics.stream().anyMatch(s::contains)).toList();
    // If a query anchor is available, an unrelated hit with the right unit is not enough.
    var relevant = related.isEmpty() ? lines : related;
    for (var type : requested) {
      if (relevant.stream().anyMatch(s -> type.value.matcher(s).find() && !unavailable(q, s)))
        continue;
      // A pair of recorded times can support an interval without an explicit duration.
      if (type == TIME
          && relevant.stream()
                  .filter(s -> !unavailable(q, s))
                  .flatMap(s -> CLOCK.matcher(s).results())
                  .map(m -> m.group())
                  .distinct()
                  .limit(2)
                  .count()
              == 2) continue;
      return "相关片段没有提供可核实的" + type.label + "数据，暂时无法给出具体数值。";
    }
    if (name && relevant.stream().noneMatch(s -> NAMED.matcher(s).find()))
      return "相关片段没有明确给出所问人物的姓名，无法确认身份。";
    if (speaker && relevant.stream().noneMatch(s -> SPEECH.matcher(s).find()))
      return "没有找到可归于该说话人的直接引语，无法确认这句话出自本人。";
    if (confirmed
        && relevant.stream().anyMatch(s -> PROVISIONAL.matcher(s).find())
        && relevant.stream().noneMatch(s -> FINALIZED.matcher(s).find()))
      return "片段只提供了暂定信息，无法确认最终结果。";
    if (requested.isEmpty()
        && LOOKUP.matcher(q).find()
        && relevant.stream().limit(3).anyMatch(s -> unavailable(q, s)))
      return "原文明确提示所问数据有缺失，无法据此确定结果。";
    return null;
  }

  // A missing field must be local to its cue and part of the question. Missing data for
  // another field in the same paragraph is not a reason to discard an answer.
  private static boolean unavailable(String question, String line) {
    for (String clause : line.split("[。；;，,！？!?]")) {
      var cue = UNAVAILABLE.matcher(clause);
      if (!cue.find()) continue;
      String field = clause.substring(Math.max(0, cue.start() - 10), cue.start());
      String tail = clause.substring(cue.end(), Math.min(clause.length(), cue.end() + 10));
      if (overlap(question, field) || overlap(question, tail)) return true;
    }
    return false;
  }

  private static boolean overlap(String question, String context) {
    String stripped = GENERIC.matcher(context).replaceAll(" ");
    for (int i = 1; i < stripped.length(); i++) {
      String pair = stripped.substring(i - 1, i + 1);
      if (Character.isIdeographic(pair.charAt(0))
          && Character.isIdeographic(pair.charAt(1))
          && question.contains(pair)) return true;
    }
    return false;
  }
}
