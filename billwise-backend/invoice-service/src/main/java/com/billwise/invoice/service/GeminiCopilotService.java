package com.billwise.invoice.service;

import com.billwise.invoice.dto.InvoiceDtos.ChatRequest;
import com.billwise.invoice.dto.InvoiceDtos.ChatResponse;
import com.billwise.invoice.entity.ChatMessage;
import com.billwise.invoice.entity.GstDeadline;
import com.billwise.invoice.entity.Invoice;
import com.billwise.invoice.repository.ChatMessageRepository;
import com.billwise.invoice.repository.GstDeadlineRepository;
import com.billwise.invoice.repository.InvoiceRepository;
import com.billwise.invoice.security.AuthenticatedUser;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;

/**
 * Gemini-powered AI Financial & GST Compliance Copilot backed by live merchant invoice data.
 */
@Slf4j
@Service
public class GeminiCopilotService {

    private static final String GEMINI_URL_TEMPLATE =
            "https://generativelanguage.googleapis.com/v1beta/models/%s:generateContent";

    private final RestTemplate restTemplate;
    private final ChatMessageRepository chatMessageRepository;
    private final InvoiceRepository invoiceRepository;
    private final GstDeadlineRepository gstDeadlineRepository;
    private final String geminiApiKey;
    private final String geminiModel;

    public GeminiCopilotService(
            RestTemplateBuilder restTemplateBuilder,
            ChatMessageRepository chatMessageRepository,
            InvoiceRepository invoiceRepository,
            GstDeadlineRepository gstDeadlineRepository,
            @Value("${gemini.api.key:}") String geminiApiKey,
            @Value("${gemini.api.model:gemini-3.5-flash-lite}") String geminiModel,
            @Value("${gemini.api.timeout-seconds:60}") long timeoutSeconds) {
        this.restTemplate = restTemplateBuilder
                .setConnectTimeout(Duration.ofSeconds(10))
                .setReadTimeout(Duration.ofSeconds(timeoutSeconds))
                .build();
        this.chatMessageRepository = chatMessageRepository;
        this.invoiceRepository = invoiceRepository;
        this.gstDeadlineRepository = gstDeadlineRepository;
        this.geminiApiKey = geminiApiKey != null ? geminiApiKey.trim() : "";
        this.geminiModel = (geminiModel != null && !geminiModel.isBlank())
                ? geminiModel.trim()
                : "gemini-3.5-flash-lite";
    }

    public ChatResponse chat(ChatRequest request, AuthenticatedUser user) {
        String sessionId = request.getSessionId();
        if (sessionId == null || sessionId.isBlank()) {
            sessionId = UUID.randomUUID().toString();
        }

        String merchantId = user != null ? user.getMerchantId() : null;
        String username = user != null ? user.getUsername() : null;

        List<ChatMessage> previousHistory = loadScopedHistory(sessionId, user);
        saveMessage(sessionId, "user", request.getMessage(), username, merchantId);

        String reply = null;
        if (hasValidApiKey()) {
            try {
                reply = callGemini(previousHistory, request.getMessage(), user);
            } catch (Exception ex) {
                log.warn("Gemini Copilot API request failed ({}). Falling back to ledger heuristic assistant.", ex.getMessage());
            }
        } else {
            log.warn("GEMINI_API_KEY is not configured. Using ledger heuristic assistant fallback.");
        }

        if (reply == null || reply.isBlank()) {
            reply = heuristicReply(request.getMessage(), user);
        }

        saveMessage(sessionId, "assistant", reply, username, merchantId);
        return new ChatResponse(reply, sessionId);
    }

    public List<ChatMessage> getHistory(String sessionId, AuthenticatedUser user) {
        return loadScopedHistory(sessionId, user);
    }

    public void clearHistory(String sessionId, AuthenticatedUser user) {
        if (user == null) {
            return;
        }
        if (user.isSuperAdmin()) {
            chatMessageRepository.deleteBySessionId(sessionId);
        } else if (user.getMerchantId() != null) {
            chatMessageRepository.deleteBySessionIdAndMerchantId(sessionId, user.getMerchantId());
        }
    }

