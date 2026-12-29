package com.billwise.invoice.controller;

import com.billwise.invoice.security.AuthenticatedUser;
import com.billwise.invoice.service.GstDeadlineService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/deadlines")
@RequiredArgsConstructor
public class GstDeadlineController {

    private final GstDeadlineService gstDeadlineService;

    @GetMapping
    public List<Map<String, Object>> getAllDeadlines() {
        return gstDeadlineService.getAllDeadlines();
    }

    @GetMapping("/personalized")
    public ResponseEntity<Map<String, Object>> getPersonalizedDeadlines(
            @AuthenticationPrincipal AuthenticatedUser user,
            @RequestHeader(value = "Authorization", required = false) String authHeader
    ) {
        return ResponseEntity.ok(gstDeadlineService.getPersonalizedDeadlines(user, authHeader));
    }

    @PostMapping({"/trigger-reminder-test", "/send-reminder"})
    public ResponseEntity<Map<String, Object>> triggerTestReminder(
            @AuthenticationPrincipal AuthenticatedUser user,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        String email = body != null && body.get("email") != null ? String.valueOf(body.get("email")) : null;
        Map<String, Object> result = gstDeadlineService.triggerFilingReminder(user, authHeader, email);
        return ResponseEntity.ok(result);
    }

    @PutMapping("/preferences")
    public ResponseEntity<Map<String, Object>> updatePreferences(
            @AuthenticationPrincipal AuthenticatedUser user,
            @RequestBody Map<String, Object> body
    ) {
        Boolean reminders = body.get("emailRemindersEnabled") instanceof Boolean b ? b : null;
        String frequency = body.get("filingFrequency") != null ? String.valueOf(body.get("filingFrequency")) : null;
        String customReminderEmail = body.containsKey("customReminderEmail")
                ? (body.get("customReminderEmail") != null ? String.valueOf(body.get("customReminderEmail")) : "")
                : null;

        Map<String, Object> updated = gstDeadlineService.updateDeadlinePreferences(user, reminders, frequency, customReminderEmail);
        return ResponseEntity.ok(updated);
    }
}

