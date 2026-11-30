package com.echomind.agent;

import com.echomind.llm.LlmGateway;
import com.echomind.skill.SkillManager;
import java.util.Locale;

public class BillingAgent extends BaseAgent {

    public BillingAgent(LlmGateway llmGateway, SkillManager skillManager) {
        super(llmGateway, skillManager);
    }

    @Override
    public AgentType type() {
        return AgentType.BILLING;
    }

    @Override
    protected String systemPrompt() {
        return "你是账单服务专家。专注账单查询、退款申请、发票问题、订阅管理。涉及实际退款操作时说明需要人工审核。";
    }

    @Override
    protected String reply(AgentRequest request, String system, String prompt) {
        return replyWithFallback(system, prompt, () -> localBillingReply(request.message()));
    }

    private static String localBillingReply(String question) {
        String text = question == null ? "" : question.toLowerCase(Locale.ROOT);
        if (text.contains("发票") || text.contains("invoice")) {
            return "请核对订单号、发票抬头和所需发票类型，再提交开票请求；当前无法确认发票是否已开具。";
        }
        if (text.contains("重复扣") || text.contains("扣了两次") || text.contains("多扣")
                || text.contains("charged twice") || text.contains("duplicate charge")) {
            return "请核对两笔支付记录的订单号、金额、时间和状态，保留付款凭证。"
                    + "当前不能确认是否重复扣款，也不能承诺退款，请提交账单核查。";
        }
        if (text.contains("订阅") || text.contains("subscription")) {
            return "请在当前订阅记录中核对套餐、状态和计费周期；周期截至时间不等于实际扣款日期。";
        }
        return "请核对订单号、账单金额、支付时间和状态，再申请账单核查。当前无法确认款项变动。";
    }
}
