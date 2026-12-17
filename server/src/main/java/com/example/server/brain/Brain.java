package com.example.server.brain;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.util.List;
import java.util.Map;

/** The browser never supplies a quote, owner, playback URL or score. */
public final class Brain {
  private Brain() {}

  public record Library(long id, String name, List<Member> members) {}

  public record Member(
      long mediaId,
      String title,
      String version,
      String textStatus,
      String vectorStatus,
      String graphStatus,
      String message) {}

  public record Evidence(
      String id,
      long mediaId,
      String title,
      String version,
      String segmentId,
      long startMs,
      long endMs,
      String source,
      String quote,
      String transcript,
      List<String> ocrTexts,
      String chunkId,
      @com.fasterxml.jackson.annotation.JsonIgnore List<Integer> speechBreaks) {
    public Evidence {
      speechBreaks = speechBreaks == null ? List.of() : List.copyOf(speechBreaks);
    }

    public Evidence(
        String id,
        long mediaId,
        String title,
        String version,
        String segmentId,
        long startMs,
        long endMs,
        String source,
        String quote,
        String transcript,
        List<String> ocrTexts,
        String chunkId) {
      this(
          id,
          mediaId,
          title,
          version,
          segmentId,
          startMs,
          endMs,
          source,
          quote,
          transcript,
          ocrTexts,
          chunkId,
          List.of());
    }

    public String indexText() {
      return "VISION".equals(source) ? quote : text();
    }

    public Evidence excerpt(String modality, String text) {
      return new Evidence(
          id,
          mediaId,
          title,
          version,
          segmentId,
          startMs,
          endMs,
          modality,
          text,
          transcript,
          ocrTexts,
          chunkId,
          speechBreaks);
    }

    public String text() {
      return transcript + "\n" + String.join("\n", ocrTexts);
    }
  }

  public record Scope(long userId, long kbId, Map<Long, String> versions, EvidenceWindow window) {
    public Scope(long user, long kb, Map<Long, String> versions, List<Evidence> evidence) {
      this(
          user,
          kb,
          java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(versions)),
          EvidenceWindow.snapshot(versions, evidence));
    }

    public List<Evidence> evidence() {
      return window.rows();
    }
  }

  public record Hit(
      @JsonUnwrapped Evidence evidence, Integer textRank, Integer vectorRank, double score) {}

  public record Quote(String id, String text) {}

  public record Claim(String text, String kind, List<String> evidenceIds, List<Quote> quotes) {
    public Claim(String text, String kind, List<String> evidenceIds) {
      this(text, kind, evidenceIds, List.of());
    }
  }

  public record Node(
      String id, String name, String type, List<String> aliases, List<String> evidenceIds) {}

  public record Edge(
      String id, String from, String to, String predicate, List<String> evidenceIds) {}

  public record Path(List<String> edgeIds, List<String> evidenceIds) {}

  public record Graph(
      List<Node> nodes,
      List<Edge> edges,
      List<Path> paths,
      List<Evidence> evidence,
      List<String> warnings) {
    public static Graph empty(String... warnings) {
      return new Graph(List.of(), List.of(), List.of(), List.of(), List.of(warnings));
    }
  }

  public record Answer(
      List<Claim> claims, List<Hit> hits, Graph graph, List<String> warnings, long elapsedMs) {}

  // Legacy "agent":true selected a local rules workflow. Never turn it into paid tool calls.
  @JsonIgnoreProperties("agent")
  public record AssistantRequest(
      List<Long> mediaIds,
      String query,
      String mode,
      boolean rerank,
      boolean generate,
      String strategy,
      boolean compare,
      List<String> history,
      String context) {}

  public record Step(String title, String detail) {}

  public record AssistantReply(Answer answer, List<Step> steps, String effectiveQuery) {}

  public record Playback(String url, List<Evidence> segments, boolean partial) {
    public Playback(String url, List<Evidence> segments) {
      this(url, segments, false);
    }
  }
}
