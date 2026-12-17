package com.example.server.brain;

import com.example.server.brain.Brain.Evidence;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Conservative extraction. A mention never implies a relationship. */
final class GraphFacts {
  record Term(String key, String name, String type, List<String> aliases) {
    boolean matches(String s) {
      return norm(name).equals(norm(s)) || aliases.stream().anyMatch(a -> norm(a).equals(norm(s)));
    }
  }

  // Mentions have no object. A quote is a literal substring of one original modality.
  record Fact(
      String evidenceId, String source, String quote, Term subject, String predicate, Term object) {
    boolean relation() {
      return object != null && !predicate.isBlank();
    }

    boolean supportedBy(Evidence e) {
      if (e == null || "VISION".equals(e.source()) || quote.isBlank() || !evidenceId.equals(e.id()))
        return false;
      boolean literal =
          switch (source) {
            case "ASR" -> e.transcript().contains(quote);
            case "OCR" -> e.ocrTexts().stream().anyMatch(s -> s.contains(quote));
            default -> false;
          };
      if (!literal || subject == null || !consistent(subject, e.mediaId())) return false;
      if (!relation())
        return object == null
            && EntityAlignment.names(subject).anyMatch(name -> norm(quote).contains(norm(name)));
      if (!consistent(object, e.mediaId())
          || subject.key.equals(object.key)
          || UNSUPPORTED.matcher(quote).find()) return false;
      // A cropped excerpt can remove a negation or even the rest of an entity.
      if ("ASR".equals(source)
          ? !whole(e.transcript(), quote)
          : e.ocrTexts().stream().noneMatch(s -> whole(s, quote))) return false;
      // Revalidate both ends and direction. A real excerpt with a reversed or
      // invented edge must be rejected, even if its evidence ID is still live.
      for (String clause : quote.split("[,，:：]")) {
        var triple = proof(clause);
        if (triple != null
            && subject.matches(clean(triple.left))
            && predicate.equals(triple.predicate)
            && object.matches(clean(triple.right))) return true;
      }
      return false;
    }
  }

  private static boolean whole(String original, String quote) {
    return SEPARATOR.splitAsStream(original).anyMatch(s -> s.strip().equals(quote));
  }

  private static boolean consistent(Term term, long media) {
    if (term.name == null
        || term.name.isBlank()
        || term.aliases == null
        || term.type == null
        || term.key == null) return false;
    String expected = norm(term.name);
    if ("未释义缩写".equals(term.type)) expected += "@" + media;
    return term.key.equals(expected)
        && term.aliases.stream().allMatch(s -> s != null && !s.isBlank());
  }

  static String id(String... parts) {
    return UUID.nameUUIDFromBytes(String.join("\0", parts).getBytes(StandardCharsets.UTF_8))
        .toString();
  }

  static String norm(String value) {
    return Normalizer.normalize(value, Normalizer.Form.NFKC)
        .strip()
        .toLowerCase(Locale.ROOT)
        .replaceAll("\\s+", " ");
  }

  private static Term term(String name, String type, String... aliases) {
    return new Term(norm(name), name, type, List.of(aliases));
  }

