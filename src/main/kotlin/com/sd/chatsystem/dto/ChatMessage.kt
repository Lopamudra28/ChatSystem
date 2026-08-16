package com.sd.chatsystem.dto

data class ChatMessage(
    val type: MessageType = MessageType.CHAT,
    val sender : String? = null,
    val recipient: String? = null,
    val content: String? = null,
){
  enum class MessageType{
      CHAT,
      JOIN,
      LEAVE
  }
}