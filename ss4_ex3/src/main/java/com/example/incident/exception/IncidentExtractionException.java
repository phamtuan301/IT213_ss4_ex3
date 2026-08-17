package com.example.incident.exception;

/**
 * Exception xảy ra khi không thể gọi LLM, làm sạch dữ liệu AI hoặc parse JSON sang DTO.
 */
public class IncidentExtractionException extends RuntimeException {
    public IncidentExtractionException(String message) {
        super(message);
    }

    public IncidentExtractionException(String message, Throwable cause) {
        super(message, cause);
    }
}
