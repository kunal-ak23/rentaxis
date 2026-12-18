package com.datagami.rentaxis.core.service.aiformat;

/**
 * A request the AI formatter will not (or cannot) complete, with the HTTP status it
 * means and one sentence safe to show the user. The message never carries file
 * contents or a provider's raw error.
 */
public class AiFormatException extends RuntimeException {

    public enum Reason {
        /** The upload itself: wrong type, too big, too many rows, unreadable. 400. */
        BAD_FILE(400),
        /** The model could not describe the file as a mapping, or returned nothing usable. 422. */
        UNMAPPABLE(422),
        /** Azure OpenAI is not configured on this server. 503. */
        NOT_CONFIGURED(503),
        /** The model call itself failed (timeout, rate limit, outage). 502. */
        AI_FAILED(502),
        /** Every slot for a model call is taken; try again shortly. 429. */
        BUSY(429);

        private final int status;

        Reason(int status) {
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    public static final String NOT_CONFIGURED_MESSAGE = "AI formatting is not configured";
    public static final String BUSY_MESSAGE = "AI formatting is busy with other files; try again in a minute";

    private final Reason reason;
    /**
     * The code the message itself is translated by (e.g. {@code import.workbookUnreadable}
     * from {@code WorkbookGuard}), or null when the message is English only.
     */
    private final String detailCode;

    public AiFormatException(Reason reason, String message) {
        this(reason, message, (String) null);
    }

    public AiFormatException(Reason reason, String message, String detailCode) {
        super(message);
        this.reason = reason;
        this.detailCode = detailCode;
    }

    public AiFormatException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
        this.detailCode = null;
    }

    public Reason reason() {
        return reason;
    }

    public String detailCode() {
        return detailCode;
    }

    public static AiFormatException badFile(String message) {
        return new AiFormatException(Reason.BAD_FILE, message);
    }

    /** A bad file whose sentence has its own code, so the screen can show it in the viewer's language. */
    public static AiFormatException badFile(String message, String detailCode) {
        return new AiFormatException(Reason.BAD_FILE, message, detailCode);
    }

    public static AiFormatException unmappable(String message) {
        return new AiFormatException(Reason.UNMAPPABLE, message);
    }

    public static AiFormatException notConfigured() {
        return new AiFormatException(Reason.NOT_CONFIGURED, NOT_CONFIGURED_MESSAGE);
    }

    public static AiFormatException busy() {
        return new AiFormatException(Reason.BUSY, BUSY_MESSAGE);
    }
}
