package com.example.server.brain;

import com.example.server.brain.Brain.Evidence;
import com.example.server.brain.Brain.Member;
import com.example.server.brain.GraphFacts.Fact;
import com.example.server.brain.GraphFacts.Term;
import com.example.server.brain.Wiki.Block;
import com.example.server.brain.Wiki.Citation;
import com.example.server.brain.Wiki.Input;
import com.example.server.brain.Wiki.Page;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Stateless projection of a single library snapshot. Navigation is never a source of facts. */
final class WikiBuilder {
  static final int MAX_TOPICS = 64;
  private static final int PER_BRIDGE = 4;
  private static final int NEIGHBORS = 12;
  private static final Comparator<Evidence> CHRONOLOGICAL =
      Comparator.comparingLong(Evidence::startMs)
          .thenComparingLong(Evidence::endMs)
          .thenComparing(Evidence::id);

  private record Ref(Fact fact, Evidence excerpt) {
    long media() {
      return excerpt.mediaId();
    }

    Citation citation() {
      return new Citation(fact.relation() ? "DIRECT" : "MENTION", excerpt);
    }
  }

  private record Course(
      Member member, String title, List<Evidence> segments, Map<String, List<Ref>> refs) {
    String id() {
      return "course-" + member.mediaId();
    }
  }

  private static final class Entry {
    final Term term;
    final String id;
    final Set<String> aliases = new TreeSet<>();
    final List<Ref> refs = new ArrayList<>();
    final Set<String> related = new LinkedHashSet<>();
    String title;

    Entry(Term term) {
      this.term = term;
      id = "concept-" + GraphFacts.id(term.key());
      title = term.name();
    }
  }

  private record Pair(String from, String to) {}

  private record Route(String start, String middle, String end) {
    String id() {
      return "topic-" + GraphFacts.id(start, middle, end);
    }
  }

  private record Topic(Route route, Ref first, Ref second) {}

  private record Line(String source, String quote) {}

  private final Map<Long, Course> courses = new TreeMap<>();
  private final Map<String, Entry> entries = new TreeMap<>();
  private final Map<Pair, Map<Long, Ref>> relations = new LinkedHashMap<>();
  private final Map<Pair, Map<Long, Ref>> coMentions = new LinkedHashMap<>();
  private final Map<Route, Topic> topics = new LinkedHashMap<>();
  private final Map<String, List<Page>> reading = new HashMap<>();

  private WikiBuilder() {}

  static List<Page> build(String libraryName, List<Input> inputs) {
    var builder = new WikiBuilder();
    var members = new TreeMap<Long, Input>();
    for (Input input : inputs) {
      var previous = members.putIfAbsent(input.member().mediaId(), input);
      if (previous != null && !previous.member().version().equals(input.member().version()))
        throw new IllegalArgumentException("同一课程有多个当前版本");
    }
    var eligible = new ArrayList<Fact>();
    for (var input : members.values()) {
      var m = input.member();
      if (!readable(m.textStatus()) || !readable(m.graphStatus())) continue;
      var originals = new HashMap<String, Evidence>();
      input.segments().stream()
          .filter(e -> e.mediaId() == m.mediaId() && m.version().equals(e.version()))
          .forEach(e -> originals.putIfAbsent(e.id(), e));
      for (var f : input.facts()) if (f.supportedBy(originals.get(f.evidenceId()))) eligible.add(f);
    }
    var alignment = new EntityAlignment(eligible);
    var duplicateTitles =
        members.values().stream()
            .collect(Collectors.groupingBy(i -> title(i.member()), Collectors.counting()));
    for (Input input : members.values()) {
      String label = title(input.member());
      if (duplicateTitles.get(label) > 1) label += " · " + input.member().mediaId();
      builder.addCourse(input, label, alignment);
    }
    builder.disambiguate();
    builder.findTopics();
    var articles = builder.topics.values().stream().map(builder::article).toList();
    var lessons = builder.courses.values().stream().map(builder::lesson).toList();
    var pages = new ArrayList<Page>();
    pages.add(guide(libraryName, articles, lessons, builder.entries.size()));
    pages.addAll(articles);
    builder.entries.values().forEach(entry -> pages.add(builder.concept(entry)));
    pages.addAll(lessons);
    return List.copyOf(pages);
  }

