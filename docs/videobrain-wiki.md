# FrameWise 1.6 · 全库 Wiki

登录[工作台](http://127.0.0.1:5173/)后打开「知识库」。每个库独立维护一份 Wiki。直接阅读已有索引不调用模型。添加新视频时，转写、向量化与可选的术语抽取、关键帧视觉描述、句向量切片均可能产生费用。视觉描述只作为检索线索，不能生成 Wiki 原文或关系。

## 用三段课验证

使用[三门合成课](../test-fixtures/videobrain)，在「上传与分析」上传后，通过「课程管理」加入同一个库。等待文本和图谱就绪。

1. 打开「Wiki 图谱」。无需选课，能看到 1 篇导览、1 篇专题、3 个概念、3 篇课程笔记。18 组连线按页面对去重，互相引用只画一条。拖动画布或节点，滚轮缩放，点图例筛选，点「聚焦当前」保留一层邻居。
2. 点 AQS。两条直接依据来自 A 和 B。C 只列举术语。点「只播放直接依据」连续回看 A、B，点「顺序回放」也能查看 C。每段都从 00:00 开始，媒体 ID、版本和片段号共同标识出处。
3. 点「阅读全文」。桌面端左侧为目录，中间为正文，右侧为原片和双向链接。窄屏下展开目录，原片在文章下方。点正文上标 2 可看 B 课，关闭后仍停在 AQS。点「从 Semaphore 到 CAS」核对两步推断。工具栏可导出带脚注的 Markdown，导出文件只含来源名称和时间，播放地址在回放时单独签发。
4. 按 Ctrl K 或 ⌘ K 搜索「信号量」，按回车进入 Semaphore。点击「基于本页提问」会在[助手](videobrain-assistant.md)中选中 A。展开「问答范围」点「全选」可选中 A、B、C。用户确认后才提交。问答最多支持 100 门，超出时明确提示。Wiki 浏览无此上限。
5. 在助手侧栏或全屏模式下选择课程并提问。点击「查看关系证据」核对推理路径，或点击「查图」浏览所选课程的关系。「时间轴」和原问答队列继续保留。Wiki 另用独立队列，共用播放器和时间轴组件。

## 阅读链接和事实关系

| 信息 | 来源 | 用途 |
| --- | --- | --- |
| 页面链接 | 正文中指向其他页面的稳定 ID | 导航、反向链接、图谱浏览 |
| 直接依据 | 通过片段原文、谓词、端点和方向核验的关系 | 支持文中的具体步骤 |
| 仅提及 | 出现词条或仅有可定位的原文 | 供读者回看上下文 |
| 跨课推断 | 不同课程支撑的两条有向关系 | 逐步展示，不能据此推出起点直达终点 |

页面链接不会写入 Neo4j 的事实边，也不会作为回答依据。问答继续从本轮有权限的课程和原始片段检索。例子中移出 B 后，C 仍保留两个术语，专题撤回完整推断并说明缺少第二跳。其他库的 B 不受影响。若已无相关依据，自动页面可以消失。

## 实现与更新

- [WikiBuilder](../server/src/main/java/com/example/server/brain/WikiBuilder.java) 使用规则和模板。导览来自目录，课程页按现有知识块整理转写和画面文字，概念页按已确认的名称与别名聚合，专题查找共享中间概念的跨课路径。未处理课程有占位。状态变化后自动刷新。
- [BrainWiki](../server/src/main/java/com/example/server/brain/BrainWiki.java) 复用现有文本、图谱索引任务。每次读取核对登录用户、库归属、成员批次、视频版本和索引状态。内容指纹未变时直接读取已发布页面。发生变化时只重算受影响的课程组和总目录，批量写入修订变化的页面、链接与证据，删除已撤回页面。后台构建期间不持有知识库写锁。发布事务开始时加锁，检查旧版指纹、成员和内容版本，提交前再次核对，变化时丢弃草稿，最多尝试三次。
- [V14 迁移](../server/src/main/resources/db/migration/V14__graph_lookup_wiki_queue.sql) 新增持久化刷新队列。成员或索引变化时按库合并请求，新的请求编号防止旧任务误删新任务。每 2 秒检查一次到期记录，两个工作线程并发处理，同一实例中同库只构建一次。失败后退避重试。读取发现指纹变化时等待同库任务，每次最多等 8 秒，未能确认版本时不返回过期页面。
- [V13 迁移](../server/src/main/resources/db/migration/V13__incremental_wiki.sql) 新增来源表 vb_wiki_source 和按媒体、版本、起始时间建立的片段索引。参考 [WeKnora 的 Wiki 流程](https://github.com/Tencent/WeKnora/blob/main/website-docs/03-features/14-wiki.md) 和[任务实现](https://github.com/Tencent/WeKnora/blob/main/internal/application/service/wiki_ingest.go)，将来源变化、关联页面重建和目录发布分开。FrameWise 在后台合并变更，继续使用本地规则生成页面。
- [WikiDelta](../server/src/main/java/com/example/server/brain/WikiDelta.java) 比较每课的版本、名称、成员批次、索引状态与事实版本。合并新旧两组标题、实体键、名称与别名依赖，沿共享依赖找到受影响课程。课程移出后仍能从上一版依赖定位要撤回的词条。库改名只重做导览。未受影响的课程复用已发布的目录示例和页面修订。
- [V12 迁移](../server/src/main/resources/db/migration/V12__wiki.sql) 增加 vb_wiki_state、vb_wiki_page、vb_wiki_link、vb_wiki_evidence。版本指纹及当前正文随页面保存。采用异步更新与读取时校验，无需额外消息主题。移出后下次服务端读取或播放会重新校验。客户端在索引进行中约 5 秒同步一次，稳定时约 30 秒同步一次，另有手动刷新。已签发的播放地址沿用原有短期有效期。
- [WikiWorkspace](../client/src/components/WikiWorkspace.vue) 在图谱和文档间共享同一页面 ID。画布超过 18 个节点时按类型和共同专题分组，点击分组逐层展开。布局仅将按库分开的坐标与散列键保存在浏览器中。

## API

所有路径均以 `/analysis/kb/{kb}/wiki` 开头，使用正式项目登录拦截器和标准响应结构。

| 方法及相对路径 | 结果 |
| --- | --- |
| GET `/graph` | 当前快照版本、所有页面摘要、别名和出链 |
| GET `/pages` | 页面目录，含页面修订指纹 |
| GET `/pages/{id}` | 正文段落、链接、引文和反向链接 |
| GET `/search?q=信号量` | 按标题、别名、正文匹配优先级返回页面 ID |
| POST `/pages/{id}/play` | 校验 fingerprint、mediaId、version、segmentId 和当前批次，返回临时地址及时间轴 |

## 验收和边界

- 前端在 client 运行 `npm test`、`npm run build` 和 `npm run format:check`。后端在 server 运行 `mvn verify`。执行独立 MySQL 回归时使用空测试库 `videobrain_wiki_ci`，在进程环境设置 VB_WIKI_IT_PORT、DOVIDEO_IT_USER、DOVIDEO_IT_PASSWORD。测试只接受本机端口和该空库，使用 Flyway 建表及合成课程数据。请勿指向业务数据库。
- [规则测试](../server/src/test/java/com/example/server/brain/WikiBuilderTest.java) 与 [MySQL 集成测试](../server/src/test/java/com/example/server/brain/WikiIntegrationTest.java) 覆盖重复读取、101 门课、权限隔离、同时间戳不同媒体、来源撤回、成员重加、迟到的索引发布和换版。真实账号的验收只浏览原有样片。
- 当前自动专题最多 64 篇，每个中间概念最多 4 篇，每个方向考察前 12 个邻词。即使未生成专题，课程和词条仍可在目录访问。正文质量取决于转写、画面文字以及可核验的关系。仅有原文的课程也可回放。
- 当前只维护最新自动修订。人工笔记、模型改写建议、历史版本回滚留待后续。超大库的聚合在客户端完成，图接口仍下发全量摘要。初次构建、升级后首次读取或专题达到全局 64 篇上限时，可能需要全量重建。课程共享高频术语时，受影响的范围也可能覆盖全库。仍需读取全库的轻量成员和依赖元数据。未做大规模并发压测。