  private static final List<Term> VOCABULARY =
      List.of(
          term("Semaphore", "同步工具", "信号量"),
          term(
              "AQS",
              "同步框架",
              "AbstractQueuedSynchronizer",
              "Abstract Queued Synchronizer",
              "抽象队列同步器",
              "抽象排队同步器"),
          term(
              "CAS",
              "原子操作",
              "CompareAndSwap",
              "Compare and Swap",
              "Compare-and-Swap",
              "比较并交换",
              "比较和交换",
              "比较交换"),
          term("JVM", "运行环境", "Java Virtual Machine", "Java虚拟机", "Java 虚拟机"),
          term("JDK", "工具包", "Java Development Kit"),
          term("CPU", "硬件", "中央处理器", "Central Processing Unit"),
          term("GPU", "硬件", "图形处理器", "Graphics Processing Unit"),
          term("SQL", "语言", "结构化查询语言", "Structured Query Language"),
          term("HTTP", "协议", "超文本传输协议", "Hypertext Transfer Protocol"),
          term("HTTPS", "协议", "超文本传输安全协议"),
          term("TCP", "协议", "传输控制协议", "Transmission Control Protocol"),
          term("UDP", "协议", "用户数据报协议", "User Datagram Protocol"),
          term("IP", "协议", "网际协议", "Internet Protocol"),
          term("TLS", "协议", "传输层安全协议", "Transport Layer Security"),
          term("DNS", "协议", "域名系统", "Domain Name System"),
          term("RAG", "方法", "检索增强生成", "Retrieval-Augmented Generation"),
          term("LLM", "模型", "大语言模型", "大模型", "Large Language Model"),
          term("AI", "领域", "人工智能", "Artificial Intelligence"),
          term("ML", "领域", "机器学习", "Machine Learning"),
          term("NLP", "领域", "自然语言处理", "Natural Language Processing"),
          term("神经网络", "模型", "Neural Network"),
          term("深度学习", "方法", "Deep Learning"),
          term("注意力机制", "方法", "Attention Mechanism"),
          term("自注意力机制", "方法", "Self-Attention", "自注意力"),
          term("向量检索", "方法", "Vector Search"));

  private static final String WORD =
      "[a-zA-Z][a-zA-Z0-9_+#-]{0,63}(?:\\.[a-zA-Z][a-zA-Z0-9_]{0,40})*";
  private static final Pattern NAME =
      Pattern.compile("[\\p{IsHan}a-zA-Z0-9][\\p{IsHan}a-zA-Z0-9 _+#.\\-]{0,79}");
  private static final Pattern DEFINITION =
      Pattern.compile(
          "([\\p{IsHan}]{2,24}|[A-Z][A-Za-z0-9_-]*(?: [A-Za-z][A-Za-z0-9_-]*){0,7})\\s*[（(]([^()（）\\n]{2,70})[）)]");
  private static final Pattern ACRONYM = Pattern.compile("[A-Z][A-Z0-9]{1,7}");
  private static final Pattern HEADING =
      Pattern.compile(
          "(?i)\\b(?:lesson|chapter|lecture|unit|slide|page|section)\\s*#?\\d+\\s*$|第[零一二三四五六七八九十百0-9]+[讲章节课页]\\s*$");
  private static final Pattern COUNT = Pattern.compile("[0-9]+(?=[个种条项门类])");
  private static final Pattern SCAFFOLDING =
      Pattern.compile(
          "第[零一二三四五六七八九十百0-9]+[讲章节课页]|[两一二三四五六七八九十0-9]+[个种条项门类]|负责|我们|本讲|(?:仅|主要)?介绍|讲解|今天");
  private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
  private static final Pattern LATIN = Pattern.compile("[a-zA-Z]");
  private static final Pattern COMPONENT =
      Pattern.compile("的(?:内部|底层|核心)?(?:同步器|调度器|执行器|编码器|引擎|缓存|索引|算法|模块|组件|机制)");
  private static final Pattern UNSUPPORTED =
      Pattern.compile(
          "不|未|没|无须|无需|非|否认|错误|避免|假如|假设|只有|如果|若|除非|当.{0,48}时|仅在|条件下|情况下|可能|可以|是否|如何|吗|哪|[?？]|"
              + "(?i:\\b(?:no|not|never|without|neither|nor|false|incorrect|avoid|unless|when|if|might|could|would|may|can|should|whether|only|except|sometimes|how|why|what)\\b|n['’]t\\b)");
  private static final Pattern SEPARATOR = Pattern.compile("[。！!；;\\r\\n]+|\\.(?=\\s|$)|(?<=[?？])");
  private static final Pattern LINK =
      Pattern.compile(
          "提供以|基于|依赖于?|使用(?:了)?|采用(?:了)?|利用|通过|实现(?:了)?|继承(?:自)?|包含|调用|支持|属于|扩展|由|"
              + "(?i:(?<![a-z0-9_])(?:is based on|are based on|depends? on|relies on|rely on|uses?|utilizes?|implements?|extends?|inherits? from|includes?|contains?|calls?|supports?|belongs? to)(?![a-z0-9_]))");
  private static final Pattern PREFIX =
      Pattern.compile(
          "^(?:(?:本节课|上节课|本讲|本课|今天|下面|我们|这里|首先|主要|开始|来|给大家|一起|学习|讲解|讲了|介绍|了解|讨论|所谓|关于|这个|例如|比如)\\s*)+|(?i:^(?:the|an?|our|this)\\s+)");
  private static final Set<String> STOP =
      Set.of(
          "一",
          "本",
          "它",
          "这",
          "我们",
          "是",
          "也",
          "都",
          "在",
          "再",
          "和",
          "或者",
          "以及",
          "与",
          "上节课",
          "今天",
          "本讲",
          "an",
          "and",
          "or",
          "the",
          "we",
          "they",
          "it",
          "this",
          "that",
          "those",
          "these",
          "in",
          "of",
          "for",
          "to",
          "as",
          "on",
          "by",
          "from",
          "is",
          "are",
          "be",
          "do",
          "does",
          "was",
          "were",
          "with",
          "will",
          "its",
          "our",
          "how",
          "what",
          "here",
          "today",
          "lesson",
          "discuss",
          "introduce",
          "learn",
          "use",
          "uses",
          "based",
          "depends",
          "implements");
  private static final Pattern END_ACTION =
      Pattern.compile(
          "(?:来|进行|用于|完成|更新|实现|管理|处理|保证|确保|维护|构建|控制|执行|解决|保存|作为|方式|提供|加速|保护|获取|存储|从而|以便|\\s+(?:to|for|as|in|with|and|on)\\s+)",
          Pattern.CASE_INSENSITIVE);