  static String title(Member member) {
    String label =
        member
            .title()
            .replaceFirst("(?i)\\.(mp4|mov|avi|mkv|webm|m4v|flv|wmv|mp3|wav)$", "")
            .strip();
    return label.isEmpty() ? "课程 " + member.mediaId() : label;
  }

  private static boolean readable(String status) {
    return "READY".equals(status) || "PARTIAL".equals(status);
  }

  private void addCourse(Input input, String title, EntityAlignment alignment) {
    Member m = input.member();
    Map<String, Evidence> segments = new LinkedHashMap<>();
    if (readable(m.textStatus())) {
      input.segments().stream()
          .filter(
              e ->
                  e.mediaId() == m.mediaId()
                      && !"VISION".equals(e.source())
                      && m.version().equals(e.version())
                      && e.startMs() >= 0
                      && e.endMs() > e.startMs()
                      && !e.text().isBlank())
          .sorted(CHRONOLOGICAL)
          .forEach(e -> segments.putIfAbsent(e.id(), e));
    }
    Map<String, List<Ref>> refs = new LinkedHashMap<>();
    courses.put(m.mediaId(), new Course(m, title, List.copyOf(segments.values()), refs));
    if (!readable(m.graphStatus())) return;
    for (Fact fact : new LinkedHashSet<>(input.facts())) {
      var e = segments.get(fact.evidenceId());
      if (!fact.supportedBy(e)) continue;
      if (!fact.relation() && !mentioned(fact.subject(), fact.quote())) continue;
      fact = alignment.align(fact);
      if (fact.relation() && fact.subject().key().equals(fact.object().key())) continue;
      var ref = new Ref(fact, e.excerpt(fact.source(), fact.quote()));
      refs.computeIfAbsent(e.id(), ignored -> new ArrayList<>()).add(ref);
    }
    for (String id : segments.keySet()) {
      var lines = new LinkedHashMap<Line, Map<String, Ref>>();
      for (var ref : refs.getOrDefault(id, List.of())) {
        Fact f = ref.fact();
        addTerm(f.subject(), ref);
        if (f.relation()) {
          addTerm(f.object(), ref);
          var pair = new Pair(f.subject().key(), f.object().key());
          relations
              .computeIfAbsent(pair, ignored -> new LinkedHashMap<>())
              .merge(m.mediaId(), ref, WikiBuilder::preferSpecific);
        } else {
          lines
              .computeIfAbsent(new Line(f.source(), f.quote()), ignored -> new LinkedHashMap<>())
              .putIfAbsent(f.subject().key(), ref);
        }
      }
      // A long glossary or two separate sentences cannot nominate a two-step reading route.
      for (var line : lines.values()) {
        if (line.size() != 2) continue;
        var it = line.keySet().iterator();
        String a = it.next(), b = it.next();
        for (var pair : List.of(new Pair(a, b), new Pair(b, a))) {
          coMentions
              .computeIfAbsent(pair, ignored -> new LinkedHashMap<>())
              .putIfAbsent(m.mediaId(), line.get(a));
        }
      }
    }
  }

  private static Ref preferSpecific(Ref a, Ref b) {
    String verb = b.fact().predicate();
    return !verb.equals(a.fact().predicate())
            && GraphFacts.basePredicate(verb).equals(a.fact().predicate())
        ? b
        : a;
  }

  private static boolean mentioned(Term term, String quote) {
    String text = GraphFacts.norm(quote);
    return Stream.concat(Stream.of(term.name()), term.aliases().stream())
        .map(GraphFacts::norm)
        .anyMatch(text::contains);
  }

  private void addTerm(Term term, Ref ref) {
    Entry entry = entries.computeIfAbsent(term.key(), ignored -> new Entry(term));
    entry.refs.add(ref);
    entry.aliases.addAll(term.aliases());
    if (!term.name().equals(entry.title)) entry.aliases.add(term.name());
  }

