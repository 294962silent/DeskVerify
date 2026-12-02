# DeskVerify Frontend

DeskVerify 的 Vue 3 + Vite 管理端。

## 功能

- 客服 Agent 对话、会话历史、Citation 引用链和检索降级状态
- 会话新建/切换/历史分页，刷新后恢复
- 知识库检索、导入、版本发布和迁移
- 工单创建、认领、解决、关闭和重开
- Golden RAG、转人工策略和评测报告
- 邮箱密码登录、自动刷新、外部 JWT 兼容

## Release Runtime

`v0.1.5` 推荐在仓库或发布包根目录用 PowerShell 7 启动：

```powershell
.\start.ps1
```

浏览器访问：

```text
http://127.0.0.1:5173
```

前端 Nginx 将 `/api/java/` 反向代理到 Compose 内部的 Java 后端，
可通过 `/api/java/docs` 打开 Swagger。启动、端口和停止说明见
[Windows 发布指南](../docs/RELEASE_WINDOWS_V0_1_5.md)。

## Local Development

开发前端时需要 Node.js 22。先启动 Java 后端，再从 `EchoMindFrontend` 目录运行：

```powershell
npm ci
npm run dev
```

Vite 默认将 `/api/java` 代理到：

```text
http://localhost:8080
```

如果 Docker 前端已使用 `5173`，可以用 `npm run dev -- --port 5174` 启动 Vite。

需要覆盖后端地址时：

```powershell
$env:VITE_JAVA_API_URL = "http://localhost:8080"
npm run dev
```

## Authentication

页面默认使用邮箱密码登录。演示账号密码均为 `Demo123!`：

| 账号 | 角色 | 用途 |
| --- | --- | --- |
| `customer@acme.test` | CUSTOMER | 客户对话、工单 |
| `agent@acme.test` | SUPPORT_AGENT | 客服工单处理 |
| `admin@acme.test` | TENANT_ADMIN | 知识库与评测 |

登录后访问令牌默认 15 分钟，刷新令牌 7 天；前端会在 401 时自动轮换刷新令牌并重试一次。
根目录 `.deskverify/demo-token.txt` 中的兼容 JWT，或企业 IdP 签发的 JWT，可通过登录页
“使用外部 JWT”入口继续使用。评测与知识库管理仍要求租户管理员身份。

## Tests

```powershell
npm test -- --run
npm run build
```
