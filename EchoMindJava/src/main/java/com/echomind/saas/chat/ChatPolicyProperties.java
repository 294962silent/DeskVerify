package com.echomind.saas.chat;

import com.echomind.intent.IntentCategory;
import jakarta.annotation.PostConstruct;
import java.util.EnumSet;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "echomind.chat-policy")
public class ChatPolicyProperties {

    private boolean enabled = true;
    private boolean customerGeneralEnabled = false;
    private Set<IntentCategory> customerAllowedIntents = EnumSet.of(
            IntentCategory.QUERY,
            IntentCategory.COMPLAINT,
            IntentCategory.REQUEST,
            IntentCategory.ORDER_STATUS,
            IntentCategory.LOGISTICS,
            IntentCategory.REFUND,
            IntentCategory.INVOICE,
            IntentCategory.PAYMENT_ISSUE,
            IntentCategory.ACCOUNT_SECURITY,
            IntentCategory.TECHNICAL_LOGIN,
            IntentCategory.TECHNICAL_CRASH,
            IntentCategory.TECHNICAL,
            IntentCategory.BILLING,
            IntentCategory.ACCOUNT,
            IntentCategory.ESCALATION,
            IntentCategory.HUMAN_HANDOFF);

    @PostConstruct
    public void validate() {
        if (customerAllowedIntents == null) {
            customerAllowedIntents = EnumSet.noneOf(IntentCategory.class);
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isCustomerGeneralEnabled() {
        return customerGeneralEnabled;
    }

    public void setCustomerGeneralEnabled(boolean customerGeneralEnabled) {
        this.customerGeneralEnabled = customerGeneralEnabled;
    }

    public Set<IntentCategory> getCustomerAllowedIntents() {
        return customerAllowedIntents;
    }

    public void setCustomerAllowedIntents(Set<IntentCategory> customerAllowedIntents) {
        this.customerAllowedIntents = customerAllowedIntents;
    }
}
