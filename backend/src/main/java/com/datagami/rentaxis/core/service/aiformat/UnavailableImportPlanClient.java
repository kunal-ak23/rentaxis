package com.datagami.rentaxis.core.service.aiformat;

/** The client when Azure OpenAI is not configured, mirroring {@code UnavailableChequeExtractor}. */
public class UnavailableImportPlanClient implements ImportPlanClient {

    @Override
    public boolean isAvailable() {
        return false;
    }

    @Override
    public String requestPlan(String systemPrompt, String userMessage, String jsonSchema) {
        throw AiFormatException.notConfigured();
    }
}