  private final Map<String, Term> terms = new HashMap<>();
  private final Set<String> conflicts = new HashSet<>();
  private final long media;
  private final Pattern mentions;

  /** Return only built-in vocabulary, never terms or claims from unselected courses. */
  static Set<String> queryAliases(String query) {
    var lexicon = new GraphFacts(0, List.of());
    var matches = lexicon.mentions.matcher(query);
    var names = new LinkedHashSet<String>();
    while (matches.find() && names.size() < 12) {
      Term term = lexicon.terms.get(norm(matches.group()));
      if (term == null) continue;
      names.add(term.name());
      names.addAll(term.aliases());
    }
    return names;
  }

  private GraphFacts(long media, List<Evidence> segments) {
    this.media = media;
    for (Term t : VOCABULARY) {
      terms.put(norm(t.name), t);
      for (String a : t.aliases) terms.put(norm(a), t);
    }
    Map<String, Term> defined = new HashMap<>();
    for (Evidence e : segments) {
      Matcher m = DEFINITION.matcher(e.text());
      while (m.find()) {
        String outer = clean(m.group(1)), inner = clean(m.group(2));
        String shortName = ACRONYM.matcher(outer).matches() ? outer : inner;
        String fullName = shortName.equals(outer) ? inner : outer;
        if (!ACRONYM.matcher(shortName).matches()
            || !valid(fullName)
            || fullName.equals(shortName)
            || LINK.matcher(fullName).find()
            || UNSUPPORTED.matcher(fullName).find()) continue;
        Term standard = terms.get(norm(shortName));
        if (standard != null && standard.matches(fullName)) continue;
        Term t = term(fullName, "课程术语", shortName);
        String key = norm(shortName);
        Term previous = defined.put(key, t);
        if (previous != null && !previous.key.equals(t.key)) conflicts.add(key);
        terms.put(norm(fullName), t);
      }
    }
    terms.putAll(defined);
    conflicts.forEach(terms::remove);
    List<String> alternatives =
        terms.keySet().stream()
            .sorted(Comparator.comparingInt(String::length).reversed())
            .map(
                a ->
                    (ascii(a.charAt(0)) ? "(?<![a-zA-Z0-9_])" : "")
                        + Pattern.quote(a)
                        + (ascii(a.charAt(a.length() - 1)) ? "(?![a-zA-Z0-9_])" : ""))
            .toList();
    mentions =
        Pattern.compile(String.join("|", alternatives) + "|" + WORD, Pattern.CASE_INSENSITIVE);
  }

