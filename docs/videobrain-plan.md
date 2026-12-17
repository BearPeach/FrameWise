# FrameWise 知识库接口与验收范围

在「上传与分析」管理原片和单视频报告，在「知识库」中组织课程。同一原片可以加入多个库，移出课程和删除知识库都保留资料库中的原片。

下表按开发阶段列出验收重点。操作步骤见[使用与验收](videobrain.md)，自动检索和拒答的测量范围见[固定题集评测](framewise-v18.md)。

| 阶段 | 实施内容 | 验收 |
| --- | --- | --- |
| M0 | 备份当前版本，核对既有解析、检索、权限和播放接口 | 保留可恢复源码与校验清单，记录原有局限 |
| M1 | 个人库、按库选片、复用已有解析、证据版本、索引作业 | 重复加入、跨库共享、删除、失效引用和跨用户访问 |
| M2 | BM25、向量并行检索、RRF、可选重排和有依据的问答 | 术语、同义表达、对比、缺失来源、单路降级 |
| M3 | 字幕时间轴、定位、跨片段播放队列 | 相邻合并、跨视频同时间、手动暂停、竞态、失效和队尾 |
| M4 | 术语归一、关系证据、局部图和一到两跳路径 | A+B 完整路径，A+C 缺第二跳，共现不能推断关系 |
| M5 | 构建、自动化回归、样例、使用与部署文档 | 区分实测、模拟和待测，记录限制与回滚方法 |

## 接口约定

沿用登录令牌、Result 包装和 /analysis 代理。以下路径均以 `/analysis/kb` 开头。每次请求由服务端从登录状态解析用户，拒绝空选和越范围请求。

| 操作 | 请求与返回的 data |
| --- | --- |
| GET /libraries | 返回 Library 数组。Library 有 id、name、members，成员有 mediaId、title、version、textStatus、vectorStatus、graphStatus、message。状态为 PENDING、RUNNING、READY、FAILED、PARTIAL。 |
| POST /libraries | 请求 {name}，返回 Library |
| POST /{kb}/rename，DELETE /{kb} | 改名传 {name}，删除不传正文 |
| POST /{kb}/members，DELETE /{kb}/members/{media} | 加入传 {mediaIds}，移除不传正文 |
| POST /{kb}/retry/{media} | 重建失败或过期的索引 |
| POST /{kb}/assistant | [知识库助手](videobrain-assistant.md)在检索参数上增加 strategy（WORKFLOW 或 AGENT）、compare、context 和 history，返回 {answer,steps,effectiveQuery} |
| POST /{kb}/search | {mediaIds,query,mode,rerank,generate}，mode 可为 AUTO、TEXT、VECTOR、HYBRID、GRAPH，默认 AUTO。generate 默认关闭。返回 {claims,hits,graph,warnings,elapsedMs} |
| POST /{kb}/graph | {mediaIds,query}，query 可为空。返回 Graph |
| POST /{kb}/play | {mediaIds,mediaId,version,segmentId,refs}，返回 {url,segments,partial}。指定片段时按需加载附近原文，refs 可指定合并回放的其他片段。打开完整时间轴时省略 segmentId。 |

Hit 和时间轴片段共用 Evidence。字段为 id（字符串）、mediaId（数字）、title、version（字符串）、segmentId（字符串）、startMs、endMs、source、quote、transcript、ocrTexts（字符串数组）、chunkId（字符串）。Hit 另有 textRank、vectorRank（无排名为 null）、score。Claim 含 text、kind、evidenceIds。Graph 有 nodes、edges、paths、warnings，Node 含 id、name、type、aliases、evidenceIds，Edge 含 id、from、to、predicate、evidenceIds，Path 含 edgeIds、evidenceIds。Graph 另带 evidence 数组以便独立浏览。所有标识在当前范围内解析，不能用脱离范围的 URL 作为引用。