  private void disambiguate() {
    var byName = new TreeMap<String, Set<Entry>>();
    for (Entry e : entries.values()) {
      Stream.concat(Stream.of(e.term.name()), e.aliases.stream())
          .map(GraphFacts::norm)
          .forEach(name -> byName.computeIfAbsent(name, ignored -> new LinkedHashSet<>()).add(e));
      if ("未释义缩写".equals(e.term.type())) {
        e.title += "（" + courses.get(e.refs.getFirst().media()).title() + "）";
        e.aliases.add(e.term.name());
      }
    }
    for (var matches : byName.values()) {
      if (matches.size() < 2) continue;
      // Keep a bounded reading list even for a frequent unexplained abbreviation.
      var keys = matches.stream().limit(8).map(e -> e.term.key()).toList();
      for (Entry e : matches) {
        e.related.addAll(keys);
        e.related.remove(e.term.key());
      }
    }
  }

  // Bound only proposed topics. Every current course and every sourced concept remains accessible.
  private void findTopics() {
    Map<String, List<String>> incoming = new TreeMap<>(),
        outgoing = new TreeMap<>(),
        mentions = new TreeMap<>();
    for (Pair p : relations.keySet()) {
      incoming.computeIfAbsent(p.to(), ignored -> new ArrayList<>()).add(p.from());
      outgoing.computeIfAbsent(p.from(), ignored -> new ArrayList<>()).add(p.to());
    }
    for (Pair p : coMentions.keySet())
      mentions.computeIfAbsent(p.from(), ignored -> new ArrayList<>()).add(p.to());
    Map<String, Integer> counts = new HashMap<>();
    // Confirmed routes have priority. A glossary can keep a reading question open after
    // retraction, but only the two independent directed assertions can support an inference.
    for (boolean pending : List.of(false, true)) {
      for (String mid : incoming.keySet()) {
        var starts = incoming.get(mid).stream().limit(NEIGHBORS).toList();
        var ends =
            (pending ? mentions : outgoing)
                .getOrDefault(mid, List.of()).stream().limit(NEIGHBORS).toList();
        for (String from : starts)
          for (String end : ends) {
            if (topics.size() >= MAX_TOPICS) return;
            if (counts.getOrDefault(mid, 0) >= PER_BRIDGE || from.equals(end)) continue;
            var route = new Route(from, mid, end);
            var next = new Pair(mid, end);
            if (pending
                && (relations.containsKey(next) || relations.containsKey(new Pair(end, mid))))
              continue;
            var first = relations.get(new Pair(from, mid));
            var second = (pending ? coMentions : relations).get(next);
            Ref a = first.values().iterator().next();
            Ref b = other(second, a.media(), a.media());
            if (b == null) {
              b = second.values().iterator().next();
              a = other(first, b.media(), b.media());
            }
            if (a == null) continue;
            topics.put(route, new Topic(route, a, pending ? null : b));
            counts.merge(mid, 1, Integer::sum);
          }
      }
    }
  }

  private static Ref other(Map<Long, Ref> choices, long skipA, long skipB) {
    if (choices == null) return null;
    for (Ref ref : choices.values()) if (ref.media() != skipA && ref.media() != skipB) return ref;
    return null;
  }

