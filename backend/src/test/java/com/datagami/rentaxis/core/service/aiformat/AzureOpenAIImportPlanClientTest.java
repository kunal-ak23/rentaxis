package com.datagami.rentaxis.core.service.aiformat;

import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpHeaders;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.datagami.rentaxis.core.config.AzureOpenAIConfig;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The AI_FAILED path through the real SDK pipeline with a fake transport: a failing
 * model is one clean error after {@value AzureOpenAIImportPlanClient#MAX_ATTEMPTS}
 * attempts in all — the SDK's single retry and nothing on top (PR #525 review: a manual
 * 429 loop over the SDK's default retries had compounded to a dozen calls per click).
 */
class AzureOpenAIImportPlanClientTest {

    /** Answers every request with {@code status}; counts them. */
    static final class FailingTransport implements HttpClient {
        final int status;
        final AtomicInteger requests = new AtomicInteger();

        FailingTransport(int status) {
            this.status = status;
        }

        @Override
        public Mono<HttpResponse> send(HttpRequest request) {
            requests.incrementAndGet();
            return Mono.just(new Reply(request, status));
        }
    }

    static final class Reply extends HttpResponse {
        private final int status;
        private final byte[] body = "{\"error\":{\"code\":\"x\",\"message\":\"no\"}}".getBytes(StandardCharsets.UTF_8);
        private final HttpHeaders headers = new HttpHeaders().set("Content-Type", "application/json");

        Reply(HttpRequest request, int status) {
            super(request);
            this.status = status;
        }

        @Override public int getStatusCode() { return status; }
        @Override public String getHeaderValue(String name) { return headers.getValue(name); }
        @Override public HttpHeaders getHeaders() { return headers; }
        @Override public Flux<ByteBuffer> getBody() { return Flux.just(ByteBuffer.wrap(body)); }
        @Override public Mono<byte[]> getBodyAsByteArray() { return Mono.just(body); }
        @Override public Mono<String> getBodyAsString() { return Mono.just(new String(body, StandardCharsets.UTF_8)); }
        @Override public Mono<String> getBodyAsString(Charset charset) { return Mono.just(new String(body, charset)); }
    }

    private static AzureOpenAIConfig config() {
        AzureOpenAIConfig cfg = new AzureOpenAIConfig();
        cfg.setEndpoint("https://example.invalid");
        cfg.setApiKey("test-key");
        return cfg;
    }

    private static AiFormatException failWith(FailingTransport transport) {
        AzureOpenAIConfig cfg = config();
        var client = new AzureOpenAIImportPlanClient(AzureOpenAIImportPlanClient.buildClient(cfg, transport), cfg);
        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                () -> client.requestPlan("system", "user", "{\"type\":\"object\"}"));
        assertThat(thrown).isInstanceOf(AiFormatException.class);
        return (AiFormatException) thrown;
    }

    @Test
    void aRateLimitIsOneCleanErrorAfterTwoAttempts() {
        FailingTransport transport = new FailingTransport(429);
        AiFormatException e = failWith(transport);
        assertThat(e.reason()).isEqualTo(AiFormatException.Reason.AI_FAILED);
        assertThat(e.getMessage()).isEqualTo("The AI service is busy. Try again in a minute.");
        assertThat(transport.requests.get()).isEqualTo(AzureOpenAIImportPlanClient.MAX_ATTEMPTS).isEqualTo(2);
    }

    @Test
    void anOutageIsOneCleanErrorAfterTwoAttempts() {
        FailingTransport transport = new FailingTransport(503);
        AiFormatException e = failWith(transport);
        assertThat(e.reason()).isEqualTo(AiFormatException.Reason.AI_FAILED);
        assertThat(e.getMessage()).isEqualTo("The AI service could not be reached. Try again.");
        assertThat(transport.requests.get()).isEqualTo(2);
    }

    @Test
    void aRefusalIsNotRetriedAtAll() {
        FailingTransport transport = new FailingTransport(400);
        assertThat(failWith(transport).reason()).isEqualTo(AiFormatException.Reason.AI_FAILED);
        assertThat(transport.requests.get()).isEqualTo(1);
    }
}
