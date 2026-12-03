package com.hello.kitty.ui.fragment

import androidx.lifecycle.MutableLiveData
import cn.jpush.android.api.JPushInterface
import com.blankj.utilcode.util.CacheDiskUtils
import com.hello.kitty.base.BaseViewModel
import com.hello.kitty.bean.BodyMsg
import com.hello.kitty.bean.PushAudience
import com.hello.kitty.bean.PushMessage
import com.hello.kitty.bean.PushResp
import com.hello.kitty.net.RetrofitManager
import com.hello.kitty.net.api.PushApi
import com.hello.kitty.service.PushCoreService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class PushVM: BaseViewModel() {
    val pushResult = MutableLiveData<PushResp>()

    fun pushCheck(regId:String) {
        pushCmd(regId, PushCoreService.MSG_MAIL_CHECK)
    }

    fun pushSign(regId:String) {
        pushCmd(regId, PushCoreService.MSG_SIGN)
    }

    fun pushStatusFetch(regId: String){
        pushCmd(regId, PushCoreService.MSG_STATUS_REPORT)
    }

    fun pushScreenShot(regId: String){
        pushCmd(regId, PushCoreService.MSG_SCREEN_SHOT)
    }

    fun pushManualSign(regId: String){
        pushCmd(regId, PushCoreService.MSG_MANUAL_SIGN)
    }

    private fun pushCmd(regId: String, cmd: String) = launch {
        pushResult.value = withContext(Dispatchers.IO){
            val api = RetrofitManager.retrofitClient.create(PushApi::class.java)
            val pushMessage = PushMessage()
            pushMessage.audience = PushAudience().apply {
                registration_id = mutableListOf(regId)
            }
            pushMessage.message = BodyMsg().apply {
                msg_content = cmd
                title = CacheDiskUtils.getInstance().getString("pushRegId")
            }
            api.pushMsg(pushMessage)
        }
    }
}