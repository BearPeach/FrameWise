# FrameWise 1.6 · 从检索结果回到原片

在 Java 并发演示库中打开「问问 AI」，选择「快速问答 → 仅关键词」，关闭模型摘要，输入「阻塞队列」。展开原片出处，点击时间戳。在本地已入库的 11 分 54 秒样片中，播放器跳至 **05:00–06:00**，首屏显示 7 段字幕。实测在 05:06 暂停，展开完整时间轴后仍停在 05:06，共显示 12 段。该课沿用旧的一分钟分段。

[问答与工具](videobrain-assistant.md) · [检索与部署](videobrain.md) · [题集与指标](framewise-v16-benchmark.md) · [六组对照](evaluation/v16/summary.md) · [720 条逐题记录](evaluation/v16/results.jsonl)

## 入库与播放

| 环节 | 触发方式和限制 |
| --- | --- |
| 语音时间戳 | `ASR_TIMESTAMPS=auto` 从现有转写响应读取 `segments` 内的起止秒数，叠加音频分片的起点。仅当时序有效且文本完整时使用。缺失或异常时保留原窗口，无须重发音频。兼容服务可显式选 `verbose_json`，`text` 沿用原窗口。 |
| 语义切分 | `SEMANTIC_MAX_BATCHES=0` 默认关闭额外请求。设为正数后，每个入库任务按批对同一转写窗口内的句子生成向量，每批最多 32 句，限时 30 秒。相邻余弦相似度低于 `SEMANTIC_THRESHOLD=0.62` 或合并后超过 240 个 UTF-16 代码单元时切开。超限或服务不可用的窗口使用原切分逻辑。 |
| 边界复用 | Flyway [V15 迁移](../server/src/main/resources/db/migration/V15__semantic_boundaries.sql) 把切分位置保存在 `vb_segment.speech_breaks`。关键词索引、向量索引、查询定位和修复共用边界。文本偏移量不能换算成实际发音时刻。 |
| 画面理解 | `VISION_ENABLED=false` 默认关闭。开启后，[FrameVision](../server/src/main/java/com/example/server/service/FrameVision.java) 缩小并去重抽帧，按 FFmpeg 的画面时间戳建立最长 3 秒的回看区间。独立标记为 `VISION`，供快速检索时回看核实。模型推断不参与原话摘要、Agent 论证、图谱和 Wiki。 |
| 重排与回放 | 外部重排最多提交 48 个候选，其余保留融合次序，避免多课程命中时丢失候选。打开引文只取前后各 3 段和选中引文，按媒体版本校验，点击「展开完整时间轴」再取全部。 |

