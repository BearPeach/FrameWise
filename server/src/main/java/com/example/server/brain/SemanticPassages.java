package com.example.server.brain;

import com.example.server.brain.Brain.Evidence;
import java.util.*;
import java.util.regex.Pattern;

/** Text boundaries never manufacture sub-second timing. A passage inherits its source segment. */
final class SemanticPassages {
  private SemanticPassages() {}

  private static final int HARD = 240;
  private static final Pattern BREAK = Pattern.compile("(?<=[。！？!?；;\\n])|(?<=\\.)(?=\\s+[A-Z])");
  private static final Pattern TOPIC =
      Pattern.compile(
          "^(第.{1,6}(?:节|个知识点|章|部分)|接下来|另一方面|换个话题|然而|最后|其次|再看|Chapter |Next,).*",
          Pattern.CASE_INSENSITIVE);
  private static final Pattern WORD = Pattern.compile("[a-z0-9_]+|(?=([\\p{IsHan}]{2}))");

  private static Set<String> features(String sentence) {
    var terms = new HashSet<String>();
    var m = WORD.matcher(GraphFacts.norm(sentence));
    while (m.find()) terms.add(m.group(1) == null ? m.group() : m.group(1));
    return terms;
  }

  static List<String> split(String text) {
    var result = new ArrayList<String>();
    var current = new StringBuilder();
    for (String s : BREAK.split(text)) {
      if (s.isEmpty()) continue;
      if (!current.isEmpty()
          && (current.length() + s.length() > HARD
              || TOPIC.matcher(s.strip()).matches()
              || (current.length() >= 72
                  && Collections.disjoint(features(current.toString()), features(s))))) {
        result.add(current.toString().strip());
        current.setLength(0);
      }
      int start = 0;
      while (s.length() - start > HARD) {
        int end = start + HARD;
        if (Character.isHighSurrogate(s.charAt(end - 1))) end--;
        int comma = Math.max(s.lastIndexOf('，', end - 1), s.lastIndexOf(' ', end - 1));
        if (comma > start + HARD / 2) end = comma + 1;
        result.add(s.substring(start, end).strip());
        start = end;
      }
      current.append(s, start, s.length());
    }
    if (!current.isEmpty()) result.add(current.toString().strip());
    result.removeIf(String::isEmpty);
    return result;
  }

  // Only offsets are persisted. Both indexes, repair jobs and readers reconstruct identical
  // verbatim passages without re-embedding the document or inferring any new timestamps.
  static List<String> speech(Evidence e) {
    if (e.speechBreaks().isEmpty()) return split(e.transcript());
    var result = new ArrayList<String>();
    int from = 0;
    String text = e.transcript();
    for (int end : e.speechBreaks()) {
      if (end <= from
          || end > text.length()
          || end - from > HARD
          || (end < text.length() && Character.isLowSurrogate(text.charAt(end))))
        throw new IllegalStateException("语义切片边界损坏");
      String value = text.substring(from, end).strip();
      if (!value.isEmpty()) result.add(value);
      from = end;
    }
    if (from != text.length()) throw new IllegalStateException("语义切片不完整");
    return result;
  }

  static List<Evidence> pieces(Evidence e) {
    var parts = new ArrayList<Evidence>();
    if ("VISION".equals(e.source())) {
      for (var s : split(e.quote())) parts.add(part(e, s, "VISION", parts.size()));
      return parts;
    }
    for (var s : speech(e)) parts.add(part(e, s, "ASR", parts.size()));
    for (var line : e.ocrTexts())
      for (var s : split(line)) parts.add(part(e, s, "OCR", parts.size()));
    return parts;
  }

  private static Evidence part(Evidence e, String s, String source, int i) {
    String chunk = BrainSearch.key(e) + ":p" + e.segmentId().substring(1) + "." + i;
    return new Evidence(
        e.id(),
        e.mediaId(),
        e.title(),
        e.version(),
        e.segmentId(),
        e.startMs(),
        e.endMs(),
        source,
        s,
        source.equals("ASR") ? s : "",
        source.equals("OCR") ? List.of(s) : List.of(),
        chunk);
  }

  // Small single-segment blocks keep the original key. Readers also understand old five-minute IDs.
  static Map<String, List<Evidence>> index(Map<String, List<Evidence>> groups) {
    var out = new LinkedHashMap<String, List<Evidence>>();
    groups.forEach(
        (key, rows) -> {
          if (rows.size() == 1
              && rows.getFirst().indexText().length() <= HARD
              && speech(rows.getFirst()).size() <= 1) {
            out.put(key, rows);
            return;
          }
          for (var row : rows) for (var p : pieces(row)) out.put(p.chunkId(), List.of(p));
        });
    return out;
  }

  static Map<String, List<Evidence>> candidates(
      Map<String, List<Evidence>> groups, Collection<String> selected) {
    var out = new LinkedHashMap<String, List<Evidence>>();
    for (var entry : groups.entrySet()) {
      boolean old = selected.contains(entry.getKey());
      for (var row : entry.getValue())
        for (var part : pieces(row)) {
          if (selected.contains(part.chunkId())) out.put(part.chunkId(), List.of(part));
          if (old) out.computeIfAbsent(entry.getKey(), k -> new ArrayList<>()).add(part);
        }
    }
    return out;
  }
}
