package com.echomind.saas.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.echomind.intent.IntentCategory;
import com.echomind.saas.identity.domain.ActorRole;
import com.echomind.saas.identity.domain.ActorScope;
import com.echomind.saas.identity.domain.TenantId;
import com.echomind.saas.identity.domain.UserId;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ChatPolicyTest {

    @Test
    void customerIsRestrictedToSupportIntents() {
        ChatPolicyProperties properties = new ChatPolicyProperties();
        properties.validate();
        ChatPolicy policy = new ChatPolicy(properties);

        assertThat(policy.rejection(customer(), IntentCategory.OTHER)).isPresent();
        assertThat(policy.rejection(customer(), IntentCategory.GREETING)).isPresent();
        assertThat(policy.rejection(customer(), IntentCategory.FEEDBACK)).isPresent();
        assertThat(policy.rejection(customer(), IntentCategory.REFUND)).isEmpty();
        assertThat(policy.rejection(customer(), IntentCategory.QUERY)).isEmpty();
    }

    @Test
    void supportAndAdminKeepFullChatAccess() {
        ChatPolicyProperties properties = new ChatPolicyProperties();
        properties.validate();
        ChatPolicy policy = new ChatPolicy(properties);

        assertThat(policy.rejection(support(), IntentCategory.OTHER)).isEmpty();
        assertThat(policy.rejection(admin(), IntentCategory.GREETING)).isEmpty();
    }

    @Test
    void generalChatCanBeEnabledExplicitly() {
        ChatPolicyProperties properties = new ChatPolicyProperties();
        properties.setCustomerGeneralEnabled(true);
        properties.validate();
        ChatPolicy policy = new ChatPolicy(properties);

        assertThat(policy.rejection(customer(), IntentCategory.OTHER)).isEmpty();
        assertThat(policy.rejection(customer(), IntentCategory.GREETING)).isEmpty();
    }

    @Test
    void disabledPolicyAllowsEverything() {
        ChatPolicyProperties properties = new ChatPolicyProperties();
        properties.setEnabled(false);
        properties.validate();
        ChatPolicy policy = new ChatPolicy(properties);

        assertThat(policy.rejection(customer(), IntentCategory.OTHER)).isEmpty();
    }

    @Test
    void supportAgentWhoIsAlsoCustomerKeepsSupportAccess() {
        ChatPolicyProperties properties = new ChatPolicyProperties();
        properties.validate();
        ChatPolicy policy = new ChatPolicy(properties);

        assertThat(policy.rejection(
                scope(ActorRole.CUSTOMER, ActorRole.SUPPORT_AGENT),
                IntentCategory.OTHER)).isEmpty();
    }

    private static ActorScope customer() {
        return scope(ActorRole.CUSTOMER);
    }

    private static ActorScope support() {
        return scope(ActorRole.SUPPORT_AGENT);
    }

    private static ActorScope admin() {
        return scope(ActorRole.TENANT_ADMIN);
    }

    private static ActorScope scope(ActorRole... roles) {
        return new ActorScope(
                new UserId("user-1"),
                new TenantId("tenant-a"),
                Set.of(roles),
                Set.of("customer-1"),
                "request-1");
    }
}
