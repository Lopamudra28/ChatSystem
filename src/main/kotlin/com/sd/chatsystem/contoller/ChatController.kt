package com.sd.chatsystem.contoller

import com.sd.chatsystem.dto.ChatMessage
import com.sd.chatsystem.service.UserService
import org.springframework.messaging.handler.annotation.MessageExceptionHandler
import org.springframework.messaging.handler.annotation.MessageMapping
import org.springframework.messaging.handler.annotation.Payload
import org.springframework.messaging.handler.annotation.SendTo
import org.springframework.messaging.simp.SimpMessageHeaderAccessor
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.messaging.simp.annotation.SendToUser
import org.springframework.stereotype.Controller

@Controller
class ChatController(val userService: UserService, val messageTemplate: SimpMessagingTemplate) {

    @MessageMapping("/chat.send")
    @SendTo("/topic/chat")
    fun sendMessage(@Payload message: ChatMessage): ChatMessage = message

    @MessageMapping("/chat.join")
    @SendTo("/topic/public")
    fun addUser(@Payload message: ChatMessage,
                headerAccessor: SimpMessageHeaderAccessor): ChatMessage {
        message.sender?.let { sender ->
            userService.userJoin(sender, "FirstName", "LastName")
            headerAccessor.sessionAttributes?.put("username", sender)
        }
        return message.copy(type = ChatMessage.MessageType.JOIN)
    }

    @MessageMapping("/chat.private")
    fun privateChat(@Payload message: ChatMessage): ChatMessage {
        val to = message.recipient?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Recipient is required for private messages")
        messageTemplate.convertAndSendToUser(to, "/queue/messages", message)
        return message
    }
    @MessageExceptionHandler
    @SendToUser("/queue/errors")
    fun handleException(ex: IllegalArgumentException): String = ex.message ?: "Error"

}