沿用项目的服务端环境变量。启用画面理解时设置 `VISION_ENABLED=true`、`VISION_BASE_URL=https://api.siliconflow.cn/v1`、`VISION_MODEL=Qwen/Qwen3-VL-8B-Instruct`，在本地注入 `VISION_API_KEY`。请求格式参考[硅基流动视觉接口](https://docs.siliconflow.cn/docs/userguide/capabilities/vision)。默认每次最多 6 帧，单次超时 8 秒，总预算 30 秒，单次最多输出 128 Token。可用 [环境变量示例](../.env.example) 中的 `VISION_MAX_FRAMES`、`VISION_TIMEOUT_MS`、`VISION_BUDGET_MS`、`VISION_MAX_TOKENS` 调整。

画面理解会发送抽取的图片，语义切分会发送句子，均可能产生费用。本次本地部署保留这两项的关闭默认值，未重建已有视频。真实课程的逐句定位精度仍需用带时间标注的音频验证。当前测试通过模拟转写响应验证了偏移换算和回退，包括 61.300–61.875 秒的定位用例。

## 问答如何核对证据

- **快速问答**可以只取原文。选择仅关键词并关闭摘要时，全程使用本地检索。开启模型摘要时，先生成带引句的草稿，再独立复核结论，两次调用共享 45 秒。
- **深度思考**由模型规划并选择工具。证据缺失、矛盾或引文不符时，在剩余预算内可改写问题并额外做一次本地关键词补查。逐字匹配引句后，独立的核验调用检查数值、范围、限定条件和否定。无法核实的草稿不展示，保留原文和缺口。关系题逐跳核验路径。
- 每个深度问题最多 6 次对话模型请求，含核验，最多 6 次工具调用，其中语义类最多 2 次，模型循环限时 75 秒。具体分支见 [BrainAgent](../server/src/main/java/com/example/server/brain/BrainAgent.java)。

### 在线样例

本轮只发合成讲稿、测试问题和自制示意图。共用 18 次向量请求、1 次视觉请求、5 次 DeepSeek 请求。没有发送用户视频。样本量有限，各项用于连通和行为检查。

| 场景 | 观察 |
| --- | --- |
| [摘要与深度问答](evaluation/v16/answers.json) | 一段讲 Semaphore 的 5 个许可，另一段用 50 个队列槽位干扰。两种模式都回答可同时放行 5 个请求，并给出对应原句。快速摘要用 2 次调用、2268 毫秒，深度思考用 3 次、1830 毫秒。单题耗时无法比较两种模式的典型速度。使用真实 Lucene 与对话模型，存储和图谱为测试替身。 |
| [画面描述](evaluation/v16/vision.json) | [示意图](evaluation/v16/diagram.png) 中的箭头方向和三个橙色框识别正确，左侧蓝色圆角框被描述为正方形。 |
| [语义边界](evaluation/v16/semantic.json) | 三句合成转写中，前两句讲线程池，第三句转到月球公转。BGE-M3 得到两个结束偏移 27 和 36，保留了同主题的前两句。 |

## 检索评测

10 个领域、30 门模拟课、150 个文本片段，共 120 道中文题。以下排名指标按 101 道有答案题逐题平均，另有 6 道缺边题和 13 道无答案题。将 151 个检索文段与 120 道题预先编码，再用精确余弦、本地 Lucene 及规则图谱预览做消融。未测线上 Qdrant、Neo4j 和 BGE 重排服务的效果。表中本地重排按文本匹配特征计分。

| 检索路线 | Recall@5 | MRR@5 | nDCG@5 | 首位命中 | 引文齐全 | 严格拒答 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| BM25 | 0.5644 | 0.5842 | 0.5642 | 58/101 | 53/101 | 6/13 |
| 向量 | 0.9703 | 0.9629 | 0.9509 | 95/101 | 93/101 | 2/13 |
| RRF 融合 | 0.9703 | 0.9728 | 0.9566 | 97/101 | 93/101 | 2/13 |
| RRF 加按需图谱 | 0.9802 | 0.9827 | 0.9697 | 98/101 | 94/101 | 2/13 |
| RRF 加本地重排和按需图谱 | 0.9802 | 0.9596 | 0.9525 | 94/101 | 94/101 | 2/13 |

**主要问题是无答案时仍容易返回相关材料。** 按需图谱这组找全了 17/21 道比较题的引文，恢复了 8/10 条两跳路径，识别了 5/6 个缺边问题。13 道无答案题只有 2 道满足无命中、无引文且显式拒答的严格条件。以 T06 为例，问题要比较公交广播和平台入库时间，检索返回了明确写着“站点广播时间未采集”的日志。这有助于说明数据缺失，但未满足严格拒答。其余 11 题也不能据此判定生成模型给出了错误答案。这套评测只量化检索与引用表现。

### 不调用模型复现

使用 Java 21 和已缓存依赖的 Maven，在 `server` 下运行。第一行使用随包附带的 [BGE-M3 向量](evaluation/v16/vectors.json)，第二行使用本地 TF-IDF 基线。输出分别在 `target/framewise-eval-v16/precomputed/` 和 `target/framewise-eval-v16/offline/`。

```sh
mvn -o -B test "-Dtest=FrameWiseEvaluationTest" "-Dfw16.vectors=../docs/evaluation/v16/vectors.json" "-Dfw16.threshold=0.55"
mvn -o -B test "-Dtest=FrameWiseEvaluationTest"
```

## 本地 HTTP 压测

[测试程序](../server/src/test/java/com/example/server/brain/FrameWiseHttpTest.java) 在本机通过 Undertow 和 Spring MVC 请求 MySQL、Lucene。库内 1000 门模拟课、10000 段，每次限定 100 门，8 个并发线程。每场景预热后测 200 次，三组共 600 次流程、800 个计时请求。固定测试身份和模拟媒体地址，排除了登录、外部模型及视频下载。以下均为本机结果。[原始数据](evaluation/v16/fw16-http.json)

| 流程 | P50 毫秒 | P95 毫秒 | P99 毫秒 | 流程/秒 | 失败 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 精确关键词 | 45.30 | 70.46 | 74.96 | 158.66 | 0 |
| 高频词“队列容量” | 90.34 | 140.78 | 164.99 | 82.46 | 0 |
| 提问后打开引文 | 54.32 | 84.58 | 100.02 | 135.04 | 0 |

复现需要单独的本地 MySQL 实例和空库 `framewise_http_ci`。设置 `FW16_HTTP_PORT` 为该实例端口，通过 `DOVIDEO_IT_USER` 和 `DOVIDEO_IT_PASSWORD` 提供测试账户，`FW16_HTTP_OUT` 指向可写的 JSON 文件绝对路径。在 `server` 下执行 `mvn -o -B test "-Dtest=FrameWiseHttpTest"`。测试校验库名和空库条件后会运行迁移并写入样本，每次复现使用新的空库。

本轮后端常规回归通过 706 项，条件跳过 7 项。其中 3 项在线测试和 1 项 HTTP 压测已单独通过，余下 3 项为上一版可选测试。前端通过 59 项，构建及格式检查通过。
