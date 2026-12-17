package com.example.server.brain;

import java.util.List;

/** Page links are for navigation only. Only the original segments can support a claim. */
public final class Wiki {
  private Wiki() {}

  record Input(Brain.Member member, List<Brain.Evidence> segments, List<GraphFacts.Fact> facts) {}

  public record Citation(String role, Brain.Evidence evidence) {}

  public record Block(String heading, String text, List<String> links, List<Citation> citations) {}

  public record Page(
      String id,
      String type,
      String title,
      String summary,
      List<String> aliases,
      List<Block> blocks) {}

  public record Node(
      String id,
      String type,
      String title,
      String summary,
      List<String> aliases,
      List<String> links,
      String revision) {}

  public record Graph(String version, List<Node> nodes) {}

  public record Article(String version, Page page, List<String> backlinks) {}
}
