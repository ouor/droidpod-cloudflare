package me.hyunseob.droidpod.browser;

/**
 * A browser operation that was refused or failed. The message is for the
 * agent and the logs, so it never holds an address, page text or typed text.
 */
public final class BrowserException extends Exception {
    private static final long serialVersionUID = 1L;

    /** What is known about delivery, as the phone tools report it. */
    public enum Outcome {
        /** Refused before anything reached the page. */
        NOT_SENT,
        /** The input may have reached the page: look before trying again. */
        UNKNOWN,
        /** A read or a navigation that did not work, where delivery is no question. */
        FAILED
    }

    public final Outcome outcome;
    /** A fixed word from this package, never page or caller content. */
    public final String code;

    private BrowserException(Outcome outcome, String code, String message) {
        super(message);
        this.outcome = outcome;
        this.code = code;
    }

    public static BrowserException notSent(String code, String message) {
        return new BrowserException(Outcome.NOT_SENT, code, message);
    }

    public static BrowserException unknown(String code, String message) {
        return new BrowserException(Outcome.UNKNOWN, code, message);
    }

    public static BrowserException failed(String code, String message) {
        return new BrowserException(Outcome.FAILED, code, message);
    }
}