  private Page article(Topic topic) {
    var route = topic.route();
    Entry a = entries.get(route.start()),
        b = entries.get(route.middle()),
        c = entries.get(route.end());
    String title = "从 " + a.title + " 到 " + c.title;
    if (topics.keySet().stream()
        .anyMatch(
            r ->
                !r.equals(route) && r.start().equals(route.start()) && r.end().equals(route.end())))
      title += " · 经 " + b.title;
    boolean complete = topic.second() != null;
    String summary =
        complete
            ? "先看 "
                + a.title
                + " 与 "
                + b.title
                + " 的关系，再到另一门课里核对 "
                + b.title
                + " 与 "
                + c.title
                + " 的联系。"
            : "待核实。已找到第一步的原话，仍缺少 " + b.title + " 到 " + c.title + " 的第二跳证据。";
    List<Block> blocks = new ArrayList<>();
    blocks.add(statement("第一步 · " + a.title + " 与 " + b.title, topic.first(), ""));
    if (complete) {
      blocks.add(statement("第二步 · " + b.title + " 与 " + c.title, topic.second(), ""));
      blocks.add(
          new Block(
              "跨课推断",
              "两门课都讲到了 "
                  + b.title
                  + "。把两段原话放在一起看，可以经由 "
                  + b.title
                  + " 把 "
                  + a.title
                  + " 与 "
                  + c.title
                  + " 联系起来。仅凭这两段话，还不能断言两者存在直接关系。",
              List.of(a.id, b.id, c.id),
              List.of()));
    } else {
      blocks.add(
          new Block(
              "缺少第二跳证据",
              "现有课程没有给出从 " + b.title + " 到 " + c.title + " 的直接关系原文。第一步仍可核对，整条路径尚未成立。",
              List.of(b.id, c.id),
              List.of()));
    }
    var supplements = coMentions.getOrDefault(new Pair(route.middle(), route.end()), Map.of());
    for (Ref ref : supplements.values()) {
      if (ref.media() == topic.first().media()
          || (complete && ref.media() == topic.second().media())) continue;
      var course = courses.get(ref.media());
      blocks.add(
          new Block(
              "仅提及 · 术语对照",
              "《"
                  + course.title()
                  + "》同时提到 "
                  + b.title
                  + " 和 "
                  + c.title
                  + "。"
                  + "这段话可以帮助辨认术语，不能单独证明第二步。",
              List.of(course.id(), b.id, c.id),
              List.of(ref.citation())));
    }
    var page =
        new Page(
            route.id(),
            "TOPIC",
            title,
            summary,
            List.of(a.title + " · " + b.title + " · " + c.title),
            List.copyOf(blocks));
    for (var entry : List.of(a, b, c))
      reading.computeIfAbsent(entry.id, ignored -> new ArrayList<>()).add(page);
    return page;
  }

  private Block statement(String heading, Ref ref, String self) {
    var course = courses.get(ref.media());
    var f = ref.fact();
    Entry from = entries.get(f.subject().key()), to = entries.get(f.object().key());
    var links = Stream.of(course.id(), from.id, to.id).filter(id -> !id.equals(self)).toList();
    String quote =
        "《"
            + course.title()
            + "》"
            + ("OCR".equals(f.source()) ? "的画面上写着" : "中，讲者说")
            + "“"
            + f.quote()
            + "”。";
    if (!f.quote().contains(from.title) || !f.quote().contains(to.title))
      quote += "用词条名称表述，" + description(ref) + "。";
    return new Block(heading, quote, links, List.of(ref.citation()));
  }

  private String description(Ref ref) {
    Fact f = ref.fact();
    String object = entries.get(f.object().key()).title;
    String action =
        f.predicate().contains("…")
            ? f.predicate().replace("…", " " + object + " ")
            : f.predicate() + " " + object;
    return entries.get(f.subject().key()).title + " " + action;
  }

