package com.ufo.ufo.domain.chat.application;

import com.ufo.ufo.domain.chat.dto.websocket.request.ChatMessageSendRequest;
import com.ufo.ufo.domain.chat.dto.websocket.request.ChatReadUpdateRequest;
import com.ufo.ufo.global.observability.ErrorLogSupport;
import java.security.Principal;
import java.util.EnumMap;
import java.util.concurrent.atomic.LongAdder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class ChatWebSocketService {

    private final ChatMessageSendService messageSendService;
    private final ChatReadUpdateService readUpdateService;
    private final EnumMap<ChatMessageSendService.Result, LongAdder> messages =
            new EnumMap<>(ChatMessageSendService.Result.class);

    public ChatWebSocketService(ChatMessageSendService messageSendService, ChatReadUpdateService readUpdateService) {
        this.messageSendService = messageSendService;
        this.readUpdateService = readUpdateService;
        for (var result : ChatMessageSendService.Result.values()) {
            messages.put(result, new LongAdder());
        }
    }

    long messageCount(ChatMessageSendService.Result result) {
        return messages.get(result).sum();
    }

    public void recordInvalidMessage() {
        messages.get(ChatMessageSendService.Result.VALIDATION_ERROR).increment();
    }

    public void publishMessage(Principal principal, ChatMessageSendRequest request) {
        try {
            var result = messageSendService.send(principal, request);
            messages.get(result).increment();
        } catch (RuntimeException exception) {
            messages.get(ChatMessageSendService.Result.SYSTEM_ERROR).increment();
            log.error("채팅 메시지 처리 실패: roomId={}, clientMessageId={}\n{}", request.roomId(),
                    ErrorLogSupport.identifier(request.clientMessageId()), ErrorLogSupport.stackTrace(exception));
            throw exception;
        }
    }

    public void publishReadUpdate(Principal principal, ChatReadUpdateRequest request) {
        try {
            readUpdateService.update(principal, request);
        } catch (RuntimeException exception) {
            log.error("채팅 읽음 처리 실패: roomId={}\n{}", request.roomId(), ErrorLogSupport.stackTrace(exception));
            throw exception;
        }
    }
}
