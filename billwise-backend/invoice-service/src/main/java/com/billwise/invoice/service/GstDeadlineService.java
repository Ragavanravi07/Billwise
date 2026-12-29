package com.billwise.invoice.service;

import com.billwise.common.util.GstValidationUtil;
import com.billwise.invoice.dto.SalesInvoiceDtos.Gstr3bSummaryDto;
import com.billwise.invoice.entity.GstDeadline;
import com.billwise.invoice.entity.GstReminderPreference;
import com.billwise.invoice.entity.Invoice;
import com.billwise.invoice.entity.SalesInvoice;
import com.billwise.invoice.repository.GstDeadlineRepository;
import com.billwise.invoice.repository.GstReminderPreferenceRepository;
import com.billwise.invoice.repository.InvoiceRepository;
import com.billwise.invoice.repository.SalesInvoiceRepository;
import com.billwise.invoice.security.AuthenticatedUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class GstDeadlineService {

    private final GstDeadlineRepository gstDeadlineRepository;
    private final InvoiceRepository invoiceRepository;
    private final SalesInvoiceRepository salesInvoiceRepository;
    private final GstReminderPreferenceRepository reminderPreferenceRepository;
    private final GstFilingEmailService gstFilingEmailService;
    private final GstrSummaryService gstrSummaryService;
    private final RestTemplateBuilder restTemplateBuilder;

    @Value("${billwise.auth-service-url:http://localhost:8082}")
    private String authServiceUrl;

    @Value("${billwise.jwt.secret:billwise-super-secret-jwt-signing-key-for-gst-saas-2026-production-grade}")
    private String internalSecret;

    @Value("${billwise.gst-reminders.enabled:true}")
    private boolean scheduledRemindersEnabled;

    public static final BigDecimal FIVE_CRORE = new BigDecimal("50000000");

    public List<Map<String, Object>> getAllDeadlines() {
        return gstDeadlineRepository.findAll().stream()
                .sorted(Comparator.comparing(GstDeadline::getDueDate))
                .map(this::toResponse)
                .toList();
    }

    public Map<String, Object> getPersonalizedDeadlines(AuthenticatedUser user) {
        return getPersonalizedDeadlines(user, null);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> getPersonalizedDeadlines(AuthenticatedUser user, String authHeader) {
        String merchantId = user != null ? user.getMerchantId() : null;
        String preferenceKey = resolvePreferenceKey(user);
        GstReminderPreference pref = preferenceKey != null
                ? reminderPreferenceRepository.findById(preferenceKey).orElse(null)
                : null;

        Map<String, Object> authProfile = fetchCurrentUserProfile(authHeader);
        Map<String, Object> profileMerchant = authProfile.get("merchant") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : Map.of();

        String gstin = stringVal(profileMerchant.get("gstin"));
        String stateCode = stringVal(profileMerchant.get("stateCode"));
        String stateName = stringVal(profileMerchant.get("state"));
        String taxpayerType = "REGULAR";
        String turnoverSlab = "UP_TO_1_5_CR";
        String filingFrequency = pref != null && pref.getFilingFrequency() != null
                ? normalizeFrequency(pref.getFilingFrequency())
                : "MONTHLY";
        boolean emailReminders = pref == null || pref.isEmailRemindersEnabled();
        String customEmail = pref != null && pref.getCustomReminderEmail() != null
                ? pref.getCustomReminderEmail().trim()
                : "";

        BigDecimal recordedTurnover = BigDecimal.ZERO;
        if (merchantId != null && !merchantId.isBlank()) {
            recordedTurnover = computeCurrentFySalesTurnover(merchantId, LocalDate.now(ZoneId.of("Asia/Kolkata")));

            if (gstin.isBlank()) {
                List<Invoice> invoices = invoiceRepository.findByMerchantId(merchantId);
                Optional<Invoice> firstInvWithGstin = invoices.stream()
                        .filter(inv -> inv.getGstin() != null && inv.getGstin().length() >= 2)
                        .findFirst();
                if (firstInvWithGstin.isPresent()) {
                    gstin = firstInvWithGstin.get().getGstin();
                }
            }
        }

        if (gstin.isBlank()) {
            gstin = "27AAACB2234P1Z8";
        }
        if (stateCode.isBlank() && gstin.length() >= 2) {
            stateCode = gstin.substring(0, 2);
        }
        if (stateCode.isBlank()) {
            stateCode = "27";
        }
        if (stateName.isBlank()) {
            stateName = GstValidationUtil.getStateFromStateCode(stateCode);
        }

        if (recordedTurnover.compareTo(FIVE_CRORE) >= 0) {
            turnoverSlab = "ABOVE_5_CR";
            filingFrequency = "MONTHLY";
        }

        BigDecimal threshold = FIVE_CRORE;
        double percentage = threshold.compareTo(BigDecimal.ZERO) > 0
                ? recordedTurnover.divide(threshold, 4, RoundingMode.HALF_UP).multiply(new BigDecimal("100")).doubleValue()
                : 0.0;
        boolean isExceeded = recordedTurnover.compareTo(threshold) >= 0;

        List<Map<String, Object>> schedule = GstDeadlineRuleEngine.generateSchedule(
                gstin,
                stateCode,
                taxpayerType,
                turnoverSlab,
                filingFrequency,
                LocalDate.now(ZoneId.of("Asia/Kolkata"))
        );

        String accountEmail = stringVal(authProfile.get("email"));
        if (accountEmail.isBlank()) {
            accountEmail = stringVal(profileMerchant.get("contactEmail"));
        }
        String effectiveEmail = !customEmail.isBlank() ? customEmail : accountEmail;
        String tradeName = !stringVal(profileMerchant.get("tradeName")).isBlank()
                ? stringVal(profileMerchant.get("tradeName"))
                : stringVal(authProfile.get("tradeName"));
        String legalName = !stringVal(profileMerchant.get("legalName")).isBlank()
                ? stringVal(profileMerchant.get("legalName"))
                : (!tradeName.isBlank() ? tradeName : (user != null ? user.getUsername() + " Enterprise" : "BillWise Enterprise"));

        Map<String, Object> merchantInfo = new LinkedHashMap<>();
        merchantInfo.put("legalName", legalName);
        merchantInfo.put("tradeName", tradeName);
        merchantInfo.put("gstin", gstin);
        merchantInfo.put("state", stateName);
        merchantInfo.put("stateCode", stateCode);
        merchantInfo.put("stateCategory", GstDeadlineRuleEngine.getStateCategoryName(stateCode));
        merchantInfo.put("taxpayerType", taxpayerType);
        merchantInfo.put("turnoverSlab", turnoverSlab);
        merchantInfo.put("filingFrequency", filingFrequency);
        merchantInfo.put("autoBumpedToMonthly", isExceeded);
        merchantInfo.put("emailRemindersEnabled", emailReminders);
        merchantInfo.put("customReminderEmail", customEmail);
        merchantInfo.put("accountEmail", accountEmail);
        merchantInfo.put("contactEmail", effectiveEmail);
        merchantInfo.put("smtpConfigured", gstFilingEmailService.isSmtpConfigured());

        Map<String, Object> turnoverStats = new LinkedHashMap<>();
        turnoverStats.put("currentFyTurnover", recordedTurnover);
        turnoverStats.put("statutoryThreshold", threshold);
        turnoverStats.put("percentageOfThreshold", Math.min(percentage, 100.0));
        turnoverStats.put("rawPercentage", percentage);
        turnoverStats.put("isThresholdExceeded", isExceeded);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("merchantInfo", merchantInfo);
        response.put("turnoverStats", turnoverStats);
        response.put("deadlines", schedule);
        return response;
    }

    public boolean triggerTestReminder(AuthenticatedUser user) {
        Map<String, Object> res = triggerFilingReminder(user, null, null);
        return Boolean.TRUE.equals(res.get("sentViaEmail"));
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> triggerFilingReminder(AuthenticatedUser user, String authHeader, String overrideEmail) {
        String merchantId = user != null ? user.getMerchantId() : null;
        String preferenceKey = resolvePreferenceKey(user);
        GstReminderPreference pref = preferenceKey != null
                ? reminderPreferenceRepository.findById(preferenceKey).orElse(null)
                : null;

        Map<String, Object> personalized = getPersonalizedDeadlines(user, authHeader);
        Map<String, Object> merchantInfo = (Map<String, Object>) personalized.get("merchantInfo");
        List<Map<String, Object>> deadlines = (List<Map<String, Object>>) personalized.get("deadlines");

        String recipientEmail = "";
        if (overrideEmail != null && !overrideEmail.trim().isBlank()) {
            recipientEmail = overrideEmail.trim();
        } else if (pref != null && pref.getCustomReminderEmail() != null && !pref.getCustomReminderEmail().isBlank()) {
            recipientEmail = pref.getCustomReminderEmail().trim();
        } else {
            recipientEmail = stringVal(merchantInfo.get("contactEmail"));
        }

        if (recipientEmail.isBlank() && user != null) {
            recipientEmail = resolveEmailFromInternalRecipients(user.getMerchantId(), user.getUsername());
        }

        if (recipientEmail.isBlank() || !recipientEmail.contains("@")) {
            Map<String, Object> missing = new LinkedHashMap<>();
            missing.put("success", false);
            missing.put("sentViaEmail", false);
            missing.put("smtpConfigured", gstFilingEmailService.isSmtpConfigured());
            missing.put("recipientEmail", recipientEmail);
            missing.put("message", "No valid email address found for your account. Enter a custom reminder email above and click Save & Send.");
            return missing;
        }

        Gstr3bSummaryDto gstr3bSummary = safeMonthlyGstr3bSummary(merchantId);
        String businessName = stringVal(merchantInfo.get("legalName"));
        String gstin = stringVal(merchantInfo.get("gstin"));
        String recipientName = user != null ? user.getUsername() : "Taxpayer";

        GstFilingEmailService.DispatchResult result = gstFilingEmailService.sendFilingReminderEmail(
                recipientEmail,
                recipientName,
                businessName,
                gstin,
                deadlines,
                gstr3bSummary,
                true
        );

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("success", result.sentViaEmail());
        response.put("sentViaEmail", result.sentViaEmail());
        response.put("smtpConfigured", gstFilingEmailService.isSmtpConfigured());
        response.put("recipientEmail", recipientEmail);
        response.put("message", result.message());
        return response;
    }

    public Map<String, Object> updateDeadlinePreferences(AuthenticatedUser user, Boolean emailRemindersEnabled, String filingFrequency) {
        return updateDeadlinePreferences(user, emailRemindersEnabled, filingFrequency, null);
    }

    public Map<String, Object> updateDeadlinePreferences(
            AuthenticatedUser user,
            Boolean emailRemindersEnabled,
            String filingFrequency,
            String customReminderEmail
    ) {
        String preferenceKey = resolvePreferenceKey(user);
        GstReminderPreference pref = preferenceKey != null
                ? reminderPreferenceRepository.findById(preferenceKey).orElse(new GstReminderPreference())
                : new GstReminderPreference();

        if (pref.getId() == null) {
            pref.setId(preferenceKey != null ? preferenceKey : "default");
            pref.setMerchantId(user != null ? user.getMerchantId() : null);
        }

        if (emailRemindersEnabled != null) {
            pref.setEmailRemindersEnabled(emailRemindersEnabled);
        }
        if (filingFrequency != null && !filingFrequency.isBlank()) {
            pref.setFilingFrequency(normalizeFrequency(filingFrequency));
        }
        if (customReminderEmail != null) {
            String trimmedEmail = customReminderEmail.trim();
            if (!trimmedEmail.isEmpty() && !trimmedEmail.contains("@")) {
                throw new IllegalArgumentException("Custom reminder email must be a valid email address.");
            }
            pref.setCustomReminderEmail(trimmedEmail.isEmpty() ? null : trimmedEmail);
        }
        pref.setUpdatedAt(Instant.now());

        if (preferenceKey != null) {
            reminderPreferenceRepository.save(pref);
        }

        Map<String, Object> updated = new LinkedHashMap<>();
        updated.put("emailRemindersEnabled", pref.isEmailRemindersEnabled());
        updated.put("filingFrequency", pref.getFilingFrequency());
        updated.put("customReminderEmail", pref.getCustomReminderEmail() != null ? pref.getCustomReminderEmail() : "");
        updated.put("saved", preferenceKey != null);
        return updated;
    }

    /**
     * Runs daily at 09:00 AM IST to notify active merchants with deadlines in 0, 1, or 3 days.
     */
    @Scheduled(cron = "0 0 9 * * *", zone = "Asia/Kolkata")
    public void dispatchScheduledGstFilingReminders() {
        if (!scheduledRemindersEnabled || !gstFilingEmailService.isSmtpConfigured()) {
            log.debug("Scheduled GST filing reminder skipped (enabled={}, smtpConfigured={})",
                    scheduledRemindersEnabled, gstFilingEmailService.isSmtpConfigured());
            return;
        }

        List<Map<String, Object>> recipients = fetchInternalRecipients();
        if (recipients.isEmpty()) {
            return;
        }

        Map<String, List<Map<String, Object>>> recipientsByMerchant = new LinkedHashMap<>();
        for (Map<String, Object> r : recipients) {
            String mId = stringVal(r.get("merchantId"));
            if (!mId.isBlank()) {
                recipientsByMerchant.computeIfAbsent(mId, k -> new ArrayList<>()).add(r);
            }
        }

        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        String todayKey = today.toString();

        for (Map.Entry<String, List<Map<String, Object>>> entry : recipientsByMerchant.entrySet()) {
            String merchantId = entry.getKey();
            List<Map<String, Object>> merchantRecipients = entry.getValue();

            GstReminderPreference pref = reminderPreferenceRepository.findById(merchantId)
                    .orElseGet(() -> {
                        GstReminderPreference created = new GstReminderPreference();
                        created.setId(merchantId);
                        created.setMerchantId(merchantId);
                        return created;
                    });

            if (!pref.isEmailRemindersEnabled()) {
                continue;
            }

            String businessName = stringVal(merchantRecipients.get(0).get("tradeName"));
            String recipientGstin = stringVal(merchantRecipients.get(0).get("gstin"));
            String recipientStateCode = stringVal(merchantRecipients.get(0).get("stateCode"));
            List<Map<String, Object>> schedule = computeMerchantSchedule(merchantId, recipientGstin, recipientStateCode, pref, today);
            List<Map<String, Object>> urgentDeadlines = schedule.stream()
                    .filter(d -> {
                        Object daysObj = d.get("daysRemaining");
                        if (daysObj instanceof Number n) {
                            long days = n.longValue();
                            return days == 0L || days == 1L || days == 3L;
                        }
                        return false;
                    })
                    .toList();

            if (urgentDeadlines.isEmpty()) {
                continue;
            }

            Map<String, String> notified = pref.getLastNotifiedDates() != null
                    ? pref.getLastNotifiedDates()
                    : new HashMap<>();

            List<Map<String, Object>> pendingToNotify = urgentDeadlines.stream()
                    .filter(d -> {
                        String key = d.getOrDefault("formName", "") + "_" + d.getOrDefault("dueDate", "");
                        return !todayKey.equals(notified.get(key));
                    })
                    .toList();

            if (pendingToNotify.isEmpty()) {
                continue;
            }

            String gstin = !recipientGstin.isBlank() ? recipientGstin : resolveMerchantGstin(merchantId);
            Gstr3bSummaryDto summary = safeMonthlyGstr3bSummary(merchantId);

            Set<String> targetEmails = new LinkedHashSet<>();
            Map<String, String> emailToName = new HashMap<>();
            for (Map<String, Object> r : merchantRecipients) {
                String e = stringVal(r.get("email"));
                if (!e.isBlank() && e.contains("@")) {
                    targetEmails.add(e.toLowerCase());
                    emailToName.putIfAbsent(e.toLowerCase(), stringVal(r.get("username")));
                }
            }
            if (pref.getCustomReminderEmail() != null && pref.getCustomReminderEmail().contains("@")) {
                String customLower = pref.getCustomReminderEmail().trim().toLowerCase();
                targetEmails.add(customLower);
                emailToName.putIfAbsent(customLower, "Business Admin");
            }

            boolean anySent = false;
            for (String email : targetEmails) {
                GstFilingEmailService.DispatchResult res = gstFilingEmailService.sendFilingReminderEmail(
                        email,
                        emailToName.getOrDefault(email, "Taxpayer"),
                        businessName,
                        gstin,
                        pendingToNotify,
                        summary,
                        false
                );
                if (res.sentViaEmail()) {
                    anySent = true;
                }
            }

            if (anySent) {
                for (Map<String, Object> d : pendingToNotify) {
                    String key = d.getOrDefault("formName", "") + "_" + d.getOrDefault("dueDate", "");
                    notified.put(key, todayKey);
                }
                pref.setLastNotifiedDates(notified);
                pref.setUpdatedAt(Instant.now());
                reminderPreferenceRepository.save(pref);
            }
        }
    }

    private List<Map<String, Object>> computeMerchantSchedule(
            String merchantId,
            String knownGstin,
            String knownStateCode,
            GstReminderPreference pref,
            LocalDate today
    ) {
        String gstin = (knownGstin != null && !knownGstin.isBlank()) ? knownGstin.trim() : resolveMerchantGstin(merchantId);
        String stateCode = (knownStateCode != null && !knownStateCode.isBlank())
                ? knownStateCode.trim()
                : (gstin.length() >= 2 ? gstin.substring(0, 2) : "27");
        String filingFrequency = pref != null && pref.getFilingFrequency() != null
                ? normalizeFrequency(pref.getFilingFrequency())
                : "MONTHLY";
        String turnoverSlab = "UP_TO_1_5_CR";

        BigDecimal recordedTurnover = computeCurrentFySalesTurnover(merchantId, today);

        if (recordedTurnover.compareTo(FIVE_CRORE) >= 0) {
            turnoverSlab = "ABOVE_5_CR";
            filingFrequency = "MONTHLY";
        }

        return GstDeadlineRuleEngine.generateSchedule(
                gstin,
                stateCode,
                "REGULAR",
                turnoverSlab,
                filingFrequency,
                today
        );
    }

    private BigDecimal computeCurrentFySalesTurnover(String merchantId, LocalDate referenceDate) {
        if (merchantId == null || merchantId.isBlank()) {
            return BigDecimal.ZERO;
        }
        LocalDate ref = referenceDate != null ? referenceDate : LocalDate.now(ZoneId.of("Asia/Kolkata"));
        int fyStartYear = ref.getMonthValue() >= 4 ? ref.getYear() : ref.getYear() - 1;
        LocalDate fyStart = LocalDate.of(fyStartYear, 4, 1);
        LocalDate fyEnd = LocalDate.of(fyStartYear + 1, 3, 31);

        List<SalesInvoice> sales = salesInvoiceRepository.findByMerchantId(merchantId);
        return sales.stream()
                .filter(s -> !"Cancelled".equalsIgnoreCase(s.getStatus()))
                .filter(s -> s.getInvoiceDate() == null || (!s.getInvoiceDate().isBefore(fyStart) && !s.getInvoiceDate().isAfter(fyEnd)))
                .map(s -> s.getTaxableAmount() != null ? s.getTaxableAmount() : s.getTotalAmount())
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private String resolveMerchantGstin(String merchantId) {
        if (merchantId == null || merchantId.isBlank()) {
            return "27AAACB2234P1Z8";
        }
        return invoiceRepository.findByMerchantId(merchantId).stream()
                .map(Invoice::getGstin)
                .filter(g -> g != null && g.length() >= 2)
                .findFirst()
                .orElse("27AAACB2234P1Z8");
    }

    private Gstr3bSummaryDto safeMonthlyGstr3bSummary(String merchantId) {
        try {
            LocalDate now = LocalDate.now(ZoneId.of("Asia/Kolkata"));
            return gstrSummaryService.calculateNetLiability(merchantId, now.withDayOfMonth(1), now);
        } catch (Exception ex) {
            log.debug("Could not attach GSTR-3B summary to email reminder: {}", ex.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> fetchCurrentUserProfile(String authHeader) {
        if (authHeader == null || authHeader.isBlank() || authServiceUrl == null || authServiceUrl.isBlank()) {
            return Map.of();
        }
        try {
            RestTemplate rt = restTemplateBuilder
                    .setConnectTimeout(Duration.ofSeconds(4))
                    .setReadTimeout(Duration.ofSeconds(6))
                    .build();
            HttpHeaders headers = new HttpHeaders();
            headers.set("Authorization", authHeader);
            String baseUrl = authServiceUrl.replaceAll("/+$", "");
            try {
                ResponseEntity<Map> userResp = rt.exchange(
                        baseUrl + "/api/users/me",
                        HttpMethod.GET,
                        new HttpEntity<>(headers),
                        Map.class
                );
                if (userResp.getBody() != null) {
                    return userResp.getBody();
                }
            } catch (Exception primaryEx) {
                log.debug("Falling back from /api/users/me to /api/auth/me: {}", primaryEx.getMessage());
            }

            ResponseEntity<Map> resp = rt.exchange(
                    baseUrl + "/api/auth/me",
                    HttpMethod.GET,
                    new HttpEntity<>(headers),
                    Map.class
            );
            return resp.getBody() != null ? resp.getBody() : Map.of();
        } catch (Exception ex) {
            log.debug("Could not fetch profile from auth-service for deadline metadata: {}", ex.getMessage());
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> fetchInternalRecipients() {
        if (authServiceUrl == null || authServiceUrl.isBlank() || internalSecret == null || internalSecret.isBlank()) {
            return List.of();
        }
        try {
            RestTemplate rt = restTemplateBuilder
                    .setConnectTimeout(Duration.ofSeconds(5))
                    .setReadTimeout(Duration.ofSeconds(15))
                    .build();
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Internal-Secret", internalSecret);
            ResponseEntity<List> resp = rt.exchange(
                    authServiceUrl.replaceAll("/+$", "") + "/api/auth/internal/gst-reminder-recipients",
                    HttpMethod.GET,
                    new HttpEntity<>(headers),
                    List.class
            );
            if (resp.getBody() == null) {
                return List.of();
            }
            List<Map<String, Object>> result = new ArrayList<>();
            for (Object item : resp.getBody()) {
                if (item instanceof Map<?, ?> m) {
                    result.add((Map<String, Object>) m);
                }
            }
            return result;
        } catch (Exception ex) {
            log.warn("Failed to fetch GST reminder recipients from auth-service: {}", ex.getMessage());
            return List.of();
        }
    }

    private String resolveEmailFromInternalRecipients(String merchantId, String username) {
        List<Map<String, Object>> recipients = fetchInternalRecipients();
        for (Map<String, Object> r : recipients) {
            String u = stringVal(r.get("username"));
            String m = stringVal(r.get("merchantId"));
            String e = stringVal(r.get("email"));
            if (!e.isBlank() && ((username != null && username.equalsIgnoreCase(u))
                    || (merchantId != null && merchantId.equals(m)))) {
                return e;
            }
        }
        return "";
    }

    private String resolvePreferenceKey(AuthenticatedUser user) {
        if (user == null) return null;
        if (user.getMerchantId() != null && !user.getMerchantId().isBlank()) {
            return user.getMerchantId().trim();
        }
        if (user.getUsername() != null && !user.getUsername().isBlank()) {
            return "user:" + user.getUsername().trim().toLowerCase();
        }
        return null;
    }

    private String normalizeFrequency(String raw) {
        return "QRMP_QUARTERLY".equalsIgnoreCase(raw) ? "QRMP_QUARTERLY" : "MONTHLY";
    }

    private String stringVal(Object value) {
        return value != null ? String.valueOf(value).trim() : "";
    }

    private Map<String, Object> toResponse(GstDeadline d) {
        long daysRemaining = ChronoUnit.DAYS.between(LocalDate.now(), d.getDueDate());

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", d.getId());
        map.put("formName", d.getFormName());
        map.put("title", d.getTitle());
        map.put("frequency", d.getFrequency());
        map.put("dueDate", d.getDueDate().toString());
        map.put("daysRemaining", daysRemaining);
        map.put("status", daysRemaining < 0 ? "Overdue" : d.getStatus());
        map.put("description", d.getDescription());
        map.put("lateFeePerDay", d.getLateFeePerDay());
        map.put("maxPenalty", d.getMaxPenalty());
        map.put("impact", d.getImpact());
        map.put("isNearDeadline", daysRemaining >= 0 && daysRemaining <= 3);
        return map;
    }
}