    private List<ChatMessage> loadScopedHistory(String sessionId, AuthenticatedUser user) {
        if (user == null) {
            return Collections.emptyList();
        }
        if (user.isSuperAdmin()) {
            return chatMessageRepository.findBySessionIdOrderByTimestampAsc(sessionId);
        }
        if (user.getMerchantId() == null) {
            return Collections.emptyList();
        }
        return chatMessageRepository.findBySessionIdAndMerchantIdOrderByTimestampAsc(sessionId, user.getMerchantId());
    }

    private boolean hasValidApiKey() {
        return !geminiApiKey.isEmpty() && !geminiApiKey.contains("YOUR_GEMINI_API_KEY");
    }

    private void saveMessage(String sessionId, String role, String content, String username, String merchantId) {
        ChatMessage message = new ChatMessage();
        message.setSessionId(sessionId);
        message.setRole(role);
        message.setContent(content);
        message.setUsername(username);
        message.setMerchantId(merchantId);
        chatMessageRepository.save(message);
    }

    private List<Invoice> getScopedInvoices(AuthenticatedUser user) {
        if (user == null) {
            return Collections.emptyList();
        }
        if (user.isSuperAdmin()) {
            return invoiceRepository.findAll();
        }
        if (user.getMerchantId() == null) {
            return Collections.emptyList();
        }
        return invoiceRepository.findByMerchantId(user.getMerchantId());
    }

    private String buildFinancialContext(AuthenticatedUser user) {
        List<Invoice> invoices = getScopedInvoices(user);

        BigDecimal totalSpend = invoices.stream()
                .map(Invoice::getTotalAmount).filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal eligibleItc = invoices.stream()
                .filter(GstrSummaryService::isItcEligible)
                .map(inv -> {
                    BigDecimal amt = nz(inv.getItcAmount());
                    return amt.compareTo(BigDecimal.ZERO) == 0
                            ? nz(inv.getCgst()).add(nz(inv.getSgst())).add(nz(inv.getIgst()))
                            : amt;
                })
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal blockedItc = invoices.stream()
                .filter(GstrSummaryService::isItcIneligible)
                .map(i -> nz(i.getCgst()).add(nz(i.getSgst())).add(nz(i.getIgst())))
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        List<String> flagged = invoices.stream()
                .filter(i -> "Flagged".equalsIgnoreCase(i.getStatus()))
                .map(i -> i.getVendorName() + " (Rs. " + i.getTotalAmount() + ")")
                .toList();

        List<GstDeadline> deadlines = gstDeadlineRepository.findAll();

        return String.format(
                "Total Invoices: %d | Total Spend: Rs. %s | Eligible ITC: Rs. %s | Blocked ITC (Sec 17(5)): Rs. %s | Flagged Invoices: %s | Statutory Deadlines Tracked: %d",
                invoices.size(), totalSpend, eligibleItc, blockedItc,
                flagged.isEmpty() ? "None" : String.join("; ", flagged),
                deadlines.size()
        );
    }

