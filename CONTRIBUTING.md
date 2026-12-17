# 参与 FrameWise 开发

运行环境和模型配置见[本地启动](README.md#本地启动)。请使用独立的测试库、测试账号与合成样片。不要把真实媒体、转写、凭据或私有服务地址放入测试夹具、日志和问题描述。

## 代码入口

| 任务 | 位置 | 重点检查 |
| --- | --- | --- |
| 视频分析与任务恢复 | [service](server/src/main/java/com/example/server/service) | 消息重复投递、任务超时、状态恢复与资源回收 |
| 知识库和 AI 助手 | [brain](server/src/main/java/com/example/server/brain) | 用户归属、课程范围、证据版本、逐字核验与工具预算 |
| 持久化 | [Flyway 迁移](server/src/main/resources/db/migration) | 追加新迁移，在空库和已有数据的副本上验证 |
| 工作台与播放器 | [client/src](client/src) | 切库取消旧请求，片段边界、手动暂停与跨课播放 |
| 浏览器扩展 | [extension](extension) | 视频地址识别、登录状态、SSE 重连 |

## 提交前验证

在仓库根目录执行与改动相关的命令。Java 使用 Google Java Format，前端和扩展共用 Prettier 配置。

```bash
(cd server && ./mvnw -B verify)
(cd client && npm ci && npm run format:check && npm test && npm run build)
(cd extension && node --test)
python3 scripts/test_evaluate_claims.py
```

需要格式化时在 `server` 运行 `./mvnw spotless:apply`，在 `client` 运行 `npm run format`。数据库、媒体工具和在线模型的部分集成测试需要单独配置。请在隔离环境中运行，避免影响现有数据或意外计费。服务编排和测试入口见 [CI](.github/workflows/ci.yml)。

调整检索、图谱或拒答策略时，建议同时提交一个能复现问题的最小样例和[固定题集对照](README.md#离线评测)。说明哪些用例发生了变化、哪些测试跳过，以及是否实际调用了模型。
