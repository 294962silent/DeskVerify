package com.echomind.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.echomind.intent.IntentCategory;
import com.echomind.intent.IntentRecognizer;
import com.echomind.intent.IntentResult;
import com.echomind.intent.UrgencyLevel;
import com.echomind.config.EchoMindProperties;
import com.echomind.llm.SpringAiLlmGateway;
import com.echomind.trace.RequestTraceStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.ai.chat.model.ChatModel;

class AgentOrchestratorHandoffTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "升级后登录报错 502，同时被重复扣费，怎么修复登录并处理扣费？",
            "The desktop app has a crash with error code 401; I also need an invoice.",
            "登录报错 502，同时请查 customer-001 当前订阅的套餐和状态"
    })
    void noProviderMixedRequestExecutesBothRealAgents(String question) {
        var gateway = new SpringAiLlmGateway(
                new StaticListableBeanFactory().getBeanProvider(ChatModel.class),
                new EchoMindProperties(), "deepseek", "", "");
        var technical = new TechnicalAgent(gateway, null);
        var billing = new BillingAgent(gateway, null);
        var orchestrator = new AgentOrchestrator(new IntentRecognizer(gateway, new ObjectMapper()), Map.of(
                AgentType.TECHNICAL, List.of(technical), AgentType.BILLING, List.of(billing),
                AgentType.GENERAL, List.of(new GeneralAgent(gateway, null))),
                new RequestTraceStore(), new HandoffPolicy(), new HandoffSignalExtractor());

        OrchestratorResult result = orchestrator.run(AgentRequest.of(
                question, "fixture-user", "fixture-conversation", "", List.of()));

        assertThat(result.agentTypes()).containsExactlyInAnyOrder(AgentType.BILLING, AgentType.TECHNICAL);
        assertThat(result.supportingAgents()).hasSize(1);
        assertThat(result.response()).contains("[billing", "[technical")
                .doesNotContain("还不能确定");
        String technicalReply = specialistReply(result.response(), "technical");
        String billingReply = specialistReply(result.response(), "billing");
        assertThat(technicalReply).contains("错误码", "重试").doesNotContain("扣款", "发票");
        assertThat(billingReply).isNotEqualTo(technicalReply).doesNotContain("网络环境", "错误码");
        if (question.contains("扣费")) {
            assertThat(billingReply).contains("两笔", "金额", "不能确认");
        } else if (question.contains("invoice")) {
            assertThat(billingReply).contains("发票", "订单号", "无法确认");
        } else {
            assertThat(billingReply).contains("订阅", "计费周期").doesNotContain("已查询");
        }
    }

    private static String specialistReply(String answer, String agent) {
        return answer.lines().dropWhile(line -> !line.startsWith("[" + agent + " - "))
                .skip(1).takeWhile(line -> !line.startsWith("["))
                .reduce("", (left, right) -> left + right);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "我的客户端出现 HTTP 502 报错，要怎么排查？",
            "客户端启动后黑屏并崩溃，怎么排查？"
    })
    void noProviderTechnicalSymptomDoesNotDeferToAnUnrelatedTemplate(String question) {
        var gateway = new SpringAiLlmGateway(
                new StaticListableBeanFactory().getBeanProvider(ChatModel.class),
                new EchoMindProperties(), "deepseek", "", "");
        var orchestrator = new AgentOrchestrator(new IntentRecognizer(gateway, new ObjectMapper()), Map.of(
                AgentType.TECHNICAL, List.of(new TechnicalAgent(gateway, null)),
                AgentType.BILLING, List.of(new BillingAgent(gateway, null)),
                AgentType.GENERAL, List.of(new GeneralAgent(gateway, null))),
                new RequestTraceStore(), new HandoffPolicy(), new HandoffSignalExtractor());

        OrchestratorResult result = orchestrator.run(AgentRequest.of(
                question, "fixture-user", "fixture-conversation", "", List.of()));

        assertThat(result.intent()).isEqualTo(IntentCategory.TECHNICAL_CRASH);
        assertThat(result.agentTypes()).containsExactly(AgentType.TECHNICAL);
        assertThat(result.response()).contains("错误码", "重试").doesNotContain("扣款", "发票");
    }

    @Test
    void unrelatedRequestStillClarifiesInsteadOfRunningBothAgents() {
        var gateway = new SpringAiLlmGateway(
                new StaticListableBeanFactory().getBeanProvider(ChatModel.class),
                new EchoMindProperties(), "deepseek", "", "");
        var orchestrator = new AgentOrchestrator(new IntentRecognizer(gateway, new ObjectMapper()), Map.of(
                AgentType.TECHNICAL, List.of(new TechnicalAgent(gateway, null)),
                AgentType.BILLING, List.of(new BillingAgent(gateway, null)),
                AgentType.GENERAL, List.of(new GeneralAgent(gateway, null))),
                new RequestTraceStore(), new HandoffPolicy(), new HandoffSignalExtractor());

        OrchestratorResult result = orchestrator.run(AgentRequest.of(
                "茫茫星云未解", "fixture-user", "fixture-conversation", "", List.of()));

        assertThat(result.agentTypes()).containsExactly(AgentType.GENERAL);
        assertThat(result.response()).contains("还不能确定");
    }

    @Test
    void orchestratorEscalatesSecurityRiskThroughSharedPolicy() {
        IntentRecognizer intentRecognizer = mock(IntentRecognizer.class);
        when(intentRecognizer.recognize(any(), any())).thenReturn(new IntentResult(
                IntentCategory.QUERY,
                0.9,
                UrgencyLevel.LOW,
                "account",
                Map.of(),
                "test",
                1,
                Map.of()));
        BaseAgent agent = mock(BaseAgent.class);
        when(agent.type()).thenReturn(AgentType.GENERAL);
        when(agent.handle(any())).thenReturn(new AgentResponse(
                AgentType.GENERAL,
                "请立即重置密码",
                true,
                0.9,
                1,
                false,
                "",
                true,
                false,
                false,
                ""));
        AgentOrchestrator orchestrator = new AgentOrchestrator(
                intentRecognizer,
                Map.of(AgentType.GENERAL, List.of(agent)),
                mock(RequestTraceStore.class),
                new HandoffPolicy(),
                new HandoffSignalExtractor());

        OrchestratorResult result = orchestrator.run(AgentRequest.of(
                "我发现账号异地登录，担心被盗",
                "user-1",
                "conversation-1",
                "",
                List.of()));

        assertThat(result.escalated()).isTrue();
    }
}
