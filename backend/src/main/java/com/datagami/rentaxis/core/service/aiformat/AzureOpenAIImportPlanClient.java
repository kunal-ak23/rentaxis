package com.datagami.rentaxis.core.service.aiformat;

import com.azure.ai.openai.OpenAIClient;
import com.azure.ai.openai.OpenAIClientBuilder;
import com.azure.ai.openai.OpenAIServiceVersion;
import com.azure.ai.openai.models.ChatCompletions;
import com.azure.ai.openai.models.ChatCompletionsJsonSchemaResponseFormat;
import com.azure.ai.openai.models.ChatCompletionsJsonSchemaResponseFormatJsonSchema;
import com.azure.ai.openai.models.ChatCompletionsOptions;
import com.azure.ai.openai.models.ChatRequestMessage;
import com.azure.ai.openai.models.ChatRequestSystemMessage;
import com.azure.ai.openai.models.ChatRequestUserMessage;
import com.azure.core.credential.AzureKeyCredential;
import com.azure.core.exception.HttpResponseException;
import com.azure.core.http.HttpClient;
import com.azure.core.http.policy.ExponentialBackoffOptions;
import com.azure.core.http.policy.RetryOptions;
import com.azure.core.util.BinaryData;
import com.datagami.rentaxis.core.config.AzureOpenAIConfig;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.List;

/**
 * The plan request against the organisation's own Azure OpenAI resource — the same
 * endpoint and key as cheque OCR, on {@link AzureOpenAIConfig#effectiveImportFormatDeployment()}.
 * Temperature 0 and strict structured output, so the answer is the schema's shape.
 *
 * <p>Logs the deployment, sizes and failure class only — never the prompt or the answer,
 * which carry the tenant's data.</p>
 *
 * <p><b>Its own client, not cheque OCR's.</b> A plan is one long call (up to 8,000
 * output tokens), so it gets an explicit response timeout and at most one retry, by
 * the SDK and nowhere else: {@value #MAX_ATTEMPTS} attempts in all. A manual retry loop
 * on top of the SDK's default three retries had compounded into up to twelve calls per
 * click. Cheque OCR keeps the shared client and its behaviour unchanged.</p>
 */
@Slf4j
public class AzureOpenAIImportPlanClient implements ImportPlanClient {

    static final int MAX_OUTPUT_TOKENS = 8000;
    /** The first call plus one SDK retry (429, 5xx, I/O); nothing here retries on top. */
    static final int MAX_ATTEMPTS = 2;
    /** Long enough for a full plan to be written; past it the user is told to try again. */
    public static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(120);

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
        try {
            return client.getChatCompletions(deployment, options);
        } catch (RuntimeException e) {
            boolean rateLimited = e instanceof HttpResponseException h
                    && h.getResponse() != null && h.getResponse().getStatusCode() == 429;
            log.warn("AI import format call failed: deployment={}, error={}", deployment, e.getClass().getSimpleName());
            throw new AiFormatException(AiFormatException.Reason.AI_FAILED, rateLimited
                    ? "The AI service is busy. Try again in a minute."
                    : "The AI service could not be reached. Try again.", e);
        }
    }

    /**
     * The import formatter's own client: same endpoint and key as cheque OCR, at most
     * {@link #MAX_ATTEMPTS} attempts. {@code httpClient} carries the response timeout
     * (see {@code AzureOpenAIClientConfig}); a test passes a fake one.
     */
    public static OpenAIClient buildClient(AzureOpenAIConfig cfg, HttpClient httpClient) {
        return new OpenAIClientBuilder()
                .endpoint(cfg.getEndpoint())
                .credential(new AzureKeyCredential(cfg.getApiKey()))
                .serviceVersion(serviceVersion(cfg.getApiVersion()))
                .httpClient(httpClient)
                .retryOptions(new RetryOptions(new ExponentialBackoffOptions()
                        .setMaxRetries(MAX_ATTEMPTS - 1)
                        .setBaseDelay(Duration.ofSeconds(1))
                        .setMaxDelay(Duration.ofSeconds(5))))
                .buildClient();
    }

    private static OpenAIServiceVersion serviceVersion(String v) {
        if (v != null) {
            for (OpenAIServiceVersion sv : OpenAIServiceVersion.values()) {
                if (sv.getVersion().equals(v)) return sv;
            }
        }
        return OpenAIServiceVersion.getLatest();
    }
}
