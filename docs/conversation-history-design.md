# 会话历史与稳定性设计

## 目标

把 `/chat` 从“单次请求 + Redis 短期记忆”升级为可查询、可恢复、可审计的会话历史，同时保证：

- 租户和用户强隔离。
- 聊天主链路不因历史持久化失败而失败。
- 长会话可分页加载。
- 失败请求、失效会话、跨用户访问有明确处理。

## 数据模型

`V14__conversations.sql`：

- `conversation`：`(tenant_id, conversation_id)` 主键，记录 `user_id`、标题、状态、消息数、最后消息时间、软删除时间。
- `conversation_message`：`(tenant_id, conversation_id, message_id)` 主键，记录角色、状态、内容、`request_id`、意图、Agent、引用 JSON、创建时间。

索引：

- `conversation(tenant_id, user_id, deleted_at, last_message_at, conversation_id)` 支持用户最近会话列表。
- `conversation_message(tenant_id, conversation_id, created_at, message_id)` 支持时间线分页。

## 生命周期

1. `/chat` 开始：`ConversationService.begin` 校验/创建会话，写入 `USER/PENDING` 消息。
2. 正常完成：`completeTurn` 把用户消息改为 `COMPLETED`，写入 `ASSISTANT/COMPLETED`，更新会话计数和时间。
3. 链路异常：外层捕获异常，把用户消息标记 `FAILED`，再把异常交给统一错误契约。
4. 回答已生成但历史写入失败：只记录告警，聊天回答仍然返回给用户；用户消息尽量标记 `FAILED`，避免显示为“处理中”。
5. 删除：软删除 `deleted_at`，列表和历史不再返回，消息保留供后续保留策略清理。

## 权限边界

- 所有查询都带 `tenant_id + user_id`，没有“按 conversation_id 直接查”的入口。
- 其他用户/租户的会话统一返回 `404 CONVERSATION_NOT_FOUND`，不泄露“存在但无权”。
- 客服/管理员当前也不能跨用户读取聊天历史；跨用户协作通过工单完成。后续如需开放，必须单独设计角色、审计和客户授权。

## 分页

- 列表：`limit 1..50`，按 `last_message_at desc, conversation_id desc` 游标分页。
- 历史：`limit 1..50`，按 `created_at desc, message_id desc` 取页，再在服务端反转成时间正序返回。
- 游标是 Base64URL 的 `timestamp|id`，对客户端不透明；非法游标返回 400。

## 特殊处理

| 场景 | 行为 |
| --- | --- |
| 客户端传入不存在或他人 `conversation_id` | 404，不创建、不泄露 |
| 并发首次创建同一会话 | 捕获唯一键冲突，重新按 owner 查询 |
| 数据库不可用 | 统一 `503 STORAGE_UNAVAILABLE`，`retryable=true` |
| 历史写入失败 | 聊天回答仍返回；记录 `conversation_persist_failed` 告警 |
| 会话已删除后继续发消息 | 404，前端清空当前会话并提示重新发送 |
| 列表/历史加载失败 | 前端展示重试入口，不清空已显示内容 |
| 快速切换会话 | 前端请求序号丢弃过期响应，避免旧会话覆盖新会话 |
| 长历史 | 默认 50 条，加载更早消息时保持滚动位置 |
| 进程崩溃留下 `PENDING` | 维护任务每 5 分钟把超过 10 分钟的 `USER/PENDING` 标记为 `FAILED` |

## 验证

- `ConversationServiceTest` 6/6：创建、标题、外租户拒绝、完成/失败状态、分页游标。
- `ConversationMaintenanceTest` 2/2：过期 `PENDING` 清理阈值。
- `ConversationEndToEndTest` 1/1：真实 MySQL 下的列表、历史、引用、跨租户 404、删除。
- 全量后端回归：413 tests, 0 failures, 0 errors, 0 skipped，BUILD SUCCESS（9 min 43 s）。
- 浏览器实测：发消息后会话出现在列表、刷新恢复历史、切换会话、跨租户登录看不到对方会话。
