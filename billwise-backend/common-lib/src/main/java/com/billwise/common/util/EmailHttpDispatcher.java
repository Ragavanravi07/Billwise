package com.billwise.common.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Shared HTTPS (port 443) email transport dispatcher for BillWise microservices.
 * Cloud platforms such as Render's free tier block outbound SMTP ports (25/465/587),
 * so transactional OTP and GST alert emails use HTTPS APIs (Webhook / Brevo / Resend)
 * whenever configured, before falling back to SMTP.
 */
@Slf4j
public class EmailHttpDispatcher {

    private static final String BREVO_ENDPOINT = "https://api.brevo.com/v3/smtp/email";
    private static final String RESEND_ENDPOINT = "https://api.resend.com/emails";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

    @FunctionalInterface
    public interface HttpJsonTransport {
        HttpJsonResponse postJson(String url, Map<String, String> headers, String jsonBody)
                throws IOException, InterruptedException;
    }

    public record HttpJsonResponse(int statusCode, String contentType, String body) {}

    public record EmailTransportConfig(
            String webhookUrl,
            String webhookSecret,
            String brevoApiKey,
            String resendApiKey,
            String fromEmail,
            String fallbackFromEmail,
            String senderName
    ) {
        public static EmailTransportConfig of(
                String webhookUrl,
                String webhookSecret,
                String brevoApiKey,
                String resendApiKey,
                String fromEmail,
                String fallbackFromEmail
        ) {
            return new EmailTransportConfig(
                    webhookUrl, webhookSecret, brevoApiKey, resendApiKey,
                    fromEmail, fallbackFromEmail, "BillWise"
            );
        }
    }

    public record DispatchOutcome(
            boolean attemptedHttps,
            boolean sent,
            String provider,
            String message
    ) {}

    private final HttpJsonTransport transport;
    private final ObjectMapper objectMapper;

    public EmailHttpDispatcher() {
        this(defaultTransport(), new ObjectMapper());
    }

