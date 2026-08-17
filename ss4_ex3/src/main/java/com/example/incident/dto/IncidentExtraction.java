package com.example.incident.dto;

/**
 * Record DTO biểu diễn dữ liệu trích xuất sự cố từ LLM.
 */
public record IncidentExtraction(
    String orderCode,
    String licensePlate,
    String incidentType,
    String urgency
) {}
