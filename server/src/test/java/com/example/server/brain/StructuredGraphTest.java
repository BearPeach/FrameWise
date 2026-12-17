package com.example.server.brain;

import static com.example.server.brain.BrainSearchTest.segment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.brain.GraphModel.Proposal;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StructuredGraphTest {
  private final ObjectMapper json = new ObjectMapper();
  private final DeepSeekUtils ai = mock(DeepSeekUtils.class);
  private final GraphModel extractor = new GraphModel(true, ai, json);

  @ParameterizedTest
  @ValueSource(strings = {"地面控制点", "访问控制列表", "事务管理器", "数据处理管道", "内存管理单元", "任务执行器", "控制面板", "并发控制"})
  void preservesCompounds(String object) {
    var row = segment(1, "v", 0, "实验系统使用" + object + "。");
    var fact =
        GraphFacts.extract(1, List.of(row), Map.of()).stream()
            .filter(GraphFacts.Fact::relation)
            .findFirst()
            .orElseThrow();
    assertEquals(object, fact.object().name());
    assertTrue(fact.supportedBy(row));
  }

  @Test
  void detectsAnActionAfterAnInternalVerb() {
    var row = segment(1, "v", 0, "实验系统使用地面控制点来更新数据。");
    var fact =
        GraphFacts.extract(1, List.of(row), Map.of()).stream()
            .filter(GraphFacts.Fact::relation)
            .findFirst()
            .orElseThrow();
    assertEquals("地面控制点", fact.object().name());
    assertTrue(fact.supportedBy(row));
  }

  @Test
  void verifiesDirectionBoundaryAndModalityAfterRoundtrip() throws Exception {
    var row = segment(1, "v", 0, "", "滤波器是采集系统的组成部分。");
    var ok = new Proposal("s0", "OCR", "采集系统", "包含", "滤波器", "滤波器是采集系统的组成部分。");
    var proposals =
        List.of(
            ok,
            ok,
            new Proposal("s0", "OCR", "滤波器", "包含", "采集系统", ok.quote()),
            new Proposal("s0", "ASR", "采集系统", "包含", "滤波器", ok.quote()),
            new Proposal("s0", "OCR", "采集系统", "依赖", "滤波器", ok.quote()),
            new Proposal("s0", "OCR", "系统", "包含", "滤波器", ok.quote()),
            new Proposal("s1", "OCR", "采集系统", "包含", "滤波器", ok.quote()));
    when(ai.libraryTurn(anyList(), eq(List.of())))
        .thenReturn(AiMessage.from(json.writeValueAsString(Map.of("triples", proposals))));
    var edges =
        GraphFacts.structured(1, List.of(row), Map.of(), extractor.propose(List.of(row))).stream()
            .filter(GraphFacts.Fact::relation)
            .toList();
    assertEquals(1, edges.size());
    var f = json.readValue(json.writeValueAsBytes(edges.getFirst()), GraphFacts.Fact.class);
    assertEquals("采集系统", f.subject().name());
    assertEquals("滤波器", f.object().name());
    assertEquals("包含", f.predicate());
    assertTrue(f.supportedBy(row));
    assertFalse(f.supportedBy(segment(1, "v", 0, f.quote())));
    assertFalse(f.supportedBy(segment(1, "v", 0, "", "并非" + f.quote())));
    var fake = new GraphFacts.Term("fake", f.subject().name(), "课程术语", List.of());
    assertFalse(
        new GraphFacts.Fact(row.id(), "OCR", f.quote(), fake, "包含", f.object()).supportedBy(row));
  }

  @Test
  void rejectsCroppedProposalsAmbiguousNamesAndNegation() {
    for (String prefix : List.of("如果", "并非", "不能证明", "可能", "是否")) {
      var row = segment(1, "v", 0, prefix + "采集系统以滤波器为基础。");
      var p = new Proposal("s0", "ASR", "采集系统", "基于", "滤波器", "采集系统以滤波器为基础");
      assertTrue(
          GraphFacts.structured(1, List.of(row), Map.of(), List.of(p)).stream()
              .noneMatch(GraphFacts.Fact::relation));
    }
    var row = segment(1, "v", 0, "ABC 以缓存模块为基础。数据总线（ABC）。流量中心（ABC）。");
    var p = new Proposal("s0", "ASR", "ABC", "基于", "缓存模块", "ABC 以缓存模块为基础");
    assertTrue(
        GraphFacts.structured(1, List.of(row), Map.of(), List.of(p)).stream()
            .noneMatch(GraphFacts.Fact::relation));
  }

  @Test
  void invalidModelOutputRetainsOnlyValidatedLocalFacts() {
    var row = segment(1, "v", 0, "高程网格使用地面控制点。");
    when(ai.libraryTurn(anyList(), eq(List.of())))
        .thenReturn(AiMessage.from("{\"triples\":[]} trailing"));
    var proposals = extractor.propose(List.of(row));
    assertTrue(proposals.isEmpty());
    assertEquals(
        "地面控制点",
        GraphFacts.structured(1, List.of(row), Map.of(), proposals).getFirst().object().name());
    assertTrue(extractor.propose(List.of(row.excerpt("VISION", "推测信息"))).isEmpty());
    assertTrue(new GraphModel(false, ai, json).propose(List.of(row)).isEmpty());
    verify(ai, times(1)).libraryTurn(anyList(), eq(List.of()));
  }
}
