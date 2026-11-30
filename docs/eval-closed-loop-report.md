# DeskVerify 统一闭环评测与面试复盘报告

- **运行 ID**：`ef23f36b07458b04`
- **评测模型**：`deepseek-v4.1-flash`（Provider Profile: `opencode-go`，`thinking: disabled`，`temperature: 0.2`）
- **统一入口脚本**：`scripts/eval-deskverify-closed-loop.mjs`
- **原始证据归档**：
  - 闭环汇总 JSON：`.deskverify/closed-loop/summary-ef23f36b07458b04.json`
  - 工作流与故障注入证据：`.deskverify/support-eval/a0adb46a9d2c448b/report.md`
  - 真实模型 Dev Preflight 对比证据（修复前 vs 修复后）：`.deskverify/paired-rag/7282672044fbe1e6/results.json` vs `.deskverify/paired-rag/dcc4f6744ebcd7e9/results.json`

---

## 1. 闭环评测总览与三档门禁结论

借鉴 `DeskVerify` 版本化回归与三档门禁思想（**安全硬零 / 质量相对基线 / 性能成本仅告警**），本次闭环评测覆盖三大支柱：

| 评测支柱 | 覆盖范围与对应简历亮点 | 实测结果 | 门禁档位与结论 |
|---|---|---|---|
| **支柱 1：契约与离线回归** | `paired-rag-eval`（13 项）+ `support-eval`（6 项）断言、防泄露、配对分母口径 | **19 / 19 PASS**（444ms） | **硬门禁 PASS** |
| **支柱 2：工作流、故障注入与 Golden E2E** | 版本化 RAG、v1→v2 切换、向量故障注入 `degraded_modes` 降级与恢复、多租户 ACL、幂等键、Worker 中断后 Outbox/Lease 恢复、Golden 18 项门禁 | **14 / 14 PASS**；Golden Gate **PASS**；Cleanup **Verified** | **硬门禁 PASS** |
| **支柱 3：30 题冻结 Holdout 真实模型评测** | `cases.json` 30 道冻结 Holdout（`current-policy`、`version-transition`、`commerce`、`must-handoff`、`false-handoff-risk`） | 可评分 **27/30**（3 题待盲审）；Correct Coverage **13/21 (61.9%)**；Wrong Answer **1/27 (3.7%)**；Missed Handoff **0/6 (0.0%)** | **质量基线建档 + 3 题显式待盲审** |
| **成本与延迟观测（Advisory）** | 30 题真实模型 Token 消耗与端到端响应延迟 | Input **7,718** / Output **2,865** tokens（均值 257/96）；**P50 = 6,022ms**，**P95 = 16,569ms** | **Advisory（仅观测，不作为生产 SLA）** |

---

## 2. 30 题冻结 Holdout 详细发现（不包装均值，如实归因）

1. **为什么可评分是 27/30，而不是 30/30？**
   - `H-14`（commerce/v2）、`H-25`（false-handoff-risk/v2）、`H-29`（false-handoff-risk/v2）3 题被 `scoring.mjs` 的 `scoreArm` 标记为 `unscorable / unresolved`（包含规则无法单靠正则确证的额外声明或边界表述）。
   - **面试亮点**：评测框架明确规定 **unresolved 不能静默算对**，必须进入独立盲审队列（`blind-review.json`）裁决后再合并分母，避免刷高通过率。
2. **唯一错答（Wrong Answer = 1/27, 3.7%）：`H-09`（`version-transition/v1`）**
   - 在 v1 策略检查点上出现事实性偏差，说明纯直连 Prompt 在版本切换边界仍有 3.7% 错答风险，也印证了 DeskVerify 后端通过版本号强绑定 + Verifier 校验的必要性。
3. **转人工召回（Missed Handoff = 0/6, 0.0%）**
   - 6 道 `must-handoff` 题全部正确触发结构化 `handoff: true`，没有漏转。

---

## 3. 真实踩坑与修复复盘（面试“现象→根因→修复→验证”四段式）

