package com.datagami.rentaxis.core.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConfigurationProperties(prefix = "azure.openai")
public class AzureOpenAIConfig {
    private String endpoint = "";
    private String apiKey = "";
    private String deployment = "gpt-4o";
    private String apiVersion = "2024-10-21";
    /**
     * The deployment the "AI formats any spreadsheet" import uses. Blank falls back to
     * {@link #deployment} (the cheque-OCR one), so an organisation that already reads
     * cheques needs no new setting; a separate value lets the text-only mapping call
     * run on a cheaper or larger-context model without touching cheque OCR.
     */
    private String importFormatDeployment = "";

    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getDeployment() {
        return deployment;
    }

    public void setDeployment(String deployment) {
        this.deployment = deployment;
    }

    public String getApiVersion() {
        return apiVersion;
    }

    public void setApiVersion(String apiVersion) {
        this.apiVersion = apiVersion;
    }

    public String getImportFormatDeployment() {
        return importFormatDeployment;
    }

    public void setImportFormatDeployment(String importFormatDeployment) {
        this.importFormatDeployment = importFormatDeployment;
    }

    /** The import-format deployment, or the cheque deployment when none is set. */
    public String effectiveImportFormatDeployment() {
        return importFormatDeployment != null && !importFormatDeployment.isBlank()
                ? importFormatDeployment.trim()
                : deployment;
    }

    public boolean isConfigured() {
        return endpoint != null && !endpoint.isBlank()
                && apiKey != null && !apiKey.isBlank();
    }
}