  private static boolean ascii(char c) {
    return c < 128 && Character.isLetterOrDigit(c);
  }

  private static String clean(String raw) {
    return PREFIX
        .matcher(raw.strip().replaceAll("^[《“‘\"']+|[》”’\"']+$", ""))
        .replaceFirst("")
        .strip();
  }

  private static boolean valid(String name) {
    return NAME.matcher(name).matches()
        && !STOP.contains(norm(name))
        && !name.matches(".*(?:以及|和|与|或者|\\sand\\s|\\sor\\s).*")
        && (name.length() > 1 || ascii(name.charAt(0)));
  }

  private Term resolve(String raw) {
    String name = clean(raw);
    String key = norm(name);
    if (conflicts.contains(key)) return null;
    Term existing = terms.get(key);
    if (existing != null) return existing;
    // Unpunctuated speech often joins a title, an identifier and a following
    // clause. A mixed-script phrase needs an explicit definition or a known alias.
    if (!valid(name)
        || SCAFFOLDING.matcher(name).find()
        || (HAN.matcher(name).find() && LATIN.matcher(name).find())) return null;
    // Unexpanded short forms are local: the same letters can denote different subjects.
    if (ACRONYM.matcher(name).matches())
      return new Term(key + "@" + media, name, "未释义缩写", List.of());
    return term(name, "课程术语");
  }

  static List<Fact> extract(long media, List<Evidence> segments, Map<String, List<String>> hints) {
    return structured(media, segments, hints, List.of());
  }

  static List<Fact> structured(
      long media,
      List<Evidence> segments,
      Map<String, List<String>> hints,
      List<GraphModel.Proposal> proposals) {
    var originals = segments.stream().filter(e -> !"VISION".equals(e.source())).toList();
    GraphFacts parser = new GraphFacts(media, originals);
    Set<Fact> facts = new LinkedHashSet<>();
    var bySegment = new HashMap<String, List<GraphModel.Proposal>>();
    for (var p : proposals) bySegment.computeIfAbsent(p.segmentId(), k -> new ArrayList<>()).add(p);
    for (Evidence e : originals) {
      if (e.mediaId() != media) throw new IllegalArgumentException("图谱片段来源不一致");
      List<String> names = hints.getOrDefault(e.segmentId(), List.of());
      parser.read(e.id(), "ASR", e.transcript(), names, facts);
      for (String text : e.ocrTexts()) parser.read(e.id(), "OCR", text, names, facts);
      for (var p : bySegment.getOrDefault(e.segmentId(), List.of())) parser.admit(e, p, facts);
    }
    return compact(facts);
  }

  private void admit(Evidence e, GraphModel.Proposal p, Set<Fact> facts) {
    var lines =
        switch (p.source()) {
          case "ASR" -> List.of(e.transcript());
          case "OCR" -> e.ocrTexts();
          default -> List.<String>of();
        };
    if (!p.quote().contains(p.subject()) || !p.quote().contains(p.object())) return;
    for (String line : lines) {
      if (!line.contains(p.quote())) continue;
      for (String raw : SEPARATOR.split(line)) {
        String quote = raw.strip();
        if (quote.length() > 800
            || !SEPARATOR
                .splitAsStream(p.quote())
                .map(String::strip)
                .toList()
                .equals(List.of(quote))) continue;
        for (String clause : quote.split("[,，:：]")) {
          var t = proof(clause);
          if (t == null
              || !t.left.equals(p.subject())
              || !t.right.equals(p.object())
              || !t.predicate.equals(p.predicate())) continue;
          var subject = resolve(t.left);
          var object = resolve(t.right);
          if (subject == null || object == null) continue;
          var fact = new Fact(e.id(), p.source(), quote, subject, t.predicate, object);
          if (fact.supportedBy(e)) facts.add(fact);
        }
      }
    }
  }

