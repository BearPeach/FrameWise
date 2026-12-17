package com.example.server.brain;

import com.example.server.dto.VideoContext;
import com.example.server.service.AgentExecutionBudget;
import com.example.server.utils.EmbeddingUtils;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Compute once, before opening the indexing transaction. Never embed while querying a stored row.
 */
@Component
final class SpeechBoundaries {
  private static final Pattern END = Pattern.compile("[。！？!?；;\\n]+|\\.(?=\\s|$)");
  private final EmbeddingUtils embeddings;
  private final double threshold;
  private final int maxBatches;

  SpeechBoundaries(
      EmbeddingUtils embeddings,
      @Value("${videobrain.semantic.threshold:0.62}") double threshold,
      @Value("${videobrain.semantic.max-batches:0}") int batches) {
    this.embeddings = embeddings;
    if (!Double.isFinite(threshold) || threshold < -1 || threshold > 1)
      throw new IllegalArgumentException("相似度阈值须在 -1 到 1 之间");
    this.threshold = threshold;
    this.maxBatches = Math.max(0, Math.min(batches, 128));
  }

  private record Block(int ordinal, List<String> sentences, List<Integer> ends) {}

  Map<Integer, List<Integer>> prepare(VideoContext ctx) {
    if (maxBatches == 0) return Map.of();
    var result = new LinkedHashMap<Integer, List<Integer>>();
    var pending = new ArrayList<Block>();
    int size = 0, batches = 0;
    try (var budget = AgentExecutionBudget.open(30000)) {
      for (int i = 0; i < ctx.segments().size(); i++) {
        var block = sentences(i, ctx.segments().get(i).transcript());
        if (block == null) continue;
        if (size + block.sentences.size() > 32) {
          process(pending, result);
          if (++batches == maxBatches) return result;
          pending.clear();
          size = 0;
        }
        pending.add(block);
        size += block.sentences.size();
      }
      if (!pending.isEmpty()) process(pending, result);
    } catch (RuntimeException unavailable) {
      if (!(unavailable instanceof AgentExecutionBudget.DeadlineExceededException))
        AgentExecutionBudget.propagateCancellation(unavailable);
      AgentExecutionBudget.check("语义切片");
      org.slf4j.LoggerFactory.getLogger(SpeechBoundaries.class)
          .warn(
              "speech_split_fallback completed={} cause={}",
              result.size(),
              unavailable.getClass().getSimpleName());
    }
    return result;
  }

  // A partial row would lose text. Oversized/ambiguous rows use the existing literal splitter.
  private static Block sentences(int ordinal, String text) {
    if (text.isBlank() || text.length() > 32 * 240) return null;
    var values = new ArrayList<String>();
    var offsets = new ArrayList<Integer>();
    var matcher = END.matcher(text);
    int start = 0;
    while (start < text.length()) {
      int end = matcher.find() ? matcher.end() : text.length();
      String value = text.substring(start, end).strip();
      if (value.isBlank() || end - start > 240 || values.size() >= 32) return null;
      values.add(value);
      offsets.add(end);
      start = end;
    }
    return values.size() >= 2 ? new Block(ordinal, values, offsets) : null;
  }

  private void process(List<Block> blocks, Map<Integer, List<Integer>> out) {
    var input = blocks.stream().flatMap(b -> b.sentences.stream()).toList();
    var vectors = embeddings.embedMany(input);
    if (vectors.size() != input.size()) throw new IllegalStateException("向量数不符");
    int offset = 0;
    for (var block : blocks) {
      int start = 0;
      var breaks = new ArrayList<Integer>();
      for (int i = 1; i < block.ends.size(); i++) {
        if (block.ends.get(i) - start > 240
            || cosine(vectors.get(offset + i - 1), vectors.get(offset + i)) < threshold) {
          start = block.ends.get(i - 1);
          breaks.add(start);
        }
      }
      breaks.add(block.ends.getLast());
      out.put(block.ordinal, List.copyOf(breaks));
      offset += block.ends.size();
    }
  }

  private static double cosine(List<Double> a, List<Double> b) {
    if (a.size() != b.size()) throw new IllegalStateException("向量维度不符");
    double sum = 0, aa = 0, bb = 0;
    for (int i = 0; i < a.size(); i++) {
      double x = a.get(i), y = b.get(i);
      sum += x * y;
      aa += x * x;
      bb += y * y;
    }
    double c = sum / Math.sqrt(aa * bb);
    if (!Double.isFinite(c)) throw new IllegalStateException("无效句向量");
    return c;
  }
}
