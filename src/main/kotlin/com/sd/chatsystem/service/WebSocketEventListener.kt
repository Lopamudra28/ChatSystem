package com.sd.chatsystem.service

import org.springframework.stereotype.Component
import org.springframework.context.event.EventListener
import org.springframework.messaging.simp.SimpMessageHeaderAccessor
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.web.socket.messaging.SessionDisconnectEvent
import com.sd.chatsystem.dto.ChatMessage

@Component
class WebSocketEventListener(private val messagingTemplate: SimpMessagingTemplate) {

    @EventListener
    fun handleDisconnect(event: SessionDisconnectEvent) {
        val accessor = SimpMessageHeaderAccessor.wrap(event.message)
        val username = accessor.sessionAttributes?.get("username") as? String ?: return
        messagingTemplate.convertAndSend(
            "/topic/public",
            ChatMessage(type = ChatMessage.MessageType.LEAVE, sender = username)
        )
    }
}