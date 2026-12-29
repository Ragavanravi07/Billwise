package com.billwise.invoice.service;

import com.billwise.invoice.dto.InvoiceDtos.VlmExtractionRequest;
import com.billwise.invoice.dto.InvoiceDtos.VlmExtractionResponse;
import com.billwise.invoice.entity.GstReminderPreference;
import com.billwise.invoice.entity.SalesInvoice;
import com.billwise.invoice.repository.GstDeadlineRepository;
import com.billwise.invoice.repository.GstReminderPreferenceRepository;
import com.billwise.invoice.repository.InvoiceRepository;
import com.billwise.invoice.repository.SalesInvoiceRepository;
import com.billwise.invoice.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

@ExtendWith(MockitoExtension.class)
class GstFilingReminderFlowTest {

    @Mock
    private GstDeadlineRepository gstDeadlineRepository;
    @Mock
    private InvoiceRepository invoiceRepository;
    @Mock
    private SalesInvoiceRepository salesInvoiceRepository;
    @Mock
    private GstReminderPreferenceRepository reminderPreferenceRepository;
    @Mock
    private GstrSummaryService gstrSummaryService;
    @Mock
    private JavaMailSender mailSender;

    @Test
    void emailServiceHandlesUnconfiguredSmtpWithoutThrowing() {
        GstFilingEmailService service = new GstFilingEmailService();
        ReflectionTestUtils.setField(service, "mailSenderUsername", "");

        GstFilingEmailService.DispatchResult res = service.sendFilingReminderEmail(
                "owner@example.com",
                "Owner",
                "Sri Traders",
                "27AAACB2234P1Z8",
                List.of(Map.of("formName", "GSTR-1", "title", "Outward", "dueDate", "2026-01-11", "daysRemaining", 3)),
                null,
                true
        );

        assertFalse(res.sentViaEmail());
        assertTrue(res.message().contains("SPRING_MAIL_USERNAME"));
    }

