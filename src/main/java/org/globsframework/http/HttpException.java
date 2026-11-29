package org.globsframework.http;

/**
 * Thrown by a handler (or failing its future) to answer an error status with a reason phrase:
 * {@code throw new HttpException(404, "no such book")}. For a JSON error body, throw
 * {@link HttpExceptionWithContent}.
 */
public class HttpException extends RuntimeException {
    protected final int code;
    private final String originalMessage;

    public HttpException(int code, String originalMessage) {
        super();
        this.code = code;
        this.originalMessage = originalMessage;
    }

    public int getCode() {
        return code;
    }

    public String getOriginalMessage() {
        return originalMessage;
    }

    public String getMessage() {
        return code + " : " + getOriginalMessage();
    }
}
