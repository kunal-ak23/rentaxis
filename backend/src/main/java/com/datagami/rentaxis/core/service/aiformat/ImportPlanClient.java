package com.datagami.rentaxis.core.service.aiformat;

/**
 * The one call the formatter makes to a model: system prompt + user message in, the
 * plan JSON (as text) out. Behind an interface so the tests drive the whole pipeline
 * with a canned plan and no network.
 */
public interface ImportPlanClient {

    /** False when no model is configured; the endpoint then answers 503 and the UI hides the button. */
    boolean isAvailable();

    /**
     * @return the model's JSON answer, unparsed
     * @throws AiFormatException NOT_CONFIGURED when unavailable, AI_FAILED when the call fails
     */
    String requestPlan(String systemPrompt, String userMessage, String jsonSchema);
}
