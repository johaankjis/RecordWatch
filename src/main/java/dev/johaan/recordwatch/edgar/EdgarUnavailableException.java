package dev.johaan.recordwatch.edgar;

public class EdgarUnavailableException extends RuntimeException {
    public EdgarUnavailableException(String message) {
        super(message);
    }

    public EdgarUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