    @Test
    void emailServiceDispatchesRealSmtpMailWhenConfigured() {
        GstFilingEmailService service = new GstFilingEmailService();
        ReflectionTestUtils.setField(service, "mailSender", mailSender);
        ReflectionTestUtils.setField(service, "mailSenderUsername", "alerts@billwise.example");

        GstFilingEmailService.DispatchResult res = service.sendFilingReminderEmail(
                "taxpayer@example.com",
                "Ragavan",
                "Apex Hardware",
                "27AAACB2234P1Z8",
                List.of(Map.of("formName", "GSTR-3B", "title", "Summary Return", "dueDate", "2026-01-20", "daysRemaining", 3)),
                null,
                false
        );

        assertTrue(res.sentViaEmail());
        ArgumentCaptor<SimpleMailMessage> msgCaptor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender, times(1)).send(msgCaptor.capture());
        assertArrayEquals(new String[]{"taxpayer@example.com"}, msgCaptor.getValue().getTo());
        assertTrue(msgCaptor.getValue().getText().contains("GSTR-3B"));
    }

    @Test
    void emailServiceDispatchesViaHttpsWebhookWhenConfiguredWithoutSmtp() {
        GstFilingEmailService service = new GstFilingEmailService();
        com.billwise.common.util.EmailHttpDispatcher dispatcher = new com.billwise.common.util.EmailHttpDispatcher(
                (url, headers, body) -> new com.billwise.common.util.EmailHttpDispatcher.HttpJsonResponse(
                        200, "application/json", "{\"ok\":true}"),
                new ObjectMapper()
        );
        ReflectionTestUtils.setField(service, "httpDispatcher", dispatcher);
        ReflectionTestUtils.setField(service, "webhookUrl", "https://script.google.com/macros/s/demo/exec");

        assertTrue(service.isSmtpConfigured());
        GstFilingEmailService.DispatchResult res = service.sendFilingReminderEmail(
                "owner@example.com",
                "Ragavan",
                "Apex Hardware",
                "27AAACB2234P1Z8",
                List.of(Map.of("formName", "GSTR-1", "title", "Outward", "dueDate", "2026-01-11", "daysRemaining", 3)),
                null,
                true
        );

        assertTrue(res.sentViaEmail());
        assertTrue(res.message().contains("WEBHOOK"));
    }

    @Test
    void deadlineServicePersistsPreferencesAndTriggersReminderEmail() {
        GstFilingEmailService emailService = new GstFilingEmailService();
        ReflectionTestUtils.setField(emailService, "mailSender", mailSender);
        ReflectionTestUtils.setField(emailService, "mailSenderUsername", "alerts@billwise.example");

        GstDeadlineService deadlineService = new GstDeadlineService(
                gstDeadlineRepository,
                invoiceRepository,
                salesInvoiceRepository,
                reminderPreferenceRepository,
                emailService,
                gstrSummaryService,
                new RestTemplateBuilder()
        );
        ReflectionTestUtils.setField(deadlineService, "authServiceUrl", "");
        ReflectionTestUtils.setField(deadlineService, "scheduledRemindersEnabled", false);

        AuthenticatedUser user = new AuthenticatedUser("ragavan", "ADMIN", "merch-1");
        when(reminderPreferenceRepository.findById("merch-1")).thenReturn(Optional.empty());
        when(reminderPreferenceRepository.save(any(GstReminderPreference.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        Map<String, Object> saved = deadlineService.updateDeadlinePreferences(
                user, true, "MONTHLY", "cfo@apex.in"
        );
        assertEquals("cfo@apex.in", saved.get("customReminderEmail"));
        assertEquals(true, saved.get("saved"));

        GstReminderPreference storedPref = new GstReminderPreference();
        storedPref.setId("merch-1");
        storedPref.setMerchantId("merch-1");
        storedPref.setEmailRemindersEnabled(true);
        storedPref.setFilingFrequency("MONTHLY");
        storedPref.setCustomReminderEmail("cfo@apex.in");
        when(reminderPreferenceRepository.findById("merch-1")).thenReturn(Optional.of(storedPref));

        SalesInvoice fySale = new SalesInvoice();
        fySale.setTaxableAmount(new BigDecimal("125000.00"));
        fySale.setStatus("Issued");
        fySale.setInvoiceDate(LocalDate.now());
        when(salesInvoiceRepository.findByMerchantId("merch-1")).thenReturn(List.of(fySale));
        when(invoiceRepository.findByMerchantId("merch-1")).thenReturn(List.of());

        Map<String, Object> personalized = deadlineService.getPersonalizedDeadlines(user);
        @SuppressWarnings("unchecked")
        Map<String, Object> turnoverStats = (Map<String, Object>) personalized.get("turnoverStats");
        assertEquals(new BigDecimal("125000.00"), turnoverStats.get("currentFyTurnover"));

        Map<String, Object> dispatchResp = deadlineService.triggerFilingReminder(user, null, null);
        assertEquals(true, dispatchResp.get("sentViaEmail"));
        assertEquals("cfo@apex.in", dispatchResp.get("recipientEmail"));
        verify(mailSender, times(1)).send(any(SimpleMailMessage.class));
    }

    @Test
    void geminiVisionStopsOn429QuotaWithoutTryingFallbackModels() {
        RestTemplate rt = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(rt).build();
        server.expect(ExpectedCount.once(), method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("{\"error\":{\"code\":429}}"));

        RestTemplateBuilder mockBuilder = mock(RestTemplateBuilder.class);
        when(mockBuilder.setConnectTimeout(any(Duration.class))).thenReturn(mockBuilder);
        when(mockBuilder.setReadTimeout(any(Duration.class))).thenReturn(mockBuilder);
        when(mockBuilder.build()).thenReturn(rt);

        GeminiVisionService visionService = new GeminiVisionService(
                mockBuilder,
                new ObjectMapper(),
                "fake-key",
                "gemini-3.5-flash-lite",
                30
        );

        VlmExtractionRequest req = new VlmExtractionRequest("data:image/jpeg;base64,ZmFrZQ==", "image/jpeg", "inv.jpg");
        VlmExtractionResponse resp = visionService.extractInvoice(req);

        assertFalse(resp.isSuccess());
        assertNotNull(resp.getError());
        server.verify();
    }
}
