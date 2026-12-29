package com.billwise.auth.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class EmailService {

    public record EmailDeliveryResult(boolean sent, String provider, String message) {}

    @Autowired(required = false)
    private JavaMailSender mailSender;

    @Value("${spring.mail.host:smtp.gmail.com}")
    private String mailHost;

    @Value("${spring.mail.username:}")
    private String mailSenderUsername;

    @Value("${spring.mail.password:}")
    private String mailSenderPassword;

    @Value("${billwise.email.webhook-url:${EMAIL_WEBHOOK_URL:}}")
    private String webhookUrl;

    @Value("${billwise.email.webhook-secret:${EMAIL_WEBHOOK_SECRET:}}")
    private String webhookSecret;

    @Value("${billwise.email.brevo-api-key:${BREVO_API_KEY:}}")
    private String brevoApiKey;

    @Value("${billwise.email.resend-api-key:${RESEND_API_KEY:}}")
    private String resendApiKey;

    @Value("${billwise.email.from-email:${EMAIL_FROM:}}")
    private String fromEmail;

    private com.billwise.common.util.EmailHttpDispatcher httpDispatcher =
            new com.billwise.common.util.EmailHttpDispatcher();

    /**
     * Sends a 6-digit verification OTP code to the recipient's email via Gmail SMTP.
     * Uses clean plain text email to maximize deliverability and avoid spam filters.
     * If SMTP credentials are not configured or sending fails, gracefully falls back to dev logging.
     *
     * @param toEmail The destination email
     * @param otpCode The 6-digit numeric OTP
     * @param expiryMinutes Validity in minutes (default 10)
     * @return true if real email was sent via Gmail SMTP, false if simulated/fallback
     */
    public boolean sendSignupOtpEmail(String toEmail, String otpCode, int expiryMinutes) {
        return dispatchSignupOtpEmail(toEmail, otpCode, expiryMinutes).sent();
    }

    public EmailDeliveryResult dispatchSignupOtpEmail(String toEmail, String otpCode, int expiryMinutes) {
        String subject = "Your BillWise verification code: " + otpCode;
        String body =
                "Hello,\n\n" +
                "Your BillWise verification code is: " + otpCode + "\n\n" +
                "This code is valid for " + expiryMinutes + " minutes. Please enter it in the signup screen to verify your email address.\n\n" +
                "If you did not request this verification code, please ignore this email.\n\n" +
                "— The BillWise Team";
        return dispatchPlainEmail(toEmail, subject, body, "SIGNUP OTP");
    }

    public boolean sendSignupOtpEmail(String toEmail, String otpCode) {
        return sendSignupOtpEmail(toEmail, otpCode, 10);
    }

    /**
     * Sends a 6-digit password reset OTP code to the user's registered email.
     *
     * @param toEmail Destination email
     * @param otpCode 6-digit numeric OTP code
     * @param expiryMinutes Expiration in minutes (default 15)
     * @return true if sent via real SMTP, false if dev fallback
     */
    public boolean sendPasswordResetOtpEmail(String toEmail, String otpCode, int expiryMinutes) {
        return dispatchPasswordResetOtpEmail(toEmail, otpCode, expiryMinutes).sent();
    }

    public EmailDeliveryResult dispatchPasswordResetOtpEmail(String toEmail, String otpCode, int expiryMinutes) {
        String subject = "BillWise Password Reset Code: " + otpCode;
        String body =
                "Hello,\n\n" +
                "We received a request to reset the password for your BillWise account.\n\n" +
                "Your 6-digit Password Reset OTP is: " + otpCode + "\n\n" +
                "This code will expire in " + expiryMinutes + " minutes. Enter this code on the password reset screen to set your new password.\n\n" +
                "If you did not request a password reset, please ignore this email or contact your administrator immediately.\n\n" +
                "— The BillWise Security Team";
        return dispatchPlainEmail(toEmail, subject, body, "PASSWORD RESET OTP");
    }

    public boolean sendPasswordResetOtpEmail(String toEmail, String otpCode) {
        return sendPasswordResetOtpEmail(toEmail, otpCode, 15);
    }

    /**
     * Sends a 6-digit verification code to the user's new email address when changing account email.
     * Includes clear security warnings about transfer of account credentials and alerts.
     *
     * @param newEmail The new destination email
     * @param currentUsername The username requesting the change
     * @param otpCode 6-digit numeric OTP code
     * @param expiryMinutes Validity in minutes (default 10)
     * @return true if sent via real SMTP, false if dev fallback
     */
    public boolean sendEmailChangeOtpEmail(String newEmail, String currentUsername, String otpCode, int expiryMinutes) {
        return dispatchEmailChangeOtpEmail(newEmail, currentUsername, otpCode, expiryMinutes).sent();
    }

    public EmailDeliveryResult dispatchEmailChangeOtpEmail(String newEmail, String currentUsername, String otpCode, int expiryMinutes) {
        String subject = "BillWise Security: Verification Code to Update Account Email (" + otpCode + ")";
        String body =
                "Hello @" + currentUsername + ",\n\n" +
                "A request was made to update your registered BillWise account email to this address (" + newEmail + ").\n\n" +
                "Your 6-digit Email Verification OTP is: " + otpCode + "\n\n" +
                "⚠️ IMPORTANT SECURITY NOTICE:\n" +
                "Confirming this change will transfer all future GST filing alerts, verification codes, and login recovery links to this email address.\n\n" +
                "This code will expire in " + expiryMinutes + " minutes. If you did not initiate this change, please ignore this email and your current account email will remain unchanged.\n\n" +
                "— The BillWise Security Team";
        return dispatchPlainEmail(newEmail, subject, body, "EMAIL CHANGE OTP");
    }

    protected EmailDeliveryResult dispatchPlainEmail(String toEmail, String subject, String body, String logLabel) {
        String cleanTo = toEmail == null ? "" : toEmail.trim();
        var cfg = com.billwise.common.util.EmailHttpDispatcher.EmailTransportConfig.of(
                webhookUrl,
                webhookSecret,
                brevoApiKey,
                resendApiKey,
                fromEmail,
                mailSenderUsername
        );

        var httpsOutcome = httpDispatcher.trySendHttps(cfg, cleanTo, subject, body);
        if (httpsOutcome.sent()) {
            log.info("[{} DELIVERED] Email dispatched to [{}] via HTTPS ({})", logLabel, cleanTo, httpsOutcome.provider());
            return new EmailDeliveryResult(true, httpsOutcome.provider(), httpsOutcome.message());
        }

        boolean smtpConfigured = isSmtpConfigured();
        if (!smtpConfigured) {
            String err = com.billwise.common.util.EmailHttpDispatcher.buildDeliveryFailureMessage(cfg, httpsOutcome, false, null);
            log.warn("[{} NOT SENT] to {}: {}", logLabel, cleanTo, err);
            return new EmailDeliveryResult(false, httpsOutcome.attemptedHttps() ? httpsOutcome.provider() : "NONE", err);
        }

        try {
            if (mailSender instanceof org.springframework.mail.javamail.JavaMailSenderImpl impl) {
                String normalized = com.billwise.common.util.EmailHttpDispatcher.normalizeSmtpPassword(
                        mailHost,
                        impl.getPassword() != null ? impl.getPassword() : mailSenderPassword
                );
                if (normalized != null && !normalized.equals(impl.getPassword())) {
                    impl.setPassword(normalized);
                }
            }

            SimpleMailMessage message = new SimpleMailMessage();
            String senderAddr = (fromEmail != null && !fromEmail.trim().isEmpty())
                    ? fromEmail.trim()
                    : mailSenderUsername.trim();
            message.setFrom(senderAddr);
            message.setTo(cleanTo);
            message.setSubject(subject);
            message.setText(body);

            mailSender.send(message);
            log.info("[{} DELIVERED] Email dispatched to [{}] via SMTP", logLabel, cleanTo);
            return new EmailDeliveryResult(true, "SMTP", "Email sent via SMTP");
        } catch (Exception e) {
            String err = com.billwise.common.util.EmailHttpDispatcher.buildDeliveryFailureMessage(cfg, httpsOutcome, true, e);
            log.warn("[{} FAILED] Could not deliver email to {}: {}", logLabel, cleanTo, err);
            return new EmailDeliveryResult(false, "SMTP", err);
        }
    }

    private boolean isSmtpConfigured() {
        return mailSender != null
                && mailSenderUsername != null
                && !mailSenderUsername.trim().isEmpty()
                && (mailSenderPassword == null || !mailSenderPassword.trim().isEmpty()
                || (mailSender instanceof org.springframework.mail.javamail.JavaMailSenderImpl impl
                && impl.getPassword() != null && !impl.getPassword().trim().isEmpty()));
    }

    public boolean sendEmailChangeOtpEmail(String newEmail, String currentUsername, String otpCode) {
        return sendEmailChangeOtpEmail(newEmail, currentUsername, otpCode, 10);
    }
}
