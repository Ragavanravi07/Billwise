package com.billwise.invoice.repository;

import com.billwise.invoice.entity.GstReminderPreference;
import org.springframework.data.mongodb.repository.MongoRepository;

public interface GstReminderPreferenceRepository extends MongoRepository<GstReminderPreference, String> {
}
