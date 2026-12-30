package com.ufo.ufo.domain.chat.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ufo.ufo.domain.auth.application.AuthSessionService;
import com.ufo.ufo.domain.chat.dao.ChatEventOutboxRepository;
import com.ufo.ufo.domain.chat.dto.websocket.request.ChatMessageSendRequest;
import com.ufo.ufo.global.security.websocket.AuthenticatedWebSocketSessions;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

@DisplayName("채팅 및 Outbox 지표")
class ChatMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final AuthenticatedWebSocketSessions sessions =
            new AuthenticatedWebSocketSessions(mock(AuthSessionService.class));
    private final ChatMessageSendService sender = mock(ChatMessageSendService.class);
    private final ChatWebSocketService messages = new ChatWebSocketService(sender, mock(ChatReadUpdateService.class));
    private final ChatEventOutboxRepository repository = mock(ChatEventOutboxRepository.class);
    private final ChatEventOutboxProcessor processor = mock(ChatEventOutboxProcessor.class);
    private final ChatMetrics metrics = new ChatMetrics(registry, sessions, messages, processor, repository);

    @AfterEach
    void closeRegistry() {
        registry.close();
    }

    @Test
    @DisplayName("비정상 종료는 중복 콜백과 정상 종료를 제외하고 한 번 센다")
    void countsDisconnectOnce() {
        var socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn("session");
        var active = registry.get("ufo.chat.connections").gauge();
        for (var status : new CloseStatus[]{CloseStatus.NORMAL, CloseStatus.GOING_AWAY,
                CloseStatus.POLICY_VIOLATION, CloseStatus.NO_CLOSE_FRAME}) {
            sessions.opened(socket);
            assertThat(active.value()).isOne();
            sessions.closed(socket.getId(), status);
            sessions.closed(socket.getId(), status);
            assertThat(active.value()).isZero();
        }
        assertThat(registry.get("ufo.chat.abnormal.disconnects").functionCounter().count()).isOne();
    }

    @Test
    @DisplayName("메시지 결과를 한 번씩 기록하고 Outbox 재전송과 분리한다")
    void distinguishesProcessingFromDelivery() {
        var request = new ChatMessageSendRequest(10L, "private", "id", false, null);
        var failure = new IllegalStateException();
        when(sender.send(null, request)).thenReturn(ChatMessageSendService.Result.SUCCESS,
                ChatMessageSendService.Result.BUSINESS_REJECTED, ChatMessageSendService.Result.VALIDATION_ERROR)
                .thenThrow(failure);
        for (int i = 0; i < 3; i++) {
            messages.publishMessage(null, request);
        }
        assertThatThrownBy(() -> messages.publishMessage(null, request)).isSameAs(failure);
        when(processor.retryCount()).thenReturn(7L);
        assertThat(registry.get("ufo.chat.outbox.retries").functionCounter().count()).isEqualTo(7);
        for (String result : new String[]{"success", "business_rejected", "validation_error", "system_error"}) {
            assertThat(registry.get("ufo.operation").tags("operation", "chat_message",
                    "provider", "none", "traffic", "user", "outcome", result).functionCounter().count()).isOne();
        }
    }

    @Test
    @DisplayName("조회 실패를 대기 0건과 구분하고 다음 조회에서 복구한다")
    void recoversAfterQueryFailure() {
        var pending = registry.get("ufo.chat.outbox.pending").gauge();
        var age = registry.get("ufo.chat.outbox.oldest.age.seconds").gauge();
        var waiting = mock(ChatEventOutboxRepository.PendingSummary.class);
        when(waiting.getPending()).thenReturn(2L);
        when(waiting.getOldest()).thenReturn(LocalDateTime.now().minusSeconds(45));
        when(repository.pendingSummary()).thenReturn(waiting)
                .thenThrow(new DataAccessResourceFailureException("test"))
                .thenReturn(mock(ChatEventOutboxRepository.PendingSummary.class));
        assertThat(pending.value()).isNaN();
        metrics.refresh();
        assertThat(pending.value()).isEqualTo(2);
        assertThat(age.value()).isGreaterThanOrEqualTo(45);
        metrics.refresh();
        assertThat(pending.value()).isNaN();
        assertThat(age.value()).isNaN();
        metrics.refresh();
        assertThat(pending.value()).isZero();
        assertThat(age.value()).isZero();
    }
}