    private String callGemini(List<ChatMessage> previousHistory, String userMessage, AuthenticatedUser user) {
        String context = buildFinancialContext(user);
        String systemInstruction = """
                You are BillWise Copilot, an expert Indian Chartered Accountant and GST tax compliance assistant.
                You have real-time access to the merchant's financial books and tax ledger:
                %s

                Guidelines:
                - Provide clear, direct, structured answers using Indian Rupees (₹) on Indian GST rules (GSTR-1, GSTR-3B, ITC Section 17(5), HSN/SAC codes, reverse charge).
                - Ground your answers in the merchant's financial ledger numbers provided above.
                - Keep explanations concise, actionable, and easy to understand for MSME business owners.
                """.formatted(context);

        List<Map<String, Object>> contents = new ArrayList<>();
        if (previousHistory != null && !previousHistory.isEmpty()) {
            int startIdx = Math.max(0, previousHistory.size() - 6);
            for (int i = startIdx; i < previousHistory.size(); i++) {
                ChatMessage m = previousHistory.get(i);
                if (m.getContent() != null && !m.getContent().isBlank()) {
                    String role = ("assistant".equalsIgnoreCase(m.getRole()) || "model".equalsIgnoreCase(m.getRole()))
                            ? "model"
                            : "user";
                    contents.add(Map.of(
                            "role", role,
                            "parts", List.of(Map.of("text", m.getContent()))
                    ));
                }
            }
        }

        contents.add(Map.of(
                "role", "user",
                "parts", List.of(Map.of("text", userMessage))
        ));

        Map<String, Object> body = new HashMap<>();
        body.put("contents", contents);
        body.put("system_instruction", Map.of(
                "parts", List.of(Map.of("text", systemInstruction))
        ));
        body.put("generationConfig", Map.of(
                "temperature", 0.35,
                "maxOutputTokens", 1024
        ));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("x-goog-api-key", geminiApiKey);

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);

        List<String> modelsToTry = new ArrayList<>();
        modelsToTry.add(geminiModel);
        if (!"gemini-3.5-flash".equalsIgnoreCase(geminiModel)) {
            modelsToTry.add("gemini-3.5-flash");
        }
        if (!"gemini-3.5-flash-lite".equalsIgnoreCase(geminiModel)) {
            modelsToTry.add("gemini-3.5-flash-lite");
        }

        RuntimeException lastError = null;
        for (String modelCandidate : modelsToTry) {
            String url = String.format(GEMINI_URL_TEMPLATE, modelCandidate);
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> response = restTemplate.postForObject(url, entity, Map.class);
                String text = extractGeminiReply(response);
                if (text != null && !text.isBlank()) {
                    return text;
                }
            } catch (RuntimeException ex) {
                lastError = ex;
                log.warn("Gemini Copilot call failed with model [{}]: {}", modelCandidate, ex.getMessage());
            }
        }
        if (lastError != null) {
            throw lastError;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private String extractGeminiReply(Map<String, Object> response) {
        if (response == null) return null;
        try {
            List<Map<String, Object>> candidates = (List<Map<String, Object>>) response.get("candidates");
            if (candidates != null && !candidates.isEmpty()) {
                Map<String, Object> content = (Map<String, Object>) candidates.get(0).get("content");
                if (content != null) {
                    List<Map<String, Object>> parts = (List<Map<String, Object>>) content.get("parts");
                    if (parts != null && !parts.isEmpty()) {
                        Object text = parts.get(0).get("text");
                        if (text != null && !String.valueOf(text).isBlank()) {
                            return String.valueOf(text).trim();
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Unexpected Gemini API response shape: {}", e.getMessage());
        }
        return null;
    }

    private String heuristicReply(String userMessage, AuthenticatedUser user) {
        String lower = userMessage != null ? userMessage.toLowerCase() : "";
        String context = buildFinancialContext(user);

        if (lower.contains("itc") || lower.contains("credit") || lower.contains("input tax")) {
            return "Based on your current invoices (" + context + "), ensure all supplier GSTINs are valid and uploaded in GSTR-1 so they match GSTR-2B before filing GSTR-3B.";
        }
        if (lower.contains("deadline") || lower.contains("due") || lower.contains("file")) {
            return "Your primary upcoming GST deadlines are: GSTR-1 (due 11th of month) and GSTR-3B (due 20th of month). File on time to avoid statutory late fees.";
        }
        return "BillWise Copilot (Ledger Assistant): I am tracking your invoice ledger (" + context + "). Ask me about Section 17(5) blocked credit, GSTR-3B reconciliation, or vendor spend.";
    }

    private BigDecimal nz(BigDecimal val) {
        return val == null ? BigDecimal.ZERO : val;
    }
}
