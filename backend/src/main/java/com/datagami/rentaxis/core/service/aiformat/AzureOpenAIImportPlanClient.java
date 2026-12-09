package com.datagami.rentaxis.core.service.aiformat;

import com.azure.ai.openai.OpenAIClient;
import com.azure.ai.openai.models.ChatCompletions;
import com.azure.ai.openai.models.ChatCompletionsJsonSchemaResponseFormat;
import com.azure.ai.openai.models.ChatCompletionsJsonSchemaResponseFormatJsonSchema;
import com.azure.ai.openai.models.ChatCompletionsOptions;
import com.azure.ai.openai.models.ChatRequestMessage;
import com.azure.ai.openai.models.ChatRequestSystemMessage;
import com.azure.ai.openai.models.ChatRequestUserMessage;
import com.azure.core.exception.HttpResponseException;
import com.azure.core.util.BinaryData;
import com.datagami.rentaxis.core.config.AzureOpenAIConfig;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * The plan request against the organisation's own Azure OpenAI resource — the same
 * endpoint and key as cheque OCR, on {@link AzureOpenAIConfig#effectiveImportFormatDeployment()}.
 * Temperature 0 and strict structured output, so the answer is the schema's shape.
 *
 * <p>Logs the deployment, sizes and failure class only — never the prompt or the answer,
 * which carry the tenant's data.</p>
 */
@Slf4j
public class AzureOpenAIImportPlanClient implements ImportPlanClient {

    static final int MAX_OUTPUT_TOKENS = 8000;
    private static final int MAX_ATTEMPTS = 3;

    private final OpenAIClient client;
    private final AzureOpenAIConfig config;

    public AzureOpenAIImportPlanClient(OpenAIClient client, AzureOpenAIConfig config) {
        this.client = client;
        this.config = config;
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public String requestPlan(String systemPrompt, String userMessage, String jsonSchema) {
        List<ChatRequestMessage> messages = List.of(
                new ChatRequestSystemMessage(systemPrompt),
                new ChatRequestUserMessage(userMessage));
        ChatCompletionsOptions options = new ChatCompletionsOptions(messages)
                .setTemperature(0.0)
                .setMaxTokens(MAX_OUTPUT_TOKENS)
                .setResponseFormat(new ChatCompletionsJsonSchemaResponseFormat(
                        new ChatCompletionsJsonSchemaResponseFormatJsonSchema("portfolio_mapping_plan")
                                .setStrict(true)
                                .setSchema(BinaryData.fromString(jsonSchema))));
        String deployment = config.effectiveImportFormatDeployment();
        long started = System.nanoTime();
        ChatCompletions completions = call(deployment, options);
        if (completions == null || completions.getChoices() == null || completions.getChoices().isEmpty()
                || completions.getChoices().get(0).getMessage() == null) {
            throw new AiFormatException(AiFormatException.Reason.AI_FAILED, "The AI returned no answer. Try again.");
        }
        String content = completions.getChoices().get(0).getMessage().getContent();
        log.info("AI import format plan: deployment={}, promptChars={}, answerChars={}, ms={}",
                deployment, userMessage.length(), content == null ? 0 : content.length(),
                (System.nanoTime() - started) / 1_000_000);
        return content;
    }

    private ChatCompletions call(String deployment, ChatCompletionsOptions options) {
        for (int attempt = 1; ; attempt++) {
            try {
                return client.getChatCompletions(deployment, options);
            } catch (RuntimeException e) {
                boolean rateLimited = e instanceof HttpResponseException h
                        && h.getResponse() != null && h.getResponse().getStatusCode() == 429;
                if (rateLimited && attempt < MAX_ATTEMPTS) {
                    try {
                        Thread.sleep(1000L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    continue;
                }
                log.warn("AI import format call failed: deployment={}, error={}", deployment, e.getClass().getSimpleName());
                throw new AiFormatException(AiFormatException.Reason.AI_FAILED, rateLimited
                        ? "The AI service is busy. Try again in a minute."
                        : "The AI service could not be reached. Try again.", e);
            }
        }
    }
}
