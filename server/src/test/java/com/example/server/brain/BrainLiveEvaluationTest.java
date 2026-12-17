package com.example.server.brain;

import static com.example.server.brain.Brain.*;
import static com.example.server.brain.BrainSearchTest.segment;
import static org.junit.jupiter.api.Assertions.*;

import com.example.server.service.AgentTelemetry;
import com.example.server.service.QdrantVectorStore;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** Paid, opt-in evaluation. Synthetic transcripts only. Never reads a library, file or chat. */
@EnabledIfEnvironmentVariable(named = "FW_LIVE_EVAL", matches = "yes")
class BrainLiveEvaluationTest {
  static final String BASE = "https://api.siliconflow.cn/v1",
      VECTOR = "BAAI/bge-m3",
      MODEL = "BAAI/bge-reranker-v2-m3";
  static final String QDRANT = "http://127.0.0.1:6333";
  final ObjectMapper json = new ObjectMapper();
  final Path out = Path.of(System.getenv("FW_LIVE_OUT"));
  final String sf = System.getenv("SILICONFLOW_API_KEY");
  @TempDir Path directory;
  private static final List<String> CORPUS =
      List.of(
          "synchronized 通过对象监视器保证临界区互斥访问，一次只允许一个线程进入。",
          "Semaphore 使用许可计数限制并发数。示例中有五个许可，可以同时放行五个请求。",
          "阻塞队列容量有限，满了以后生产者调用 put 会等待消费者腾出空间。",
          "线程池复用工作线程，避免频繁创建和销毁线程的开销。",
          "乐观锁更新时在 WHERE 中校验原版本号，写入冲突时受影响行数为零。",
          "在 Redis 异步复制模式下，主节点故障切换时可能丢失尚未复制的数据。",
          "消息消费端用订单编号作为幂等键，重复投递时直接返回已经保存的结果。",
          "防止缓存穿透可以缓存空值，也可以在请求到达数据库前用布隆过滤器拦截无效键。",
          "热点键失效后可用互斥锁让一个请求重建缓存，缓解缓存击穿。",
          "大量缓存同一时刻到期容易导致缓存雪崩，过期时间叠加随机抖动可以分散压力。",
          "事务提交时，redo log 按配置刷盘，可用于数据库崩溃后的持久化恢复。",
          "undo log 记录历史版本，支持回滚和多版本一致性读取。",
          "在 InnoDB 联合索引 (a,b,c) 中，最左前缀原则影响查询能否有效利用索引。",
          "线程本地变量在工作线程复用时应在 finally 内执行 remove，避免请求之间的数据残留。",
          "CAS 会比较内存中的旧值，只有符合预期才执行原子替换。",
          "为 CAS 增加版本戳可以识别变量被更改后又恢复为旧值的 ABA 问题。",
          "运行时栈过深常见原因是递归函数缺少终止条件，最终触发 StackOverflowError。",
          "如果多个线程以相反次序申请两把锁，可能形成循环等待。统一加锁顺序可以预防死锁。",
          "Redis 的 AOF 记录写命令，RDB 保存某一时刻的内存快照。",
          "连接池复用数据库连接，减少频繁建立网络连接和认证的开销。");

  record Label(int expected, String question) {}

  static final List<Label> CASES =
      List.of(
          new Label(0, "Java 哪个关键字可以让共享代码区每次只进一个人？"),
          new Label(1, "Semaphore 有几个许可？"),
          new Label(2, "生产端太快，容器装满后怎样让写入方等一等？"),
          new Label(3, "怎么降低反复新建工作线程的成本？"),
          new Label(4, "怎样发现我保存前别人已经改了这条记录？"),
          new Label(5, "Redis 故障切换可能遗失什么？"),
          new Label(6, "同一笔订单的事件到达两遍怎样防止二次处理？"),
          new Label(7, "大量根本不存在的 key 如何在查库之前过滤掉？"),
          new Label(8, "热点键失效时怎样避免所有人同时回源？"),
          new Label(9, "缓存雪崩"),
          new Label(10, "机器宕机重启后依靠哪一种日志恢复已提交的修改？"),
          new Label(11, "哪个日志支持事务回滚？"),
          new Label(12, "联合索引最左前缀原则"),
          new Label(13, "复用线程导致上一个用户的信息残留怎么办？"),
          new Label(15, "值从 A 变成 B 又变回 A，如何察觉中途发生过修改？"),
          new Label(17, "双方各占一把锁又互相等对方，怎么预防？"));

  // Persist reservations before any remote call. Re-running a failed test reuses successful
  // vectors.
  synchronized void reserve(String kind, int limit) {
    try {
      Path file = out.resolve(kind + ".count");
      int count = Files.exists(file) ? Integer.parseInt(Files.readString(file)) : 0;
      if (count >= limit) throw new AssertionError("Budget " + kind);
      Files.writeString(file, "" + (count + 1));
    } catch (java.io.IOException failure) {
      throw new AssertionError(failure);
    }
  }

  class Vectors extends EmbeddingUtils {
    Vectors() {
      super(sf, BASE, VECTOR);
    }

