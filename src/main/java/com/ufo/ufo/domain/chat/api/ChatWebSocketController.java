package com.ufo.ufo.domain.chat.api;

import com.ufo.ufo.domain.chat.application.ChatWebSocketService;
import com.ufo.ufo.domain.chat.dto.websocket.request.ChatMessageSendRequest;
import com.ufo.ufo.domain.chat.dto.websocket.request.ChatReadUpdateRequest;
import com.ufo.ufo.global.observability.ErrorLogSupport;
import java.security.Principal;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.Message;
import org.springframework.messaging.converter.MessageConversionException;
import org.springframework.messaging.handler.annotation.MessageExceptionHandler;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.stereotype.Controller;

@Controller
@RequiredArgsConstructor
@Slf4j
public class ChatWebSocketController {

    private final ChatWebSocketService chatWebSocketService;

    private static final String MESSAGE_PATH = "/chat/message";

    @MessageMapping(MESSAGE_PATH)
    public void sendMessage(@Payload ChatMessageSendRequest request, Principal principal) {
        invokeService(() -> chatWebSocketService.publishMessage(principal, request));
    }

    @MessageMapping("/chat/read")
    public void updateRead(@Payload ChatReadUpdateRequest request, Principal principal) {
        invokeService(() -> chatWebSocketService.publishReadUpdate(principal, request));
    }

    @MessageExceptionHandler(Exception.class)
    public void handleException(Exception exception, Message<?> message) {
        if (exception instanceof LoggedChatException) {
            return;
        }
        if (exception instanceof MessageConversionException
                && ("/pub" + MESSAGE_PATH).equals(SimpMessageHeaderAccessor.getDestination(message.getHeaders()))) {
            chatWebSocketService.recordInvalidMessage();
        }
        log.error("채팅 요청 처리 실패\n{}", ErrorLogSupport.stackTrace(exception));
    }

    private void invokeService(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException exception) {
            throw new LoggedChatException(exception);
        }
    }

    private static class LoggedChatException extends RuntimeException {

        private LoggedChatException(RuntimeException cause) {
            super("채팅 처리 오류", cause);
        }
    }
}
