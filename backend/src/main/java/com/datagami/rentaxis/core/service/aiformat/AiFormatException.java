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
        AI_FAILED(502);

        private final int status;

        Reason(int status) {
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    public static final String NOT_CONFIGURED_MESSAGE = "AI formatting is not configured";

    private final Reason reason;

    public AiFormatException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public AiFormatException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }

    public static AiFormatException badFile(String message) {
        return new AiFormatException(Reason.BAD_FILE, message);
    }

    public static AiFormatException unmappable(String message) {
        return new AiFormatException(Reason.UNMAPPABLE, message);
    }

    public static AiFormatException notConfigured() {
        return new AiFormatException(Reason.NOT_CONFIGURED, NOT_CONFIGURED_MESSAGE);
    }
}
