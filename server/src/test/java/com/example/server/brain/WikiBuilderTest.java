package com.example.server.brain;

import static org.junit.jupiter.api.Assertions.*;

import com.example.server.brain.Brain.Evidence;
import com.example.server.brain.Brain.Member;
import com.example.server.brain.Wiki.Citation;
import com.example.server.brain.Wiki.Input;
import com.example.server.brain.Wiki.Page;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class WikiBuilderTest {
  private static Evidence segment(long id, int ordinal, long start, String speech, String... ocr) {
    String key = id + ":v1:";
    return new Evidence(
        key + "s" + ordinal,
        id,
        "课" + id + ".mp4",
        "v1",
        "s" + ordinal,
        start,
        start + 14000,
        "ASR",
        speech,
        speech,
        List.of(ocr),
        key + "c" + start / 300000L);
  }

  private static Input input(long id, String text) {
    return indexed(id, segment(id, 0, 0, text));
  }

  private static Input indexed(long id, Evidence... segments) {
    var member = new Member(id, "课" + id + ".mp4", "v1", "READY", "READY", "READY", "");
    return new Input(
        member, List.of(segments), GraphFacts.extract(id, List.of(segments), Map.of()));
  }

  private static final Input A = indexed(1, segment(1, 0, 0, "第一讲", "Semaphore 的内部同步器基于 AQS。"));
  private static final Input B = input(2, "AQS 使用 CAS 更新同步状态。");
  private static final Input C = input(3, "本讲仅介绍 AQS 和 CAS 两个术语。");

  private static List<Page> build(Input... inputs) {
    return WikiBuilder.build("并发原理", List.of(inputs));
  }

  private static Page topic(List<Page> pages) {
    var topics = pages.stream().filter(p -> p.type().equals("TOPIC")).toList();
    assertEquals(1, topics.size());
    return topics.getFirst();
  }

  private static Page named(List<Page> pages, String title) {
    return pages.stream().filter(p -> p.title().equals(title)).findFirst().orElseThrow();
  }

  private static List<Citation> citations(Page page) {
    return page.blocks().stream().flatMap(b -> b.citations().stream()).toList();
  }

  private static Set<String> links(Page page) {
    return page.blocks().stream().flatMap(b -> b.links().stream()).collect(Collectors.toSet());
  }

  @Test
  void buildsNavigableLibraryWithOrderedSourceRoles() {
    List<Page> pages = build(C, A, B);
    assertEquals(pages, build(A, B, C, A));
    assertEquals(8, pages.size());
    assertEquals("index", pages.getFirst().id());
    assertEquals("GUIDE", pages.getFirst().type());
    Page topic = topic(pages), aqs = named(pages, "AQS");
    assertTrue(aqs.aliases().contains("AbstractQueuedSynchronizer"));
    assertTrue(aqs.summary().contains("内部同步器基于 AQS"));
    assertTrue(aqs.summary().contains("AQS 使用 CAS"));
    assertTrue(named(pages, "课3").summary().contains("仅提及"));
    assertTrue(named(pages, "Semaphore").aliases().contains("信号量"));
    assertEquals(
        List.of("DIRECT", "DIRECT", "MENTION"),
        citations(topic).stream().map(Citation::role).toList());
    assertEquals(
        List.of(1L, 2L, 3L), citations(topic).stream().map(c -> c.evidence().mediaId()).toList());
    assertEquals("OCR", citations(topic).getFirst().evidence().source());
    assertTrue(topic.blocks().getFirst().text().contains("的内部同步器基于"));
    assertTrue(topic.blocks().stream().anyMatch(b -> b.heading().equals("跨课推断")));
    assertTrue(links(aqs).containsAll(List.of(topic.id(), "course-1", "course-2", "course-3")));
    var ids = pages.stream().map(Page::id).collect(Collectors.toSet());
    assertEquals(pages.size(), ids.size());
    var pairs = new HashSet<Set<String>>();
    for (Page page : pages) {
      assertTrue(page.id().matches("[a-zA-Z0-9_-]{1,80}"));
      for (var block : page.blocks()) {
        for (String link : block.links()) {
          assertTrue(ids.contains(link));
          assertNotEquals(page.id(), link);
          pairs.add(Set.of(page.id(), link));
          assertTrue(
              block
                  .text()
                  .contains(
                      pages.stream()
                          .filter(p -> p.id().equals(link))
                          .findFirst()
                          .orElseThrow()
                          .title()),
              block.text());
        }
      }
      for (Citation citation : citations(page)) {
        var e = citation.evidence();
        assertTrue(e.text().contains(e.quote()));
      }
    }
    assertEquals(18, pairs.size());
  }

  @Test
  void missingStepWithdrawsOnlyTheUnsupportedClaimAndPreservesMentions() {
    var full = build(A, B, C);
    var after = build(A, C);
    assertEquals(7, after.size());
    assertEquals(topic(full).id(), topic(after).id());
    assertEquals(named(full, "CAS").id(), named(after, "CAS").id());
    assertTrue(topic(after).blocks().stream().anyMatch(b -> b.heading().equals("缺少第二跳证据")));
    assertTrue(topic(after).blocks().stream().noneMatch(b -> b.heading().equals("跨课推断")));
    assertTrue(citations(named(after, "CAS")).stream().allMatch(c -> c.role().equals("MENTION")));
    for (var page : after) {
      assertFalse(links(page).contains("course-2"));
      assertTrue(citations(page).stream().noneMatch(c -> c.evidence().mediaId() == 2));
      assertFalse(page.toString().contains("AQS 使用 CAS"));
    }
    assertTrue(
        build(A).stream().noneMatch(p -> p.type().equals("TOPIC") || p.title().equals("CAS")));
    var updated = topic(build(A, input(2, "本讲介绍 AQS 和 CAS。"), C));
    assertEquals(1, citations(updated).stream().filter(c -> c.role().equals("DIRECT")).count());
    assertEquals(2, citations(updated).stream().filter(c -> c.role().equals("MENTION")).count());
    var replacement = topic(build(A, input(4, "AQS 使用 CAS。"), C));
    assertEquals(topic(full).id(), replacement.id());
    assertEquals(4, citations(replacement).get(1).evidence().mediaId());
  }

  @Test
  void ignoresStaleVersionsIncorrectMediaAndUnverifiableFacts() {
    var obsolete = new Member(2, "课2.mp4", "v2", "READY", "READY", "READY", "");
    var stale = new Input(obsolete, B.segments(), B.facts());
    var swapped = new Input(B.member(), A.segments(), B.facts());
    var unverified = new Input(B.member(), List.of(segment(2, 0, 0, "其他内容")), B.facts());
    var pending =
        new Input(
            new Member(2, "课2.mp4", "v1", "READY", "READY", "PENDING", ""),
            B.segments(),
            B.facts());
    for (var invalid : List.of(stale, swapped, unverified, pending)) {
      var article = topic(build(A, C, invalid));
      assertTrue(article.blocks().stream().noneMatch(b -> b.heading().equals("跨课推断")));
      assertTrue(citations(article).stream().noneMatch(c -> c.evidence().mediaId() == 2));
    }
    var fact = B.facts().getFirst();
    var reversed =
        new GraphFacts.Fact(
            fact.evidenceId(),
            fact.source(),
            fact.quote(),
            fact.object(),
            fact.predicate(),
            fact.subject());
    assertEquals(2, build(new Input(B.member(), B.segments(), List.of(reversed))).size());
  }

  @Test
  void separatesAbbreviationsAndNeverEquatesALinkWithARelation() {
    var pages = build(input(4, "Client uses XYZ."), input(5, "XYZ depends on HTTP."));
    assertEquals(2, pages.stream().filter(p -> p.aliases().contains("XYZ")).count());
    assertTrue(pages.stream().noneMatch(p -> p.type().equals("TOPIC")));
    assertTrue(
        build(input(6, "Alpha depends on Beta. Beta uses Gamma.")).stream()
            .noneMatch(p -> p.type().equals("TOPIC")));
    assertTrue(build(C).stream().noneMatch(p -> p.type().equals("TOPIC")));
    var secondMeaning = input(4, "中央认证服务（CAS）使用 HTTPS。");
    var alternate = build(B, secondMeaning);
    assertNotEquals(named(alternate, "CAS").id(), named(alternate, "中央认证服务").id());
    assertTrue(alternate.stream().noneMatch(p -> p.type().equals("TOPIC")));
  }

  @Test
  void chapterOrderUsesCurrentWindowsWithoutChangingRawSpeechOrOcr() {
    var multi =
        indexed(
            8,
            segment(8, 2, 320000, "第三段"),
            segment(8, 0, 0, "最初的讲述", "一行画面文字"),
            segment(8, 1, 130000, "接着讲第二段"));
    var lesson = named(build(multi), "课8");
    assertEquals(2, lesson.blocks().size());
    assertEquals(
        List.of("s0", "s1", "s2"),
        citations(lesson).stream().map(c -> c.evidence().segmentId()).toList());
    assertTrue(lesson.blocks().getFirst().text().contains("最初的讲述"));
    assertTrue(lesson.blocks().getFirst().text().contains("一行画面文字"));
    assertTrue(lesson.blocks().getLast().heading().contains("05:20"));
  }

  @Test
  void wholeLibraryHasNoSearchSelectionLimitAndSupportsPendingCourses() {
    assertEquals(1, build().size());
    var inputs =
        LongStream.rangeClosed(1, 105)
            .mapToObj(
                id ->
                    new Input(
                        new Member(id, "视频.mp4", "v1", "PENDING", "PENDING", "PENDING", ""),
                        List.of(),
                        List.of()))
            .toList();
    var pages = WikiBuilder.build("课程目录", inputs);
    assertEquals(106, pages.size());
    assertEquals(105, links(pages.getFirst()).size());
    assertTrue(pages.getLast().summary().contains("待处理"));
    assertTrue(citations(pages.getLast()).isEmpty());
  }

  @Test
  void highDegreeHubDoesNotGenerateQuadraticNumbersOfTopics() {
    List<Input> inputs = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      inputs.add(input(100 + i, "Reader" + i + " uses Engine."));
      inputs.add(input(200 + i, "Engine calls Handler" + i + "."));
    }
    var pages = WikiBuilder.build("架构课", inputs);
    assertEquals(4, pages.stream().filter(p -> p.type().equals("TOPIC")).count());
    assertEquals(40, pages.stream().filter(p -> p.type().equals("COURSE")).count());
  }
}
