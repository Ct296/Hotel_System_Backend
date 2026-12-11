package com.hotel.system.service;

import com.hotel.system.entity.*;
import com.hotel.system.entity.enums.*;
import com.hotel.system.repository.BillRepository;
import com.hotel.system.repository.MediaStorageDirectory;
import com.hotel.system.repository.PaymentRepository;
import com.hotel.system.repository.RentalRepository;
import com.hotel.system.repository.RoomImageRepository;
import com.hotel.system.util.AppUtils;
import com.hotel.system.util.StoredMedia;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ManagerOperationService {

    private static final int MINIMUM_STAY_HOURS = 1;
    private static final int HOURLY_GRACE_MINUTES = 15;

    private final RoomImageRepository roomImageRepository;
    private final MediaStorageService mediaStorageService;
    private final RentalRepository rentalRepository;
    private final BillRepository billRepository;
    private final PaymentRepository paymentRepository;

    // 1. TÍNH TOÁN DỮ LIỆU DASHBOARD

    public Map<String, Long> buildRoomCountByType(List<RoomType> types, List<Room> rooms) {
        return types.stream().collect(Collectors.toMap(RoomType::getName,
                t -> rooms.stream().filter(r -> r.getRoomType() != null && r.getRoomType().getId().equals(t.getId())).count(),
                (a, b) -> a, LinkedHashMap::new));
    }

    public Map<String, String> buildRoomStatusByType(List<RoomType> types, List<Room> rooms) {
        Map<String, String> result = new LinkedHashMap<>();
        for (RoomType t : types) {
            Map<String, Long> grp = rooms.stream()
                    .filter(r -> r.getRoomType() != null && t.getId().equals(r.getRoomType().getId()) && r.getStatus() != null)
                    .collect(Collectors.groupingBy(r -> r.getStatus().name(), LinkedHashMap::new, Collectors.counting()));
            result.put(t.getName(), grp.isEmpty() ? "Chưa có" : grp.entrySet().stream()
                    .map(e -> e.getKey() + ": " + e.getValue()).collect(Collectors.joining(" | ")));
        }
        return result;
    }

    public Map<String, Long> buildPopularServiceSummary(List<com.hotel.system.entity.Service> services, List<ServiceUsage> usages) {
        return services.stream().collect(Collectors.toMap(com.hotel.system.entity.Service::getName,
                s -> usages.stream()
                        .filter(u -> u.getService() != null && s.getId().equals(u.getService().getId()))
                        .mapToLong(u -> u.getCount() == null ? 0 : u.getCount()).sum(),
                (a, b) -> a, LinkedHashMap::new));
    }

    public Map<String, Double> buildRevenueByService(List<com.hotel.system.entity.Service> services, List<ServiceUsage> usages) {
        return services.stream().collect(Collectors.toMap(com.hotel.system.entity.Service::getName,
                s -> usages.stream()
                        .filter(u -> u.getService() != null && s.getId().equals(u.getService().getId()))
                        .mapToDouble(u -> (u.getCount() == null ? 0 : u.getCount()) * (s.getBasePrice() == null ? 0 : s.getBasePrice())).sum(),
                (a, b) -> a, LinkedHashMap::new));
    }

    // 2. XỬ LÝ ẢNH PHÒNG

    public RoomImage getPrimaryImage(Room room) {
        if (room == null) return null;
        return roomImageRepository.findFirstByRoomAndIsPrimaryTrue(room).orElse(
                roomImageRepository.findAllByRoomOrderByIdAsc(room).stream()
                        .filter(i -> i.getImagePath() != null).findFirst().orElse(null));
    }

    public List<RoomImage> getSecondaryImages(Room room) {
        if (room == null) return List.of();
        return roomImageRepository.findAllByRoomOrderByIdAsc(room).stream()
                .filter(i -> !Boolean.TRUE.equals(i.getIsPrimary())).toList();
    }

    @Transactional
    public void processRoomImages(Room room, boolean isCreate, MultipartFile primary, List<MultipartFile> secondaries) {
        boolean hasPrimaryUpload = primary != null && !primary.isEmpty();
        List<MultipartFile> normalizedSecondaryFiles = secondaries != null ?
                secondaries.stream().filter(f -> f != null && !f.isEmpty()).toList() : List.of();

        if (isCreate) {
            StoredMedia storedPrimary = mediaStorageService.storeImage(primary, MediaStorageDirectory.ROOMS, room.getId() + "_primary");
            saveRoomImage(room, storedPrimary.publicPath(), true);
            normalizedSecondaryFiles.forEach(f -> saveRoomImage(room, mediaStorageService.storeImage(f, MediaStorageDirectory.ROOMS, room.getId() + "_sec").publicPath(), false));
        } else {
            if (hasPrimaryUpload) {
                RoomImage existing = getPrimaryImage(room);
                StoredMedia stored = mediaStorageService.storeImage(primary, MediaStorageDirectory.ROOMS, room.getId() + "_primary");
                if (existing == null) {
                    saveRoomImage(room, stored.publicPath(), true);
                } else {
                    mediaStorageService.deleteByPublicPath(existing.getImagePath());
                    existing.setImagePath(stored.publicPath());
                    existing.setIsPrimary(true);
                    roomImageRepository.save(existing);
                }
            }
            normalizedSecondaryFiles.forEach(f -> saveRoomImage(room, mediaStorageService.storeImage(f, MediaStorageDirectory.ROOMS, room.getId() + "_sec").publicPath(), false));
        }
    }

    private void saveRoomImage(Room room, String path, boolean isPrimary) {
        RoomImage img = new RoomImage();
        img.setId(AppUtils.generateId("RIM", 10));
        img.setRoom(room);
        img.setImagePath(path);
        img.setIsPrimary(isPrimary);
        roomImageRepository.save(img);
    }

    @Transactional
    public void deleteRoomImage(Room room, RoomImage roomImage) {
        if (roomImageRepository.findAllByRoomOrderByIdAsc(room).size() <= 1) {
            throw new IllegalStateException("Không thể xóa ảnh cuối cùng của phòng.");
        }
        boolean deletingPrimary = Boolean.TRUE.equals(roomImage.getIsPrimary());
        roomImageRepository.delete(roomImage);
        mediaStorageService.deleteByPublicPath(roomImage.getImagePath());

        if (deletingPrimary) {
            roomImageRepository.findAllByRoomOrderByIdAsc(room).stream()
                    .filter(img -> !img.getId().equals(roomImage.getId()))
                    .findFirst().ifPresent(img -> {
                        img.setIsPrimary(true);
                        roomImageRepository.save(img);
                    });
        }
    }

    // 3. TRA CỨU ĐƠN ĐẶT / ĐƠN THUÊ CHO QUẢN LÝ VẬN HÀNH (THUẦN XEM - READ ONLY)

    @Transactional(readOnly = true)
    public Map<String, Object> getManagerRentalsOverview() {
        List<Rental> rentals = new ArrayList<>(rentalRepository.findAll());
        rentals.sort((a, b) -> {
            LocalDateTime da = a.getRentDate();
            LocalDateTime db = b.getRentDate();
            if (da == null && db == null) return 0;
            if (da == null) return 1;
            if (db == null) return -1;
            return db.compareTo(da);
        });

        List<Bill> allBills = billRepository.findAllByOrderByCreateDateDesc();
        Map<String, List<Bill>> billsByRentalId = allBills.stream()
                .filter(b -> b.getRental() != null && b.getRental().getId() != null)
                .collect(Collectors.groupingBy(b -> b.getRental().getId(), LinkedHashMap::new, Collectors.toList()));

        List<Payment> allPayments = paymentRepository.findAllByOrderByDateDesc();
        Map<String, Payment> paymentByBillId = new HashMap<>();
        for (Payment p : allPayments) {
            if (p.getBill() != null && p.getBill().getId() != null) {
                paymentByBillId.putIfAbsent(p.getBill().getId(), p);
            }
        }

        LocalDateTime now = LocalDateTime.now();
        List<Map<String, Object>> rentalViews = new ArrayList<>();

        long totalRentals = rentals.size();
        long onlineBookings = 0;
        long walkInRentals = 0;
        long pendingRentals = 0;
        long confirmedRentals = 0;
        long completedRentals = 0;
        long cancelledRentals = 0;
        long overdueRoomCount = 0;
        double totalNetRevenue = 0.0;

        for (Rental r : rentals) {
            boolean isBooking = Boolean.TRUE.equals(r.getIsBooking());
            if (isBooking) onlineBookings++;
            else walkInRentals++;

            RentalStatus rStatus = r.getStatus() != null ? r.getStatus() : RentalStatus.PENDING;
            switch (rStatus) {
                case PENDING -> pendingRentals++;
                case CONFIRMED -> confirmedRentals++;
                case COMPLETED -> completedRentals++;
                case CANCELLED -> cancelledRentals++;
            }

            List<Bill> rBills = billsByRentalId.getOrDefault(r.getId(), List.of());
            Bill settlementBill = rBills.stream()
                    .filter(b -> b.getType() == BillType.FINAL || b.getType() == BillType.REFUND)
                    .findFirst().orElse(null);

            double depositPaid = 0.0;
            double finalPaid = 0.0;
            double refundPaid = 0.0;
            List<Map<String, Object>> billMaps = new ArrayList<>();

            for (Bill b : rBills) {
                double amt = b.getTotalAmount() != null ? b.getTotalAmount() : 0.0;
                if (b.getType() == BillType.DEPOSIT) depositPaid += amt;
                else if (b.getType() == BillType.FINAL) finalPaid += amt;
                else if (b.getType() == BillType.REFUND) refundPaid += amt;

                Map<String, Object> bm = new LinkedHashMap<>();
                bm.put("id", b.getId());
                bm.put("createDate", b.getCreateDate());
                bm.put("type", b.getType() != null ? b.getType().name() : null);
                bm.put("typeLabel", b.getType() != null ? b.getType().getDisplayName() : "");
                bm.put("totalAmount", amt);
                bm.put("actualStayHours", b.getActualStayHours());
                bm.put("actualRoomAmount", b.getActualRoomAmount());
                bm.put("earlyCheckinSurcharge", b.getEarlyCheckinSurcharge());
                bm.put("lateCheckoutSurcharge", b.getLateCheckoutSurcharge());
                bm.put("note", b.getNote());

                Payment payment = paymentByBillId.get(b.getId());
                if (payment != null) {
                    Map<String, Object> pm = new LinkedHashMap<>();
                    pm.put("id", payment.getId());
                    pm.put("method", payment.getMethod() != null ? payment.getMethod().name() : null);
                    pm.put("methodLabel", payment.getMethod() != null ? payment.getMethod().getDisplayName() : "");
                    pm.put("date", payment.getDate());
                    pm.put("transaction", payment.getTransaction());
                    pm.put("note", payment.getNote());
                    bm.put("payment", pm);
                } else {
                    bm.put("payment", null);
                }
                billMaps.add(bm);
            }

            double netPaid = depositPaid + finalPaid - refundPaid;
            totalNetRevenue += netPaid;

            List<RentalDetail> rawDetails = r.getRentalDetails() != null ? new ArrayList<>(r.getRentalDetails()) : List.of();
            rawDetails.sort((d1, d2) -> {
                LocalDateTime c1 = d1.getCheckinDate();
                LocalDateTime c2 = d2.getCheckinDate();
                if (c1 == null && c2 == null) return 0;
                if (c1 == null) return 1;
                if (c2 == null) return -1;
                return c1.compareTo(c2);
            });

            Map<String, String> detailIdToRoomName = new HashMap<>();
            for (RentalDetail d : rawDetails) {
                if (d.getId() != null) {
                    String rName = (d.getRoom() != null && d.getRoom().getName() != null) ? d.getRoom().getName() : "N/A";
                    detailIdToRoomName.put(d.getId(), rName);
                }
            }

            List<Map<String, Object>> detailMaps = new ArrayList<>();
            LocalDateTime earliestCheckin = null;
            LocalDateTime latestExpectedCheckout = null;
            Set<String> scheduleSignatures = new HashSet<>();
            boolean hasOverdueDetail = false;
            boolean hasMovedDetail = false;

            double sumRoomSubTotal = 0.0;
            double sumEarlySurcharge = 0.0;
            double sumLateSurcharge = 0.0;
            double sumServiceAmount = 0.0;
            double sumIncidentPenalty = 0.0;
            double sumIncidentCompensation = 0.0;

            for (RentalDetail d : rawDetails) {
                RentalDetailStatus dStatus = d.getStatus() != null ? d.getStatus() : RentalDetailStatus.PENDING;
                RentalType rType = d.getRentalType() != null ? d.getRentalType() : RentalType.HOURLY;
                int stayHours = normalizeStayHours(d.getLengthOfStay());
                LocalDateTime ci = d.getCheckinDate();
                LocalDateTime expectedCo = ci != null ? ci.plusHours(stayHours) : null;

                boolean isOverdueNow = dStatus == RentalDetailStatus.OVERDUE
                        || (dStatus == RentalDetailStatus.CHECKED_IN && expectedCo != null && now.isAfter(expectedCo));
                if (isOverdueNow) {
                    hasOverdueDetail = true;
                    overdueRoomCount++;
                }
                if (dStatus == RentalDetailStatus.MOVED || (d.getPreviousDetailId() != null && !d.getPreviousDetailId().isBlank())) {
                    hasMovedDetail = true;
                }

                if (dStatus != RentalDetailStatus.CANCELLED && ci != null) {
                    if (earliestCheckin == null || ci.isBefore(earliestCheckin)) {
                        earliestCheckin = ci;
                    }
                    if (dStatus != RentalDetailStatus.MOVED && expectedCo != null) {
                        if (latestExpectedCheckout == null || expectedCo.isAfter(latestExpectedCheckout)) {
                            latestExpectedCheckout = expectedCo;
                        }
                        scheduleSignatures.add(ci + "->" + expectedCo);
                    }
                }

                // Khách lưu trú tại phòng
                List<Map<String, Object>> guestMaps = new ArrayList<>();
                if (d.getRentalGuests() != null) {
                    for (RentalGuest g : d.getRentalGuests()) {
                        Map<String, Object> gm = new LinkedHashMap<>();
                        gm.put("id", g.getId());
                        gm.put("fullName", g.getFullName());
                        gm.put("pid", g.getPid());
                        gm.put("phoneNumber", g.getPhoneNumber());
                        gm.put("isAdult", !Boolean.FALSE.equals(g.getIsAdult()));
                        gm.put("isRepresentative", Boolean.TRUE.equals(g.getIsRepresentative()));
                        guestMaps.add(gm);
                    }
                }

                // Dịch vụ sử dụng tại phòng
                double detailServiceTotal = 0.0;
                List<Map<String, Object>> serviceMaps = new ArrayList<>();
                if (d.getServiceUsages() != null) {
                    for (ServiceUsage su : d.getServiceUsages()) {
                        int count = su.getCount() != null ? su.getCount() : 0;
                        double uPrice = su.getUnitPrice() != null ? su.getUnitPrice()
                                : (su.getService() != null && su.getService().getBasePrice() != null ? su.getService().getBasePrice() : 0.0);
                        double lineTotal = count * uPrice;
                        detailServiceTotal += lineTotal;

                        Map<String, Object> sm = new LinkedHashMap<>();
                        sm.put("id", su.getId());
                        sm.put("serviceName", su.getService() != null ? su.getService().getName() : "Dịch vụ phòng");
                        sm.put("unit", su.getService() != null ? su.getService().getUnit() : "");
                        sm.put("count", count);
                        sm.put("unitPrice", uPrice);
                        sm.put("totalPrice", lineTotal);
                        sm.put("time", su.getTime());
                        serviceMaps.add(sm);
                    }
                }

                // Sự cố phát sinh tại phòng
                double detailIncidentPenalty = 0.0;
                double detailIncidentCompensation = 0.0;
                double detailPendingIncidentMoney = 0.0;
                List<Map<String, Object>> incidentMaps = new ArrayList<>();
                if (d.getIncidents() != null) {
                    for (Incident ic : d.getIncidents()) {
                        double money = ic.getMoney() != null ? ic.getMoney() : 0.0;
                        IncidentStatus icStatus = ic.getStatus() != null ? ic.getStatus() : IncidentStatus.PENDING;
                        String resp = ic.getResponsible() != null ? ic.getResponsible() : "NONE";

                        if (icStatus == IncidentStatus.RESOLVED && money > 0) {
                            if ("CUSTOMER".equalsIgnoreCase(resp)) detailIncidentPenalty += money;
                            else if ("HOTEL".equalsIgnoreCase(resp)) detailIncidentCompensation += money;
                        } else if (icStatus != IncidentStatus.RESOLVED && money > 0) {
                            detailPendingIncidentMoney += money;
                        }

                        Map<String, Object> im = new LinkedHashMap<>();
                        im.put("id", ic.getId());
                        im.put("name", ic.getName());
                        im.put("occurTime", ic.getOccurTime());
                        im.put("description", ic.getDescription());
                        im.put("responsible", resp);
                        im.put("money", money);
                        im.put("handle", ic.getHandle());
                        im.put("status", icStatus.name());
                        im.put("statusLabel", icStatus.getDisplayName());
                        im.put("createdByName", formatVietnameseFullName(ic.getCreatedBy(), "Nhân sự"));
                        incidentMaps.add(im);
                    }
                }

                // Tính tiền phòng thành phần cho từng RentalDetail đúng chuẩn BillingService
                double unitPrice = d.getUnitPrice() != null ? d.getUnitPrice() : 0.0;
                double roomSubTotal = 0.0;
                double earlySurcharge = 0.0;
                double lateSurcharge = 0.0;
                LocalDateTime effectiveCheckoutForCalc = expectedCo;

                if (dStatus != RentalDetailStatus.CANCELLED && ci != null) {
                    boolean skipCalc = (dStatus == RentalDetailStatus.MOVED && (d.getLengthOfStay() == null || d.getLengthOfStay() <= 0));
                    if (!skipCalc) {
                        if (dStatus == RentalDetailStatus.MOVED) {
                            effectiveCheckoutForCalc = ci.plusHours(d.getLengthOfStay());
                        } else if (dStatus == RentalDetailStatus.CHECKED_OUT && settlementBill != null && settlementBill.getCreateDate() != null) {
                            effectiveCheckoutForCalc = settlementBill.getCreateDate().isAfter(ci)
                                    ? settlementBill.getCreateDate()
                                    : ci.plusMinutes(1);
                        } else if (dStatus == RentalDetailStatus.CHECKED_IN || dStatus == RentalDetailStatus.OVERDUE) {
                            effectiveCheckoutForCalc = now.isAfter(ci) ? now : expectedCo;
                        } else {
                            effectiveCheckoutForCalc = expectedCo;
                        }

                        boolean isMovedSegment = d.getPreviousDetailId() != null && !d.getPreviousDetailId().isBlank();
                        double[] breakdown = calculateRoomBreakdown(unitPrice, ci, effectiveCheckoutForCalc, rType, isMovedSegment);
                        roomSubTotal = breakdown[0];
                        earlySurcharge = breakdown[1];
                        lateSurcharge = breakdown[2];
                    }
                }

                double roomBaseOnly = Math.max(0.0, roomSubTotal - earlySurcharge - lateSurcharge);
                double detailNetTotal = roomSubTotal + detailServiceTotal + detailIncidentPenalty - detailIncidentCompensation;

                sumRoomSubTotal += roomSubTotal;
                sumEarlySurcharge += earlySurcharge;
                sumLateSurcharge += lateSurcharge;
                sumServiceAmount += detailServiceTotal;
                sumIncidentPenalty += detailIncidentPenalty;
                sumIncidentCompensation += detailIncidentCompensation;

                Map<String, Object> costBreakdown = new LinkedHashMap<>();
                costBreakdown.put("roomBaseAmount", roomBaseOnly);
                costBreakdown.put("earlyCheckinSurcharge", earlySurcharge);
                costBreakdown.put("lateCheckoutSurcharge", lateSurcharge);
                costBreakdown.put("roomSubTotal", roomSubTotal);
                costBreakdown.put("serviceTotal", detailServiceTotal);
                costBreakdown.put("incidentPenalty", detailIncidentPenalty);
                costBreakdown.put("incidentCompensation", detailIncidentCompensation);
                costBreakdown.put("pendingIncidentMoney", detailPendingIncidentMoney);
                costBreakdown.put("detailTotal", detailNetTotal);

                Map<String, Object> dm = new LinkedHashMap<>();
                dm.put("id", d.getId());
                dm.put("roomId", d.getRoom() != null ? d.getRoom().getId() : null);
                dm.put("roomName", d.getRoom() != null ? d.getRoom().getName() : "N/A");
                dm.put("roomLocation", d.getRoom() != null ? d.getRoom().getLocation() : "");
                dm.put("roomTypeName", (d.getRoom() != null && d.getRoom().getRoomType() != null) ? d.getRoom().getRoomType().getName() : "N/A");
                dm.put("rentalType", rType.name());
                dm.put("rentalTypeLabel", rType.getDisplayName());
                dm.put("checkinDate", ci);
                dm.put("lengthOfStay", d.getLengthOfStay());
                dm.put("expectedCheckoutDate", expectedCo);
                dm.put("actualCheckoutDate", (dStatus == RentalDetailStatus.CHECKED_OUT && settlementBill != null) ? settlementBill.getCreateDate() : null);
                dm.put("unitPrice", unitPrice);
                dm.put("adultCount", d.getAdultCount() != null ? d.getAdultCount() : 0);
                dm.put("childrenCount", d.getChildrenCount() != null ? d.getChildrenCount() : 0);
                dm.put("status", dStatus.name());
                dm.put("statusLabel", dStatus.getDisplayName());
                dm.put("isOverdueNow", isOverdueNow);
                dm.put("previousDetailId", d.getPreviousDetailId());
                dm.put("previousRoomName", d.getPreviousDetailId() != null ? detailIdToRoomName.get(d.getPreviousDetailId()) : null);
                dm.put("note", d.getNote());
                dm.put("guests", guestMaps);
                dm.put("services", serviceMaps);
                dm.put("incidents", incidentMaps);
                dm.put("costBreakdown", costBreakdown);
                detailMaps.add(dm);
            }

            // Fallback thời gian nếu tất cả phòng trong đơn đều bị hủy
            if (earliestCheckin == null && !rawDetails.isEmpty()) {
                for (RentalDetail d : rawDetails) {
                    if (d.getCheckinDate() != null) {
                        LocalDateTime ci = d.getCheckinDate();
                        LocalDateTime co = ci.plusHours(normalizeStayHours(d.getLengthOfStay()));
                        if (earliestCheckin == null || ci.isBefore(earliestCheckin)) earliestCheckin = ci;
                        if (latestExpectedCheckout == null || co.isAfter(latestExpectedCheckout)) latestExpectedCheckout = co;
                    }
                }
            }

            // Nếu đã có hóa đơn tất toán (FINAL/REFUND), ưu tiên lấy số tiền phòng chính xác đã chốt trên hóa đơn
            double finalRoomTotalForSummary = (settlementBill != null && settlementBill.getActualRoomAmount() != null)
                    ? settlementBill.getActualRoomAmount()
                    : sumRoomSubTotal;
            double finalEarlyForSummary = (settlementBill != null && settlementBill.getEarlyCheckinSurcharge() != null)
                    ? settlementBill.getEarlyCheckinSurcharge()
                    : sumEarlySurcharge;
            double finalLateForSummary = (settlementBill != null && settlementBill.getLateCheckoutSurcharge() != null)
                    ? settlementBill.getLateCheckoutSurcharge()
                    : sumLateSurcharge;
            double estimatedGrandTotal = Math.max(0.0, finalRoomTotalForSummary + sumServiceAmount + sumIncidentPenalty - sumIncidentCompensation);

            Users customerUser = (r.getCustomer() != null) ? r.getCustomer().getUser() : null;
            Map<String, Object> customerMap = new LinkedHashMap<>();
            customerMap.put("id", r.getCustomer() != null ? r.getCustomer().getId() : null);
            customerMap.put("fullName", formatVietnameseFullName(customerUser, "Khách hàng"));
            customerMap.put("phoneNumber", customerUser != null ? customerUser.getPhoneNumber() : null);
            customerMap.put("email", customerUser != null ? customerUser.getEmail() : null);
            customerMap.put("pid", customerUser != null ? customerUser.getPid() : null);
            customerMap.put("nationality", customerUser != null ? customerUser.getNationality() : null);

            Map<String, Object> staffMap = null;
            if (r.getStaff() != null) {
                Users staffUser = r.getStaff().getUser();
                staffMap = new LinkedHashMap<>();
                staffMap.put("id", r.getStaff().getId());
                staffMap.put("fullName", formatVietnameseFullName(staffUser, "Lễ tân"));
                staffMap.put("phoneNumber", staffUser != null ? staffUser.getPhoneNumber() : null);
                staffMap.put("email", staffUser != null ? staffUser.getEmail() : null);
            }

            Map<String, Object> financialSummary = new LinkedHashMap<>();
            financialSummary.put("roomAmount", finalRoomTotalForSummary);
            financialSummary.put("earlyCheckinSurcharge", finalEarlyForSummary);
            financialSummary.put("lateCheckoutSurcharge", finalLateForSummary);
            financialSummary.put("serviceAmount", sumServiceAmount);
            financialSummary.put("incidentPenalty", sumIncidentPenalty);
            financialSummary.put("incidentCompensation", sumIncidentCompensation);
            financialSummary.put("estimatedGrandTotal", estimatedGrandTotal);
            financialSummary.put("depositPaid", depositPaid);
            financialSummary.put("finalPaid", finalPaid);
            financialSummary.put("refundPaid", refundPaid);
            financialSummary.put("netPaid", netPaid);

            Map<String, Object> rm = new LinkedHashMap<>();
            rm.put("id", r.getId());
            rm.put("rentDate", r.getRentDate());
            rm.put("isBooking", isBooking);
            rm.put("status", rStatus.name());
            rm.put("statusLabel", rStatus.getDisplayName());
            rm.put("note", r.getNote());
            rm.put("customer", customerMap);
            rm.put("staff", staffMap);
            rm.put("earliestCheckin", earliestCheckin);
            rm.put("latestExpectedCheckout", latestExpectedCheckout);
            rm.put("actualCheckoutDate", (rStatus == RentalStatus.COMPLETED && settlementBill != null) ? settlementBill.getCreateDate() : null);
            rm.put("hasDifferentSchedules", scheduleSignatures.size() > 1);
            rm.put("hasOverdueDetail", hasOverdueDetail);
            rm.put("hasMovedDetail", hasMovedDetail);
            rm.put("detailCount", detailMaps.size());
            rm.put("activeRoomCount", rawDetails.stream().filter(d -> d.getStatus() != RentalDetailStatus.CANCELLED && d.getStatus() != RentalDetailStatus.MOVED).count());
            rm.put("rentalDetails", detailMaps);
            rm.put("bills", billMaps);
            rm.put("financialSummary", financialSummary);

            rentalViews.add(rm);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalRentals", totalRentals);
        summary.put("onlineBookings", onlineBookings);
        summary.put("walkInRentals", walkInRentals);
        summary.put("pendingRentals", pendingRentals);
        summary.put("confirmedRentals", confirmedRentals);
        summary.put("completedRentals", completedRentals);
        summary.put("cancelledRentals", cancelledRentals);
        summary.put("overdueRoomCount", overdueRoomCount);
        summary.put("totalNetRevenue", totalNetRevenue);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("summary", summary);
        result.put("rentals", rentalViews);
        return result;
    }

    private String formatVietnameseFullName(Users user, String fallback) {
        if (user == null) return fallback;
        String name = (AppUtils.safeTrim(user.getLastName()) + " " + AppUtils.safeTrim(user.getFirstName())).trim();
        return name.isEmpty() ? fallback : name;
    }

    private int normalizeStayHours(Integer stayLength) {
        return (stayLength == null || stayLength < MINIMUM_STAY_HOURS) ? MINIMUM_STAY_HOURS : stayLength;
    }

    private int calculateBillableHours(long stayMinutes) {
        if (stayMinutes <= 60) return MINIMUM_STAY_HOURS;
        long fullHours = stayMinutes / 60;
        long remainderMinutes = stayMinutes % 60;
        int rounded = (int) fullHours + (remainderMinutes > HOURLY_GRACE_MINUTES ? 1 : 0);
        return Math.max(MINIMUM_STAY_HOURS, rounded);
    }

    private double[] calculateRoomBreakdown(double roomUnitPrice, LocalDateTime checkIn, LocalDateTime checkOut,
                                            RentalType rentalType, boolean skipEarlyCheckinSurcharge) {
        if (checkIn == null || checkOut == null) return new double[]{0.0, 0.0, 0.0};
        double price = Math.max(roomUnitPrice, 0.0);

        if (rentalType == RentalType.DAILY) {
            long calendarDaysDiff = ChronoUnit.DAYS.between(checkIn.toLocalDate(), checkOut.toLocalDate());
            double earlyCiSurcharge = 0.0;
            if (!skipEarlyCheckinSurcharge) {
                int ciHour = checkIn.getHour();
                if (ciHour < 5) earlyCiSurcharge = 1.0;
                else if (ciHour < 9) earlyCiSurcharge = 0.5;
                else if (ciHour < 14) earlyCiSurcharge = 0.3;
            }

            double baseNights;
            double lateCoSurcharge = 0.0;
            if (calendarDaysDiff <= 0) {
                baseNights = 1.0;
            } else {
                baseNights = calendarDaysDiff;
                int coMinutes = checkOut.getHour() * 60 + checkOut.getMinute();
                if (coMinutes > 1080) lateCoSurcharge = 1.0;
                else if (coMinutes > 900) lateCoSurcharge = 0.5;
                else if (coMinutes > 720) lateCoSurcharge = 0.3;
            }

            double totalRoom = price * (baseNights + earlyCiSurcharge + lateCoSurcharge);
            return new double[]{totalRoom, price * earlyCiSurcharge, price * lateCoSurcharge};
        }

        long stayMinutes = Math.max(1, ChronoUnit.MINUTES.between(checkIn, checkOut));
        int finalHours = calculateBillableHours(stayMinutes);
        return new double[]{price * finalHours, 0.0, 0.0};
    }
}