  private Page concept(Entry e) {
    var blocks = new ArrayList<Block>();
    var direct = new LinkedHashMap<List<String>, Ref>();
    var mentions = new LinkedHashMap<Long, Ref>();
    Set<Long> sources = new HashSet<>();
    for (var ref : e.refs) {
      sources.add(ref.media());
      Fact fact = ref.fact();
      if (fact.relation()) {
        direct.putIfAbsent(
            List.of(
                Long.toString(ref.media()),
                fact.subject().key(),
                fact.predicate(),
                fact.object().key()),
            ref);
      } else mentions.putIfAbsent(ref.media(), ref);
    }
    String summary;
    if (direct.isEmpty()) {
      summary = sources.size() + " 门课提到 " + e.title + "，尚未找到可核实的关系原文。";
    } else {
      String statements =
          direct.values().stream()
              .map(this::description)
              .distinct()
              .limit(2)
              .collect(Collectors.joining("。"));
      long supporting = direct.values().stream().map(Ref::media).distinct().count();
      summary = statements + "。" + supporting + " 门课提供直接依据。";
    }
    if (!e.aliases.isEmpty() || !e.related.isEmpty()) {
      String text =
          "未释义缩写".equals(e.term.type())
              ? "这门课没有明确给出缩写 " + e.term.name() + " 的全称，暂按课程单独收录。"
              : e.aliases.isEmpty()
                  ? ""
                  : e.title + " 的其他名称包括 " + String.join("、", e.aliases) + "。";
      var others = e.related.stream().map(entries::get).toList();
      if (!others.isEmpty())
        text +=
            "库里还有同名或共用别名的词条 "
                + others.stream().map(r -> r.title).collect(Collectors.joining("、"))
                + "，请结合课程语境区分。";
      blocks.add(new Block("名称与含义", text, others.stream().map(r -> r.id).toList(), List.of()));
    }
    for (Ref ref : direct.values()) {
      var f = ref.fact();
      String label =
          entries.get(f.subject().key()).title + " 与 " + entries.get(f.object().key()).title;
      blocks.add(statement("直接依据 · " + label, ref, e.id));
    }
    for (Ref ref : mentions.values()) {
      var course = courses.get(ref.media());
      blocks.add(
          new Block(
              "仅提及 · " + course.title(),
              "《"
                  + course.title()
                  + "》提到了 "
                  + e.title
                  + "。“"
                  + ref.fact().quote()
                  + "”可用于定位术语，不能凭这一处提及确认概念间的关系。",
              List.of(course.id()),
              List.of(ref.citation())));
    }
    if (reading.containsKey(e.id)) blocks.add(directory("延伸阅读", reading.get(e.id)));
    return new Page(e.id, "CONCEPT", e.title, summary, List.copyOf(e.aliases), List.copyOf(blocks));
  }

  private Page lesson(Course course) {
    var member = course.member();
    var blocks = new ArrayList<Block>();
    Map<String, List<Evidence>> chapters = new LinkedHashMap<>();
    for (var e : course.segments()) {
      // The original five-minute knowledge blocks are navigation sections, not inferred timings.
      String chunk =
          e.chunkId() == null || e.chunkId().isBlank()
              ? "window-" + e.startMs() / 300000L
              : e.chunkId();
      chapters.computeIfAbsent(chunk, ignored -> new ArrayList<>()).add(e);
    }
    String summary;
    if (chapters.isEmpty()) {
      summary = "FAILED".equals(member.textStatus()) ? "文本解析失败，暂时没有可核对的原文。" : "转写和画面文字待处理。";
      blocks.add(new Block("原片处理进度", summary + "可在课程管理中查看处理状态。", List.of(), List.of()));
    } else {
      var words = new LinkedHashSet<String>();
      for (var refs : course.refs().values())
        for (Ref ref : refs) {
          words.add(entries.get(ref.fact().subject().key()).title);
          if (ref.fact().relation()) words.add(entries.get(ref.fact().object().key()).title);
        }
      for (var chapter : chapters.values()) {
        var block = chapter(course, chapter, blocks.size() + 1);
        blocks.add(block);
      }
      boolean direct =
          course.refs().values().stream()
              .flatMap(Collection::stream)
              .anyMatch(r -> r.fact().relation());
      summary = "按原片时间整理为 " + chapters.size() + " 节，共 " + course.segments().size() + " 段原文。";
      if ("PARTIAL".equals(member.textStatus())) summary += "部分片段尚缺语音或画面文字。";
      if ("FAILED".equals(member.graphStatus())) summary += "关系索引未完成，可先核对原文。";
      else if (!readable(member.graphStatus())) summary += "词条和关系正在整理。";
      else if (words.isEmpty()) summary += "暂未识别出可独立收录的术语。";
      else {
        String labels = words.stream().limit(3).collect(Collectors.joining("、"));
        if (words.size() > 3) labels += " 等 " + words.size() + " 个术语";
        summary += direct ? "可对照 " + labels + " 阅读原文。" : "仅提及 " + labels + "，没有给出直接的关系依据。";
      }
    }
    var aliases =
        member.title().equals(course.title()) ? List.<String>of() : List.of(member.title());
    return new Page(course.id(), "COURSE", course.title(), summary, aliases, List.copyOf(blocks));
  }

