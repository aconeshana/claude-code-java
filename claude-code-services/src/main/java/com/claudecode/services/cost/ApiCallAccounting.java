package com.claudecode.services.cost;

import com.claudecode.api.ApiMessage;
import com.claudecode.api.ApiMessageTiming;
import com.claudecode.api.CreateMessageRequest;
import com.claudecode.api.LlmClient;
import com.claudecode.core.engine.CostCalculator;
import com.claudecode.core.engine.SessionCostState;
import com.claudecode.core.message.Usage;
import com.claudecode.core.telemetry.TelemetryBridge;

/** Shared accounting wrapper for successful direct non-streaming Messages calls. */
public final class ApiCallAccounting {
    private ApiCallAccounting() {}

    public static ApiMessage createMessage(LlmClient client, CreateMessageRequest request) {
        long startedAt = System.currentTimeMillis();
        ApiMessage response = client.createMessage(request);
        long completedAt = System.currentTimeMillis();
        String model = response != null && response.model() != null ? response.model() : request.model();
        Usage usage = response != null ? response.usage() : null;
        SessionCostState.get().recordApiRequest(
            model,
            usage,
            Math.max(0L, completedAt - startedAt),
            Math.max(0L, completedAt
                - ApiMessageTiming.lastAttemptStartMs(response, startedAt)));
        if (TelemetryBridge.isEnabled() && usage != null) {
            double costUsd = CostCalculator.forModel(model).calculateCost(usage);
            TelemetryBridge.recordCostAndTokens(model, costUsd, usage, false, "direct", null);
        }
        return response;
    }
}
