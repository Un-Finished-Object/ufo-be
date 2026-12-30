package com.ufo.ufo.domain.chat.application;

import com.ufo.ufo.domain.chat.dao.ChatEventOutboxRepository;
import com.ufo.ufo.global.security.websocket.AuthenticatedWebSocketSessions;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Locale;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Slf4j
public class ChatMetrics {

    private final ChatEventOutboxRepository repository;
    private volatile Snapshot snapshot = Snapshot.UNAVAILABLE;

    public ChatMetrics(MeterRegistry registry, AuthenticatedWebSocketSessions sessions,
                       ChatWebSocketService messages, ChatEventOutboxProcessor processor,
                       ChatEventOutboxRepository repository) {
        this.repository = repository;
        registry.gauge("ufo.chat.connections", sessions, AuthenticatedWebSocketSessions::activeConnections);
        FunctionCounter.builder("ufo.chat.abnormal.disconnects", sessions,
                AuthenticatedWebSocketSessions::abnormalDisconnects).register(registry);
        FunctionCounter.builder("ufo.chat.outbox.retries", processor, ChatEventOutboxProcessor::retryCount)
                .register(registry);
        registry.gauge("ufo.chat.outbox.pending", this, metrics -> metrics.snapshot.pending());
        registry.gauge("ufo.chat.outbox.oldest.age.seconds", this, metrics -> metrics.snapshot.ageSeconds());
        for (var result : ChatMessageSendService.Result.values()) {
            FunctionCounter.builder("ufo.operation", messages, service -> service.messageCount(result))
                    .tags("operation", "chat_message", "provider", "none", "traffic", "user",
                            "outcome", result.name().toLowerCase(Locale.ROOT))
                    .register(registry);
        }
    }

    @Scheduled(fixedDelay = 30_000, scheduler = "chatMetricsScheduler")
    public void refresh() {
        try {
            var pending = repository.pendingSummary();
            snapshot = new Snapshot(pending.getPending(), pending.getOldest());
        } catch (RuntimeException failure) {
            snapshot = Snapshot.UNAVAILABLE;
            log.warn("채팅 Outbox 지표 조회 실패: {}", failure.getClass().getSimpleName());
        }
    }

    private record Snapshot(double pending, LocalDateTime oldest) {
        private static final Snapshot UNAVAILABLE = new Snapshot(Double.NaN, null);

        double ageSeconds() {
            if (pending == 0) {
                return 0;
            }
            return oldest == null ? Double.NaN : Math.max(0, Duration.between(oldest, LocalDateTime.now()).toSeconds());
        }
    }
}
