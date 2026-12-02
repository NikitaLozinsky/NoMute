package ru.nomute.server.controller;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import ru.nomute.server.service.HubApiException;

import java.util.Map;

/**
 * Formats {@link HubApiException} responses with the {"detail": "..."} schema expected by Web and Android clients.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(HubApiException.class)
    public ResponseEntity<Map<String, String>> handleHubApiException(HubApiException ex) {
        String detail = ex.getMessage() == null || ex.getMessage().isBlank()
                ? ex.status().getReasonPhrase()
                : ex.getMessage();
        return ResponseEntity.status(ex.status())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("detail", detail));
    }
}
