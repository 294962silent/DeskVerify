<template>
  <LoginPanel
    v-if="authState !== 'authenticated'"
    :loading="authState === 'loading'"
    :error="authError"
    @authenticated="handleAuthenticated"
    @external-token="handleExternalToken"
  />
  <main v-else :class="['app-shell', `app-shell-${activeView}`]">
    <header class="topbar">
      <a class="brand" href="#" aria-label="DeskVerify 首页" @click.prevent="activeView = 'chat'">
        <span class="brand-mark">E</span>
        <span class="brand-name">DeskVerify</span>
      </a>

      <nav class="view-nav" aria-label="工作区">
        <button :class="{ active: activeView === 'chat' }" @click="activeView = 'chat'">对话</button>
        <button :class="{ active: activeView === 'tickets' }" @click="activeView = 'tickets'">工单</button>
        <button :class="{ active: activeView === 'knowledge' }" @click="activeView = 'knowledge'">知识库</button>
        <button :class="{ active: activeView === 'evaluation' }" @click="activeView = 'evaluation'">评测</button>
      </nav>

      <div class="topbar-tools">
        <span class="environment-pill">
          <i :class="healthOk ? 'online' : 'offline'"></i>
          {{ currentBackend.label }}
        </span>
        <a class="docs-link" :href="docsUrl" target="_blank" rel="noreferrer">API 文档</a>
        <button
          class="avatar-button"
          :title="`${authSession?.user?.displayName || '当前用户'} · 点击退出登录`"
          @click="logout"
        >{{ userInitial }}</button>
      </div>
    </header>

    <div v-if="toast" class="toast" role="status">{{ toast }}</div>

    <section v-if="activeView === 'chat'" class="page page-chat">
      <div class="page-heading">
        <div class="heading-copy">
          <span class="kicker">Conversation lab</span>
          <h1>和客服 Agent 对话</h1>
          <p>发送一条真实请求，查看它如何识别意图、选择 Agent 并生成回复。</p>
        </div>
        <div class="heading-actions">
          <span class="session-label">{{ settings.conversationId || '新会话' }}</span>
          <button class="quiet-button" :disabled="busy" @click="newConversation">新会话</button>
        </div>
      </div>

      <div class="chat-layout">
        <section class="chat-stage">
          <div class="stage-bar">
            <div class="stage-context">
              <span class="context-dot"></span>
              <span>{{ currentBackend.baseUrl }}</span>
            </div>
            <span>{{ messages.length }} 条消息</span>
          </div>

          <div class="messages" ref="messageList">
            <div v-if="historyError" class="history-error" role="alert">
              {{ historyError }}
              <button class="inline-link" @click="retryHistory">重试</button>
            </div>
            <button
              v-if="historyCursor"
              class="history-more"
              :disabled="historyLoading"
              @click="loadOlderMessages"
            >{{ historyLoading ? '加载中...' : '加载更早消息' }}</button>
            <div v-if="historyLoading && messages.length === 0" class="history-loading">会话历史加载中...</div>
            <article v-for="item in messages" :key="item.id" :class="['message', item.role]">
              <div class="message-meta">
                <span>{{ item.role === 'user' ? '你' : currentBackend.label + ' Agent' }}</span>
                <small v-if="item.meta">{{ item.meta }}</small>
              </div>
              <p>{{ item.content }}</p>
              <div
                v-if="item.citations?.length || item.degradedModes?.length"
                class="message-evidence"
              >
                <div v-if="item.degradedModes?.length" class="message-degraded">
                  检索降级：{{ item.degradedModes.join(' · ') }}
                </div>
                <article
                  v-for="citation in item.citations"
                  :key="citation.citation_id"
                  class="message-citation"
                >
                  <div>
                    <strong>[{{ citation.citation_id }}] {{ citation.document_title }}</strong>
                    <small>
                      v{{ citation.version_number }}
                      · {{ citation.section_title || citation.heading_path || '正文' }}
                    </small>
                  </div>
                  <p>{{ citation.excerpt }}</p>
                </article>
              </div>
              <div v-if="item.trace" class="message-trace">
                <div class="trace-head">
                  <span>工具调用</span>
                  <small v-if="item.trace.requestId">#{{ item.trace.requestId }}</small>
                </div>
                <div v-if="item.trace.toolCalls?.length" class="trace-calls">
                  <details v-for="(call, index) in item.trace.toolCalls" :key="`${item.id}-${index}`" open>
                    <summary>
                      <strong>{{ call.tool_name || 'unknown_tool' }}</strong>
                      <span>{{ call.success ? '成功' : '失败' }}</span>
                    </summary>
                    <pre>{{ formatJson(call.input || {}) }}</pre>
                  </details>
                </div>
                <div v-else class="trace-empty-block">
                  <p>本次请求已生成 trace，但没有可展示的工具输入。</p>
                  <p v-if="item.trace.toolsUsed?.length" class="trace-note">已调用：{{ item.trace.toolsUsed.join(' · ') }}</p>
                </div>
              </div>
            </article>

            <div v-if="messages.length === 0" class="empty-state">
              <div class="empty-symbol">✦</div>
              <h2>从一个客户问题开始</h2>
              <p>下面的快捷问题只是起点，你也可以直接输入自己的测试用例。</p>
              <div class="starter-prompts">
                <button @click="usePrompt('我想申请退款，订单号是 #12345')">退款申请</button>
                <button @click="usePrompt('登录时提示错误，应该怎么排查？')">技术排查</button>
                <button @click="usePrompt('发票多久可以开具？')">发票咨询</button>
              </div>
            </div>
          </div>

          <form class="composer" @submit.prevent="sendMessage">
            <textarea
              v-model="draft"
              rows="3"
              placeholder="输入消息..."
              @keydown.meta.enter.prevent="sendMessage"
              @keydown.ctrl.enter.prevent="sendMessage"
            ></textarea>
            <div class="composer-bottom">
              <span>⌘ / Ctrl + Enter 发送</span>
              <button type="submit" :disabled="busy || historyLoading || !draft.trim()">{{ busy ? '处理中' : (historyLoading ? '加载中' : '发送') }}</button>
            </div>
          </form>
        </section>

        <aside class="chat-sidebar" ref="sidebarRef">
          <div class="chat-sidebar-scroll">
            <section class="side-card conversation-card">
              <div class="card-heading">
                <div>
                  <span class="kicker">Conversations</span>
                  <h2>历史会话</h2>
                </div>
                <button class="quiet-button compact-button" :disabled="busy" @click="newConversation">新建</button>
              </div>
              <p v-if="conversationsError" class="conversation-error" role="alert">
                {{ conversationsError }}
                <button class="inline-link" @click="loadConversations(true)">重试</button>
              </p>
              <div v-if="conversationsLoading && !conversations.length" class="conversation-empty">加载中...</div>
              <div v-else-if="!conversations.length" class="conversation-empty">还没有历史会话</div>
              <div v-else class="conversation-list">
                <button
                  v-for="item in conversations"
                  :key="item.conversation_id"
                  :class="['conversation-item', { active: item.conversation_id === settings.conversationId }]"
                  :disabled="busy"
                  @click="selectConversation(item.conversation_id)"
                >
                  <span class="conversation-title">{{ item.title || '新会话' }}</span>
                  <span class="conversation-meta">
                    {{ formatConversationTime(item.last_message_at) }}
                    <template v-if="item.message_count"> · {{ item.message_count }} 条</template>
                  </span>
                </button>
              </div>
              <button
                v-if="conversationCursor"
                class="quiet-button conversation-more"
                :disabled="conversationsLoading"
                @click="loadConversations(false)"
              >{{ conversationsLoading ? '加载中...' : '加载更多' }}</button>
            </section>

            <section class="side-card session-card">
              <div class="card-heading">
                <div>
                  <span class="kicker">Session</span>
                  <h2>会话信息</h2>
                </div>
                <span class="status-copy muted">{{ settings.conversationId ? '已启用' : '新会话' }}</span>
              </div>
              <div class="session-grid">
                <div>
                  <span>会话 ID</span>
                  <strong>{{ settings.conversationId || '自动生成' }}</strong>
                </div>
                <div>
                  <span>用户 ID</span>
                  <strong>{{ settings.userId || 'anonymous' }}</strong>
                </div>
              </div>
            </section>

            <section class="side-card connection-card">
              <div class="card-heading">
                <div>
                  <span class="kicker">Connection</span>
                  <h2>连接配置</h2>
                </div>
                <span class="status-copy" :class="healthOk ? 'success' : 'muted'">{{ healthLabel }}</span>
              </div>

              <div class="session-identity">
                <div>
                  <span>当前账号</span>
                  <strong>{{ authSession?.user?.displayName || '-' }}</strong>
                </div>
                <div>
                  <span>租户</span>
                  <strong>{{ authSession?.tenant?.displayName || '-' }}</strong>
                </div>
                <div>
                  <span>角色</span>
                  <strong>{{ authSession?.roles?.join(' · ') || '-' }}</strong>
                </div>
              </div>
              <label>
                <span>会话 ID</span>
                <input v-model="settings.conversationId" @change="persist" placeholder="自动生成" />
              </label>
              <div class="side-actions">
                <button @click="checkHealth">检查连接</button>
                <button class="quiet-button" @click="refreshConsole">刷新</button>
                <button class="quiet-button" @click="logout">退出登录</button>
              </div>
            </section>

            <section class="side-card trace-card">
              <div class="card-heading">
                <div>
                  <span class="kicker">Last trace</span>
                  <h2>最近一次请求</h2>
                </div>
                <span class="trace-status" :class="lastResponse ? 'has-data' : ''"></span>
              </div>

              <div v-if="lastResponse" class="trace-body">
                <div class="latency">
                  <span>响应耗时</span>
                  <strong>{{ lastResponse.latencyMs || '-' }}<small> ms</small></strong>
                </div>
                <dl class="detail-list">
                  <div><dt>主 Agent</dt><dd>{{ lastResponse.primaryAgent || lastResponse.agentType || '-' }}</dd></div>
                  <div><dt>意图</dt><dd>{{ lastResponse.intent || '-' }}</dd></div>
                  <div><dt>置信度</dt><dd>{{ formatPercent(lastResponse.routingConfidence) }}</dd></div>
                  <div><dt>知识库</dt><dd :class="lastResponse.knowledgeUsed ? 'success' : 'muted'">{{ lastResponse.knowledgeUsed ? '已使用' : '未使用' }}</dd></div>
                  <div v-if="lastResponse.citations?.length"><dt>引用</dt><dd>{{ lastResponse.citations.length }} 条</dd></div>
                  <div v-if="lastResponse.retrievalDegradedModes?.length"><dt>检索降级</dt><dd class="danger">{{ lastResponse.retrievalDegradedModes.join(' · ') }}</dd></div>
                  <div><dt>转人工</dt><dd :class="lastResponse.escalated ? 'danger' : 'muted'">{{ lastResponse.escalated ? '是' : '否' }}</dd></div>
                </dl>
                <p v-if="lastResponse.routingReason" class="routing-reason">{{ lastResponse.routingReason }}</p>
                <div v-if="lastTrace?.trace" class="trace-call-list">
                  <div class="trace-call-title">工具调用</div>
                  <div v-for="(call, index) in lastTrace.trace.toolCalls" :key="`${call.tool_use_id || index}`" class="trace-call-item">
                    <div class="trace-call-meta">
                      <strong>{{ call.tool_name || 'unknown_tool' }}</strong>
                      <span>{{ call.latency_ms || 0 }} ms</span>
                    </div>
                    <pre>{{ formatJson(call.input || {}) }}</pre>
                  </div>
                  <div v-if="!lastTrace.trace.toolCalls?.length" class="trace-empty-block">
                    <p>这次 trace 没有记录到工具输入。</p>
                    <p v-if="lastTrace.trace.toolsUsed?.length" class="trace-note">已调用：{{ lastTrace.trace.toolsUsed.join(' · ') }}</p>
                  </div>
                </div>
              </div>
              <p v-else class="side-empty">发送消息后，这里会显示 Agent 路由、意图和耗时。</p>
            </section>

            <section class="side-card monitor-card">
              <div class="card-heading">
                <div>
                  <span class="kicker">Runtime</span>
                  <h2>运行状态</h2>
                </div>
                <button class="link-button" @click="loadMonitor">刷新</button>
              </div>
              <div class="mini-stats">
                <div><strong>{{ totalRequests }}</strong><span>请求</span></div>
                <div><strong>{{ agentCount }}</strong><span>Agent</span></div>
                <div><strong>{{ activeAlerts.length }}</strong><span>告警</span></div>
              </div>
              <div v-if="activeAlerts.length" class="alert-note">{{ activeAlerts[0].detail || activeAlerts[0].title }}</div>
              <p v-else class="healthy-note">当前没有活跃告警。</p>
            </section>
          </div>
        </aside>
      </div>
    </section>

    <section v-else-if="activeView === 'tickets'" class="page page-tickets">
      <TicketPanel
        :settings="settings"
        :access-token="accessToken"
        :customer-id="ticketCustomerId"
        :roles="ticketRoles"
      />
    </section>

    <section v-else-if="activeView === 'knowledge'" class="page page-knowledge">
      <div class="page-heading">
        <div class="heading-copy">
          <span class="kicker">Knowledge operations</span>
          <h1>知识库</h1>
          <p>搜索、补充和维护客服 Agent 使用的知识片段。</p>
        </div>
        <div class="count-display"><strong>{{ knowledgeCount }}</strong><span>chunks</span></div>
      </div>

      <RagPanel
        v-if="settings.backend === 'java'"
        :settings="settings"
        :access-token="accessToken"
        :roles="ticketRoles"
        :customer-id="ticketCustomerId"
      />

      <div v-else class="knowledge-layout">
        <section class="workspace-card search-workspace">
          <div class="card-heading">
            <div><span class="kicker">Retrieval</span><h2>检索知识</h2></div>
            <code>POST /search</code>
          </div>
          <div class="search-line">
            <input v-model="searchQuery" placeholder="例如：退款多久到账" @keydown.enter="searchKnowledge" />
            <button @click="searchKnowledge" :disabled="busy || !searchQuery.trim()">搜索</button>
          </div>
          <div v-if="searchResults.length" class="result-list">
            <article v-for="(item, index) in searchResults" :key="item.id || item.title || index" class="result-item">
              <span class="result-number">{{ String(index + 1).padStart(2, '0') }}</span>
              <div>
                <div class="result-title"><strong>{{ item.title || '未命名文档' }}</strong><small>score {{ item.score ?? '-' }}</small></div>
                <p>{{ item.content }}</p>
              </div>
            </article>
          </div>
          <div v-else class="workspace-empty">输入客户问题开始搜索。</div>
        </section>

        <section class="workspace-card import-workspace">
          <div class="card-heading">
            <div><span class="kicker">Ingestion</span><h2>添加知识</h2></div>
            <code>ChromaDB</code>
          </div>
          <label><span>标题</span><input v-model="docTitle" placeholder="退款补充政策" /></label>
          <label><span>内容</span><textarea v-model="docContent" rows="7" placeholder="输入客服规范、产品说明或排障流程"></textarea></label>
          <div class="side-actions">
            <button @click="submitKnowledge" :disabled="busy || !docTitle.trim() || !docContent.trim()">添加文档</button>
            <label class="upload-button">上传文件<input type="file" accept=".txt,.md,.json" @change="handleUpload" /></label>
          </div>
        </section>
      </div>

      <section class="workspace-card skills-workspace">
        <div class="card-heading">
          <div><span class="kicker">Loaded skills</span><h2>已加载能力</h2></div>
          <button class="link-button" @click="reloadSkillSet">重新加载</button>
        </div>
        <div class="skill-table">
          <div v-for="skill in skillsData.skills" :key="skill.name" class="skill-item">
            <span class="skill-dot"></span><strong>{{ skill.name }}</strong><span>{{ skill.description || '业务规范能力' }}</span><small>{{ skill.content_chars || 0 }} chars</small>
          </div>
          <div v-if="!skillsData.skills.length" class="workspace-empty">暂无已加载 Skill。</div>
        </div>
      </section>
    </section>

    <section v-else class="page page-evaluation">
      <div class="page-heading">
        <div class="heading-copy">
          <span class="kicker">Evaluation lab</span>
          <h1>评测 Agent</h1>
          <p>提交异步评测任务，实时查看进度、失败原因和已持久化的历史结果。</p>
        </div>
        <div class="evaluation-actions">
          <button class="quiet-button" @click="runGoldenEvaluation" :disabled="evaluationBusy || !accessToken">
            {{ evaluationBusy ? '运行中...' : '运行 Golden RAG 评测' }}
          </button>
          <button @click="runEvaluation" :disabled="evaluationBusy || !accessToken">{{ evaluationBusy ? '运行中...' : '运行通用评测' }}</button>
        </div>
      </div>

      <section v-if="evalJob" class="workspace-card evaluation-job-status">
        <div class="card-heading"><div><span class="kicker">Evaluation job</span><h2>{{ evaluationStatusLabel }}</h2></div><strong>{{ evalJob.progress ?? 0 }}%</strong></div>
        <p>任务 ID：{{ evalJob.job_id }}</p>
        <p v-if="evalJob.status === 'queued' || evalJob.status === 'running'">评测在后台运行，离开或刷新页面后仍可通过任务记录恢复结果。</p>
      </section>
      <section v-if="evalError" class="workspace-card evaluation-error" role="alert">
        <div class="card-heading"><div><span class="kicker">Evaluation failed</span><h2>评测未完成</h2></div></div>
        <p>{{ evalError }}</p>
        <button @click="runEvaluation" :disabled="evaluationBusy || !accessToken">重新运行</button>
      </section>

      <div v-if="goldenReport" class="evaluation-content golden-evaluation">
        <section class="workspace-card">
          <div class="card-heading">
            <div>
              <span class="kicker">Versioned golden dataset</span>
              <h2>{{ goldenReport.datasetVersion }}</h2>
            </div>
            <button class="quiet-button" @click="downloadGoldenEvaluationReport">下载 Markdown</button>
          </div>
          <div class="evaluation-metadata">
            <div><span>Dataset SHA-256</span><strong>{{ goldenReport.datasetSha256 }}</strong></div>
            <div><span>Embedding model</span><strong>{{ goldenReport.embeddingModel }}</strong></div>
            <div><span>Code SHA</span><strong>{{ goldenReport.codeSha }}</strong></div>
            <div><span>External LLM tokens</span><strong>{{ goldenReport.provenance.externalLlmTokens }}</strong></div>
            <div><span>Provenance</span><strong>{{ goldenReport.provenance.kind }}</strong></div>
            <div><span>Human reviewed</span><strong>{{ goldenReport.provenance.humanReviewed }}</strong></div>
          </div>
          <p class="scope-note">
            合成数据，仅用于方法有效性和回归验证，不代表真实用户分布或生产质量。
          </p>
          <div
            v-if="goldenReport.gate.available"
            class="release-gate"
            :class="goldenReport.gate.passed ? 'release-gate-passed' : 'release-gate-failed'"
          >
            <div class="release-gate-heading">
              <div>
                <span class="kicker">Release gate</span>
                <strong>{{ goldenReport.gate.passed ? 'PASSED' : 'FAILED' }}</strong>
              </div>
              <p>
                Blocking failures {{ goldenReport.gate.blockingFailures }}
                · Advisory warnings {{ goldenReport.gate.advisoryWarnings }}
              </p>
            </div>
            <div v-if="goldenReport.failedGateChecks.length" class="release-gate-checks">
              <p v-for="check in goldenReport.failedGateChecks" :key="check.id">
                <strong>{{ check.id }}</strong>
                <span>{{ check.split }} · expected {{ check.expectation }} · observed {{ check.observed }}</span>
              </p>
            </div>
            <div v-if="goldenReport.advisoryGateChecks.length" class="release-gate-advisory">
              <p v-for="check in goldenReport.advisoryGateChecks" :key="check.id">
                Advisory: {{ check.id }} expected {{ check.expectation }} · observed {{ check.observed }}
              </p>
            </div>
          </div>
          <p v-else class="scope-note">该历史报告未包含 release gate 信息。</p>
        </section>
        <div class="evaluation-layout">
          <section class="workspace-card">
            <div class="card-heading"><div><span class="kicker">Retrieval</span><h2>检索指标</h2></div></div>
            <div class="evaluation-table-wrap">
              <table class="evaluation-table">
                <thead><tr><th>Split</th><th>Recall@5</th><th>MRR@5</th><th>Citation</th><th>ACL violation</th><th>P95 ms</th></tr></thead>
                <tbody>
                  <tr v-for="row in goldenReport.retrievalMetrics" :key="row.split">
                    <td>{{ row.split }}</td>
                    <td>{{ formatPercent(row.recall_at5) }}</td>
                    <td>{{ Number(row.mrr_at5 || 0).toFixed(3) }}</td>
                    <td>{{ formatPercent(row.citation_hit_rate) }}</td>
                    <td>{{ row.acl_violations }}</td>
                    <td>{{ row.p95_latency_ms }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>
          <section class="workspace-card">
            <div class="card-heading"><div><span class="kicker">Handoff policy</span><h2>转人工指标</h2></div></div>
            <div class="evaluation-table-wrap">
              <table class="evaluation-table">
                <thead><tr><th>Split</th><th>Accuracy</th><th>Precision</th><th>Recall</th><th>False escalation</th><th>Missed</th></tr></thead>
                <tbody>
                  <tr v-for="row in goldenReport.handoffMetrics" :key="row.split">
                    <td>{{ row.split }}</td>
                    <td>{{ formatPercent(row.accuracy) }}</td>
                    <td>{{ formatPercent(row.precision) }}</td>
                    <td>{{ formatPercent(row.recall) }}</td>
                    <td>{{ formatPercent(row.false_escalation_rate) }}</td>
                    <td>{{ formatPercent(row.missed_handoff_rate) }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>
        </div>
        <section class="workspace-card">
          <div class="card-heading">
            <div><span class="kicker">Failures and boundaries</span><h2>失败案例与限制</h2></div>
          </div>
          <p>检索失败 {{ goldenReport.failedRetrievalCases.length }} 条；转人工失败 {{ goldenReport.failedHandoffCases.length }} 条。</p>
          <div v-if="goldenReport.failedRetrievalCases.length" class="failures-list">
            <p v-for="item in goldenReport.failedRetrievalCases" :key="item.case_id">
              {{ item.case_id }} · expected rank {{ item.expected_rank }} · top {{ item.top_chunk_id || 'none' }}
            </p>
          </div>
          <div class="limitations">
            <p v-for="(item, index) in goldenReport.limitations" :key="index">{{ item }}</p>
          </div>
        </section>
      </div>
      <div v-else-if="evalData" class="evaluation-content">
        <div class="evaluation-summary">
          <div class="score-hero"><span>Pass rate</span><strong>{{ formatPercent(evalData.pass_rate) }}</strong><small>{{ evalData.passed }} / {{ evalData.total }} cases passed</small></div>
          <div><span>通过</span><strong>{{ evalData.passed }}</strong></div>
          <div><span>总数</span><strong>{{ evalData.total }}</strong></div>
          <div><span>回归</span><strong :class="evalData.regressions?.length ? 'danger' : 'success'">{{ evalData.regressions?.length || 0 }}</strong></div>
        </div>
        <div class="evaluation-layout">
          <section class="workspace-card">
            <div class="card-heading"><div><span class="kicker">Scores</span><h2>平均评分</h2></div></div>
            <div class="score-list">
              <div v-for="(value, key) in evalData.avg_scores" :key="key"><span>{{ key }}</span><i><b :style="{ width: `${Math.min(Number(value) * 10, 100)}%` }"></b></i><strong>{{ Number(value).toFixed(2) }}</strong></div>
            </div>
          </section>
          <section class="workspace-card">
            <div class="card-heading"><div><span class="kicker">Recommendations</span><h2>优化建议</h2></div></div>
            <div v-if="evalData.recommendations?.length" class="recommendations"><p v-for="(item, index) in evalData.recommendations" :key="index">{{ item }}</p></div>
            <div v-else class="workspace-empty">本次评测没有返回额外建议。</div>
          </section>
        </div>
      </div>
      <div v-else-if="!evalJob || evalJob.status === 'succeeded'" class="evaluation-empty"><div class="empty-symbol">◎</div><h2>还没有评测结果</h2><p>点击右上角运行一次评测。</p></div>
    </section>
  </main>
</template>

<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import {
  addKnowledge,
  backendMeta,
  createInitialSettings,
  deleteConversation,
  reloadSkills,
  requestChat,
  requestConversationMessages,
  requestConversations,
  requestGoldenRagMarkdown,
  requestHealth,
  requestKnowledgeStats,
  requestMe,
  requestMonitor,
  requestSearch,
  requestToolTrace,
  requestSkills,
  requestEvaluationJob,
  requestEvaluationJobs,
  saveSettings,
  startEvaluation,
  startGoldenRagEvaluation,
  uploadKnowledge
} from './lib/backends'
import {
  DEFAULT_GOLDEN_DATASET,
  normalizeGoldenRagReport
} from './lib/goldenEvaluation.js'
import {
  clearSession,
  configureAuth,
  getAccessToken,
  getRefreshToken,
  logoutSession,
  saveAccessToken
} from './lib/auth.js'
import { createEvaluationSession } from './lib/evaluationSession.js'
import { resolveSessionCustomerId, resolveSessionRoles } from './lib/tickets.js'
import LoginPanel from './components/LoginPanel.vue'
import TicketPanel from './components/TicketPanel.vue'
import RagPanel from './components/RagPanel.vue'

const settings = reactive(createInitialSettings())
const accessToken = ref(getAccessToken())
const authSession = ref(null)
const authState = ref('loading')
const authError = ref('')
const activeView = ref('chat')
const messages = ref([])
const conversations = ref([])
const conversationCursor = ref('')
const conversationsLoading = ref(false)
const conversationsError = ref('')
const historyCursor = ref('')
const historyLoading = ref(false)
const historyError = ref('')
const draft = ref('')
const busy = ref(false)
const healthOk = ref(false)
const healthLabel = ref('未检查')
const statusText = ref('')
const knowledgeCount = ref('-')
const searchQuery = ref('退款多久能到账')
const searchResults = ref([])
const docTitle = ref('退款补充政策')
const docContent = ref('大促期间退款审核时间可能延长到 3-5 个工作日。')
const messageList = ref(null)
const sidebarRef = ref(null)
const monitorData = ref({ agent_stats: {}, tool_stats: {}, active_alerts: [], suggestions: [] })
const skillsData = ref({ count: 0, skills: [], errors: [] })
const lastResponse = ref(null)
const lastTrace = ref(null)
const toast = ref('')
let toastTimer
let messageSequence = 0
let historySequence = 0
let conversationsSequence = 0
let sidebarObserver

const evaluation = createEvaluationSession({
  readLatest: async () => (await requestEvaluationJobs(settings.backend, settings, 1)).items?.[0],
  readJob: (jobId) => requestEvaluationJob(settings.backend, settings, jobId),
  readMarkdown: (jobId) => requestGoldenRagMarkdown(settings.backend, settings, jobId),
  notify: showToast,
})
const { data: evalData, job: evalJob, error: evalError, submitting: evaluationBusy } = evaluation

const currentBackend = computed(() => backendMeta(settings.backend, settings))
const ticketCustomerId = computed(() =>
  authSession.value?.customerIds?.[0]
  || resolveSessionCustomerId(
    accessToken.value,
    import.meta.env.VITE_ECHOMIND_CUSTOMER_ID || 'customer-001'
  ))
const ticketRoles = computed(() =>
  authSession.value?.roles?.length
    ? authSession.value.roles
    : resolveSessionRoles(
      accessToken.value,
      String(import.meta.env.VITE_ECHOMIND_ROLES || '')
        .split(',')
        .map((role) => role.trim())
        .filter(Boolean)
    ))
const docsUrl = computed(() => `${currentBackend.value.baseUrl}/docs`)
const userInitial = computed(() => {
  const name = authSession.value?.user?.displayName || settings.userId || 'U'
  return name.slice(0, 1).toUpperCase()
})
const activeAlerts = computed(() => monitorData.value.active_alerts || [])
const agentCount = computed(() => Object.keys(monitorData.value.agent_stats || {}).length)
const totalRequests = computed(() => Object.values(monitorData.value.agent_stats || {}).reduce((sum, item) => sum + Number(item.total || 0), 0))
const evaluationStatusLabel = computed(() => ({
  queued: '评测排队中',
  running: '评测运行中',
  succeeded: '评测已完成',
  failed: '评测失败'
}[evalJob.value?.status] || '评测任务'))
const goldenReport = computed(() => normalizeGoldenRagReport(evalData.value))

watch(() => settings.conversationId, persist)
watch(accessToken, (token) => evaluation.refresh(Boolean(token)), { immediate: true, flush: 'sync' })
onMounted(async () => {
  await restoreSession()
  await nextTick()
  updateSidebarHeight()
  if (typeof ResizeObserver !== 'undefined') {
    sidebarObserver = new ResizeObserver(updateSidebarHeight)
    if (sidebarRef.value) sidebarObserver.observe(sidebarRef.value)
  }
  window.addEventListener('resize', updateSidebarHeight)
})

onBeforeUnmount(() => {
  sidebarObserver?.disconnect?.()
  evaluation.dispose()
  window.removeEventListener('resize', updateSidebarHeight)
})

function persist() { saveSettings(settings) }

async function restoreSession() {
  configureAuth({
    baseUrl: backendMeta(settings.backend, settings).baseUrl,
    onExpired: handleSessionExpired,
    onRefreshed: () => { accessToken.value = getAccessToken() }
  })
  if (!getAccessToken() && !getRefreshToken()) {
    authState.value = 'anonymous'
    return
  }
  try {
    const profile = await requestMe(settings.backend, settings)
    applyProfile(profile)
    authState.value = 'authenticated'
    await refreshConsole()
    await hydrateConversationState()
  } catch {
    clearSession()
    authSession.value = null
    accessToken.value = ''
    authState.value = 'anonymous'
  }
}

function applyProfile(profile) {
  authSession.value = normalizeSession(profile)
  settings.userId = authSession.value.user.id || settings.userId
  accessToken.value = getAccessToken()
  persist()
}

async function handleAuthenticated(session) {
  saveAccessToken(session.access_token || session.accessToken || getAccessToken())
  authError.value = ''
  clearChatState()
  applyProfile(session)
  authState.value = 'authenticated'
  await nextTick()
  updateSidebarHeight()
  await refreshConsole()
  await loadConversations(true)
}

async function handleExternalToken(token) {
  saveAccessToken(token)
  accessToken.value = getAccessToken()
  authError.value = ''
  try {
    const profile = await requestMe(settings.backend, settings)
    clearChatState()
    applyProfile(profile)
    authState.value = 'authenticated'
    await nextTick()
    updateSidebarHeight()
    await refreshConsole()
    await loadConversations(true)
  } catch {
    clearSession()
    authSession.value = null
    accessToken.value = ''
    authState.value = 'anonymous'
    authError.value = '外部 JWT 无效或已过期。'
  }
}

async function logout() {
  await logoutSession()
  settings.conversationId = ''
  persist()
  activeView.value = 'chat'
  handleSessionExpired()
  authError.value = ''
}

function handleSessionExpired() {
  clearSession()
  authSession.value = null
  accessToken.value = ''
  clearConversationState()
  authState.value = 'anonymous'
  authError.value = '会话已过期，请重新登录。'
}

function clearChatState() {
  settings.conversationId = ''
  messages.value = []
  lastResponse.value = null
  lastTrace.value = null
  historyCursor.value = ''
  historyError.value = ''
  persist()
}

function clearConversationState() {
  clearChatState()
  conversations.value = []
  conversationCursor.value = ''
  conversationsError.value = ''
}

function normalizeSession(profile) {
  const user = profile?.user || {}
  const tenant = profile?.tenant || {}
  return {
    user: {
      id: user.id || '',
      email: user.email || '',
      displayName: user.display_name || user.displayName || user.email || ''
    },
    tenant: {
      id: tenant.id || '',
      displayName: tenant.display_name || tenant.displayName || tenant.id || ''
    },
    roles: Array.isArray(profile?.roles) ? profile.roles : [],
    customerIds: profile?.customer_ids || profile?.customerIds || []
  }
}

function updateSidebarHeight() {
  const sidebar = sidebarRef.value
  if (!sidebar) return
  const rect = sidebar.getBoundingClientRect()
  const height = Math.max(320, Math.floor(rect.height))
  sidebar.style.setProperty('--sidebar-height', `${height}px`)
}

async function refreshConsole() {
  await Promise.allSettled([checkHealth(), loadStats(), loadMonitor(), loadSkills()])
}

async function checkHealth() {
  try {
    const data = await requestHealth(settings.backend, settings)
    healthOk.value = data.status === 'ok'
    healthLabel.value = data.status || 'ok'
    statusText.value = JSON.stringify(data, null, 2)
  } catch (error) {
    healthOk.value = false
    healthLabel.value = '不可用'
    statusText.value = error.message
  }
}

async function loadStats() {
  try {
    const data = await requestKnowledgeStats(settings.backend, settings)
    knowledgeCount.value = data.total_chunks ?? data.totalChunks ?? '-'
  } catch {
    knowledgeCount.value = '-'
  }
}

async function loadMonitor() {
  try {
    monitorData.value = await requestMonitor(settings.backend, settings)
  } catch {
    monitorData.value = { agent_stats: {}, tool_stats: {}, active_alerts: [], suggestions: [] }
  }
}

async function loadSkills() {
  try {
    skillsData.value = await requestSkills(settings.backend, settings)
  } catch {
    skillsData.value = { count: 0, skills: [], errors: [] }
  }
}

async function reloadSkillSet() {
  busy.value = true
  try {
    skillsData.value = await reloadSkills(settings.backend, settings)
    showToast('Skills 已重新加载')
  } catch (error) {
    statusText.value = error.message
    showToast('Skills 加载失败')
  } finally { busy.value = false }
}

async function sendMessage() {
  const content = draft.value.trim()
  if (!content || busy.value || historyLoading.value) return
  messages.value.push({ id: createMessageId(), role: 'user', content })
  draft.value = ''
  busy.value = true
  try {
    const response = await requestChat(settings.backend, settings, content, ticketCustomerId.value)
    if (response.conversationId && response.conversationId !== settings.conversationId) {
      if (!settings.conversationId) historyCursor.value = ''
      settings.conversationId = response.conversationId
      persist()
    }
    lastResponse.value = response
    lastTrace.value = await loadToolTrace(response.requestId)
    const meta = [response.intent, response.primaryAgent || response.agentType, response.knowledgeUsed ? 'RAG' : '', response.retrievalDegradedModes?.length ? '检索降级' : '', response.escalated ? '转人工' : ''].filter(Boolean).join(' · ')
    messages.value.push({
      id: createMessageId(),
      role: 'assistant',
      content: response.response,
      meta,
      citations: response.citations || [],
      degradedModes: response.retrievalDegradedModes || [],
      trace: lastTrace.value?.trace || null
    })
    await loadMonitor()
    await loadConversations(true)
  } catch (error) {
    if (error?.status === 404 && error?.code === 'CONVERSATION_NOT_FOUND') {
      settings.conversationId = ''
      historyCursor.value = ''
      persist()
      messages.value.push({
        id: createMessageId(),
        role: 'assistant',
        content: '当前会话已失效，已为你新建会话，请重新发送。',
        meta: '会话不存在'
      })
      await loadConversations(true)
    } else {
      messages.value.push({ id: createMessageId(), role: 'assistant', content: error.message, meta: '请求失败' })
    }
  } finally {
    busy.value = false
    await nextTick()
    messageList.value?.scrollTo({ top: messageList.value.scrollHeight, behavior: 'smooth' })
  }
}

function usePrompt(prompt) { draft.value = prompt }

function clearConversation() {
  messages.value = []
  lastResponse.value = null
  lastTrace.value = null
  settings.conversationId = ''
  persist()
}

async function searchKnowledge() {
  busy.value = true
  try {
    const data = await requestSearch(settings.backend, settings, searchQuery.value, 5)
    searchResults.value = data.results || []
    showToast(`检索完成，返回 ${searchResults.value.length} 条结果`)
  } catch (error) {
    statusText.value = error.message
    showToast('检索失败，请检查连接')
  } finally { busy.value = false }
}

async function submitKnowledge() {
  busy.value = true
  try {
    const data = await addKnowledge(settings.backend, settings, [{ title: docTitle.value.trim(), content: docContent.value.trim() }])
    statusText.value = JSON.stringify(data, null, 2)
    await loadStats()
    showToast('文档已添加')
  } catch (error) {
    statusText.value = error.message
    showToast('文档导入失败')
  } finally { busy.value = false }
}

async function handleUpload(event) {
  const file = event.target.files?.[0]
  event.target.value = ''
  if (!file) return
  busy.value = true
  try {
    const data = await uploadKnowledge(settings.backend, settings, file)
    statusText.value = JSON.stringify(data, null, 2)
    await loadStats()
    showToast(`${file.name} 导入成功`)
  } catch (error) {
    statusText.value = error.message
    showToast('文件导入失败')
  } finally { busy.value = false }
}

function runEvaluation() {
  return evaluation.submit(
    () => startEvaluation(settings.backend, settings),
    '评测任务已提交',
    '评测任务提交失败'
  )
}

function runGoldenEvaluation() {
  return evaluation.submit(
    () => startGoldenRagEvaluation(settings.backend, settings, DEFAULT_GOLDEN_DATASET),
    'Golden RAG 评测任务已提交',
    'Golden RAG 评测提交失败'
  )
}

async function downloadGoldenEvaluationReport() {
  const markdown = await evaluation.download()
  if (markdown == null) return
  const url = URL.createObjectURL(
    new Blob([markdown], { type: 'text/markdown;charset=utf-8' })
  )
  const link = document.createElement('a')
  link.href = url
  link.download = `${goldenReport.value?.datasetVersion || 'golden-evaluation'}.md`
  link.click()
  URL.revokeObjectURL(url)
}

async function loadToolTrace(requestId) {
  try {
    return await requestToolTrace(settings.backend, settings, requestId)
  } catch {
    return null
  }
}

function formatPercent(value) {
  const number = Number(value || 0)
  return `${(number <= 1 ? number * 100 : number).toFixed(1)}%`
}

function formatJson(value) {
  try {
    return JSON.stringify(value ?? {}, null, 2)
  } catch {
    return String(value ?? '')
  }
}

function createMessageId() {
  messageSequence += 1
  return `message-${Date.now()}-${messageSequence}`
}

function showToast(message) {
  toast.value = message
  clearTimeout(toastTimer)
  toastTimer = setTimeout(() => { toast.value = '' }, 2600)
}

async function hydrateConversationState() {
  await loadConversations(true)
  if (!settings.conversationId) return
  try {
    await loadConversationHistory(settings.conversationId, true)
  } catch (error) {
    if (error?.status === 404) {
      clearChatState()
      await loadConversations(true)
      showToast('原会话不存在，已新建会话')
    } else {
      showToast('会话历史加载失败')
    }
  }
}

async function loadConversations(reset = false) {
  if (conversationsLoading.value) return
  const requestId = ++conversationsSequence
  conversationsLoading.value = true
  conversationsError.value = ''
  try {
    const data = await requestConversations(settings.backend, settings, {
      limit: 20,
      cursor: reset ? '' : conversationCursor.value
    })
    if (requestId !== conversationsSequence) return
    const items = Array.isArray(data?.items) ? data.items : []
    conversations.value = reset ? items : [...conversations.value, ...items]
    conversationCursor.value = data?.next_cursor || ''
  } catch {
    if (requestId !== conversationsSequence) return
    conversationsError.value = '会话列表加载失败'
  } finally {
    if (requestId === conversationsSequence) conversationsLoading.value = false
  }
}

async function loadConversationHistory(conversationId, reset = true) {
  if (!conversationId) return
  const requestId = ++historySequence
  historyLoading.value = true
  historyError.value = ''
  try {
    const data = await requestConversationMessages(
      settings.backend,
      settings,
      conversationId,
      { limit: 50, cursor: reset ? '' : historyCursor.value }
    )
    if (requestId !== historySequence) return
    const items = (data?.items || []).map(mapHistoryMessage)
    messages.value = reset ? items : [...items, ...messages.value]
    historyCursor.value = data?.next_cursor || ''
    if (reset) {
      await nextTick()
      messageList.value?.scrollTo({ top: messageList.value.scrollHeight, behavior: 'auto' })
    }
  } catch (error) {
    if (requestId !== historySequence) return
    historyError.value = '会话历史加载失败'
    throw error
  } finally {
    if (requestId === historySequence) historyLoading.value = false
  }
}

async function selectConversation(conversationId) {
  if (!conversationId) return
  if (busy.value) {
    showToast('请等待当前回复完成')
    return
  }
  if (conversationId === settings.conversationId && messages.value.length > 0) return
  settings.conversationId = conversationId
  persist()
  activeView.value = 'chat'
  messages.value = []
  lastResponse.value = null
  lastTrace.value = null
  historyCursor.value = ''
  historyError.value = ''
  try {
    await loadConversationHistory(conversationId, true)
  } catch (error) {
    if (error?.status === 404) {
      clearChatState()
      await loadConversations(true)
      showToast('会话不存在或无权访问')
    }
  }
}

function newConversation() {
  if (busy.value) {
    showToast('请等待当前回复完成')
    return
  }
  clearChatState()
  activeView.value = 'chat'
  draft.value = ''
}

async function retryHistory() {
  if (busy.value) return
  if (!settings.conversationId) return
  try {
    await loadConversationHistory(settings.conversationId, true)
  } catch {
    // The history error state is already visible to the user.
  }
}

async function loadOlderMessages() {
  if (!settings.conversationId || !historyCursor.value || historyLoading.value || busy.value) return
  const previousHeight = messageList.value?.scrollHeight || 0
  try {
    await loadConversationHistory(settings.conversationId, false)
  } catch {
    return
  }
  await nextTick()
  if (messageList.value) {
    messageList.value.scrollTop = messageList.value.scrollHeight - previousHeight
  }
}

function mapHistoryMessage(item) {
  const role = String(item.role || '').toUpperCase() === 'USER' ? 'user' : 'assistant'
  const citations = Array.isArray(item.citations) ? item.citations : []
  const meta = []
  if (role === 'assistant') {
    if (item.intent) meta.push(item.intent)
    if (item.agent_type) meta.push(item.agent_type)
  }
  if (item.status === 'FAILED') meta.push('处理失败')
  else if (item.status === 'PENDING') meta.push('处理中')
  return {
    id: item.message_id || createMessageId(),
    role,
    content: item.content || '',
    meta: meta.filter(Boolean).join(' · '),
    citations,
    degradedModes: [],
    trace: null
  }
}

function formatConversationTime(value) {
  if (!value) return ''
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return ''
  const now = new Date()
  if (date.toDateString() === now.toDateString()) {
    return date.toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })
  }
  return date.toLocaleDateString('zh-CN', { month: '2-digit', day: '2-digit' })
}


</script>
