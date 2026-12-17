# FrameWise Web

FrameWise 的 Vue 3 前端，包括视频上传、单片分析、知识库 Wiki、AI 助手和原片回放。请先按[启动指南](../README.md)配置后端，再在本目录执行以下命令。

```bash
npm ci
npm run dev
```

开发服务器默认通过 Vite 代理访问 `http://localhost:9090`。后端地址不同时，在项目根目录 `.env` 中设置 `VITE_DEV_PROXY_TARGET`；前后端分开部署时设置 `VITE_API_BASE_URL`。
