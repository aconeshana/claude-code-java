package com.claudecode.api;

import com.claudecode.core.model.ModelNames;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Applies protocol-independent invariants after a provider adapter has fully
 * assembled its request body.
 */
final class LlmWireBodyFinalizer {

    private LlmWireBodyFinalizer() {}

    static ObjectNode finalizeForApi(ObjectNode body) {
        JsonNode model = body.get("model");
        if (model != null && model.isTextual()) {
            body.put("model", ModelNames.normalizeModelStringForApi(model.asText()));
        }
        return body;
    }
}
