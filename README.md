# FrameWise

**跨视频查证，每条引用都能回到原片。** FrameWise 把一组视频整理成可搜索、可追问的知识库。你可以从 Wiki 阅读一个概念，向 AI 助手提问，再点击引用回放支撑结论的片段。

[运行图例](#运行图例) · [三段样片](test-fixtures/videobrain) · [本地启动](#本地启动) · [离线评测](#离线评测) · [知识库接口](docs/videobrain-plan.md) · [AI 助手](docs/videobrain-assistant.md)

## 运行图例

以下截图来自「纸白陶红」版工作台，使用仓库里的三段 Java 并发合成课和本地测试库的索引结果。

**在 Wiki 图谱中找到 AQS**　选中 AQS 后，右侧列出三门课中的相关片段。前两门课给出了直接依据，第三门课只提到了这个术语。

![Wiki 图谱以 AQS 为中心，右侧列出两条直接依据和一条仅提及的引文](docs/screenshots/wiki-graph.png)

**沿着两条关系回看原片**　在全屏 AI 助手里勾选 A、B 两门课，输入「Semaphore 和 CAS 有什么联系？」并点「查图」。点「按路径加入队列」后连续播放。下图中，播放器已从第一门课切到第二门课，正在核对 AQS 如何使用 CAS。

![左侧展示 Semaphore 经 AQS 关联 CAS 的两跳路径，右侧正在连播第二段 B-AQS.mp4](docs/screenshots/assistant-replay.png)

<details>
<summary>展开查看上传与分析、课程管理和 Wiki 文档</summary>

**上传与分析**　拖入本地视频或粘贴网页链接。导入的视频保存在资料库中，可单独分析，也可加入知识库。

![上传与分析首页的本地文件、网页链接入口和三段样片](docs/screenshots/upload.png)

**课程管理**　把视频加入同一个知识库，分别查看文本索引、向量索引和知识图谱的处理状态。

![三门课的文本索引、向量索引和知识图谱均已就绪](docs/screenshots/courses.png)

**Wiki 文档**　打开 AQS 词条，点击正文里的引文编号回到对应片段，或选择「基于本页提问」继续追问。

![AQS 词条的目录、正文、原片证据和引用此页的其他词条](docs/screenshots/wiki-document.png)

</details>

## 一个可以验证的问题

> Semaphore 和 CAS 有什么联系？

将[三段合成课程](test-fixtures/videobrain)上传并加入同一个库。等「课程管理」里的文本和图谱就绪，在「问问 AI」中选择快速问答，保持自动检索。

| 选择的课程 | 应该看到什么 |
| --- | --- |
| A-Semaphore 和 B-AQS | A 讲到 Semaphore 的内部同步器基于 AQS，B 讲到 AQS 使用 CAS 更新同步状态。回答通过 AQS 连接两条证据，分别标注来源。 |
| A-Semaphore 和 C-Glossary | C 只列出 AQS 和 CAS 两个术语。缺少第二条关系时，助手应指出证据缺口。 |

点「查看关系证据」，沿路径把两条引文加入回放队列，可以按推理顺序跨课连播。只想验证播放器时，启动前端后打开[回放测试页](http://localhost:5173/playback-check.html)，直接用仓库内的合成短片检查区间合并、跳转和自动停止。

## 从视频到回答

```mermaid
flowchart LR
    A[上传或链接导入] --> B[音轨转写与画面识别]
    B --> C[带时间范围的片段]
    C --> D[Lucene 与 Qdrant]
    C --> E[关系抽取与实体对齐]
    E --> F[增量 Wiki]
    E --> G[图谱路径查询]
    D --> H[知识库助手]
    G --> H
    F -->|带上下文提问| H
    H --> I[核验引文与视频版本]
    I --> J[原片定位与区间连播]
```

- **视频处理**　Java 21、Spring Boot、MySQL、Redis、MinIO 和 RocketMQ 支撑上传、异步解析与索引任务。FFmpeg 提取音轨和关键帧，语音识别和 OCR 生成可回查的片段。[任务租约与恢复](server/src/main/java/com/example/server/brain/BrainJobs.java)
- **混合检索**　并行运行 Lucene BM25 和 Qdrant 向量检索，用 RRF 融合排名，按需启用 BGE 重排。先确定候选，再按视频和版本批量读取原文。[检索实现](server/src/main/java/com/example/server/brain/BrainSearch.java)
- **GraphRAG 与 Wiki**　将三元组绑定到原文，校验实体边界和关系方向。可选 Neo4j 用 Cypher 查一至两跳路径。Wiki 按课程变更增量更新，页面链接用于导航，事实关系需要独立的片段证据。[图谱与核验](docs/framewise-v18.md) · [Wiki 设计](docs/videobrain-wiki.md)
- **两种问答模式**　快速问答按规则路由，可选模型摘要。深度思考通过 Function Calling 选择工具，按证据缺口补检，独立核验结论。每轮最多 6 次对话模型请求，共享 75 秒预算。模型不可用时保留可核对的原文。[Agent 实现](server/src/main/java/com/example/server/brain/BrainAgent.java)
- **引用回放**　Vue 3 工作台通过视频 ID、内容版本和片段 ID 请求原片。后端复查用户与选课范围，播放器定位到引文时段。重叠片段可合并，跨视频保留队列顺序。[操作与验收](docs/videobrain.md)

## 本地启动

需要 JDK 21、Node.js 22.12+、Docker Compose v2、Bash、curl、FFmpeg（含 ffprobe）和 Tesseract（`chi_sim`、`eng`）。网页链接导入还需 yt-dlp。以下命令在 Bash 中运行。

```bash
git clone https://github.com/BearPeach/FrameWise.git
cd FrameWise
cp .env.example .env
```

编辑本地 `.env`，替换 `DB_PASSWORD`、`MYSQL_ROOT_PASSWORD`、`REDIS_PASSWORD`、`MINIO_SECRET_KEY` 和 `QDRANT_API_KEY` 的示例值。新建数据库时保持 `DB_USERNAME` 与 `MYSQL_APP_USER` 一致。填写 `SILICONFLOW_API_KEY`，确认账号可使用所选的转写、向量和对话模型。配置项见[环境模板](.env.example)。

**终端一**　在仓库根目录启动基础服务和 Java 后端。首次运行时 Flyway 自动创建数据库表。

```bash
bash scripts/dev-up.sh
set -a
source .env
set +a
cd server
./mvnw spring-boot:run
```

**终端二**　在仓库根目录启动前端。

```bash
cd client
npm ci
npm run dev
```

检查[后端就绪状态](http://localhost:9090/ready)，然后打开[工作台](http://localhost:5173/)注册、登录。默认使用 Qdrant。Neo4j 需单独部署，配置见[知识库启动说明](docs/videobrain.md#启动与配置)。

> **数据与费用**　导入、建索引和模型问答可能将音频、问题或相关片段交给配置的服务商并产生费用。视觉模型与模型三元组抽取默认关闭。对已建好文本索引的课程，选择「仅关键词」并关闭「AI 证据评估与摘要」可在本地查原文。请将密钥和登录文件放在版本控制之外。

## 离线评测

只验证检索逻辑时，可直接在克隆后的仓库中运行下列命令。首次构建需要下载 Maven 依赖，评测使用随仓库提供的缓存向量，无需模型密钥或运行中的数据库。

```bash
cd server
./mvnw -B test -Dtest=FrameWiseEvaluationTest \
  -Dfw16.vectors=../docs/evaluation/v16/vectors.json \
  -Dfw.baseline=../docs/evaluation/v18/results.jsonl
```

[固定题集](docs/framewise-v16-benchmark.md)包含 30 门模拟课、150 个片段、120 道中文题。以下是同一批问题的部分路线对照，向量来自 BGE-M3，使用本地精确余弦计算。

| 检索路线 | Recall@5 | MRR@5 | 两跳路径正确 | 缺边识别 |
| --- | ---: | ---: | ---: | ---: |
| BM25 | 56.44% | 0.5842 | 0/10 | 0/6 |
| 向量 | 97.03% | 0.9629 | 0/10 | 0/6 |
| RRF 混合检索 | 97.03% | 0.9728 | 0/10 | 0/6 |
| RRF + 按需查图 | 98.02% | 0.9827 | 10/10 | 6/6 |

自动查图路线有 **114/120** 道题达到各自预期，仍有 4 道跨课比较题和 2 道拒答题未通过。这组数据衡量固定语料上的检索与本地判定，无法据此估计真实视频的转写准确率、在线模型答对率或生产延迟。[完整结果](docs/evaluation/v18/summary.md) · [规则与局限](docs/framewise-rules-audit.md)

## 开发与维护

[贡献与测试指南](CONTRIBUTING.md) · [分析质量与监控](docs/analysis-reliability.md) · [Chrome 侧边栏扩展](extension/README.md) · [MIT 许可证](LICENSE)
