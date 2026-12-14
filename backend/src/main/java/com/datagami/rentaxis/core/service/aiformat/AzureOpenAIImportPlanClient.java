package com.datagami.rentaxis.core.service.aiformat;

import com.azure.ai.openai.OpenAIClient;
import com.azure.ai.openai.OpenAIClientBuilder;
import com.azure.ai.openai.OpenAIServiceVersion;
import com.azure.ai.openai.models.ChatChoice;
import com.azure.ai.openai.models.ChatCompletions;
import com.azure.ai.openai.models.ChatCompletionsJsonSchemaResponseFormat;
import com.azure.ai.openai.models.ChatCompletionsJsonSchemaResponseFormatJsonSchema;
import com.azure.ai.openai.models.ChatCompletionsOptions;
import com.azure.ai.openai.models.ChatRequestMessage;
import com.azure.ai.openai.models.ChatRequestSystemMessage;
import com.azure.ai.openai.models.ChatRequestUserMessage;
import com.azure.ai.openai.models.CompletionsFinishReason;
import com.azure.ai.openai.models.CompletionsUsage;
import com.azure.core.credential.AzureKeyCredential;
import com.azure.core.exception.HttpResponseException;
import com.azure.core.http.HttpClient;
import com.azure.core.http.policy.ExponentialBackoffOptions;
import com.azure.core.http.policy.RetryOptions;
import com.azure.core.models.ResponseError;
import com.azure.core.util.BinaryData;
import com.datagami.rentaxis.core.config.AzureOpenAIConfig;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * The plan request against the organisation's own Azure OpenAI resource — the same
 * endpoint and key as cheque OCR, on {@link AzureOpenAIConfig#effectiveImportFormatDeployment()}.
 * Temperature 0 and strict structured output, so the answer is the schema's shape.
 *
 * <p>Logs the deployment, sizes, token counts and, on failure, the HTTP status and the
 * service's error code only — never the prompt, the answer or an error body, which can
 * carry the tenant's data.</p>
 *
 * <p><b>Output budget.</b> A plan is a column mapping, never the rows, so its size
 * follows the target schema and the file's layout, not the file's length. It is still not
 * small: the strict schema makes the model spell out eleven fields for every mapped
 * column, and a two-building handover file (properties, units, leases and cheques per
 * building, original and replacement cheque blocks) comes to about 4,000 tokens
 * (estimated from the synthetic fixture's plan). The 326-398-character answers in the
 * production logs were refusals, not plans. So the cap stays at {@value #MAX_OUTPUT_TOKENS}:
 * lower would cut real plans off. Azure counts {@code max_tokens} against the
 * deployment's tokens-per-minute quota on every request; the log line carries the
 * estimated prompt tokens and the cap so a 429 can be read against the quota. A plan cut
 * off by the cap is refused with its own sentence rather than as an unreadable answer.</p>
 *
 * <p><b>Its own client, not cheque OCR's.</b> A plan is one long call, so it gets an
 * explicit response timeout and at most one retry, by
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
        int estimatedPromptTokens = estimateTokens(systemPrompt) + estimateTokens(userMessage)
                + estimateTokens(jsonSchema);
        long started = System.nanoTime();
        ChatCompletions completions = call(deployment, options, userMessage.length(), estimatedPromptTokens);
        if (completions == null || completions.getChoices() == null || completions.getChoices().isEmpty()
                || completions.getChoices().get(0).getMessage() == null) {
            throw new AiFormatException(AiFormatException.Reason.AI_FAILED, "The AI returned no answer. Try again.");
        }
        ChatChoice choice = completions.getChoices().get(0);
        String content = choice.getMessage().getContent();
        CompletionsUsage usage = completions.getUsage();
        log.info("AI import format plan: deployment={}, promptChars={}, estPromptTokens={}, promptTokens={},"
                        + " answerChars={}, answerTokens={}, maxTokens={}, finish={}, ms={}",
                deployment, userMessage.length(), estimatedPromptTokens,
                usage == null ? -1 : usage.getPromptTokens(), content == null ? 0 : content.length(),
                usage == null ? -1 : usage.getCompletionTokens(), MAX_OUTPUT_TOKENS, choice.getFinishReason(),
                (System.nanoTime() - started) / 1_000_000);
        if (CompletionsFinishReason.TOKEN_LIMIT_REACHED.equals(choice.getFinishReason())) {
            throw new AiFormatException(AiFormatException.Reason.AI_FAILED,
                    "The AI's plan for this file was too long to finish. Remove sheets that are not part of the"
                            + " portfolio (summaries, duplicates) and try again.");
        }
        return content;
    }

    private ChatCompletions call(String deployment, ChatCompletionsOptions options, int promptChars,
                                 int estimatedPromptTokens) {
        try {
            return client.getChatCompletions(deployment, options);
        } catch (RuntimeException e) {
            int status = e instanceof HttpResponseException h && h.getResponse() != null
                    ? h.getResponse().getStatusCode() : -1;
            log.warn("AI import format call failed: deployment={}, error={}, status={}, code={}, retryAfter={},"
                            + " promptChars={}, estPromptTokens={}, maxTokens={}",
                    deployment, e.getClass().getSimpleName(), status, errorCode(e), retryAfter(e),
                    promptChars, estimatedPromptTokens, MAX_OUTPUT_TOKENS);
            throw new AiFormatException(AiFormatException.Reason.AI_FAILED, status == 429
                    ? "The AI service is busy. Try again in a minute."
                    : "The AI service could not be reached. Try again.", e);
        }
    }

    /**
     * A rough token count for logs: about three characters a token for this JSON-heavy,
     * digit-heavy text (English prose runs nearer four). An over-estimate on purpose.
     */
    static int estimateTokens(String s) {
        return s == null ? 0 : (s.length() + 2) / 3;
    }

    /**
     * The service's error code ({@code 429}, {@code content_filter}, {@code context_length_exceeded} ...)
     * and nothing else from the error: its message and the body can quote the request.
     */
    static String errorCode(Throwable e) {
        if (!(e instanceof HttpResponseException h)) return "";
        Object v = h.getValue();
        String code = null;
        if (v instanceof ResponseError re) {
            code = re.getCode();
        } else if (v instanceof Map<?, ?> m) {
            Object inner = m.get("error") instanceof Map<?, ?> em ? em.get("code") : m.get("code");
            code = inner == null ? null : String.valueOf(inner);
        } else if (v instanceof BinaryData || v instanceof String) {
            // Parsed for its code alone; nothing else of the body is kept.
            try {
                var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(v.toString());
                var c = node.path("error").path("code");
                if (c.isMissingNode() || c.isNull()) c = node.path("code");
                if (!c.isMissingNode() && !c.isNull()) code = c.asText();
            } catch (Exception ignored) {
                // not JSON: no code
            }
        }
        if (code == null && h.getResponse() != null) code = h.getResponse().getHeaderValue("x-ms-error-code");
        if (code == null) return "";
        String safe = code.replaceAll("[^A-Za-z0-9_.-]", "");
        return safe.length() > 60 ? safe.substring(0, 60) : safe;
    }

    /** Seconds the service asked us to wait (Retry-After), or "" when it did not say. */
    static String retryAfter(Throwable e) {
        if (!(e instanceof HttpResponseException h) || h.getResponse() == null) return "";
        String v = h.getResponse().getHeaderValue("retry-after");
        return v == null ? "" : v.replaceAll("[^0-9.]", "");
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
