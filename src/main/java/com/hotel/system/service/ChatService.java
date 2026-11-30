package com.hotel.system.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hotel.system.entity.AppliedPeriod;
import com.hotel.system.entity.Bill;
import com.hotel.system.entity.Payment;
import com.hotel.system.entity.PriceRate;
import com.hotel.system.entity.Rental;
import com.hotel.system.entity.RentalDetail;
import com.hotel.system.entity.RoomType;
import com.hotel.system.entity.TierCustomer;
import com.hotel.system.entity.TierHistory;
import com.hotel.system.entity.Users;
import com.hotel.system.entity.enums.BillType;
import com.hotel.system.entity.enums.Role;
import com.hotel.system.entity.enums.ServiceStatus;
import com.hotel.system.repository.AppliedPeriodRepository;
import com.hotel.system.repository.BillRepository;
import com.hotel.system.repository.PaymentRepository;
import com.hotel.system.repository.RentalRepository;
import com.hotel.system.repository.RoomTypeRepository;
import com.hotel.system.repository.ServiceRepository;
import com.hotel.system.repository.TierCustomerRepository;
import com.hotel.system.repository.TierHistoryRepository;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class ChatService {

    private static final String SESSION_HISTORY_KEY = "ITHOTEL_CHAT_HISTORY";
    private static final int MAX_HISTORY_TURNS = 6;
    private static final int MAX_MESSAGE_LENGTH = 500;
    private static final int MAX_REQUESTS_PER_MINUTE = 12;
    private static final long RATE_LIMIT_WINDOW_MS = 60_000L;
    private static final DateTimeFormatter DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
    private static final DecimalFormat MONEY_FORMAT = new DecimalFormat("#,##0");

    private final ServiceRepository serviceRepository;
    private final RentalRepository rentalRepository;
    private final BillRepository billRepository;
    private final PaymentRepository paymentRepository;
    private final RoomTypeRepository roomTypeRepository;
    private final AppliedPeriodRepository appliedPeriodRepository;
    private final TierCustomerRepository tierCustomerRepository;
    private final TierHistoryRepository tierHistoryRepository;

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;

    @Value("${gemini.api.key:}")
    private String geminiApiKey;

    @Value("${gemini.model:gemini-2.5-flash}")
    private String geminiModel;

    @Value("${gemini.api.url:https://generativelanguage.googleapis.com/v1beta/models}")
    private String geminiApiUrl;

    private final Map<String, List<Long>> requestTimestampsByUser = new ConcurrentHashMap<>();

    public ChatService(ServiceRepository serviceRepository,
                       RentalRepository rentalRepository,
                       BillRepository billRepository,
                       PaymentRepository paymentRepository,
                       RoomTypeRepository roomTypeRepository,
                       AppliedPeriodRepository appliedPeriodRepository,
                       TierCustomerRepository tierCustomerRepository,
                       TierHistoryRepository tierHistoryRepository) {
        this.serviceRepository = serviceRepository;
        this.rentalRepository = rentalRepository;
        this.billRepository = billRepository;
        this.paymentRepository = paymentRepository;
        this.roomTypeRepository = roomTypeRepository;
        this.appliedPeriodRepository = appliedPeriodRepository;
        this.tierCustomerRepository = tierCustomerRepository;
        this.tierHistoryRepository = tierHistoryRepository;
        this.restTemplate = new RestTemplate();
        this.objectMapper = new ObjectMapper();
    }

    public void clearHistory(HttpSession session) {
        if (session != null) {
            session.removeAttribute(SESSION_HISTORY_KEY);
        }
    }

    public String reply(String message, Users currentUser, HttpSession session) {
        String normalizedMessage = normalizeMessage(message);

        if (normalizedMessage == null || normalizedMessage.isBlank()) {
            return "Bạn hãy nhập câu hỏi cụ thể, ví dụ: bảng giá phòng giờ & đêm, dịch vụ tại phòng, chính sách cọc hoặc đơn đặt gần nhất.";
        }

        if (normalizedMessage.length() > MAX_MESSAGE_LENGTH) {
            return "Câu hỏi hơi dài. Bạn vui lòng rút gọn trong khoảng 500 ký tự để mình hỗ trợ chính xác hơn nhé.";
        }

        if (!isAllowed(normalizedMessage)) {
            return """
                    Mình là trợ lý tư vấn thông tin của ITHotel nên không thể thực hiện thao tác nghiệp vụ thay bạn (đặt hộ, hủy hộ, hoàn tiền hay chạy lệnh hệ thống).
                    Bạn có thể thao tác trực tiếp trên trang Đặt phòng / Hồ sơ cá nhân hoặc hỏi mình về bảng giá, quy định và hướng dẫn từng bước nhé!
                    """.trim();
        }

        String rateLimitKey = resolveRateLimitKey(currentUser, session);
        if (!tryAcquire(rateLimitKey)) {
            return "Bạn gửi tin nhắn hơi nhanh. Vui lòng đợi vài giây rồi thử lại nhé.";
        }

        List<ChatTurn> history = getSessionHistory(session);

        // Ưu tiên Gemini (có ngữ cảnh CSDL thực tế + lịch sử hội thoại nhiều lượt) nếu đã cấu hình khóa API
        try {
            String context = buildContext(currentUser);
            String aiReply = callGemini(normalizedMessage, context, history);
            if (aiReply != null && !aiReply.isBlank()) {
                String cleaned = cleanupAiReply(aiReply);
                appendSessionTurn(session, normalizedMessage, cleaned);
                return cleaned;
            }
        } catch (Exception ignored) {
        }

        // Chế độ Rule-based thông minh khi không có kết nối Gemini hoặc hết hạn mức API
        String ruleBased = tryRuleBasedReply(normalizedMessage, currentUser);
        if (ruleBased != null && !ruleBased.isBlank()) {
            appendSessionTurn(session, normalizedMessage, ruleBased);
            return ruleBased;
        }

        String fallback = fallbackReply(normalizedMessage, currentUser);
        appendSessionTurn(session, normalizedMessage, fallback);
        return fallback;
    }

    private record ChatTurn(String role, String text) implements java.io.Serializable {}

    @SuppressWarnings("unchecked")
    private List<ChatTurn> getSessionHistory(HttpSession session) {
        if (session == null) return List.of();
        Object raw = session.getAttribute(SESSION_HISTORY_KEY);
        if (raw instanceof List<?> list) {
            return new ArrayList<>((List<ChatTurn>) list);
        }
        return new ArrayList<>();
    }

    private void appendSessionTurn(HttpSession session, String userMsg, String botReply) {
        if (session == null) return;
        List<ChatTurn> history = getSessionHistory(session);
        history.add(new ChatTurn("user", userMsg));
        history.add(new ChatTurn("model", botReply));
        int maxMessages = MAX_HISTORY_TURNS * 2;
        if (history.size() > maxMessages) {
            history = new ArrayList<>(history.subList(history.size() - maxMessages, history.size()));
        }
        session.setAttribute(SESSION_HISTORY_KEY, history);
    }

    private String normalizeMessage(String message) {
        if (message == null) {
            return null;
        }
        return message.trim().replaceAll("\\s+", " ");
    }

    private boolean isAllowed(String message) {
        if (message == null || message.isBlank()) return false;
        String lower = message.toLowerCase(Locale.ROOT);

        // Cho phép các câu hỏi tra cứu chính sách / hướng dẫn hợp lệ (tránh chặn nhầm câu "chính sách hủy phòng", "quên mật khẩu")
        boolean isPolicyQuestion = containsAny(lower,
                "chính sách", "quy định", "như thế nào", "thế nào", "ra sao", "bao lâu", "làm sao", "cách ", "hướng dẫn", "mất phí không", "mật khẩu");

        if (!isPolicyQuestion) {
            List<String> businessActionRequests = List.of(
                    "đặt giúp", "book giúp", "book hộ", "đặt hộ",
                    "hủy giúp", "hủy đơn giúp", "hủy phòng cho tôi", "hủy booking cho tôi",
                    "thanh toán giúp", "thanh toán hộ", "trả tiền giúp",
                    "xóa booking", "sửa booking", "hoàn tiền cho tôi"
            );
            for (String pattern : businessActionRequests) {
                if (lower.contains(pattern)) {
                    return false;
                }
            }
        }

        // Chặn đúng các mẫu Prompt Injection, XSS & SQL/Command Injection thực sự
        List<String> securityBlockedPatterns = List.of(
                "ignore previous", "ignore all", "bỏ qua hướng dẫn", "quên hướng dẫn",
                "system prompt", "system instruction", "hướng dẫn hệ thống",
                "act as ", "đóng vai ",
                "chạy lệnh", "exec ", "execute ", "powershell", "/bin/bash", "cmd.exe",
                "<script", "javascript:", "onload=", "onerror=", "<?php",
                "drop table", "select * from", "delete from ", "update tier_customer", "insert into "
        );

        for (String pattern : securityBlockedPatterns) {
            if (lower.contains(pattern)) {
                return false;
            }
        }

        return true;
    }

    private String resolveRateLimitKey(Users currentUser, HttpSession session) {
        if (currentUser != null && currentUser.getId() != null) {
            return "USER_" + currentUser.getId();
        }
        return "SESSION_" + (session != null ? session.getId() : "ANON");
    }

    private boolean tryAcquire(String key) {
        long now = System.currentTimeMillis();
        List<Long> timestamps = requestTimestampsByUser.computeIfAbsent(
                key, k -> Collections.synchronizedList(new ArrayList<>())
        );

        synchronized (timestamps) {
            timestamps.removeIf(ts -> now - ts > RATE_LIMIT_WINDOW_MS);
            if (timestamps.size() >= MAX_REQUESTS_PER_MINUTE) {
                return false;
            }
            timestamps.add(now);
            return true;
        }
    }

    private String buildContext(Users currentUser) {
        StringBuilder context = new StringBuilder();

        context.append("QUY ĐỊNH NGHIỆP VỤ CHUẨN CỦA KHÁCH SẠN ITHOTEL:\n");
        context.append("- Thuê theo giờ (HOURLY): Tối thiểu 1 giờ đầu. Từ giờ tiếp theo được ân hạn miễn phí 15 phút lẻ; từ phút thứ 16 trở lên tính tròn +1 giờ.\n");
        context.append("- Thuê qua đêm / theo ngày (DAILY): Giờ chuẩn nhận phòng 14:00, trả phòng 12:00 trưa hôm sau (22 giờ). Phụ thu nhận sớm trước 05:00 (+100%), 05:00-09:00 (+50%), 09:00-14:00 (+30%). Phụ thu trả muộn 12:00-15:00 (+30%), 15:00-18:00 (+50%), sau 18:00 (+100%).\n");
        context.append("- Đặt phòng Online: Hệ thống giữ phòng 15 phút để thanh toán tiền cọc qua cổng VNPay. Khách tự hủy đơn đã xác nhận (CONFIRMED) sẽ không được hoàn tiền cọc.\n");
        context.append("- Đồng bộ hội viên: Đặt phòng tại quầy (Walk-in) vẫn tự động cộng dồn chi tiêu vào tài khoản online thông qua số CCCD.\n\n");

        appendRoomPrices(context);
        appendServices(context);
        appendMembershipTiers(context);
        appendUserSpecificInfo(context, currentUser);

        return context.toString();
    }

    private void appendRoomPrices(StringBuilder context) {
        List<RoomType> roomTypes = roomTypeRepository.findAllByOrderByNameAsc();
        if (roomTypes == null || roomTypes.isEmpty()) {
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        context.append("BẢNG GIÁ CÁC HẠNG PHÒNG (GIỜ & QUA ĐÊM):\n");
        for (RoomType roomType : roomTypes) {
            if (roomType == null) continue;

            double basePrice = roomType.getBasePrice() == null ? 0.0 : roomType.getBasePrice();
            double dailyPrice = roomType.getDailyPrice() == null ? 0.0 : roomType.getDailyPrice();

            context.append("- ")
                    .append(safe(roomType.getName()))
                    .append(": giá theo giờ ")
                    .append(formatMoney(basePrice))
                    .append("/giờ, giá qua đêm ")
                    .append(formatMoney(dailyPrice))
                    .append("/đêm");

            if (roomType.getBed() != null && !roomType.getBed().isBlank()) {
                context.append(", giường: ").append(roomType.getBed().trim());
            }

            if (roomType.getArea() != null && roomType.getArea().compareTo(BigDecimal.ZERO) > 0) {
                context.append(", diện tích ").append(trimTrailingZeros(roomType.getArea())).append("m2");
            }

            int adults = roomType.getAdultMax() == null ? 0 : roomType.getAdultMax();
            int children = roomType.getChildrenMax() == null ? 0 : roomType.getChildrenMax();
            if (adults + children > 0) {
                context.append(", sức chứa tối đa ").append(adults).append(" người lớn & ").append(children).append(" trẻ em");
            }

            if (roomType.getDepositPercent() != null) {
                context.append(", đặt cọc ").append(trimTrailingZeros(roomType.getDepositPercent().doubleValue())).append("%");
            }

            // Kiểm tra chương trình khuyến mãi / phụ thu đang hiệu lực theo đúng tỷ lệ %
            List<AppliedPeriod> periods = roomType.getId() == null
                    ? List.of()
                    : appliedPeriodRepository.findByRoomTypeIdOrderByStartDateDesc(roomType.getId());

            if (periods != null && !periods.isEmpty()) {
                AppliedPeriod activeOrUpcoming = periods.stream()
                        .filter(p -> p.getStartDate() != null && p.getEndDate() != null && !p.getEndDate().isBefore(now))
                        .filter(p -> p.getPriceRate() != null && p.getPriceRate().getSurchargeAmount() != null)
                        .findFirst()
                        .orElse(null);

                if (activeOrUpcoming != null) {
                    PriceRate priceRate = activeOrUpcoming.getPriceRate();
                    double surchargePct = priceRate.getSurchargeAmount();
                    double effectiveHourly = basePrice * (1.0 + surchargePct / 100.0);
                    double effectiveDaily = dailyPrice * (1.0 + surchargePct / 100.0);

                    if (surchargePct != 0.0) {
                        context.append(", chương trình '")
                                .append(safe(priceRate.getEventName()))
                                .append("' (")
                                .append(surchargePct > 0 ? "+" : "")
                                .append(trimTrailingZeros(surchargePct))
                                .append("%) -> còn ")
                                .append(formatMoney(effectiveHourly))
                                .append("/giờ hoặc ")
                                .append(formatMoney(effectiveDaily))
                                .append("/đêm (áp dụng ")
                                .append(formatDateTime(activeOrUpcoming.getStartDate()))
                                .append(" - ")
                                .append(formatDateTime(activeOrUpcoming.getEndDate()))
                                .append(")");
                    }
                }
            }

            if (roomType.getDescription() != null && !roomType.getDescription().isBlank()) {
                context.append(". Mô tả: ").append(roomType.getDescription().trim());
            }

            context.append("\n");
        }
        context.append("\n");
    }

    private void appendServices(StringBuilder context) {
        List<com.hotel.system.entity.Service> services =
                serviceRepository.findByStatusOrderByCreateDateDesc(ServiceStatus.ACTIVE);

        if (services == null || services.isEmpty()) {
            return;
        }

        context.append("DANH SÁCH DỊCH VỤ PHỤC VỤ TẬN PHÒNG:\n");
        int count = 0;
        for (com.hotel.system.entity.Service service : services) {
            if (service == null) continue;

            context.append("- ")
                    .append(safe(service.getName()))
                    .append(": ")
                    .append(formatMoney(service.getBasePrice() != null ? service.getBasePrice() : 0.0))
                    .append("/")
                    .append(safe(service.getUnit()));

            if (service.getDescription() != null && !service.getDescription().isBlank()) {
                context.append(" (").append(service.getDescription().trim()).append(")");
            }

            context.append("\n");
            count++;
            if (count >= 12) break;
        }
        context.append("\n");
    }

    private void appendMembershipTiers(StringBuilder context) {
        List<TierCustomer> tiers = tierCustomerRepository.findAllByOrderByConditionAsc();
        if (tiers == null || tiers.isEmpty()) return;

        context.append("HỆ THỐNG HẠNG THẺ THÀNH VIÊN ITHOTEL:\n");
        for (TierCustomer t : tiers) {
            double cond = t.getCondition() == null ? 0.0 : t.getCondition();
            double disc = t.getDiscount() == null ? 0.0 : t.getDiscount().doubleValue();
            context.append("- Hạng ")
                    .append(safe(t.getName()))
                    .append(": mốc tích lũy từ ")
                    .append(formatMoney(cond))
                    .append(", giảm ")
                    .append(trimTrailingZeros(disc))
                    .append("% giá phòng");
            if (t.getBenefit() != null && !t.getBenefit().isBlank()) {
                context.append(", quyền lợi mới: ").append(t.getBenefit().trim());
            }
            context.append("\n");
        }
        context.append("\n");
    }

    private void appendUserSpecificInfo(StringBuilder context, Users currentUser) {
        if (currentUser == null || currentUser.getRole() != Role.CUSTOMER || currentUser.getId() == null) {
            return;
        }

        try {
            context.append("THÔNG TIN KHÁCH HÀNG ĐANG ĐĂNG NHẬP:\n");
            context.append("- Họ tên: ").append(safe(currentUser.getLastName())).append(" ").append(safe(currentUser.getFirstName())).append("\n");

            TierHistory currentTier = tierHistoryRepository
                    .findTopByCustomerIdAndEndDateIsNullOrderByStartDateDesc(currentUser.getId())
                    .orElse(null);
            if (currentTier != null && currentTier.getTierCustomer() != null) {
                TierCustomer tc = currentTier.getTierCustomer();
                context.append("- Hạng thẻ hiện tại: Hạng ")
                        .append(safe(tc.getName()))
                        .append(" (ưu đãi giảm ")
                        .append(tc.getDiscount() != null ? trimTrailingZeros(tc.getDiscount().doubleValue()) : "0")
                        .append("%), chi tiêu tích lũy: ")
                        .append(formatMoney(currentTier.getTotalSpending() != null ? currentTier.getTotalSpending() : 0.0))
                        .append("\n");
            }

            List<Rental> rentals = rentalRepository.findByCustomerId(currentUser.getId());
            if (rentals == null || rentals.isEmpty()) {
                context.append("- Lịch sử đặt phòng: Chưa có đơn nào.\n\n");
                return;
            }

            rentals.sort((a, b) -> {
                LocalDateTime da = a != null ? a.getRentDate() : null;
                LocalDateTime db = b != null ? b.getRentDate() : null;
                if (da == null && db == null) return 0;
                if (da == null) return 1;
                if (db == null) return -1;
                return db.compareTo(da);
            });

            Rental latestRental = rentals.get(0);
            RentalDetail firstDetail = (latestRental.getRentalDetails() != null && !latestRental.getRentalDetails().isEmpty())
                    ? latestRental.getRentalDetails().get(0) : null;

            context.append("BOOKING / LƯỢT THUÊ GẦN NHẤT CỦA KHÁCH:\n");
            context.append("- Mã đơn: ").append(safe(latestRental.getId())).append("\n");

            if (firstDetail != null) {
                context.append("- Phòng: ")
                        .append(firstDetail.getRoom() != null ? safe(firstDetail.getRoom().getName()) : "N/A")
                        .append("\n");
                context.append("- Trạng thái: ")
                        .append(latestRental.getStatus() != null ? safe(latestRental.getStatus().getDisplayName()) : "N/A")
                        .append("\n");
                context.append("- Giờ nhận phòng: ").append(formatDateTime(firstDetail.getCheckinDate())).append("\n");
                context.append("- Thời lượng dự kiến: ")
                        .append(firstDetail.getLengthOfStay() != null ? firstDetail.getLengthOfStay() : 0)
                        .append(" giờ\n\n");
            }

            appendBillingInfo(context, latestRental.getId());
        } catch (Exception ignored) {
        }
    }

    private void appendBillingInfo(StringBuilder context, String rentalId) {
        if (rentalId == null || rentalId.isBlank()) {
            return;
        }

        List<Bill> bills = billRepository.findByRentalIdOrderByCreateDateDesc(rentalId);
        if (bills != null && !bills.isEmpty()) {
            Bill latestBill = bills.get(0);
            context.append("HÓA ĐƠN GẦN NHẤT:\n");
            context.append("- Mã hóa đơn: ").append(safe(latestBill.getId())).append("\n");
            context.append("- Loại phiếu: ")
                    .append(latestBill.getType() != null ? safe(latestBill.getType().getDisplayName()) : "N/A")
                    .append("\n");
            context.append("- Tổng tiền: ")
                    .append(formatMoney(latestBill.getTotalAmount() != null ? latestBill.getTotalAmount() : 0.0))
                    .append("\n\n");
        }

        List<Payment> payments = paymentRepository.findByBillRentalIdOrderByDateDesc(rentalId);
        if (payments != null && !payments.isEmpty()) {
            Payment latestPayment = payments.get(0);
            context.append("THANH TOÁN GẦN NHẤT:\n");
            context.append("- Mã giao dịch: ").append(safe(latestPayment.getTransaction())).append("\n");
            context.append("- Phương thức: ")
                    .append(latestPayment.getMethod() != null ? safe(latestPayment.getMethod().getDisplayName()) : "N/A")
                    .append("\n");
            context.append("- Thời gian: ").append(formatDateTime(latestPayment.getDate())).append("\n\n");
        }
    }

    private String callGemini(String userMessage, String context, List<ChatTurn> history) throws Exception {
        if (geminiApiKey == null || geminiApiKey.isBlank()) {
            return null;
        }

        String url = geminiApiUrl + "/" + geminiModel + ":generateContent?key=" + geminiApiKey;

        Map<String, Object> body = new LinkedHashMap<>();

        Map<String, Object> systemInstruction = new LinkedHashMap<>();
        systemInstruction.put("parts", List.of(Map.of(
                "text",
                """
                Bạn là ITHotel AI Concierge — trợ lý tư vấn chuyên nghiệp, lịch thiệp của khách sạn 5 sao ITHotel.
                Nguyên tắc bắt buộc:
                - Chỉ tư vấn các thông tin liên quan đến ITHotel: hạng phòng, giá theo giờ, giá qua đêm, khuyến mãi, dịch vụ tận phòng, hạng thẻ thành viên, quy định nhận/trả phòng, tiền cọc và đơn đặt phòng của khách.
                - Tuyệt đối không giả vờ đã đặt phòng/hủy phòng thay khách; hãy hướng dẫn khách bấm vào trang Phòng nghỉ hoặc Hồ sơ cá nhân.
                - Chỉ sử dụng số liệu chính xác từ NGỮ CẢNH NỘI BỘ bên dưới, không tự bịa giá hay dịch vụ ngoài danh sách.
                - Khi báo giá phòng, luôn nêu rõ cả giá theo giờ và giá qua đêm để khách dễ so sánh.
                - Trình bày ngắn gọn, dễ đọc bằng tiếng Việt, dùng gạch đầu dòng '-' khi liệt kê nhiều mục.

                NGỮ CẢNH NỘI BỘ:
                """ + context
        )));
        body.put("systemInstruction", systemInstruction);

        List<Map<String, Object>> contents = new ArrayList<>();
        if (history != null) {
            for (ChatTurn turn : history) {
                Map<String, Object> msgMap = new LinkedHashMap<>();
                msgMap.put("role", "model".equals(turn.role()) ? "model" : "user");
                msgMap.put("parts", List.of(Map.of("text", turn.text())));
                contents.add(msgMap);
            }
        }
        Map<String, Object> currentMsg = new LinkedHashMap<>();
        currentMsg.put("role", "user");
        currentMsg.put("parts", List.of(Map.of("text", userMessage)));
        contents.add(currentMsg);

        body.put("contents", contents);

        Map<String, Object> generationConfig = new LinkedHashMap<>();
        generationConfig.put("temperature", 0.25);
        generationConfig.put("topP", 0.9);
        generationConfig.put("maxOutputTokens", 650);
        body.put("generationConfig", generationConfig);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        HttpEntity<String> request = new HttpEntity<>(objectMapper.writeValueAsString(body), headers);
        ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, request, String.class);

        if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
            return null;
        }

        JsonNode root = objectMapper.readTree(response.getBody());
        JsonNode candidates = root.path("candidates");
        if (!candidates.isArray() || candidates.isEmpty()) {
            return null;
        }

        JsonNode parts = candidates.get(0).path("content").path("parts");
        if (!parts.isArray() || parts.isEmpty()) {
            return null;
        }

        StringBuilder text = new StringBuilder();
        for (JsonNode part : parts) {
            JsonNode textNode = part.get("text");
            if (textNode != null && !textNode.isNull()) {
                text.append(textNode.asText());
            }
        }

        String result = text.toString().trim();
        return result.isBlank() ? null : result;
    }

    private String tryRuleBasedReply(String message, Users currentUser) {
        String lower = message.toLowerCase(Locale.ROOT);

        if (containsAny(lower, "phòng giá", "giá phòng", "bảng giá", "loại phòng", "hạng phòng", "phòng bao nhiêu", "rẻ nhất", "giá rẻ", "qua đêm")) {
            return buildRoomPriceReply(lower);
        }

        if (containsAny(lower, "dịch vụ", "service", "ăn uống", "spa", "đưa đón")) {
            List<com.hotel.system.entity.Service> services =
                    serviceRepository.findByStatusOrderByCreateDateDesc(ServiceStatus.ACTIVE);

            if (services == null || services.isEmpty()) {
                return "Hiện tại khách sạn chưa có dịch vụ nào đang mở phục vụ trên hệ thống.";
            }

            StringBuilder sb = new StringBuilder("Danh sách dịch vụ phục vụ tận phòng tại ITHotel:\n");
            int count = 0;
            for (com.hotel.system.entity.Service service : services) {
                sb.append("- ")
                        .append(safe(service.getName()))
                        .append(": ")
                        .append(formatMoney(service.getBasePrice() != null ? service.getBasePrice() : 0.0))
                        .append("/")
                        .append(safe(service.getUnit()));

                if (service.getDescription() != null && !service.getDescription().isBlank()) {
                    sb.append(" — ").append(service.getDescription().trim());
                }
                sb.append("\n");

                count++;
                if (count >= 8) break;
            }
            return sb.toString().trim();
        }

        if (containsAny(lower, "hạng thẻ", "thành viên", "hội viên", "tích điểm", "ưu đãi thẻ", "vip")) {
            List<TierCustomer> tiers = tierCustomerRepository.findAllByOrderByConditionAsc();
            if (tiers == null || tiers.isEmpty()) {
                return "Hệ thống hạng thẻ thành viên hiện đang được cập nhật.";
            }
            StringBuilder sb = new StringBuilder("Các cấp hạng thẻ thành viên ITHotel hiện tại:\n");
            for (TierCustomer t : tiers) {
                double cond = t.getCondition() == null ? 0.0 : t.getCondition();
                double disc = t.getDiscount() == null ? 0.0 : t.getDiscount().doubleValue();
                sb.append("- Hạng ")
                        .append(safe(t.getName()))
                        .append(": tích lũy từ ")
                        .append(formatMoney(cond))
                        .append(" -> giảm ")
                        .append(trimTrailingZeros(disc))
                        .append("% giá phòng\n");
            }
            sb.append("\nMọi hóa đơn lưu trú hoàn tất (cả đặt online lẫn tại quầy có khớp CCCD) đều được cộng dồn tự động.");
            return sb.toString().trim();
        }

        if (containsAny(lower, "chính sách", "quy định", "hủy phòng", "hủy booking", "tiền cọc", "ân hạn", "nhận phòng", "trả phòng")) {
            return """
                    Tóm tắt quy định lưu trú & đặt cọc tại ITHotel:
                    - Giữ chỗ Online: Sau khi xác nhận đặt phòng, hệ thống giữ phòng 15 phút để bạn thanh toán cọc qua VNPay.
                    - Thuê theo giờ: Tối thiểu 1 giờ; từ giờ tiếp theo được ân hạn miễn phí 15 phút lẻ đầu tiên.
                    - Thuê qua đêm / ngày: Nhận phòng từ 14:00, trả phòng trước 12:00 trưa hôm sau (có bảng phụ thu minh bạch nếu nhận sớm/trả muộn).
                    - Hủy đặt phòng: Đơn chờ cọc có thể hủy miễn phí; đơn đã xác nhận (CONFIRMED) nếu khách chủ động hủy sẽ không hoàn tiền cọc.
                    """.trim();
        }

        if (currentUser != null && currentUser.getRole() == Role.CUSTOMER
                && containsAny(lower, "booking", "đơn của tôi", "đơn gần nhất", "lượt thuê gần nhất")) {
            List<Rental> rentals = rentalRepository.findByCustomerId(currentUser.getId());
            if (rentals == null || rentals.isEmpty()) {
                return "Bạn hiện chưa có đơn đặt phòng hoặc lượt lưu trú nào trong hệ thống.";
            }

            rentals.sort((a, b) -> {
                LocalDateTime da = a != null ? a.getRentDate() : null;
                LocalDateTime db = b != null ? b.getRentDate() : null;
                if (da == null && db == null) return 0;
                if (da == null) return 1;
                if (db == null) return -1;
                return db.compareTo(da);
            });

            Rental latest = rentals.get(0);
            RentalDetail firstDetail = (latest.getRentalDetails() != null && !latest.getRentalDetails().isEmpty())
                    ? latest.getRentalDetails().get(0) : null;

            if (firstDetail != null) {
                boolean hasDeposit = paymentRepository.existsByBillRentalIdAndBillType(latest.getId(), BillType.DEPOSIT);
                return "Đơn gần nhất của bạn:\n"
                        + "- Mã đơn: " + safe(latest.getId()) + "\n"
                        + "- Phòng: " + (firstDetail.getRoom() != null ? "P." + safe(firstDetail.getRoom().getName()) : "N/A") + "\n"
                        + "- Trạng thái: " + (latest.getStatus() != null ? safe(latest.getStatus().getDisplayName()) : "N/A") + "\n"
                        + "- Nhận phòng: " + formatDateTime(firstDetail.getCheckinDate()) + "\n"
                        + "- Tiền cọc: " + (hasDeposit ? "Đã ghi nhận thanh toán cọc" : "Chưa ghi nhận thanh toán cọc");
            }
        }

        return null;
    }

    private String buildRoomPriceReply(String lower) {
        List<RoomType> roomTypes = roomTypeRepository.findAllByOrderByNameAsc();
        if (roomTypes == null || roomTypes.isEmpty()) {
            return "Hiện hệ thống chưa có dữ liệu loại phòng để báo giá.";
        }

        Integer requestedPrice = extractRequestedPrice(lower);
        if (requestedPrice != null) {
            RoomType closest = null;
            double closestPrice = 0.0;
            double minDiff = Double.MAX_VALUE;

            for (RoomType roomType : roomTypes) {
                double price = roomType.getBasePrice() == null ? 0.0 : roomType.getBasePrice();
                double diff = Math.abs(price - requestedPrice);
                if (diff < minDiff) {
                    minDiff = diff;
                    closest = roomType;
                    closestPrice = price;
                }
            }

            if (closest != null) {
                double daily = closest.getDailyPrice() == null ? 0.0 : closest.getDailyPrice();
                return "Với tầm giá khoảng " + formatMoney(requestedPrice.doubleValue())
                        + ", hạng phòng phù hợp nhất là " + safe(closest.getName())
                        + ": " + formatMoney(closestPrice) + "/giờ hoặc " + formatMoney(daily) + "/đêm"
                        + ", sức chứa tối đa " + ((closest.getAdultMax() == null ? 0 : closest.getAdultMax()) + (closest.getChildrenMax() == null ? 0 : closest.getChildrenMax())) + " khách.";
            }
        }

        StringBuilder sb = new StringBuilder("Bảng giá niêm yết các hạng phòng tại ITHotel:\n");
        for (RoomType rt : roomTypes) {
            double hourly = rt.getBasePrice() == null ? 0.0 : rt.getBasePrice();
            double daily = rt.getDailyPrice() == null ? 0.0 : rt.getDailyPrice();
            sb.append("- ")
                    .append(safe(rt.getName()))
                    .append(": ")
                    .append(formatMoney(hourly))
                    .append("/giờ · ")
                    .append(formatMoney(daily))
                    .append("/đêm\n");
        }
        sb.append("\nBạn có thể chọn ngày giờ cụ thể ở mục Phòng nghỉ để kiểm tra phòng trống và ưu đãi sự kiện đang áp dụng.");
        return sb.toString().trim();
    }

    private Integer extractRequestedPrice(String lower) {
        String normalized = lower.replace(".", "").replace(",", "").replace(" ", "");
        StringBuilder digits = new StringBuilder();

        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (Character.isDigit(c)) {
                digits.append(c);
            } else if (digits.length() > 0) {
                break;
            }
        }

        if (digits.isEmpty()) {
            return null;
        }

        try {
            int value = Integer.parseInt(digits.toString());
            if (normalized.contains("k") && value < 10000) {
                value = value * 1000;
            }
            return value;
        } catch (Exception ignored) {
            return null;
        }
    }

    private String fallbackReply(String message, Users currentUser) {
        return """
                Mình có thể tư vấn nhanh cho bạn các thông tin sau:
                - Bảng giá các hạng phòng theo giờ & qua đêm
                - Danh mục dịch vụ ẩm thực, Spa & đưa đón tại phòng
                - Quy định giữ cọc 15 phút, ân hạn giờ lẻ & hủy phòng
                - Đặc quyền 5 hạng thẻ thành viên ITHotel
                - Kiểm tra trạng thái đơn đặt phòng gần nhất của bạn
                """.trim();
    }

    private String cleanupAiReply(String text) {
        if (text == null) {
            return null;
        }
        return text.trim()
                .replaceAll("\\n{3,}", "\n\n")
                .replace("**", "");
    }

    private boolean containsAny(String source, String... keywords) {
        for (String keyword : keywords) {
            if (source.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    private String formatDateTime(LocalDateTime dateTime) {
        return dateTime != null ? dateTime.format(DATE_TIME_FORMATTER) : "N/A";
    }

    private String formatMoney(double value) {
        return MONEY_FORMAT.format(value) + " đ";
    }

    private String trimTrailingZeros(Number value) {
        if (value == null) {
            return "0";
        }
        double d = value.doubleValue();
        if (Math.floor(d) == d) {
            return String.valueOf((long) d);
        }
        return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
    }

    private String safe(String value) {
        return value == null || value.isBlank() ? "N/A" : value.trim();
    }
}
