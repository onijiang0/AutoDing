package com.hello.kitty.net.api

import com.hello.kitty.bean.PushMessage
import com.hello.kitty.bean.PushResp
import retrofit2.http.Body
import retrofit2.http.POST

interface PushApi {
    @POST("v3/push")
    suspend fun pushMsg(@Body pushMessage: PushMessage): PushResp
}