    public EmailHttpDispatcher(HttpJsonTransport transport, ObjectMapper objectMapper) {
        this.transport = transport != null ? transport : defaultTransport();
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    private static HttpJsonTransport defaultTransport() {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        return (url, headers, jsonBody) -> {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(REQUEST_TIMEOUT)
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody));

            headers.forEach(reqBuilder::header);

            HttpResponse<String> response = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            return new HttpJsonResponse(response.statusCode(), contentType, response.body());
        };
    }

    public static boolean isHttpsConfigured(EmailTransportConfig cfg) {
        if (cfg == null) {
            return false;
        }
        return isNotBlank(cfg.webhookUrl()) || isNotBlank(cfg.brevoApiKey()) || isNotBlank(cfg.resendApiKey());
    }

    /**
     * Normalizes copied 16-letter Gmail App Passwords ("xxxx xxxx xxxx xxxx") by removing whitespace
     * while leaving unrelated passwords untouched.
     */
    public static String normalizeSmtpPassword(String host, String password) {
        if (password == null) {
            return null;
        }
        String trimmed = password.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        String normalizedHost = host == null ? "" : host.toLowerCase(Locale.ROOT);
        if ((normalizedHost.isEmpty() || normalizedHost.contains("gmail"))
                && trimmed.matches("^[a-zA-Z]{4}(?:\\s+[a-zA-Z]{4}){3}$")) {
            return trimmed.replaceAll("\\s+", "");
        }
        return password;
    }

    public DispatchOutcome trySendHttps(EmailTransportConfig cfg, String toEmail, String subject, String textBody) {
        String cleanTo = trimToEmpty(toEmail);
        if (cleanTo.isEmpty() || !cleanTo.contains("@")) {
            return new DispatchOutcome(false, false, null, "Recipient email address is invalid.");
        }
        if (!isHttpsConfigured(cfg)) {
            return new DispatchOutcome(false, false, null, "No HTTPS email provider configured.");
        }

        String senderName = isNotBlank(cfg.senderName()) ? cfg.senderName().trim() : "BillWise";
        String resolvedFrom = firstNonBlank(cfg.fromEmail(), cfg.fallbackFromEmail());
        List<String> failures = new ArrayList<>();

        if (isNotBlank(cfg.webhookUrl())) {
            DispatchOutcome webhookOutcome = sendViaWebhook(
                    cfg.webhookUrl().trim(),
                    trimToEmpty(cfg.webhookSecret()),
                    resolvedFrom,
                    senderName,
                    cleanTo,
                    subject,
                    textBody
            );
            if (webhookOutcome.sent()) {
                return webhookOutcome;
            }
            failures.add("WEBHOOK: " + webhookOutcome.message());
        }

        if (isNotBlank(cfg.brevoApiKey())) {
            DispatchOutcome brevoOutcome = sendViaBrevo(
                    cfg.brevoApiKey().trim(),
                    resolvedFrom,
                    senderName,
                    cleanTo,
                    subject,
                    textBody
            );
            if (brevoOutcome.sent()) {
                return brevoOutcome;
            }
            failures.add("BREVO: " + brevoOutcome.message());
        }

        if (isNotBlank(cfg.resendApiKey())) {
            // Only use EMAIL_FROM for Resend; fall back to Resend's verified onboarding sender rather than an unverified webmail address.
            String resendFromEmail = trimToEmpty(cfg.fromEmail());
            DispatchOutcome resendOutcome = sendViaResend(
                    cfg.resendApiKey().trim(),
                    resendFromEmail,
                    senderName,
                    cleanTo,
                    subject,
                    textBody
            );
            if (resendOutcome.sent()) {
                return resendOutcome;
            }
            failures.add("RESEND: " + resendOutcome.message());
        }

        return new DispatchOutcome(true, false, "HTTPS", String.join(" | ", failures));
    }

    private DispatchOutcome sendViaWebhook(
            String webhookUrl,
            String webhookSecret,
            String fromEmail,
            String senderName,
            String toEmail,
            String subject,
            String textBody
    ) {
        if (!webhookUrl.startsWith("https://") && !webhookUrl.startsWith("http://")) {
            return new DispatchOutcome(true, false, "WEBHOOK", "EMAIL_WEBHOOK_URL must start with https:// or http://");
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("to", toEmail);
        if (!fromEmail.isEmpty()) {
            payload.put("from", fromEmail);
        }
        payload.put("senderName", senderName);
        payload.put("subject", trimToEmpty(subject));
        payload.put("text", textBody == null ? "" : textBody);
        if (!webhookSecret.isEmpty()) {
            payload.put("secret", webhookSecret);
        }

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "application/json");
        if (!webhookSecret.isEmpty()) {
            headers.put("X-Webhook-Secret", webhookSecret);
        }

        try {
            HttpJsonResponse resp = transport.postJson(webhookUrl, headers, objectMapper.writeValueAsString(payload));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String err = extractErrorSnippet(resp.body());
                return new DispatchOutcome(true, false, "WEBHOOK",
                        "HTTP " + resp.statusCode() + (err.isEmpty() ? "" : " - " + err));
            }

            String ct = trimToEmpty(resp.contentType()).toLowerCase(Locale.ROOT);
            String body = trimToEmpty(resp.body());
            if (ct.contains("text/html") || body.startsWith("<")) {
                return new DispatchOutcome(true, false, "WEBHOOK",
                        "Webhook returned HTML instead of JSON (for Google Apps Script Web App, set deployment access to 'Anyone').");
            }

            if (body.startsWith("{")) {
                JsonNode node = objectMapper.readTree(body);
                if ((node.has("ok") && !node.path("ok").asBoolean(true))
                        || (node.has("sent") && !node.path("sent").asBoolean(true))
                        || (node.has("success") && !node.path("success").asBoolean(true))) {
                    String err = node.path("error").asText(node.path("message").asText("Webhook rejected email payload"));
                    return new DispatchOutcome(true, false, "WEBHOOK", err);
                }
                if (node.hasNonNull("error") && !node.path("error").asText("").trim().isEmpty()) {
                    return new DispatchOutcome(true, false, "WEBHOOK", node.path("error").asText().trim());
                }
            }

            log.info("[EMAIL DELIVERED] Dispatched email to [{}] via HTTPS Webhook", toEmail);
            return new DispatchOutcome(true, true, "WEBHOOK", "Email dispatched via HTTPS Webhook");
        } catch (Exception e) {
            log.warn("[WEBHOOK EMAIL FAILED] to {}: {}", toEmail, e.getMessage());
            return new DispatchOutcome(true, false, "WEBHOOK", safeExceptionSummary(e));
        }
    }

    private DispatchOutcome sendViaBrevo(
            String apiKey,
            String fromEmail,
            String senderName,
            String toEmail,
            String subject,
            String textBody
    ) {
        if (fromEmail.isEmpty() || !fromEmail.contains("@")) {
            return new DispatchOutcome(true, false, "BREVO",
                    "EMAIL_FROM or SPRING_MAIL_USERNAME must be set to a verified sender email when using BREVO_API_KEY.");
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sender", Map.of("name", senderName, "email", fromEmail));
        payload.put("to", List.of(Map.of("email", toEmail)));
        payload.put("subject", trimToEmpty(subject));
        payload.put("textContent", textBody == null ? "" : textBody);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("api-key", apiKey);
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "application/json");

        try {
            HttpJsonResponse resp = transport.postJson(BREVO_ENDPOINT, headers, objectMapper.writeValueAsString(payload));
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                log.info("[EMAIL DELIVERED] Dispatched email to [{}] via Brevo HTTPS API", toEmail);
                return new DispatchOutcome(true, true, "BREVO", "Email dispatched via Brevo HTTPS API");
            }
            String err = extractErrorSnippet(resp.body());
            return new DispatchOutcome(true, false, "BREVO",
                    "HTTP " + resp.statusCode() + (err.isEmpty() ? "" : " - " + err));
        } catch (Exception e) {
            log.warn("[BREVO EMAIL FAILED] to {}: {}", toEmail, e.getMessage());
            return new DispatchOutcome(true, false, "BREVO", safeExceptionSummary(e));
        }
    }

    private DispatchOutcome sendViaResend(
            String apiKey,
            String fromEmail,
            String senderName,
            String toEmail,
            String subject,
            String textBody
    ) {
        String effectiveFrom = fromEmail.isEmpty()
                ? senderName + " <onboarding@resend.dev>"
                : (fromEmail.contains("<") ? fromEmail : senderName + " <" + fromEmail + ">");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("from", effectiveFrom);
        payload.put("to", List.of(toEmail));
        payload.put("subject", trimToEmpty(subject));
        payload.put("text", textBody == null ? "" : textBody);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + apiKey);
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "application/json");

        try {
            HttpJsonResponse resp = transport.postJson(RESEND_ENDPOINT, headers, objectMapper.writeValueAsString(payload));
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                log.info("[EMAIL DELIVERED] Dispatched email to [{}] via Resend HTTPS API", toEmail);
                return new DispatchOutcome(true, true, "RESEND", "Email dispatched via Resend HTTPS API");
            }
            String err = extractErrorSnippet(resp.body());
            return new DispatchOutcome(true, false, "RESEND",
                    "HTTP " + resp.statusCode() + (err.isEmpty() ? "" : " - " + err));
        } catch (Exception e) {
            log.warn("[RESEND EMAIL FAILED] to {}: {}", toEmail, e.getMessage());
            return new DispatchOutcome(true, false, "RESEND", safeExceptionSummary(e));
        }
    }

    public static String buildDeliveryFailureMessage(
            EmailTransportConfig cfg,
            DispatchOutcome httpsOutcome,
            boolean smtpConfigured,
            Exception smtpException
    ) {
        if (httpsOutcome != null && httpsOutcome.attemptedHttps() && !smtpConfigured) {
            return "Email delivery failed over HTTPS (" + httpsOutcome.message() + ").";
        }
        if (smtpException != null) {
            Throwable root = rootCause(smtpException);
            String msg = safeExceptionSummary(smtpException);
            boolean likelyPortBlocked = root instanceof ConnectException
                    || root instanceof SocketTimeoutException
                    || msg.toLowerCase(Locale.ROOT).contains("timed out")
                    || msg.toLowerCase(Locale.ROOT).contains("could not connect");
            String httpsHint = (httpsOutcome != null && httpsOutcome.attemptedHttps())
                    ? " Previous HTTPS attempt also failed: " + httpsOutcome.message() + "."
                    : " Render free tier blocks outbound SMTP port 587; set EMAIL_WEBHOOK_URL, BREVO_API_KEY, or RESEND_API_KEY in Render Environment.";
            if (likelyPortBlocked) {
                return "Could not reach SMTP mail server (" + msg + ")." + httpsHint;
            }
            if (msg.contains("535") || msg.toLowerCase(Locale.ROOT).contains("authentication failed")) {
                return "SMTP authentication failed. Check SPRING_MAIL_USERNAME and your 16-character Gmail App Password." + httpsHint;
            }
            return "Email delivery failed: " + msg + httpsHint;
        }
        if (httpsOutcome != null && httpsOutcome.attemptedHttps()) {
            return "Email delivery failed (" + httpsOutcome.message() + ").";
        }
        return "Email service is not configured on the server. Set EMAIL_WEBHOOK_URL, BREVO_API_KEY, or RESEND_API_KEY (or SPRING_MAIL_USERNAME / SPRING_MAIL_PASSWORD for SMTP).";
    }

    private String extractErrorSnippet(String body) {
        String trimmed = trimToEmpty(body);
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.startsWith("{")) {
            try {
                JsonNode node = objectMapper.readTree(trimmed);
                String msg = node.path("message").asText("");
                if (msg.isEmpty()) {
                    msg = node.path("error").asText("");
                }
                if (!msg.isEmpty()) {
                    return msg;
                }
            } catch (Exception ignored) {
                // fall back to truncated text
            }
        }
        return trimmed.length() > 180 ? trimmed.substring(0, 180) + "..." : trimmed;
    }

    private static Throwable rootCause(Throwable t) {
        Throwable cur = t;
        while (cur != null && cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur;
    }

    private static String safeExceptionSummary(Exception e) {
        String msg = e.getMessage();
        return (msg == null || msg.isBlank()) ? e.getClass().getSimpleName() : msg;
    }

    private static boolean isNotBlank(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static String firstNonBlank(String primary, String secondary) {
        if (isNotBlank(primary)) {
            return primary.trim();
        }
        if (isNotBlank(secondary)) {
            return secondary.trim();
        }
        return "";
    }
}
