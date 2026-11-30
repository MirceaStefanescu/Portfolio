package com.portfolio.securerag.service;

import com.portfolio.securerag.config.AuditProperties;
import com.portfolio.securerag.model.AuditEvent;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class AuditLogService {

    private static final Logger logger = LoggerFactory.getLogger(AuditLogService.class);

    private final Deque<AuditEvent> events = new ArrayDeque<>();
    private final int maxEvents;

    public AuditLogService(AuditProperties auditProperties) {
        this.maxEvents = auditProperties.getMaxEvents();
        if (maxEvents < 1) throw new IllegalArgumentException("Audit max-events must be positive");
    }

    public void record(String actor, String action, String resource, String status, String details) {
        AuditEvent event = new AuditEvent(Instant.now(), actor, action, resource, status, details);
        synchronized (events) {
            if (events.size() >= maxEvents) {
                events.removeFirst();
            }
            events.addLast(event);
        }
        logger.info("AUDIT actor={} action={} resource={} status={} details={}", escapeForLog(actor),
                escapeForLog(action), escapeForLog(resource), escapeForLog(status), escapeForLog(details));
    }

    // Escape only at the text log boundary; the audit API returns the original values.
    private static String escapeForLog(String value) {
        return value == null ? null : value.replace("\\", "\\\\")
                .replace("\r", "\\r").replace("\n", "\\n")
                .replace("\u000B", "\\u000B").replace("\f", "\\f").replace("\u0085", "\\u0085")
                .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }

    public List<AuditEvent> list(int limit) {
        if (limit < 0) throw new IllegalArgumentException("Limit cannot be negative");
        List<AuditEvent> snapshot;
        synchronized (events) {
            snapshot = new ArrayList<>(events);
        }
        int fromIndex = Math.max(snapshot.size() - limit, 0);
        return snapshot.subList(fromIndex, snapshot.size());
    }
}
