package dev.johaan.recordwatch.api;

import dev.johaan.recordwatch.edgar.EdgarCompanyNotFoundException;
import dev.johaan.recordwatch.edgar.EdgarUnavailableException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class EdgarProblemAdvice {
    @ExceptionHandler(EdgarUnavailableException.class)
    ProblemDetail unavailable() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "SEC EDGAR is temporarily unavailable.");
    }

    @ExceptionHandler(EdgarCompanyNotFoundException.class)
    ProblemDetail issuerNotFound(EdgarCompanyNotFoundException exception) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, exception.getMessage());
    }
}
