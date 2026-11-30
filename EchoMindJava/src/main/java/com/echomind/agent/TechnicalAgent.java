package com.echomind.agent;

import com.echomind.llm.LlmGateway;
import com.echomind.skill.SkillManager;

public class TechnicalAgent extends BaseAgent {

    public TechnicalAgent(LlmGateway llmGateway, SkillManager skillManager) {
        super(llmGateway, skillManager);
    }

    @Override
    public AgentType type() {
        return AgentType.TECHNICAL;
    }

    @Override
    protected String systemPrompt() {
        return "你是技术支持专家。专注故障排查、错误诊断、系统配置。提供步骤化方案，遇到后台操作明确升级处理。";
    }

    @Override
    protected String reply(AgentRequest request, String system, String prompt) {
        return replyWithFallback(system, prompt, () ->
                "先确认网络连接和客户端版本，退出后重新登录或重启应用，再重试一次。"
                        + "若仍失败，记录错误码、发生时间和可复现操作，提供给技术支持排查。");
    }
}
