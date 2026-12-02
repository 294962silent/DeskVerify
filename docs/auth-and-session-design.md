# 身份与会话设计（Phase 1）

## 目标

把当前“手工粘贴一天期演示 JWT”的入口升级为可持续使用的登录会话，同时不破坏已有外部 JWT 接入。

Phase 1 范围：

- 邮箱 + 密码登录。
- 短期访问令牌（JWT，默认 15 分钟）。
- 可轮换、可撤销的刷新令牌（默认 7 天）。
- 租户选择：单租户自动选择，多租户必须显式指定。
- 登录失败限流。
- 前端登录页、自动刷新、退出登录。
- 保留外部 JWT 作为高级接入方式。

不在 Phase 1 范围：

- 注册、邀请、租户开通、角色管理 API。
- 密码重置、MFA、OIDC/SSO。
- 访问令牌即时吊销（依赖 15 分钟短 TTL）。

## 令牌模型

### 访问令牌

- 算法：HS256，复用 `echomind.security.jwt.hmac-secret`。
- Claims：`iss`、`aud`、`sub`（user id）、`tenant_id`、`iat`、`exp`、`jti`。
- 默认 TTL：15 分钟。
- 服务端不保存访问令牌；每次请求由现有 `JwtActorScopeConverter` 从数据库解析角色和客户范围。

### 刷新令牌

- 格式：32 字节安全随机数，Base64URL 无填充。
- 存储：只存 SHA-256 哈希，不存明文。
- 默认 TTL：7 天。
- 每次刷新执行轮换：旧令牌立即撤销，签发新令牌。
- 如果已撤销的旧令牌再次出现，视为重放，撤销该用户全部活跃刷新令牌。
- 退出登录撤销当前刷新令牌。

## 接口

| 方法 | 路径 | 认证 | 说明 |
| --- | --- | --- | --- |
| POST | `/api/v1/auth/login` | 否 | 邮箱、密码、可选 `tenant_id` |
| POST | `/api/v1/auth/refresh` | 否 | 刷新令牌轮换 |
| POST | `/api/v1/auth/logout` | 否 | 撤销刷新令牌，幂等 |
| GET | `/api/v1/auth/me` | 是 | 当前用户、租户、角色、客户范围 |

登录成功返回：

```json
{
  "access_token": "...",
  "refresh_token": "...",
  "token_type": "Bearer",
  "expires_in": 900,
  "user": { "id": "demo-acme-user", "email": "customer@acme.test", "display_name": "Acme Demo User" },
  "tenant": { "id": "acme", "display_name": "Acme Corporation" },
  "roles": ["CUSTOMER"],
  "customer_ids": ["customer-001", "customer-002"]
}
```

## 安全约束

- 密码使用 BCrypt（strength 10），数据库只存哈希。
- 登录失败统一返回 `401 INVALID_CREDENTIALS`，不区分邮箱不存在、密码错误、用户停用。
- 未知邮箱也执行一次 BCrypt 校验，降低时序差异。
- 登录限流：`echomind.rate-limit.auth-login`，默认 10 次/分钟，key 为 `email + client ip`。
- 刷新令牌只存哈希；数据库泄露不能直接复用。
- 刷新令牌轮换 + 重放检测；退出登录立即撤销。
- 多租户登录必须显式提供 `tenant_id`，否则返回 `TENANT_SELECTION_REQUIRED`。

## 数据库

`V13__auth_sessions.sql`：

- `app_user.email`、`app_user.password_hash`，邮箱唯一索引。
- `refresh_token`：id、tenant_id、user_id、token_hash、issued_at、expires_at、revoked_at、replaced_by。
- 过期/撤销令牌由定时任务清理，默认保留 30 天。

`db/demo/V101__auth_demo.sql`：

| 账号 | 密码 | 租户 | 角色 |
| --- | --- | --- | --- |
| `customer@acme.test` | `Demo123!` | acme | CUSTOMER |
| `agent@acme.test` | `Demo123!` | acme | SUPPORT_AGENT |
| `admin@acme.test` | `Demo123!` | acme | TENANT_ADMIN |

## 兼容性

- 现有外部 JWT 继续可用，`scripts/generate-demo-jwt.ps1` 不需要改动。
- 登录只新增端点，不改变 `/chat`、`/api/v1/**` 的鉴权方式。
- 前端保留“使用外部 JWT”高级入口，便于接入企业 IdP 或调试。

## 验证记录（2026-12-02）

- `AuthServiceTest` 10/10：登录、错误密码、未知邮箱、停用用户、多租户选择、限流、刷新轮换、重放撤销、退出登录。
- `JwtTokenServiceTest` 1/1：签发令牌的 claims、签发方、受众和有效期。
- `AuthEndToEndTest` 6/6：真实 MySQL + demo 数据下的登录、`/me`、刷新轮换、重放拒绝、退出、错误密码、匿名拒绝。
- 全量后端回归：404 tests, 0 failures, 0 errors, 0 skipped，BUILD SUCCESS（9 min 39 s）。
- 浏览器实测：客户登录、刷新页面恢复会话、退出、管理员登录、管理员专属知识库视图、客户 `/chat` 与 RAG 工具链。

## 后续阶段

1. 租户邀请、成员管理、角色管理 API 与页面。
2. 密码重置、MFA、OIDC/SSO、JWKS 与密钥轮换。
3. 访问令牌 jti 黑名单或短期会话表，实现即时吊销。
4. 登录审计与异常登录告警。
