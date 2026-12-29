package com.billwise.invoice.entity;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

@Document(collection = "gst_reminder_preferences")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class GstReminderPreference {

    @Id
    private String id; // merchantId or fallback username key

    private String merchantId;

    private boolean emailRemindersEnabled = true;

    private String filingFrequency = "MONTHLY";

    private String customReminderEmail;

    // Tracks "<form>_<dueDate>" -> "yyyy-MM-dd" last reminded date to avoid duplicate daily sends
    private Map<String, String> lastNotifiedDates = new HashMap<>();

    private Instant updatedAt = Instant.now();
}
