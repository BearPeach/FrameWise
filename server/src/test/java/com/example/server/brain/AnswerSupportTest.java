package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static com.example.server.brain.BrainSearchTest.segment;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.service.AnalysisDispatchService;
import com.example.server.utils.DeepSeekUtils;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AnswerSupportTest {
  @TempDir Path index;

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "集群故障到切换成功用了多少秒？|集群有 16 台机器，故障后切换备用节点。",
        "课堂的主讲人全名是什么？|课堂主讲人使用网名，姓名未公开。",
        "两次实验的温升比率相差几个百分点？|实验结果用不同颜色的线条表示。",
        "初次提交是哪一年？|首次提交时编号是 B17。",
        "片尾声明正式发布的标题是什么？|片尾声明的标题暂定为序曲。",
        "请查找原话“月光映在海面上”|月光很亮。渔船漂在海面上。",
        "快递被签收比入库晚几秒？|订单时间 10:01:12，入库 10:01:19。签收时间未记录。"
      })
  void rejectsUnsupportedFacts(String q, String text) {
    assertNotNull(AnswerSupport.missing(q, List.of(text)));
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "缓存命中率差几个百分点？|缓存命中率为 90% 和 95%。",
        "服务重启多久？|服务重启耗时很短。",
        "首次换乘等了多少分钟？|换乘只等了半分钟。",
        "电影是哪一年上映的？|这部电影上映于二〇一八年。",
        "“库存”是什么意思？|先查剩余数量。",
        "摄影师全名是什么？|摄影师全名是王小林。",
        "主持人姓名是什么？|嘉宾名单。姓名：王小林。",
        "订单到入库晚几秒？|订单时间 10:01:12，入库 10:01:19。签收时间未记录。",
        "存储操作耗时多少毫秒？|存储操作耗时 0.2 秒。",
        "服务等待多久后中断？|配置为 1200ms。",
        "请查找原句「hello WORLD」|Hello world!",
        "服务调用失败为什么要重试？|后端短时过载。"
      })
  void preservesSupportedAnswersAndOrdinarySearches(String q, String text) {
    assertNull(AnswerSupport.missing(q, List.of(text)));
  }

  @Test
  void matchingUnitMustConcernTheSameSubjectAndLaterEvidenceCanFillTheGap() {
    var q = "运单处理耗时多少秒？";
    String first = "运单处理耗时没有记录。", other = "压缩文件耗时 20 秒。";
    assertNotNull(AnswerSupport.missing(q, List.of(first, other)));
    assertNull(AnswerSupport.missing(q, List.of(first, other, "修正日志中运单处理耗时 3 秒。")));
  }

  @Test
  void answerCheckDoesNotHideEvidenceFromToolsOrSpendASummaryCall() {
    var catalog = mock(BrainCatalog.class);
    var text = segment(1, "v", 0, "静态资源压缩比为 30%。");
    var scope = new Scope(1, 1, Map.of(1L, "v"), List.of(text));
    when(catalog.scope(1, 1, List.of(1L))).thenReturn(scope);
    var model = mock(DeepSeekUtils.class);
    var search = new BrainSearch(null, index.toString(), 4000, .55);
    var query = new BrainQuery(catalog, search, null, model, mock(AnalysisDispatchService.class));
    var assistant = new BrainAssistant(catalog, query, search, null);
    try {
      search.indexText(List.of(text));
      String question = "静态资源压缩花费多少秒？";
      assertFalse(search.lookup(scope, question, false).candidates("TEXT", false).hits().isEmpty());
      var request =
          new AssistantRequest(
              List.of(1L), question, "TEXT", false, false, "WORKFLOW", false, List.of(), "");
      var answer = assistant.ask(1, 1, request).answer();
      assertEquals(List.of("REFUSAL"), answer.claims().stream().map(Claim::kind).toList());
      assertTrue(answer.hits().isEmpty());
      assertTrue(answer.graph().evidence().isEmpty());
      verifyNoInteractions(model);
      verify(catalog, atLeast(2)).verify(scope);
    } finally {
      query.close();
      search.close();
    }
  }

  @Test
  void exactPhraseSearchKeepsOnlyContinuousQuotesIncludingOcr() {
    var a = segment(1, "v", 0, "课程里介绍关系，另有示例。");
    var b = segment(1, "v", 1, "投影", "实体关系示例");
    var scope = new Scope(1, 1, Map.of(1L, "v"), List.of(a, b));
    var search = new BrainSearch(null, index.toString(), 4000, .55);
    try {
      search.indexText(List.of(a, b));
      String q = "查找原文“关系示例”";
      assertFalse(BrainGraph.relationQuery(q));
      var found = search.search(scope, q, "TEXT", false, Graph.empty());
      assertEquals(1, found.hits().size());
      assertEquals("OCR", found.hits().getFirst().evidence().source());
      assertTrue(search.search(scope, "“关系举例”", "TEXT", false, Graph.empty()).hits().isEmpty());
    } finally {
      search.close();
    }
  }
}
