package ru.nomute.server.service;

import org.springframework.http.HttpStatus;

/**
 * HTTP exception serialized with FastAPI-compatible {@code {"detail": "..."}} payload.
 */
public class HubApiException extends RuntimeException {

    private final HttpStatus status;

    public HubApiException(HttpStatus status, String detail) {
        super(detail);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
