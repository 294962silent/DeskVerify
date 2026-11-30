package com.echomind.intent;

import java.util.List;
import java.util.Map;

public interface IntentCache {

    IntentResult get(String tenantId, String message, List<Map<String, String>> history);

    void put(
            String tenantId,
            String message,
            List<Map<String, String>> history,
            IntentResult result);
}
