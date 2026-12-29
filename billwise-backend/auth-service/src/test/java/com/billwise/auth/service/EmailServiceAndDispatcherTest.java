package com.billwise.auth.service;

import com.billwise.common.util.EmailHttpDispatcher;
import com.billwise.common.util.EmailHttpDispatcher.HttpJsonResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.SocketTimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class EmailServiceAndDispatcherTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void normalizesSpacedGmailAppPasswordWithoutTouchingArbitraryPasswords() {
        assertEquals("abcdefghijklmnop",
                EmailHttpDispatcher.normalizeSmtpPassword("smtp.gmail.com", "abcd efgh ijkl mnop"));
        assertEquals("custom pass 123!",
                EmailHttpDispatcher.normalizeSmtpPassword("smtp.sendgrid.net", "custom pass 123!"));
        assertEquals("exact16charvalue",
                EmailHttpDispatcher.normalizeSmtpPassword("smtp.gmail.com", "exact16charvalue"));
    }

    @Test
    void webhookDispatchSendsJsonAndSecretOverHttps() throws Exception {
        AtomicReference<String> capturedUrl = new AtomicReference<>();
        AtomicReference<String> capturedSecretHeader = new AtomicReference<>();
        AtomicReference<String> capturedBody = new AtomicReference<>();

        EmailHttpDispatcher dispatcher = new EmailHttpDispatcher((url, headers, jsonBody) -> {
            capturedUrl.set(url);
            capturedSecretHeader.set(headers.get("X-Webhook-Secret"));
            capturedBody.set(jsonBody);
            return new HttpJsonResponse(200, "application/json", "{\"ok\":true}");
        }, mapper);

        EmailService emailService = new EmailService();
        ReflectionTestUtils.setField(emailService, "httpDispatcher", dispatcher);
        ReflectionTestUtils.setField(emailService, "webhookUrl", "https://script.google.com/macros/s/demo/exec");
        ReflectionTestUtils.setField(emailService, "webhookSecret", "top-secret");
        ReflectionTestUtils.setField(emailService, "mailSenderUsername", "sender@gmail.com");

        EmailService.EmailDeliveryResult res = emailService.dispatchSignupOtpEmail("user@example.com", "482910", 10);

        assertTrue(res.sent());
        assertEquals("WEBHOOK", res.provider());
        assertEquals("https://script.google.com/macros/s/demo/exec", capturedUrl.get());
        assertEquals("top-secret", capturedSecretHeader.get());
        JsonNode json = mapper.readTree(capturedBody.get());
        assertEquals("user@example.com", json.path("to").asText());
        assertEquals("top-secret", json.path("secret").asText());
        assertTrue(json.path("subject").asText().contains("482910"));
    }

    @Test
    void webhookRejectsHtmlLoginRedirectFromUnsharedAppsScript() {
        EmailHttpDispatcher dispatcher = new EmailHttpDispatcher((url, headers, jsonBody) ->
                new HttpJsonResponse(200, "text/html; charset=utf-8", "<!doctype html><html>Sign in</html>"), mapper);

        EmailService emailService = new EmailService();
        ReflectionTestUtils.setField(emailService, "httpDispatcher", dispatcher);
        ReflectionTestUtils.setField(emailService, "webhookUrl", "https://script.google.com/macros/s/demo/exec");

        EmailService.EmailDeliveryResult res = emailService.dispatchPasswordResetOtpEmail("user@example.com", "112233", 15);

        assertFalse(res.sent());
        assertTrue(res.message().contains("Anyone"));
    }

    @Test
    void brevoAndResendPayloadsWorkCleanly() throws Exception {
        AtomicReference<String> capturedUrl = new AtomicReference<>();
        AtomicReference<String> capturedApiKey = new AtomicReference<>();
        AtomicReference<String> capturedAuth = new AtomicReference<>();

        EmailHttpDispatcher dispatcher = new EmailHttpDispatcher((url, headers, jsonBody) -> {
            capturedUrl.set(url);
            capturedApiKey.set(headers.get("api-key"));
            capturedAuth.set(headers.get("Authorization"));
            return new HttpJsonResponse(201, "application/json", "{\"messageId\":\"123\"}");
        }, mapper);

        EmailService brevoService = new EmailService();
        ReflectionTestUtils.setField(brevoService, "httpDispatcher", dispatcher);
        ReflectionTestUtils.setField(brevoService, "brevoApiKey", "xkeysib-demo");
        ReflectionTestUtils.setField(brevoService, "mailSenderUsername", "ragavan@gmail.com");

        EmailService.EmailDeliveryResult brevoRes = brevoService.dispatchSignupOtpEmail("owner@example.com", "998877", 10);
        assertTrue(brevoRes.sent());
        assertEquals("BREVO", brevoRes.provider());
        assertEquals("https://api.brevo.com/v3/smtp/email", capturedUrl.get());
        assertEquals("xkeysib-demo", capturedApiKey.get());

        EmailService resendService = new EmailService();
        ReflectionTestUtils.setField(resendService, "httpDispatcher", dispatcher);
        ReflectionTestUtils.setField(resendService, "resendApiKey", "re_demo_123");
        EmailService.EmailDeliveryResult resendRes = resendService.dispatchEmailChangeOtpEmail("new@example.com", "ragavan", "554433", 10);
        assertTrue(resendRes.sent());
        assertEquals("RESEND", resendRes.provider());
        assertEquals("https://api.resend.com/emails", capturedUrl.get());
        assertEquals("Bearer re_demo_123", capturedAuth.get());
    }

    @Test
    void smtpTimeoutReturnsActionableRenderHintWithoutThrowing() {
        JavaMailSenderImpl mockSender = mock(JavaMailSenderImpl.class);
        doThrow(new MailSendException("Mail server connection failed", new SocketTimeoutException("connect timed out")))
                .when(mockSender).send(any(SimpleMailMessage.class));

        EmailService emailService = new EmailService();
        ReflectionTestUtils.setField(emailService, "mailSender", mockSender);
        ReflectionTestUtils.setField(emailService, "mailHost", "smtp.gmail.com");
        ReflectionTestUtils.setField(emailService, "mailSenderUsername", "ragavan@gmail.com");
        ReflectionTestUtils.setField(emailService, "mailSenderPassword", "abcd efgh ijkl mnop");

        EmailService.EmailDeliveryResult res = emailService.dispatchSignupOtpEmail("owner@example.com", "123456", 10);

        assertFalse(res.sent());
        assertTrue(res.message().contains("Render free tier blocks outbound SMTP port 587"));
    }
}