    @Override
    public synchronized List<Double> embed(String text) {
      var cache = out.resolve("vector-" + GraphFacts.id(VECTOR, text) + ".json");
      try {
        if (Files.exists(cache))
          return json.readValue(cache.toFile(), new TypeReference<List<Double>>() {});
        reserve("vector", 80);
        var v = super.embed(text);
        json.writeValue(cache.toFile(), v);
        return v;
      } catch (java.io.IOException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  @Test
  void measure() throws Exception {
    Files.createDirectories(out);
    var vectors = new Vectors();
    var reranker =
        new BgeReranker(json, sf, BASE, MODEL, 10000) {
          @Override
          double[] score(String query, List<String> docs) {
            reserve("rerank", 30);
            return super.score(query, docs);
          }
        };
    String prefix = "fw_eval_" + UUID.randomUUID().toString().replace("-", "");
    String key = System.getenv("QDRANT_API_KEY");
    var store = new QdrantVectorStore(null, true, QDRANT, key, prefix);
    var search =
        new BrainSearch(
            new BrainVectorIndex(null, store, vectors), directory.toString(), 15000, .55, reranker);
    var rows = new ArrayList<Evidence>();
    var scopes = new TreeMap<Long, String>();
    var points = new ArrayList<QdrantVectorStore.BrainPoint>();
    for (int i = 0; i < CORPUS.size(); i++) {
      long id = 1 + i % 4;
      scopes.put(id, "live");
      rows.add(segment(id, "live", i / 4, CORPUS.get(i)));
    }
    for (long id : scopes.keySet()) {
      var clips = rows.stream().filter(e -> e.mediaId() == id).toList();
      search.indexText(clips);
      for (var e : clips)
        for (var p : SemanticPassages.pieces(e))
          points.add(
              new QdrantVectorStore.BrainPoint(
                  BrainSearch.key(e), p.chunkId(), vectors.embed(p.quote())));
    }
    var report = new LinkedHashMap<String, Object>();
    var scope = new Scope(1, 1, scopes, rows);
    try {
      store.upsertBrain(points);
      for (String mode : List.of("TEXT", "VECTOR", "HYBRID", "BGE")) {
        int first = 0, top5 = 0;
        double rr = 0;
        var details = new ArrayList<Object>();
        for (var label : CASES) {
          var query = label.question();
          if (!mode.equals("TEXT"))
            vectors.embed(query); // one real embedding shared across ablations
          var answer =
              search.search(
                  scope,
                  query,
                  mode.equals("BGE") ? "HYBRID" : mode,
                  mode.equals("BGE"),
                  Graph.empty());
          assertTrue(
              answer.warnings().stream().noneMatch(w -> w.contains("不可用") || w.contains("超时")),
              answer.warnings().toString());
          var hits = answer.hits().stream().map(h -> h.evidence().id()).toList();
          String gold = rows.get(label.expected()).id();
          int rank = hits.indexOf(gold) + 1;
          if (rank == 1) first++;
          if (rank > 0 && rank <= 5) {
            top5++;
            rr += 1.0 / rank;
          }
          details.add(
              Map.of(
                  "query",
                  query,
                  "expected",
                  gold,
                  "rank",
                  rank,
                  "top",
                  hits.stream().limit(5).toList()));
        }
        report.put(
            mode,
            Map.of(
                "count",
                CASES.size(),
                "top1",
                first,
                "top5",
                top5,
                "mrr5",
                rr / CASES.size(),
                "cases",
                details));
        json.writerWithDefaultPrettyPrinter()
            .writeValue(out.resolve("retrieval.json").toFile(), report);
      }
    } finally {
      search.close();
      var cleanup =
          HttpRequest.newBuilder(
                  URI.create(
                      QDRANT
                          + "/collections/"
                          + prefix
                          + "_vb_"
                          + points.getFirst().vector().size()))
              .header("api-key", key)
              .DELETE()
              .build();
      int status =
          HttpClient.newHttpClient()
              .send(cleanup, HttpResponse.BodyHandlers.discarding())
              .statusCode();
      assertTrue(status == 200 || status == 404);
    }
  }

  @Test
  void judge() throws Exception {
    Files.createDirectories(out);
    var workers = new ThreadPoolTaskExecutor();
    workers.initialize();
    try {
      var telemetry = new AgentTelemetry(null, json, null);
      var model =
          new DeepSeekUtils(
              System.getenv("DEEPSEEK_API_KEY"),
              "https://api.deepseek.com",
              "deepseek-flash",
              35,
              true,
              0,
              0,
              0,
              50000,
              telemetry,
              json,
              workers);
      var redis = segment(1, "live", 0, CORPUS.get(5));
      var permits = segment(2, "live", 0, CORPUS.get(1));
      var examples =
          List.of(
              pair(redis, "主节点故障切换时可能丢失未复制的数据。"),
              pair(redis, "每次主节点切换都一定会丢失数据。"),
              pair(permits, "该示例允许五个请求同时通过。"),
              pair(permits, "示例中最多可以放行五十个并发请求。"));
      reserve("judge", 6);
      var verdicts =
          ClaimVerifier.check(
              examples, Map.of(redis.id(), redis, permits.id(), permits), model, json);
      json.writeValue(out.resolve("verdicts.json").toFile(), verdicts);
      assertEquals(4, verdicts.size());
    } finally {
      workers.shutdown();
    }
  }

  static Claim pair(Evidence e, String claim) {
    return new Claim(
        claim, "SYNTHESIS", List.of(e.id()), List.of(new Quote(e.id(), e.transcript())));
  }
}
