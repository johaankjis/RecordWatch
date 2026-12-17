package dev.johaan.recordwatch.api;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public class ApiException extends ResponseStatusException {
    public ApiException(HttpStatus status, String detail) {
        super(status, detail);
    }
}
