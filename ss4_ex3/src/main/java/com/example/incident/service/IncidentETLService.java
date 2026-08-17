package com.example.incident.service;

import com.example.incident.dto.IncidentExtraction;
import com.example.incident.entity.IncidentReport;
import com.example.incident.exception.IncidentExtractionException;
import com.example.incident.exception.IncidentValidationException;
import com.example.incident.model.Urgency;
import com.example.incident.repository.IncidentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Service thực hiện quy trình ETL trích xuất thông tin sự cố từ tin nhắn tài xế bằng LLM,
 * áp dụng cơ chế làm sạch dữ liệu AI và phòng vệ nhiều lớp (Defensive Validation).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class IncidentETLService {

    private final ChatModel chatModel;
    private final IncidentRepository repository;

    /**
     * Quy trình ETL xử lý tin nhắn sự cố.
     *
     * @param rawMessage Tin nhắn thô từ tài xế.
     * @return Báo cáo sự cố đã được lưu vào database.
     * @throws IncidentExtractionException Khi lỗi gọi LLM hoặc parse JSON.
     * @throws IncidentValidationException Khi dữ liệu trích xuất không hợp lệ nghiệp vụ.
     */
    @Transactional
    public IncidentReport processReport(String rawMessage) {
        log.info("Starting incident ETL processing");

        // 1. Tạo converter để định hình cấu trúc JSON mong muốn
        BeanOutputConverter<IncidentExtraction> converter =
                new BeanOutputConverter<>(IncidentExtraction.class);
        String formatInstructions = converter.getFormatInstructions();

        // 2. Tạo prompt gửi tới LLM
        Prompt prompt = new Prompt(
                "Phân tích tin nhắn sự cố sau:\n"
                + rawMessage
                + "\n\n"
                + formatInstructions
        );

        String rawResponse;
        try {
            // Gọi LLM lấy kết quả thô
            rawResponse = chatModel.call(prompt)
                    .getResult()
                    .getOutput()
                    .getContent();
            
            if (rawResponse != null) {
                log.debug("AI response received, length={}", rawResponse.length());
            }
        } catch (Exception e) {
            log.error("Failed to communicate with LLM API", e);
            throw new IncidentExtractionException("Lỗi khi kết nối với mô hình AI", e);
        }

        // 3. Làm sạch phản hồi từ AI (xử lý Markdown code blocks, khoảng trắng thừa...)
        String cleanedResponse = cleanAiResponse(rawResponse);

        // 4. Parse JSON sang DTO
        IncidentExtraction dto;
        try {
            dto = converter.convert(cleanedResponse);
            if (dto == null) {
                throw new IncidentExtractionException("Converter returned null DTO");
            }
            log.info("AI extraction parsed successfully: orderCode={}, licensePlate={}, urgency={}",
                    dto.orderCode(), dto.licensePlate(), dto.urgency());
        } catch (Exception e) {
            log.error("Failed to parse cleaned AI response to DTO. Raw: '{}', Cleaned: '{}'", 
                    rawResponse, cleanedResponse, e);
            throw new IncidentExtractionException("Lỗi khi chuyển đổi dữ liệu AI sang đối tượng Java", e);
        }

        // 5. Phòng vệ & Kiểm tra tính hợp lệ của dữ liệu (Defensive Validation)
        try {
            validateExtraction(dto);
            log.info("Defensive validation passed");
        } catch (IncidentValidationException e) {
            log.warn("Defensive validation failed: {}", e.getMessage());
            throw e; // Rethrow để kích hoạt rollback transaction
        }

        // 6. Map DTO sang Entity
        IncidentReport entity = mapToEntity(dto);

        // 7. Lưu xuống database
        try {
            IncidentReport savedReport = repository.save(entity);
            log.info("Incident report saved successfully: id={}", savedReport.getId());
            return savedReport;
        } catch (Exception e) {
            log.error("Failed to save incident report to database: orderCode={}", entity.getOrderCode(), e);
            throw e; // Rethrow để kích hoạt rollback transaction
        }
    }

    /**
     * Helper method làm sạch phản hồi từ LLM.
     * Loại bỏ các ký tự Markdown code block ```json ... ``` hoặc ``` ... ```, trim khoảng trắng.
     */
    private String cleanAiResponse(String response) {
        if (response == null || response.trim().isEmpty()) {
            log.error("AI response is null or empty");
            throw new IncidentExtractionException("Phản hồi từ AI trống hoặc null");
        }

        String cleaned = response.trim();

        // 1. Dùng Regex xóa markdown code block dạng ```json ... ``` hoặc ``` ... ``` ở đầu/cuối
        // (?s) bật chế độ DOTALL giúp dấu chấm khớp với cả ký tự xuống dòng
        cleaned = cleaned.replaceAll("(?s)^```(?:json)?\\s*|\\s*```$", "").trim();

        // 2. Phòng hờ trường hợp LLM trả văn bản hội thoại kèm block JSON ở giữa
        if (!cleaned.startsWith("{") || !cleaned.endsWith("}")) {
            int firstBrace = cleaned.indexOf('{');
            int lastBrace = cleaned.lastIndexOf('}');
            if (firstBrace != -1 && lastBrace != -1 && firstBrace < lastBrace) {
                cleaned = cleaned.substring(firstBrace, lastBrace + 1).trim();
            } else {
                log.error("Cleaned response does not contain a valid JSON object structure. Content: '{}'", cleaned);
                throw new IncidentExtractionException("Không tìm thấy cấu trúc JSON hợp lệ trong phản hồi của AI");
            }
        }

        return cleaned;
    }

    /**
     * Helper method thực hiện phòng vệ bằng cách kiểm tra nghiệp vụ của dữ liệu trích xuất.
     */
    private void validateExtraction(IncidentExtraction dto) {
        // 1. Validate orderCode
        String orderCode = dto.orderCode();
        if (orderCode == null || orderCode.trim().isEmpty()) {
            throw new IncidentValidationException("Mã đơn hàng (orderCode) không được để trống");
        }
        orderCode = orderCode.trim();
        // Regex kiểm tra mã đơn hàng: chỉ cho phép chữ, số, gạch ngang, dài từ 3-50 kí tự (ví dụ: ORD-001, ORDER-2026-001)
        String orderCodeRegex = "^[A-Za-z0-9-]{3,50}$";
        if (!orderCode.matches(orderCodeRegex)) {
            throw new IncidentValidationException("Mã đơn hàng không đúng định dạng (chỉ gồm ký tự alphanumeric và '-', dài từ 3-50 ký tự)");
        }

        // 2. Validate licensePlate
        String licensePlate = dto.licensePlate();
        if (licensePlate == null || licensePlate.trim().isEmpty()) {
            throw new IncidentValidationException("Biển số xe (licensePlate) không được để trống");
        }
        licensePlate = licensePlate.trim().toUpperCase();
        // Không chấp nhận các giá trị placeholder từ AI
        if ("UNKNOWN".equals(licensePlate) || "N/A".equals(licensePlate) || "NA".equals(licensePlate)) {
            throw new IncidentValidationException("Biển số xe chứa giá trị mặc định/không xác định (N/A, UNKNOWN)");
        }
        // Regex kiểm tra biển số xe Việt Nam dạng 5 số mới (ví dụ: 29A-123.45, 30F-123.45)
        // Giải thích regex:
        // - ^[0-9]{2}: 2 chữ số mã tỉnh thành (ví dụ: 29, 30, 51)
        // - [A-Z]{1,2}: 1 hoặc 2 chữ cái hoa phân loại dòng xe (ví dụ: A, F, H, LD)
        // - -: dấu gạch ngang phân cách
        // - [0-9]{3}: 3 số đầu
        // - \\.: dấu chấm phân cách
        // - [0-9]{2}$: 2 số cuối
        String licensePlateRegex = "^[0-9]{2}[A-Z]{1,2}-[0-9]{3}\\.[0-9]{2}$";
        if (!licensePlate.matches(licensePlateRegex)) {
            throw new IncidentValidationException("Biển số xe không đúng định dạng Việt Nam (ví dụ hợp lệ: 29A-123.45)");
        }

        // 3. Validate urgency
        String urgencyStr = dto.urgency();
        if (urgencyStr == null || urgencyStr.trim().isEmpty()) {
            throw new IncidentValidationException("Mức độ khẩn cấp (urgency) không được để trống");
        }
        urgencyStr = urgencyStr.trim().toUpperCase();
        try {
            Urgency.valueOf(urgencyStr);
        } catch (IllegalArgumentException e) {
            throw new IncidentValidationException("Mức độ khẩn cấp '" + urgencyStr + "' không hợp lệ. Chỉ chấp nhận: LOW, MEDIUM, HIGH, CRITICAL");
        }

        // 4. Validate incidentType
        String incidentType = dto.incidentType();
        if (incidentType == null || incidentType.trim().isEmpty()) {
            throw new IncidentValidationException("Loại sự cố (incidentType) không được để trống");
        }
        incidentType = incidentType.trim();
        if (incidentType.length() < 3 || incidentType.length() > 50) {
            throw new IncidentValidationException("Loại sự cố có độ dài không hợp lệ (từ 3 đến 50 ký tự)");
        }
    }

    /**
     * Helper method chuyển đổi DTO sang Entity.
     */
    private IncidentReport mapToEntity(IncidentExtraction dto) {
        IncidentReport entity = new IncidentReport();
        entity.setOrderCode(dto.orderCode().trim());
        entity.setLicensePlate(dto.licensePlate().trim().toUpperCase());
        entity.setIncidentType(dto.incidentType().trim().toUpperCase());
        entity.setUrgency(Urgency.valueOf(dto.urgency().trim().toUpperCase()));
        return entity;
    }
}