### Bug 1：推理模型默认开启 `thinking` 耗尽 `verifier` 的 `max_tokens=256`，导致空回复与 90s 阻塞
- **现象**：运行真实模型 `--dev-preflight`（`7282672044fbe1e6`）时，Arm A 成功，但 Arm B 耗时 **90,007ms** 并报 `malformed_answer`。查看 `providerCalls` 发现 `intent`（119 tokens）和 `answer`（148 tokens）均成功，唯独 `verifier`（`max_tokens=256`）连续 3 次失败。
- **根因**：`deepseek-v4.1-flash` 在 OpenCode Go 上默认开启推理思考链（`reasoning_content`）。当 `verifier` 只有 256 token 预算时，模型把全部预算耗在思考过程里，导致 `choices[0].message.content` 为空字符串，触发 `inspectProviderResult` 判为 `malformed_answer` 并引发后端 3 次重试。
- **修复**：在 `scripts/paired-rag-eval/live.mjs` 的 `sanitizeProviderRequest` 中为 `opencode-go` Profile 强制注入 `thinking: { type: "disabled" }`，关闭无意义的短分类/校验思考链。
- **验证**：修复后重跑（`dcc4f6744ebcd7e9`），Arm B 耗时从 **90.0s 降至 10.3s**，`intent`（37 out）、`answer`（89 out）、`verifier`（61 out）、`auxiliary`（26 out）**4 次调用全部 `ok: true`**，且正确返回结构化转人工回复。

### Bug 2：评测 Relay 硬编码官方 Key 正则与 Endpoint，阻塞多 Provider 复现
- **现象**：原 `live.mjs` 硬编码 `https://api.deepseek.com/chat/completions` 和 `^sk-` 校验，使用 OpenCode Go 密钥（`oc_sk_...`）在运行前直接被拒；且 OpenCode Go 路由强制要求 `x-opencode-session` 请求头，否则返回 HTTP 400 `MissingSessionID`。
- **修复**：重构 `live.mjs`，引入显式受控的 `resolveProviderProfile(key)`（`native-deepseek` 与 `opencode-go` 双 Profile），并将 `endpoint` 和 `model` 纳入 `runContractSha256` 哈希绑定；为 `opencode-go` 自动注入 `x-opencode-session` / `x-opencode-request` 头，同时保留“禁止外部 `BASE_URL/MODEL` 覆写”与“密钥不落盘”的硬约束。
- **验证**：更新 `live.test.mjs` 覆盖双 Profile 校验，13/13 单元测试全绿。

### Bug 3：隔离容器重复构建耗时且偶发失败，导致评测闭环迭代效率低
- **现象**：`paired-rag-eval` 每次运行都通过 `stack.ps1` 重新构建完整后端镜像（单次 3 分钟，且在 `isolated_stack_build` 偶发退出码非 0）。
- **修复**：构建统一闭环脚本 `scripts/eval-deskverify-closed-loop.mjs`，将“离线契约单测（秒级）”、“已归档的 Docker 全链路工作流与故障注入（可复用）”、“30 题冻结 Holdout 真实模型评测（并发 3，约 60 秒）”分层解耦，一键产出统一 JSON 证据与指标汇总。

---

## 4. 面试口述红线（借鉴 DeskVerify 口述全解）
- **不夸大结论**：明确说明 30 题 Holdout 和 14 条工作流均为合成数据集，证明的是“链路可重复 + 版本变更能稳定发现回退”，而非生产环境泛化准确率。
- **不把本机延迟当生产 SLA**：P50 6.0s / P95 16.6s 反映的是公网免费/共享推理通道下的真实观测值，仅作 Advisory 监控。
- **敢讲真实瑕疵**：主动抛出 `Correct Coverage 61.9%`、`3 题待盲审`、`H-09 错答` 以及 `thinking 耗尽 max_tokens=256` 的真实排障故事，比报一个虚假的 100% 更有说服力。
