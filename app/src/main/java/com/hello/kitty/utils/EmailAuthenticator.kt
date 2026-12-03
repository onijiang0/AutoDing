package com.hello.kitty.utils

import javax.mail.Authenticator
import javax.mail.PasswordAuthentication

class EmailAuthenticator(private val userName: String, private val password: String) :
    Authenticator() {
    override fun getPasswordAuthentication(): PasswordAuthentication {
        return PasswordAuthentication(userName, password)
    }
}