  static String basePredicate(String predicate) {
    Matcher part = COMPONENT.matcher(predicate);
    return part.lookingAt() ? predicate.substring(part.end()) : predicate;
  }

  private record Assertion(String evidence, String from, String verb, String to) {}

  private record Mention(String evidence, String name) {}

  /**
   * One clip has one citation ID. Collapse translations of the same assertion and prefer an
   * explicitly qualified predicate to its shorthand. Never assign a more specific meaning to a
   * quote which only supports the broader statement.
   */
  private static List<Fact> compact(Set<Fact> facts) {
    Map<Assertion, Fact> assertions = new LinkedHashMap<>();
    Map<Mention, Fact> mentions = new LinkedHashMap<>();
    Set<Assertion> broad = new HashSet<>();
    for (Fact f : facts) {
      if (!f.relation()) {
        mentions.putIfAbsent(new Mention(f.evidenceId, f.subject.key), f);
        continue;
      }
      var key = new Assertion(f.evidenceId, f.subject.key, f.predicate, f.object.key);
      assertions.merge(
          key,
          f,
          (a, b) -> {
            // Prefer the original form of the verb to a translated rendering.
            boolean directA = a.quote.contains(a.predicate),
                directB = b.quote.contains(b.predicate);
            if (directA != directB) return directA ? a : b;
            return a.quote.length() <= b.quote.length() ? a : b;
          });
      String base = basePredicate(f.predicate);
      if (!base.equals(f.predicate))
        broad.add(new Assertion(f.evidenceId, f.subject.key, base, f.object.key));
    }
    broad.forEach(assertions::remove);
    for (Fact f : assertions.values()) {
      mentions.remove(new Mention(f.evidenceId, f.subject.key));
      mentions.remove(new Mention(f.evidenceId, f.object.key));
    }
    List<Fact> result = new ArrayList<>(assertions.values());
    result.addAll(mentions.values());
    return List.copyOf(result);
  }

  private void read(String evidence, String source, String raw, List<String> names, Set<Fact> out) {
    for (String sentence : SEPARATOR.split(raw)) {
      String quote = sentence.strip();
      if (quote.isEmpty()
          || quote.length() > 800
          || (HEADING.matcher(quote).find() && !LINK.matcher(quote).find())) continue;
      Set<Term> hits = new LinkedHashSet<>();
      Matcher matcher = mentions.matcher(quote);
      while (matcher.find() && hits.size() < 24) {
        String token = matcher.group();
        // A number immediately before a Chinese classifier counts the listed
        // items. Keep digits in real identifiers such as SHA256 and HTTP2.
        var count = COUNT.matcher(quote).region(matcher.start(), quote.length());
        if (Character.isDigit(token.charAt(token.length() - 1))
            && count.find()
            && count.start() < matcher.end())
          token = quote.substring(matcher.start(), count.start());
        if (terms.containsKey(norm(token)) || Character.isUpperCase(token.charAt(0)))
          hits.add(resolve(token));
      }
      for (String candidate : names) if (quote.contains(candidate)) hits.add(resolve(candidate));
      boolean assertion = !UNSUPPORTED.matcher(quote).find();
      for (String clause : quote.split("[,，:：]")) {
        if (assertion) {
          Fact fact = parseRelation(evidence, source, quote, clause);
          if (fact != null) {
            out.add(fact);
            hits.remove(fact.subject);
            hits.remove(fact.object);
            continue;
          }
        }
        if (!LINK.matcher(clause).find() && clause.matches(".*(?:介绍|学习|讲了|讨论|讲解|以及|和|与).*")) {
          for (String part : clause.split("和|与|以及|、")) {
            String label = clean(part);
            if (label.length() <= 18) hits.add(resolve(label));
          }
        }
      }
      for (Term hit : hits)
        if (hit != null) out.add(new Fact(evidence, source, quote, hit, "", null));
    }
  }

  private record Triple(String left, String predicate, String right) {}