  private Block chapter(Course course, List<Evidence> segments, int index) {
    var terms = new LinkedHashSet<Entry>();
    List<Citation> citations = new ArrayList<>();
    List<String> lines = new ArrayList<>();
    for (Evidence e : segments) {
      var refs = course.refs().getOrDefault(e.id(), List.of());
      for (var ref : refs) {
        terms.add(entries.get(ref.fact().subject().key()));
        if (ref.fact().relation()) terms.add(entries.get(ref.fact().object().key()));
      }
      String time = timestamp(e.startMs());
      if (!e.transcript().isBlank()) lines.add(time + "  讲述原文\n" + e.transcript());
      var ocr = e.ocrTexts().stream().filter(s -> !s.isBlank()).distinct().toList();
      if (!ocr.isEmpty()) lines.add(time + "  画面文字\n" + String.join("\n", ocr));
      if (refs.isEmpty()) {
        String quote = e.transcript().isBlank() ? ocr.getFirst() : e.transcript();
        citations.add(
            new Citation("MENTION", e.excerpt(e.transcript().isBlank() ? "OCR" : "ASR", quote)));
      } else {
        var best =
            refs.stream().filter(r -> r.fact().relation()).findFirst().orElse(refs.getFirst());
        citations.add(best.citation());
      }
    }
    if (!terms.isEmpty())
      lines.addFirst("本节词条　" + terms.stream().map(t -> t.title).collect(Collectors.joining("、")));
    long end = segments.stream().mapToLong(Evidence::endMs).max().orElseThrow();
    String heading =
        "第 " + index + " 节 · " + timestamp(segments.getFirst().startMs()) + "–" + timestamp(end);
    return new Block(
        heading,
        String.join("\n\n", lines),
        terms.stream().map(t -> t.id).toList(),
        List.copyOf(citations));
  }

  private static String timestamp(long ms) {
    long s = ms / 1000L;
    return s < 3600
        ? String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60)
        : String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60);
  }

  private static Block directory(String heading, List<Page> pages) {
    String body =
        pages.stream()
            .map(page -> "《" + page.title() + "》　" + page.summary())
            .collect(Collectors.joining("\n\n"));
    return new Block(heading, body, pages.stream().map(Page::id).toList(), List.of());
  }

  static Page guide(String libraryName, List<Page> articles, List<Page> lessons, int concepts) {
    List<Block> blocks = new ArrayList<>();
    if (!articles.isEmpty()) blocks.add(directory("跨课专题", articles));
    if (lessons.isEmpty()) {
      blocks.add(new Block("开始阅读", "在课程管理中加入视频后，这里会列出课程笔记、概念词条和跨课专题。", List.of(), List.of()));
    } else {
      for (Page lesson : lessons) {
        var citations = lesson.blocks().stream().flatMap(b -> b.citations().stream()).toList();
        var direct = citations.stream().filter(c -> "DIRECT".equals(c.role())).findFirst();
        var example =
            direct.isPresent() ? List.of(direct.get()) : citations.stream().limit(1).toList();
        blocks.add(
            new Block(
                "课程目录 · " + lesson.title(),
                "《" + lesson.title() + "》" + lesson.summary(),
                List.of(lesson.id()),
                example));
      }
      blocks.add(
          new Block(
              "怎样核对出处",
              "从课程笔记看原片，或沿正文链接读相关词条。标为“直接依据”的引文支持具体关系。“仅提及”帮助定位术语，不能单独证明关系。",
              List.of(),
              List.of()));
    }
    String summary = lessons.size() + " 门课程 · " + concepts + " 个概念 · " + articles.size() + " 篇专题";
    return new Page("index", "GUIDE", libraryName, summary, List.of("全库导览"), List.copyOf(blocks));
  }
}
