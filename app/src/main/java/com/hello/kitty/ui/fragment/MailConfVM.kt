package com.hello.kitty.ui.fragment


import com.hello.kitty.base.BaseViewModel
import com.hello.kitty.utils.MailSender
import com.hello.kitty.utils.SendMailUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MailConfVM : BaseViewModel() {

    fun sendMail(fromEmail: String, fromAuth: String, toEmail: String) = launch {
        withContext(Dispatchers.IO) {
            MailSender().sendTextMail(
                SendMailUtil.createMail(
                    toEmail,
                    "测试邮件",
                    fromEmail,
                    fromAuth
                )
            )
        }
    }
}