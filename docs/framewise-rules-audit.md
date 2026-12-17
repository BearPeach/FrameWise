# FrameWise 1.8.1 · 硬编码规则审查

本次检查覆盖知识库建图、检索、快速问答和深度思考，也抽查了单视频分析。优先级取决于规则能否在看到足够证据之前拦下正确答案。表中的风险示例源于静态代码分析，回归测试单独列出。

## 本次已经改动

- 深度思考在生成时用 `requiresPath` 判断用户是否要查证实体之间的关系。普通综合回答仍经过一次独立核验，核验器也能要求查图。任一次要求路径后，补检不能撤销这一要求。只有能匹配原问题的完整路径才可生成关系结论。模型漏给字段时保留原有问法匹配作为兼容处理。
- 快速问答开启模型评估后，自动检索命中“使用、支持、通过”等词仍会尝试查图。若既无边也无路径，则继续混合检索和模型评估。用户明确选择查图时仍严格按图谱回答。只找到一部分边时仍会展示已知关系和缺口。
- 一次反思补检优先使用核验器针对缺失信息建议的 `retryQuery`，其次采用回答模型提供的查询，再尝试原问题或已知别名。移除了正则删词和自动追加“定义 示例”“异同 示例”。补检只走本地关键词检索，限定原课程、检查重复请求，检索词本身不能成为答案依据。

涉及 [AgentEvidence](../server/src/main/java/com/example/server/brain/AgentEvidence.java)、[BrainAgent](../server/src/main/java/com/example/server/brain/BrainAgent.java)、[ClaimVerifier](../server/src/main/java/com/example/server/brain/ClaimVerifier.java)、[BrainQuery](../server/src/main/java/com/example/server/brain/BrainQuery.java) 和 [BrainGraph](../server/src/main/java/com/example/server/brain/BrainGraph.java)。

## 仍会改变答案的规则

| 优先级 | 位置 | 现状与风险 | 建议 |
| --- | --- | --- | --- |
| 高 | [GraphFacts](../server/src/main/java/com/example/server/brain/GraphFacts.java) 的 `admit`、`proof` 和 `supportedBy` | 模型提出的关系在接收和回读时都要重新匹配固定句式。“滤波器是采集系统的组成部分”可核验，“采集系统内装有滤波器”可能漏掉。“非阻塞队列”“不可变对象”中的单字也会命中整句否定过滤。 | 保留原文跨度、片段归属、方向和版本校验。请独立核验器对未识别句式判定主语、宾语、作用范围及否定语义。保存可复核的抽取结果、核验版本和证据位置，先用正反例对照，避免直接放开入库。 |
| 高 | [GraphFacts](../server/src/main/java/com/example/server/brain/GraphFacts.java) 的 `VOCABULARY`、`resolve` 和 [EntityAlignment](../server/src/main/java/com/example/server/brain/EntityAlignment.java) | 内置 25 个词条，偏 Java、网络和 AI。陌生中英混合术语通常需要显式定义。实体合并依赖唯一候选、最短长度与共同邻居。跨领域同名缩写可能误合并或漏合并。 | 先从授权课程的定义句抽取候选和来源，按库维护同义词及冲突，未消歧的缩写继续隔离。 |
| 高 | [BrainAssistant](../server/src/main/java/com/example/server/brain/BrainAssistant.java) 的 `FOLLOW_UP`、[BrainGraph](../server/src/main/java/com/example/server/brain/BrainGraph.java) 的 `QUESTION` 和 [BrainSearch](../server/src/main/java/com/example/server/brain/BrainSearch.java) 的 `COMPARE` | 追问靠固定开头和 60 字阈值，自动查图、跨课程比较仍依赖关键词。比较同一门课里的两种方法也可能触发跨课补查。查到无关的边时，快速模式仍可能按关系题处理。 | 让检索提示和显式比较指令分开，基于问题与上下文评估所需的证据类型，记录误路由样例。 |
| 中 | [AnswerSupport](../server/src/main/java/com/example/server/brain/AnswerSupport.java) | 纯本地检索和异常降级依赖 8 类度量、姓名、归因及暂定表述等规则。一刻钟、单位换算和缺失统计量可能被误判。 | 维持离线可用性，区分“未找到匹配原文”和“已判定证据不足”。单独统计误拒及错误放行。 |
| 中 | [BrainQuery](../server/src/main/java/com/example/server/brain/BrainQuery.java) 与 [AgentEvidence](../server/src/main/java/com/example/server/brain/AgentEvidence.java) 的正文过滤 | 时间戳过滤还会命中 `100ms` 这样的技术指标。 | 把播放器定位标识和引文内的量值分开校验，增加延迟、比例、时间码正反例。 |
| 中 | [SearchTextIndex](../server/src/main/java/com/example/server/brain/SearchTextIndex.java)、[BrainSearch](../server/src/main/java/com/example/server/brain/BrainSearch.java) | 问句删词、短关键词精确匹配和片段排序仍用词面规则。未启用 BGE 时词项覆盖率影响片段选择，开启本地重排后也影响最终得分。 | 用同义改写、跨语言、低词面重叠问题做消融实验后再调。 |
| 中 | 单视频 [EvidenceVerificationService](../server/src/main/java/com/example/server/service/EvidenceVerificationService.java) 与 [VideoEvidenceRetrievalService](../server/src/main/java/com/example/server/service/VideoEvidenceRetrievalService.java) | 独立于知识库。用数字顺序、否定词和反义词表判定矛盾，融合分数也有固定权重。 | 分开验收单视频报告与知识库，避免把一边的改进当作两边都已覆盖。 |

## 参数与边界

- **可评测调优**。RRF 常量 60，BGE 分数和归一化 RRF 权重 0.9 与 0.1，单课排行上限 12，候选块通常取 48 个。Neo4j 查询支持 1 至 2 跳，Wiki 最多生成 64 个专题。扩大路径深度需要同时调整回表核验、引文呈现和性能测试。
- **应当保留**。用户权限、课程范围、视频版本、原片时间范围、引文逐字匹配、工具白名单、禁止模型指定未授权片段、请求和费用上限。把这些检查交给模型会削弱可验证性。
- **不宜只搬到配置里**。把同一套关键词移入 YAML 方便调整，但仍然是关键词判定。优先跟踪新领域的实体边界、关系方向、误路由和错误拒答率。

## 验收范围

[深度思考测试](../server/src/test/java/com/example/server/brain/BrainAgentTest.java) 覆盖含动作词的普通数量题、核验器发现漏查的关系路径、补检不能撤销路径要求，以及核验器给出补检词。[快速问答测试](../server/src/test/java/com/example/server/brain/BrainAssistantTest.java) 覆盖空图谱下的时长问题和无路径时禁止生成关系断言。测试使用模拟模型，不代表真实模型一定遵守新字段约定。

后端全量回归 752 项通过、9 项按配置跳过。固定中文题集沿用 1.8 的 120 题和 6 条检索路线，比较 720 条结果，未发现原先通过的题目失败或新增误拒答。自动图谱混合检索仍为 114/120。该对照只能检查本地检索回退，不能衡量在线模型的意图判断质量。
