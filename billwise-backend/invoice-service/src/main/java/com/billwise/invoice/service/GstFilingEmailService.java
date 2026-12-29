package com.billwise.invoice.service;

import com.billwise.invoice.dto.SalesInvoiceDtos.Gstr3bSummaryDto;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
public class GstFilingEmailService {

    @Autowired(required = false)
    private JavaMailSender mailSender;

    @Value("${spring.mail.username:}")
    private String mailSenderUsername;

    public boolean isSmtpConfigured() {
        return mailSender != null && mailSenderUsername != null && !mailSenderUsername.trim().isEmpty();
    }

    public record DispatchResult(boolean sentViaEmail, String message) {}

    /**
     * Dispatches a structured GST return filing reminder email to the taxpayer/accountant.
     */
    public DispatchResult sendFilingReminderEmail(
            String toEmail,
            String recipientName,
            String businessName,
            String gstin,
            List<Map<String, Object>> deadlines,
            Gstr3bSummaryDto gstr3bSummary,
            boolean isManualTrigger
    ) {
        if (toEmail == null || toEmail.trim().isEmpty() || !toEmail.contains("@")) {
            return new DispatchResult(false, "Valid recipient email address is required to send GST reminder.");
        }

        String cleanTo = toEmail.trim();
        String subject = isManualTrigger
                ? "BillWise GST Filing Summary & Return Deadlines — " + (businessName != null ? businessName : "Your Business")
                : "Action Required: Upcoming GST Return Filing Deadline — " + (businessName != null ? businessName : "BillWise Alert");

        String body = buildReminderBody(recipientName, businessName, gstin, deadlines, gstr3bSummary);

        if (!isSmtpConfigured()) {
            log.info("[GST REMINDER SIMULATOR] SMTP not configured. Would send '{}' to [{}]\n{}", subject, cleanTo, body);
            return new DispatchResult(
                    false,
                    "Reminder generated for " + cleanTo + ", but SMTP mail credentials (SPRING_MAIL_USERNAME / SPRING_MAIL_PASSWORD) are not configured on invoice-service yet."
            );
        }

        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(mailSenderUsername.trim());
            message.setTo(cleanTo);
            message.setSubject(subject);
            message.setText(body);
            mailSender.send(message);
            log.info("GST filing reminder email dispatched to [{}] for GSTIN [{}]", cleanTo, gstin);
            return new DispatchResult(true, "GST filing reminder email sent to " + cleanTo + "!");
        } catch (Exception ex) {
            log.warn("Failed to deliver GST reminder email to [{}]: {}", cleanTo, ex.getMessage());
            return new DispatchResult(false, "Failed to send email via SMTP (" + ex.getMessage() + "). Check SPRING_MAIL_* credentials.");
        }
    }

    private String buildReminderBody(
            String recipientName,
            String businessName,
            String gstin,
            List<Map<String, Object>> deadlines,
            Gstr3bSummaryDto summary
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("Hello ").append(recipientName != null && !recipientName.isBlank() ? recipientName : "Taxpayer").append(",\n\n");
        sb.append("This is your BillWise GST Return Filing Reminder for ")
                .append(businessName != null && !businessName.isBlank() ? businessName : "your business")
                .append(gstin != null && !gstin.isBlank() ? " (GSTIN: " + gstin + ")" : "")
                .append(".\n\n");

        sb.append("=== UPCOMING STATUTORY GST DEADLINES ===\n");
        if (deadlines == null || deadlines.isEmpty()) {
            sb.append("- No upcoming deadlines found in current schedule.\n");
        } else {
            int limit = Math.min(4, deadlines.size());
            for (int i = 0; i < limit; i++) {
                Map<String, Object> d = deadlines.get(i);
                sb.append(String.format("- %s (%s): Due %s (%s days remaining) | Late Fee: Rs. %s/day\n",
                        d.getOrDefault("formName", "GST Return"),
                        d.getOrDefault("title", ""),
                        d.getOrDefault("dueDate", ""),
                        d.getOrDefault("daysRemaining", "?"),
                        d.getOrDefault("lateFeePerDay", 50)));
            }
        }

        if (summary != null) {
            sb.append("\n=== CURRENT MONTH TAX SUMMARY (GSTR-3B ESTIMATE) ===\n");
            sb.append("Period: ").append(summary.getFromDate()).append(" to ").append(summary.getToDate()).append("\n");
            sb.append("Total Output GST (Sales): Rs. ").append(nz(summary.getTotalOutputTax())).append("\n");
            sb.append("Eligible Input Tax Credit (Purchases): Rs. ").append(nz(summary.getTotalEligibleItc())).append("\n");
            sb.append("Blocked ITC (Sec 17(5)): Rs. ").append(nz(summary.getTotalIneligibleItc())).append("\n");
            if ("PAYABLE".equalsIgnoreCase(summary.getLiabilityType())) {
                sb.append("Estimated Net GST Payable: Rs. ").append(nz(summary.getNetPayableAmount())).append("\n");
            } else {
                sb.append("Excess ITC Carry Forward: Rs. ").append(nz(summary.getCarryForwardCreditAmount())).append("\n");
            }
        }

        sb.append("\nNext Steps to File GST:\n");
        sb.append("1. Open BillWise -> GSTR-1 Report and export your outward supply CSV tables.\n");
        sb.append("2. Verify Eligible vs. Blocked ITC on GSTR-3B Netting.\n");
        sb.append("3. File GSTR-1 / GSTR-3B on https://www.gst.gov.in before the due date to avoid late fees.\n\n");
        sb.append("— The BillWise GST Compliance Team");
        return sb.toString();
    }

    private BigDecimal nz(BigDecimal v) {
        return v != null ? v : BigDecimal.ZERO;
    }
}
