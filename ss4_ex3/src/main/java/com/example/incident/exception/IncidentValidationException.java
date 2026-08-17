package com.example.incident.exception;

/**
 * Exception xảy ra khi dữ liệu trích xuất không vượt qua được lớp phòng thủ business validation.
 */
public class IncidentValidationException extends RuntimeException {
    public IncidentValidationException(String message) {
        super(message);
    }
}
