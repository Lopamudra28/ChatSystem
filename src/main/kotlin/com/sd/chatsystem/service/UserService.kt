package com.sd.chatsystem.service

import org.springframework.stereotype.Component
import java.util.UUID

@Component
class UserService {

    fun userJoin(username: String?, firstName: String, lastName: String): String {
        val userId = username+"#"+UUID.randomUUID().toString().substring(0,5)
        // save it to db with username and userId
        return userId
    }

}