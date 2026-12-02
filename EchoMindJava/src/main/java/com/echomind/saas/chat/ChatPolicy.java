package com.echomind.saas.chat;

import com.echomind.intent.IntentCategory;
import com.echomind.saas.identity.domain.ActorRole;
import com.echomind.saas.identity.domain.ActorScope;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public final class ChatPolicy {

    private static final String RESTRICTED_MESSAGE =
            "当前仅支持订单、物流、退款、发票、支付、账户、技术支持或转人工等客服问题。"
                    + "请描述具体的业务问题，我会为您处理。";

    private final ChatPolicyProperties properties;

    public ChatPolicy(ChatPolicyProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties");
    }

    public Optional<String> rejection(ActorScope actor, IntentCategory intent) {
        if (actor == null || intent == null
                || !properties.isEnabled()
                || !actor.hasRole(ActorRole.CUSTOMER)
                || actor.hasRole(ActorRole.SUPPORT_AGENT)
                || actor.hasRole(ActorRole.TENANT_ADMIN)) {
            return Optional.empty();
        }
        if (properties.getCustomerAllowedIntents().contains(intent)) {
            return Optional.empty();
        }
        if (properties.isCustomerGeneralEnabled()
                && (intent == IntentCategory.OTHER
                || intent == IntentCategory.GREETING
                || intent == IntentCategory.FEEDBACK)) {
            return Optional.empty();
        }
        return Optional.of(RESTRICTED_MESSAGE);
    }
}
