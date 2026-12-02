package com.echomind.api;

import com.echomind.agent.AgentOrchestrator;
import com.echomind.agent.AgentRequest;
import com.echomind.agent.AgentType;
import com.echomind.agent.AnswerVerifier;
import com.echomind.agent.HandoffPolicy;
import com.echomind.agent.OrchestratorResult;
import com.echomind.api.dto.ChatRequest;
import com.echomind.api.dto.ChatResponse;
import com.echomind.evaluation.EndToEndEvaluator;
import com.echomind.evaluation.EvaluationJobService;
import com.echomind.intent.IntentCategory;
import com.echomind.intent.IntentRecognizer;
import com.echomind.intent.IntentResult;
import com.echomind.intent.UrgencyLevel;
import com.echomind.knowledge.KnowledgeBaseService;
import com.echomind.memory.MemoryContext;
import com.echomind.memory.MemoryManager;
import com.echomind.memory.MessageRole;
import com.echomind.monitor.PerformanceMonitor;
import com.echomind.saas.api.error.ResourceNotFoundException;
import com.echomind.saas.chat.ChatPolicy;
import com.echomind.saas.chat.ChatPolicyProperties;
import com.echomind.saas.commerce.application.CommerceAccessPolicy;
import com.echomind.saas.commerce.application.CommerceQuery;
import com.echomind.saas.commerce.domain.CommercialSnapshot;
import com.echomind.saas.commerce.domain.CommerceOrder;
import com.echomind.saas.commerce.domain.CustomerAccount;
import com.echomind.saas.commerce.domain.CustomerId;
import com.echomind.saas.commerce.domain.Money;
import com.echomind.saas.commerce.domain.PlanSummary;
import com.echomind.saas.commerce.domain.SubscriptionSummary;
import com.echomind.saas.identity.domain.ActorRole;
import com.echomind.saas.identity.domain.ActorScope;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.UserId;
import com.echomind.saas.rag.application.HeuristicReranker;
import com.echomind.saas.rag.application.KnowledgeRetrieval;
import com.echomind.saas.rag.domain.KnowledgeChunk;
import com.echomind.saas.rag.domain.KnowledgeCitation;
import com.echomind.saas.rag.domain.KnowledgeRetrievalResult;
import com.echomind.saas.rag.domain.KnowledgeVisibility;
import com.echomind.saas.rag.domain.RetrievalHit;
import com.echomind.saas.support.application.ChatSupportActions;
import com.echomind.saas.ticket.application.CreateTicketCommand;
import com.echomind.saas.ticket.application.TicketCommands;
import com.echomind.saas.ticket.application.TicketCreationResult;
import com.echomind.saas.ticket.domain.Ticket;
import com.echomind.saas.ticket.domain.TicketId;
import com.echomind.saas.ticket.domain.TicketPriority;
import com.echomind.saas.ticket.domain.TicketStatus;
import com.echomind.skill.SkillManager;
import com.echomind.tool.KnowledgeToolManager;
import com.echomind.trace.ToolCallTrace;
import com.echomind.trace.RequestTraceStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EchoMindControllerChatRagTest {

    private static final String EXPLICIT_KNOWLEDGE_QUESTION =
            "根据知识库，北辰企业版续费后，席位多久生效？请引用来源。";
    private static final String UNVERIFIED_ANSWER = "续费后五分钟内生效。";

    private final AgentOrchestrator orchestrator = mock(AgentOrchestrator.class);
    private final IntentRecognizer intentRecognizer = mock(IntentRecognizer.class);
    private final MemoryManager memoryManager = mock(MemoryManager.class);
    private final KnowledgeToolManager legacyKnowledge = mock(KnowledgeToolManager.class);
    private final KnowledgeRetrieval knowledgeRetrieval = mock(KnowledgeRetrieval.class);
    private final KnowledgeBaseService knowledgeBaseService = mock(KnowledgeBaseService.class);
    private final AnswerVerifier answerVerifier = mock(AnswerVerifier.class);
    private final CommerceQuery commerce = mock(CommerceQuery.class);
    private final TicketCommands tickets = mock(TicketCommands.class);
    private final RequestTraceStore traceStore = new RequestTraceStore();
    private final EchoMindController controller = new EchoMindController(
            orchestrator,
            intentRecognizer,
            memoryManager,
            legacyKnowledge,
            knowledgeRetrieval,
            knowledgeBaseService,
            answerVerifier,
            mock(PerformanceMonitor.class),
            mock(EndToEndEvaluator.class),
            mock(EvaluationJobService.class),
            mock(SkillManager.class),
            new ObjectMapper(),
            mock(PrometheusMeterRegistry.class),
            new ChatSupportActions(commerce, new CommerceAccessPolicy(), tickets, new HandoffPolicy()),
            traceStore,
            mock(com.echomind.saas.conversation.application.ConversationService.class));

    @Test
    void currentSubscriptionReadsActualAuthorizedRecordWithoutInvokingModel() {
        String question = "请查询 customer-001 当前订阅的套餐、状态和续费日期";
        stubUnrecognizedChat();
        ActorScope actor = actorWithCustomers(Set.of("customer-001", "customer-002"));
        var customer = new CustomerId("customer-001");
        Instant start = Instant.parse("2026-11-18T12:00:00Z");
        Instant end = Instant.parse("2026-12-18T12:00:00Z");
        when(commerce.load(customer, actor)).thenReturn(new CommercialSnapshot(
                new CustomerAccount(customer, "Fixture account", "ACTIVE", null),
                List.of(), Optional.of(new PlanSummary(
                        "plan-fact", "P24", "测试团队版", new Money(9900, "USD"), "MONTHLY")),
                List.of(), Optional.of(new SubscriptionSummary(
                        "sub-fixture", "plan-fact", "TRIALING", start, start, end)),
                List.of(), List.of()));

        ChatResponse response = controller.chat(new ChatRequest(question, "chat-subscription", "customer-002"), actor);

        assertThat(response.response()).contains("测试团队版", "TRIALING", "当前周期", end.toString())
                .contains("扣款");
        assertThat(response.grounded()).isTrue();
        assertThat(traceStore.find(response.requestId(), actor)).hasValueSatisfying(trace ->
                assertThat(trace.toolsUsed()).containsExactly("commerce_subscription_lookup"));
        verify(commerce).load(customer, actor);
        verifyNoInteractions(intentRecognizer, orchestrator, answerVerifier, tickets);
    }

    @Test
    void combinedCommerceQuestionReadsOrderAndSubscriptionFromTheSameScopedCustomerWithoutInferringActivation() {
        stubUnrecognizedChat();
        ActorScope actor = actorWithCustomers(Set.of("customer-001", "customer-002"));
        var customer = new CustomerId("customer-001");
        Instant time = Instant.parse("2026-12-01T00:00:00Z");
        when(commerce.load(customer, actor)).thenReturn(new CommercialSnapshot(
                new CustomerAccount(customer, "Fixture Account", "ACTIVE", null),
                List.of(new CommerceOrder("fixture-order-001", "fixture-product", 2, new Money(8500, "USD"),
                        "PAID", time.minusSeconds(60), time, "sub-fixture")),
                Optional.of(new PlanSummary("plan-fixture", "TEAM", "Fixture Team", new Money(8500, "USD"), "MONTH")),
                List.of(), Optional.of(new SubscriptionSummary(
                        "sub-fixture", "plan-fixture", "ACTIVE", time.minusSeconds(3600), time.minusSeconds(60), time)),
                List.of(), List.of()));

        ChatResponse response = controller.chat(new ChatRequest(
                "请查询 customer-001 的订单号和状态、当前订阅的套餐和状态，并说明付款能否证明席位已生效。",
                "linked-qa-chat", "customer-002"), actor);

        assertThat(response.response()).contains("fixture-order-001", "PAID", "Fixture Team", "ACTIVE")
                .contains("不能证明席位已生效");
        assertThat(response.conversationId()).isEqualTo("linked-qa-chat");
        assertThat(response.citations()).isEmpty();
        assertThat(traceStore.find(response.requestId(), actor)).hasValueSatisfying(trace ->
                assertThat(trace.toolsUsed()).containsExactly("commerce_order_lookup", "commerce_subscription_lookup"));
        verify(commerce).load(customer, actor);
        verifyNoInteractions(orchestrator, answerVerifier, tickets);
    }

    @Test
    void combinedCommerceStillRejectsForeignAccountAndDoesNotExecuteSubscriptionChanges() {
        stubUnrecognizedChat();
        assertThatThrownBy(() -> controller.chat(new ChatRequest(
                "请查 customer-other 的订单状态和当前订阅的套餐，付款是否能证明席位生效？",
                "foreign-combined-commerce", "customer-a"), actor())).isInstanceOf(ResourceNotFoundException.class);
        ChatResponse response = controller.chat(new ChatRequest(
                "请查 customer-a 的订单状态和当前订阅的套餐，并取消订阅。", "no-write-combined-commerce"), actor());
        assertThat(response.response()).doesNotContain("订单记录：");
        verifyNoInteractions(commerce, tickets);
    }

    @Test
    void subscriptionLookupRefusesUnauthorizedNamedCustomerAndNeverGuessesAmongMultipleAccounts() {
        stubUnrecognizedChat();
        ActorScope actor = actorWithCustomers(Set.of("customer-001", "customer-002"));
        assertThatThrownBy(() -> controller.chat(
                new ChatRequest("请查询 customer-other 当前订阅状态", null, "customer-001"), actor))
                .isInstanceOf(ResourceNotFoundException.class);
        ChatResponse ambiguous = controller.chat(new ChatRequest("查询当前订阅状态", null), actor);
        assertThat(ambiguous.routingReason()).isEqualTo("CUSTOMER_SELECTION_REQUIRED");
        verifyNoInteractions(commerce, tickets);
    }

    @Test
    void subscriptionAndTechnicalQuestionRunsOrchestratorAndReturnsActualAuthorizedSubscription() {
        stubChatBase();
        String question = "登录报错 502，同时请查 customer-001 当前订阅的套餐和状态";
        ActorScope actor = actorWithCustomers(Set.of("customer-001", "customer-002"));
        var customer = new CustomerId("customer-001");
        Instant periodEnd = Instant.parse("2026-12-18T12:00:00Z");
        when(commerce.load(customer, actor)).thenReturn(new CommercialSnapshot(
                new CustomerAccount(customer, "Fixture account", "ACTIVE", null),
                List.of(), Optional.of(new PlanSummary(
                        "plan-fact", "P24", "测试团队版", new Money(9900, "USD"), "MONTHLY")),
                List.of(), Optional.of(new SubscriptionSummary(
                        "sub-fixture", "plan-fact", "TRIALING", periodEnd.minusSeconds(3600),
                        periodEnd.minusSeconds(3600), periodEnd)),
                List.of(), List.of()));
        when(knowledgeRetrieval.search(question, 4, actor)).thenReturn(retrievalResult());
        when(orchestrator.run(any(), anyList(), eq(actor))).thenAnswer(invocation ->
                new OrchestratorResult("mixed-rag-request", "两个 Agent 的回复", AgentType.TECHNICAL,
                        IntentCategory.TECHNICAL, false, 1, List.of(AgentType.TECHNICAL, AgentType.BILLING),
                        AgentType.TECHNICAL, List.of(AgentType.BILLING), List.of(),
                        invocation.getArgument(1), "mixed", 0.8));

        ChatResponse response = controller.chat(
                new ChatRequest(question, "chat-mixed-subscription", "customer-002"), actor);

        assertThat(response.response()).contains("两个 Agent 的回复", "测试团队版", "TRIALING", periodEnd.toString());
        assertThat(response.agentTypes()).containsExactly("technical", "billing");
        assertThat(response.citations()).isEmpty();
        ArgumentCaptor<AgentRequest> agentRequest = ArgumentCaptor.forClass(AgentRequest.class);
        verify(orchestrator).run(agentRequest.capture(), org.mockito.ArgumentMatchers.<List<ToolCallTrace>>argThat(
                calls -> calls.size() == 1 && calls.getFirst().toolName().equals("commerce_subscription_lookup")
                        && calls.getFirst().success()), eq(actor));
        assertThat(agentRequest.getValue().context()).doesNotContain("测试团队版", "续费后五分钟内更新席位");
        verify(commerce).load(customer, actor);
        verifyNoInteractions(knowledgeRetrieval, tickets);
    }

    @Test
    void mixedBillingAndTechnicalTurnDoesNotAutomaticallyCiteAnUnrelatedPolicy() {
        stubChatBase();
        String question = "升级后登录报错 502，同时被重复扣费，怎么修复登录并处理扣费？";
        when(knowledgeRetrieval.search(question, 4, actor())).thenReturn(retrievalResult());

        ChatResponse response = controller.chat(new ChatRequest(question, "chat-mixed-billing"), actor());

        assertThat(response.knowledgeUsed()).isFalse();
        assertThat(response.citations()).isEmpty();
        verifyNoInteractions(knowledgeRetrieval, commerce, tickets);
    }

    @ParameterizedTest
    @CsvSource({
            "我的客户端出现 HTTP 502 报错，要怎么排查？, TECHNICAL, ''",
            "客户端启动后黑屏并崩溃，怎么排查？, BILLING, vector_unavailable"
    })
    void implicitTechnicalTurnDoesNotSendUnrelatedRankingHitsToModelOrUi(
            String question, IntentCategory classified, String degradedMode) {
        stubImplicitTechnicalChat(classified);
        RetrievalHit unrelated = rankedTechnicalFixture(question, "policy",
                "HTTP 502 客户端黑屏并崩溃", "企业版续费政策：502 席位和 5020 个权益配额。");
        assertThat(unrelated.rerankScore()).isGreaterThan(0.08);
        List<String> degradation = degradedMode.isEmpty() ? List.of() : List.of(degradedMode);
        when(knowledgeRetrieval.search(question, 4, actor())).thenReturn(
                technicalFixtureResult(question, degradation, unrelated));

        ChatResponse response = controller.chat(new ChatRequest(question, "technical-no-evidence"), actor());

        assertThat(response.knowledgeUsed()).isFalse();
        assertThat(response.citations()).isEmpty();
        assertThat(response.retrievalDegradedModes()).isEqualTo(degradation);
        ArgumentCaptor<AgentRequest> request = ArgumentCaptor.forClass(AgentRequest.class);
        verify(orchestrator).run(request.capture(), org.mockito.ArgumentMatchers.<List<ToolCallTrace>>argThat(
                calls -> calls.size() == 1 && calls.getFirst().success()
                        && calls.getFirst().vectorEvidenceHits() == 0
                        && calls.getFirst().fallbackUsed() == !degradation.isEmpty()), eq(actor()));
        assertThat(request.getValue().context()).doesNotContain("[citation-", "续费政策", "502 席位");
        verify(answerVerifier).verify(eq(question), anyString(), eq(request.getValue().context()));
    }

    @ParameterizedTest
    @CsvSource({
            "我的客户端出现 HTTP 502 报错，要怎么排查？, 如果网关返回 HTTP/1.1 502，请检查上游服务。",
            "客户端启动后黑屏并崩溃，怎么排查？, 桌面应用黑屏：关闭硬件加速后重启。"
    })
    void implicitTechnicalTurnAdmitsRelevantBodyEvenBehindAnUnrelatedCandidate(String question, String content) {
        stubImplicitTechnicalChat(IntentCategory.TECHNICAL_CRASH);
        RetrievalHit unrelated = rankedTechnicalFixture(question, "policy",
                "HTTP 502 客户端黑屏并崩溃", "企业版续费政策：502 席位。");
        RetrievalHit relevant = rankedTechnicalFixture(question, "troubleshooting", "故障处理指南", content);
        when(knowledgeRetrieval.search(question, 4, actor())).thenReturn(
                technicalFixtureResult(question, List.of(), unrelated, relevant));

        ChatResponse response = controller.chat(new ChatRequest(question, "technical-with-evidence"), actor());

        assertThat(response.knowledgeUsed()).isTrue();
        assertThat(response.citations()).singleElement().satisfies(citation -> {
            assertThat(citation.citationId()).isEqualTo("citation-2");
            assertThat(citation.documentTitle()).isEqualTo("故障处理指南");
            assertThat(citation.excerpt()).isEqualTo(content);
        });
        ArgumentCaptor<AgentRequest> request = ArgumentCaptor.forClass(AgentRequest.class);
        verify(orchestrator).run(request.capture(), org.mockito.ArgumentMatchers.<List<ToolCallTrace>>argThat(
                calls -> calls.size() == 1 && calls.getFirst().vectorEvidenceHits() == 1), eq(actor()));
        assertThat(request.getValue().context()).contains("[citation-2]", content)
                .doesNotContain("[citation-1]", "续费政策");
        verify(answerVerifier).verify(eq(question), anyString(), eq(request.getValue().context()));
    }

    @Test
    void mixedSubscriptionCannotReadAForeignNamedCustomer() {
        stubUnrecognizedChat();
        assertThatThrownBy(() -> controller.chat(
                new ChatRequest("登录报错 502，同时请查 customer-other 当前订阅的状态", null, "customer-a"), actor()))
                .isInstanceOf(ResourceNotFoundException.class);

        verifyNoInteractions(commerce, tickets);
    }

    @Test
    void failedVerificationHidesTheRejectedDraftAndDoesNotSubmitATicketWithoutHandoff() {
        stubUnrecognizedChat();
        when(answerVerifier.verify(anyString(), anyString(), anyString()))
                .thenReturn(new AnswerVerifier.VerificationResult(false, true, false, "fixture"));

        ChatResponse response = controller.chat(new ChatRequest("故障说明", "rejected"), actor());

        assertThat(response.response()).doesNotContain(UNVERIFIED_ANSWER).contains("未通过校验");
        assertThat(response.verified()).isFalse();
        assertThat(response.grounded()).isFalse();
        assertThat(response.handoffTicketId()).isNull();
        verify(memoryManager).addMessage(anyString(), eq("rejected"), eq(MessageRole.ASSISTANT),
                eq(response.response()));
        verify(memoryManager, never()).addMessage(anyString(), anyString(), eq(MessageRole.ASSISTANT),
                eq(UNVERIFIED_ANSWER));
        verifyNoInteractions(tickets);
    }

    @Test
    void rejectedAnswerWithHandoffReusesExplicitTicketAndDoesNotExposeTheDraft() {
        stubUnrecognizedChat();
        when(answerVerifier.verify(anyString(), anyString(), anyString()))
                .thenReturn(new AnswerVerifier.VerificationResult(false, false, true, "fixture"));
        ActorScope actor = actor();
        Map<String, Ticket> stored = new HashMap<>();
        when(tickets.create(any(), eq(actor))).thenAnswer(invocation -> {
            CreateTicketCommand command = invocation.getArgument(0);
            Ticket existing = stored.get(command.idempotencyKey());
            if (existing != null) {
                return new TicketCreationResult(existing, true);
            }
            Instant now = Instant.parse("2026-11-19T00:00:00Z");
            Ticket ticket = new Ticket(new TicketId("ticket-verify-handoff"), command.customerId(),
                    actor.userId().value(), command.subject(), command.description(), TicketStatus.QUEUED,
                    TicketPriority.NORMAL, "support-default", null, command.conversationId(),
                    null, null, null, 0, now, now, null, null);
            stored.put(command.idempotencyKey(), ticket);
            return new TicketCreationResult(ticket, false);
        });

        ChatResponse first = controller.chat(new ChatRequest("故障说明", "verify-handoff"), actor);
        ChatResponse second = controller.chat(new ChatRequest("转人工", "verify-handoff"), actor);

        assertThat(first.handoffTicketId()).isEqualTo("ticket-verify-handoff").isEqualTo(second.handoffTicketId());
        assertThat(first.response()).contains("未通过校验", "ticket-verify-handoff").doesNotContain(UNVERIFIED_ANSWER);
        assertThat(first.escalated()).isTrue();
        assertThat(first.verified()).isFalse();
        assertThat(traceStore.find(first.requestId(), actor)).hasValueSatisfying(
                trace -> assertThat(trace.toolsUsed()).contains("ticket_create"));
        verify(memoryManager, never()).addMessage(anyString(), anyString(), eq(MessageRole.ASSISTANT),
                eq(UNVERIFIED_ANSWER));
        var commands = ArgumentCaptor.forClass(CreateTicketCommand.class);
        verify(tickets, times(2)).create(commands.capture(), eq(actor));
        assertThat(commands.getAllValues()).containsOnly(commands.getValue());
        assertThat(stored).hasSize(1);
    }

    @Test
    void rejectedAnswerCannotClaimHandoffForForeignCustomerOrFailedWrite() {
        stubUnrecognizedChat();
        when(answerVerifier.verify(anyString(), anyString(), anyString()))
                .thenReturn(new AnswerVerifier.VerificationResult(false, false, true, "fixture"));
        ActorScope actor = actor();
        ChatResponse denied = controller.chat(new ChatRequest("故障说明", "verify-denied", "customer-other"), actor);
        assertThat(denied.handoffTicketId()).isNull();
        assertThat(denied.response()).doesNotContain(UNVERIFIED_ANSWER, "已提交");
        verifyNoInteractions(tickets);

        when(tickets.create(any(), eq(actor))).thenThrow(new IllegalStateException("internal fixture failure"));
        ChatResponse failed = controller.chat(new ChatRequest("故障说明", "verify-failed", "customer-a"), actor);
        assertThat(failed.handoffTicketId()).isNull();
        assertThat(failed.response()).doesNotContain(UNVERIFIED_ANSWER, "已提交", "internal fixture failure");
    }

    @Test
    void orderStatusReturnsTheAuthorizedCommercialRecord() {
        ActorScope actor = actorWithCustomers(Set.of("customer-001", "customer-002"));
        var customer = new CustomerId("customer-001");
        when(commerce.load(customer, actor)).thenReturn(snapshot(customer, "fixture-order-072", "PAID"));

        ChatResponse response = controller.chat(
                new ChatRequest("请查一下 customer-001 的订单，列出订单号和状态。", "chat-order", "customer-001"),
                actor);

        assertThat(response.response()).contains("fixture-order-072", "PAID");
        assertThat(response.intent()).isEqualTo("order_status");
        assertThat(response.conversationId()).isEqualTo("chat-order");
        assertThat(response.grounded()).isTrue();
        assertThat(traceStore.find(response.requestId(), actor)).hasValueSatisfying(trace ->
                assertThat(trace.toolCalls()).singleElement().satisfies(call -> {
                    assertThat(call.toolName()).isEqualTo("commerce_order_lookup");
                    assertThat(call.success()).isTrue();
                }));
        assertThat(traceStore.find(response.requestId(), new ActorScope(
                actor.userId(), new TenantId("other-tenant"), actor.roles(), actor.customerIds(), "other")))
                .isEmpty();
        verify(commerce).load(customer, actor);
        verifyNoInteractions(intentRecognizer, orchestrator, tickets);
    }

    @Test
    void namedCustomerOverridesUiDefaultAndLogisticsDoesNotInventTracking() {
        ActorScope actor = actorWithCustomers(Set.of("customer-001", "customer-002"));
        var customer = new CustomerId("customer-002");
        when(commerce.load(customer, actor)).thenReturn(snapshot(customer, "fixture-order-095", "PAID"));

        ChatResponse response = controller.chat(
                new ChatRequest("请查 customer-002 的订单 fixture-order-095 的物流", "chat-logistics", "customer-001"),
                actor);

        assertThat(response.intent()).isEqualTo("logistics");
        assertThat(response.response()).contains("fixture-order-095", "PAID", "无法确认当前配送位置");
        verify(commerce).load(customer, actor);
        verifyNoInteractions(intentRecognizer, tickets);
    }

    @Test
    void explicitHumanRequestCreatesOneTicketPerConversationWithoutModelIntent() {
        stubUnrecognizedChat();
        ActorScope actor = actorWithCustomers(Set.of("customer-001", "customer-002"));
        Map<String, Ticket> stored = new HashMap<>();
        when(tickets.create(any(), eq(actor))).thenAnswer(invocation -> {
            CreateTicketCommand command = invocation.getArgument(0);
            Ticket existing = stored.get(command.idempotencyKey());
            if (existing != null) {
                return new TicketCreationResult(existing, true);
            }
            Instant now = Instant.parse("2026-11-19T00:00:00Z");
            Ticket ticket = new Ticket(new TicketId("ticket-test-handoff"), command.customerId(),
                    actor.userId().value(), command.subject(), command.description(), TicketStatus.QUEUED,
                    TicketPriority.NORMAL, "support-default", null, command.conversationId(),
                    null, null, null, 0, now, now, null, null);
            stored.put(command.idempotencyKey(), ticket);
            return new TicketCreationResult(ticket, false);
        });

        ChatResponse first = controller.chat(
                new ChatRequest("我要转人工客服，请帮我处理当前问题。", null, "customer-001"), actor);
        ChatResponse second = controller.chat(
                new ChatRequest("请转人工客服", first.conversationId(), "customer-001"), actor);

        assertThat(first.conversationId()).isNotBlank().isEqualTo(second.conversationId());
        assertThat(first.escalated()).isTrue();
        assertThat(second.escalated()).isTrue();
        assertThat(first.handoffTicketId()).isEqualTo("ticket-test-handoff").isEqualTo(second.handoffTicketId());
        assertThat(first.response()).contains("ticket-test-handoff", "QUEUED");
        assertThat(second.response()).contains("ticket-test-handoff").doesNotContain("QUEUED");
        var commands = ArgumentCaptor.forClass(CreateTicketCommand.class);
        verify(tickets, times(2)).create(commands.capture(), eq(actor));
        assertThat(commands.getAllValues()).containsOnly(commands.getValue());
        assertThat(commands.getValue().customerId()).isEqualTo("customer-001");
        assertThat(commands.getValue().conversationId()).isEqualTo(first.conversationId());
        assertThat(stored).hasSize(1);
        assertThat(traceStore.find(first.requestId(), actor)).hasValueSatisfying(trace -> {
            assertThat(trace.toolsUsed()).containsExactly("ticket_create");
            assertThat(trace.toolCalls().getFirst().cached()).isFalse();
        });
        assertThat(traceStore.find(second.requestId(), actor)).hasValueSatisfying(trace -> {
            assertThat(trace.toolsUsed()).containsExactly("ticket_create");
            assertThat(trace.toolCalls().getFirst().cached()).isTrue();
        });
        verifyNoInteractions(intentRecognizer, orchestrator, commerce);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "不要转人工", "无需转人工", "我不想转人工，请继续自助处理",
            "什么情况下会转人工", "系统显示“请转人工客服”，这是什么意思？",
            "不要转人工客服，请帮我处理当前问题。", "怎么转人工客服，请帮我处理当前问题。",
            "“我要转人工客服，请帮我处理当前问题。”"
    })
    void negatedAndMentionedHandoffDoesNotCreateATicket(String message) {
        stubUnrecognizedChat();

        ChatResponse response = controller.chat(new ChatRequest(message, "chat-negated"), actor());

        assertThat(response.handoffTicketId()).isNull();
        assertThat(response.escalated()).isFalse();
        verifyNoInteractions(tickets);
    }

    @Test
    void deniedCustomerCannotReadOrdersOrCreateATicket() {
        assertThatThrownBy(() -> controller.chat(
                new ChatRequest("请查 customer-other 的订单状态", null, "customer-a"), actor()))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> controller.chat(
                new ChatRequest("转人工", null, "customer-other"), actor()))
                .isInstanceOf(ResourceNotFoundException.class);
        verifyNoInteractions(commerce, tickets, memoryManager);
    }

    @Test
    void ambiguousHandoffDoesNotGuessWhichCustomerOwnsTheTicket() {
        ActorScope actor = actorWithCustomers(Set.of("customer-001", "customer-002"));

        ChatResponse response = controller.chat(new ChatRequest("转人工", "chat-ambiguous"), actor);

        assertThat(response.routingReason()).isEqualTo("CUSTOMER_SELECTION_REQUIRED");
        assertThat(response.escalated()).isFalse();
        assertThat(traceStore.find(response.requestId(), actor)).hasValueSatisfying(trace ->
                assertThat(trace.toolCalls()).isEmpty());
        verifyNoInteractions(commerce, tickets);
    }

    @Test
    void explicitKnowledgeRequestUsesAuthorizedVersionedEvidenceEvenWhenModelIntentIsOther() {
        stubUnrecognizedChat();
        KnowledgeRetrievalResult retrieval = retrievalResult("北辰企业版续费后，席位在47分钟内生效。");
        RetrievalHit cited = retrieval.hits().getFirst();
        var unrelated = new KnowledgeChunk(
                "chunk-not-cited", "doc-other", 1, 0, "备用文档", "不是主要证据。", null,
                "其他", "其他", 0, 7, "b".repeat(64), KnowledgeVisibility.TENANT, null,
                new double[]{1.0, 0.0});
        retrieval = new KnowledgeRetrievalResult(retrieval.query(), List.of(cited,
                new RetrievalHit(unrelated, 0.1, 0.6, 2, 2, 0.015, 0.55)),
                retrieval.citations(), retrieval.degradedModes(), retrieval.latencyMs());
        when(knowledgeRetrieval.search(EXPLICIT_KNOWLEDGE_QUESTION, 4, actor())).thenReturn(retrieval);

        ChatResponse response = controller.chat(
                new ChatRequest(EXPLICIT_KNOWLEDGE_QUESTION, "chat-knowledge"), actor());

        assertThat(response.conversationId()).isEqualTo("chat-knowledge");
        assertThat(response.intent()).isEqualTo("query");
        assertThat(response.knowledgeUsed()).isTrue();
        assertThat(response.grounded()).isTrue();
        assertThat(response.response()).contains("47分钟", "[citation-1]");
        assertThat(response.citations()).singleElement().satisfies(citation -> {
            assertThat(citation.versionNumber()).isEqualTo(2);
            assertThat(citation.excerpt()).contains("47分钟");
        });
        verify(knowledgeRetrieval).search(EXPLICIT_KNOWLEDGE_QUESTION, 4, actor());
        assertThat(traceStore.find(response.requestId(), actor())).hasValueSatisfying(trace ->
                assertThat(trace.toolCalls()).singleElement().satisfies(call -> {
                    assertThat(call.toolName()).isEqualTo("versioned_knowledge_search");
                    assertThat(call.vectorEvidenceHits()).isEqualTo(1);
                }));
        verifyNoInteractions(intentRecognizer, orchestrator, answerVerifier, commerce, tickets);
    }

    @ParameterizedTest
    @ValueSource(strings = {"北辰企业版续费后，席位多久生效？", "续订后多久更新企业版权益？"})
    void naturalSeatRenewalTimingQuestionUsesEvidenceWithoutARequestToCite(String question) {
        stubUnrecognizedChat();
        when(knowledgeRetrieval.search(question, 4, actor()))
                .thenReturn(retrievalResult("北辰企业版续费后，席位在47分钟内生效。"));

        ChatResponse response = controller.chat(new ChatRequest(question, "chat-renewal"), actor());

        assertThat(response.intent()).isEqualTo("query");
        assertThat(response.response()).contains("47分钟", "[citation-1]");
        assertThat(response.grounded()).isTrue();
        assertThat(response.citations()).singleElement()
                .satisfies(citation -> assertThat(citation.versionNumber()).isEqualTo(2));
        verify(knowledgeRetrieval).search(question, 4, actor());
        verifyNoInteractions(commerce, tickets);
    }

    @Test
    void explicitKnowledgeRequestWithoutAuthorizedEvidenceDoesNotInventAnAnswer() {
        stubUnrecognizedChat();
        when(knowledgeRetrieval.search(EXPLICIT_KNOWLEDGE_QUESTION, 4, actor()))
                .thenReturn(new KnowledgeRetrievalResult(
                        EXPLICIT_KNOWLEDGE_QUESTION, List.of(), List.of(), List.of(), 3));

        ChatResponse response = controller.chat(
                new ChatRequest(EXPLICIT_KNOWLEDGE_QUESTION, "chat-no-source"), actor());

        assertThat(response.knowledgeUsed()).isFalse();
        assertThat(response.grounded()).isFalse();
        assertThat(response.citations()).isEmpty();
        assertThat(response.response()).contains("没有找到").doesNotContain("47分钟");
        verifyNoInteractions(commerce, tickets);
    }

    @Test
    void chatUsesVersionedEvidenceAndReturnsStructuredCitationsWithDegradedModes()
            throws Exception {
        stubChatBase();
        KnowledgeRetrievalResult retrieval = retrievalResult();
        when(knowledgeRetrieval.search(
                "企业版续费支持哪些权益", 4, actor()))
                .thenReturn(retrieval);

        ChatResponse response = controller.chat(
                new ChatRequest("企业版续费支持哪些权益", null),
                actor());

        assertThat(response.knowledgeUsed()).isTrue();
        assertThat(response.citations()).singleElement().satisfies(citation -> {
            assertThat(citation.citationId()).isEqualTo("citation-1");
            assertThat(citation.documentTitle()).isEqualTo("企业版续费与席位");
            assertThat(citation.versionNumber()).isEqualTo(2);
            assertThat(citation.headingPath()).isEqualTo("套餐与权益 > 续费规则");
        });
        assertThat(response.retrievalDegradedModes())
                .containsExactly("lexical_unavailable");

        ArgumentCaptor<AgentRequest> request = ArgumentCaptor.forClass(AgentRequest.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ToolCallTrace>> traces = ArgumentCaptor.forClass(List.class);
        verify(orchestrator).run(request.capture(), traces.capture(), any());
        assertThat(request.getValue().context())
                .contains("[citation-1]")
                .contains("企业版续费与席位 v2")
                .contains("[检索降级: lexical_unavailable]")
                .contains("续费后五分钟内更新席位");
        assertThat(traces.getValue()).singleElement().satisfies(trace -> {
            assertThat(trace.toolName()).isEqualTo("versioned_knowledge_search");
            assertThat(trace.success()).isTrue();
            assertThat(trace.fallbackUsed()).isTrue();
            assertThat(trace.reranked()).isTrue();
        });
    }

    @Test
    void retrievalFailureStillAllowsChatButMarksItDegraded() throws Exception {
        stubChatBase();
        when(knowledgeRetrieval.search(anyString(), anyInt(), any()))
                .thenThrow(new IllegalStateException("search unavailable"));

        ChatResponse response = controller.chat(
                new ChatRequest("退款多久到账", null),
                actor());

        assertThat(response.knowledgeUsed()).isFalse();
        assertThat(response.citations()).isEmpty();
        assertThat(response.retrievalDegradedModes()).containsExactly("retrieval_failed");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ToolCallTrace>> traces = ArgumentCaptor.forClass(List.class);
        verify(orchestrator).run(any(), traces.capture(), any());
        assertThat(traces.getValue().getFirst().success()).isFalse();
        assertThat(traces.getValue().getFirst().fallbackUsed()).isTrue();
        assertThat(traces.getValue().getFirst().error()).contains("retrieval_failed");
    }

    @Test
    void customerGeneralChatIsBlockedBeforeAgentDispatch() {
        stubChatBase();
        when(intentRecognizer.recognize(anyString(), anyList(), anyString())).thenReturn(
                new IntentResult(
                        IntentCategory.OTHER,
                        0.1,
                        UrgencyLevel.LOW,
                        "other",
                        Map.of(),
                        "general",
                        1,
                        Map.of()));
        ChatPolicyProperties properties = new ChatPolicyProperties();
        properties.validate();
        controller.setChatPolicy(new ChatPolicy(properties));

        ChatResponse response = controller.chat(new ChatRequest("帮我写一首诗", null), actor());

        assertThat(response.response()).contains("当前仅支持");
        verify(orchestrator, org.mockito.Mockito.never()).run(any(), anyList(), any());
    }

    private void stubChatBase() {
        when(memoryManager.getContext(anyString(), anyString(), anyString()))
                .thenReturn(new MemoryContext(List.of(), List.of(), Map.of(), ""));
        when(intentRecognizer.recognize(anyString(), anyList(), anyString())).thenReturn(
                new IntentResult(
                        IntentCategory.QUERY,
                        0.93,
                        UrgencyLevel.LOW,
                        "knowledge",
                        Map.of(),
                        "test",
                        1,
                        Map.of()));
        when(orchestrator.run(any(AgentRequest.class), anyList(), any())).thenReturn(
                new OrchestratorResult(
                        "request-1",
                        "续费后五分钟内生效。",
                        AgentType.GENERAL,
                        IntentCategory.QUERY,
                        false,
                        20,
                        List.of(AgentType.GENERAL),
                        AgentType.GENERAL,
                        List.of(),
                        List.of(),
                        List.of(),
                        "knowledge route",
                        0.9));
        when(answerVerifier.verify(anyString(), anyString(), anyString()))
                .thenReturn(new AnswerVerifier.VerificationResult(
                        true, true, false, "grounded"));
    }

    private void stubUnrecognizedChat() {
        stubChatBase();
        when(intentRecognizer.recognize(anyString(), anyList(), anyString())).thenReturn(
                new IntentResult(
                        IntentCategory.OTHER, 0.0, UrgencyLevel.LOW, "other",
                        Map.of(), "no provider", 1, Map.of()));
    }

    private void stubImplicitTechnicalChat(IntentCategory classified) {
        stubChatBase();
        when(intentRecognizer.recognize(anyString(), anyList(), anyString())).thenReturn(new IntentResult(
                classified, 0.8, UrgencyLevel.MEDIUM, "technical fixture", Map.of(), "test", 1, Map.of()));
    }

    private static RetrievalHit rankedTechnicalFixture(String question, String key, String title, String content) {
        KnowledgeChunk chunk = new KnowledgeChunk(
                "chunk-" + key, "doc-" + key, 2, 0, title, content, null, "fixture", "fixture",
                0, content.length(), "a".repeat(64), KnowledgeVisibility.TENANT, null, new double[]{1, 0});
        var raw = new RetrievalHit(chunk, 0, 0.01, Integer.MAX_VALUE, 1, 0.016, 0);
        return new HeuristicReranker().rerank(question, List.of(raw), 1).getFirst();
    }

    private static KnowledgeRetrievalResult technicalFixtureResult(
            String question, List<String> degradation, RetrievalHit... hits) {
        List<KnowledgeCitation> citations = java.util.stream.IntStream.range(0, hits.length).mapToObj(index -> {
            RetrievalHit hit = hits[index];
            KnowledgeChunk chunk = hit.chunk();
            return new KnowledgeCitation("citation-" + (index + 1), chunk.chunkId(), chunk.documentId(),
                    chunk.documentTitle(), chunk.versionNumber(), null, chunk.sectionTitle(), chunk.headingPath(),
                    chunk.content(), 0, chunk.content().length(), hit.rerankScore());
        }).toList();
        return new KnowledgeRetrievalResult(question, List.of(hits), citations, degradation, 15);
    }

    private static KnowledgeRetrievalResult retrievalResult() {
        return retrievalResult("续费后五分钟内更新席位和权益。");
    }

    private static KnowledgeRetrievalResult retrievalResult(String content) {
        KnowledgeChunk chunk = new KnowledgeChunk(
                "chunk-1",
                "doc-1",
                2,
                0,
                "企业版续费与席位",
                content,
                null,
                "续费规则",
                "套餐与权益 > 续费规则",
                10,
                33,
                "a".repeat(64),
                KnowledgeVisibility.TENANT,
                null,
                new double[]{1.0, 0.0});
        RetrievalHit hit = new RetrievalHit(
                chunk, 0.0, 0.8, Integer.MAX_VALUE, 1, 0.016, 0.65);
        KnowledgeCitation citation = new KnowledgeCitation(
                "citation-1",
                "chunk-1",
                "doc-1",
                "企业版续费与席位",
                2,
                null,
                "续费规则",
                "套餐与权益 > 续费规则",
                chunk.content(),
                10,
                33,
                0.65);
        return new KnowledgeRetrievalResult(
                "企业版续费后席位多久生效",
                List.of(hit),
                List.of(citation),
                List.of("lexical_unavailable"),
                15);
    }

    private static ActorScope actor() {
        return actorWithCustomers(Set.of("customer-a"));
    }

    private static ActorScope actorWithCustomers(Set<String> customerIds) {
        return new ActorScope(
                new UserId("customer-1"),
                new TenantId("tenant-a"),
                Set.of(ActorRole.CUSTOMER),
                customerIds,
                "chat-rag");
    }

    private static CommercialSnapshot snapshot(CustomerId customer, String orderId, String status) {
        Instant time = Instant.parse("2026-11-19T00:00:00Z");
        return new CommercialSnapshot(
                new CustomerAccount(customer, "Fixture account", "ACTIVE", null),
                List.of(new CommerceOrder(
                        orderId, "fixture-product", 1, new Money(100, "USD"), status, time, time, null)),
                Optional.empty(), List.of(), Optional.empty(), List.of(), List.of());
    }
}