  // Model proposals may use indirect phrasing. A replayable grammar proves direction
  // even after database round-trip, without trusting the model's assertion or entity IDs.
  private static final Pattern PART = Pattern.compile("^(.{1,80}?)是(.{1,80}?)的(?:一部分|组成部分|子模块)$");
  private static final Pattern BASIS = Pattern.compile("^(.{1,80}?)以(.{1,80}?)为基础$");
  private static final Pattern REQUIRES = Pattern.compile("^(.{1,80}?)是(.{1,80}?)的(?:前置条件|必要条件)$");

  private static Triple proof(String raw) {
    String s = clean(raw);
    var part = PART.matcher(s);
    if (part.matches()) return new Triple(clean(part.group(2)), "包含", clean(part.group(1)));
    var basis = BASIS.matcher(s);
    if (basis.matches()) return new Triple(clean(basis.group(1)), "基于", clean(basis.group(2)));
    var requirement = REQUIRES.matcher(s);
    if (requirement.matches())
      return new Triple(clean(requirement.group(2)), "依赖", clean(requirement.group(1)));
    return triple(raw);
  }

  private static String objectSpan(String value) {
    String text = clean(value);
    // Do not split a compound noun at an internal verb. A following action needs a
    // separator, an identifier boundary or an explicit connector and a complement.
    var action = END_ACTION.matcher(text);
    while (action.find()) {
      int at = action.start();
      if (at == 0) continue;
      char before = text.charAt(at - 1);
      if (Character.isWhitespace(before)
          || ascii(before)
          || Character.isWhitespace(text.charAt(at))
          || (at >= 2 && action.end() < text.length() && action.group().matches("来|用于|以便|从而|进行")))
        return text.substring(0, at).strip();
    }
    return text;
  }

  private static Triple triple(String raw) {
    String clause = DEFINITION.matcher(raw).replaceAll("$1").strip();
    Matcher m = LINK.matcher(clause);
    if (!m.find()) return null;
    String left = clause.substring(0, m.start()).strip();
    String right = clause.substring(m.end()).strip();
    String link = norm(m.group());
    String predicate =
        switch (link) {
          case "提供以", "使用了", "采用", "采用了", "利用", "通过", "use", "uses", "utilize", "utilizes" -> "使用";
          case "are based on", "is based on" -> "基于";
          case "depends on", "depend on", "relies on", "rely on", "依赖于" -> "依赖";
          case "implements", "implement", "实现了" -> "实现";
          case "extends", "extend", "inherits from", "inherit from", "继承自" -> "继承";
          case "include", "includes", "contains", "contain" -> "包含";
          case "supports", "support" -> "支持";
          case "call", "calls" -> "调用";
          case "belongs to", "belong to" -> "属于";
          case "由" -> "由…实现";
          default -> link;
        };
    if (link.equals("提供以") && !right.contains("方式")) return null;
    if (link.equals("通过") && !right.matches(".*(?:实现|更新|完成|控制|保证|获取|构建|处理|管理).*")) return null;
    if (link.equals("由") && !right.endsWith("实现")) return null;
    var component = COMPONENT.matcher(left);
    if (component.find() && component.end() == left.length()) {
      predicate = component.group() + predicate;
      left = left.substring(0, component.start()).strip();
    }
    if (left.endsWith("是") && link.equals("基于"))
      left = left.substring(0, left.length() - 1).strip();
    if (left.endsWith("的") || left.matches(".*(?:也|都|将|建议|会|应该|可能|考虑|如果|能)$")) return null;
    String target = objectSpan(link.equals("由") ? right.substring(0, right.length() - 2) : right);
    if (target.isEmpty()
        || target.startsWith("的")
        || target.startsWith("于")
        || LINK.matcher(target).find()) return null;
    return new Triple(left, predicate, target);
  }

  private Fact parseRelation(String evidence, String source, String quote, String raw) {
    Triple t = triple(raw);
    if (t == null) return null;
    Term a = resolve(t.left), b = resolve(t.right);
    if (a == null || b == null || a.key.equals(b.key)) return null;
    return new Fact(evidence, source, quote, a, t.predicate, b);
  }
}
